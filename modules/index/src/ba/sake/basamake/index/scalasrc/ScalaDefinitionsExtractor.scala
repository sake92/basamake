package ba.sake.basamake.index.scalasrc

import java.io.InputStream
import scala.compiletime.uninitialized
import scala.meta.*
import com.typesafe.scalalogging.StrictLogging
import scala.util.control.NonFatal
import scala.collection.mutable
import scala.meta.internal.semanticdb.Range
import ba.sake.basamake.index.{SymbolTable, SymbolDefinition, SymbolUtils}

class ScalaDefinitionsExtractor(symbolTable: SymbolTable) extends StrictLogging {

  /** Entry point from file-system scan: filename + InputStream (parsed as a
    * stream — no intermediate String of the file content).
    * @return false when the source has syntax errors */
  def extract(name: String, is: InputStream, path: os.Path): Boolean =
    extractParsed(name, path)(ScalaParseUtils.parseSourceStream(name, is))

  /** Entry point for source text.
    * @param compiledSymbols the file's symbols from its last compile, if any (see `ScalaParseUtils.rootOwner`) */
  def extractFromContent(fileName: String, content: String, path: os.Path, compiledSymbols: Iterable[String] = Nil): Boolean =
    extractParsed(fileName, path, compiledSymbols)(ScalaParseUtils.parseSource(fileName, content))

  private def extractParsed(fileName: String, path: os.Path, compiledSymbols: Iterable[String] = Nil)(parse: => Either[String, Source]): Boolean =
    try {
      currentPath = path
      require(fileName.nonEmpty, "fileName must be non-empty — Scala 3 wraps top-level defs under `<basename>$package.` (`.sbt` under `<basename>.`) and needs the filename to compute it")
      parse match {
        case Right(src) =>
          extractInternal(fileName, src, ScalaParseUtils.rootOwner(fileName, compiledSymbols))
          true
        case Left(err) =>
          logger.error(s"Failed to parse Scala source '${path}': ${err}")
          false
      }
    } catch {
      case NonFatal(e) =>
        // One unhandled tree shape must never abort workspace indexing — log
        // (MatchError's message names the tree class) and continue.
        logger.warn(s"Failed to extract definitions from ${path}: ${e.getClass.getSimpleName}: ${e.getMessage}")
        false
    }

  // ── main traversal ───────────────────────────────────────────

  private var currentPath: os.Path = uninitialized

  private var currentFileName: String = ""
  /** `X$package.` wrappers that received at least one definition. */
  private val usedWrappers = mutable.LinkedHashSet.empty[String]

  private def extractInternal(fileName: String, src: Source, rootOwner: String): Unit = {
    val ovl = mutable.Map.empty[(String, String), Int]
    currentFileName = fileName
    usedWrappers.clear()
    extractStats(src.stats, rootOwner, ovl)
    usedWrappers.foreach { w =>
      val shortName = w.split('/').last.stripSuffix(".")
      addSymbol(w, shortName, isType = false, Position.None)
    }
  }

  // ── stat extraction ──────────────────────────────────────────

  private def extractStats(
    stats: List[Stat],
    owner: String,
    ovl: mutable.Map[(String, String), Int]
  ): Unit = {
    stats.foreach(extractStat(_, owner, ovl))
  }

