package com.transformer.read.csv

import org.junit.Assert._
import org.junit.Test

import java.nio.file.{FileSystems, Files, Path, Paths}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** What a path names (plans/testing/30, decision 1): a path that names a
  * file or a directory is that file or directory whatever its name holds, the
  * directory a relative path resolves under is never a pattern, and only a
  * path that names nothing is read as one. */
class PathGlobTest {

  private def file(p: Path, text: String = "x\n1\n"): Path = {
    Files.createDirectories(p.getParent)
    Files.writeString(p, text)
  }

  /** Each character a pattern gives a meaning to, in a directory's name. */
  private val GlobNames = Seq("Projects [work]", "a]b", "Projects {work}", "a}b", "a{b,c}", "star*dir", "what?dir")

  /** A file whose name holds a pattern character is read as itself, where
    * `users[1].csv` was read as the pattern for `users1.csv` and matched
    * nothing. */
  @Test def aPathThatNamesAFileIsThatFileWhateverItsNameHolds(): Unit = {
    val dir = Files.createTempDirectory("glob-file-")
    Seq("users[1].csv", "a{b}.csv", "a]b.csv", "c*.csv", "q?.csv").foreach { name =>
      val f = file(dir.resolve(name))
      assertEquals(name, Seq(f), PathGlob.expand(f.toString))
      assertEquals(name, Seq(f), PathGlob.expand(Some(dir), name))
    }
  }

  /** A directory whose name holds a pattern character is listed as itself,
    * and the directory a path resolves under is never a pattern, whether the
    * path is relative or joined to it already. */
  @Test def aDirectoryWhoseNameHoldsAPatternCharacterIsThatDirectory(): Unit = {
    val root = Files.createTempDirectory("glob-dir-")
    GlobNames.foreach { name =>
      val base = root.resolve(name).resolve("job")
      val users = file(base.resolve("data/users.csv"))
      val events = Seq(file(base.resolve("data/events/e1.csv")), file(base.resolve("data/events/e2.csv")))
      assertEquals(name, Seq(users), PathGlob.expand(Some(base), "data/users.csv"))
      assertEquals(name, Seq(users), PathGlob.expand(Some(base), base.toString + "/data/users.csv"))
      assertEquals(name, Seq(users), PathGlob.expand(users.toString))
      assertEquals(name, events, PathGlob.expand(Some(base), "data/events/*.csv"))
      assertEquals(name, events, PathGlob.expand(Some(base), base.toString + "/data/events/*.csv"))
      assertEquals(name, events, PathGlob.expand(Some(base), "data/events"))
      assertEquals(name, events, PathGlob.expand(base.resolve("data/events").toString))
    }
  }

  /** A pattern under a directory whose name a pattern would match another
    * directory by reads its own files only: `star*dir` read as a pattern
    * matched `starXdir` too, and a job read a stranger's files beside its
    * own. */
  @Test def aBaseDirectoryNeverMatchesAnotherDirectory(): Unit = {
    val root = Files.createTempDirectory("glob-decoy-")
    Seq("star*dir" -> "starXdir", "what?dir" -> "whatXdir").foreach { case (name, decoy) =>
      val own = file(root.resolve(name).resolve("data/e.csv"))
      file(root.resolve(decoy).resolve("data/e.csv"))
      assertEquals(name, Seq(own), PathGlob.expand(Some(root.resolve(name)), "data/*.csv"))
      assertEquals(name, Seq(own), PathGlob.expand(Some(root.resolve(name)), root.resolve(name).toString + "/data/*.csv"))
    }
  }

  /** What a relative path with no base resolves under: the working
    * directory, as before. */
  @Test def aRelativePathWithNoBaseResolvesUnderTheWorkingDirectory(): Unit = {
    val cwd = Paths.get("").toAbsolutePath.normalize()
    assertEquals(PathGlob.expand(cwd.toString), PathGlob.expand("."))
    assertEquals(Seq.empty, PathGlob.expand("no-such-file-anywhere-*.csv"))
  }

  /** Whether a path is absolute is asked of its part before any pattern
    * character. */
  @Test def absolutenessIsAskedOfTheLiteralLead(): Unit = {
    val fs = FileSystems.getDefault
    assertTrue(PathGlob.isAbsolute(fs, "/data/*.csv"))
    assertTrue(PathGlob.isAbsolute(fs, "/*.csv"))
    assertFalse(PathGlob.isAbsolute(fs, "data/*.csv"))
    assertFalse(PathGlob.isAbsolute(fs, "*.csv"))
    assertFalse(PathGlob.isAbsolute(fs, "[a]/x.csv"))
  }

