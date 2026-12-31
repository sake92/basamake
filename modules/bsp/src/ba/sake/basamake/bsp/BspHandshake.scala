package ba.sake.basamake.bsp

import java.util.concurrent.CompletableFuture
import scala.jdk.CollectionConverters.*
import com.typesafe.scalalogging.StrictLogging
import ch.epfl.scala.bsp4j.*
import ba.sake.basamake.util.ProcessUtils

/** Union of BuildServer's language extensions. lsp4j discovers all
  * @JsonRequest methods from the parent interfaces on one proxy. */
trait BasamakeBspServer extends BuildServer, ScalaBuildServer, JavaBuildServer, JvmBuildServer

final case class HandshakeResult(
    process: java.lang.Process,
    buildServer: BuildServer,
    sources: SourcesResult,
    dependencySources: DependencySourcesResult,
    scalacOptions: ScalacOptionsResult,
    javacOptions: JavacOptionsResult = new JavacOptionsResult(java.util.Collections.emptyList()),
    targets: WorkspaceBuildTargetsResult = new WorkspaceBuildTargetsResult(java.util.Collections.emptyList()),
    capabilities: BuildServerCapabilities = new BuildServerCapabilities()
) {
  def build: BuildDescription = BuildDescription(targets, sources, dependencySources, scalacOptions, javacOptions)
}

/** The build server's answers about the modules of the build. */
final case class BuildDescription(
    targets: WorkspaceBuildTargetsResult,
    sources: SourcesResult,
    dependencySources: DependencySourcesResult,
    scalacOptions: ScalacOptionsResult,
    javacOptions: JavacOptionsResult
)

/** What is known early in the handshake, enough to ask for main classes. */
final case class HandshakeSources(
    buildServer: BuildServer & ScalaBuildServer,
    sources: SourcesResult,
    targets: WorkspaceBuildTargetsResult,
    capabilities: BuildServerCapabilities
)

/** The build server process ended before it answered the handshake. */
final class BuildServerExitedException(exitCode: Int, stderrTail: String, stderrLog: os.Path)
    extends RuntimeException(
      s"build server exited with code $exitCode before connecting (see $stderrLog)" +
        (if (stderrTail.isEmpty) "" else s": $stderrTail")
    )

object BspHandshake extends StrictLogging {

