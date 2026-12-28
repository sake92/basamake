package ba.sake.basamake.lsp

/** Translates positions between a file on disk (what the workspace index knows)
  * and its unsaved editor buffer. Lines outside the edited region shift; lines
  * edited in place keep the columns outside the edit. Positions inside new text
  * have no counterpart. */
private[lsp] final class BufferPositions(disk: String, buffer: String) {
  private val diskLines = BufferPositions.lines(disk)
  private val bufferLines = BufferPositions.lines(buffer)
  private val prefix = BufferPositions.common(diskLines.length, bufferLines.length)(i => diskLines(i) == bufferLines(i))
  private val suffix = BufferPositions.common(diskLines.length - prefix, bufferLines.length - prefix) { i =>
    diskLines(diskLines.length - 1 - i) == bufferLines(bufferLines.length - 1 - i)
  }

  def toDisk(line: Int, char: Int): Option[(Int, Int)] = translate(bufferLines, diskLines, line, char)
  def toBuffer(line: Int, char: Int): Option[(Int, Int)] = translate(diskLines, bufferLines, line, char)

  private def translate(from: Array[String], to: Array[String], line: Int, char: Int): Option[(Int, Int)] = {
    if (line < prefix) Some((line, char))
    else if (line >= from.length - suffix) Some((line + to.length - from.length, char))
    else {
      val fromEdited = from.slice(prefix, from.length - suffix)
      val toEdited = to.slice(prefix, to.length - suffix)
      val text = from(line)
      if (fromEdited.length == toEdited.length) translateColumn(text, to(line), char).map(line -> _)
      // several edits: an unchanged line in between is recognized by its content
      else if (text.trim.nonEmpty && fromEdited.count(_ == text) == 1 && toEdited.count(_ == text) == 1)
        Some((prefix + toEdited.indexOf(text), char))
      else None
    }
  }

  private def translateColumn(from: String, to: String, char: Int): Option[Int] = {
    val start = BufferPositions.common(from.length, to.length)(i => from(i) == to(i))
    val end = BufferPositions.common(from.length - start, to.length - start) { i =>
      from(from.length - 1 - i) == to(to.length - 1 - i)
    }
    if (char < start || from == to) Some(char)
    else if (char >= from.length - end) Some(char + to.length - from.length)
    else None
  }
}

private[lsp] object BufferPositions {
  private def lines(text: String): Array[String] = text.split("\n", -1).map(_.stripSuffix("\r"))

  /** Number of leading indices (below both lengths) for which `same` holds. */
  private def common(a: Int, b: Int)(same: Int => Boolean): Int = {
    val max = math.min(a, b)
    var i = 0
    while (i < max && same(i)) i += 1
    i
  }
}
