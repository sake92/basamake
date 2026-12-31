package ba.sake.basamake.lsp

import java.nio.channels.{Channels, Pipe}
import munit.FunSuite

class StdoutLikeStreamTest extends FunSuite {

  test("a write from an interrupted thread arrives and keeps the channel open") {
    val pipe = Pipe.open()
    val stream = new StdoutLikeStream(Channels.newOutputStream(pipe.sink()))
    var stillInterrupted = false
    val thread = Thread.ofPlatform().start(() => {
      Thread.currentThread().interrupt()
      stream.write("ab".getBytes)
      stillInterrupted = Thread.currentThread().isInterrupted
    })
    thread.join()
    stream.write("c".getBytes)
    stream.close()
    assertEquals(new String(Channels.newInputStream(pipe.source()).readAllBytes()), "abc")
    assert(stillInterrupted)
  }
}
