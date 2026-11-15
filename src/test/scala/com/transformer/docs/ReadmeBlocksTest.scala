package com.transformer.docs

import com.transformer.cli.{Cli, Io, QuerySession, Transcript, Transcripts}
import com.transformer.core._
import com.transformer.job.DirectoryJobLoader
import com.transformer.sql.exec.SqlEngine
import com.transformer.sql.parse.SqlParser
import com.transformer.temporal.TemporalVariables
import com.transformer.viewer.{RunFolder, ViewerSession}
import org.junit.Assert._
import org.junit.Test

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.jdk.CollectionConverters._

/** README's fenced blocks and the site's `<pre>` blocks are held to what the
  * program does (plans/testing/32, W5). Each block has a disposition here,
  * by where it is and its first line ([[ReadmeBlocksTest.Dispositions]]),
  * and a block with none fails the test, so a block added to the docs is
  * one a test reads or one that says why it is not:
  *
  *   - a `transformer run` or `transformer query` line whose files are in the
  *     repository is a command of a transcript (`src/test/transcripts`, run
  *     by `cli:transcript_test`), an output path under `/tmp` written under
  *     the transcript's directory, and the result block after it, or the
  *     site's output lines, are what that transcript's command prints; any
  *     other transformer line (a placeholder, data not in the repository,
  *     `gui`, which opens a window) is parsed by `Cli.parse`;
  *   - a `sql` block runs over the jaffle-shop example as it names it (a
  *     job's table, or the data viewer's name of one), else is parsed;
  *   - a `json` block that is a `config.json` or an `output.json` is read by
  *     the loader that reads such a file (a run record's are
  *     `job:record_formats_test`'s);
  *   - a `scala` block compiles (`docs:readme_scala`, generated from README);
  *   - the option tables and the dot commands' are the usage text's and
  *     `.help`'s, both ways; the `EXPLAIN` example is what `EXPLAIN` prints;
  *   - the site's copies of the example's files are lines of those files.
  *
  * Nothing here runs `bazel`, `java -jar` of an example, `brew`, `curl`,
  * `git`, `crontab`, `launchctl`, `pip` or `python`; the GUI and the data
  * viewer are never started. */
class ReadmeBlocksTest {
  import ReadmeBlocksTest._

  @Test def everyBlockHasADisposition(): Unit = {
    val missing = blocks.filter(b => disposition(b).isEmpty)
    assertTrue(s"blocks no disposition of ReadmeBlocksTest covers:\n${missing.map(_.where).mkString("\n")}", missing.isEmpty)
    // A disposition that matches no block is stale.
    val unused = Dispositions.filterNot(d => blocks.exists(b => d.matches(b)))
    assertTrue(s"dispositions no block matches:\n${unused.mkString("\n")}", unused.isEmpty)
    println(s"[docs] ${blocks.size} blocks: " +
      blocks.groupBy(b => disposition(b).get.kind).toSeq.sortBy(_._1).map { case (k, bs) => s"$k ${bs.size}" }.mkString(", "))
  }

  /** Each `transformer run` and `transformer query` line of a block that
    * runs is a transcript's command; every other transformer line parses. */
  @Test def transformerLinesAreTranscriptsOrParse(): Unit = {
    val problems = blocks.flatMap { b =>
      val kind = disposition(b).get.kind
      commandLines(b).flatMap { case (n, words) =>
        val args = argsOf(words)
        if (kind == Kind.Runs && (args.headOption.contains("run") || args.headOption.contains("query")))
          transcriptCommand(args) match {
            case Some(_) => None
            case None => Some(s"${b.where}, line $n: no transcript runs ${args.mkString(" ")}")
          }
        else Cli.parse(placeholders(args)).left.toOption.map(why => s"${b.where}, line $n: ${args.mkString(" ")}: $why")
      }
    }
    assertTrue(problems.mkString("\n"), problems.isEmpty)
  }

