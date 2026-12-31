package ba.sake.basamake.lsp

import ba.sake.basamake.RepoRoot
import munit.FunSuite
import org.eclipse.lsp4j.{DiagnosticSeverity, Position, Range}
import scala.jdk.CollectionConverters.*

/** THE most important test in the project:
  * a user opens a real Scala project — .bsp discovery, BSP spawn, handshake,
  * compile, error diagnostics, fix, recompile, diagnostics clear,
  * go-to-definition — all through the real JSON-RPC transport and a real BSP
  * process. Nothing is mocked. Dep-cache isolation comes from the fixture's
  * .basamake/config.json (enableJdkIndexing=false, depsCacheRoot="deps-cache"
  * → everything stays inside the tmp copy, removed in finally). */
class LspIntegrationTest extends FunSuite {

  override def munitTimeout = scala.concurrent.duration.Duration(12, scala.concurrent.duration.MINUTES)
  // A cold scala-cli BSP can spend several minutes resolving compiler inputs on
  // a constrained CI runner. Keep the test's expectation aligned with the BSP
  // connection's 300-second cold-handshake allowance.
  private val ColdStartTimeoutSec = 600L

  // Fixed Main.scala: 42, line 3 = `    println(Utils.message)`, `Utils` at char 12.
  private val FixedMain =
    """|object Main:
       |  val broken: Int = 42
       |  def main(args: Array[String]): Unit =
       |    println(Utils.message)
       |""".stripMargin