  /** Spawn a BSP process, create a JSON-RPC proxy implementing both BuildServer and
    * ScalaBuildServer, run the full handshake (initialize → sources → dependency
    * sources → scalacOptions), and return the result. On failure the process is
    * killed before the exception propagates. */
  def execute(
      bspFile: BspConnectionSpec,
      events: BspEvents,
      connId: BspConnectionId
  ): HandshakeResult = {
    val timeoutSec = bspFile.handshakeTimeoutSec
    val pb = new java.lang.ProcessBuilder(bspFile.content.argv*)
    pb.directory(bspFile.workingDir.toIO)
    val dirName = BspConnectionSpec.dirName(bspFile)
    val logDir = bspFile.workspaceRoot / ".basamake" / "bsp" / dirName
    os.makeDir.all(logDir)
    val stderrLog = logDir / "stderr.log"
    val stderrStart = if (os.exists(stderrLog)) os.size(stderrLog) else 0L // the log is kept across starts
    pb.redirectError(java.lang.ProcessBuilder.Redirect.appendTo(stderrLog.toIO))

    val process = pb.start()
    logger.info(s"BSP process spawned for ${bspFile.path} (pid ${process.pid()})")

    // lsp4j never completes pending requests when the process dies, so without this
    // a build server that crashes at startup would block until the timeout.
    val exited = process.onExit()
    def await[T](response: java.util.concurrent.CompletableFuture[T]): T = {
      java.util.concurrent.CompletableFuture.anyOf(response, exited)
        .get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
      if (response.isDone) response.get()
      else throw exitedException()
    }
    def exitedException() =
      new BuildServerExitedException(process.exitValue(), stderrTail(stderrLog, stderrStart), stderrLog)

    // Brief pause: give the BSP process time to start its internal server
    // (e.g. deder-bsp starts a background Deder server, needs a moment).
    Thread.sleep(200)

    try {
      val buildClient = BasamakeBuildClient(events, connId)

      val launcher =
        new org.eclipse.lsp4j.jsonrpc.Launcher.Builder[BasamakeBspServer]()
          .setRemoteInterface(classOf[BasamakeBspServer])
          .setLocalService(buildClient)
          .setInput(process.getInputStream)
          .setOutput(process.getOutputStream)
          .create()
      val remoteProxy = launcher.getRemoteProxy
      launcher.startListening()
      logger.info(s"BSP launcher started for ${bspFile.path}.")

      // Handshake sequence
      val caps = new BuildClientCapabilities(List("scala", "java").asJava)
      val initParams = new InitializeBuildParams(
        "basamake",
        "0.1.0",
        "2.1.0",
        bspFile.workingDir.toNIO.toUri.toString,
        caps
      )

      logger.debug("Sending buildInitialize...")
      val capabilities = Option(await(remoteProxy.buildInitialize(initParams)).getCapabilities)
        .getOrElse(new BuildServerCapabilities())
      logger.debug("buildInitialize OK")

      remoteProxy.onBuildInitialized()
      logger.debug("onBuildInitialized sent")

      // Only after all these requests are sent: a receiver may ask for a compile, and
      // servers that answer in order (sbt) would delay the handshake.
      val build = fetchBuild(remoteProxy, [T] => (response: CompletableFuture[T]) => await(response)) { (targets, sources) =>
        events.onHandshakeSources(HandshakeSources(remoteProxy, sources, targets, capabilities), connId)
      }
      HandshakeResult(process, remoteProxy, build.sources, build.dependencySources, build.scalacOptions, build.javacOptions,
        build.targets, capabilities)
    } catch {
      case failure: Exception =>
        // a request to a process that is already gone fails with "Stream closed", which says nothing
        val e = failure match {
          case _: BuildServerExitedException => failure
          case _ if isIOFailure(failure) && process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) =>
            val exited = exitedException()
            exited.addSuppressed(failure)
            exited
          case _ => failure
        }
        val signaled = ProcessUtils.terminateProcessTree(process)
        logger.warn(s"Handshake failed, killed process ${process.pid()} (signaled $signaled nodes)", e)
        val bspFileRel = try bspFile.path.relativeTo(bspFile.workspaceRoot).toString
          catch { case _: Exception => bspFile.path.toString }
        throw new RuntimeException(BspHandshake.describeHandshakeFailure(e, timeoutSec, logDir, bspFileRel), e)
    }
  }

  /** Asks for everything we need to know about the build. Also used after the build has changed.
    *
    * @param onSources called when all requests are sent, and the targets and sources are known */
  private[bsp] def fetchBuild(server: BuildServer, await: [T] => CompletableFuture[T] => T)(
      onSources: (WorkspaceBuildTargetsResult, SourcesResult) => Unit
  ): BuildDescription = {
    logger.debug("Requesting workspaceBuildTargets...")
    val targetsResult = await(server.workspaceBuildTargets())
    val targetIds = targetsResult.getTargets.asScala.map(_.getId).toList
    // sbt's Scala-only BSP does not answer javacOptions, even with MethodNotFound.
    // Query each language extension only for targets advertising that language.
    def targetsFor(language: String): List[BuildTargetIdentifier] =
      targetsResult.getTargets.asScala.filter(t => Option(t.getLanguageIds).exists(_.contains(language))).map(_.getId).toList
    val scalaTargets = targetsFor("scala")
    val javaTargets = targetsFor("java")
    logger.debug(s"Found ${targetIds.size} build targets: ${targetIds.map(_.getUri).mkString(", ")}")

    logger.debug("Requesting sources, dependency sources and compiler options...")
    val sourcesFuture = server.buildTargetSources(new SourcesParams(targetIds.asJava))
    val depSourcesFuture = server.buildTargetDependencySources(new DependencySourcesParams(targetIds.asJava))
    // Language-specific options have the SemanticDB target dirs. Either
    // extension can be unsupported; source-only indexing remains available.
    val scalacOptionsFuture = server match {
      case s: ScalaBuildServer if scalaTargets.nonEmpty => Some(s.buildTargetScalacOptions(new ScalacOptionsParams(scalaTargets.asJava)))
      case _ => None
    }
    val javacOptionsFuture = server match {
      case s: JavaBuildServer if javaTargets.nonEmpty => Some(s.buildTargetJavacOptions(new JavacOptionsParams(javaTargets.asJava)))
      case _ => None
    }
    def optional[T](name: String, response: Option[CompletableFuture[T]], empty: T): T =
      try response.map(await(_)).getOrElse(empty)
      catch {
        case e: BuildServerExitedException => throw e
        case e: InterruptedException => throw e
        case e: Exception =>
          logger.debug(s"$name failed (${e.getMessage}), continuing without it")
          empty
      }

    val sourcesResult = await(sourcesFuture)
    logger.debug("buildTargetSources OK")
    onSources(targetsResult, sourcesResult)
    val dependencySourcesResult = await(depSourcesFuture)
    logger.debug("buildTargetDependencySources OK")
    val scalacOptions = optional("buildTargetScalacOptions", scalacOptionsFuture, new ScalacOptionsResult(java.util.Collections.emptyList()))
    val javacOptions = optional("buildTargetJavacOptions", javacOptionsFuture, new JavacOptionsResult(java.util.Collections.emptyList()))
    logger.debug("Compiler options OK")
    BuildDescription(targetsResult, sourcesResult, dependencySourcesResult, scalacOptions, javacOptions)
  }

  private def isIOFailure(e: Throwable): Boolean =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(20).exists(_.isInstanceOf[java.io.IOException])

  /** The last lines a build server wrote to its stderr log since `start` (bytes). Without
    * stack frames, which would push out the exception they belong to. */
  private def stderrTail(log: os.Path, start: Long): String = {
    try {
      val size = os.size(log)
      val from = math.max(start, size - 64 * 1024)
      os.read(log, offset = from, count = (size - from).toInt)
        .linesIterator.filterNot(l => l.isBlank || StackFrame.matches(l)).toList.takeRight(5).mkString("\n")
    } catch {
      case _: Exception => ""
    }
  }

  private val StackFrame = """\s+(at .+\(.*\)|\.\.\. \d+ (more|common frames omitted))\s*""".r

  /** Human-readable handshake failure. Timeouts get a descriptive message pointing
    * at the build server's stderr log and the config override — a bare
    * TimeoutException has a null message which would otherwise surface as
    * "Failed to connect to X: null". */
  private[bsp] def describeHandshakeFailure(e: Exception, timeoutSec: Long, logDir: os.Path, bspFileRel: String): String = {
    val isTimeout = e match {
      case _: java.util.concurrent.TimeoutException => true
      case ee: java.util.concurrent.ExecutionException =>
        ee.getCause.isInstanceOf[java.util.concurrent.TimeoutException]
      case _ => false
    }
    if (isTimeout)
      s"BSP handshake timed out after ${timeoutSec}s — the build server is slow to start " +
        s"(see ${logDir / "stderr.log"}). Increase the timeout in .basamake/config.json, " +
        s"""e.g. {"bspOverrides": [{"bspFile": "$bspFileRel", "handshakeTimeoutSec": 300}]}"""
    else
      Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
  }
}
