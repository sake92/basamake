package ba.sake.basamake.index.indexing

import munit.FunSuite
import scala.meta.internal.semanticdb.{Language, Schema, SymbolOccurrence, TextDocument, TextDocuments, Range => SdbRange}
import ba.sake.basamake.index.*

/** Navigation without a compiler: small source-only workspaces, cursor given by a
  * regex whose group `p` marks the position (see [[TestPositions]]). */
class NavigationRegressionTest extends FunSuite {

  private class Workspace(val root: os.Path, val index: WorkspaceIndex, val table: SymbolTable) {
    def file(name: String): os.Path = root / "src" / name

    /** Symbols goto-definition lands on. */
    def goto(name: String, regex: String): Set[String] = {
      val (line, char) = TestPositions.at(os.read(file(name)), regex)
      index.gotoDefinitions(file(name), line, char).map(_.symbol).toSet
    }

    def symbolsAt(name: String, regex: String): Set[String] = {
      val (line, char) = TestPositions.at(os.read(file(name)), regex)
      index.findSymbolsAt(file(name), line, char).toSet
    }

    def references(name: String, regex: String): Set[(String, Int)] = {
      val (line, char) = TestPositions.at(os.read(file(name)), regex)
      index.references(file(name), line, char, includeDeclaration = false)
        .map(d => (d.path.last, d.range.startLine)).toSet
    }

    def save(name: String, content: String): Unit = {
      os.write.over(file(name), content)
      index.onDidSave(file(name))
    }
  }

  private def withWorkspace(files: (String, String)*)(body: Workspace => Unit): Unit = {
    val root = os.temp.dir(prefix = "navigation")
    try {
      files.foreach((name, content) => os.write(root / "src" / name, content, createFolders = true))
      val table = new InMemorySymbolTable
      val index = new WorkspaceIndex(root, table)
      index.initialize(Nil)
      val ws = new Workspace(root, index, table)
      files.foreach((name, _) => index.onDidOpen(ws.file(name)))
      body(ws)
    } finally os.remove.all(root)
  }

  /** One workspace, many cursors: each must land on exactly the given symbol. */
  private def checkGoto(files: (String, String)*)(cursors: (String, String)*)(implicit loc: munit.Location): Unit =
    withWorkspace(files*) { ws =>
      val main = files.head._1
      val actual = cursors.map((regex, _) => regex -> ws.goto(main, regex))
      assertEquals(actual, cursors.map((regex, symbol) => regex -> Set(symbol)))
    }

  // ── Scala bodies ─────────────────────────────────────────────

  test("scala: refs inside every kind of expression") {
    checkGoto("Main.scala" ->
      """package app
        |object Util {
        |  def a(): Int = 1
        |  def b: Int = 2
        |}
        |object Main {
        |  def ifs = if (Util.a() > 0) 1 else 2
        |  def matches(x: Int) = x match { case 1 => Util.b; case _ => 0 }
        |  def lambda = List(1).map(i => i + Util.a())
        |  def fors = for { i <- List(Util.b) } yield i
        |  def tries = try Util.a() catch { case e: Exception => 0 }
        |  def interp = s"value: ${Util.b}"
        |  def tuple = (1, Util.a())
        |  def loop = while (Util.b > 5) ()
        |}
        |""".stripMargin)(
      """if \(Util\.(?<p>a)""" -> "app/Util.a().",
      """=> Util\.(?<p>b)""" -> "app/Util.b().",
      """i \+ Util\.(?<p>a)""" -> "app/Util.a().",
      """List\(Util\.(?<p>b)""" -> "app/Util.b().",
      """try Util\.(?<p>a)""" -> "app/Util.a().",
      """\$\{Util\.(?<p>b)""" -> "app/Util.b().",
      """\(1, Util\.(?<p>a)""" -> "app/Util.a().",
      """while \(Util\.(?<p>b)""" -> "app/Util.b()."
    )
  }

