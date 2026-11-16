package com.transformer.tools.coverage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.time.Instant
import scala.jdk.CollectionConverters._

/** `tools/coverage/coverage <command>` (docs/testing.md, "Coverage"):
  *
  * {{{
  * coverage take [--config NAME] [--out DIR]   the suite under the agent, then the report
  * coverage report [--out DIR]                 the report again from DIR's execution data and classes
  * }}}
  *
  * Run from the repo's root. `take` runs Bazel itself; `tools/checks/checks
  * run coverage` takes the same run and records it in the checks' ledger. */
object Main {

  private val Usage =
    """usage: tools/coverage/coverage <command> [options]
      |  take [--config NAME]   the default suite (or a .bazelrc configuration) under JaCoCo's agent, a pass a
      |                         tier, then the report
      |  report                 the report again from --out's execution data and kept classes
      |options: --out DIR (by default <tmp>/transformer-coverage), --repo DIR (by default .)""".stripMargin

  def main(args: Array[String]): Unit = {
    val code =
      try run(args.toVector)
      catch {
        case e: IllegalArgumentException =>
          System.err.println(e.getMessage)
          System.err.println(Usage)
          2
      }
    System.exit(code)
  }

  private def run(args: Vector[String]): Int = {
    var config = Option.empty[String]
    var out = Paths.get(System.getProperty("java.io.tmpdir"), "transformer-coverage")
    var repo = Paths.get(".")
    var positional = Vector.empty[String]
    var i = 0
    while (i < args.length) {
      def value(): String = args.lift(i + 1).getOrElse(throw new IllegalArgumentException(s"${args(i)} needs a value"))
      args(i) match {
        case "--config" => config = Some(value()); i += 1
        case "--out" => out = Paths.get(value()); i += 1
        case "--repo" => repo = Paths.get(value()); i += 1
        case flag if flag.startsWith("--") => throw new IllegalArgumentException(s"unknown option $flag")
        case word => positional :+= word
      }
      i += 1
    }
    repo = repo.toAbsolutePath.normalize()
    out = out.toAbsolutePath.normalize()
    if (!Files.isRegularFile(repo.resolve("MODULE.bazel")))
      throw new IllegalArgumentException(s"$repo is not the repo's root (no MODULE.bazel)")
    positional match {
      case Vector("take") => take(repo, out, config)
      case Vector("report") => report(repo, out)
      case _ => throw new IllegalArgumentException("no command")
    }
  }

  private def process(repo: Path, command: Seq[String], log: Path): (Int, String) = {
    val p = new ProcessBuilder(command.asJava).directory(repo.toFile).redirectErrorStream(true)
      .redirectOutput(log.toFile).start()
    val code = p.waitFor()
    (code, new String(Files.readAllBytes(log), StandardCharsets.UTF_8))
  }

  private def take(repo: Path, out: Path, config: Option[String]): Int = {
    Files.createDirectories(out)
    val bazelrc = new String(Files.readAllBytes(repo.resolve(".bazelrc")), StandardCharsets.UTF_8)
    val options = Take.configurationOptions(bazelrc, config)
    val (infoCode, outputBase) = process(repo, Vector("bazel", "info", "output_base"), out.resolve("info.log"))
    if (infoCode != 0) throw new IllegalStateException(s"bazel info exited $infoCode: $outputBase")
    val agent = Files.copy(Take.agent(Paths.get(outputBase.trim)), out.resolve("jacocoagent.jar"),
      StandardCopyOption.REPLACE_EXISTING)
    val (_, commit) = process(repo, Vector("git", "rev-parse", "HEAD"), out.resolve("commit"))
    val red = Take.Tiers.flatMap { tier =>
      val exec = out.resolve(tier.exec)
      val _ = Files.deleteIfExists(exec)
      println(s"${tier.name}: bazel test ${tier.targets.drop(1).mkString(" ")}${config.fold("")(c => s" under $c")}")
      val (code, _) = process(repo, Vector("bazel", "test", "--color=no", "--curses=no", "--noshow_progress", "--keep_going") ++
        Take.flags(agent, exec, options) ++ tier.targets, out.resolve(s"${tier.name}.log"))
      if (code != 0) Some(s"${tier.name} exited $code (${out.resolve(s"${tier.name}.log")})") else None
    }
    val _ = Take.keepClasses(repo, out.resolve("classes"))
    val _ = Files.writeString(out.resolve("taken"), s"${commit.trim} ${Instant.now()} ${config.getOrElse("default")}\n")
    red.foreach(r => System.err.println(s"red: $r"))
    report(repo, out) max (if (red.nonEmpty) 1 else 0)
  }

  /** The report from `out`'s execution data and kept classes against the
    * sources under `repo`: report.md and items.tsv in `out`, the figures
    * printed. 1 when the engine has an item with no disposition or
    * unreached.tsv a stale line. */
  def report(repo: Path, out: Path): Int = {
    val c = Run.read(repo, out, System.err.println)
    val taken = Some(out.resolve("taken")).filter(Files.exists(_)).fold("")(f =>
      new String(Files.readAllBytes(f), StandardCharsets.UTF_8).trim)
    Run.write(c, out, s"Coverage ($taken)")
    Run.summary(c).foreach(println)
    println(s"report: ${out.resolve("report.md")}")
    if (c.undisposed.nonEmpty || c.stale.nonEmpty) 1 else 0
  }
}
