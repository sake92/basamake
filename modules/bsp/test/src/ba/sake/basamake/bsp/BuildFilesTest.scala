package ba.sake.basamake.bsp

import munit.FunSuite

class BuildFilesTest extends FunSuite {

  private def check(marker: Option[os.RelPath])(expected: (String, Boolean)*): Unit = {
    val root = os.temp.dir(prefix = "build-files-")
    try {
      marker.foreach(m => os.write(root / m, "", createFolders = true))
      val moduleDirs = Set(root, root / "app", root / "app" / "src" / "main" / "scala")
      expected.foreach { case (file, isBuildFile) =>
        assertEquals(BuildFiles.isBuildFile(root / os.RelPath(file), root, moduleDirs), isBuildFile, file)
      }
    } finally os.remove.all(root)
  }

  test("sbt: *.sbt of the modules, and everything in project/") {
    check(Some(os.rel / "build.sbt"))(
      "build.sbt" -> true,
      "app/build.sbt" -> true,
      "project/build.properties" -> true,
      "project/plugins.sbt" -> true,
      "project/Codegen.scala" -> true,
      "project/src/main/scala/Deps.scala" -> true,
      "project/versions.json" -> true,
      "project/project/plugins.sbt" -> true,
      "project/target/active.json" -> false,
      "project/target/scala-2.12/sbt-1.0/sync/copy-resource" -> false,
      "project/project/target/active.json" -> false,
      "project/.Codegen.scala.swp" -> false,
      "project/Codegen.scala~" -> false,
      "app/src/main/scala/Main.scala" -> false,
      "app/src/main/resources/app.properties" -> false,
      "app/src/sbt-test/a/b/build.sbt" -> false,
      "../other/build.sbt" -> false
    )
  }

  test("Mill: build.mill, package.mill, helpers and mill-build/") {
    check(Some(os.rel / "build.mill"))(
      "build.mill" -> true,
      "new-module/package.mill" -> true,
      "app/versions.mill" -> true,
      "build.mill.yaml" -> true,
      "app/package.mill.yaml" -> true,
      "mill-build/src/Codegen.scala" -> true,
      ".mill-version" -> true,
      "out/mill-build/build.mill" -> false,
      "app/src/main/scala/Main.scala" -> false
    )
  }

  test("a folder named project is a normal one in other builds") {
    check(Some(os.rel / "deder.pkl"))("deder.pkl" -> true, "project/src/Main.scala" -> false, "app/config.yaml" -> false)
  }
}
