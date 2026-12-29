package ba.sake.basamake.index.javasrc

import java.io.InputStream
import scala.compiletime.uninitialized
import com.github.javaparser.{JavaParser, ParseResult}
import com.github.javaparser.Range as JpRange
import com.github.javaparser.ast.*
import com.github.javaparser.ast.body.*
import com.github.javaparser.ast.expr.*
import com.github.javaparser.ast.stmt.*
import com.github.javaparser.ast.`type`.*
import com.typesafe.scalalogging.StrictLogging
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.control.NonFatal
import ba.sake.basamake.index.{SymbolTable, SymbolDefinition, SymbolUtils, ResolvedFile, ReferenceOccurrence, ScopeStack, LocalScope, OwnerScope, ImportScopeData}

/** Second pass over a parsed Java source AST that emits reference occurrences.
  * Operates against an already-populated `SymbolTable` of workspace globals.
  *
  * No type attribution: a member resolves when the qualifier's type is written
  * down in this file (declared variables, fields, params, method results, `new`,
  * casts). Overloads are not picked; inherited members are searched only in
  * parents this file names.
  */
class JavaReferencesResolver(symbolTable: SymbolTable) extends StrictLogging {

  private var currentPath: os.Path = uninitialized

  /** Entry point from file-system scan: filename + InputStream (parsed as a
    * stream — no intermediate String of the file content). */
  def resolve(name: String, is: InputStream, path: os.Path): ResolvedFile =
    resolveParsed(path)(parseStream(is))

  /** Test-friendly entry point: filename + source string. */
  def resolveFromContent(fileName: String, content: String, path: os.Path): ResolvedFile =
    resolveParsed(path)(parse(content))

  private def resolveParsed(path: os.Path)(parsed: => ParseResult[CompilationUnit]): ResolvedFile =
    try {
      currentPath = path
      val res = parsed
      if (res.getResult.isPresent) resolveInternal(res.getResult.get()).copy(parsed = res.isSuccessful)
      else ResolvedFile.failed
    } catch {
      case NonFatal(e) =>
        // One unhandled node shape must never abort workspace indexing — log
        // and degrade to empty.
        logger.warn(s"Failed to resolve references in ${path}: ${e.getClass.getSimpleName}: ${e.getMessage}")
        ResolvedFile.failed
    }

  private def parse(content: String): ParseResult[CompilationUnit] =
    new JavaParser(JavaParserConfig.raw).parse(content)

  private def parseStream(is: InputStream): ParseResult[CompilationUnit] =
    new JavaParser(JavaParserConfig.raw).parse(is, java.nio.charset.StandardCharsets.UTF_8)

  // ── mutable state ────────────────────────────────────────────

  private val scopeStack = ScopeStack(symbolTable)
  private val occurrences = mutable.ArrayBuffer.empty[ReferenceOccurrence]
  private val locals = mutable.ArrayBuffer.empty[SymbolDefinition]
  private var localIdx: Int = 0
  /** value/method symbol → plausible symbols of its (result) type. */
  private val typesOf = mutable.Map.empty[String, List[String]]
  /** type symbol → its parents, for types declared in this file. */
  private val parentsOf = mutable.Map.empty[String, List[String]]
  /** Enclosing types, innermost first (`this`). */
  private var enclosingTypes: List[String] = Nil
  /** (line, column) of a declaration name in this file → its method symbols. */
  private var methodsByPosition: Map[(Int, Int), List[String]] = Map.empty

  // ── main traversal ───────────────────────────────────────────

  private def resolveInternal(cu: CompilationUnit): ResolvedFile = {
    occurrences.clear()
    locals.clear()
    localIdx = 0
    typesOf.clear()
    parentsOf.clear()
    enclosingTypes = Nil
    methodsByPosition = symbolTable.byPath(currentPath).toList
      .filter(_.symbol.endsWith(")."))
      .groupMap(d => (d.range.startLine, d.range.startCharacter))(_.symbol)

    val pkgOwner = cu.getPackageDeclaration.toScala
      .map(pd => SymbolUtils.packageOwner(pd.getNameAsString.split('.').toList))
      .getOrElse(SymbolUtils.packageOwner(Nil))

    scopeStack.clear()
    // Explicit imports shadow the file's package, which shadows on-demand imports
    val (onDemand, single) = cu.getImports.asScala.toList.partition(_.isAsterisk)
    onDemand.foreach(pushImport)
    scopeStack.push(OwnerScope(pkgOwner))
    single.foreach(pushImport)

    cu.getTypes.asScala.foreach(resolveTypeDecl(_, pkgOwner, isLocal = false))

    ResolvedFile(occurrences.toVector, locals.toVector)
  }