  test("dismissing import keeps BSP stopped across open, save, and navigation over JSON-RPC") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-deferred-import")
    val client = LspTestClient.start(root, importMode = "Dismiss")
    try {
      client.initialize()
      assertEquals(client.shownMessageRequests, Nil)
      assert(!client.loggedMessages.exists(_.getMessage.startsWith("Connecting to")))
      client.open("Main.scala")
      client.awaitUntil(10, pollMs = 50) { client.shownMessageRequests.size }(_ == 1)
      assertEquals(client.shownMessageRequests.head.getActions.asScala.map(_.getTitle).toList,
        List("Don't compile on change", "Compile on change"))
      client.open("Utils.scala")
      client.replaceAndSave("Main.scala", FixedMain)
      client.awaitUntil(30, pollMs = 100) {
        client.goToDefinition("Main.scala", 3, 12)
      }(_.exists(loc => os.Path(java.net.URI.create(loc.getUri)).last == "Utils.scala"))
      Thread.sleep(700) // allow background editor and watcher work to run
      assertEquals(client.shownMessageRequests.size, 1)
      assert(!client.loggedMessages.exists(_.getMessage.startsWith("Connecting to")))
      assert(!os.exists(root / ".basamake" / "bsp"), "no BSP process or handshake metadata before import")
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("autoCompile=false imports BSP targets, follows external SemanticDB, and re-enables without reconnecting") {
    import ba.sake.basamake.bsp.BspTargetData
    import ba.sake.tupson.{given, *}
    import scala.meta.internal.semanticdb.{Language, Schema, TextDocument, TextDocuments, SymbolOccurrence, Range => SdbRange}

    val root = BspProjectFixture.prepare("simple", "lsp-e2e-external-build")
    val config = root / ".basamake" / "config.json"
    def writeConfig(enabled: Boolean): Unit = os.write.over(config,
      s"""{"enableJdkIndexing":false,"depsCacheRoot":"${root / "deps-cache"}","bspOverrides":[{"bspFile":".bsp/scala-cli.json","enabled":true,"autoCompile":$enabled}]}""")
    writeConfig(false)
    val main = "object Main:\n  def main(args: Array[String]): Unit =\n    println(ext.message)\n"
    os.write.over(root / "Main.scala", main)
    val client = LspTestClient.start(root, importMode = "Dismiss")
    try {
      client.initialize()
      client.open("Main.scala")
      client.open("Utils.scala")
      client.awaitUntil(ColdStartTimeoutSec, pollMs = 100) {
        client.loggedMessages.count(_.getMessage.startsWith("Connected to"))
      }(_ == 1)
      assertEquals(client.shownMessageRequests, Nil, "a saved import mode connects without asking")
      val dataFiles = client.awaitUntil(30, pollMs = 100) {
        os.walk(root / ".basamake" / "bsp").filter(_.last == "data.json")
      }(_.nonEmpty)
      assert(dataFiles.nonEmpty, "cold handshake persists metadata without a compile")
      val data = os.read(dataFiles.head).parseJson[BspTargetData]
      val target = data.targets.head
      assert(client.goToDefinition("Main.scala", 2, 18).isEmpty, "ext.message has no source-only definition")
      client.replaceAndSave("Main.scala", main)

      // Simulate output published by an external compiler in the real BSP target's directory.
      val sourceRoot = target.sourceRootDir
      val semDir = target.semanticdbDir
      val doc = TextDocument(schema = Schema.SEMANTICDB4,
        uri = (root / "Main.scala").relativeTo(sourceRoot).toString, text = main, language = Language.SCALA,
        occurrences = List(SymbolOccurrence(symbol = "_empty_/Utils.message().",
          range = Some(SdbRange(2, 16, 2, 23)), role = SymbolOccurrence.Role.REFERENCE)))
      val output = semDir / "META-INF" / "semanticdb" / "Main.scala.semanticdb"
      os.write.over(output, TextDocuments(List(doc)).toByteArray, createFolders = true)
      client.awaitUntil(30, pollMs = 100) {
        client.goToDefinition("Main.scala", 2, 18)
      }(_.exists(loc => os.Path(java.net.URI.create(loc.getUri)).last == "Utils.scala"))
      assert(!client.loggedMessages.exists(_.getMessage.startsWith("Compiled")), clues(client.loggedMessages.map(_.getMessage)))
      os.remove(output)
      client.awaitUntil(30, pollMs = 100) { client.goToDefinition("Main.scala", 2, 18) }(_.isEmpty)

      writeConfig(true)
      Thread.sleep(1000) // allow the real config watcher to apply the live setting
      client.replaceAndSave("Main.scala", os.read(RepoRoot.path / "test" / "resources" / "projects" / "simple" / "Main.scala"))
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)
      client.awaitUntil(ColdStartTimeoutSec, pollMs = 100) {
        client.loggedMessages.exists(_.getMessage.startsWith("Compiled"))
      }(identity)
      assertEquals(client.loggedMessages.count(_.getMessage.startsWith("Connected to")), 1, "toggle preserves the BSP process")
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("a build server that dies at startup fails the waiting test right away, with the reason") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-dead-server")
    val script = "echo the reason >&2; for i in 1 2 3 4 5 6 7 8; do echo at frame $i >&2; done; exit 1"
    os.write.over(root / ".bsp" / "scala-cli.json",
      s"""{"name": "scala-cli", "argv": ["sh", "-c", "$script"], "version": "1", "bspVersion": "2.1.0", "languages": ["scala"]}""")
    val client = LspTestClient.start(root, reconnectGraceMs = 500)
    try {
      client.initialize()
      client.open("Main.scala")
      val waits = List[() => Any](
        () => client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = 30),
        () => client.awaitCompileSucceeded(30),
        () => client.awaitUntil(30, pollMs = 100)(client.codeLensRefreshes)(_ > 0)
      )
      waits.foreach { wait =>
        val error = intercept[AssertionError](wait())
        assert(error.getMessage.contains("exited with code 1"), error.getMessage)
        assert(error.getMessage.contains("the reason"), error.getMessage)
      }
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("doctor: build server not running → connected, with its modules; restart; stop; a failure and its reason") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-doctor")
    val client = LspTestClient.start(root, reconnectGraceMs = 500)
    def server() = client.doctor().getAsJsonArray("buildServers").get(0).getAsJsonObject
    try {
      client.initialize()
      assertEquals(server().get("state").getAsString, "notRunning")
      assertEquals(server().get("bspFile").getAsString, ".bsp/scala-cli.json")

      client.open("Main.scala")
      client.awaitCompileSucceeded(ColdStartTimeoutSec)
      val connected = client.awaitUntil(30, pollMs = 200)(server())(_.get("state").getAsString == "connected")
      val modules = connected.getAsJsonArray("modules").asScala.toList.map(_.getAsJsonObject)
      assert(modules.nonEmpty)
      modules.foreach { module =>
        assertEquals(module.get("scalaVersion").getAsString, "3.3.6")
        assert(!module.has("compilerProblem") || module.get("compilerProblem").isJsonNull, module.toString)
      }
      client.awaitUntil(30, pollMs = 200)(server())(
        _.getAsJsonArray("modules").asScala.exists(_.getAsJsonObject.get("preciseNavigation").getAsBoolean))

      def buildServerPids() = java.lang.ProcessHandle.current().children().iterator().asScala.map(_.pid).toSet
      val before = buildServerPids()
      assertEquals(client.restartBuildServer(".bsp/scala-cli.json"), Right(()))
      assertEquals(server().get("state").getAsString, "connected")
      assert(buildServerPids().intersect(before).isEmpty, "the old process is gone")
      assert(client.restartBuildServer(".bsp/other.json").isLeft)

      val restarted = buildServerPids() -- before
      assertEquals(client.stopBuildServer(".bsp/scala-cli.json"), Right(()))
      assertEquals(server().get("state").getAsString, "stopped")
      assert(buildServerPids().intersect(restarted).isEmpty, "the process is gone")
      client.replaceAndSave("Main.scala", os.read(root / "Main.scala") + "\n// changed\n")
      Thread.sleep(2000)
      assertEquals(server().get("state").getAsString, "stopped", "a save does not start it")
      assertEquals(client.restartBuildServer(".bsp/scala-cli.json"), Right(()))
      assertEquals(server().get("state").getAsString, "connected")

      os.write.over(root / ".bsp" / "scala-cli.json",
        """{"name": "scala-cli", "argv": ["sh", "-c", "echo disk full >&2; exit 1"], "version": "1", "bspVersion": "2.1.0", "languages": ["scala"]}""")
      client.awaitUntil(30, pollMs = 200)(server())(_.get("state").getAsString == "notRunning")
      assert(client.restartBuildServer(".bsp/scala-cli.json").left.exists(_.contains("disk full")))
      assertEquals(server().get("state").getAsString, "failed")
      assert(server().get("problem").getAsString.contains("disk full"), server().toString)
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("open → BSP → compile → error → fix → recompile → clear → definition") {
    val root = BspProjectFixture.prepare("errors", "lsp-e2e-errors")
    val client = LspTestClient.start(root)
    try {
      client.initialize()

      client.open("Main.scala")

      // Real BSP compile triggered by didOpen: the error must reach the client.
      // Cold BSP spawn + first-compile dependency resolution.
      val errs = client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = ColdStartTimeoutSec)
      assert(
        errs.exists(_.getSeverity == DiagnosticSeverity.Error),
        s"expected an Error-severity diagnostic, got: ${errs.map(_.getMessage)}")

      // Fix the file, save: BSP recompiles, diagnostics clear.
      client.replaceAndSave("Main.scala", FixedMain)
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = 120)

      // Navigation works on the fixed workspace: Utils.message resolves into Utils.scala.
      val locs = client.goToDefinition("Main.scala", line = 3, char = 12)
      assert(locs.nonEmpty, "expected a definition for Utils.message")
      assertEquals(os.Path(java.net.URI.create(locs.head.getUri)).last, "Utils.scala")

      client.printTimings()
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("warm workflow: edit → compile → definition → references → hover") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-warm")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")
      client.open("Utils.scala")
      // minPublishCount=1: the FIRST compile must have run AND be clean —
      // without the count guard an empty await passes before any compile.
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)

      // Round 2: edit + save, still clean, then all three navigation requests.
      client.replaceAndSave("Main.scala",
        """|object Main:
           |  def main(args: Array[String]): Unit =
           |    println(Utils.add(Utils.add(2, 3), 4))
           |""".stripMargin)
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = 120, minPublishCount = 2)
      // The diagnostics await above can pass on the open-compile's start-clear
      // publishes before the edited file was compiled; references need the
      // round-2 semanticdb, so wait for an actually completed compile.
      client.awaitCompileSucceeded()