  private def extractStat(
    stat: Stat,
    owner: String,
    ovl: mutable.Map[(String, String), Int]
  ): Unit = {
    stat match {
      // ── package ───────────────────────────────────────────────
      case p: Pkg =>
        val segs = p.ref.toString.split('.').toList
        val newOwner = ExtractorShared.mkPackageOwner(owner, segs)
        extractStats(p.body, newOwner, ovl)

      // ── package object ────────────────────────────────────────
      case po: Pkg.Object =>
        val pkgOwner = ExtractorShared.mkPackageOwnerForPkgObj(owner, po.name.value)
        val pkgObjOwner = SymbolUtils.termSymbol(pkgOwner, "package")
        addSymbol(pkgObjOwner, "package", isType = false, po.name.pos)
        extractStats(po.templ.stats, pkgObjOwner, ovl)

      // ── class ─────────────────────────────────────────────────
      case c: Defn.Class =>
        val sym = SymbolUtils.typeSymbol(owner, c.name.value)
        addSymbol(sym, c.name.value, isType = true, c.name.pos)
        emitTypeParams(sym, c.tparams)
        val ctorSym = SymbolUtils.constructorSymbol(sym, bumpOvl(ovl, sym, "<init>"))
        addSymbol(ctorSym, "<init>", isType = false, c.name.pos) // stand-in: class name position
        emitCtorParams(ctorSym, c.ctor.paramss)
        emitCtorFieldAccessors(sym, c.ctor.paramss)
        val isCaseClass = c.mods.exists(_.isInstanceOf[Mod.Case])
        if (isCaseClass)
          emitCaseClassSynthetics(owner, c.name.value, c.ctor.paramss,
            hasUserCopy = c.templ.stats.exists {
              case d: Defn.Def => d.name.value == "copy"
              case d: Decl.Def => d.name.value == "copy"
              case _ => false
            },
            ovl, c.name.pos)
        // `implicit class Foo(...)` desugars to class Foo + an implicit conversion
        // method `Foo(...)` — semanticdb records the IMPORTEE of an implicit class
        // as that METHOD symbol (`pkg/Outer#Foo().`, `pkg/Foo$package.Foo().`), so
        // the index must hold it too (Scala 2 and Scala 3 compilers both emit this
        // shape). A top-level implicit class's conversion method is owned by the
        // file's `X$package.` wrapper, exactly like any other top-level def.
        if (c.mods.exists(_.isInstanceOf[Mod.Implicit])) {
          val effectiveOwner = ifWrapperOwner(owner)
          val convIdx = bumpOvl(ovl, effectiveOwner, c.name.value)
          addSymbol(SymbolUtils.methodSymbol(effectiveOwner, c.name.value, convIdx), c.name.value, isType = false, c.name.pos)
        }
        extractStats(c.templ.stats, sym, ovl)

      // ── trait ─────────────────────────────────────────────────
      case t: Defn.Trait =>
        val sym = SymbolUtils.typeSymbol(owner, t.name.value)
        addSymbol(sym, t.name.value, isType = true, t.name.pos)
        // Scala 3 creates a synthetic companion for traits — semanticdb records
        // the IMPORTEE of a trait as the TERM symbol (`pkg/Trait.`), so the
        // index must hold it alongside the type (usage sites use `Trait#`).
        addSymbol(SymbolUtils.termSymbol(owner, t.name.value), t.name.value, isType = false, t.name.pos)
        val ctorIdx = bumpOvl(ovl, sym, "<init>")
        val ctorSym = SymbolUtils.constructorSymbol(sym, ctorIdx)
        addSymbol(ctorSym, "<init>", isType = false, t.name.pos)
        emitParams(ctorSym, t.ctor.paramss)
        emitCtorFieldAccessors(sym, t.ctor.paramss)
        emitTypeParams(sym, t.tparams)
        extractStats(t.templ.stats, sym, ovl)

      // ── object ────────────────────────────────────────────────
      case o: Defn.Object =>
        val sym = SymbolUtils.termSymbol(owner, o.name.value)
        addSymbol(sym, o.name.value, isType = false, o.name.pos)
        extractStats(o.templ.stats, sym, ovl)

      // ── enum ──────────────────────────────────────────────────
      case e: Defn.Enum =>
        val typeSym = SymbolUtils.typeSymbol(owner, e.name.value)
        val termSym = SymbolUtils.termSymbol(owner, e.name.value)
        addSymbol(typeSym, e.name.value, isType = true, e.name.pos)
        addSymbol(termSym, e.name.value, isType = false, e.name.pos)
        val ctorIdx = bumpOvl(ovl, typeSym, "<init>")
        val ctorSym = SymbolUtils.constructorSymbol(typeSym, ctorIdx)
        addSymbol(ctorSym, "<init>", isType = false, e.name.pos)
        emitParams(ctorSym, e.ctor.paramss)
        emitCtorFieldAccessors(typeSym, e.ctor.paramss)
        emitTypeParams(typeSym, e.tparams)
        // cases live in the companion, all other members in the enum class
        val (cases, members) = e.templ.stats.partition(s => s.is[Defn.EnumCase] || s.is[Defn.RepeatedEnumCase])
        extractStats(cases, termSym, ovl)
        extractStats(members, typeSym, ovl)

      // ── enum case (single) ────────────────────────────────────
      case ec: Defn.EnumCase =>
        val name = ec.name.value
        // a parameterized case is a case class in the enum's companion
        if (ec.ctor.paramss.nonEmpty || ec.tparams.nonEmpty) {
          val sym = SymbolUtils.typeSymbol(owner, name)
          addSymbol(sym, name, isType = true, ec.name.pos)
          emitTypeParams(sym, ec.tparams)
          val ctorSym = SymbolUtils.constructorSymbol(sym, bumpOvl(ovl, sym, "<init>"))
          addSymbol(ctorSym, "<init>", isType = false, ec.name.pos)
          emitParams(ctorSym, ec.ctor.paramss)
          emitCtorFieldAccessors(sym, ec.ctor.paramss)
          emitCaseClassSynthetics(owner, name, ec.ctor.paramss, hasUserCopy = false, ovl, ec.name.pos)
        } else addSymbol(SymbolUtils.termSymbol(owner, name), name, isType = false, ec.name.pos)

      // ── repeated enum case ────────────────────────────────────
      case rec: Defn.RepeatedEnumCase =>
        rec.cases.foreach { c =>
          addSymbol(SymbolUtils.termSymbol(owner, c.value), c.value, isType = false, c.pos)
        }

      // ── def ───────────────────────────────────────────────────
      case d: Defn.Def =>
        emitMethod(owner, d.name.value, d.paramss, ovl, d.name.pos)

      // ── abstract decl def ─────────────────────────────────────
      case dd: Decl.Def =>
        emitMethod(owner, dd.name.value, dd.paramss, ovl, dd.name.pos)

      // ── abstract decl val ─────────────────────────────────────
      case dv: Decl.Val =>
        emitPatVarTerms(ifWrapperOwner(owner), dv.pats)

      // ── abstract decl var ─────────────────────────────────────
      case dvr: Decl.Var =>
        emitPatVarTerms(ifWrapperOwner(owner), dvr.pats, isVar = true)

      // ── secondary constructor ─────────────────────────────────
      case cs: Ctor.Secondary =>
        val idx = bumpOvl(ovl, owner, "<init>")
        val ctorSym = SymbolUtils.constructorSymbol(owner, idx)
        addSymbol(ctorSym, "<init>", isType = false, cs.name.pos)
        emitParams(ctorSym, cs.paramss)

      // ── val ───────────────────────────────────────────────────
      case v: Defn.Val =>
        emitPatVarTerms(ifWrapperOwner(owner), v.pats)

      // ── var ───────────────────────────────────────────────────
      case vr: Defn.Var =>
        emitPatVarTerms(ifWrapperOwner(owner), vr.pats, isVar = true)

      // ── type alias (includes opaque type) ─────────────────────
      case dt: Defn.Type =>
        val effectiveOwner = ifWrapperOwner(owner)
        addSymbol(SymbolUtils.typeSymbol(effectiveOwner, dt.name.value), dt.name.value, isType = true, dt.name.pos)

      // ── abstract type member ──────────────────────────────────
      case dt: Decl.Type =>
        addSymbol(SymbolUtils.typeSymbol(owner, dt.name.value), dt.name.value, isType = true, dt.name.pos)

      // ── abstract given ────────────────────────────────────────
      case dg: Decl.Given =>
        if (dg.name.value.nonEmpty)
          addSymbol(SymbolUtils.termSymbol(owner, dg.name.value), dg.name.value, isType = false, dg.name.pos)

      // ── named given ───────────────────────────────────────────
      case g: Defn.Given =>
        if (g.name.value.nonEmpty) {
          val effectiveOwner = ifWrapperOwner(owner)
          val sym = SymbolUtils.termSymbol(effectiveOwner, g.name.value)
          addSymbol(sym, g.name.value, isType = false, g.name.pos)
          extractStats(g.templ.stats, sym, ovl)
        }

      // ── named given alias ─────────────────────────────────────
      case ga: Defn.GivenAlias =>
        if (ga.name.value.nonEmpty) {
          val effectiveOwner = ifWrapperOwner(owner)
          addSymbol(SymbolUtils.termSymbol(effectiveOwner, ga.name.value), ga.name.value, isType = false, ga.name.pos)
        }

      // ── extension group ───────────────────────────────────────
      case eg: Defn.ExtensionGroup =>
        val effectiveOwner = ifWrapperOwner(owner)
        eg.body match {
          case b: Term.Block =>
            b.stats.foreach {
              case d: Defn.Def =>
                val idx = bumpOvl(ovl, effectiveOwner, d.name.value)
                val methodSym = SymbolUtils.methodSymbol(effectiveOwner, d.name.value, idx)
                addSymbol(methodSym, d.name.value, isType = false, d.name.pos)
                emitParams(methodSym, eg.paramss)   // extension params
                emitParams(methodSym, d.paramss)    // method's own params
              case s => extractStat(s, effectiveOwner, ovl)
            }
          case d: Defn.Def =>
            val idx = bumpOvl(ovl, effectiveOwner, d.name.value)
            val methodSym = SymbolUtils.methodSymbol(effectiveOwner, d.name.value, idx)
            addSymbol(methodSym, d.name.value, isType = false, d.name.pos)
            emitParams(methodSym, eg.paramss)
            emitParams(methodSym, d.paramss)
          case s: Stat => extractStat(s, effectiveOwner, ovl)
        }

      // ── expression blocks that may contain nested definitions ─
      case b: Term.Block =>
        extractStats(b.stats, owner, ovl)

      case _ => ()
    }
  }

