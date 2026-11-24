package com.transformer.tools.checks

import com.transformer.tools.coverage.{Run, Take}
import com.transformer.tools.mutation.BuildEvents

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters._

/** What a run of tests gave: the targets that were not green, and the one
  * nearest its timeout. */
final case class Outcome(red: Vector[Red], slowest: Option[Slowest])

object Outcome {

  /** The outcome of a `bazel test` from its build events: every target that
    * did not pass (a target's worst shard), each of `expected` with no result
    * at all, and, when the command failed with no target to blame, `bazel`
    * itself; the target that took the largest share of its timeout, a
    * sharded target by its slowest shard. */
  def of(events: BuildEvents, exitCode: Int, expected: Seq[String]): Outcome = {
    val statuses = events.statuses
    val red = statuses.toVector.filter(_._2 != "PASSED").sortBy(_._1).map { case (l, s) => Red(l, s) } ++
      expected.filterNot(statuses.contains).sorted.map(Red(_, "NO_STATUS"))
    val blamed = if (red.isEmpty && exitCode != 0) Vector(Red("bazel", s"EXIT_$exitCode")) else red
    val slowest = events.millis.toVector.flatMap { case (label, ms) =>
      events.timeouts.get(label).map(t => Slowest(label, (ms + 500) / 1000, t))
    }.sortBy(s => (-s.seconds.toDouble / math.max(1L, s.timeoutSeconds), -s.seconds, s.label)).headOption
    Outcome(blamed, slowest)
  }

  /** The (property, seed) pairs a campaign's test log reports failing:
    * `Props`'s `[fuzz:<name>] property failed.` and the `seed = <n>` line
    * after it. */
  def failingSeeds(log: String): Vector[(String, Long)] = {
    val failure = """\[fuzz:([^\]\s]+)\] property failed\.\s*\n\s*seed = (-?\d+)""".r
    failure.findAllMatchIn(log).map(m => m.group(1) -> m.group(2).toLong).toVector.distinct
  }
}

/** `src/test/scala/com/transformer/fuzz/regressions.seeds`, the seeds
  * `Props.forAll` replays before a property's fixed block: the runner adds
  * each seed a campaign finds failing, once. */
object Regressions {
  def append(file: Path, found: Seq[(String, Long)]): Vector[(String, Long)] = {
    val text = if (Files.exists(file)) Files.readString(file, StandardCharsets.UTF_8) else ""
    val listed = text.linesIterator.map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#")).map(_.split("\\s+").toSeq).collect {
      case Seq(name, seed) => name -> seed.toLong
    }.toSet
    val fresh = found.filterNot(listed).distinct.toVector
    if (fresh.nonEmpty) {
      val lines = fresh.map { case (name, seed) => s"$name $seed\n" }.mkString
      val sep = if (text.isEmpty || text.endsWith("\n")) "" else "\n"
      val _ = Files.writeString(file, sep + lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
    fresh
  }
}

/** Runs checks in `repo` with the `bazel` on the PATH, one Bazel command at
  * a time, and records each run in the ledger. Each run's consoles, build
  * events and a line a target go to a directory of their own under `logs`. */
final class Runner(repo: Path, logs: Path, ledger: Path, seedsFile: Path, history: History, say: String => Unit) {

  /** The Bazel client or example running now, stopped by [[stop]]. */
  @volatile private var running: Option[Process] = None
  @volatile private var stopped = false

  /** Stops what runs now and every run after it; Bazel's server cancels the
    * command its client was running. */
  def stop(): Unit = {
    stopped = true
    running.foreach(_.destroy())
  }

  def isStopped: Boolean = stopped

  private val common = Vector("--color=no", "--curses=no", "--noshow_progress", "--keep_going")

  /** Runs `command` with its console to `out`: its exit code, or -1 when it
    * ran past `wallSeconds` and was stopped. */
  private def process(command: Seq[String], out: Path, wallSeconds: Long): Int = {
    val p = new ProcessBuilder(command.asJava).directory(repo.toFile).redirectErrorStream(true).redirectOutput(out.toFile).start()
    running = Some(p)
    try {
      if (p.waitFor(wallSeconds, TimeUnit.SECONDS)) p.exitValue()
      else {
        p.destroy()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { val _ = p.destroyForcibly() }
        -1
      }
    } finally running = None
  }

