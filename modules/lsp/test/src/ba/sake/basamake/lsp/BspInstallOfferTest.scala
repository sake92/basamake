package ba.sake.basamake.lsp

import munit.FunSuite
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import org.eclipse.lsp4j.{DidOpenTextDocumentParams, InitializeParams, TextDocumentItem}
import ba.sake.basamake.config.BasamakeConfig

class BspInstallOfferTest extends FunSuite {
  private def fixture(name: String): os.Path = {
    val root = os.temp.dir(prefix = s"basamake-$name-")
    os.makeDir.all(root / "src" / "main" / "scala")
    os.write(root / "src" / "main" / "scala" / "Main.scala", "object Main")
    root
  }

  test("nearest build marker wins for nested projects") {
    val root = fixture("nearest")
    try {
      os.write(root / "build.sbt", "")
      val nested = root / "nested"
      os.makeDir.all(nested / "src")
      os.write(nested / "deder.pkl", "")
      val source = nested / "src" / "Main.scala"
      os.write(source, "object Main")

      assertEquals(BspBuildTool.nearestFor(source, root),
        Some(BspInstallCandidate(BspBuildTool.Deder, nested, os.rel / "deder.pkl")))
    } finally os.remove.all(root)
  }

  test("the message after an install says which folder") {
    val root = os.root / "workspace"
    def message(dir: os.Path, foundConfig: Boolean) =
      BspInstallCandidate(BspBuildTool.Sbt, dir, os.rel / "build.sbt").installedMessage(root, foundConfig)
    assertEquals(message(root / "hello" / "sbt", foundConfig = true), "BSP support installed for sbt in 'hello/sbt'.")
    assertEquals(message(root, foundConfig = true), "BSP support installed for sbt in the workspace root.")
    assertEquals(message(root / "sbt", foundConfig = false), "sbt completed, but no BSP configuration was found in 'sbt'.")
  }

  test("detects deder, sbt, and mill markers") {
    val root = fixture("markers")
    try {
      val source = root / "src" / "main" / "scala" / "Main.scala"
      os.write(root / "deder.pkl", "")
      assertEquals(BspBuildTool.nearestFor(source, root).map(_.tool), Some(BspBuildTool.Deder))
      os.remove(root / "deder.pkl")
      os.write(root / "build.sbt", "")
      assertEquals(BspBuildTool.nearestFor(source, root).map(_.tool), Some(BspBuildTool.Sbt))
      os.remove(root / "build.sbt")
      os.write(root / "build.mill", "")
      assertEquals(BspBuildTool.nearestFor(source, root).map(_.tool), Some(BspBuildTool.Mill))
      os.remove(root / "build.mill")
      os.write(root / "build.mill.yaml", "")
      assertEquals(BspBuildTool.nearestFor(source, root).map(_.tool), Some(BspBuildTool.Mill))
    } finally os.remove.all(root)
  }

  test("detects Scala CLI by scripts and directives, unless a build file is as close") {
    val root = os.temp.dir(prefix = "basamake-scala-cli-")
    try {
      def write(path: String, content: String = "") = os.write(root / os.RelPath(path), content, createFolders = true)
      write("deder.pkl")
      write("app/src/Main.scala", "object Main")
      write("cli/bla.scala", "// license\n\n//> using scala 3.7\n@main def bla() = ()")
      write("cli/bla2.scala", "def x = 1")
      write("cli/sub/x.sc")
      write("cli/plain/src/Y.scala", "object Y // > using")
      write("script/hello.sc")
      write("mill/build.sc")
      write("mill/foo/package.sc")
      write("mill/foo/Foo.scala", "object Foo")
      write("top.sc")
      def detect(path: String) = BspBuildTool.nearestFor(root / os.RelPath(path), root).map(c => (c.tool, c.configKey(root)))
      import BspBuildTool.*
      val expected = List(
        "app/src/Main.scala" -> (Deder, "deder.pkl"),
        "top.sc" -> (Deder, "deder.pkl"),
        "cli/bla.scala" -> (ScalaCli, "cli"),
        "cli/bla2.scala" -> (ScalaCli, "cli"),
        "cli/sub/x.sc" -> (ScalaCli, "cli"),
        "cli/plain/src/Y.scala" -> (ScalaCli, "cli"),
        "script/hello.sc" -> (ScalaCli, "script"),
        "mill/foo/Foo.scala" -> (Mill, "mill/build.sc")
      )
      expected.foreach((path, result) => assertEquals(detect(path), Some(result), path))

      os.remove(root / "deder.pkl")
      assertEquals(detect("top.sc"), Some((ScalaCli, ".")))
    } finally os.remove.all(root)
  }

