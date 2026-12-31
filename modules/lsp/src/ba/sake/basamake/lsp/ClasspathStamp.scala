package ba.sake.basamake.lsp

import java.io.IOException
import java.nio.file.{FileVisitResult, Files, Path, SimpleFileVisitor}
import java.nio.file.attribute.BasicFileAttributes

/** Changes when a class on the classpath does. Made from paths, modification times and sizes, without
  * reading the files. */
private[lsp] final case class ClasspathStamp private (files: Int, hash: Long)

private[lsp] object ClasspathStamp {

  def apply(classpath: List[os.Path]): ClasspathStamp = {
    var files = 0
    var hash = 0L
    def add(path: Path, attrs: BasicFileAttributes): Unit = {
      files += 1
      // a sum, since the order of files in a folder is not fixed
      hash += scala.util.hashing.MurmurHash3.productHash((path, attrs.lastModifiedTime(), attrs.size())).toLong * 0x9E3779B97F4A7C15L
    }
    classpath.foreach { entry =>
      Files.walkFileTree(entry.toNIO, new SimpleFileVisitor[Path] {
        override def visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult = {
          val name = path.getFileName.toString
          if (name.endsWith(".class") || name.endsWith(".tasty") || name.endsWith(".jar")) add(path, attrs)
          FileVisitResult.CONTINUE
        }
        // missing entries, and files deleted by a running compile
        override def visitFileFailed(path: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
        override def postVisitDirectory(dir: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
      })
    }
    new ClasspathStamp(files, hash)
  }
}
