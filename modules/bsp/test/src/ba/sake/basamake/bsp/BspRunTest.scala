package ba.sake.basamake.bsp

import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import ch.epfl.scala.bsp4j.*
import com.google.gson.JsonParser
import munit.FunSuite
import ba.sake.basamake.index.indexing.SemanticdbDirs

class BspRunTest extends FunSuite {

  private val jvm = new BuildTargetIdentifier("//jvm")
  private val js = new BuildTargetIdentifier("//js")

  private class RunServer extends MockBuildServer with ScalaBuildServer with JvmBuildServer {
    val compiles = new AtomicInteger()
    val mainRequests = new java.util.concurrent.CopyOnWriteArrayList[List[BuildTargetIdentifier]]()
    @volatile var compileStatus = StatusCode.OK
    override def buildTargetCompile(p: CompileParams) = {
      compiles.incrementAndGet()
      CompletableFuture.completedFuture(new CompileResult(compileStatus))
    }
    override def buildTargetScalaMainClasses(p: ScalaMainClassesParams) = {
      mainRequests.add(p.getTargets.asScala.toList)
      val main = new ScalaMainClass("a.Main", java.util.List.of(), java.util.List.of())
      CompletableFuture.completedFuture(new ScalaMainClassesResult(
        p.getTargets.asScala.map(t => new ScalaMainClassesItem(t, java.util.List.of(main))).asJava))
    }
    override def buildTargetScalaTestClasses(p: ScalaTestClassesParams) = new CompletableFuture()
    override def buildTargetJvmTestEnvironment(p: JvmTestEnvironmentParams) = new CompletableFuture()
    override def buildTargetJvmCompileClasspath(p: JvmCompileClasspathParams) = new CompletableFuture()
    override def buildTargetJvmRunEnvironment(p: JvmRunEnvironmentParams) =
      CompletableFuture.completedFuture(new JvmRunEnvironmentResult(p.getTargets.asScala.map(t =>
        // scala-cli sends a plain path as the working directory, others a URI
        new JvmEnvironmentItem(t, java.util.List.of("file:///libs/a.jar"), java.util.List.of("-Xmx1g"), "/work", java.util.Map.of("K", "V"))).asJava))
  }

  private def withConnection(autoCompile: Boolean, runEnvironment: Boolean = true)(test: (BspConnection, RunServer, os.Path) => Unit): Unit = {
    val root = os.temp.dir(prefix = "bsp-run-")
    val server = new RunServer
    val capabilities = new BuildServerCapabilities()
    capabilities.setRunProvider(new RunProvider(java.util.List.of("scala")))
    capabilities.setJvmRunEnvironmentProvider(runEnvironment)
    def target(id: BuildTargetIdentifier, platform: Int) = {
      val res = new BuildTarget(id, java.util.List.of(), java.util.List.of("scala"), java.util.List.of(), new BuildTargetCapabilities())
      res.setDisplayName(id.getUri.stripPrefix("//"))
      res.setDataKind("scala")
      res.setData(JsonParser.parseString(s"""{"scalaVersion": "3.7.4", "platform": $platform}"""))
      res
    }
    val ids = List(jvm, js)
    lazy val conn: BspConnection = new BspConnection(
      BspConnectionSpec(BspDiscoveryFile("fake", List("true")), root / ".bsp" / "fake.json", workspaceRoot = root, autoCompile = autoCompile),
      () => HandshakeResult(
        new FakeProcess {
          override def isAlive = true
          override def onExit() = new CompletableFuture[java.lang.Process]()
        },
        server,
        new SourcesResult(ids.map(id => new SourcesItem(id,
          java.util.List.of(new SourceItem(root.toNIO.toUri.toString, SourceItemKind.DIRECTORY, false)))).asJava),
        new DependencySourcesResult(java.util.List.of()),
        new ScalacOptionsResult(ids.map(id => new ScalacOptionsItem(id, java.util.List.of(), java.util.List.of(),
          (root / "out" / id.getUri.stripPrefix("//")).toNIO.toUri.toString)).asJava),
        targets = new WorkspaceBuildTargetsResult(java.util.List.of(target(jvm, 1), target(js, 2))),
        capabilities = capabilities
      ),
      _ => (),
      new BspEvents {
        def onDiagnostics(p: PublishDiagnosticsParams, id: BspConnectionId): Unit = ()
        override def onTargetsCompiled(spec: BspConnectionSpec, targetIds: List[BuildTargetIdentifier]): Unit =
          conn.refreshMainClasses(targetIds)
      },
      debounceMs = 10
    )
    try test(conn, server, root)
    finally {
      conn.shutdown()
      os.remove.all(root)
    }
  }

