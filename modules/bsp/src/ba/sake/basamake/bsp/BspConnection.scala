package ba.sake.basamake.bsp

import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, CopyOnWriteArrayList, Executors, RejectedExecutionException, TimeUnit}
import java.net.URI
import scala.jdk.CollectionConverters.*
import ch.epfl.scala.bsp4j.*
import com.google.gson.JsonElement
import com.typesafe.scalalogging.StrictLogging
import ba.sake.basamake.util.{ProcessUtils, ScalacOptionsUtils, UriUtils}
import ba.sake.basamake.index.indexing.{GitIgnoreEngine, SemanticdbDirs}
import ba.sake.tupson.{given, *}

/** Compiler inputs reported by the BSP target that owns an open Scala file. */
final case class ScalaPresentationTarget(
    id: String,
    scalaVersion: String,
    classpath: List[os.Path],
    options: List[String],
    sourcePaths: List[os.Path],
    /** Source jars belonging to this target's resolved classpath. Kept with the
      * compiler inputs so its SymbolSearch can fetch third-party Scaladoc without
      * escaping the target's dependency boundary. */
    dependencySources: List[os.Path] = Nil
)

/** One BSP connection: process + liveness.
  *
  * Concurrency: spawnLock (ReentrantLock — virtual threads park, not pin)
  * serializes spawnAndHandshake + killTree (ping-failure recovery).
  * Volatile spawning flag lets fast-path callers detect an in-progress spawn and queue/return
  * without blocking. Pending compiles that arrive during spawn are queued in a CopyOnWriteArrayList
  * with deduplication (addIfAbsent) and drained after spawn succeeds. On spawn failure the
  * queue is cleared; the next user action will attempt a fresh spawn.
  *
  * Compiles are DEBOUNCED per target: `requestCompile` schedules one compile per target at
  * most, 500 ms after the first request; further requests for the same target within the
  * window are coalesced, and a request arriving while a compile runs yields exactly ONE
  * follow-up. The single-thread executor serializes all compiles on this connection. */
