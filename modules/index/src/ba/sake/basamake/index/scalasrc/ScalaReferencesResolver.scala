package ba.sake.basamake.index.scalasrc

import java.io.InputStream
import scala.compiletime.uninitialized
import scala.meta.*
import com.typesafe.scalalogging.StrictLogging
import scala.util.control.NonFatal
import scala.collection.mutable
import ba.sake.basamake.index.{SymbolTable, SymbolDefinition, SymbolUtils, ResolvedFile, ReferenceOccurrence, ScopeStack, LocalScope, OwnerScope, ImportScopeData}

/** Second pass over a parsed Scala source AST that emits reference occurrences.
  * Operates against an already-populated `SymbolTable` of workspace globals.
  * Together with `ScalaDefinitionsExtractor`, yields a full per-file
  * `SemanticdbFileSlice`-shaped result from `.scala` text alone, no compiler needed.
  *
  * There is no type inference: a member selection resolves when the qualifier's
  * type is written down (declared type, `new X`, `X(...)`, declared result type)
  * in this file. Overloads are not picked and only parents named in this file are
  * searched for inherited members. Anonymous givens have no symbol.
  */
class ScalaReferencesResolver(symbolTable: SymbolTable) extends StrictLogging {

  /** Entry point from file-system scan: filename + InputStream (parsed as a
    * stream — no intermediate String of the file content). */
  def resolve(name: String, is: InputStream, path: os.Path): ResolvedFile =
    resolveParsed(name, path)(ScalaParseUtils.parseSourceStream(name, is))

  /** Test-friendly entry point: filename + source string. */
  def resolveFromContent(fileName: String, content: String, path: os.Path): ResolvedFile =
    resolveParsed(fileName, path)(ScalaParseUtils.parseSource(fileName, content))

  private def resolveParsed(fileName: String, path: os.Path)(parse: => Either[String, Source]): ResolvedFile =
    try {
      currentPath = path
      require(fileName.nonEmpty, "fileName must be non-empty")
      parse match {
        case Right(src) =>
          resolveInternal(fileName, src)
        case Left(err) =>
          logger.error(s"Failed to parse Scala source '${path}': ${err}")
          ResolvedFile.failed
      }
    } catch {
      case NonFatal(e) =>
        // One unhandled tree shape must never abort workspace indexing — log
        // (MatchError's message names the tree class) and degrade to empty.
        logger.warn(s"Failed to resolve references in ${path}: ${e.getClass.getSimpleName}: ${e.getMessage}")
        ResolvedFile.failed
    }

  // ── mutable state (cleared per resolve call) ──────────────────

  private val scopeStack = ScopeStack(symbolTable, scalaRules = true)
  private val occurrences = mutable.ArrayBuffer.empty[ReferenceOccurrence]
  private val locals = mutable.ArrayBuffer.empty[SymbolDefinition]
  private var localIdx: Int = 0
  private var currentFileName: String = ""
  private var currentOwner: String = "_empty_/"
  /** > 0 inside a method body, block, lambda, …: definitions there are locals. */
  private var localDepth: Int = 0
  private var currentPath: os.Path = uninitialized
  /** value/method symbol → plausible symbols of its (result) type. */
  private val typesOf = mutable.Map.empty[String, List[String]]
  /** class/object symbol → its parents, for templates of this file. */
  private val parentsOf = mutable.Map.empty[String, List[String]]
  /** Enclosing templates' owners, innermost first (`this`). */
  private var templateOwners: List[String] = Nil
  /** Locals allocated ahead of their definition (a block's names are visible in
    * the whole block), keyed by the position of the defining name. */
  private val hoisted = mutable.Map.empty[Int, String]
  /** (line, column) of a definition name in this file → its method symbols. */
  private var methodsByPosition: Map[(Int, Int), List[String]] = Map.empty

  // ── main traversal ───────────────────────────────────────────

  private def resolveInternal(fileName: String, src: Source): ResolvedFile = {
    occurrences.clear()
    locals.clear()
    localIdx = 0
    localDepth = 0
    typesOf.clear()
    parentsOf.clear()
    templateOwners = Nil
    hoisted.clear()
    scopeStack.clear()
    currentFileName = fileName
    currentOwner = ScalaParseUtils.rootOwner(fileName, symbolTable.byPath(currentPath).map(_.symbol))
    methodsByPosition = symbolTable.byPath(currentPath).toList
      .filter(_.symbol.endsWith(")."))
      .groupMap(d => (d.range.startLine, d.range.startCharacter))(_.symbol)

    // sbt's implicit imports (`import sbt._` + `import Keys._`, Keys shadowing
    // sbt) — only for `.sbt` files. Pushed FIRST so the file's own definitions
    // and explicit imports shadow them.
    if (ScalaFileStyle.fromFileName(fileName) == ScalaFileStyle.Sbt)
      scopeStack.push(ImportScopeData(explicit = Map.empty, wildcards = List("sbt/Keys.", "sbt/"), unimports = Set.empty))
    scopeStack.push(OwnerScope(topLevelOwner))
    scopeStack.push(newLocalScope())
    recordMemberTypes(src.stats)
    src.stats.foreach(resolveTree)

    ResolvedFile(occurrences.toVector, locals.toVector)
  }