  test("a project inside of another build is not set up, unless it is a part of it") {
    val root = os.temp.dir(prefix = "basamake-nested-")
    try {
      def write(path: String, content: String = "") = os.write(root / os.RelPath(path), content, createFolders = true)
      def isSetUp(path: String): Boolean = {
        val file = root / os.RelPath(path)
        BspBuildTool.nearestFor(file, root).get.isSetUp(file, root)
      }
      write("deder.pkl")
      write("src/Main.scala")
      write("cli/x.sc")
      write("mill/build.mill.yaml")
      write("mill/src/Foo.scala")
      write("sbt/build.sbt")
      write("sbt/project/build.properties")
      write("sbt/src/Main.scala")
      write("sbt/module/build.sbt")
      write("sbt/module/src/Main.scala")
      val nested = List("cli/x.sc", "mill/src/Foo.scala", "sbt/src/Main.scala")
      assert(!isSetUp("src/Main.scala"))
      nested.foreach(path => assert(!isSetUp(path), path))

      write(".bsp/deder-bsp.json")
      assert(isSetUp("src/Main.scala"))
      nested.foreach(path => assert(!isSetUp(path), path))

      write("sbt/.bsp/sbt.json")
      assert(isSetUp("sbt/src/Main.scala"))
      assert(isSetUp("sbt/module/src/Main.scala"), "a module of the sbt build")
      write("cli/.bsp/other.json")
      assert(isSetUp("cli/x.sc"), "another build tool in the same folder")
      os.remove.all(root / "cli" / ".bsp")
      write(".bsp/scala-cli.json")
      assert(isSetUp("cli/x.sc"), "part of the Scala CLI project around it")
    } finally os.remove.all(root)
  }

  test("installation commands use project wrappers when present") {
    val root = fixture("commands")
    try {
      os.write(root / "sbt", "")
      os.write(root / "mill", "")
      assertEquals(BspBuildTool.Deder.installCommand(root), List("deder", "bsp", "install"))
      assertEquals(BspBuildTool.Sbt.installCommand(root), List((root / "sbt").toString, "bspConfig"))
      assertEquals(BspBuildTool.Mill.installCommand(root), List((root / "mill").toString, "mill.bsp.BSP/install"))
    } finally os.remove.all(root)
  }

  test("a config that cannot be read is reported once, at startup and when it changes") {
    val root = fixture("broken-config")
    val config = root / ".basamake" / "config.json"
    os.write.over(config, """{"enableJdkIndexing":false,"bspOverrides":[{"enabled":true}]}""", createFolders = true)
    val client = new TestLanguageClient
    val server = new BasamakeLanguageServer(root)
    try {
      server.connect(client)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      def problems = client.shownMessages.asScala.toList.map(_.getMessage).filter(_.contains("config.json"))
      assertEquals(problems.size, 1)
      assert(problems.head.contains("bspFile"), problems.head)

      // like an editor that first empties the file, slowly
      val fixed = """{"enableJdkIndexing":false}"""
      os.write.over(config, "")
      Thread.sleep(100)
      os.write.over(config, fixed)
      Thread.sleep(2000)
      assertEquals(problems.size, 1, "neither the fixed config nor a half-written one is a problem")

      os.write.over(config, "{broken")
      val deadline = System.currentTimeMillis() + 10_000
      while (problems.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50)
      Thread.sleep(1000)
      assertEquals(problems.size, 2, "the new mistake is reported once")
    } finally {
      server.cleanup()
      os.remove.all(root)
    }
  }

