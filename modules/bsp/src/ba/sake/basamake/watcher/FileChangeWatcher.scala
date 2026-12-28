package ba.sake.basamake.watcher

import com.typesafe.scalalogging.StrictLogging

/** Owns one os-lib watcher. The caller serializes start/restart/stop. */
class FileChangeWatcher(
    workspaceRoot: os.Path,
    onChanged: Set[os.Path] => Unit,
    filterOnCreated: os.Path => Boolean = _ => true
) extends StrictLogging {

  private var watcher: Option[AutoCloseable] = None
  private var roots: Seq[os.Path] = Seq(workspaceRoot)

  def start(): Unit = {
    logger.info(s"Starting file watcher on ${roots.mkString(", ")}")
    // Keep the old watch alive until the replacement is ready; duplicate events
    // are harmless because BspWatcher debounces them. os-lib owns daemon threads.
    val toWatched = FileChangeWatcher.realToWatched(roots)
    // Watch the resolved roots: on Linux os-lib checks a new watch against the
    // resolved path, which never matches events reported under a symlink.
    val next = os.watch.watch(
      roots.map(FileChangeWatcher.resolve),
      paths => onChanged(paths.map(toWatched)),
      filter = path => filterOnCreated(toWatched(path)))
    watcher.foreach(_.close())
    watcher = Some(next)
  }

  /** Restart also rescans directories previously pruned by the traversal filter. */
  def setRoots(paths: Seq[os.Path]): Unit = {
    roots = paths
    if (watcher.nonEmpty) start()
  }

  def stop(): Unit = {
    watcher.foreach(_.close())
    watcher = None
  }
}

object FileChangeWatcher {

  private def resolve(root: os.Path): os.Path =
    try os.Path(root.toNIO.toRealPath()) catch { case _: java.io.IOException => root }

  /** Events carry symlink-resolved paths (/private/var/... for a watch on
    * /var/... on macOS). Translates them back under the root as it was given, since
    * editor URIs and the rest of Basamake use that spelling. Roots are resolved
    * eagerly: a root may be gone by the time its deletion event arrives. */
  private[watcher] def realToWatched(roots: Seq[os.Path]): os.Path => os.Path = {
    val symlinked = roots.flatMap { root =>
      val real = resolve(root)
      Option.when(real != root)(real -> root)
    }.sortBy { case (real, _) => -real.segmentCount }
    path =>
      if (roots.exists(path.startsWith)) path
      else symlinked.collectFirst {
        case (real, root) if path.startsWith(real) => root / path.relativeTo(real)
      }.getOrElse(path)
  }
}
