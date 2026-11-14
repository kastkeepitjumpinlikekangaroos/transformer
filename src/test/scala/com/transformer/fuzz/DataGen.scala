package com.transformer.fuzz

import com.transformer.core._

/** Generator of an in-memory dataset and the lever that re-lays it out under a
  * different physical layout — the data foundation of the mode-differential
  * property (`oracle/ModeDifferential`).
  *
  * Two design choices make the generated data a good adversary for the
  * "every mode agrees" property:
  *
  *   - '''Keys collide on purpose.''' Each column draws from a small candidate
  *     domain (a handful of integers around zero, a tiny string alphabet, a few
  *     well-separated doubles). Wide-random values make every row unique, which
  *     would turn every GROUP BY into one row per group and every DISTINCT into
  *     a no-op — hiding exactly the aggregation/dedup bugs this property exists
  *     to catch. Narrow domains force real grouping and deduping.
  *
  *   - '''Layout is decoupled from data.''' A [[Dataset]] is just logical rows;
  *     [[Dataset.reshape]] rebuilds an equivalent [[MaterializedView]] with a
  *     chosen partition count and batch size. The oracle replays the SAME rows
  *     through single-partition, many-tiny-partition, and with-empty-partition
  *     layouts (and sub-[[ColumnarBatch.DefaultCapacity]] batches) — the lever
  *     that exercises the cross-partition merge and empty-iterator paths.
  *
  * Null density is tunable per column (none / sprinkled / ~half / all), so a
  * GROUP BY key column can be entirely NULL (one collapsed group) or mixed.
  *
  * Columns take all ten of the engine's value types, [[ExprGen]]'s `GenTypes`.
  * DATE, TIMESTAMP and BINARY columns draw slices of `ExprGen`'s pools, so the
  * pairs those pools put side by side (two byte arrays of one content, two one
  * high bit apart, instants under a millisecond apart) collide here as keys.
  * A STRING, DECIMAL or BINARY cell is the pool's own instance on an even
  * row and one of its own on an odd one ([[fresh]]), so equal values meet as
  * one instance and as two. A DECIMAL column draws from
  * [[DecimalPools]], whose values a DOUBLE cannot add: see there.
  */
object DataGen {

  /** The rows a chunk of a sort's or a window's rows holds, as the sort and
    * window properties draw it per case (`ExecutionOptions.chunkRows`,
    * plans/testing/21): one, two and three rows, where every few rows cross
    * a chunk; 64; and the default batch's 8,192. */
  val ChunkRows: Seq[Int] = Seq(1, 2, 3, 64, 8192)

  /** The spill threshold a case's spilling mode runs at, drawn per case
    * (plans/testing/21): a byte, so every batch an operator holds is a run of
    * its own and nothing is left in the heap when the runs are folded; a
    * batch and a half of the input's, read in batches of [[FewBatchRows]]
    * rows, so a run holds two batches and rows are left in the heap at the
    * end; or past the whole input, so spill is on and nothing spills. */
  sealed abstract class SpillThreshold(val label: String) {
    /** The threshold over input of batches of `batchBytes` bytes each, as the
      * spilling operators count a batch ([[Spill.estimateBytes]]). */
    def bytes(batchBytes: Seq[Long]): Long
    override def toString: String = label
  }

  object SpillThreshold {
    case object OneByte extends SpillThreshold("a byte") {
      def bytes(batchBytes: Seq[Long]): Long = 1L
    }
    case object FewBatches extends SpillThreshold("a batch and a half") {
      def bytes(batchBytes: Seq[Long]): Long = {
        val held = batchBytes.filter(_ > 0)
        if (held.isEmpty) 1L else math.max(2L, 3L * held.sum / (2L * held.length))
      }
    }
    case object PastInput extends SpillThreshold("past the input") {
      def bytes(batchBytes: Seq[Long]): Long = 4L * batchBytes.sum + 4096L
    }
    val All: Seq[SpillThreshold] = Seq(OneByte, FewBatches, PastInput)

    def draw(rng: Rng): SpillThreshold = rng.weighted((2, OneByte), (2, FewBatches), (1, PastInput))

    /** The rows of a batch the spilling mode reads under [[FewBatches]], so a
      * threshold of a batch and a half is below the input. */
    val FewBatchRows: Int = 4

    /** Each batch of `views`, as a spilling operator counts it. */
    def batchBytes(views: Seq[CatalogView]): Seq[Long] =
      views.flatMap { v =>
        (0 until v.numPartitions).flatMap { p =>
          val it = v.readPartition(p)
          try it.map(Spill.estimateBytes).toVector finally Closing.close(it)
        }
      }