  /** Dispatch any tree. Shapes without own scoping rules just recurse, so refs
    * inside `if`, `match`, `for`, interpolators, … are never lost. */
  private def resolveTree(tree: Tree): Unit = tree match {
    case t: Term               => resolveTerm(t, inCallContext = false)
    case t: Type               => resolveType(t)
    case i: Init               => resolveInit(i)
    case c: Case               => resolveCase(c)
    case p: Pat                => resolvePat(p)
    case g: Enumerator.Generator     => resolveTree(g.rhs); resolvePat(g.pat)
    case g: Enumerator.CaseGenerator => resolveTree(g.rhs); resolvePat(g.pat)
    case v: Enumerator.Val           => resolveTree(v.rhs); resolvePat(v.pat)
    case p: Pkg                => resolvePkg(p)
    case po: Pkg.Object        => resolvePkgObject(po)
    case c: Defn.Class         => resolveClass(c)
    case t: Defn.Trait         => resolveTrait(t)
    case o: Defn.Object        => resolveObject(o)
    case e: Defn.Enum          => resolveEnum(e)
    case ec: Defn.EnumCase     => resolveEnumCase(ec)
    case d: Defn.Def =>
      resolveMethod(d.name, d.mods, d.tparams, d.paramss, d.decltpe, Some(d.body))
    case d: Decl.Def =>
      resolveMethod(d.name, d.mods, d.tparams, d.paramss, Some(d.decltpe), None)
    case v: Defn.Val  => resolveValue(v.mods, v.pats, v.decltpe, Some(v.rhs))
    case v: Defn.Var  => resolveValue(v.mods, v.pats, v.decltpe, Some(v.body), isVar = true)
    case v: Decl.Val  => resolveValue(v.mods, v.pats, Some(v.decltpe), None)
    case v: Decl.Var  => resolveValue(v.mods, v.pats, Some(v.decltpe), None, isVar = true)
    case t: Defn.Type =>
      resolveMods(t.mods)
      withTparams(t.tparams) { resolveTree(t.body); resolveTree(t.bounds) }
    case t: Decl.Type =>
      resolveMods(t.mods)
      withTparams(t.tparams) { resolveTree(t.bounds) }
    case g: Defn.Given         => resolveGiven(g)
    case g: Defn.GivenAlias    => resolveGivenAlias(g)
    case eg: Defn.ExtensionGroup => resolveExtensionGroup(eg)
    case c: Ctor.Secondary     => resolveSecondaryCtor(c)
    case imp: Import =>
      // stays in scope for the rest of the enclosing block/template
      ImportScope.parse(imp, scopeStack, emitImportRef).foreach(scopeStack.push)
    case exp: Export =>
      exp.importers.foreach(ImportScope.parseImporter(_, scopeStack, emitImportRef))
    case other => other.children.foreach(resolveTree)
  }

  // ── emit helpers ─────────────────────────────────────────────
  // Definition occurrences are NOT emitted here. Global defs live in SymbolTable
  // (populated by ScalaDefinitionsExtractor); local defs are recorded via
  // `bindLocal` into the `locals` Vector.

  private def emitRef(pos: Position, symbol: String): Unit =
    occurrences += ReferenceOccurrence(symbol, PositionUtils.toRange(pos))

  private def emitRefUnresolved(pos: Position): Unit = emitRef(pos, "")

  /** Emit candidates for an unresolved name; empty-symbol ref when none. */
  private def emitCandidatesOrUnresolved(pos: Position, name: String, isType: Boolean): Unit = {
    val cands = unverified(name, isType)
    if (cands.nonEmpty) cands.foreach(sym => emitRef(pos, sym))
    else emitRefUnresolved(pos)
  }

  /** Plausible dep symbols of an unresolved name: imports, then members inherited
    * from dep parents of the enclosing templates (`test(...)` in a FunSuite). */
  private def unverified(name: String, isType: Boolean): List[String] = {
    val imported = scopeStack.lookupCandidates(name, isType)
    if (imported.nonEmpty || isType) imported
    else
      templateOwners.flatMap(allParents).filter(isDepType).flatMap { parent =>
        List(SymbolUtils.methodSymbol(parent, name, 0), SymbolUtils.termSymbol(parent, name))
      }.distinct
  }

  private def emitImportRef(tree: Tree, sym: String): Unit = {
    val resolved =
      if (sym.nonEmpty) sym
      else tree match {
        case t: Term.Name => lookup(t.value, isType = false, inCallContext = false).getOrElse("")
        case _            => ""
      }
    emitRef(tree.pos, resolved)
  }

  // ── scopes and locals ────────────────────────────────────────

  private def newLocalScope(): LocalScope = LocalScope(mutable.Map.empty[String, String])

  /** Run `body` and drop every scope it pushed (incl. its imports). */
  private def scoped[T](body: => T): T = {
    val before = scopeStack.size
    try body
    finally while (scopeStack.size > before) scopeStack.pop()
  }

  private def inLocalContext[T](body: => T): T = {
    localDepth += 1
    try scoped { scopeStack.push(newLocalScope()); body }
    finally localDepth -= 1
  }

  private def isLocalContext: Boolean = localDepth > 0

  /** Allocate `local<N>` for the name at `pos` and bind it in the current scope.
    * A name already hoisted by its block keeps its symbol. */
  private def bindLocal(name: String, pos: Position, isType: Boolean = false, isTypeBinding: Boolean = false): String = {
    val sym = hoisted.remove(pos.start).getOrElse {
      val fresh = SymbolUtils.localSymbol(localIdx)
      localIdx += 1
      locals += SymbolDefinition(fresh, name, isType, PositionUtils.toRange(pos), currentPath)
      fresh
    }
    scopeStack.addLocalBinding(if (isType || isTypeBinding) ScopeStack.typeKey(name) else name, sym)
    sym
  }

