package com.transformer.tools.checks

import com.transformer.tools.mutation.BuildEvents

import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.{Instant, LocalDate}

class ChecksTest {

  /** `testdata/bep.json`: the build event lines of three targets from a run
    * of the default suite (2026-11-10, at 2d6c88c's tree), cut to the fields
    * the reader reads: `slt_test`'s four shards, `spill_stress_test` with its
    * long timeout, and `window_exec_batch1_test`. */
  private val recorded: String = Files.readString(Paths.get("tools/checks/testdata/bep.json"), StandardCharsets.UTF_8)
  private val Slt = "//src/test/scala/com/transformer/slt:slt_test"
  private val Spill = "//src/test/scala/com/transformer/sql/exec:spill_stress_test"
  private val Window = "//src/test/scala/com/transformer/sql/exec:window_exec_batch1_test"

  private def events(text: String): BuildEvents = {
    val f = Files.createTempFile("bep", ".json")
    val _ = Files.writeString(f, text, StandardCharsets.UTF_8)
    BuildEvents.read(f)
  }

  @Test def aRecordedRunIsGreenAndNamesTheShardNearestItsTimeout(): Unit = {
    val e = events(recorded)
    assertEquals(Map(Slt -> 300L, Spill -> 900L, Window -> 300L), e.timeouts)
    val o = Outcome.of(e, 0, Vector(Slt, Spill, Window))
    assertEquals(Vector.empty, o.red)
    // slt_test's slowest shard, 138 s of 300, is nearer its timeout than
    // spill_stress_test's 4 s of 900.
    assertEquals(Some(Slowest(Slt, 138, 300)), o.slowest)
    assertEquals(s"$Slt 138/300s 46%", o.slowest.get.text)
  }

  @Test def aRedRunNamesEveryTargetThatDidNotPass(): Unit = {
    // The recorded lines with one shard failed and one target timed out, a
    // target that did not build, and one the run never reported.
    val edited = recorded.linesIterator.map { l =>
      if (l.contains(s""""label":"$Slt","run":1,"shard":2""")) l.replace("\"PASSED\"", "\"FAILED\"")
      else if (l.contains(s""""label":"$Spill","run":1""")) l.replace("\"PASSED\"", "\"TIMEOUT\"")
      else l
    }.mkString("", "\n", "\n") +
      """{"id":{"targetCompleted":{"label":"//b:broken_test"}},"aborted":{"reason":"ANALYSIS_FAILURE"}}""" + "\n"
    val o = Outcome.of(events(edited), 3, Vector(Slt, Spill, Window, "//c:missing_test"))
    assertEquals(Vector(Red("//b:broken_test", "FAILED_TO_BUILD"), Red(Slt, "FAILED"), Red(Spill, "TIMEOUT"),
      Red("//c:missing_test", "NO_STATUS")), o.red)
  }

  @Test def aCommandThatFailsWithNoTargetToBlameIsRedItself(): Unit = {
    assertEquals(Outcome(Vector(Red("bazel", "EXIT_2")), None), Outcome.of(events(""), 2, Nil))
    assertEquals(Outcome(Vector.empty, None), Outcome.of(events(""), 0, Nil))
  }

  private val c0 = "0" * 40
  private val c1 = "1" * 40
  private val c2 = "2" * 40
  private def entry(check: String, commit: String, red: Vector[Red] = Vector.empty, dirty: Boolean = false, at: Int = 0) =
    Entry(Instant.parse("2026-11-10T13:00:00Z").plusSeconds(at.toLong), commit, dirty, check, None, None, None, red, 240,
      Some(Slowest(Slt, 138, 300)))

