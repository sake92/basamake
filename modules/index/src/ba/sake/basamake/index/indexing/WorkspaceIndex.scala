package ba.sake.basamake.index.indexing

import java.util.concurrent.{CountDownLatch, Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters.*
import scala.util.boundary, boundary.break
import com.typesafe.scalalogging.StrictLogging
import scala.meta.internal.semanticdb.Range
import ba.sake.basamake.index.*
import ba.sake.basamake.index.scalasrc.{ScalaDefinitionsExtractor, ScalaParseUtils, ScalaReferencesResolver}
import ba.sake.basamake.index.javasrc.{JavaDefinitionsExtractor, JavaReferencesResolver}

/** A mention of a symbol in the file that was asked about. */
case class UsageInFile(range: Range, isDefinition: Boolean)

class WorkspaceIndex(workspacePath: os.Path, symbolTable: SymbolTable, depsTable: Option[IndexedSymbolTable] = None, ignorePatterns: Vector[String] = Vector.empty, progressListener: IndexingProgressListener = IndexingProgressListener.noop, debugSymbolTableDump: Boolean = false, slowFallbackThresholdMs: Option[Long] = None) extends StrictLogging {

  // One map for ALL workspace sources (keyed by path): the keySet IS the live
  // source list (no separate knownSources), semanticdbPath is the pairing,
  // occurrences/locals are the open-file data. ConcurrentHashMap so queries
  // never block on BSP-compile invalidations (no synchronized).
  private val sourceState = new WorkspaceSourceState
  private val inheritanceIndex = new InheritanceIndex

  // debug dumps: index_sources.txt synchronous (cheap — tests rely on it being
  // fresh after invalidate); symbol_table.txt deferred to a throttled background
  // flusher (the ~13MB serialize must never run on the BSP event thread)
  private val debugDumps = new DebugDumpWriter(workspacePath, sourceState.sources, symbolTable, debugSymbolTableDump)

  /** True while a BSP-compile invalidation is tearing down + rebuilding the
    * symbol table — gotoDefinitions retries once in this window (see below). */
  @volatile private var invalidating = false
  private val invalidationLock = new java.util.concurrent.locks.ReentrantLock()

  /** Set when initialize is interrupted mid-fallback — records the startup
    * failure instead of silently continuing with partial data. */
  private val startupFailed = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Immutable snapshot of the startup semanticdb roots, published BEFORE broad
    * Pass A begins. onDidOpen's direct single-source pairing reads it while
    * initialize is still walking roots concurrently. Replaced only at the start
    * of a new initialization run. */
  @volatile private var activeRoots: List[SemanticdbDirs] = Nil

  // ── test seams ────────────────────────────────────────────────
  /** Grouped test seams. Concurrency-ordering assertions (holding initialize
    * mid-flight, bounding Pass B workers) cannot go through the public API, so
    * they live in this single documented object. Hooks are set by tests only;
    * counters and the phase log exist solely for test assertions (production
    * merely records into them and calls the hooks). The one production read is
    * `fallbackWorkerCount` — the Pass B pool size, defaulted by
    * [[WorkspaceIndex.DefaultFallbackWorkerCount]] and shrunk by tests. */
  final class TestHooks {
    private[index] val semanticdbIndexCount = new java.util.concurrent.atomic.AtomicLong(0)
    private[index] val bufferRefreshCount = new java.util.concurrent.atomic.AtomicLong(0)
    private[index] val directPairCount = new java.util.concurrent.atomic.AtomicLong(0)
    private[index] def indexedSemanticdbFiles: Long = semanticdbIndexCount.get()
    private[index] def bufferRefreshCountValue: Long = bufferRefreshCount.get()
    private[index] def directPairCountValue: Long = directPairCount.get()

    /** Called right after the startup roots snapshot is published and before
      * broad Pass A begins. Tests block here to hold bulk initialization while
      * exercising onDidOpen's direct single-source pairing. */
    private[index] var afterRootsPublishedHook: () => Unit = () => ()
    /** Called at the start of each Pass B fallback job. Tests block here to
      * observe the bound on simultaneously-running fallback jobs. */
    private[index] var fallbackJobHook: os.Path => Unit = _ => ()
    /** Number of CPU-bound Pass B worker threads (tests shrink it; production
      * default: [[WorkspaceIndex.DefaultFallbackWorkerCount]]). */
    private[index] var fallbackWorkerCount: Int = WorkspaceIndex.DefaultFallbackWorkerCount

    private[index] val phaseEvents = new java.util.concurrent.CopyOnWriteArrayList[String]()
    private[index] def phaseEventLog: List[String] = phaseEvents.asScala.toList

    private[index] def setInvalidating(v: Boolean): Unit = WorkspaceIndex.this.invalidating = v
    private[index] def didStartupFail: Boolean = WorkspaceIndex.this.startupFailed.get()
    private[index] def symbolTableDumpDirty: Boolean = debugDumps.isDirty
    private[index] def flushSymbolTableDump(): Unit = debugDumps.flush()
  }
  private[index] val testHooks: TestHooks = new TestHooks
  private def recordPhaseEvent(event: String): Unit = testHooks.phaseEvents.add(event)

  private def elapsedMs(fromNanos: Long): Long = (System.nanoTime() - fromNanos) / 1_000_000L

  // gitignore engine — built once at construction, used by the walk AND by the
  // entry-point guards below. Replaced wholesale on .gitignore changes (volatile
  // so concurrent guard calls never see a half-mutated engine).
  @volatile private var ignoreEngine = new GitIgnoreEngine(workspacePath, ignorePatterns)

  /** Table the resolvers see for ONE file: workspace symbols + dep symbols
    * scoped to the file's candidates. Workspace files get JDK-scoped candidates
    * (`candidatesForPath` returns Nil for workspace files — the JDK is the
    * implicit candidate in `IndexedSymbolTable.get`). Dep files get
    * target-scoped candidates (owning jar first, then the union of containing
    * targets' classpaths — see IndexedSymbolTable.candidatesForPath). */
  private def resolverTableFor(path: os.Path, scan: Option[WorkspaceIndex.ClosedFilesScan] = None): SymbolTable = depsTable match {
    case Some(deps) =>
      val candidates = deps.candidatesForPath(path)
      def depSymbol(symbol: String) = scan match {
        case Some(s) => s.depSymbol(symbol)(deps.get(symbol, candidates))
        case None    => deps.get(symbol, candidates)
      }
      new SymbolTable {
        override def get(symbol: String) = symbolTable.get(symbol).orElse(depSymbol(symbol))
        override def byPath(p: os.Path) = symbolTable.byPath(p)
        override def add(sd: SymbolDefinition) = symbolTable.add(sd)
        override def removeByPath(p: os.Path) = symbolTable.removeByPath(p)
        override def all = symbolTable.all
        override def symbolsIn(pkgOwner: String, name: String) = symbolTable.symbolsIn(pkgOwner, name)
        override def hasPackage(pkgOwner: String) = symbolTable.hasPackage(pkgOwner)
      }
    case None => symbolTable
  }

  /** Re-read `.gitignore` rules — called by BspManager on .gitignore change events. */
  def reloadIgnores(): Unit = ignoreEngine = new GitIgnoreEngine(workspacePath, ignorePatterns)

  /** True for paths that must never enter the index: gitignored paths INSIDE the
    * workspace (e.g. `.worktrees/`, `node_modules/`) or under an always-skip dir.
    * Paths OUTSIDE the workspace (deps/JDK sources opened via goto-def) are never
    * blocked — GitIgnoreEngine treats everything outside its root as ignored. */
  private def isIgnoredWorkspacePath(p: os.Path): Boolean = {
    if !p.startsWith(workspacePath) then return false
    var cur = p
    // the root's own name doesn't count: a workspace may be called `out`
    while cur != workspacePath do {
      if GitIgnoreEngine.alwaysSkipDirNames.contains(cur.last) then return true
      cur = cur / os.up
    }
    ignoreEngine.isIgnored(p, isDir = os.isDir(p))
  }

  private def withPathLock[T](path: os.Path)(body: => T): T = sourceState.withPathLock(path)(body)
  /** Wait for a just-opened file's first parse, then make sure its occurrences
    * reflect the current workspace definitions. */
  private def awaitBufferReady(path: os.Path): Unit =
    if (!isIgnoredWorkspacePath(path)) { // never indexed — nothing to wait for
      sourceState.awaitBufferReady(path)
      refreshIfOutdated(path)
    }

  private def refreshIfOutdated(path: os.Path): Unit = {
    val seen = sourceState.bufferVersions.get(path)
    if (seen != null && seen.longValue() != sourceState.definitionsVersion.get()) refreshOpenBuffer(path)
  }

  private def definitionsChanged(): Unit = sourceState.definitionsVersion.incrementAndGet()
  private def awaitAllBuffersReady(): Unit = sourceState.awaitAllBuffersReady()

  // ── initialize ──────────────────────────────────────────────
  def initialize(roots: List[SemanticdbDirs]): Unit = {
    logger.info(s"Initializing workspace index at $workspacePath")
    val tInitStart = System.nanoTime()

    val (scalaFiles, sbtFiles, javaFiles) = discoverAndSeedSources()

    // Publish the immutable startup-roots snapshot BEFORE broad Pass A — onDidOpen
    // direct pairing reads it while initialize is still walking roots concurrently.
    activeRoots = roots
    recordPhaseEvent("roots-published")
    testHooks.afterRootsPublishedHook()

    val total = (scalaFiles.size + sbtFiles.size + javaFiles.size).toLong
    def report(d: Long, msg: String): Unit =
      progressListener.onProgress(IndexingPhase.Workspace, d.min(total), total, msg)
    report(0L, "scanning workspace")

    // Pass A: semanticdb DEFINITION occurrences from BSP-provided roots.
    val pairedA = if (roots.nonEmpty) indexSemanticdbRoots(roots, report) else 0L

    // Pass B: source-AST extraction for files WITHOUT semanticdb.
    val passBFiles = (scalaFiles ++ sbtFiles).filter(p => sourceState.sources.get(p).semanticdbPath.isEmpty) ++
      javaFiles.filter(p => sourceState.sources.get(p).semanticdbPath.isEmpty)
    if (!runFallbackPass(passBFiles, pairedA, report)) return

    report(pairedA + passBFiles.size.toLong, s"Indexed $total files")
    definitionsChanged()
    // Async initialize: files may be opened while indexing runs — restore their
    // buffer state (occurrences/locals), preferring semanticdb now that pairing
    // is done.
    catchUpOpenBuffers()

    val pairedFinal = sourceState.sources.values().asScala.count(_.semanticdbPath.isDefined)
    logger.info(s"Workspace indexing finished: ${elapsedMs(tInitStart)}ms total, semanticdb-paired=$pairedFinal, fallback-extracted=${passBFiles.size}")
    recordPhaseEvent("init-done")
    debugDumps.writeDebugDump()
  }

  /** Walk the workspace for scala/sc/sbt/java sources and (re)seed the source map.
    * Returns the discovered files grouped by extension. */
  private def discoverAndSeedSources(): (Vector[os.Path], Vector[os.Path], Vector[os.Path]) = {
    val relevantExtensions = WorkspaceIndex.SourceExtensions
    def skip(p: os.Path): Boolean =
      if os.isDir(p) then GitIgnoreEngine.alwaysSkipDirNames.contains(p.last) || ignoreEngine.isIgnored(p, isDir = true)
      else if os.isFile(p) then !relevantExtensions.contains(p.ext) || ignoreEngine.isIgnored(p, isDir = false)
      else true

    val tDiscoveryStart = System.nanoTime()
    val sources = os.walk(workspacePath, skip = skip)
    val fileGroups = sources.groupBy(_.ext)
    val scalaFiles = (fileGroups.getOrElse("scala", Vector.empty) ++ fileGroups.getOrElse("sc", Vector.empty)).toVector
    val sbtFiles = fileGroups.getOrElse("sbt", Vector.empty).toVector
    val javaFiles = fileGroups.getOrElse("java", Vector.empty).toVector
    logger.info(s"Found files: scala=${scalaFiles.size}, sbt=${sbtFiles.size}, java=${javaFiles.size} (${elapsedMs(tDiscoveryStart)}ms)")

    sourceState.sources.clear()
    sourceState.semanticdbStamps.clear()
    inheritanceIndex.clear()
    // a file opened between the walk and the clear must not be dropped
    sourceState.openFiles.forEach(p => sourceState.sources.putIfAbsent(p, SourceData.empty))
    val allFiles = scalaFiles.toSet ++ sbtFiles.toSet ++ javaFiles.toSet
    allFiles.foreach(p => sourceState.sources.put(p, SourceData.empty))
    (scalaFiles, sbtFiles, javaFiles)
  }

  /** Pass A: index semanticdb DEFINITION occurrences from BSP-provided
    * (sourceRootDir, semanticdbDir) pairs into symbolTable, pair with sources.
    * No workspace-wide .semanticdb walk — only explicit dirs from data.json /
    * BSP compile. Returns the number of paired sources. */
  private def indexSemanticdbRoots(roots: List[SemanticdbDirs], report: (Long, String) => Unit): Long = {
    logger.info(s"Indexing semanticdb from ${roots.size} target root(s)")
    val tPassAStart = System.nanoTime()
    var pairedTotal = 0L
    var defsTotal = 0
    for (root <- roots if os.exists(root.semanticdbDir) && os.exists(root.sourceRootDir)) {
      val semDir = root.semanticdbDir
      val srcRoot = root.sourceRootDir
      if (ignoreEngine.isInsideNestedRepo(srcRoot)) {
        logger.warn(s"Skipping semanticdb root inside nested git repo: $srcRoot")
      } else {
        val res = SemanticdbIndexing.indexSemanticdbDir(semDir, srcRoot, workspacePath, symbolTable)
        val (accepted, rejected) = res.pairs.partition((src, _) => !ignoreEngine.isInsideNestedRepo(src))
        rejected.keySet.foreach { src =>
          logger.debug(s"Source inside nested git repo, skipping semanticdb pair: $src")
          symbolTable.removeByPath(src)
          inheritanceIndex.remove(src)
        }
        accepted.foreach { case (src, semPath) =>
          setSemanticdbPath(src, semPath)
          replaceInheritance(src, semPath)
        }
        pairedTotal += accepted.size
        defsTotal += res.definitionsIndexed
        report(pairedTotal, s"semanticdb ${accepted.size} files")
        logger.info(s"Indexed ${accepted.size} semanticdb-paired source files from ${semDir}")
      }
    }
    val paired = sourceState.sources.values().asScala.count(_.semanticdbPath.isDefined)
    logger.info(s"Total semanticdb-paired source files: $paired")
    logger.info(s"Semanticdb Pass A done: ${elapsedMs(tPassAStart)}ms, roots=${roots.size}, paired=$pairedTotal, definitionsIndexed=$defsTotal")
    recordPhaseEvent("pass-a-done")
    pairedTotal
  }

  /** Pass B: extract definitions from files WITHOUT semanticdb on a short-lived,
    * NAMED, BOUNDED platform-thread executor. NEVER one virtual thread per file:
    * virtual threads do not create CPU capacity and flood the shared scheduler,
    * starving the BSP task. Returns false when interrupted (startup aborted). */
  private def runFallbackPass(
      passBFiles: Vector[os.Path],
      baseDone: Long,
      report: (Long, String) => Unit
  ): Boolean = {
    val passBDone = new AtomicLong(0L)
    val passBOk = new AtomicLong(0L)
    val passBFail = new AtomicLong(0L)
    val tPassBStart = System.nanoTime()
    val workerCount = testHooks.fallbackWorkerCount
    val latch = new CountDownLatch(passBFiles.length)
    /** Serializes Pass B increment+emit: the counter claim and the listener
      * call must be one atomic unit, or concurrent workers can emit done=2
      * after done=3 and the progress consumer sees the counter regress. */
    val passBProgressLock = new Object
    val executor = Executors.newFixedThreadPool(workerCount, new ThreadFactory {
      private val threadSeq = new java.util.concurrent.atomic.AtomicLong(0)
      override def newThread(r: Runnable): Thread = {
        val t = new Thread(r, s"basamake-fallback-${threadSeq.incrementAndGet()}")
        t.setDaemon(true)
        t
      }
    })
    try {
      passBFiles.foreach { path =>
        executor.execute(() => {
          try {
            testHooks.fallbackJobHook(path)
            val tJobStart = System.nanoTime()
            logger.debug(s"Extracting definitions from $path")
            val is = os.read.inputStream(path)
            try extractDefinitions(path, is)
            finally is.close()
            passBOk.incrementAndGet()
            // opt-in DEBUG diagnostics: only when the user sets a threshold in
            // config (never on the default INFO path, never per-file at INFO)
            slowFallbackThresholdMs.foreach { thr =>
              val jobMs = elapsedMs(tJobStart)
              if jobMs > thr then
                logger.debug(s"Slow fallback extraction: $path (parser=${path.ext}, ${jobMs}ms)")
            }
          } catch {
            case e: Exception =>
              passBFail.incrementAndGet()
              logger.warn(s"Failed to extract $path: ${e.getMessage}")
          } finally {
            passBProgressLock.synchronized {
              val n = baseDone + passBDone.incrementAndGet()
              report(n, path.last)
            }
            latch.countDown()
          }
        })
      }
      try latch.await()
      catch {
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          startupFailed.set(true)
          logger.error("Interrupted while waiting for fallback extraction to finish — startup aborted")
          return false
      }
    } finally {
      executor.shutdown()
    }
    logger.info(s"Fallback Pass B done: ${elapsedMs(tPassBStart)}ms, files=${passBFiles.size}, workers=$workerCount, ok=${passBOk.get()}, failed=${passBFail.get()}")
    recordPhaseEvent(s"pass-b-done:files=${passBFiles.size}:workers=$workerCount:ok=${passBOk.get()}:failed=${passBFail.get()}")
    true
  }

  /** Restore buffer state for files opened during async initialize — the map
    * reseed only preserved their PRESENCE. Prefers semanticdb occurrences now
    * that pairing is done. */
  private def catchUpOpenBuffers(): Unit = {
    val tCatchUpStart = System.nanoTime()
    val openBefore = sourceState.openFiles.size
    sourceState.openFiles.forEach(p => refreshOpenBuffer(p))
    logger.info(s"Open-buffer catch-up: ${elapsedMs(tCatchUpStart)}ms, refreshed=$openBefore")
    recordPhaseEvent("catch-up-done")
  }

  // ── onDidOpen/Change/Save/Close ──────────────────────────────
  def onDidOpen(path: os.Path): Unit = {
    if isIgnoredWorkspacePath(path) then return
    sourceState.openFiles.add(path)
    sourceState.sources.putIfAbsent(path, SourceData.empty)
    // Dependency/JDK sources live outside the workspace and therefore never
    // pass through startup extraction. Add their declarations when opened so
    // hover works at definition sites as well as at references.
    if !path.startsWith(workspacePath) then {
      symbolTable.removeByPath(path)
      withSourceStream(path)(is => extractDefinitions(path, is))
    }
    // Direct single-source semanticdb pairing against the startup root snapshot:
    // one candidate file read+parse (NOT the broad root walk). Without it, an
    // opened file waits behind ALL fallback jobs for its semanticdb occurrences.
    if (sourceState.sources.get(path).semanticdbPath.isEmpty) pairSourceDirectly(path)
    // a success parses SemanticDB occurrences, a miss uses existing source parsing
    refreshOpenBuffer(path)
  }

  /** Try to pair ONE opened source with its cached `.semanticdb` file, using the
    * conventional candidate path under each known startup root. Synchronous and
    * small by design (single file read+parse) — deliberately no separate task.
    * Stores the pairing atomically via `setSemanticdbPath`; definition insertion
    * is idempotent under the SymbolTable's key-replacement semantics, so racing
    * with broad Pass A is harmless (whichever path wins stores a valid pairing,
    * and neither path calls removeByPath during initial pairing). */
  private def pairSourceDirectly(path: os.Path): Unit = {
    val t0 = System.nanoTime()
    boundary {
      for (root <- activeRoots) {
        if os.exists(root.sourceRootDir) && os.exists(root.semanticdbDir) && !ignoreEngine.isInsideNestedRepo(root.sourceRootDir) then {
          SemanticdbIndexing.pairSourceFromRoot(path, root.sourceRootDir, root.semanticdbDir, workspacePath, symbolTable) match {
            case Some(semPath) =>
              setSemanticdbPath(path, semPath)
              replaceInheritance(path, semPath)
              testHooks.directPairCount.incrementAndGet()
              recordPhaseEvent(s"direct-pair:$path")
              logger.info(s"Direct semanticdb pairing: $path <- $semPath (${elapsedMs(t0)}ms)")
              break()
            case None => ()
          }
        }
      }
    }
  }

  def onDidChange(path: os.Path): Unit = {
    if isIgnoredWorkspacePath(path) then return
    sourceState.openFiles.add(path)
    // Occurrences only depend on DISK content — skip the re-parse while the
    // disk file is unchanged (typing = no refresh; the old code re-parsed the
    // whole file's semanticdb occurrences on EVERY keystroke, serializing the
    // single lsp4j message thread).
    if (sourceState.diskStamps.get(path) != diskStampOf(path)) refreshOpenBuffer(path)
  }

  def onDidSave(path: os.Path): Unit = withPathLock(path) {
    if !isIgnoredWorkspacePath(path) then {
      sourceState.openFiles.add(path)
      reindexSource(path)
      refreshOpenBuffer(path)
    }
  }

  /** Re-read the definitions of one source after it changed on disk. */
  private def reindexSource(path: os.Path): Unit = withPathLock(path) {
    sourceState.sources.putIfAbsent(path, SourceData.empty)
    val stamp = diskStampOf(path)
    sourceState.sources.get(path).semanticdbPath match {
      case Some(semPath) =>
        try {
          val defs = SemanticdbIndexing.parseDefinitions(semPath, path)
          symbolTable.removeByPath(path)
          defs.foreach(symbolTable.add)
          replaceInheritance(path, semPath)
        } catch { case e: Exception => logger.warn(s"Failed to reindex $path from $semPath: ${e.getMessage}") }
      case None =>
        if (WorkspaceIndex.SourceExtensions(path.ext)) {
          inheritanceIndex.remove(path)
          replaceDefinitions(path)
        }
    }
    sourceState.definitionStamps.put(path, stamp)
    definitionsChanged()
  }

  /** Swap in the source's parsed definitions. On a syntax error (mid-edit save)
    * the previous definitions stay, updated with whatever could be parsed. */
  private def replaceDefinitions(path: os.Path): Unit = {
    val fresh = new InMemorySymbolTable
    withSourceStream(path)(is => extractDefinitions(path, is, fresh)).foreach { parsed =>
      if (parsed) symbolTable.removeByPath(path)
      fresh.all.foreach(symbolTable.add)
    }
  }

  def onDidClose(path: os.Path): Unit = withPathLock(path) {
    // A closed tab keeps its workspace-level state (semanticdbPath); only the
    // open-file occurrences/locals are emptied.
    sourceState.openFiles.remove(path)
    // a reopen must wait for its own parse instead of reading the emptied state
    sourceState.diskStamps.remove(path)
    sourceState.bufferVersions.remove(path)
    sourceState.sources.computeIfPresent(path, (_, sd) => sd.copy(occurrences = Vector.empty, locals = Vector.empty))
  }

  /** Files removed from disk (watcher delete events, rename old paths).
    * Purges ALL state for them — buffer state and workspace-level state
    * (semanticdb pairing + SymbolTable definitions). */
  def onFilesDeleted(paths: Set[os.Path]): Unit = {
    paths.foreach { path =>
      sourceState.remove(path)
      symbolTable.removeByPath(path)
      inheritanceIndex.remove(path)
    }
    definitionsChanged()
    debugDumps.refresh()
  }

  /** New source files on disk (watcher create events, rename new paths).
    * Indexed from source; semanticdb pairing arrives with the next compile
    * (invalidate), which may never happen when compiling is up to the user.
    * Gitignored paths are dropped — they must never enter the source list. */
  def onFilesCreated(paths: Set[os.Path]): Unit = {
    val accepted = paths.filterNot(isIgnoredWorkspacePath)
    if (accepted.isEmpty) return
    accepted.foreach(p => sourceState.sources.putIfAbsent(p, SourceData.empty))
    onFilesChanged(accepted)
    debugDumps.refresh()
  }

  /** Sources changed on disk outside the editor (git checkout, formatter, sed).
    * Files already indexed at their current content are skipped, so the watcher
    * event that follows an editor save is free. */
  def onFilesChanged(paths: Set[os.Path]): Unit =
    paths.foreach { path =>
      if (os.isFile(path) && !isIgnoredWorkspacePath(path) && sourceState.definitionStamps.get(path) != diskStampOf(path)) {
        reindexSource(path)
        refreshOpenBuffer(path) // no-op for closed files
      }
    }

  // ── invalidate (BSP compile callback) ────────────────────────

  /** Refresh changed SemanticDB output after BSP or external compilation.
    * Missing output drops its pairing and restores source-based indexing. */
  def invalidate(roots: List[SemanticdbDirs]): Unit = {
    if (roots.isEmpty) return
    logger.info(s"Invalidating workspace index (${roots.size} semanticdb root(s))")
    invalidationLock.lock()
    invalidating = true
    try {
      sourceState.sources.asScala.toList.foreach { case (src, data) =>
        data.semanticdbPath.filter(sem => roots.exists(r => sem.startsWith(r.semanticdbDir)) && !os.isFile(sem)).foreach { sem =>
          withPathLock(src) {
            sourceState.semanticdbStamps.remove(sem)
            sourceState.sources.computeIfPresent(src, (_, current) => current.copy(semanticdbPath = None))
            symbolTable.removeByPath(src)
            inheritanceIndex.remove(src)
            if (os.isFile(src) && !isIgnoredWorkspacePath(src)) {
              withSourceStream(src)(is => extractDefinitions(src, is))
              refreshOpenBuffer(src)
            } else sourceState.remove(src)
          }
        }
      }
      for (root <- roots if os.exists(root.sourceRootDir) && os.exists(root.semanticdbDir) && !ignoreEngine.isInsideNestedRepo(root.sourceRootDir)) {
        val srcRoot = root.sourceRootDir
        val semDir = root.semanticdbDir
        // ponytail: scan affected output roots; switch to per-file refresh if large builds make this costly.
        val semFiles = os.walk(semDir).filter(_.ext == "semanticdb").toList
        var paired = 0
        for (semPath <- semFiles) {
          // skip files unchanged since their last successful index — a compile
          // rewrites ALL semanticdb files, but only the changed ones matter
          if (sourceState.semanticdbStamps.get(semPath) != diskStampOf(semPath)) {
            if (indexSemanticdbFile(semPath, srcRoot)) paired += 1
          }
        }
        logger.info(s"Invalidated $paired/${semFiles.size} semanticdb files from $semDir")
      }
    } finally {
      definitionsChanged()
      invalidating = false
      invalidationLock.unlock()
    }
    debugDumps.refresh()
  }

  /** Index a single .semanticdb file: parse definitions, pair with source via direct
    * sourceRoot / uri resolution (+ ancestor-climbing fallback), update SymbolTable.
    * @return true if the file was paired with a source */
  private def indexSemanticdbFile(semPath: os.Path, sourceRoot: os.Path): Boolean = {
    try {
      // A writer may replace the output while we parse. Record the stamp from
      // BEFORE the read so a later event cannot mistake that replacement for
      // the bytes we just indexed.
      val stamp = diskStampOf(semPath)
      val docs = scala.meta.internal.semanticdb.TextDocuments.parseFrom(os.read.bytes(semPath))
      var paired = false
      for (doc <- docs.documents.toVector if doc.uri.nonEmpty) {
        SemanticdbIndexing.resolveSourcePath(semPath, doc.uri, sourceRoot, workspacePath) match {
          case Some(src) if !ignoreEngine.isInsideNestedRepo(src) => withPathLock(src) {
            setSemanticdbPath(src, semPath)
            symbolTable.removeByPath(src)
            SemanticdbIndexing.parseDefinitions(semPath, src).foreach(symbolTable.add)
            replaceInheritance(src, semPath)
            if (sourceState.openFiles.contains(src)) refreshOpenBuffer(src)
            paired = true
          }
          case Some(src) =>
            logger.debug(s"Source inside nested git repo, skipping semanticdb pair: $src")
          case None =>
            logger.warn(s"No source match for $semPath (uri=${doc.uri}, sourceRoot=$sourceRoot)")
        }
      }
      // only record the stamp after a successful parse — a transient failure
      // stays un-stamped and is retried on the next invalidate
      sourceState.semanticdbStamps.put(semPath, stamp)
      testHooks.semanticdbIndexCount.incrementAndGet()
      paired
    } catch {
      case e: Exception => logger.warn(s"Failed to index $semPath: ${e.getMessage}"); false
    }
  }

  private def setSemanticdbPath(src: os.Path, semPath: os.Path): Unit =
    sourceState.sources.compute(src, (_, old) => {
      val current = if (old == null) SourceData.empty else old
      current.copy(semanticdbPath = Some(semPath))
    })

  private def replaceInheritance(sourcePath: os.Path, semPath: os.Path): Unit = {
    try inheritanceIndex.replace(sourcePath, SemanticdbIndexing.parseInheritanceEdges(semPath))
    catch { case e: Exception => logger.warn(s"Failed to parse inheritance metadata from $semPath: ${e.getMessage}") }
  }

  // ── queries ─────────────────────────────────────────────────
  def findSymbolsAt(path: os.Path, line: Int, char: Int): Vector[String] = {
    awaitBufferReady(path)
    withPathLock(path) {
      val result = Vector.newBuilder[String]

      val data = sourceState.sources.get(path)
      // Probe ref occurrences (refs only — defs live in SymbolTable / open-file locals)
      val occs = if (data == null) Vector.empty else data.occurrences
      val enclosingRefs = occs.filter(o => isInsideRange(line, char, o.range))
      if (enclosingRefs.nonEmpty) {
        val minLen = enclosingRefs.map(o => rangeLength(o.range)).min
        result ++= enclosingRefs.filter(o => rangeLength(o.range) == minLen).map(_.symbol)
      }

      // Probe local defs (locals have exact range info for cursor-on-def-site)
      val localDefs = if (data == null) Vector.empty else data.locals
      val enclosingLocals = localDefs.filter(ld => isInsideRange(line, char, ld.range))
      result ++= enclosingLocals.map(_.symbol)

      // Probe global defs via SymbolTable for this file
      val globalDefs = symbolTable.byPath(path)
      val enclosingGlobals = globalDefs.filter(sd => isInsideRange(line, char, sd.range))
      result ++= enclosingGlobals.map(_.symbol)

      result.result().filter(_.nonEmpty).distinct // "" = unresolved ref
    }
  }

  /** Definitions of the symbol under the cursor. On a definition the answer is that
    * definition itself: editors like VS Code then show its references instead. */
  def gotoDefinitions(path: os.Path, line: Int, char: Int, depCandidates: List[os.Path] = Nil): Vector[SymbolDefinition] = {
    // An in-flight invalidation tears down + rebuilds the symbol table per file
    // on the BSP thread; a lookup landing in that window can transiently return
    // empty. Retry briefly (only when refs were found but resolution came up
    // empty — a cursor on a def site must NOT trigger the wait).
    var result = resolveDefinitions(path, line, char, depCandidates)
    var attempts = 0
    while (result.contains(Vector.empty) && invalidating && attempts < 20) {
      Thread.sleep(50)
      result = resolveDefinitions(path, line, char, depCandidates)
      attempts += 1
    }
    result.filter(_.nonEmpty).getOrElse(definitionAt(path, line, char).toVector)
  }

  /** The innermost definition whose name is at the position. */
  private def definitionAt(path: os.Path, line: Int, char: Int): Option[SymbolDefinition] = withPathLock(path) {
    val locals = Option(sourceState.sources.get(path)).toVector.flatMap(_.locals)
    (locals ++ symbolTable.byPath(path))
      .filter(d => isInsideRange(line, char, d.range))
      .minByOption(d => rangeLength(d.range))
  }

  /** One-shot resolution: None = no refs under the cursor (def site), Some =
    * resolution outcome (possibly empty — symbol not found yet). */
  private def resolveDefinitions(path: os.Path, line: Int, char: Int, depCandidates: List[os.Path]): Option[Vector[SymbolDefinition]] = {
    awaitBufferReady(path)
    withPathLock(path) {
      val data = sourceState.sources.get(path)
      // All occurrences are references (defs live in SymbolTable / open-file locals).
      val references = if (data == null) Vector.empty else data.occurrences
      val localDefs = if (data == null) Vector.empty else data.locals
      val localDefinitionsMap = localDefs.map(ld => ld.symbol -> ld).toMap

      val referencesUnderCursor = references.filter(o => isInsideRange(line, char, o.range))
      if (referencesUnderCursor.isEmpty) None
      else {
        val local = referencesUnderCursor.flatMap(o => localDefinitionsMap.get(o.symbol))
        val candidates =
          if (local.nonEmpty) local
          else referencesUnderCursor.flatMap(o => getSymbol(o.symbol, depCandidates))
        // Filter out the location the cursor is already on (self-filter for refs).
        // Also filter synthetic zero-range symbols (e.g. evidence params desugared
        // from context bounds have no source position and would navigate to (0,0)).
        Some(candidates.filterNot { sd =>
          val zeroRange = sd.range.startLine == 0 && sd.range.startCharacter == 0 &&
            sd.range.endLine == 0 && sd.range.endCharacter == 0
          zeroRange || (sd.path == path && isInsideRange(line, char, sd.range))
        }.distinctBy(sd => (sd.path, sd.range))) // class + companion + apply share a position
      }
    }
  }

  /** References in all workspace sources, plus open files outside the workspace.
    * Open files use their buffer state, closed ones are resolved on demand. */
  def references(path: os.Path, line: Int, char: Int, includeDeclaration: Boolean, depCandidates: List[os.Path] = Nil): Vector[SymbolDefinition] = {
    awaitBufferReady(path)
    awaitAllBuffersReady()
    // before taking this file's lock: refreshing locks the other files
    sourceState.openFiles.asScala.toList.foreach(refreshIfOutdated)
    // also outside the lock: this may parse many files
    val inClosedFiles = referencesInClosedFiles(findSymbolsAt(path, line, char).toSet.filterNot(SymbolUtils.isLocalSymbol))
    withPathLock(path) {
      val targetSymbols = findSymbolsAt(path, line, char).toSet
      if (targetSymbols.isEmpty) Vector.empty
      else {
        val results = Vector.newBuilder[SymbolDefinition]

        // Scan ref occurrences across all open files
        // `local<N>` symbols are only meaningful within their own file
        val globalSymbols = targetSymbols.filterNot(SymbolUtils.isLocalSymbol)
        for (openPath <- sourceState.openFiles.asScala) {
          val wanted = if (openPath == path) targetSymbols else globalSymbols
          val data = sourceState.sources.get(openPath)
          val occs = if (data == null) Vector.empty else data.occurrences
          results ++= matchingReferences(openPath, occs, wanted)
        }
        results ++= inClosedFiles

        // If includeDeclaration, append the def site from SymbolTable or locals
        if (includeDeclaration) {
          targetSymbols.foreach(sym => results ++= getSymbolIn(path, sym, depCandidates))
        }

        results.result().distinct
      }
    }
  }

  /** Where `path` mentions the symbol under the cursor by the same name, definitions included.
    * The name matters because a class shares its position with members such as `copy`. */
  def usagesInFile(path: os.Path, line: Int, char: Int): Vector[UsageInFile] = {
    awaitBufferReady(path)
    withPathLock(path) {
      val wanted = findSymbolsAt(path, line, char).flatMap(sameNameSymbols).toSet
      val data = sourceState.sources.get(path)
      if (wanted.isEmpty || data == null) Vector.empty
      else {
        val definitions = (data.locals ++ symbolTable.byPath(path)).filter(d => wanted(d.symbol)).map(_.range).distinct
        val references = data.occurrences.filter(o => wanted(o.symbol)).map(_.range).distinct
        val usages = (definitions.map(UsageInFile(_, isDefinition = true)) ++
          references.filterNot(definitions.contains).map(UsageInFile(_, isDefinition = false)))
          .filter(u => rangeLength(u.range) > 0) // synthetic
        val lines = withSourceStream(path)(is => new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
          .getOrElse("").split("\n", -1)
        def nameAt(r: Range): Option[String] =
          Option.when(r.startLine == r.endLine && r.startLine < lines.length)(lines(r.startLine).slice(r.startCharacter, r.endCharacter))
        val name = usages.filter(u => isInsideRange(line, char, u.range)).minByOption(u => rangeLength(u.range)).flatMap(u => nameAt(u.range))
        usages.filter(u => name.isDefined && nameAt(u.range) == name).sortBy(u => startOf(u.range))
      }
    }
  }

  /** `symbol` and those declared by the same name in the source: a class with its
    * constructor and generated companion, a case class field with its parameters,
    * a `var` with its setter. */
  private def sameNameSymbols(symbol: String): Vector[String] =
    if (SymbolUtils.isLocalSymbol(symbol)) Vector(symbol)
    else symbolTable.get(symbol).orElse(WorkspaceIndex.sourceOfGenerated(symbol).flatMap(symbolTable.get)) match {
      case Some(definition) if rangeLength(definition.range) > 0 =>
        symbol +: symbolTable.byPath(definition.path).toVector
          .filter(_.range == definition.range)
          // an explicit companion is a definition of its own
          .flatMap(d => d.symbol +: WorkspaceIndex.generatedFrom(d.symbol).filter(symbolTable.get(_).isEmpty))
      case _ => Vector(symbol)
    }

  private def matchingReferences(path: os.Path, occs: Vector[ReferenceOccurrence], wanted: Set[String]): Vector[SymbolDefinition] =
    occs.filter(o => wanted.contains(o.symbol)).map { o =>
      SymbolDefinition(o.symbol, o.symbol, SymbolUtils.isTypeSymbol(o.symbol), o.range, path)
    }

  /** Scan the workspace sources that are not open. Only files whose text mentions
    * a wanted name are resolved, on a bounded pool (parsing is CPU-bound). */
  private def referencesInClosedFiles(wanted: Set[String]): Vector[SymbolDefinition] = {
    val names = wanted.map(WorkspaceIndex.writtenName).filter(_.nonEmpty)
    if (names.isEmpty) return Vector.empty
    val closed = sourceState.sources.keySet.asScala.toVector
      .filter(p => p.startsWith(workspacePath) && !sourceState.openFiles.contains(p))
      .sorted
    val shared = Some(new WorkspaceIndex.ClosedFilesScan)
    def search(path: os.Path): Vector[SymbolDefinition] =
      try {
        val bytes = os.read.bytes(path)
        val text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
        if (!names.exists(text.contains)) Vector.empty
        else occurrencesFor(path, new java.io.ByteArrayInputStream(bytes), shared).toVector
          .flatMap((occs, _) => matchingReferences(path, occs, wanted))
      } catch {
        case e: Exception => // e.g. deleted meanwhile
          logger.debug(s"Could not search $path for references: ${e.getMessage}")
          Vector.empty
      }
    val executor = java.util.concurrent.Executors.newFixedThreadPool(WorkspaceIndex.DefaultFallbackWorkerCount)
    try closed.map(p => executor.submit(() => search(p))).flatMap(_.get())
    finally executor.shutdownNow()
  }

  /** Workspace declarations whose name matches `query`, best first. Dependency
    * sources opened in the editor are in the table too, but don't count. */
  def searchSymbols(query: String, limit: Int): Vector[FoundSymbol] =
    SymbolSearch.search(symbolTable, query, limit)(_.startsWith(workspacePath))

  /** Workspace implementations of the compiler-resolved symbol under cursor.
    * Only SemanticDB-paired workspace files contribute override edges; source
    * parsing intentionally does not guess at Scala/Java inheritance semantics. */
  def implementations(path: os.Path, line: Int, char: Int): Vector[SymbolDefinition] =
    implementationsOf(findSymbolsAt(path, line, char))
      .filterNot(d => d.path == path && isInsideRange(line, char, d.range))

  /** Definitions of `path` that have workspace implementations, with their number:
    * what [[implementations]] returns at that definition. */
  def implementationCounts(path: os.Path): Vector[(SymbolDefinition, Int)] =
    symbolTable.byPath(path).toVector
      .groupBy(_.range) // a class and its synthetic members can share a position
      .iterator
      .filter((range, _) => rangeLength(range) > 0)
      .map { (range, definitions) =>
        val others = implementationsOf(definitions.map(_.symbol)).filterNot(d => d.path == path && d.range == range)
        definitions.head -> others.size
      }
      .filter(_._2 > 0)
      .toVector

  /** Members of `path` that override something, with the symbol of the nearest
    * overridden member (possibly in a dependency). Members of `Object`/`Any`
    * don't count: a link from every `toString` is only noise. */
  def parentMembers(path: os.Path): Vector[(SymbolDefinition, String)] =
    symbolTable.byPath(path).toVector
      .filter(d => rangeLength(d.range) > 0)
      .sortBy(d => d.shortName.contains("_=")) // a var's getter and setter share a position
      .flatMap { definition =>
        inheritanceIndex.supersOf(definition.symbol)
          .find(parent => !SymbolUtils.isTypeSymbol(parent)) // types: the extends clause already links them
          .filterNot(parent => WorkspaceIndex.RootTypes.exists(parent.startsWith))
          .map(definition -> _)
      }
      .distinctBy(_._1.range)

  private def implementationsOf(symbols: Vector[String]): Vector[SymbolDefinition] =
    symbols.iterator
      .flatMap(inheritanceIndex.implementationsOf)
      .flatMap(symbolTable.get)
      .filter(d => rangeLength(d.range) > 0) // no source position
      .toVector
      .distinctBy(d => (d.path, d.range))

  // ── internal helpers ─────────────────────────────────────────

  /** Symbol lookup: workspace first, then the dep/JDK index scoped to the file's
    * BSP target candidates. With empty candidates the dep lookup is JDK-scoped
    * (see IndexedSymbolTable.get).
    * Package symbols (`pkg/` — import-prefix segments, incl. compiler-emitted
    * semanticdb occurrences) resolve to the package OBJECT (`pkg/package.`);
    * Scala-specific — Java emits no package-segment refs. */
  def getSymbol(symbol: String, depCandidates: List[os.Path]): Option[SymbolDefinition] = {
    val target = if (symbol.endsWith("/")) symbol + "package." else symbol
    symbolTable.get(target).orElse(depsTable.flatMap(_.get(target, depCandidates)))
  }

  /** Where `path` declares the main class or test suite `className` (a JVM name): an object, a
    * class, or a `@main` method, whose class is named after the method and lives
    * directly in the package. A script runs through a class that scala-cli generates, so
    * that one is at the start of the file. None when another file declares it. */
  def mainClassDefinition(path: os.Path, className: String): Option[SymbolDefinition] = {
    if (ScalaParseUtils.isScriptMainClass(path, className))
      return Some(SymbolDefinition(className, path.last, isType = false, Range(0, 0, 0, 0), path))
    val segments = className.split('.').toList
    val owner = SymbolUtils.packageOwner(segments.init)
    val encoded = segments.last
    val name = scala.reflect.NameTransformer.decode(encoded)
    val nestedClass = encoded.split('$').filter(_.nonEmpty).foldLeft(owner)(SymbolUtils.typeSymbol)
    val definitions = symbolTable.byPath(path).toVector
    def bySymbol(symbol: String) = definitions.find(_.symbol == symbol)
    def mainMethod = definitions.filter { d =>
      d.shortName == name && d.symbol.startsWith(owner) && d.symbol.endsWith(").") && {
        val nested = d.symbol.stripPrefix(owner)
        !nested.contains('/') && !nested.contains('#')
      }
    }.sortBy(d => (!d.symbol.contains("$package."), d.range.startLine)).headOption

    bySymbol(SymbolUtils.termSymbol(owner, name))
      .orElse(bySymbol(SymbolUtils.typeSymbol(owner, name)))
      .orElse(bySymbol(nestedClass))
      .orElse(mainMethod)
  }

  /** [[getSymbol]] as seen from an open file: also resolves its `local<N>` symbols. */
  def getSymbolIn(path: os.Path, symbol: String, depCandidates: List[os.Path]): Option[SymbolDefinition] =
    if (SymbolUtils.isLocalSymbol(symbol))
      Option(sourceState.sources.get(path)).flatMap(_.locals.find(_.symbol == symbol))
    else getSymbol(symbol, depCandidates)

  private def refreshOpenBuffer(path: os.Path): Unit = withPathLock(path) {
    if (sourceState.openFiles.contains(path)) {
      val version = sourceState.definitionsVersion.get()
      withSourceStream(path) { is =>
        // a syntax error keeps the last good state until the file parses again
        occurrencesFor(path, is).foreach { (occs, locals) => sourceState.sources.compute(path, (_, old) => {
          val base = if (old == null) SourceData.empty else old
          base.copy(occurrences = occs, locals = locals)
        }) }
        sourceState.bufferVersions.put(path, version)
        sourceState.diskStamps.put(path, diskStampOf(path))
        testHooks.bufferRefreshCount.incrementAndGet()
      }
    }
  }

  /** Compute open-file occurrences + locals for `path`: semanticdb when
    * available (gap-merged with source-parse at uncovered positions), full
    * source-parse on partial semanticdb or no pairing. None when neither source
    * has anything to offer (the file does not parse). A `scan` of closed files
    * skips the gap-merge for up-to-date semanticdb: it costs a parse per file. */
  private def occurrencesFor(path: os.Path, is: java.io.InputStream, scan: Option[WorkspaceIndex.ClosedFilesScan] = None): Option[(Vector[ReferenceOccurrence], Vector[SymbolDefinition])] = {
    def fromSource(rf: ResolvedFile) = Option.when(rf.parsed || rf.occurrences.nonEmpty)((rf.occurrences, rf.locals))
    val current = sourceState.sources.get(path)
    val semPathOpt = if (current == null) None else current.semanticdbPath
    // A running compile deletes and rewrites these files: a missing or half-written
    // one means source-parse for now, the compile's invalidate brings the new one.
    val compiled = semPathOpt.flatMap { semPath =>
      try Some(semPath -> SemanticdbIndexing.parseOccurrences(semPath, path))
      catch {
        case e: Exception =>
          logger.debug(s"Could not read $semPath, resolving $path from source: ${e.getMessage}")
          None
      }
    }
    compiled match {
      case Some((semPath, res)) =>
        if (res.complete && scan.isDefined && !res.stale) Some((res.occurrences, res.locals))
        else if (res.complete) {
          // Gap-merge: semanticdb refs are authoritative where present; the
          // compiler drops occurrences it can't resolve. Fill positions with NO
          // semanticdb ref from source-parse so goto-def has a fallback everywhere.
          val sp = sourceParseCached(path, is, scan)
          val covered = res.occurrences.iterator.map(o => startOf(o.range)).toSet
          val coveredLocals = res.locals.iterator.map(d => startOf(d.range)).toSet
          val extra = sp.occurrences.filterNot(o => covered(startOf(o.range)))
          val extraLocals = sp.locals.filterNot(d => coveredLocals(startOf(d.range)))
          // both sides number their locals from 0 — keep them apart
          Some((
            res.occurrences ++ extra.map(o => o.copy(symbol = sourceLocal(o.symbol))),
            res.locals ++ extraLocals.map(d => d.copy(symbol = sourceLocal(d.symbol)))
          ))
        } else {
          // Partial -Ybest-effort ref symbols (e.g. `utils.` not `_empty_/utils.`) —
          // fall back to source parsing for occurrences. Defs in SymbolTable are
          // full symbols and stay authoritative.
          logger.debug(s"Semanticdb for $path has short ref symbols — falling back to source parse")
          fromSource(sourceResolve(path, is, scan))
        }
      case None =>
        logger.debug(s"Resolving references from source for $path")
        fromSource(sourceParseCached(path, is, scan))
    }
  }

  private def diskStampOf(p: os.Path): (Long, Long) =
    try (os.mtime(p), os.size(p)) catch { case _: Exception => (-1L, -1L) }

  /** Position-level merge key: a semanticdb ref covers the position — the
    * source-parse ref is redundant. */
  private def startOf(r: Range): (Int, Int) = (r.startLine, r.startCharacter)

  /** `local3` of the source parser, moved out of the compiler's number range. */
  private def sourceLocal(symbol: String): String =
    if (SymbolUtils.isLocalSymbol(symbol)) s"local${symbol.stripPrefix("local").toInt + 1_000_000}" else symbol

  /** Stamp-cached source parse (shared by the no-semanticdb path and gap-merge). */
  private def sourceParseCached(path: os.Path, is: java.io.InputStream, scan: Option[WorkspaceIndex.ClosedFilesScan]): ResolvedFile = {
    val stamp = diskStampOf(path)
    val version = sourceState.definitionsVersion.get()
    sourceState.cachedParse(path, stamp).getOrElse {
      val rf = sourceResolve(path, is, scan)
      // bounded recent-files cache: tab close/reopen of a source-parsed
      // file (deps, JDK, unpaired workspace files) skips the re-parse
      if (rf.parsed) sourceState.cacheParse(path, stamp, version, rf)
      rf
    }
  }

  /** Open `path` as a stream and pass it to `f` (parse from the stream — no
    * intermediate String). None when the file can't be opened (deleted race). */
  private def withSourceStream[T](path: os.Path)(f: java.io.InputStream => T): Option[T] = {
    val streamOpt = try Some(os.read.inputStream(path)) catch { case _: Exception => None }
    streamOpt.map { is =>
      try f(is)
      finally is.close()
    }
  }

  private def sourceResolve(path: os.Path, is: java.io.InputStream, scan: Option[WorkspaceIndex.ClosedFilesScan]): ResolvedFile =
    if (path.ext == "java") {
      val resolver = new JavaReferencesResolver(resolverTableFor(path, scan))
      resolver.resolve(path.last, is, path)
    } else {
      val resolver = new ScalaReferencesResolver(resolverTableFor(path, scan))
      resolver.resolve(path.last, is, path)
    }

  /** Pass 1 extraction for `path` from `is` — shared by the startup fallback
    * pass (Pass B) and onDidSave re-extraction. */
  private def extractDefinitions(path: os.Path, is: java.io.InputStream, into: SymbolTable = symbolTable): Boolean = {
    if (path.ext == "java") {
      val extractor = JavaDefinitionsExtractor(into)
      extractor.extract(path.last, is, path)
    } else {
      val extractor = ScalaDefinitionsExtractor(into)
      extractor.extract(path.last, is, path)
    }
  }

  // ── range helpers ────────────────────────────────────────────

  /** True when (line, char) is inside `r`, with END-EXCLUSIVE semantics:
    * `r.start <= cursor < r.end`. Multiline-safe: a cursor on any middle line
    * of a multiline range is inside, and the end position itself is outside. */
  private def isInsideRange(line: Int, char: Int, r: Range): Boolean = {
    val afterStart = line > r.startLine || (line == r.startLine && char >= r.startCharacter)
    val beforeEnd = line < r.endLine || (line == r.endLine && char < r.endCharacter)
    afterStart && beforeEnd
  }

  private def rangeLength(r: Range): Long =
    (r.endLine.toLong - r.startLine.toLong) * 100000 + (r.endCharacter.toLong - r.startCharacter.toLong)

}

object WorkspaceIndex {
  /** One pass over closed workspace files. They all have the same (JDK-only) dep
    * candidates and mostly ask for the same names, each an LMDB lookup. */
  private final class ClosedFilesScan {
    private val depSymbols = new java.util.concurrent.ConcurrentHashMap[String, Option[SymbolDefinition]]()

    def depSymbol(symbol: String)(load: => Option[SymbolDefinition]): Option[SymbolDefinition] = {
      val known = depSymbols.get(symbol)
      if (known != null) known
      else {
        val loaded = load
        depSymbols.put(symbol, loaded)
        loaded
      }
    }
  }

  // Symbols of members the compiler generates. SemanticDB has references to them, but no definitions.
  private val GeneratedCompanion = """(.+)\.(?:apply\(\)\.)?""".r
  private val GeneratedParameter = """(.+)(?:#copy|\.apply)\(\)\.\((.+)\)""".r
  private val Setter = """(.+[#./])`(.+)_=`\(\)\.""".r
  private val Field = """(.+)#([^#.()\[\]]+)\.""".r
  private val Getter = """(.+[#./])([^#./()\[\]]+)\(\)\.""".r

  /** What is written in the source for a generated member; the inverse of [[generatedFrom]]. */
  private def sourceOfGenerated(symbol: String): Option[String] = symbol match {
    case Setter(owner, name)           => Some(SymbolUtils.methodSymbol(owner, name, 0))
    case GeneratedParameter(cls, name) => Some(s"$cls#$name.")
    case GeneratedCompanion(cls)       => Some(s"$cls#")
    case _                             => None
  }

  /** Members the compiler may generate for a class, case class field or `var`. */
  private def generatedFrom(symbol: String): Vector[String] = symbol match {
    case s if SymbolUtils.isTypeSymbol(s) => Vector(s.stripSuffix("#") + ".", s.stripSuffix("#") + ".apply().")
    case Field(cls, name)                 => Vector(s"$cls#copy().($name)", s"$cls.apply().($name)")
    case Getter(owner, name)              => Vector(SymbolUtils.methodSymbol(owner, name.stripPrefix("`").stripSuffix("`") + "_=", 0))
    case _                                => Vector.empty
  }

  /** The identifier a reference to `symbol` is written with: the class for
    * constructors and `apply`/`unapply`, the last segment for packages. */
  private[index] def writtenName(symbol: String): String =
    if (symbol.endsWith("/")) symbol.stripSuffix("/").split('/').last
    else {
      val name = SymbolUtils.shortNameOf(symbol).stripPrefix("`").stripSuffix("`")
      name match {
        case "<init>" | "apply" | "unapply" =>
          val owner = symbol.substring(0, symbol.lastIndexOf(name)).stripSuffix("`")
          SymbolUtils.shortNameOf(owner).stripPrefix("`").stripSuffix("`")
        case _ => name.stripSuffix("_=")
      }
    }

  private val RootTypes = List("java/lang/Object#", "scala/Any#", "scala/AnyRef#")

  private val SourceExtensions = Set("scala", "sc", "sbt", "java")

  /** Conservative cap for CPU-bound fallback extraction — leaves CPU capacity
    * for LSP, BSP, and JDK work: half the cores, at least 2, at most 8.
    * Fallback parsing must NEVER run one-virtual-thread-per-file: virtual
    * threads do not create CPU capacity and flood the shared scheduler,
    * starving the BSP task (the pre-bounded implementation delayed the first
    * BSP handshake by ~90s on a ~1950-file workspace). */
  val DefaultFallbackWorkerCount: Int = math.max(2, math.min(Runtime.getRuntime.availableProcessors() / 2, 8))
}
