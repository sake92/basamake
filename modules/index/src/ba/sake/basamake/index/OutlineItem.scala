package ba.sake.basamake.index

import scala.meta.internal.semanticdb.Range

enum DeclarationKind {
  case Class, Trait, Object, Enum, EnumCase, Method, Constructor, Field, Type
}

/** One declaration in the outline of a file.
  * @param range the whole declaration
  * @param nameRange its name, inside `range` */
case class OutlineItem(
  name: String,
  kind: DeclarationKind,
  range: Range,
  nameRange: Range,
  children: Vector[OutlineItem] = Vector.empty
)
