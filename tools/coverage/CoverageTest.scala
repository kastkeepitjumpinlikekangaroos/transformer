package com.transformer.tools.coverage

import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

/** The analysis over a recorded run: `testdata/fixture.jar`, compiled from
  * `testdata/Fixture.scala.txt`, run under JaCoCo's agent as `Fixture a`
  * (`fixture-a.exec`) and as `Fixture b` (`fixture-b.exec`), read as two
  * tiers. The jar and the data are recorded, not built, so a compiler that
  * writes other bytes cannot part them: to record them again, compile the
  * fixture with the build's scalac and run it under the agent as the two
  * files' names say (docs/testing.md, "Coverage"). */
class CoverageTest {

  private val testdata = Paths.get("tools/coverage/testdata")
  private val source = new String(Files.readAllBytes(testdata.resolve("Fixture.scala.txt")), StandardCharsets.UTF_8)
  private val path = "com/transformer/fixture/Fixture.scala"
  private val classes = Analysis.classFiles(Vector(testdata.resolve("fixture.jar")), _ => true)
  private val a: Path = testdata.resolve("fixture-a.exec")
  private val b: Path = testdata.resolve("fixture-b.exec")

  private def lineOf(text: String): Int = {
    val i = source.split("\n", -1).indexWhere(_.contains(text))
    assertTrue(s"the fixture has no line holding $text", i >= 0)
    i + 1
  }

  private def coverage(unreached: Vector[Unreached] = Vector.empty): Coverage =
    Coverage.of(Analysis.analyze(Vector(a, b), classes),
      Vector("a" -> Analysis.analyze(Vector(a), classes), "b" -> Analysis.analyze(Vector(b), classes)), unreached,
      p => if (p == path) Some(source) else None)

  @Test def theRecordedDataMatchesTheJarsClasses(): Unit = {
    assertEquals(Vector("com/transformer/fixture/Fixture$.class", "com/transformer/fixture/Fixture.class"),
      classes.map(_._1).sorted)
    assertEquals(Vector.empty, Analysis.mismatched(Vector(a, b), classes))
    assertEquals(Vector(path), Analysis.analyze(Vector(a, b), classes).map(_.path))
  }

  @Test def aLineIsRunWhenEitherTiersDataRanIt(): Unit = {
    val total = Analysis.analyze(Vector(a, b), classes).head.byNumber
    val onlyA = Analysis.analyze(Vector(a), classes).head.byNumber
    val onlyB = Analysis.analyze(Vector(b), classes).head.byNumber
    val sum = lineOf("      sum(3)")
    val string = lineOf("      kind(\"x\")")
    assertTrue(onlyA(sum).run && !onlyB(sum).run && total(sum).run)
    assertTrue(!onlyA(string).run && onlyB(string).run && total(string).run)
    assertFalse(total(lineOf("    val y = x * 2")).run)
  }

  @Test def aHandWrittenConditionalIsAnIfAWhileAnAndOrAnOrInCode(): Unit = {
    val conditional = Items.conditionalLines(source)
    Seq("if (x > 0) 1 else -1", "= a && b", "while (i < n)", "if (s < 0)", "if (x > 1 &&", "x < 10) x").foreach(t =>
      assertTrue(t, conditional(lineOf(t))))
    Seq("v match {", "case _: Int", "val which", "* fixture.jar").foreach(t => assertFalse(t, conditional(lineOf(t))))
    assertEquals("a word in a comment or a string is no conditional", Set(1), Items.conditionalLines(
      "if (a) b\n// if (c) d && e\nval s = \"while || x\"\n"))
  }

  /** `which == "a"` tests `which` for null before it calls `equals`, a
    * jump scalac wrote whose null side no run takes; both sides of the `if`
    * someone wrote are taken. A raw branch, no side never taken. */
  @Test def scalasNullTestOfAnEqualityIsNoSideNeverTaken(): Unit = {
    val line = Analysis.analyze(Vector(a, b), classes).head.byNumber(lineOf("if (which == \"a\")"))
    assertTrue(line.run && line.missedBranches > 0)
    assertEquals(0, line.missedOwn)
    assertFalse(coverage().items.exists(_.text.contains("which == \"a\"")))
    val sign = Analysis.analyze(Vector(a, b), classes).head.byNumber(lineOf("def sign"))
    assertEquals(1, sign.missedOwn)
  }

