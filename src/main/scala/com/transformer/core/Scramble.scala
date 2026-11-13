package com.transformer.core

/** The same rows in another physical form: what `--config=scramble` hands
  * every operator in place of its input, and what the fuzzers' scrambled
  * layout is made of (plans/testing/27, W1).
  *
  * A vector's NULL rows hold anything in their value slots, and its arrays
  * may run past its batch's rows, holding anything there, NULL bits too
  * (docs/architecture.md §2, decisions 2 (a) and 3 (a) of
  * plans/testing/27). A copy made here holds the batch's rows as they are,
  * and in every slot the rows leave free a value chosen to break a reader
  * that reads one: at each NULL row of a vector whose NULLs are bits, a
  * value at its type's edge (`Int.MinValue`, `Int.MaxValue`, `0x5A5A5A5A`,
  * -1 and their 64-bit forms; NaN, an infinity, `-1e308` and the smallest
  * positive value; `true`), and [[Tail]] slots past the rows of the same, or
  * for a vector of objects a string, bytes or a decimal that no column of
  * its type holds. With `staleBits`, every slot past the rows is NULL too,
  * so a NULL bitset is never empty and a column with no NULL row takes the
  * paths for one with some.
  *
  * The copy is a copy: a vector may be shared with the batch an operator
  * read (`ColRefExpr.evalVec`, the aliasing contract), so nothing here
  * writes into one it is given. */
object Scramble {

  /** Whether every operator's input is scrambled: `-Dtransformer.scramble=true`
    * ([[Settings.Scramble]], `--config=scramble`). Read once per JVM. */
  val enabled: Boolean = Settings.Scramble.get

  /** The slots past a batch's rows each vector of a copy holds. */
  val Tail: Int = 3

  /** What reads a plan's root: the query's consumer, a writer or a reader of
    * its rows, named as [[readers]] names it. */
  val Consumer: String = "the query's consumer"

  private val read = new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.LongAdder]()

  /** One scrambled batch handed to `reader`, an operator's class name or
    * [[Consumer]]. */
  def handed(reader: String): Unit = read.computeIfAbsent(reader, _ => new java.util.concurrent.atomic.LongAdder).increment()

  /** The scrambled batches each reader was handed in this JVM: the guard
    * that every operator class reads them (`sql/exec:scramble_test`). */
  def readers(): Map[String, Long] = {
    val out = Map.newBuilder[String, Long]
    read.forEach((k, v) => out += k -> v.sum)
    out.result()
  }

  /** The values under a NULL bit and past the rows, a type's edges first. */
  private val Ints: Array[Int] = Array(Int.MinValue, Int.MaxValue, 0x5A5A5A5A, -1)
  private val Longs: Array[Long] = Array(Long.MinValue, Long.MaxValue, 0x5A5A5A5A5A5A5A5AL, -1L)
  private val Floats: Array[Float] = Array(Float.NaN, Float.PositiveInfinity, -Float.MaxValue, Float.MinPositiveValue)
  private val Doubles: Array[Double] = Array(Double.NaN, Double.PositiveInfinity, -1e308, Double.MinPositiveValue)
  private val Strings: Array[String] = Array(0.toChar.toString + "scrambled", "", 0xffff.toChar.toString, "x" * 40)
  private val Bytes: Array[Array[Byte]] = Array(Array[Byte](0x5A), Array.empty[Byte], Array[Byte](-1, -1))
  private val Decimals: Array[java.math.BigDecimal] =
    Array(new java.math.BigDecimal("-9.99E+40"), new java.math.BigDecimal("1E-40"))

  /** `batch`'s rows in a copy whose free slots hold [[Scramble]]'s values,
    * every vector [[Tail]] slots longer than its rows; with `staleBits`,
    * NULL past the rows. */
  def copy(batch: ColumnarBatch, staleBits: Boolean): ColumnarBatch = {
    val n = batch.numRows
    val columns = new Array[ColumnVector](batch.columns.length)
    var c = 0
    while (c < columns.length) {
      columns(c) = vector(batch.columns(c), n, staleBits, c)
      c += 1
    }
    if (columns.isEmpty) batch
    else ColumnarBatch.fromColumns(batch.schema, columns, n)
  }

  /** `v`'s first `n` rows in a vector of its class and [[Tail]] slots more,
    * its free slots scrambled; `salt` moves which value a slot holds, so two
    * columns of one batch hold different ones. */
  def vector(v: ColumnVector, n: Int, staleBits: Boolean, salt: Int = 0): ColumnVector = {
    val cap = n + Tail
    def free(nulls: java.util.BitSet)(put: Int => Unit): Unit = {
      var r = 0
      while (r < cap) {
        if (r >= n || nulls.get(r)) put(r)
        r += 1
      }
      if (staleBits) nulls.set(n, cap)
    }
    def at(r: Int, size: Int): Int = (r + salt) % size
    v match {
      case s: IntVector =>
        val out = new IntVector(new Array[Int](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Ints(at(r, Ints.length)))
        out
      case s: LongVector =>
        val out = new LongVector(new Array[Long](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Longs(at(r, Longs.length)))
        out
      case s: FloatVector =>
        val out = new FloatVector(new Array[Float](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Floats(at(r, Floats.length)))
        out
      case s: DoubleVector =>
        val out = new DoubleVector(new Array[Double](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Doubles(at(r, Doubles.length)))
        out
      case s: BooleanVector =>
        val out = new BooleanVector(new Array[Boolean](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = true)
        out
      case s: DateVector =>
        val out = new DateVector(new Array[Int](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Ints(at(r, Ints.length)))
        out
      case s: TimestampVector =>
        val out = new TimestampVector(new Array[Long](cap), new java.util.BitSet(cap), cap)
        out.copyRange(s, 0, n, 0)
        free(out.nulls)(r => out.values(r) = Longs(at(r, Longs.length)))
        out
      case s: StringVector =>
        val out = new StringVector(new Array[String](cap), cap)
        out.copyRange(s, 0, n, 0)
        var r = n
        while (r < cap) { out.values(r) = Strings(at(r, Strings.length)); r += 1 }
        out
      case s: BinaryVector =>
        val out = new BinaryVector(new Array[Array[Byte]](cap), cap)
        out.copyRange(s, 0, n, 0)
        var r = n
        while (r < cap) { out.values(r) = Bytes(at(r, Bytes.length)).clone(); r += 1 }
        out
      case s: DecimalVector =>
        val out = new DecimalVector(new Array[java.math.BigDecimal](cap), s.precision, s.scale, cap)
        out.copyRange(s, 0, n, 0)
        var r = n
        while (r < cap) { out.values(r) = Decimals(at(r, Decimals.length)); r += 1 }
        out
      case _: NullVectorImpl => new NullVectorImpl(cap)
    }
  }
}
