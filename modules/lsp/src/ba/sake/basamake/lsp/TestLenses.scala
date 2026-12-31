package ba.sake.basamake.lsp

import org.eclipse.lsp4j.*
import ba.sake.basamake.bsp.RunnableClass

/** Wire format shared with the editor extension for running test suites:
  *   - code lens command `basamake.test`, implemented by the editor, with argument
  *     `{uri, suite, targets: [{id, name}]}`
  *   - server command `basamake.resolveTest` with argument `{uri, suite, target}`,
  *     returns the same as `basamake.resolveRun` (see [[RunLenses]]) */
private[lsp] object TestLenses {

  val TestCommandId = "basamake.test"
  val ResolveTestCommand = "basamake.resolveTest"

  def isSupportedBy(params: InitializeParams): Boolean =
    InitializationOptions.isEnabled(params, "testCommands")

  def lens(uri: String, range: Range, suite: String, suites: List[RunnableClass]): CodeLens =
    RunLenses.launchLens("▶ Test", TestCommandId, "suite", uri, range, suite, suites)

  /** (uri, target id, suite) */
  def parseArguments(params: ExecuteCommandParams): Either[String, (String, String, String)] =
    RunLenses.parseArguments(params, classField = "suite")
}
