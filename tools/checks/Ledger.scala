package com.transformer.tools.checks

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.jdk.CollectionConverters._

/** A target of a run that did not pass, and what it was: `FAILED`,
  * `TIMEOUT`, `FLAKY`, `FAILED_TO_BUILD` or `NO_STATUS` (and an example's own
  * name, or `bazel` when the command failed with no target to blame). */
final case class Red(label: String, status: String)

/** The target of a run that took the largest share of its timeout: its
  * longest attempt (a sharded target's slowest shard) in seconds, and the
  * timeout Bazel gave it. */
final case class Slowest(label: String, seconds: Long, timeoutSeconds: Long) {
  def percent: Long = if (timeoutSeconds <= 0) 0 else math.round(100.0 * seconds / timeoutSeconds)
  def text: String = s"$label $seconds/${timeoutSeconds}s $percent%"
}

/** One run of a check, a line of the ledger: when it finished (UTC), the
  * commit, whether the tree held changes other than the ledger's, the check,
  * a campaign's base seed and seed count (a chaos run's seed), the test jobs
  * Bazel ran at once when the runner set them (`--alone`: one), the targets
  * that were not green, the seconds the tests took, the target nearest its
  * timeout, and a coverage run's share of lines run by scope
  * (`engine=96.4,cli=96.3,...`). */
final case class Entry(
    utc: Instant,
    commit: String,
    dirty: Boolean,
    check: String,
    seed: Option[Long],
    seeds: Option[Int],
    jobs: Option[Int],
    red: Vector[Red],
    seconds: Long,
    slowest: Option[Slowest],
    lines: Option[String] = None) {
  def green: Boolean = red.isEmpty
  def outcome: String = if (green) "green" else "red " + red.map(r => s"${r.label}=${r.status}").mkString(" ")
}

/** `tools/checks/ledger.tsv`: a line a run, appended by the runner and never
  * by hand, committed with the round it records (docs/testing.md, "The
  * opt-in checks"). */
object Ledger {

  val Columns: Vector[String] =
    Vector("utc", "commit", "tree", "check", "seed", "seeds", "jobs", "outcome", "seconds", "slowest", "lines")
  val Header: String = Columns.mkString("\t")

  def format(e: Entry): String = Vector(
    e.utc.truncatedTo(ChronoUnit.SECONDS).toString,
    e.commit,
    if (e.dirty) "dirty" else "clean",
    e.check,
    e.seed.fold("-")(_.toString),
    e.seeds.fold("-")(_.toString),
    e.jobs.fold("-")(_.toString),
    e.outcome,
    e.seconds.toString,
    e.slowest.fold("-")(_.text),
    e.lines.getOrElse("-")).mkString("\t")

  private val SlowestText = """(\S+) (\d+)/(\d+)s (\d+)%""".r
  private val LinesText = """[a-z][a-z/]*=(\d+\.\d|-)(,[a-z][a-z/]*=(\d+\.\d|-))*""".r
  private val Commit = "[0-9a-f]{40}".r

  /** Line `number` of a ledger, read strictly: a line that is not what
    * [[format]] writes is an error naming it. */
  def parse(line: String, number: Int): Entry = {
    def bad(why: String): Nothing = throw new IllegalArgumentException(s"ledger line $number: $why: $line")
    val f = line.split("\t", -1)
    if (f.length != Columns.length) bad(s"${f.length} fields, not ${Columns.length}")
    def optional[T](s: String, read: String => Option[T], what: String): Option[T] =
      if (s == "-") None else Some(read(s).getOrElse(bad(s"$what '$s'")))
    val utc = scala.util.Try(Instant.parse(f(0))).getOrElse(bad(s"a time '${f(0)}'"))
    if (!Commit.matches(f(1))) bad(s"a commit '${f(1)}'")
    val dirty = f(2) match {
      case "clean" => false
      case "dirty" => true
      case other => bad(s"a tree '$other'")
    }
    if (f(3).isEmpty || f(3).exists(_.isWhitespace)) bad(s"a check '${f(3)}'")
    val red =
      if (f(7) == "green") Vector.empty
      else if (f(7).startsWith("red ")) f(7).drop(4).split(" ").toVector.map { item =>
        item.lastIndexOf('=') match {
          case i if i > 0 && i < item.length - 1 => Red(item.take(i), item.drop(i + 1))
          case _ => bad(s"a red target '$item'")
        }
      }
      else bad(s"an outcome '${f(7)}'")
    val slowest = f(9) match {
      case "-" => None
      case SlowestText(label, s, t, _) => Some(Slowest(label, s.toLong, t.toLong))
      case other => bad(s"a slowest target '$other'")
    }
    val lines = f(10) match {
      case "-" => None
      case l @ LinesText(_*) => Some(l)
      case other => bad(s"a coverage's lines '$other'")
    }
    Entry(utc, f(1), dirty, f(3), optional(f(4), _.toLongOption, "a seed"), optional(f(5), _.toIntOption, "a seed count"),
      optional(f(6), _.toIntOption, "a job count"), red, f(8).toLongOption.getOrElse(bad(s"seconds '${f(8)}'")), slowest,
      lines)
  }

  /** Every entry of `file`, none when it does not exist; a file whose first
    * line is not [[Header]] is refused. */
  def read(file: Path): Vector[Entry] =
    if (!Files.exists(file)) Vector.empty
    else {
      val lines = Files.readAllLines(file, StandardCharsets.UTF_8).asScala.toVector
      if (lines.headOption.forall(_ != Header))
        throw new IllegalArgumentException(s"$file does not start with the ledger's header:\n$Header")
      lines.zipWithIndex.drop(1).filter(_._1.nonEmpty).map { case (l, i) => parse(l, i + 1) }
    }

  /** Appends `e` to `file`, writing the header first when the file is new. */
  def append(file: Path, e: Entry): Unit = {
    if (!Files.exists(file)) { val _ = Files.writeString(file, Header + "\n", StandardCharsets.UTF_8) }
    val _ = Files.writeString(file, format(e) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND)
  }
}
