package ba.sake.basamake.index.javasrc

import java.io.InputStream
import scala.compiletime.uninitialized
import com.github.javaparser.{JavaParser, ParseResult}
import com.github.javaparser.Range as JpRange
import com.github.javaparser.ast.*
import com.github.javaparser.ast.body.*
import com.github.javaparser.ast.`type`.TypeParameter
import com.typesafe.scalalogging.StrictLogging
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.control.NonFatal
import scala.meta.internal.semanticdb.Range
import ba.sake.basamake.index.{SymbolTable, SymbolDefinition, SymbolUtils}

class JavaDefinitionsExtractor(symbolTable: SymbolTable) extends StrictLogging {

  private var currentPath: os.Path = uninitialized

  // ONE parser instance per extractor, reused across all files — javaparser's
  // `JavaParser` is explicitly designed for reuse ("Creating an instance will
  // reduce setup time between parsing files"): each parse() resets its internal
  // GeneratedJavaParser via getParserForProvider. Safe because an extractor is
  // single-threaded at every call site (SourceJarIndexer: one extractor per jar,
  // one virtual thread; WorkspaceIndex: a fresh extractor per file). The JDK
  // src.zip alone is ~29k .java files — one new JavaParser per file was pure
  // setup churn. NOT thread-safe: never share an extractor across threads.
  private val javaParser = new JavaParser(JavaParserConfig.raw)

  /** Entry point from file-system scan: filename + InputStream (parsed as a
    * stream — no intermediate String of the file content). */
  def extract(name: String, is: InputStream, path: os.Path): Boolean =
    extractParsed(path)(parseStream(is))

  /** Test-friendly entry point: filename + source string. */
  def extractFromContent(fileName: String, content: String, path: os.Path): Boolean =
    extractParsed(path)(parse(content))

  /** @return false when the source has syntax errors (javaparser still recovers
    * the declarations it understands) */
  private def extractParsed(path: os.Path)(parsed: => ParseResult[CompilationUnit]): Boolean =
    try {
      currentPath = path
      val res = parsed
      res.getResult.toScala.foreach(extractCompilationUnit)
      res.isSuccessful
    } catch {
      case NonFatal(e) =>
        // One unhandled node shape must never abort workspace indexing — log
        // and continue.
        logger.warn(s"Failed to extract definitions from ${path}: ${e.getClass.getSimpleName}: ${e.getMessage}")
        false
    }

  private def parse(content: String): ParseResult[CompilationUnit] = javaParser.parse(content)

  private def parseStream(is: InputStream): ParseResult[CompilationUnit] =
    javaParser.parse(is, java.nio.charset.StandardCharsets.UTF_8)

  // ── overload counter ─────────────────────────────────────────

  private val ovl = mutable.Map.empty[(String, String), Int]

  private def bumpOvl(owner: String, name: String): Int = {
    val key = (owner, name)
    val idx = ovl.getOrElse(key, 0)
    ovl(key) = idx + 1
    idx
  }

  // ── main traversal ───────────────────────────────────────────

  private def extractCompilationUnit(cu: CompilationUnit): Unit = {
    ovl.clear()
    methodIndexes.clear()
    val pkgOwner = if (cu.getPackageDeclaration.isPresent) {
      val pd = cu.getPackageDeclaration.get()
      SymbolUtils.packageOwner(pd.getNameAsString.split('.').toList)
    } else {
      SymbolUtils.packageOwner(Nil)
    }
    cu.getTypes.asScala.foreach(visitTypeDecl(_, pkgOwner))
  }

  // ── type declaration dispatch ────────────────────────────────

  /** Overload index per method. SemanticDB numbers a type's non-static overloads
    * first (in source order), then the static ones. */
  private val methodIndexes = new java.util.IdentityHashMap[MethodDeclaration, Integer]()

  private def assignMethodIndexes(td: TypeDeclaration[?], typeSym: String): Unit = {
    val (static, instance) = td.getMethods.asScala.toList.partition(_.isStatic)
    (instance ++ static).foreach(md => methodIndexes.put(md, bumpOvl(typeSym, md.getNameAsString)))
  }