  private def awaitCondition(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition && System.nanoTime() < deadline) Thread.sleep(20)
    assert(condition)
  }

  test("main classes come from the build after a compile, for JVM targets only") {
    withConnection(autoCompile = true) { (conn, server, root) =>
      val uri = (root / "Main.scala").toNIO.toUri.toString
      conn.poke()
      assertEquals(conn.mainClassesFor(uri), Nil)
      conn.requestCompile(uri)
      awaitCondition(server.compiles.get() == 2 && conn.hasMainClasses)
      assertEquals(conn.mainClassesFor(uri), List(RunnableMain(jvm, "jvm", "a.Main")))
      assertEquals(server.mainRequests.asScala.toList, List(List(jvm)))
    }
  }

  test("with autoCompile off, main classes are requested only after an external compile") {
    withConnection(autoCompile = false) { (conn, server, root) =>
      val uri = (root / "Main.scala").toNIO.toUri.toString
      conn.requestCompile(uri)
      assertEquals(server.mainRequests.size, 0, "asking could make the build server compile")
      val roots = List(SemanticdbDirs(root, root / "out" / "jvm"))
      val output = root / "out" / "jvm" / "META-INF" / "semanticdb" / "Main.scala.semanticdb"
      os.write(root / "Main.scala", "object Main")
      conn.onExternalCompile(roots) // the watcher also reports on startup
      Thread.sleep(1500)
      assertEquals(server.mainRequests.size, 0, "never compiled")

      os.write(output, "", createFolders = true)
      os.mtime.set(output, os.mtime(root / "Main.scala") - 5000)
      conn.onExternalCompile(roots)
      Thread.sleep(1500)
      assertEquals(server.mainRequests.size, 0, "edited since the last compile")

      os.mtime.set(output, os.mtime(root / "Main.scala") + 5000)
      conn.onExternalCompile(roots)
      conn.onExternalCompile(roots)
      awaitCondition(conn.hasMainClasses)
      assertEquals(server.mainRequests.size, 1, "a burst of output changes is one request")
      assertEquals(server.compiles.get(), 0)
    }
  }

  test("resolveRun compiles even with autoCompile off and returns the build's run settings") {
    withConnection(autoCompile = false) { (conn, server, _) =>
      val command = conn.resolveRun(jvm, "a.Main").fold(fail(_), identity)
      assertEquals(server.compiles.get(), 1)
      assertEquals(command.classpath, List(os.Path("/libs/a.jar")))
      assertEquals(command.jvmOptions, List("-Xmx1g"))
      assertEquals(command.workingDirectory, os.Path("/work"))
      assertEquals(command.environment, Map("K" -> "V"))
      assert(os.exists(os.Path(command.javaExecutable)), "falls back to the JDK of this process")
    }
  }

  test("resolveRun explains a failed compile and a build server without run support") {
    withConnection(autoCompile = true) { (conn, server, _) =>
      server.compileStatus = StatusCode.ERROR
      assertEquals(conn.resolveRun(jvm, "a.Main"), Left("Cannot run a.Main: compilation failed."))
    }
    withConnection(autoCompile = true, runEnvironment = false) { (conn, server, _) =>
      assertEquals(conn.resolveRun(jvm, "a.Main"), Left("fake does not support running apps from the editor."))
      assertEquals(server.compiles.get(), 0)
    }
  }
}
