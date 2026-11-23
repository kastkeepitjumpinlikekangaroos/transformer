package com.transformer.tools.coverage

import java.util.Locale

/** A scope's figures: its files and lines with code, the lines run by any
  * tier and by each (`byTier`, in [[Coverage.tiers]]' order) and by that
  * tier alone (`only`), the raw branches and those taken, the lines with a
  * hand-written conditional whose one side was never taken, the lines never
  * run, the items and those with no disposition. */
final case class Figures(
    files: Int,
    lines: Int,
    run: Int,
    byTier: Vector[Int],
    only: Vector[Int],
    branches: Int,
    taken: Int,
    sidesNeverTaken: Int,
    neverRun: Int,
    items: Int,
    undisposed: Int) {
  def percent: String = Report.percent(run, lines)
}

/** A coverage run read: the lines of every source file as all its execution
  * data together reads them (`total`), and as each tier's alone (`tiers`,
  * named), with the items and the dispositions `unreached.tsv` gives. */
final case class Coverage(
    total: Vector[SourceFile],
    tiers: Vector[(String, Vector[SourceFile])],
    items: Vector[Item],
    unreached: Vector[Unreached]) {

  private val tierRun: Vector[Set[(String, Int)]] =
    tiers.map { case (_, files) => files.flatMap(f => f.lines.filter(_.run).map(l => f.path -> l.number)).toSet }

  def disposition(item: Item): Option[Unreached] = unreached.find(_.covers(item))

  /** The engine's items with no disposition: a gap a round does not close
    * with (plans/testing/33, decision 2 (a)). */
  def undisposed: Vector[Item] = items.filter(i => Coverage.inEngine(i.file) && disposition(i).isEmpty)

  /** The dispositions no item covers. */
  def stale: Vector[Unreached] = Unreached.stale(unreached, items)

  def figures(take: String => Boolean): Figures = {
    val files = total.filter(f => take(Items.short(f.path)))
    val keys = files.flatMap(f => f.lines.map(l => (f.path, l.number, l)))
    val byTier = tierRun.map(run => keys.count { case (p, n, _) => run((p, n)) })
    val only = tierRun.indices.toVector.map { i =>
      keys.count { case (p, n, _) => tierRun(i)((p, n)) && tierRun.indices.forall(j => j == i || !tierRun(j)((p, n))) }
    }
    val its = items.filter(i => take(i.file))
    Figures(files.size, keys.size, keys.count(_._3.run), byTier, only, keys.map(_._3.branches).sum,
      keys.map(k => k._3.branches - k._3.missedBranches).sum, its.map(_.sidesNeverTaken).sum, its.map(_.neverRun).sum,
      its.size, its.count(i => Coverage.inEngine(i.file) && disposition(i).isEmpty))
  }

  /** The scopes a report and the ledger give: the engine, `gui/`, `viewer/`,
    * then each package (a directory under the engine's root). */
  def scopes: Vector[(String, String => Boolean)] = {
    val packages = total.map(f => Coverage.packageOf(Items.short(f.path))).distinct.sorted
      .filterNot(p => p == "gui" || p == "viewer")
    Vector[(String, String => Boolean)]("engine" -> Coverage.inEngine, "gui" -> (_.startsWith("gui/")),
      "viewer" -> (_.startsWith("viewer/"))) ++ packages.map(p => p -> ((f: String) => Coverage.packageOf(f) == p))
  }

  /** The engine's and each package's share of lines run, for the ledger:
    * `engine=96.4,cli=96.3,...`. */
  def ledgerFigures: String = {
    val named = scopes.filter { case (name, _) => name != "gui" && name != "viewer" }
    named.map { case (name, take) => s"$name=${Report.percent(figures(take).run, figures(take).lines).stripSuffix("%")}" }
      .mkString(",")
  }
}

object Coverage {
  /** The engine: every source but the desktop GUI's and the data viewer's. */
  def inEngine(file: String): Boolean = !file.startsWith("gui/") && !file.startsWith("viewer/")

  def packageOf(file: String): String = {
    val i = file.lastIndexOf('/')
    if (i < 0) "." else file.substring(0, i)
  }

  /** The run read: `total` and each tier's files, `sources` giving a file's
    * text under the source root (`com/transformer/...`). */
  def of(total: Vector[SourceFile], tiers: Vector[(String, Vector[SourceFile])], unreached: Vector[Unreached],
      sources: String => Option[String]): Coverage = {
    val items = total.flatMap(f => sources(f.path).fold(Vector.empty[Item])(src => Items.of(f, src)))
    Coverage(total, tiers, items, unreached)
  }
}

/** The report a coverage run writes, as Markdown. */
object Report {

  def percent(n: Int, of: Int): String =
    if (of == 0) "-" else String.format(Locale.ROOT, "%.1f%%", Double.box(100.0 * n / of))

  private def row(cells: Seq[Any]): String = cells.mkString("| ", " | ", " |")

