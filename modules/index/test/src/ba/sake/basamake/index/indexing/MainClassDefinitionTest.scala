package ba.sake.basamake.index.indexing

import munit.FunSuite
import ba.sake.basamake.index.InMemorySymbolTable

class MainClassDefinitionTest extends FunSuite {

  /** Lines (0-based) on which each file declares the given main class. */
  private def check(files: (String, String)*)(expected: ((String, String), Option[Int])*): Unit = {
    val root = os.temp.dir(prefix = "main-class-")
    try {
      files.foreach((path, content) => os.write(root / os.RelPath(path), content, createFolders = true))
      val index = new WorkspaceIndex(root, new InMemorySymbolTable)
      index.initialize(Nil)
      expected.foreach { case ((path, className), line) =>
        assertEquals(index.mainClassDefinition(root / os.RelPath(path), className).map(_.range.startLine), line, clues(path, className))
      }
    } finally os.remove.all(root)
  }

  test("objects, with and without a package, next to a companion class") {
    check(
      "A.scala" -> "package a.b\n\nclass Main\nobject Main { def main(args: Array[String]): Unit = () }\n",
      "B.scala" -> "object Main { def main(args: Array[String]): Unit = () }\n"
    )(
      ("A.scala", "a.b.Main") -> Some(3),
      ("B.scala", "Main") -> Some(0),
      ("B.scala", "a.b.Main") -> None,
      ("A.scala", "Main") -> None
    )
  }

  test("scripts run through a generated class, shown at the start of the script") {
    check(
      "hello.sc" -> "// comment\nprintln(1)\n",
      "my-dir/x.y.sc" -> "println(1)\n",
      "Other.scala" -> "object Other\n"
    )(
      ("hello.sc", "hello_sc") -> Some(0),
      ("hello.sc", "a.hello_sc") -> None,
      ("hello.sc", "hello") -> None,
      ("my-dir/x.y.sc", "my$minusdir.x$u002Ey_sc") -> Some(0),
      ("my-dir/x.y.sc", "hello_sc") -> None,
      ("Other.scala", "hello_sc") -> None
    )
  }

  test("@main methods: top level, inside an object, and with an encoded name") {
    check(
      "A.scala" -> "package a\n\n@main def hey(): Unit = ()\n\n@main def `do-it`(): Unit = ()\n",
      "B.scala" -> "package a\nobject Mains {\n  @main def inner(hey: Int): Unit = ()\n}\n"
    )(
      ("A.scala", "a.hey") -> Some(2),
      ("A.scala", "a.do$minusit") -> Some(4),
      ("B.scala", "a.inner") -> Some(2),
      ("B.scala", "a.hey") -> None
    )
  }

  test("Java classes, including nested ones") {
    check("J.java" -> "package a;\n\npublic class J {\n  public static class In {\n    public static void main(String[] args) {}\n  }\n}\n")(
      ("J.java", "a.J") -> Some(2),
      ("J.java", "a.J$In") -> Some(3)
    )
  }

  test("the same main class in two modules resolves to each file's own") {
    val main = "object Main { def main(args: Array[String]): Unit = () }\n"
    check("m1/Main.scala" -> main, "m2/Main.scala" -> s"\n$main")(
      ("m1/Main.scala", "Main") -> Some(0),
      ("m2/Main.scala", "Main") -> Some(1)
    )
  }
}