class BspConnection (
    val spec: BspConnectionSpec,
    spawnFn: () => HandshakeResult,
    killTreeFn: java.lang.Process => Unit,
    events: BspEvents,
    debounceMs: Long
) extends StrictLogging {

  @volatile private var process: Option[java.lang.Process] = None
  @volatile private var buildServer: Option[BuildServer] = None
  @volatile private var alive = false
  /** A closed connection is terminal: late LSP/watcher work must not respawn it. */
  @volatile private var closed = false
  /** Stopped by the user: only [[restart]] starts it again, not editor events. */
  @volatile private var stopped = false
  /** Why the last attempt to connect failed; None once it is retried. */
  @volatile private var connectFailure: Option[String] = None
  @volatile private var inverseSourcesUnsupported = false


  @volatile private var sourceRootDirByTarget: Map[BuildTargetIdentifier, os.Path] = Map.empty
  /** target → source dirs (from handshake SourcesResult). Used by selectTargets. */
  @volatile private var sourceDirsByTarget: Map[BuildTargetIdentifier, List[String]] = Map.empty
  @volatile private var classDirectoryByTarget: Map[BuildTargetIdentifier, os.Path] = Map.empty
  /** target → SemanticDB target dir (from handshake Scala or Java options). */
  @volatile private var semanticdbDirByTarget: Map[BuildTargetIdentifier, os.Path] = Map.empty
  /** target → dependency source jars (from handshake DependencySourcesResult). */
  @volatile private var dependencySourcesByTarget: Map[BuildTargetIdentifier, List[os.Path]] = Map.empty
  @volatile private var scalaVersionByTarget: Map[BuildTargetIdentifier, String] = Map.empty
  @volatile private var scalacOptionsByTarget: Map[BuildTargetIdentifier, ScalacOptionsItem] = Map.empty

  @volatile private var capabilities = new BuildServerCapabilities()
  @volatile private var targetsById: Map[BuildTargetIdentifier, BuildTarget] = Map.empty
  /** Targets saved by an earlier session, used until the handshake provides live ones. */
  private val persistedTargets: List[BspTargetInfo] = loadPersistedTargets()
  /** target → main classes the build server reported after its last compile, starting with the saved ones. */
  private val mainClassesByTarget = new ConcurrentHashMap[BuildTargetIdentifier, List[String]]()
  persistedTargets.filter(_.mainClasses.nonEmpty).foreach(t => mainClassesByTarget.put(new BuildTargetIdentifier(t.id), t.mainClasses))
  /** Same for test suites. */
  private val testSuitesByTarget = new ConcurrentHashMap[BuildTargetIdentifier, List[BspTestSuite]]()
  persistedTargets.filter(_.testSuites.nonEmpty).foreach(t => testSuitesByTarget.put(new BuildTargetIdentifier(t.id), t.testSuites))

  private val launchCache = new LaunchCache(spec.workspaceRoot / ".basamake" / "bsp" / BspConnectionSpec.dirName(spec) / "launch.json")
  /** When the build server last (re)loaded the build, as far as we know. */
  @volatile private var buildLoadedAt = 0L
  /** Compiles the build server is working on: their modules, and a future that ends with them. */
  private val runningCompiles = ConcurrentHashMap.newKeySet[(Set[String], CompletableFuture[Unit])]()

  /** Set while the handshake is past its sources but not finished. */
  @volatile private var handshakeServer: Option[BuildServer & ScalaBuildServer] = None
  /** Files whose compile was requested before the connection was ready: they are compiled early, for their main classes and test suites. */
  private val earlyRunnableUris = ConcurrentHashMap.newKeySet[String]()
  private val writeLock = new java.util.concurrent.locks.ReentrantLock()

  /** Targets whose main classes and test suites must be re-read after an external compile, and the request count (debounce). */
  private val externalCompiles = new java.util.concurrent.atomic.AtomicLong()
  private val externallyCompiledTargets = ConcurrentHashMap.newKeySet[BuildTargetIdentifier]()

  private val spawnLock = new java.util.concurrent.locks.ReentrantLock()
  /** True while spawnAndHandshake is in progress. Volatile for fast-path checks. */
  @volatile private var spawning = false
  /** Compile target IDs that arrived during spawn. Dedup via addIfAbsent. */
  private val pendingCompileTargetIds = new CopyOnWriteArrayList[BuildTargetIdentifier]()
  /** Files whose compile was requested during spawn. */
  private val pendingCompileUris = ConcurrentHashMap.newKeySet[String]()
  /** Targets with a scheduled-but-not-started compile — the debounce/coalesce set. */
  private val pendingCompileTargets = new ConcurrentHashMap[BuildTargetIdentifier, java.lang.Long]()
  @volatile private var autoCompile = spec.autoCompile
  private val compileGeneration = new java.util.concurrent.atomic.AtomicLong()

  private def loadPersistedTargets(): List[BspTargetInfo] = {
    val dataFile = spec.workspaceRoot / ".basamake" / "bsp" / BspConnectionSpec.dirName(spec) / "data.json"
    try {
      if (os.isFile(dataFile)) os.read(dataFile).parseJson[BspTargetData].targets
      else Nil
    } catch { case e: Exception => logger.debug(s"Failed to load saved BSP targets: ${e.getMessage}"); Nil }
  }

  def semanticdbRoots: List[SemanticdbDirs] = {
    if (semanticdbDirByTarget.isEmpty) persistedTargets.map(t => SemanticdbDirs(t.sourceRootDir, t.semanticdbDir))
    else semanticdbDirByTarget.toList.map { case (tid, dir) =>
      SemanticdbDirs(sourceRootDirByTarget.getOrElse(tid, spec.workspaceRoot), dir)
    }
  }

  private[bsp] def setAutoCompile(enabled: Boolean): Unit = {
    if (autoCompile != enabled) {
      autoCompile = enabled
      compileGeneration.incrementAndGet()
      pendingCompileTargetIds.clear()
      pendingCompileUris.clear()
      pendingCompileTargets.clear()
    }
  }
  /** The build server announced a change that we did not read yet. */
  private val refreshRequested = new java.util.concurrent.atomic.AtomicBoolean(false)
  /** Build files changed while the build server was starting. */
  @volatile private var buildFilesChangedAtStart = false
  /** Targets compiled by us since the start. */
  private val compiledTargets = ConcurrentHashMap.newKeySet[BuildTargetIdentifier]()
  /** Serializes reloads and refreshes of the build. */
  private val buildExecutor = Executors.newSingleThreadScheduledExecutor((r: Runnable) => {
    val t = new Thread(r, "basamake-bsp-build")
    t.setDaemon(true)
    t
  })
  /** Serializes compiles on this connection (sbt can only run one build at a time). */
  private val compileExecutor = Executors.newSingleThreadScheduledExecutor((r: Runnable) => {
    val t = new Thread(r, "basamake-bsp-compile")
    t.setDaemon(true)
    t
  })
  
  private val PingTimeoutSec = 3L
  private val ShutdownTimeoutSec = 2L

  def ensureConnected(): Unit = {
    if (closed || stopped) return
    if (alive) return
    if (spawning) return          // another caller is spawning; any intent is already queued
    spawnLock.lock()
    try {
      if (closed || stopped) return
      if (alive) return           // re-check after lock acquire
      if (spawning) return        // another thread started spawn between our check and lock
      spawning = true
      connectFailure = None
      try {
        events.onConnectionStarted(spec)
        spawnAndHandshake()
        // a killed predecessor may exit late — it must not mark its successor dead
        process.foreach(p => p.onExit().thenRun { () =>
          if (process.contains(p)) {
            alive = false
            forgetRunningCompiles()
          }
        })
        alive = true
        events.onConnectionSucceeded(spec, sourceDirsByTarget.size)
        // Index catch-up: push ALL targets' semanticdb dirs to the index right after
        // handshake, so pre-existing semanticdb output (e.g. from earlier builds) is
        // paired without waiting for each target to be compiled on demand.
        try onAfterCompile(semanticdbDirByTarget.keySet.toList)
        catch { case e: Exception => logger.warn(s"Index catch-up failed: ${e.getMessage}", e) }
        // Dependency source jars are known right after the handshake — notify the
        // dependency index so it can cache them in the background.
        notifyDependencySources()
      } catch {
        case e: Exception =>
          pendingCompileTargetIds.clear()   // discard queued work
          pendingCompileUris.clear()
          connectFailure = Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
          events.onConnectionFailed(spec, e.getMessage)
          throw e
      } finally {
        spawning = false
        handshakeServer = None
        earlyRunnableUris.clear()
      }
    } finally {
      spawnLock.unlock()
    }
    if (refreshRequested.get()) scheduleRefresh()
    if (buildFilesChangedAtStart) onBuildFilesChanged()
    drainPendingCompiles()         // outside spawnLock — BSP is alive now
  }

  def poke(): Unit = {
    if (closed || stopped) return
    if (!alive) {
      if (spawning) return         // spawn in progress → no-op
      ensureConnected()
      return
    }
    try {
      buildServer.get.workspaceBuildTargets().get(PingTimeoutSec, TimeUnit.SECONDS)
    } catch {
      case e: Exception =>
        // Kill ONLY on a real error (stream closed) or when the process is dead.
        // A live-but-unresponsive process is usually busy compiling — killing it
        // destroys a healthy build server and forces a slow respawn for nothing.
        val streamClosed = BspConnection.isStreamClosed(e)
        val processAlive = process.exists(_.isAlive)
        if (streamClosed || !processAlive) {
          logger.warn(s"ping failed, process dead or stream closed (${e.getMessage}) — killing and respawning")
          spawnLock.lock()
          try { killTree(); alive = false }
          finally { spawnLock.unlock() }
          if (!spawning) ensureConnected()
        } else {
          logger.debug(s"ping failed but process alive (${e.getMessage}) — keeping connection, server may be busy")
        }
    }
  }

  /** Request a compile for the target(s) owning `uri` — debounced and coalesced
    * per target: at most one pending + one running compile per target, so a burst
    * of didOpen/didSave/watcher events collapses into a single build. */
  def requestCompile(uri: String): Unit = {
    if (closed || stopped) return
    if (!autoCompile) { poke(); return }
    if (!alive) {
      earlyRunnableUris.add(uri)
      requestEarlyRunnables()
      if (spawning) {
        // targets are unknown until the first handshake completes
        pendingCompileUris.add(uri)
        if (!spawning) drainPendingCompiles() // finished meanwhile
        return
      }
      ensureConnected()
      if (!alive) return                 // spawn failed
    }
    poke()                                // liveness check
    val targetIds = selectTargets(uri)
    scheduleCompiles(targetIds)
  }

  private def scheduleCompiles(targetIds: List[BuildTargetIdentifier]): Unit = {
    val generation = java.lang.Long.valueOf(compileGeneration.get())
    targetIds.foreach { tid =>
      if (!closed && autoCompile && pendingCompileTargets.putIfAbsent(tid, generation) == null) {
        logger.info(s"Compile scheduled (debounced): ${tid.getUri} in ${debounceMs}ms")
        try {
          compileExecutor.schedule(new Runnable {
            override def run(): Unit = {
              // removed BEFORE compiling, so a poke during the in-flight compile
              // re-schedules exactly one follow-up (and further pokes coalesce into it)
              if (!pendingCompileTargets.remove(tid, generation) || generation.longValue() != compileGeneration.get() || !autoCompile || closed) return
              if (!alive) {
                // connection died between schedule and fire — back to the spawn queue
                if (!closed) {
                  pendingCompileTargetIds.addIfAbsent(tid)
                  if (!spawning) ensureConnected()
                }
                return
              }
              compileTargets(List(tid))
            }
          }, debounceMs, TimeUnit.MILLISECONDS)
        } catch {
          case _: RejectedExecutionException => pendingCompileTargets.remove(tid, generation)
        }
      }
    }
  }

  /** Every compile goes through here, so that a run can wait for the ones that touch its class files. */
  private def compile(server: BuildServer, targetIds: List[BuildTargetIdentifier]): CompletableFuture[CompileResult] = {
    val running = (BspConnection.withDependencies(targetIds, targetsById).map(_.getUri), new CompletableFuture[Unit]())
    runningCompiles.add(running)
    val result =
      try server.buildTargetCompile(new CompileParams(targetIds.asJava)).orTimeout(spec.compileTimeoutSec, TimeUnit.SECONDS)
      catch { case e: Exception => CompletableFuture.failedFuture[CompileResult](e) }
    result.whenComplete { (_, _) =>
      runningCompiles.remove(running)
      running._2.complete(())
    }
  }

  /** A dead build server never answers. */
  private def forgetRunningCompiles(): Unit =
    runningCompiles.asScala.toList.foreach { running =>
      runningCompiles.remove(running)
      running._2.complete(())
    }

  private def compileTargets(targetIds: List[BuildTargetIdentifier]): Unit = {
    if (!closed && autoCompile && targetIds.nonEmpty) {
      val startTime = System.currentTimeMillis()
      val idsStr = targetIds.map(_.getUri).mkString(", ")
      logger.info(s"Compile start: $idsStr")
      compiledTargets.addAll(targetIds.asJava)
      try {
        val result = compile(buildServer.get, targetIds).get()
        val took = System.currentTimeMillis() - startTime
        logger.info(s"Compile finished: $idsStr — ${result.getStatusCode} in ${took}ms")
        if result.getStatusCode == StatusCode.OK || hasBestEffortFlag(targetIds) then
          onAfterCompile(targetIds)
        if result.getStatusCode == StatusCode.OK then
          events.onTargetsCompiled(spec, targetIds)
      } catch {
        case e: Exception => 
          val took = System.currentTimeMillis() - startTime
          logger.error(s"compile failed for $idsStr after ${took}ms", e)
          if hasBestEffortFlag(targetIds) then
            onAfterCompile(targetIds)
      }
    }
  }

  // ---- running main classes and tests ----

  /** Main classes of the JVM targets owning `uri`. Cached, no RPC; works before the
    * connection is up, from what an earlier session saved. */
  def mainClassesFor(uri: String): List[RunnableClass] =
    runnablesFor(uri)(tid => mainClassesByTarget.getOrDefault(tid, Nil))

  /** Same as [[mainClassesFor]], for the suites of test frameworks we can launch. */
  def testSuitesFor(uri: String): List[RunnableClass] = testSuitesFor(uri, TestFrameworks.isSupported)

  /** The ones of [[testSuitesFor]] whose tests can also run one by one. */
  def singleTestSuitesFor(uri: String): List[RunnableClass] = testSuitesFor(uri, TestFrameworks.canRunSingleTests)

  private def testSuitesFor(uri: String, include: BspTestSuite => Boolean): List[RunnableClass] =
    runnablesFor(uri)(tid => testSuitesByTarget.getOrDefault(tid, Nil).filter(include).map(_.className).distinct)

  /** Source folders by target, before the connection is up from an earlier session. */
  private def knownSourceDirs: Map[BuildTargetIdentifier, List[String]] = {
    val live = sourceDirsByTarget
    if (live.nonEmpty) live
    else persistedTargets.map(t => new BuildTargetIdentifier(t.id) -> t.sourceDirs).toMap
  }

  /** Whether a module is known to contain `uri`. */
  def containsSource(uri: String): Boolean = BspConnection.targetIdsForUri(uri, knownSourceDirs).nonEmpty

  private def runnablesFor(uri: String)(classNames: BuildTargetIdentifier => List[String]): List[RunnableClass] = {
    for {
      tid <- BspConnection.targetIdsForUri(uri, knownSourceDirs)
      className <- classNames(tid)
    } yield RunnableClass(tid, displayNameOf(tid).getOrElse(tid.getUri), className)
  }

  private def displayNameOf(tid: BuildTargetIdentifier): Option[String] =
    targetsById.get(tid).flatMap(t => Option(t.getDisplayName))
      .orElse(persistedTargets.find(_.id == tid.getUri).flatMap(_.displayName))

  def hasRunnables: Boolean =
    mainClassesByTarget.values().asScala.exists(_.nonEmpty) || testSuitesByTarget.values().asScala.exists(_.nonEmpty)

  /** Ask the build server for the main classes and test suites of `targetIds`. Only call this right
    * after a compile: sbt compiles the targets to answer. Does not wait — some
    * servers never answer requests they don't support. */
  def refreshRunnables(targetIds: List[BuildTargetIdentifier]): Unit = {
    buildServer match {
      case Some(server: ScalaBuildServer) if alive => fetchRunnables(server, targetIds)
      case _ => ()
    }
  }

  private def fetchRunnables(server: ScalaBuildServer, targetIds: List[BuildTargetIdentifier]): Unit = {
    val jvmTargets = targetIds.filter(tid => targetsById.get(tid).forall(BspConnection.isJvmTarget))
    fetchMainClasses(server, jvmTargets)
    fetchTestSuites(server, jvmTargets.filter(tid => targetsById.get(tid).exists(BspConnection.canTest)))
  }

  private def fetchMainClasses(server: ScalaBuildServer, jvmTargets: List[BuildTargetIdentifier]): Unit =
    if (jvmTargets.nonEmpty && capabilities.getRunProvider != null) {
      // deprecated in favor of jvmRunEnvironment, whose mainClasses sbt and scala-cli leave empty
      server.buildTargetScalaMainClasses(new ScalaMainClassesParams(jvmTargets.asJava))
        .orTimeout(spec.compileTimeoutSec, TimeUnit.SECONDS)
        .whenComplete { (result, error) =>
          if (error != null) logger.debug(s"scalaMainClasses failed: ${error.getMessage}")
          else {
            val changes = Option(result.getItems).toList.flatMap(_.asScala).map { item =>
              val classNames = Option(item.getClasses).toList.flatMap(_.asScala).map(_.getClassName).distinct
              mainClassesByTarget.put(item.getTarget, classNames) != classNames
            }
            if (changes.contains(true)) onRunnablesFetched()
          }
        }
    }

  private def fetchTestSuites(server: ScalaBuildServer, testTargets: List[BuildTargetIdentifier]): Unit =
    if (testTargets.nonEmpty && capabilities.getTestProvider != null) {
      // deprecated in favor of jvmTestEnvironment, whose mainClasses only deder fills, without the framework
      server.buildTargetScalaTestClasses(new ScalaTestClassesParams(testTargets.asJava))
        .orTimeout(spec.compileTimeoutSec, TimeUnit.SECONDS)
        .whenComplete { (result, error) =>
          if (error != null) logger.debug(s"scalaTestClasses failed: ${error.getMessage}")
          else {
            // one item per target and framework; a target without suites can be missing
            val items = Option(result.getItems).toList.flatMap(_.asScala).groupBy(_.getTarget)
            val changes = testTargets.map { tid =>
              val suites = for {
                item <- items.getOrElse(tid, Nil)
                framework <- Option(item.getFramework).toList
                className <- Option(item.getClasses).toList.flatMap(_.asScala)
              } yield BspTestSuite(className, framework)
              // sorted, because the order differs between answers
              val sorted = suites.distinct.sortBy(s => (s.className, s.framework))
              Option(testSuitesByTarget.put(tid, sorted)).getOrElse(Nil) != sorted
            }
            if (changes.contains(true)) onRunnablesFetched()
          }
        }
    }

  private def onRunnablesFetched(): Unit = {
    events.onRunnablesChanged()
    // before that, not everything to save is known; the end of the handshake saves it
    if (alive) writeTargetData()
  }

  /** The rest of the handshake can take minutes while the build server compiles all
    * modules. Main classes and test suites of the open files need only their own modules. */
  private[bsp] def onHandshakeSources(handshake: HandshakeSources): Unit = {
    capabilities = handshake.capabilities
    targetsById = BspConnection.targetsById(handshake.targets)
    sourceDirsByTarget = BspConnection.extractTargetSourceDirs(handshake.sources)
    handshakeServer = Some(handshake.buildServer)
    requestEarlyRunnables()
  }

  /** Compiles the modules of the files opened so far, then asks for their main classes and test suites:
    * deder answers from existing class files. Does not block the handshake, nor the
    * compile thread in case the build server dies. The compile after the handshake
    * still runs, to update the index. */
  private def requestEarlyRunnables(): Unit =
    handshakeServer.foreach { server =>
      val uris = earlyRunnableUris.asScala.toList.filter(earlyRunnableUris.remove)
      val targetIds = uris.flatMap(BspConnection.targetIdsForUri(_, sourceDirsByTarget)).distinct
      if (autoCompile && targetIds.nonEmpty) {
        compile(server, targetIds)
          .whenComplete { (result, error) =>
            if (error != null) logger.debug(s"Compile during the handshake failed: ${error.getMessage}")
            else if (result.getStatusCode == StatusCode.OK) fetchRunnables(server, targetIds)
          }
      }
    }

  /** The semanticdb output of these roots was (or may have been) rewritten by an external compiler.
    * Class files can land a bit later than semanticdb, so wait before asking. */
  private[bsp] def onExternalCompile(roots: List[SemanticdbDirs]): Unit = {
    val dirs = roots.map(_.semanticdbDir).toSet
    val targetIds = semanticdbDirByTarget.collect { case (tid, dir) if dirs.contains(dir) => tid }.toList
    val request = externalCompiles.incrementAndGet()
    if (!closed && !autoCompile && targetIds.nonEmpty) {
      externallyCompiledTargets.addAll(targetIds.asJava)
      try compileExecutor.schedule((() => {
        if (request == externalCompiles.get()) {
          refreshRunnables(externallyCompiledTargets.asScala.toList.filter(externallyCompiledTargets.remove).filter(isUpToDate))
        }
      }): Runnable, 1, TimeUnit.SECONDS)
      catch { case _: RejectedExecutionException => () }
    }
  }

  /** True when no source is newer than the last semanticdb output, so asking the
    * build server about `target` cannot make it compile. */
  private def isUpToDate(target: BuildTargetIdentifier): Boolean = {
    def newest(dir: os.Path, exts: Set[String], skip: os.Path => Boolean = _ => false): Long =
      if (os.isDir(dir)) os.walk.stream(dir, skip = skip).filter(p => exts(p.ext)).map(os.mtime(_)).foldLeft(0L)(_ max _) else 0L
    try {
      val compiled = semanticdbDirByTarget.get(target).map(d => newest(d / "META-INF" / "semanticdb", Set("semanticdb"))).getOrElse(0L)
      compiled > 0 && sourceDirsByTarget.getOrElse(target, Nil).flatMap(BspConnection.toPath).forall { dir =>
        newest(dir, Set("scala", "java", "sc"), skip = p => p.last.startsWith(".") || GitIgnoreEngine.alwaysSkipDirNames.contains(p.last)) <= compiled
      }
    } catch {
      case e: java.io.IOException => // files come and go during a build; its next output asks again
        logger.debug(s"Cannot check whether ${target.getUri} is up to date: ${e.getMessage}")
        false
    }
  }

  /** How to launch `mainClass`: from the build server after compiling `target`, or as saved by an
    * earlier run if nothing has changed since. Compiles even with autoCompile off: the user
    * explicitly asked to run. Blocking. Left is a message for the user. */
  def resolveRun(target: BuildTargetIdentifier, mainClass: String): Either[String, RunCommand] =
    resolve(target, mainClass, kind = "run", what = "apps", _.getJvmRunEnvironmentProvider)(
      _.buildTargetJvmRunEnvironment(new JvmRunEnvironmentParams(List(target).asJava)).thenApply(_.getItems)
    ).map(_.command(mainClass))

  /** Same as [[resolveRun]], for a test suite reported by [[testSuitesFor]], or one of its
    * tests if it is also in [[singleTestSuitesFor]]. It runs in
    * our own launcher: `buildTarget/test` has no usable output in most build tools. */
  def resolveTest(target: BuildTargetIdentifier, suite: String, test: Option[String] = None): Either[String, RunCommand] =
    TestFrameworks.commandFor(testSuitesByTarget.getOrDefault(target, Nil), suite, test) match {
      case None => Left(s"Cannot run $suite: ${spec.content.name} does not report it as a test suite anymore.")
      case Some((launcher, arguments)) =>
        resolve(target, suite, kind = "test", what = "tests", _.getJvmTestEnvironmentProvider)(
          _.buildTargetJvmTestEnvironment(new JvmTestEnvironmentParams(List(target).asJava)).thenApply(_.getItems)
        ).map { settings =>
          val command = settings.command(launcher)
          val launcherJar = TestFrameworks.launcherJar(spec.workspaceRoot / ".basamake" / "test-launcher")
          command.copy(classpath = command.classpath :+ launcherJar, arguments = arguments)
        }
    }

  /** @param name what the user wants to run
    * @param kind "run" or "test", whose settings are saved separately
    * @param what the same in plural, for messages */
  private def resolve(
      target: BuildTargetIdentifier,
      name: String,
      kind: String,
      what: String,
      supported: BuildServerCapabilities => java.lang.Boolean
  )(environments: JvmBuildServer => CompletableFuture[java.util.List[JvmEnvironmentItem]]): Either[String, LaunchSettings] = {
    val buildTool = spec.content.name
    try {
      savedLaunch(target, kind) match {
        case Some(settings) =>
          logger.info(s"Running $name without a compile: nothing changed since the last run")
          return Right(settings)
        case None => ()
      }
      poke()
      if (!alive) { // poke does not wait for a handshake started by someone else
        spawnLock.lock()
        spawnLock.unlock()
      }
      buildServer match {
        case _ if stopped => Left(s"Cannot run $name: $buildTool is stopped. Start it in Basamake Doctor.")
        case _ if !alive => Left(s"Not connected to $buildTool.")
        case Some(server: JvmBuildServer) if java.lang.Boolean.TRUE == supported(capabilities) =>
          // on the compile thread, so it never overlaps a compile triggered by a save
          val (inputs, compiled) = compileExecutor.submit((() => {
            val inputs = launchInputs(buildServer.get, target).map(i => (i, LaunchCache.fingerprint(i)))
            (inputs, compile(buildServer.get, List(target)).get())
          }): java.util.concurrent.Callable[(Option[(LaunchInputs, String)], CompileResult)]).get()
          if (compiled.getStatusCode != StatusCode.OK) Left(s"Cannot run $name: compilation failed.")
          else {
            onAfterCompile(List(target))
            events.onTargetsCompiled(spec, List(target))
            val items = environments(server).get(spec.compileTimeoutSec, TimeUnit.SECONDS)
            val settings = Option(items).toList.flatMap(_.asScala).find(_.getTarget == target).map(toLaunchSettings)
            for {
              s <- settings
              (i, fingerprint) <- inputs
            } saveLaunch(target, kind, s, i, fingerprint)
            settings.toRight(s"Cannot run $name: $buildTool returned no run settings for it.")
          }
        case _ => Left(s"$buildTool does not support running $what from the editor.")
      }
    } catch {
      case e: Exception =>
        logger.warn(s"Failed to resolve how to run $name", e)
        val cause = Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).toList.last
        Left(s"Cannot run $name: ${Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName)}")
    }
  }

  /** Settings of an earlier run, if they are still valid. Waits for running compiles of the same
    * modules, which may be rewriting the class files. */
  private def savedLaunch(target: BuildTargetIdentifier, kind: String): Option[LaunchSettings] = {
    def upToDate = launchCache.upToDate(target.getUri, kind, spec.content.argv)
    upToDate.flatMap { saved =>
      val overlapping = runningCompiles.asScala.toList.collect { case (modules, done) if saved.inputs.modules.exists(modules) => done }
      if (overlapping.isEmpty) Some(saved)
      else {
        overlapping.foreach(_.get(spec.compileTimeoutSec, TimeUnit.SECONDS))
        upToDate
      }
    }.map(_.settings)
  }

  private def saveLaunch(target: BuildTargetIdentifier, kind: String, settings: LaunchSettings, inputs: LaunchInputs, fingerprint: String): Unit = {
    val unknownModules = classDirectoryByTarget.collect { case (tid, dir) if settings.classpath.contains(dir) => tid.getUri }.toSet -- inputs.modules
    if (unknownModules.nonEmpty) logger.debug(s"Not saving how to launch ${target.getUri}, changes in $unknownModules would be missed")
    // sbt keeps using the old build until it is reloaded, so these settings can be outdated
    else if (LaunchCache.buildChangedSince(inputs, buildLoadedAt)) logger.debug(s"Not saving how to launch ${target.getUri}, the build has changed")
    else launchCache.save(target.getUri, kind, settings, inputs, fingerprint)
  }

  private[bsp] def onBuildReloaded(): Unit = buildLoadedAt = System.currentTimeMillis()

  /** Asks again instead of using the handshake's answers: modules can be added since.
    * None when the build server doesn't tell, then nothing is saved. */
  private def launchInputs(server: BuildServer, target: BuildTargetIdentifier): Option[LaunchInputs] = {
    def await[T](response: CompletableFuture[T]): T = response.get(5, TimeUnit.SECONDS)
    try {
      val targets = BspConnection.targetsById(await(server.workspaceBuildTargets()))
      if (!targets.contains(target)) None
      else {
        val modules = BspConnection.withDependencies(List(target), targets)
        val ids = modules.toList.asJava
        val sources = BspConnection.extractTargetSourceDirs(await(server.buildTargetSources(new SourcesParams(ids))))
        val sourceDirs = sources.values.flatten.flatMap(BspConnection.toPath).toList.distinct
        val resources =
          if (java.lang.Boolean.TRUE == capabilities.getResourcesProvider)
            Option(await(server.buildTargetResources(new ResourcesParams(ids))).getItems).toList.flatMap(_.asScala)
              .flatMap(i => Option(i.getResources).toList.flatMap(_.asScala)).flatMap(BspConnection.toPath)
          else Nil
        val baseDirs = modules.toList.flatMap(targets.get).flatMap(t => Option(t.getBaseDirectory)).flatMap(BspConnection.toPath)
        val buildDirs = foldersUpToRoot(sourceDirs ++ baseDirs).toList
        Option.when(sourceDirs.nonEmpty)(LaunchInputs(
          modules = modules.map(_.getUri).toList.sorted,
          // deder reports no resources, and a missing folder can be added later
          dirs = (sourceDirs ++ resources ++ sourceDirs.filter(d => d != spec.workingDir && d.startsWith(spec.workingDir)).map(_ / os.up / "resources")).distinct,
          buildDirs = (spec.workingDir :: buildDirs).distinct,
          buildTrees = BuildFiles.trees(spec.workingDir),
          outputDirs = classDirectoryByTarget.values.toList.distinct,
          buildServer = spec.content.argv
        ))
      }
    } catch {
      case e: Exception =>
        logger.debug(s"Cannot tell what ${target.getUri} is made from: ${e.getMessage}")
        None
    }
  }

  private def toLaunchSettings(item: JvmEnvironmentItem): LaunchSettings = {
    // without a JDK from the build, use the one running this server
    val javaHome = targetsById.get(item.getTarget).flatMap(BspConnection.javaHomeOf)
      .getOrElse(os.Path(System.getProperty("java.home")))
    LaunchSettings(
      javaExecutable = (javaHome / "bin" / (if (scala.util.Properties.isWin) "java.exe" else "java")).toString,
      classpath = Option(item.getClasspath).toList.flatMap(_.asScala).flatMap(BspConnection.toPath),
      jvmOptions = Option(item.getJvmOptions).toList.flatMap(_.asScala),
      workingDirectory = Option(item.getWorkingDirectory).flatMap(BspConnection.toPath).getOrElse(spec.workingDir),
      environment = Option(item.getEnvironmentVariables).map(_.asScala.toMap).getOrElse(Map.empty)
    )
  }

  def shutdown(): Unit = {
    spawnLock.lock()
    try {
      closed = true
      alive = false
      spawning = false
      pendingCompileTargetIds.clear()
      pendingCompileUris.clear()
      pendingCompileTargets.clear()
      compileExecutor.shutdownNow()
      buildExecutor.shutdownNow()
      tryGracefulShutdown()
      killTree()
      // process/buildServer are dead — drop the references
      process = None
      buildServer = None
    } finally {
      spawnLock.unlock()
    }
  }

  private def spawnAndHandshake(): Unit = {
    refreshRequested.set(false)
    buildFilesChangedAtStart = false
    onBuildReloaded()
    val result = spawnFn()
    process = Some(result.process)
    buildServer = Some(result.buildServer)
    capabilities = result.capabilities
    // Seed from the deps persisted in this connection's data.json (previous sessions)
    dependencySourcesByTarget = loadPersistedDependencySources()
    applyBuild(result.build, keepKnown = false)
  }

  /** @param keepKnown a target that is still there keeps what the server did not answer this time */
  private def applyBuild(build: BuildDescription, keepKnown: Boolean): Unit = {
    val targets = BspConnection.targetsById(build.targets)
    def updated[T](known: Map[BuildTargetIdentifier, T], fresh: Map[BuildTargetIdentifier, T]): Map[BuildTargetIdentifier, T] =
      if (keepKnown) known.filter((tid, _) => targets.contains(tid)) ++ fresh else fresh
    sourceRootDirByTarget = updated(sourceRootDirByTarget, BspConnection.sourceRootDirByTarget(build.scalacOptions, build.javacOptions, spec.workingDir))
    sourceDirsByTarget = updated(sourceDirsByTarget, BspConnection.extractTargetSourceDirs(build.sources))
    classDirectoryByTarget = updated(classDirectoryByTarget, BspConnection.extractTargetClassDir(build.scalacOptions, build.javacOptions))
    semanticdbDirByTarget = updated(semanticdbDirByTarget,
      BspConnection.extractTargetSemanticdbDir(build.scalacOptions, build.javacOptions, classDirectoryByTarget))
    // Servers intermittently return empty DependencySourcesResult, which must never wipe known deps.
    val freshDeps = BspConnection.extractTargetDependencySources(build.dependencySources)
    val knownDeps = if (keepKnown) dependencySourcesByTarget.filter((tid, _) => targets.contains(tid)) else dependencySourcesByTarget
    dependencySourcesByTarget = BspConnection.mergeDeps(knownDeps, freshDeps)
    scalaVersionByTarget = updated(scalaVersionByTarget, BspConnection.extractScalaVersions(build.targets))
    scalacOptionsByTarget = updated(scalacOptionsByTarget, BspConnection.scalacOptionsByTarget(build.scalacOptions))
    targetsById = targets
  }

  private def drainPendingCompiles(): Unit = {
    val uris = pendingCompileUris.asScala.toList.filter(pendingCompileUris.remove)
    if (uris.nonEmpty && alive) scheduleCompiles(uris.flatMap(selectTargets).distinct)
    if (pendingCompileTargetIds.isEmpty) return
    val targetIds = {
      val list = new java.util.ArrayList(pendingCompileTargetIds)
      pendingCompileTargetIds.clear()
      list.asScala.toList
    }
    compileTargets(targetIds)
  }

  private def onAfterCompile(targetIds: List[BuildTargetIdentifier]): Unit = {
    val roots = for {
      tid <- targetIds
      semDir <- semanticdbDirByTarget.get(tid)
      srcRoot = sourceRootDirByTarget.getOrElse(tid, spec.workspaceRoot)
    } yield SemanticdbDirs(srcRoot, semDir)
    if (roots.nonEmpty) {
      logger.info(s"Compile done → forwarding ${roots.size} semanticdb root(s) to index: ${roots.map(r => r.semanticdbDir.toString).mkString(", ")}")
      events.onAfterCompile(roots)
    }
    // Persist BSP metadata for faster startup next time
    writeTargetData()
  }

  /** Fires the dependency-source hook once per connection (after handshake).
    * Per-target map — the receiver registers targets lazily and indexes nothing eagerly. */
  private def notifyDependencySources(): Unit = {
    if (dependencySourcesByTarget.nonEmpty) events.onDependencySources(dependencySourcesByTarget)
  }

  /** Dependency source jars for the BSP target owning `uri` (source-root match,
    * no RPC — safe to call synchronously from LSP request handlers). Empty when
    * the connection isn't alive yet (caller falls back to data.json warm data)
    * or when no target owns the uri — a file outside every source root has NO
    * authoritative dependency set, and we never guess. */
  def dependencySourcesFor(uri: String): List[os.Path] = {
    if (!alive) return Nil
    val tids = BspConnection.targetIdsForUri(uri, sourceDirsByTarget)
    tids.flatMap(tid => dependencySourcesByTarget.getOrElse(tid, Nil)).distinct
  }

  /** Presentation-compiler inputs for the source-owning BSP target. This is
    * intentionally live-only: a warmed SemanticDB index can serve navigation,
    * but an interactive compiler requires the active build target's exact
    * Scala version and classpath. */
  def scalaPresentationTargetFor(uri: String): Option[ScalaPresentationTarget] = {
    if (!alive) return None
    BspConnection.targetIdsForUri(uri, sourceDirsByTarget).iterator.flatMap(presentationTarget).nextOption
  }

  private def presentationTarget(tid: BuildTargetIdentifier): Option[ScalaPresentationTarget] =
    for {
      scalaVersion <- scalaVersionByTarget.get(tid)
      item <- scalacOptionsByTarget.get(tid)
    } yield ScalaPresentationTarget(
      id = tid.getUri,
      scalaVersion = scalaVersion,
      classpath = BspConnection.classpathOf(item),
      options = Option(item.getOptions).toList.flatMap(_.asScala),
      sourcePaths = sourceDirsByTarget.getOrElse(tid, Nil).flatMap(BspConnection.toPath),
      dependencySources = dependencySourcesByTarget.getOrElse(tid, Nil)
    )

  def state: BuildServerState =
    if (alive) BuildServerState.Connected
    else if (spawning) BuildServerState.Starting
    else if (stopped) BuildServerState.Stopped
    else connectFailure.fold(BuildServerState.NotRunning)(BuildServerState.Failed(_))

  /** Starts the build server, after stopping it if it runs. Throws when it does not start. */
  def restart(): Unit = {
    spawnLock.lock() // also waits for a start in progress
    try {
      killTree()
      alive = false
      forgetRunningCompiles()
      stopped = false
    } finally { spawnLock.unlock() }
    ensureConnected()
  }

  /** Stops the build server until [[restart]]. */
  def stop(): Unit = {
    spawnLock.lock() // also waits for a start in progress
    try {
      stopped = true
      alive = false
      connectFailure = None
      pendingCompileTargetIds.clear()
      pendingCompileUris.clear()
      pendingCompileTargets.clear()
      tryGracefulShutdown()
      killTree()
    } finally { spawnLock.unlock() }
  }

  /** The modules of a connected build server; no RPC. */
  def moduleStatuses: List[ModuleStatus] =
    if (!alive) Nil
    else targetsById.toList.map { (tid, target) =>
      ModuleStatus(
        name = displayNameOf(tid).getOrElse(tid.getUri),
        languages = Option(target.getLanguageIds).toList.flatMap(_.asScala),
        scalaVersion = scalaVersionByTarget.get(tid),
        presentationTarget = presentationTarget(tid),
        hasSemanticdb = semanticdbDirByTarget.get(tid).exists(dir => os.isDir(dir / "META-INF" / "semanticdb"))
      )
    }.sortBy(_.name)

  /** Writes .basamake/bsp/<name>_<hash>/data.json with target metadata
    * (source dirs + semanticdb dirs) for fast WorkspaceIndex startup.
    * Defensive: a target missing from scalacOptions (common before its first
    * compile) falls back to defaults instead of throwing away persistence. */
  private def writeTargetData(): Unit = {
    writeLock.lock() // compiles and main class answers finish on different threads
    try {
      val dirName = BspConnectionSpec.dirName(spec)
      val dataDir = spec.workspaceRoot / ".basamake" / "bsp" / dirName
      os.makeDir.all(dataDir)
      val targetInfos = (sourceDirsByTarget.keySet ++ semanticdbDirByTarget.keySet ++ dependencySourcesByTarget.keySet).toList
        .map { tid =>
          BspTargetInfo(
            id = tid.getUri,
            sourceRootDir = sourceRootDirByTarget.getOrElse(tid, spec.workspaceRoot),
            semanticdbDir = semanticdbDirByTarget.getOrElse(tid, classDirectoryByTarget.getOrElse(tid, spec.workspaceRoot)),
            dependencySources = dependencySourcesByTarget.getOrElse(tid, Nil).map(_.toString),
            sourceDirs = sourceDirsByTarget.getOrElse(tid, Nil),
            displayName = displayNameOf(tid),
            mainClasses = mainClassesByTarget.getOrDefault(tid, Nil),
            testSuites = testSuitesByTarget.getOrDefault(tid, Nil)
          )
        }
      val bspFileRel = try spec.path.relativeTo(spec.workspaceRoot).toString
        catch { case _: Exception => spec.path.toString }
      val data = BspTargetData(bspFile = bspFileRel, targets = targetInfos)
      // via a temp file: a crash or a concurrent reader must not see half of it
      val tmp = dataDir / "data.json.tmp"
      os.write.over(tmp, ba.sake.tupson.toJson(data))
      os.move(tmp, dataDir / "data.json", replaceExisting = true, atomicMove = true)
      logger.debug(s"Wrote BSP target data to $dataDir")
    } catch {
      case e: Exception => logger.warn(s"Failed to write BSP target data: ${e.getMessage}")
    } finally { writeLock.unlock() }
  }

  /** Dependency sources persisted in this connection's own data.json (previous
    * sessions). Seeds the handshake merge so an intermittently-empty
    * DependencySourcesResult can never wipe deps we already know. */
  private def loadPersistedDependencySources(): Map[BuildTargetIdentifier, List[os.Path]] = {
    try {
      val dirName = BspConnectionSpec.dirName(spec)
      val dataFile = spec.workspaceRoot / ".basamake" / "bsp" / dirName / "data.json"
      if (!os.exists(dataFile)) return Map.empty
      val data = os.read(dataFile).parseJson[BspTargetData]
      data.targets.flatMap { t =>
        val deps = t.dependencySources.flatMap(s => try Some(os.Path(s)) catch { case _: Exception => None })
        if (deps.nonEmpty) Some(new BuildTargetIdentifier(t.id) -> deps) else None
      }.toMap
    } catch {
      case e: Exception =>
        logger.debug(s"Failed to load persisted dependency sources: ${e.getMessage}")
        Map.empty
    }
  }

  // ---- changes of the build ----

  def compilesOnChange: Boolean = autoCompile

  /** Whether `path` defines the build of this connection. */
  def isBuildFile(path: os.Path): Boolean = {
    val baseDirs = targetsById.values.flatMap(t => Option(t.getBaseDirectory)).flatMap(BspConnection.toPath)
    val sourceDirs = sourceDirsByTarget.values.flatten.flatMap(BspConnection.toPath)
    BuildFiles.isBuildFile(path, spec.workingDir, foldersUpToRoot(baseDirs ++ sourceDirs).toSet)
  }

  private def foldersUpToRoot(dirs: Iterable[os.Path]): Iterable[os.Path] =
    dirs.flatMap(dir => Iterator.iterate(dir)(_ / os.up).takeWhile(_.startsWith(spec.workingDir)))

  /** Files of the build changed on disk. Only matters to servers like sbt, which use the old build until
    * they are asked to reload it, and never send `buildTarget/didChange`. */
  def onBuildFilesChanged(): Unit = {
    // it may have read the old files already
    if (spawning) buildFilesChangedAtStart = true
    if (alive && !closed && !stopped) {
      val canReload = java.lang.Boolean.TRUE == capabilities.getCanReload
      val tellsChanges = java.lang.Boolean.TRUE == capabilities.getBuildTargetChangedProvider
      if (canReload && !tellsChanges) events.onReloadNeeded(spec)
    }
  }

  /** The build server says that its build changed. Does not block: this is called on the thread that
    * reads its answers. */
  def onBuildChanged(): Unit = {
    onBuildReloaded()
    if (refreshRequested.compareAndSet(false, true) && alive) scheduleRefresh()
  }

  private def scheduleRefresh(): Unit =
    onBuildExecutor(debounceMs) {
      if (alive && refreshRequested.getAndSet(false)) {
        try refreshBuild()
        catch { case e: Exception => logger.warn(s"Failed to refresh the build of ${spec.content.name}: ${e.getMessage}") }
      }
    }

  /** Asks the build server to load the build again, then reads the result. Does not block. */
  def reloadBuild(): Unit = onBuildExecutor(0) {
    buildServer.filter(_ => alive).foreach { server =>
      val startedAt = System.currentTimeMillis() // an edit during the reload is newer than the loaded build
      events.onReloadStarted(spec)
      val error = try {
        awaitWhileAlive(server.workspaceReload())
        buildLoadedAt = startedAt
        refreshRequested.set(false)
        refreshBuild()
        None
      } catch {
        case e: Exception =>
          logger.warn(s"Failed to reload the build of ${spec.content.name}", e)
          val cause = BspConnection.unwrap(e)
          Some(Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName))
      }
      events.onReloadFinished(spec, error)
      // their errors can be due to the old build
      if (error.isEmpty) scheduleCompiles(compiledTargets.asScala.toList.filter(targetsById.contains))
    }
  }

  private def onBuildExecutor(delayMs: Long)(body: => Unit): Unit =
    try buildExecutor.schedule((() => body): Runnable, delayMs, TimeUnit.MILLISECONDS)
    catch { case _: RejectedExecutionException => () } // shutting down

  /** Pending requests are never completed when the process dies. */
  private def awaitWhileAlive[T](response: CompletableFuture[T]): T = {
    val exited = process.map(_.onExit()).getOrElse(new CompletableFuture[java.lang.Process]())
    CompletableFuture.anyOf(response, exited).get(spec.handshakeTimeoutSec, TimeUnit.SECONDS)
    if (response.isDone) response.get()
    else throw new java.io.IOException("the build server exited")
  }

  /** Reads the modules, their sources, dependencies and compiler options again. */
  private[bsp] def refreshBuild(): Unit = buildServer.filter(_ => alive).foreach { server =>
    // not under the lock, so that a restart does not have to wait for a busy server
    val build = BspHandshake.fetchBuild(server, [T] => (response: CompletableFuture[T]) => awaitWhileAlive(response))((_, _) => ())
    val previousDeps = dependencySourcesByTarget
    spawnLock.lock()
    val applied = try {
      // servers without a valid build can answer with no targets
      val usable = alive && buildServer.contains(server) && !build.targets.getTargets.isEmpty
      if (usable) applyBuild(build, keepKnown = true)
      usable
    } finally { spawnLock.unlock() }
    if (applied) {
      logger.info(s"Refreshed the build of ${spec.content.name}: ${targetsById.size} target(s)")
      if (dependencySourcesByTarget != previousDeps) notifyDependencySources()
      events.onBuildRefreshed(spec)
      onAfterCompile(semanticdbDirByTarget.keySet.toList)
    }
  }

  private def killTree(): Unit = {
    process.foreach(p => if (p.isAlive) killTreeFn(p))
    forgetRunningCompiles()
  }

  private def tryGracefulShutdown(): Unit =
    buildServer.foreach { bs =>
      try {
        bs.buildShutdown().get(ShutdownTimeoutSec, TimeUnit.SECONDS)
        bs.onBuildExit()
      } catch { case _: Exception => () }
    }

  private def hasBestEffortFlag(targetIds: List[BuildTargetIdentifier]): Boolean =
    try buildServer match {
      case Some(scalaServer: ScalaBuildServer) =>
        val result = scalaServer.buildTargetScalacOptions(new ScalacOptionsParams(targetIds.asJava))
          .get(2, TimeUnit.SECONDS)
        Option(result.getItems).toList.flatMap(_.asScala).exists { item =>
          ScalacOptionsUtils.hasBestEffortFlag(Option(item.getOptions).toList.flatMap(_.asScala))
        }
      case _ => false
    } catch { case _: Exception => false }

  private def selectTargets(uri: String): List[BuildTargetIdentifier] = {
    // 1. inverseSources (cached unsupported flag)
    val inverse = tryInverseSources(uri)
    if (inverse.nonEmpty) return inverse
    // 2. source-root match
    val rootMatches = BspConnection.targetIdsForUri(uri, sourceDirsByTarget)
    if (rootMatches.nonEmpty) rootMatches
    // 3. all targets (last resort)
    else if (sourceDirsByTarget.keys.nonEmpty) sourceDirsByTarget.keys.toList
    else Nil
  }

  /** Empty when the build server does not say that it supports the request: some servers
    * never answer unsupported requests, so each one would wait for the timeout. */
  private def tryInverseSources(uri: String): List[BuildTargetIdentifier] = {
    val supported = java.lang.Boolean.TRUE == capabilities.getInverseSourcesProvider
    if (buildServer.isEmpty || inverseSourcesUnsupported || !supported) return Nil
    try {
      val result = buildServer.get.buildTargetInverseSources(
        new InverseSourcesParams(new TextDocumentIdentifier(uri))
      ).get(2, TimeUnit.SECONDS)
      result.getTargets.asScala.toList
    } catch {
      case e: Exception =>
        // any other failure, like the timeout of a busy server, can be temporary
        if (BspConnection.isMethodNotFound(e)) {
          inverseSourcesUnsupported = true
          logger.debug(s"buildTargetInverseSources not supported by ${spec.content.name}, will skip")
        } else if (BspConnection.isStreamClosed(e)) {
          logger.debug(s"buildTargetInverseSources stream closed for $uri — process likely died")
        } else {
          logger.debug(s"buildTargetInverseSources failed for $uri, matching by source folders: $e")
        }
        Nil
    }
  }
}

