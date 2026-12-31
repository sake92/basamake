package ba.sake.basamake.lsp

import java.nio.charset.StandardCharsets
import com.typesafe.scalalogging.StrictLogging

/** Each supported build tool owns its project markers and install command.
  * Detection uses the nearest matching ancestor, so nested builds win. */
private[lsp] enum BspBuildTool(val displayName: String, val markers: List[os.RelPath]) {
  case Deder extends BspBuildTool("Deder", List(os.rel / "deder.pkl"))
  case Sbt extends BspBuildTool("sbt", List(os.rel / "build.sbt", os.rel / "project" / "build.properties"))
  case Mill extends BspBuildTool("Mill", List(
    os.rel / "build.mill",
    os.rel / "build.mill.yaml",
    os.rel / "build.sc",
    os.rel / "mill"
  ))
  /** Has no build file, see [[ScalaCliDetection]]. */
  case ScalaCli extends BspBuildTool("Scala CLI", Nil)

  def installCommand(root: os.Path): List[String] = this match {
    case Deder => List("deder", "bsp", "install")
    case Sbt => List(BspBuildTool.commandOrWrapper(root, "sbt"), "bspConfig")
    case Mill => List(BspBuildTool.commandOrWrapper(root, "mill"), "mill.bsp.BSP/install")
    // `scala` is Scala CLI too, since Scala 3.5
    case ScalaCli => List(if (BspBuildTool.isOnPath("scala-cli")) "scala-cli" else "scala", "setup-ide", ".")
  }
}

private[lsp] final case class BspInstallCandidate(
    tool: BspBuildTool,
    root: os.Path,
    marker: os.RelPath
) {
  def configKey(workspaceRoot: os.Path): String = {
    val path = root / marker
    if (path == workspaceRoot) "." else path.relativeTo(workspaceRoot).toString
  }

  def offerMessage(workspaceRoot: os.Path): String = {
    val problem =
      if (tool == BspBuildTool.ScalaCli) s"The folder '${root.last}' looks like a Scala CLI project."
      else if (root == workspaceRoot) s"No BSP configuration found for this ${tool.displayName} project."
      else s"No BSP configuration found for the ${tool.displayName} project in '${root.relativeTo(workspaceRoot)}'."
    s"$problem Install BSP support and import the build?"
  }

  /** After running the build tool. A workspace can have several projects, so it says which one. */
  def installedMessage(workspaceRoot: os.Path, foundConfig: Boolean): String = {
    val folder = if (root == workspaceRoot) "the workspace root" else s"'${root.relativeTo(workspaceRoot)}'"
    if (foundConfig) s"BSP support installed for ${tool.displayName} in $folder."
    else s"${tool.displayName} completed, but no BSP configuration was found in $folder."
  }

  /** Whether `file` already belongs to a BSP configuration: one inside of this project, or one
    * around it that this project is a part of. */
  def isSetUp(file: os.Path, workspaceRoot: os.Path): Boolean =
    Iterator.iterate(file / os.up)(_ / os.up).takeWhile(_.startsWith(workspaceRoot))
      .map(dir => dir -> BspBuildTool.bspConfigNames(dir)).find((_, names) => names.nonEmpty)
      .exists((dir, names) => dir.startsWith(root) || isPartOf(names))

  private def isPartOf(outerConfigNames: Seq[String]): Boolean = tool match {
    case BspBuildTool.ScalaCli => outerConfigNames.exists(Set("scala-cli.json", "scala.json"))
    // modules of an sbt build can have a build.sbt too
    case BspBuildTool.Sbt => !os.exists(root / "project" / "build.properties")
    case _ => false
  }
}

