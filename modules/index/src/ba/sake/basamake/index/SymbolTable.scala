package ba.sake.basamake.index

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.meta.internal.semanticdb.Range
import com.typesafe.scalalogging.StrictLogging

// IMPORTANT: Do NOT store Scalameta Tree objects here. Only Strings and Range.
case class SymbolDefinition(
  symbol: String,
  shortName: String,
  isType: Boolean,
  range: Range,    // mandatory (use Range(0,0,0,0) as last-resort stand-in)
  path: os.Path    // mandatory — absolute path to the source file declaring this symbol
)

/** Workspace symbol table: mutable index of workspace sources (definitions,
  * path-keyed invalidation, enumeration for wrapperScan/debug dumps).
  * Dependency/JDK symbols are NOT part of this interface — they live in
  * IndexedSymbolTable, a separate read-only lookup service. */
trait SymbolTable {
  def get(symbol: String): Option[SymbolDefinition]
  def byPath(path: os.Path): Set[SymbolDefinition]
  def add(symDef: SymbolDefinition): Unit
  def removeByPath(path: os.Path): Unit
  def all: Set[SymbolDefinition]
  /** Same as `all`, without copying the table. */
  def iterator: Iterator[SymbolDefinition] = all.iterator
  /** All full symbols whose owner prefix equals `pkgOwner` (slash-terminated, e.g.
    * `"com/foo/"` or `"_empty_/"`) and whose short name is `name`. Backing for the
    * resolver's cross-file top-level (wrapper) lookup — MUST NOT materialize the
    * whole table (a full `keys` copy per lookup was a goto-def hotspot). */
  def symbolsIn(pkgOwner: String, name: String): Set[String]
  /** True when some workspace symbol lives in `pkgOwner` (`"com/foo/"`) or in one
    * of its subpackages. Backs relative package references (`import b.C` inside
    * `package a` where `a.b` exists). */
  def hasPackage(pkgOwner: String): Boolean = false
}

// global symbol → definition (workspace sources)
class InMemorySymbolTable extends SymbolTable with StrictLogging {

  // symbol → its definitions, latest first, at most one per file. The same symbol
  // can be declared by several files (cross-built `scala-2`/`scala-3` dirs, two
  // modules with a `Main`); re-indexing one file must not lose the others.
  private val definitions = new ConcurrentHashMap[String, List[SymbolDefinition]]()
  private val pathSymbols = new ConcurrentHashMap[os.Path, java.util.Set[String]]()
  // (ownerPrefix, shortName) → full symbols — O(1) candidate lookup for wrapperScan
  private val symbolsByPkgName = new ConcurrentHashMap[(String, String), java.util.Set[String]]()
  // package owner (incl. all ancestors) → number of distinct symbols inside it
  private val packageCounts = new ConcurrentHashMap[String, Integer]()

  override def add(symDef: SymbolDefinition): Unit = {
    if SymbolUtils.isLocalSymbol(symDef.symbol) then
      logger.warn(s"Attempted to add local symbol ${symDef.symbol} to global SymbolTable; skipping")
      return
    definitions.compute(symDef.symbol, (_, old) => {
      if (old == null) indexSymbol(symDef.symbol)
      symDef :: Option(old).getOrElse(Nil).filterNot(_.path == symDef.path)
    })
    pathSymbols.computeIfAbsent(symDef.path, _ => ConcurrentHashMap.newKeySet[String]()).add(symDef.symbol)
  }

  override def removeByPath(path: os.Path): Unit = {
    val symbols = pathSymbols.remove(path)
    if (symbols != null) {
      symbols.forEach { symbol =>
        definitions.computeIfPresent(symbol, (_, old) => {
          val remaining = old.filterNot(_.path == path)
          if (remaining.nonEmpty) remaining
          else {
            unindexSymbol(symbol)
            null
          }
        })
      }
    }
  }

  override def get(symbol: String): Option[SymbolDefinition] =
    Option(definitions.get(symbol)).flatMap(_.headOption)

  override def all: Set[SymbolDefinition] = definitions.values().asScala.iterator.flatten.toSet

  override def iterator: Iterator[SymbolDefinition] = definitions.values().asScala.iterator.flatten

  override def hasPackage(pkgOwner: String): Boolean = packageCounts.containsKey(pkgOwner)

  /** `a/b/` → `a/`, `a/b/`. */
  private def packageAndAncestors(owner: String): Iterator[String] =
    owner.indices.iterator.filter(i => owner.charAt(i) == '/').map(i => owner.substring(0, i + 1))

  override def symbolsIn(pkgOwner: String, name: String): Set[String] = {
    val set = symbolsByPkgName.get((pkgOwner, name))
    if (set == null) Set.empty
    else set.asScala.toSet
  }

  private def indexSymbol(symbol: String): Unit =
    SymbolUtils.ownerPrefix(symbol).foreach { owner =>
      val key = (owner, SymbolUtils.shortNameOf(symbol))
      symbolsByPkgName.compute(key, (_, old) => {
        val set = if (old == null) ConcurrentHashMap.newKeySet[String]() else old
        set.add(symbol)
        set
      })
      packageAndAncestors(owner).foreach(p => packageCounts.merge(p, 1, (a, b) => a + b))
    }

  private def unindexSymbol(symbol: String): Unit =
    SymbolUtils.ownerPrefix(symbol).foreach { owner =>
      val key = (owner, SymbolUtils.shortNameOf(symbol))
      symbolsByPkgName.computeIfPresent(key, (_, set) => {
        set.remove(symbol)
        if (set.isEmpty) null else set
      })
      packageAndAncestors(owner).foreach { p =>
        packageCounts.computeIfPresent(p, (_, n) => if (n <= 1) null else n - 1)
      }
    }

  override def byPath(path: os.Path): Set[SymbolDefinition] = {
    val symbols = pathSymbols.get(path)
    if (symbols == null) Set.empty
    else symbols.asScala.iterator
      .flatMap(sym => Option(definitions.get(sym)).flatMap(_.find(_.path == path)))
      .toSet
  }
}
