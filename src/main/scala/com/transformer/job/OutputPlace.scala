package com.transformer.job

import com.transformer.core.PathScheme

import java.nio.file.{FileSystem, FileSystems, Files, Path}
import java.util.Locale
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** Where an output path writes on this machine, as the file system names it,
  * so two tasks' outputs are compared by the directory each writes rather
  * than by their text ([[TaskDag.build]], plans/testing/30, finding 4): made
  * absolute and normalized (`out/a/../b` is `out/b`), its longest part that
  * exists taken with its links resolved (a link to `out` is `out`), and its
  * names in lower case on a volume that does not tell case apart (macOS's
  * default: `out/T` is `out/t`). */
object OutputPlace {

  /** The names from the root `rendered` writes at, the root first; None for
    * a remote path, which v1 does not write, or text that is no path here. */
  def of(rendered: String, fs: FileSystem = FileSystems.getDefault): Option[Vector[String]] =
    if (PathScheme.isRemote(rendered)) None
    else try Some(names(fs.getPath(PathScheme.local(rendered, fs)).toAbsolutePath.normalize()))
    catch { case NonFatal(_) => None }

  private def names(p: Path): Vector[String] = {
    var existing: Path = p
    var rest = List.empty[String]
    while (existing != null && !Files.exists(existing)) {
      rest = Option(existing.getFileName).map(_.toString).toList ++ rest
      existing = existing.getParent
    }
    val resolved =
      if (existing == null) p
      else try rest.foldLeft(existing.toRealPath())(_ resolve _) catch { case NonFatal(_) => p }
    val all = Option(resolved.getRoot).map(_.toString).toVector ++ resolved.iterator().asScala.map(_.toString)
    if (existing != null && ignoresCase(existing)) all.map(_.toLowerCase(Locale.ROOT)) else all
  }

  /** Whether the volume `dir` is on takes two names that differ only by case
    * for one file: asked of the nearest directory from `dir` up whose name
    * holds a letter, by whether that name with its case changed is the same
    * file. */
  private def ignoresCase(dir: Path): Boolean =
    Iterator.iterate(dir.toAbsolutePath)(_.getParent).takeWhile(_ != null)
      .find(d => Option(d.getFileName).exists(_.toString.exists(_.isLetter)))
      .exists { d =>
        val name = d.getFileName.toString
        val other = d.resolveSibling(name.map(c => if (c.isUpper) c.toLower else c.toUpper))
        try Files.exists(other) && Files.isSameFile(d, other) catch { case NonFatal(_) => false }
      }
}