  test("scala: parameterless method, class vs companion, later members") {
    checkGoto("Main.scala" ->
      """package app
        |object Main {
        |  val y = size
        |  def size = 1
        |  val made = Item.create
        |  val typed: Item = made
        |}
        |class Item
        |object Item { def create: Item = new Item }
        |""".stripMargin)(
      "val y = (?<p>size)" -> "app/Main.size().",
      """= (?<p>Item)\.create""" -> "app/Item.",
      """Item\.(?<p>create)""" -> "app/Item.create().",
      "typed: (?<p>Item)" -> "app/Item#"
    )
  }

  test("scala: members of values with a written type, incl. inherited ones") {
    checkGoto("Main.scala" ->
      """package app
        |trait Base { def base(): Int = 1 }
        |class Dog(val name: String) extends Base { def bark(): Int = base() }
        |object Main {
        |  def viaParam(d: Dog) = d.bark()
        |  def viaNew = { val d = new Dog("x"); d.name }
        |  def viaParent(d: Dog) = d.base()
        |}
        |""".stripMargin)(
      """viaParam.*d\.(?<p>bark)""" -> "app/Dog#bark().",
      """d\.(?<p>name)""" -> "app/Dog#name.",
      """viaParent.*d\.(?<p>base)""" -> "app/Base#base().",
      """Int = (?<p>base)\(\)""" -> "app/Base#base()."
    )
  }

  test("scala: locals, lambda params and pattern variables stay in their scope") {
    withWorkspace("Main.scala" ->
      """object Main {
        |  def f(x: Int) = {
        |    val a = x
        |    val g = (y: Int) => y + a
        |    x match { case z => z }
        |  }
        |  def h = { val a = 2; a }
        |}
        |""".stripMargin) { ws =>
      def lineOf(regex: String) = {
        val (line, char) = TestPositions.at(os.read(ws.file("Main.scala")), regex)
        ws.index.gotoDefinitions(ws.file("Main.scala"), line, char).map(d => (d.range.startLine, d.range.startCharacter))
      }
      assertEquals(lineOf("""y \+ (?<p>a)"""), Vector((2, 8)))
      assertEquals(lineOf("""=> (?<p>y) """), Vector((3, 13)))
      assertEquals(lineOf("""case z => (?<p>z)"""), Vector((4, 19)))
      assertEquals(lineOf("""= 2; (?<p>a)"""), Vector((6, 16)))
    }
  }

  test("scala: params of the second overload") {
    checkGoto("Main.scala" ->
      """object Main {
        |  def f(a: Int): Int = a
        |  def f(b: String): String = b
        |}
        |""".stripMargin)("""String = (?<p>b)""" -> "_empty_/Main.f(+1).(b)")
  }

  test("scala: a renamed import does not bind the original name") {
    checkGoto(
      "Main.scala" -> "package app\nimport lib.{Thing => Other}\nclass Thing\nclass A(t: Thing, o: Other)\n",
      "Lib.scala" -> "package lib\nclass Thing\n"
    )("t: (?<p>Thing)" -> "app/Thing#", "o: (?<p>Other)" -> "lib/Thing#")
  }

  test("scala: imports of methods, top-level definitions and relative packages") {
    checkGoto(
      "Main.scala" ->
        """package app
          |import lib.Tools.help
          |import lib.topLevel
          |import sub.Inner
          |object Main {
          |  val a = help(1)
          |  val b = topLevel(2)
          |  val c: Inner = null
          |}
          |""".stripMargin,
      "Lib.scala" -> "package lib\nobject Tools { def help(x: Int) = x }\ndef topLevel(x: Int) = x\n",
      "Sub.scala" -> "package app.sub\nclass Inner\n"
    )(
      """a = (?<p>help)""" -> "lib/Tools.help().",
      """b = (?<p>topLevel)""" -> "lib/Lib$package.topLevel().",
      """c: (?<p>Inner)""" -> "app/sub/Inner#"
    )
  }