  /** Bind the names a local stat list defines before resolving any of it. */
  private def hoist(stats: List[Stat]): Unit = {
    def add(name: Name, isType: Boolean = false): Unit =
      if (name.value.nonEmpty) hoisted(name.pos.start) = bindLocal(name.value, name.pos, isType)
    stats.foreach {
      case d: Defn.Def    => add(d.name)
      case v: Defn.Val    => patVars(v.pats).foreach(p => add(p.name))
      case v: Defn.Var    => patVars(v.pats).foreach(p => add(p.name))
      case g: Defn.GivenAlias => add(g.name)
      case g: Defn.Given  => add(g.name)
      case o: Defn.Object => add(o.name)
      case t: Defn.Type   => add(t.name, isType = true)
      case t: Defn.Trait  => add(t.name, isType = true)
      case e: Defn.Enum   => add(e.name, isType = true)
      case c: Defn.Class  =>
        add(c.name, isType = true)
        // `Foo(1)` on a local case class
        if (c.mods.exists(_.is[Mod.Case])) hoistedSymbol(c.name).foreach(scopeStack.addLocalBinding(c.name.value, _))
      case _ => ()
    }
  }

  private def hoistedSymbol(name: Name): Option[String] = hoisted.get(name.pos.start)

  private def patVars(pats: List[Pat]): List[Pat.Var] =
    pats.flatMap(_.collect { case pv: Pat.Var => pv })

  /** Bind type params as locals for the duration of `body`. */
  private def withTparams(tparams: List[Type.Param])(body: => Unit): Unit = scoped {
    if (tparams.nonEmpty) scopeStack.push(newLocalScope())
    val syms = tparams.map { tp =>
      Option.when(tp.name.value.nonEmpty)(bindLocal(tp.name.value, tp.name.pos, isTypeBinding = true))
    }
    tparams.zip(syms).foreach { (tp, sym) =>
      // context/view bounds, `<: Upper`, `>: Lower`
      tp.children.filterNot(_ eq tp.name).foreach(resolveTree)
      // members of the bounds are reachable on `fa: F[Int]` (`fa.map` → cats/Monad#map)
      val bounds = tp.cbounds ++ tp.tbounds.hi
      sym.foreach(s => typesOf(s) = bounds.flatMap(typeSymbols).distinct)
    }
    body
  }

  // ── lookup convenience ───────────────────────────────────────

  private def lookup(name: String, isType: Boolean, inCallContext: Boolean): Option[String] =
    scopeStack.lookup(name, isType, inCallContext)
      .orElse(if (scopeStack.isImportedFromDep(name, isType)) None else PredefSymbols.lookup(name, isType))
      .orElse(scopeStack.probeEmptyPackage(name, isType))
      .orElse(ScopeStack.wrapperMember("_empty_/", name, isType, symbolTable))

  /** Owner for definitions at the current position, wrapper-aware. */
  private def topLevelOwner: String = ExtractorShared.topLevelOwner(currentOwner, currentFileName)

  /** Symbol of the method whose name is at `pos` — as indexed, so the overload
    * index is right; index 0 when the file is not in the table. */
  private def methodSymbolAt(name: Name): String =
    methodsByPosition.getOrElse((name.pos.startLine, name.pos.startColumn), Nil)
      .find(s => SymbolUtils.shortNameOf(s) == SymbolUtils.escapedName(name.value))
      .getOrElse(SymbolUtils.methodSymbol(topLevelOwner, name.value, 0))

  // ── package ──────────────────────────────────────────────────

  private def resolvePkg(p: Pkg): Unit = {
    val oldOwner = currentOwner
    // accumulate onto the enclosing package owner — nested package statements
    // (`package scala` + `package collection`) must NOT drop the outer segments
    currentOwner = ExtractorShared.mkPackageOwner(currentOwner, p.ref.toString.split('.').toList)
    scoped {
      scopeStack.push(OwnerScope(currentOwner))
      scopeStack.push(OwnerScope(topLevelOwner))
      recordMemberTypes(p.stats)
      p.stats.foreach(resolveTree)
    }
    currentOwner = oldOwner
  }

  private def resolvePkgObject(po: Pkg.Object): Unit = {
    val pkgOwner = ExtractorShared.mkPackageOwnerForPkgObj(currentOwner, po.name.value)
    resolveMods(po.mods)
    scoped {
      // the package's own members are visible inside its package object
      scopeStack.push(OwnerScope(pkgOwner))
      resolveTemplate(SymbolUtils.termSymbol(pkgOwner, "package"), po.templ)
    }
  }

  // ── classes, traits, objects, enums ──────────────────────────

