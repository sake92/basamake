package ba.sake.basamake.lsp

import munit.FunSuite
import ba.sake.basamake.RepoRoot
import ba.sake.basamake.bsp.{BspTestSuite, TestFrameworks}

/** Runs real suites of every supported framework, in a JVM of their own. */
class TestLauncherTest extends FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min") // downloads the frameworks in CI

  private val sources =
    """//> using scala 3.7.4
      |//> using test.dep org.scalameta::munit::1.0.4
      |//> using test.dep org.scalatest::scalatest::3.2.19
      |//> using test.dep com.lihaoyi::utest::0.8.5
      |//> using test.dep dev.zio::zio-test-sbt::2.1.14
      |//> using test.dep com.disneystreaming::weaver-cats::0.8.4
      |//> using test.dep org.specs2::specs2-core::5.5.8
      |//> using test.dep org.scalacheck::scalacheck::1.18.1
      |//> using test.dep com.github.sbt:junit-interface:0.13.3
      |//> using test.dep com.github.sbt.junit:jupiter-interface:0.15.1
      |//> using test.dep org.junit.jupiter:junit-jupiter-params:5.13.4
      |package demo
      |class MunitGood extends munit.FunSuite { test("good") {} }
      |class MunitBad extends munit.FunSuite { test("good") {}; test("bad") { assertEquals(1, 2) } }
      |class ScalaTestGood extends org.scalatest.funsuite.AnyFunSuite { test("good") {} }
      |class ScalaTestBad extends org.scalatest.funsuite.AnyFunSuite { test("good") {}; test("bad") { assert(1 == 2) } }
      |object UtestGood extends utest.TestSuite { import utest.*; val tests = Tests { test("good") { 1 } } }
      |object UtestBad extends utest.TestSuite { import utest.*; val tests = Tests { test("good") { 1 }; test("bad") { throw new Exception("boom") } } }
      |object ZioGood extends zio.test.ZIOSpecDefault { import zio.test.*; def spec = suite("z")(test("good")(assertTrue(true))) }
      |object ZioBad extends zio.test.ZIOSpecDefault { import zio.test.*; def spec = suite("z")(test("good")(assertTrue(true)), test("bad")(assertTrue(1 == 2))) }
      |object WeaverGood extends weaver.SimpleIOSuite { pureTest("good")(expect(true)) }
      |object WeaverBad extends weaver.SimpleIOSuite { pureTest("good")(expect(true)); pureTest("bad")(expect(1 == 2)) }
      |class Specs2Good extends org.specs2.mutable.Specification { "good" in { 1 === 1 } }
      |class Specs2Bad extends org.specs2.mutable.Specification { "good" in { 1 === 1 }; "bad" in { 1 === 2 } }
      |object ScalaCheckGood extends org.scalacheck.Properties("p") { property("good") = org.scalacheck.Prop.forAll((i: Int) => i == i) }
      |object ScalaCheckBad extends org.scalacheck.Properties("p") { property("good") = org.scalacheck.Prop.forAll((i: Int) => i == i); property("bad") = org.scalacheck.Prop.forAll((i: Int) => i != i) }
      |class JUnitGood { @org.junit.Test def good(): Unit = () }
      |class JUnitBad { @org.junit.Test def good(): Unit = (); @org.junit.Test def bad(): Unit = org.junit.Assert.assertEquals(1, 2) }
      |class JupiterGood { @org.junit.jupiter.api.Test def good(): Unit = () }
      |class JupiterBad { @org.junit.jupiter.api.Test def good(): Unit = (); @org.junit.jupiter.api.Test def bad(): Unit = org.junit.jupiter.api.Assertions.assertEquals(1, 2) }
      |class MunitMany extends munit.FunSuite { test("a (b), c") { println("ran-1") }; test("a (b), c d") { println("ran-2") }; test("$x.y") { println("ran-3") } }
      |class ScalaTestMany extends org.scalatest.funsuite.AnyFunSuite { test("a (b), c") { println("ran-1") }; test("a (b), c d") { println("ran-2") }; test("$x.y") { println("ran-3") } }
      |class JUnitMany { @org.junit.Test def a(): Unit = println("ran-1"); @org.junit.Test def ab(): Unit = println("ran-2"); @org.junit.Test def x$y(): Unit = println("ran-3") }
      |class JupiterMany {
      |  import org.junit.jupiter.api.Test
      |  import org.junit.jupiter.params.ParameterizedTest
      |  import org.junit.jupiter.params.provider.ValueSource
      |  @Test def a(): Unit = println("ran-1")
      |  @Test def ab(): Unit = println("ran-2")
      |  @ParameterizedTest @ValueSource(ints = Array(3, 4)) def p(i: Int): Unit = println(s"ran-$i")
      |}
      |""".stripMargin

  private lazy val root = RepoRoot.path / "tmp" / s"test-launcher-${System.currentTimeMillis()}"
  private var classpath: List[String] = Nil

  override def beforeAll(): Unit = {
    os.write(root / "Suites.test.scala", sources, createFolders = true)
    classpath = os.proc("scala-cli", "compile", "--test", "--server=false", ".", "--print-class-path")
      .call(cwd = root, stderr = os.Pipe).out.text().trim.split(java.io.File.pathSeparator).toList
  }

  override def afterAll(): Unit = BspProjectFixture.remove(root)

  private def run(framework: String, suite: String, classpath: List[String] = classpath, test: Option[String] = None): os.CommandResult = {
    val (launcher, arguments) = TestFrameworks.commandFor(List(BspTestSuite(suite, framework)), suite, test).get
    val entries = classpath :+ TestFrameworks.launcherJar(root / "launcher").toString
    val javaExe = os.Path(System.getProperty("java.home")) / "bin" / "java"
    os.proc(javaExe, launcher, arguments).call(
      cwd = root, check = false, mergeErrIntoOut = true,
      env = Map("CLASSPATH" -> entries.mkString(java.io.File.pathSeparator)))
  }

  for ((framework, name) <- List("munit" -> "Munit", "ScalaTest" -> "ScalaTest", "utest" -> "Utest", "\u001b[4mZIO Test\u001b[0m" -> "Zio",
      "weaver-cats-effect" -> "Weaver", "specs2" -> "Specs2", "ScalaCheck" -> "ScalaCheck", "JUnit" -> "JUnit", "Jupiter" -> "Jupiter"))
    test(s"$name: tests are listed by name and a failure sets the exit code") {
      val good = run(framework, s"demo.${name}Good")
      assertEquals(good.exitCode, 0, good.out.text())
      assert(good.out.text().contains("good"), good.out.text())
      val bad = run(framework, s"demo.${name}Bad")
      assertEquals(bad.exitCode, 1, bad.out.text())
      assert(bad.out.text().contains("good") && bad.out.text().contains("bad"), bad.out.text())
    }

  for ((framework, name, first, third) <- List(("munit", "Munit", "a (b), c", "$x.y"), ("ScalaTest", "ScalaTest", "a (b), c", "$x.y"), ("JUnit", "JUnit", "a", "x$y")))
    test(s"$name: a single test runs alone, whatever its name") {
      for ((test, expected) <- List(first -> "ran-1", third -> "ran-3")) {
        val res = run(framework, s"demo.${name}Many", test = Some(test))
        assertEquals(res.exitCode, 0, res.out.text())
        assertEquals("ran-\\d".r.findAllIn(res.out.text()).toList, List(expected), res.out.text())
      }
    }

  test("JUnit 5: a parameterized test runs with all its values, and only when selected") {
    for ((test, expected) <- List("a" -> List("ran-1"), "p" -> List("ran-3", "ran-4"))) {
      val res = run("Jupiter", "demo.JupiterMany", test = Some(test))
      assertEquals(res.exitCode, 0, res.out.text())
      assertEquals("ran-\\d".r.findAllIn(res.out.text()).toList, expected, res.out.text())
    }
  }

  test("works without the test-interface on the project's classpath") {
    val res = run("ScalaTest", "demo.ScalaTestGood", classpath.filterNot(_.contains("-interface")))
    assertEquals(res.exitCode, 0, res.out.text())
  }

  test("a suite that cannot be run is an error") {
    val res = run("munit", "demo.ScalaTestGood")
    assertEquals(res.exitCode, 2)
    assert(res.out.text().contains("demo.ScalaTestGood is not a munit suite."), res.out.text())
  }
}
