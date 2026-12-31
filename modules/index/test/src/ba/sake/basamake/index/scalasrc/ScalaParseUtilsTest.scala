package ba.sake.basamake.index.scalasrc

import munit.FunSuite

class ScalaParseUtilsTest extends FunSuite {

  private def parseOk(fileName: String, code: String): Boolean =
    ScalaParseUtils.parseSource(fileName, code).isRight

  test("sbt style: settings expression (bare term) parses") {
    assert(parseOk("build.sbt", """ThisBuild / scalaVersion := "3.3.1""""))
  }

  test("sbt style: multi-statement top-level vals parse") {
    assert(parseOk("build.sbt", "lazy val core = project\nlazy val cli = project.dependsOn(core)"))
  }

  test("sbt style: scala 3 syntax (named given with indentation) parses") {
    assert(parseOk("build.sbt", "given myOrdering: Ordering[Int] with\n  def compare(a: Int, b: Int) = a - b"))
  }

  test("sbt style: xml literal parses (allowed in all scalameta dialects)") {
    assert(parseOk("build.sbt", "val xmlValue = <a/><b/>"))
  }

  test("sbt style: do-while body falls back to Sbt1") {
    assert(parseOk("build.sbt", "def f = do { println(1) } while (false)"))
  }

  test("sbt style: invalid content fails") {
    assert(ScalaParseUtils.parseSource("build.sbt", "class {").isLeft)
  }

  test("scala style: top-level statements now parse (scala 3)") {
    assert(parseOk("Main.scala", "val greeting = \"hello\"\ndef main(): Unit = println(greeting)"))
  }

  test("scala style: plain class still parses") {
    assert(parseOk("Main.scala", "package a\nclass C"))
  }

  test("wrapper: build.sbt → _empty_/build.") {
    assertEquals(ScalaParseUtils.computeWrapper("build.sbt", "_empty_/"), Some("_empty_/build."))
  }

  test("wrapper: plugins.sbt → _empty_/plugins.") {
    assertEquals(ScalaParseUtils.computeWrapper("plugins.sbt", "_empty_/"), Some("_empty_/plugins."))
  }

  test("wrapper: scala file keeps X$package convention") {
    assertEquals(ScalaParseUtils.computeWrapper("Foo.scala", "_empty_/"), Some("_empty_/Foo$package."))
  }

  test("wrapper: package.scala special case keeps package$package") {
    assertEquals(ScalaParseUtils.computeWrapper("package.scala", "com/example/"), Some("com/example/package$package."))
  }

  test("wrapper: sbt with non-empty package owner") {
    assertEquals(ScalaParseUtils.computeWrapper("build.sbt", "com/example/"), Some("com/example/build."))
  }

  test("wrapper: file named exactly .sbt has no wrapper") {
    assertEquals(ScalaParseUtils.computeWrapper(".sbt", "_empty_/"), None)
  }

  test("script style: bare statements between definitions parse") {
    assert(parseOk("run.sc", "#!/usr/bin/env -S scala-cli shebang\n//> using scala 3.7.4\nval a = 1\nprintln(a)\ncase class C(n: Int)\nprintln(C(a))"))
  }

  test("script style: Scala 2 only syntax parses next to bare statements") {
    assert(parseOk("run.sc", "var i = 0\ndo { i += 1 } while (i < 3)\nprintln(i)"))
  }

  test("scala style: bare statements stay an error") {
    assert(!parseOk("Main.scala", "val a = 1\nprintln(a)"))
  }

  test("root owner: a script's wrapper class, as compiled when known") {
    assertEquals(ScalaParseUtils.rootOwner("Main.scala", Nil), "_empty_/")
    assertEquals(ScalaParseUtils.rootOwner("my-script.sc", Nil), "_empty_/my$minusscript$_#")
    assertEquals(ScalaParseUtils.rootOwner("run.sc", List("sub/other$_#x.", "sub/run$_#x.")), "sub/run$_#")
    assertEquals(ScalaParseUtils.rootOwner("run.sc", List("_empty_/run$_.x.")), "_empty_/run$_.")
  }
}