  /** Resolve parents, derives clause and members of `owner`'s template. */
  private def resolveTemplate(owner: String, templ: Template, ctorParams: List[List[Term.Param]] = Nil, extraOwners: List[String] = Nil): Unit = {
    val oldOwner = currentOwner
    val oldTemplates = templateOwners
    scoped {
      // ctor args of parents see the ctor params but not the members
      val inits = templ.inits
      parentsOf(owner) = inits.flatMap(i => typeSymbols(i.tpe)).distinct
      scopeStack.push(newLocalScope())
      if (isLocalContext) resolveParams(ctorParams, None)
      else ctorParams.flatten.foreach { p =>
        val field = ExtractorShared.fieldSymbol(owner, p.name.value, ExtractorShared.isVarParam(p))
        scopeStack.addLocalBinding(p.name.value, field)
        typesOf(field) = paramTypes(p)
        resolveParamRefs(p)
      }
      inits.foreach { init =>
        resolveType(init.tpe)
        init.argClauses.foreach(_.values.foreach(resolveTree))
      }
      templ.derives.foreach(resolveType)

      val self = templ.body.selfOpt
      self.flatMap(_.decltpe).foreach { t =>
        resolveType(t)
        parentsOf(owner) = (parentsOf(owner) ++ typeSymbols(t)).distinct
      }

      currentOwner = owner
      templateOwners = owner :: oldTemplates
      allParents(owner).reverse.foreach(p => scopeStack.push(OwnerScope(p)))
      extraOwners.foreach(o => scopeStack.push(OwnerScope(o)))
      scopeStack.push(OwnerScope(owner))
      scopeStack.push(newLocalScope())
      self.filter(_.name.value.nonEmpty).foreach { s =>
        typesOf(bindLocal(s.name.value, s.name.pos)) = List(owner)
      }
      if (isLocalContext) hoist(templ.body.stats)
      else recordMemberTypes(templ.body.stats)
      templ.body.stats.foreach(resolveTree)
    }
    templateOwners = oldTemplates
    currentOwner = oldOwner
  }

  /** Transitive parents of `owner` as far as this file names them. */
  private def allParents(owner: String): List[String] = {
    val seen = mutable.LinkedHashSet.empty[String]
    def visit(sym: String): Unit =
      parentsOf.getOrElse(sym, Nil).foreach(p => if (p != owner && seen.add(p)) visit(p))
    visit(owner)
    seen.toList
  }

  /** Owner key of a class-like definition; locals get `local<N>` as well. */
  private def ownerOf(name: Name, isType: Boolean): String = {
    if (isLocalContext) bindLocal(name.value, name.pos, isType)
    if (isType) SymbolUtils.typeSymbol(currentOwner, name.value)
    else SymbolUtils.termSymbol(currentOwner, name.value)
  }

  private def resolveClass(c: Defn.Class): Unit = {
    val sym = ownerOf(c.name, isType = true)
    resolveMods(c.mods)
    withTparams(c.tparams) { resolveTemplate(sym, c.templ, c.ctor.paramss) }
  }

  private def resolveTrait(t: Defn.Trait): Unit = {
    val sym = ownerOf(t.name, isType = true)
    resolveMods(t.mods)
    withTparams(t.tparams) { resolveTemplate(sym, t.templ, t.ctor.paramss) }
  }

  private def resolveObject(o: Defn.Object): Unit = {
    val sym = ownerOf(o.name, isType = false)
    resolveMods(o.mods)
    resolveTemplate(sym, o.templ)
  }

  private def resolveEnum(e: Defn.Enum): Unit = {
    val sym = ownerOf(e.name, isType = true)
    resolveMods(e.mods)
    // cases live in the companion and are visible unqualified in the body
    val companion = SymbolUtils.termSymbol(currentOwner, e.name.value)
    withTparams(e.tparams) { resolveTemplate(sym, e.templ, e.ctor.paramss, extraOwners = List(companion)) }
  }

  private def resolveEnumCase(ec: Defn.EnumCase): Unit = {
    resolveMods(ec.mods)
    withTparams(ec.tparams) {
      ec.ctor.paramss.flatten.foreach(resolveParamRefs)
      ec.inits.foreach { init =>
        resolveType(init.tpe)
        init.argClauses.foreach(_.values.foreach(resolveTree))
      }
    }
  }

  // ── methods ──────────────────────────────────────────────────

  /** `outer`: params of an enclosing extension clause, indexed under the method. */
  private def resolveMethod(
      name: Name, mods: List[Mod], tparams: List[Type.Param], paramss: List[List[Term.Param]],
      decltpe: Option[Type], body: Option[Term], outer: List[Term.Param] = Nil
  ): Unit = {
    val methodSym =
      if (isLocalContext) bindLocal(name.value, name.pos) else methodSymbolAt(name)
    val paramOwner = Option.when(!isLocalContext)(methodSym)
    resolveMods(mods)
    withTparams(tparams) {
      scopeStack.push(newLocalScope())
      bindParams(outer, paramOwner)
      resolveParams(paramss, paramOwner)
      decltpe.foreach(resolveType)
      typesOf(methodSym) = decltpe.toList.flatMap(typeSymbols)
      body.foreach(b => inLocalContext(resolveTerm(b, inCallContext = false)))
    }
  }

  /** Resolve types/defaults of params and bind their names: as `<method>(p)` for
    * global methods, as locals otherwise. */
  private def resolveParams(paramss: List[List[Term.Param]], methodSym: Option[String]): Unit =
    paramss.foreach { clause =>
      bindParams(clause, methodSym)
      clause.foreach(resolveParamRefs)
    }

  private def bindParams(params: List[Term.Param], methodSym: Option[String]): Unit =
    params.filter(_.name.value.nonEmpty).foreach { p =>
      val sym = methodSym match {
        case Some(m) =>
          val s = SymbolUtils.parameterSymbol(m, p.name.value)
          scopeStack.addLocalBinding(p.name.value, s)
          s
        case None => bindLocal(p.name.value, p.name.pos)
      }
      typesOf(sym) = paramTypes(p)
    }

