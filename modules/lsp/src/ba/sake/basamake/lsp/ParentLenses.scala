package ba.sake.basamake.lsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.*
import ba.sake.basamake.index.SymbolUtils

/** Wire format shared with the editor extension for "go to parent" lenses:
  *   - code lens command `basamake.showParent`, implemented by the editor, with
  *     argument `{uri, symbol}`
  *   - server command `basamake.resolveParent` with the same argument, returns the
  *     `Location` of the overridden member. Resolved only on a click, because it may
  *     have to index a dependency. */
private[lsp] object ParentLenses {

  val ShowCommandId = "basamake.showParent"
  val ResolveParentCommand = "basamake.resolveParent"

  def isSupportedBy(params: InitializeParams): Boolean =
    InitializationOptions.isEnabled(params, "parentLenses")

  def lens(uri: String, range: Range, parentSymbol: String): CodeLens = {
    val argument = new JsonObject()
    argument.addProperty("uri", uri)
    argument.addProperty("symbol", parentSymbol)
    new CodeLens(range, new Command(s"↑ ${displayName(parentSymbol)}", ShowCommandId, java.util.List.of(argument)), null)
  }

  /** (uri, parent symbol) */
  def parseArguments(params: ExecuteCommandParams): Either[String, (String, String)] =
    for {
      uri <- RunLenses.argument(params, "uri")
      symbol <- RunLenses.argument(params, "symbol")
    } yield (uri, symbol)

  /** `a/Shape#area().` → `Shape.area` */
  def displayName(symbol: String): String = {
    val name = SymbolUtils.shortNameOf(symbol)
    val owner = SymbolUtils.shortNameOf(symbol.substring(0, symbol.lastIndexOf(name)))
    List(owner, name).filter(_.nonEmpty).map(_.stripPrefix("`").stripSuffix("`")).mkString(".")
  }
}