      // `Utils.add` on line 2: `    println(Utils.add(...)` — `Utils` at char 12, `add` at char 18.
      val defs = client.goToDefinition("Main.scala", line = 2, char = 18)
      assert(defs.nonEmpty, "expected definition for Utils.add")
      assertEquals(os.Path(java.net.URI.create(defs.head.getUri)).last, "Utils.scala")
      // JSON-RPC round-trip fidelity (subsumes LspTransportTest's position check):
      // `def add` is on 0-based line 2 of Utils.scala.
      assert(defs.head.getRange != null, "definition must carry a range")
      assertEquals(defs.head.getRange.getStart.getLine, 2, "definition line must survive the JSON-RPC round-trip")

      val refs = client.findReferences("Main.scala", line = 2, char = 18, includeDeclaration = false)
      assert(refs.size >= 2, s"expected both call sites of Utils.add, got ${refs.size}")
      assert(refs.forall(r => os.Path(java.net.URI.create(r.getUri)).last == "Main.scala"),
        "all references must be in Main.scala")

      val hov = client.hover("Utils.scala", line = 2, char = 6) // `def add` — `add` at char 6
      assert(hov.exists(h => h.getContents != null && h.getContents.getRight != null
        && !h.getContents.getRight.getValue.isEmpty), "expected non-empty hover on Utils.add")