  private def resolveParamRefs(p: Term.Param): Unit = {
    resolveMods(p.mods)
    p.decltpe.foreach(resolveType)
    p.default.foreach(d => inLocalContext(resolveTerm(d, inCallContext = false)))
  }

  private def paramTypes(p: Term.Param): List[String] = p.decltpe.toList.flatMap(typeSymbols)

  private def resolveSecondaryCtor(c: Ctor.Secondary): Unit = {
    resolveMods(c.mods)
    val at = (c.name.pos.startLine, c.name.pos.startColumn)
    val ctorSym = methodsByPosition.getOrElse(at, Nil).headOption
      .getOrElse(SymbolUtils.constructorSymbol(currentOwner, 1))
    scoped {
      scopeStack.push(newLocalScope())
      resolveParams(c.paramss, Some(ctorSym))
      inLocalContext(c.body.children.foreach(resolveTree))
    }
  }

  /** Annotations (`@tailrec`, `@JsonKey("x")`). */
  private def resolveMods(mods: List[Mod]): Unit =
    mods.foreach {
      case Mod.Annot(init) => resolveInit(init)
      case _               => ()
    }

  // ── vals and vars ────────────────────────────────────────────

  private def resolveValue(mods: List[Mod], pats: List[Pat], decltpe: Option[Type], rhs: Option[Term], isVar: Boolean = false): Unit = {
    resolveMods(mods)
    decltpe.foreach(resolveType)
    pats match {
      case List(pv: Pat.Var) =>
        val sym =
          if (isLocalContext) bindLocal(pv.name.value, pv.name.pos)
          else ExtractorShared.fieldSymbol(topLevelOwner, pv.name.value, isVar)
        typesOf(sym) = valueTypes(decltpe, rhs)
      case _ =>
        // global pattern vars are in the table already; only refs matter there
        pats.foreach(p => if (isLocalContext) resolvePat(p) else scoped { resolvePatRefs(p) })
    }
    rhs.foreach(r => inLocalContext(resolveTerm(r, inCallContext = false)))
  }

  private def valueTypes(decltpe: Option[Type], rhs: Option[Term]): List[String] =
    decltpe match {
      case Some(t) => typeSymbols(t)
      case None    => rhs.toList.flatMap(ownersOf).filterNot(_.endsWith("/"))
    }

  /** Record member types before resolving bodies: members may be used above
    * their definition. */
  private def recordMemberTypes(stats: List[Stat]): Unit =
    stats.foreach {
      case d: Defn.Def => d.decltpe.foreach(t => typesOf(methodSymbolAt(d.name)) = typeSymbols(t))
      case d: Decl.Def => typesOf(methodSymbolAt(d.name)) = typeSymbols(d.decltpe)
      case v: Defn.Val => recordValueType(v.pats, v.decltpe, Some(v.rhs))
      case v: Defn.Var => recordValueType(v.pats, v.decltpe, Some(v.body), isVar = true)
      case v: Decl.Val => recordValueType(v.pats, Some(v.decltpe), None)
      case v: Decl.Var => recordValueType(v.pats, Some(v.decltpe), None, isVar = true)
      case _           => ()
    }

  private def recordValueType(pats: List[Pat], decltpe: Option[Type], rhs: Option[Term], isVar: Boolean = false): Unit = pats match {
    case List(pv: Pat.Var) =>
      typesOf(ExtractorShared.fieldSymbol(topLevelOwner, pv.name.value, isVar)) = valueTypes(decltpe, rhs)
    case _ => ()
  }

  // ── givens and extensions ────────────────────────────────────

  private def resolveGiven(g: Defn.Given): Unit = {
    resolveMods(g.mods)
    def body(owner: String): Unit = withTparams(g.paramClauseGroups.flatMap(_.tparamClause.values)) {
      scopeStack.push(newLocalScope())
      resolveParams(g.paramClauseGroups.flatMap(_.paramClauses.map(_.values)), None)
      resolveTemplate(owner, g.templ)
    }
    if (g.name.value.nonEmpty) {
      val sym = SymbolUtils.termSymbol(topLevelOwner, g.name.value)
      if (isLocalContext) bindLocal(g.name.value, g.name.pos)
      body(sym)
    } else inLocalContext(body(SymbolUtils.termSymbol(currentOwner, "given"))) // no symbol: members are not indexed
  }

  private def resolveGivenAlias(g: Defn.GivenAlias): Unit = {
    resolveMods(g.mods)
    val sym =
      if (g.name.value.isEmpty) None
      else if (isLocalContext) Some(bindLocal(g.name.value, g.name.pos))
      else Some(SymbolUtils.termSymbol(topLevelOwner, g.name.value))
    sym.foreach(s => typesOf(s) = typeSymbols(g.decltpe))
    withTparams(g.paramClauseGroups.flatMap(_.tparamClause.values)) {
      scopeStack.push(newLocalScope())
      resolveParams(g.paramClauseGroups.flatMap(_.paramClauses.map(_.values)), None)
      resolveType(g.decltpe)
      inLocalContext(resolveTerm(g.body, inCallContext = false))
    }
  }

  private def resolveExtensionGroup(eg: Defn.ExtensionGroup): Unit =
    withTparams(eg.tparams) {
      val params = eg.paramss.flatten
      params.foreach(resolveParamRefs)
      val stats = eg.body match {
        case b: Term.Block => b.stats
        case s             => List(s)
      }
      stats.foreach {
        case d: Defn.Def =>
          resolveMethod(d.name, d.mods, d.tparams, d.paramss, d.decltpe, Some(d.body), outer = params)
        case s => resolveTree(s)
      }
    }