  private def pushImport(imp: ImportDeclaration): Unit = {
    JavaImports.emitRefs(imp, symbolTable, emitRef)
    scopeStack.push(JavaImports.parse(imp, symbolTable))
  }

  /** Dispatch any node. Shapes without own rules recurse, so refs nested in any
    * statement or expression are never lost. */
  private def resolveNode(node: Node): Unit = node match {
    case t: Type                 => resolveTypeRef(t)
    case a: AnnotationExpr       => resolveAnnotationUse(a)
    case ne: NameExpr            => resolveNameExpr(ne)
    case fa: FieldAccessExpr     => resolveFieldAccess(fa)
    case mc: MethodCallExpr      => resolveMethodCall(mc)
    case oc: ObjectCreationExpr  => resolveObjectCreation(oc)
    case mr: MethodReferenceExpr => resolveMethodReference(mr)
    case le: LambdaExpr =>
      scoped {
        le.getParameters.asScala.foreach(bindParam(_, None))
        resolveNode(le.getBody)
      }
    case vde: VariableDeclarationExpr =>
      vde.getAnnotations.asScala.foreach(resolveNode)
      vde.getVariables.asScala.zipWithIndex.foreach { (v, i) => resolveLocalVar(v, isFirst = i == 0) }
    case p: TypePatternExpr =>
      resolveTypeRef(p.getType)
      typesOf(bindLocal(p.getName)) = typeSymbols(p.getType)
    case _: BlockStmt | _: ForStmt | _: TryStmt | _: SwitchEntry =>
      scoped(node.getChildNodes.asScala.toList.foreach(resolveNode))
    case fe: ForEachStmt =>
      resolveNode(fe.getIterable)
      scoped {
        resolveNode(fe.getVariable)
        resolveNode(fe.getBody)
      }
    case cc: CatchClause =>
      scoped {
        bindParam(cc.getParameter, None)
        resolveNode(cc.getBody)
      }
    case s: SwitchStmt => resolveSwitch(s.getSelector, s.getEntries.asScala.toList)
    case s: SwitchExpr => resolveSwitch(s.getSelector, s.getEntries.asScala.toList)
    case lcd: LocalClassDeclarationStmt  => resolveTypeDecl(lcd.getClassDeclaration, "", isLocal = true)
    case lrd: LocalRecordDeclarationStmt => resolveTypeDecl(lrd.getRecordDeclaration, "", isLocal = true)
    case _: ThisExpr | _: SuperExpr => ()
    case other => other.getChildNodes.asScala.toList.foreach(resolveNode)
  }

  // ── emit helpers ─────────────────────────────────────────────

  private def emitRef(range: java.util.Optional[JpRange], symbol: String): Unit =
    if (range.isPresent) occurrences += ReferenceOccurrence(symbol, JavaPositionUtils.toRange(range.get()))

  /** Emit every candidate, or one empty-symbol ref when there is none. */
  private def emitAll(range: java.util.Optional[JpRange], symbols: List[String]): Unit =
    if (symbols.isEmpty) emitRef(range, "") else symbols.foreach(emitRef(range, _))

  // ── scopes and locals ────────────────────────────────────────

  /** Run `body` in a fresh local scope and drop every scope it pushed. */
  private def scoped[T](body: => T): T = {
    val before = scopeStack.size
    scopeStack.push(LocalScope(mutable.Map.empty[String, String]))
    try body
    finally while (scopeStack.size > before) scopeStack.pop()
  }

