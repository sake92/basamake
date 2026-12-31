package ba.sake.basamake.index

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.meta.*
import scala.meta.internal.semanticdb.Range
import com.github.javaparser.JavaParser
import com.github.javaparser.ast.body.{MethodDeclaration, TypeDeclaration}
import ba.sake.basamake.index.javasrc.{JavaParserConfig, JavaPositionUtils}
import ba.sake.basamake.index.scalasrc.{PositionUtils, ScalaParseUtils}

/** One test written in a source.
  * @param suite name of the class it is in, as the JVM knows it
  * @param range where it starts: the word `test`, or the name of the method */
case class TestCase(suite: String, name: String, range: Range)

/** Finds `test("name") { ... }` calls and `@Test` methods. Whether their class really is
  * a test suite is up to the build tool. */
object TestCases {

  /** None when the source has syntax errors. */
  def of(fileName: String, content: String): Option[Vector[TestCase]] =
    if (fileName.endsWith(".java")) {
      val res = new JavaParser(JavaParserConfig.raw).parse(content)
      Option.when(res.isSuccessful)(res.getResult.toScala).flatten.map { unit =>
        val pkg = unit.getPackageDeclaration.toScala.fold("")(_.getNameAsString + ".")
        unit.getTypes.asScala.toVector.flatMap(inJavaType(pkg, _))
      }
    } else ScalaParseUtils.parseSource(fileName, content).toOption.map(src => inStats("", src.stats))

  // ---- Scala ----

  private def inStats(prefix: String, stats: List[Stat]): Vector[TestCase] = stats.toVector.flatMap {
    case p: Pkg         => inStats(s"$prefix${p.ref.syntax}.", p.body.stats)
    case p: Pkg.Object  => inStats(s"$prefix${p.name.value}.package$$", p.templ.stats)
    case c: Defn.Class  => inSuite(prefix + c.name.value, c.templ.stats)
    case o: Defn.Object => inSuite(prefix + o.name.value, o.templ.stats)
    case _              => Vector.empty
  }

  private def inSuite(suite: String, stats: List[Stat]): Vector[TestCase] =
    stats.toVector.flatMap(inBody(suite, _)) ++ inStats(suite + "$", stats)

  private def inBody(suite: String, tree: Tree): Vector[TestCase] = tree match {
    case _: Defn.Class | _: Defn.Object | _: Defn.Trait | _: Defn.Enum | _: Term.NewAnonymous => Vector.empty
    case d: Defn.Def if d.mods.exists { case a: Mod.Annot => isTest(a.init.tpe.syntax); case _ => false } =>
      Vector(TestCase(suite, d.name.value, PositionUtils.toRange(d.name.pos)))
    case RegisteredTest(word, name) => Vector(TestCase(suite, name, PositionUtils.toRange(word.pos)))
    case _ => tree.children.toVector.flatMap(inBody(suite, _))
  }

  /** `test("name", options) { body }`; only literal names are known without running the code. */
  private object RegisteredTest {
    def unapply(call: Term.Apply): Option[(Term.Name, String)] = call.fun match {
      case registration: Term.Apply =>
        registration.fun match {
          case word @ Term.Name("test") => registration.argClause.values.headOption.flatMap(literalName).map(word -> _)
          case _                        => None
        }
      case _ => None
    }

    /** `"name"`, also with munit's options such as `"name".fail` or `"name".tag(Slow)`. */
    private def literalName(term: Term): Option[String] = term match {
      case Lit.String(name)                    => Option.when(name.nonEmpty)(name)
      case Term.Select(_, Term.Name("ignore")) => None
      case Term.Select(options, _)             => literalName(options)
      case call: Term.Apply if call.fun.is[Term.Select] => literalName(call.fun)
      case _                                   => None
    }
  }

  // ---- Java ----

  private def inJavaType(prefix: String, declaration: TypeDeclaration[?]): Vector[TestCase] = {
    val suite = prefix + declaration.getNameAsString
    declaration.getMembers.asScala.toVector.flatMap {
      case m: MethodDeclaration if m.getAnnotations.asScala.exists(a => isTest(a.getNameAsString)) =>
        m.getName.getRange.toScala.map(r => TestCase(suite, m.getNameAsString, JavaPositionUtils.toRange(r))).toVector
      case nested: TypeDeclaration[?] => inJavaType(suite + "$", nested)
      case _                          => Vector.empty
    }
  }

  /** All but the first are JUnit 5's. */
  private val TestAnnotations = Set("Test", "ParameterizedTest", "RepeatedTest", "TestFactory")

  private def isTest(annotation: String): Boolean = TestAnnotations(annotation.split('.').last)
}
