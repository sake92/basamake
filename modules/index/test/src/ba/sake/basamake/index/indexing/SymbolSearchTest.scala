package ba.sake.basamake.index.indexing

import munit.FunSuite
import ba.sake.basamake.index.*

class SymbolSearchTest extends FunSuite {

  private val sources = """package com.foo
    |trait Shape { def area: Int }
    |case class Circle(radius: Int) extends Shape { def area = 1 }
    |object Shapes { val all = 1; def reshape(shapeParam: Int) = 1 }
    |def topLevel = 1
    |class `odd name`
    |""".stripMargin

  private def withIndex(check: (WorkspaceIndex, os.Path) => Unit): Unit = {
    val root = os.temp.dir(prefix = "symbol-search")
    try {
      os.write(root / "A.scala", sources)
      os.write(root / "J.java", "class JavaThing { int count; void run() {} }")
      val index = new WorkspaceIndex(root, new InMemorySymbolTable)
      index.initialize(Nil)
      check(index, root)
    } finally os.remove.all(root)
  }

  private def found(index: WorkspaceIndex, query: String, limit: Int = 100) =
    index.searchSymbols(query, limit).map(f => (f.container, f.name, f.kind)).toList

  test("best matches first, without parameters and synthetic companions") {
    withIndex { (index, _) =>
      assertEquals(found(index, "shape"), List(
        ("com.foo", "Shape", DeclarationKind.Class),
        ("com.foo", "Shapes", DeclarationKind.Object),
        ("com.foo.Shapes", "reshape", DeclarationKind.Method)
      ))
      assertEquals(found(index, "shape", limit = 1).map(_._2), List("Shape"))
    }
  }

  test("letters in order, fields, top-level and Java members, quoted names") {
    withIndex { (index, _) =>
      assertEquals(found(index, "tplv"), List(("com.foo", "topLevel", DeclarationKind.Method)))
      assertEquals(found(index, "radius"), List(("com.foo.Circle", "radius", DeclarationKind.Field)))
      assertEquals(found(index, "count"), List(("JavaThing", "count", DeclarationKind.Field)))
      assertEquals(found(index, "odd name"), Nil.appended(("com.foo", "odd name", DeclarationKind.Class)))
    }
  }

  test("nothing for members nobody wrote, an empty query, or files outside the workspace") {
    withIndex { (index, _) =>
      assertEquals(found(index, "apply"), Nil)
      assertEquals(found(index, "copy"), Nil)
      assertEquals(found(index, "package"), Nil)
      assertEquals(found(index, " "), Nil)
      val outside = os.temp.dir(prefix = "symbol-search-dep")
      try {
        os.write(outside / "Dep.scala", "class DependencyThing")
        index.onDidOpen(outside / "Dep.scala")
        assertEquals(found(index, "DependencyThing"), Nil)
      } finally os.remove.all(outside)
    }
  }

  test("follows saved changes and deletions") {
    withIndex { (index, root) =>
      os.write.over(root / "A.scala", "class Renamed")
      index.onFilesChanged(Set(root / "A.scala"))
      assertEquals(found(index, "Circle"), Nil)
      assertEquals(found(index, "renamed").map(_._2), List("Renamed"))
      index.onFilesDeleted(Set(root / "A.scala"))
      assertEquals(found(index, "renamed"), Nil)
    }
  }
}
