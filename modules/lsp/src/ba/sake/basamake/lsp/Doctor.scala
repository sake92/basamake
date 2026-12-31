package ba.sake.basamake.lsp

import ba.sake.tupson.{given, *}
import ba.sake.basamake.bsp.{BuildServerState, BuildServerStatus}

/** Answer of the server command `basamake.doctor`, which has no arguments: what works in this
  * workspace, and why something does not. The editor displays it. Absent fields are None. */
private[lsp] final case class DoctorReport(
    java: DoctorJava,
    workspace: String,
    /** Why `.basamake/config.json` cannot be read. */
    configProblem: Option[String],
    /** Is the workspace index complete, so that navigation finds everything? */
    indexed: Boolean,
    buildServers: List[DoctorBuildServer]
) derives JsonRW

private[lsp] final case class DoctorJava(version: String, home: String, usedHeapMb: Long, maxHeapMb: Long) derives JsonRW

/** @param state `connected`, `starting`, `notRunning`, `stopped` (by the user), `disabled` or `failed` */
private[lsp] final case class DoctorBuildServer(
    name: String,
    bspFile: String,
    state: String,
    problem: Option[String],
    autoCompile: Option[Boolean],
    modules: List[DoctorModule]
) derives JsonRW

/** @param compilerProblem why hover, completion and the like do not work; only for Scala modules
  * @param preciseNavigation from compiler output, rather than only from parsing the sources */
private[lsp] final case class DoctorModule(
    name: String,
    languages: List[String],
    scalaVersion: Option[String],
    compilerProblem: Option[String],
    preciseNavigation: Boolean
) derives JsonRW

private[lsp] object Doctor {

  val Command = "basamake.doctor"
  /** Argument: `{bspFile}`, as in the report. Answers once the build server is connected. */
  val RestartBuildServerCommand = "basamake.restartBuildServer"
  /** Argument: `{bspFile}`. The build server stays stopped until it is restarted. */
  val StopBuildServerCommand = "basamake.stopBuildServer"

  def buildServer(status: BuildServerStatus, compilerProblem: ba.sake.basamake.bsp.ScalaPresentationTarget => Option[String]): DoctorBuildServer = {
    val (state, problem) = status.state match {
      case BuildServerState.Connected      => ("connected", None)
      case BuildServerState.Starting       => ("starting", None)
      case BuildServerState.NotRunning     => ("notRunning", None)
      case BuildServerState.Stopped        => ("stopped", None)
      case BuildServerState.Disabled       => ("disabled", None)
      case BuildServerState.Failed(reason) => ("failed", Some(reason))
    }
    val modules = status.modules.map { module =>
      val problem = module.presentationTarget match {
        case Some(target)                                => compilerProblem(target)
        case None if module.languages.contains("scala") => Some("the build server did not report its Scala version and compiler options")
        case None                                        => None
      }
      DoctorModule(module.name, module.languages, module.scalaVersion, problem, module.hasSemanticdb)
    }
    DoctorBuildServer(status.name, status.bspFile, state, problem, status.autoCompile, modules)
  }

  def java(): DoctorJava = {
    val runtime = Runtime.getRuntime
    def mb(bytes: Long) = bytes / (1024 * 1024)
    DoctorJava(System.getProperty("java.version"), System.getProperty("java.home"), mb(runtime.totalMemory - runtime.freeMemory), mb(runtime.maxMemory))
  }

  def toJson(report: DoctorReport): com.google.gson.JsonElement =
    com.google.gson.JsonParser.parseString(report.toJson)
}
