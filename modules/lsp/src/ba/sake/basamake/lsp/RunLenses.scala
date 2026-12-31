package ba.sake.basamake.lsp

import com.google.gson.{JsonArray, JsonObject}
import org.eclipse.lsp4j.*
import ba.sake.basamake.bsp.{RunCommand, RunnableClass}

/** Wire format shared with the editor extension for running main classes:
  *   - code lens command `basamake.run`, implemented by the editor, with argument
  *     `{uri, mainClass, targets: [{id, name}]}`
  *   - server command `basamake.resolveRun` with argument `{uri, mainClass, target}`,
  *     returns `{java, mainClass, classpath, jvmOptions, cwd, env, arguments}` */
private[lsp] object RunLenses {

  val RunCommandId = "basamake.run"
  val ResolveRunCommand = "basamake.resolveRun"

  def isSupportedBy(params: InitializeParams): Boolean =
    InitializationOptions.isEnabled(params, "runCommands")

  def canRefresh(params: InitializeParams): Boolean =
    Option(params.getCapabilities)
      .flatMap(c => Option(c.getWorkspace))
      .flatMap(w => Option(w.getCodeLens))
      .exists(l => java.lang.Boolean.TRUE == l.getRefreshSupport)

  def lens(uri: String, range: Range, mainClass: String, mains: List[RunnableClass]): CodeLens =
    launchLens("▶ Run", RunCommandId, "mainClass", uri, range, mainClass, mains)

  /** @param classField argument field with the name of the class to launch
    * @param test sent as `test` */
  def launchLens(title: String, commandId: String, classField: String, uri: String, range: Range, className: String, runnables: List[RunnableClass], test: Option[String] = None): CodeLens = {
    val targets = new JsonArray()
    runnables.sortBy(_.targetName).foreach { runnable =>
      val target = new JsonObject()
      target.addProperty("id", runnable.target.getUri)
      target.addProperty("name", runnable.targetName)
      targets.add(target)
    }
    val argument = new JsonObject()
    argument.addProperty("uri", uri)
    argument.addProperty(classField, className)
    test.foreach(argument.addProperty("test", _))
    argument.add("targets", targets)
    new CodeLens(range, new Command(title, commandId, java.util.List.of(argument)), null)
  }

  /** (uri, target id, class to launch) */
  def parseArguments(params: ExecuteCommandParams, classField: String = "mainClass"): Either[String, (String, String, String)] = {
    for {
      uri <- argument(params, "uri")
      target <- argument(params, "target")
      className <- argument(params, classField)
    } yield (uri, target, className)
  }

  /** Field `name` of the command's only argument, an object. */
  def argument(params: ExecuteCommandParams, name: String): Either[String, String] =
    Option(params.getArguments).filterNot(_.isEmpty).map(_.get(0)).collect { case o: JsonObject => o }
      .flatMap(o => Option(o.get(name))).filter(_.isJsonPrimitive).map(_.getAsString)
      .toRight(s"${params.getCommand}: missing argument '$name'")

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
    res.add("arguments", array(command.arguments))
    res
  }
}
