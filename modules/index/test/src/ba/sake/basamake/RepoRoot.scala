package ba.sake.basamake

/** The root of this repository. Tests start in the folder of their module, but
  * fixtures and `tmp/` are found from here. */
object RepoRoot {
  val path: os.Path =
    Iterator
      .iterate(os.pwd)(_ / os.up)
      .takeWhile(_ != os.root)
      .find(dir => os.exists(dir / "deder.pkl"))
      .getOrElse(throw new IllegalStateException(s"Not inside the Basamake repository: ${os.pwd}"))
}
