package com.transformer.core

import java.util

/** Columnar in-memory representation. One [[ColumnarBatch]] holds up to `capacity`
  * rows. `numRows` is the number of logically valid rows in the batch.
  *
  * Operators receive batches, produce batches. Numeric columns use unboxed
  * primitive arrays; reference columns (string, binary, decimal) store nulls
  * inline as `null`.
  */
final class ColumnarBatch private (
    val schema: Schema,
    val capacity: Int,
    val columns: Array[ColumnVector]) {
  require(capacity > 0, s"capacity must be positive, got $capacity")
  require(columns.length == schema.length,
    s"columns.length ${columns.length} != schema.length ${schema.length}")

  /** Allocate a fresh batch with empty (default-allocated) columns. */
  def this(schema: Schema, capacity: Int) =
    this(schema, capacity, Array.tabulate(schema.length)(i =>
      ColumnVector.allocate(schema.fields(i).dataType, capacity)))

  private var _numRows: Int = 0

  def numRows: Int = _numRows
  def setNumRows(n: Int): Unit = {
    require(n >= 0 && n <= capacity, s"numRows $n out of range [0,$capacity]")
    _numRows = n
  }
  def incrementRows(): Int = { _numRows += 1; _numRows }

  def column(i: Int): ColumnVector = columns(i)
  def column(name: String): ColumnVector = columns(schema.indexOf(name))

  /** Materialize row `i` as a plain [[Row]] (boxed). Used at API boundaries only. */
  def rowAt(i: Int): Row = {
    require(i >= 0 && i < _numRows, s"row $i out of range [0,${_numRows})")
    val arr = new Array[Any](schema.length)
    var c = 0
    while (c < schema.length) {
      arr(c) = if (columns(c).isNull(i)) null else columns(c).getBoxed(i)
      c += 1
    }
    Row(schema, arr)
  }

  /** Returns a new batch containing only the rows indicated by `mask` (length must equal numRows). */
  def select(mask: Array[Boolean]): ColumnarBatch = {
    require(mask.length == _numRows, s"mask length ${mask.length} != numRows ${_numRows}")
    var kept = 0
    var i = 0
    while (i < _numRows) { if (mask(i)) kept += 1; i += 1 }
    if (kept == _numRows) return this
    val out = new ColumnarBatch(schema, math.max(1, kept))
    var c = 0
    while (c < schema.length) {
      val src = columns(c)
      val dst = out.columns(c)
      var srcRow = 0
      var dstRow = 0
      while (srcRow < _numRows) {
        if (mask(srcRow)) {
          src.copyTo(srcRow, dst, dstRow)
          dstRow += 1
        }
        srcRow += 1
      }
      c += 1
    }
    out.setNumRows(kept)
    out
  }

  /** Returns a new batch containing only rows where `mask.values(i) == true` and
    * `mask.isNull(i) == false` (SQL WHERE semantics — NULL treated as false).
    * Saves the intermediate `Array[Boolean]` allocation [[FilterExec]] would
    * otherwise build to bridge between [[Expr.evalVec]] and [[select]]. */
  def selectByBoolean(mask: BooleanVector): ColumnarBatch = {
    val kept = new Array[Int](math.max(1, _numRows))
    val count = ColumnarBatch.keptRows(mask, _numRows, kept)
    if (count == _numRows) return this
    val out = new ColumnarBatch(schema, math.max(1, count))
    var c = 0
    while (c < schema.length) {
      out.columns(c).gather(columns(c), kept, 0, count, 0)
      c += 1
    }
    out.setNumRows(count)
    out
  }

  /** The rows `mask` holds true for (not NULL), of the columns at `cols`
    * only, as `outSchema` names them: a filter's rows when what reads them
    * needs fewer columns than the filter is given. Every row kept copies no
    * column; no column kept only counts the rows. */
  def selectByBoolean(mask: BooleanVector, cols: Array[Int], outSchema: Schema): ColumnarBatch = {
    val n = _numRows
    if (cols.length == 0) return ColumnarBatch.fromColumns(outSchema, Array.empty, ColumnarBatch.keptRows(mask, n, null))
    val kept = new Array[Int](math.max(1, n))
    val count = ColumnarBatch.keptRows(mask, n, kept)
    val out =
      if (count == n) cols.map(columns(_))
      else cols.map { c =>
        val v = ColumnVector.allocate(schema.fields(c).dataType, math.max(1, count))
        v.gather(columns(c), kept, 0, count, 0)
        v
      }
    ColumnarBatch.fromColumns(outSchema, out, count)
  }
}