  private def runDir(check: String): Path = {
    val stamp = Instant.now().toString.replace(":", "").takeWhile(_ != '.')
    val dir = logs.resolve(s"$stamp-${check.replace(':', '-')}")
    Files.createDirectories(dir)
  }

  /** Builds, then tests, `targets` with `flags`: everything is built before a
    * test starts, so a test's time is its own. */
  private def bazelTest(dir: Path, targets: Seq[String], flags: Seq[String], wallSeconds: Long): (Int, BuildEvents, Long) = {
    val built = process(Vector("bazel", "build") ++ common ++ Runner.buildFlags(flags) ++ targets, dir.resolve("build.log"),
      wallSeconds)
    if (built != 0) say(s"  the build exited $built; the tests run for what built (${dir.resolve("build.log")})")
    val bep = dir.resolve("bep.json")
    val started = System.nanoTime()
    val code = process(Vector("bazel", "test") ++ common ++ Vector("--nocache_test_results", s"--build_event_json_file=$bep") ++
      flags ++ targets, dir.resolve("test.log"), wallSeconds)
    val seconds = (System.nanoTime() - started) / 1000000000L
    (code, BuildEvents.read(bep), seconds)
  }

  private def writeTargets(dir: Path, events: BuildEvents): Unit = {
    val statuses = events.statuses
    val millis = events.millis
    val rows = statuses.keys.toVector.sorted.map { l =>
      val s = millis.get(l).fold("-")(ms => ((ms + 500) / 1000).toString)
      Seq(l, statuses(l), s, events.timeouts.get(l).fold("-")(_.toString)).mkString("\t")
    }
    val _ = Files.writeString(dir.resolve("targets.tsv"), ("label\tstatus\tseconds\ttimeout" +: rows).mkString("", "\n", "\n"))
  }

  private def record(check: String, seed: Option[Long], seeds: Option[Int], jobs: Option[Int], o: Outcome, seconds: Long,
      commit: String, dirty: Boolean, dir: Path, lines: Option[String] = None): Entry = {
    val e = Entry(Instant.now(), commit, dirty, check, seed, seeds, jobs, o.red, seconds, o.slowest, lines)
    Ledger.append(ledger, e)
    say(s"$check: ${e.outcome} in ${seconds}s${o.slowest.fold("")(s => s", nearest its timeout ${s.text}")}")
    say(s"  logs: $dir")
    e
  }

  /** The whole suite under `suite`'s flags; `alone` runs one test at a time
    * (`--local_test_jobs=1`), to measure each target's time on its own. */
  def suite(suite: Check.Suite, seed: Option[Long], alone: Boolean): Entry = {
    val commit = history.head
    val dirty = history.dirty
    val dir = runDir(suite.name)
    val jobs = if (alone) Vector("--local_test_jobs=1") else Vector.empty
    say(s"${suite.name}: bazel test //... ${(suite.flags ++ jobs).mkString(" ")}")
    val (code, events, seconds) = bazelTest(dir, Vector("//..."), suite.flags ++ jobs, 6L * 3600)
    writeTargets(dir, events)
    record(suite.name, seed, None, if (alone) Some(1) else None, Outcome.of(events, code, Nil), seconds, commit, dirty, dir)
  }

