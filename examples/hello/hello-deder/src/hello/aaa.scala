package hello

object dederutils:
  def greet(name: String): String =
    s"Hello, $name!"

 

trait Parent {
  def greet(): String
}

class Child extends Parent {

  override def greet(): String = "Hello from Child"
}
