package ba.sake.basamake.lsp

import scala.util.Random
import munit.FunSuite
import org.eclipse.lsp4j.{Position, TextEdit}

class LineEditsTest extends FunSuite {

  private def applied(text: String, edits: List[TextEdit]): String = {
    def offset(p: Position) = text.split("(?<=\n)", -1).take(p.getLine).map(_.length).sum + p.getCharacter
    edits.reverse.foldLeft(text) { (current, e) =>
      current.substring(0, offset(e.getRange.getStart)) + e.getNewText + current.substring(offset(e.getRange.getEnd))
    }
  }

  test("only changed lines are replaced") {
    val edits = LineEdits.between("a\nb \nc\nd\ne", "a\nb\nc\nd\nx\ne\n")
    assertEquals(
      edits.map(e => (e.getRange.getStart.getLine, e.getRange.getEnd.getLine, e.getRange.getEnd.getCharacter, e.getNewText)),
      List((1, 2, 0, "b\n"), (4, 4, 1, "x\ne\n"))
    )
  }

  test("applying the edits gives the new text") {
    val random = new Random(1)
    def text() = {
      val lines = List.fill(random.nextInt(12))(random.nextInt(4).toString)
      lines.mkString("\n") + (if (random.nextBoolean()) "\n" else "")
    }
    for (_ <- 1 to 3000) {
      val (before, after) = (text(), text())
      assertEquals(applied(before, LineEdits.between(before, after)), after)
    }
  }

  test("a big rewrite is one edit") {
    val (before, after) = ("a\n" * 3000, "b\n" * 3000)
    val edits = LineEdits.between("same\n" + before, "same\n" + after)
    assertEquals(edits.size, 1)
    assertEquals(applied("same\n" + before, edits), "same\n" + after)
  }

  test("Windows line ends are not a difference") {
    assertEquals(LineEdits.between("a\r\nb\r\n", "a\nb\n"), Nil)
    assertEquals(LineEdits.between("a\r\nb \r\n", "a\nb\n").map(_.getNewText), List("b\n"))
  }
}