  /** The suite under JaCoCo's agent (docs/testing.md, "Coverage"), a pass a
    * tier, under `c`'s configuration (its `.bazelrc` options, which
    * `bazelrc` holds): then the report, `report.md` and `items.tsv`, in the
    * run's directory, and the engine's and each package's share of lines run
    * in the ledger. Red when a test is, when the engine has an item with no
    * disposition, or when unreached.tsv has a stale line; a share gates
    * nothing (plans/testing/33, decision 2 (a)). */
  def coverage(c: Check.Coverage, bazelrc: String): Entry = {
    val commit = history.head
    val dirty = history.dirty
    val dir = runDir(c.name)
    val options = Take.configurationOptions(bazelrc, c.config)
    val info = dir.resolve("info.log")
    if (process(Vector("bazel", "info", "output_base"), info, 600) != 0)
      throw new IllegalStateException(s"bazel info output_base failed: $info")
    val outputBase = Paths.get(Files.readString(info, StandardCharsets.UTF_8).linesIterator.toVector.last.trim)
    val agent = Files.copy(Take.agent(outputBase), dir.resolve("jacocoagent.jar"))
    val red = Vector.newBuilder[Red]
    var slowest = Option.empty[Slowest]
    var seconds = 0L
    Take.Tiers.foreach { tier =>
      val tierDir = Files.createDirectories(dir.resolve(tier.exec.stripSuffix(".exec")))
      say(s"${c.name}, ${tier.name}: bazel test ${tier.targets.drop(1).mkString(" ")}")
      val (code, events, secs) = bazelTest(tierDir, tier.targets, Take.flags(agent, dir.resolve(tier.exec), options),
        6L * 3600)
      writeTargets(tierDir, events)
      val o = Outcome.of(events, code, Nil)
      red ++= o.red
      o.slowest.foreach(s => if (slowest.forall(_.percent < s.percent)) slowest = Some(s))
      seconds += secs
    }
    val _ = Take.keepClasses(repo, dir.resolve("classes"))
    val cov = Run.read(repo, dir, line => say(s"  $line"))
    Run.write(cov, dir, s"Coverage at ${commit.take(10)}${c.config.fold("")(n => s" under --config=$n")}")
    Run.summary(cov).foreach(l => say(s"  $l"))
    say(s"  report: ${dir.resolve("report.md")}")
    if (cov.undisposed.nonEmpty) red += Red("coverage", s"UNDISPOSED_${cov.undisposed.size}")
    if (cov.stale.nonEmpty) red += Red("unreached.tsv", s"STALE_${cov.stale.size}")
    record(c.name, None, None, None, Outcome(red.result(), slowest), seconds, commit, dirty, dir, Some(cov.ledgerFigures))
  }

  /** One campaign at base seed `seed` for `seeds` seeds; a property it finds
    * failing has its seed added to the replay file. */
  def campaign(c: Check.Campaign, seed: Long, seeds: Int): Entry = {
    val commit = history.head
    val dirty = history.dirty
    val name = s"campaign:${c.name}"
    val dir = runDir(name)
    val flags = Vector("--test_tag_filters=", s"--test_env=FUZZ_SEED=$seed", s"--test_env=FUZZ_SEEDS=$seeds",
      s"--test_filter=${c.filter}", s"--test_timeout=${c.timeoutSeconds}")
    say(s"$name: ${c.target}, seeds $seed to ${seed + seeds - 1}")
    val (code, events, seconds) = bazelTest(dir, Vector(c.target), flags, c.timeoutSeconds + 1800L)
    writeTargets(dir, events)
    val found = events.attempts.flatMap(_.log).filter(Files.isRegularFile(_))
      .flatMap(l => Outcome.failingSeeds(Files.readString(l, StandardCharsets.UTF_8)))
    if (found.nonEmpty) {
      val added = Regressions.append(seedsFile, found)
      found.foreach { case (p, s) => say(s"  $p failed at seed $s${if (added.contains(p -> s)) s", added to $seedsFile" else ""}") }
    }
    record(name, Some(seed), Some(seeds), None, Outcome.of(events, code, Vector(c.target)), seconds, commit, dirty, dir)
  }

