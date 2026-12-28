package ba.sake.basamake.index

import scala.collection.mutable
import scala.util.boundary, boundary.break

/** Scope ADT for the reference resolver's scope stack.
  * Walked top-down: local → owner → imports → Predef/global.
  * Resolution order mirrors Scala's actual shadowing (locals shadow imports).
  */
sealed trait Scope

/** Local bindings from the current block/method body.
  * `bindings` maps source-level name → resolved symbol key.
  * Uses a mutable map so that nested definitions can add bindings to the
  * enclosing block scope without the block scope having to know about them.
  */
final case class LocalScope(bindings: collection.mutable.Map[String, String]) extends Scope

/** Owner scope: probes the `SymbolTable` for members of `ownerKey`.
  * The owner key is a SemanticDB global symbol (e.g. `"pkg/Foo#"`, `"pkg/Bar."`).
  */
final case class OwnerScope(ownerKey: String) extends Scope

/** Import scope: parsed from a single `import` statement.
  * `explicit` maps the imported name (or rename target) → resolved symbol key.
  * `wildcards` holds wildcard prefix owners, inner-to-outer order.
  * `unimports` holds names excluded from wildcard resolution.
  * `methodImports` maps an imported name → its OWNER (Java static single-type
  * imports, where the member could be a method — probed via overload scan).
  * `candidates` maps an imported name → plausible FULL dep symbols (unverified
  * at parse time — the resolver's table has no dependency access). Emitted as
  * dual type+term pairs for package-prefixed importees; verified at REQUEST
  * time by `WorkspaceIndex.getSymbol` against the file's real BSP candidates.
  */
final case class ImportScopeData(
    explicit: Map[String, String],
    wildcards: List[String], // prefix owners, inner-to-outer
    unimports: Set[String],  // names excluded from wildcard resolution
    methodImports: Map[String, String] = Map.empty, // name → owner type symbol
    /** name → plausible FULL dep symbols (unverified at parse time). */
    candidates: Map[String, List[String]] = Map.empty
) extends Scope

/** Mutable scope stack wrapping `ArrayStack[Scope]` with a `lookup` method
  * that probes the `SymbolTable` for owner-scope and import-scope resolution.
  */
class ScopeStack(val symbolTable: SymbolTable, scalaRules: Boolean = false) {
  // `scalaRules`: terms prefer the companion object over the class, and a method
  // may be referenced without parentheses. Java keeps fields and methods apart.

  private val stack = mutable.ArrayStack.empty[Scope]

  def push(scope: Scope): Unit = stack.push(scope)
  def pop(): Unit = if (stack.nonEmpty) stack.pop()
  def size: Int = stack.size

  /** Empty the stack — the Java resolver never pops file-level scopes, so
    * reuse requires an explicit reset. */
  def clear(): Unit = stack.clear()

  /** Walk the stack top-down (last-pushed first). Resolution order:
    *   1. LocalScope: exact name match, with optional `isType` shape filter.
    *   2. OwnerScope: probe SymbolTable for type/term/method members.
    *   3. ImportScope: explicit imports first, then wildcards.
    *   4. (fallback handled by caller — Predef, _empty_/, etc.)
    *
    * @param name          source-level identifier name
    * @param isType        true if this reference is in type position
    * @param inCallContext true if this reference is the `fun` of a call (`foo(...)`)
    * @return Some(symbol) if resolved, None otherwise
    */
  def lookup(name: String, isType: Boolean, inCallContext: Boolean): Option[String] =
    if (!isType) walk(name, isType, inCallContext, objectsAsTypes = false)
    else {
      // types and terms are separate namespaces: an object only stands in for a
      // type (`o: Obj`) when no scope has a type of that name
      walk(name, isType, inCallContext, objectsAsTypes = false)
        .orElse(walk(name, isType, inCallContext, objectsAsTypes = true))
    }

