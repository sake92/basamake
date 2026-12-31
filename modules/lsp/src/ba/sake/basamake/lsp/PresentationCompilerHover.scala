package ba.sake.basamake.lsp

import java.net.{URI, URL, URLClassLoader}
import java.util.ServiceLoader
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.chaining.*
import com.typesafe.scalalogging.StrictLogging
import coursierapi.{Dependency, Fetch}
import org.eclipse.lsp4j.{CompletionList, Hover, SignatureHelp, TextEdit}
import scala.meta.pc.{CancelToken, OffsetParams, PresentationCompiler, SymbolSearch}
import ba.sake.basamake.bsp.ScalaPresentationTarget
import PresentationCompilerHover.*

/** Resolves target-matched Scala presentation compilers behind the stable mtags
  * interface. Each compiler runs in its own classloader so Scala compiler
  * internals never leak into the language server's classpath. */
private[lsp] final class PresentationCompilerHover(
    workspaceRoot: os.Path,
    symbolSearchFactory: (ScalaPresentationTarget, ClassLoader) => SymbolSearch = (_, _) => PresentationCompilerHover.EmptySymbolSearch
) extends StrictLogging {
  private val compilers = new ConcurrentHashMap[CompilerKey, LoadedCompiler]()
  /** Scala versions whose compiler is known to be downloaded */
  private val downloaded = ConcurrentHashMap.newKeySet[String]()
  /** target id → why its last request failed */
  private val failures = new ConcurrentHashMap[String, String]()

  def hover(
      target: ScalaPresentationTarget,
      uri: URI,
      text: String,
      line: Int,
      character: Int
  ): Option[Hover] = {
    offsetAt(text, line, character).flatMap { offset =>
      try {
        compilerFor(target).presentationCompiler
          .hover(new SourceOffsetParams(uri, text, offset))
          .get(5, TimeUnit.SECONDS)
          .toScala
          .map(_.toLsp)
          .tap(_ => failures.remove(target.id))
      } catch {
        case e: Throwable =>
          failures.put(target.id, s"hover failed: ${describe(e)}")
          logger.debug(s"Presentation hover failed for ${target.id} (Scala ${target.scalaVersion})", e)
          None
      }
    }
  }

  def complete(
      target: ScalaPresentationTarget,
      uri: URI,
      text: String,
      line: Int,
      character: Int
  ): Option[CompletionList] = {
    offsetAt(text, line, character).flatMap { offset =>
      try {
        Option(compilerFor(target).presentationCompiler
          .complete(new SourceOffsetParams(uri, text, offset))
          .get(5, TimeUnit.SECONDS))
          .tap(_ => failures.remove(target.id))
      } catch {
        case e: Throwable =>
          failures.put(target.id, s"completion failed: ${describe(e)}")
          logger.debug(s"Presentation completion failed for ${target.id} (Scala ${target.scalaVersion})", e)
          None
      }
    }
  }

  /** Parameters of the call around the cursor; None outside of calls. */
  def signatureHelp(
      target: ScalaPresentationTarget,
      uri: URI,
      text: String,
      line: Int,
      character: Int
  ): Option[SignatureHelp] = {
    offsetAt(text, line, character).flatMap { offset =>
      try {
        Option(compilerFor(target).presentationCompiler
          .signatureHelp(new SourceOffsetParams(uri, text, offset))
          .get(5, TimeUnit.SECONDS))
          .tap(_ => failures.remove(target.id))
          .filterNot(_.getSignatures.isEmpty)
      } catch {
        case e: Throwable =>
          failures.put(target.id, s"signature help failed: ${describe(e)}")
          logger.debug(s"Presentation signature help failed for ${target.id} (Scala ${target.scalaVersion})", e)
          None
      }
    }
  }

  /** Adds the members that the class at the position has to implement; Nil when it has none. */
  def implementMembers(target: ScalaPresentationTarget, uri: URI, text: String, line: Int, character: Int): List[TextEdit] =
    edits(target, uri, text, line, character)(_.implementAbstractMembers(_))

  /** Writes down the type of the definition whose name is at the position. */
  def insertInferredType(target: ScalaPresentationTarget, uri: URI, text: String, line: Int, character: Int): List[TextEdit] =
    edits(target, uri, text, line, character)(_.insertInferredType(_))

  private def edits(target: ScalaPresentationTarget, uri: URI, text: String, line: Int, character: Int)(
      request: (PresentationCompiler, OffsetParams) => CompletableFuture[java.util.List[TextEdit]]
  ): List[TextEdit] = {
    offsetAt(text, line, character).toList.flatMap { offset =>
      try {
        request(compilerFor(target).presentationCompiler, new SourceOffsetParams(uri, text, offset))
          // longer than for hover: starting the compiler on a busy machine can take over 5s, and
          // the action would be missing without a hint why
          .get(15, TimeUnit.SECONDS).asScala.toList
      } catch {
        case e: Throwable =>
          logger.debug(s"Presentation edits failed for ${target.id} (Scala ${target.scalaVersion})", e)
          Nil
      }
    }
  }

  /** Why hover, completion and the like do not work for the target; None when they should.
    * Downloads the compiler if it is not there yet, but does not start it. */
  def problemOf(target: ScalaPresentationTarget): Option[String] =
    Option(failures.get(target.id)).orElse {
      try {
        if (!downloaded.contains(target.scalaVersion)) {
          resolve(target)
          downloaded.add(target.scalaVersion)
        }
        None
      } catch {
        case e: Exception => Some(s"no compiler for Scala ${target.scalaVersion}: ${describe(e)}")
      }
    }

  private def describe(e: Throwable): String = {
    val cause = e match {
      case wrapped: java.util.concurrent.ExecutionException if wrapped.getCause != null => wrapped.getCause
      case _                                                                            => e
    }
    cause match {
      case _: java.util.concurrent.TimeoutException => "no answer in time"
      case _ => Option(cause.getMessage).flatMap(_.linesIterator.find(!_.isBlank)).getOrElse(cause.getClass.getSimpleName)
    }
  }

  def shutdown(): Unit = {
    compilers.values().asScala.foreach(_.close())
    compilers.clear()
  }

  private def compilerFor(target: ScalaPresentationTarget): LoadedCompiler = {
    val key = CompilerKey(target)
    val loaded = compilers.computeIfAbsent(key, _ => newCompiler(target))
    // after a change of the build, the module's previous compiler is of no use
    compilers.keySet().asScala.toList.filter(k => k.id == key.id && k != key)
      .foreach(k => Option(compilers.remove(k)).foreach(_.close()))
    loaded.restartIfOutdated()
    loaded
  }

  private def newCompiler(target: ScalaPresentationTarget): LoadedCompiler = {
    val loader = new PresentationCompilerClassLoader(resolve(target), getClass.getClassLoader)
    try {
      val compiler = withContextClassLoader(loader) {
        target.scalaVersion match {
          case version if version.startsWith("2.") =>
            ServiceLoader.load(classOf[PresentationCompiler], loader).iterator().asScala.nextOption
              .getOrElse(throw new IllegalStateException(s"mtags did not provide a Scala 2 presentation compiler for $version"))
          case _ =>
            Class.forName("dotty.tools.pc.ScalaPresentationCompiler", true, loader)
              .getConstructor()
              .newInstance()
              .asInstanceOf[PresentationCompiler]
        }
      }
      val symbolSearch = symbolSearchFactory(target, loader)
      LoadedCompiler(
        compiler.newInstance(target.id, target.classpath.map(_.toNIO).asJava, target.options.asJava)
          .withWorkspace(workspaceRoot.toNIO)
          .withSearch(symbolSearch),
        loader,
        target.classpath
      )
    } catch {
      case e: Throwable =>
        loader.close()
        throw e
    }
  }

  private def resolve(target: ScalaPresentationTarget): Array[URL] = {
    val dependency = if (target.scalaVersion.startsWith("2.")) {
      // mtags is full-cross-published because it links Scala compiler internals.
      Dependency.of("org.scalameta", s"mtags_${target.scalaVersion}", MtagsVersion)
    } else {
      Dependency.of("org.scala-lang", "scala3-presentation-compiler_3", target.scalaVersion)
    }
    Fetch.create().addDependencies(dependency).fetch().asScala.map(_.toURI.toURL).toArray
  }

  private def withContextClassLoader[A](loader: ClassLoader)(body: => A): A = {
    val thread = Thread.currentThread()
    val previous = thread.getContextClassLoader
    try {
      thread.setContextClassLoader(loader)
      body
    } finally thread.setContextClassLoader(previous)
  }

  private def offsetAt(text: String, line: Int, character: Int): Option[Int] = {
    if (line < 0 || character < 0) return None
    var offset = 0
    var currentLine = 0
    while (currentLine < line) {
      val newline = text.indexOf('\n', offset)
      if (newline < 0) return None
      offset = newline + 1
      currentLine += 1
    }
    val lineEnd = text.indexOf('\n', offset) match {
      case -1 => text.length
      case end => end
    }
    val requested = offset + character
    if (requested <= lineEnd) Some(requested) else None
  }

  private final class SourceOffsetParams(val uri: URI, val text: String, val offset: Int) extends OffsetParams {
    override def token(): CancelToken = NeverCancelled
  }

  private object NeverCancelled extends CancelToken {
    override def checkCanceled(): Unit = ()
    override def onCancel(): java.util.concurrent.CompletionStage[java.lang.Boolean] =
      new CompletableFuture[java.lang.Boolean]()
  }
}

