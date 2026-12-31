package macros

import scala.quoted.*

object Fields {

  /** The names of the fields of a case class, as a tuple of literal types. */
  transparent inline def names[T]: Tuple = ${ namesImpl[T] }

  private def namesImpl[T: Type](using Quotes): Expr[Tuple] = {
    import quotes.reflect.*
    Expr.ofTupleFromSeq(TypeRepr.of[T].typeSymbol.caseFields.map(field => Expr(field.name)))
  }

  /** The source code of an expression and its value. */
  inline def debug(inline value: Any): String = ${ debugImpl('value) }

  private def debugImpl(value: Expr[Any])(using Quotes): Expr[String] = {
    import quotes.reflect.*
    val code = value.asTerm.pos.sourceCode.getOrElse(value.show)
    '{ ${ Expr(code) } + " = " + $value }
  }
}
