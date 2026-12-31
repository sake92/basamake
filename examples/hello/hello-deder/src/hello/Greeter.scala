package hello

import mainargs.{Flag, Leftover, ParserForMethods, arg, main}

/** Arguments parsed by mainargs, with two subcommands. Try:
  *   - `greet --name Ada --times 3 --shout`
  *   - `sum 1 2 3`
  *   - `--help` */
object Greeter {

  @main(doc = "Greets someone")
  def greet(
      @arg(short = 'n', doc = "Who to greet") name: String = "World",
      @arg(short = 't', doc = "How many times") times: Int = 1,
      @arg(doc = "In upper case") shout: Flag
  ): Unit =
    greetings(name, times, shout.value).foreach(println)

  @main(doc = "Adds up numbers")
  def sum(numbers: Leftover[Int]): Unit =
    println(numbers.value.sum)

  def greetings(name: String, times: Int, shout: Boolean): Seq[String] = {
    val greeting = dederutils.greet(name)
    Seq.fill(times)(if (shout) greeting.toUpperCase else greeting)
  }

  def main(args: Array[String]): Unit =
    ParserForMethods(this).runOrExit(args.toSeq)
}
