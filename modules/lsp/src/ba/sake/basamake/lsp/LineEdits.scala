package ba.sake.basamake.lsp

import org.eclipse.lsp4j.{Position, Range, TextEdit}

/** The edits that turn one text into another, by whole lines, so that the editor keeps
  * the cursor and folding in lines that stay the same. */
private[lsp] object LineEdits {

  /** Bigger changes become one edit instead of being compared line by line. */
  private val MaxComparisons = 4_000_000

  def between(before: String, after: String): List[TextEdit] = {
    val (old, updated) = (lines(before), lines(after))
    val same = (i: Int, j: Int) => unixLine(old(i)) == unixLine(updated(j))
    var start = 0
    while (start < old.length && start < updated.length && same(start, start)) start += 1
    var (oldEnd, updatedEnd) = (old.length, updated.length)
    while (oldEnd > start && updatedEnd > start && same(oldEnd - 1, updatedEnd - 1)) {
      oldEnd -= 1
      updatedEnd -= 1
    }

    def edit(fromLine: Int, toLine: Int, from: Int, to: Int) =
      new TextEdit(new Range(position(old, fromLine), position(old, toLine)), updated.slice(from, to).map(unixLine).mkString)

    if (start == oldEnd && start == updatedEnd) Nil
    else if ((oldEnd - start).toLong * (updatedEnd - start) > MaxComparisons) List(edit(start, oldEnd, start, updatedEnd))
    else {
      val (n, m) = (oldEnd - start, updatedEnd - start)
      // common(i)(j): most lines that can be kept from i and j on
      val common = Array.ofDim[Int](n + 1, m + 1)
      for (i <- n - 1 to 0 by -1; j <- m - 1 to 0 by -1)
        common(i)(j) = if (same(start + i, start + j)) common(i + 1)(j + 1) + 1 else common(i + 1)(j) max common(i)(j + 1)

      val edits = List.newBuilder[TextEdit]
      var (i, j) = (0, 0)
      while (i < n || j < m) {
        val (fromI, fromJ) = (i, j)
        while ((i < n || j < m) && !(i < n && j < m && same(start + i, start + j))) {
          if (j == m || (i < n && common(i + 1)(j) >= common(i)(j + 1))) i += 1 else j += 1
        }
        if (i > fromI || j > fromJ) edits += edit(start + fromI, start + i, start + fromJ, start + j)
        while (i < n && j < m && same(start + i, start + j)) {
          i += 1
          j += 1
        }
      }
      edits.result()
    }
  }

  /** With their line ends, so that a missing one at the end of the text is a difference. */
  private def lines(text: String): Array[String] = if (text.isEmpty) Array.empty else text.split("(?<=\n)")

  /** The editor inserts the line ends that the file uses. */
  private def unixLine(line: String): String = if (line.endsWith("\r\n")) line.dropRight(2) + "\n" else line

  private def position(lines: Array[String], line: Int): Position =
    if (line < lines.length || lines.isEmpty || lines.last.endsWith("\n")) new Position(line, 0)
    else new Position(lines.length - 1, lines.last.length)
}