private object PresentationCompilerHover {
  private val MtagsVersion = "1.6.2"

  private object EmptySymbolSearch extends SymbolSearch {
    override def documentation(symbol: String, parents: scala.meta.pc.ParentSymbols): java.util.Optional[scala.meta.pc.SymbolDocumentation] =
      java.util.Optional.empty()
    override def definition(symbol: String, source: URI): java.util.List[org.eclipse.lsp4j.Location] = java.util.List.of()
    override def definitionSourceToplevels(symbol: String, source: URI): java.util.List[String] = java.util.List.of()
    override def search(query: String, buildTarget: String, visitor: scala.meta.pc.SymbolSearchVisitor): SymbolSearch.Result =
      SymbolSearch.Result.COMPLETE
    override def searchMethods(query: String, buildTarget: String, visitor: scala.meta.pc.SymbolSearchVisitor): SymbolSearch.Result =
      SymbolSearch.Result.COMPLETE
  }

  private final case class CompilerKey(
      id: String,
      scalaVersion: String,
      classpath: List[os.Path],
      options: List[String],
      dependencySources: List[os.Path]
  )

  private object CompilerKey {
    def apply(target: ScalaPresentationTarget): CompilerKey =
      CompilerKey(target.id, target.scalaVersion, target.classpath, target.options, target.dependencySources)
  }

