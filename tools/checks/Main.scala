package com.transformer.tools.checks

import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.{LocalDate, ZoneOffset}

/** `tools/checks/checks <command>` (docs/testing.md, "The opt-in checks"):
  * runs the checks `bazel test //...` leaves out, records each run in the
  * ledger, and reports what ran green where. */
object Main {

  /** The ledger, from the repo's root. */
  val LedgerPath = "tools/checks/ledger.tsv"

  private val Usage =
    """usage: tools/checks/checks <command> [options]
      |  run <check>...         default, a configuration of .bazelrc (batch1, ..., metamorphic, scramble),
      |                         campaign:<name>, examples, shell, coverage (coverage:<configuration> under
      |                         one), or all of them
      |      --seed N           a campaign's base seed (by default the seed of the day), or chaos's or
      |                         metamorphic's seed (by default .bazelrc's)
      |      --seeds N          a campaign's seed count (by default its nightly count)
      |      --alone            one test at a time (--local_test_jobs=1): each target's time is its own
      |  nightly [--date D]     default, every configuration (chaos and metamorphic at the date's seed),
      |                         examples, then every
      |                         campaign at the seed of the date (D, YYYY-MM-DD, by default today in UTC)
      |  status [--since REF]   each check's last green run and the src/main commits since; the commits since
      |                         REF (by default main) that touch src/main and no file under src/test
      |  list                   every check and what it runs
      |options for every command: --repo DIR (by default .), --logs DIR (by default <tmp>/transformer-checks),
      |  --ledger FILE (by default tools/checks/ledger.tsv; another file to try the runner)""".stripMargin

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

  private final case class Options(
      positional: Vector[String] = Vector.empty,
      seed: Option[Long] = None,
      seeds: Option[Int] = None,
      alone: Boolean = false,
      date: Option[LocalDate] = None,
      since: String = "main",
      repo: Path = Paths.get("."),
      logs: Path = Paths.get(System.getProperty("java.io.tmpdir"), "transformer-checks"),
      ledger: Option[Path] = None)