    /** The options of a spilling mode over `views` at `threshold`. */
    def options(threshold: SpillThreshold, views: Seq[CatalogView], metrics: Boolean = false): ExecutionOptions =
      ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(threshold.bytes(batchBytes(views))),
        metricsEnabled = metrics)
  }

  /** A logical dataset: a schema and its rows, each row an `Array[Any]` aligned
    * to schema field order with SQL NULL as `null`. Carries no partition state —
    * the physical layout is chosen per-mode via [[reshape]] and friends. */
  final case class Dataset(schema: Schema, rows: IndexedSeq[Array[Any]]) {

    def numRows: Int = rows.length

    /** Rebuild a [[MaterializedView]] with the given per-partition row counts
      * (which must sum to [[numRows]]; a zero entry is an empty partition) and a
      * batch size. */
    def reshape(partitionSizes: IndexedSeq[Int], batchRows: Int): MaterializedView = {
      require(partitionSizes.sum == rows.length,
        s"partitionSizes sum ${partitionSizes.sum} != numRows ${rows.length}")
      val bsz = math.max(1, batchRows)
      var offset = 0
      val parts: IndexedSeq[IndexedSeq[ColumnarBatch]] = partitionSizes.map { sz =>
        val slice = rows.slice(offset, offset + sz)
        offset += sz
        if (slice.isEmpty) IndexedSeq.empty[ColumnarBatch]
        else slice.grouped(bsz).map(g => buildBatch(schema, g)).toIndexedSeq
      }
      new MaterializedView(schema, parts)
    }

    /** One partition, standard batch size — the canonical baseline layout. */
    def singlePartition(batchRows: Int = ColumnarBatch.DefaultCapacity): MaterializedView =
      reshape(IndexedSeq(rows.length), batchRows)

    /** `numPartitions` near-even contiguous partitions. When `numRows <
      * numPartitions` the trailing partitions come out empty. */
    def evenPartitions(numPartitions: Int, batchRows: Int): MaterializedView =
      reshape(evenSizes(rows.length, numPartitions), batchRows)

    /** `numPartitions` partitions with rows placed only in odd-indexed slots, so
      * the layout has a leading empty partition, interior empties, and (for even
      * counts) a trailing empty — the empty-iterator edge at every position. */
    def withEmptyPartitions(numPartitions: Int, batchRows: Int): MaterializedView =
      reshape(emptyInterleavedSizes(rows.length, numPartitions), batchRows)

    /** [[evenPartitions]] with each batch a scrambled copy ([[Scramble.copy]],
      * plans/testing/27, W1): the same rows, values at their types' edges
      * under every NULL bit and in slots past the rows, a capacity above the
      * row count, and every other batch NULL past its rows too, so a reader
      * that reads a NULL slot or past the rows, or stops at no row count,
      * answers otherwise than the baseline. */
    def scrambled(numPartitions: Int, batchRows: Int): MaterializedView = {
      val laid = evenPartitions(numPartitions, batchRows)
      var ordinal = 0
      new MaterializedView(schema, (0 until laid.numPartitions).map { p =>
        laid.readPartition(p).map { b =>
          val copy = Scramble.copy(b, staleBits = ordinal % 2 == 1)
          ordinal += 1
          copy
        }.toIndexedSeq
      })
    }

    override def toString: String = {
      val cols = schema.fields.map(f => s"${f.name}:${f.dataType}").mkString(", ")
      val preview = rows.take(6).map(renderRow).mkString("; ")
      val more = if (rows.length > 6) s" ... (+${rows.length - 6} rows)" else ""
      s"Dataset(numRows=${rows.length}, schema=[$cols], rows=[$preview$more])"
    }

    private def renderRow(row: Array[Any]): String =
      row.iterator.map(RowOracle.show).mkString("(", ",", ")")
  }

  /** `t(g INT, x BIGINT)` for `oracle/ExactIntegers.checkSums`: a few groups,
    * NULL keys and values among them, and values at the edges a BIGINT sum
    * overflows past ([[ExprGen.EdgeLongs]]), so some sums fit only because a
    * later value brings them back and some do not fit at all. */
  def generateSumData(rng: Rng): Dataset = {
    val schema = Schema(Vector(Field("g", DataType.IntType), Field("x", DataType.LongType)))
    val n = rng.between(0, 24)
    val groups = rng.between(1, 3)
    val rows = (0 until n).map { _ =>
      val g: Any = if (rng.bool(0.1)) null else rng.between(0, groups - 1)
      val x: Any = if (rng.bool(0.1)) null else rng.oneOf(ExprGen.EdgeLongs)
      Array[Any](g, x)
    }
    Dataset(schema, rows)
  }

  /** `l(id, k)` and `r(id, k)` for `oracle/KeyEquality`. */
  final case class KeyCase(l: Dataset, r: Dataset) {
    override def toString: String = s"KeyCase(\n  l = $l\n  r = $r)"
  }

  /** Two key types that meet in `=`, a join and a UNION: two strings of one
    * hash, one float type, a float beside an integer, two decimals of
    * different scales, a decimal beside an integer, two integers. */
  private val KeyTypePairs: Seq[(DataType, DataType)] = Seq(
    DataType.StringType -> DataType.StringType,
    DataType.DoubleType -> DataType.DoubleType,
    DataType.FloatType -> DataType.FloatType,
    DataType.DoubleType -> DataType.IntType,
    DataType.DecimalType(9, 2) -> DataType.DecimalType(18, 4),
    DataType.DecimalType(9, 2) -> DataType.IntType,
    DataType.LongType -> DataType.IntType)

  /** Key values each type's equality has an edge at: NaN under three payloads
    * (`Double.NaN`, one with a low bit set, and a negated one), both zeros,
    * the infinities; one decimal at several scales; small integers that meet
    * the decimals and the doubles. */
  private def keyDomain(t: DataType): Seq[Any] = t match {
    case DataType.DoubleType => Seq[Any](Double.NaN, java.lang.Double.longBitsToDouble(0x7ff8000000000001L), -Double.NaN,
      -0.0, 0.0, 1.0, -1.0, 2.5, Double.PositiveInfinity, Double.NegativeInfinity)
    case DataType.FloatType => Seq[Any](Float.NaN, -Float.NaN, -0.0f, 0.0f, 1.0f, 2.5f, Float.PositiveInfinity)
    case DataType.DecimalType(_, scale) =>
      Seq("0", "1", "1.0", "-1", "2.5", "0.25").map(v => new java.math.BigDecimal(v).setScale(math.min(scale, 2)): Any)
    case DataType.IntType => Seq[Any](0, 1, -1, 2)
    case DataType.LongType => Seq[Any](0L, 1L, -1L, 2L, 5000000000L)
    // Strings of one hashCode: equal hashes, so equal tags in a join's or a
    // GROUP BY's table, and unequal values.
    case DataType.StringType => Seq[Any]("ab", "bC", "abab", "bCbC", "abbC", "bCab", "a")
    case other => throw new IllegalArgumentException(s"no key domain for $other")
  }

  def generateKeyCase(rng: Rng): KeyCase = {
    val (lt, rt) = rng.oneOf(KeyTypePairs)
    def table(t: DataType): Dataset = {
      val schema = Schema(Vector(Field("id", DataType.IntType), Field("k", t)))
      val domain = keyDomain(t)
      Dataset(schema, (0 until rng.between(0, 12)).map { i =>
        Array[Any](i, if (rng.bool(0.12)) null else rng.oneOf(domain))
      })
    }
    KeyCase(table(lt), table(rt))
  }

  // ---- schema + data ------------------------------------------------------

  /** Every column type: [[ExprGen]]'s `GenTypes`, so any shape one generator
    * builds over a type the other can as well. Draw with `ExprGen.pick`. */
  val ColumnTypes: Seq[DataType] = ExprGen.GenTypes

  /** Build one dataset from a single seed. Splits into independent sub-streams so
    * a change to one part of generation does not perturb the rest for a seed. */
  def generate(rng: Rng): Dataset = {
    val structRng = rng.split()
    val dataRng = rng.split()
    // Split after the other two, so a dataset away from the edges draws the
    // values it drew before they existed.
    val edges = Edges.draw(rng.split())
    val schema = genSchema(structRng)
    val numRows = genRowCount(structRng)
    val specs = schema.fields.map { f =>
      val spec = genColumnSpec(structRng, f.dataType)
      spec.copy(domain = edges.widen(f.dataType, spec.domain))
    }
    val rows = IndexedSeq.tabulate(numRows) { r =>
      Array.tabulate[Any](schema.length) { c =>
        val spec = specs(c)
        if (dataRng.bool(spec.nullProb)) null else fresh(dataRng.oneOf(spec.domain), r)
      }
    }
    Dataset(schema, rows)
  }

  def genSchema(rng: Rng): Schema = {
    val numCols = rng.between(1, 4)
    Schema((0 until numCols).map(i => Field(s"c$i", ExprGen.pick(rng, ColumnTypes))).toVector)
  }

  /** A cell's own copy of a drawn value: a byte array is cloned, so two cells
    * of one content are two objects and a comparison by identity cannot pass
    * for one by content. Every other value is immutable and shared. For the
    * generators whose cells need no more ([[AgreedGen]], [[SqlTextGen]],
    * [[ParquetWriterGen]]). */
  private[fuzz] def fresh(v: Any): Any = v match {
    case a: Array[Byte] => a.clone()
    case other => other
  }

  /** The value of a cell of row `row`: on an even row the drawn instance
    * itself, which every cell that drew it shares, and on an odd row an
    * instance of its own, equal to it and not it (a string made again, a
    * decimal made again of its unscaled value and scale, a byte array
    * cloned). So two adjacent cells of one value are two instances, which an
    * identity cache must not take for two values, and cells far apart share
    * one, which it may answer at once (plans/testing/27, finding 5: every
    * string and decimal was the pool's one instance, every byte array its
    * own). [[generate]] and `MetaQueryGen`'s relations draw so. */
  private[fuzz] def fresh(v: Any, row: Int): Any =
    if (row % 2 == 0) v
    else v match {
      case a: Array[Byte] => a.clone()
      case s: String => new String(s.toCharArray)
      case d: java.math.BigDecimal => new java.math.BigDecimal(d.unscaledValue, d.scale)
      case other => other
    }

  /** Row count, weighted small for a fast default run, but covering the 0-row and
    * 1-row boundaries and enough rows to fill several tiny batches per partition. */
  private def genRowCount(rng: Rng): Int = rng.weighted(
    (1, 0), // empty input
    (2, 1), // single row
    (6, 2), // a handful — heavy grouping/dedup
    (4, 3), // tens
    (1, 4)  // low hundreds (multi-batch even at DefaultCapacity-sized batches)
  ) match {
    case 0 => 0
    case 1 => 1
    case 2 => rng.between(2, 12)
    case 3 => rng.between(13, 60)
    case _ => rng.between(120, 300)
  }

  /** Per-column NULL density + value domain. */
  private final case class ColumnSpec(nullProb: Double, domain: IndexedSeq[Any])

  private def genColumnSpec(rng: Rng, dt: DataType): ColumnSpec = {
    // Mostly low null density; sometimes ~half; occasionally all-NULL (a column
    // that collapses to a single NULL group / dedups to one NULL row). The
    // weights ARE the distribution — `weighted` returns the chosen value, so
    // there is no tag to re-map (re-mapping a Double tag through an Int-literal
    // match silently collapsed most of this distribution onto all-NULL; see
    // `generatedCorpusCoversTheInterestingShapes`).
    ColumnSpec(rng.weighted((5, 0.0), (4, 0.15), (2, 0.5), (1, 1.0)), genDomain(rng, dt))
  }

  // Small, well-separated pools. The finite doubles/floats are spaced well above
  // the comparison tolerance so a Double group key never gets merged with a
  // neighbour by RowOracle's tolerant compare.
  private val DoublePool: IndexedSeq[Double] =
    IndexedSeq(0.0, 0.25, 0.5, 1.0, 2.0, -1.0, -2.5, 3.5, 10.0, 100.0)
  /** Narrow, so keys collide; `a` beside itself with a space at either end
    * and a lone space, which `TRIM` strips and `=` does not; and strings of
    * one `hashCode` (`ab` and `bC`, `abab` and `bCbC`), which a hash table
    * meets with equal hashes and unequal values. A share of string columns
    * ([[TextProb]]) draws from [[TextPool]] instead. */
  private val StringPool: IndexedSeq[String] =
    IndexedSeq("", " ", "a", " a", "a ", "b", "c", "d", "ab", "abc", "x", "y", "z", "bC", "abab", "bCbC")

  /** IEEE values a Float/Double column's domain can carry on top of
    * [[DoublePool]]. Ordered by how much of the engine they exercise, because
    * [[withSpecialDoubles]] takes a prefix: `NaN` is what raw IEEE comparisons
    * get wrong (every comparison against it is false in both directions), `-0.0`
    * is the value that is `== 0.0` yet sorts below it, and the infinities cover
    * the saturating end of arithmetic. `+0.0` is not here — [[DoublePool]]
    * already has it, and listing it again would only dilute the rest. Same pool
    * and same reasoning as `ExprGen.SpecialDoubles`, which widened the
    * EXPRESSION corpus; this widens the DATA corpus, which is what the
    * layout-differential properties aggregate over. */
  private[fuzz] val SpecialDoubles: IndexedSeq[Double] =
    IndexedSeq(Double.NaN, -0.0, Double.PositiveInfinity, Double.NegativeInfinity)

  /** How often a STRING column draws a slice of [[TextPool]], the text past
    * ASCII, rather than [[StringPool]]: often enough that each of its classes
    * reaches every string site on a share of seeds
    * (`ModeDifferentialFuzzTest.textReachesEveryStringSite`), seldom enough
    * that most string columns keep the narrow ASCII pool the older guards
    * were measured over. */
  private val TextProb = 0.35

  /** Probability that a Float/Double column's domain carries IEEE specials at
    * all. A quarter of float columns is low enough to leave most of the corpus
    * on ordinary finite arithmetic and high enough that `MIN`/`MAX` over a
    * `NaN`-carrying column lands on a workable share of seeds — the shape is
    * only reached on ~7% of them to begin with. The joint rate is measured by
    * `ModeDifferentialFuzzTest.generatorReachesMinMaxOverIeeeSpecialValues` and
    * `MetamorphicFuzzTest.aggDecompositionReachesIeeeSpecialValues`, which are
    * what stop it drifting back to zero. */
  private val SpecialValueProb = 0.25

  /** A column's candidate non-null values: a small slice of a pool (or a narrow
    * integer window), guaranteeing collisions. */
  private def genDomain(rng: Rng, dt: DataType): IndexedSeq[Any] = dt match {
    case DataType.IntType =>
      val w = rng.oneOf(Seq(2, 3, 5, 8))
      val base = rng.oneOf(Seq(-2, -1, 0))
      (0 until w).map(i => (base + i): Any)
    case DataType.LongType =>
      val w = rng.oneOf(Seq(2, 3, 5, 8))
      val base = rng.oneOf(Seq(-2L, -1L, 0L))
      (0 until w).map(i => (base + i): Any)
    case DataType.FloatType =>
      withSpecialDoubles(rng, pickSubset(rng, DoublePool.map(_.toFloat)), _.toFloat)
    case DataType.DoubleType =>
      withSpecialDoubles(rng, pickSubset(rng, DoublePool), identity)
    case DataType.BooleanType =>
      rng.oneOf(Seq(
        IndexedSeq[Any](true, false),
        IndexedSeq[Any](true),
        IndexedSeq[Any](false)))
    case DataType.StringType =>
      if (rng.bool(TextProb)) TextPool.slice(rng, 6) else pickSubset(rng, StringPool)
    case DataType.DateType => pickSubset(rng, ExprGen.DatePool.toIndexedSeq)
    case DataType.TimestampType => pickSubset(rng, ExprGen.TimestampPool.toIndexedSeq)
    case DataType.BinaryType => pickSubset(rng, ExprGen.BinaryPool.toIndexedSeq)
    case d: DataType.DecimalType => pickSubset(rng, DecimalPools(d))
    case other =>
      throw new IllegalArgumentException(s"DataGen.genDomain: unsupported $other")
  }

  /** Where a dataset, or `MetaQueryGen`'s environment of relations, takes
    * values a query can fail on: on [[Edges.EdgyProb]] of them each INT,
    * BIGINT, DECIMAL, DATE or TIMESTAMP column draws its type's edges
    * ([[Edges.of]]) beside its narrow domain on [[Edges.ColumnProb]], so
    * arithmetic, a SUM, a CAST, a join, a window and a spill over it can
    * fail on its data, while the rest of the corpus answers as before; and
    * on any dataset a STRING column holds text a CAST reads as some types
    * and not others ([[Edges.CastText]]) on [[Edges.CastTextProb]]. Drawn
    * from a stream of its own, so the narrow domains stay what they were. */
  private[fuzz] final class Edges private (rng: Rng, edgy: Boolean) {
    /** `base` and, on this dataset's share of columns, `dt`'s edges, or for a
      * STRING column now and then a slice of [[Edges.CastText]] instead. */
    def widen(dt: DataType, base: IndexedSeq[Any]): IndexedSeq[Any] = dt match {
      case DataType.StringType =>
        if (rng.bool(Edges.CastTextProb)) slice(rng, Edges.CastText.map(t => t: Any)) else base
      case _ =>
        val edges = Edges.of(dt)
        if (edgy && edges.nonEmpty && rng.bool(Edges.ColumnProb)) base ++ edges else base
    }
  }

  private[fuzz] object Edges {
    /** How often a dataset or an environment is at the edges. */
    val EdgyProb = 0.4
    /** In one, how often a column of a type with edges draws them. */
    val ColumnProb = 0.7
    /** How often a STRING column holds [[CastText]]. */
    val CastTextProb = 0.12

    /** Text a CAST reads as some types and not others, neighbours parting on
      * one type: integers, one past a BIGINT, a decimal, an exponent, a word,
      * a boolean, a date and an instant, and a leading space. */
    val CastText: IndexedSeq[String] = IndexedSeq(
      "1", "-7", "9223372036854775808", "2.5", "1e3", "x", "true", "2024-03-10", "2024-03-10 07:00:00", " 2")

    /** A fresh draw: whether this dataset is at the edges, and the stream its
      * columns draw from. */
    def draw(rng: Rng): Edges = new Edges(rng, rng.bool(EdgyProb))

    /** Each type's values at its edges: an INT and a BIGINT at and one inside
      * its limits, where arithmetic, a negation, `ABS` and a SUM overflow; a
      * DECIMAL at the end of its precision, which arithmetic, a SUM and a CAST
      * to a narrower type pass; a DATE at either end of what a DATE stores,
      * whose midnight no TIMESTAMP holds, and years 1 and before; a TIMESTAMP
      * at either end of what it stores, and years 1 and 1900. FLOAT and DOUBLE
      * have none: a float SUM near the range's end differs with row order,
      * Infinity against a finite value, which no layout relation can call
      * equal. */
    def of(dt: DataType): IndexedSeq[Any] = dt match {
      case DataType.IntType => IndexedSeq(Int.MaxValue, Int.MaxValue - 1, Int.MinValue, Int.MinValue + 1)
      case DataType.LongType => IndexedSeq(Long.MaxValue, Long.MaxValue - 1, Long.MinValue, Long.MinValue + 1)
      case d: DataType.DecimalType =>
        val largest = new java.math.BigDecimal("9" * (d.precision - d.scale) + (if (d.scale > 0) "." + "9" * d.scale else ""))
        IndexedSeq(largest, largest.negate)
      case DataType.DateType => DateEdges
      case DataType.TimestampType => TimestampEdges
      case _ => IndexedSeq.empty
    }
  }

  /** `n` neighbours of `pool`, 2 to 4 of them. */
  private def slice(rng: Rng, pool: IndexedSeq[Any]): IndexedSeq[Any] = {
    val w = rng.between(2, math.min(4, pool.length))
    val start = rng.between(0, pool.length - w)
    pool.slice(start, start + w)
  }

  /** The first and last DATE (epoch days at an INT's limits), the first day
    * of year 1, and a day before it. */
  private[fuzz] val DateEdges: IndexedSeq[Any] = IndexedSeq(
    java.time.LocalDate.ofEpochDay(Int.MaxValue.toLong), java.time.LocalDate.ofEpochDay(Int.MinValue.toLong),
    java.time.LocalDate.of(1, 1, 1), java.time.LocalDate.of(-5, 3, 1), java.time.LocalDate.of(1900, 1, 1))

  /** The first and last TIMESTAMP (microseconds at a BIGINT's limits), and
    * the start of years 1 and 1900. */
  private[fuzz] val TimestampEdges: IndexedSeq[Any] = {
    def micros(m: Long): java.time.Instant =
      java.time.Instant.ofEpochSecond(Math.floorDiv(m, 1000000L), Math.floorMod(m, 1000000L) * 1000L)
    IndexedSeq(micros(Long.MaxValue), micros(Long.MinValue), java.time.Instant.parse("0001-01-01T00:00:00Z"),
      java.time.Instant.parse("1900-01-01T00:00:00Z"))
  }

  /** A decimal column's candidate values, for each of `ExprGen.DecimalTypes`.
    * Each holds one value at several scales (`1`, `1.0`, `1.00`), which `=`
    * calls equal, side by side so a slice usually takes two of them, and a
    * negative; the widest also holds `1.000000000000000001` and `...002`, which
    * are different values and the same double as `1`.
    *
    * Most of them are values a DOUBLE holds only nearly (`0.1`, `0.2`,
    * `33.33`), side by side too, so a `SUM`, an `AVG` or an arithmetic answer
    * computed in DOUBLE would be off in its last digits, and would move with
    * the order rows arrive in, which is what the layout properties compare.
    * Every value fits its declared precision and scale, and none is large, so
    * no arithmetic over the pool alone overflows its declared type; a column
    * at the edges ([[Edges]]) is where a SUM or arithmetic overflows. The
    * pools in `ExprGen` run to the edge of their precision too. */
  private[fuzz] val DecimalPools: Map[DataType, IndexedSeq[java.math.BigDecimal]] = Map[DataType, Seq[String]](
    DataType.DecimalType(9, 2) ->
      Seq("-2.50", "-0.07", "0", "0.00", "1", "1.0", "1.00", "0.10", "0.20", "33.33"),
    DataType.DecimalType(18, 4) ->
      Seq("-2.5", "-0.0001", "0", "0.0000", "1", "1.0", "1.0000", "0.1", "0.2", "0.3333"),
    DataType.DecimalType(38, 18) ->
      Seq("-2.5", "0", "1", "1.0", "1.000000000000000000", "1.000000000000000001", "1.000000000000000002",
        "0.1", "0.2")
  ).map { case (t, xs) => t -> xs.map(new java.math.BigDecimal(_)).toIndexedSeq }

  /** `base` plus a prefix of [[SpecialDoubles]], on [[SpecialValueProb]] of the
    * columns it is asked about. A prefix rather than a random subset so `NaN` —
    * the one value whose absence made `MIN`/`MAX` order-dependence invisible for
    * as long as it did — is present whenever specials are on at all, while the
    * infinities ride along less often. `narrow` maps a `Double` into the
    * column's own boxed type.
    *
    * Shared with `MetaQueryGen.payloadDomain`: the metamorphic and sharded
    * fuzzers build their relations from their own value pools, not from
    * [[generate]], so widening this generator alone would have left the
    * aggregate-decomposition relation — the one that drives `MinMaxState.merge`
    * — on an all-finite corpus. */
  private[fuzz] def withSpecialDoubles(
      rng: Rng, base: IndexedSeq[Any], narrow: Double => Any): IndexedSeq[Any] =
    if (!rng.bool(SpecialValueProb)) base
    else base ++ SpecialDoubles.take(rng.between(1, SpecialDoubles.length)).map(narrow)

  /** A non-empty contiguous slice of `pool`, sized for collisions (2..min(pool,6)). */
  private def pickSubset[A](rng: Rng, pool: IndexedSeq[A]): IndexedSeq[Any] = {
    val size = rng.between(2, math.min(pool.length, 6))
    val start = rng.between(0, pool.length - size)
    pool.slice(start, start + size).map(_.asInstanceOf[Any])
  }

  // ---- the values that matter ---------------------------------------------

  /** A pair of values a comparison of their type is easy to get wrong on: the
    * value half every type coverage guard asserts beside the shape half, since
    * a guard that saw only the shape would pass over a corpus that cannot break
    * it. */
  sealed abstract class ValueTag(val description: String) {
    override def toString: String = description
  }

  object ValueTag {
    /** Two distinct byte arrays of one content: equal to `=`, unequal by
      * identity. */
    case object BytesOfOneContent extends ValueTag("bytes of one content")
    /** Two byte arrays that differ only in one byte's high bit: they order one
      * way unsigned and the other way signed. */
    case object BytesOneHighBitApart extends ValueTag("bytes one high bit apart")
    /** One decimal value at two scales: equal to `=`, unequal to
      * `BigDecimal.equals`. */
    case object DecimalAtTwoScales extends ValueTag("a decimal at two scales")
    /** Two decimal values that are one double: unequal to `=`, equal through
      * `doubleValue`. */
    case object DecimalsOfOneDouble extends ValueTag("decimals of one double")
    /** Two decimals whose sum in DOUBLE is not their sum (`0.1` and `0.2`):
      * what a `SUM`, an `AVG` or arithmetic computed through `doubleValue`
      * gets wrong. */
    case object DecimalsADoubleAddsWrong extends ValueTag("decimals a double adds wrong")
    /** Two instants under a millisecond apart: unequal to `=`, equal in
      * milliseconds. */
    case object InstantsUnderAMillisecondApart extends ValueTag("instants under a millisecond apart")

    /** The tags a value of `kind` (`ExprGen.kind`) can carry. */
    def of(kind: String): Seq[ValueTag] = kind match {
      case "binary" => Seq(BytesOfOneContent, BytesOneHighBitApart)
      case "decimal" => Seq(DecimalAtTwoScales, DecimalsOfOneDouble, DecimalsADoubleAddsWrong)
      case "timestamp" => Seq(InstantsUnderAMillisecondApart)
      case _ => Seq.empty
    }
  }

  /** The tags any two of `cells` carry, NULLs ignored. Linear in the cells, not
    * pairwise, so a guard can read every column of a corpus. */
  def valueTags(cells: Iterable[Any]): Set[ValueTag] = {
    import ValueTag._
    val values = cells.iterator.filter(_ != null).toVector
    val tags = Set.newBuilder[ValueTag]

    val arrays = values.collect { case a: Array[Byte] => a }
    if (arrays.nonEmpty) {
      val byContent = arrays.groupBy(new RowOracle.Bytes(_))
      if (byContent.values.exists(g => g.exists(_ ne g.head))) tags += BytesOfOneContent
      val contents = byContent.keySet
      val oneHighBitApart = contents.exists { k =>
        k.bytes.indices.exists { i =>
          val flipped = k.bytes.clone()
          flipped(i) = (flipped(i) ^ 0x80).toByte
          contents(new RowOracle.Bytes(flipped))
        }
      }
      if (oneHighBitApart) tags += BytesOneHighBitApart
    }

    val decimals = values.collect { case d: java.math.BigDecimal => d }
    if (decimals.nonEmpty) {
      if (decimals.groupBy(_.stripTrailingZeros).values.exists(_.map(_.scale).distinct.size > 1))
        tags += DecimalAtTwoScales
      if (decimals.groupBy(_.doubleValue).values.exists(_.map(_.stripTrailingZeros).distinct.size > 1))
        tags += DecimalsOfOneDouble
      val distinct = decimals.map(_.stripTrailingZeros).distinct
      if (distinct.exists(a => distinct.exists(b =>
          java.math.BigDecimal.valueOf(a.doubleValue + b.doubleValue).compareTo(a.add(b)) != 0)))
        tags += DecimalsADoubleAddsWrong
    }

    val micros = values.collect { case i: java.time.Instant => i.getEpochSecond * 1000000L + i.getNano / 1000L }
      .distinct.sorted
    if (micros.iterator.zip(micros.iterator.drop(1)).exists { case (x, y) => y - x < 1000L })
      tags += InstantsUnderAMillisecondApart

    tags.result()
  }

  /** The tags two values carry, as [[valueTags]] reads them. */
  def pairTags(a: Any, b: Any): Set[ValueTag] = valueTags(Seq(a, b))

  // ---- layout helpers -----------------------------------------------------

  /** `k` near-even contiguous sizes summing to `total`. */
  private def evenSizes(total: Int, k: Int): IndexedSeq[Int] = {
    require(k >= 1, s"k must be >= 1, got $k")
    val base = total / k
    val rem = total % k
    IndexedSeq.tabulate(k)(i => base + (if (i < rem) 1 else 0))
  }

  /** `k` sizes summing to `total`, with rows placed only in odd-indexed slots
    * (falling back to slot 0 if there are none), so even slots are empty. */
  private def emptyInterleavedSizes(total: Int, k: Int): IndexedSeq[Int] = {
    require(k >= 1, s"k must be >= 1, got $k")
    val active = (1 until k by 2).toVector match {
      case v if v.nonEmpty => v
      case _ => Vector(0)
    }
    val even = evenSizes(total, active.length)
    val sizes = Array.fill(k)(0)
    active.iterator.zipWithIndex.foreach { case (p, i) => sizes(p) = even(i) }
    sizes.toIndexedSeq
  }

  /** Materialize a slice of logical rows into one [[ColumnarBatch]]. */
  private def buildBatch(schema: Schema, rows: Seq[Array[Any]]): ColumnarBatch = {
    val n = rows.length
    val cap = math.max(1, n)
    val cols = new Array[ColumnVector](schema.length)
    var c = 0
    while (c < schema.length) {
      val col = ColumnVector.allocate(schema.fields(c).dataType, cap)
      var r = 0
      while (r < n) {
        val v = rows(r)(c)
        if (v == null) col.setNull(r) else col.setBoxed(r, v)
        r += 1
      }
      cols(c) = col
      c += 1
    }
    ColumnarBatch.fromColumns(schema, cols, n)
  }
}
