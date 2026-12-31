package ba.sake.basamake.bsp

import java.io.ByteArrayOutputStream
import java.util.zip.{ZipEntry, ZipOutputStream}

/** How to run one suite of a test framework with [[ba.sake.basamake.testlauncher.TestLauncher]],
  * which talks to it through sbt's test-interface. */
private[basamake] object TestFrameworks {

  /** @param className its `sbt.testing.Framework`
    * @param singleTest options that select exactly one test, from the suite and the test's name.
    *   They differ per framework, and most ignore or misread the interface's `TestSelector`. */
  private final case class TestFramework(
      className: String,
      options: List[String] = Nil,
      singleTest: Option[(String, String) => List[String]] = None
  )

  private val LauncherClass = "ba.sake.basamake.testlauncher.TestLauncher"
  private val JUnit = "junit"

  /** By the name that build tools report, which is what `sbt.testing.Framework.name` returns. */
  private val frameworks = Map(
    "munit"              -> TestFramework("munit.Framework",
      singleTest = Some((suite, test) => List(s"$suite.$test"))), // a `*` in the name matches anything
    "scalatest"          -> TestFramework("org.scalatest.tools.Framework", List("-oD"), // D: with durations
      singleTest = Some((_, test) => List("-t", test))),
    "utest"              -> TestFramework("utest.runner.Framework"),
    "zio test"           -> TestFramework("zio.test.sbt.ZTestFramework"),
    "weaver-cats-effect" -> TestFramework("weaver.framework.CatsEffect"),
    "specs2"             -> TestFramework("org.specs2.runner.Specs2Framework"),
    "scalacheck"         -> TestFramework("org.scalacheck.ScalaCheckFramework"),
    JUnit                -> TestFramework("com.novocode.junit.JUnitFramework", List("-v"), // v: also list passed tests
      // a regex; parameterized tests have a suffix such as [0]
      singleTest = Some((_, test) => List(s"--tests=${java.util.regex.Pattern.quote(test)}(\\[.*)?"))),
    // JUnit 5 and newer. Patterns for the class and its method: `--tests=` lets all parameterized tests through
    "jupiter"            -> TestFramework("com.github.sbt.junit.jupiter.api.JupiterFramework",
      singleTest = Some((suite, test) => List(suite, s"$suite.$test(*")))
  )

  def isSupported(suite: BspTestSuite): Boolean = frameworks.contains(normalized(suite.framework))

  def canRunSingleTests(suite: BspTestSuite): Boolean = frameworks.get(normalized(suite.framework)).exists(_.singleTest.nonEmpty)

  /** Main class and arguments that run `suite`, or only its `test`; None when no framework
    * it is reported for supports that. */
  def commandFor(suites: List[BspTestSuite], suite: String, test: Option[String] = None): Option[(String, List[String])] =
    suites.filter(s => s.className == suite && isSupported(s) && (test.isEmpty || canRunSingleTests(s)))
      .map(s => normalized(s.framework))
      .sortBy(_ == JUnit) // Mill and deder report munit suites as JUnit ones too
      .headOption.map(frameworks)
      .map { f =>
        val selection = for { name <- test; options <- f.singleTest } yield options(suite, name)
        (LauncherClass, f.className :: suite :: f.options ::: selection.getOrElse(Nil))
      }

  /** ZIO Test's name is underlined with an ANSI code. */
  private def normalized(framework: String): String =
    framework.replaceAll("\u001b\\[[0-9;]*m", "").trim.toLowerCase

  // ---- the launcher's classpath entry ----

  /** The launcher, with the test-interface for projects whose framework doesn't bring it. */
  private val launcherResources =
    List("TestLauncher", "TestLauncher$ConsoleLogger").map(c => s"ba/sake/basamake/testlauncher/$c.class") ++
      List("AnnotatedFingerprint", "Event", "EventHandler", "Fingerprint", "Framework", "Logger", "NestedSuiteSelector",
        "NestedTestSelector", "OptionalThrowable", "Runner", "Selector", "Status", "SubclassFingerprint", "SuiteSelector",
        "Task", "TaskDef", "TestSelector", "TestWildcardSelector").map(c => s"sbt/testing/$c.class")

  /** Copies the launcher out of the server's own JAR, whose other classes must not
    * end up in the tested project. Goes last on the classpath, so that the project's
    * version of the test-interface wins. */
  def launcherJar(dir: os.Path): os.Path = {
    val bytes = new ByteArrayOutputStream
    val zip = new ZipOutputStream(bytes)
    launcherResources.foreach { name =>
      val entry = new ZipEntry(name)
      entry.setTime(0) // same content, same hash
      zip.putNextEntry(entry)
      val in = getClass.getClassLoader.getResourceAsStream(name)
      if (in == null) throw new IllegalStateException(s"$name is missing in the Basamake server")
      try in.transferTo(zip)
      finally in.close()
    }
    zip.close()
    val content = bytes.toByteArray
    // named by content: a running test keeps its file when the server is updated
    val hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content)).take(16)
    val jar = dir / s"test-launcher-$hash.jar"
    if (!os.exists(jar)) {
      val tmp = os.temp(content, dir = { os.makeDir.all(dir); dir }, prefix = "test-launcher", suffix = ".tmp", deleteOnExit = false)
      os.move(tmp, jar, replaceExisting = true, atomicMove = true)
    }
    jar
  }
}