  // ── helpers ──────────────────────────────────────────────────

  private def addSymbol(symbol: String, shortName: String, isType: Boolean, pos: Position): Unit = {
    val range = if (pos == Position.None) new Range(0, 0, 0, 0) else PositionUtils.toRange(pos)
    symbolTable.add(SymbolDefinition(symbol, shortName, isType, range, currentPath))
  }

  private def bumpOvl(
    ovl: mutable.Map[(String, String), Int],
    owner: String,
    name: String
  ): Int = {
    val key = (owner, name)
    val idx = ovl.getOrElse(key, 0)
    ovl(key) = idx + 1
    idx
  }

  private def ifWrapperOwner(owner: String): String = {
    val effective = ExtractorShared.topLevelOwner(owner, currentFileName)
    if (effective != owner) usedWrappers += effective
    effective
  }

  // ── type parameter emission ──────────────────────────────────

  private def emitTypeParams(ownerTypeSym: String, tparams: List[Type.Param]): Unit = {
    tparams.foreach { tp =>
      val n = tp.name.value
      if (n.nonEmpty)
        addSymbol(SymbolUtils.typeParamSymbol(ownerTypeSym, n), n, isType = false, tp.name.pos)
    }
  }

  // ── parameter emission helpers ───────────────────────────────

  /** Emits `<methodSym>(<paramName>)` for each Term.Param in the paramss. */
  private def emitParams(methodSym: String, paramss: List[List[Term.Param]]): Unit =
    paramss.foreach { clause => clause.foreach { p =>
      val n = p.name.value
      if (n.nonEmpty) addSymbol(SymbolUtils.parameterSymbol(methodSym, n), n, isType = false, p.name.pos)
    }}

