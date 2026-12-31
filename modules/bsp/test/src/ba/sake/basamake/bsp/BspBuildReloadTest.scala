package ba.sake.basamake.bsp

import java.util.concurrent.{CompletableFuture, CopyOnWriteArrayList, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import ch.epfl.scala.bsp4j.*
import com.google.gson.JsonParser
import munit.FunSuite

class BspBuildReloadTest extends FunSuite {

  private val tid = new BuildTargetIdentifier("//app")

  /** Like sbt, it answers from the build as of the last reload. */
  private class Project(tellsChanges: Boolean, autoCompile: Boolean) {
    val root: os.Path = os.temp.dir(prefix = "bsp-reload-")
    os.write(root / "build.sbt", "")
    @volatile var onDisk = "1.0"
    @volatile var loaded = "1.0"
    @volatile var reloadError: Option[String] = None
    @volatile var optionsFail = false
    val compiles = new AtomicInteger()
    val events = new CopyOnWriteArrayList[String]()

    private object server extends MockBuildServer with ScalaBuildServer {
      override def workspaceBuildTargets() = {
        val target = new BuildTarget(tid, java.util.List.of(), java.util.List.of("scala"), java.util.List.of(), new BuildTargetCapabilities())
        target.setBaseDirectory(root.toNIO.toUri.toString)
        target.setDataKind("scala")
        target.setData(JsonParser.parseString("""{"scalaVersion": "3.7.4"}"""))
        CompletableFuture.completedFuture(new WorkspaceBuildTargetsResult(java.util.List.of(target)))
      }
      override def buildTargetSources(p: SourcesParams) = CompletableFuture.completedFuture(new SourcesResult(java.util.List.of(
        new SourcesItem(tid, java.util.List.of(new SourceItem((root / "src").toNIO.toUri.toString, SourceItemKind.DIRECTORY, false))))))
      override def buildTargetScalacOptions(p: ScalacOptionsParams) =
        if (optionsFail) CompletableFuture.failedFuture(new RuntimeException("busy"))
        else CompletableFuture.completedFuture(new ScalacOptionsResult(java.util.List.of(
          new ScalacOptionsItem(tid, java.util.List.of(), java.util.List.of(s"file:///lib-$loaded.jar"), (root / "target").toNIO.toUri.toString))))
      override def workspaceReload() = reloadError match {
        case Some(message) => CompletableFuture.failedFuture(new RuntimeException(message))
        case None =>
          loaded = onDisk
          CompletableFuture.completedFuture(null: Object)
      }
      override def buildTargetCompile(p: CompileParams) = {
        compiles.incrementAndGet()
        super.buildTargetCompile(p)
      }
      override def buildTargetScalaMainClasses(p: ScalaMainClassesParams) = new CompletableFuture()
      override def buildTargetScalaTestClasses(p: ScalaTestClassesParams) = new CompletableFuture()
    }

    val conn: BspConnection = new BspConnection(
      BspConnectionSpec(BspDiscoveryFile("sbt", List("true")), root / ".bsp" / "sbt.json", workspaceRoot = root, autoCompile = autoCompile),
      () => {
        val process = new FakeProcess {
          override def isAlive = true
          override def onExit() = new CompletableFuture[java.lang.Process]()
        }
        val capabilities = new BuildServerCapabilities()
        capabilities.setCanReload(true)
        if (tellsChanges) capabilities.setBuildTargetChangedProvider(true)
        HandshakeResult(process, server, server.buildTargetSources(null).get, new DependencySourcesResult(java.util.List.of()),
          server.buildTargetScalacOptions(null).get, targets = server.workspaceBuildTargets().get, capabilities = capabilities)
      },
      _ => (),
      new BspEvents {
        def onDiagnostics(p: PublishDiagnosticsParams, id: BspConnectionId): Unit = ()
        override def onReloadNeeded(spec: BspConnectionSpec): Unit = events.add("needed")
        override def onReloadFinished(spec: BspConnectionSpec, error: Option[String]): Unit = events.add(s"finished $error")
        override def onBuildRefreshed(spec: BspConnectionSpec): Unit = events.add("refreshed")
      },
      debounceMs = 50
    )
    val main: String = (root / "src" / "Main.scala").toNIO.toUri.toString
    def classpath: List[String] = conn.scalaPresentationTargetFor(main).toList.flatMap(_.classpath).map(_.last)
  }

  private def withProject(tellsChanges: Boolean = false, autoCompile: Boolean = false)(body: Project => Unit): Unit = {
    val project = new Project(tellsChanges, autoCompile)
    try {
      project.conn.ensureConnected()
      assertEquals(project.classpath, List("lib-1.0.jar"))
      body(project)
    } finally {
      project.conn.shutdown()
      os.remove.all(project.root)
    }
  }

  private def awaitCondition(clue: String)(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition && System.nanoTime() < deadline) Thread.sleep(20)
    assert(condition, clue)
  }

  test("a server that never tells about changes has to be reloaded; then the new classpath is used") {
    withProject() { project =>
      project.onDisk = "2.0"
      project.conn.onBuildFilesChanged()
      assertEquals(project.events.asScala.toList, List("needed"))
      project.conn.reloadBuild()
      awaitCondition("reload finishes")(project.events.contains("finished None"))
      assertEquals(project.classpath, List("lib-2.0.jar"))
      assertEquals(project.compiles.get(), 0)
    }
  }

  test("a server that watches its build is not asked to reload; didChange refreshes the classpath") {
    withProject(tellsChanges = true) { project =>
      project.conn.onBuildFilesChanged()
      assertEquals(project.events.asScala.toList, Nil)
      project.loaded = "2.0"
      (1 to 5).foreach(_ => project.conn.onBuildChanged())
      awaitCondition("classpath is refreshed")(project.classpath == List("lib-2.0.jar"))
      Thread.sleep(200)
      assertEquals(project.events.asScala.toList, List("refreshed"), "a burst of changes is read once")
    }
  }

  test("a failed reload is reported and keeps the previous classpath") {
    withProject() { project =>
      project.reloadError = Some("build.sbt:3: error")
      project.conn.reloadBuild()
      awaitCondition("reload finishes")(project.events.contains("finished Some(build.sbt:3: error)"))
      assertEquals(project.classpath, List("lib-1.0.jar"))
    }
  }

  test("missing compiler options do not wipe the known ones") {
    withProject() { project =>
      project.optionsFail = true
      project.conn.refreshBuild()
      assertEquals(project.classpath, List("lib-1.0.jar"))
    }
  }

  test("modules compiled earlier are compiled again after a reload") {
    withProject(autoCompile = true) { project =>
      project.conn.requestCompile(project.main)
      awaitCondition("first compile")(project.compiles.get() == 1)
      project.conn.reloadBuild()
      awaitCondition("compile after the reload")(project.compiles.get() == 2)
    }
  }
}