object ColumnarBatch {

  /** How many of the first `n` rows `mask` holds true for (not NULL), and,
    * when `kept` is given, their indices in order at its start. Each row's
    * index is written and the count moves on only for a kept row, so the loop
    * has no branch on the mask for the processor to guess: a filter that
    * keeps rows at random, half of them, cost a mispredicted branch every
    * other row. */
  def keptRows(mask: BooleanVector, n: Int, kept: Array[Int]): Int = {
    val values = mask.values
    val nulls = mask.nulls
    var count = 0
    var i = 0
    if (nulls.isEmpty) {
      if (kept == null) while (i < n) { count += (if (values(i)) 1 else 0); i += 1 }
      else while (i < n) { kept(count) = i; count += (if (values(i)) 1 else 0); i += 1 }
    } else {
      if (kept == null) while (i < n) { count += (if (values(i) && !nulls.get(i)) 1 else 0); i += 1 }
      else while (i < n) { kept(count) = i; count += (if (values(i) && !nulls.get(i)) 1 else 0); i += 1 }
    }
    count
  }
  /** Capacity of one batch in rows: every reader and operator emits batches
    * of at most this many rows. Larger batches amortize per-batch overhead
    * (operator dispatch, writer flush boundaries, iterator hasNext checks) at
    * the cost of more memory held in flight per partition. 8192 is comfortable
    * for the wide parquet schemas this library targets — N concurrent writers
    * × 8192 rows × ~12 columns × 8B ≈ low MB of in-flight batch memory. Bump
    * higher only after profiling.
    *
    * Read once per JVM from [[Settings.BatchCapacity]]
    * (`transformer.batch_capacity`). Its use is the test suite's: run at 1 or
    * 2 rows (docs/testing.md), every batch boundary inside an operator, where
    * a full batch is emitted and a new one begun, is crossed on a test's few
    * rows, as DuckDB runs its tests at a vector size of 2.
    */
  val DefaultCapacity: Int = Settings.BatchCapacity.get

  /** Build a batch around pre-built column vectors. Capacity is the smallest
    * column capacity across all columns (each column must hold at least
    * `numRows` valid rows). Used by vectorized [[ProjectExec]] to assemble
    * output directly from `Expr.evalVec` results without copying.
    */
  def fromColumns(schema: Schema, columns: Array[ColumnVector], numRows: Int): ColumnarBatch = {
    require(columns.length == schema.length,
      s"columns.length ${columns.length} != schema.length ${schema.length}")
    val cap = if (columns.length == 0) math.max(1, numRows) else {
      var m = Int.MaxValue
      var i = 0
      while (i < columns.length) {
        if (columns(i).capacity < m) m = columns(i).capacity
        i += 1
      }
      m
    }
    require(numRows >= 0 && numRows <= cap,
      s"numRows $numRows out of range [0,$cap]")
    val b = new ColumnarBatch(schema, cap, columns)
    b.setNumRows(numRows)
    b
  }
}

/** Sealed ADT for typed columns. Operators dispatch by pattern-matching once per batch,
  * not per row.
  */
sealed trait ColumnVector {
  def dataType: DataType
  def capacity: Int
  def isNull(row: Int): Boolean
  def setNull(row: Int): Unit
  def getBoxed(row: Int): Any
  def setBoxed(row: Int, value: Any): Unit
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit

  /** Write rows `sel(from)`, ..., `sel(until - 1)` of `src` into this
    * vector's rows `at`, ..., `at + until - from - 1`, a column at a time: a
    * negative index writes NULL. A hash join gathers its output so, each
    * column from its probe batch or its build side by the rows a probe
    * matched. `src` of this vector's own class is read through its arrays,
    * with no boxing; any other is copied cell by cell, as [[copyTo]] copies
    * one. */
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit

