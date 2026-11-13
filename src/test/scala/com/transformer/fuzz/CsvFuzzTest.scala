package com.transformer.fuzz

import com.transformer.core.{ColumnVector, DataType, Field, Schema}
import com.transformer.fuzz.CsvTextGen.{Blank, CastTextCase, DataCase, InferenceCase, Malformed, MutatedCase, Row, TextCase}
import com.transformer.fuzz.oracle.{CsvRoundTrip, InferenceRoundTrip}
import com.transformer.job.{DirectoryJobLoader, JobRunRecord, TaskRunRecord}
import com.transformer.read.csv.{CsvOptions, CsvReader, CsvValues}
import com.transformer.sql.plan.Casts
import org.junit.Assert._
import org.junit.Test

import scala.collection.mutable

/** Property-based gate over the CSV reader and writer, which every other
  * fuzzer reaches only through in-memory views.
  *
  * Four properties ([[CsvRoundTrip]], [[InferenceRoundTrip]], and the fourth
  * here):
  *
  *   - '''data round trip''': what `CsvWriter` writes under any option bag,
  *     read back with `CsvOptions.forWrittenFile` (how a job re-reads a task's
  *     output), is what it wrote, every type and every value of it; a value
  *     the charset cannot hold fails the write by name;
  *   - '''text''': CSV text written here, with its fields known, reads as
  *     those fields through the parser and the reader, and malformed text
  *     fails naming its file and line;
  *   - '''inference''': read with types inferred, each column takes the
  *     narrowest type its sample reads as, every value is what its text says,
  *     a later value that does not fit fails by name, and a second and third
  *     pass agree;
  *   - '''cast''': a CAST reads text as a number or a boolean exactly
  *     where a column of that type does, as the same value.
  *
  * Found before it landed (each now pinned by `csv_row_parser_test`,
  * `csv_reader_test`, `csv_writer_test` or `data_job_test`): a NULL in a
  * one-column table lost its row, an empty string came back NULL, a BINARY
  * could not be read back at all, the writer did not escape a custom escape,
  * a delimiter past ASCII crashed it, an unclosed quote swallowed the rest of
  * a file, inference typed `1.5` and `true` as a BOOLEAN that read 1.5 as
  * false, and a later BOOLEAN read `yes` as false.
  *
  * Budgets are small (each case writes and reads real files) and scale with
  * `-Dfuzz.seeds=N` / `FUZZ_SEEDS=N` against `csv_fuzz_campaign`.
  */
class CsvFuzzTest {

  private val DefaultCsvSeeds: Int = 300

  @Test def fuzzDataRoundTrip(): Unit =
    Props.forAll[DataCase]("csv-data-round-trip", CsvTextGen.dataCase, Shrinker.csvDataCase,
      count = Props.seedCountOr(DefaultCsvSeeds)) { c => CsvRoundTrip.checkData(c); () }

  @Test def fuzzText(): Unit =
    Props.forAll[TextCase]("csv-text", CsvTextGen.textCase, Shrinker.csvTextCase,
      count = Props.seedCountOr(DefaultCsvSeeds)) { c => CsvRoundTrip.checkText(c); () }

  @Test def fuzzInferenceRoundTrip(): Unit =
    Props.forAll[InferenceCase]("csv-inference-round-trip", CsvTextGen.inferenceCase, Shrinker.csvInferenceCase,
      count = Props.seedCountOr(DefaultCsvSeeds)) { c => InferenceRoundTrip.check(c); () }

  /** A CAST reads text as a number, a boolean, a date or a timestamp exactly
    * where a CSV column of that type does, as the same value. A CAST read
    * Java's grammar, so `5d`, ` 5`, `0x1p3`, digits of other scripts and
    * `1e400` were numbers to it and not to CSV (plans/robustness/24); a CSV
    * column read `Instant.parse`'s grammar, so `T24:00:00Z`, a lowercase `t`
    * or `z` and a leap second were timestamps to it and not to a CAST
    * (plans/testing/24, finding 4). Both read through `NumberText` and
    * `DateTimeText` now, and a reader of its own on either side fails here.
    * Two differences are the rule's: a CAST's text may write a space where
    * ISO writes the `T`, which a CSV field may not, and a CAST rounds a
    * DECIMAL's text half up to the scale, where a CSV column, which reads
    * exactly, refuses it. Each case reads no file, so its budget is larger. */
  @Test def fuzzCastReadsTextAsCsvDoes(): Unit =
    Props.forAll[CastTextCase]("cast-reads-as-csv", CsvTextGen.castTextCase, _ => Iterator.empty,
      count = Props.seedCountOr(DefaultCsvSeeds * 10)) { c =>
      def fail(why: String): Nothing = throw new AssertionError(s"[cast-reads-as-csv] $c: $why")
      def shown(r: Either[String, Any]): String = r.fold(_ => "no value", RowOracle.describe)
      (castAndCsv(c), c.dataType) match {
        case ((Right(a), Right(b)), _) =>
          if (!RowOracle.identical(a, b)) fail(s"CAST reads ${RowOracle.describe(a)}, CSV ${RowOracle.describe(b)}")
        case ((Left(_), Left(_)), _) => ()
        case ((Right(a), Left(_)), DataType.TimestampType) if spaced(c.text) =>
          val iso = castAndCsv(c.copy(text = c.text.substring(0, 10) + "T" + c.text.substring(11)))._2
          if (!iso.exists(RowOracle.identical(a, _))) fail(s"CAST reads ${RowOracle.describe(a)}, CSV its T form as ${shown(iso)}")
        case ((Right(a), Left(_)), d: DataType.DecimalType) =>
          // A CAST rounds where a CSV column refuses: the value's digits past
          // the scale.
          val exact = scala.util.Try(new java.math.BigDecimal(c.text)).toOption
          val rounds = exact.exists(e => scala.util.Try(e.setScale(d.scale, java.math.RoundingMode.UNNECESSARY)).isFailure)
          if (!rounds || !exact.exists(e => RowOracle.identical(a, e.setScale(d.scale, java.math.RoundingMode.HALF_UP))))
            fail(s"CAST reads ${RowOracle.describe(a)}, CSV no value, and the text is no value CSV would round")
        case ((cast, csv), _) => fail(s"CAST gives ${shown(cast)}, CSV ${shown(csv)}")
      }
    }

