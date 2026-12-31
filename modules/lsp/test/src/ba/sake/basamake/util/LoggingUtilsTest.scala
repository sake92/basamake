package ba.sake.basamake.util

import ba.sake.basamake.RepoRoot
import ch.qos.logback.classic.LoggerContext
import munit.FunSuite
import org.slf4j.LoggerFactory

class LoggingUtilsTest extends FunSuite {

  private def rootLogger =
    LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext].getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)

  override def afterEach(context: AfterEach): Unit = {
    Option(rootLogger.getAppender("FILE")).foreach { appender =>
      rootLogger.detachAppender(appender)
      appender.stop()
    }
  }

  List("my ws (1)", "100%d done %i").foreach { name =>
    test(s"an oversized log is renamed to the time it was rolled over: $name") {
      val workspace = RepoRoot.path / "tmp" / s"LoggingUtilsTest-${System.nanoTime()}" / name
      val logsDir = workspace / ".basamake" / "logs"
      val log = logsDir / "basamake.log"
      def older = os.list(logsDir).filter(_ != log)
      val oversized = "x" * (11 * 1024 * 1024)

      // twice, both are recent and small enough to keep
      List("first", "second").foreach { marker =>
        os.write.append(log, s"$marker $oversized\n", createFolders = true)
        LoggingUtils.configureFileLogging(workspace)
        // the size is not checked on every event
        val deadline = System.currentTimeMillis() + 10_000
        while (os.size(log) > oversized.length && System.currentTimeMillis() < deadline) {
          rootLogger.info(s"after $marker")
          Thread.sleep(20)
        }
        assert(os.size(log) < 1024 * 1024, s"not rolled over: ${os.size(log)} bytes")
        assert(older.last.last.matches("""basamake-\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.\d{3}\.log"""), older)
        assert(os.read(older.last).contains(s"$marker xxx"))
        rootLogger.info(s"still logging after $marker")
        assert(os.read(log).contains(s"still logging after $marker"))
      }
      assertEquals(older.size, 2, older)
    }
  }

  private def newLogsDir(): os.Path = {
    val dir = RepoRoot.path / "tmp" / s"LoggingUtilsTest-${System.nanoTime()}" / ".basamake" / "logs"
    os.makeDir.all(dir)
    dir
  }

  private def configureAndList(logsDir: os.Path): Set[String] = {
    LoggingUtils.configureFileLogging(logsDir / os.up / os.up)
    os.list(logsDir).map(_.last).toSet
  }

  test("rolled logs older than a week are deleted at startup, other files are not") {
    val logsDir = newLogsDir()
    val now = System.currentTimeMillis()
    val day = 24L * 60 * 60 * 1000
    val ages = Map(
      "basamake-2026-01-01_10-00-00.000.log" -> 8,
      "basamake-2026-01-03_10-00-00.000.log" -> 6,
      "basamake-notes.log" -> 30
    )
    ages.foreach { (name, days) =>
      os.write(logsDir / name, "x")
      os.mtime.set(logsDir / name, now - days * day)
    }
    assertEquals(
      configureAndList(logsDir),
      Set("basamake.log", "basamake-2026-01-03_10-00-00.000.log", "basamake-notes.log")
    )
  }

  test("the oldest rolled logs are deleted when all logs together could pass 100 MB") {
    val logsDir = newLogsDir()
    // 90 MB is left for rolled files
    List("01", "02", "03", "04").foreach { day =>
      val file = new java.io.RandomAccessFile((logsDir / s"basamake-2026-01-${day}_10-00-00.000.log").toIO, "rw")
      try file.setLength(30L * 1024 * 1024)
      finally file.close()
    }
    assertEquals(
      configureAndList(logsDir),
      Set("basamake.log") ++ List("02", "03", "04").map(day => s"basamake-2026-01-${day}_10-00-00.000.log")
    )
  }
}