  test("scala: varargs in `new`, construction without `new`, vars") {
    checkGoto("Main.scala" ->
      """package app
        |class Plain(xs: Int*) { var state = 0; def run() = state }
        |object Main {
        |  val spread = new Plain(List(1)*)
        |  val built = Plain(1)
        |  def go = built.run()
        |  def read(p: Plain) = p.state
        |}
        |""".stripMargin)(
      """built = (?<p>Plain)""" -> "app/Plain#",
      """built\.(?<p>run)""" -> "app/Plain#run().",
      """run\(\) = (?<p>state)""" -> "app/Plain#state().", // a var is its getter in SemanticDB
      """p\.(?<p>state)""" -> "app/Plain#state()."
    )
  }

  test("scala: a type wins over a same-named object further in; full paths over wildcard imports") {
    checkGoto(
      "Main.scala" ->
        """package app
          |import other.*
          |object Main {
          |  val id: Id = null
          |  val a = lib.sub.Tool.make
          |}
          |""".stripMargin,
      "Id.scala" -> "package app\nopaque type Id = String\nobject Id\n",
      "Tool.scala" -> "package lib.sub\nobject Tool { def make = 1 }\n"
    )(
      """id: (?<p>Id)""" -> "app/Id$package.Id#",
      """Tool\.(?<p>make)""" -> "lib/sub/Tool.make()."
    )
  }

  // ── Scala definitions ────────────────────────────────────────

  test("scala: enum members, enum cases, abstract types, destructuring, stacked packages") {
    withWorkspace(
      "Color.scala" -> "package a\npackage b\nenum Color(val rgb: Int) {\n  case Red extends Color(1)\n  case Custom(n: Int) extends Color(n)\n  def hex: String = \"\"\n}\ndef top = 1\n",
      "T.scala" -> "package t\ntrait T { type Elem }\nobject O { val (x, y) = (1, 2) }\n"
    ) { ws =>
      List("a/b/Color#hex().", "a/b/Color.Red.", "a/b/Color.Custom#", "a/b/Color$package.top().", "t/T#Elem#", "t/O.x.", "t/O.y.")
        .foreach(s => assert(ws.table.get(s).isDefined, s"$s is not indexed; have ${ws.table.all.map(_.symbol)}"))
      assertEquals(ws.table.get("a/b/Color.hex()."), None)
    }
  }

  // ── Java ─────────────────────────────────────────────────────

  test("java: constructors, signatures, locals, lambdas, switch and member calls") {
    checkGoto(
      "Main.java" ->
        """package app;
          |import java.util.function.Function;
          |class Main {
          |  Helper field;
          |  Main() { Helper.make(); }
          |  Helper sig(Helper arg) { return arg.self(); }
          |  void locals() { Helper loc = null; loc.self(); }
          |  void lambdas() { Function<Integer, Helper> f = i -> Helper.make(); }
          |  int switches(Kind k) { return switch (k) { case ONE -> 1; default -> 2; }; }
          |  void fields() { field.self(); this.field.self(); }
          |}
          |""".stripMargin,
      "Helper.java" -> "package app;\nclass Helper { static Helper make() { return null; } Helper self() { return this; } }\n",
      "Kind.java" -> "package app;\nenum Kind { ONE, TWO }\n"
    )(
      """Main\(\) \{ Helper\.(?<p>make)""" -> "app/Helper#make().",
      """(?<p>Helper) sig""" -> "app/Helper#",
      """sig\((?<p>Helper)""" -> "app/Helper#",
      """arg\.(?<p>self)""" -> "app/Helper#self().",
      """\{ (?<p>Helper) loc""" -> "app/Helper#",
      """loc\.(?<p>self)""" -> "app/Helper#self().",
      """i -> Helper\.(?<p>make)""" -> "app/Helper#make().",
      """case (?<p>ONE)""" -> "app/Kind#ONE.",
      """\{ field\.(?<p>self)""" -> "app/Helper#self().",
      """this\.field\.(?<p>self)""" -> "app/Helper#self()."
    )
  }

