package ba.sake.basamake.lsp

import scala.jdk.CollectionConverters.*
import org.eclipse.lsp4j.*

/** Code actions whose edits come from the presentation compiler. */
private[lsp] object QuickFixes {
  val Kinds: List[String] = List(CodeActionKind.QuickFix, CodeActionKind.RefactorRewrite)

  /** A client can ask for some kinds only, such as `refactor`, which includes `refactor.rewrite`. */
  def isWanted(context: CodeActionContext, kind: String): Boolean =
    Option(context.getOnly).forall(_.asScala.exists(only => kind == only || kind.startsWith(only + ".")))

  /** Scala 2 and 3 agree on the start of these messages. */
  private val MissingMembers = """(?s)(object creation impossible|class .* needs to be abstract).*""".r

  def missingMembers(context: CodeActionContext): Option[Diagnostic] =
    context.getDiagnostics.asScala.find(d => MissingMembers.matches(messageOf(d)))

  def implementMembers(uri: String, diagnostic: Diagnostic, edits: List[TextEdit]): CodeAction = {
    val action = codeAction("Implement missing members", CodeActionKind.QuickFix, uri, edits)
    action.setDiagnostics(java.util.List.of(diagnostic))
    action
  }

  def insertType(uri: String, edits: List[TextEdit]): CodeAction =
    codeAction("Insert inferred type", CodeActionKind.RefactorRewrite, uri, edits)

  private def codeAction(title: String, kind: String, uri: String, edits: List[TextEdit]): CodeAction = {
    val action = new CodeAction(title)
    action.setKind(kind)
    action.setEdit(new WorkspaceEdit(java.util.Map.of(uri, edits.asJava)))
    action
  }

  private def messageOf(diagnostic: Diagnostic): String = {
    val message = diagnostic.getMessage
    if (message.isLeft) message.getLeft else message.getRight.getValue
  }
}
