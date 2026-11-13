package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.core.metrics.MetricsNode
import com.transformer.sql.plan._
import org.junit.Assert._
import org.junit.{After, Test}

import scala.collection.mutable
import scala.util.Random

/** Grace-hash-join parity: grace hash join must produce the same row
  * multiset as the in-memory hash join under inner / LEFT outer / RIGHT
  * outer / FULL outer for both equi-key types (single-Long fast path +
  * codec multi-key path).
  *
  * We force grace hash via `opts.spillEnabled = true`. Because grace hash
  * always processes buckets sequentially (even on tiny inputs in this
  * test) the output row order will differ from the non-spill path — we
  * compare row multisets, never positional equality. */
class HashJoinSpillTest {

  // This JVM's spill directory is read once (`Spill.baseDir`, under
  // java.io.tmpdir, which Bazel sets to the target's own TEST_TMPDIR), so a
  // test cannot move it. Every operator that spills closes its directory once
  // nothing reads it, so each test leaves none (plans/testing/17).
  @After def leavesNoSpillDirectory(): Unit =
    assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)

  // ---- helpers -------------------------------------------------------------

  private def drainRows(it: Iterator[ColumnarBatch], schema: Schema): Vector[Vector[Any]] = {
    val buf = mutable.ArrayBuffer.empty[Vector[Any]]
    while (it.hasNext) {
      val b = it.next()
      var r = 0
      while (r < b.numRows) {
        val arr = new Array[Any](schema.length)
        var c = 0
        while (c < schema.length) {
          arr(c) = if (b.column(c).isNull(r)) null else b.column(c).getBoxed(r)
          c += 1
        }
        buf += arr.toVector
        r += 1
      }
    }
    buf.toVector
  }

  private def multiset(v: Vector[Vector[Any]]): Map[Vector[Any], Int] =
    v.groupBy(identity).view.mapValues(_.size).toMap

  /** Drain while asserting every emitted batch carries `expected`'s field
    * names — guards against a spilled `_cN` positional schema leaking to the
    * parent instead of the operator's logical output schema. */
  private def drainAssertingSchema(
      it: Iterator[ColumnarBatch], expected: Schema): Vector[Vector[Any]] = {
    val buf = mutable.ArrayBuffer.empty[Vector[Any]]
    while (it.hasNext) {
      val b = it.next()
      assertEquals("emitted batch must carry the logical output schema, not spilled _cN names",
        expected.fields.map(_.name), b.schema.fields.map(_.name))
      var r = 0
      while (r < b.numRows) {
        val arr = new Array[Any](expected.length)
        var c = 0
        while (c < expected.length) {
          arr(c) = if (b.column(c).isNull(r)) null else b.column(c).getBoxed(r)
          c += 1
        }
        buf += arr.toVector
        r += 1
      }
    }
    buf.toVector
  }

  private def spillyOpts(): ExecutionOptions =
    ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L))

  /** Plan that emits a fixed schema and a single Iterator of pre-built rows
    * partitioned across N partitions. */
  private final class InMemoryPlan(
      schema: Schema, partitions: Vector[Vector[Array[Any]]]) extends PhysicalPlan {
    def outputSchema: Schema = schema
    def numPartitions: Int = partitions.length
    def execute(p: Int): Iterator[ColumnarBatch] = {
      val rows = partitions(p)
      if (rows.isEmpty) return Iterator.empty
      val cap = math.min(ColumnarBatch.DefaultCapacity, rows.length)
      rows.grouped(cap).map { group =>
        val b = new ColumnarBatch(schema, math.max(1, group.length))
        var r = 0
        while (r < group.length) {
          val row = group(r)
          var c = 0
          while (c < schema.length) {
            if (row(c) == null) b.column(c).setNull(r)
            else b.column(c).setBoxed(r, row(c))
            c += 1
          }
          r += 1
        }
        b.setNumRows(group.length)
        b
      }
    }
  }

  private def runJoin(
      leftPlan: PhysicalPlan,
      rightPlan: PhysicalPlan,
      leftKeys: Seq[Expr],
      rightKeys: Seq[Expr],
      kind: JoinKind,
      opts: ExecutionOptions): Vector[Vector[Any]] = {
    val j = HashJoinExec(leftPlan, rightPlan, leftKeys, rightKeys, None, kind,
                        buildRight = true, opts = opts)
    val out = (0 until j.numPartitions).iterator.flatMap(j.execute)
    drainRows(out, j.outputSchema)
  }

  // ---- Long-key fast path --------------------------------------------------

  private def longKeyPlans(
      lefts: Seq[(Int, Long)], rights: Seq[(Int, Long)]
  ): (PhysicalPlan, PhysicalPlan, Expr, Expr) = {
    val leftSchema = Schema(Vector(Field("k", DataType.IntType), Field("lv", DataType.LongType)))
    val rightSchema = Schema(Vector(Field("k", DataType.IntType), Field("rv", DataType.LongType)))
    def toBatch(rows: Seq[(Int, Long)]) =
      rows.map(t => Array[Any](java.lang.Integer.valueOf(t._1), java.lang.Long.valueOf(t._2))).toVector
    val leftPlan = new InMemoryPlan(leftSchema, Vector(toBatch(lefts)))
    val rightPlan = new InMemoryPlan(rightSchema, Vector(toBatch(rights)))
    val lk = ColRefExpr(0, "k", DataType.IntType)
    val rk = ColRefExpr(0, "k", DataType.IntType)
    (leftPlan, rightPlan, lk, rk)
  }

  @Test def innerJoinLongKeyParity(): Unit = {
    val rng = new Random(42L)
    val lefts = (0 until 500).map(_ => (rng.nextInt(30), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 200).map(_ => (rng.nextInt(30), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  @Test def leftOuterJoinLongKeyParity(): Unit = {
    val rng = new Random(11L)
    val lefts = (0 until 200).map(_ => (rng.nextInt(50), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 50).map(_ => (rng.nextInt(30), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Left, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Left, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  @Test def rightOuterJoinLongKeyParity(): Unit = {
    val rng = new Random(13L)
    val lefts = (0 until 50).map(_ => (rng.nextInt(30), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 200).map(_ => (rng.nextInt(50), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Right, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Right, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  @Test def fullOuterJoinLongKeyParity(): Unit = {
    val rng = new Random(17L)
    val lefts = (0 until 150).map(_ => (rng.nextInt(40), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 150).map(_ => (rng.nextInt(40), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Full, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Full, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  /** A grace join answers as the join in memory at any count of buckets
    * (`ExecutionOptions.spillBuckets`, plans/testing/21): one, two, three,
    * the default 16 and 64, every kind, its metrics naming the count; the
    * count is 16 in every other test, and a count below one is refused. */
  @Test def everyBucketCountAnswersAsTheJoinInMemory(): Unit = {
    val rng = new Random(21L)
    val lefts = (0 until 300).map(_ => (rng.nextInt(40), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 200).map(_ => (rng.nextInt(50), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    for (kind <- Seq(JoinKind.Inner, JoinKind.Left, JoinKind.Right, JoinKind.Full)) {
      val expected = multiset(runJoin(l, r, Seq(lk), Seq(rk), kind, ExecutionOptions.Default))
      for (k <- Seq(1, 2, 3, 16, 64)) {
        val node = new MetricsNode(0, "HashJoinExec", 0, HashJoinExec.IdxCounterNames)
        val j = HashJoinExec(l, r, Seq(lk), Seq(rk), None, kind, buildRight = true,
          opts = spillyOpts().copy(spillBuckets = k), metricsNode = node)
        val got = drainRows((0 until j.numPartitions).iterator.flatMap(j.execute), j.outputSchema)
        assertEquals(s"$kind at $k buckets", expected, multiset(got))
        assertEquals(s"$kind at $k buckets: the count", k.toLong, node.snapshot().counter("bucketCount"))
      }
    }
    val e = assertThrows(classOf[IllegalArgumentException], () => { val _ = spillyOpts().copy(spillBuckets = 0) })
    assertEquals("requirement failed: a spilling join or window routes its rows to 1 bucket or more, not 0", e.getMessage)
  }

  // ---- NULL key handling ---------------------------------------------------

  @Test def nullKeysNeverMatchUnderSpill(): Unit = {
    val leftSchema = Schema(Vector(Field("k", DataType.IntType), Field("lv", DataType.LongType)))
    val rightSchema = Schema(Vector(Field("k", DataType.IntType), Field("rv", DataType.LongType)))
    val lefts: Vector[Array[Any]] = Vector(
      Array(java.lang.Integer.valueOf(1), java.lang.Long.valueOf(10)),
      Array(null,                          java.lang.Long.valueOf(20)),
      Array(java.lang.Integer.valueOf(2), java.lang.Long.valueOf(30)))
    val rights: Vector[Array[Any]] = Vector(
      Array(java.lang.Integer.valueOf(1), java.lang.Long.valueOf(100)),
      Array(null,                          java.lang.Long.valueOf(200)),
      Array(java.lang.Integer.valueOf(3), java.lang.Long.valueOf(300)))
    val l = new InMemoryPlan(leftSchema, Vector(lefts))
    val r = new InMemoryPlan(rightSchema, Vector(rights))
    val lk = ColRefExpr(0, "k", DataType.IntType)
    val rk = ColRefExpr(0, "k", DataType.IntType)

    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Full, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Full, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  // ---- Codec path (multi-key, variable-width) ------------------------------

  @Test def innerJoinCodecMultiKeyParity(): Unit = {
    val leftSchema = Schema(Vector(
      Field("a", DataType.StringType),
      Field("b", DataType.IntType),
      Field("lv", DataType.LongType)))
    val rightSchema = Schema(Vector(
      Field("a", DataType.StringType),
      Field("b", DataType.IntType),
      Field("rv", DataType.LongType)))
    val rng = new Random(99L)
    val lefts = (0 until 300).map(_ =>
      Array[Any](s"a${rng.nextInt(20)}",
                 java.lang.Integer.valueOf(rng.nextInt(10)),
                 java.lang.Long.valueOf(rng.nextLong() & 0xFFFFL))).toVector
    val rights = (0 until 200).map(_ =>
      Array[Any](s"a${rng.nextInt(20)}",
                 java.lang.Integer.valueOf(rng.nextInt(10)),
                 java.lang.Long.valueOf(rng.nextLong() & 0xFFFFL))).toVector
    val l = new InMemoryPlan(leftSchema, Vector(lefts))
    val r = new InMemoryPlan(rightSchema, Vector(rights))
    val la = ColRefExpr(0, "a", DataType.StringType)
    val lb = ColRefExpr(1, "b", DataType.IntType)
    val ra = ColRefExpr(0, "a", DataType.StringType)
    val rb = ColRefExpr(1, "b", DataType.IntType)
    val expected = runJoin(l, r, Seq(la, lb), Seq(ra, rb), JoinKind.Inner, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(la, lb), Seq(ra, rb), JoinKind.Inner, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  /** Grace hash routes both sides to buckets by a per-cell hash, and for a
    * byte array that was its identity `hashCode`: equal keys from the two
    * sides landed in different buckets, so the spilled join lost matches the
    * in-memory join found. Byte arrays are compared as hex text here, since
    * spill reads every row back as a fresh array. */
  @Test def innerJoinBinaryKeyParity(): Unit = {
    val leftSchema = Schema(Vector(Field("k", DataType.BinaryType), Field("lv", DataType.LongType)))
    val rightSchema = Schema(Vector(Field("k", DataType.BinaryType), Field("rv", DataType.LongType)))
    val rng = new Random(23L)
    def key(i: Int): Array[Byte] = Array[Byte](i.toByte, (i * 7).toByte)
    val lefts = (0 until 300).map(i =>
      Array[Any](key(rng.nextInt(25)), java.lang.Long.valueOf(i.toLong))).toVector
    val rights = (0 until 100).map(i =>
      Array[Any](key(rng.nextInt(25)), java.lang.Long.valueOf(i.toLong))).toVector
    val l = new InMemoryPlan(leftSchema, Vector(lefts))
    val r = new InMemoryPlan(rightSchema, Vector(rights))
    val lk = ColRefExpr(0, "k", DataType.BinaryType)
    val rk = ColRefExpr(0, "k", DataType.BinaryType)
    def hexRows(rows: Vector[Vector[Any]]): Vector[Vector[Any]] = rows.map(_.map {
      case a: Array[Byte] => a.map(b => f"${b & 0xff}%02x").mkString
      case other => other
    })
    val expected = hexRows(runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, ExecutionOptions.Default))
    val actual = hexRows(runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, spillyOpts()))
    assertTrue("expected matches", expected.nonEmpty)
    assertEquals(multiset(expected), multiset(actual))
  }

  // ---- Edge cases ----------------------------------------------------------

  @Test def emptyLeftSideUnderSpill(): Unit = {
    val (l, r, lk, rk) = longKeyPlans(Seq.empty, Seq((1, 100L)))
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Inner, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
  }

  @Test def emptyRightSideUnderSpillLeftOuterPreservesLeft(): Unit = {
    val (l, r, lk, rk) = longKeyPlans(
      Seq((1, 10L), (2, 20L), (3, 30L)), Seq.empty)
    val expected = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Left, ExecutionOptions.Default)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Left, spillyOpts())
    assertEquals(multiset(expected), multiset(actual))
    assertEquals(3, actual.length)
  }

  @Test def bothEmptyUnderSpillProducesEmpty(): Unit = {
    val (l, r, lk, rk) = longKeyPlans(Seq.empty, Seq.empty)
    val actual = runJoin(l, r, Seq(lk), Seq(rk), JoinKind.Full, spillyOpts())
    assertEquals(Vector.empty[Vector[Any]], actual)
  }

  // ---- Sub-plan 2: spill + metrics composition ------------------------------

  /** Grace hash + metrics: the operator's MetricsNode must report non-zero
    * bucket / spill-byte counters. */
  @Test def graceHashAndMetricsComposeReportingNonZeroBucketCounters(): Unit = {
    val rng = new Random(99L)
    val lefts = (0 until 500).map(_ => (rng.nextInt(50), rng.nextLong() & 0xFFFFL))
    val rights = (0 until 500).map(_ => (rng.nextInt(50), rng.nextLong() & 0xFFFFL))
    val (l, r, lk, rk) = longKeyPlans(lefts, rights)
    val node = new MetricsNode(0, "HashJoinExec", 0, HashJoinExec.IdxCounterNames)
    val j = HashJoinExec(l, r, Seq(lk), Seq(rk), None, JoinKind.Inner,
      buildRight = true, opts = spillyOpts(), metricsNode = node)
    val out = (0 until j.numPartitions).iterator.flatMap(j.execute)
    while (out.hasNext) out.next()
    val snap = node.snapshot()
    assertTrue(s"bucketCount must be > 0, got ${snap.counter("bucketCount")}",
      snap.counter("bucketCount") > 0L)
    assertTrue(s"bytesSpilledBuild must be > 0, got ${snap.counter("bytesSpilledBuild")}",
      snap.counter("bytesSpilledBuild") > 0L)
    assertTrue(s"bytesSpilledProbe must be > 0, got ${snap.counter("bytesSpilledProbe")}",
      snap.counter("bytesSpilledProbe") > 0L)
    assertTrue(s"buildSideRows must be > 0, got ${snap.counter("buildSideRows")}",
      snap.counter("buildSideRows") > 0L)
    assertTrue(s"probeSideRows must be > 0, got ${snap.counter("probeSideRows")}",
      snap.counter("probeSideRows") > 0L)
  }

  // ---- Regression: spill of a join-DERIVED (duplicate-named) input ----------
  //
  // `a JOIN b ON a.k=b.k` over two relations that share column names yields a
  // schema with duplicate field names `[k, v, k, v]`. Routing that through a
  // parent join's grace-hash spill used to write a parquet file with two
  // columns named `k` (and two named `v`); on read-back the second of each
  // pair resolved to a null page and the engine NPE'd in ParquetReader. The
  // fix writes spill files with positional names. These reproduce the exact
  // scenario from plans/bugfixes/01 — once on the probe side (the captured
  // stack trace), once on the build side.

  /** `a(k,v) JOIN b(k,v) ON a.k=b.k`, output schema `[k, v, k, v]`. */
  private def dupNamedInnerJoin(): HashJoinExec = {
    val kv = Schema(Vector(Field("k", DataType.IntType), Field("v", DataType.LongType)))
    def rows(pairs: Seq[(Int, Long)]): Vector[Array[Any]] =
      pairs.map(t => Array[Any](java.lang.Integer.valueOf(t._1), java.lang.Long.valueOf(t._2))).toVector
    val a = new InMemoryPlan(kv, Vector(rows(Seq((1, 10L), (2, 20L), (1, 11L), (3, 30L)))))
    val b = new InMemoryPlan(kv, Vector(rows(Seq((1, 100L), (2, 200L), (1, 101L)))))
    HashJoinExec(a, b, Seq(ColRefExpr(0, "k", DataType.IntType)),
      Seq(ColRefExpr(0, "k", DataType.IntType)), None, JoinKind.Inner,
      buildRight = true, opts = ExecutionOptions.Default)
  }

  /** Outer relation `c(k, w)` joined against the duplicate-named inner join. */
  private def cPlan(): InMemoryPlan = {
    val cSchema = Schema(Vector(Field("k", DataType.IntType), Field("w", DataType.LongType)))
    val rows = Vector(
      Array[Any](java.lang.Integer.valueOf(1), java.lang.Long.valueOf(7L)),
      Array[Any](java.lang.Integer.valueOf(2), java.lang.Long.valueOf(8L)),
      Array[Any](java.lang.Integer.valueOf(3), java.lang.Long.valueOf(9L)))
    new InMemoryPlan(cSchema, Vector(rows))
  }

  @Test def probeInputJoinDerivedDuplicateSchemaUnderSpill(): Unit = {
    // Outer join's PROBE side (left) is the duplicate-named inner join — this
    // is the path in the captured NPE (probeBucket → ParquetReader). Join on
    // the inner's second `k` column (index 2, i.e. b.k).
    def outer(opts: ExecutionOptions): HashJoinExec =
      HashJoinExec(dupNamedInnerJoin(), cPlan(),
        Seq(ColRefExpr(2, "k", DataType.IntType)),
        Seq(ColRefExpr(0, "k", DataType.IntType)),
        None, JoinKind.Inner, buildRight = true, opts = opts)
    val expectedPlan = outer(ExecutionOptions.Default)
    val expected = drainRows(
      (0 until expectedPlan.numPartitions).iterator.flatMap(expectedPlan.execute),
      expectedPlan.outputSchema)
    val actualPlan = outer(spillyOpts())
    val actual = drainAssertingSchema(
      (0 until actualPlan.numPartitions).iterator.flatMap(actualPlan.execute),
      actualPlan.outputSchema)
    assertTrue("expected at least one joined row", expected.nonEmpty)
    assertEquals(multiset(expected), multiset(actual))
  }

  @Test def buildInputJoinDerivedDuplicateSchemaUnderSpill(): Unit = {
    // Outer join's BUILD side (right) is the duplicate-named inner join — this
    // exercises loadBuildFromBucket's read-back of a positional spill file.
    def outer(opts: ExecutionOptions): HashJoinExec =
      HashJoinExec(cPlan(), dupNamedInnerJoin(),
        Seq(ColRefExpr(0, "k", DataType.IntType)),
        Seq(ColRefExpr(0, "k", DataType.IntType)),
        None, JoinKind.Inner, buildRight = true, opts = opts)
    val expectedPlan = outer(ExecutionOptions.Default)
    val expected = drainRows(
      (0 until expectedPlan.numPartitions).iterator.flatMap(expectedPlan.execute),
      expectedPlan.outputSchema)
    val actualPlan = outer(spillyOpts())
    val actual = drainAssertingSchema(
      (0 until actualPlan.numPartitions).iterator.flatMap(actualPlan.execute),
      actualPlan.outputSchema)
    assertTrue("expected at least one joined row", expected.nonEmpty)
    assertEquals(multiset(expected), multiset(actual))
  }
}