  private def visitTypeDecl(td: TypeDeclaration[?], owner: String): Unit = td match {
    case c: ClassOrInterfaceDeclaration => visitClassOrInterface(c, owner)
    case e: EnumDeclaration             => visitEnum(e, owner)
    case a: AnnotationDeclaration       => visitAnnotation(a, owner)
    case r: RecordDeclaration           => visitRecord(r, owner)
    case _ => () // empty enum constant stmt etc.
  }

  // ── class/interface ──────────────────────────────────────────

  private def visitClassOrInterface(c: ClassOrInterfaceDeclaration, owner: String): Unit = {
    val typeSym = SymbolUtils.typeSymbol(owner, c.getNameAsString)
    addSymbol(typeSym, c.getNameAsString, isType = true, c.getName.getRange.toScala)

    // type params
    emitTypeParams(typeSym, c.getTypeParameters)

    // constructors (only for classes, not interfaces)
    val isInterface = c.isInterface
    if (!isInterface) {
      val ctors = c.getConstructors.asScala
      if (ctors.isEmpty) {
        // implicit default no-arg constructor (javaparser doesn't synthesize it)
        val ctorSym = SymbolUtils.constructorSymbol(typeSym, bumpOvl(typeSym, "<init>"))
        addSymbol(ctorSym, "<init>", isType = false, c.getName.getRange.toScala)
      } else {
        ctors.foreach { cd =>
          val ctorSym = SymbolUtils.constructorSymbol(typeSym, bumpOvl(typeSym, "<init>"))
          addSymbol(ctorSym, "<init>", isType = false, cd.getName.getRange.toScala)
          emitParams(ctorSym, cd.getParameters)
        }
      }
    }

    // recurse members
    assignMethodIndexes(c, typeSym)
    c.getMembers.asScala.foreach(visitMember(_, typeSym))
  }

  // ── enum ─────────────────────────────────────────────────────

  private def visitEnum(e: EnumDeclaration, owner: String): Unit = {
    val typeSym = SymbolUtils.typeSymbol(owner, e.getNameAsString)
    addSymbol(typeSym, e.getNameAsString, isType = true, e.getName.getRange.toScala)

    // enum constants
    e.getEntries.asScala.foreach { en =>
      addSymbol(SymbolUtils.termSymbol(typeSym, en.getNameAsString), en.getNameAsString, isType = false, en.getName.getRange.toScala)
    }

    // user-declared constructors
    e.getConstructors.asScala.foreach { cd =>
      val ctorSym = SymbolUtils.constructorSymbol(typeSym, bumpOvl(typeSym, "<init>"))
      addSymbol(ctorSym, "<init>", isType = false, cd.getName.getRange.toScala)
      emitParams(ctorSym, cd.getParameters)
    }

    // recurse members
    assignMethodIndexes(e, typeSym)
    e.getMembers.asScala.foreach(visitMember(_, typeSym))
  }

  // ── annotation ───────────────────────────────────────────────

  private def visitAnnotation(a: AnnotationDeclaration, owner: String): Unit = {
    val typeSym = SymbolUtils.typeSymbol(owner, a.getNameAsString)
    addSymbol(typeSym, a.getNameAsString, isType = true, a.getName.getRange.toScala)
    assignMethodIndexes(a, typeSym)
    a.getMembers.asScala.foreach(visitMember(_, typeSym))
  }

  // ── record ───────────────────────────────────────────────────

