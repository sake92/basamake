package ba.sake.basamake.index.scalasrc

import scala.meta.*
import ba.sake.basamake.index.{DeclarationKind, OutlineItem}

/** Declarations written in a Scala source, nested as in the file. Unlike
  * [[ScalaDefinitionsExtractor]] it has no synthetic members or parameters. */
object ScalaOutline {

  /** None when the source has syntax errors. */
  def of(fileName: String, content: String): Option[Vector[OutlineItem]] =
    ScalaParseUtils.parseSource(fileName, content).toOption.map(src => items(src.stats))

  private def items(stats: List[Stat]): Vector[OutlineItem] = stats.toVector.flatMap(items)

  private def items(stat: Stat): Vector[OutlineItem] = stat match {
    case p: Pkg => items(p.body.stats)
    case o: Pkg.Object => one(o, o.name, DeclarationKind.Object, items(o.templ.stats))
    case c: Defn.Class =>
      val isCase = c.mods.exists(_.is[Mod.Case])
      one(c, c.name, DeclarationKind.Class, fields(c.ctor, isCase) ++ items(c.templ.stats))
    case t: Defn.Trait => one(t, t.name, DeclarationKind.Trait, fields(t.ctor, isCase = false) ++ items(t.templ.stats))
    case o: Defn.Object => one(o, o.name, DeclarationKind.Object, items(o.templ.stats))
    case e: Defn.Enum => one(e, e.name, DeclarationKind.Enum, fields(e.ctor, isCase = false) ++ items(e.templ.stats))
    case c: Defn.EnumCase => one(c, c.name, DeclarationKind.EnumCase, fields(c.ctor, isCase = true))
    case c: Defn.RepeatedEnumCase => c.cases.toVector.flatMap(name => one(name, name, DeclarationKind.EnumCase))
    case d: Defn.Def => one(d, d.name, DeclarationKind.Method)
    case d: Decl.Def => one(d, d.name, DeclarationKind.Method)
    case c: Ctor.Secondary => Vector(item("this", c, c.name.pos, DeclarationKind.Constructor))
    case v: Defn.Val => variables(v, v.pats)
    case v: Defn.Var => variables(v, v.pats)
    case v: Decl.Val => variables(v, v.pats)
    case v: Decl.Var => variables(v, v.pats)
    case t: Defn.Type => one(t, t.name, DeclarationKind.Type)
    case t: Decl.Type => one(t, t.name, DeclarationKind.Type)
    case g: Decl.Given => one(g, g.name, DeclarationKind.Field)
    case g: Defn.Given =>
      given_(g, g.name, g.templ.inits.map(_.tpe), items(g.templ.stats))
    case g: Defn.GivenAlias => given_(g, g.name, List(g.decltpe), Vector.empty)
    case e: Defn.ExtensionGroup =>
      e.body match {
        case b: Term.Block => items(b.stats)
        case s => items(s)
      }
    case _ => Vector.empty
  }

  private def one(tree: Tree, name: Name, kind: DeclarationKind, children: Vector[OutlineItem] = Vector.empty): Vector[OutlineItem] =
    // a half-written declaration can have an empty name, which editors reject
    if (name.value.isEmpty) Vector.empty
    else Vector(item(name.value, tree, name.pos, kind, children))

  private def item(name: String, tree: Tree, namePos: Position, kind: DeclarationKind, children: Vector[OutlineItem] = Vector.empty) =
    OutlineItem(name, kind, PositionUtils.toRange(tree.pos), PositionUtils.toRange(namePos), children)

  /** An anonymous given is listed by its type. */
  private def given_(tree: Tree, name: Name, types: List[Type], children: Vector[OutlineItem]): Vector[OutlineItem] =
    if (name.value.nonEmpty) one(tree, name, DeclarationKind.Field, children)
    else types.headOption.toVector.map { first =>
      item(types.map(_.pos.text).mkString("given ", " with ", ""), tree, first.pos, DeclarationKind.Field, children)
    }

  private def variables(tree: Tree, pats: List[Pat]): Vector[OutlineItem] =
    pats.toVector.flatMap(_.collect { case v: Pat.Var => v }).flatMap(v => one(tree, v.name, DeclarationKind.Field))

  /** Constructor parameters that are members: all of a case class' first list, else `val`/`var` ones. */
  private def fields(ctor: Ctor.Primary, isCase: Boolean): Vector[OutlineItem] =
    ctor.paramss.toVector.zipWithIndex.flatMap { (params, i) =>
      params.toVector
        .filter(p => (isCase && i == 0) || p.mods.exists(m => m.is[Mod.ValParam] || m.is[Mod.VarParam]))
        .flatMap(p => one(p, p.name, DeclarationKind.Field))
    }
}