  /** The examples as a user runs them, with this JVM's own `java` (JDK 21):
    * jaffle-shop's deploy jar, which must exit 0 with every task Succeeded,
    * as many as its job has tables; and polymarket's, when the data its inputs
    * name is on this machine and the machine holds twice its heap
    * ([[Examples.polymarketFits]]), which exits 0 only on its expected
    * pattern. */
  def examples(): Entry = {
    val commit = history.head
    val dirty = history.dirty
    val dir = runDir(Check.Examples.name)
    val data = Examples.polymarketData.forall(p => Files.isDirectory(Paths.get(p)))
    val machine = Examples.machineBytes
    val polymarket = data && Examples.polymarketFits(machine)
    val jars = Vector("//examples/jaffle_shop:jaffle_shop_deploy.jar") ++
      (if (polymarket) Vector("//examples/polymarket:polymarket_deploy.jar") else Vector.empty)
    val built = process(Vector("bazel", "build") ++ common ++ jars, dir.resolve("build.log"), 3600)
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val started = System.nanoTime()
    val red = Vector.newBuilder[Red]
    var slowest = Option.empty[Slowest]
    def note(s: Slowest): Unit =
      if (slowest.forall(o => s.percent > o.percent)) slowest = Some(s)
    if (built != 0) red += Red("build", s"EXIT_$built")
    else {
      val tables = Examples.tablesOf(repo.resolve("examples/jaffle_shop/job"))
      val out = dir.resolve("jaffle-out")
      val (code, secs) = timed(Vector(java, "-Xmx2g", "-jar", "bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar",
        "examples/jaffle_shop/job", out.toString), dir.resolve("jaffle.log"), Examples.JaffleSeconds)
      val log = Files.readString(dir.resolve("jaffle.log"), StandardCharsets.UTF_8)
      val succeeded = log.linesIterator.count(_.contains("status=Succeeded"))
      val tasks = log.linesIterator.count(_.contains(" status="))
      say(s"  jaffle: exit $code, $succeeded of $tasks tasks Succeeded, the job has $tables tables, ${secs}s")
      if (code == -1) red += Red("jaffle", "TIMEOUT")
      else if (code != 0 || succeeded != tables || tasks != tables || !log.contains("Job SUCCEEDED")) red += Red("jaffle", "FAILED")
      note(Slowest("jaffle", secs, Examples.JaffleSeconds))
      Examples.delete(out)
      if (polymarket) {
        val pout = dir.resolve("polymarket-out")
        val (pcode, psecs) = timed(Vector(java, s"-Xmx${Examples.PolymarketHeapGb}g", "-jar",
          "bazel-bin/examples/polymarket/polymarket_deploy.jar", "examples/polymarket/job", pout.toString),
          dir.resolve("polymarket.log"), Examples.PolymarketSeconds)
        say(s"  polymarket: exit $pcode, ${psecs}s")
        if (pcode == -1) red += Red("polymarket", "TIMEOUT") else if (pcode != 0) red += Red("polymarket", "FAILED")
        note(Slowest("polymarket", psecs, Examples.PolymarketSeconds))
        Examples.delete(pout)
      } else if (!data) say(s"  polymarket: skipped, its data is not at ${Examples.polymarketData.mkString(", ")}")
      else say(s"  polymarket: skipped, ${Examples.polymarketSkip(machine)}")
    }
    val seconds = (System.nanoTime() - started) / 1000000000L
    record(Check.Examples.name, None, None, None, Outcome(red.result(), slowest), seconds, commit, dirty, dir)
  }

  /** The `transformer query` shell on a pseudo-terminal, as a person types
    * at it (`tools/checks/shell_pty.py`): the deploy jar run by this JVM's
    * `java`, in a scratch directory under the run's logs that is its home
    * directory too, deleted after. Needs `python3` on the PATH. */
  def shell(): Entry = {
    val commit = history.head
    val dirty = history.dirty
    val dir = runDir(Check.Shell.name)
    val built = process(Vector("bazel", "build") ++ common ++ Vector("//:transformer_deploy.jar"), dir.resolve("build.log"), 3600)
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val started = System.nanoTime()
    val red = Vector.newBuilder[Red]
    var slowest = Option.empty[Slowest]
    if (built != 0) red += Red("build", s"EXIT_$built")
    else {
      val scratch = Files.createDirectories(dir.resolve("scratch"))
      val (code, secs) = timed(Vector("python3", "-I", "tools/checks/shell_pty.py", java, "bazel-bin/transformer_deploy.jar",
        scratch.toString), dir.resolve("shell.log"), Examples.ShellSeconds)
      val log = Files.readString(dir.resolve("shell.log"), StandardCharsets.UTF_8)
      log.linesIterator.filter(l => l.startsWith("ok ") || l.startsWith("FAILED ")).foreach(l => say(s"  $l"))
      if (code == -1) red += Red("shell", "TIMEOUT") else if (code != 0) red += Red("shell", "FAILED")
      slowest = Some(Slowest("shell", secs, Examples.ShellSeconds))
      Examples.delete(scratch)
    }
    val seconds = (System.nanoTime() - started) / 1000000000L
    record(Check.Shell.name, None, None, None, Outcome(red.result(), slowest), seconds, commit, dirty, dir)
  }