  def markdown(c: Coverage, heading: String): String = {
    val b = new StringBuilder
    val tierNames = c.tiers.map(_._1)
    def header(first: String): Seq[String] = Seq(first, "lines", "run", "%") ++
      tierNames.map(t => s"run by $t") ++ (if (tierNames.size > 1) tierNames.map(t => s"by $t alone") else Nil) ++
      Seq("branches (raw)", "taken", "%", "sides never taken", "lines never run", "items", "with no disposition")
    def cells(first: String, f: Figures): Seq[Any] = Seq(first, f.lines, f.run, f.percent) ++ f.byTier ++
      (if (tierNames.size > 1) f.only else Nil) ++
      Seq(f.branches, f.taken, percent(f.taken, f.branches), f.sidesNeverTaken, f.neverRun, f.items,
        if (inEngineScope(first)) f.undisposed else "-")
    def table(first: String, rows: Seq[(String, Figures)]): Unit = {
      val h = header(first)
      b ++= row(h) + "\n" + row(h.indices.map(i => if (i == 0) "---" else "---:")) + "\n"
      rows.foreach { case (name, f) => b ++= row(cells(name, f)) + "\n" }
      b ++= "\n"
    }
    b ++= s"# $heading\n\n"
    b ++= "A line is run when any instruction compiled from it ran. A side never taken is a hand-written " +
      "conditional's (an `if`, a `while`, a `&&` or a `||`) whose one side no test took, among the jumps someone " +
      "wrote: not the null test scalac adds to a `==` between references, a pattern's type test or a `match`'s " +
      "switch. Raw branches count every conditional jump the compiler wrote, a `match`'s and a `lazy val`'s " +
      "included. An item is a run of lines " +
      "never run or with a side never taken; each of the engine's needs a test, a deletion or a line in " +
      "tools/coverage/unreached.tsv (docs/testing.md, \"Coverage\").\n\n"
    b ++= "## Scopes\n\n"
    table("scope", c.scopes.map { case (name, take) => name -> c.figures(take) })
    b ++= "## Files\n\n"
    table("file", c.total.map(f => Items.short(f.path)).map(p => p -> c.figures(_ == p)))
    val undisposed = c.undisposed
    b ++= s"## The engine's items with no disposition (${undisposed.size})\n\n"
    undisposed.foreach(i => b ++= item(i, None))
    val stale = c.stale
    b ++= s"## Stale dispositions (${stale.size})\n\n"
    stale.foreach(e => b ++= s"- `${e.file}`: `${e.text}` (${e.reason})\n")
    if (stale.nonEmpty) b ++= "\n"
    val disposed = c.items.filter(i => Coverage.inEngine(i.file) && c.disposition(i).nonEmpty)
    b ++= s"## The engine's items in unreached.tsv (${disposed.size})\n\n"
    disposed.foreach(i => b ++= item(i, c.disposition(i)))
    val never = c.total.flatMap(f => f.neverReturn.map { case (m, l) => (Items.short(f.path), m, l) })
      .filter(n => Coverage.inEngine(n._1))
    b ++= s"## The engine's methods that never return (${never.size})\n\n"
    b ++= "A method that returns `Nothing` hides the line that calls it: JaCoCo counts a line run when a probe " +
      "after it runs, and none after the call does. Such a helper returns its exception, and its caller throws " +
      "it (docs/conventions.md).\n\n"
    never.foreach { case (f, m, l) => b ++= s"- `$f:$l` `$m`\n" }
    if (never.nonEmpty) b ++= "\n"
    val desktop = c.items.filterNot(i => Coverage.inEngine(i.file))
    b ++= s"## The desktop GUI's and the data viewer's items (${desktop.size}), which need no disposition\n\n"
    desktop.foreach(i => b ++= item(i, None))
    b.result()
  }

  private def inEngineScope(name: String): Boolean = name == "engine" || Coverage.inEngine(name + "/")

  private def item(i: Item, d: Option[Unreached]): String = {
    val lines = i.lines.map(l => s"${l.number.toString.reverse.padTo(6, ' ').reverse}  ${l.text}    [${l.kind.describe}]")
      .mkString("\n")
    s"### ${i.where}\n\n" + d.fold("")(u => s"Unreached: ${u.reason}\n\n") + "```\n" + lines + "\n```\n\n"
  }

  /** The items as a table, a line each: file, first and last line, lines
    * never run, sides never taken, the disposition's reason or `-`, the first
    * line's text. */
  def tsv(c: Coverage): String = {
    val rows = c.items.map { i =>
      Seq(i.file, i.first, i.last, i.neverRun, i.sidesNeverTaken, c.disposition(i).fold("-")(_.reason), i.text).mkString("\t")
    }
    ("file\tfirst\tlast\tnever_run\tsides_never_taken\tdisposition\ttext" +: rows).mkString("", "\n", "\n")
  }
}
