package app

import generated.Planets

@main def showPlanets(): Unit = {
  // type `Planets.` here: its members come from app/planets.txt
  println(Planets.earth)
}