  private def bindLocal(name: SimpleName, isType: Boolean = false): String = {
    val sym = SymbolUtils.localSymbol(localIdx)
    localIdx += 1
    name.getRange.toScala.foreach { r =>
      locals += SymbolDefinition(sym, name.getIdentifier, isType = false, JavaPositionUtils.toRange(r), currentPath)
    }
    val key = if (isType) ScopeStack.typeKey(name.getIdentifier) else name.getIdentifier
    scopeStack.addLocalBinding(key, sym)
    sym
  }

  private def bindTypeParams(tparams: NodeList[TypeParameter]): Unit = {
    val bound = tparams.asScala.toList.map(tp => tp -> bindLocal(tp.getName, isType = true))
    bound.foreach { (tp, sym) =>
      tp.getTypeBound.asScala.foreach(resolveTypeRef)
      typesOf(sym) = tp.getTypeBound.asScala.toList.flatMap(typeSymbols)
    }
  }

  /** Resolve a param's type and bind its name: as `<method>(p)`, or as a local
    * for lambdas, catch clauses and methods of local classes. */
  private def bindParam(p: Parameter, methodSym: Option[String]): Unit = {
    p.getAnnotations.asScala.foreach(resolveNode)
    resolveTypeRef(p.getType)
    val sym = methodSym match {
      case Some(m) =>
        val s = SymbolUtils.parameterSymbol(m, p.getNameAsString)
        scopeStack.addLocalBinding(p.getNameAsString, s)
        s
      case None => bindLocal(p.getName)
    }
    typesOf(sym) = if (p.isVarArgs) Nil else typeSymbols(p.getType)
  }

  private def resolveLocalVar(v: VariableDeclarator, isFirst: Boolean): Unit = {
    if (isFirst) resolveTypeRef(v.getType) // `int a, b` shares one type node
    typesOf(bindLocal(v.getName)) = variableTypes(v)
    v.getInitializer.toScala.foreach(resolveNode)
  }

  /** The raw language level parses `var` as a class of that name. */
  private def isVar(t: Type): Boolean = t.isVarType || t.asString == "var"

  private def variableTypes(v: VariableDeclarator): List[String] =
    if (isVar(v.getType)) v.getInitializer.toScala.toList.flatMap(ownersOf).filterNot(_.endsWith("/"))
    else typeSymbols(v.getType)

  // ── lookup chain ─────────────────────────────────────────────

  private def lookup(name: String, isType: Boolean, inCallContext: Boolean): Option[String] =
    scopeStack.lookup(name, isType, inCallContext)
      .orElse(if (scopeStack.isImportedFromDep(name, isType)) None else lookupJavaLang(name, isType))
      .orElse(scopeStack.probeEmptyPackage(name, isType))

  /** Implicitly imported names: the static table works without a JDK index, which
    * knows the rest of `java.lang`. */
  private def lookupJavaLang(name: String, isType: Boolean): Option[String] =
    JavaLangSymbols.lookup(name, isType).orElse {
      Option.when(isType)(SymbolUtils.typeSymbol("java/lang/", name)).filter(symbolTable.get(_).isDefined)
    }

  /** A simple name in expression position: a variable, else a type (`Foo.bar()`). */
  private def lookupName(name: String): Option[String] =
    lookup(name, isType = false, inCallContext = false)
      .orElse(lookup(name, isType = true, inCallContext = false))

  /** Symbol of the method/ctor whose name is at `name` — as indexed, so the
    * overload index is right; index 0 when the file is not in the table. */
  private def methodSymbolAt(name: SimpleName, owner: String): String =
    name.getRange.toScala.map(JavaPositionUtils.toRange)
      .flatMap(r => methodsByPosition.getOrElse((r.startLine, r.startCharacter), Nil).headOption)
      .getOrElse(SymbolUtils.methodSymbol(owner, name.getIdentifier, 0))

  /** Transitive parents of `owner` as far as this file names them. */
  private def allParents(owner: String): List[String] = {
    val seen = mutable.LinkedHashSet.empty[String]
    def visit(sym: String): Unit =
      parentsOf.getOrElse(sym, Nil).foreach(p => if (p != owner && seen.add(p)) visit(p))
    visit(owner)
    seen.toList
  }

