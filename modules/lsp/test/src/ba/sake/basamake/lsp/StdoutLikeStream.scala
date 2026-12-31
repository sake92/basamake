package ba.sake.basamake.lsp

import java.io.OutputStream
import java.util.concurrent.Executors

/** Writes to `out` from a thread of its own. An interrupted thread that writes to a
  * channel closes it, for example when the server shuts down while it tells the
  * client about a finished compile. The real server's stdout survives that. */
private[lsp] final class StdoutLikeStream(out: OutputStream) extends OutputStream {

  private val writer = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("test-stdout").factory())

  override def write(b: Int): Unit = onWriter(out.write(b))
  override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = onWriter(out.write(bytes, offset, length))
  override def flush(): Unit = onWriter(out.flush())
  override def close(): Unit = {
    onWriter(out.close())
    writer.shutdown()
  }

  /** Waits without reacting to interrupts, but leaves the interrupt flag as it was. */
  private def onWriter(action: => Unit): Unit = {
    val result = writer.submit((() => action): Runnable)
    var interrupted = false
    try {
      var done = false
      while (!done) {
        try {
          result.get()
          done = true
        } catch {
          case _: InterruptedException => interrupted = true
          case e: java.util.concurrent.ExecutionException => throw e.getCause
        }
      }
    } finally if (interrupted) Thread.currentThread().interrupt()
  }
}