  /** Write rows `from`, ..., `until - 1` of `src` into this vector's rows
    * `at`, ..., `at + until - from - 1`: a sort copies the rows it reads into
    * chunks of its own so. `src` of this vector's own class is copied an
    * `arraycopy` a column, its NULLs with it (a NULL row's value slot holding
    * what the source's did); any other is copied cell by cell, as [[copyTo]]
    * copies one. */
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit

  /** Write rows `sel(from)`, ..., `sel(until - 1)` of `chunks` into this
    * vector's rows `at`, ..., `at + until - from - 1`, each index naming its
    * chunk in its high bits and its row in the `shift` low ones: a sort's
    * rows leave its chunks so, in the order it sorted them. A chunk of this
    * vector's own class is read through its arrays, with no boxing; any other
    * cell is copied as [[copyTo]] copies one. */
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit
}

object ColumnVector {
  /** The NULL bits of a vector that keeps its NULLs in a `BitSet` (a number,
    * a boolean, a date, a timestamp), or null for one that holds them inline
    * (a string, a byte array, a decimal) or has none of its own. A loop that
    * finds them empty reads every row's value without asking each row. */
  def nullBits(v: ColumnVector): util.BitSet = v match {
    case x: IntVector => x.nulls
    case x: LongVector => x.nulls
    case x: FloatVector => x.nulls
    case x: DoubleVector => x.nulls
    case x: BooleanVector => x.nulls
    case x: DateVector => x.nulls
    case x: TimestampVector => x.nulls
    case _ => null
  }

  /** Whether `v`'s NULL bits are empty: no row of it is NULL. False for a
    * vector with its NULLs inline, which only a scan would tell. */
  def noNullBits(v: ColumnVector): Boolean = {
    val bits = nullBits(v)
    bits != null && bits.isEmpty
  }

  /** [[ColumnVector.gather]] a cell at a time: `src` of another class than
    * `dst`. */
  private[core] def gatherCells(src: ColumnVector, dst: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    var i = from
    var d = at
    while (i < until) {
      val r = sel(i)
      if (r < 0) dst.setNull(d) else src.copyTo(r, dst, d)
      i += 1
      d += 1
    }
  }

  /** [[ColumnVector.copyRange]] a cell at a time: `src` of another class
    * than `dst`. */
  private[core] def copyCells(src: ColumnVector, dst: ColumnVector, from: Int, until: Int, at: Int): Unit = {
    var i = from
    var d = at
    while (i < until) {
      src.copyTo(i, dst, d)
      i += 1
      d += 1
    }
  }

  /** The NULL bits of rows `from` to `until - 1` of `src` onto rows `at` on of
    * `dst`, the bits between cleared. */
  private[core] def copyNulls(src: util.BitSet, from: Int, until: Int, dst: util.BitSet, at: Int): Unit =
    if (until > from) {
      dst.clear(at, at + until - from)
      var i = src.nextSetBit(from)
      while (i >= 0 && i < until) {
        dst.set(at + i - from)
        i = src.nextSetBit(i + 1)
      }
    }

  def allocate(dt: DataType, capacity: Int): ColumnVector = dt match {
    case DataType.IntType       => new IntVector(new Array[Int](capacity), new util.BitSet(capacity), capacity)
    case DataType.LongType      => new LongVector(new Array[Long](capacity), new util.BitSet(capacity), capacity)
    case DataType.FloatType     => new FloatVector(new Array[Float](capacity), new util.BitSet(capacity), capacity)
    case DataType.DoubleType    => new DoubleVector(new Array[Double](capacity), new util.BitSet(capacity), capacity)
    case DataType.BooleanType   => new BooleanVector(new Array[Boolean](capacity), new util.BitSet(capacity), capacity)
    case DataType.StringType    => new StringVector(new Array[String](capacity), capacity)
    case DataType.BinaryType    => new BinaryVector(new Array[Array[Byte]](capacity), capacity)
    case DataType.DateType      => new DateVector(new Array[Int](capacity), new util.BitSet(capacity), capacity)
    case DataType.TimestampType => new TimestampVector(new Array[Long](capacity), new util.BitSet(capacity), capacity)
    case DataType.NullType      => new NullVectorImpl(capacity)
    case d: DataType.DecimalType => new DecimalVector(new Array[java.math.BigDecimal](capacity), d.precision, d.scale, capacity)
  }
}