  private def memberOf(owners: List[String], name: String, inCallContext: Boolean): Option[String] =
    owners.iterator.flatMap(o => o :: allParents(o))
      .flatMap(scopeStack.resolveMemberOf(_, name, inCallContext)).nextOption()

  // ── type declarations ────────────────────────────────────────

  private def resolveTypeDecl(td: TypeDeclaration[?], owner: String, isLocal: Boolean): Unit = {
    val typeSym =
      if (isLocal) bindLocal(td.getName, isType = true) + "#" // never in the table
      else SymbolUtils.typeSymbol(owner, td.getNameAsString)
    td.getAnnotations.asScala.foreach(resolveNode)

    val (tparams, parents) = td match {
      case c: ClassOrInterfaceDeclaration =>
        (c.getTypeParameters, c.getExtendedTypes.asScala.toList ++ c.getImplementedTypes.asScala ++ c.getPermittedTypes.asScala)
      case e: EnumDeclaration   => (new NodeList[TypeParameter](), e.getImplementedTypes.asScala.toList)
      case r: RecordDeclaration => (r.getTypeParameters, r.getImplementedTypes.asScala.toList)
      case _                    => (new NodeList[TypeParameter](), Nil)
    }
    val permitted = td match {
      case c: ClassOrInterfaceDeclaration => c.getPermittedTypes.asScala.toList
      case _                              => Nil
    }

    scoped {
      bindTypeParams(tparams)
      parents.foreach(resolveTypeRef)
      parentsOf(typeSym) = parents.filterNot(p => permitted.exists(_ eq p)).flatMap(typeSymbols).distinct

      withTypeBody(typeSym, td.getMembers.asScala.toList, isLocal) {
        if (!isLocal) scopeStack.addLocalBinding(td.getNameAsString, typeSym)
        td match {
          case r: RecordDeclaration =>
            // a component is readable by name inside the record
            r.getParameters.asScala.foreach { p =>
              p.getAnnotations.asScala.foreach(resolveNode)
              resolveTypeRef(p.getType)
              val sym =
                if (isLocal) bindLocal(p.getName)
                else {
                  val accessor = SymbolUtils.methodSymbol(typeSym, p.getNameAsString, 0)
                  scopeStack.addLocalBinding(p.getNameAsString, accessor)
                  accessor
                }
              typesOf(sym) = typeSymbols(p.getType)
            }
          case e: EnumDeclaration =>
            e.getEntries.asScala.foreach { en =>
              en.getAnnotations.asScala.foreach(resolveNode)
              typesOf(SymbolUtils.termSymbol(typeSym, en.getNameAsString)) = List(typeSym)
              en.getArguments.asScala.foreach(resolveNode)
              if (!en.getClassBody.isEmpty) resolveAnonymousBody(List(typeSym), en.getClassBody.asScala.toList)
            }
          case _ => ()
        }
      }
    }
  }

  /** Push the scopes of a type body, run `header`, then resolve the members. */
  private def withTypeBody(typeSym: String, members: List[BodyDeclaration[?]], isLocal: Boolean)(header: => Unit): Unit = scoped {
    val outerTypes = enclosingTypes
    enclosingTypes = typeSym :: outerTypes
    allParents(typeSym).reverse.foreach(p => scopeStack.push(OwnerScope(p)))
    scopeStack.push(OwnerScope(typeSym))
    scopeStack.push(LocalScope(mutable.Map.empty[String, String]))
    // members may be used above their declaration
    members.foreach {
      case fd: FieldDeclaration =>
        fd.getVariables.asScala.foreach { v =>
          val sym = if (isLocal) bindLocal(v.getName) else SymbolUtils.termSymbol(typeSym, v.getNameAsString)
          typesOf(sym) = variableTypes(v)
        }
      case md: MethodDeclaration =>
        val sym = if (isLocal) bindLocal(md.getName) else methodSymbolAt(md.getName, typeSym)
        typesOf(sym) = typeSymbols(md.getType)
      case _ => ()
    }
    header
    members.foreach(resolveMember(_, typeSym, isLocal))
    enclosingTypes = outerTypes
  }

