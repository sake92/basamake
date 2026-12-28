package ba.sake.basamake.lsp

import munit.FunSuite

class BufferPositionsTest extends FunSuite {

  private val disk = "one\ntwo\nthree\nfour\n"

  test("lines around inserted text shift; the new text has no counterpart") {
    val p = new BufferPositions(disk, "one\nNEW\ntwo\nthree\nfour\n")
    assertEquals(p.toDisk(0, 1), Some((0, 1)))
    assertEquals(p.toDisk(1, 0), None)
    assertEquals(p.toDisk(3, 2), Some((2, 2)))
    assertEquals(p.toBuffer(2, 2), Some((3, 2)))
  }

  test("a line edited in place keeps the columns around the edit") {
    val p = new BufferPositions("val a = foo(b)\n", "val a = foo(xx, b)\n")
    assertEquals(p.toDisk(0, 9), Some((0, 9)))
    assertEquals(p.toDisk(0, 16), Some((0, 12)))
    assertEquals(p.toBuffer(0, 12), Some((0, 16)))
  }

  test("an unchanged line between two edits is still found") {
    val p = new BufferPositions(disk, "ONE\nextra\ntwo\nthree\nFOUR\n")
    assertEquals(p.toDisk(3, 1), Some((2, 1)))
  }
}