  private def visitRecord(r: RecordDeclaration, owner: String): Unit = {
    val typeSym = SymbolUtils.typeSymbol(owner, r.getNameAsString)
    addSymbol(typeSym, r.getNameAsString, isType = true, r.getName.getRange.toScala)

    // type params
    emitTypeParams(typeSym, r.getTypeParameters)

    // canonical constructor (synthetic — stand-in at record name)
    val ctorSym = SymbolUtils.constructorSymbol(typeSym, bumpOvl(typeSym, "<init>"))
    addSymbol(ctorSym, "<init>", isType = false, r.getName.getRange.toScala)
    emitParams(ctorSym, r.getParameters)

    // Check for user-declared methods with same name as record components before emitting accessors
    val userMethodNames = r.getMembers.asScala.collect {
      case md: MethodDeclaration => md.getNameAsString
    }.toSet

    // synthetic accessors for record components — stand-in at component name position
    r.getParameters.asScala.foreach { p =>
      val compName = p.getNameAsString
      if (!userMethodNames.contains(compName)) {
        bumpOvl(typeSym, compName) // consume slot 0
        val accessorSym = SymbolUtils.methodSymbol(typeSym, compName, 0)
        addSymbol(accessorSym, compName, isType = false, p.getName.getRange.toScala)
      }
    }

    // additional user-declared constructors
    r.getConstructors.asScala.foreach { cd =>
      val sym = SymbolUtils.constructorSymbol(typeSym, bumpOvl(typeSym, "<init>"))
      addSymbol(sym, "<init>", isType = false, cd.getName.getRange.toScala)
      emitParams(sym, cd.getParameters)
    }

    // recurse members (includes compact constructors, methods, etc.)
    assignMethodIndexes(r, typeSym)
    r.getMembers.asScala.foreach(visitMember(_, typeSym))
  }

  // ── member dispatch ──────────────────────────────────────────

  private def visitMember(m: BodyDeclaration[?], owner: String): Unit = m match {
    case cd: ConstructorDeclaration =>
      // Skip — user-declared ctors are already emitted per type
      ()

    case ccd: CompactConstructorDeclaration =>
      // Compact record constructor: emit ctor symbol (no extra params — uses record components)
      val ctorSym = SymbolUtils.constructorSymbol(owner, bumpOvl(owner, "<init>"))
      addSymbol(ctorSym, "<init>", isType = false, ccd.getName.getRange.toScala)

    case amd: AnnotationMemberDeclaration =>
      // Annotation member: emit as method symbol
      val methodSym = SymbolUtils.methodSymbol(owner, amd.getNameAsString, bumpOvl(owner, amd.getNameAsString))
      addSymbol(methodSym, amd.getNameAsString, isType = false, amd.getName.getRange.toScala)

    case md: MethodDeclaration =>
      val methodSym = SymbolUtils.methodSymbol(owner, md.getNameAsString, methodIndexes.get(md))
      addSymbol(methodSym, md.getNameAsString, isType = false, md.getName.getRange.toScala)
      emitParams(methodSym, md.getParameters)
      emitTypeParams(methodSym, md.getTypeParameters)

    case fd: FieldDeclaration =>
      fd.getVariables.asScala.foreach { v =>
        addSymbol(SymbolUtils.termSymbol(owner, v.getNameAsString), v.getNameAsString, isType = false, v.getName.getRange.toScala)
      }

    case td: TypeDeclaration[?] =>
      visitTypeDecl(td, owner)

    case _ => () // initializers, blocks, etc.
  }

  // ── helpers ──────────────────────────────────────────────────

  private def addSymbol(symbol: String, shortName: String, isType: Boolean, optRange: Option[JpRange]): Unit = {
    val range = optRange match {
      case Some(r) => JavaPositionUtils.toRange(r)
      case None    => new Range(0, 0, 0, 0)
    }
    symbolTable.add(SymbolDefinition(symbol, shortName, isType, range, currentPath))
  }

  private def emitParams(methodSym: String, params: java.util.List[Parameter]): Unit =
    params.asScala.foreach { p =>
      val n = p.getNameAsString
      if (n.nonEmpty && !n.startsWith(" ")) // skip receiver params
        addSymbol(SymbolUtils.parameterSymbol(methodSym, n), n, isType = false, p.getName.getRange.toScala)
    }

  private def emitTypeParams(ownerTypeSym: String, tparams: java.util.List[TypeParameter]): Unit =
    tparams.asScala.foreach { tp =>
      val n = tp.getNameAsString
      if (n.nonEmpty)
        addSymbol(SymbolUtils.typeParamSymbol(ownerTypeSym, n), n, isType = false, tp.getName.getRange.toScala)
    }
}
