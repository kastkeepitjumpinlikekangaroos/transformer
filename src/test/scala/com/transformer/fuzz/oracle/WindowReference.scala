package com.transformer.fuzz.oracle

import com.transformer.core._
import com.transformer.fuzz.{DataGen, ExprGen, Rng, RowOracle}

/** `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG` and `LEAD` held to their
  * definitions over rows sorted by a comparator written here
  * (plans/testing/29, W3), as [[WindowFrames]] holds a window's aggregates.
  *
  * The window properties compared the engine with itself: two windows in one
  * SELECT with each alone ([[WindowCrossCheck]]), a layout with another. A
  * window sorts its partitions with its own sorter (`NameSorter` in
  * `SortExec`, a long prefix for an integer, date, timestamp, boolean or
  * float key), which no test held to an order from outside. Here a
  * `DataGen` table of any column types, with a unique `wid`, is windowed by
  * one to three ORDER BY keys of any type in either direction with NULLs
  * first, last or where the direction puts them, with and without a
  * PARTITION BY of one or two columns, its rows held in chunks of
  * `DataGen.ChunkRows` rows so a partition crosses chunks and batches, in
  * several layouts and under spill. The reference partitions the rows by
  * `=` (every NaN one value, a zero of either sign one, a decimal by value,
  * bytes by content, NULL one more), orders each partition by the documented
  * order (NULL the smallest unless the key says otherwise, NaN above every
  * number, `-0.0` the peer of `0.0`, text by UTF-16 code unit, bytes as
  * unsigned bytes, a prefix first), and from that:
  *
  *   - RANK is one plus the rows before the row's peers, DENSE_RANK one plus
  *     the peer groups before them;
  *   - ROW_NUMBER, which ties leave one of several, numbers each partition
  *     1 to n, each row within its peers' ranks;
  *   - LAG and LEAD of a column at an offset are that column of the row the
  *     offset away in the order the query's own ROW_NUMBER over the same
  *     window gave (the engine sorts a window once for every function over
  *     it), or the default (NULL without one) past either end.
  */
object WindowReference {

  /** One ORDER BY key: a column, its direction and its NULLs' place as
    * written, None where the direction puts them. */
  final case class Key(col: Int, asc: Boolean, nullsFirst: Option[Boolean]) {
    def nullsFirstNow: Boolean = nullsFirst.getOrElse(asc)
  }

  sealed trait Fn { def kind: String }
  case object RowNumber extends Fn { val kind = "ROW_NUMBER" }
  case object Rank extends Fn { val kind = "RANK" }
  case object DenseRank extends Fn { val kind = "DENSE_RANK" }
  /** LAG (or LEAD) of column `col`, `offset` places away (one when not
    * written), past either end `default`, as SQL and its value. */
  final case class Offset(lead: Boolean, col: Int, offset: Option[Int], default: Option[(String, Any)]) extends Fn {
    def kind: String = if (lead) "LEAD" else "LAG"
    def distance: Int = offset.getOrElse(1)
  }

