package basamake.sbt

import cats.effect.IO
import weaver.SimpleIOSuite

object RepeatWeaver extends SimpleIOSuite {

  pureTest("joins the words with spaces") {
    expect.same(Repeater.lines(1, Seq("a", "b")), Seq("a b"))
  }

  test("runs an effect") {
    IO(Repeater.lines(3, Seq("a"))).map(lines => expect(lines.size == 3))
  }
}
