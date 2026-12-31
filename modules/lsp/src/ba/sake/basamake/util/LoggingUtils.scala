package ba.sake.basamake.util

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.FileAppender
import ch.qos.logback.core.encoder.LayoutWrappingEncoder
import ch.qos.logback.core.rolling.{RollingFileAppender, RollingPolicyBase, SizeBasedTriggeringPolicy}
import ch.qos.logback.core.util.FileSize
import com.typesafe.scalalogging.StrictLogging
import org.slf4j.LoggerFactory

import java.io.IOException
import java.time.{Duration, LocalDateTime}
import java.time.format.DateTimeFormatter

object LoggingUtils extends StrictLogging {

  /** Roughly 50k lines. */
  private val MaxLogFileSize = FileSize(10 * FileSize.MB_COEFFICIENT)

  /** All log files together, the current one included. */
  private val MaxTotalLogSize = FileSize(100 * FileSize.MB_COEFFICIENT)

  private val MaxLogAge = Duration.ofDays(7)

  def configureFileLogging(workspace: os.Path): Unit =
    val ctx = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]
    val rootLogger = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)

    // Detach existing FILE appender if reconfiguring
    rootLogger.getAppender("FILE") match
      case fa: FileAppender[_] =>
        rootLogger.detachAppender(fa)
        fa.stop()
      case _ => ()

    val logsDir = workspace / ".basamake/logs"
    os.makeDir.all(logsDir)
    val logFile = (logsDir / "basamake.log").toString

    val layout = WorkspaceRelativeLayout(workspace)
    layout.setContext(ctx)
    layout.setPattern("%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n")
    layout.start()

    val encoder = LayoutWrappingEncoder[ILoggingEvent]()
    encoder.setContext(ctx)
    encoder.setLayout(layout)
    encoder.start()

    val appender = RollingFileAppender[ILoggingEvent]()
    appender.setName("FILE")
    appender.setContext(ctx)
    appender.setFile(logFile)
    appender.setEncoder(encoder)

    val rollingPolicy = TimestampedRollingPolicy(logsDir / "basamake.log")
    rollingPolicy.setContext(ctx)
    rollingPolicy.setParent(appender)
    rollingPolicy.start()

    val triggeringPolicy = SizeBasedTriggeringPolicy[ILoggingEvent]()
    triggeringPolicy.setContext(ctx)
    triggeringPolicy.setMaxFileSize(MaxLogFileSize)
    triggeringPolicy.start()

    appender.setRollingPolicy(rollingPolicy)
    appender.setTriggeringPolicy(triggeringPolicy)
    appender.start()

    rootLogger.addAppender(appender)
    // the root itself stays absolute, so relative paths below can be resolved
    logger.info(s"Paths in this log are relative to $workspace")
    logger.info(s"File logging configured: $logFile")

  /** Opt-in DEBUG diagnostics for workspace startup: when the user sets
    * `debugSlowFallbackMs` in .basamake/config.json, raise the WorkspaceIndex
    * logger to DEBUG so slow-fallback extractions become visible in the file
    * log. No-op when unset — normal logs stay at INFO. */
  def enableWorkspaceIndexDebugIfRequested(slowFallbackThresholdMs: Option[Long]): Unit =
    if slowFallbackThresholdMs.isDefined then
      val ctx = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]
      val logger = ctx.getLogger(classOf[ba.sake.basamake.index.indexing.WorkspaceIndex].getName)
      logger.setLevel(ch.qos.logback.classic.Level.DEBUG)
      logger.info("DEBUG enabled for WorkspaceIndex (slow-fallback diagnostics)")

  /** Renames the full log to `basamake-<date>_<time>.log` (when it was rolled over). Rolled files
    * that are too old, or do not fit in the total size, are deleted then and at startup: a log
    * that rarely fills up would otherwise keep them for much longer. Logback's own policies take
    * a file name pattern, which breaks when the workspace path contains a `%`. */
  private class TimestampedRollingPolicy(logFile: os.Path) extends RollingPolicyBase {
    // no colons, Windows does not allow them; sorts by time
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss.SSS")
    private val logsDir = logFile / os.up

    override def getActiveFileName: String = logFile.toString

    override def start(): Unit = {
      deleteOldFiles()
      super.start()
    }

    override def rollover(): Unit = {
      val rolled = logsDir / s"basamake-${LocalDateTime.now().format(timestampFormat)}.log"
      try os.move(logFile, rolled, replaceExisting = true)
      catch case e: IOException => addError(s"Could not roll over $logFile", e)
      deleteOldFiles()
    }

    private def deleteOldFiles(): Unit = {
      try {
        val oldestAllowed = System.currentTimeMillis() - MaxLogAge.toMillis
        // leave room for the current file to fill up
        val maxRolledSize = MaxTotalLogSize.getSize - MaxLogFileSize.getSize
        val newestFirst = os.list(logsDir)
          .filter(_.last.matches("""basamake-\d{4}-\d{2}-\d{2}_.*\.log"""))
          .sortBy(_.last)
          .reverse
        val sizesUpToEach = newestFirst.scanLeft(0L)((total, f) => total + os.size(f)).tail
        newestFirst.zip(sizesUpToEach).foreach { (file, sizeUpToIt) =>
          if (sizeUpToIt > maxRolledSize || os.mtime(file) < oldestAllowed) os.remove(file)
        }
      } catch {
        case e: IOException => addError(s"Could not delete old logs in $logsDir", e)
      }
    }
  }

}
