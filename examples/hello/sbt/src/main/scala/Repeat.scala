package basamake.sbt

/** Arguments parsed by Scala itself, into the types of the parameters. Try:
  *   - `3 hello "big world"`
  *   - `three hello`, which is not a number */
@main def repeat(times: Int, words: String*): Unit =
  Repeater.lines(times, words).foreach(println)

object Repeater {
  def lines(times: Int, words: Seq[String]): Seq[String] =
    Seq.fill(times)(words.mkString(" "))
}