object BspConnection {
  /** Production factory. The spawn closure captures only `events` and the spec
    * — no instance self-reference, no wrapper (connection-scoped events carry
    * the connection id themselves). */
  def apply(spec: BspConnectionSpec, events: BspEvents): BspConnection =
    new BspConnection(
      spec,
      () => BspHandshake.execute(spec, events, BspConnectionId(spec.path.toString)),
      p => ProcessUtils.terminateProcessTree(p),
      events,
      debounceMs = 500
    )

  /** Merge fresh dependency sources into old. A fresh EMPTY list never replaces an
    * existing non-empty one (servers intermittently return empty results — known
    * deps stay authoritative); fresh non-empty lists win. */
  private[bsp] def mergeDeps(
      oldDeps: Map[BuildTargetIdentifier, List[os.Path]],
      freshDeps: Map[BuildTargetIdentifier, List[os.Path]]
  ): Map[BuildTargetIdentifier, List[os.Path]] =
    freshDeps.foldLeft(oldDeps) { case (acc, (tid, paths)) =>
      if (paths.nonEmpty) acc.updated(tid, paths) else acc
    }

  /** True when the exception (possibly ExecutionException-wrapped from future.get)
    * indicates the BSP stream is closed — i.e. a real error, not a busy server. */
  private def isStreamClosed(e: Throwable): Boolean =
    org.eclipse.lsp4j.jsonrpc.JsonRpcException.indicatesStreamClosed(unwrap(e))

