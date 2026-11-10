package com.transformer.tools.checks

/** What `status` reports: for each check, the last commit it ran green at on
  * a clean tree and how many commits touching `src/main` have landed since,
  * with its last run; then the commits since a ref that touch `src/main` and
  * no file under `src/test`. A report, not a gate: a round closes when every
  * check is green at HEAD (docs/conventions.md). */
object Status {

  /** A check's line: its last green run on a clean tree; the commits since
    * that run's commit that touch `src/main`, and those that touch anything a
    * check reads (each None when there is no such run, or its commit is not
    * an ancestor of HEAD); and its last run of all. */
  final case class Line(
      check: String,
      lastGreen: Option[Entry],
      mainCommitsSince: Option[Int],
      changesSince: Option[Int],
      last: Option[Entry]) {
    /** Green at HEAD: nothing a check reads has changed since its last green
      * run, and no run since was red. */
    def current: Boolean = changesSince.contains(0) && last.exists(_.green)
  }

  /** A line for each of `checks`, in their order, then for each other check
    * the ledger names, in the order it first appears. */
  def lines(checks: Seq[String], ledger: Seq[Entry], history: History): Vector[Line] = {
    val named = (checks ++ ledger.map(_.check)).distinct
    named.toVector.map { check =>
      val runs = ledger.filter(_.check == check)
      val green = runs.filter(e => e.green && !e.dirty).lastOption
      Line(check, green, green.flatMap(e => history.mainCommitsSince(e.commit)),
        green.flatMap(e => history.changesSince(e.commit)), runs.lastOption)
    }
  }

  def render(lines: Seq[Line], untested: Seq[(String, String)], since: String, head: String): String = {
    val b = new StringBuilder
    val width = (lines.map(_.check.length) :+ 5).max
    b ++= s"At ${head.take(10)}: ${lines.count(_.current)} of ${lines.size} checks green at HEAD " +
      s"(nothing but ${History.Inert.mkString(", ")} or ${History.InertMarkdown} changed since their last green run).\n\n"
    b ++= s"${"check".padTo(width, ' ')}  at HEAD  last green at                       src/main commits since  last run\n"
    lines.foreach { l =>
      val green = l.lastGreen.fold("never")(e => s"${e.commit.take(10)} ${e.utc}")
      val since = l.lastGreen.fold("-")(_ => l.mainCommitsSince.fold("not an ancestor")(_.toString))
      val last = l.last.fold("-") { e =>
        val outcome = if (e.green) "green" else s"red (${e.red.size})"
        s"$outcome ${e.commit.take(10)}${if (e.dirty) " dirty" else ""}"
      }
      val current = if (l.current) "yes" else "no"
      b ++= s"${l.check.padTo(width, ' ')}  ${current.padTo(7, ' ')}  ${green.padTo(34, ' ')}  ${since.padTo(22, ' ')}  $last\n"
    }
    b ++= s"\nCommits since $since that touch src/main and no file under src/test (a report, not a gate):\n"
    if (untested.isEmpty) b ++= "  none\n"
    else untested.foreach { case (sha, subject) => b ++= s"  ${sha.take(10)} $subject\n" }
    b.result()
  }
}