  private def resolveAnonymousBody(parents: List[String], members: List[BodyDeclaration[?]]): Unit = {
    val sym = s"anon$localIdx#" // never in the table
    parentsOf(sym) = parents
    withTypeBody(sym, members, isLocal = true)(())
  }

  private def resolveMember(m: BodyDeclaration[?], owner: String, isLocal: Boolean): Unit = {
    m match {
      case td: TypeDeclaration[?] => () // annotations handled there
      case _                      => m.getAnnotations.asScala.foreach(resolveNode)
    }
    m match {
      case md: MethodDeclaration =>
        resolveCallable(md, Option.when(!isLocal)(methodSymbolAt(md.getName, owner))) {
          resolveTypeRef(md.getType)
          md.getBody.toScala.foreach(resolveNode)
        }
      case cd: ConstructorDeclaration =>
        resolveCallable(cd, Option.when(!isLocal)(methodSymbolAt(cd.getName, owner)))(resolveNode(cd.getBody))
      case ccd: CompactConstructorDeclaration => resolveNode(ccd.getBody)
      case fd: FieldDeclaration =>
        fd.getVariables.asScala.headOption.foreach(v => resolveTypeRef(v.getType))
        fd.getVariables.asScala.foreach(_.getInitializer.toScala.foreach(resolveNode))
      case amd: AnnotationMemberDeclaration =>
        resolveTypeRef(amd.getType)
        amd.getDefaultValue.toScala.foreach(resolveNode)
      case td: TypeDeclaration[?]    => resolveTypeDecl(td, owner, isLocal)
      case init: InitializerDeclaration => resolveNode(init.getBody)
      case _ => ()
    }
  }

  private def resolveCallable(cd: CallableDeclaration[?], methodSym: Option[String])(body: => Unit): Unit = scoped {
    bindTypeParams(cd.getTypeParameters)
    cd.getParameters.asScala.foreach(bindParam(_, methodSym))
    cd.getThrownExceptions.asScala.foreach(resolveTypeRef)
    body
  }

  // ── statements ───────────────────────────────────────────────

  private def resolveSwitch(selector: Expression, entries: List[SwitchEntry]): Unit = {
    resolveNode(selector)
    val selectorTypes = ownersOf(selector)
    entries.foreach { entry =>
      scoped {
        entry.getLabels.asScala.foreach {
          // enum constants are written unqualified
          case ne: NameExpr =>
            memberOf(selectorTypes, ne.getNameAsString, inCallContext = false) match {
              case Some(sym) => emitRef(ne.getName.getRange, sym)
              case None      => resolveNode(ne)
            }
          case other => resolveNode(other)
        }
        entry.getGuard.toScala.foreach(resolveNode)
        entry.getStatements.asScala.foreach(resolveNode)
      }
    }
  }

  // ── expressions ──────────────────────────────────────────────

  private def resolveNameExpr(ne: NameExpr): Unit = {
    val name = ne.getNameAsString
    val syms = lookupName(name).toList match {
      // `Foo.bar()` on an imported dep class
      case Nil if name.headOption.exists(_.isUpper) => scopeStack.lookupCandidates(name, isType = true)
      case Nil => scopeStack.lookupCandidates(name, isType = false)
      case found => found
    }
    emitAll(ne.getName.getRange, syms)
  }

  private def resolveFieldAccess(fa: FieldAccessExpr): Unit = {
    resolveNode(fa.getScope)
    emitAll(fa.getName.getRange, fieldSymbols(fa))
  }

  /** Field, nested type or package-qualified type named by `fa`. */
  private def fieldSymbols(fa: FieldAccessExpr): List[String] = {
    val name = fa.getNameAsString
    val owners = ownersOf(fa.getScope)
    memberOf(owners, name, inCallContext = false).orElse(knownType(owners, name)) match {
      case Some(sym) => List(sym)
      case None =>
        owners.filter(isUnknownOwner).flatMap { o =>
          if (!o.endsWith("/")) List(SymbolUtils.termSymbol(o, name), SymbolUtils.typeSymbol(o, name))
          else if (name.head.isUpper) List(SymbolUtils.typeSymbol(o, name))
          else Nil
        }
    }
  }

