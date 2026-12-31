package ba.sake.basamake.lsp

import ba.sake.basamake.RepoRoot
import java.net.URI
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import org.eclipse.lsp4j.*

class BasamakeLanguageServerTest extends FunSuite {

  private def copyFixture(name: String, testName: String): os.Path = {
    val src = RepoRoot.path / "test" / "resources" / "examples" / name
    require(os.isDir(src), s"Test fixture not found: $src")
    val dst = RepoRoot.path / "tmp" / s"lsp-${sanitize(testName)}-${System.currentTimeMillis()}"
    os.makeDir.all(dst)
    os.copy(src, dst, mergeFolders = true)
    // no JDK eager indexing in tests — it would write a minutes-long index into
    // the REAL XDG cache; config-driven, same mechanism a user would use
    os.write.over(dst / ".basamake" / "config.json",
      """{"enableJdkIndexing": false}""", createFolders = true)
    dst
  }

  private def sanitize(name: String): String =
    name.replaceAll("[^a-zA-Z0-9_-]", "-").take(60)

  private def eventually(cond: => Boolean, timeoutMs: Long = 20000): Boolean = {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!cond && System.currentTimeMillis() < deadline) Thread.sleep(50)
    cond
  }

  /** Returns (0-indexed line, 0-indexed startCharacter) for the first match of
    * `regex` in `content`. If a named group `p` exists, its start is used. */
  private def posAt(content: String, regex: String): (Int, Int) = {
    val m = java.util.regex.Pattern.compile(regex).matcher(content)
    require(m.find(), s"posAt: regex not found: /$regex/")
    val start =
      try m.start("p")
      catch { case _: IllegalArgumentException => m.start() }
    val before = content.substring(0, start)
    val line = before.count(_ == '\n')
    val lastNl = before.lastIndexOf('\n')
    val char = if lastNl < 0 then before.length else before.length - lastNl - 1
    (line, char)
  }

  /** (token, kind, message) of one ProgressParams — kind+message live on the
    * concrete Begin/Report/End classes, not on WorkDoneProgressNotification. */
  private def progressEvent(p: ProgressParams): (String, String, String) = {
    val n = p.getValue.getLeft
    val msg = n match {
      case b: WorkDoneProgressBegin  => b.getMessage
      case r: WorkDoneProgressReport => r.getMessage
      case e: WorkDoneProgressEnd    => e.getMessage
    }
    (p.getToken.getLeft, n.getKind.toString.toLowerCase, msg)
  }

  // ═══════════════════════════════════════════════════════════════
  // implementation capability
  // ═══════════════════════════════════════════════════════════════

  test("initialize advertises the standard implementation provider") {
    val root = copyFixture("nopackages", "lsp-implementation-capability")
    try {
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      val result = server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(result.getCapabilities.getImplementationProvider.getLeft.booleanValue())
    } finally os.remove.all(root)
  }

  // ═══════════════════════════════════════════════════════════════
  // rename + watched files handling
  // ═══════════════════════════════════════════════════════════════

  test("didRenameFiles: publishes empty diagnostics for the old uri") {
    val root = copyFixture("sbt", "lsp-rename-handler")
    try {
      val client = new TestLanguageClient
      val server = new BasamakeLanguageServer(root)
      server.connect(client)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val oldUri = "file:///x/old.scala"
      val newUri = "file:///x/new.scala"
      server.didRenameFiles(new RenameFilesParams(
        java.util.List.of(new FileRename(oldUri, newUri))))

      val cleared = client.diagnosticsFor(oldUri)
      assert(cleared.isEmpty,
        s"expected empty publish for old uri, got: $cleared")
    } finally os.remove.all(root)
  }

  // ═══════════════════════════════════════════════════════════════
  // hover via LSP handler
  // ═══════════════════════════════════════════════════════════════

  test("LSP hover: over getMsg call returns signature + doc + location") {
    val root = copyFixture("hover", "lsp-hover")
    try {
      os.remove.all(root / "target") // force source-only
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val mainFile = root / "src" / "main" / "scala" / "Main.scala"
      val mainText = os.read(mainFile)
      server.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(mainFile.toNIO.toUri.toString, "scala", 1, mainText)))

      val (l, c) = posAt(mainText, """utils\.(?<p>getMsg)\(\)""")
      val params = new HoverParams(new TextDocumentIdentifier(mainFile.toNIO.toUri.toString), new Position(l, c))
      val hover = server.hover(params).get(10, TimeUnit.SECONDS)

      assert(hover != null, "expected hover for getMsg")
      val md = hover.getContents.getRight.getValue
      assert(md.contains("```scala\ndef getMsg(): String\n```"), s"hover missing signature: $md")
      assert(md.contains("Returns a greeting message."), s"hover missing doc: $md")
      assert(md.contains("utils.scala:3"), s"hover missing location footer: $md")
    } finally os.remove.all(root)
  }

  test("LSP hover: over unresolved position returns null") {
    val root = copyFixture("hover", "lsp-hover-none")
    try {
      os.remove.all(root / "target")
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val mainFile = root / "src" / "main" / "scala" / "Main.scala"
      val mainText = os.read(mainFile)
      server.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(mainFile.toNIO.toUri.toString, "scala", 1, mainText)))

      // blank line — nothing under the cursor
      val params = new HoverParams(new TextDocumentIdentifier(mainFile.toNIO.toUri.toString), new Position(2, 0))
      val hover = server.hover(params).get(10, TimeUnit.SECONDS)
      assertEquals(hover, null)
    } finally os.remove.all(root)
  }

  // ═══════════════════════════════════════════════════════════════
  // Stale semanticdb: source edited after compile, goto still works
  // ═══════════════════════════════════════════════════════════════

  test("LSP stale semanticdb: goto getMsg works despite newer source file") {
    val root = copyFixture("sbt", "lsp-stale-sem")
    try {
      val mainFile = root / "src" / "main" / "scala" / "Main.scala"
      val original = os.read(mainFile)
      // Edit the source (index here is source-only — no semanticdb roots are passed)
      os.write.over(mainFile, "// edited after compile\n" + original)

      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val mainText = os.read(mainFile)
      server.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(mainFile.toNIO.toUri.toString, "scala", 1, mainText)))

      val (l, c) = posAt(mainText, """utils\.(?<p>getMsg)\(\)""")
      val params = new DefinitionParams()
      params.setTextDocument(new TextDocumentIdentifier(mainFile.toNIO.toUri.toString))
      params.setPosition(new Position(l, c))

      val result = server.definition(params).get(10, TimeUnit.SECONDS)
      val locations = result.getLeft
      assert(locations.size() > 0,
        s"stale semanticdb should fall back to source parsing, got ${locations.size()}")
      assertEquals(os.Path(URI.create(locations.get(0).getUri)).last, "utils.scala")
    } finally os.remove.all(root)
  }

  // ═══════════════════════════════════════════════════════════════
  // indexing progress via workDoneProgress
  // ═══════════════════════════════════════════════════════════════

  test("initialize: reports workspace indexing progress via workDoneProgress") {
    val root = copyFixture("nopackages", "lsp-progress")
    try {
      val client = new TestLanguageClient
      val server = new BasamakeLanguageServer(root)
      server.connect(client)

      val params = new InitializeParams()
      val caps = new ClientCapabilities()
      val win = new WindowClientCapabilities()
      win.setWorkDoneProgress(true)
      caps.setWindow(win)
      params.setCapabilities(caps)
      server.initialize(params).get(10, TimeUnit.SECONDS)

      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val tokens = client.progressNotifications.map(_.getToken.getLeft).toSet
      assert(tokens.contains("basamake-workspace"), s"workspace progress token must be created, got $tokens")

      val wsEvents = client.progressNotifications.toList
        .filter(_.getToken.getLeft == "basamake-workspace")
        .map(progressEvent)
      val kinds = wsEvents.map(_._2)
      assertEquals(kinds.head, "begin")
      assertEquals(kinds.last, "end")

      val expectedTotal = os.walk(root).count(p => p.ext == "scala" || p.ext == "java")
      val beginMsg = wsEvents.head._3
      assert(beginMsg.startsWith(s"0/$expectedTotal"),
        s"begin message should carry the total, got: $beginMsg")
    } finally os.remove.all(root)
  }

  // ═══════════════════════════════════════════════════════════════
  // .sbt build-definition navigation via LSP
  // ═══════════════════════════════════════════════════════════════

  test("LSP definition: goto core from build.sbt returns build.sbt location") {
    val root = copyFixture("sbtbuild", "lsp-sbt-goto")
    try {
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val buildFile = root / "build.sbt"
      val buildText = os.read(buildFile)
      server.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(buildFile.toNIO.toUri.toString, "scala", 1, buildText)))

      val (l, c) = posAt(buildText, """dependsOn\((?<p>core)\)""")
      val params = new DefinitionParams()
      params.setTextDocument(new TextDocumentIdentifier(buildFile.toNIO.toUri.toString))
      params.setPosition(new Position(l, c))

      val result = server.definition(params).get(10, TimeUnit.SECONDS)
      val locations = result.getLeft
      assert(locations.size() > 0, s"expected at least one location, got ${locations.size()}")
      val loc = locations.get(0)
      assertEquals(os.Path(URI.create(loc.getUri)).last, "build.sbt")
    } finally os.remove.all(root)
  }

  test("didChangeWatchedFiles: created .sbt file is indexed via the watcher gate") {
    val root = copyFixture("sbtbuild", "lsp-sbt-watched")
    try {
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      os.write.over(root / "New.sbt", "lazy val extra = project")

      val newFileUri = (root / "New.sbt").toNIO.toUri.toString
      server.didChangeWatchedFiles(new DidChangeWatchedFilesParams(
        java.util.List.of(new FileEvent(newFileUri, FileChangeType.Created))))

      // events are applied off the message thread
      def dump = os.read(root / ".basamake" / "index_sources.txt")
      assert(eventually(dump.contains("New.sbt")), s"expected New.sbt in index_sources.txt dump, got:\n$dump")
    } finally os.remove.all(root)
  }

  test("didChangeWatchedFiles: Changed events are forwarded (mixed batch still indexes created files)") {
    val root = copyFixture("sbtbuild", "lsp-sbt-watched-changed")
    try {
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      os.write.over(root / "New.sbt", "lazy val extra = project")
      val newFileUri = (root / "New.sbt").toNIO.toUri.toString
      val changedFileUri = (root / "build.sbt").toNIO.toUri.toString
      server.didChangeWatchedFiles(new DidChangeWatchedFilesParams(
        java.util.List.of(
          new FileEvent(newFileUri, FileChangeType.Created),
          new FileEvent(changedFileUri, FileChangeType.Changed))))

      // events are applied off the message thread
      def dump = os.read(root / ".basamake" / "index_sources.txt")
      assert(eventually(dump.contains("New.sbt")), s"expected New.sbt in index_sources.txt dump, got:\n$dump")
    } finally os.remove.all(root)
  }

  test("goto definition follows unsaved edits; non-file documents are ignored") {
    val root = os.temp.dir(prefix = "lsp-unsaved")
    try {
      val file = root / "src" / "A.scala"
      val saved = "object A {\n  def foo = 1\n  val x = foo\n}\n"
      os.write(file, saved, createFolders = true)
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      server.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem("untitled:Untitled-1", "scala", 1, "object U")))
      val uri = file.toNIO.toUri.toString
      server.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "scala", 1, saved)))
      server.didChange(new DidChangeTextDocumentParams(
        new VersionedTextDocumentIdentifier(uri, 2),
        java.util.List.of(new TextDocumentContentChangeEvent("// new\n// lines\n" + saved))))

      def definitionAt(line: Int, char: Int) = server.definition(
        new DefinitionParams(new TextDocumentIdentifier(uri), new Position(line, char))).get(10, TimeUnit.SECONDS).getLeft
      assertEquals(definitionAt(4, 11).get(0).getRange.getStart, new Position(3, 6))
      assert(definitionAt(0, 3).isEmpty)
    } finally os.remove.all(root)
  }

  test("outline follows unsaved edits and survives syntax errors; symbol search finds saved code") {
    val root = os.temp.dir(prefix = "lsp-symbols")
    try {
      val file = root / "src" / "A.scala"
      val saved = "package a\ntrait Shape {\n  def area: Int\n}\n"
      os.write(file, saved, createFolders = true)
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      val capabilities = server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS).getCapabilities
      assert(capabilities.getDocumentSymbolProvider.getLeft.booleanValue())
      assert(capabilities.getWorkspaceSymbolProvider.getLeft.booleanValue())
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val uri = file.toNIO.toUri.toString
      def change(text: String) = server.didChange(new DidChangeTextDocumentParams(
        new VersionedTextDocumentIdentifier(uri, 2), java.util.List.of(new TextDocumentContentChangeEvent(text))))
      def outline = server.documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri)))
        .get(10, TimeUnit.SECONDS).asScala.toList.map(_.getRight)

      assertEquals(outline.map(_.getName), List("Shape")) // not open
      server.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "scala", 1, saved)))
      change("// new\n" + saved.replace("}", "  def name: String\n}"))
      val List(shape) = outline: @unchecked
      assertEquals(shape.getKind, SymbolKind.Interface)
      assertEquals(shape.getSelectionRange, new Range(new Position(2, 6), new Position(2, 11)))
      assertEquals(shape.getChildren.asScala.toList.map(_.getName), List("area", "name"))
      change("// new\n" + saved.replace("}", "  def (\n}"))
      assertEquals(outline, List(shape))

      val found = server.symbol(new WorkspaceSymbolParams("area")).get(10, TimeUnit.SECONDS).getRight.asScala.toList
      assertEquals(found.map(s => (s.getName, s.getContainerName, s.getKind)), List(("area", "a.Shape", SymbolKind.Method)))
      assertEquals(found.head.getLocation.getLeft, new Location(uri, new Range(new Position(3, 6), new Position(3, 10))))
    } finally os.remove.all(root)
  }

  test("highlights follow unsaved edits and skip edited names") {
    val root = os.temp.dir(prefix = "lsp-highlight")
    try {
      val file = root / "A.scala"
      val saved = "object A {\n  def foo = 1\n  val x = foo\n  val y = foo\n}\n"
      os.write(file, saved)
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      val capabilities = server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS).getCapabilities
      assert(capabilities.getDocumentHighlightProvider.getLeft.booleanValue())
      assert(eventually(server.isWorkspaceIndexingDone), "workspace index should finish")

      val uri = file.toNIO.toUri.toString
      server.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "scala", 1, saved)))
      def change(text: String) = server.didChange(new DidChangeTextDocumentParams(
        new VersionedTextDocumentIdentifier(uri, 2), java.util.List.of(new TextDocumentContentChangeEvent(text))))
      def highlightsAt(line: Int, char: Int) = server.documentHighlight(
        new DocumentHighlightParams(new TextDocumentIdentifier(uri), new Position(line, char))).get(10, TimeUnit.SECONDS).asScala.toList
        .map(h => (h.getRange.getStart.getLine, h.getRange.getStart.getCharacter, h.getRange.getEnd.getCharacter, h.getKind))

      val (definition, first, second) = ((2, 6, 9, DocumentHighlightKind.Write), (3, 10, 13, DocumentHighlightKind.Read), (4, 10, 13, DocumentHighlightKind.Read))
      change("// new line\n" + saved)
      assertEquals(highlightsAt(3, 11), List(definition, first, second))
      assertEquals(highlightsAt(0, 4), Nil)
      change("// new line\n" + saved.replace("y = foo", "y = fooBar"))
      assertEquals(highlightsAt(3, 11), List(definition, first))
    } finally os.remove.all(root)
  }

  test("formatting works on the unsaved text and is registered for Scala only") {
    val root = os.temp.dir(prefix = "lsp-format")
    try {
      os.write(root / ".scalafmt.conf", "version = 3.8.3\nrunner.dialect = scala3\n")
      val file = root / "A.scala"
      os.write(file, "object Saved\n")
      val client = new TestLanguageClient
      val server = new BasamakeLanguageServer(root)
      server.connect(client)
      val params = new InitializeParams()
      val capabilities = new ClientCapabilities()
      capabilities.setTextDocument(new TextDocumentClientCapabilities())
      capabilities.getTextDocument.setFormatting(new FormattingCapabilities(true))
      capabilities.setWindow(new WindowClientCapabilities())
      capabilities.getWindow.setWorkDoneProgress(true)
      params.setCapabilities(capabilities)
      assertEquals(server.initialize(params).get(10, TimeUnit.SECONDS).getCapabilities.getDocumentFormattingProvider, null)
      server.initialized(new InitializedParams())
      val List(("textDocument/formatting", options: DocumentFormattingRegistrationOptions)) = client.registrations.asScala.toList: @unchecked
      assertEquals(options.getDocumentSelector.asScala.map(_.getLanguage).toList, List("scala"))

      val uri = file.toNIO.toUri.toString
      server.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "scala", 1, os.read(file))))
      server.didChange(new DidChangeTextDocumentParams(
        new VersionedTextDocumentIdentifier(uri, 2),
        java.util.List.of(new TextDocumentContentChangeEvent("object A {\n  val x = 1\n  val y=2\n}\n"))))
      val edits = server.formatting(new DocumentFormattingParams(new TextDocumentIdentifier(uri), new FormattingOptions(2, true)))
        .get(120, TimeUnit.SECONDS).asScala.toList
      assertEquals(edits, List(new TextEdit(new Range(new Position(2, 0), new Position(3, 0)), "  val y = 2\n")))
      server.cleanup()
    } finally os.remove.all(root)
  }

  test("clients without dynamic registration get formatting for everything") {
    val root = os.temp.dir(prefix = "lsp-format-static")
    try {
      val server = new BasamakeLanguageServer(root)
      server.connect(new TestLanguageClient)
      val capabilities = server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS).getCapabilities
      assert(capabilities.getDocumentFormattingProvider.getLeft.booleanValue())
      server.cleanup()
    } finally os.remove.all(root)
  }
}
