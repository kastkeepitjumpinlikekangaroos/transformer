package com.transformer.tools.checks

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import scala.jdk.CollectionConverters._

/** What the runner and `status` ask of the repository's history. */
trait History {

  /** The commit checked out. */
  def head: String

  /** Whether the tree holds a change, other than the ledger's, that the
    * commit does not: what a run then tests is not the commit. */
  def dirty: Boolean

  /** How many commits after `commit`, up to [[head]], touch `src/main`; None
    * when `commit` is not an ancestor of [[head]] (a run on another branch). */
  def mainCommitsSince(commit: String): Option[Int]

  /** How many commits after `commit`, up to [[head]], touch a file a check
    * could read: anything but what [[History.Inert]] and
    * [[History.InertMarkdown]] leave out. None as for [[mainCommitsSince]]. */
  def changesSince(commit: String): Option[Int]

  /** The commits after `ref`, up to [[head]], oldest first, that touch
    * `src/main` and no file under `src/test`, as (sha, subject). */
  def untested(ref: String): Vector[(String, String)]
}

object History {
  /** What no check reads: the plans and the ledger itself. (The website is
    * read: docs:readme_blocks_test holds its commands and copies.) */
  val Inert: Vector[String] = Vector("plans", "tools/checks/ledger.tsv")

  /** The Markdown files a test reads, each exported by the root BUILD file
    * (README.md's tables, gotchas.md's ledger of rules): every other Markdown
    * file is prose no check reads ([[InertMarkdown]]), which
    * `checks_test` holds to the root BUILD file's exports. */
  val ReadMarkdown: Vector[String] = Vector("README.md", "docs/gotchas.md")

  /** Every Markdown file but [[ReadMarkdown]]. */
  val InertMarkdown: String = "every *.md but " + ReadMarkdown.mkString(" and ")
}

/** [[History]] read with `git` in `repo`. */
final class Git(repo: Path, ledger: String) extends History {

  private def git(args: String*): (Int, Vector[String]) = {
    val p = new ProcessBuilder(("git" +: args).asJava).directory(repo.toFile).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    (p.waitFor(), out.linesIterator.toVector)
  }

  private def lines(args: String*): Vector[String] = git(args: _*) match {
    case (0, out) => out
    case (code, out) => throw new IllegalStateException(s"git ${args.mkString(" ")} exited $code:\n${out.mkString("\n")}")
  }

  def head: String = lines("rev-parse", "HEAD").head.trim

  def dirty: Boolean = lines("status", "--porcelain").exists(l => l.drop(3).trim != ledger)

  def mainCommitsSince(commit: String): Option[Int] =
    if (git("merge-base", "--is-ancestor", commit, "HEAD")._1 != 0) None
    else Some(lines("rev-list", "--count", s"$commit..HEAD", "--", "src/main").head.trim.toInt)

  def changesSince(commit: String): Option[Int] =
    if (git("merge-base", "--is-ancestor", commit, "HEAD")._1 != 0) None
    else {
      val read = Vector("rev-list", s"$commit..HEAD", "--", ".") ++ History.Inert.map(p => s":(exclude)$p") :+ ":(exclude,glob)**/*.md"
      val markdown = Vector("rev-list", s"$commit..HEAD", "--") ++ History.ReadMarkdown
      Some((lines(read: _*) ++ lines(markdown: _*)).map(_.trim).filter(_.nonEmpty).distinct.size)
    }

  def untested(ref: String): Vector[(String, String)] =
    lines("log", "--reverse", "--format=%H%x09%s", s"$ref..HEAD", "--", "src/main").flatMap { line =>
      val (sha, subject) = line.span(_ != '\t')
      val files = lines("show", "--name-only", "--format=", sha)
      if (files.exists(_.startsWith("src/test/"))) None else Some(sha -> subject.drop(1))
    }
}