  private def resolveMethodCall(mc: MethodCallExpr): Unit = {
    mc.getScope.toScala.foreach(resolveNode)
    mc.getTypeArguments.toScala.foreach(_.asScala.foreach(resolveTypeRef))
    emitAll(mc.getName.getRange, calledSymbols(mc))
    mc.getArguments.asScala.foreach(resolveNode)
  }

  private def calledSymbols(mc: MethodCallExpr): List[String] = {
    val name = mc.getNameAsString
    mc.getScope.toScala match {
      case Some(scope) => methodSymbols(ownersOf(scope), name)
      case None =>
        lookup(name, isType = false, inCallContext = true) match {
          case Some(sym) => List(sym)
          case None =>
            // statically imported from, or inherited from, a dep class
            val imported = scopeStack.lookupCandidates(name, isType = false)
              // a workspace class without such a member: nothing to verify later
              .filter(s => isUnknownOwner(s.substring(0, s.lastIndexOf('#') + 1)))
              .map(s => if (s.endsWith(").")) s else s.stripSuffix(".") + "().")
            if (imported.nonEmpty) imported
            else methodCandidates(enclosingTypes.flatMap(allParents), name)
        }
    }
  }

  private def methodSymbols(owners: List[String], name: String): List[String] =
    memberOf(owners, name, inCallContext = true) match {
      case Some(sym) => List(sym)
      case None      => methodCandidates(owners.flatMap(o => o :: allParents(o)), name)
    }

  /** Members of types outside the workspace, verified at request time. */
  private def methodCandidates(owners: List[String], name: String): List[String] =
    owners.filter(o => !o.endsWith("/") && isUnknownOwner(o)).map(SymbolUtils.methodSymbol(_, name, 0)).distinct

  private def isUnknownOwner(owner: String): Boolean =
    owner.contains("/") && symbolTable.get(owner).isEmpty && !symbolTable.hasPackage(owner)

  private def resolveMethodReference(mr: MethodReferenceExpr): Unit = {
    resolveNode(mr.getScope)
    val name = mr.getIdentifier
    if (name != "new" && name.nonEmpty) {
      // javaparser has no node for the identifier; it always ends the expression
      val range = mr.getRange.map[JpRange](r => new JpRange(r.end.withColumn(r.end.column - name.length + 1), r.end))
      emitAll(range, methodSymbols(ownersOf(mr.getScope), name))
    }
  }

  private def resolveObjectCreation(oc: ObjectCreationExpr): Unit = {
    oc.getScope.toScala.foreach(resolveNode)
    val tpe = oc.getType
    resolveTypeRef(tpe)
    typeSymbols(tpe).foreach { owner =>
      ScopeStack.findMethodOverload(owner, "<init>", symbolTable).foreach(emitRef(tpe.getName.getRange, _))
    }
    oc.getArguments.asScala.foreach(resolveNode)
    oc.getAnonymousClassBody.toScala.foreach(b => resolveAnonymousBody(typeSymbols(tpe), b.asScala.toList))
  }

  private def resolveAnnotationUse(a: AnnotationExpr): Unit = {
    val id = a.getName.getIdentifier
    val owners = a.getName.getQualifier.toScala.toList.map(q => SymbolUtils.packageOwner(q.asString.split('.').toList))
    val syms =
      if (owners.nonEmpty) owners.map(SymbolUtils.typeSymbol(_, id))
      else simpleTypeSymbols(id)
    val range = a.getName.getRange.map[JpRange](r => new JpRange(r.end.withColumn(r.end.column - id.length + 1), r.end))
    emitAll(range, syms)
    a match {
      case n: NormalAnnotationExpr =>
        n.getPairs.asScala.foreach { p =>
          emitAll(p.getName.getRange, methodSymbols(syms, p.getNameAsString))
          resolveNode(p.getValue)
        }
      case s: SingleMemberAnnotationExpr => resolveNode(s.getMemberValue)
      case _ => ()
    }
  }

  // ── owners: where the members of an expression live ──────────