  private def isMethodNotFound(e: Throwable): Boolean = unwrap(e) match {
    case ree: org.eclipse.lsp4j.jsonrpc.ResponseErrorException =>
      ree.getResponseError.getCode == org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode.MethodNotFound.getValue
    case _ => false
  }

  /** The failure itself, which `future.get` wraps. */
  private def unwrap(e: Throwable): Throwable = e match {
    case ee: java.util.concurrent.ExecutionException if ee.getCause != null => ee.getCause
    case other => other
  }

  /** Per-target source root for SemanticDB URI resolution.
    * Chain: explicit `-sourceroot` flag → BSP working dir (the .bsp file's parent —
    * the project base for sbt, which does NOT pass `-sourceroot` at all).
    * Callers fall back to the workspace root for targets missing from the map.
    * Never falls back to os.pwd: the LSP process cwd is unrelated to the build layout. */
  private[bsp] def sourceRootDirByTarget(
      opts: ScalacOptionsResult,
      workingDir: os.Path
  ): Map[BuildTargetIdentifier, os.Path] = {
    Option(opts.getItems).toList.flatMap(_.asScala).map { item =>
      val target = item.getTarget
      val fromFlag = ScalacOptionsUtils.sourceRootDir(Option(item.getOptions).toList.flatMap(_.asScala))
      target -> fromFlag.getOrElse(workingDir)
    }.toMap
  }

