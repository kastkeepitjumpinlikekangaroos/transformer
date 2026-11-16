package com.transformer.tools.coverage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

/** A coverage run's directory: each tier's execution data
  * (`hand-written.exec`, `generated.exec`), the class jars kept beside it
  * (`classes/`), and the report written into it. */
object Run {

  /** The coverage `dir` holds: its tiers' execution data read against the
    * classes kept there, with the sources and unreached.tsv under `repo`.
    * `warn` hears of classes whose data came from another build of them. */
  def read(repo: Path, dir: Path, warn: String => Unit): Coverage = {
    val classes = Analysis.classFiles(Take.jarsUnder(dir.resolve("classes")), Take.productClass)
    val tiers = Take.Tiers.map(t => t -> dir.resolve(t.exec)).filter(t => Files.exists(t._2))
    if (tiers.isEmpty) throw new IllegalArgumentException(s"no execution data in $dir")
    val mismatched = Analysis.mismatched(tiers.map(_._2), classes)
    if (mismatched.nonEmpty)
      warn(s"${mismatched.size} classes ran as another build of them, read as never run: ${mismatched.take(5).mkString(", ")}")
    Coverage.of(Analysis.analyze(tiers.map(_._2), classes),
      tiers.map { case (t, exec) => t.name -> Analysis.analyze(Vector(exec), classes) },
      Unreached.read(repo.resolve(UnreachedFile)), sources(repo))
  }

  val UnreachedFile = "tools/coverage/unreached.tsv"

  /** A source's text by its path under `src/main/scala` (`com/transformer/...`). */
  def sources(repo: Path): String => Option[String] = { path =>
    val f = repo.resolve("src/main/scala").resolve(path)
    if (Files.isRegularFile(f)) Some(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)) else None
  }

  /** Writes `report.md` and `items.tsv` into `dir`. */
  def write(c: Coverage, dir: Path, heading: String): Unit = {
    val _ = Files.writeString(dir.resolve("report.md"), Report.markdown(c, heading), StandardCharsets.UTF_8)
    val _ = Files.writeString(dir.resolve("items.tsv"), Report.tsv(c), StandardCharsets.UTF_8)
  }

  /** The three lines a run prints: the engine's, gui/'s and viewer/'s
    * figures; then the items with no disposition and the stale lines. */
  def summary(c: Coverage): Vector[String] =
    c.scopes.take(3).map { case (name, take) =>
      val f = c.figures(take)
      s"$name: ${f.run} of ${f.lines} lines run (${f.percent}), ${f.taken} of ${f.branches} raw branches taken"
    } :+ s"the engine's items with no disposition: ${c.undisposed.size}; stale lines of unreached.tsv: ${c.stale.size}"
}