  private def ownersOf(e: Expression): List[String] = e match {
    case te: TypeExpr => typeSymbols(te.getType)
    case ne: NameExpr =>
      val name = ne.getNameAsString
      lookupName(name) match {
        case Some(sym) => valueOwners(sym)
        case None =>
          val imported = scopeStack.lookupCandidates(name, isType = true).filter(_.endsWith("#"))
          if (imported.nonEmpty) imported
          else if (name.headOption.exists(_.isLower)) List(SymbolUtils.packageOwner(List(name)))
          else Nil
      }
    case fa: FieldAccessExpr =>
      fieldSymbols(fa) match {
        case List(sym) => valueOwners(sym)
        case Nil =>
          ownersOf(fa.getScope).filter(_.endsWith("/")).map(o => s"$o${fa.getNameAsString}/")
        case candidates => candidates.filter(_.endsWith("#"))
      }
    case mc: MethodCallExpr     => calledSymbols(mc).flatMap(typesOf.getOrElse(_, Nil)).distinct
    case oc: ObjectCreationExpr => typeSymbols(oc.getType)
    case c: CastExpr            => typeSymbols(c.getType)
    case p: EnclosedExpr        => ownersOf(p.getInner)
    case _: StringLiteralExpr | _: TextBlockLiteralExpr => List("java/lang/String#")
    case _: ClassExpr           => List("java/lang/Class#")
    case t: ThisExpr =>
      val named = t.getTypeName.toScala.map(_.getIdentifier)
      enclosingTypes.find(o => named.forall(_ == SymbolUtils.shortNameOf(o))).toList
    case _: SuperExpr => enclosingTypes.headOption.toList.flatMap(allParents)
    case _ => Nil
  }

  /** The declared type of a variable/method, or the type symbol itself. A type
    * variable stands for its bounds. */
  private def valueOwners(sym: String): List[String] =
    if (sym.endsWith("#")) List(sym)
    else typesOf.getOrElse(sym, Nil).flatMap { t =>
      if (SymbolUtils.isLocalSymbol(t)) typesOf.getOrElse(t, Nil) else List(t)
    }

  // ── type references ──────────────────────────────────────────

  private def resolveTypeRef(t: Type): Unit = t match {
    case _ if isVar(t) => ()
    case cit: ClassOrInterfaceType =>
      cit.getAnnotations.asScala.foreach(resolveNode)
      cit.getScope.toScala.foreach { qual =>
        // `java.util.List`: package segments have no definition
        if (typeSymbols(qual).nonEmpty) resolveTypeRef(qual)
      }
      emitAll(cit.getName.getRange, typeSymbols(cit))
      cit.getTypeArguments.toScala.foreach(_.asScala.foreach(resolveTypeRef))
    case other => other.getChildNodes.asScala.toList.foreach(resolveNode) // arrays, wildcards, unions, …
  }

  /** Plausible symbols of a written type; just one when it is known. */
  private def typeSymbols(t: Type): List[String] = t match {
    case _ if isVar(t) => Nil
    case cit: ClassOrInterfaceType =>
      val name = cit.getNameAsString
      cit.getScope.toScala match {
        case None => simpleTypeSymbols(name)
        case Some(qual) =>
          val owners = typeSymbols(qual)
          if (owners.isEmpty) List(SymbolUtils.typeSymbol(packageOf(qual), name)).filter(_ => name.head.isUpper)
          else knownType(owners, name).map(List(_)).getOrElse(owners.filter(isUnknownOwner).map(SymbolUtils.typeSymbol(_, name)))
      }
    case _ => Nil
  }

  private def simpleTypeSymbols(name: String): List[String] =
    lookup(name, isType = true, inCallContext = false) match {
      case Some(sym) => List(sym)
      case None      => scopeStack.lookupCandidates(name, isType = true).filter(_.endsWith("#"))
    }

  private def knownType(owners: List[String], name: String): Option[String] =
    owners.iterator.flatMap(o => o :: allParents(o)).map(SymbolUtils.typeSymbol(_, name))
      .find(symbolTable.get(_).isDefined)

  private def packageOf(qual: ClassOrInterfaceType): String =
    SymbolUtils.packageOwner(qual.getNameWithScope.split('.').toList)
}
