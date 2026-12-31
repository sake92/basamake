import sbt._

/** Part of the build: a change here needs a reload. */
object Codegen {

  /** Generates `object Planets` with a method for each line of `names`. */
  def planets(names: File, dir: File): Seq[File] = {
    val file = dir / "generated" / "Planets.scala"
    val methods = IO.readLines(names).filter(_.nonEmpty).map(name => s"""  def ${name.toLowerCase}: String = "$name"""")
    IO.write(file, s"package generated\n\nobject Planets {\n${methods.mkString("\n")}\n}\n")
    Seq(file)
  }
}
