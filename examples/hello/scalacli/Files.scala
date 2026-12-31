//> using dep com.github.scopt::scopt:4.1.0

import scopt.OParser

case class FilesConfig(files: Seq[String] = Nil, limit: Int = 10, verbose: Boolean = false)

/** Arguments parsed by scopt. Try:
  *   - `--limit 1 --verbose a.txt "b c.txt"`
  *   - `--help` */
object Files {

  private val builder = OParser.builder[FilesConfig]

  private val parser = {
    import builder.*
    OParser.sequence(
      programName("files"),
      help("help").text("Shows this text"),
      opt[Int]('l', "limit").action((x, c) => c.copy(limit = x)).text("How many files to list"),
      opt[Unit]('v', "verbose").action((_, c) => c.copy(verbose = true)),
      arg[String]("<file>...").unbounded().action((x, c) => c.copy(files = c.files :+ x))
    )
  }

  def parse(args: Seq[String]): Option[FilesConfig] = OParser.parse(parser, args, FilesConfig())

  def main(args: Array[String]): Unit =
    parse(args.toSeq) match {
      case Some(config) =>
        if (config.verbose) println(config)
        config.files.take(config.limit).foreach(println)
      case None => sys.exit(1)
    }
}
