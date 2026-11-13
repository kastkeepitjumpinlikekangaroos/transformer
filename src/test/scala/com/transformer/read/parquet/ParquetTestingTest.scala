package com.transformer.read.parquet

import com.transformer.core.{Catalog, ColumnarBatch, ExecutionOptions, MaterializedView}
import com.transformer.fuzz.{PushdownGen, PushdownSql, Rng}
import com.transformer.fuzz.oracle.{ParquetMutation, ParquetRefusal, PushdownDifferential}
import com.transformer.slt.Ledger
import com.transformer.sql.exec.SqlEngine
import com.transformer.write.csv.{CsvRowWriter, CsvWriteOptions}
import org.junit.Assert._
import org.junit.Test

import java.io.{ByteArrayInputStream, StringWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{Callable, Executors, ThreadFactory, TimeUnit, TimeoutException}
import java.util.zip.GZIPInputStream
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** Parquet files other programs wrote, each held to its line of its
  * directory's `MANIFEST` (README.md there says how each line was made):
  *
  *   - `reads <rows> <expect>`: the file reads, `SELECT *` giving `rows` rows
  *     and `COUNT(*)` as many, and the engine's CSV text of them is the
  *     expect file's, or their values are those of upstream's `*_expect.csv`;
  *   - `reads <rows>`: the file reads `rows` rows and `COUNT(*)` as many, its
  *     values held to nothing (a fuzzer's file of `arrow-testing/` or
  *     `duckdb/`);
  *   - `refused by-design <id>`: it is refused under the ledger's rule `id`
  *     (docs/gotchas.md), the message holding the rule's refusal text;
  *   - `refused <text>`: it is refused, the message holding `text`.
  *
  * Every refusal is the reader's own (`oracle.ParquetRefusal.problems`): an
  * `IllegalArgumentException`, or an `ArithmeticException` for a value past
  * what the engine holds, whose message names the file first and shows none
  * of parquet-mr's words. A file that reads where its line says it is
  * refused fails too, so a refusal held as a finding cannot outlive its fix.
  *
  * Each file is read within [[TimeLimitSeconds]], at the batch capacity of
  * the run (`--config=batch1` reads every file a row at a time), and a file
  * of the fuzzers' corpora ([[Corpora]]) within the bounds of the mutation
  * property, its time and every thread's allocation (plans/testing/23, W4).
  */
class ParquetTestingTest {
  import ParquetTestingTest._

  @Test def everyFileHasOneLineAndEveryLineAFile(): Unit = {
    val listed = manifest.map(_.file)
    assertEquals("files with more than one line", Vector.empty, listed.diff(listed.distinct))
    val onDisk = parquetFiles(Root)
    assertEquals("files with no line", Vector.empty, onDisk.filterNot(listed.toSet))
    assertEquals("lines with no file", Vector.empty, listed.filterNot(onDisk.toSet))
    manifest.collect { case Line(f, Reads(_, Some(expect)), _) if !Files.isRegularFile(Root.resolve(expect)) => f }
      .foreach(f => fail(s"$f: its expect file is not there"))
    manifest.collect { case Line(f, Reads(_, None), _) if !Corpora.exists(c => f.startsWith(c)) => f }
      .foreach(f => fail(s"$f: a file outside the fuzzers' corpora reads to an expect file"))
  }

  @Test def everyFileIsReadOrRefusedAsItsLineSays(): Unit = {
    val started = System.nanoTime
    val problems = manifest.flatMap(l => check(l).map(p => s"MANIFEST:${l.number}: ${l.file}: $p"))
    val tally = manifest.groupBy(l => l.outcome match {
      case _: Reads => "reads"
      case _: RefusedByDesign => "refused by design"
      case _: Refused => "refused"
    }).map { case (k, v) => s"$k ${v.length}" }.toSeq.sorted
    println(s"[parquet-testing] ${manifest.length} files in ${(System.nanoTime - started) / 1000000} ms: " +
      tally.mkString(", "))
    assertTrue(problems.mkString("\n"), problems.isEmpty)
  }

  /** pyarrow left NaN out of `floats.parquet`'s bounds, so each float column's
    * maximum is Infinity while a row holds NaN, which the engine orders above
    * it: a pushed `"double" > 'Infinity'` was judged by that maximum, skipped
    * the only row group and returned nothing where `"double" + 0 >
    * 'Infinity'` returned the NaN (plans/testing/22, finding 1). */
  @Test def aPushedComparisonKeepsTheNaNPyarrowsBoundsLeaveOut(): Unit = {
    val catalog = new Catalog
    catalog.register("t", ParquetReader.fromPath(Root.resolve("pyarrow/floats.parquet").toString))
    def find(sql: String): Seq[Double] =
      SqlEngine.execute(sql, catalog, ExecutionOptions.Default).batches.flatMap { b =>
        (0 until b.numRows).map(r => b.column(0).getBoxed(r).asInstanceOf[Number].doubleValue)
      }.toSeq
    def same(want: Seq[Double], got: Seq[Double]): Boolean =
      want.length == got.length && want.zip(got).forall { case (a, b) => java.lang.Double.compare(a, b) == 0 }
    for (c <- Seq("float", "double", "half"); (op, want) <- Seq(
        ">" -> Seq(Double.NaN), ">=" -> Seq(Double.NaN, Double.PositiveInfinity), "<>" -> Seq(1.5, Double.NaN,
          Double.NegativeInfinity, -0.0, if (c == "float") Float.MinPositiveValue.toDouble else if (c == "double")
            Double.MinPositiveValue else 5.9604645E-8f.toDouble))) {
      val sql = s"""SELECT "$c" FROM t WHERE "$c" $op 'Infinity'"""
      val got = find(sql)
      assertTrue(s"$sql gave $got, not $want", same(want, got))
    }
  }

  /** parquet-testing's `nation.dict-malformed.parquet` gives its column
    * `name` a chunk 15 bytes shorter than its pages, which leave out its
    * data page's last bytes. Read alone, `name` was the last chunk read, and
    * parquet-mr's reader reads its page on past the chunk's end into a buffer
    * it never flips, so the page held none of those bytes, and the decoder
    * read the bit-packed indices they held as zeros: rows 8 to 24 read as
    * `ALGERIA`, where pyarrow reads `INDIA`, `INDONESIA` and the rest
    * (plans/testing/13's P1, measured again by plans/testing/23, W6). The
    * column alone is refused now, as the whole file is; pyarrow, padding
    * every chunk for files of this writer, reads it. */
  @Test def theMalformedDictionaryFilesColumnAloneIsRefusedNotMisread(): Unit = {
    val file = Root.resolve("data/nation.dict-malformed.parquet")
    val catalog = new Catalog
    catalog.register("t", ParquetReader.fromPath(file.toString))
    val thrown =
      try { SqlEngine.execute("SELECT name FROM t", catalog, ExecutionOptions.Default).batches.foreach(_ => ()); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull("the column was read", thrown)
    assertTrue(thrown.getMessage, thrown.getMessage.startsWith("Parquet file '") && thrown.getMessage.endsWith(
      "nation.dict-malformed.parquet' column 'name', row group 0: a page does not decode: " +
        "RLE / bit-packed data ends before its values"))
    // The other columns, which their chunks hold whole, read as pyarrow reads them.
    val keys = SqlEngine.execute("SELECT nation_key, region_key FROM t", catalog, ExecutionOptions.Default).batches
      .flatMap(b => (0 until b.numRows).map(r => (b.column(0).getBoxed(r), b.column(1).getBoxed(r)))).toVector
    assertEquals((0 until 25).toVector, keys.map(_._1))
    assertEquals(Vector(0, 1, 1, 1, 4, 0, 3, 3, 2, 2, 4, 4, 2, 4, 0, 0, 0, 1, 2, 3, 4, 2, 3, 3, 1), keys.map(_._2))
  }

  /** A pushed predicate answers as the unpushed one over each file that
    * reads (plans/testing/22, W3). Other programs wrote these files, so
    * their statistics are as their writers leave them: pyarrow's with NaN
    * out of a float's bounds, parquet-mr's with it in, Impala's, Spark's,
    * parquet-rs's. For each file, a few predicates `PushdownSql` draws from
    * its columns' values and its footer's bounds, and each one's mirror, run
    * over the file's parquet view, a partition a row group, against the same
    * query over its rows held in memory, which nothing can skip
    * (`oracle/PushdownDifferential`). Before plans/testing/22 every file was
    * read whole, and no predicate was pushed into one. */
  @Test def aPushedPredicateAnswersAsEachFilesRowsDo(): Unit = {
    val started = System.nanoTime
    var queries, refused, pushed, skipping = 0
    manifest.collect { case Line(f, Reads(_, Some(_)), _) => f }.foreach { f =>
      val path = Root.resolve(f)
      val view = ParquetReader.fromPath(path.toString, ColumnarBatch.DefaultCapacity, 1L)
      val held = MaterializedView.materializeInParallel(view)
      val columns = PushdownGen.columnsOfFile(path, held)
      val rng = new Rng(f.hashCode.toLong)
      (0 until math.min(12, 3 * columns.length)).foreach { _ =>
        val p = PushdownSql.draw(rng, columns)
        Seq(p.sql, p.mirror).distinct.foreach { where =>
          val o = PushdownDifferential.check(s"SELECT * FROM t WHERE $where", view, held, s"$f (MANIFEST)")
          queries += 1
          if (o.rejected) refused += 1
          if (o.pushed) pushed += 1
          if (o.skipped > 0) skipping += 1
        }
      }
    }
    println(s"[parquet-testing] pushdown: $queries queries in ${(System.nanoTime - started) / 1000000} ms, " +
      s"$pushed pushed, $skipping skipping row groups, $refused refused by the binder")
    assertTrue(s"$refused of $queries refused", refused * 10 <= queries)
    assertTrue(s"$pushed of $queries pushed", pushed * 5 >= queries)
    assertTrue(s"$skipping of $queries skipping", skipping >= 20)
  }

  /** What is wrong with `l`'s file against its line, if anything. */
  private def check(l: Line): Option[String] = {
    val path = Root.resolve(l.file)
    val corpus = Corpora.exists(c => l.file.startsWith(c))
    val before = ParquetMutation.allocated()
    val started = System.nanoTime
    val outcome = withTimeLimit(read(path))
    val (spent, millis) = (ParquetMutation.allocated() - before, (System.nanoTime - started) / 1000000)
    if (corpus && millis > ParquetMutation.TimeLimitSeconds * 1000)
      return Some(s"read or refused in $millis ms, past the mutation property's ${ParquetMutation.TimeLimitSeconds} s")
    if (corpus && spent > ParquetMutation.AllocationBound)
      return Some(s"every thread allocated $spent bytes reading it, past the mutation property's ${ParquetMutation.AllocationBound}")
    outcome match {
      case None => Some(s"not read or refused within $TimeLimitSeconds s")
      case Some(Right(r)) => l.outcome match {
        case Reads(rows, expect) =>
          if (r.rows != rows) Some(s"read ${r.rows} rows, where its line says $rows")
          else if (r.count != rows) Some(s"COUNT(*) is ${r.count}, where a scan reads $rows rows")
          else expect.flatMap(e => differs(r.text, Root.resolve(e)))
        case _ => Some(s"read ${r.rows} rows, where its line says it is refused")
      }
      case Some(Left(e)) => l.outcome match {
        case Reads(_, _) => Some(s"refused, where its line says it reads: ${e.getClass.getName}: ${e.getMessage}")
        case RefusedByDesign(id) =>
          ParquetRefusal.problems(path, e).orElse(ledger.rule(id) match {
            case None => Some(s"the ledger has no rule '$id'; the nearest is '${ledger.nearest(id)}'")
            case Some(rule) if !rule.refuses => Some(s"'$id' is no refusal's rule")
            case Some(rule) if !e.getMessage.contains(rule.refusal.get) =>
              Some(s"refused without '${rule.refusal.get}', the text of '$id': ${e.getMessage}")
            case _ => None
          })
        case Refused(text) =>
          ParquetRefusal.problems(path, e).orElse(
            if (e.getMessage.contains(text)) None else Some(s"refused without '$text': ${e.getMessage}"))
      }
    }
  }
}

object ParquetTestingTest {

  /** Where the files are: the runfiles tree under Bazel. */
  val Root: Path = Paths.get("src/test/data/parquet-testing")

  val TimeLimitSeconds: Long = 60L

  /** The fuzzers' corpora: arrow-testing's `data/parquet/fuzzing` and
    * `encoding-fuzzing`, and DuckDB's broken files (plans/testing/23, W4),
    * whose files are named as their fuzzers named them, most with no
    * extension. */
  val Corpora: Seq[String] = Seq("arrow-testing/", "duckdb/")

  sealed trait Outcome
  final case class Reads(rows: Long, expect: Option[String]) extends Outcome
  final case class RefusedByDesign(id: String) extends Outcome
  final case class Refused(text: String) extends Outcome

  final case class Line(file: String, outcome: Outcome, number: Int)

  /** A manifest's lines; a `#` starts a comment, and a blank line is none. */
  def parse(text: String): Vector[Line] =
    text.split("\n", -1).toVector.zipWithIndex.flatMap { case (raw, i) =>
      val l = raw.takeWhile(_ != '#').trim
      if (l.isEmpty) None
      else Some(l.split("\\s+", 3) match {
        case Array(f, "reads", rest) => rest.split("\\s+") match {
          case Array(n, expect) if n.forall(_.isDigit) => Line(f, Reads(n.toLong, Some(expect)), i + 1)
          case Array(n) if n.forall(_.isDigit) => Line(f, Reads(n.toLong, None), i + 1)
          case _ => throw new IllegalArgumentException(s"MANIFEST:${i + 1}: 'reads' takes a row count and an expect file")
        }
        case Array(f, "refused", rest) =>
          rest.split("\\s+") match {
            case Array("by-design", id) => Line(f, RefusedByDesign(id), i + 1)
            case _ => Line(f, Refused(rest), i + 1)
          }
        case _ => throw new IllegalArgumentException(s"MANIFEST:${i + 1}: a line is '<file> reads ...' or '<file> refused ...'")
      })
    }

  lazy val manifest: Vector[Line] =
    parse(new String(Files.readAllBytes(Root.resolve(Ledger.ManifestName)), StandardCharsets.UTF_8))

  lazy val ledger: Ledger = Ledger.load(Ledger.DefaultPath)

  /** The parquet files under `dir`, by their paths from it: every file of
    * the fuzzers' corpora but their READMEs and licences, whatever its name,
    * and elsewhere each file named as parquet. */
  def parquetFiles(dir: Path): Vector[String] = {
    val walk = Files.walk(dir)
    def corpusFile(n: String) = Corpora.exists(n.startsWith) && {
      val name = n.substring(n.lastIndexOf('/') + 1)
      name != "README.md" && !name.startsWith("LICENSE")
    }
    try walk.iterator.asScala.filter(Files.isRegularFile(_)).map(p => dir.relativize(p).toString.replace('\\', '/'))
      .filter(n => corpusFile(n) || n.endsWith(".parquet") || n.endsWith(".parquet.encrypted"))
      .filterNot(_.startsWith("expect/")).filterNot(n => Corpora.exists(n.startsWith) && !corpusFile(n))
      .toVector.sorted
    finally walk.close()
  }

  /** What reading a file gave: its rows, `COUNT(*)`, and the CSV text of
    * `SELECT *`, as `transformer query --format csv` prints it. */
  final case class Read(rows: Long, count: Long, text: String)

  def read(path: Path): Read = {
    val catalog = new Catalog
    catalog.register("t", ParquetReader.fromPath(path.toString))
    val q = SqlEngine.execute("SELECT * FROM t", catalog, ExecutionOptions.Default)
    val out = new StringWriter
    val writer = new CsvRowWriter(out, q.schema, CsvWriteOptions(), s"the reading of $path")
    var rows = 0L
    q.batches.foreach { b => writer.write(b); rows += b.numRows }
    val count = SqlEngine.execute("SELECT COUNT(*) AS n FROM t", catalog, ExecutionOptions.Default).batches
      .collectFirst { case b if b.numRows > 0 => b.column(0).getBoxed(0).asInstanceOf[Long] }.getOrElse(-1L)
    Read(rows, count, out.toString)
  }

  /** Whether `text` differs from what `expect` holds: the same text for an
    * expect file of this repo's (gzipped when its name ends `.gz`), the same
    * values for upstream's `*_expect.csv`, whose header is not compared. */
  def differs(text: String, expect: Path): Option[String] = {
    val bytes = Files.readAllBytes(expect)
    val want = new String(
      if (expect.toString.endsWith(".gz")) new GZIPInputStream(new ByteArrayInputStream(bytes)).readAllBytes() else bytes,
      StandardCharsets.UTF_8)
    if (expect.getFileName.toString.endsWith("_expect.csv")) {
      val (got, wanted) = (cells(text).drop(1), cells(want).drop(1))
      if (got.length != wanted.length) Some(s"${got.length} rows, where ${expect.getFileName} has ${wanted.length}")
      else got.indices.find(i => got(i) != wanted(i)).map(i =>
        s"row ${i + 1} is ${got(i).mkString(",")}, where ${expect.getFileName} has ${wanted(i).mkString(",")}")
    } else if (text == want) None
    else {
      val (a, b) = (text.split("\n", -1), want.split("\n", -1))
      val i = a.indices.find(k => k >= b.length || a(k) != b(k)).getOrElse(a.length)
      Some(s"its CSV text differs from ${expect.getFileName} at line ${i + 1}: " +
        s"'${a.lift(i).getOrElse("")}', where it has '${b.lift(i).getOrElse("")}'")
    }
  }

  /** CSV text as rows of fields: a quoted field is its text, an empty field
    * that is not quoted NULL (None), as both the engine's writer and
    * upstream's expect files write them. */
  def cells(text: String): Vector[Vector[Option[String]]] = {
    val rows = Vector.newBuilder[Vector[Option[String]]]
    val row = Vector.newBuilder[Option[String]]
    val field = new StringBuilder
    var quoted, inQuotes, any = false
    def endField(): Unit = {
      row += (if (quoted || field.nonEmpty) Some(field.result()) else None)
      field.clear(); quoted = false
    }
    var i = 0
    while (i < text.length) {
      val c = text.charAt(i)
      if (inQuotes) {
        if (c == '"' && i + 1 < text.length && text.charAt(i + 1) == '"') { field += '"'; i += 1 }
        else if (c == '"') inQuotes = false
        else field += c
      } else c match {
        case '"' => inQuotes = true; quoted = true; any = true
        case ',' => endField(); any = true
        case '\n' => endField(); rows += row.result(); row.clear(); any = false
        case '\r' => ()
        case _ => field += c; any = true
      }
      i += 1
    }
    if (any) { endField(); rows += row.result() }
    rows.result()
  }

  /** `body`'s value or what it threw, or None when it took past
    * [[TimeLimitSeconds]]. */
  def withTimeLimit[A](body: => A): Option[Either[Throwable, A]] = {
    val pool = Executors.newSingleThreadExecutor(new ThreadFactory {
      def newThread(r: Runnable): Thread = { val t = new Thread(r, "parquet-testing-read"); t.setDaemon(true); t }
    })
    try {
      val f = pool.submit(new Callable[Either[Throwable, A]] {
        def call(): Either[Throwable, A] = try Right(body) catch { case e: Throwable if NonFatal(e) => Left(e) }
      })
      try Some(f.get(TimeLimitSeconds, TimeUnit.SECONDS))
      catch { case _: TimeoutException => f.cancel(true); None }
    } finally pool.shutdownNow()
  }
}