  private def walk(name: String, isType: Boolean, inCallContext: Boolean, objectsAsTypes: Boolean): Option[String] = boundary {
    val it = stack.iterator
    while (it.hasNext) {
      it.next() match {
        case LocalScope(bindings) =>
          if (isType) bindings.get(ScopeStack.typeKey(name)).foreach(sym => break(Some(sym)))
          bindings.get(name).foreach { sym =>
            val matchesShape = if (isType) sym.endsWith("#") else !sym.endsWith("#")
            if (matchesShape) break(Some(sym))
          }

        case OwnerScope(ownerKey) =>
          if (scalaRules && !isType) {
            resolveMemberOf(ownerKey, name, inCallContext).foreach(sym => break(Some(sym)))
          }
          if (isType || name.headOption.exists(_.isUpper)) {
            val typeSym = SymbolUtils.typeSymbol(ownerKey, name)
            if (symbolTable.get(typeSym).isDefined) break(Some(typeSym))
            // For type lookups, also try term symbol (objects used as types, e.g. `o: Obj`)
            val termSym = SymbolUtils.termSymbol(ownerKey, name)
            if ((!isType || objectsAsTypes) && symbolTable.get(termSym).isDefined) break(Some(termSym))
          }
          if (!isType && !scalaRules) {
            resolveMemberOf(ownerKey, name, inCallContext).foreach(sym => break(Some(sym)))
          }
          // top-level Scala 3 defs of the package, declared in any file
          if (scalaRules && ownerKey.endsWith("/")) {
            ScopeStack.wrapperMember(ownerKey, name, isType, symbolTable).foreach(sym => break(Some(sym)))
          }

        case ImportScopeData(explicit, wildcards, unimports, methodImports, candidates) =>
          // Java static single-type import of a METHOD: the member is stored as
          // name → owner type; probe the owner's overloads first so a call binds
          // to the method symbol (the term symbol is never in the table).
          if (!isType && inCallContext) {
            methodImports.get(name).foreach { owner =>
              ScopeStack.findMethodOverload(owner, name, symbolTable).foreach(sym => break(Some(sym)))
            }
          }
          explicit.get(name).foreach { sym =>
            val matchesShape = if (isType) sym.endsWith("#") else !sym.endsWith("#")
            // table-verify: an explicit import whose symbol is absent (e.g. a
            // Java static import of an unknown member, stored as its term
            // symbol) must NOT resolve — it would emit a bogus ref.
            if (matchesShape && symbolTable.get(sym).isDefined) break(Some(sym))
          }
          // the other symbols an import brings in (companion object, overload, …)
          candidates.getOrElse(name, Nil).foreach { sym =>
            val matchesShape = if (isType) sym.endsWith("#") else !sym.endsWith("#")
            if (matchesShape && symbolTable.get(sym).isDefined) break(Some(sym))
          }
          if (!unimports.contains(name)) {
            for (prefix <- wildcards) {
              val candidate =
                if (isType) {
                  val ts = SymbolUtils.typeSymbol(prefix, name)
                  if (symbolTable.get(ts).isDefined) Some(ts)
                  else {
                    val te = SymbolUtils.termSymbol(prefix, name)
                    if (objectsAsTypes && symbolTable.get(te).isDefined) Some(te) else None
                  }
                } else Some(SymbolUtils.termSymbol(prefix, name))
              candidate.foreach(c => if (symbolTable.get(c).isDefined) break(Some(c)))

              if (!isType && (inCallContext || scalaRules)) {
                ScopeStack.findMethodOverload(prefix, name, symbolTable).foreach(sym => break(Some(sym)))
              }

              // `import foo._` also exposes the package OBJECT's members
              // (`foo/package.<name>`) — e.g. `file`/`uri`/`url` from
              // sbt's `package object sbt`. Only for package prefixes.
              if (prefix.endsWith("/")) {
                val pkgObj = prefix + "package."
                if (isType) {
                  val ts = SymbolUtils.typeSymbol(pkgObj, name)
                  if (symbolTable.get(ts).isDefined) break(Some(ts))
                  val te = SymbolUtils.termSymbol(pkgObj, name)
                  if (objectsAsTypes && symbolTable.get(te).isDefined) break(Some(te))
                } else {
                  if (inCallContext || scalaRules) {
                    ScopeStack.findMethodOverload(pkgObj, name, symbolTable).foreach(sym => break(Some(sym)))
                  }
                  val termSym = SymbolUtils.termSymbol(pkgObj, name)
                  if (symbolTable.get(termSym).isDefined) break(Some(termSym))
                }
                if (scalaRules)
                  ScopeStack.wrapperMember(prefix, name, isType, symbolTable).foreach(sym => break(Some(sym)))
              }
            }
          }
      }
    }
    None
  }

  /** Candidate symbols for `name` when `lookup` returned None: plausible dep
    * symbols the parse-time table cannot verify. Shadowing still wins: any
    * LocalScope/OwnerScope binding the name (even in the other shape) kills
    * the candidate list — a local `x: IO` must not resolve `IO` to a dep.
    * Collects from import scopes (explicit candidates + wildcard prefixes,
    * incl. package-object members for package prefixes) top-down, deduped. */
  def lookupCandidates(name: String, isType: Boolean): List[String] = {
    val out = List.newBuilder[String]
    val it = stack.iterator
    while (it.hasNext) {
      it.next() match {
        case LocalScope(bindings) =>
          if (bindings.contains(name) || bindings.contains(ScopeStack.typeKey(name))) return Nil
        case OwnerScope(ownerKey) =>
          if (symbolTable.get(SymbolUtils.typeSymbol(ownerKey, name)).isDefined ||
              symbolTable.get(SymbolUtils.termSymbol(ownerKey, name)).isDefined) return Nil
        case ImportScopeData(_, wildcards, unimports, _, candidates) =>
          if (!unimports.contains(name)) {
            candidates.get(name).foreach { syms =>
              out ++= syms.filter(s => if (isType) s.endsWith("#") else !s.endsWith("#"))
            }
            if (isType) {
              for (prefix <- wildcards) {
                out += SymbolUtils.typeSymbol(prefix, name)
                out += SymbolUtils.termSymbol(prefix, name)
                if (prefix.endsWith("/")) {
                  out += SymbolUtils.typeSymbol(prefix + "package.", name)
                  out += SymbolUtils.termSymbol(prefix + "package.", name)
                }
              }
            } else {
              for (prefix <- wildcards) {
                out += SymbolUtils.termSymbol(prefix, name)
                if (prefix.endsWith("/"))
                  out += SymbolUtils.termSymbol(prefix + "package.", name)
              }
            }
          }
      }
    }
    out.result().distinct
  }