  /** README's result block after a command, and the site's output lines
    * after its commands, are what the transcript of that command prints. */
  @Test def shownOutputIsTheTranscripts(): Unit = {
    val problems = Vector.newBuilder[String]
    // README: the block after a runnable query block is its output.
    blocks.sliding(2).foreach {
      case Seq(cmd, out) if cmd.source == "README.md" && disposition(cmd).exists(_.kind == Kind.Runs) &&
          disposition(out).exists(_.kind == Kind.Output) =>
        val (_, words) = commandLines(cmd).last
        transcriptCommand(argsOf(words)).foreach { c =>
          if (out.lines != stdoutLines(c)) problems += s"${out.where} is not what ${c.text.take(60)} prints:\n" +
            s"${out.lines.mkString("\n")}\n-- the transcript:\n${stdoutLines(c).mkString("\n")}"
        }
      case _ => ()
    }
    // The site: each command's output lines, the elided ones left out, are
    // the transcript's, in its order.
    blocks.filter(b => b.source.startsWith("site/") && disposition(b).exists(_.kind == Kind.Runs)).foreach { b =>
      sitePieces(b).foreach { case (words, shown) =>
        transcriptCommand(argsOf(words)).foreach { c =>
          // A run's task lines come as the tasks finish, so each line shown
          // is one printed, in any order.
          val printed = stdoutLines(c).map(normalize).toSet
          val want = shown.map(normalize).filterNot(l => l.isEmpty || l == "...")
          val missing = want.filterNot(printed)
          if (missing.nonEmpty) problems += s"${b.where}: lines shown that ${c.text.take(60)} does not print:\n" +
            missing.mkString("\n")
        }
      }
    }
    blocks.filter(b => disposition(b).exists(_.kind == Kind.SiteOutput)).foreach { b =>
      val want = b.lines.map(normalize).filterNot(l => l.isEmpty || l == "...")
      val any = transcripts.flatMap(_.commands).exists(c => want.forall(stdoutLines(c).map(normalize).toSet))
      if (!any) problems += s"${b.where}: no transcript command prints\n${want.mkString("\n")}"
    }
    val p = problems.result()
    assertTrue(p.mkString("\n\n"), p.isEmpty)
  }

  /** A `sql` block runs over the example it names, and the rest parse. */
  @Test def sqlBlocksRunOverTheExampleTheyName(): Unit = {
    val problems = blocks.filter(b => b.lang == "sql" || disposition(b).exists(_.kind == Kind.SiteSql)).flatMap { b =>
      val sql = b.lines.mkString("\n")
      disposition(b).get.kind match {
        // Every key hash 0 (--config=hashzero) makes the example's run minutes
        // long, as jaffle_shop_test's: its SQL is parsed there, and run under
        // every other configuration.
        case Kind.JobSql | Kind.ViewerSql if KeyHash.zero =>
          try { val _ = SqlParser.parse(sql); None } catch { case e: Exception => Some(s"${b.where}: ${e.getMessage}") }
        case Kind.JobSql => runOverJaffle(sql).left.toOption.map(why => s"${b.where}: $why")
        case Kind.ViewerSql => runInViewer(sql).left.toOption.map(why => s"${b.where}: $why")
        case Kind.SiteSql =>
          // The site's copy of an example file: its lines are the file's.
          val file = siteFiles(b.lines.head)
          val lines = Files.readAllLines(jaffle.resolve(file)).asScala.toVector.map(normalize).filter(_.nonEmpty)
          val shown = b.lines.map(normalize).filter(l => l.nonEmpty && !l.startsWith("--"))
          if (isSubsequence(shown, lines)) None else Some(s"${b.where}: not lines of $file:\n${shown.mkString("\n")}")
        case _ => try { val _ = SqlParser.parse(sql); None } catch { case e: Exception => Some(s"${b.where}: ${e.getMessage}") }
      }
    }
    assertTrue(problems.mkString("\n"), problems.isEmpty)
  }

