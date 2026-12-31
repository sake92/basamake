package foo

import utest.*

object CalculatorUtest extends TestSuite {
  val tests = Tests {
    test("add") {
      assert(Calculator.parse(List("add", "1", "2", "3")) == Right(6))
    }
    test("errors") {
      test("operation") {
        assert(Calculator.parse(List("div", "1")) == Left("Unknown operation: div"))
      }
      test("number") {
        assert(Calculator.parse(List("add", "two")) == Left("Not a number: two"))
      }
    }
  }
}
