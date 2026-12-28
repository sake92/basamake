package ba.sake.basamake.index.scalasrc

import ba.sake.basamake.index.SymbolUtils

/** Helpers shared by `ScalaDefinitionsExtractor` (Pass 1) and
  * `ScalaReferencesResolver` (Pass 2), so both compute the SAME owner keys. */
object ExtractorShared {

  /** Owner of a top-level definition: a def/val/type directly inside a package
    * lives in that package's `X$package.` wrapper (`build.` for `.sbt`). Every
    * package clause of a file has its own wrapper, so stacked clauses
    * (`package a` + `package b`) yield `a/b/X$package.`. Other owners unchanged. */
  def topLevelOwner(owner: String, fileName: String): String =
    if (owner.endsWith("/")) ScalaParseUtils.computeWrapper(fileName, owner).getOrElse(owner)
    else owner

  /** Package owner for a `Pkg` statement nested inside `baseOwner`: the
    * enclosing package segments + the statement's own segments. Nested package
    * statements (`package scala` + `package collection`, as used across
    * scala-library) must ACCUMULATE, not replace — a bare `packageOwner(segs)`
    * would emit `collection/` instead of `scala/collection/` and no compiler
    * semanticdb symbol would ever match. `baseOwner` at a Pkg site is always a
    * plain package owner. Shared by the extractor (Pass 1) and resolver
    * (Pass 2) so both sides compute the SAME keys — they must never drift. */
  def mkPackageOwner(baseOwner: String, segments: List[String]): String = {
    val base = if (baseOwner == "_empty_/" || baseOwner.isEmpty) Nil
               else baseOwner.stripSuffix("/").split('/').toList.filter(_.nonEmpty)
    SymbolUtils.packageOwner(base ++ segments)
  }

  def mkPackageOwnerForPkgObj(baseOwner: String, pkgObjName: String): String =
    mkPackageOwner(baseOwner, List(pkgObjName))

  /** `x.` for a val; SemanticDB models a var as its getter, `x().`. */
  def fieldSymbol(owner: String, name: String, isVar: Boolean): String =
    if (isVar) SymbolUtils.methodSymbol(owner, name, 0) else SymbolUtils.termSymbol(owner, name)

  def isVarParam(p: scala.meta.Term.Param): Boolean = p.mods.exists(_.isInstanceOf[scala.meta.Mod.VarParam])
}