  /** README's `config.json` and `output.json` load as a job's would, and the
    * site's copies of the example's are those files. */
  @Test def jsonBlocksAreReadByTheirLoaders(): Unit = {
    val problems = blocks.filter(b => disposition(b).exists(d => d.kind == Kind.InputJson || d.kind == Kind.OutputJson ||
        d.kind == Kind.SiteJson)).flatMap { b =>
      val text = b.lines.mkString("\n")
      disposition(b).get.kind match {
        case Kind.InputJson | Kind.OutputJson =>
          val job = Files.createTempDirectory(scratch, "json-")
          val data = Files.createDirectories(job.resolve("data"))
          Files.writeString(data.resolve("events.csv"), "id\n1\n")
          Files.createDirectories(job.resolve("inputs/events"))
          Files.writeString(job.resolve("inputs/events/config.json"),
            if (disposition(b).get.kind == Kind.InputJson) text else """{"path": "data/events.csv"}""")
          Files.createDirectories(job.resolve("tables/t"))
          Files.writeString(job.resolve("tables/t/main.sql"), "SELECT id FROM events")
          if (disposition(b).get.kind == Kind.OutputJson) Files.writeString(job.resolve("tables/t/output.json"), text)
          try {
            val _ = DirectoryJobLoader.load(job, Some(job.resolve("out").toString), Some(TemporalVariables(Instant.EPOCH)))
            None
          } catch { case e: Exception => Some(s"${b.where}: ${e.getMessage}") }
        case _ =>
          val file = siteFiles(b.lines.head)
          val want = Json.parse(Files.readString(jaffle.resolve(file)))
          if (Json.parse(text) == want) None else Some(s"${b.where} is not $file")
      }
    }
    assertTrue(problems.mkString("\n"), problems.isEmpty)
  }

  /** Each `scala` block is an object of `docs:readme_scala`, compiled
    * against the library as README shows it: as many objects as blocks. A
    * block that does not compile fails the build of that target. */
  @Test def everyScalaBlockIsCompiled(): Unit = {
    val scala = blocks.count(b => b.source == "README.md" && b.lang == "scala")
    assertTrue(s"$scala scala blocks", scala >= 5)
    (1 to scala).foreach { i =>
      assertTrue(s"ReadmeBlock$i", blockObject(i).exists(c => classOf[ReadmeNames].isAssignableFrom(c)))
    }
    assertTrue("one object more than README's blocks", blockObject(1 + scala).isEmpty)
  }

  /** The object of the `i`th block, loaded and never run: its body runs
    * nothing a reader's names were not given. */
  private def blockObject(i: Int): Option[Class[_]] =
    try Some(Class.forName(s"com.transformer.docs.ReadmeBlock$i$$", false, getClass.getClassLoader))
    catch { case _: ClassNotFoundException => None }

  /** The site's excerpt of a run record holds only keys README's example of
    * one holds, as the record writes them. */
  @Test def theSitesRecordExcerptHasARecordsKeys(): Unit = {
    def keys(v: JsonValue, at: String): Set[String] = v match {
      case o: JsonObject => o.fields.flatMap { case (k, x) => Set(s"$at$k") ++ keys(x, s"$at$k.") }.toSet
      case JsonArray(vs) => vs.flatMap(keys(_, at)).toSet
      case _ => Set.empty
    }
    def block(kind: String): Block = blocks.find(b => disposition(b).exists(_.kind == kind)).get
    val record = keys(Json.parse(blocks.filter(b => disposition(b).exists(_.kind == Kind.Record)).head.lines.mkString("\n")), "")
    val excerpt = keys(Json.parse(block(Kind.RecordExcerpt).lines.mkString("\n")), "")
    assertEquals("keys of the site's excerpt that README's record has not", Set.empty, excerpt -- record)
  }