  /** The rule changes what a path matched before only where it adds a match
    * to a path that matched nothing, or where a pattern also names a file or a
    * directory that exists, which decision 1 says is that file. Every other
    * path, of a tree with no pattern character above it, names what the
    * rule as it was named: [[OldRule]], copied from 42f9bef. */
  @Test def noPathThatMatchedBeforeMatchesDifferentlyButOneThatNamesAFile(): Unit = {
    val root = Files.createTempDirectory("glob-old-")
    Seq("a.csv", "b.csv", "_hidden.csv", ".dot.csv", "x1.csv", "x2.csv", "x[1].csv", "c.parquet",
      "sub/c.csv", "sub/_d.csv", "sub/deep/d.csv", "sub/deep/e.csv", "s1/f.csv", "s2/g.csv", "[s]/h.csv",
      "set/a.csv", "set/b.csv", "set/{a,b}.csv").foreach(n => file(root.resolve(n)))
    val written = Seq("a.csv", "*.csv", "?.csv", "x?.csv", "x[12].csv", "x[1].csv", "x[!1].csv", "{a,b}.csv",
      "*.{csv,parquet}", "_hidden.csv", ".dot.csv", "missing.csv", "missing*.csv", "sub", "sub/", "sub/*.csv",
      "sub/**", "sub/**/*.csv", "**/*.csv", "**", "sub/deep", "sub/deep/*", "s?/*.csv", "s[12]/*.csv", "[s]/h.csv",
      "[s]/*.csv", "*/*.csv", "../" + root.getFileName + "/*.csv", "./a.csv", "./sub/*.csv", "sub/../a.csv",
      "set/{a,b}.csv", "set/*.csv", "")
    val differ = mutable.ArrayBuffer.empty[String]
    written.foreach { w =>
      val path = if (w.isEmpty) root.toString else root.toString + "/" + w
      val before = OldRule.expand(path)
      val after = PathGlob.expand(path)
      assertEquals(w, after, PathGlob.expand(Some(root), w))
      if (before != after) {
        val namesAFile = Files.exists(root.resolve(w))
        assertTrue(s"'$w' matched $before and now matches $after, though it names no file",
          namesAFile || before.isEmpty)
        differ += w
      }
    }
    // The paths whose reading the rule changed: two patterns that also name
    // a file, and one that matched nothing.
    assertEquals(Seq("x[1].csv", "[s]/h.csv", "set/{a,b}.csv"), differ.toSeq)
  }

  /** The rule as it was at 42f9bef: the whole path a pattern when it held a
    * pattern character anywhere. The reference for the test above. */
  private object OldRule {
    def expand(pathOrGlob: String): Seq[Path] = {
      if (!hasGlobChars(pathOrGlob)) {
        val p = Paths.get(pathOrGlob).toAbsolutePath.normalize()
        if (Files.isDirectory(p)) {
          val stream = Files.list(p)
          try stream.iterator().asScala.filter(Files.isRegularFile(_)).filterNot(isHidden).toVector.sortBy(_.toString)
          finally stream.close()
        } else if (Files.exists(p)) Seq(p)
        else Seq.empty
      } else {
        val (base, pattern) = splitBase(pathOrGlob)
        val matcher = FileSystems.getDefault.getPathMatcher(s"glob:$pattern")
        val basePath = Paths.get(base).toAbsolutePath.normalize()
        if (!Files.exists(basePath)) return Seq.empty
        val results = mutable.ArrayBuffer.empty[Path]
        val stream = Files.walk(basePath)
        try {
          val it = stream.iterator()
          while (it.hasNext) {
            val p = it.next()
            if (Files.isRegularFile(p) && !isHidden(p) && matcher.matches(basePath.relativize(p))) results += p
          }
        } finally stream.close()
        results.sortBy(_.toString).toVector
      }
    }

    private def isHidden(p: Path): Boolean = {
      val name = p.getFileName.toString
      name.startsWith(".") || name.startsWith("_")
    }

    private def hasGlobChars(s: String): Boolean =
      s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0 || s.indexOf('{') >= 0

    private def splitBase(pat: String): (String, String) = {
      val segments = pat.split('/')
      val firstGlob = segments.indexWhere(hasGlobChars)
      if (firstGlob <= 0) (".", pat)
      else {
        val base = segments.take(firstGlob).mkString("/")
        val rest = segments.drop(firstGlob).mkString("/")
        (if (base.isEmpty) "/" else base, rest)
      }
    }
  }

  /** A path that is the base itself lists it; an empty segment before a
    * pattern is passed over; and on a file system whose separator is a
    * backslash, a path joined to the base with one is under it, and a root
    * written with forward slashes is that root. (plans/testing/33, W2) */
  @Test def aPathIsUnderTheBaseOrItsRootWhicheverSeparatorItIsWrittenWith(): Unit = {
    val dir = Files.createTempDirectory("glob-edges-")
    val a = file(dir.resolve("sub/a.csv"))
    assertEquals(Seq(a), PathGlob.expand(Some(dir.resolve("sub")), dir.resolve("sub").toString))
    assertEquals(Seq(a), PathGlob.expand(Some(dir), "sub//*.csv"))
    val windows = com.google.common.jimfs.Jimfs.newFileSystem(com.google.common.jimfs.Configuration.windows())
    val work = Files.createDirectories(windows.getPath("C:\\work"))
    val x = file(work.resolve("x.csv"))
    val y = file(windows.getPath("C:\\other\\y.csv"))
    assertEquals(Seq(x), PathGlob.expand(Some(work), "C:\\work\\x.csv"))
    assertEquals(Seq(y), PathGlob.expand(Some(work), "C:/other/y.csv"))
  }
}