final class IntVector(val values: Array[Int], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.IntType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0 }
  def set(row: Int, v: Int): Unit = { nulls.clear(row); values(row) = v }
  def get(row: Int): Int = values(row)
  def getBoxed(row: Int): Any = if (isNull(row)) null else java.lang.Integer.valueOf(values(row))
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case i: Int => set(row, i)
    case n: Number => set(row, n.intValue)
    case s: String => set(row, s.toInt)
    case other => throw new IllegalArgumentException(s"Cannot set IntVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: IntVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: IntVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0 } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0 }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: IntVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: IntVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0 }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class LongVector(val values: Array[Long], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.LongType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0L }
  def set(row: Int, v: Long): Unit = { nulls.clear(row); values(row) = v }
  def get(row: Int): Long = values(row)
  def getBoxed(row: Int): Any = if (isNull(row)) null else java.lang.Long.valueOf(values(row))
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case l: Long => set(row, l)
    case n: Number => set(row, n.longValue)
    case s: String => set(row, s.toLong)
    case other => throw new IllegalArgumentException(s"Cannot set LongVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: LongVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: LongVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0L } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0L }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: LongVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: LongVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0L }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class FloatVector(val values: Array[Float], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.FloatType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0f }
  def set(row: Int, v: Float): Unit = { nulls.clear(row); values(row) = v }
  def get(row: Int): Float = values(row)
  def getBoxed(row: Int): Any = if (isNull(row)) null else java.lang.Float.valueOf(values(row))
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case f: Float => set(row, f)
    case n: Number => set(row, n.floatValue)
    case s: String => set(row, s.toFloat)
    case other => throw new IllegalArgumentException(s"Cannot set FloatVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: FloatVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: FloatVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0f } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0f }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: FloatVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: FloatVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0f }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class DoubleVector(val values: Array[Double], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.DoubleType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0.0 }
  def set(row: Int, v: Double): Unit = { nulls.clear(row); values(row) = v }
  def get(row: Int): Double = values(row)
  def getBoxed(row: Int): Any = if (isNull(row)) null else java.lang.Double.valueOf(values(row))
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case d: Double => set(row, d)
    case n: Number => set(row, n.doubleValue)
    case s: String => set(row, s.toDouble)
    case other => throw new IllegalArgumentException(s"Cannot set DoubleVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: DoubleVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: DoubleVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0.0 } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0.0 }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: DoubleVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: DoubleVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0.0 }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class BooleanVector(val values: Array[Boolean], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.BooleanType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = false }
  def set(row: Int, v: Boolean): Unit = { nulls.clear(row); values(row) = v }
  def get(row: Int): Boolean = values(row)
  def getBoxed(row: Int): Any = if (isNull(row)) null else java.lang.Boolean.valueOf(values(row))
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case b: Boolean => set(row, b)
    case s: String => set(row, java.lang.Boolean.parseBoolean(s))
    case other => throw new IllegalArgumentException(s"Cannot set BooleanVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: BooleanVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: BooleanVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = false } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = false }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: BooleanVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: BooleanVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = false }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class StringVector(val values: Array[String], val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.StringType
  def isNull(row: Int): Boolean = values(row) == null
  def setNull(row: Int): Unit = { values(row) = null }
  def set(row: Int, v: String): Unit = { values(row) = v }
  def get(row: Int): String = values(row)
  def getBoxed(row: Int): Any = values(row)
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case s: String => set(row, s)
    case other => set(row, other.toString)
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: StringVector => d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: StringVector =>
      val sv = s.values
      var i = from
      var d = at
      while (i < until) {
        val r = sel(i)
        values(d) = if (r < 0) null else sv(r)
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: StringVector => System.arraycopy(s.values, from, values, at, until - from)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: StringVector => values(d) = s.values(e & mask)
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

final class BinaryVector(val values: Array[Array[Byte]], val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.BinaryType
  def isNull(row: Int): Boolean = values(row) == null
  def setNull(row: Int): Unit = { values(row) = null }
  def set(row: Int, v: Array[Byte]): Unit = { values(row) = v }
  def get(row: Int): Array[Byte] = values(row)
  def getBoxed(row: Int): Any = values(row)
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case b: Array[Byte] => set(row, b)
    case other => throw new IllegalArgumentException(s"Cannot set BinaryVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: BinaryVector => d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: BinaryVector =>
      val sv = s.values
      var i = from
      var d = at
      while (i < until) {
        val r = sel(i)
        values(d) = if (r < 0) null else sv(r)
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: BinaryVector => System.arraycopy(s.values, from, values, at, until - from)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: BinaryVector => values(d) = s.values(e & mask)
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

/** Date stored as days since the Unix epoch (1970-01-01). */
final class DateVector(val values: Array[Int], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.DateType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0 }
  def set(row: Int, daysSinceEpoch: Int): Unit = { nulls.clear(row); values(row) = daysSinceEpoch }
  def get(row: Int): Int = values(row)
  def getBoxed(row: Int): Any =
    if (isNull(row)) null else java.time.LocalDate.ofEpochDay(values(row).toLong)
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case d: java.time.LocalDate => set(row, DateVector.epochDay(d))
    case i: Int => set(row, i)
    case s: String =>
      try set(row, DateVector.epochDay(DateTimeText.date(s)))
      catch { case DateTimeText.NotATime => throw new IllegalArgumentException(s"'$s' is no DATE") }
    case other => throw new IllegalArgumentException(s"Cannot set DateVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: DateVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: DateVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0 } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0 }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: DateVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: DateVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0 }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

object DateVector {

  /** The day `d` is stored as, or an error naming it when it is past the
    * days an INT counts, about 5.8 million years either side of 1970. Every
    * date that enters the engine comes through here, from text, a CAST or a
    * file: `toEpochDay.toInt` wrapped one past them round to another date
    * (plans/robustness/25). */
  def epochDay(d: java.time.LocalDate): Int = {
    val day = d.toEpochDay
    if (day < Int.MinValue || day > Int.MaxValue) throw new IllegalArgumentException(
      s"$d is past the range of a DATE, about 5.8 million years either side of 1970")
    day.toInt
  }
}

/** Timestamp stored as microseconds since the Unix epoch (UTC). */
final class TimestampVector(val values: Array[Long], val nulls: util.BitSet, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.TimestampType
  def isNull(row: Int): Boolean = nulls.get(row)
  def setNull(row: Int): Unit = { nulls.set(row); values(row) = 0L }
  def set(row: Int, microsSinceEpoch: Long): Unit = { nulls.clear(row); values(row) = microsSinceEpoch }
  def get(row: Int): Long = values(row)
  def getBoxed(row: Int): Any =
    if (isNull(row)) null
    else java.time.Instant.ofEpochSecond(values(row) / 1000000L, (values(row) % 1000000L) * 1000L)
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case i: java.time.Instant => set(row, TimestampVector.epochMicros(i))
    case l: Long => set(row, l)
    case s: String =>
      try set(row, TimestampVector.epochMicros(DateTimeText.timestamp(s, spaceSeparator = false)))
      catch { case DateTimeText.NotATime => throw new IllegalArgumentException(s"'$s' is no TIMESTAMP") }
    case other => throw new IllegalArgumentException(s"Cannot set TimestampVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: TimestampVector =>
      if (isNull(srcRow)) d.setNull(dstRow) else d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: TimestampVector =>
      val sv = s.values
      val sn = s.nulls
      var i = from
      var d = at
      if (sn.isEmpty && nulls.isEmpty) {
        // Neither side has a NULL: a row of the selection is its value, and
        // only a negative index makes one.
        while (i < until) {
          val r = sel(i)
          if (r < 0) { nulls.set(d); values(d) = 0L } else values(d) = sv(r)
          i += 1
          d += 1
        }
      } else while (i < until) {
        val r = sel(i)
        if (r < 0 || sn.get(r)) { nulls.set(d); values(d) = 0L }
        else { nulls.clear(d); values(d) = sv(r) }
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: TimestampVector =>
      System.arraycopy(s.values, from, values, at, until - from)
      ColumnVector.copyNulls(s.nulls, from, until, nulls, at)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: TimestampVector =>
          val r = e & mask
          if (s.nulls.get(r)) { nulls.set(d); values(d) = 0L }
          else { nulls.clear(d); values(d) = s.values(r) }
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

object TimestampVector {

  /** The microsecond `i` is stored as, toward the past, or an error naming
    * it when it is past the microseconds a BIGINT counts, about 292,000
    * years either side of 1970. Every timestamp that enters the engine comes
    * through here: `getEpochSecond * 1000000L` wrapped one past them round to
    * another instant (plans/robustness/25). */
  def epochMicros(i: java.time.Instant): Long = {
    val seconds = i.getEpochSecond
    val micros = i.getNano / 1000
    try {
      // Before 1970 a fraction's second is borrowed, so the product stays in
      // range down to the earliest microsecond there is.
      if (seconds < 0 && micros > 0) Math.addExact(Math.multiplyExact(seconds + 1, 1000000L), micros - 1000000L)
      else Math.addExact(Math.multiplyExact(seconds, 1000000L), micros.toLong)
    } catch {
      case _: ArithmeticException => throw new IllegalArgumentException(
        s"$i is past the range of a TIMESTAMP, about 292,000 years either side of 1970")
    }
  }
}

final class DecimalVector(val values: Array[java.math.BigDecimal], val precision: Int, val scale: Int, val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.DecimalType(precision, scale)
  def isNull(row: Int): Boolean = values(row) == null
  def setNull(row: Int): Unit = { values(row) = null }
  def set(row: Int, v: java.math.BigDecimal): Unit = { values(row) = v }
  def get(row: Int): java.math.BigDecimal = values(row)
  def getBoxed(row: Int): Any = values(row)
  def setBoxed(row: Int, value: Any): Unit = value match {
    case null => setNull(row)
    case bd: java.math.BigDecimal => set(row, bd)
    case s: String => set(row, new java.math.BigDecimal(s))
    case n: Number => set(row, java.math.BigDecimal.valueOf(n.doubleValue))
    case other => throw new IllegalArgumentException(s"Cannot set DecimalVector from ${other.getClass.getName}")
  }
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst match {
    case d: DecimalVector => d.set(dstRow, values(srcRow))
    case other => other.setBoxed(dstRow, getBoxed(srcRow))
  }
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = src match {
    case s: DecimalVector =>
      val sv = s.values
      var i = from
      var d = at
      while (i < until) {
        val r = sel(i)
        values(d) = if (r < 0) null else sv(r)
        i += 1
        d += 1
      }
    case _ => ColumnVector.gatherCells(src, this, sel, from, until, at)
  }
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = src match {
    case s: DecimalVector => System.arraycopy(s.values, from, values, at, until - from)
    case _ => ColumnVector.copyCells(src, this, from, until, at)
  }
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = {
    val mask = (1 << shift) - 1
    var i = from
    var d = at
    while (i < until) {
      val e = sel(i)
      chunks(e >>> shift) match {
        case s: DecimalVector => values(d) = s.values(e & mask)
        case other => other.copyTo(e & mask, this, d)
      }
      i += 1
      d += 1
    }
  }
}

/** Column with no data (all nulls). Used for the NULL literal type. */
final class NullVectorImpl(val capacity: Int) extends ColumnVector {
  def dataType: DataType = DataType.NullType
  def isNull(row: Int): Boolean = true
  def setNull(row: Int): Unit = ()
  def getBoxed(row: Int): Any = null
  def setBoxed(row: Int, value: Any): Unit = ()
  def copyTo(srcRow: Int, dst: ColumnVector, dstRow: Int): Unit = dst.setNull(dstRow)
  def gather(src: ColumnVector, sel: Array[Int], from: Int, until: Int, at: Int): Unit = ()
  def copyRange(src: ColumnVector, from: Int, until: Int, at: Int): Unit = ()
  def gatherChunks(chunks: Array[ColumnVector], shift: Int, sel: Array[Int], from: Int, until: Int, at: Int): Unit = ()
}
