package com.transformer.tools.checks

import java.time.LocalDate

/** A check the runner knows (docs/testing.md, "The opt-in checks"): what
  * Bazel runs for it, and the name the ledger records it under. */
sealed trait Check {
  def name: String
}

object Check {

  /** The whole suite, `bazel test //...`: the default configuration (no
    * flags) or a `.bazelrc` configuration (`--config=<name>`). */
  final case class Suite(name: String, flags: Vector[String]) extends Check

  /** A fuzz campaign: a `*_fuzz_campaign` target run with only the
    * properties `filter` names (a test filter over its class's `fuzz*`
    * methods, since a coverage guard would read the campaign's seed count
    * too), at a base seed and a seed count. `nightly` is the count a night
    * gives it, and `timeoutSeconds` what Bazel allows it. Its ledger name is
    * `campaign:<name>`. */
  final case class Campaign(name: String, target: String, filter: String, nightly: Int, timeoutSeconds: Int)
      extends Check

  /** The examples as a user runs them: jaffle-shop's deploy jar, every task
    * Succeeded, and polymarket's when its data is on this machine, which exits
    * 0 only on the pattern its launcher expects. */
  case object Examples extends Check {
    val name = "examples"
  }

  /** The suite under JaCoCo's agent (`//tools/coverage`, docs/testing.md
    * "Coverage"), a pass a tier, under a `.bazelrc` configuration or none:
    * its ledger line gives the engine's and each package's share of lines
    * run. Its name is `coverage`, or `coverage:<configuration>`. */
  final case class Coverage(config: Option[String]) extends Check {
    val name: String = config.fold("coverage")(c => s"coverage:$c")
  }

  /** The `transformer query` shell on a real terminal
    * (`tools/checks/shell_pty.py`, plans/testing/32, W4): what JLine needs a
    * pseudo-terminal for, its home directory a scratch one. */
  case object Shell extends Check {
    val name = "shell"
  }
}

/** Every check, and what each runs. */
object Catalog {

  val Default: Check.Suite = Check.Suite("default", Vector.empty)

  /** The configurations a seed sets, each by its setting: `chaos`'s
    * perturbations and `metamorphic`'s drawn sizes. A night runs each at the
    * date's seed, and a run records the seed in its ledger line. */
  val Seeded: Map[String, String] = Map("chaos" -> "transformer.chaos", "metamorphic" -> "transformer.metamorphic")

  val FuzzPackage = "//src/test/scala/com/transformer/fuzz"

  /** The `.bazelrc` configurations, its `test:<name>` lines, in the order
    * they first appear. */
  def configurations(bazelrc: String): Vector[String] = {
    val line = """^test:([A-Za-z0-9_]+)\s""".r
    bazelrc.linesIterator.flatMap(l => line.findFirstMatchIn(l).map(_.group(1))).toVector.distinct
  }

  /** The seed a seeded `.bazelrc` configuration's line gives its setting, if
    * it gives one. */
  def configurationSeed(bazelrc: String, config: String): Option[Long] = Seeded.get(config).flatMap { setting =>
    val line = ("""^test:""" + config + """\s.*-D""" + java.util.regex.Pattern.quote(setting) + """=(-?\d+)""").r
    bazelrc.linesIterator.flatMap(l => line.findFirstMatchIn(l).map(_.group(1).toLong)).toSeq.headOption
  }

  /** The suite under configuration `name`; under a seeded one, a `seed`
    * replaces the configuration's own (every other flag a test JVM takes is
    * the configuration's single `JAVA_TOOL_OPTIONS`). */
  def configuration(name: String, seed: Option[Long]): Check.Suite = (Seeded.get(name), seed) match {
    case (Some(setting), Some(s)) => Check.Suite(name, Vector(s"--test_env=JAVA_TOOL_OPTIONS=-D$setting=$s"))
    case _ => Check.Suite(name, Vector(s"--config=$name"))
  }

  /** Every campaign target of the fuzz package, at a nightly count that
    * takes it about ten minutes alone on an 8-core machine (measured
    * 2026-11-10 at a tenth of the count or so, docs/testing.md "The opt-in
    * checks"); `expr_parity` and `print_read_back` stop short of a day's
    * block. */
  val Campaigns: Vector[Check.Campaign] = Vector(
    campaign("expr_parity", "ExprParityFuzzTest", nightly = 900000),
    campaign("sort_parity", "SortParityFuzzTest", nightly = 120000),
    campaign("mode_differential", "ModeDifferentialFuzzTest", nightly = 12000),
    campaign("plan_roundtrip", "PlanRoundTripFuzzTest", nightly = 30000),
    campaign("eet", "EetFuzzTest", nightly = 15000),
    campaign("vector_forms", "VectorFormsFuzzTest", nightly = 15000),
    campaign("forced_plan", "ForcedPlanFuzzTest", nightly = 40000),
    campaign("join_truth", "JoinTruthFuzzTest", nightly = 360000),
    campaign("metamorphic", "MetamorphicFuzzTest", nightly = 20000),
    campaign("sharded_mode", "ShardedModeFuzzTest", nightly = 20000),
    campaign("frontend", "FrontendFuzzTest", nightly = 150000),
    campaign("parquet", "ParquetFuzzTest", nightly = 15000),
    campaign("parquet_pushdown", "ParquetPushdownFuzzTest", nightly = 20000),
    campaign("parquet_mutation", "ParquetMutationFuzzTest", nightly = 900000),
    campaign("parquet_writer", "ParquetWriterFuzzTest", nightly = 15000),
    campaign("csv", "CsvFuzzTest", nightly = 120000),
    campaign("dag_scheduler", "DagSchedulerFuzzTest", nightly = 24000),
    campaign("sharded_dag_scheduler", "DagSchedulerFuzzTest", nightly = 24000),
    campaign("starved_dag_scheduler", "DagSchedulerFuzzTest", nightly = 24000),
    campaign("dag_crash", "DagCrashFuzzTest", nightly = 1300),
    campaign("io_fault_loop", "IoFaultLoopFuzzTest", nightly = 2500),
    campaign("print_read_back", "PrintReadBackFuzzTest", nightly = 900000))

  private def campaign(name: String, cls: String, nightly: Int, timeoutSeconds: Int = 3600): Check.Campaign =
    Check.Campaign(name, s"$FuzzPackage:${name}_fuzz_campaign", s"com.transformer.fuzz.$cls#fuzz.*", nightly, timeoutSeconds)

  /** The campaign called `name`, its ledger name without `campaign:`. */
  def campaign(name: String): Option[Check.Campaign] = Campaigns.find(_.name == name)

  /** The seeds a night draws apart from every other night's: a base of the
    * date's digits and six zeros (2026-11-10 is 20261110000000), so a block of
    * fewer than a million seeds, [[MaxNightlySeeds]], never meets another
    * night's. */
  def seedOfTheDay(date: LocalDate): Long =
    (date.getYear * 10000L + date.getMonthValue * 100L + date.getDayOfMonth) * 1000000L

  val MaxNightlySeeds: Int = 1000000

  /** A night's seed for a seeded configuration: the date's digits (2026-11-10
    * is 20261110). */
  def configurationSeedOfTheDay(date: LocalDate): Long = seedOfTheDay(date) / 1000000L
}
