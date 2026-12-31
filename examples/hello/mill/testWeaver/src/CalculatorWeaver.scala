package foo

import cats.effect.IO
import weaver.SimpleIOSuite

object CalculatorWeaver extends SimpleIOSuite {

  pureTest("multiplies") {
    expect.same(Calculator.parse(List("mul", "4", "5")), Right(20))
  }

  test("runs an effect") {
    IO(Calculator.parse(Nil)).map(result => expect(result.isLeft))
  }
}
