package ba.sake.basamake.config

import munit.FunSuite

class BasamakeConfigTest extends FunSuite {

  private val root = os.temp.dir(prefix = "bconfig-")

  override def afterAll(): Unit = os.remove.all(root)

  test("load: parses ignorePatterns from config.json") {
    val proj = root / "proj"
    os.makeDir.all(proj / ".basamake")
    os.write(proj / ".basamake" / "config.json",
      """{"ignorePatterns": ["node_modules/", "!node_modules/keep.scala"]}""")
    val cfg = BasamakeConfig.load(proj)
    assertEquals(cfg.ignorePatterns, List("node_modules/", "!node_modules/keep.scala"))
    assertEquals(cfg.bspOverrides, Nil)
    assertEquals(cfg.debugSymbolTableDump, None, "dump is opt-in and defaults off")
  }

  test("load: parses debugSymbolTableDump opt-in flag") {
    val proj = root / "dump"
    os.makeDir.all(proj / ".basamake")
    os.write(proj / ".basamake" / "config.json", """{"debugSymbolTableDump": true}""")
    val cfg = BasamakeConfig.load(proj)
    assertEquals(cfg.debugSymbolTableDump, Some(true))
  }

  test("load: an override without `enabled` is enabled, and the rest of the config counts") {
    val proj = root / "without-enabled"
    os.write(proj / ".basamake" / "config.json",
      """{"bspOverrides": [{"bspFile": ".bsp/sbt.json", "handshakeTimeoutSec": 300}], "ignorePatterns": ["gen/"]}""",
      createFolders = true)
    val cfg = BasamakeConfig.load(proj)
    assertEquals(cfg.bspOverrides.map(o => (o.isEnabled, o.handshakeTimeoutSec)), List((true, Some(300L))))
    assertEquals(cfg.ignorePatterns, List("gen/"))
    assertEquals(BasamakeConfig.problem(proj), None)
  }

  test("problem: names the field that cannot be read") {
    val proj = root / "problem"
    assertEquals(BasamakeConfig.problem(proj), None)
    os.write(proj / ".basamake" / "config.json", """{"bspOverrides": [{"enabled": true}]}""", createFolders = true)
    assert(BasamakeConfig.problem(proj).exists(_.contains("bspFile")), BasamakeConfig.problem(proj).toString)
  }

  test("load: missing config file → defaults") {
    val proj = root / "empty"
    os.makeDir.all(proj)
    val cfg = BasamakeConfig.load(proj)
    assertEquals(cfg.ignorePatterns, Nil)
    assertEquals(cfg.bspOverrides, Nil)
    assertEquals(cfg.debugSymbolTableDump, None)
    assertEquals(cfg.offerInstallBlacklist, Nil)
  }

  test("blacklistInstallOffer: persists an explicit BSP-install dismissal per marker") {
    val proj = root / "install-offer"
    assert(BasamakeConfig.blacklistInstallOffer(proj, "a/b/c/build.mill"))
    assert(BasamakeConfig.blacklistInstallOffer(proj, "build.sbt"))
    assertEquals(BasamakeConfig.load(proj).offerInstallBlacklist, List("a/b/c/build.mill", "build.sbt"))
  }

  test("autoCompile stays unset until chosen and preserves explicit values") {
    val proj = root / "auto-compile"
    os.write(proj / ".basamake" / "config.json",
      """{"bspOverrides":[{"bspFile":".bsp/old.json","enabled":true},{"bspFile":".bsp/on.json","enabled":true,"autoCompile":true},{"bspFile":".bsp/sbt.json","enabled":true,"autoCompile":false}]}""",
      createFolders = true)
    val cfg = BasamakeConfig.ensureBspDefaults(proj, List(".bsp/old.json", ".bsp/on.json", ".bsp/sbt.json", ".bsp/new.json"))
    assertEquals(cfg.bspOverrides.map(_.autoCompile), List(None, Some(true), Some(false), None))
    assertEquals(BasamakeConfig.load(proj), cfg)
  }

  test("ensureBspDefaults: writes missing defaults without overwriting user values") {
    val proj = root / "default-template"
    os.makeDir.all(proj)

    val cfg = BasamakeConfig.ensureBspDefaults(proj, List(".bsp/mill.json", "app/.bsp/sbt.json"))
    assertEquals(
      cfg.bspOverrides,
      List(
        BspOverride(".bsp/mill.json", Some(true), Some(600), Some(300), None),
        BspOverride("app/.bsp/sbt.json", Some(true), Some(600), Some(300), None)
      )
    )

    os.write.over(proj / ".basamake" / "config.json",
      """{"bspOverrides":[{"bspFile":".bsp/mill.json","enabled":false,"compileTimeoutSec":42}],"ignorePatterns":["keep/"]}""")
    val updated = BasamakeConfig.ensureBspDefaults(proj, List(".bsp/mill.json", "app/.bsp/sbt.json"))
    assertEquals(updated.bspOverrides.head, BspOverride(".bsp/mill.json", Some(false), Some(42), None))
    assertEquals(updated.bspOverrides(1), BspOverride("app/.bsp/sbt.json", Some(true), Some(600), Some(300), None))
    assertEquals(updated.ignorePatterns, List("keep/"))
  }

  test("import mode preserves other settings and malformed config") {
    val proj = root / "import-mode"
    val path = proj / ".basamake" / "config.json"
    os.write(path,
      """{"ignorePatterns":["keep/"],"bspOverrides":[{"bspFile":".bsp/fake.json","enabled":true,"compileTimeoutSec":42}]}""",
      createFolders = true)
    assert(BasamakeConfig.setBspAutoCompile(proj, ".bsp/fake.json", false))
    val updated = BasamakeConfig.load(proj)
    assertEquals(updated.ignorePatterns, List("keep/"))
    assertEquals(updated.bspOverrides, List(BspOverride(".bsp/fake.json", Some(true), Some(42), None, Some(false))))
    os.write.over(path, "{broken")
    assert(!BasamakeConfig.setBspAutoCompile(proj, ".bsp/fake.json", true))
    assertEquals(os.read(path), "{broken")
  }
}
