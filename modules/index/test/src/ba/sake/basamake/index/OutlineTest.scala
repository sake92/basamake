package ba.sake.basamake.index

import munit.FunSuite
import scala.meta.internal.semanticdb.Range
import ba.sake.basamake.index.javasrc.JavaOutline
import ba.sake.basamake.index.scalasrc.ScalaOutline

class OutlineTest extends FunSuite {

  private def render(items: Vector[OutlineItem], indent: String = ""): String =
    items.map(i => s"$indent${i.kind} ${i.name}\n${render(i.children, indent + "  ")}").mkString

  /** Editors reject the whole outline when a name lies outside its declaration. */
  private def checkRanges(items: Vector[OutlineItem]): Unit = items.foreach { i =>
    def start(r: Range) = (r.startLine, r.startCharacter)
    def end(r: Range) = (r.endLine, r.endCharacter)
    val ord = summon[Ordering[(Int, Int)]]
    assert(ord.lteq(start(i.range), start(i.nameRange)) && ord.gteq(end(i.range), end(i.nameRange)), i)
    checkRanges(i.children)
  }

  private def check(outline: Option[Vector[OutlineItem]], expected: String): Unit = {
    assertNoDiff(render(outline.get), expected)
    checkRanges(outline.get)
  }

  test("Scala declarations, without parameters, locals and synthetic members") {
    check(ScalaOutline.of("A.scala", """package a
      |package b {
      |  case class P(x: Int, y: Int)(z: Int)
      |  class C(a: Int, val b: Int) { def this() = this(1, 2); var (m, n) = (1, 2); def f(q: Int) = { val local = 1; local } }
      |}
      |trait T { type A; type B = Int; def g: Int; val h: Int }
      |object O { object Inner }
      |enum E(val i: Int) { case X, Y; case Z(w: Int) extends E(1); def k = 1 }
      |extension (s: String) { def e1 = 1; def e2 = 2 }
      |extension (s: String) def e3 = 3
      |given named: Ordering[P] = ???
      |given Ordering[C] = ???
      |def top = 1
      |""".stripMargin), """Class P
      |  Field x
      |  Field y
      |Class C
      |  Field b
      |  Constructor this
      |  Field m
      |  Field n
      |  Method f
      |Trait T
      |  Type A
      |  Type B
      |  Method g
      |  Field h
      |Object O
      |  Object Inner
      |Enum E
      |  Field i
      |  EnumCase X
      |  EnumCase Y
      |  EnumCase Z
      |    Field w
      |  Method k
      |Method e1
      |Method e2
      |Method e3
      |Field named
      |Field given Ordering[C]
      |Method top
      |""".stripMargin)
  }

  test("sbt build definitions") {
    check(ScalaOutline.of("build.sbt", "ThisBuild / version := \"1\"\nlazy val core = project\n"), "Field core\n")
  }

  test("Java declarations") {
    check(JavaOutline.of("""package a;
      |class C { int a, b; final String c = ""; C() {} void m(int p) { int local; } interface I { void n(); } }
      |enum E { X, Y; int k() { return 1; } }
      |record R(int x) { R { } }
      |@interface A { int value(); }
      |""".stripMargin), """Class C
      |  Field a
      |  Field b
      |  Field c
      |  Constructor C
      |  Method m
      |  Trait I
      |    Method n
      |Enum E
      |  EnumCase X
      |  EnumCase Y
      |  Method k
      |Class R
      |  Field x
      |  Constructor R
      |Trait A
      |  Method value
      |""".stripMargin)
  }

  test("no outline for syntax errors") {
    assertEquals(ScalaOutline.of("A.scala", "class A { def ( }"), None)
    assertEquals(JavaOutline.of("class A { void ( }"), None)
  }
}
