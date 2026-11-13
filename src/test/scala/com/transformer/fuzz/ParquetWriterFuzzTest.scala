package com.transformer.fuzz

import com.transformer.core.{ColumnarBatch, ColumnVector, DataType, Spill}
import com.transformer.fuzz.ParquetWriterGen.{WritePath, WriterCase}
import com.transformer.fuzz.oracle.{ParquetDifferential, ParquetWriterDifferential}
import com.transformer.read.parquet.ExternalParquet
import org.junit.Assert._
import org.junit.Test

import java.nio.file.Files
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The engine's parquet writer under generated data (plans/testing/25, W1;
  * Velox's writer fuzzer): tables of every type, written down each of the
  * writer's paths under each codec it offers at page, dictionary, row-group
  * and slice sizes drawn small ([[ParquetWriterGen]]), held by
  * [[oracle.ParquetWriterDifferential]] to the same bytes on a second write,
  * to what their pages and footers must say, to statistics a pass over the
  * rows computes, and to parquet-mr's reader and the engine's.
  *
  * `parquet_fuzz_test` is the converse: parquet-mr writes every file there,
  * and the engine's reader is held to it. Budgets are small (each case writes
  * its files two or three times and reads them four) and scale with
  * `-Dfuzz.seeds=N` / `FUZZ_SEEDS=N` against `parquet_writer_fuzz_campaign`.
  */
class ParquetWriterFuzzTest {
  import ParquetWriterFuzzTest._

  /** Default budget. */
  private val DefaultSeeds: Int = 150

  @Test def fuzzParquetWriter(): Unit =
    Props.forAll[WriterCase](
      name = "parquet-writer",
      gen = ParquetWriterGen.generate,
      shrink = ParquetWriterGen.shrink,
      count = Props.seedCountOr(DefaultSeeds)
    ) { c => ParquetWriterDifferential.check(c); () }

  // ---- corpus health --------------------------------------------------------

  /** Coverage guard, read off generated cases alone: each write path, codec
    * and type; a sliced write of more slices than threads, and a slice
    * boundary inside a run of one value. Each count is printed beside its
    * bound. */
  @Test def generatorReachesEveryPathCodecTypeAndSlice(): Unit = {
    val n = Props.seedCountOr(4000)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    var i = 0
    while (i < n) {
      shapes(ParquetWriterGen.generate(new Rng(Props.baseSeed + i))).foreach(s => counts(s) += 1)
      i += 1
    }
    println(s"[parquet-writer] over $n seeds:")
    counts.toSeq.sortBy(_._1).foreach { case (k, v) => println(f"  $v%6d  $k") }
    val bounds = GeneratedBounds(n)
    bounds.foreach { case (label, bound) =>
      assertTrue(s"$label on ${counts(label)} of $n seeds, under $bound", counts(label) >= bound)
    }
  }

  /** Coverage guard over real writes: pages cut by bytes and by rows, a
    * dictionary given up for a number and for a string, a chunk with no
    * dictionary, a page of NULLs, a float's NaN left out of its bounds and a
    * page of NaN alone leaving a chunk without statistics, bounds past what
    * a footer keeps, several row groups to a file and column indexes. */
  @Test def writesReachEveryPageDictionaryAndStatisticShape(): Unit = {
    val n = Props.seedCountOr(200)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    var i = 0
    while (i < n) {
      val r = ParquetWriterDifferential.check(ParquetWriterGen.generate(new Rng(Props.baseSeed + 300000 + i)))
      Seq(
        "a page cut by bytes" -> (r.pagesCutByBytes > 0), "a page cut by rows" -> (r.pagesCutByRows > 0),
        "a number's dictionary given up" -> r.fellBack("number"), "a string's dictionary given up" -> r.fellBack("string"),
        "a chunk with no dictionary" -> (r.chunksWithoutDictionary > 0), "a page of NULLs" -> (r.allNullPages > 0),
        "NaN left out of a chunk's bounds" -> (r.nanLeftOut > 0),
        "a page of NaN alone, no statistics" -> (r.statisticsDropped > 0),
        "bounds past what a footer keeps" -> (r.statisticsPastLimit > 0),
        "a file of several row groups" -> (r.rowGroups > r.files), "a column index" -> (r.columnIndexes > 0)
      ).foreach { case (label, hit) => if (hit) counts(label) += 1 }
      i += 1
    }
    println(s"[parquet-writer] over $n written cases:")
    counts.toSeq.sortBy(_._1).foreach { case (k, v) => println(f"  $v%6d  $k") }
    WrittenBounds(n).foreach { case (label, bound) =>
      assertTrue(s"$label on ${counts(label)} of $n cases, under $bound", counts(label) >= bound)
    }
  }

  // ---- the oracle itself -----------------------------------------------------