  test("java: a generic record does not break lookups after it") {
    checkGoto("Main.java" ->
      """package app;
        |class Main {
        |  record Box<T>(T value) { }
        |  int count;
        |  int use() { return count; }
        |  Main self() { return this.self(); }
        |}
        |""".stripMargin)(
      """return (?<p>count)""" -> "app/Main#count.",
      """(?<p>Main) self""" -> "app/Main#"
    )
  }

  // ── references ───────────────────────────────────────────────

  test("references of a local stay in its file; unresolved names have none") {
    withWorkspace(
      "A.scala" -> "object A {\n  def f = {\n    val v = 1\n    v\n  }\n  def g = unknownName\n}\n",
      "B.scala" -> "object B {\n  def f = {\n    val w = 1\n    w\n  }\n  def g = otherUnknown\n}\n"
    ) { ws =>
      assertEquals(ws.references("A.scala", "    (?<p>v)\n"), Set("A.scala" -> 3))
      assertEquals(ws.references("A.scala", "(?<p>unknownName)"), Set.empty)
    }
  }

  test("references are found in files that are not open") {
    withWorkspace(
      "Lib.scala" -> "package app\nobject Lib {\n  def go(): Int = 1\n}\ncase class Box(i: Int)\n",
      "Use.scala" -> "package app\nobject Use {\n  val x = Lib.go()\n  val b = new Box(1)\n}\n",
      "Use.java" -> "package app;\nclass JUse {\n  Box b;\n}\n",
      "Unrelated.scala" -> "package other\nobject Lib { def go(): Int = 2 }\nobject O { val y = Lib.go() }\n"
    ) { ws =>
      List("Use.scala", "Use.java", "Unrelated.scala").foreach(f => ws.index.onDidClose(ws.file(f)))
      assertEquals(ws.references("Lib.scala", "object (?<p>Lib)"), Set("Use.scala" -> 2))
      assertEquals(ws.references("Lib.scala", "def (?<p>go)"), Set("Use.scala" -> 2))
      assertEquals(ws.references("Lib.scala", "class (?<p>Box)"), Set("Use.scala" -> 3, "Use.java" -> 2))
      // edited outside the editor, then deleted
      os.write.over(ws.file("Use.scala"), "package app\nobject Use {\n\n  val x = Lib.go()\n}\n")
      assertEquals(ws.references("Lib.scala", "def (?<p>go)"), Set("Use.scala" -> 3))
      os.remove(ws.file("Use.scala"))
      assertEquals(ws.references("Lib.scala", "def (?<p>go)"), Set.empty)
    }
  }

  test("the text prefilter looks for the name a reference is written with") {
    assertEquals(
      List("a/B#", "a/B#`<init>`(+1).", "a/B.apply().", "a/B#`x_=`().", "a/b/", "a/B.`my name`().").map(WorkspaceIndex.writtenName),
      List("B", "B", "B", "x", "b", "my name")
    )
  }

  test("open files see definitions added to other files") {
    withWorkspace("Main.scala" -> "object Main { val x = Late.value }\n", "Late.scala" -> "object Early\n") { ws =>
      assertEquals(ws.goto("Main.scala", """Late\.(?<p>value)"""), Set.empty)
      ws.save("Late.scala", "object Late { val value = 1 }\n")
      assertEquals(ws.goto("Main.scala", """Late\.(?<p>value)"""), Set("_empty_/Late.value."))
    }
  }

  // ── file lifecycle ───────────────────────────────────────────