  private def timed(command: Seq[String], out: Path, limit: Long): (Int, Long) = {
    val t0 = System.nanoTime()
    val code = process(command, out, limit)
    (code, (System.nanoTime() - t0) / 1000000000L)
  }
}

object Runner {

  /** The flags a run's build takes: its test's but a `.bazelrc`
    * configuration, which this repo defines for `bazel test` alone
    * (`test:<name>`, so `bazel build` refuses it) and which sets nothing but
    * the test JVMs' `JAVA_TOOL_OPTIONS`: the build without it builds the same
    * outputs. */
  def buildFlags(flags: Seq[String]): Vector[String] = flags.filterNot(_.startsWith("--config=")).toVector

  /** The days a run's directory under `--logs` is kept: each command of the
    * runner deletes those begun before ([[prune]]). A night writes about 37,
    * a coverage run's 10 MB of them. */
  val KeepDays: Long = 14

  private val RunDirName = """(\d{4}-\d{2}-\d{2})T(\d{2})(\d{2})(\d{2})-.+""".r

  /** Deletes, with everything in it, each run directory under `logs` (the
    * `<instant>-<check>` a run makes) begun more than `days` days before
    * `now`, and returns them; anything else under `logs` is left. */
  def prune(logs: Path, now: Instant, days: Long): Vector[Path] =
    if (!Files.isDirectory(logs)) Vector.empty
    else {
      val before = now.minus(java.time.Duration.ofDays(days))
      val list = Files.list(logs)
      val old =
        try list.iterator.asScala.filter(Files.isDirectory(_)).filter { d =>
          d.getFileName.toString match {
            case RunDirName(day, h, m, s) =>
              scala.util.Try(Instant.parse(s"${day}T$h:$m:${s}Z")).toOption.exists(_.isBefore(before))
            case _ => false
          }
        }.toVector.sortBy(_.toString)
        finally list.close()
      old.foreach(Examples.delete)
      old
    }
}

object Examples {
  /** The wall seconds an example may take: jaffle about 2 s, polymarket
    * about 20 s, on an 8-core machine with nothing else running. */
  val JaffleSeconds: Long = 600
  val PolymarketSeconds: Long = 1800
  /** The wall seconds the shell's pseudo-terminal cases may take: about 5 s
    * together on an 8-core machine (2026-11-15). */
  val ShellSeconds: Long = 600

  /** Polymarket's heap, in GB: README's floor for the shipped configuration. */
  val PolymarketHeapGb: Long = 12

  /** Whether a machine of `bytes` of physical memory runs polymarket: one
    * that holds twice its heap. On the 16 GB machine the checks were written
    * on, beside a virtual machine of 6 to 8 GB, its run at `-Xmx12g` reached
    * 8.3 GB resident and macOS killed processes for want of memory
    * (2026-11-24). */
  def polymarketFits(bytes: Long): Boolean = bytes >= 2L * PolymarketHeapGb * (1L << 30)

  /** Why a machine of `bytes` does not run polymarket. */
  def polymarketSkip(bytes: Long): String =
    s"its -Xmx${PolymarketHeapGb}g wants a machine of ${2L * PolymarketHeapGb} GB or more, and this one has " +
      s"${bytes >> 30} GB (README, \"Heavy-load example: polymarket\", runs it by hand)"

  /** This machine's physical memory in bytes, or 0 where the JVM does not
    * say. */
  def machineBytes: Long = java.lang.management.ManagementFactory.getOperatingSystemMXBean match {
    case os: com.sun.management.OperatingSystemMXBean => os.getTotalMemorySize
    case _ => 0L
  }

  /** The directories polymarket's inputs read (its `inputs/<view>/config.json`
    * paths). */
  def polymarketData: Vector[String] = {
    val archive = System.getProperty("user.home") + "/Downloads/archive"
    Vector("orderbook", "snapshots", "features", "labels").map(d => s"$archive/$d")
  }

  /** The tables of the job directory `job`, a directory each under `tables/`. */
  def tablesOf(job: Path): Int = {
    val list = Files.list(job.resolve("tables"))
    try list.iterator.asScala.count(Files.isDirectory(_)) finally list.close()
  }

  def delete(dir: Path): Unit = if (Files.exists(dir)) {
    val walk = Files.walk(dir)
    try walk.iterator.asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p)) finally walk.close()
  }
}