  // ── patterns ─────────────────────────────────────────────────

  private def resolvePat(pat: Tree): Unit = pat match {
    case pv: Pat.Var => bindLocal(pv.name.value, pv.name.pos)
    case Pat.Typed(lhs, tpe) =>
      resolveType(tpe)
      lhs match {
        case pv: Pat.Var => typesOf(bindLocal(pv.name.value, pv.name.pos)) = typeSymbols(tpe)
        case other       => resolvePat(other)
      }
    case p: Pat.Extract =>
      resolveTerm(p.fun, inCallContext = false)
      p.argClause.values.foreach(resolvePat)
    case p: Pat.ExtractInfix =>
      resolvePat(p.lhs)
      lookup(p.op.value, isType = false, inCallContext = false).foreach(emitRef(p.op.pos, _))
      p.argClause.values.foreach(resolvePat)
    case p: Pat.Interpolate => p.args.foreach(resolvePat)
    case t: Term            => resolveTerm(t, inCallContext = false)
    case t: Type            => resolveType(t)
    case other              => other.children.foreach(resolvePat)
  }

  /** Refs of a pattern whose variables are global members. */
  private def resolvePatRefs(pat: Tree): Unit = pat match {
    case _: Pat.Var     => ()
    case t: Term        => resolveTerm(t, inCallContext = false)
    case t: Type        => resolveType(t)
    case other          => other.children.foreach(resolvePatRefs)
  }

  private def resolveCase(c: Case): Unit = inLocalContext {
    resolvePat(c.pat)
    c.cond.foreach(resolveTree)
    resolveTree(c.body)
  }

  // ── term resolution ──────────────────────────────────────────

  private def resolveTerm(tree: Term, inCallContext: Boolean): Unit = tree match {
    case t: Term.Name =>
      lookup(t.value, isType = false, inCallContext).orElse(constructedClass(t.value, inCallContext)) match {
        case Some(sym) => emitRef(t.pos, sym)
        case None      => emitCandidatesOrUnresolved(t.pos, t.value, isType = false)
      }

    case Term.Select(qual, name) =>
      resolveTerm(qual, inCallContext = false)
      emitMember(name, ownersOf(qual), inCallContext)

    case a: Term.Apply => resolveApply(a.fun, a.argClause.values)

    case a: Term.ApplyType =>
      resolveTerm(a.fun, inCallContext = true)
      a.targClause.values.foreach(resolveType)

    case a: Term.ApplyInfix =>
      resolveTerm(a.lhs, inCallContext = false)
      // only when known: most operators need the operand's inferred type
      memberOf(ownersOf(a.lhs), a.op.value, inCallContext = true).foreach(emitRef(a.op.pos, _))
      a.targClause.values.foreach(resolveType)
      a.argClause.values.foreach(resolveTree)

    case Term.New(init) => resolveInit(init)

    case Term.NewAnonymous(templ) =>
      inLocalContext(resolveTemplate(SymbolUtils.typeSymbol(currentOwner, "$anon"), templ))

    case b: Term.Block => inLocalContext {
      hoist(b.stats)
      b.stats.foreach(resolveTree)
    }

    case f: Term.FunctionTerm => inLocalContext {
      resolveParams(List(f.paramClause.values), None)
      resolveTerm(f.body, inCallContext = false)
    }

    // enumerators bind names for everything after them
    case _: Term.For | _: Term.ForYield => inLocalContext(tree.children.foreach(resolveTree))

    case i: Term.Interpolate =>
      lookup(i.prefix.value, isType = false, inCallContext = true).foreach(emitRef(i.prefix.pos, _))
      i.args.foreach(resolveTree)

    case _: Term.This | _: Term.Super | _: Lit => ()

    case other => other.children.foreach(resolveTree)
  }

  /** `Foo(1)` on a class without a companion constructs it (Scala 3). */
  private def constructedClass(name: String, inCallContext: Boolean): Option[String] =
    if (inCallContext) scopeStack.lookup(name, isType = true, inCallContext = false).filter(_.endsWith("#")) else None

  /** Emit the member `name` of the first owner that has it. Owners outside the
    * workspace can't be checked here: emit plausible members instead, verified at
    * request time against the file's real classpath. */
  private def emitMember(name: Name, owners: List[String], inCallContext: Boolean): Unit = {
    val n = name.value
    memberOf(owners, n, inCallContext) match {
      case Some(sym) => emitRef(name.pos, sym)
      case None =>
        val cands = owners.flatMap(o => o :: allParents(o)).filter(isUnknownOwner).flatMap { owner =>
          val term = SymbolUtils.termSymbol(owner, n)
          if (owner.endsWith("/")) List(term, SymbolUtils.typeSymbol(owner, n))
          else {
            val method = SymbolUtils.methodSymbol(owner, n, 0)
            if (inCallContext) List(method, term) else List(term, method)
          }
        }.distinct
        if (cands.nonEmpty) cands.foreach(sym => emitRef(name.pos, sym))
        else emitRefUnresolved(name.pos)
    }
  }

  private def isUnknownOwner(owner: String): Boolean =
    if (owner.endsWith("/")) !symbolTable.hasPackage(owner) else isDepType(owner)

  /** A class/object the workspace does not define. */
  private def isDepType(sym: String): Boolean =
    (sym.endsWith("#") || (sym.endsWith(".") && !sym.endsWith(")."))) && symbolTable.get(sym).isEmpty