  test("saving a file with a syntax error keeps its definitions") {
    List("Lib.scala" -> "object Lib { def keep = 1 }\n", "Lib.java" -> "class Lib { static int keep() { return 1; } }\n").foreach { (name, content) =>
      withWorkspace(name -> content) { ws =>
        val before = ws.table.all.map(_.symbol)
        ws.save(name, content.replace("{ ", "{ ((( "))
        assertEquals(ws.table.all.map(_.symbol), before, name)
      }
    }
  }

  test("created and externally changed files are indexed without a compile") {
    withWorkspace("Main.scala" -> "object Main\n") { ws =>
      os.write(ws.file("New.scala"), "object New\n")
      ws.index.onFilesCreated(Set(ws.file("New.scala")))
      assert(ws.table.get("_empty_/New.").isDefined)
      os.write.over(ws.file("New.scala"), "object Renamed\n")
      ws.index.onFilesChanged(Set(ws.file("New.scala")))
      assertEquals(ws.table.get("_empty_/New."), None)
      assert(ws.table.get("_empty_/Renamed.").isDefined)
    }
  }

  test("a workspace folder named like a build output dir is indexed") {
    val parent = os.temp.dir(prefix = "navigation")
    try {
      val root = parent / "target"
      os.write(root / "A.scala", "object A\n", createFolders = true)
      val table = new InMemorySymbolTable
      val index = new WorkspaceIndex(root, table)
      index.initialize(Nil)
      index.onDidOpen(root / "A.scala")
      os.write.over(root / "A.scala", "object B\n")
      index.onDidSave(root / "A.scala")
      assert(table.get("_empty_/B.").isDefined)
    } finally os.remove.all(parent)
  }

  // ── stale SemanticDB ─────────────────────────────────────────

  test("semanticdb older than the source: current positions, new members, no wrong refs") {
    val root = os.temp.dir(prefix = "navigation")
    try {
      val source = root / "src" / "A.scala"
      val compiled = "object A {\n  def foo = 1\n  val x = foo\n}\n"
      os.write(source, compiled, createFolders = true)
      val md5 = java.security.MessageDigest.getInstance("MD5").digest(compiled.getBytes("UTF-8")).map(b => f"$b%02X").mkString
      def occ(symbol: String, line: Int, from: Int, to: Int, isDef: Boolean) = SymbolOccurrence(
        symbol = symbol, range = Some(SdbRange(line, from, line, to)),
        role = if (isDef) SymbolOccurrence.Role.DEFINITION else SymbolOccurrence.Role.REFERENCE
      )
      val doc = TextDocument(
        schema = Schema.SEMANTICDB4, uri = "src/A.scala", md5 = md5, language = Language.SCALA,
        occurrences = List(
          occ("_empty_/A.", 0, 7, 8, isDef = true), occ("_empty_/A.foo().", 1, 6, 9, isDef = true),
          occ("_empty_/A.x.", 2, 6, 7, isDef = true), occ("_empty_/A.foo().", 2, 10, 13, isDef = false)
        )
      )
      val semDir = root / "out-semdb"
      os.write(semDir / "META-INF" / "semanticdb" / "src" / "A.scala.semanticdb", TextDocuments(List(doc)).toByteArray, createFolders = true)

      val table = new InMemorySymbolTable
      val index = new WorkspaceIndex(root, table)
      index.initialize(List(SemanticdbDirs(root, semDir)))
      index.onDidOpen(source)
      assertEquals(index.gotoDefinitions(source, 2, 11).map(_.range.startLine), Vector(1))

      os.write.over(source, "object A {\n  def added = 2\n  def foo = 1\n  val x = foo\n}\n")
      index.onDidSave(source)
      assertEquals(table.get("_empty_/A.foo().").map(_.range.startLine), Some(2))
      assert(table.get("_empty_/A.added().").isDefined)
      assertEquals(index.gotoDefinitions(source, 3, 11).map(_.range.startLine), Vector(2))
      assert(!index.findSymbolsAt(source, 2, 11).contains("_empty_/A.foo()."), "stale ref at its old position")

      // closed files with an outdated semanticdb are searched at their current positions too
      val other = root / "src" / "Other.scala"
      os.write(other, "object Other { def y = A.foo }\n")
      index.onFilesCreated(Set(other))
      index.onDidOpen(other)
      index.onDidClose(source)
      assertEquals(
        index.references(other, 0, 26, includeDeclaration = false).map(d => (d.path.last, d.range.startLine)).toSet,
        Set("Other.scala" -> 0, "A.scala" -> 3)
      )
    } finally os.remove.all(root)
  }