  /** README's options tables are the usage text's flags, both ways, and its
    * dot commands `.help`'s; the synopsis is the usage's. */
  @Test def optionTablesAreTheUsageBothWays(): Unit = {
    val usage = Cli.Usage.linesIterator.toVector
    def usageFlags(section: String): Set[String] = {
      val from = usage.indexWhere(_.startsWith(section + " "))
      val until = usage.indexWhere(l => l.nonEmpty && !l.startsWith(" "), from + 1)
      usage.slice(from, if (until < 0) usage.size else until).flatMap { l =>
        """^\s+((?:-[a-z], )?--?[a-z-]*)""".r.findFirstMatchIn(l).map(_.group(1))
      }.flatMap(_.split(", ")).toSet
    }
    def tableFlags(header: String): Set[String] = {
      val i = readme.indexWhere(_.startsWith(header))
      readme.drop(i + 2).takeWhile(_.startsWith("|")).flatMap { row =>
        """`(-[a-z]|--[a-z-]*)""".r.findAllMatchIn(row.split('|')(1)).map(_.group(1))
      }.toSet
    }
    val runTable = tableFlags("| Option | Default | Meaning |")
    val queryTable = tableFlags("| Option | Meaning |")
    assertEquals("run's options", usageFlags("run"), runTable)
    assertEquals("query's options", usageFlags("query"), queryTable)
    val synopsis = blocks.find(b => disposition(b).exists(_.kind == Kind.Synopsis)).get.lines
    assertEquals(usage.slice(1, 1 + synopsis.size).map(_.trim), synopsis)
    val dots = {
      val i = readme.indexWhere(_.startsWith("| Command | Does |"))
      readme.drop(i + 2).takeWhile(_.startsWith("|")).flatMap(r => """`(\.[a-z]+)""".r.findAllMatchIn(r).map(_.group(1)))
    }.toSet
    assertEquals(QuerySession.DotCommands.map(_._1.takeWhile(_ != ' ')).toSet + ".exit", dots)
  }

  /** README's run exit codes are those its transcripts show, and none other. */
  @Test def runsExitCodesAreTheTranscripts(): Unit = {
    val i = readme.indexWhere(_.startsWith("| Code | Meaning |"))
    val listed = readme.drop(i + 2).takeWhile(_.startsWith("|")).map(r => r.split('|')(1).trim.stripPrefix("`").stripSuffix("`").toInt).toSet
    val shown = transcripts.flatMap(_.commands).filter(_.args.headOption.contains("run")).map(_.expected.exit).toSet ++
      transcripts.flatMap(_.commands).filter(c => c.expected.exit == Cli.ExitUsage).map(_.expected.exit)
    assertEquals(listed, shown)
  }

  /** README's EXPLAIN example is what EXPLAIN prints over `t(a, s)` and
    * `u(a, x)`. */
  @Test def theExplainExampleIsWhatExplainPrints(): Unit = {
    val b = blocks.find(b => disposition(b).exists(_.kind == Kind.Explain)).get
    val query = b.lines.head
    val shown = b.lines.drop(1).dropWhile(_.isEmpty)
    val catalog = new Catalog
    catalog.register("t", new MaterializedView(Schema(Vector(Field("a", DataType.IntType), Field("s", DataType.StringType))), IndexedSeq(IndexedSeq.empty)))
    catalog.register("u", new MaterializedView(Schema(Vector(Field("a", DataType.IntType), Field("x", DataType.StringType))), IndexedSeq(IndexedSeq.empty)))
    assertEquals(shown, SqlEngine.explain(query.stripPrefix("EXPLAIN "), catalog))
  }

  /** The shell example's statements run, over the example's orders. */
  @Test def theShellExampleRuns(): Unit = {
    val b = blocks.find(b => disposition(b).exists(_.kind == Kind.Shell)).get
    val script = b.lines.map(_.replaceFirst("""^\s*(transformer|\.\.\.)> ?""", "")).mkString("\n")
    val session = new QuerySession
    session.addTable("orders", jaffle.resolve("data/raw_orders.csv").toString, None, Map.empty)
    val (ok, out, err) = run(session, script)
    assertTrue(s"$err\n$out", ok && err.isEmpty && out.contains("store_id"))
  }
}

object ReadmeBlocksTest {