  /** A table and one window over it, its rows held in chunks of `chunkRows`
    * rows. The table's last column is `wid`, unique. */
  final case class WindowCase(data: DataGen.Dataset, partition: Vector[Int], order: Vector[Key], fn: Fn, chunkRows: Int) {
    private def name(c: Int): String = data.schema.fields(c).name
    def spec: String = {
      val parts = Seq(
        if (partition.isEmpty) "" else partition.map(name).mkString("PARTITION BY ", ", ", ""),
        order.map { k =>
          name(k.col) + (if (k.asc) "" else " DESC") + k.nullsFirst.fold("")(f => if (f) " NULLS FIRST" else " NULLS LAST")
        }.mkString("ORDER BY ", ", ", "")).filter(_.nonEmpty)
      s"OVER (${parts.mkString(" ")})"
    }
    def call: String = fn match {
      case o: Offset => s"${o.kind}(${(Seq(name(o.col)) ++ o.offset.map(_.toString) ++
        o.default.map { case (sql, _) => if (o.offset.isEmpty) s"1, $sql" else sql }).mkString(", ")})"
      case other => s"${other.kind}()"
    }
    def sql: String = s"SELECT wid, ROW_NUMBER() $spec AS rn, $call $spec AS v FROM t"
    override def toString: String = s"WindowCase(\n  $sql\n  chunkRows = $chunkRows\n  data = $data)"
  }

  def generate(rng: Rng): WindowCase = {
    val base = DataGen.generate(rng.split())
    val r = rng.split()
    val chunkRng = rng.split()
    val schema = Schema(base.schema.fields :+ Field("wid", DataType.IntType))
    val rows = base.rows.zipWithIndex.map { case (row, i) => row :+ (i: Any) }
    val cols = base.schema.length
    val order = Vector.fill(r.between(1, 3)) {
      Key(r.nextInt(cols), r.bool(), r.weighted((2, None), (1, Some(true)), (1, Some(false))))
    }
    val partition = if (r.bool(0.4)) Vector.empty else Vector.fill(r.between(1, 2))(r.nextInt(cols)).distinct
    val fn: Fn = r.weighted[() => Fn](
      (1, () => RowNumber), (2, () => Rank), (2, () => DenseRank),
      (3, () => {
        val col = r.nextInt(cols)
        val default = defaultFor(r, base.schema.fields(col).dataType)
        val offset = if (default.isDefined || r.bool(0.6)) Some(r.weighted((1, 0), (4, 1), (2, 2), (1, 3))) else None
        Offset(r.bool(), col, offset, default)
      }))()
    WindowCase(DataGen.Dataset(schema, rows), partition, order, fn, chunkRng.oneOf(DataGen.ChunkRows))
  }

  /** A default for LAG or LEAD over a column of `t`, as SQL and its value,
    * on a share of draws for the types whose literal is one value. */
  private def defaultFor(r: Rng, t: DataType): Option[(String, Any)] =
    if (!r.bool(0.3)) None
    else t match {
      case DataType.IntType => Some(("-7", -7))
      case DataType.LongType => Some(("CAST(-7 AS BIGINT)", -7L))
      case DataType.StringType => Some(("'z'", "z"))
      case DataType.BooleanType => Some(("FALSE", false))
      case _ => None
    }

  /** Smaller cases: a row dropped, then an ORDER BY key. */
  def shrink(c: WindowCase): Iterator[WindowCase] =
    c.data.rows.indices.iterator.map(i => c.copy(data = c.data.copy(rows = c.data.rows.patch(i, Nil, 1)))) ++
      (if (c.order.length <= 1) Iterator.empty else c.order.indices.iterator.map(i => c.copy(order = c.order.patch(i, Nil, 1))))

  // ---------------------------------------------------------------------------
  // The reference
  // ---------------------------------------------------------------------------

  /** A value as `=` knows it, for a partition's key: every NaN one, a zero
    * of either sign one, a decimal by value, bytes by content. */
  private def classOf(v: Any): Any = v match {
    case null => None
    case d: java.lang.Double => if (d.isNaN) "NaN" else if (d == 0.0) 0.0 else d
    case f: java.lang.Float => if (f.isNaN) "NaN" else if (f == 0.0f) 0.0 else f.toDouble
    case d: java.math.BigDecimal => d.stripTrailingZeros
    case a: Array[Byte] => a.toSeq
    case other => other
  }

  /** Two non-NULL values of one column, in the order the docs give: numbers
    * by value, NaN above every other and equal to itself, `-0.0` equal to
    * `0.0`; text by UTF-16 code unit; FALSE before TRUE; dates and instants
    * in time; bytes as unsigned bytes, a prefix first. */
  private def compareValues(a: Any, b: Any): Int = (a, b) match {
    case (x: java.lang.Integer, y: java.lang.Integer) => java.lang.Long.compare(x.longValue, y.longValue)
    case (x: java.lang.Long, y: java.lang.Long) => java.lang.Long.compare(x, y)
    case (x: java.lang.Number, y: java.lang.Number) if isFloat(x) || isFloat(y) =>
      val (p, q) = (x.doubleValue, y.doubleValue)
      if (p.isNaN && q.isNaN) 0 else if (p.isNaN) 1 else if (q.isNaN) -1 else if (p < q) -1 else if (p > q) 1 else 0
    case (x: java.math.BigDecimal, y: java.math.BigDecimal) => x.compareTo(y)
    case (x: String, y: String) => Integer.signum(x.compareTo(y))
    case (x: java.lang.Boolean, y: java.lang.Boolean) => java.lang.Boolean.compare(x, y)
    case (x: java.time.LocalDate, y: java.time.LocalDate) => Integer.signum(x.compareTo(y))
    case (x: java.time.Instant, y: java.time.Instant) => Integer.signum(x.compareTo(y))
    case (x: Array[Byte], y: Array[Byte]) => Integer.signum(java.util.Arrays.compareUnsigned(x, y))
    case _ => throw new IllegalArgumentException(s"no order of ${RowOracle.describe(a)} and ${RowOracle.describe(b)}")
  }

  private def isFloat(n: java.lang.Number): Boolean = n.isInstanceOf[java.lang.Double] || n.isInstanceOf[java.lang.Float]

  /** Two rows by `keys`. */
  def compareRows(keys: Seq[Key], a: Array[Any], b: Array[Any]): Int = {
    val it = keys.iterator
    while (it.hasNext) {
      val k = it.next()
      val (x, y) = (a(k.col), b(k.col))
      val c =
        if (x == null && y == null) 0
        else if (x == null) { if (k.nullsFirstNow) -1 else 1 }
        else if (y == null) { if (k.nullsFirstNow) 1 else -1 }
        else { val v = compareValues(x, y); if (k.asc) v else -v }
      if (c != 0) return c
    }
    0
  }

  /** What the reference knows of one row: its partition's rows, sorted, the
    * rank and dense rank of its peers, and how many peers it has. */
  final case class Place(partition: Int, rank: Long, dense: Long, peers: Int)

  /** Each row's place, by `wid`, and each partition's size. */
  def places(c: WindowCase): (Map[Int, Place], Vector[Int]) = {
    val wid = c.data.schema.length - 1
    val parts = c.data.rows.groupBy(r => c.partition.map(i => classOf(r(i)))).values.toVector
    val sizes = parts.map(_.length)
    val placed = parts.zipWithIndex.flatMap { case (rows, p) =>
      val sorted = rows.sortWith((a, b) => compareRows(c.order, a, b) < 0)
      var rank, dense = 1L
      sorted.indices.map { i =>
        if (i > 0 && compareRows(c.order, sorted(i - 1), sorted(i)) != 0) { rank = i + 1L; dense += 1 }
        val peers = sorted.count(o => compareRows(c.order, o, sorted(i)) == 0)
        sorted(i)(wid).asInstanceOf[Int] -> Place(p, rank, dense, peers)
      }
    }.toMap
    (placed, sizes)
  }

  // ---------------------------------------------------------------------------
  // Running and checking
  // ---------------------------------------------------------------------------

  private val SpillAtOneByte = ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L), spillMaxRuns = 1000000)

  /** The layouts and options each case runs in: one partition, three of
    * two-row batches, five with empty ones between, and spill at a byte. */
  def modes(c: WindowCase): Seq[(String, MaterializedView, ExecutionOptions)] = Seq(
    ("one partition", c.data.singlePartition(), ExecutionOptions.Default),
    ("three partitions of two-row batches", c.data.evenPartitions(3, 2), ExecutionOptions.Default),
    ("empty partitions", c.data.withEmptyPartitions(5, 3), ExecutionOptions.Default),
    ("spill at a byte", c.data.evenPartitions(2, 4), SpillAtOneByte))

  /** Run `c` in each mode and hold each answer to the reference; an
    * [[AssertionError]] says where it differs. False when the engine refuses
    * the query (no order of a key's type), so nothing was checked. */
  def check(c: WindowCase): Boolean = {
    val (place, sizes) = places(c)
    val wid = c.data.schema.length - 1
    val byWid = c.data.rows.map(r => r(wid).asInstanceOf[Int] -> r).toMap
    modes(c).foreach { case (label, view, opts) =>
      val catalog = new Catalog
      catalog.register("t", view)
      val rows =
        try RelEngine.runRows(catalog, c.sql, opts.copy(chunkRows = c.chunkRows))
        catch { case _: IllegalArgumentException => return false }
      def fail(why: String): Nothing = throw new AssertionError(s"[window-reference] $label: $why\n$c")
      val got = rows.map(r => r(0).asInstanceOf[Int] -> r).toMap
      if (got.size != rows.length || got.keySet != place.keySet)
        fail(s"rows ${rows.map(_(0)).mkString(",")}, but the table's are ${place.keySet.toSeq.sorted.mkString(",")}")
      // ROW_NUMBER numbers each partition 1 to n, each row within its peers' ranks.
      val rn = got.map { case (w, r) => w -> r(1).asInstanceOf[Long] }
      place.groupBy(_._2.partition).foreach { case (p, members) =>
        val numbers = members.keys.toSeq.map(rn).sorted
        if (numbers != (1L to sizes(p).toLong)) fail(s"ROW_NUMBER numbers a partition ${numbers.mkString(",")}")
      }
      place.foreach { case (w, pl) =>
        if (rn(w) < pl.rank || rn(w) > pl.rank + pl.peers - 1)
          fail(s"row wid=$w is ROW_NUMBER ${rn(w)}, outside its peers' ${pl.rank} to ${pl.rank + pl.peers - 1}")
      }
      val atNumber = place.toSeq.map { case (w, pl) => (pl.partition, rn(w)) -> w }.toMap
      // A value compares as `RowOracle.scalarEquals` has it: a decimal by
      // value, as a spilled one reads back at its column's scale (README), a
      // float by its bits but any NaN for a NaN.
      val valueType = c.fn match {
        case o: Offset => c.data.schema.fields(o.col).dataType
        case _ => DataType.LongType
      }
      place.foreach { case (w, pl) =>
        val v = got(w)(2)
        def is(want: Any, what: String): Unit =
          if (!RowOracle.scalarEquals(want, v, valueType))
            fail(s"row wid=$w: ${c.fn.kind} is ${RowOracle.describe(v)}, but $what is " + RowOracle.describe(want))
        c.fn match {
          case RowNumber => is(rn(w): java.lang.Long, "its ROW_NUMBER")
          case Rank => is(pl.rank: java.lang.Long, "one plus the rows before its peers")
          case DenseRank => is(pl.dense: java.lang.Long, "one plus the peer groups before it")
          case o: Offset =>
            val target = rn(w) + (if (o.lead) o.distance else -o.distance)
            atNumber.get((pl.partition, target)) match {
              case Some(other) => is(byWid(other)(o.col), s"the row ${o.distance} on by its ROW_NUMBER, wid=$other,")
              case None => is(o.default.map(_._2).orNull, "past the end, the default,")
            }
        }
      }
    }
    true
  }

  /** What a case reaches, for the guard: each key's type, the first key's,
    * how many keys, a partition and the function, whether a partition holds
    * more rows than a chunk, and whether rows tie on every key. */
  final case class Shape(firstKey: String, keyTypes: Set[String], keys: Int, partitioned: Boolean, fn: String,
      spansChunks: Boolean, ties: Boolean, explicitNulls: Boolean, desc: Boolean)

  def shape(c: WindowCase): Shape = {
    val (place, sizes) = places(c)
    def kind(col: Int) = ExprGen.kind(c.data.schema.fields(col).dataType)
    Shape(kind(c.order.head.col), c.order.map(k => kind(k.col)).toSet, c.order.length, c.partition.nonEmpty, c.fn.kind,
      sizes.exists(_ > c.chunkRows), place.values.exists(_.peers > 1), c.order.exists(_.nullsFirst.isDefined),
      c.order.exists(!_.asc))
  }
}