private[lsp] object BspBuildTool {
  private[lsp] def commandOrWrapper(root: os.Path, name: String): String = {
    val wrapper = root / name
    if (os.isFile(wrapper)) wrapper.toString else name
  }

  private[lsp] def bspConfigNames(dir: os.Path): Seq[String] =
    if (os.isDir(dir / ".bsp")) os.list(dir / ".bsp").filter(_.ext == "json").map(_.last) else Nil

  private def isOnPath(command: String): Boolean =
    Option(System.getenv("PATH")).toList.flatMap(_.split(java.io.File.pathSeparator)).filter(_.nonEmpty)
      .exists(dir => List(command, s"$command.bat", s"$command.exe").exists(name => new java.io.File(dir, name).isFile))

  def nearestFor(file: os.Path, workspaceRoot: os.Path): Option[BspInstallCandidate] = {
    var current = if (os.isDir(file)) file else file / os.up
    while (current.startsWith(workspaceRoot)) {
      toolAt(current) match {
        case Some(found) if found.tool == ScalaCli => return Some(outermostScalaCli(found, workspaceRoot))
        case found @ Some(_) => return found
        case None =>
      }
      if (current == workspaceRoot) return None
      current = current / os.up
    }
    None
  }

  /** A script in a subfolder belongs to the project around it. */
  private def outermostScalaCli(candidate: BspInstallCandidate, workspaceRoot: os.Path): BspInstallCandidate =
    if (candidate.root == workspaceRoot || bspConfigNames(candidate.root / os.up).nonEmpty) candidate
    else toolAt(candidate.root / os.up).filter(_.tool == ScalaCli).fold(candidate)(outermostScalaCli(_, workspaceRoot))

  private def toolAt(root: os.Path): Option[BspInstallCandidate] = {
    BspBuildTool.values.iterator.flatMap { tool =>
      tool.markers.find(marker => os.isFile(root / marker)).map(marker => BspInstallCandidate(tool, root, marker))
    }.toSeq.headOption.orElse(
      Option.when(ScalaCliDetection.isProjectFolder(root))(BspInstallCandidate(ScalaCli, root, os.rel))
    )
  }
}

/** Scala CLI projects have no build file. They are recognized by scripts and `//> using` directives. */
private[lsp] object ScalaCliDetection {

  /** Scripts of Mill, not of Scala CLI. */
  private val millScripts = Set("build.sc", "package.sc")
  /** Directives are at the top, but there can be a license above them. */
  private val MaxLines = 50

  def isProjectFolder(dir: os.Path): Boolean =
    try os.list.stream(dir).filter(os.isFile(_)).exists(isScalaCliSource)
    catch { case _: java.io.IOException => false }

  private def isScalaCliSource(file: os.Path): Boolean = file.ext match {
    case "sc" => !millScripts(file.last)
    case "scala" | "java" => hasDirective(file)
    case _ => false
  }

  private def hasDirective(file: os.Path): Boolean =
    try os.read.lines.stream(file).take(MaxLines).exists(_.matches("""//>\s*using\s.*"""))
    catch { case _: java.io.IOException => false } // not UTF-8, or just deleted
}

/** Runs an explicitly user-approved BSP setup command. Process output is only
  * logged; it must never inherit the language server's stdout transport. */
private[lsp] object BspInstaller extends StrictLogging {
  def install(tool: BspBuildTool, root: os.Path): Either[String, Unit] = {
    val command = tool.installCommand(root)
    try {
      logger.info(s"Installing BSP support for ${tool.displayName} in $root: ${command.mkString(" ")}")
      val process = new ProcessBuilder(command*).directory(root.toIO).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      val exit = process.waitFor()
      if (exit == 0) {
        if (output.nonEmpty) logger.info(s"BSP installation output for $root:\n$output")
        Right(())
      } else {
        logger.warn(s"BSP installation failed for $root (exit $exit): $output")
        Left(s"${tool.displayName} BSP installation failed (exit $exit). See Basamake logs for details.")
      }
    } catch {
      case e: Exception =>
        logger.warn(s"BSP installation could not start for $root: ${e.getMessage}", e)
        Left(s"Could not run ${tool.displayName} BSP installation: ${e.getMessage}")
    }
  }
}