  @Test def anEntryReadsBackAsItWasWritten(): Unit = {
    val entries = Vector(
      entry("default", c1),
      entry("batch1", c1, Vector(Red(Slt, "TIMEOUT"), Red("//b:broken_test", "FAILED_TO_BUILD")), dirty = true),
      Entry(Instant.parse("2026-11-10T13:05:07Z"), c2, false, "campaign:metamorphic", Some(20261110000000L), Some(3000),
        None, Vector.empty, 900, None),
      Entry(Instant.parse("2026-11-10T13:05:07Z"), c2, false, "default", None, None, Some(1), Vector.empty, 3000, None),
      Entry(Instant.parse("2026-11-10T13:05:07Z"), c2, false, "coverage", None, None, None,
        Vector(Red("coverage", "UNDISPOSED_3")), 900, None, Some("engine=96.9,cli=96.3,read/csv=99.1,sql/exec=100.0")))
    entries.foreach(e => assertEquals(e, Ledger.parse(Ledger.format(e), 2)))
    assertEquals("2026-11-10T13:00:00Z\t" + c1 + "\tclean\tdefault\t-\t-\t-\tgreen\t240\t" + s"$Slt 138/300s 46%\t-",
      Ledger.format(entries.head))
    assertEquals(s"red $Slt=TIMEOUT //b:broken_test=FAILED_TO_BUILD", entries(1).outcome)

    val file = Files.createTempDirectory("ledger").resolve("ledger.tsv")
    entries.foreach(Ledger.append(file, _))
    val lines = Files.readAllLines(file)
    assertEquals(Ledger.Header, lines.get(0))
    assertEquals("one header, then a line a run", entries.size + 1, lines.size)
    assertEquals(entries, Ledger.read(file))
  }

  @Test def aLedgerLineThatIsNotOneTheRunnerWritesIsRefused(): Unit = {
    val good = Ledger.format(entry("default", c1))
    def refused(line: String, why: String): Unit = {
      val e = assertThrows(classOf[IllegalArgumentException], () => { val _ = Ledger.parse(line, 7) })
      assertTrue(e.getMessage, e.getMessage.startsWith("ledger line 7: " + why))
    }
    refused(good + "\textra", "12 fields")
    refused(good.stripSuffix("\t-"), "10 fields")
    refused(good.stripSuffix("-") + "engine=96%", "a coverage's lines 'engine=96%'")
    refused(good.replace(c1, "abc"), "a commit 'abc'")
    refused(good.replace("\tclean\t", "\tmaybe\t"), "a tree 'maybe'")
    refused(good.replace("\tgreen\t", "\tamber\t"), "an outcome 'amber'")
    refused(good.replace("\tgreen\t", "\tred //a:b\t"), "a red target '//a:b'")
    refused(good.replace("\t240\t", "\tlong\t"), "seconds 'long'")
    refused(good.replace("138/300s", "138s"), "a slowest target")
    val file = Files.createTempFile("ledger", ".tsv")
    val _ = Files.writeString(file, good + "\n")
    assertThrows(classOf[IllegalArgumentException], () => { val _ = Ledger.read(file) })
  }

  /** c0 <- c1 <- c2 = HEAD: c2 touches src/main, c1 touches only plans/. */
  private object ThreeCommits extends History {
    def head: String = c2
    def dirty: Boolean = false
    def mainCommitsSince(commit: String): Option[Int] = commit match {
      case `c0` | `c1` => Some(1)
      case `c2` => Some(0)
      case _ => None
    }
    def changesSince(commit: String): Option[Int] = commit match {
      case `c0` | `c1` => Some(1)
      case `c2` => Some(0)
      case _ => None
    }
    def untested(ref: String): Vector[(String, String)] = Vector(c2 -> "sql/exec: a change with no test")
  }

  @Test def statusGivesEachChecksLastGreenCommitAndTheChangesSince(): Unit = {
    val ledger = Vector(
      entry("default", c1, at = 0),
      entry("default", c2, at = 1),
      entry("batch1", c1, at = 2),
      entry("batch1", c2, Vector(Red(Slt, "TIMEOUT")), at = 3),
      entry("sharded", c2, dirty = true, at = 4),
      entry("campaign:old", "f" * 40, at = 5))
    val lines = Status.lines(Vector("default", "batch1", "sharded", "campaign:metamorphic"), ledger, ThreeCommits)
    assertEquals(Vector("default", "batch1", "sharded", "campaign:metamorphic", "campaign:old"), lines.map(_.check))
    val byCheck = lines.map(l => l.check -> l).toMap
    assertEquals(Some(c2), byCheck("default").lastGreen.map(_.commit))
    assertTrue("green at HEAD", byCheck("default").current)
    // Green at c1, then red at HEAD: one src/main commit since its green run.
    assertEquals(Some(1), byCheck("batch1").mainCommitsSince)
    assertFalse(byCheck("batch1").current)
    // A green run on a dirty tree is no green run of a commit.
    assertEquals(None, byCheck("sharded").lastGreen)
    assertFalse(byCheck("sharded").current)
    assertEquals(None, byCheck("campaign:metamorphic").last)
    // A commit on no ancestor of HEAD: not an ancestor.
    assertEquals(None, byCheck("campaign:old").mainCommitsSince)
    val text = Status.render(lines, ThreeCommits.untested("main"), "main", c2)
    assertTrue(text, text.startsWith("At 2222222222: 1 of 5 checks green at HEAD"))
    assertTrue(text, text.contains("campaign:metamorphic  no       never"))
    assertTrue(text, text.contains("not an ancestor"))
    assertTrue(text, text.contains("  2222222222 sql/exec: a change with no test"))
  }

