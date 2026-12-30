package ba.sake.basamake.lsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.InitializeParams

/** Opt-in flags the client sends in `initializationOptions`. */
private[lsp] object InitializationOptions {

  def isEnabled(params: InitializeParams, name: String): Boolean =
    params.getInitializationOptions match {
      case options: JsonObject =>
        Option(options.get(name)).exists(v => v.isJsonPrimitive && v.getAsBoolean)
      case _ => false
    }
}