  test("requests work while a compile has removed or half-written the semanticdb file") {
    val root = os.temp.dir(prefix = "navigation")
    try {
      val semDir = SemanticdbTestFixtures.writeUtilsMainFixture(root)
      val main = root / "src" / "main" / "scala" / "Main.scala"
      os.write.over(main, "object Main { val x = utils.getMsg() }\n")
      val index = new WorkspaceIndex(root, new InMemorySymbolTable)
      index.initialize(List(SemanticdbDirs(root, semDir)))
      index.onDidOpen(main)
      val semFile = semDir / "META-INF" / "semanticdb" / "src" / "main" / "scala" / "Main.scala.semanticdb"
      val (line, char) = TestPositions.at(os.read(main), "getMsg")
      List[() => Unit](() => os.write.over(semFile, Array[Byte](10, 127, 1)), () => os.remove(semFile)).foreach { breakIt =>
        breakIt()
        index.onFilesCreated(Set(os.temp("object Other", dir = root / "src", suffix = ".scala"))) // definitions changed: re-resolve
        assertEquals(index.gotoDefinitions(main, line, char).map(_.path.last), Vector("utils.scala"))
      }
    } finally os.remove.all(root)
  }

  // ── dep index ────────────────────────────────────────────────

  test("a symbol longer than an LMDB key does not abort the index") {
    val dir = os.temp.dir(prefix = "navigation")
    try {
      val range = new SdbRange(0, 0, 0, 1)
      LmdbSerializer.streamingSave(dir / "i.lmdb", dir) { sink =>
        sink.add(SymbolDefinition("a/" + "x" * 600 + "#", "x", true, range, dir / "A.scala"))
        sink.add(SymbolDefinition("a/After#", "After", true, range, dir / "A.scala"))
      }
      assert(LmdbSerializer.get(dir / "i.lmdb", "a/After#").isDefined)
    } finally os.remove.all(dir)
  }

  test("script edited since its compile: current positions under scala-cli's own symbols") {
    val root = os.temp.dir(prefix = "navigation")
    try {
      val script = root / "sub" / "my-script.sc"
      val code = "val base = 1\ndef foo(x: Int) = x + base\nprintln(foo(2))\ncase class Contact(name: String)\nprintln(Contact(\"a\"))\n"
      os.write(script, code, createFolders = true)
      val dirs = SemanticdbFixture.compile(root)
      val compiled = new InMemorySymbolTable
      new WorkspaceIndex(root, compiled).initialize(List(dirs))
      val owner = "sub/my$minusscript$_#"
      assertEquals(compiled.get(s"${owner}foo().").map(_.range.startLine), Some(1))

      os.write.over(script, "println(\"new first line\")\n" + code)
      val table = new InMemorySymbolTable
      val index = new WorkspaceIndex(root, table)
      index.initialize(List(dirs))
      assertEquals(table.get(s"${owner}foo().").map(_.range.startLine), Some(2))
      assertEquals(table.get(s"${owner}Contact#").map(_.range.startLine), Some(4))
      index.onDidOpen(script)
      assertEquals(index.gotoDefinitions(script, 3, 9).map(_.range.startLine), Vector(2))
      assertEquals(index.gotoDefinitions(script, 5, 9).map(_.range.startLine).distinct, Vector(4))
    } finally os.remove.all(root)
  }
}
