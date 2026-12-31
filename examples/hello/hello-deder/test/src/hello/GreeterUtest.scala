package hello

import utest.*

object GreeterUtest extends TestSuite {
  val tests = Tests {
    test("greet") {
      test("name") {
        assert(dederutils.greet("Ada") == "Hello, Ada!")
      }
      test("empty") {
        assert(dederutils.greet("") == "Hello, !")
      }
    }
  }
}