  private def parse(args: Vector[String]): Options = {
    def value(i: Int): String =
      args.lift(i + 1).getOrElse(throw new IllegalArgumentException(s"${args(i)} needs a value"))
    def number[T](i: Int, read: String => Option[T]): T =
      read(value(i)).getOrElse(throw new IllegalArgumentException(s"${args(i)} takes a number, not '${value(i)}'"))
    var o = Options()
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--seed" => o = o.copy(seed = Some(number(i, _.toLongOption))); i += 1
        case "--seeds" =>
          val n = number(i, _.toIntOption)
          if (n < 1) throw new IllegalArgumentException(s"--seeds takes a count of 1 or more, not $n")
          o = o.copy(seeds = Some(n)); i += 1
        case "--alone" => o = o.copy(alone = true)
        case "--date" =>
          o = o.copy(date = Some(scala.util.Try(LocalDate.parse(value(i))).getOrElse(
            throw new IllegalArgumentException(s"--date takes YYYY-MM-DD, not '${value(i)}'")))); i += 1
        case "--since" => o = o.copy(since = value(i)); i += 1
        case "--repo" => o = o.copy(repo = Paths.get(value(i))); i += 1
        case "--logs" => o = o.copy(logs = Paths.get(value(i))); i += 1
        case "--ledger" => o = o.copy(ledger = Some(Paths.get(value(i)).toAbsolutePath)); i += 1
        case flag if flag.startsWith("--") => throw new IllegalArgumentException(s"unknown option $flag")
        case word => o = o.copy(positional = o.positional :+ word)
      }
      i += 1
    }
    o
  }

  private def run(args: Vector[String]): Int = {
    val o = parse(args)
    val repo = o.repo.toAbsolutePath.normalize()
    if (!Files.isRegularFile(repo.resolve("MODULE.bazel")))
      throw new IllegalArgumentException(s"$repo is not the repo's root (no MODULE.bazel)")
    val ledger = o.ledger.getOrElse(repo.resolve(Main.LedgerPath))
    val seedsFile = repo.resolve("src/test/scala/com/transformer/fuzz/regressions.seeds")
    val bazelrc = Files.readString(repo.resolve(".bazelrc"), StandardCharsets.UTF_8)
    val configurations = Catalog.configurations(bazelrc)
    val history = new Git(repo, Main.LedgerPath)
    val everyCheck = Vector(Catalog.Default.name) ++ configurations ++ Vector(Check.Examples.name, Check.Shell.name,
      Check.Coverage(None).name) ++ Catalog.Campaigns.map(c => s"campaign:${c.name}")
    val coverageUnder = configurations.map(c => Check.Coverage(Some(c)).name)

    o.positional match {
      case Vector("list") =>
        println(s"${Catalog.Default.name}\tbazel test //...")
        configurations.foreach(c => println(s"$c\tbazel test //... --config=$c"))
        println(s"${Check.Examples.name}\tjaffle-shop's deploy jar, and polymarket's when its data is here and the " +
          s"machine holds ${2L * Examples.PolymarketHeapGb} GB")
        println(s"${Check.Shell.name}\tthe query shell on a pseudo-terminal, tools/checks/shell_pty.py")
        println(s"${Check.Coverage(None).name}\tbazel test //... under JaCoCo's agent, a pass a tier, and the report " +
          "(coverage:<configuration> under one)")
        Catalog.Campaigns.foreach(c => println(s"campaign:${c.name}\t${c.target} --test_filter=${c.filter}, ${c.nightly} seeds a night"))
        0

      case Vector("status") =>
        val lines = Status.lines(everyCheck, Ledger.read(ledger), history)
        print(Status.render(lines, history.untested(o.since), o.since, history.head))
        0

      case "run" +: names if names.nonEmpty =>
        val checks = names.flatMap {
          case "all" => everyCheck
          case n => Vector(n)
        }.distinct
        checks.foreach { n =>
          if (!everyCheck.contains(n) && !coverageUnder.contains(n))
            throw new IllegalArgumentException(s"no check '$n'; the checks are ${everyCheck.mkString(", ")}, " +
              "coverage:<configuration> and all")
        }
        val today = LocalDate.now(ZoneOffset.UTC)
        val runner = start(repo, o.logs, ledger, seedsFile, history)
        val entries = checks.iterator.takeWhile(_ => !runner.isStopped).map(n =>
          runOne(runner, n, o.seed, o.seeds, o.alone, today, bazelrc)).toVector
        summary(entries)

      case Vector("nightly") =>
        val date = o.date.getOrElse(LocalDate.now(ZoneOffset.UTC))
        Files.createDirectories(o.logs)
        val channel = FileChannel.open(o.logs.resolve("nightly.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = channel.tryLock()
        if (lock == null) {
          System.err.println(s"another nightly holds ${o.logs.resolve("nightly.lock")}")
          1
        } else
          try {
            val seed = Catalog.seedOfTheDay(date)
            println(s"nightly $date at ${history.head.take(10)}: campaigns from seed $seed, chaos and metamorphic at " +
              s"seed ${Catalog.configurationSeedOfTheDay(date)}")
            val runner = start(repo, o.logs, ledger, seedsFile, history)
            val entries = everyCheck.iterator.takeWhile(_ => !runner.isStopped).map { n =>
              val s = if (Catalog.Seeded.contains(n)) Some(Catalog.configurationSeedOfTheDay(date))
                else if (n.startsWith("campaign:")) Some(seed) else None
              runOne(runner, n, s, None, alone = false, date, bazelrc)
            }.toVector
            summary(entries)
          } finally {
            lock.release()
            channel.close()
          }

      case _ => throw new IllegalArgumentException("no command")
    }
  }

  /** A runner whose Bazel command is stopped with this JVM (SIGTERM,
    * Ctrl-C). */
  private def start(repo: Path, logs: Path, ledger: Path, seedsFile: Path, history: History): Runner = {
    Files.createDirectories(logs)
    val pruned = Runner.prune(logs, java.time.Instant.now(), Runner.KeepDays)
    if (pruned.nonEmpty) println(s"removed ${pruned.size} run directories of $logs begun over ${Runner.KeepDays} days ago")
    val runner = new Runner(repo, logs, ledger, seedsFile, history, line => { println(line); System.out.flush() })
    Runtime.getRuntime.addShutdownHook(new Thread(() => runner.stop()))
    runner
  }

  private def runOne(runner: Runner, name: String, seed: Option[Long], seeds: Option[Int], alone: Boolean, date: LocalDate,
      bazelrc: String): Entry =
    if (name == Catalog.Default.name) runner.suite(Catalog.Default, None, alone)
    else if (name == Check.Examples.name) runner.examples()
    else if (name == Check.Shell.name) runner.shell()
    else if (name == Check.Coverage(None).name) runner.coverage(Check.Coverage(None), bazelrc)
    else if (name.startsWith(Check.Coverage(None).name + ":"))
      runner.coverage(Check.Coverage(Some(name.stripPrefix(Check.Coverage(None).name + ":"))), bazelrc)
    else if (name.startsWith("campaign:")) {
      val c = Catalog.campaign(name.stripPrefix("campaign:")).get
      val count = seeds.getOrElse(c.nightly)
      if (count >= Catalog.MaxNightlySeeds && seed.isEmpty)
        throw new IllegalArgumentException(s"$count seeds would reach the next day's block; pass --seed")
      runner.campaign(c, seed.getOrElse(Catalog.seedOfTheDay(date)), count)
    } else {
      val seeded = Catalog.Seeded.contains(name)
      val recorded = if (seeded) seed.orElse(Catalog.configurationSeed(bazelrc, name)) else None
      runner.suite(Catalog.configuration(name, if (seeded) seed else None), recorded, alone)
    }

  private def summary(entries: Seq[Entry]): Int = {
    val red = entries.filterNot(_.green)
    println(s"\n${entries.size - red.size} of ${entries.size} green" +
      (if (red.isEmpty) "" else red.map(e => s"\n  ${e.check}: ${e.outcome}").mkString))
    if (red.isEmpty) 0 else 1
  }
}