  private[bsp] def sourceRootDirByTarget(
      scalacOpts: ScalacOptionsResult,
      javacOpts: JavacOptionsResult,
      workingDir: os.Path
  ): Map[BuildTargetIdentifier, os.Path] = {
    val javaRoots = Option(javacOpts.getItems).toList.flatMap(_.asScala).map { item =>
      val fromFlag = ScalacOptionsUtils.javacSourceRootDir(Option(item.getOptions).toList.flatMap(_.asScala))
      item.getTarget -> fromFlag.getOrElse(workingDir)
    }.toMap
    javaRoots ++ sourceRootDirByTarget(scalacOpts, workingDir)
  }

  private def extractTargetSourceDirs(sources: SourcesResult): Map[BuildTargetIdentifier, List[String]] = {
    def ensureTrailingSlash(uri: String): String = if (uri.endsWith("/")) uri else s"$uri/"
    def parentDirUri(uri: String): String = {
      val noTrail = if (uri.endsWith("/")) uri.stripSuffix("/") else uri
      val idx = noTrail.lastIndexOf('/')
      if (idx > 0) ensureTrailingSlash(noTrail.substring(0, idx))
      else ensureTrailingSlash(noTrail)
    }
    sources.getItems.asScala.toList.map { item =>
      val allDirs = Option(item.getSources).map(_.asScala.toList).getOrElse(Nil)
        .filterNot(_.getGenerated)
        .map {
          case si if si.getKind == SourceItemKind.DIRECTORY => ensureTrailingSlash(si.getUri)
          case si if si.getKind == SourceItemKind.FILE      => parentDirUri(si.getUri)
        }
        .distinct
      // Keep only top-level dirs (drop subdirs of other dirs in the list)
      val topLevel = allDirs.filterNot(d => allDirs.exists(other => other != d && d.startsWith(other)))
      item.getTarget -> topLevel
    }.toMap
  }

