package ba.sake.basamake.bsp

import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import ch.epfl.scala.bsp4j.*
import munit.FunSuite

/** Running again without a compile. The build: `app` depends on `lib`; `other` is unrelated. */
class BspInstantRunTest extends FunSuite {

  private val app = new BuildTargetIdentifier("//app")
  private val dependencies = Map("app" -> List("lib"), "lib" -> Nil, "other" -> Nil)

  private class Project {
    val root: os.Path = os.temp.dir(prefix = "bsp-instant-run-")
    val libJar: os.Path = root / "repo" / "lib-1.0.jar"
    os.write(root / "build.sbt", "// build")
    os.write(libJar, "jar", createFolders = true)
    dependencies.keys.foreach { module =>
      os.write(root / module / "src" / "main" / "Main.scala", "object Main", createFolders = true)
      os.write(root / module / "target" / "classes" / "Main.class", "class", createFolders = true)
    }
    // older than the connection, like in real life
    os.walk(root).filter(os.isFile(_)).foreach(age)

    val compiles = new AtomicInteger()
    val connects = new AtomicInteger()
    @volatile var duringCompile: () => CompletableFuture[Unit] = () => CompletableFuture.completedFuture(())

    def age(file: os.Path): Unit = os.mtime.set(file, System.currentTimeMillis() - 60_000)

    private def ids(targets: java.util.List[BuildTargetIdentifier]) = targets.asScala.toList
    private def moduleOf(id: BuildTargetIdentifier) = id.getUri.stripPrefix("//")
    private def uri(path: os.Path) = path.toNIO.toUri.toString

    private object server extends MockBuildServer with ScalaBuildServer with JvmBuildServer {
      override def workspaceBuildTargets() = CompletableFuture.completedFuture(new WorkspaceBuildTargetsResult(
        dependencies.toList.map { (module, deps) =>
          val capabilities = new BuildTargetCapabilities()
          capabilities.setCanTest(true)
          new BuildTarget(new BuildTargetIdentifier(s"//$module"), java.util.List.of(), java.util.List.of("scala"),
            deps.map(d => new BuildTargetIdentifier(s"//$d")).asJava, capabilities)
        }.asJava))
      override def buildTargetSources(p: SourcesParams) = CompletableFuture.completedFuture(new SourcesResult(
        ids(p.getTargets).map(id => new SourcesItem(id, java.util.List.of(
          new SourceItem(uri(root / moduleOf(id) / "src" / "main"), SourceItemKind.DIRECTORY, false)))).asJava))
      override def buildTargetCompile(p: CompileParams) = {
        compiles.incrementAndGet()
        duringCompile().thenApply(_ => new CompileResult(StatusCode.OK))
      }
      private def environment(targets: java.util.List[BuildTargetIdentifier], option: String) = {
        val classpath = List("app", "lib").map(root / _ / "target" / "classes") :+ libJar
        ids(targets).map(new JvmEnvironmentItem(_, classpath.map(uri).asJava, java.util.List.of(option), uri(root), java.util.Map.of("SECRET", "x"))).asJava
      }
      override def buildTargetJvmRunEnvironment(p: JvmRunEnvironmentParams) =
        CompletableFuture.completedFuture(new JvmRunEnvironmentResult(environment(p.getTargets, "-Drun")))
      override def buildTargetJvmTestEnvironment(p: JvmTestEnvironmentParams) =
        CompletableFuture.completedFuture(new JvmTestEnvironmentResult(environment(p.getTargets, "-Dtest")))
      override def buildTargetScalaMainClasses(p: ScalaMainClassesParams) =
        CompletableFuture.completedFuture(new ScalaMainClassesResult(java.util.List.of()))
      override def buildTargetScalaTestClasses(p: ScalaTestClassesParams) =
        CompletableFuture.completedFuture(new ScalaTestClassesResult(java.util.List.of()))
      override def buildTargetJvmCompileClasspath(p: JvmCompileClasspathParams) = new CompletableFuture()
    }

    def session[T](body: BspConnection => T): T = {
      val capabilities = new BuildServerCapabilities()
      capabilities.setJvmRunEnvironmentProvider(true)
      capabilities.setJvmTestEnvironmentProvider(true)
      val targets = dependencies.keys.toList.map(m => new BuildTargetIdentifier(s"//$m"))
      val conn = new BspConnection(
        BspConnectionSpec(BspDiscoveryFile("fake", List("true")), root / ".bsp" / "fake.json", workspaceRoot = root, autoCompile = true),
        () => {
          connects.incrementAndGet()
          HandshakeResult(
            new FakeProcess {
              override def isAlive = true
              override def onExit() = new CompletableFuture[java.lang.Process]()
            },
            server,
            server.buildTargetSources(new SourcesParams(targets.asJava)).get(),
            new DependencySourcesResult(java.util.List.of()),
            new ScalacOptionsResult(targets.map(id => new ScalacOptionsItem(id, java.util.List.of(), java.util.List.of(),
              uri(root / moduleOf(id) / "target" / "classes"))).asJava),
            targets = server.workspaceBuildTargets().get(),
            capabilities = capabilities
          )
        },
        _ => (),
        new BspEvents { def onDiagnostics(p: PublishDiagnosticsParams, id: BspConnectionId): Unit = () },
        debounceMs = 10
      )
      try body(conn)
      finally conn.shutdown()
    }

    def run(conn: BspConnection): RunCommand = conn.resolveRun(app, "a.Main").fold(fail(_), identity)

