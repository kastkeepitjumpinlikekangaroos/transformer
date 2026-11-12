package com.transformer.read.csv

import com.transformer.core.PathScheme

import java.nio.file.{FileSystem, FileSystems, Files, InvalidPathException, Path}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The files a path names: a file, every visible file directly inside a
  * directory, or the files a pattern like `data/'*'.csv` or `dir/'**'/'*'.csv`
  * matches, sorted, each absolute.
  *
  * A path is a pattern only where its author wrote one (plans/testing/30,
  * decision 1): a path that names a file or a directory that exists is that
  * file or directory, whatever characters its name holds, and only one that
  * names nothing is read as a pattern (`*`, `?`, `[...]`, `{a,b}`, in the
  * syntax of [[FileSystem.getPathMatcher]]). The directory a relative path
  * resolves under, `base`, is never a pattern: a job under `Projects [work]/`
  * reads `data/users.csv` there, where the whole path read as a pattern
  * matched no file.
  *
  * A `file://` path is its local path, and a path with another scheme
  * (`gs://`, `s3a://`) is refused ([[PathScheme]]).
  *
  * A pattern's directories are separated by `/` on every system, and by the
  * file system's own separator too. Its leading directories that hold no
  * pattern character are where the walk starts; the rest is matched against
  * each file's path below that directory. A matched file or a listed one
  * whose name starts with `.` or `_` is skipped (macOS's `.DS_Store`, Hadoop's
  * `.crc` sidecars, a run's `_run.json`), as Spark and Hadoop skip them; a
  * path that names such a file is read.
  */
object PathGlob {

  /** The files `pathOrGlob` names, a relative one under the working directory. */
  def expand(pathOrGlob: String): Seq[Path] = expand(None, pathOrGlob)

  /** The files `path` names. `base`, when given, is the directory a relative
    * `path` resolves under, and is read as it is; an absolute `path` that
    * starts with it keeps it literal too, as a job's input path joined to its
    * job directory does. The file system is `base`'s, or the default one. */
  def expand(base: Option[Path], path: String): Seq[Path] = {
    val fs = base.fold(FileSystems.getDefault)(_.getFileSystem)
    val (root, written) = split(fs, base, PathScheme.local(path, fs))
    parse(root, written) match {
      case Some(p) if Files.isDirectory(p) => listed(p)
      case Some(p) if Files.exists(p) => Seq(p)
      case _ if hasGlobChars(written) => matched(fs, root, written)
      case _ => Seq.empty
    }
  }

  /** Whether `s` holds a character a pattern gives a meaning to. */
  def hasGlobChars(s: String): Boolean =
    s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0 || s.indexOf('{') >= 0

  /** The directory `path` starts from, read as it is, and what follows it as
    * written: under `base` for a relative path or one that starts with it,
    * under its own root for another absolute path, and under the working
    * directory for a relative path with no base. */
  private def split(fs: FileSystem, base: Option[Path], path: String): (Path, String) = {
    val anchored = base.map(_.toAbsolutePath.normalize()).flatMap { b =>
      val prefix = b.toString
      val separators = Seq("/", fs.getSeparator).distinct
      if (path == prefix) Some(b -> "")
      else separators.collectFirst { case s if path.startsWith(prefix + s) => b -> path.substring(prefix.length + s.length) }
    }
    anchored.getOrElse {
      absoluteRoot(fs, path) match {
        case Some(root) => root -> path.substring(math.min(path.length, rootLength(fs, path, root)))
        case None => base.getOrElse(fs.getPath("")).toAbsolutePath.normalize() -> path
      }
    }
  }

  /** Whether `path`, a pattern or not, is absolute on `fs`. */
  def isAbsolute(fs: FileSystem, path: String): Boolean = absoluteRoot(fs, path).isDefined

  /** The root of `path` when it is absolute: asked of the part before any
    * pattern character, as the whole, holding a `*`, is no path on Windows. */
  private def absoluteRoot(fs: FileSystem, path: String): Option[Path] = {
    val lead = try Some(fs.getPath(literalLead(fs, path))) catch { case _: InvalidPathException => None }
    lead.filter(_.isAbsolute).flatMap(p => Option(p.getRoot))
  }

  /** The leading part of `path` before its first pattern character, cut back
    * to the last separator before it. */
  private def literalLead(fs: FileSystem, path: String): String = {
    val firstGlob = path.indexWhere(c => c == '*' || c == '?' || c == '[' || c == '{')
    if (firstGlob < 0) path
    else {
      val before = path.substring(0, firstGlob)
      val cut = math.max(before.lastIndexOf('/'), before.lastIndexOf(fs.getSeparator))
      if (cut < 0) "" else before.substring(0, cut + 1)
    }
  }

  /** How many characters of `path` its root `root` takes: `/`, or `C:\`. */
  private def rootLength(fs: FileSystem, path: String, root: Path): Int = {
    val r = root.toString
    if (path.startsWith(r)) r.length
    else {
      // A root written with the other separator (`C:/` for `C:\`).
      val alt = r.replace(fs.getSeparator, "/")
      if (path.startsWith(alt)) alt.length else r.length
    }
  }

  /** `written` resolved under `root`, normalized; None when it is no path
    * on this file system (a `*` on Windows). */
  private def parse(root: Path, written: String): Option[Path] =
    try Some(root.resolve(written).toAbsolutePath.normalize())
    catch { case _: InvalidPathException => None }

  /** The visible regular files directly inside `dir`. */
  private def listed(dir: Path): Seq[Path] = {
    val stream = Files.list(dir)
    try stream.iterator().asScala
      .filter(Files.isRegularFile(_))
      .filterNot(isHidden)
      .toVector
      .sortBy(_.toString)
    finally stream.close()
  }

  /** The visible regular files under `root` that the pattern `written`
    * matches: its leading directories with no pattern character join `root`
    * as they are, and the rest is matched against each file's path below
    * them. */
  private def matched(fs: FileSystem, root: Path, written: String): Seq[Path] = {
    val segments = written.split(if (fs.getSeparator == "/") "/" else "[/\\\\]", -1).toVector
    val firstGlob = segments.indexWhere(hasGlobChars)
    val start = segments.take(firstGlob).foldLeft(root)((dir, s) => if (s.isEmpty) dir else dir.resolve(s))
      .toAbsolutePath.normalize()
    val pattern = segments.drop(firstGlob).mkString("/")
    if (!Files.isDirectory(start)) return Seq.empty
    val matcher = fs.getPathMatcher(s"glob:$pattern")
    // A start that is a link to a directory is walked as that directory, its
    // files keeping the spelling the path was written with: the walk follows
    // no link, so a pattern under a linked data directory matched nothing.
    val walked = if (Files.isSymbolicLink(start)) start.toRealPath() else start
    val results = mutable.ArrayBuffer.empty[Path]
    val stream = Files.walk(walked)
    try {
      val it = stream.iterator()
      while (it.hasNext) {
        val p = it.next()
        val rel = walked.relativize(p)
        if (Files.isRegularFile(p) && !isHidden(p) && matcher.matches(rel)) results += start.resolve(rel)
      }
    } finally stream.close()
    results.sortBy(_.toString).toVector
  }

  /** `path` made absolute against the working directory of `fs` and
    * normalized up to its first pattern character, the rest as written: a
    * pattern is no path on Windows, where the whole was kept relative. */
  def absolute(fs: FileSystem, path: String): String = {
    val lead = literalLead(fs, path)
    val rest = path.substring(lead.length)
    val p = fs.getPath(lead).toAbsolutePath.normalize().toString
    if (rest.isEmpty) p else p.stripSuffix(fs.getSeparator) + fs.getSeparator + rest
  }

  private def isHidden(p: Path): Boolean = {
    val name = p.getFileName.toString
    name.startsWith(".") || name.startsWith("_")
  }
}