  private def extractTargetClassDir(opts: ScalacOptionsResult): Map[BuildTargetIdentifier, os.Path] = {
    Option(opts.getItems).toList.flatMap(_.asScala).map { item =>
      val path = os.Path(URI.create(item.getClassDirectory))
      item.getTarget -> path
    }.toMap
  }

  private def extractTargetClassDir(
      scalacOpts: ScalacOptionsResult,
      javacOpts: JavacOptionsResult
  ): Map[BuildTargetIdentifier, os.Path] = {
    val javaClassDirs = Option(javacOpts.getItems).toList.flatMap(_.asScala).map { item =>
      item.getTarget -> os.Path(URI.create(item.getClassDirectory))
    }.toMap
    javaClassDirs ++ extractTargetClassDir(scalacOpts)
  }

  private def extractTargetSemanticdbDir(opts: ScalacOptionsResult, classDirectoryByTarget: Map[BuildTargetIdentifier, os.Path]): Map[BuildTargetIdentifier, os.Path] = {
    Option(opts.getItems).toList.flatMap(_.asScala).map { item =>
      val target = item.getTarget
      val path = ScalacOptionsUtils.semanticdbTargetPath(Option(item.getOptions).toList.flatMap(_.asScala))
      val fallback = classDirectoryByTarget(target) // fall back to class directory if no explicit semanticdb-target
      target -> path.getOrElse(fallback)
    }.toMap
  }