  /** Member `name` of the first owner (or its known parents) that has it. */
  private def memberOf(owners: List[String], name: String, inCallContext: Boolean): Option[String] =
    owners.iterator.flatMap(o => o :: allParents(o)).flatMap { owner =>
      if (owner.endsWith("/"))
        scopeStack.resolveMemberOf(owner, name, inCallContext)
          .orElse(ScopeStack.wrapperMember(owner, name, isType = false, symbolTable))
          .orElse(scopeStack.resolveMemberOf(owner + "package.", name, inCallContext))
          .orElse(definedType(owner, name))
      else scopeStack.resolveMemberOf(owner, name, inCallContext).orElse(definedType(owner, name))
    }.nextOption()

  /** A Java class used as a term (`Outer.Inner.CONST`). */
  private def definedType(owner: String, name: String): Option[String] =
    Option(SymbolUtils.typeSymbol(owner, name)).filter(symbolTable.get(_).isDefined)

  // ── application ──────────────────────────────────────────────

  private def resolveApply(fun: Term, args: List[Tree]): Unit = {
    resolveTerm(fun, inCallContext = true)
    val callee = calleeSymbol(fun)

    // `Foo(x)` on an object also refers to `Foo.apply`
    val applySym = callee.filter(isObjectSymbol).flatMap(ScopeStack.findMethodOverload(_, "apply", symbolTable))
    applySym.foreach { sym =>
      val at = fun match {
        case Term.Select(_, name) => name
        case other                => other
      }
      emitRef(at.pos, sym)
    }

    // named args (`a = expr`) refer to the called method's params
    args.foreach {
      case Term.Assign(name: Term.Name, value) =>
        applySym.orElse(callee).foreach { ms =>
          val paramSym = SymbolUtils.parameterSymbol(ms, name.value)
          if (symbolTable.get(paramSym).isDefined) emitRef(name.pos, paramSym)
        }
        resolveTree(value)
      case other => resolveTree(other)
    }
  }

  /** Workspace symbol of what an application calls: a method or an object. */
  private def calleeSymbol(fun: Term): Option[String] = fun match {
    case Term.Name(n)            => lookup(n, isType = false, inCallContext = true).orElse(constructedClass(n, inCallContext = true))
    case Term.Select(qual, name) => memberOf(ownersOf(qual), name.value, inCallContext = true)
    case a: Term.ApplyType       => calleeSymbol(a.fun)
    case a: Term.Apply           => calleeSymbol(a.fun) // curried
    case _                       => None
  }

  private def isObjectSymbol(sym: String): Boolean =
    sym.endsWith(".") && !sym.endsWith(").")

  // ── owners: where the members of a term live ─────────────────

  /** Plausible owner symbols for members of `term`, best first. */
  private def ownersOf(term: Term): List[String] = term match {
    case Term.Name(n) =>
      scopeStack.lookup(n, isType = false, inCallContext = false)
        .orElse(if (scopeStack.isImportedFromDep(n, isType = false)) None else PredefSymbols.rawLookup(n))
        .orElse(scopeStack.probeEmptyPackage(n, isType = false)) match {
        case Some(sym) => valueOwners(sym)
        case None =>
          val cands = scopeStack.lookupCandidates(n, isType = false) ++
            scopeStack.lookupCandidates(n, isType = true).filter(_.endsWith("#"))
          // a real package beats what a wildcard import might bring in
          workspacePackage(n).map(List(_)).getOrElse {
            if (cands.nonEmpty) cands.distinct else packageNamed(n).toList
          }
      }

    case Term.Select(qual, name) =>
      val owners = ownersOf(qual)
      val n = name.value
      memberOf(owners, n, inCallContext = false) match {
        case Some(sym) => valueOwners(sym)
        case None =>
          owners.filter(isPackageOrObject).flatMap { owner =>
            if (owner.endsWith("/")) List(s"$owner${SymbolUtils.escapedName(n)}/", SymbolUtils.termSymbol(owner, n), SymbolUtils.typeSymbol(owner, n))
            else List(SymbolUtils.termSymbol(owner, n))
          }.distinct
      }

    case a: Term.Apply     => resultOwners(a.fun)
    case a: Term.ApplyType => resultOwners(a.fun)
    case Term.New(init)    => typeSymbols(init.tpe)
    case Term.Ascribe(_, tpe) => typeSymbols(tpe)
    case _: Lit.String | _: Term.Interpolate => List("java/lang/String#")
    case t: Term.This =>
      templateOwners.find(o => t.qual.value.isEmpty || SymbolUtils.shortNameOf(o) == t.qual.value).toList
    case _: Term.Super => templateOwners.headOption.toList.flatMap(allParents)
    case _ => Nil
  }

  private def isPackageOrObject(owner: String): Boolean =
    owner.endsWith("/") || isObjectSymbol(owner)

  /** A lower-case unknown qualifier may start a fully qualified name
    * (`cats.effect.IO`), relative to an enclosing package if one matches. */
  private def packageNamed(name: String): Option[String] =
    workspacePackage(name).orElse {
      Option.when(name.headOption.exists(_.isLower))(SymbolUtils.packageOwner(List(name)))
    }

  private def workspacePackage(name: String): Option[String] = {
    val pkg = SymbolUtils.packageOwner(List(name))
    (scopeStack.enclosingPackages.map(_ + pkg) :+ pkg).find(symbolTable.hasPackage)
  }

