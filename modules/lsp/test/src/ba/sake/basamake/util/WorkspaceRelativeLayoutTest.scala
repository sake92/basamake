package ba.sake.basamake.util

import ba.sake.basamake.RepoRoot
import munit.FunSuite

class WorkspaceRelativeLayoutTest extends FunSuite {

  private val workspace = RepoRoot.path / "tmp" / "my ws (1)"
  private val layout = WorkspaceRelativeLayout(workspace)
  private val uriRoot = workspace.toNIO.toUri.toString.stripSuffix("/")

  test("plain paths inside the workspace become relative") {
    assertEquals(
      layout.relativize(s"pairing: ${workspace / "src" / "A.scala"} <- ${workspace / "out" / "A.semanticdb"}"),
      "pairing: src/A.scala <- out/A.semanticdb"
    )
  }

  test("file URIs inside the workspace become relative, in both slash forms") {
    val singleSlash = uriRoot.replace("file://", "file:")
    assertEquals(layout.relativize(s"didOpen: $uriRoot/src/A.scala"), "didOpen: src/A.scala")
    assertEquals(layout.relativize(s"didOpen: $singleSlash/src/A.scala"), "didOpen: src/A.scala")
  }

  test("the workspace root itself stays absolute") {
    val messages = List(s"root: $workspace", s"root: $workspace/", s"target $uriRoot/?id=main", s"target $uriRoot/")
    messages.foreach(m => assertEquals(layout.relativize(m), m))
  }

  test("paths outside the workspace stay absolute") {
    val messages = List(s"$workspace-other/A.scala", s"/mnt$workspace/A.scala", "/usr/lib/jvm/src.zip")
    messages.foreach(m => assertEquals(layout.relativize(m), m))
  }
}
