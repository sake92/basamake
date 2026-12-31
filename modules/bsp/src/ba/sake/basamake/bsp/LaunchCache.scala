package ba.sake.basamake.bsp

import java.nio.file.{FileVisitOption, FileVisitResult, Files, Path, SimpleFileVisitor}
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import com.typesafe.scalalogging.StrictLogging
import ba.sake.basamake.index.indexing.GitIgnoreEngine
import ba.sake.tupson.{given, *}

/** How the build tool launches the code of a module: a [[RunCommand]] without the class to run. */
private[bsp] final case class LaunchSettings(
    javaExecutable: String,
    classpath: List[os.Path],
    jvmOptions: List[String],
    workingDirectory: os.Path,
    environment: Map[String, String]
) derives JsonRW {
  def command(mainClass: String): RunCommand =
    RunCommand(javaExecutable, mainClass, classpath, jvmOptions, workingDirectory, environment)
}

/** What the class files of a module are made from.
  *
  * @param modules ids of the module and all the modules it depends on
  * @param dirs their sources and resources
  * @param buildDirs folders whose build files matter, without their subfolders
  * @param buildTrees same, with their subfolders
  * @param outputDirs class directories, to tell build output from a package named `target` */
private[bsp] final case class LaunchInputs(
    modules: List[String],
    dirs: List[os.Path],
    buildDirs: List[os.Path],
    buildTrees: List[os.Path],
    outputDirs: List[os.Path],
    buildServer: List[String]
) derives JsonRW

private[bsp] final case class SavedLaunch(
    target: String,
    kind: String,
    settings: LaunchSettings,
    inputs: LaunchInputs,
    inputsFingerprint: String,
    classpathFingerprint: String
) derives JsonRW

private[bsp] final case class SavedLaunches(launches: List[SavedLaunch]) derives JsonRW

/** Launch settings of earlier runs, kept across sessions, so that a module that has not changed
  * since can start without compiling it, or even connecting to the build server. */
private[bsp] final class LaunchCache(file: os.Path) extends StrictLogging {

  private val lock = new java.util.concurrent.locks.ReentrantLock()
  @volatile private var launches: List[SavedLaunch] =
    try if (os.isFile(file)) os.read(file).parseJson[SavedLaunches].launches else Nil
    catch { case e: Exception => logger.debug(s"Failed to load saved launch settings: ${e.getMessage}"); Nil }

  /** The saved settings, only if using them gives the same result as compiling first. */
  def upToDate(target: String, kind: String, buildServer: List[String]): Option[SavedLaunch] =
    launches.find(l => l.target == target && l.kind == kind).filter { saved =>
      try {
        saved.inputs.buildServer == buildServer &&
          os.isFile(os.Path(saved.settings.javaExecutable)) &&
          os.isDir(saved.settings.workingDirectory) &&
          LaunchCache.classpathFingerprint(saved.settings.classpath).contains(saved.classpathFingerprint) &&
          LaunchCache.fingerprint(saved.inputs) == saved.inputsFingerprint
      } catch {
        case e: Exception => // files come and go
          logger.debug(s"Cannot check whether $target changed: ${e.getMessage}")
          false
      }
    }

  /** @param inputsFingerprint from before the compile, so that an edit during it counts as a change */
  def save(target: String, kind: String, settings: LaunchSettings, inputs: LaunchInputs, inputsFingerprint: String): Unit = {
    lock.lock()
    try {
      LaunchCache.classpathFingerprint(settings.classpath).foreach { classpathFingerprint =>
        val saved = SavedLaunch(target, kind, settings, inputs, inputsFingerprint, classpathFingerprint)
        launches = saved :: launches.filterNot(l => l.target == target && l.kind == kind)
        os.makeDir.all(file / os.up)
        // the environment can hold secrets: a temp file is readable only by its owner, and stays so when moved
        val tmp = os.temp(SavedLaunches(launches).toJson, dir = file / os.up, prefix = "launch", suffix = ".tmp", deleteOnExit = false)
        os.move(tmp, file, replaceExisting = true, atomicMove = true)
      }
    } catch {
      case e: Exception => logger.warn(s"Failed to save launch settings: ${e.getMessage}")
    } finally { lock.unlock() }
  }
}

