package ba.sake.basamake.lsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.*

/** Wire format shared with the editor extension for "N implementations" lenses:
  * command `basamake.showImplementations`, implemented by the editor, with argument
  * `{uri, position: {line, character}}`. The editor asks `textDocument/implementation`
  * at that position on a click, so the locations are never outdated. */
private[lsp] object ImplementationLenses {

  val ShowCommandId = "basamake.showImplementations"

  def isSupportedBy(params: InitializeParams): Boolean =
    InitializationOptions.isEnabled(params, "implementationLenses")

  def lens(uri: String, range: Range, count: Int): CodeLens = {
    val position = new JsonObject()
    position.addProperty("line", range.getStart.getLine)
    position.addProperty("character", range.getStart.getCharacter)
    val argument = new JsonObject()
    argument.addProperty("uri", uri)
    argument.add("position", position)
    val title = if (count == 1) "1 implementation" else s"$count implementations"
    new CodeLens(range, new Command(title, ShowCommandId, java.util.List.of(argument)), null)
  }
}
