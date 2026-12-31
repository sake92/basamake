package ba.sake.basamake.lsp

import java.io.{File, OutputStreamWriter, PrintWriter}
import java.nio.file.Path
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal
import com.typesafe.scalalogging.StrictLogging
import org.scalafmt.dynamic.{ScalafmtDynamic, ScalafmtDynamicError}
import org.scalafmt.interfaces.*

/** Formats with the scalafmt version and rules of the workspace's `.scalafmt.conf`.
  * scalafmt-dynamic loads that version in a classloader of its own.
  *
  * @param showError called for problems with the configuration or the download, not for
  *   ones in the formatted code: the compiler reports those already
  * @param whileLoading wraps loading a scalafmt version, which may download it */
private[lsp] final class ScalafmtFormatter(
    workspaceRoot: os.Path,
    showError: String => Unit,
    whileLoading: String => (() => java.lang.Iterable[File]) => java.lang.Iterable[File]
) extends StrictLogging {

  private val config = workspaceRoot / ".scalafmt.conf"
  /** Coursier through its shaded interface, as for the presentation compilers. */
  private val downloaders: RepositoryPackageDownloaderFactory = (_, _) =>
    (_, scalafmtVersion, _, dependencies) =>
      whileLoading(scalafmtVersion) { () =>
        coursierapi.Fetch.create()
          .addDependencies(dependencies.asScala.toSeq.map(d => coursierapi.Dependency.of(d.group, d.artifact, d.version))*)
          .fetch()
      }

  @volatile private var scalafmt = create()
  @volatile private var lastError: Option[String] = None

  /** None when there is nothing to do: no configuration, an excluded file, or an error. */
  def format(path: os.Path, code: String): Option[String] =
    if (!isFormattable(path)) None
    else session() match {
      case Right(session) =>
        lastError = None
        val result = session.formatOrError(path.toNIO, code)
        if (result.exception != null) logger.info(s"Not formatted: $path: ${result.exception.getMessage}, ${result.exception.getCause}")
        Option(result.value)
      case Left(message) =>
        logger.warn(message)
        // format on save would repeat it all the time
        if (!lastError.contains(message)) showError(message)
        lastError = Some(message)
        None
    }

  /** Loads scalafmt ahead of the first [[format]], for which an editor may not wait long enough. */
  def warmUp(path: os.Path): Unit =
    if (isFormattable(path)) session().left.foreach(message => logger.info(s"scalafmt is not ready: $message"))

  def close(): Unit = scalafmt.clear()

  /** Not for library sources, which are outside of the workspace. */
  private def isFormattable(path: os.Path): Boolean =
    (path.ext == "scala" || path.ext == "sbt" || path.ext == "sc") && path.startsWith(workspaceRoot) && os.isFile(config)

  /** Cached until the configuration changes. */
  private def session(): Either[String, ScalafmtSession] = {
    val current = scalafmt
    try Right(current.createSession(config.toNIO))
    catch {
      case _: ScalafmtDynamicError.ConfigMissingVersion =>
        Left("Cannot format: .scalafmt.conf has no version. Add a line such as: version = \"" + ScalafmtFormatter.SuggestedVersion + "\"")
      case NonFatal(e) =>
        // it remembers a failed download, for example while offline
        if (e.isInstanceOf[ScalafmtDynamicError.CannotDownload]) synchronized { if (scalafmt eq current) scalafmt = create() }
        val causes = Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).flatMap(c => Option(c.getMessage)).toList
        // the innermost says what is wrong, sometimes in many lines
        val details = (causes.headOption.toList ++ causes.lastOption).distinct.map(_.linesIterator.nextOption.getOrElse(""))
        Left(s"Cannot format with .scalafmt.conf: ${details.mkString(": ")}")
    }
  }

  private def create(): Scalafmt =
    new ScalafmtDynamic(downloaders).withReporter(reporter)

  /** The default one prints to stdout, which belongs to the LSP connection. */
  private object reporter extends ScalafmtReporter {
    override def error(file: Path, message: String): Unit = logger.debug(s"$file: $message")
    override def error(file: Path, e: Throwable): Unit = logger.debug(s"$file: $e")
    override def excluded(file: Path): Unit = logger.debug(s"Excluded by .scalafmt.conf: $file")
    override def parsedConfig(config: Path, scalafmtVersion: String): Unit = logger.info(s"Using scalafmt $scalafmtVersion from $config")
    override def downloadWriter(): PrintWriter = new PrintWriter(java.io.Writer.nullWriter())
    override def downloadOutputStreamWriter(): OutputStreamWriter = new OutputStreamWriter(java.io.OutputStream.nullOutputStream())
  }
}

private[lsp] object ScalafmtFormatter {
  private val SuggestedVersion = "3.11.5"
}