private[bsp] object LaunchCache {

  private val buildFileExtensions = Set("sbt", "mill", "pkl", "gradle", "kts", "properties")
  /** Only in `project/` and `mill-build/`: elsewhere these are sources of the app. */
  private val buildSourceExtensions = Set("scala", "java")
  private val buildFileNames = Set("build.sc", "package.sc", "pom.xml", ".jvmopts", ".sbtopts", ".java-version", ".sdkmanrc", ".tool-versions",
    ".mill-version", ".mill-jvm-version", ".mill-jvm-opts", ".mill-opts")

  private def isBuildFile(path: Path, extensions: Set[String]): Boolean = {
    val name = path.getFileName.toString
    buildFileNames.contains(name) || extensions.contains(name.drop(name.lastIndexOf('.') + 1))
  }

  /** Path, modification time and size of every input. Contents are not read, to keep it cheap. */
  def fingerprint(inputs: LaunchInputs): String = {
    val outputs = inputs.outputDirs.map(_.toNIO)
    val lines = Set.newBuilder[String]
    inputs.dirs.foreach(visit(_, Int.MaxValue, outputs)((path, attrs) => lines += describe(path, attrs)))
    visitBuildFiles(inputs)((path, attrs) => lines += describe(path, attrs))
    hash(lines.result().toList.sorted)
  }

  /** True when a build file changed after `millis`. */
  def buildChangedSince(inputs: LaunchInputs, millis: Long): Boolean = {
    var changed = false
    visitBuildFiles(inputs)((_, attrs) => if (attrs.lastModifiedTime().toMillis >= millis) changed = true)
    changed
  }

  /** None when a JAR is missing. Folders count as changed when they get cleaned. Build output is only
    * checked for existence, as it is a result of the inputs. Other JARs can be replaced in place,
    * for example by publishing a snapshot locally. */
  def classpathFingerprint(classpath: List[os.Path]): Option[String] = {
    val lines = classpath.map { path =>
      if (os.isDir(path) && os.list.stream(path).headOption.nonEmpty) Some(path.toString)
      else if (!os.isFile(path)) Option.when(path.ext != "jar")(s"$path|empty") // a module without classes or resources
      else if (path.segments.exists(isOutputName)) Some(path.toString)
      else Some(describe(path.toNIO, Files.readAttributes(path.toNIO, classOf[BasicFileAttributes])))
    }
    Option.when(lines.forall(_.nonEmpty))(hash(lines.flatten))
  }

  private def isOutputName(name: String): Boolean = GitIgnoreEngine.alwaysSkipDirNames.contains(name)

  private def visitBuildFiles(inputs: LaunchInputs)(onFile: (Path, BasicFileAttributes) => Unit): Unit = {
    val outputs = inputs.outputDirs.map(_.toNIO)
    def withExtensions(extensions: Set[String])(path: Path, attrs: BasicFileAttributes): Unit =
      if (isBuildFile(path, extensions)) onFile(path, attrs)
    inputs.buildDirs.foreach(visit(_, 1, outputs)(withExtensions(buildFileExtensions)))
    // sbt compiles the build itself into these
    inputs.buildTrees.foreach(dir => visit(dir, Int.MaxValue, List((dir / "target").toNIO, (dir / "project" / "target").toNIO))(
      withExtensions(buildFileExtensions ++ buildSourceExtensions)
    ))
  }

  /** Skips hidden folders and build output. A folder that only has the name of build output is
    * visited: missing a changed source there would run old code. */
  private def visit(root: os.Path, depth: Int, outputs: List[Path])(onFile: (Path, BasicFileAttributes) => Unit): Unit = {
    val start = root.toNIO
    def isSkipped(dir: Path): Boolean = {
      val name = dir.getFileName.toString
      name.startsWith(".") || name == "node_modules" || (isOutputName(name) && outputs.exists(_.startsWith(dir)))
    }
    if (Files.exists(start)) {
      Files.walkFileTree(start, java.util.EnumSet.of(FileVisitOption.FOLLOW_LINKS), depth, new SimpleFileVisitor[Path] {
        override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (dir != start && isSkipped(dir)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
        override def visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult = {
          if (!attrs.isDirectory) onFile(path, attrs) // a folder at the maximum depth
          FileVisitResult.CONTINUE
        }
        // broken and circular links, and files deleted meanwhile
        override def visitFileFailed(path: Path, e: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
      })
    }
  }

  private def describe(path: Path, attrs: BasicFileAttributes): String =
    s"$path|${attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)}|${attrs.size()}"

  private def hash(lines: List[String]): String = {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    lines.foreach(line => digest.update(s"$line\n".getBytes("UTF-8")))
    java.util.HexFormat.of().formatHex(digest.digest())
  }
}
