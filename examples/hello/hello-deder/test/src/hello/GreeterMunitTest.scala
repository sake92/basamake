package hello

class GreeterMunitTest extends munit.FunSuite {

  test("greets once by default") {
    assertEquals(Greeter.greetings("Ada", times = 1, shout = false), Seq("Hello, Ada!"))
  }

  test("shouts") {
    assertEquals(Greeter.greetings("Ada", times = 2, shout = true), Seq("HELLO, ADA!", "HELLO, ADA!"))
  }

  test("is expected to fail".fail) {
    assertEquals(Greeter.greetings("Ada", times = 1, shout = false), Nil)
  }

  test("is ignored".ignore) {
    fail("never runs")
  }

  // the name is computed, so it has no lens of its own
  for (times <- 0 to 2)
    test(s"greets $times times") {
      assertEquals(Greeter.greetings("Ada", times, shout = false).size, times)
    }
}