  /** What a block is, and what the test does with it. */
  object Kind {
    /** Command lines, `transformer run` and `query` ones a transcript's. */
    val Runs = "runs as transcripts"
    /** Command lines parsed by `Cli.parse` alone: a placeholder, data not in
      * the repository, or `gui`, which opens a window. */
    val Parsed = "parsed only"
    /** A command's output, held to its transcript. */
    val Output = "a command's output"
    val SiteOutput = "a run's output, a transcript's lines"
    val JobSql = "SQL run over the jaffle-shop job"
    val ViewerSql = "SQL run in the data viewer's catalog"
    val ParsedSql = "SQL parsed only: its data is not in the repository"
    val SiteSql = "a copy of an example's SQL file"
    val SiteJson = "a copy of an example's JSON file"
    val InputJson = "a config.json the loader reads"
    val OutputJson = "an output.json the loader reads"
    val Record = "a run record, job:record_formats_test's"
    val RecordExcerpt = "an excerpt of a run record, its keys a record's"
    val Scala = "Scala docs:readme_scala compiles"
    val Synopsis = "the usage text's synopsis"
    val Explain = "EXPLAIN's output"
    val Shell = "the shell's statements, run"
    val Text = "text: no command, SQL or file"
    val NotCli = "a command of another program, never run"
  }

  /** A block's disposition: where it is, the start of its first line, what it is, and why. */
  final case class Disposition(source: String, first: String, kind: String, why: String = "") {
    def matches(b: Block): Boolean = b.source == source && b.firstLine.startsWith(first)
  }