  /** A method that returns `Nothing` hides the line that calls it from
    * JaCoCo (no probe after the call runs), so the analysis names it. */
  @Test def aMethodThatNeverReturnsIsNamed(): Unit =
    assertEquals(Vector("refuse" -> lineOf("def refuse")), Analysis.analyze(Vector(a, b), classes).head.neverReturn)

  @Test def anItemIsARunOfLinesNeverRunOrWithASideNeverTaken(): Unit = {
    val c = coverage()
    def item(first: String): Item = c.items.find(_.first == lineOf(first)).getOrElse(
      throw new AssertionError(s"no item starts at '$first': ${c.items.map(_.where)}"))
    // A side never taken alone on its line: x is always 5.
    assertEquals(Vector(Kind.SideNeverTaken), item("def sign").lines.map(_.kind))
    assertEquals(Vector(Kind.SideNeverTaken), item("def both").lines.map(_.kind))
    // The condition's line and the line it guards, one item.
    val throws = item("if (s < 0)")
    assertEquals(Vector(Kind.SideNeverTaken, Kind.NeverRun), throws.lines.map(_.kind))
    assertEquals(s"fixture/Fixture.scala:${lineOf("if (s < 0)")}-${lineOf("throw new")}", throws.where)
    // A method never called; the next, never called either, is an item of
    // its own though no line of code runs between them.
    val never = item("if (x > 1 &&")
    assertEquals(Seq("if (x > 1 &&", "x < 10) x", "else 0"), never.lines.map(_.text.trim))
    assertTrue(never.lines.forall(_.kind == Kind.NeverRun))
    assertEquals(Seq("val y = x * 2", "y + 1"), item("val y = x * 2").lines.map(_.text.trim))
    // A match's case no run took is a line never run; the match's own type
    // tests are raw branches, no item of their own.
    assertEquals(Vector(Kind.NeverRun), item("case _ => \"other\"").lines.map(_.kind))
    assertFalse(c.items.exists(_.text.startsWith("case _: Int")))
    assertEquals(Vector(Kind.NeverRun), item("def refuse").lines.map(_.kind))
    assertEquals(c.items.map(i => i.where + " " + i.lines.map(_.kind.describe)).mkString("; "), 7, c.items.size)
  }

  @Test def theFiguresCountLinesBranchesAndTiers(): Unit = {
    val c = coverage()
    val f = c.figures(_ => true)
    val lines = Analysis.analyze(Vector(a, b), classes).head.lines
    assertEquals(lines.size, f.lines)
    assertEquals(lines.count(_.run), f.run)
    assertEquals(f.lines - f.run, f.neverRun)
    assertEquals(lines.map(_.branches).sum, f.branches)
    assertEquals(3, f.sidesNeverTaken)
    // a ran kind(1) and sum(3), b kind("x"): each ran lines the other did not.
    assertEquals(Vector(f.run - f.byTier(1), f.run - f.byTier(0)), f.only)
    assertTrue(f.only.forall(_ > 0))
    assertEquals(7, f.items)
    assertEquals("no item has a disposition", 7, f.undisposed)
  }

  @Test def aDispositionCoversTheItemsWhoseFirstLineHasItsTextAndGoesStale(): Unit = {
    val file = "fixture/Fixture.scala"
    val guard = Unreached(file, "if (s < 0)", "a sum of naturals is never negative")
    val gone = Unreached(file, "if (s < -1)", "no such line")
    val c = coverage(Vector(guard, gone))
    assertEquals(Some(guard), c.items.find(_.text == "if (s < 0)").flatMap(c.disposition))
    assertEquals(6, c.undisposed.size)
    assertEquals(Vector(gone), c.stale)
    assertEquals(Vector(gone), Unreached.absent(Vector(guard, gone), f => if (f == file) Some(source) else None))
    // One a race takes in some runs is never stale, though its text must be
    // on a line of its file.
    val raced = Unreached(file, "if (s < -1)", "Flaky: taken when two threads meet")
    assertEquals(Vector.empty, coverage(Vector(guard, raced)).stale)
    assertEquals(Vector(raced), Unreached.absent(Vector(raced), f => if (f == file) Some(source) else None))
  }

