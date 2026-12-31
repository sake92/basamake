package ba.sake.basamake.lsp

import java.net.URI
import java.util.concurrent.{CompletableFuture, Executors}
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import com.typesafe.scalalogging.StrictLogging
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.*
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.{ResponseError, ResponseErrorCode}

import ba.sake.basamake.index.{TestCase, TestCases, UntypedDefinitions}
import ba.sake.basamake.index.{SymbolDefinition, InMemorySymbolTable, HoverProvider}
import ba.sake.basamake.index.indexing.{WorkspaceIndex, IndexedSymbolTable, SourceJarIndexer}
import ba.sake.basamake.index.scalasrc.ScalaParseUtils
import ba.sake.basamake.bsp.{BspManager, BspWarmStart, RunnableClass, ScalaPresentationTarget}
import ba.sake.basamake.config.BasamakeConfig
import ba.sake.basamake.util.LoggingUtils

class BasamakeLanguageServer(workspacePath: os.Path) extends LanguageClientAware, LanguageServer, TextDocumentService, WorkspaceService, StrictLogging {

  // Set by connect() — the LSP launcher always connects before initialize()
  // (the protocol guarantees it), so `.get` at the initialize call site is safe.
  @volatile private var client: Option[LanguageClient] = None

  private val progressReporter = new IndexingProgressReporter
  private val workspaceIndexingDone = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Offloads the three navigation request handlers (definition/references/hover)
    * onto virtual threads, keeping them off the lsp4j message thread. */
  private val navigationExecutor = Executors.newVirtualThreadPerTaskExecutor()
  /** Applies watcher events one batch at a time. */
  private val fileEventExecutor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory())

  /** True once the background workspace indexing (launched by initialize) has
    * finished — used by tests to await index readiness. */
  private[lsp] def isWorkspaceIndexingDone: Boolean = workspaceIndexingDone.get()

  private val workspaceSymbolTable = new InMemorySymbolTable
  private val basamakeConfig = BasamakeConfig.load(workspacePath)
  /** Dep/JDK cache root: `depsCacheRoot` from .basamake/config.json (relative
    * paths resolve against the workspace root), else the XDG default. */
  private val depsCacheRoot: os.Path =
    basamakeConfig.depsCacheRoot
      .flatMap(raw => resolveCacheRoot(workspacePath, raw))
      .getOrElse(SourceJarIndexer.defaultCacheRoot)
  private val depsSymbolTable = new IndexedSymbolTable(progressReporter, depsCacheRoot)
  LoggingUtils.enableWorkspaceIndexDebugIfRequested(basamakeConfig.debugSlowFallbackMs)
  private val workspaceIndex = new WorkspaceIndex(
    workspacePath,
    workspaceSymbolTable,
    Some(depsSymbolTable),
    basamakeConfig.ignorePatterns.toVector,
    progressReporter,
    basamakeConfig.debugSymbolTableDump.getOrElse(false),
    basamakeConfig.debugSlowFallbackMs
  )
  private val bspManager = BspManager(workspacePath, workspaceIndex, depsSymbolTable, basamakeConfig)
  private val hoverProvider = HoverProvider(workspaceIndex)
  private val formatter = new ScalafmtFormatter(
    workspacePath,
    message => client.foreach(_.showMessage(new MessageParams(MessageType.Error, message))),
    version => load => withProgress(s"Loading scalafmt $version")(load())
  )
  private val scaladocMarkdown = MtagsScaladocMarkdown()
  private val presentationHover = new PresentationCompilerHover(
    workspacePath,
    (target, _) => new PresentationCompilerSymbolSearch(workspaceIndex, target.dependencySources, scaladocMarkdown)
  )
  /** LSP full-sync buffer text. The workspace index intentionally works from
    * disk; the presentation compiler must instead see unsaved editor contents. */
  private val openDocumentTexts = new ConcurrentHashMap[os.Path, String]()
  /** Last outline of each open file, shown while it has syntax errors. */
  private val outlines = new ConcurrentHashMap[os.Path, java.util.List[DocumentSymbol]]()
  /** Same for the tests in them. */
  private val testCases = new ConcurrentHashMap[os.Path, Vector[TestCase]]()
  /** The client declared (initializationOptions `{"runCommands": true}`) that it
    * implements the `basamake.run` command our code lenses point to. */
  @volatile private var runCommandsEnabled = false
  /** Same for `{"testCommands": true}` and `basamake.test`. */
  @volatile private var testCommandsEnabled = false
  /** Also `{"singleTests": true}`: `basamake.test` can run one test of a suite. */
  @volatile private var singleTestsEnabled = false
  /** Lenses that need the main classes or test suites of the build. */
  private def launchLensesEnabled = runCommandsEnabled || testCommandsEnabled
  /** Same for `{"implementationLenses": true}` and `basamake.showImplementations`. */
  @volatile private var implementationLensesEnabled = false
  /** Same for `{"parentLenses": true}` and `basamake.showParent`. */
  @volatile private var parentLensesEnabled = false
  /** The client can be told which files we format. */
  @volatile private var registersFormatting = false
  @volatile private var showsProgress = false
  /** Lenses that change with the inheritance data of the index. */
  private def inheritanceLensesEnabled = implementationLensesEnabled || parentLensesEnabled
  /** Tells the client to ask for code lenses again; no-op if it can't. */
  @volatile private var refreshCodeLenses: () => Unit = () => ()
  // An unanswered request is retried on the next open; this set only avoids
  // concurrent duplicate dialogs for a project root.
  private val bspInstallOfferPending = ConcurrentHashMap.newKeySet[os.Path]()

  // ----- LanguageClientAware
  override def connect(client: LanguageClient): Unit = {
    logger.debug(s"Client connected: ${client}")
    this.client = Some(client)
    progressReporter.setClient(client)
  }

  // ----- LanguageServer
  override def initialize(params: InitializeParams): CompletableFuture[InitializeResult] = {
    logger.debug("initialize called")
    val capabilities = ServerCapabilities()
    capabilities.setTextDocumentSync(TextDocumentSyncKind.Full)
    capabilities.setDefinitionProvider(true)
    capabilities.setImplementationProvider(true)
    capabilities.setReferencesProvider(true)
    capabilities.setDocumentHighlightProvider(true)
    capabilities.setHoverProvider(true)
    capabilities.setDocumentSymbolProvider(true)
    capabilities.setWorkspaceSymbolProvider(true)
    val completionOptions = new CompletionOptions()
    completionOptions.setTriggerCharacters(java.util.List.of("."))
    capabilities.setCompletionProvider(completionOptions)
    capabilities.setSignatureHelpProvider(new SignatureHelpOptions(java.util.List.of("(", "[", ",")))
    capabilities.setCodeActionProvider(new CodeActionOptions(QuickFixes.Kinds.asJava))
    // Advertise rename handling so VS Code sends didRenameFiles notifications.
    // MUST declare filters: vscode-languageclient only registers its
    // workspace/didRenameFiles listener when filters are present
    // (fileOperations.js: capability?.filters !== undefined).
    val fileOps = new FileOperationsServerCapabilities()
    val didRenameOpts = new FileOperationOptions()
    didRenameOpts.setFilters(java.util.List.of(
      new FileOperationFilter(new FileOperationPattern("**/*.{scala,java,sbt}"))
    ))
    fileOps.setDidRename(didRenameOpts)
    val wsCaps = new WorkspaceServerCapabilities()
    wsCaps.setFileOperations(fileOps)
    capabilities.setWorkspace(wsCaps)
    runCommandsEnabled = RunLenses.isSupportedBy(params)
    testCommandsEnabled = TestLenses.isSupportedBy(params)
    singleTestsEnabled = TestLenses.isSupportedForSingleTests(params)
    implementationLensesEnabled = ImplementationLenses.isSupportedBy(params)
    parentLensesEnabled = ParentLenses.isSupportedBy(params)
    if (launchLensesEnabled || inheritanceLensesEnabled) capabilities.setCodeLensProvider(new CodeLensOptions(false))
    val commands = List(
      Some(Doctor.Command),
      Some(Doctor.RestartBuildServerCommand),
      Some(Doctor.StopBuildServerCommand),
      Option.when(runCommandsEnabled)(RunLenses.ResolveRunCommand),
      Option.when(testCommandsEnabled)(TestLenses.ResolveTestCommand),
      Option.when(parentLensesEnabled)(ParentLenses.ResolveParentCommand)
    ).flatten
    capabilities.setExecuteCommandProvider(new ExecuteCommandOptions(commands.asJava))
    if (RunLenses.canRefresh(params)) refreshCodeLenses = () => client.foreach(_.refreshCodeLenses())
    // Progress needs the client's window/workDoneProgress/create handler, which
    // vscode-languageclient registers only AFTER the initialize handshake completes
    // — so indexing moves to a background thread and initialize returns early.
    val workDoneProgress: Boolean = Option(params.getCapabilities)
      .flatMap(c => Option(c.getWindow))
      .flatMap(w => Option(w.getWorkDoneProgress))
      .map(_.booleanValue()) // java.lang.Boolean → scala.Boolean
      .getOrElse(false)
    progressReporter.setEnabled(workDoneProgress)
    showsProgress = workDoneProgress
    registersFormatting = Option(params.getCapabilities)
      .flatMap(c => Option(c.getTextDocument))
      .flatMap(t => Option(t.getFormatting))
      .exists(f => java.lang.Boolean.TRUE == f.getDynamicRegistration)
    if (!registersFormatting) capabilities.setDocumentFormattingProvider(true)

    val (roots, warmDeps) = BspWarmStart.load(workspacePath)
    Thread.ofVirtual().start(() => {
      try {
        workspaceIndex.initialize(roots)
      } catch {
        case e: Exception => logger.error(s"Failed to initialize workspace index: ${e.getMessage}")
      } finally {
        workspaceIndexingDone.set(true)
        // lenses need the index: for the line of a main class or test suite, and for inheritance
        if (inheritanceLensesEnabled || bspManager.hasRunnables) refreshCodeLenses()
      }
    })
    // Dependency sources are NOT indexed eagerly: lookups fast-miss on cold jars
    // and index exactly the jars they need in the background (single-flight,
    // bounded). The JDK index runs on its OWN background thread — its first
    // progress event must not fire on the initialize thread (the client's
    // window/workDoneProgress/create handler only exists after the handshake).
    // `enableJdkIndexing: false` (config) skips it — tests and low-memory
    // setups; java.* lookups then miss fast.
    if (basamakeConfig.enableJdkIndexing.getOrElse(true)) {
      Thread.ofVirtual().start(() => {
        try {
          depsSymbolTable.ensureJdkIndexed()
        } catch {
          case e: Exception =>
            logger.error(s"Failed to start JDK indexing: ${e.getMessage}")
        }
      })
    }
    // Wire BSP manager (discovers .bsp configs, lazy spawn on first poke)
    bspManager.initialize(
      client.get,
      warmDeps,
      workDoneProgress,
      onRunnablesChanged = Option.when(launchLensesEnabled)(refreshCodeLenses),
      onIndexUpdated = if (inheritanceLensesEnabled) refreshCodeLenses else () => ()
    )
    CompletableFuture.completedFuture(new InitializeResult(capabilities))
  }

  /** Formatting is registered for Scala only: clients also send us Java files, and would
    * count us among the formatters for those. */
  override def initialized(params: InitializedParams): Unit =
    if (registersFormatting) client.foreach { c =>
      val options = new DocumentFormattingRegistrationOptions()
      options.setDocumentSelector(java.util.List.of(new DocumentFilter("scala", "file", null)))
      c.registerCapability(new RegistrationParams(java.util.List.of(new Registration("basamake-formatting", "textDocument/formatting", options))))
        .exceptionally { e =>
          logger.warn("Failed to register formatting", e)
          null
        }
    }

  override def shutdown(): CompletableFuture[Object] = {
    logger.debug("Shutdown...")
    cleanup()
    CompletableFuture.completedFuture(null)
  }

  override def exit(): Unit = {
    logger.debug("Exit...")
    cleanup()
    System.exit(0)
  }

  /** Idempotent cleanup — called by shutdown/exit and the JVM shutdown hook. */
  def cleanup(): Unit = {
    navigationExecutor.shutdown()
    fileEventExecutor.shutdown()
    presentationHover.shutdown()
    formatter.close()
    scaladocMarkdown.close()
    bspManager.shutdown()
  }


  override def getWorkspaceService(): WorkspaceService = this
  override def getTextDocumentService(): TextDocumentService = this

  // ----- WorkspaceService
  override def didChangeConfiguration(params: DidChangeConfigurationParams): Unit = {
    logger.debug(s"didChangeConfiguration: ${params.getSettings}")
  }

  override def didChangeWatchedFiles(params: DidChangeWatchedFilesParams): Unit = {
    val changes = params.getChanges.asScala.toList
    val events = changes.map(e => s"${e.getType}=${e.getUri}").mkString(", ")
    logger.debug(s"didChangeWatchedFiles (${changes.size} event(s)): $events")
    // React to creates/deletes/changes (terminal mv, git checkout, external tools —
    // these never send didRenameFiles). Editor saves also produce a change event;
    // the per-target debounce coalesces it with the didSave compile.
    val created = changes.filter(_.getType == FileChangeType.Created).map(_.getUri)
    val deleted = changes.filter(_.getType == FileChangeType.Deleted).map(_.getUri)
    val changed = changes.filter(_.getType == FileChangeType.Changed).map(_.getUri)
    if (created.nonEmpty || deleted.nonEmpty || changed.nonEmpty) {
      bspManager.onWatchedFilesChanged(created, deleted, changed)
    }
    // keep the index live: without compile-on-change nothing else re-reads these
    val createdPaths = created.flatMap(uriToSourcePath)
    val deletedPaths = deleted.flatMap(uriToSourcePath)
    val changedPaths = changed.flatMap(uriToSourcePath)
    // off the message thread (a branch switch can touch thousands of files), but in order
    if (createdPaths.nonEmpty || deletedPaths.nonEmpty || changedPaths.nonEmpty) runFileEvent {
      if (deletedPaths.nonEmpty) workspaceIndex.onFilesDeleted(deletedPaths.toSet.filterNot(os.exists))
      if (createdPaths.nonEmpty) workspaceIndex.onFilesCreated(createdPaths.toSet)
      if (changedPaths.nonEmpty) workspaceIndex.onFilesChanged(changedPaths.toSet)
      // a deleted file takes its implementations with it
      if (deletedPaths.nonEmpty && implementationLensesEnabled) refreshCodeLenses()
    }
  }

  private def runFileEvent(body: => Unit): Unit =
    try fileEventExecutor.execute(() =>
      try body
      catch { case e: Exception => logger.warn(s"Failed to process file events: ${e.getMessage}", e) })
    catch { case _: java.util.concurrent.RejectedExecutionException => () } // shutting down

  /** File behind a document URI; None for `untitled:`, `git:` and other
    * non-file documents, which have no place in the index or the build. */
  private def filePath(uri: String): Option[os.Path] =
    try {
      val parsed = URI.create(uri)
      Option.when(parsed.getScheme == "file")(os.Path(parsed))
    } catch { case _: Exception => None }

  /** Convert a watched-file URI to a source path (see [[isBuildSource]]). */
  private def uriToSourcePath(uri: String): Option[os.Path] =
    try {
      val p = os.Path(URI.create(uri))
      if (isBuildSource(p)) Some(p) else None
    } catch { case _: Exception => None }

  /** Validate at the edge: invalid config paths degrade to the default with a
    * warning instead of failing startup. */
  private def resolveCacheRoot(workspaceRoot: os.Path, raw: String): Option[os.Path] =
    try {
      Some(os.Path(raw, workspaceRoot))
    } catch {
      case scala.util.control.NonFatal(e) =>
        logger.warn(s"Ignoring invalid depsCacheRoot '$raw': ${e.getMessage}")
        None
    }

  /** VS Code sends workspace/didRenameFiles when user renames a file.
    * Clear old diagnostics, re-index new file into WorkspaceIndex,
    * and trigger BSP compile so diagnostics appear for the new file. */
  override def didRenameFiles(params: RenameFilesParams): Unit = {
    val renames = params.getFiles.asScala.map(r => s"${r.getOldUri} -> ${r.getNewUri}").mkString(", ")
    logger.debug(s"didRenameFiles (${params.getFiles.size()} file(s)): $renames")
    params.getFiles.forEach { rename =>
      bspManager.clearDiagnostics(rename.getOldUri)
      val oldPath = try Some(os.Path(URI.create(rename.getOldUri))) catch { case _: Exception => None }
      oldPath.foreach(p => workspaceIndex.onFilesDeleted(Set(p)))
      val newPath = os.Path(URI.create(rename.getNewUri))
      // an open editor tab follows up with its own didClose/didOpen
      if (isBuildSource(newPath)) workspaceIndex.onFilesCreated(Set(newPath))
      Thread.ofVirtual().start(() => bspManager.poke(rename.getNewUri, compile = true))
    }
  }

  // ----- TextDocumentService
  override def didOpen(params: DidOpenTextDocumentParams): Unit = filePath(params.getTextDocument.getUri).foreach { path =>
    val uri = params.getTextDocument.getUri
    openDocumentTexts.put(path, params.getTextDocument.getText)
    logger.info(s"didOpen: $uri — scheduling compile")
    // index on a background thread — source parsing (dep/JDK files without
    // semanticdb) used to run on the lsp4j message thread and stall ALL LSP
    // traffic for seconds; the per-path lock in WorkspaceIndex makes requests
    // on this file wait for its parse instead of racing it
    Thread.ofVirtual().start(() => formatter.warmUp(path))
    Thread.ofVirtual().start(() => {
      workspaceIndex.onDidOpen(path)
      projectToSetUp(uri, path) match {
        case Some(candidate) => offerBspInstall(candidate, uri)
        case None =>
          bspManager.poke(uri, compile = true)
          offerBspInstallIfNeeded(uri, path)
      }
    })
  }

  private def offerBspInstallIfNeeded(uri: String, path: os.Path): Unit =
    if (isBuildSource(path) && !bspManager.handles(uri)) {
      BspBuildTool.nearestFor(path, workspacePath).filter(_.tool != BspBuildTool.ScalaCli).foreach(offerBspInstall(_, uri))
    }

  /** The project of `path` that is not set up yet. It can be inside of the folder of another build
    * that does not contain it, and which must then not be offered or started for it. */
  private def projectToSetUp(uri: String, path: os.Path): Option[BspInstallCandidate] =
    if (!isBuildSource(path) || bspManager.containsSource(uri)) None
    else BspBuildTool.nearestFor(path, workspacePath).filter { candidate =>
      !candidate.isSetUp(path, workspacePath) &&
        !bspManager.isInstallOfferBlacklisted(candidate.configKey(workspacePath))
    }

  private def offerBspInstall(candidate: BspInstallCandidate, uri: String): Unit = {
    val tool = candidate.tool
    val root = candidate.root
    val markerKey = candidate.configKey(workspacePath)
    if (!bspManager.isInstallOfferBlacklisted(markerKey) && bspInstallOfferPending.add(root)) {
      val compileOnChange = new MessageActionItem("Import and compile on change")
      val externalCompile = new MessageActionItem("Import without compiling on change")
      val never = new MessageActionItem("Do not offer again")
      val request = new ShowMessageRequestParams()
      request.setType(MessageType.Info)
      request.setMessage(candidate.offerMessage(workspacePath))
      request.setActions(java.util.List.of(externalCompile, compileOnChange, never))
      client.foreach { lspClient =>
        try {
          lspClient.showMessageRequest(request).thenAccept { choice =>
            if (choice != null && (choice.getTitle == compileOnChange.getTitle || choice.getTitle == externalCompile.getTitle)) {
              val autoCompile = choice.getTitle == compileOnChange.getTitle
              Thread.ofVirtual().start(() => installBsp(tool, root, uri, autoCompile))
            } else if (choice != null && choice.getTitle == never.getTitle) {
              if (!bspManager.blacklistInstallOffer(markerKey)) {
                logger.warn(s"Could not persist BSP-install offer dismissal for $markerKey")
              }
              bspInstallOfferPending.remove(root)
            } else {
              bspInstallOfferPending.remove(root)
            }
          }
        } catch {
          case e: Exception =>
            bspInstallOfferPending.remove(root)
            logger.warn(s"Failed to offer BSP installation for $root: ${e.getMessage}")
        }
      }
    }
  }

  private def installBsp(tool: BspBuildTool, root: os.Path, uri: String, autoCompile: Boolean): Unit = {
    try {
      BspInstaller.install(tool, root) match {
        case Right(_) =>
          if (bspManager.importInstalledBuild(uri, autoCompile)) {
            client.foreach(_.showMessage(new MessageParams(MessageType.Info, s"BSP support installed for ${tool.displayName}.")))
          } else {
            client.foreach(_.showMessage(new MessageParams(MessageType.Warning,
              s"${tool.displayName} completed, but no BSP configuration was found.")))
          }
        case Left(message) => client.foreach(_.showMessage(new MessageParams(MessageType.Error, message)))
      }
    } finally {
      bspInstallOfferPending.remove(root)
    }
  }

  private def isBuildSource(path: os.Path): Boolean =
    path.ext == "scala" || path.ext == "java" || path.ext == "sbt" || path.ext == "sc"

  override def didChange(params: DidChangeTextDocumentParams): Unit = filePath(params.getTextDocument.getUri).foreach { path =>
    val uri = params.getTextDocument.getUri
    Option(params.getContentChanges).toList.flatMap(_.asScala).lastOption.foreach { change =>
      openDocumentTexts.put(path, change.getText)
    }
    logger.debug(s"didChange: $uri")
    Thread.ofVirtual().start(() => {
      workspaceIndex.onDidChange(path)
    })
  }

  override def didSave(params: DidSaveTextDocumentParams): Unit = filePath(params.getTextDocument.getUri).foreach { path =>
    val uri = params.getTextDocument.getUri
    logger.info(s"didSave: $uri — scheduling compile")
    Thread.ofVirtual().start(() => {
      // index first: the poke may block on a build server that is still starting
      workspaceIndex.onDidSave(path)
      bspManager.poke(uri, compile = true)
    })
  }

  override def didClose(params: DidCloseTextDocumentParams): Unit = filePath(params.getTextDocument.getUri).foreach { path =>
    val uri = params.getTextDocument.getUri
    openDocumentTexts.remove(path)
    outlines.remove(path)
    testCases.remove(path)
    logger.debug(s"didClose: $uri")
    Thread.ofVirtual().start(() => {
      workspaceIndex.onDidClose(path)
      bspManager.clearDiagnostics(uri)
    })
  }

  override def definition(params: DefinitionParams)
      : CompletableFuture[org.eclipse.lsp4j.jsonrpc.messages.Either[
        java.util.List[? <: Location],
        java.util.List[? <: LocationLink]
      ]] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      val t0 = System.nanoTime()
      logger.debug(s"definition: $uri at ${params.getPosition.getLine}:${params.getPosition.getCharacter}")
      Thread.ofVirtual().start(() => {
        bspManager.poke(uri, compile = false)
      })
      val line = params.getPosition.getLine
      val char = params.getPosition.getCharacter
      val depCandidates = bspManager.dependencySourcesFor(uri)
      val locs = onDisk(uri, params.getPosition) { (path, l, c) =>
        workspaceIndex.gotoDefinitions(path, l, c, depCandidates)
      }
      logger.debug(s"definition at $line:$char → ${locs.size()} location(s): ${locs.asScala.map(_.getUri).mkString(", ")}")
      org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(locs)
    }, navigationExecutor)

  override def implementation(params: ImplementationParams)
      : CompletableFuture[org.eclipse.lsp4j.jsonrpc.messages.Either[
        java.util.List[? <: Location],
        java.util.List[? <: LocationLink]
      ]] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      val line = params.getPosition.getLine
      val char = params.getPosition.getCharacter
      logger.debug(s"implementation: $uri at $line:$char")
      Thread.ofVirtual().start(() => {
        bspManager.poke(uri, compile = false)
      })
      val locs = onDisk(uri, params.getPosition)(workspaceIndex.implementations)
      logger.debug(s"implementation at $line:$char → ${locs.size()} location(s): ${locs.asScala.map(_.getUri).mkString(", ")}")
      org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(locs)
    }, navigationExecutor)

  override def references(params: ReferenceParams): CompletableFuture[java.util.List[? <: Location]] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      logger.debug(s"references: $uri at ${params.getPosition.getLine}:${params.getPosition.getCharacter}, includeDecl=${params.getContext.isIncludeDeclaration}")
      Thread.ofVirtual().start(() => {
        bspManager.poke(uri, compile = false)
      })
      val line = params.getPosition.getLine
      val char = params.getPosition.getCharacter
      val includeDecl = params.getContext.isIncludeDeclaration
      val depCandidates = bspManager.dependencySourcesFor(uri)
      val locs = onDisk(uri, params.getPosition) { (path, l, c) =>
        workspaceIndex.references(path, l, c, includeDecl, depCandidates)
      }
      logger.debug(s"references at $line:$char (includeDecl=$includeDecl) → ${locs.size()} location(s): ${locs.asScala.map(_.getUri).mkString(", ")}")
      locs
    }, navigationExecutor)

  /** Sent on every cursor move, so unlike the other requests it doesn't wake up the build server. */
  override def documentHighlight(params: DocumentHighlightParams): CompletableFuture[java.util.List[? <: DocumentHighlight]] =
    CompletableFuture.supplyAsync(() => {
      val highlights = for {
        (path, line, char) <- diskPosition(params.getTextDocument.getUri, params.getPosition).toVector
        unsaved = unsavedPositions(path)
        usage <- workspaceIndex.usagesInFile(path, line, char)
        range <- editorRange(usage.range, unsaved)
      } yield new DocumentHighlight(range, if (usage.isDefinition) DocumentHighlightKind.Write else DocumentHighlightKind.Read)
      highlights.asJava
    }, navigationExecutor)

  /** None when an unsaved edit touched the range. */
  private def editorRange(range: scala.meta.internal.semanticdb.Range, unsaved: Option[BufferPositions]): Option[Range] = {
    def position(line: Int, char: Int) = unsaved.fold(Option((line, char)))(_.toBuffer(line, char)).map((l, c) => new Position(l, c))
    for {
      start <- position(range.startLine, range.startCharacter)
      end <- position(range.endLine, range.endCharacter)
      // text typed inside the name moves only its end
      if end.getLine - start.getLine == range.endLine - range.startLine
      if range.startLine != range.endLine || end.getCharacter - start.getCharacter == range.endCharacter - range.startCharacter
    } yield new Range(start, end)
  }

  override def hover(params: HoverParams): CompletableFuture[Hover] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      logger.debug(s"hover: $uri at ${params.getPosition.getLine}:${params.getPosition.getCharacter}")
      // This request already runs on navigationExecutor's virtual thread. Wait
      // for the lightweight BSP handshake so the first hover can obtain its
      // target-matched presentation compiler instead of racing it and falling
      // through to the source-only hover path.
      bspManager.poke(uri, compile = false)
      val line = params.getPosition.getLine
      val char = params.getPosition.getCharacter
      val depCandidates = bspManager.dependencySourcesFor(uri)
      val compilerHover = for {
        target <- bspManager.scalaPresentationTargetFor(uri)
        path <- filePath(uri)
        text <- Option(openDocumentTexts.get(path)).orElse(readText(path))
        hover <- presentationHover.hover(target, URI.create(uri), text, line, char)
      } yield hover
      compilerHover match {
        case Some(hover) => hover
        case None => diskPosition(uri, params.getPosition)
          .flatMap((path, l, c) => hoverProvider.hover(path, l, c, depCandidates)) match {
          case Some(info) =>
            logger.debug(s"hover at $line:$char → ${info.signature}")
            val md = new MarkupContent()
            md.setKind("markdown")
            md.setValue(info.markdown)
            new Hover(md)
          case None =>
            logger.debug(s"hover at $line:$char → no info")
            null
        }
      }
    }, navigationExecutor)

  override def documentSymbol(params: DocumentSymbolParams)
      : CompletableFuture[java.util.List[org.eclipse.lsp4j.jsonrpc.messages.Either[SymbolInformation, DocumentSymbol]]] =
    CompletableFuture.supplyAsync(() => {
      val symbols = filePath(params.getTextDocument.getUri).flatMap(parsed(_, outlines)(Symbols.outline))
      symbols.map(_.asScala).getOrElse(Nil)
        .map(s => org.eclipse.lsp4j.jsonrpc.messages.Either.forRight[SymbolInformation, DocumentSymbol](s))
        .toList.asJava
    }, navigationExecutor)

  override def symbol(params: WorkspaceSymbolParams)
      : CompletableFuture[org.eclipse.lsp4j.jsonrpc.messages.Either[
        java.util.List[? <: SymbolInformation],
        java.util.List[? <: WorkspaceSymbol]
      ]] =
    CompletableFuture.supplyAsync(() => {
      val found = workspaceIndex.searchSymbols(params.getQuery, Symbols.MaxSearchResults)
      val unsaved = found.map(_.definition.path).distinct.flatMap(p => unsavedPositions(p).map(p -> _)).toMap
      val symbols = found.map(s => Symbols.workspaceSymbol(s, toLspLocation(s.definition, unsaved.get(s.definition.path))))
      org.eclipse.lsp4j.jsonrpc.messages.Either.forRight(symbols.asJava)
    }, navigationExecutor)

  override def completion(params: CompletionParams)
      : CompletableFuture[org.eclipse.lsp4j.jsonrpc.messages.Either[
        java.util.List[CompletionItem],
        CompletionList
      ]] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      logger.debug(s"completion: $uri at ${params.getPosition.getLine}:${params.getPosition.getCharacter}")
      // Completion has no useful fallback: wait for the target handshake rather
      // than returning an empty list while the compiler inputs are still loading.
      bspManager.poke(uri, compile = false)
      val line = params.getPosition.getLine
      val char = params.getPosition.getCharacter
      val completions = for {
        target <- bspManager.scalaPresentationTargetFor(uri)
        path <- filePath(uri)
        text <- Option(openDocumentTexts.get(path)).orElse(readText(path))
        result <- presentationHover.complete(target, URI.create(uri), text, line, char)
      } yield result
      val result = completions.getOrElse(new CompletionList(false, java.util.Collections.emptyList()))
      org.eclipse.lsp4j.jsonrpc.messages.Either.forRight(result)
    }, navigationExecutor)

  override def signatureHelp(params: SignatureHelpParams): CompletableFuture[SignatureHelp] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      logger.debug(s"signatureHelp: $uri at ${params.getPosition.getLine}:${params.getPosition.getCharacter}")
      bspManager.poke(uri, compile = false)
      val help = for {
        target <- bspManager.scalaPresentationTargetFor(uri)
        path <- filePath(uri)
        text <- Option(openDocumentTexts.get(path)).orElse(readText(path))
        result <- presentationHover.signatureHelp(target, URI.create(uri), text, params.getPosition.getLine, params.getPosition.getCharacter)
      } yield result
      help.orNull
    }, navigationExecutor)

  /** Clients ask on every cursor move, so the compiler is used only where there can be an action. */
  override def codeAction(params: CodeActionParams)
      : CompletableFuture[java.util.List[org.eclipse.lsp4j.jsonrpc.messages.Either[Command, CodeAction]]] = {
    val uri = params.getTextDocument.getUri
    // read before the next message can change it: the edits only fit this text
    val document = filePath(uri).filter(_.ext == "scala").flatMap(path => Option(openDocumentTexts.get(path)).map(path -> _))
    CompletableFuture.supplyAsync(() => {
      val actions = document.toList.flatMap { (path, text) =>
        val context = params.getContext
        val cursor = params.getRange.getStart
        val missing = Option.when(QuickFixes.isWanted(context, CodeActionKind.QuickFix))(QuickFixes.missingMembers(context)).flatten
        val untyped = QuickFixes.isWanted(context, CodeActionKind.RefactorRewrite) &&
          UntypedDefinitions.isAt(path.last, text, cursor.getLine, cursor.getCharacter)
        val target = if (missing.isDefined || untyped) bspManager.scalaPresentationTargetFor(uri) else None
        target.toList.flatMap { target =>
          def editsAt(pos: Position)(edits: (ScalaPresentationTarget, URI, String, Int, Int) => List[TextEdit]) =
            Some(edits(target, URI.create(uri), text, pos.getLine, pos.getCharacter)).filter(_.nonEmpty)
          val implement = missing.flatMap { d =>
            editsAt(d.getRange.getStart)(presentationHover.implementMembers).map(QuickFixes.implementMembers(uri, d, _))
          }
          val insertType = if (untyped) editsAt(cursor)(presentationHover.insertInferredType).map(QuickFixes.insertType(uri, _)) else None
          implement.toList ++ insertType
        }
      }
      actions.map(org.eclipse.lsp4j.jsonrpc.messages.Either.forRight[Command, CodeAction](_)).asJava
    }, navigationExecutor)
  }

  override def codeLens(params: CodeLensParams): CompletableFuture[java.util.List[? <: CodeLens]] =
    CompletableFuture.supplyAsync(() => {
      val uri = params.getTextDocument.getUri
      val lenses = filePath(uri).toList.flatMap { path =>
        val unsaved = unsavedPositions(path)
        def rangeOf(definition: SymbolDefinition) = toLspLocation(definition, unsaved).getRange
        val runLenses = for {
          (className, mains) <- if (runCommandsEnabled) mainClassesOf(uri, path) else Nil
          definition <- workspaceIndex.mainClassDefinition(path, className)
        } yield RunLenses.lens(uri, rangeOf(definition), className, mains)
        val testLenses = for {
          (suite, suites) <- if (testCommandsEnabled) bspManager.testSuitesFor(uri).groupBy(_.className).toList else Nil
          definition <- workspaceIndex.mainClassDefinition(path, suite)
        } yield TestLenses.lens(uri, rangeOf(definition), suite, suites)
        val implementationLenses = for {
          (definition, count) <- if (implementationLensesEnabled) workspaceIndex.implementationCounts(path) else Vector.empty
        } yield ImplementationLenses.lens(uri, rangeOf(definition), count)
        val parentLenses = for {
          (definition, parent) <- if (parentLensesEnabled) workspaceIndex.parentMembers(path) else Vector.empty
        } yield ParentLenses.lens(uri, rangeOf(definition), parent)
        runLenses ++ testLenses ++ singleTestLenses(uri, path) ++ implementationLenses ++ parentLenses
      }
      lenses.sortBy(l => (l.getRange.getStart.getLine, l.getRange.getStart.getCharacter)).asJava
    }, navigationExecutor)

  private def mainClassesOf(uri: String, path: os.Path): List[(String, List[RunnableClass])] = {
    val byName = bspManager.mainClassesFor(uri).groupBy(_.className).toList
    if (path.ext == "sc") {
      // `hello_sc` fits both `hello.sc` and `a/hello.sc`, but the latter also has `a.hello_sc`
      byName.filter((name, _) => ScalaParseUtils.isScriptMainClass(path, name)).maxByOption(_._1.count(_ == '.')).toList
    } else byName
  }

  override def executeCommand(params: ExecuteCommandParams): CompletableFuture[Object] =
    CompletableFuture.supplyAsync(() => {
      val result: Either[String, Object] = params.getCommand match {
        case RunLenses.ResolveRunCommand =>
          RunLenses.parseArguments(params).flatMap((uri, target, mainClass) => bspManager.resolveRun(uri, target, mainClass)).map(RunLenses.toJson)
        case TestLenses.ResolveTestCommand =>
          TestLenses.parseArguments(params).flatMap(bspManager.resolveTest).map(RunLenses.toJson)
        case ParentLenses.ResolveParentCommand =>
          ParentLenses.parseArguments(params).flatMap(resolveParent)
        case Doctor.Command => Right(Doctor.toJson(doctorReport()))
        case Doctor.RestartBuildServerCommand =>
          RunLenses.argument(params, "bspFile").flatMap(bspManager.restartBuildServer).map(_ => null)
        case Doctor.StopBuildServerCommand =>
          RunLenses.argument(params, "bspFile").flatMap(bspManager.stopBuildServer).map(_ => null)
        case other => Left(s"Unknown command: $other")
      }
      result match {
        case Right(value) => value
        case Left(message) =>
          throw new ResponseErrorException(new ResponseError(ResponseErrorCode.RequestFailed, message, null))
      }
    }, navigationExecutor)

  private def doctorReport(): DoctorReport = {
    val servers = bspManager.buildServerStatuses
    // in parallel, since the compiler of a Scala version may have to be downloaded
    val problems = servers.flatMap(_.modules).flatMap(_.presentationTarget).map { target =>
      target.id -> CompletableFuture.supplyAsync(() => presentationHover.problemOf(target), navigationExecutor)
        .completeOnTimeout(Some(s"the compiler for Scala ${target.scalaVersion} is still being downloaded"), 20, java.util.concurrent.TimeUnit.SECONDS)
    }.toMap
    DoctorReport(
      java = Doctor.java(),
      workspace = workspacePath.toString,
      configProblem = BasamakeConfig.problem(workspacePath),
      indexed = workspaceIndexingDone.get(),
      buildServers = servers.map(Doctor.buildServer(_, target => problems(target.id).get()))
    )
  }

  private def resolveParent(uri: String, symbol: String): Either[String, Location] =
    workspaceIndex.getSymbol(symbol, bspManager.dependencySourcesFor(uri))
      .map(definition => toLspLocation(definition, unsavedPositions(definition.path)))
      // a lookup in a dependency that is not indexed yet misses, and starts the indexing
      .toRight(s"No source found for ${ParentLenses.displayName(symbol)}. If its library is still being indexed, try again shortly.")

  override def formatting(params: DocumentFormattingParams): CompletableFuture[java.util.List[? <: TextEdit]] = {
    // read before the next message can change it: the edits only fit this text
    val document = filePath(params.getTextDocument.getUri).flatMap(path => Option(openDocumentTexts.get(path)).map(path -> _))
    CompletableFuture.supplyAsync(() => {
      val edits = for {
        (path, text) <- document
        formatted <- formatter.format(path, text)
      } yield LineEdits.between(text, formatted)
      edits.getOrElse(Nil).asJava
    }, navigationExecutor)
  }

  /** Shows `title` in the editor while `action` runs, if it can. */
  private def withProgress[T](title: String)(action: => T): T = {
    import org.eclipse.lsp4j.jsonrpc.messages.Either as LspEither
    val token = LspEither.forLeft[String, Integer](s"basamake-${java.util.UUID.randomUUID()}")
    def send(value: WorkDoneProgressNotification): Unit = client.get.notifyProgress(new ProgressParams(token, LspEither.forLeft(value)))
    val shown = showsProgress && client.isDefined && {
      try {
        client.get.createProgress(new WorkDoneProgressCreateParams(token)).get(5, java.util.concurrent.TimeUnit.SECONDS)
        val begin = new WorkDoneProgressBegin()
        begin.setTitle(title)
        send(begin)
        true
      } catch {
        case e: Exception =>
          logger.debug(s"No progress shown for: $title", e)
          false
      }
    }
    try action
    finally if (shown) send(new WorkDoneProgressEnd())
  }

  /** `parse` of the text in the editor, else on disk. While an open file has syntax
    * errors (None), its last result from `lastGood`. */
  private def parsed[T](path: os.Path, lastGood: ConcurrentHashMap[os.Path, T])(parse: (String, String) => Option[T]): Option[T] = {
    val openText = Option(openDocumentTexts.get(path))
    openText.orElse(readText(path)).flatMap { text =>
      val fresh = parse(path.last, text)
      if (openText.isDefined) fresh.foreach(lastGood.put(path, _))
      fresh.orElse(Option(lastGood.get(path)))
    }
  }

  /** Taken from the editor's text, so unlike for the other lenses positions need no translation. */
  private def singleTestLenses(uri: String, path: os.Path): List[CodeLens] = {
    val suites = if (singleTestsEnabled) bspManager.singleTestSuitesFor(uri).groupBy(_.className) else Map.empty
    if (suites.isEmpty) Nil
    else for {
      test <- parsed(path, testCases)(TestCases.of).toList.flatten
      targets <- suites.get(test.suite)
    } yield {
      val range = new Range(
        new Position(test.range.startLine, test.range.startCharacter),
        new Position(test.range.endLine, test.range.endCharacter))
      TestLenses.lens(uri, range, test.suite, targets, Some(test.name))
    }
  }

  private def readText(path: os.Path): Option[String] =
    try Some(os.read(path))
    catch { case _: Exception => None }

  /** Run an index query for an editor position. The index knows files as saved,
    * so positions are translated while a buffer has unsaved edits — on the way in
    * and, for results in unsaved buffers, on the way out. */
  private def onDisk(uri: String, pos: Position)(query: (os.Path, Int, Int) => Vector[SymbolDefinition]): java.util.List[Location] =
    diskPosition(uri, pos) match {
      case None => java.util.List.of()
      case Some((path, line, char)) =>
        val results = query(path, line, char)
        val unsaved = results.map(_.path).distinct.flatMap(p => unsavedPositions(p).map(p -> _)).toMap
        results.map(d => toLspLocation(d, unsaved.get(d.path))).asJava
    }

  private def diskPosition(uri: String, pos: Position): Option[(os.Path, Int, Int)] =
    filePath(uri).flatMap { path =>
      unsavedPositions(path) match {
        case None => Some((path, pos.getLine, pos.getCharacter))
        case Some(positions) => positions.toDisk(pos.getLine, pos.getCharacter).map((l, c) => (path, l, c))
      }
    }

  /** None when the file is not open or has no unsaved edits. */
  private def unsavedPositions(path: os.Path): Option[BufferPositions] =
    for {
      buffer <- Option(openDocumentTexts.get(path))
      disk <- readText(path)
      if disk != buffer
    } yield new BufferPositions(disk, buffer)

  private def toLspLocation(loc: SymbolDefinition, unsaved: Option[BufferPositions]): Location = {
    val uri = loc.path.toNIO.toUri.toString
    def position(line: Int, char: Int): Position = {
      val (l, c) = unsaved.flatMap(_.toBuffer(line, char)).getOrElse((line, char))
      new Position(l, c)
    }
    val start = position(loc.range.startLine, loc.range.startCharacter)
    val end = position(loc.range.endLine, loc.range.endCharacter)
    // an edit inside the name can translate its ends independently
    val ordered = start.getLine < end.getLine || (start.getLine == end.getLine && start.getCharacter <= end.getCharacter)
    new Location(uri, new Range(start, if (ordered) end else start))
  }
}