  private def extractTargetSemanticdbDir(
      scalacOpts: ScalacOptionsResult,
      javacOpts: JavacOptionsResult,
      classDirectoryByTarget: Map[BuildTargetIdentifier, os.Path]
  ): Map[BuildTargetIdentifier, os.Path] = {
    val javaSemanticdbDirs = Option(javacOpts.getItems).toList.flatMap(_.asScala).map { item =>
      val target = item.getTarget
      val path = ScalacOptionsUtils.javacSemanticdbTargetPath(Option(item.getOptions).toList.flatMap(_.asScala))
      target -> path.getOrElse(classDirectoryByTarget(target))
    }.toMap
    javaSemanticdbDirs ++ extractTargetSemanticdbDir(scalacOpts, classDirectoryByTarget)
  }

  /** target → dependency source jars (absolute paths), from the handshake
    * DependencySourcesResult. Lenient: non-file URIs / unparseable entries are skipped. */
  private[bsp] def extractTargetDependencySources(result: DependencySourcesResult): Map[BuildTargetIdentifier, List[os.Path]] = {
    Option(result.getItems).toList.flatMap(_.asScala).map { item =>
      val paths = Option(item.getSources).toList.flatMap(_.asScala).flatMap(BspConnection.toSourcePath)
      item.getTarget -> paths
    }.toMap
  }