  /** Whether `text` writes a space where ISO writes a timestamp's `T`. */
  private def spaced(text: String): Boolean = text.length > 10 && text.charAt(10) == ' '

  /** Text of the number grammar, with an exponent of up to twelve digits, is
    * read or refused by a CAST and by a CSV column of every numeric type
    * within a time bound, a refusal in each one's own words. A DECIMAL's text
    * was read as a `BigDecimal` and its scale set, which computes 10 to the
    * exponent first: `1e100000000` did not return (plans/testing/24, W1). */
  @Test def fuzzNumberTextIsReadInBoundedTime(): Unit = {
    val worker = java.util.concurrent.Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, "bounded-number-read"); t.setDaemon(true); t
    }
    try Props.forAll[CsvTextGen.BoundedNumberCase]("number-text-bounded", CsvTextGen.boundedNumberCase,
      _ => Iterator.empty, count = Props.seedCountOr(DefaultCsvSeeds * 10)) { c =>
      val reads = worker.submit(new java.util.concurrent.Callable[Unit] {
        def call(): Unit = c.types.foreach { t =>
          try t match {
            case d: DataType.DecimalType => Casts.toWrittenDecimal(c.text, d)
            case _ => Casts.cast(c.text, DataType.StringType, t)
          } catch { case _: IllegalArgumentException => () }
          try CsvValues.parseInto(ColumnVector.allocate(t, 1), 0, c.text, t)
          catch { case _: CsvValues.Unreadable => () }
        }
      })
      try reads.get(BoundSeconds, java.util.concurrent.TimeUnit.SECONDS)
      catch {
        case _: java.util.concurrent.TimeoutException =>
          throw new AssertionError(s"[number-text-bounded] $c: not read or refused within $BoundSeconds s")
        case e: java.util.concurrent.ExecutionException => throw e.getCause
      }
      ()
    } finally { val _ = worker.shutdownNow() }
  }

  /** The time a number's text takes to be read by every numeric type, at
    * most: microseconds, but for a machine that is busy. */
  private val BoundSeconds = 5L

  // ---- bytes mutated ---------------------------------------------------------------

  private lazy val Records: Map[String, Array[Byte]] = Map(
    "_run.json" -> java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("src/test/data/records/golden/kept/_run.json")),
    "job.json" -> java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("src/test/data/records/golden/job.json")))

  private val Configs: Seq[String] = Seq(
    """{"path": "data/t.csv"}""",
    """{"path": "data/t.csv", "cache": false, "format": "csv"}""",
    """{"path": "data/t.csv", "options": {"delimiter": ";", "header": true, "nullValue": "NA", "maxRowChars": 1000}}""",
    """{"path": "data/t.csv", "options": {"read_partition_size_bytes": "64", "escape": "\\", "charset": "UTF-8"}}""")

  private val Inserted: Seq[Array[Byte]] = Seq[Seq[Int]](Seq(0x00), Seq(0xff), Seq(0xc3), Seq(0x80), Seq(0xe2, 0x82),
    Seq(0xef, 0xbb, 0xbf), Seq('"'), Seq('"', '"'), Seq(','), Seq(';'), Seq('\n'), Seq('\r'), Seq('\\'),
    Seq('{'), Seq('}'), Seq('['), Seq(']'), Seq(':'), Seq('9'), Seq('-'), Seq('e'), Seq('.'))
    .map(_.map(_.toByte).toArray)

  private def mutatedCase(rng: Rng): MutatedCase = {
    val kind = rng.weighted((5, "csv"), (2, "_run.json"), (2, "job.json"), (2, "config.json"))
    val (base, options) = kind match {
      case "csv" =>
        val c = CsvTextGen.textCase(rng.split())
        val drawn = c.format.options.filter { case (k, _) => k != "lineEnding" }
        val sizes = rng.weighted((3, Map.empty[String, String]), (1, Map("maxRowChars" -> rng.between(1, 200).toString)))
        (CsvTextGen.encode(c), drawn ++ sizes ++ (if (rng.bool(0.3)) Map("read_partition_size_bytes" -> rng.between(1, 64).toString)
          else Map.empty[String, String]))
      case "config.json" => (rng.oneOf(Configs).getBytes(java.nio.charset.StandardCharsets.UTF_8), Map.empty[String, String])
      case record => (Records(record), Map.empty[String, String])
    }
    var bytes = base
    val edits = Vector.newBuilder[String]
    (0 until rng.between(1, 4)).foreach { _ =>
      val at = if (bytes.isEmpty) 0 else rng.nextInt(bytes.length)
      rng.weighted[() => Unit](
        (3, () => if (bytes.nonEmpty) { val b = rng.nextInt(256).toByte; bytes = bytes.updated(at, b); edits += s"byte $at = ${b & 0xff}" }),
        (3, () => { val ins = rng.oneOf(Inserted); bytes = bytes.patch(at, ins, 0); edits += s"insert ${ins.map(_ & 0xff).mkString(",")} at $at" }),
        (2, () => { val n = rng.between(1, 8); bytes = bytes.patch(at, Array.empty[Byte], n); edits += s"delete $n at $at" }),
        (1, () => { val n = rng.between(1, 16); bytes = bytes.patch(at, bytes.slice(at, at + n), 0); edits += s"repeat $n at $at" }),
        (1, () => { bytes = bytes.take(at); edits += s"cut at $at" }))()
    }
    MutatedCase(kind, bytes, options, edits.result())
  }

  /** A file the engine reads, its bytes mutated, is read or refused naming
    * where, within time and allocation bounds: a CSV file's rows or a
    * refusal `CSV file '<it>' ...`, a run record or why it is unreadable
    * naming it, a config file's job or a refusal naming the input and the
    * file (plans/testing/24, W8). */
  @Test def fuzzMutatedFilesAreReadOrRefusedWhereTheyAre(): Unit = {
    val worker = java.util.concurrent.Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, "mutated-read"); t.setDaemon(true); t
    }
    val threads = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    try Props.forAll[MutatedCase]("mutated-files", mutatedCase, _ => Iterator.empty,
      count = Props.seedCountOr(DefaultCsvSeeds)) { c =>
      val dir = java.nio.file.Files.createTempDirectory("mutated-")
      try {
        val read = worker.submit(new java.util.concurrent.Callable[(Option[String], Long)] {
          def call(): (Option[String], Long) = {
            val before = threads.getCurrentThreadAllocatedBytes
            val problem = readMutated(c, dir)
            (problem, threads.getCurrentThreadAllocatedBytes - before)
          }
        })
        val (problem, allocated) =
          try read.get(BoundSeconds, java.util.concurrent.TimeUnit.SECONDS)
          catch {
            case _: java.util.concurrent.TimeoutException =>
              throw new AssertionError(s"[mutated-files] $c: not read or refused within $BoundSeconds s")
            case e: java.util.concurrent.ExecutionException =>
              throw new AssertionError(s"[mutated-files] $c: ${e.getCause.getClass.getName}: ${e.getCause.getMessage}", e.getCause)
          }
        problem.foreach(p => throw new AssertionError(s"[mutated-files] $c: $p"))
        if (allocated > MutatedAllocationBound)
          throw new AssertionError(s"[mutated-files] $c: read with $allocated bytes allocated, past $MutatedAllocationBound")
      } finally deleteTree(dir)
    } finally { val _ = worker.shutdownNow() }
  }

  /** The bytes a mutated file's read may allocate: the CSV parser's buffer,
    * a batch of every column, and their copies, many times over. */
  private val MutatedAllocationBound = 256L * 1024 * 1024

  /** What is wrong with how `c`'s file was read, if anything. */
  private def readMutated(c: MutatedCase, dir: java.nio.file.Path): Option[String] = {
    def write(rel: String, bytes: Array[Byte]): java.nio.file.Path = {
      val p = dir.resolve(rel)
      java.nio.file.Files.createDirectories(p.getParent)
      java.nio.file.Files.write(p, bytes)
    }
    c.kind match {
      case "csv" =>
        val file = write("t.csv", c.bytes)
        try {
          val options = CsvOptions.fromMap(c.options).copy(partitionBytes =
            c.options.get("read_partition_size_bytes").map(_.toLong).getOrElse(CsvOptions.DefaultPartitionBytes))
          val reader = new CsvReader(IndexedSeq(file), options)
          (0 until reader.numPartitions).foreach(p => reader.readPartition(p).foreach(_ => ()))
          None
        } catch {
          case e: IllegalArgumentException if String.valueOf(e.getMessage).startsWith(s"CSV file '$file'") => None
          case e: IllegalArgumentException => Some(s"refused without naming the file: ${e.getMessage}")
        }
      case "_run.json" =>
        val file = write(TaskRunRecord.FileName, c.bytes)
        TaskRunRecord.load(dir) match {
          case Right(_) => None
          case Left(why) => if (why.contains(file.toString)) None else Some(s"unreadable without naming the file: $why")
        }
      case "job.json" =>
        val file = write("job.json", c.bytes)
        JobRunRecord.load(file) match {
          case Right(_) => None
          case Left(why) => if (why.contains(file.toString)) None else Some(s"unreadable without naming the file: $why")
        }
      case _ =>
        write("data/t.csv", "a,b\n1,2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8))
        write("tables/q/main.sql", "SELECT a FROM t".getBytes(java.nio.charset.StandardCharsets.UTF_8))
        write("inputs/t/config.json", c.bytes)
        try { val _ = DirectoryJobLoader.load(dir, outputDir = Some(dir.resolve("out").toString)); None }
        catch {
          case e: IllegalArgumentException if String.valueOf(e.getMessage).startsWith("input 't' (config.json): ") ||
            String.valueOf(e.getMessage).startsWith(s"${dir.resolve("inputs/t/config.json")} is not UTF-8 text") => None
          case e: IllegalArgumentException => Some(s"refused without naming the file: ${e.getMessage}")
        }
    }
  }

  private def deleteTree(dir: java.nio.file.Path): Unit = {
    val paths = java.nio.file.Files.walk(dir)
    try paths.sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]()).forEach(p => java.nio.file.Files.deleteIfExists(p))
    finally paths.close()
  }

  /** The mutation property's corpus reaches each kind of file refused, a CSV
    * and a config read, a CSV refused past its row limit and as not UTF-8,
    * and a record and a config refused by the parser and by the encoding
    * rule, or it holds of mutants that never reach them. A record's few edits
    * leave it a record next to never: measured on 2026-11-13, of 400 seeds,
    * no `_run.json` read. */
  @Test def mutatedFilesReachEveryKindOfRefusal(): Unit = {
    val n = 400
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until n).foreach { seed =>
      val c = mutatedCase(new Rng(seed.toLong))
      val dir = java.nio.file.Files.createTempDirectory("mutated-guard-")
      try {
        val refusal: Option[String] = c.kind match {
          case "csv" =>
            val file = dir.resolve("t.csv")
            java.nio.file.Files.write(file, c.bytes)
            try {
              val r = new CsvReader(IndexedSeq(file), CsvOptions.fromMap(c.options))
              (0 until r.numPartitions).foreach(p => r.readPartition(p).foreach(_ => ()))
              None
            } catch { case e: IllegalArgumentException => Some(e.getMessage) }
          case "_run.json" =>
            java.nio.file.Files.write(dir.resolve(TaskRunRecord.FileName), c.bytes)
            TaskRunRecord.load(dir).left.toOption
          case "job.json" =>
            java.nio.file.Files.write(dir.resolve("job.json"), c.bytes)
            JobRunRecord.load(dir.resolve("job.json")).left.toOption
          case _ =>
            readMutated(c, dir).orElse {
              try { val _ = DirectoryJobLoader.load(dir, outputDir = Some(dir.resolve("out").toString)); None }
              catch { case e: IllegalArgumentException => Some(e.getMessage) }
            }
        }
        counts(s"${c.kind} ${if (refusal.isDefined) "refused" else "read"}") += 1
        refusal.foreach { m =>
          if (m.contains("the most a row may hold")) counts("a CSV row past its limit") += 1
          if (m.contains("is not valid UTF-8") || m.contains("is not UTF-8 text")) counts(s"${c.kind} not UTF-8") += 1
          if (m.contains("JSON parse error")) counts(s"${c.kind} not JSON") += 1
        }
      } finally deleteTree(dir)
    }
    println(s"[csv] mutated files over $n seeds: ${counts.toSeq.sorted.map { case (k, v) => s"$k $v" }.mkString(", ")}")
    for (k <- Seq("csv read", "csv refused", "_run.json refused", "job.json refused",
        "config.json read", "config.json refused", "a CSV row past its limit", "csv not UTF-8", "_run.json not JSON",
        "_run.json not UTF-8", "job.json not JSON", "config.json not JSON"))
      assertTrue(s"$k: ${counts(k)}", counts(k) >= 2)
  }

  /** What a CAST and a CSV column of the case's type read its text as: for a
    * DECIMAL, the CAST a query writes. */
  private def castAndCsv(c: CastTextCase): (Either[String, Any], Either[String, Any]) = {
    val cast =
      try Right(c.dataType match {
        case d: DataType.DecimalType => Casts.toWrittenDecimal(c.text, d)
        case t => Casts.cast(c.text, DataType.StringType, t)
      })
      catch { case e: IllegalArgumentException => Left(e.getMessage) }
    val csv =
      try {
        val v = ColumnVector.allocate(c.dataType, 1)
        CsvValues.parseInto(v, 0, c.text, c.dataType)
        Right(v.getBoxed(0))
      } catch { case _: CsvValues.Unreadable => Left("unreadable") }
    (cast, csv)
  }

  /** The cast property needs, of every kind of type it reads (a number or a
    * boolean, a DECIMAL, a DATE, a TIMESTAMP), text both read and text both
    * refuse; numbers that Java's grammar reads and the engine's does not; a
    * DECIMAL a CAST rounds; a timestamp with a space for its `T`; and each
    * timestamp form the JDK's lenient grammar reads and the engine's does not
    * (`T24:00`, a lowercase `t` or `z`, a leap second), or it holds of a
    * corpus that cannot tell the grammars apart. */
  @Test def castCorpusReachesBothGrammars(): Unit = {
    val n = 3000
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until n).foreach { seed =>
      val c = CsvTextGen.castTextCase(new Rng(seed.toLong))
      val (cast, csv) = castAndCsv(c)
      val kind = c.dataType match {
        case _: DataType.DecimalType => "decimal"
        case DataType.DateType => "date"
        case DataType.TimestampType => "timestamp"
        case _ => "number"
      }
      counts(s"$kind read by both") += (if (cast.isRight && csv.isRight) 1 else 0)
      counts(s"$kind refused by both") += (if (cast.isLeft && csv.isLeft) 1 else 0)
      if (kind == "number") {
        val java = scala.util.Try(c.dataType match {
          case DataType.IntType => c.text.toInt
          case DataType.LongType => c.text.toLong
          case DataType.FloatType => c.text.toFloat
          case DataType.DoubleType => c.text.toDouble
          case _ => throw new NumberFormatException
        }).isSuccess
        counts("number Java's grammar alone reads") += (if (java && cast.isLeft) 1 else 0)
      }
      counts("decimal a CAST rounds") += (if (kind == "decimal" && cast.isRight && csv.isLeft) 1 else 0)
      if (kind == "timestamp") {
        counts("timestamp with a space for its T, read by a CAST") += (if (spaced(c.text) && cast.isRight) 1 else 0)
        val lenient = scala.util.Try(java.time.Instant.parse(c.text)).isSuccess
        counts("timestamp T24:00 the JDK reads") += (if (lenient && c.text.contains("T24:")) 1 else 0)
        counts("timestamp in lowercase the JDK reads") += (if (lenient && (c.text.contains('t') || c.text.contains('z'))) 1 else 0)
        counts("timestamp with a leap second the JDK reads") += (if (lenient && c.text.matches(".*:60([.Zz+-].*)?")) 1 else 0)
      }
    }
    println(s"[csv] cast corpus over $n seeds:")
    counts.toSeq.sorted.foreach { case (k, v) => println(f"  $v%6d  $k") }
    for (kind <- Seq("number", "decimal", "date", "timestamp"); outcome <- Seq("read by both", "refused by both"))
      assertTrue(s"$kind $outcome: ${counts(s"$kind $outcome")}", counts(s"$kind $outcome") > n / 60)
    for (k <- Seq("number Java's grammar alone reads", "decimal a CAST rounds", "timestamp with a space for its T, read by a CAST"))
      assertTrue(s"$k: ${counts(k)}", counts(k) > n / 300)
    for (k <- Seq("timestamp T24:00 the JDK reads", "timestamp in lowercase the JDK reads", "timestamp with a leap second the JDK reads"))
      assertTrue(s"$k: ${counts(k)}", counts(k) > n / 600)
  }

  /** The bounded-time property needs exponents of every length from one
    * digit to twelve, and a DECIMAL that reads some of its texts and refuses
    * others, or it holds of texts that never reach the far side. */
  @Test def boundedNumberCorpusReachesEveryExponentLength(): Unit = {
    val n = 3000
    val lengths = mutable.Map.empty[Int, Int].withDefaultValue(0)
    var decimalRead, decimalRefused = 0
    (0 until n).foreach { seed =>
      val c = CsvTextGen.boundedNumberCase(new Rng(seed.toLong))
      val e = c.text.indexWhere(ch => ch == 'e' || ch == 'E')
      if (e >= 0) lengths(c.text.substring(e + 1).dropWhile(ch => ch == '+' || ch == '-' || ch == '0').length) += 1
      val d = c.types.collectFirst { case d: DataType.DecimalType => d }.get
      if (scala.util.Try(Casts.toWrittenDecimal(c.text, d)).isSuccess) decimalRead += 1 else decimalRefused += 1
    }
    println(s"[csv] bounded number corpus over $n seeds: exponent digits ${(1 to 12).map(lengths).mkString(" ")}, " +
      s"decimal read=$decimalRead refused=$decimalRefused")
    (1 to 12).foreach(k => assertTrue(s"exponents of $k digits: ${lengths(k)}", lengths(k) > n / 40))
    assertTrue(s"decimal read $decimalRead", decimalRead > n / 10)
    assertTrue(s"decimal refused $decimalRefused", decimalRefused > n / 10)
  }

  // ---- corpus health ---------------------------------------------------------

  private def tally(counts: mutable.Map[String, Int], hits: Seq[(String, Boolean)]): Unit =
    hits.foreach { case (label, hit) => if (hit) counts(label) += 1 }

  private def assertBounds(property: String, n: Int, counts: mutable.Map[String, Int], bounds: Seq[(String, Int)]): Unit = {
    println(s"[$property] over $n seeds:")
    bounds.foreach { case (label, bound) => println(f"  ${counts(label)}%6d  (bound $bound%5d)  $label") }
    bounds.foreach { case (label, bound) =>
      assertTrue(s"$label on ${counts(label)} of $n seeds, under $bound", counts(label) >= bound)
    }
  }

  private def formatHits(f: CsvTextGen.Format): Seq[(String, Boolean)] = Seq(
    "a delimiter other than a comma" -> (f.delimiter != ','),
    "a delimiter or quote past ASCII" -> (f.delimiter > 0x7f || f.quote > 0x7f),
    "an escape apart from the quote" -> (f.escape != f.quote),
    "an escape past ASCII" -> (f.escape > 0x7f),
    "a null string that is a word" -> f.nullValue.nonEmpty,
    "a CRLF or CR line ending" -> (f.lineEnding != "\n"),
    "a UTF-16 charset" -> f.charset.name.startsWith("UTF-16"),
    "a charset short of Unicode" -> !f.unicode,
    "no header" -> !f.header)

  /** Coverage guard for the data round trip, read off generated cases: every
    * type, the rows and values CSV is easy to lose (a NULL row of a
    * one-column table, an empty string, the null string's own text, a value
    * holding the delimiter, quote, escape or a line break, a leading
    * byte-order mark, a value the charset cannot hold), every option bag, and
    * the part-file shapes (several, an empty one, none). */
  @Test def dataCorpusReachesEveryTypeValueAndFormat(): Unit = {
    val n = Props.seedCountOr(4000)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until n).foreach { i =>
      val c = CsvTextGen.dataCase(new Rng(Props.baseSeed + i))
      val f = c.format
      val strings = c.rows.flatten.collect { case s: String => s }
      c.schema.fields.foreach(fd => counts(s"type ${ExprGen.kind(fd.dataType)}") += 1)
      tally(counts, formatHits(f) ++ Seq(
        "a NULL row of a one-column table" -> (c.schema.length == 1 && c.rows.exists(_.head == null)),
        "an empty string" -> strings.contains(""),
        "a string that is the null string" -> (f.nullValue.nonEmpty && strings.contains(f.nullValue)),
        "a value holding the delimiter" -> strings.exists(_.contains(f.delimiter)),
        "a value holding the quote" -> strings.exists(_.contains(f.quote)),
        "a value holding the escape" -> (f.escape != f.quote && strings.exists(_.contains(f.escape))),
        "a value ending in the escape" -> (f.escape != f.quote && strings.exists(_.endsWith(f.escape.toString))),
        "a value holding a line break" -> strings.exists(s => s.contains('\n') || s.contains('\r')),
        "a value starting with a byte-order mark" -> strings.exists(_.startsWith(0xfeff.toChar.toString)),
        "a value the charset cannot hold" -> strings.exists(s => !f.unicode && !f.charset.newEncoder().canEncode(s)),
        "half of a surrogate pair" -> strings.exists(s => s.exists(Character.isSurrogate) && s.length < 4),
        "a decimal below its declared scale" -> c.rows.flatten.exists {
          case d: java.math.BigDecimal => c.schema.fields.exists(_.dataType match {
            case t: DataType.DecimalType => d.scale < t.scale
            case _ => false
          })
          case _ => false
        },
        "an empty byte string" -> c.rows.flatten.exists { case b: Array[Byte] => b.isEmpty; case _ => false },
        "NaN or -0.0" -> c.rows.flatten.exists {
          case d: Double => d.isNaN || java.lang.Double.doubleToRawLongBits(d) == java.lang.Double.doubleToRawLongBits(-0.0)
          case f: Float => f.isNaN || java.lang.Float.floatToRawIntBits(f) == java.lang.Float.floatToRawIntBits(-0.0f)
          case _ => false
        },
        "several part files" -> (c.partitions > 1),
        "an empty part file" -> (c.partitions > c.rows.length),
        "no part file at all" -> (c.partitions == 0)))
    }
    // Measured over 20000 seeds; each bound sits about 3x below its count.
    assertBounds("csv-data-round-trip", n, counts,
      ExprGen.GenTypes.map(t => s"type ${ExprGen.kind(t)}" -> n / 20).distinct ++ Seq(
        "a NULL row of a one-column table" -> n / 20, "an empty string" -> n / 40,
        "a string that is the null string" -> n / 120, "a value holding the delimiter" -> n / 80,
        "a value holding the quote" -> n / 50, "a value holding the escape" -> n / 300,
        "a value ending in the escape" -> n / 300, "a value holding a line break" -> n / 60,
        "a value starting with a byte-order mark" -> n / 70, "a value the charset cannot hold" -> n / 300,
        "half of a surrogate pair" -> n / 60, "a decimal below its declared scale" -> n / 45,
        "an empty byte string" -> n / 35, "NaN or -0.0" -> n / 20, "several part files" -> n / 10,
        "an empty part file" -> n / 20, "no part file at all" -> n / 120,
        "a delimiter other than a comma" -> n / 10, "a delimiter or quote past ASCII" -> n / 15,
        "an escape apart from the quote" -> n / 10, "an escape past ASCII" -> n / 40, "a null string that is a word" -> n / 10,
        "a CRLF or CR line ending" -> n / 10, "a UTF-16 charset" -> n / 15, "a charset short of Unicode" -> n / 25,
        "no header" -> n / 15))
  }

  /** Coverage guard for the text property: each way a field can be written
    * (quoted with its quotes doubled or escaped, its escapes escaped, a line
    * break inside, text after the closing quote, a quote inside a bare
    * field), each way a line can end and be blank (a row in a one-column
    * file, skipped in a wider one, before a header), a byte-order mark, a
    * last line with no break, and every malformation. */
  @Test def textCorpusReachesEveryShape(): Unit = {
    val n = Props.seedCountOr(4000)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until n).foreach { i =>
      val c = CsvTextGen.textCase(new Rng(Props.baseSeed + i))
      val f = c.format
      val fields = (c.header.toSeq ++ c.lines.collect { case r: Row => r }).flatMap(_.fields)
      val rows = c.lines.collect { case r: Row => r }
      tally(counts, formatHits(f) ++ Seq(
        "a quote doubled inside quotes" -> fields.exists(t => t.quoted && t.doubled && t.value.contains(f.quote)),
        "a quote escaped inside quotes" -> fields.exists(t => t.quoted && !t.doubled && t.value.contains(f.quote)),
        "an escape escaped inside quotes" -> fields.exists(t => t.quoted && f.escape != f.quote && t.value.contains(f.escape)),
        "a line break inside quotes" -> fields.exists(t => t.quoted && (t.value.contains('\n') || t.value.contains('\r'))),
        "text after a closing quote" -> fields.exists(_.trailing.nonEmpty),
        "a quote inside a bare field" -> fields.exists(t => !t.quoted && t.value.drop(1).contains(f.quote)),
        "a quoted empty field" -> fields.exists(t => t.quoted && t.value.isEmpty),
        "a bare null string" -> fields.exists(t => !t.quoted && t.value == f.nullValue),
        "a quoted null string" -> fields.exists(t => t.quoted && t.value == f.nullValue && f.nullValue.nonEmpty),
        "a blank line in a one-column file" -> (c.width == 1 && c.lines.exists(_.isInstanceOf[Blank])),
        "a blank line in a wider file" -> (c.width > 1 && c.lines.exists(_.isInstanceOf[Blank])),
        "blank lines before a header" -> (c.header.isDefined && c.leadingBlanks > 0),
        "a byte-order mark" -> c.bom,
        "a last line with no break" -> c.lines.lastOption.exists {
          case r: Row => r.ending.isEmpty
          case _ => false
        },
        "rows ending in CRLF and in CR" -> (rows.exists(_.ending == "\r\n") && rows.exists(_.ending == "\r")),
        "a field past 8192 characters" -> fields.exists(_.value.length > 8192),
        "an unclosed quote" -> c.malformed.contains(Malformed.UnclosedQuote),
        "a row with an extra field" -> c.malformed.exists(_.isInstanceOf[Malformed.ExtraField]),
        "a row with a missing field" -> c.malformed.exists(_.isInstanceOf[Malformed.MissingField]),
        "bytes that are no text" -> c.malformed.exists(_.isInstanceOf[Malformed.InvalidBytes])))
    }
    // Measured over 20000 seeds; each bound sits about 3x below its count.
    assertBounds("csv-text", n, counts, Seq(
      "a quote doubled inside quotes" -> n / 10, "a quote escaped inside quotes" -> n / 30,
      "an escape escaped inside quotes" -> n / 45, "a line break inside quotes" -> n / 10,
      "text after a closing quote" -> n / 10, "a quote inside a bare field" -> n / 12,
      "a quoted empty field" -> n / 5, "a bare null string" -> n / 5, "a quoted null string" -> n / 25,
      "a blank line in a one-column file" -> n / 15, "a blank line in a wider file" -> n / 10,
      "blank lines before a header" -> n / 20, "a byte-order mark" -> n / 25, "a last line with no break" -> n / 10,
      "rows ending in CRLF and in CR" -> n / 5, "a field past 8192 characters" -> n / 10,
      "an unclosed quote" -> n / 180, "a row with an extra field" -> n / 80, "a row with a missing field" -> n / 150,
      "bytes that are no text" -> n / 180, "a delimiter or quote past ASCII" -> n / 15,
      "an escape apart from the quote" -> n / 10, "an escape past ASCII" -> n / 40, "a null string that is a word" -> n / 10,
      "a UTF-16 charset" -> n / 15, "a charset short of Unicode" -> n / 25))
  }

  /** Coverage guard for inference, over real reads: every category of text
    * that looks like another type, every type inferred, a value past the
    * sample that does not fit (a failed read), enough cases that run the
    * whole fixed point, and files read in ranges at the bytes a case draws
    * (plans/testing/21). */
  @Test def inferenceReachesEveryCategoryAndType(): Unit = {
    val n = Props.seedCountOr(200)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    val steps = mutable.Map.empty[(String, String), (Int, Boolean)].withDefaultValue((0, false))
    (0 until n).foreach { i =>
      val c = CsvTextGen.inferenceCase(new Rng(Props.baseSeed + 300000 + i))
      val held = c.rows.flatten.collect { case s: String => s }.toSet
      CsvTextGen.Lookalikes.foreach { case (category, texts) => if (texts.exists(held)) counts(s"text: $category") += 1 }
      if (c.layouts.exists(l => l.order != l.order.sorted)) counts("a later file in another column order") += 1
      if (c.layouts.exists(_.upper)) counts("a later file's header in another case") += 1
      val r = InferenceRoundTrip.check(c)
      if (r.failedAsExpected) counts("a value past the sample that does not fit") += 1
      else counts("the whole fixed point") += 1
      if (r.partitions > c.files) counts("a file read in ranges") += 1
      r.steps.foreach { s =>
        counts(s"inferred ${ExprGen.kind(s.to)}") += 1
        val key = (s.from.toString, s.to.toString)
        val (k, changed) = steps(key)
        steps(key) = (k + 1, changed || s.changedValue)
      }
    }
    println(s"[csv-inference-round-trip] written type -> inferred type (columns, whether any value changed):")
    steps.toSeq.sortBy(_._1).foreach { case ((from, to), (k, changed)) =>
      println(f"  $k%5d  $from%-15s -> $to%-15s ${if (changed) "values change" else ""}")
    }
    assertBounds("csv-inference-round-trip", n, counts,
      CsvTextGen.Lookalikes.map { case (category, _) => s"text: $category" -> n / 20 } ++ Seq(
        "inferred int" -> n / 10, "inferred long" -> n / 50, "inferred decimal" -> n / 50, "inferred double" -> n / 10,
        "inferred boolean" -> n / 50, "inferred date" -> n / 50, "inferred timestamp" -> n / 50,
        "inferred string" -> n / 5,
        "a value past the sample that does not fit" -> n / 100, "the whole fixed point" -> n / 2,
        "a later file in another column order" -> n / 20, "a later file's header in another case" -> n / 20,
        "a file read in ranges" -> n / 10))
  }

  // ---- the oracles themselves ----------------------------------------------------

  /** The data oracle reports a reader that disagrees with the writer: read
    * back without the writer's escape, as `DataJob` once did, a value holding
    * the escape comes back changed. */
  @Test def theDataOracleReportsAWrongReRead(): Unit = {
    val schema = Schema(Field("s", DataType.StringType), Field("t", DataType.StringType))
    val esc = CsvTextGen.DefaultFormat.copy(escape = '\\')
    val c = DataCase(schema, Vector(Vector("a\\b,c", "x")), esc, partitions = 1)
    CsvRoundTrip.checkData(c)
    val dir = java.nio.file.Files.createTempDirectory("csv-oracle-")
    try {
      com.transformer.write.csv.CsvWriter.writeAll(dir.resolve("x.csv"), schema, Iterator({
        val b = new com.transformer.core.ColumnarBatch(schema, 1)
        b.column(0).setBoxed(0, "a\\b,c"); b.column(1).setBoxed(0, "x"); b.setNumRows(1); b
      }), com.transformer.write.csv.CsvWriteOptions.fromMap(esc.options))
      val withoutEscape = com.transformer.read.csv.CsvOptions.forWrittenFile(esc.options - "escape", schema)
      val read = CsvRoundTrip.rowsOf(com.transformer.read.csv.CsvReader.fromPath(dir.toString, withoutEscape))
      assertNotEquals("a re-read without the escape must change the value", Vector(Vector("a\\b,c", "x")), read)
    } finally CsvRoundTrip.deleteRecursively(dir)
  }

  /** The inference oracle's own grammar agrees with the reader's on every
    * text the generator draws, so a disagreement it reports is the reader's,
    * and it rejects the texts the old ladder misread. */
  @Test def theInferenceGrammarIsTheAgreedOne(): Unit = {
    assertEquals(DataType.StringType, Seq("1.5", "true").map(InferenceRoundTrip.classify).reduce(InferenceRoundTrip.join))
    assertEquals(DataType.TimestampType,
      Seq("2024-01-01", "2024-01-01T00:00:00").map(InferenceRoundTrip.classify).reduce(InferenceRoundTrip.join))
    assertEquals(DataType.DecimalType(38, 0), InferenceRoundTrip.classify("99999999999999999999"))
    assertEquals(DataType.StringType, InferenceRoundTrip.classify("1d"))
    assertTrue(InferenceRoundTrip.denote("1.5", DataType.BooleanType).isLeft)
    assertEquals(Right(7), InferenceRoundTrip.denote("007", DataType.IntType))
  }

  @Test def sameSeedReproduces(): Unit = {
    assertEquals(CsvTextGen.dataCase(new Rng(77)).toString, CsvTextGen.dataCase(new Rng(77)).toString)
    assertEquals(CsvTextGen.render(CsvTextGen.textCase(new Rng(77))), CsvTextGen.render(CsvTextGen.textCase(new Rng(77))))
    assertEquals(CsvTextGen.inferenceCase(new Rng(77)).toString, CsvTextGen.inferenceCase(new Rng(77)).toString)
  }

  /** Every candidate a shrinker offers must be smaller, or `Props.minimize`
    * loops to its step cap. */
  @Test def shrinkersReduce(): Unit = {
    def dataSize(c: DataCase): Long = c.rows.length * 100L + c.schema.length * 10000L + c.partitions + formatSize(c.format)
    def textSize(c: TextCase): Long = c.lines.length * 1000000L + c.width * 100000000L + c.malformed.size +
      (if (c.bom) 1 else 0) + c.leadingBlanks + c.lines.collect { case r: Row => r }.flatMap(_.fields)
        .count(t => t.value != "a" || t.trailing.nonEmpty) * 10L
    def inferenceSize(c: InferenceCase): Long = c.rows.length * 100L + c.schema.length * 10000L + c.files +
      (if (c.sampleRows != 1000) 1 else 0) + formatSize(c.format) +
      c.layouts.count(l => l.upper || l.order != l.order.sorted)
    (0 until 60).foreach { i =>
      val d = CsvTextGen.dataCase(new Rng(i))
      Shrinker.csvDataCase(d).take(60).foreach(s => assertTrue(s"$d -> $s", dataSize(s) < dataSize(d)))
      val t = CsvTextGen.textCase(new Rng(i))
      Shrinker.csvTextCase(t).take(60).foreach(s => assertTrue(s"$t -> $s", textSize(s) < textSize(t)))
      val f = CsvTextGen.inferenceCase(new Rng(i))
      Shrinker.csvInferenceCase(f).take(60).foreach(s => assertTrue(s"$f -> $s", inferenceSize(s) < inferenceSize(f)))
    }
  }

  private def formatSize(f: CsvTextGen.Format): Long = {
    val d = CsvTextGen.DefaultFormat
    Seq(f.charset != d.charset, f.lineEnding != d.lineEnding, f.nullValue != d.nullValue, f.escape != f.quote).count(identity)
  }
}
