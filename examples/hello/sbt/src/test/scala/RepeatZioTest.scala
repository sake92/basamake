package basamake.sbt

import zio.test.*

object RepeatZioTest extends ZIOSpecDefault {
  def spec = suite("Repeater")(
    test("repeats the words") {
      assertTrue(Repeater.lines(2, Seq("a")) == Seq("a", "a"))
    },
    test("any number of times") {
      check(Gen.int(0, 100))(times => assertTrue(Repeater.lines(times, Seq("a")).size == times))
    }
  )
}
