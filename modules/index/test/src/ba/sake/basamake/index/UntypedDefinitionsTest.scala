package ba.sake.basamake.index

import munit.FunSuite

class UntypedDefinitionsTest extends FunSuite {
  private val source =
    """object Main {
      |  val untyped = 1
      |  val typed: Int = 1
      |  def method(param: Int) = {
      |    var local = param
      |    local
      |  }
      |  val (left, right) = (1, 2)
      |}
      |""".stripMargin

  private def isAt(name: String): Boolean = {
    val line = source.linesIterator.indexWhere(_.contains(name))
    UntypedDefinitions.isAt("Main.scala", source, line, source.linesIterator.toList(line).indexOf(name) + 1)
  }

  test("only names of definitions without a type are found") {
    List("untyped", "method", "local").foreach(name => assert(isAt(name), name))
    List("typed: Int", "param", "left", "Main").foreach(name => assert(!isAt(name), name))
  }

  test("code with a syntax error has none") {
    assert(!UntypedDefinitions.isAt("Main.scala", "object Main { val a = ", 0, 18))
  }
}
