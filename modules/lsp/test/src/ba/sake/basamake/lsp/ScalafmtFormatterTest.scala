package ba.sake.basamake.lsp

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer
import munit.FunSuite

/** With real scalafmt versions, downloaded into Coursier's cache. */
class ScalafmtFormatterTest extends FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(3, "min")

  private class Fixture(val root: os.Path) {
    val errors = ListBuffer.empty[String]
    val loads = ListBuffer.empty[String]
    val failingLoads = new AtomicInteger
    val formatter = new ScalafmtFormatter(root, errors += _, version => load => {
      loads += version
      if (failingLoads.getAndDecrement() > 0) throw new java.io.IOException("offline")
      load()
    })
    private var configTime = System.currentTimeMillis()
    def configure(text: String): Unit = {
      os.write.over(root / ".scalafmt.conf", text)
      configTime += 2000 // noticed by its time
      os.mtime.set(root / ".scalafmt.conf", configTime)
    }
    def format(code: String, file: String = "A.scala"): Option[String] = formatter.format(root / os.RelPath(file), code)
  }

  private def withFixture(body: Fixture => Unit): Unit = {
    val root = os.temp.dir(prefix = "scalafmt")
    val fixture = new Fixture(root)
    try body(fixture)
    finally {
      fixture.formatter.close()
      os.remove.all(root)
    }
  }

  private val ugly = "object A{val x=1}"
  private val formatted = "object A { val x = 1 }\n"

  test("uses the configured version and rules, also after they change") {
    withFixture { f =>
      assertEquals(f.format(ugly), None, "no configuration, no formatting")
      f.configure("version = 3.8.3\nrunner.dialect = scala3\n")
      f.formatter.warmUp(f.root / "A.scala")
      assertEquals(f.format(ugly), Some(formatted))
      assertEquals(f.format("def f(a:Int)={\n        a}"), Some("def f(a: Int) = {\n  a\n}\n"))
      f.configure("version = 3.11.5\nrunner.dialect = scala3\nindent.main = 4\n")
      assertEquals(f.format("def f(a:Int)={\n        a}"), Some("def f(a: Int) = {\n    a\n}\n"))
      assertEquals(f.loads.toList, List("3.8.3", "3.11.5"), "each is loaded once")
      assertEquals(f.errors.toList, Nil)
    }
  }

  test("sbt files are formatted; excluded, Java and library files are not") {
    withFixture { f =>
      f.configure("version = 3.8.3\nrunner.dialect = scala3\nproject.excludePaths = [\"glob:**/gen/**\"]\n")
      assertEquals(f.format("name:=\"x\"\nscalaVersion:=\"3\"", "build.sbt"), Some("name := \"x\"\nscalaVersion := \"3\"\n"))
      assertEquals(f.format(ugly, "gen/A.scala"), Some(ugly))
      assertEquals(f.format("class A{}", "A.java"), None)
      assertEquals(f.formatter.format(f.root / os.up / "A.scala", ugly), None)
    }
  }

  test("code with a syntax error stays as it is, without a message") {
    withFixture { f =>
      f.configure("version = 3.8.3\nrunner.dialect = scala3\n")
      assertEquals(f.format("object A {"), None)
      assertEquals(f.errors.toList, Nil)
      assertEquals(f.format(ugly), Some(formatted))
    }
  }

  test("a problem in the configuration is shown once, until it is fixed") {
    withFixture { f =>
      f.configure("maxColumn = 100\n")
      f.formatter.warmUp(f.root / "A.scala")
      assertEquals(f.errors.toList, Nil, "only shown when formatting")
      for (_ <- 1 to 3) assertEquals(f.format(ugly), None)
      assertEquals(f.errors.toList, List("Cannot format: .scalafmt.conf has no version. Add a line such as: version = \"3.11.5\""))
      f.configure("version = 3.8.3\nrunner.dialect = scala3\n")
      assertEquals(f.format(ugly), Some(formatted))
      f.configure("version = 3.8.3\nrunner.dialect = scala3\nmaxColum = 100\n")
      assertEquals(f.format(ugly), None)
      assertEquals(f.errors.size, 2)
      assert(f.errors.last.contains("maxColum"), f.errors.last)
    }
  }

  test("a failed download is tried again") {
    withFixture { f =>
      f.configure("version = 3.8.3\nrunner.dialect = scala3\n")
      f.failingLoads.set(1)
      assertEquals(f.format(ugly), None)
      assert(f.errors.last.contains("3.8.3") && f.errors.last.contains("offline"), f.errors.last)
      assertEquals(f.format(ugly), Some(formatted))
    }
  }
}
