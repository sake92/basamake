package ba.sake.basamake.index.javasrc

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import com.github.javaparser.JavaParser
import com.github.javaparser.ast.Node
import com.github.javaparser.ast.body.*
import com.github.javaparser.ast.expr.SimpleName
import ba.sake.basamake.index.{DeclarationKind, OutlineItem}

/** Declarations written in a Java source, nested as in the file. */
object JavaOutline {

  /** None when the source has syntax errors. */
  def of(content: String): Option[Vector[OutlineItem]] = {
    val res = new JavaParser(JavaParserConfig.raw).parse(content)
    if (res.isSuccessful) res.getResult.toScala.map(_.getTypes.asScala.toVector.flatMap(items))
    else None
  }

  private def items(declaration: BodyDeclaration[?]): Vector[OutlineItem] = declaration match {
    case c: ClassOrInterfaceDeclaration =>
      one(c, c.getName, if (c.isInterface) DeclarationKind.Trait else DeclarationKind.Class, members(c))
    case e: EnumDeclaration =>
      val constants = e.getEntries.asScala.toVector.flatMap(c => one(c, c.getName, DeclarationKind.EnumCase))
      one(e, e.getName, DeclarationKind.Enum, constants ++ members(e))
    case r: RecordDeclaration =>
      val components = r.getParameters.asScala.toVector.flatMap(p => one(p, p.getName, DeclarationKind.Field))
      one(r, r.getName, DeclarationKind.Class, components ++ members(r))
    case a: AnnotationDeclaration => one(a, a.getName, DeclarationKind.Trait, members(a))
    case m: AnnotationMemberDeclaration => one(m, m.getName, DeclarationKind.Method)
    case m: MethodDeclaration => one(m, m.getName, DeclarationKind.Method)
    case c: ConstructorDeclaration => one(c, c.getName, DeclarationKind.Constructor)
    case c: CompactConstructorDeclaration => one(c, c.getName, DeclarationKind.Constructor)
    case f: FieldDeclaration =>
      val variables = f.getVariables.asScala.toVector
      // `int a, b;`: the whole statement only fits a single variable
      variables.flatMap(v => one(if (variables.size == 1) f else v, v.getName, DeclarationKind.Field))
    case _ => Vector.empty
  }

  private def members(t: TypeDeclaration[?]): Vector[OutlineItem] = t.getMembers.asScala.toVector.flatMap(items)

  private def one(node: Node, name: SimpleName, kind: DeclarationKind, children: Vector[OutlineItem] = Vector.empty): Vector[OutlineItem] =
    (for {
      range <- node.getRange.toScala
      nameRange <- name.getRange.toScala
    } yield OutlineItem(name.asString, kind, JavaPositionUtils.toRange(range), JavaPositionUtils.toRange(nameRange), children)).toVector
}
