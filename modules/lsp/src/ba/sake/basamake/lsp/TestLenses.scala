package ba.sake.basamake.lsp

import org.eclipse.lsp4j.*
import ba.sake.basamake.bsp.RunnableClass

/** Wire format shared with the editor extension for running test suites:
  *   - code lens command `basamake.test`, implemented by the editor, with argument
  *     `{uri, suite, targets: [{id, name}]}`, and `test` when it is for a single test
  *   - server command `basamake.resolveTest` with argument `{uri, suite, test?, target}`,
  *     returns the same as `basamake.resolveRun` (see [[RunLenses]]) */
private[lsp] object TestLenses {

  val TestCommandId = "basamake.test"
  val ResolveTestCommand = "basamake.resolveTest"

  def isSupportedBy(params: InitializeParams): Boolean =
    InitializationOptions.isEnabled(params, "testCommands")

  /** Separate, since a client that ignores `test` would run the whole suite. */
  def isSupportedForSingleTests(params: InitializeParams): Boolean =
    isSupportedBy(params) && InitializationOptions.isEnabled(params, "singleTests")

  def lens(uri: String, range: Range, suite: String, suites: List[RunnableClass], test: Option[String] = None): CodeLens =
    RunLenses.launchLens("▶ Test", TestCommandId, "suite", uri, range, suite, suites, test)

  /** (uri, target id, suite, single test) */
  def parseArguments(params: ExecuteCommandParams): Either[String, (String, String, String, Option[String])] =
    RunLenses.parseArguments(params, classField = "suite")
      .map((uri, target, suite) => (uri, target, suite, RunLenses.argument(params, "test").toOption))
}
