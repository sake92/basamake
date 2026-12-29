package ba.sake.basamake.lsp

import com.google.gson.{JsonArray, JsonObject}
import org.eclipse.lsp4j.*
import ba.sake.basamake.bsp.{RunCommand, RunnableMain}

/** Wire format shared with the editor extension for running main classes:
  *   - code lens command `basamake.run`, implemented by the editor, with argument
  *     `{uri, mainClass, targets: [{id, name}]}`
  *   - server command `basamake.resolveRun` with argument `{uri, mainClass, target}`,
  *     returns `{java, mainClass, classpath, jvmOptions, cwd, env}` */
private[lsp] object RunLenses {

  val RunCommandId = "basamake.run"
  val ResolveRunCommand = "basamake.resolveRun"

  def isSupportedBy(params: InitializeParams): Boolean =
    params.getInitializationOptions match {
      case options: JsonObject =>
        Option(options.get("runCommands")).exists(v => v.isJsonPrimitive && v.getAsBoolean)
      case _ => false
    }

  def canRefresh(params: InitializeParams): Boolean =
    Option(params.getCapabilities)
      .flatMap(c => Option(c.getWorkspace))
      .flatMap(w => Option(w.getCodeLens))
      .exists(l => java.lang.Boolean.TRUE == l.getRefreshSupport)

  def lens(uri: String, range: Range, mainClass: String, mains: List[RunnableMain]): CodeLens = {
    val targets = new JsonArray()
    mains.sortBy(_.targetName).foreach { main =>
      val target = new JsonObject()
      target.addProperty("id", main.target.getUri)
      target.addProperty("name", main.targetName)
      targets.add(target)
    }
    val argument = new JsonObject()
    argument.addProperty("uri", uri)
    argument.addProperty("mainClass", mainClass)
    argument.add("targets", targets)
    new CodeLens(range, new Command("▶ Run", RunCommandId, java.util.List.of(argument)), null)
  }

  /** (uri, target id, main class) */
  def parseArguments(params: ExecuteCommandParams): Either[String, (String, String, String)] = {
    val argument = Option(params.getArguments).filterNot(_.isEmpty).map(_.get(0)).collect { case o: JsonObject => o }
    def field(name: String) =
      argument.flatMap(o => Option(o.get(name))).filter(_.isJsonPrimitive).map(_.getAsString)
        .toRight(s"${params.getCommand}: missing argument '$name'")
    for {
      uri <- field("uri")
      target <- field("target")
      mainClass <- field("mainClass")
    } yield (uri, target, mainClass)
  }

  def toJson(command: RunCommand): JsonObject = {
    def array(values: List[String]) = {
      val res = new JsonArray()
      values.foreach(res.add)
      res
    }
    val env = new JsonObject()
    command.environment.foreach((k, v) => env.addProperty(k, v))
    val res = new JsonObject()
    res.addProperty("java", command.javaExecutable)
    res.addProperty("mainClass", command.mainClass)
    res.add("classpath", array(command.classpath.map(_.toString)))
    res.add("jvmOptions", array(command.jvmOptions))
    res.addProperty("cwd", command.workingDirectory.toString)
    res.add("env", env)
    res
  }
}
