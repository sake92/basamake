package ba.sake.basamake.lsp

import scala.jdk.CollectionConverters.*
import scala.meta.internal.semanticdb.Range as IndexRange
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either as LspEither
import ba.sake.basamake.index.{DeclarationKind, OutlineItem}
import ba.sake.basamake.index.indexing.FoundSymbol
import ba.sake.basamake.index.javasrc.JavaOutline
import ba.sake.basamake.index.scalasrc.ScalaOutline

/** Outline of a file and workspace symbol search, as LSP types. */
private[lsp] object Symbols {

  val MaxSearchResults = 200

  /** None when the text has syntax errors. */
  def outline(fileName: String, text: String): Option[java.util.List[DocumentSymbol]] = {
    val items = if (fileName.endsWith(".java")) JavaOutline.of(text) else ScalaOutline.of(fileName, text)
    items.map(_.map(documentSymbol).asJava)
  }

  def workspaceSymbol(found: FoundSymbol, location: Location): WorkspaceSymbol = {
    val container = if (found.container.isEmpty) null else found.container
    new WorkspaceSymbol(found.name, symbolKind(found.kind), LspEither.forLeft(location), container)
  }

  private def documentSymbol(item: OutlineItem): DocumentSymbol =
    new DocumentSymbol(item.name, symbolKind(item.kind), range(item.range), range(item.nameRange), null,
      item.children.map(documentSymbol).asJava)

  private def range(r: IndexRange): Range =
    new Range(new Position(r.startLine, r.startCharacter), new Position(r.endLine, r.endCharacter))

  private def symbolKind(kind: DeclarationKind): SymbolKind = kind match {
    case DeclarationKind.Class       => SymbolKind.Class
    case DeclarationKind.Trait       => SymbolKind.Interface
    case DeclarationKind.Object      => SymbolKind.Module
    case DeclarationKind.Enum        => SymbolKind.Enum
    case DeclarationKind.EnumCase    => SymbolKind.EnumMember
    case DeclarationKind.Method      => SymbolKind.Method
    case DeclarationKind.Constructor => SymbolKind.Constructor
    case DeclarationKind.Field       => SymbolKind.Field
    case DeclarationKind.Type        => SymbolKind.TypeParameter
  }
}