  @Test def aFailingSeedIsAddedToTheReplayFileOnce(): Unit = {
    val log =
      """JUnit4 Test Runner
        |1) fuzzTlp(com.transformer.fuzz.MetamorphicFuzzTest)
        |java.lang.AssertionError: [fuzz:tlp] property failed.
        |  seed = 20261110000417   (reproduce: bazel test <target> --jvmopt='-Dfuzz.seed=20261110000417 -Dfuzz.seeds=1')
        |  minimized counterexample:
        |2) fuzzNoRec(com.transformer.fuzz.MetamorphicFuzzTest)
        |java.lang.AssertionError: [fuzz:norec] property failed.
        |  seed = -3   (reproduce: ...)
        |""".stripMargin
    val found = Outcome.failingSeeds(log)
    assertEquals(Vector("tlp" -> 20261110000417L, "norec" -> -3L), found)
    val file = Files.createTempFile("regressions", ".seeds")
    val _ = Files.writeString(file, "# a comment\nsort-parity 12")
    assertEquals(found, Regressions.append(file, found))
    assertEquals("already listed: nothing added", Vector.empty, Regressions.append(file, found :+ ("sort-parity" -> 12L)))
    assertEquals("# a comment\nsort-parity 12\ntlp 20261110000417\nnorec -3\n", Files.readString(file))
  }

  /** `.bazelrc` defines its configurations for `bazel test` alone, so the
    * build before a configuration's tests leaves the configuration out; every
    * other flag it keeps. */
  @Test def aConfigurationsBuildLeavesTheConfigurationOut(): Unit = {
    assertEquals(Vector("--test_env=FUZZ_SEED=1", "--local_test_jobs=1"),
      Runner.buildFlags(Vector("--config=verify", "--test_env=FUZZ_SEED=1", "--local_test_jobs=1")))
    assertEquals(Vector.empty, Runner.buildFlags(Vector("--config=chaos")))
  }

  /** A run's directory is kept [[Runner.KeepDays]]: a command deletes those
    * begun earlier, with what they hold, and nothing else under the logs. */
  @Test def runDirectoriesPastTheirDaysAreDeletedAndNothingElse(): Unit = {
    val logs = Files.createTempDirectory("logs")
    val old = Files.createDirectories(logs.resolve("2026-11-01T225800-examples"))
    val _ = Files.writeString(Files.createDirectories(old.resolve("jaffle-out/t")).resolve("part.csv"), "x")
    val recent = Files.createDirectories(logs.resolve("2026-11-20T010203-campaign-csv"))
    val notARun = Files.createDirectories(logs.resolve("2026-11-01-notes"))
    val lock = Files.writeString(logs.resolve("nightly.lock"), "")
    val now = Instant.parse("2026-11-24T08:00:00Z")
    assertEquals(Vector.empty, Runner.prune(logs, now, 30))
    assertEquals(Vector(old), Runner.prune(logs, now, Runner.KeepDays))
    assertFalse(Files.exists(old))
    assertTrue(Files.isDirectory(recent) && Files.isDirectory(notARun) && Files.exists(lock))
    assertEquals(Vector.empty, Runner.prune(logs.resolve("absent"), now, Runner.KeepDays))
  }

  /** Polymarket runs at `-Xmx12g`, so only on a machine of 24 GB or more. */
  @Test def polymarketRunsOnlyOnAMachineOfTwiceItsHeap(): Unit = {
    val gb = 1L << 30
    assertFalse("the 16 GB machine", Examples.polymarketFits(16 * gb))
    assertFalse(Examples.polymarketFits(24 * gb - 1))
    assertTrue(Examples.polymarketFits(24 * gb))
    assertTrue(Examples.polymarketFits(64 * gb))
    assertEquals("its -Xmx12g wants a machine of 24 GB or more, and this one has 16 GB (README, \"Heavy-load example: " +
      "polymarket\", runs it by hand)", Examples.polymarketSkip(16 * gb))
  }

