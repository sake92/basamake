package ba.sake.basamake.index

import scala.meta.*
import ba.sake.basamake.index.scalasrc.ScalaParseUtils

/** Finds `val`s, `var`s and `def`s whose type is left to the compiler. */
object UntypedDefinitions {

  /** Is there a name of such a definition at the 0-based position? No when the source has syntax errors. */
  def isAt(fileName: String, content: String, line: Int, character: Int): Boolean =
    ScalaParseUtils.parseSource(fileName, content).toOption.exists(isIn(_, line, character))

  private def isIn(tree: Tree, line: Int, character: Int): Boolean =
    names(tree).exists(name => contains(name.pos, line, character)) ||
      tree.children.exists(child => contains(child.pos, line, character) && isIn(child, line, character))

  private def names(tree: Tree): List[Tree] = tree match {
    case d: Defn.Def if d.decltpe.isEmpty => List(d.name)
    case v: Defn.Val if v.decltpe.isEmpty => single(v.pats)
    case v: Defn.Var if v.decltpe.isEmpty => single(v.pats)
    case _                                => Nil
  }

  /** `val a = ...`, but not `val (a, b) = ...` or `val a, b = ...` */
  private def single(patterns: List[Pat]): List[Tree] = patterns match {
    case List(v: Pat.Var) => List(v.name)
    case _                => Nil
  }

  private def contains(pos: Position, line: Int, character: Int): Boolean = {
    val afterStart = line > pos.startLine || (line == pos.startLine && character >= pos.startColumn)
    val beforeEnd = line < pos.endLine || (line == pos.endLine && character <= pos.endColumn)
    afterStart && beforeEnd
  }
}