  test("explicit dismissal persists and prevents later BSP-install offers") {
    val root = fixture("prompt")
    try {
      os.write(root / "deder.pkl", "")
      os.write.over(root / ".basamake" / "config.json", "{\"enableJdkIndexing\":false}", createFolders = true)
      val source = root / "src" / "main" / "scala" / "Main.scala"
      val client = new TestLanguageClient
      client.respondToMessageRequestsWith("Do not offer again")
      val server = new BasamakeLanguageServer(root)
      server.connect(client)
      server.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)

      def open(): Unit = server.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(source.toNIO.toUri.toString, "scala", 1, os.read(source))))
      open()
      val deadline = System.currentTimeMillis() + 5000
      while (client.shownMessageRequests.isEmpty && System.currentTimeMillis() < deadline) Thread.sleep(20)
      assertEquals(client.shownMessageRequests.size, 1)
      val request = client.shownMessageRequests.head
      assertEquals(request.getMessage, "No BSP configuration found for this Deder project. Install BSP support and import the build?")
      assertEquals(request.getActions.get(0).getTitle, "Import without compiling on change")
      assertEquals(request.getActions.get(1).getTitle, "Import and compile on change")
      assertEquals(request.getActions.get(2).getTitle, "Do not offer again")

      val dismissedBy = System.currentTimeMillis() + 5000
      while (!BasamakeConfig.load(root).offerInstallBlacklist.contains("deder.pkl") && System.currentTimeMillis() < dismissedBy) Thread.sleep(20)
      assert(BasamakeConfig.load(root).offerInstallBlacklist.contains("deder.pkl"))
      server.cleanup()

      val restartedClient = new TestLanguageClient
      val restarted = new BasamakeLanguageServer(root)
      restarted.connect(restartedClient)
      restarted.initialize(new InitializeParams()).get(10, TimeUnit.SECONDS)
      restarted.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(source.toNIO.toUri.toString, "scala", 1, os.read(source))))
      Thread.sleep(100)
      assertEquals(restartedClient.shownMessageRequests, Nil)

      // Manual config edits are picked up at the next file-open boundary.
      os.write.over(root / ".basamake" / "config.json", "{\"enableJdkIndexing\":false}")
      Thread.sleep(500) // allow the real workspace watcher to reload config
      restarted.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(source.toNIO.toUri.toString, "scala", 1, os.read(source))))
      val reenabledDeadline = System.currentTimeMillis() + 5000
      while (restartedClient.shownMessageRequests.isEmpty && System.currentTimeMillis() < reenabledDeadline) Thread.sleep(20)
      assertEquals(restartedClient.shownMessageRequests.size, 1)
      assert(restartedClient.shownMessageRequests.head.getMessage.contains("Deder project"))

      val nestedRoot = root / "nested"
      val nestedSource = nestedRoot / "src" / "Nested.scala"
      os.makeDir.all(nestedSource / os.up)
      os.write(nestedRoot / "build.mill", "")
      os.write(nestedSource, "object Nested")
      restarted.didOpen(new DidOpenTextDocumentParams(
        new TextDocumentItem(nestedSource.toNIO.toUri.toString, "scala", 1, os.read(nestedSource))))
      val nestedDeadline = System.currentTimeMillis() + 5000
      while (restartedClient.shownMessageRequests.size < 2 && System.currentTimeMillis() < nestedDeadline) Thread.sleep(20)
      assertEquals(restartedClient.shownMessageRequests.size, 2)
      assert(restartedClient.shownMessageRequests(1).getMessage.contains("Mill project"))
      restarted.cleanup()
    } finally os.remove.all(root)
  }
}