      client.printTimings()
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("completion and signature help: real LSP request uses the active BSP target compiler") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-completion")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")
      client.open("Utils.scala")
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)
      client.awaitCompileSucceeded()

      // The cursor is immediately after `Utils.` in the valid fixture source;
      // the editor has not changed the file, so this isolates completion from
      // the compile/diagnostics lifecycle.
      val completions = client.completion("Main.scala", line = 2, char = 18)
      val labels = completions.getItems.asScala.map(_.getLabel).toSet
      assert(labels.exists(_.startsWith("add(")), s"expected add completion, got: $labels")
      assert(labels.exists(_.startsWith("message")), s"expected message completion, got: $labels")

      val callLine = os.read.lines(root / "Main.scala").indexWhere(_.contains("Utils.add("))
      val inCall = os.read.lines(root / "Main.scala")(callLine).indexOf("Utils.add(") + "Utils.add(".length
      val help = client.signatureHelp("Main.scala", callLine, inCall)
      assert(help.exists(_.getSignatures.asScala.exists(_.getLabel.startsWith("add("))), s"expected the signature of add, got: $help")
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("quick fixes: compile error → missing members are implemented; an inferred type is inserted") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-quick-fixes")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")
      client.awaitCompileSucceeded(ColdStartTimeoutSec)
      os.write(root / "Shapes.scala", "")
      client.open("Shapes.scala")
      client.replaceAndSave("Shapes.scala",
        """trait Shape { def area: Int }
          |class Square extends Shape {
          |  val side = 2
          |}
          |""".stripMargin)
      val errors = client.awaitDiagnostics("Shapes.scala", _.nonEmpty, timeoutSec = 120)

      val fixes = client.codeActions("Shapes.scala", errors.head.getRange, errors)
      assertEquals(fixes.map(_.getTitle), List("Implement missing members"), errors.toString)
      assert(fixes.head.getEdit.getChanges.asScala.values.flatMap(_.asScala).exists(_.getNewText.contains("def area: Int")))

      val onSide = new Range(new Position(2, 7), new Position(2, 7))
      assertEquals(client.codeActions("Shapes.scala", onSide).map(_.getTitle), List("Insert inferred type"))
      assertEquals(client.codeActions("Shapes.scala", onSide, only = Some("refactor")).size, 1)
      assertEquals(client.codeActions("Shapes.scala", onSide, only = Some("source.organizeImports")), Nil)
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("broken → fixed → broken again (diagnostics track the source)") {
    val root = BspProjectFixture.prepare("errors", "lsp-e2e-cycle")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")

      val brokenMain = os.read(root / "Main.scala") // the committed broken version
      client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = ColdStartTimeoutSec)

      client.replaceAndSave("Main.scala", FixedMain)
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = 120, minPublishCount = 2)
      // scala-cli's BSP retries a failed compile task; the retry can swallow a
      // save made mid-compile (it compiles its stale file state and returns OK).
      // Wait for a compile that actually COMPLETED before re-breaking, so the
      // next save triggers a fresh compile of the broken content.
      client.awaitCompileSucceeded()

      client.replaceAndSave("Main.scala", brokenMain)
      client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = 120, minPublishCount = 3)

      client.printTimings()
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("file created on disk → watcher picks it up → definition works; deletion → clean compile") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-watch")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)

      // External tooling creates Extra.scala (no LSP notifications at all).
      client.writeOnDisk("Extra.scala",
        """|object Extra:
           |  def extraValue: Int = 99
           |""".stripMargin)

      // Use it and save: the BSP compile can only succeed if it saw the new
      // file; goto-def can only resolve if the index saw it too.
      client.replaceAndSave("Main.scala",
        """|object Main:
           |  def main(args: Array[String]): Unit =
           |    println(Extra.extraValue)
           |""".stripMargin)
      // Gate on the COMPILE completing, not on diagnostics: scala-cli publishes
      // diagnostics only when the per-URI state changes, so a second clean
      // compile emits no new publish at all. A failing compile would instead
      // publish errors and never send the Info "Compiled" message.
      client.awaitCompileSucceeded()

      // Watcher → index is eventually consistent: poll goto-def briefly.
      // Line 2, char 12 = `Extra` in `    println(Extra.extraValue)`.
      val defs = client.awaitUntil(90) {
        client.goToDefinition("Main.scala", line = 2, char = 12)
      }(_.nonEmpty)
      assertEquals(os.Path(java.net.URI.create(defs.head.getUri)).last, "Extra.scala")

      // External deletion + remove the usage: compile must stay clean.
      client.deleteOnDisk("Extra.scala")
      client.replaceAndSave("Main.scala",
        """|object Main:
           |  def main(args: Array[String]): Unit =
           |    println("done")
           |""".stripMargin)
      client.awaitCompileSucceeded()
      // Sanity: no diagnostics were ever reported for the edited file.
      assert(client.awaitDiagnostics("Main.scala", _ => true, timeoutSec = 10).isEmpty,
        "expected no diagnostics after the deletion phase")

      client.printTimings()
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("BSP killed → next save respawns it → recompile → diagnostics flow again") {
    val root = BspProjectFixture.prepare("errors", "lsp-e2e-restart")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Main.scala")

      val brokenMain = os.read(root / "Main.scala")
      client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = ColdStartTimeoutSec)

      // Fix once (clean state).
      client.replaceAndSave("Main.scala", FixedMain)
      client.awaitDiagnostics("Main.scala", _.isEmpty, timeoutSec = 120, minPublishCount = 2)
      client.awaitCompileSucceeded()

      // Kill the BSP process out from under basamake (crash simulation).
      killScalaCliDescendants()

      // User keeps working: break the file again and save. Basamake must
      // detect the dead connection (3s ping timeout), respawn, recompile,
      // and deliver diagnostics.
      client.replaceAndSave("Main.scala", brokenMain)
      client.awaitDiagnostics("Main.scala", _.nonEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 3)

      client.printTimings()
    } finally {
      client.close() // also verifies the respawned BSP is killed at shutdown
      BspProjectFixture.remove(root)
    }
  }

  /** Forcibly destroy scala-cli descendant processes of this JVM (the BSP
    * server runs as a child of the in-process test server). Suites run
    * sequentially, so no other test can be affected. */
  private def killScalaCliDescendants(): Unit = {
    val killed = java.lang.ProcessHandle.current().descendants().iterator().asScala.count { p =>
      val cmd = p.info().commandLine().orElse("")
      val isScalaCli = cmd.contains("scala-cli")
      if (isScalaCli) { p.destroyForcibly(); true } else false
    }
    assert(killed > 0, "expected at least one scala-cli BSP descendant process to kill")
    Thread.sleep(500) // let the OS reap; the ping (not the sleep) drives recovery
  }

  test("multi-BSP workspace: files route to the correct BSP") {
    val root = BspProjectFixture.prepareMultiProject("multi-bsp", "lsp-e2e-multibsp")
    val client = LspTestClient.start(root)
    try {
      client.initialize()

      client.open("project-a/MainA.scala")
      client.open("project-b/MainB.scala")

      // minPublishCount=1: BOTH compiles must have run and be clean.
      client.awaitDiagnostics("project-a/MainA.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)
      client.awaitDiagnostics("project-b/MainB.scala", _.isEmpty, timeoutSec = ColdStartTimeoutSec, minPublishCount = 1)

      // UtilsA.valueA in MainA line 2 char 12 → resolves inside project-a only.
      val defsA = client.goToDefinition("project-a/MainA.scala", line = 2, char = 12)
      assert(defsA.nonEmpty, "expected definition for UtilsA.valueA")
      val uriA = java.net.URI.create(defsA.head.getUri).toString
      assert(uriA.contains("project-a") && uriA.endsWith("UtilsA.scala"), s"routed wrong: $uriA")

      val defsB = client.goToDefinition("project-b/MainB.scala", line = 2, char = 12)
      assert(defsB.nonEmpty, "expected definition for UtilsB.valueB")
      val uriB = java.net.URI.create(defsB.head.getUri).toString
      assert(uriB.contains("project-b") && uriB.endsWith("UtilsB.scala"), s"routed wrong: $uriB")

      client.printTimings()
    } finally {
      client.close() // verifies BOTH scala-cli BSPs are killed at shutdown
      BspProjectFixture.remove(root)
    }
  }

  test("run lens: compile → lens on the main → resolved command really runs → compile error is reported") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-run")
    os.write(root / "Hello.scala",
      """|package greetings
         |
         |@main def hello(): Unit = println("hello from @main")
         |""".stripMargin)
    val client = LspTestClient.start(root)
    def run(relPath: String): String = {
      val command = client.resolveRun(client.codeLenses(relPath).head).fold(fail(_), identity)
      def strings(name: String) = command.getAsJsonArray(name).asScala.map(_.getAsString).toList
      os.proc(command.get("java").getAsString, strings("jvmOptions"), command.get("mainClass").getAsString)
        .call(
          cwd = os.Path(command.get("cwd").getAsString),
          env = Map("CLASSPATH" -> strings("classpath").mkString(java.io.File.pathSeparator))
        ).out.text().trim
    }
    try {
      client.initialize(runCommands = true)
      client.open("Main.scala")
      val lenses = client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses("Main.scala"))(_.nonEmpty)
      assertEquals(lenses.map(l => (l.getCommand.getCommand, l.getRange.getStart.getLine)), List(("basamake.run", 0)))
      assert(client.codeLensRefreshes > 0, "the editor is told to ask for lenses again")
      assertEquals(client.codeLenses("Hello.scala").map(_.getRange.getStart.getLine), List(2))
      assertEquals(client.codeLenses("Utils.scala"), Nil)

      assertEquals(run("Main.scala"), "hello from utils\n5")
      assertEquals(run("Hello.scala"), "hello from @main")

      client.replaceAndSave("Main.scala", "object Main:\n  def main(args: Array[String]): Unit = println(nope)\n")
      val error = client.resolveRun(client.codeLenses("Main.scala").head)
      assertEquals(error.map(_ => ()), Left("Cannot run Main: compilation failed."))
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("run lens: scripts, also of the same name in another folder, and after an edit") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-run-script")
    os.remove(root / "Main.scala")
    os.write(root / "hello.sc", "// a script\nprintln(\"root \" + args.toList)\n")
    os.write(root / "my-dir" / "hello.sc", "println(\"nested\")\n", createFolders = true)
    val client = LspTestClient.start(root)
    def run(relPath: String, args: String*): String = {
      val lenses = client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses(relPath))(_.nonEmpty)
      assertEquals(lenses.map(_.getRange.getStart.getLine), List(0), relPath)
      val command = client.resolveRun(lenses.head).fold(fail(_), identity)
      val classpath = command.getAsJsonArray("classpath").asScala.map(_.getAsString).mkString(java.io.File.pathSeparator)
      os.proc(command.get("java").getAsString, "-cp", classpath, command.get("mainClass").getAsString, args)
        .call(cwd = os.Path(command.get("cwd").getAsString)).out.text().trim
    }
    try {
      client.initialize(runCommands = true)
      client.open("hello.sc")
      assertEquals(run("hello.sc", "x", "y"), "root List(x, y)")
      assertEquals(run("my-dir/hello.sc"), "nested")
      client.replaceAndSave("hello.sc", "println(\"edited\")\n")
      assertEquals(run("hello.sc"), "edited")
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("projects inside of another build are offered, and a main class of the imported one gets a lens") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-scala-cli-offer")
    // the outer build, which does not have the module
    os.remove(root / ".bsp" / "scala-cli.json")
    os.write(root / ".bsp" / "outer.json",
      """{"name": "outer", "argv": ["false"], "version": "1", "bspVersion": "2.1.0", "languages": ["scala"]}""")
    os.write(root / "cli" / "app.scala", "//> using scala 3.7.4\n\n@main def app(): Unit = println(1)\n", createFolders = true)
    os.write(root / "mill" / "build.mill.yaml", "", createFolders = true)
    os.write(root / "mill" / "src" / "Foo.scala", "object Foo\n", createFolders = true)
    val client = LspTestClient.start(root, importMode = "Import and compile on change")
    try {
      client.initialize(runCommands = true)
      client.open("cli/app.scala")
      val lenses = client.awaitUntil(120, pollMs = 200)(client.codeLenses("cli/app.scala"))(_.nonEmpty)
      assertEquals(lenses.map(_.getRange.getStart.getLine), List(2))
      assertEquals(client.shownMessageRequests.map(_.getMessage),
        List("The folder 'cli' looks like a Scala CLI project. Install BSP support and import the build?"))
      // a build that is not installed: only the offer matters
      client.respondToMessageRequestsWith("Dismiss")
      client.open("mill/src/Foo.scala")
      client.awaitUntil(10, pollMs = 50)(client.shownMessageRequests.size)(_ == 2)
      assertEquals(client.shownMessageRequests.last.getMessage,
        "No BSP configuration found for the Mill project in 'mill'. Install BSP support and import the build?")
      assert(!client.loggedMessages.exists(_.getMessage.contains("outer")), clues(client.loggedMessages.map(_.getMessage)))
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("navigation of a Java class without a package") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-java-default-package")
    os.write(root / "Dzava.java",
      """|public class Dzava {
         |    public void dzava() {
         |        int a = 2;
         |        int sum = a + a;
         |        hmm();
         |    }
         |    void hmm() {}
         |}
         |""".stripMargin)
    os.write(root / "UseDzava.scala", "class UseDzava extends Dzava {\n  new Dzava().dzava()\n  override def dzava(): Unit = ()\n}\n")
    val client = LspTestClient.start(root)
    def definition(relPath: String, line: Int, char: Int): List[(String, Int)] =
      client.goToDefinition(relPath, line, char).map(l => (os.Path(java.net.URI.create(l.getUri)).last, l.getRange.getStart.getLine)).toList
    try {
      client.initialize(implementationLenses = true)
      client.open("Dzava.java")
      client.open("UseDzava.scala")
      // the lenses come from compiler output, so it is indexed now
      client.awaitUntil(60, pollMs = 200)(client.codeLenses("Dzava.java"))(_.size == 2)
      assertEquals(definition("Dzava.java", 3, 18), List(("Dzava.java", 2)), "local variable")
      assertEquals(definition("Dzava.java", 4, 9), List(("Dzava.java", 6)), "method")
      assertEquals(definition("UseDzava.scala", 1, 7), List(("Dzava.java", 0)), "class from Scala")
      assertEquals(definition("UseDzava.scala", 1, 15), List(("Dzava.java", 1)), "method from Scala")
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("run lens: after a restart, an unchanged app runs without the build server, an edited one is compiled") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-run-instant")
    def session(body: LspTestClient => Unit): Unit = {
      val client = LspTestClient.start(root)
      try {
        client.initialize(runCommands = true)
        body(client)
      } finally client.close()
    }
    def run(client: LspTestClient): String = {
      val lens = client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses("Main.scala"))(_.nonEmpty).head
      val command = client.resolveRun(lens).fold(fail(_), identity)
      val classpath = command.getAsJsonArray("classpath").asScala.map(_.getAsString).mkString(java.io.File.pathSeparator)
      os.proc(command.get("java").getAsString, "-cp", classpath, command.get("mainClass").getAsString)
        .call(cwd = os.Path(command.get("cwd").getAsString)).out.text().trim
    }
    try {
      session { client =>
        client.open("Main.scala")
        assertEquals(run(client), "hello from utils\n5")
      }
      session { client =>
        assertEquals(run(client), "hello from utils\n5")
        client.assertNoScalaCliDescendants()

        val utils = root / "Utils.scala"
        os.write.over(utils, os.read(utils).replace("hello from utils", "hello again"))
        assertEquals(run(client), "hello again\n5")
      }
    } finally BspProjectFixture.remove(root)
  }

  test("test lens: compile → lens on each suite and test → resolved command really runs them, also failing ones") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-test")
    os.write(root / "deps.scala", "//> using test.dep org.scalameta::munit::1.0.4\n//> using test.dep org.scalatest::scalatest::3.2.19\n")
    os.write(root / "MunitSuite.test.scala",
      """|package checks
         |
         |class MunitSuite extends munit.FunSuite {
         |  test("good") { println("munit ran") }
         |  test("good (2)") { println("second ran") }
         |}
         |""".stripMargin)
    os.write(root / "ScalaTestSuite.test.scala",
      """|package checks
         |
         |class ScalaTestSuite extends org.scalatest.funsuite.AnyFunSuite {
         |  test("bad one") { assert(1 == 2) }
         |}
         |""".stripMargin)
    val client = LspTestClient.start(root)
    /** @param lens 0 for the suite, then its tests */
    def run(relPath: String, lens: Int = 0): os.CommandResult = {
      val command = client.resolveTest(client.codeLenses(relPath)(lens)).fold(fail(_), identity)
      def strings(name: String) = command.getAsJsonArray(name).asScala.map(_.getAsString).toList
      os.proc(command.get("java").getAsString, strings("jvmOptions"), command.get("mainClass").getAsString, strings("arguments"))
        .call(
          cwd = os.Path(command.get("cwd").getAsString),
          env = Map("CLASSPATH" -> strings("classpath").mkString(java.io.File.pathSeparator)),
          check = false
        )
    }
    try {
      client.initialize(testCommands = true, singleTests = true)
      client.open("MunitSuite.test.scala")
      val lenses = client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses("MunitSuite.test.scala"))(_.nonEmpty)
      assertEquals(lenses.map(l => (l.getCommand.getCommand, l.getCommand.getTitle, l.getRange.getStart.getLine)), List(2, 3, 4).map(("basamake.test", "▶ Test", _)))
      assertEquals(client.codeLenses("Main.scala"), Nil, "no Run lens without runCommands")

      val passed = run("MunitSuite.test.scala")
      assertEquals(passed.exitCode, 0)
      assert(passed.out.text().contains("munit ran"), passed.out.text())
      val failed = run("ScalaTestSuite.test.scala")
      assertEquals(failed.exitCode, 1)
      assert(failed.out.text().contains("bad one *** FAILED ***"), failed.out.text())
      val single = run("MunitSuite.test.scala", lens = 2)
      assertEquals(single.exitCode, 0)
      assert(single.out.text().contains("second ran") && !single.out.text().contains("munit ran"), single.out.text())
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("formatting: only the badly formatted line is sent back") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-format")
    os.write(root / ".scalafmt.conf", "version = 3.8.3\nrunner.dialect = scala3\n")
    os.write(root / "Ugly.scala", "object Ugly {\n  val a = 1\n  val b=2\n}\n")
    val client = LspTestClient.start(root)
    try {
      client.initialize()
      client.open("Ugly.scala")
      assertEquals(client.format("Ugly.scala").map(e => (e.getRange.getStart.getLine, e.getRange.getEnd.getLine, e.getNewText)), List((2, 3, "  val b = 2\n")))
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("implementation lens: compile → lens on the trait and its def → click finds them → new implementation is counted") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-implementations")
    os.write(root / "Shape.scala", "trait Shape {\n  def area: Double\n}\n")
    val circle = "class Circle extends Shape {\n  def area: Double = 3\n}\n"
    os.write(root / "Circle.scala", circle)
    val client = LspTestClient.start(root)
    def titles = client.codeLenses("Shape.scala").map(l => (l.getRange.getStart.getLine, l.getCommand.getTitle))
    try {
      client.initialize(implementationLenses = true)
      client.open("Shape.scala")
      client.open("Circle.scala")
      client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(titles)(_ == List((0, "1 implementation"), (1, "1 implementation")))
      assert(client.codeLensRefreshes > 0, "the editor is told to ask for lenses again")
      assertEquals(client.codeLenses("Main.scala"), Nil, "run lenses are a separate opt-in")

      val command = client.codeLenses("Shape.scala").last.getCommand
      assertEquals(command.getCommand, "basamake.showImplementations")
      val position = command.getArguments.get(0).asInstanceOf[com.google.gson.JsonObject].getAsJsonObject("position")
      val locations = client.goToImplementation("Shape.scala", position.get("line").getAsInt, position.get("character").getAsInt)
      assertEquals(locations.map(l => (l.getUri.split('/').last, l.getRange.getStart.getLine)), List(("Circle.scala", 1)))

      val refreshesBefore = client.codeLensRefreshes
      client.replaceAndSave("Circle.scala", circle + "class Square extends Shape {\n  def area: Double = 4\n}\n")
      client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(titles)(_ == List((0, "2 implementations"), (1, "2 implementations")))
      client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLensRefreshes)(_ > refreshesBefore)
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("parent lens: compile → lens on the overriding def → click finds the overridden one") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-parent")
    os.write(root / "Shape.scala", "trait Shape {\n  def area: Double\n}\n")
    os.write(root / "Circle.scala", "class Circle extends Shape {\n  def area: Double = 3\n}\n")
    val client = LspTestClient.start(root)
    try {
      client.initialize(parentLenses = true)
      client.open("Circle.scala")
      val lenses = client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses("Circle.scala"))(_.nonEmpty)
      assertEquals(
        lenses.map(l => (l.getRange.getStart.getLine, l.getCommand.getTitle, l.getCommand.getCommand)),
        List((1, "↑ Shape.area", "basamake.showParent"))
      )
      assertEquals(client.codeLenses("Shape.scala"), Nil)
      // the editor turns "the definition is right here" into find references
      val self = client.goToDefinition("Circle.scala", line = 0, char = 8)
      assertEquals(self.map(l => (l.getUri.split('/').last, l.getRange.getStart.getLine)), List(("Circle.scala", 0)))
      val parent = client.resolveParent(lenses.head)
      assertEquals((parent.getUri.split('/').last, parent.getRange.getStart.getLine), ("Shape.scala", 1))
    } finally {
      client.close()
      BspProjectFixture.remove(root)
    }
  }

  test("run lens: with autoCompile off, already compiled output is enough") {
    val root = BspProjectFixture.prepare("simple", "lsp-e2e-run-external")
    def lensesAfterStart(): Unit = {
      val client = LspTestClient.start(root)
      try {
        client.initialize(runCommands = true)
        client.open("Main.scala")
        client.awaitUntil(ColdStartTimeoutSec, pollMs = 200)(client.codeLenses("Main.scala"))(_.size == 1)
      } finally client.close()
    }
    try {
      lensesAfterStart() // compiles
      os.write.over(root / ".basamake" / "config.json",
        """{"enableJdkIndexing":false,"depsCacheRoot":"deps-cache","bspOverrides":[{"bspFile":".bsp/scala-cli.json","enabled":true,"autoCompile":false}]}""")
      lensesAfterStart()
    } finally BspProjectFixture.remove(root)
  }
}