  val Dispositions: Vector[Disposition] = Vector(
    Disposition("README.md", "# Build the single deploy jar.", Kind.Runs, "bazel builds the jar; gui is parsed"),
    Disposition("README.md", "<jobDir>/", Kind.Text, "a job's layout"),
    Disposition("README.md", "-- tables/orders/main.sql", Kind.JobSql),
    Disposition("README.md", "{\n  \"path\": \"data/events.csv\"", Kind.InputJson),
    Disposition("README.md", "-- tables/customers/validations/", Kind.JobSql),
    Disposition("README.md", "{ \"format\": \"parquet\", \"partitionBy\"", Kind.OutputJson),
    Disposition("README.md", "transformer run <jobDir>", Kind.Synopsis),
    Disposition("README.md", "Error: The job did not start", Kind.Text,
      "the run transcript's unparsed job prints this error, at its own path"),
    Disposition("README.md", "java -jar transformer.jar query \\", Kind.Runs),
    Disposition("README.md", 0x250c.toChar.toString, Kind.Output),
    Disposition("README.md", "transformer> CREATE VIEW big", Kind.Shell),
    Disposition("README.md", "java -XX:SharedArchiveFile", Kind.Parsed,
      "trades.parquet is not in the repository, and the flags write under $HOME"),
    Disposition("README.md", "BashOperator(", Kind.Parsed, "Airflow's: its command is parsed, `{{ ts }}` an instant"),
    Disposition("README.md", "This is a transformer project", Kind.Parsed, "a brief with placeholders"),
    Disposition("README.md", "java -jar transformer.jar gui", Kind.Parsed, "gui opens a window"),
    Disposition("README.md", "bazel build //:transformer_viewer_deploy.jar", Kind.NotCli, "the data viewer opens a window"),
    Disposition("README.md", "/data/runs/", Kind.Text, "a folder of runs"),
    Disposition("README.md", "SELECT s.segment", Kind.ParsedSql, "the marketing dataset is not in the repository"),
    Disposition("README.md", "SELECT CAST(o.ordered_at AS DATE) AS day", Kind.ViewerSql),
    Disposition("README.md", "/tmp/out/day=20260101/spend_by_tier/_run.json", Kind.Text, "paths of a run's records"),
    Disposition("README.md", "{\n  \"schemaVersion\": 1,\n  \"taskName\"", Kind.Record),
    Disposition("README.md", "{\n  \"schemaVersion\": 1,\n  \"succeeded\"", Kind.Record),
    Disposition("README.md", "new CsvReader(files", Kind.Scala),
    Disposition("README.md", "[ WITH <name>", Kind.Text, "the grammar of a SELECT"),
    Disposition("README.md", "EXPLAIN SELECT t.a, u.x", Kind.Explain),
    Disposition("README.md", "# Each launcher takes", Kind.NotCli, "the examples' launchers, which their tests and the runner's examples check run"),
    Disposition("README.md", "bazel build //examples/polymarket", Kind.NotCli, "polymarket's data is not in the repository"),
    Disposition("README.md", "import com.transformer.job._", Kind.Scala),
    Disposition("README.md", "import com.transformer.core.Catalog\nimport com.transformer.read.csv", Kind.Scala),
    Disposition("README.md", "import com.transformer.core.Catalog\nimport com.transformer.sql.plan", Kind.Scala),
    Disposition("README.md", "import com.transformer.job.DirectoryJobLoader", Kind.Scala),
    Disposition("README.md", "load(\"@rules_scala//scala:scala.bzl\"", Kind.Text, "a BUILD file, which Bazel reads"),
    Disposition("README.md", "bazel build //path/to/your", Kind.NotCli, "Bazel"),
    Disposition("README.md", "# Global enable via env var", Kind.Parsed, "metrics on a run, parsed"),
    Disposition("README.md", "bazel test //...", Kind.NotCli, "Bazel"),
    Disposition("README.md", ".\n", Kind.Text, "the project's layout"),
    Disposition("site/index.html", "$ java -jar transformer.jar run examples/jaffle_shop/job", Kind.Runs),
    Disposition("site/index.html", "jaffle_shop/job/", Kind.Text, "the example's layout"),
    Disposition("site/index.html", "-- Passes when no rows come back.", Kind.SiteSql),
    Disposition("site/index.html", "Add a weekly_revenue table", Kind.Text, "a prompt for an agent"),
    Disposition("site/index.html", "{\n  \"taskName\": \"orders\"", Kind.RecordExcerpt),
    Disposition("site/index.html", "$ java -jar transformer.jar gui", Kind.Parsed, "gui opens a window"),
    Disposition("site/index.html", "$ java -jar transformer_viewer.jar", Kind.NotCli, "the data viewer opens a window"),
    Disposition("site/index.html", "BashOperator(", Kind.Parsed, "Airflow's"),
    Disposition("site/setup.html", "$ java -version", Kind.NotCli, "Java's"),
    Disposition("site/setup.html", "$ git clone", Kind.NotCli, "git and Bazel"),
    Disposition("site/setup.html", "$ java -Xmx2g -jar transformer.jar run examples/jaffle_shop/job", Kind.Runs),
    Disposition("site/setup.html", "/tmp/jaffle-out/", Kind.Text, "a run's output directory"),
    Disposition("site/setup.html", "$ java -jar transformer.jar query --job", Kind.Runs),
    Disposition("site/setup.html", "$ java -jar transformer.jar gui", Kind.Parsed, "gui opens a window"),
    Disposition("site/setup.html", "$ bazel build //:transformer_viewer_deploy.jar", Kind.NotCli, "the data viewer opens a window"),
    Disposition("site/setup.html", "{ \"path\": \"data/raw_orders.csv\" }", Kind.SiteJson),
    Disposition("site/setup.html", "SELECT\n  id", Kind.SiteSql),
    Disposition("site/setup.html", "{ \"format\": \"parquet\" }", Kind.SiteJson),
    Disposition("site/setup.html", "-- A validation passes when it returns zero rows.", Kind.SiteSql),
    Disposition("site/setup.html", "  ValidationFailed customers", Kind.SiteOutput),
    Disposition("site/setup.html", "This is a transformer project", Kind.Parsed, "a brief with placeholders"))

  /** The example file each of the site's copies is, by its first line. */
  val siteFiles: Map[String, String] = Map(
    "-- Passes when no rows come back." -> "tables/orders/validations/order_total_balances.sql",
    "SELECT" -> "tables/stg_orders/main.sql",
    "-- A validation passes when it returns zero rows." -> "tables/customers/validations/customer_type_accepted_values.sql",
    "{ \"path\": \"data/raw_orders.csv\" }" -> "inputs/raw_orders/config.json",
    "{ \"format\": \"parquet\" }" -> "tables/orders/output.json")

  def disposition(b: Block): Option[Disposition] = Dispositions.find(_.matches(b))

  /** A fenced block of README or a `<pre>` of the site: its file, the line
    * it starts on, its language, and its lines, the site's tags dropped. */
  final case class Block(source: String, line: Int, lang: String, lines: Vector[String]) {
    def firstLine: String = lines.mkString("\n")
    def where: String = s"$source:$line (${lines.headOption.getOrElse("").take(50)})"
  }