  /** Emits the method symbol (with overload index) and its params. */
  private def emitMethod(owner: String, name: String,
      paramss: List[List[Term.Param]], ovl: mutable.Map[(String, String), Int], pos: Position): Unit = {
    val effectiveOwner = ifWrapperOwner(owner)
    val idx = bumpOvl(ovl, effectiveOwner, name)
    val methodSym = SymbolUtils.methodSymbol(effectiveOwner, name, idx)
    addSymbol(methodSym, name, isType = false, pos)
    emitParams(methodSym, paramss)
  }

  /** Emit term symbols for Pat.Var bindings under `owner` (skipped when the
    * owner is a method — semanticdb encodes method-body locals as `localN`,
    * so `owner().name.` would never match). */
  private def emitPatVarTerms(owner: String, pats: List[Pat], isVar: Boolean = false): Unit = {
    if (!owner.endsWith(").")) {
      // incl. destructuring: `val (a, b) = …`, `val Foo(x) = …`
      pats.flatMap(_.collect { case pv: Pat.Var => pv }).foreach { pv =>
        addSymbol(ExtractorShared.fieldSymbol(owner, pv.name.value, isVar), pv.name.value, isType = false, pv.name.pos)
      }
    }
  }

  /** Primary-constructor params double as init parameters. Ranges are the
    * params' own name positions (same as emitParams). */
  private def emitCtorParams(ctorSym: String, paramss: List[List[Term.Param]]): Unit =
    emitParams(ctorSym, paramss)