  @Test def eachNightDrawsItsOwnSeeds(): Unit = {
    assertEquals(20261110000000L, Catalog.seedOfTheDay(LocalDate.parse("2026-11-10")))
    assertEquals(20261110L, Catalog.configurationSeedOfTheDay(LocalDate.parse("2026-11-10")))
    assertEquals(20261231000000L, Catalog.seedOfTheDay(LocalDate.parse("2026-12-31")))
    assertEquals(20270101000000L, Catalog.seedOfTheDay(LocalDate.parse("2027-01-01")))
    // A night's block, its seed of the day and the campaign's count, never
    // reaches the next day's.
    Catalog.Campaigns.foreach(c => assertTrue(c.name, c.nightly > 0 && c.nightly < Catalog.MaxNightlySeeds))
  }

  @Test def theConfigurationsAreTheBazelrcs(): Unit = {
    val bazelrc = Files.readString(Paths.get(".bazelrc"), StandardCharsets.UTF_8)
    assertEquals(Vector("batch1", "batch2", "sharded", "serial", "zone", "hashzero", "verify", "leaks", "chaos",
      "metamorphic", "scramble"), Catalog.configurations(bazelrc))
    assertEquals(Some(1L), Catalog.configurationSeed(bazelrc, "chaos"))
    assertEquals(Some(1L), Catalog.configurationSeed(bazelrc, "metamorphic"))
    assertEquals(None, Catalog.configurationSeed(bazelrc, "batch1"))
    assertEquals(Check.Suite("chaos", Vector("--test_env=JAVA_TOOL_OPTIONS=-Dtransformer.chaos=7")),
      Catalog.configuration("chaos", Some(7L)))
    assertEquals(Check.Suite("metamorphic", Vector("--test_env=JAVA_TOOL_OPTIONS=-Dtransformer.metamorphic=7")),
      Catalog.configuration("metamorphic", Some(7L)))
    assertEquals(Check.Suite("metamorphic", Vector("--config=metamorphic")), Catalog.configuration("metamorphic", None))
    assertEquals(Check.Suite("batch1", Vector("--config=batch1")), Catalog.configuration("batch1", Some(7L)))
  }

  /** The Markdown files a target can read are the root package's exports,
    * since no directory of docs has a BUILD file of its own: `status` counts a
    * change to those as a change a check could see, and to any other as prose. */
  @Test def theMarkdownATestReadsIsWhatTheRootBuildExports(): Unit = {
    val build = Files.readString(Paths.get("BUILD.bazel"), StandardCharsets.UTF_8)
    val exports = """(?s)exports_files\(\s*\[([^\]]*)\]""".r.findAllMatchIn(build).flatMap { m =>
      """"([^"]+)"""".r.findAllMatchIn(m.group(1)).map(_.group(1))
    }.toVector
    assertEquals(History.ReadMarkdown.toSet, exports.filter(_.endsWith(".md")).toSet)
  }

  /** Each `*_fuzz_campaign` of the fuzz package's BUILD file, with the class
    * its one source holds. */
  private def campaignTargets(build: Path): Map[String, String] = {
    val text = Files.readString(build, StandardCharsets.UTF_8)
    val target = """(?s)name = "([a-z_]+_fuzz_campaign)",\s*srcs = \["([A-Za-z]+)\.scala"\]""".r
    target.findAllMatchIn(text).map(m => s"${Catalog.FuzzPackage}:${m.group(1)}" -> m.group(2)).toMap
  }

  @Test def everyCampaignTargetIsACheckAndRunsItsOwnClassesProperties(): Unit = {
    val targets = campaignTargets(Paths.get("src/test/scala/com/transformer/fuzz/BUILD.bazel"))
    assertTrue(s"the BUILD file's campaigns: $targets", targets.size >= 16)
    assertEquals(targets.keySet, Catalog.Campaigns.map(_.target).toSet)
    Catalog.Campaigns.foreach { c =>
      assertTrue(s"${c.name}: ${c.filter}", c.filter.startsWith(s"com.transformer.fuzz.${targets(c.target)}#fuzz"))
    }
    assertEquals("a campaign a target", Catalog.Campaigns.size, targets.size)
  }
}
