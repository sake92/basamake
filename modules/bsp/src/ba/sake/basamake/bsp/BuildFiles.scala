package ba.sake.basamake.bsp

import java.nio.file.Path
import ba.sake.basamake.index.indexing.GitIgnoreEngine

/** Which files define a build, as opposed to the sources of the app. */
private[bsp] object BuildFiles {

  val Extensions: Set[String] = Set("sbt", "mill", "pkl", "gradle", "kts", "properties")
  /** Only in [[trees]]: elsewhere these are sources of the app. */
  val SourceExtensions: Set[String] = Set("scala", "java")
  private val Names = Set("build.sc", "package.sc", "pom.xml", ".jvmopts", ".sbtopts", ".java-version", ".sdkmanrc", ".tool-versions",
    ".mill-version", ".mill-jvm-version", ".mill-jvm-opts", ".mill-opts")

  /** By name only. The caller knows whether the folder is one where a build file can be. */
  def hasBuildFileName(path: Path, extensions: Set[String] = Extensions): Boolean = {
    val name = path.getFileName.toString
    Names.contains(name) || name.endsWith(".mill.yaml") || extensions.contains(name.drop(name.lastIndexOf('.') + 1))
  }

  /** Folders whose sources sbt and Mill compile into the build itself. */
  def trees(workingDir: os.Path): List[os.Path] = List(workingDir / "project", workingDir / "mill-build")

  /** Whether a change of `path` can change the build in `workingDir`.
    *
    * Any file in the folders of the build's own sources counts, since a build can read e.g. versions
    * from a text file there. Elsewhere it needs the name of a build file, and to be directly in a folder
    * of `moduleDirs`: `app.properties` in the resources of the app is not one. Mill's files can be
    * anywhere, as they also add modules.
    *
    * @param moduleDirs base folders of the known modules, and the folders above them */
  def isBuildFile(path: os.Path, workingDir: os.Path, moduleDirs: Set[os.Path]): Boolean = {
    if (path == workingDir || !path.startsWith(workingDir) || os.isDir(path)) return false
    val folders = path.relativeTo(workingDir).segments.toList.init
    // the build's own output is not always gitignored, and reloading because of it would never end
    if (folders.exists(f => f.startsWith(".") || GitIgnoreEngine.alwaysSkipDirNames.contains(f))) return false
    folders.headOption match {
      case Some("project") if isSbtBuild(workingDir) => !isEditorFile(path.last)
      case Some("mill-build")                        => !isEditorFile(path.last)
      case _ =>
        path.ext == "mill" || path.last.endsWith(".mill.yaml") ||
          (hasBuildFileName(path.toNIO) && (folders.isEmpty || moduleDirs.contains(path / os.up)))
    }
  }

  /** Other projects can have a normal folder named `project`. */
  private def isSbtBuild(workingDir: os.Path): Boolean =
    os.exists(workingDir / "build.sbt") || os.exists(workingDir / "project" / "build.properties")

  /** Hidden, backup and swap files. */
  private def isEditorFile(name: String): Boolean =
    name.startsWith(".") || name.endsWith("~") || name.endsWith(".tmp")
}