  /** Converts a dependency-source URI (possibly a `jar:` URI) to an absolute path. */
  private def toSourcePath(uri: String): Option[os.Path] = {
    try {
      val cleaned = if (uri.startsWith("jar:")) uri.stripPrefix("jar:") else uri
      val noEntry = cleaned.takeWhile(_ != '!') // drop any "!/entry" suffix
      Some(os.Path(URI.create(noEntry)))
    } catch {
      case _: Exception => None
    }
  }

  private[bsp] def toPath(value: String): Option[os.Path] = {
    try {
      val uri = URI.create(value)
      if (uri.getScheme == null) Some(os.Path(value)) else Some(os.Path(uri))
    } catch {
      case _: Exception => None
    }
  }

  private[bsp] def classpathOf(item: ScalacOptionsItem): List[os.Path] =
    Option(item.getClasspath).toList.flatMap(_.asScala).flatMap(toPath)

  private[bsp] def scalacOptionsByTarget(result: ScalacOptionsResult): Map[BuildTargetIdentifier, ScalacOptionsItem] =
    Option(result.getItems).toList.flatMap(_.asScala).map(item => item.getTarget -> item).toMap

  /** BSP embeds ScalaBuildTarget in BuildTarget.data when dataKind is "scala".
    * bsp4j intentionally decodes its untyped `data` field as a JsonElement, so
    * extract just the stable `scalaVersion` field from that wire representation. */
  private[bsp] def extractScalaVersions(result: WorkspaceBuildTargetsResult): Map[BuildTargetIdentifier, String] =
    Option(result.getTargets).toList.flatMap(_.asScala).flatMap { target =>
      target.getData match {
        case data: JsonElement if target.getDataKind == "scala" && data.isJsonObject =>
          Option(data.getAsJsonObject.get("scalaVersion"))
            .filter(element => !element.isJsonNull)
            .map(_.getAsString)
            .filter(_.nonEmpty)
            .map(target.getId -> _)
        case _ => None
      }
    }.toMap

  private def targetsById(result: WorkspaceBuildTargetsResult): Map[BuildTargetIdentifier, BuildTarget] =
    Option(result.getTargets).toList.flatMap(_.asScala).map(t => t.getId -> t).toMap

  /** `targetIds` and everything they depend on. */
  private def withDependencies(targetIds: List[BuildTargetIdentifier], targets: Map[BuildTargetIdentifier, BuildTarget]): Set[BuildTargetIdentifier] = {
    @scala.annotation.tailrec
    def loop(remaining: List[BuildTargetIdentifier], found: Set[BuildTargetIdentifier]): Set[BuildTargetIdentifier] = remaining match {
      case Nil => found
      case tid :: rest if found(tid) => loop(rest, found)
      case tid :: rest => loop(targets.get(tid).flatMap(t => Option(t.getDependencies)).toList.flatMap(_.asScala) ::: rest, found + tid)
    }
    loop(targetIds, Set.empty)
  }

  private def dataOf(target: BuildTarget): Option[com.google.gson.JsonObject] =
    target.getData match {
      case data: JsonElement if data.isJsonObject => Some(data.getAsJsonObject)
      case _ => None
    }

  /** False for Scala.js and Scala Native targets. */
  private[bsp] def canTest(target: BuildTarget): Boolean =
    Option(target.getCapabilities).exists(c => java.lang.Boolean.TRUE == c.getCanTest)

  private[bsp] def isJvmTarget(target: BuildTarget): Boolean =
    dataOf(target).flatMap(data => Option(data.get("platform"))).filter(_.isJsonPrimitive)
      .forall(_.getAsInt == ScalaPlatform.JVM.getValue)

  /** JDK of a target: Scala targets nest it in `jvmBuildTarget`, Java targets have it directly. */
  private[bsp] def javaHomeOf(target: BuildTarget): Option[os.Path] =
    dataOf(target).flatMap { data =>
      val jvm = Option(data.get("jvmBuildTarget")).filter(_.isJsonObject).map(_.getAsJsonObject).getOrElse(data)
      Option(jvm.get("javaHome")).filter(_.isJsonPrimitive).map(_.getAsString)
    }.flatMap(toPath).filter(home => os.isDir(home / "bin"))

  private def targetIdsForUri(
      uri: String, targetToSourceRoots: Map[BuildTargetIdentifier, List[String]]
  ): List[BuildTargetIdentifier] = {
    def inSourceRoot(u: String, root: String): Boolean = {
      val nu = UriUtils.normalizeUri(u)
      val nr = UriUtils.normalizeUri(root)
      if (nr.endsWith("/")) nu.startsWith(nr)
      else nu == nr || nu.startsWith(s"$nr/")
    }
    targetToSourceRoots.toList.collect {
      case (tid, roots) if roots.exists(inSourceRoot(uri, _)) => tid
    }
  }
}