  @Test def theReportNamesEveryItemAndTheLedgerEveryPackage(): Unit = {
    val c = coverage(Vector(Unreached("fixture/Fixture.scala", "if (s < 0)", "a sum of naturals is never negative")))
    val md = Report.markdown(c, "Coverage of the fixture")
    assertTrue(md.contains("## The engine's items with no disposition (6)"))
    assertTrue(md.contains("## The engine's methods that never return (1)"))
    assertTrue(md.contains(s"- `fixture/Fixture.scala:${lineOf("def refuse")}` `refuse`"))
    assertTrue(md.contains("Unreached: a sum of naturals is never negative"))
    assertTrue(md.contains(s"${lineOf("throw new")}  " + "      throw new IllegalStateException(\"negative\")    [never run]"))
    assertTrue(md.contains("| engine | ") && md.contains("| fixture | ") && md.contains("| fixture/Fixture.scala | "))
    val f = c.figures(_ => true)
    assertEquals(s"engine=${Report.percent(f.run, f.lines).stripSuffix("%")},fixture=${Report.percent(f.run, f.lines).stripSuffix("%")}",
      c.ledgerFigures)
    val tsv = Report.tsv(c).split("\n")
    assertEquals("file\tfirst\tlast\tnever_run\tsides_never_taken\tdisposition\ttext", tsv.head)
    assertEquals(8, tsv.length)
  }

  @Test def aConfigurationsOptionsAreItsLineOfBazelrc(): Unit = {
    val bazelrc = new String(Files.readAllBytes(Paths.get(".bazelrc")), StandardCharsets.UTF_8)
    assertEquals("", Take.configurationOptions(bazelrc, None))
    assertEquals("-Dtransformer.verify=true", Take.configurationOptions(bazelrc, Some("verify")))
    assertEquals("-Duser.timezone=America/St_Johns -Duser.language=tr -Duser.country=TR",
      Take.configurationOptions(bazelrc, Some("zone")))
    assertThrows(classOf[IllegalArgumentException], () => { val _ = Take.configurationOptions(bazelrc, Some("nosuch")) })
    val agent = Paths.get("/x/jacocoagent.jar")
    val exec = Paths.get("/runs/1/hand-written.exec")
    assertEquals(Vector("--nocache_test_results", "--sandbox_writable_path=/runs/1",
      "--test_env=JAVA_TOOL_OPTIONS=-Dtransformer.verify=true -javaagent:/x/jacocoagent.jar=destfile=" +
        "/runs/1/hand-written.exec,append=true,includes=com.transformer.*,sessionid=coverage"),
      Take.flags(agent, exec, "-Dtransformer.verify=true"))
  }

  /** Every line of unreached.tsv names a line its file holds, in the
    * engine's sources; a line that went is stale without a run. */
  @Test def everyDispositionNamesALineOfItsFile(): Unit = {
    val entries = Unreached.read(Paths.get(Run.UnreachedFile))
    val root = Paths.get("src/main/scala/com/transformer")
    def text(file: String): Option[String] = {
      val f = root.resolve(file)
      if (Files.isRegularFile(f)) Some(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)) else None
    }
    entries.foreach(e => assertTrue(s"${e.file} is not one of the engine's files", Coverage.inEngine(e.file)))
    val absent = Unreached.absent(entries, text)
    assertTrue("lines of unreached.tsv whose text no line of their file holds (each went or changed):\n" +
      absent.map(e => s"  ${e.file}: ${e.text}").mkString("\n"), absent.isEmpty)
  }
}
