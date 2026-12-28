package ba.sake.basamake.watcher

import java.util.concurrent.{ConcurrentHashMap, TimeUnit}
import munit.FunSuite

class FileChangeWatcherTest extends FunSuite {

  private def withSymlinkedRoot(test: (os.Path, os.Path) => Unit): Unit = {
    val tmp = os.Path(os.temp.dir(prefix = "watcher-symlink-").toNIO.toRealPath())
    val real = tmp / "real"
    val link = tmp / "link"
    os.makeDir(real)
    os.symlink(link, real)
    try test(real, link)
    finally os.remove.all(tmp)
  }

  test("resolved paths are translated back under the symlinked root") {
    withSymlinkedRoot { (real, link) =>
      val toWatched = FileChangeWatcher.realToWatched(Seq(link))
      assertEquals(toWatched(real / "a" / "B.scala"), link / "a" / "B.scala")
      assertEquals(toWatched(real), link)
      assertEquals(toWatched(link / "B.scala"), link / "B.scala")
      val sibling = real / os.up / "real-other" / "B.scala"
      assertEquals(toWatched(sibling), sibling)
      os.remove.all(real)
      assertEquals(toWatched(real), link, "deleting the root must not break translation")
    }
  }

  test("events under a symlinked root use the watched path") {
    withSymlinkedRoot { (_, link) =>
      val seen = ConcurrentHashMap.newKeySet[os.Path]()
      val watcher = new FileChangeWatcher(link, paths => paths.foreach(seen.add))
      try {
        watcher.start()
        val file = link / "Main.scala"
        os.write(file, "object Main")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!seen.contains(file) && System.nanoTime() < deadline) Thread.sleep(20)
        assert(seen.contains(file), clues(seen))
      } finally watcher.stop()
    }
  }
}