  /** The oracle must report a footer that lies: a file the writer wrote,
    * its first statistic's least value moved to its greatest, and its
    * first chunk's encodings listed in reverse, each a file the checks
    * refuse. */
  @Test def theOracleReportsAStatisticOffAndEncodingsOutOfOrder(): Unit = {
    var checked = 0
    var seed = 0L
    while (checked < 10 && seed < 400) {
      val c = ParquetWriterGen.generate(new Rng(seed))
      val dir = Files.createTempDirectory("parquet-writer-oracle-")
      try {
        val w = ParquetWriterDifferential.write(c, dir, c.path)
        val f = w.files.head
        val ok = try { ParquetWriterDifferential.checkWritten(c, w); true } catch { case _: AssertionError => false }
        // A footer whose first chunk holds two distinct bounds, and lists
        // more than one encoding.
        val target = if (!ok) None else {
          var edit: Option[(Int, Int)] = None
          ExternalParquet.rewriteFooter(f) { m =>
            m.getRow_groups.asScala.zipWithIndex.foreach { case (g, gi) =>
              g.getColumns.asScala.zipWithIndex.foreach { case (cc, ci) =>
                val s = if (cc.getMeta_data.isSetStatistics) cc.getMeta_data.getStatistics else null
                if (edit.isEmpty && s != null && s.isSetMin_value && s.isSetMax_value &&
                    !java.util.Arrays.equals(s.getMin_value, s.getMax_value)) {
                  edit = Some((gi, ci))
                  s.setMin_value(s.getMax_value)
                  if (s.isSetMin) s.setMin(s.getMax)
                }
              }
            }
          }
          edit
        }
        target.foreach { case (gi, ci) =>
          val reported = try { ParquetWriterDifferential.checkWritten(c, w); false } catch { case _: AssertionError => true }
          assertTrue(s"seed $seed: the oracle missed row group $gi column $ci's least value made its greatest", reported)
          checked += 1
        }
      } finally ParquetDifferential.deleteRecursively(dir)
      seed += 1
    }
    assertTrue(s"only $checked cases had a statistic to change", checked >= 10)

    // Encodings listed out of the format's order.
    val c = WriterCase(com.transformer.core.Schema(com.transformer.core.Field("x", DataType.LongType)),
      Vector.tabulate(40)(i => Vector[Any](if (i % 3 == 0) null else (i % 4).toLong)), Vector(40), WritePath.All, None,
      ParquetWriterGen.Sizes(1 << 20, 20000, 1 << 20, 32L << 20), 64)
    val dir = Files.createTempDirectory("parquet-writer-oracle-")
    try {
      val w = ParquetWriterDifferential.write(c, dir, c.path)
      ParquetWriterDifferential.checkWritten(c, w)
      ExternalParquet.rewriteFooter(w.files.head) { m =>
        val e = m.getRow_groups.get(0).getColumns.get(0).getMeta_data
        e.setEncodings(e.getEncodings.asScala.reverse.asJava)
      }
      val message = try { ParquetWriterDifferential.checkWritten(c, w); "" } catch { case e: AssertionError => e.getMessage }
      assertTrue(s"the oracle missed encodings out of order: $message", message.contains("not in the format's order"))
    } finally ParquetDifferential.deleteRecursively(dir)
  }

  /** The seed is the repro key: the same seed must rebuild the same case. */
  @Test def sameSeedReproduces(): Unit =
    assertEquals(ParquetWriterGen.generate(new Rng(4242L)).toString, ParquetWriterGen.generate(new Rng(4242L)).toString)

  /** The shrinker must terminate and strictly reduce. */
  @Test def shrinkerReduces(): Unit = (0 until 60).foreach { s =>
    val c = ParquetWriterGen.generate(new Rng(s.toLong))
    ParquetWriterGen.shrink(c).take(40).foreach { k =>
      assertTrue(s"shrink did not reduce: ${ParquetWriterGen.size(c)} -> ${ParquetWriterGen.size(k)}",
        ParquetWriterGen.size(k) < ParquetWriterGen.size(c))
      assertEquals("the batches hold the rows", k.rows.length, k.batches.sum)
      k.path match {
        case WritePath.Partitioned(parts, _) => assertEquals("the partitions take the batches", k.batches.length, parts.sum)
        case _ => ()
      }
    }
  }
}

object ParquetWriterFuzzTest {

  /** The generated shapes' bounds over `n` seeds. Measured over 20,000
    * seeds on 2026-11-13: each path on 5,534 (writePartitioned) to 8,633
    * (writeSliced); each codec on 2,188 (none) to 4,524 (gzip); each type on
    * 5,141 to 5,388; a sliced write of more slices than threads on 2,028; a
    * slice boundary inside a run of one value on 2,182. Each bound is three
    * to eleven times below its count. */
  def GeneratedBounds(n: Int): Seq[(String, Int)] = Seq(
    "path writeAll" -> n / 12, "path writeSliced" -> n / 12, "path writePartitioned" -> n / 12,
    "codec (default)" -> n / 20, "codec snappy" -> n / 40, "codec gzip" -> n / 20, "codec uncompressed" -> n / 20,
    "codec none" -> n / 40, "codec GZIP" -> n / 40,
    "type int" -> n / 20, "type bigint" -> n / 20, "type float" -> n / 20, "type double" -> n / 20,
    "type boolean" -> n / 20, "type string" -> n / 20, "type date" -> n / 20, "type timestamp" -> n / 20,
    "type binary" -> n / 20, "type decimal" -> n / 20,
    "a sliced write of more slices than threads" -> n / 40,
    "a slice boundary inside a run of one value" -> n / 100)