  /** The type of a val/param/method when written down, else the symbol itself
    * (objects). A value of unknown type has no usable owner. */
  private def valueOwners(sym: String): List[String] =
    typesOf.get(sym) match {
      case Some(types) if types.nonEmpty => types
      case _ => List(sym)
    }

  /** Owners for the result of calling `fun`. */
  private def resultOwners(fun: Term): List[String] = calleeSymbol(fun) match {
    case Some(sym) if isObjectSymbol(sym) =>
      // `Foo(x)` on a companion: assume it builds a Foo
      val tpe = sym.stripSuffix(".") + "#"
      typesOf.get(sym).filter(_.nonEmpty).getOrElse(List(tpe).filter(symbolTable.get(_).isDefined))
    case Some(sym) if sym.endsWith("#") => List(sym)
    case Some(sym) => typesOf.getOrElse(sym, Nil)
    case None =>
      val name = fun match {
        case Term.Name(n)         => n
        case Term.Select(_, name) => name.value
        case _                    => ""
      }
      if (name.headOption.exists(_.isUpper)) ownersOf(fun).filter(isObjectSymbol).map(_.stripSuffix(".") + "#").distinct
      else Nil
  }

  // ── type resolution ──────────────────────────────────────────

  private def resolveType(tpe: Type): Unit = tpe match {
    case t: Type.Name =>
      lookup(t.value, isType = true, inCallContext = false) match {
        case Some(sym) => emitRef(t.pos, sym)
        case None      => emitCandidatesOrUnresolved(t.pos, t.value, isType = true)
      }

    case Type.Select(qual, name) =>
      resolveTerm(qual, inCallContext = false)
      emitTypeMember(name, ownersOf(qual))

    case Type.Project(qual, name) =>
      resolveType(qual)
      emitTypeMember(name, typeSymbols(qual))

    case Type.Singleton(ref) => resolveTerm(ref, inCallContext = false)

    // scoped type params
    case t: Type.Lambda       => withTparams(t.tparamClause.values)(resolveType(t.tpe))
    case t: Type.PolyFunction => withTparams(t.tparamClause.values)(resolveType(t.tpe))

    case t: Type.TypedParam => resolveType(t.typ)
    case _: Type.Var        => ()

    case other => other.children.foreach(resolveTree)
  }

  private def emitTypeMember(name: Type.Name, owners: List[String]): Unit = {
    val syms = typeMembers(owners, name.value)
    if (syms.nonEmpty) syms.foreach(emitRef(name.pos, _))
    else emitRefUnresolved(name.pos)
  }

  /** The type `name` of the first owner that has it, else plausible dep symbols. */
  private def typeMembers(owners: List[String], name: String): List[String] = {
    val all = owners.flatMap(o => o :: allParents(o))
    val known = all.iterator.flatMap { owner =>
      definedType(owner, name)
        .orElse(if (owner.endsWith("/")) ScopeStack.wrapperMember(owner, name, isType = true, symbolTable) else None)
        .orElse(if (owner.endsWith("/")) definedType(owner + "package.", name) else None)
    }.nextOption()
    known match {
      case Some(sym) => List(sym)
      case None =>
        all.filter(isUnknownOwner).flatMap { owner =>
          List(SymbolUtils.typeSymbol(owner, name), SymbolUtils.termSymbol(owner, name))
        }.distinct
    }
  }

  /** Plausible symbols of a written type — owners of its members. */
  private def typeSymbols(tpe: Type): List[String] = tpe match {
    case Type.Name(n) =>
      lookup(n, isType = true, inCallContext = false) match {
        case Some(sym) if SymbolUtils.isLocalSymbol(sym) => typesOf.getOrElse(sym, Nil)
        case Some(sym) => List(sym)
        case None      => scopeStack.lookupCandidates(n, isType = true)
      }
    case Type.Select(qual, name)  => typeMembers(ownersOf(qual), name.value)
    case Type.Project(qual, name) => typeMembers(typeSymbols(qual), name.value)
    case t: Type.Apply            => typeSymbols(t.tpe)
    case t: Type.Annotate         => typeSymbols(t.tpe)
    case t: Type.ByName           => typeSymbols(t.tpe)
    case t: Type.Refine           => t.tpe.toList.flatMap(typeSymbols)
    case Type.With(a, b)          => typeSymbols(a) ++ typeSymbols(b)
    case Type.And(a, b)           => typeSymbols(a) ++ typeSymbols(b)
    case t: Type.ApplyInfix if t.op.value == "&" => typeSymbols(t.lhs) ++ typeSymbols(t.rhs)
    case Type.Singleton(ref)      => ownersOf(ref)
    case _: Type.Repeated         => List("scala/collection/immutable/Seq#")
    case _                        => Nil
  }

  // ── constructor calls (`new Foo(...)`, annotations) ──────────

  private def resolveInit(init: Init): Unit = {
    resolveType(init.tpe)
    val namePos = init.tpe match {
      case t: Type.Apply => t.tpe.pos
      case t: Type.Select => t.name.pos
      case t => t.pos
    }
    typeSymbols(init.tpe).filter(s => s.endsWith("#") && symbolTable.get(s).isDefined).foreach { typeSym =>
      ScopeStack.findMethodOverload(typeSym, "<init>", symbolTable).foreach(emitRef(namePos, _))
    }
    init.argClauses.foreach(_.values.foreach(resolveTree))
  }
}