  lazy val readme: Vector[String] = new String(Files.readAllBytes(Paths.get("README.md")), UTF_8).split("\n", -1).toVector

  lazy val blocks: Vector[Block] = readmeBlocks ++ siteBlocks("site/index.html") ++ siteBlocks("site/setup.html")

  private def readmeBlocks: Vector[Block] = {
    val out = Vector.newBuilder[Block]
    var i = 0
    while (i < readme.size) {
      if (readme(i).startsWith("```")) {
        val lang = readme(i).drop(3).trim
        val end = readme.indexWhere(_.startsWith("```"), i + 1)
        out += Block("README.md", i + 1, lang, readme.slice(i + 1, end))
        i = end + 1
      } else i += 1
    }
    out.result()
  }

  private def siteBlocks(file: String): Vector[Block] = {
    val html = new String(Files.readAllBytes(Paths.get(file)), UTF_8)
    """(?s)<pre([^>]*)>(.*?)</pre>""".r.findAllMatchIn(html).map { m =>
      val line = html.substring(0, m.start).count(_ == '\n') + 1
      val text = m.group(2).replaceAll("<[^>]+>", "").replace("&lt;", "<").replace("&gt;", ">").replace("&rarr;", "->")
        .replace("&amp;", "&")
      Block(file, line, if (m.group(1).contains("term")) "term" else "", text.split("\n", -1).toVector)
    }.toVector
  }

  /** The lines of `b` that run the transformer CLI, each with the line it
    * starts on and its words: a `java ... -jar ...transformer.jar` command,
    * after a `$ ` prompt, a label or a variable set before it, its
    * continuation lines joined. Airflow's command is the Python strings that
    * make it, its templates rendered as Airflow renders them. */
  def commandLines(b: Block): Vector[(Int, Vector[String])] = {
    val lines =
      if (b.firstLine.startsWith("BashOperator(")) Vector(
        """"([^"]*)"""".r.findAllMatchIn(b.lines.mkString("\n")).map(_.group(1)).toVector
          .dropWhile(!_.contains("java ")).mkString.replace("{{ ds_nodash }}", "20260101")
          .replace("{{ ts }}", "2026-01-01T00:00:00+00:00"))
      else b.lines.map(_.stripPrefix("$ "))
    val out = Vector.newBuilder[(Int, Vector[String])]
    var i = 0
    while (i < lines.size) {
      val at = lines(i).indexOf("java ")
      if (at >= 0 && lines(i).contains("transformer")) {
        var text = lines(i).substring(at)
        val start = i
        while ((text.endsWith("\\") || Transcript.Words.split(text).isLeft) && i + 1 < lines.size) {
          i += 1
          text = text + "\n" + lines(i)
        }
        Transcript.Words.split(text).toOption.filter(w => w.exists(_.endsWith("transformer.jar")))
          .foreach(w => out += (start + 1 -> w))
      }
      i += 1
    }
    out.result()
  }

  /** A command's words after `java [flags] -jar <jar>`, up to a `#` comment. */
  def argsOf(words: Vector[String]): Vector[String] =
    words.dropWhile(_ != "-jar").drop(2).takeWhile(!_.startsWith("#"))

  /** `args` with the docs' placeholders made values the parser reads. */
  def placeholders(args: Vector[String]): Vector[String] = args.map {
    case "<jobDir>" => "job"
    case "<dir>" => "out"
    case "..." => "SELECT 1"
    case a => a
  }

  /** `args` as a transcript writes them: an output under `/tmp` under the
    * transcript's directory. */
  def inTranscript(args: Vector[String]): Vector[String] = args.map(a => if (a.startsWith("/tmp/")) a.stripPrefix("/") else a)

  lazy val transcripts: Vector[Transcript] = Transcripts.files().map(Transcript.read)

  def transcriptCommand(args: Vector[String]): Option[Transcript.Command] = {
    val want = inTranscript(args).map(normalize)
    transcripts.flatMap(_.commands).find(_.args.map(normalize) == want)
  }