  private final class LoadedCompiler(
      val presentationCompiler: PresentationCompiler,
      classLoader: URLClassLoader,
      classpath: List[os.Path]
  ) {
    private val lock = new java.util.concurrent.locks.ReentrantLock()
    private var classes = ClasspathStamp(classpath)
    private var nextCheck = System.nanoTime()

    /** A compiler never looks again at packages and classes it has read, so without a restart it misses
      * what was compiled since, such as generated sources and macros. The files are checked, instead of
      * waiting for the end of a compile, because other tools compile too, and modules depend on each other. */
    def restartIfOutdated(): Unit = {
      lock.lock()
      try {
        val start = System.nanoTime()
        if (start - nextCheck >= 0) {
          val current = ClasspathStamp(classpath)
          if (current != classes) {
            classes = current
            presentationCompiler.restart()
          }
          val end = System.nanoTime()
          // at most 5% of the time in a project with many classes
          nextCheck = end + math.max(TimeUnit.MILLISECONDS.toNanos(500), 20 * (end - start))
        }
      } finally lock.unlock()
    }

    def close(): Unit = {
      try presentationCompiler.shutdown()
      finally classLoader.close()
    }
  }

  /** Parent-first only for values which cross the server/compiler boundary. */
  private final class PresentationCompilerClassLoader(urls: Array[URL], parent: ClassLoader)
      extends URLClassLoader(urls, parent) {
    override def loadClass(name: String, resolve: Boolean): Class[?] = {
      if (isShared(name)) return super.loadClass(name, resolve)
      getClassLoadingLock(name).synchronized {
        val loaded = findLoadedClass(name)
        val clazz = if (loaded != null) loaded else {
          try findClass(name)
          catch { case _: ClassNotFoundException => super.loadClass(name, false) }
        }
        if (resolve) resolveClass(clazz)
        clazz
      }
    }

    private def isShared(name: String): Boolean =
      name.startsWith("java.") ||
        name.startsWith("javax.") ||
        name.startsWith("scala.meta.pc.") ||
        name.startsWith("org.eclipse.lsp4j.") ||
        name.startsWith("org.slf4j.")
  }
}
