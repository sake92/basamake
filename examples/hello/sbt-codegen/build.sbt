ThisBuild / scalaVersion := "3.8.4"
ThisBuild / semanticdbEnabled := true

lazy val macros = project

lazy val app = project
  .dependsOn(macros)
  .settings(
    // try adding a dependency here, and complete its package in Main.scala after the reload:
    // libraryDependencies += "com.lihaoyi" %% "os-lib" % "0.11.4",
    Compile / sourceGenerators += Def.task {
      Codegen.planets(baseDirectory.value / "planets.txt", (Compile / sourceManaged).value)
    }.taskValue
  )
