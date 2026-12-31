package ba.sake.basamake.index

import munit.FunSuite

class TestCasesTest extends FunSuite {

  private def check(fileName: String, source: String)(expected: (String, String, Int)*): Unit =
    assertEquals(TestCases.of(fileName, source.stripMargin).get.map(t => (t.suite, t.name, t.range.startLine)), expected.toVector)

  test("Scala: tests with a literal name, by suite") {
    check("A.scala", """package a.b
      |package c
      |class Suite extends munit.FunSuite {
      |  test("plain") { 1 }
      |  test("with options".tag(Slow).fail) { 1 }
      |  test("skipped".ignore) { 1 }
      |  test(
      |    "multi (line) \"quoted\"", Slow
      |  ) {
      |    test("inside another") { 1 }
      |  }
      |  for (i <- 1 to 2) test(s"generated $i") { 1 }
      |  if (isLinux) { test("conditional") { 1 } }
      |  helper("other") { 1 }
      |  test("no body")
      |  test("") { 1 }
      |}
      |object Outer {
      |  class Inner { test("nested") { 1 } }
      |}
      |trait Base { test("inherited") { 1 } }
      |""")(
      ("a.b.c.Suite", "plain", 3),
      ("a.b.c.Suite", "with options", 4),
      ("a.b.c.Suite", "multi (line) \"quoted\"", 6),
      ("a.b.c.Suite", "conditional", 12),
      ("a.b.c.Outer$Inner", "nested", 18)
    )
  }

  test("JUnit methods in Scala and Java") {
    check("A.scala", """class S {
      |  @Test def one(): Unit = ()
      |  @org.junit.Test
      |  def two(): Unit = ()
      |  @Before def setup(): Unit = ()
      |  @ParameterizedTest @ValueSource(ints = Array(1, 2)) def three(i: Int): Unit = ()
      |}""")(("S", "one", 1), ("S", "two", 3), ("S", "three", 5))
    check("A.java", """package a;
      |class J {
      |  @Test
      |  public void one() {}
      |  @Before public void setup() {}
      |  static class Inner { @org.junit.Test(timeout = 5) public void two() {} }
      |}""")(("a.J", "one", 3), ("a.J$Inner", "two", 5))
  }

  test("nothing for a source with syntax errors") {
    assertEquals(TestCases.of("A.scala", "class A { test(\"x\" { }"), None)
    assertEquals(TestCases.of("A.java", "class A { void }"), None)
  }
}
