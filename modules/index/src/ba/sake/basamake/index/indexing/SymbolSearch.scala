package ba.sake.basamake.index.indexing

import scala.collection.mutable
import scala.meta.internal.semanticdb.Range
import ba.sake.basamake.index.*

/** @param container dotted owner, e.g. `com.foo.Shape`; empty in the default package */
case class FoundSymbol(definition: SymbolDefinition, name: String, container: String, kind: DeclarationKind)

/** Search of the workspace's declarations by name. */
private[indexing] object SymbolSearch {

  /** Best matches first. `query` matches names that contain its letters in that
    * order, ignoring case, since editors filter the results fuzzily themselves. */
  def search(symbolTable: SymbolTable, query: String, limit: Int)(accept: os.Path => Boolean): Vector[FoundSymbol] = {
    val wanted = query.filterNot(_.isWhitespace)
    if (wanted.isEmpty) return Vector.empty
    val matches = symbolTable.iterator
      .filter(d => isMember(d.symbol))
      .flatMap { d =>
        val name = plain(d.shortName)
        rank(name, wanted).map(r => (r, d, name))
      }
      .filter((_, d, _) => accept(d.path))
      .toVector
      .sortBy((r, d, name) => (r, !d.isType, name.length, name, d.symbol, d.path.toString))

    // a class shares its position with its synthetic members and companion
    val byFile = mutable.Map.empty[os.Path, Set[SymbolDefinition]]
    def inFile(path: os.Path) = byFile.getOrElseUpdate(path, symbolTable.byPath(path))
    val written = mutable.Map.empty[os.Path, Map[Range, String]]
    def isWritten(d: SymbolDefinition) = {
      val names = written.getOrElseUpdate(d.path, inFile(d.path).toVector.filter(o => isMember(o.symbol)).groupBy(_.range)
        .map((range, ds) => range -> ds.minBy(o => (!o.isType, o.shortName.length, o.symbol)).symbol))
      hasPosition(d.range) && names.get(d.range).contains(d.symbol)
    }
    matches.iterator
      .filter((_, d, _) => isWritten(d))
      .take(limit)
      .map((_, d, name) => FoundSymbol(d, name, containerOf(d), kindOf(d.symbol, inFile(d.path))))
      .toVector
  }

  /** Lower is better; None = no match. */
  private[indexing] def rank(name: String, query: String): Option[Int] = {
    val (n, q) = (name.toLowerCase, query.toLowerCase)
    if (name == query) Some(0)
    else if (n == q) Some(1)
    else if (n.startsWith(q)) Some(2)
    else if (n.contains(q)) Some(3)
    else {
      var matched = 0
      n.foreach(c => if (matched < q.length && c == q.charAt(matched)) matched += 1)
      Option.when(matched == q.length)(4)
    }
  }

  /** False for parameters, constructors and the wrappers of top-level definitions. */
  private def isMember(symbol: String): Boolean =
    !symbol.endsWith(")") && !symbol.endsWith("]") && !symbol.endsWith("/") &&
      !symbol.contains("`<init>`") && !symbol.endsWith("$package.")

  private def hasPosition(r: Range): Boolean =
    r.startLine != r.endLine || r.startCharacter != r.endCharacter

  /** The table has no kinds, so these are the ones a symbol's shape can tell. */
  private def kindOf(symbol: String, inFile: Set[SymbolDefinition]): DeclarationKind =
    if (symbol.endsWith("#")) DeclarationKind.Class
    else if (symbol.endsWith(").")) DeclarationKind.Method
    else if (inFile.exists(d => d.symbol != symbol && d.symbol.startsWith(symbol))) DeclarationKind.Object
    else DeclarationKind.Field

  private def containerOf(d: SymbolDefinition): String = {
    val owner = d.symbol.substring(0, d.symbol.lastIndexOf(SymbolUtils.shortNameOf(d.symbol)))
    owner.split("[/#.]").iterator
      .map(plain)
      .filterNot(s => s.isEmpty || s == "_empty_" || s.endsWith("$package"))
      .mkString(".")
  }

  private def plain(name: String): String = name.stripPrefix("`").stripSuffix("`")
}