    /** Runs in a new session, and returns whether it had to compile. */
    def runCompiles(): Boolean = {
      val before = compiles.get()
      session(run)
      compiles.get() > before
    }
  }

  private def withProject(body: Project => Unit): Unit = {
    val project = new Project
    try body(project)
    finally os.remove.all(project.root)
  }

  test("an unchanged module runs in the next session without connecting, with the same settings") {
    withProject { project =>
      val first = project.session(project.run)
      assertEquals((project.compiles.get(), project.connects.get()), (1, 1))
      project.session { conn =>
        assertEquals(project.run(conn), first)
        assertEquals(conn.resolveRun(app, "a.Other").map(_.mainClass), Right("a.Other"), "settings belong to the module")
      }
      assertEquals((project.compiles.get(), project.connects.get()), (1, 1))
    }
  }

  private def recompilesAfter(name: String)(change: Project => Unit): Unit =
    test(s"compiles again after: $name") {
      withProject { project =>
        assert(project.runCompiles())
        assert(!project.runCompiles())
        change(project)
        assert(project.runCompiles())
        assert(!project.runCompiles(), "the new state is saved")
      }
    }

  recompilesAfter("a source is edited")(p => os.write.over(p.root / "app" / "src" / "main" / "Main.scala", "object Main2"))
  recompilesAfter("a source of a dependency is edited")(p => os.write.over(p.root / "lib" / "src" / "main" / "Main.scala", "object Main2"))
  recompilesAfter("a source is added")(p => os.write(p.root / "app" / "src" / "main" / "New.scala", "object New"))
  recompilesAfter("a source is deleted")(p => os.remove(p.root / "lib" / "src" / "main" / "Main.scala"))
  recompilesAfter("a source in a package named target is added")(p =>
    os.write(p.root / "app" / "src" / "main" / "target" / "New.scala", "object New", createFolders = true))
  recompilesAfter("a resource is added")(p => os.write(p.root / "app" / "src" / "resources" / "a.txt", "a", createFolders = true))
  recompilesAfter("a JAR is replaced")(p => os.write.over(p.libJar, "new jar"))
  recompilesAfter("the build is edited") { p =>
    os.write.over(p.root / "build.sbt", "// new build")
    p.age(p.root / "build.sbt")
  }

  test("class files are cleaned or a JAR is gone: compiles again") {
    withProject { project =>
      assert(project.runCompiles())
      os.remove.all(project.root / "lib" / "target" / "classes")
      assert(project.runCompiles())
      os.remove(project.libJar)
      assert(project.runCompiles())
    }
  }

  test("changes that cannot matter do not cause a compile") {
    withProject { project =>
      assert(project.runCompiles())
      os.write.over(project.root / "other" / "src" / "main" / "Main.scala", "object Main2")
      os.write.over(project.root / "app" / "target" / "classes" / "Main.class", "recompiled")
      os.write(project.root / "README.md", "docs")
      assert(!project.runCompiles())
    }
  }

  test("an edit during the compile is not missed") {
    withProject { project =>
      project.duringCompile = () => {
        os.write.over(project.root / "app" / "src" / "main" / "Main.scala", "object EditedMeanwhile")
        CompletableFuture.completedFuture(())
      }
      assert(project.runCompiles())
      project.duringCompile = () => CompletableFuture.completedFuture(())
      assert(project.runCompiles())
      assert(!project.runCompiles())
    }
  }

  test("a build edited after connecting is not trusted until it is reloaded") {
    withProject { project =>
      project.session { conn =>
        project.run(conn)
        Thread.sleep(5)
        os.write.over(project.root / "build.sbt", "// new build")
        project.run(conn)
        project.run(conn)
        assertEquals(project.compiles.get(), 3)
        Thread.sleep(5)
        conn.onBuildReloaded()
        project.run(conn)
        project.run(conn)
        assertEquals(project.compiles.get(), 4)
      }
    }
  }

  test("a run waits for a compile of its module, but not of an unrelated one") {
    withProject { project =>
      project.session { conn =>
        project.run(conn)
        def startCompile(module: String): CompletableFuture[Unit] = {
          val finish = new CompletableFuture[Unit]()
          val before = project.compiles.get()
          project.duringCompile = () => finish
          conn.requestCompile((project.root / module / "src" / "main" / "Main.scala").toNIO.toUri.toString)
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
          while (project.compiles.get() == before && System.nanoTime() < deadline) Thread.sleep(5)
          assertEquals(project.compiles.get(), before + 1)
          finish
        }
        def startRun() = CompletableFuture.supplyAsync(() => project.run(conn))

        val other = startCompile("other")
        try startRun().get(10, TimeUnit.SECONDS)
        finally other.complete(())

        val own = startCompile("app")
        try {
          val run = startRun()
          Thread.sleep(200)
          assert(!run.isDone)
          own.complete(())
          run.get(10, TimeUnit.SECONDS)
        } finally own.complete(())
        assertEquals(project.compiles.get(), 3, "waiting was enough")
      }
    }
  }

  test("saved settings are readable only by the user, and a broken file is ignored") {
    withProject { project =>
      assert(project.runCompiles())
      val file = os.walk(project.root / ".basamake").find(_.last == "launch.json").get
      assert(os.read(file).contains("SECRET"))
      if (!scala.util.Properties.isWin) assertEquals(os.perms(file).toString, "rw-------")
      os.write.over(file, "{ not json")
      assert(project.runCompiles())
      assert(!project.runCompiles())
    }
  }
}
