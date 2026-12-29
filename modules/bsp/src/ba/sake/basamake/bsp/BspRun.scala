package ba.sake.basamake.bsp

import ch.epfl.scala.bsp4j.BuildTargetIdentifier

/** A main class as reported by the build server, with the target that owns it. */
final case class RunnableMain(target: BuildTargetIdentifier, targetName: String, className: String)

/** Everything needed to launch a main class as a plain JVM process. */
final case class RunCommand(
    javaExecutable: String,
    mainClass: String,
    classpath: List[os.Path],
    jvmOptions: List[String],
    workingDirectory: os.Path,
    environment: Map[String, String]
)