  /** A transcript command's standard output, a line each. */
  def stdoutLines(c: Transcript.Command): Vector[String] = {
    val s = c.expected.outText
    (if (s.endsWith("\n")) s.dropRight(1) else s).split("\n", -1).toVector
  }

  /** A line with its white space runs made one space, and a run's duration
    * and job directory as a transcript writes them. */
  def normalize(l: String): String =
    l.replaceAll("""\s+\d+ ms$""", " # ms").replaceAll("""\s+# ms$""", " # ms").replace("/path/to/transformer", "$SCRATCH")
      .replaceAll("""\s+""", " ").trim

  /** The site's runnable block, cut into its commands, each with the lines
    * shown after it: a command starts with a `$ ` prompt and goes on while a
    * backslash or a quote leaves it open. */
  def sitePieces(b: Block): Vector[(Vector[String], Vector[String])] = {
    val out = Vector.newBuilder[(Vector[String], Vector[String])]
    val ls = b.lines
    var i = 0
    while (i < ls.size) {
      if (ls(i).startsWith("$ ")) {
        var j = i
        var text = ls(i).stripPrefix("$ ")
        while ((text.endsWith("\\") || Transcript.Words.split(text).isLeft) && j + 1 < ls.size) { j += 1; text += "\n" + ls(j) }
        var k = j + 1
        while (k < ls.size && !ls(k).startsWith("$ ")) k += 1
        out += (Transcript.Words.split(text).getOrElse(Vector.empty) -> ls.slice(j + 1, k))
        i = k
      } else i += 1
    }
    out.result()
  }

  def isSubsequence(want: Seq[String], in: Seq[String]): Boolean = {
    var i = 0
    in.foreach(l => if (i < want.size && want(i) == l) i += 1)
    i == want.size
  }

  // ---------------------------------------------------------------------------
  // The jaffle-shop example, run once
  // ---------------------------------------------------------------------------

  /** The example's job, as the test's data names it. */
  val jaffle: Path = Paths.get("examples/jaffle_shop/job")

  lazy val scratch: Path = Files.createTempDirectory(Paths.get(sys.env.getOrElse("TEST_TMPDIR",
    System.getProperty("java.io.tmpdir"))), "readme-")

  /** A run of the example into a folder the data viewer reads it from, as
    * the dataset `jaffle_out`. */
  lazy val jaffleRun: Path = {
    val out = scratch.resolve("runs").resolve("jaffle_out")
    val job = DirectoryJobLoader.load(jaffle, Some(out.toString), Some(TemporalVariables(Instant.parse("2026-01-01T00:00:00Z"))))
    val result = job.run(SqlEngine)
    assertTrue(s"the example's run: ${result.error}", result.succeeded)
    out
  }

  private def run(session: QuerySession, script: String): (Boolean, String, String) = {
    val out = new ByteArrayOutputStream()
    val err = new ByteArrayOutputStream()
    val ok = session.runScript(script, new Io(new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8)))
    (ok, out.toString(UTF_8), err.toString(UTF_8))
  }

  /** `sql` over the example's inputs and the tables of its run. */
  def runOverJaffle(sql: String): Either[String, Unit] = {
    val session = new QuerySession
    val warnings = new ByteArrayOutputStream()
    session.addJob(jaffle, Some(jaffleRun.toString), Instant.parse("2026-01-01T00:00:00Z"), new PrintStream(warnings, true, UTF_8))
    val (ok, out, err) = run(session, sql)
    if (ok && err.isEmpty) Right(()) else Left(s"$err$out")
  }

  /** `sql` in the data viewer's catalog of the folder the example ran into. */
  def runInViewer(sql: String): Either[String, Unit] = {
    val session = new ViewerSession
    session.open(RunFolder.scan(jaffleRun.getParent))
    try {
      val q = SqlEngine.execute(sql, session.queryCatalog.catalogFor(sql))
      try { q.batches.foreach(_ => ()); Right(()) } finally q.close()
    } catch { case e: Exception => Left(e.getMessage) }
  }
}
