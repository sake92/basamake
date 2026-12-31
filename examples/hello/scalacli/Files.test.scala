//> using test.dep org.scalameta::munit::1.3.7
//> using test.dep org.scalatest::scalatest::3.2.20

import org.scalatest.funsuite.AnyFunSuite

class FilesMunitTest extends munit.FunSuite {

  test("parses files and options") {
    assertEquals(Files.parse(Seq("--limit", "1", "a", "b")), Some(FilesConfig(Seq("a", "b"), limit = 1)))
  }

  test("rejects a limit that is not a number") {
    assertEquals(Files.parse(Seq("--limit", "one", "a")), None)
  }
}

class FilesScalatest extends AnyFunSuite {

  test("is quiet by default") {
    assert(Files.parse(Seq("a")).exists(!_.verbose))
  }
}
