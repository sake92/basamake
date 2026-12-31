package ba.sake.basamake.bsp

import ch.epfl.scala.bsp4j.BuildTargetIdentifier

/** A main class or test suite as reported by the build server, with the target that owns it. */
final case class RunnableClass(target: BuildTargetIdentifier, targetName: String, className: String)

/** Everything needed to launch a main class or test suite as a plain JVM process. */
final case class RunCommand(
    javaExecutable: String,
    mainClass: String,
    classpath: List[os.Path],
    jvmOptions: List[String],
    workingDirectory: os.Path,
    environment: Map[String, String],
    arguments: List[String] = Nil
)

/** Command-line runners that test frameworks ship on the test classpath. */
private[bsp] object TestRunners {

  /** Main class and arguments that run one suite; None for unsupported frameworks.
    * `framework` is the name it reports to build tools. */
  def commandFor(framework: String, suite: String): Option[(String, List[String])] = framework.toLowerCase match {
    case "munit"     => Some(("org.junit.runner.JUnitCore", List(suite)))
    case "scalatest" => Some(("org.scalatest.tools.Runner", List("-oD", "-s", suite))) // D: with durations
    case _           => None
  }
}
