package ba.sake.basamake.lsp

import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageServer

/** Drives a real BasamakeLanguageServer through the REAL JSON-RPC transport
  * (OS pipes + LSPLauncher — the same wiring Main.run uses). Hides all protocol
  * plumbing: tests read like user workflows. Never calls server methods directly.
  *
  * close() sends shutdown + stdin EOF — deliberately NOT exit() (System.exit
  * would kill the test JVM). */
final class LspTestClient private (
    val projectRoot: os.Path,
    server: BasamakeLanguageServer,
    proxy: LanguageServer,
    private val client: TestLanguageClient,
    private val serverListening: java.util.concurrent.Future[Void],
    private val serverWrite: java.io.OutputStream,
    private val clientWrite: java.io.OutputStream
) extends AutoCloseable {

  private def uriOf(relPath: String): String = (projectRoot / os.RelPath(relPath)).toNIO.toUri.toString

  // ---- timings: printed, never asserted ----
  private val timings = scala.collection.mutable.ListBuffer.empty[(String, Long)]
  private def measure[A](name: String)(block: => A): A = {
    val t0 = System.nanoTime()
    val res = block
    val ms = (System.nanoTime() - t0) / 1_000_000
    timings += ((name, ms))
    res
  }
  def printTimings(): Unit = {
    println("  -- Basamake E2E timings --")
    timings.foreach { case (n, ms) => println(f"  $n%-24s $ms%5d ms") }
  }

  def initialize(runCommands: Boolean = false, testCommands: Boolean = false, singleTests: Boolean = false, implementationLenses: Boolean = false, parentLenses: Boolean = false): Unit = {
    val params = new InitializeParams()
    val codeLenses = runCommands || testCommands || implementationLenses || parentLenses
    if (codeLenses) {
      val options = new com.google.gson.JsonObject()
      options.addProperty("runCommands", runCommands)
      options.addProperty("testCommands", testCommands)
      options.addProperty("singleTests", singleTests)
      options.addProperty("implementationLenses", implementationLenses)
      options.addProperty("parentLenses", parentLenses)
      params.setInitializationOptions(options)
      val workspace = new WorkspaceClientCapabilities()
      workspace.setCodeLens(new CodeLensWorkspaceCapabilities(true))
      val clientCaps = new ClientCapabilities()
      clientCaps.setWorkspace(workspace)
      params.setCapabilities(clientCaps)
    }
    measure("initialize") {
      val caps = proxy.initialize(params).get(30, TimeUnit.SECONDS).getCapabilities
      // Full capability contract — subsumes the deleted LspTransportTest assertions.
      require(caps.getTextDocumentSync.getLeft == TextDocumentSyncKind.Full, "Full sync expected")
      require(caps.getDefinitionProvider != null && caps.getDefinitionProvider.getLeft.booleanValue(), "definition capability expected")
      require(caps.getReferencesProvider != null && caps.getReferencesProvider.getLeft.booleanValue(), "references capability expected")
      require(caps.getHoverProvider != null && caps.getHoverProvider.getLeft.booleanValue(), "hover capability expected")
      require(caps.getCompletionProvider != null, "completion capability expected")
      val didRename = caps.getWorkspace.getFileOperations.getDidRename
      require(didRename != null && didRename.getFilters != null && !didRename.getFilters.isEmpty,
        "didRename filters must be advertised (vscode-languageclient ignores filter-less registrations)")
      require((caps.getCodeLensProvider != null) == codeLenses, "code lenses only for clients that can handle them")
    }
    proxy.initialized(new InitializedParams())
  }

  /** Open a workspace file (path relative to the project root). */
  def open(relPath: String): Unit = {
    val p = projectRoot / os.RelPath(relPath)
    proxy.getTextDocumentService.didOpen(new DidOpenTextDocumentParams(
      new TextDocumentItem(p.toNIO.toUri.toString, "scala", 1, os.read(p))))
  }

  def format(relPath: String): List[TextEdit] =
    proxy.getTextDocumentService.formatting(new DocumentFormattingParams(new TextDocumentIdentifier(uriOf(relPath)), new FormattingOptions(2, true)))
      .get(120, TimeUnit.SECONDS).asScala.toList

  /** Write new content to disk AND push it through the LSP (Full sync). */
  def replaceAndSave(relPath: String, newContent: String): Unit = {
    val p = projectRoot / os.RelPath(relPath)
    os.write.over(p, newContent)
    proxy.getTextDocumentService.didChange(new DidChangeTextDocumentParams(
      new VersionedTextDocumentIdentifier(p.toNIO.toUri.toString, 2),
      java.util.List.of(new TextDocumentContentChangeEvent(newContent))))
    proxy.getTextDocumentService.didSave(new DidSaveTextDocumentParams(
      new TextDocumentIdentifier(p.toNIO.toUri.toString)))
  }

  /** Wait (deadline-bounded, event-driven) until diagnostics for `relPath`
    * satisfy `predicate` AND at least `minPublishCount` publish batches were
    * received. Returns the latest diagnostic list. */
  def awaitDiagnostics(relPath: String, predicate: List[Diagnostic] => Boolean, timeoutSec: Long,
                       minPublishCount: Int = 0): List[Diagnostic] =
    client.awaitDiagnostics(uriOf(relPath), predicate, timeoutSec, minPublishCount)

  /** Wait until a successful compile completed (Info log "Compiled …" from the
    * BSP taskFinish). Use before further edits that must trigger a FRESH
    * compile — scala-cli's BSP retry-after-failure can otherwise coalesce the
    * next edit into the still-running retry and never recompile it. */
  def awaitCompileSucceeded(timeoutSec: Long = 120): Unit =
    client.awaitCompileSucceeded(timeoutSec)

  def loggedMessages: List[MessageParams] = client.loggedMessages
  def shownMessageRequests: List[ShowMessageRequestParams] = client.shownMessageRequests

  /** Go-to-definition at (line, character) — both 0-based. */
  def goToDefinition(relPath: String, line: Int, char: Int): List[Location] =
    measure("goto definition") {
      val params = new DefinitionParams()
      params.setTextDocument(new TextDocumentIdentifier(uriOf(relPath)))
      params.setPosition(new Position(line, char))
      val either = proxy.getTextDocumentService.definition(params).get(60, TimeUnit.SECONDS)
      // capture-convert the wildcard List[? <: Location] at a val boundary
      val locs: List[Location] = if (either.isLeft) either.getLeft.asScala.toList else Nil
      locs
    }

  /** Implementations at (line, character) — both 0-based. */
  def goToImplementation(relPath: String, line: Int, char: Int): List[Location] =
    measure("goto implementation") {
      val params = new ImplementationParams(new TextDocumentIdentifier(uriOf(relPath)), new Position(line, char))
      val locs: List[Location] = proxy.getTextDocumentService.implementation(params).get(60, TimeUnit.SECONDS).getLeft.asScala.toList
      locs
    }

  /** Find references at (line, character) — both 0-based. */
  def findReferences(relPath: String, line: Int, char: Int, includeDeclaration: Boolean): List[Location] =
    measure("references") {
      val params = new ReferenceParams()
      params.setTextDocument(new TextDocumentIdentifier(uriOf(relPath)))
      params.setPosition(new Position(line, char))
      val ctx = new ReferenceContext()
      ctx.setIncludeDeclaration(includeDeclaration)
      params.setContext(ctx)
      proxy.getTextDocumentService.references(params).get(60, TimeUnit.SECONDS).asScala.toList
    }

  /** Hover at (line, character) — both 0-based. Returns None when the server returns null. */
  def hover(relPath: String, line: Int, char: Int): Option[Hover] =
    measure("hover") {
      val params = new HoverParams()
      params.setTextDocument(new TextDocumentIdentifier(uriOf(relPath)))
      params.setPosition(new Position(line, char))
      Option(proxy.getTextDocumentService.hover(params).get(60, TimeUnit.SECONDS))
    }

  /** Completion at (line, character) — both 0-based. */
  def completion(relPath: String, line: Int, char: Int): CompletionList =
    measure("completion") {
      val params = new CompletionParams()
      params.setTextDocument(new TextDocumentIdentifier(uriOf(relPath)))
      params.setPosition(new Position(line, char))
      val result = proxy.getTextDocumentService.completion(params).get(60, TimeUnit.SECONDS)
      if (result.isRight) result.getRight
      else new CompletionList(false, result.getLeft)
    }

  /** Signature help at (line, character) — both 0-based. None when the server returns null. */
  def signatureHelp(relPath: String, line: Int, char: Int): Option[SignatureHelp] =
    measure("signatureHelp") {
      val params = new SignatureHelpParams(new TextDocumentIdentifier(uriOf(relPath)), new Position(line, char))
      Option(proxy.getTextDocumentService.signatureHelp(params).get(60, TimeUnit.SECONDS))
    }

  /** Quick fixes at the start of `range`, with `diagnostics` as the ones the editor shows there. */
  def codeActions(relPath: String, range: Range, diagnostics: List[Diagnostic] = Nil, only: Option[String] = None): List[CodeAction] = {
    val context = new CodeActionContext(diagnostics.asJava)
    only.foreach(kind => context.setOnly(java.util.List.of(kind)))
    proxy.getTextDocumentService.codeAction(new CodeActionParams(new TextDocumentIdentifier(uriOf(relPath)), range, context))
      .get(60, TimeUnit.SECONDS).asScala.toList.map(_.getRight)
  }

  def codeLenses(relPath: String): List[CodeLens] =
    proxy.getTextDocumentService.codeLens(new CodeLensParams(new TextDocumentIdentifier(uriOf(relPath))))
      .get(60, TimeUnit.SECONDS).asScala.toList

  def doctor(): com.google.gson.JsonObject = {
    val result = proxy.getWorkspaceService.executeCommand(new ExecuteCommandParams("basamake.doctor", java.util.List.of())).get(60, TimeUnit.SECONDS)
    new com.google.gson.Gson().toJsonTree(result).getAsJsonObject
  }

  /** Left = error shown to the user. */
  def restartBuildServer(bspFile: String): Either[String, Unit] = buildServerCommand("basamake.restartBuildServer", bspFile)

  def stopBuildServer(bspFile: String): Either[String, Unit] = buildServerCommand("basamake.stopBuildServer", bspFile)

  private def buildServerCommand(command: String, bspFile: String): Either[String, Unit] = {
    val argument = new com.google.gson.JsonObject()
    argument.addProperty("bspFile", bspFile)
    try {
      proxy.getWorkspaceService.executeCommand(new ExecuteCommandParams(command, java.util.List.of(argument))).get(120, TimeUnit.SECONDS)
      Right(())
    } catch { case e: java.util.concurrent.ExecutionException => Left(e.getCause.getMessage) }
  }

  def respondToMessageRequestsWith(title: String): Unit = client.respondToMessageRequestsWith(title)

  def codeLensRefreshes: Int = client.codeLensRefreshes.get()

  /** What the editor does on a click on a parent lens. */
  def resolveParent(lens: CodeLens): Location = {
    val params = new ExecuteCommandParams("basamake.resolveParent", lens.getCommand.getArguments)
    val result = proxy.getWorkspaceService.executeCommand(params).get(60, TimeUnit.SECONDS)
    val gson = new com.google.gson.Gson()
    gson.fromJson(gson.toJsonTree(result), classOf[Location])
  }

  /** What the editor does on a click: resolve the lens' first target. Left = error shown to the user. */
  def resolveRun(lens: CodeLens): Either[String, com.google.gson.JsonObject] =
    resolveLaunch(lens, "basamake.resolveRun", "mainClass")

  def resolveTest(lens: CodeLens): Either[String, com.google.gson.JsonObject] =
    resolveLaunch(lens, "basamake.resolveTest", "suite")

  private def resolveLaunch(lens: CodeLens, command: String, classField: String): Either[String, com.google.gson.JsonObject] = {
    val lensArg = lens.getCommand.getArguments.get(0).asInstanceOf[com.google.gson.JsonObject]
    val arg = new com.google.gson.JsonObject()
    arg.add("uri", lensArg.get("uri"))
    arg.add(classField, lensArg.get(classField))
    if (lensArg.has("test")) arg.add("test", lensArg.get("test"))
    arg.add("target", lensArg.getAsJsonArray("targets").get(0).getAsJsonObject.get("id"))
    try {
      // lsp4j decodes an untyped result into maps and lists
      val result = proxy.getWorkspaceService
        .executeCommand(new ExecuteCommandParams(command, java.util.List.of(arg)))
        .get(300, TimeUnit.SECONDS)
      Right(new com.google.gson.Gson().toJsonTree(result).getAsJsonObject)
    } catch {
      case e: java.util.concurrent.ExecutionException => Left(e.getCause.getMessage)
    }
  }

  /** Write a file directly on disk — NOT through the LSP. Simulates external
    * tooling (terminal vim / git checkout / echo >> file); the file watcher
    * must pick it up. */
  def writeOnDisk(relPath: String, content: String): Unit =
    os.write.over(projectRoot / os.RelPath(relPath), content)

  /** Delete a file directly on disk (external tooling again). */
  def deleteOnDisk(relPath: String): Unit =
    os.remove(projectRoot / os.RelPath(relPath))

  /** Poll `f` every `pollMs` until `pred` holds or `timeoutSec` elapses.
    * For eventually-consistent paths (watcher → index update). */
  def awaitUntil[A](timeoutSec: Long, pollMs: Long = 2000)(f: => A)(pred: A => Boolean): A = {
    val deadline = System.currentTimeMillis() + timeoutSec * 1000
    var last: A = f
    while (!pred(last) && System.currentTimeMillis() < deadline) {
      client.requireBuildServer()
      Thread.sleep(pollMs)
      last = f
    }
    if (!pred(last)) throw new AssertionError(s"awaitUntil: condition not met within ${timeoutSec}s")
    last
  }

  def close(): Unit = {
    proxy.shutdown().get(10, TimeUnit.SECONDS)
    clientWrite.close() // stdin EOF -> server launcher future completes
    serverWrite.close()
    serverListening.get(10, TimeUnit.SECONDS)
    server.cleanup() // idempotent — no-op after shutdown, safe on failure
    assertNoScalaCliDescendants()
  }

  /** BspManager.shutdown kills the whole process tree of this JVM — after
    * close(), no scala-cli BSP descendant may remain. Poll briefly: destroy +
    * OS reaping is asynchronous. Subsumes BspManagerShutdownTest's
    * "no lingering descendant processes" test.
    * During a session it means that the build server was not needed. */
  def assertNoScalaCliDescendants(): Unit = {
    def scalaCliDescendants(): Int =
      java.lang.ProcessHandle.current().descendants().iterator().asScala.count { p =>
        p.info().commandLine().orElse("").contains("scala-cli")
      }
    val deadline = System.currentTimeMillis() + 10_000
    var remaining = scalaCliDescendants()
    while (remaining > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(200)
      remaining = scalaCliDescendants()
    }
    require(remaining == 0, s"$remaining scala-cli descendant process(es) survived shutdown")
  }
}

