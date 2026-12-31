package hello

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** `test("...")` style: each test has its own lens. */
class GreeterFunSuite extends AnyFunSuite with Matchers {

  test("greets by name") {
    dederutils.greet("Ada") shouldBe "Hello, Ada!"
  }

  test("greets nobody") {
    Greeter.greetings("Ada", times = 0, shout = false) shouldBe empty
  }
}

/** Another style: only the whole suite has a lens. */
class GreeterFlatSpec extends AnyFlatSpec with Matchers {

  "Greeter" should "repeat the greeting" in {
    Greeter.greetings("Ada", times = 3, shout = false) should have size 3
  }

  it should "learn new languages" in pending
}
