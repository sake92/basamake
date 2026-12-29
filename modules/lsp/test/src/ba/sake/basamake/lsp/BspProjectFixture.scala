package ba.sake.basamake.lsp

import ba.sake.basamake.RepoRoot

/** Copies a committed fixture project into ./tmp/<test>-<ts>/, generates a real
  * .bsp config via `scala-cli setup-ide` (Basamake discovers it with its own
  * BspDiscovery) AND writes a .basamake/config.json that disables JDK eager
  * indexing and points the dep cache INSIDE the tmp copy (depsCacheRoot is
  * workspace-relative — everything is removed by remove(root)).
  * Caller cleans up with remove(root). */
object BspProjectFixture {

  /** Single-BSP workspace: one .bsp at the fixture root. */
  def prepare(fixtureName: String, testName: String): os.Path = {
    val dst = copyOnly(fixtureName, testName)
    setupIde(dst)
    dst
  }

  /** Multi-BSP workspace: run scala-cli setup-ide in EVERY direct subdir that
    * contains a project.scala (one .bsp per project). */
  def prepareMultiProject(fixtureName: String, testName: String): os.Path = {
    val dst = copyOnly(fixtureName, testName)
    os.list(dst).filter(d => os.isDir(d) && os.exists(d / "project.scala")).foreach { proj =>
      setupIde(proj)
    }
    dst
  }

  private def copyOnly(fixtureName: String, testName: String): os.Path = {
    val src = RepoRoot.path / "test" / "resources" / "projects" / fixtureName
    require(os.isDir(src), s"Fixture project not found: $src")
    val dst = RepoRoot.path / "tmp" / s"${sanitize(testName)}-${System.currentTimeMillis()}"
    os.makeDir.all(dst)
    os.copy(src, dst, mergeFolders = true)

    // Test configuration via the SAME public mechanism a user would use — no
    // global cacheRoot mutation, no test-only server flags.
    os.write.over(dst / ".basamake" / "config.json",
      """{"enableJdkIndexing": false, "depsCacheRoot": "deps-cache"}""",
      createFolders = true)
    dst
  }

  private def setupIde(dir: os.Path): Unit = {
    val res = os.proc(scalaCliCmd(), "setup-ide", ".")
      .call(cwd = dir, check = false, stdout = os.Pipe, stderr = os.Pipe, timeout = 120_000L)
    require(res.exitCode == 0, s"scala-cli setup-ide failed in $dir:\n${res.out.text()}\n${res.err.text()}")
    require(
      os.isDir(dir / ".bsp") && os.list(dir / ".bsp").exists(_.last == "scala-cli.json"),
      s".bsp/scala-cli.json not generated in $dir"
    )
  }

  private def scalaCliCmd(): String =
    Seq("scala-cli", "scala")
      .find(cmd => {
        try os.proc(cmd, "version").call(check = false).exitCode == 0
        catch { case _: Exception => false }
      })
      .getOrElse(throw new IllegalStateException(
        "scala-cli not on PATH — required to generate BSP test fixtures. " +
          "Install scala-cli (https://scala-cli.virtuslab.org) or add it to PATH (CI already does)."))

  private def sanitize(name: String): String =
    name.replaceAll("[^a-zA-Z0-9_-]", "-").take(60)

  /** scala-cli can still be writing to .scala-build while it exits, so a failed delete is retried. */
  @annotation.tailrec
  def remove(root: os.Path, attempts: Int = 20): Unit = {
    val failure =
      try {
        os.remove.all(root)
        None
      } catch {
        case e: java.nio.file.FileSystemException => Some(e)
      }
    failure match {
      case Some(e) if attempts <= 1 => throw e
      case Some(_) =>
        Thread.sleep(100)
        remove(root, attempts - 1)
      case None => ()
    }
  }
}
