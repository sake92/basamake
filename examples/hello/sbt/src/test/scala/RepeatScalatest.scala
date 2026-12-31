package basamake.sbt

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.wordspec.AnyWordSpec

class RepeatFunSuite extends AnyFunSuite {

  test("repeats the words") {
    assert(Repeater.lines(2, Seq("a", "b")) == Seq("a b", "a b"))
  }

  ignore("is ignored") {
    fail("never runs")
  }
}

class RepeatWordSpec extends AnyWordSpec {
  "Repeater" when {
    "given zero" should {
      "print nothing" in {
        assert(Repeater.lines(0, Seq("a")).isEmpty)
      }
    }
  }
}
