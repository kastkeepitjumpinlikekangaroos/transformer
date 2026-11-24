package com.transformer.tools.coverage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

/** A disposition of an item no test can reach: its file under the engine's
  * root (`sql/exec/SortExec.scala`), the text of the item's first line, and
  * the reason no test reaches it. It covers every item of that file whose
  * first line has that text. */
final case class Unreached(file: String, text: String, reason: String) {
  def covers(item: Item): Boolean = item.file == file && item.text == text

  /** An item a race takes in some runs and not others: never stale. */
  def flaky: Boolean = reason.startsWith("Flaky:")
}

/** `tools/coverage/unreached.tsv` (docs/testing.md, "Coverage"): a header,
  * then a disposition a line, its fields `file`, `line` and `reason`
  * separated by tabs. A line starting with `#` is a comment. An entry that
  * covers no item of a run is stale and fails the run, as a stale skip does;
  * one whose text is on no line of its file is stale without a run. */
object Unreached {

  val Header: String = Seq("file", "line", "reason").mkString("\t")

  def read(path: Path): Vector[Unreached] =
    if (!Files.exists(path)) Vector.empty
    else {
      val lines = Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector
      if (lines.headOption.forall(_ != Header)) throw new IllegalArgumentException(s"$path does not start with:\n$Header")
      lines.zipWithIndex.drop(1).flatMap { case (line, i) =>
        if (line.isEmpty || line.startsWith("#")) None
        else
          line.split("\t", -1) match {
            case Array(file, text, reason) if file.nonEmpty && text.trim.nonEmpty && reason.trim.nonEmpty =>
              Some(Unreached(file, text.trim, reason.trim))
            case _ => throw new IllegalArgumentException(s"$path:${i + 1}: expected a file, a line's text and a reason, " +
              s"separated by tabs: $line")
          }
      }
    }

  /** The entries no item covers: each line ran since, or changed. An entry
    * whose reason starts `Flaky:` names an item a race takes in some runs
    * and not others, so it is never stale; its text must still be on a line
    * of its file ([[absent]]). */
  def stale(entries: Seq[Unreached], items: Seq[Item]): Vector[Unreached] =
    entries.filterNot(e => e.flaky || items.exists(e.covers)).toVector

  /** The entries whose text is on no line of their file (`sources` maps a
    * file to its text; a file it lacks is gone). */
  def absent(entries: Seq[Unreached], sources: String => Option[String]): Vector[Unreached] =
    entries.filterNot(e => sources(e.file).exists(_.linesIterator.exists(_.trim == e.text))).toVector
}
