package foo

/** Arguments parsed by hand. Try:
  *   - `add 1 2 3`
  *   - `mul 4 5`
  *   - `add 1 two`, which fails with exit code 1 */
object Calculator {

  def parse(args: List[String]): Either[String, Int] = args match {
    case "add" :: numbers => parseNumbers(numbers).map(_.sum)
    case "mul" :: numbers => parseNumbers(numbers).map(_.product)
    case other :: _       => Left(s"Unknown operation: $other")
    case Nil              => Left("Usage: (add|mul) <number>...")
  }

  private def parseNumbers(values: List[String]): Either[String, List[Int]] =
    values.find(_.toIntOption.isEmpty) match {
      case Some(invalid) => Left(s"Not a number: $invalid")
      case None          => Right(values.map(_.toInt))
    }

  def main(args: Array[String]): Unit =
    parse(args.toList) match {
      case Right(result) => println(result)
      case Left(error) =>
        System.err.println(error)
        sys.exit(1)
    }
}
