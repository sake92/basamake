package app

import macros.Fields

case class Moon(name: String, planet: String)

@main def showMacros(): Unit = {
  val moon = Moon("Luna", "Earth")
  // hover over `fields`: its type comes from the macro
  val fields = Fields.names[Moon]
  println(fields)
  println(Fields.debug(moon.planet))
}
