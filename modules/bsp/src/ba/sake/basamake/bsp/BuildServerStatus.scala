package ba.sake.basamake.bsp

/** What is known about one BSP configuration, without asking its build server anything.
  * @param autoCompile None when the user was not asked yet
  * @param modules only of a connected build server */
final case class BuildServerStatus(
    name: String,
    bspFile: String,
    state: BuildServerState,
    autoCompile: Option[Boolean],
    modules: List[ModuleStatus]
)

enum BuildServerState {
  case Connected, Starting, NotRunning, Stopped, Disabled
  case Failed(reason: String)
}

/** @param presentationTarget what hover and completion work with, if the build server provided it
  * @param hasSemanticdb is there compiler output for precise navigation */
final case class ModuleStatus(
    name: String,
    languages: List[String],
    scalaVersion: Option[String],
    presentationTarget: Option[ScalaPresentationTarget],
    hasSemanticdb: Boolean
)