  /** The written shapes' bounds over `n` cases. Measured over 20,000 cases
    * on 2026-11-13 (791 s): a page cut by bytes on 6,184 and by rows on
    * 10,791; a number's dictionary given up after a page used it on 1,233
    * and a string's on 501, the rarest (a column whose values repeat and
    * then stop, `ParquetWriterGen`'s "narrow, then wide", and sizes that let
    * its first page pay for a dictionary); a chunk with no dictionary on
    * 16,819; a page of NULLs on 10,249; NaN left out of a chunk's bounds on
    * 4,160, a page of NaN alone on 2,142; bounds past what a footer keeps on
    * 1,911; a file of several row groups on 7,630; a column index on 19,195.
    * Each bound is three to twenty times below its count. */
  def WrittenBounds(n: Int): Seq[(String, Int)] = Seq(
    "a page cut by bytes" -> n / 10, "a page cut by rows" -> n / 10,
    "a number's dictionary given up" -> n / 50, "a string's dictionary given up" -> n / 150,
    "a chunk with no dictionary" -> n / 10, "a page of NULLs" -> n / 20,
    "NaN left out of a chunk's bounds" -> n / 100, "a page of NaN alone, no statistics" -> n / 100,
    "bounds past what a footer keeps" -> n / 100, "a file of several row groups" -> n / 10,
    "a column index" -> n / 4)

  private def typeLabel(dt: DataType): String = dt match {
    case _: DataType.DecimalType => "decimal"
    case DataType.IntType => "int"
    case DataType.LongType => "bigint"
    case DataType.FloatType => "float"
    case DataType.DoubleType => "double"
    case DataType.BooleanType => "boolean"
    case DataType.StringType => "string"
    case DataType.DateType => "date"
    case DataType.TimestampType => "timestamp"
    case DataType.BinaryType => "binary"
    case other => other.toString
  }

  /** Where a sliced write of `c` ends its slices, by row: the writer's own
    * rule (`ParquetWriter.writeSliced`), a slice ending after the batch that
    * brings it to its groups' worth of bytes as the engine holds them. */
  def sliceEnds(c: WriterCase, sliceGroups: Int): Vector[Int] = {
    val sliceBytes = if (c.sizes.rowGroupBytes > Long.MaxValue / sliceGroups) Long.MaxValue else sliceGroups * c.sizes.rowGroupBytes
    var held = 0L
    var at = 0
    val ends = Vector.newBuilder[Int]
    c.batchRows.foreach { rows =>
      if (rows.nonEmpty) {
        held += Spill.estimateBytes(batch(c, rows))
        at += rows.length
        if (held >= sliceBytes) { ends += at; held = 0L }
      }
    }
    ends.result()
  }

  private def batch(c: WriterCase, rows: Vector[Vector[Any]]): ColumnarBatch = {
    val cols = Array.tabulate[ColumnVector](c.schema.length) { i =>
      val v = ColumnVector.allocate(c.schema.fields(i).dataType, math.max(1, rows.length))
      rows.indices.foreach(r => if (rows(r)(i) == null) v.setNull(r) else v.setBoxed(r, rows(r)(i)))
      v
    }
    ColumnarBatch.fromColumns(c.schema, cols, rows.length)
  }

  /** What a generated case puts in front of the writer, read off the case
    * alone, for the guards. */
  def shapes(c: WriterCase): Set[String] = {
    val slices: Seq[String] = c.path match {
      case WritePath.Sliced(inFlight, groups) if c.rows.nonEmpty =>
        val ends = sliceEnds(c, groups)
        val count = ends.length + (if (ends.lastOption.contains(c.rows.length)) 0 else 1)
        val inside = ends.filter(e => e > 0 && e < c.rows.length).exists { e =>
          c.schema.fields.indices.exists(i => c.rows(e - 1)(i) != null && RowOracle.identical(c.rows(e - 1)(i), c.rows(e)(i)))
        }
        (if (inFlight >= 1 && count > inFlight) Seq("a sliced write of more slices than threads") else Nil) ++
          (if (inside) Seq("a slice boundary inside a run of one value") else Nil)
      case _ => Nil
    }
    (Seq(s"path ${c.path.label}", s"codec ${c.codec.getOrElse("(default)")}") ++
      c.schema.fields.map(f => s"type ${typeLabel(f.dataType)}") ++ slices).toSet
  }
}