  /** Add a binding to the topmost LocalScope on the stack.
    * Used by the resolver to add val/var bindings without pushing/popping.
    */
  def addLocalBinding(name: String, symbol: String): Unit = {
    stack.iterator.find(_.isInstanceOf[LocalScope]).foreach {
      case LocalScope(bindings) => bindings(name) = symbol
      case _ => ()
    }
  }

  /** Resolve a member name against an owner symbol: in call position the
    * overload scan runs first, then the plain term probe. */
  def resolveMemberOf(owner: String, name: String, inCallContext: Boolean): Option[String] = {
    if (inCallContext) {
      val methodSym = ScopeStack.findMethodOverload(owner, name, symbolTable)
      if (methodSym.isDefined) return methodSym
    }
    val termSym = SymbolUtils.termSymbol(owner, name)
    if (symbolTable.get(termSym).isDefined) Some(termSym)
    else if (scalaRules && !inCallContext) ScopeStack.findMethodOverload(owner, name, symbolTable)
    else None
  }

  /** True when `name` is explicitly imported from outside the workspace. Such an
    * import wins over default imports (`import scala.collection.mutable.Map`). */
  def isImportedFromDep(name: String, isType: Boolean): Boolean =
    stack.iterator.exists {
      case i: ImportScopeData =>
        i.candidates.getOrElse(name, Nil).exists(s => s.endsWith("#") == isType && symbolTable.get(s).isEmpty)
      case _ => false
    }

  /** Enclosing packages, innermost first (`a/b/`, `a/`). */
  def enclosingPackages: List[String] =
    stack.iterator.collect { case OwnerScope(o) if o.endsWith("/") && o != "_empty_/" => o }.toList.distinct

  /** Last-resort probe of the empty package (`_empty_/Name#` / `_empty_/Name.`). */
  def probeEmptyPackage(name: String, isType: Boolean): Option[String] = {
    if (isType) {
      val sym = SymbolUtils.typeSymbol("_empty_/", name)
      if (symbolTable.get(sym).isDefined) Some(sym) else None
    } else {
      val sym = SymbolUtils.termSymbol("_empty_/", name)
      if (symbolTable.get(sym).isDefined) Some(sym) else None
    }
  }
}

object ScopeStack {
  /** `LocalScope` key of a TYPE binding whose symbol does not end in `#` (type
    * params, local classes): keeps them apart from same-named terms. */
  def typeKey(name: String): String = s"#$name"

  /** Scala 3 top-level definition `name` of package `pkgOwner`, from any file:
    * `pkg/<File>$package.name` in term, method or type shape. */
  def wrapperMember(pkgOwner: String, name: String, isType: Boolean, symbolTable: SymbolTable): Option[String] = {
    val escaped = SymbolUtils.escapedName(name)
    val marker = "$package"
    symbolTable.symbolsIn(pkgOwner, escaped).toList.sorted.find { sym =>
      // `X$package.name…`; the wrapper name itself is backticked for file names
      // that are not identifiers (`my-file$package`)
      val rest = sym.stripPrefix(pkgOwner)
      val at = rest.indexOf(marker)
      at > 0 && {
        val member = rest.substring(at + marker.length).stripPrefix("`").stripPrefix(".")
        if (isType) member == s"$escaped#"
        else member == s"$escaped." || (member.startsWith(s"$escaped(") && member.endsWith(")."))
      }
    }
  }

  /** Defensive cap for overload-index scans. SemanticDB method symbols are
    * `name().`, `name(+1).`, `name(+2).`, … — overload sets are normally
    * contiguous, but best-effort/partial tables can have gaps. The cap keeps a
    * runaway scan impossible (each probe is a symbol-table lookup). */
  val MaxOverloadIndex: Int = 100
  /** Consecutive misses tolerated before giving up the scan. Large enough to
    * cross realistic gaps (e.g. a table that only holds overloads 9+) without
    * letting pathological cases scan forever. */
  val OverloadMissThreshold: Int = 10

  /** Find the first existing overload of `name` under `owner` in `symbolTable`.
    *
    * Bounded dynamic scan: probes `0..MaxOverloadIndex`, returning the first
    * hit; stops after `OverloadMissThreshold` consecutive misses. This replaces
    * the old fixed `0..8` cap, which left large/sparse overload sets (index > 8)
    * falsely unresolved. */
  def findMethodOverload(owner: String, name: String, symbolTable: SymbolTable): Option[String] = {
    var idx = 0
    var misses = 0
    while (idx <= MaxOverloadIndex && misses < OverloadMissThreshold) {
      val methodSym = SymbolUtils.methodSymbol(owner, name, idx)
      if (symbolTable.get(methodSym).isDefined) return Some(methodSym)
      misses += 1
      idx += 1
    }
    None
  }
}
