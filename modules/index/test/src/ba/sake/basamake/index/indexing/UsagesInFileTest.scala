package ba.sake.basamake.index.indexing

import munit.FunSuite
import ba.sake.basamake.index.InMemorySymbolTable

class UsagesInFileTest extends FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(3, "min") // compiles

  private val source =
    """package demo
      |
      |case class Point(x: Int, y: Int)
      |
      |class Box(val size: Int) {
      |  var count = 0
      |  def grow(by: Int): Box = {
      |    count = count + by
      |    val size2 = size + by
      |    new Box(size2)
      |  }
      |}
      |
      |object Use {
      |  val point = Point(1, 2)
      |  val other: Point = point.copy(x = 5)
      |  val sum = point.x + other.x // point.x in a comment
      |  def size = new Box(3).size
      |  val named = Point(y = 1, x = 2)
      |}
      |
      |class Pair(a: Int)
      |object Pair { def of(a: Int) = new Pair(a) }
      |""".stripMargin

  /** Marks what is highlighted for the `n`th `name`: `«x»`, or `‹x›` for a definition. */
  private def highlighted(index: WorkspaceIndex, file: os.Path, name: String, n: Int): String = {
    val (line, char) = TestPositions.atNth(source, s"\\b$name\\b", n)
    val lines = source.split("\n", -1)
    index.usagesInFile(file, line, char).reverse.foreach { u =>
      val (from, to) = (u.range.startCharacter, u.range.endCharacter)
      val text = lines(u.range.startLine)
      val (open, close) = if (u.isDefinition) ("‹", "›") else ("«", "»")
      lines(u.range.startLine) = text.substring(0, from) + open + text.substring(from, to) + close + text.substring(to)
    }
    lines.filter(l => l.contains("«") || l.contains("‹")).map(_.trim).mkString("\n")
  }

  private def check(compiled: Boolean): Unit = {
    val root = ba.sake.basamake.RepoRoot.path / "tmp" / s"usages-$compiled-${System.currentTimeMillis()}"
    try {
      val file = root / "A.scala"
      os.write(file, source, createFolders = true)
      val index = new WorkspaceIndex(root, new InMemorySymbolTable)
      index.initialize(if (compiled) List(SemanticdbFixture.compile(root)) else Nil)
      index.onDidOpen(file)
      def same(name: String, positions: Int*)(expected: String): Unit =
        positions.foreach(n => assertNoDiff(highlighted(index, file, name, n), expected.stripMargin, s"$name #$n"))

      // from the definition and from each usage, but not the same word elsewhere
      same("Point", 0, 1, 2, 3)("""case class ‹Point›(x: Int, y: Int)
        |val point = «Point»(1, 2)
        |val other: «Point» = point.copy(x = 5)
        |val named = «Point»(y = 1, x = 2)""")
      same("Box", 0, 1, 2, 3)("""class ‹Box›(val size: Int) {
        |def grow(by: Int): «Box» = {
        |new «Box»(size2)
        |def size = new «Box»(3).size""")
      same("by", 0, 1, 2)("""def grow(‹by›: Int): Box = {
        |count = count + «by»
        |val size2 = size + «by»""")
      same("size2", 0, 1)("""val ‹size2› = size + by
        |new Box(«size2»)""")
      same("count", 0, 1, 2)("""var ‹count› = 0
        |«count» = «count» + by""")
      same("x", 0, 1, 2, 3, 5)("""case class Point(‹x›: Int, y: Int)
        |val other: Point = point.copy(«x» = 5)
        |val sum = point.«x» + other.«x» // point.x in a comment
        |val named = Point(y = 1, «x» = 2)""")
      same("size", 2)("def ‹size› = new Box(3).size")
      // an explicit companion is a definition of its own
      same("Pair", 0, 2)("""class ‹Pair›(a: Int)
        |object Pair { def of(a: Int) = new «Pair»(a) }""")
      same("Pair", 1)("object ‹Pair› { def of(a: Int) = new Pair(a) }")
      assertEquals(highlighted(index, file, "comment", 0), "")
    } finally os.remove.all(root)
  }

  test("usages in a file without compiler output")(check(compiled = false))

  test("usages in a compiled file")(check(compiled = true))
}