  /** Emits `<classSym>.<paramName>.` for each primary-ctor param, at the param. */
  private def emitCtorFieldAccessors(classSym: String, paramss: List[List[Term.Param]]): Unit =
    paramss.foreach { clause => clause.foreach { p =>
      val n = p.name.value
      if (n.nonEmpty) addSymbol(ExtractorShared.fieldSymbol(classSym, n, ExtractorShared.isVarParam(p)), n, isType = false, p.name.pos)
    }}

  // ── case class synthetics ────────────────────────────────────

  /**
    * Emits: companion object, apply() + params, unapply() + param, copy() + params,
    * and toString(). Skips copy() if the user defines their own `def copy` in the
    * class body. Synthetic apply always goes in the companion; user-defined apply
    * stays in the class body.
    *
    * Skip: `copy$default$N`, `_N`, `productElement`, `$values`, etc. (internal).
    *
    * All synthetic ranges use `classPos` as stand-in (the enclosing class name position).
    */
  private def emitCaseClassSynthetics(
      classOwner: String,
      className: String,
      primaryCtorParamss: List[List[Term.Param]],
      hasUserCopy: Boolean,
      ovl: mutable.Map[(String, String), Int],
      classPos: Position
  ): Unit = {
    val companion = SymbolUtils.termSymbol(classOwner, className)
    addSymbol(companion, className, isType = false, classPos) // synthetic companion → stand-in

    // Synthetic apply in companion — always emitted.
    val applyIdx = bumpOvl(ovl, companion, "apply")
    val applySym = SymbolUtils.methodSymbol(companion, "apply", applyIdx)
    addSymbol(applySym, "apply", isType = false, classPos) // synthetic → stand-in
    emitParams(applySym, primaryCtorParamss)

    // Synthetic unapply in companion.
    val unapplyIdx = bumpOvl(ovl, companion, "unapply")
    val unapplySym = SymbolUtils.methodSymbol(companion, "unapply", unapplyIdx)
    addSymbol(unapplySym, "unapply", isType = false, classPos) // synthetic → stand-in
    // unapply has one synthetic param `x$1`
    addSymbol(SymbolUtils.parameterSymbol(unapplySym, "x$1"), "x$1", isType = false, classPos) // synthetic → stand-in

    // Synthetic toString in companion.
    val toStringIdx = bumpOvl(ovl, companion, "toString")
    addSymbol(SymbolUtils.methodSymbol(companion, "toString", toStringIdx), "toString", isType = false, classPos) // synthetic → stand-in

    // Synthetic copy in class — skip if user defines their own `def copy`.
    if (!hasUserCopy) {
      val classSym = SymbolUtils.typeSymbol(classOwner, className)
      val copyIdx = bumpOvl(ovl, classSym, "copy")
      val copySym = SymbolUtils.methodSymbol(classSym, "copy", copyIdx)
      addSymbol(copySym, "copy", isType = false, classPos) // synthetic → stand-in
      emitParams(copySym, primaryCtorParamss)
    }
  }

}
