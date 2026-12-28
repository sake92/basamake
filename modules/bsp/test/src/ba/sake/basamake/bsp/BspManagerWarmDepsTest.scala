package ba.sake.basamake.bsp

import munit.FunSuite
import ba.sake.basamake.config.BasamakeConfig
import ba.sake.basamake.index.InMemorySymbolTable
import ba.sake.basamake.index.indexing.{IndexedSymbolTable, WorkspaceIndex}

class BspManagerWarmDepsTest extends FunSuite {

  test("targets sharing a source root all contribute their dependency sources") {
    val root = os.temp.dir(prefix = "bsp-warm-deps")
    try {
      val (main, test, nested) = (root / "main-sources.jar", root / "munit-sources.jar", root / "nested-sources.jar")
      val deps = new IndexedSymbolTable()
      val manager = new BspManager(
        root, new WorkspaceIndex(root, new InMemorySymbolTable, Some(deps)), deps,
        BasamakeConfig.load(root), killJvmDescendantsOnShutdown = false
      )
      manager.initialize(
        new CapturingLanguageClient,
        warmDeps = List(root -> List(main), root -> List(main, test), (root / "sub") -> List(nested))
      )
      def depsOf(path: os.Path) = manager.dependencySourcesFor(path.toNIO.toUri.toString)
      try {
        assertEquals(depsOf(root / "src" / "A.scala"), List(main, test))
        assertEquals(depsOf(root / "sub" / "B.scala"), List(nested), "nearest source root wins")
      } finally manager.shutdown()
    } finally os.remove.all(root)
  }
}
