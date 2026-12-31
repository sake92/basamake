package ba.sake.basamake.index.scalasrc

import scala.meta.*
import scala.meta.dialects.{Scala213, Scala3Future, Sbt1}
import scala.meta.inputs.Input
import scala.reflect.NameTransformer
import ba.sake.basamake.index.SymbolUtils

/** Scala-family file styles that share the parser/extractor/resolver pipeline.
  * `Script` is a scala-cli `.sc` file: bare top-level terms, like `Sbt`, but the
  * compiler puts everything (classes too) inside one wrapper class. */
enum ScalaFileStyle {
  case Scala, Sbt, Script
}

object ScalaFileStyle {

  /** Derive the style from the file name (extension-based — LSP `languageId`
    * cannot distinguish `.sbt` from `.scala`, the VS Code extension registers
    * both under `scala`). */
  def fromFileName(fileName: String): ScalaFileStyle =
    if fileName.endsWith(".sbt") then Sbt
    else if fileName.endsWith(".sc") then Script
    else Scala
}

/** Shared parse cascade + wrapper computation for Scala-family files.
  *
  * Cascade (all styles start with a top-level-enabled Scala 3 dialect; `Sbt` and
  * `Script` also allow bare top-level terms, since `.sbt` settings like
  * `ThisBuild / version := "1.0"` and script statements are expressions):
  *   1. Scala 3 + top-level statements — in scalameta 4.17.2 the Scala 3 chain
  *      (Scala30 → Scala3Future) already enables `allowToplevelStatements`, so
  *      `withAllowToplevelStatements(true)` is an explicit no-op guard; the
  *      behavior-changing flag is `withAllowToplevelTerms(true)`
  *      (Sbt and Script).
  *   2. `Sbt` style only: `Sbt1` — catches Scala-2-only syntax the Scala 3 parser
  *      rejects, e.g. do-while loops (legal in `.sbt`).
  *   3. `Scala213` — final fallback for all styles (with bare terms for `Script`).
  *
  * Wrapper symbols: `.scala` files keep the compiler convention `<file>$package.`;
  * `.sbt` files use a stable object named after the file (`build.sbt` → `build`),
  * mirroring sbt's user-facing model (sbt's real compiled modules are content-hash
  * named, so matching them is impossible). `.sc` files: see `rootOwner`. */
object ScalaParseUtils {

  /** Test-friendly entry point: filename + source string. */
  def parseSource(fileName: String, content: String): Either[String, Source] =
    parseInput(fileName, Input.String(content))

  /** Production entry point: filename + raw InputStream (disk file, zip entry).
    * scalameta reads the stream itself (`Input.Stream`), so basamake never
    * materializes the file content as a String. */
  def parseSourceStream(fileName: String, is: java.io.InputStream): Either[String, Source] =
    parseInput(fileName, Input.Stream(is, java.nio.charset.StandardCharsets.UTF_8))

  private def parseInput(fileName: String, input: Input): Either[String, Source] = {
    val style = ScalaFileStyle.fromFileName(fileName)
    val sbtLike = style == ScalaFileStyle.Sbt
    val step1 =
      if sbtLike || style == ScalaFileStyle.Script then Scala3Future.withAllowToplevelStatements(true).withAllowToplevelTerms(true)
      else Scala3Future.withAllowToplevelStatements(true)
    val step1Result = { given Dialect = step1; input.parse[Source] }
    step1Result match {
      case Parsed.Success(source) => Right(source)
      case Parsed.Error(_, msg1, _) =>
        if (sbtLike) {
          val sbt1Result = { given Dialect = Sbt1; input.parse[Source] }
          sbt1Result match {
            case Parsed.Success(source) => Right(source)
            case Parsed.Error(_, msg2, _) =>
              val scala2Result = { given Dialect = Scala213; input.parse[Source] }
              scala2Result match {
                case Parsed.Success(source) => Right(source)
                case Parsed.Error(_, msg3, _) => Left(s"""scala3: "$msg1"; sbt1: "$msg2"; scala2: "$msg3";""")
              }
          }
        } else {
          val scala2 =
            if style == ScalaFileStyle.Script then Scala213.withAllowToplevelStatements(true).withAllowToplevelTerms(true)
            else Scala213
          val scala2Result = { given Dialect = scala2; input.parse[Source] }
          scala2Result match {
            case Parsed.Success(source) => Right(source)
            case Parsed.Error(_, msg2, _) => Left(s"""scala3: "$msg1"; scala2: "$msg2";""")
          }
        }
    }
  }

  /** Top-level wrapper symbol: `X$package.` for `.scala` (compiler convention),
    * `<baseName>.` for `.sbt` (build-object convention). Honors a package owner
    * if the file declares one. */
  def computeWrapper(fileName: String, pkgOwner: String): Option[String] =
    ScalaFileStyle.fromFileName(fileName) match {
      case ScalaFileStyle.Scala =>
        if (fileName == "package.scala") Some(SymbolUtils.termSymbol(pkgOwner, "package$package"))
        else {
          val baseName = fileName.stripSuffix(".scala")
          Some(SymbolUtils.termSymbol(pkgOwner, s"${baseName}$$package"))
        }
      case ScalaFileStyle.Sbt =>
        val baseName = fileName.stripSuffix(".sbt")
        if (baseName.isEmpty) None else Some(SymbolUtils.termSymbol(pkgOwner, baseName))
      case ScalaFileStyle.Script => None // `rootOwner` already owns every statement
    }

  /** Whether scala-cli runs the script `path` through `className`: `a-b/my-script.sc` is
    * `a$minusb.my$minusscript_sc`. How many folders are in the package depends on the build root. */
  def isScriptMainClass(path: os.Path, className: String): Boolean =
    path.ext == "sc" && {
      val segments = className.split('.').toList.map(NameTransformer.decode)
      path.segments.toList.endsWith(segments.init :+ s"${segments.last.stripSuffix("_sc")}.sc") && segments.last.endsWith("_sc")
    }

  /** Owner of a file's outermost statements: the empty package, or for a script
    * the class scala-cli wraps it in (`my-script.sc` → `my$minusscript$_#`).
    *
    * The wrapper's package comes from the script's folder relative to the build
    * root, and it can be an object, so the owner is read from `knownSymbols` (the
    * script's compiled symbols) when they have it. */
  def rootOwner(fileName: String, knownSymbols: => Iterable[String]): String = {
    if (ScalaFileStyle.fromFileName(fileName) != ScalaFileStyle.Script) return "_empty_/"
    val wrapper = SymbolUtils.escapedName(NameTransformer.encode(fileName.stripSuffix(".sc")) + "$_")
    knownSymbols.iterator.flatMap { symbol =>
      val end = SymbolUtils.ownerPrefix(symbol).fold(0)(_.length) + wrapper.length
      Option.when(symbol.startsWith(wrapper, end - wrapper.length) && symbol.length > end && "#.".contains(symbol(end)))(symbol.take(end + 1))
    }.nextOption().getOrElse(s"_empty_/$wrapper#")
  }
}
