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

  private def testItem(target: BuildTargetIdentifier, framework: String, suite: String): ScalaTestClassesItem = {
    val item = new ScalaTestClassesItem(target, java.util.List.of(suite))
    item.setFramework(framework)
    item
  }

  private class RunServer extends MockBuildServer with ScalaBuildServer with JvmBuildServer {
    val compiles = new AtomicInteger()
    val mainRequests = new java.util.concurrent.CopyOnWriteArrayList[List[BuildTargetIdentifier]]()
    @volatile var compileStatus = StatusCode.OK
    @volatile var mainClasses = List("a.Main")
    override def buildTargetCompile(p: CompileParams) = {
      compiles.incrementAndGet()
      CompletableFuture.completedFuture(new CompileResult(compileStatus))
    }
    override def buildTargetScalaMainClasses(p: ScalaMainClassesParams) = {
      mainRequests.add(p.getTargets.asScala.toList)
      val mains = mainClasses.map(new ScalaMainClass(_, java.util.List.of(), java.util.List.of())).asJava
      CompletableFuture.completedFuture(new ScalaMainClassesResult(
        p.getTargets.asScala.map(t => new ScalaMainClassesItem(t, mains)).asJava))
    }
    val testRequests = new java.util.concurrent.CopyOnWriteArrayList[List[BuildTargetIdentifier]]()
    @volatile var testSuites = List("munit" -> "a.MunitSuite", "ScalaTest" -> "a.ScalaTestSuite", "unknown" -> "a.OtherSuite",
      "\u001b[4mZIO Test\u001b[0m" -> "a.ZioSuite", "JUnit" -> "a.MunitSuite")
    override def buildTargetScalaTestClasses(p: ScalaTestClassesParams) = {
      testRequests.add(p.getTargets.asScala.toList)
      CompletableFuture.completedFuture(new ScalaTestClassesResult((for {
        t <- p.getTargets.asScala.toList
        (framework, suite) <- testSuites
      } yield testItem(t, framework, suite)).asJava))
    }
    override def buildTargetJvmTestEnvironment(p: JvmTestEnvironmentParams) =
      CompletableFuture.completedFuture(new JvmTestEnvironmentResult(p.getTargets.asScala.map(t =>
        new JvmEnvironmentItem(t, java.util.List.of("file:///libs/test.jar"), java.util.List.of("-Dtest=1"), "file:///work/test/", java.util.Map.of())).asJava))
    override def buildTargetJvmCompileClasspath(p: JvmCompileClasspathParams) = new CompletableFuture()
    override def buildTargetJvmRunEnvironment(p: JvmRunEnvironmentParams) =
      CompletableFuture.completedFuture(new JvmRunEnvironmentResult(p.getTargets.asScala.map(t =>
        // scala-cli sends a plain path as the working directory, others a URI
        new JvmEnvironmentItem(t, java.util.List.of("file:///libs/a.jar"), java.util.List.of("-Xmx1g"), "/work", java.util.Map.of("K", "V"))).asJava))
  }

  private def withConnection(autoCompile: Boolean, runEnvironment: Boolean = true, handshake: (() => BspConnection, HandshakeSources) => Unit = (_, _) => (), sessions: Int = 1, canTest: Boolean = false)(test: (BspConnection, RunServer, os.Path) => Unit): Unit = {
    val root = os.temp.dir(prefix = "bsp-run-")
    val server = new RunServer
    val capabilities = new BuildServerCapabilities()
    capabilities.setRunProvider(new RunProvider(java.util.List.of("scala")))
    capabilities.setJvmRunEnvironmentProvider(runEnvironment)
    capabilities.setTestProvider(new TestProvider(java.util.List.of("scala")))
    capabilities.setJvmTestEnvironmentProvider(runEnvironment)
    val targetCapabilities = new BuildTargetCapabilities()
    targetCapabilities.setCanTest(canTest)
    def target(id: BuildTargetIdentifier, platform: Int) = {
      val res = new BuildTarget(id, java.util.List.of(), java.util.List.of("scala"), java.util.List.of(), targetCapabilities)
      res.setDisplayName(id.getUri.stripPrefix("//"))
      res.setDataKind("scala")
      res.setData(JsonParser.parseString(s"""{"scalaVersion": "3.7.4", "platform": $platform}"""))
      res
    }
    val ids = List(jvm, js)
    val sources = new SourcesResult(ids.map(id => new SourcesItem(id,
      java.util.List.of(new SourceItem(root.toNIO.toUri.toString, SourceItemKind.DIRECTORY, false)))).asJava)
    val targets = new WorkspaceBuildTargetsResult(java.util.List.of(target(jvm, 1), target(js, 2)))
    def session(): Unit = {
      lazy val conn: BspConnection = new BspConnection(
        BspConnectionSpec(BspDiscoveryFile("fake", List("true")), root / ".bsp" / "fake.json", workspaceRoot = root, autoCompile = autoCompile),
        () => {
          handshake(() => conn, HandshakeSources(server, sources, targets, capabilities))
          HandshakeResult(
          new FakeProcess {
            override def isAlive = true
            override def onExit() = new CompletableFuture[java.lang.Process]()
          },
          server,
          sources,
          new DependencySourcesResult(java.util.List.of()),
          new ScalacOptionsResult(ids.map(id => new ScalacOptionsItem(id, java.util.List.of(), java.util.List.of(),
            (root / "out" / id.getUri.stripPrefix("//")).toNIO.toUri.toString)).asJava),
          targets = targets,
          capabilities = capabilities
        )},
        _ => (),
        new BspEvents {
          def onDiagnostics(p: PublishDiagnosticsParams, id: BspConnectionId): Unit = ()
          override def onTargetsCompiled(spec: BspConnectionSpec, targetIds: List[BuildTargetIdentifier]): Unit =
            conn.refreshRunnables(targetIds)
        },
        debounceMs = 10
      )
      try test(conn, server, root)
      finally conn.shutdown()
    }
    try (1 to sessions).foreach(_ => session())
    finally remove(root)
  }

  /** A connection can still be writing its data.json after shutdown, so a failed delete is retried. */
  private def remove(root: os.Path): Unit =
    awaitCondition {
      try {
        os.remove.all(root)
        true
      } catch { case _: java.nio.file.FileSystemException => false }
    }

  private def awaitCondition(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition && System.nanoTime() < deadline) Thread.sleep(20)
    assert(condition)
  }

  /** They are saved for the next session a bit after they are known in this one. */
  private def awaitMainClassSaved(root: os.Path): Unit = awaitSaved(root, "a.Main")

  private def awaitSaved(root: os.Path, className: String): Unit = {
    val saved = root / ".basamake" / "bsp"
    awaitCondition(os.exists(saved) && os.walk(saved).filter(_.last == "data.json").exists(os.read(_).contains(className)))
  }

  test("main classes come from the build after a compile, for JVM targets only") {
    withConnection(autoCompile = true) { (conn, server, root) =>
      val uri = (root / "Main.scala").toNIO.toUri.toString
      conn.poke()
      assertEquals(conn.mainClassesFor(uri), Nil)
      conn.requestCompile(uri)
      awaitCondition(server.compiles.get() == 2 && conn.hasRunnables)
      assertEquals(conn.mainClassesFor(uri), List(RunnableClass(jvm, "jvm", "a.Main")))
      assertEquals(server.mainRequests.asScala.toList, List(List(jvm)))
    }
  }

  test("main classes of the requested file are known before the handshake ends") {
    val finishHandshake = new CompletableFuture[Unit]()
    withConnection(autoCompile = true, handshake = (conn, sources) => {
      conn().onHandshakeSources(sources)
      finishHandshake.get(10, TimeUnit.SECONDS)
    }) { (conn, server, root) =>
      val uri = (root / "Main.scala").toNIO.toUri.toString
      Thread.ofVirtual().start(() => conn.requestCompile(uri))
      try {
        awaitCondition(conn.hasRunnables)
        assertEquals(conn.mainClassesFor(uri), List(RunnableClass(jvm, "jvm", "a.Main")))
        assertEquals(server.compiles.get(), 1)
        // a click on the lens waits for the connection
        val run = CompletableFuture.supplyAsync(() => conn.resolveRun(jvm, "a.Main"))
        Thread.sleep(200)
        assert(!run.isDone)
        finishHandshake.complete(())
        assert(run.get(10, TimeUnit.SECONDS).isRight)
      } finally finishHandshake.complete(())
    }
  }

  test("a failed compile during the handshake keeps the known main classes") {
    var session = 0
    withConnection(autoCompile = true, sessions = 2, handshake = (conn, sources) => if (session == 2) conn().onHandshakeSources(sources)) { (conn, server, root) =>
      session += 1
      val uri = (root / "Main.scala").toNIO.toUri.toString
      if (session == 2) {
        server.mainClasses = Nil
        server.compileStatus = StatusCode.ERROR
      }
      val requestsBefore = server.mainRequests.size
      val compilesBefore = server.compiles.get()
      conn.requestCompile(uri)
      if (session == 1) awaitMainClassSaved(root)
      else {
        // once during the handshake, then once per target
        awaitCondition(server.compiles.get() == compilesBefore + 3)
        assertEquals(server.mainRequests.size, requestsBefore)
        assert(conn.mainClassesFor(uri).nonEmpty)
      }
    }
  }

  test("main classes are known in the next session without connecting") {
    var session = 0
    withConnection(autoCompile = true, sessions = 2) { (conn, server, root) =>
      session += 1
      val uri = (root / "Main.scala").toNIO.toUri.toString
      if (session == 1) {
        conn.requestCompile(uri)
        awaitMainClassSaved(root)
      } else {
        assertEquals(conn.mainClassesFor(uri), List(RunnableClass(jvm, "jvm", "a.Main")))
        assertEquals(server.mainRequests.size, 1)
      }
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
      awaitCondition(conn.hasRunnables)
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

  test("suites of supported test frameworks: found after a compile, gone when the build stops reporting them") {
    withConnection(autoCompile = true, canTest = true) { (conn, server, root) =>
      val uri = (root / "Suite.scala").toNIO.toUri.toString
      conn.requestCompile(uri)
      awaitCondition(conn.testSuitesFor(uri).nonEmpty)
      assertEquals(conn.testSuitesFor(uri), List("a.MunitSuite", "a.ScalaTestSuite", "a.ZioSuite").map(RunnableClass(jvm, "jvm", _)))
      assertEquals(server.testRequests.asScala.toList.distinct, List(List(jvm)))
      server.testSuites = Nil // no item at all for the target
      conn.requestCompile(uri)
      awaitCondition(conn.testSuitesFor(uri).isEmpty)
    }
  }

  test("targets that cannot be tested are not asked for suites") {
    withConnection(autoCompile = true) { (conn, server, root) =>
      conn.requestCompile((root / "Main.scala").toNIO.toUri.toString)
      awaitCondition(conn.hasRunnables)
      assertEquals(server.testRequests.size, 0)
    }
  }

  test("test suites are known in the next session without connecting") {
    var session = 0
    withConnection(autoCompile = true, sessions = 2, canTest = true) { (conn, _, root) =>
      session += 1
      val uri = (root / "Suite.scala").toNIO.toUri.toString
      if (session == 1) {
        conn.requestCompile(uri)
        awaitSaved(root, "a.MunitSuite")
      } else assertEquals(conn.testSuitesFor(uri).map(_.className), List("a.MunitSuite", "a.ScalaTestSuite", "a.ZioSuite"))
    }
  }

  test("resolveTest uses our launcher and the build's test settings") {
    withConnection(autoCompile = true, canTest = true) { (conn, server, root) =>
      val uri = (root / "Suite.scala").toNIO.toUri.toString
      conn.requestCompile(uri)
      awaitCondition(conn.testSuitesFor(uri).nonEmpty)
      val munit = conn.resolveTest(jvm, "a.MunitSuite").fold(fail(_), identity)
      val launcher = "ba.sake.basamake.testlauncher.TestLauncher"
      assertEquals((munit.mainClass, munit.arguments), (launcher, List("munit.Framework", "a.MunitSuite")), "not JUnit")
      assertEquals(munit.classpath.head, os.Path("/libs/test.jar"))
      val List(launcherJar) = munit.classpath.tail: @unchecked
      assert(os.exists(launcherJar))
      assertEquals(munit.jvmOptions, List("-Dtest=1"))
      assertEquals(munit.workingDirectory, os.Path("/work/test"))
      val scalaTest = conn.resolveTest(jvm, "a.ScalaTestSuite").fold(fail(_), identity)
      assertEquals((scalaTest.mainClass, scalaTest.arguments), (launcher, List("org.scalatest.tools.Framework", "a.ScalaTestSuite", "-oD")))
      assertEquals(scalaTest.classpath.last, launcherJar, "written once")
      assertEquals(conn.singleTestSuitesFor(uri).map(_.className), List("a.MunitSuite", "a.ScalaTestSuite"), "not ZIO Test")
      assertEquals(conn.resolveTest(jvm, "a.MunitSuite", Some("x y")).map(_.arguments), Right(List("munit.Framework", "a.MunitSuite", "a.MunitSuite.x y")))
      assert(conn.resolveTest(jvm, "a.ZioSuite", Some("x")).isLeft, "never the whole suite instead")

      assertEquals(conn.resolveTest(jvm, "a.Gone"), Left("Cannot run a.Gone: fake does not report it as a test suite anymore."))
      server.compileStatus = StatusCode.ERROR
      assertEquals(conn.resolveTest(jvm, "a.MunitSuite"), Left("Cannot run a.MunitSuite: compilation failed."))
    }
  }
}
