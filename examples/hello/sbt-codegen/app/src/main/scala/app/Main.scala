package app

import generated.Planets
import macros.Fields

case class Moon(name: String, planet: String)

@main def planets(): Unit = {
  val moon = Moon("Luna", Planets.earth)
  // hover over `fields`: its type comes from the macro
  val fields = Fields.names[Moon]
  println(Fields.debug(moon.planet))
  println(fields)
}