object LspTestClient {
  /** What the build servers of `root` wrote to stderr. From the start, since that is where a crash gives its reason. */
  private def buildServerLogs(root: os.Path): String = {
    val dir = root / ".basamake" / "bsp"
    val logs = if (os.isDir(dir)) os.walk(dir).filter(_.last == "stderr.log") else Nil
    logs.map(log => s"--- $log\n${os.read.lines(log).take(200).mkString("\n")}").mkString("\n")
  }

  /** Start a BasamakeLanguageServer on `root` and return a live client. */
  def start(root: os.Path, importMode: String = "Compile on change", reconnectGraceMs: Long = 10_000): LspTestClient = {
    val client = new TestLanguageClient(() => buildServerLogs(root), reconnectGraceMs)
    client.respondToMessageRequestsWith(importMode)

    // Real OS pipes (NIO), not PipedInput/OutputStreams: the in-memory pipes
    // track the FIRST writer thread and break when LSP responses are written
    // from virtual threads (see LspTransportTest comment). OS pipes have no
    // thread tracking — same semantics as Main's real stdin/stdout wiring.
    val clientToServer = java.nio.channels.Pipe.open()
    val serverToClient = java.nio.channels.Pipe.open()
    val serverRead = java.nio.channels.Channels.newInputStream(clientToServer.source())
    val clientWrite = java.nio.channels.Channels.newOutputStream(clientToServer.sink())
    val clientRead = java.nio.channels.Channels.newInputStream(serverToClient.source())
    val serverWrite = new StdoutLikeStream(java.nio.channels.Channels.newOutputStream(serverToClient.sink()))

    val server = new BasamakeLanguageServer(root)
    val serverLauncher = LSPLauncher.createServerLauncher(server, serverRead, serverWrite)
    server.connect(serverLauncher.getRemoteProxy)

    val clientLauncher = LSPLauncher.createClientLauncher(client, clientRead, clientWrite)
    val proxy = clientLauncher.getRemoteProxy

    val serverListening = serverLauncher.startListening()
    clientLauncher.startListening()

    new LspTestClient(root, server, proxy, client, serverListening, serverWrite, clientWrite)
  }
}
