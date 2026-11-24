package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.sql.plan._
import org.junit.Assert._
import org.junit.Assume.assumeFalse
import org.junit.Test

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.util.Random

/** Direct [[ExchangeExec]] coverage. The exchange's job is to hash-partition
  * its input into K key-disjoint shards; tests assert the three things every
  * downstream operator relies on:
  *
  *   1. **Permutation** — total rows in equals total rows out (no drops,
  *      no duplicates). The exchange must not lose or invent rows.
  *   2. **Co-location** — every row with the same key value lands in the
  *      same shard, across child-partition boundaries and across repeated
  *      `execute(s)` calls.
  *   3. **NULL routing** — NULL-key rows route deterministically to the
  *      bucket selected by the configured [[HashPartitioner.NullPolicy]],
  *      and only to that bucket.
  *
  * No correctness claim is made about the specific shard *number* a key
  * lands in — that's an implementation detail of [[HashPartitioner]]'s
  * pinned hash. Tests assert the equivalence-class structure instead.
  */
class ExchangeExecTest {

  // ---- Single-column Int key ------------------------------------------------

  private val intSchema = Schema(Vector(
    Field("k", DataType.IntType),
    Field("v", DataType.IntType)))
  private val intKey: Expr = ColRefExpr(0, "k", DataType.IntType)

  @Test def passesThroughRowsAsAPermutation(): Unit = {
    val parts = Vector(
      Vector(row(1, 100), row(2, 200), row(3, 300)),
      Vector(row(4, 400), row(5, 500), row(6, 600)))
    val out = runExchange(parts, intSchema, Seq(intKey), numShards = 4)
    assertPermutationOf("permutation", parts, out.flatten)
  }

  @Test def collocatesEqualKeysInOneShard(): Unit = {
    // Repeat 7 distinct keys many times across input partitions; each key
    // must end up in exactly one shard.
    val rnd = new Random(42L)
    val keys = Vector(11, 22, 33, 44, 55, 66, 77)
    val perPart = 200
    val parts = Vector.tabulate(4) { _ =>
      Vector.tabulate(perPart) { _ =>
        val k = keys(rnd.nextInt(keys.length))
        row(k, rnd.nextInt(1_000))
      }
    }
    val shards = runExchange(parts, intSchema, Seq(intKey), numShards = 8)
    assertPermutationOf("collocate Int", parts, shards.flatten)
    assertKeyCollocated("collocate Int", shards, keyExtractor = _(0))

    // Floats `=` calls equal reach one shard whatever their bits: a zero of
    // each sign, and NaN under three payloads (plans/testing/29, W5). At each
    // count of shards, two keys a partitioner hashed by their bits would part
    // in all but one shard in that many.
    val doubles = Vector[Any](0.0, -0.0, Double.NaN, java.lang.Double.longBitsToDouble(0x7ff8000000000001L),
      java.lang.Double.longBitsToDouble(0xfff8000000000000L), 1.0, Double.PositiveInfinity)
    val floats = Vector[Any](0.0f, -0.0f, Float.NaN, java.lang.Float.intBitsToFloat(0x7fc00001),
      java.lang.Float.intBitsToFloat(0xffc00000), 2.5f)
    for ((t, values) <- Seq(DataType.DoubleType -> doubles, DataType.FloatType -> floats); k <- Seq(3, 5, 8, 12)) {
      val schema = Schema(Vector(Field("k", t), Field("v", DataType.IntType)))
      val floatParts = Vector.tabulate(3)(p => Vector.tabulate(values.length * 2)(i => row(values((i + p) % values.length), i)))
      val floatShards = runExchange(floatParts, schema, Seq(ColRefExpr(0, "k", t)), numShards = k)
      assertEquals(s"$t over $k shards: rows", floatParts.map(_.length).sum, floatShards.map(_.length).sum)
      assertKeyCollocated(s"$t over $k shards", floatShards, keyExtractor = r => equalityClass(r(0)))
    }
  }

  /** The class `=` puts a float in: every NaN one, both zeros one. */
  private def equalityClass(v: Any): Any = v match {
    case d: java.lang.Double => if (d.isNaN) "NaN" else if (d == 0.0) 0.0 else d
    case f: java.lang.Float => if (f.isNaN) "NaN" else if (f == 0.0f) 0.0f else f
    case other => other
  }

  /** A count of shards that is no power of two, as twice six cores makes by
    * default (plans/testing/21, W4): three, five, six and twelve shards each
    * keep every row and collocate every key; tests used four alone. */
  @Test def aShardCountThatIsNoPowerOfTwoCollocatesEveryKey(): Unit = {
    val rnd = new Random(21L)
    val parts = Vector.tabulate(3)(_ => Vector.tabulate(300)(_ => row(rnd.nextInt(40), rnd.nextInt(1000))))
    for (k <- Seq(3, 5, 6, 12)) {
      val shards = runExchange(parts, intSchema, Seq(intKey), numShards = k)
      assertEquals(s"$k shards", k, shards.length)
      assertPermutationOf(s"$k shards", parts, shards.flatten)
      assertKeyCollocated(s"$k shards", shards, keyExtractor = _(0))
      // Under --config=hashzero every key is in one shard, by design.
      if (!KeyHash.zero) assertTrue(s"$k shards: the keys spread over more than one", shards.count(_.nonEmpty) > 1)
    }
  }

  @Test def emptyInputProducesEmptyShards(): Unit = {
    val parts = Vector.fill(3)(Vector.empty[Array[Any]])
    val shards = runExchange(parts, intSchema, Seq(intKey), numShards = 5)
    assertEquals(5, shards.length)
    assertTrue("all shards empty", shards.forall(_.isEmpty))
  }

  @Test def singleShardCollapsesAllRows(): Unit = {
    val parts = Vector(
      Vector(row(1, 1), row(2, 2)),
      Vector(row(3, 3), row(4, 4), row(5, 5)))
    val shards = runExchange(parts, intSchema, Seq(intKey), numShards = 1)
    assertEquals(1, shards.length)
    assertEquals(5, shards(0).length)
    assertPermutationOf("single shard", parts, shards.flatten)
  }

  @Test def moreShardsThanDistinctKeysLeavesSomeEmpty(): Unit = {
    // Only 3 distinct keys, K = 16. Most shards must be empty; the 3
    // populated shards must hold all rows for their key (no spread).
    val parts = Vector(
      Vector.tabulate(30)(i => row(1, i)),
      Vector.tabulate(30)(i => row(2, i)),
      Vector.tabulate(30)(i => row(3, i)))
    val shards = runExchange(parts, intSchema, Seq(intKey), numShards = 16)
    assertEquals(90, shards.flatten.length)
    val populated = shards.count(_.nonEmpty)
    assertTrue(s"expected ≤ 3 populated shards, got $populated", populated <= 3)
    assertKeyCollocated("low cardinality", shards, _(0))
  }

  // ---- Multi-column key -----------------------------------------------------

  private val pairSchema = Schema(Vector(
    Field("a", DataType.IntType),
    Field("b", DataType.IntType),
    Field("v", DataType.LongType)))
  private val aKey: Expr = ColRefExpr(0, "a", DataType.IntType)
  private val bKey: Expr = ColRefExpr(1, "b", DataType.IntType)

  @Test def multiColumnKeyCoLocates(): Unit = {
    val parts = Vector(
      Vector(row(1, 10, 1L), row(2, 20, 2L), row(1, 10, 3L)),
      Vector(row(3, 30, 4L), row(1, 10, 5L), row(2, 20, 6L)),
      Vector(row(3, 30, 7L), row(2, 20, 8L), row(1, 10, 9L)))
    val shards = runExchange(parts, pairSchema, Seq(aKey, bKey), numShards = 4)
    assertPermutationOf("multi col", parts, shards.flatten)
    // (a, b) tuple is the equivalence key.
    assertKeyCollocated("multi col", shards, r => (r(0), r(1)))
  }

  // ---- String key (ObjectArrayCodec-style routing) --------------------------

  private val strSchema = Schema(Vector(
    Field("k", DataType.StringType),
    Field("v", DataType.IntType)))
  private val strKey: Expr = ColRefExpr(0, "k", DataType.StringType)

  @Test def stringKeyCoLocates(): Unit = {
    val parts = Vector(
      Vector(row("alpha", 1), row("beta", 2), row("gamma", 3), row("alpha", 4)),
      Vector(row("delta", 5), row("alpha", 6), row("beta", 7)),
      Vector(row("gamma", 8), row("epsilon", 9), row("alpha", 10)))
    val shards = runExchange(parts, strSchema, Seq(strKey), numShards = 8)
    assertPermutationOf("string", parts, shards.flatten)
    assertKeyCollocated("string", shards, _(0))
  }

  // ---- Binary and decimal keys ---------------------------------------------
  //
  // Equality decides co-location, so a key that `=` calls equal must hash
  // equally: a byte array by its bytes, a decimal by its value whatever its
  // scale. `BigDecimal.hashCode` includes the scale, which sent 1.0 and 1.00
  // to different shards, and a sharded GROUP BY counted them as two groups.

  @Test def binaryKeysCoLocateByContent(): Unit = {
    val schema = Schema(Vector(Field("k", DataType.BinaryType), Field("v", DataType.IntType)))
    val keys = Vector(Array[Byte](1, 1), Array[Byte](2), Array[Byte](0x80.toByte), Array[Byte]())
    val parts = Vector.tabulate(3) { p =>
      Vector.tabulate(40)(i => row(keys((i + p) % keys.length).clone(), i))
    }
    val shards = runExchange(parts, schema, Seq(ColRefExpr(0, "k", DataType.BinaryType)), numShards = 8)
    assertEquals(parts.map(_.length).sum, shards.map(_.length).sum)
    assertKeyCollocated("binary", shards, r => r(0).asInstanceOf[Array[Byte]].toSeq)
  }

  @Test def decimalKeysCoLocateAcrossScales(): Unit = {
    val dt = DataType.DecimalType(20, 4)
    val schema = Schema(Vector(Field("k", dt), Field("v", DataType.IntType)))
    val spellings = Vector("1", "1.0", "1.00", "1.000", "1.0000", "2.5", "2.50", "2.5000",
      "10000000000000000001", "10000000000000000001.0").map(new java.math.BigDecimal(_))
    val parts = Vector.tabulate(3) { p =>
      Vector.tabulate(spellings.length)(i => row(spellings((i + p) % spellings.length), i))
    }
    val shards = runExchange(parts, schema, Seq(ColRefExpr(0, "k", dt)), numShards = 8)
    assertPermutationOf("decimal", parts, shards.flatten)
    assertKeyCollocated("decimal", shards, r => r(0).asInstanceOf[java.math.BigDecimal].stripTrailingZeros)
  }

  /** Grace hash join and window spill route rows to buckets with their own
    * per-cell hash. A byte array went through its identity `hashCode`, so two
    * equal keys landed in different buckets and never met. */
  @Test def spillBucketHashAgreesWithEquality(): Unit = {
    def cellHash(dt: DataType, v: Any): Int = {
      val c = ColumnVector.allocate(dt, 1)
      c.setBoxed(0, v)
      HashJoinExec.columnHashCode(c, 0)
    }
    assertEquals(cellHash(DataType.BinaryType, Array[Byte](1, 2, 3)), cellHash(DataType.BinaryType, Array[Byte](1, 2, 3)))
    val dt = DataType.DecimalType(10, 3)
    val one = cellHash(dt, new java.math.BigDecimal("1"))
    for (s <- Seq("1.0", "1.00", "1.000"))
      assertEquals(s, one, cellHash(dt, new java.math.BigDecimal(s)))
  }

  // ---- NULL routing ---------------------------------------------------------

  @Test def nullKeysRouteToLastShardUnderNullsToLast(): Unit = {
    val K = 6
    val parts = Vector(
      Vector(row(null, 1), row(1, 2), row(null, 3), row(2, 4)),
      Vector(row(3, 5), row(null, 6), row(null, 7)))
    val shards = runExchange(parts, intSchema, Seq(intKey),
      numShards = K, nullPolicy = HashPartitioner.NullsToLast)
    // All NULL-key rows must be in shard K-1; non-NULL rows must be in
    // shards [0, K-1).
    val nullRowsInLast = shards(K - 1).count(_(0) == null)
    val nullRowsElsewhere = (0 until K - 1).map(s => shards(s).count(_(0) == null)).sum
    assertEquals("NULL rows in last shard", 4, nullRowsInLast)
    assertEquals("no NULL rows outside last shard", 0, nullRowsElsewhere)
    assertPermutationOf("nulls-to-last permutation", parts, shards.flatten)
  }

  @Test def nullKeysRouteToFirstShardUnderNullsToZero(): Unit = {
    val K = 6
    val parts = Vector(
      Vector(row(null, 1), row(1, 2), row(null, 3), row(2, 4)),
      Vector(row(3, 5), row(null, 6), row(null, 7)))
    val shards = runExchange(parts, intSchema, Seq(intKey),
      numShards = K, nullPolicy = HashPartitioner.NullsToZero)
    val nullRowsInFirst = shards(0).count(_(0) == null)
    val nullRowsElsewhere = (1 until K).map(s => shards(s).count(_(0) == null)).sum
    assertEquals("NULL rows in first shard", 4, nullRowsInFirst)
    assertEquals("no NULL rows outside first shard", 0, nullRowsElsewhere)
    assertPermutationOf("nulls-to-zero permutation", parts, shards.flatten)
  }

  @Test def multiColumnNullRoutesNullsToConfiguredBucket(): Unit = {
    val K = 4
    // Rows where ONE of two key columns is NULL still count as a NULL key.
    val parts = Vector(Vector(
      row(1, 10, 1L),
      row(null, 10, 2L),    // a=NULL
      row(1, null, 3L),     // b=NULL
      row(null, null, 4L),  // both NULL
      row(2, 20, 5L)))
    val shards = runExchange(parts, pairSchema, Seq(aKey, bKey),
      numShards = K, nullPolicy = HashPartitioner.NullsToLast)
    val anyNullRows = (r: Array[Any]) => r(0) == null || r(1) == null
    val nullRowsInLast = shards(K - 1).count(anyNullRows)
    val nullRowsElsewhere = (0 until K - 1).map(s => shards(s).count(anyNullRows)).sum
    assertEquals("any-NULL rows in last shard", 3, nullRowsInLast)
    assertEquals("no any-NULL rows outside last shard", 0, nullRowsElsewhere)
  }

  // ---- Schema preservation --------------------------------------------------

  /** The exchange works a batch's shards out a key column at a time
    * (`HashPartitioner.shardsOf`); each row lands where [[RowWiseShards]], a
    * row at a time, sends it: every vector type a key can be, the floats'
    * NaN and zeros, NULLs in any key, one key and three, both NULL policies,
    * at two, three and seven shards. */
  @Test def aBatchsShardsAreTheShardsOfItsRows(): Unit = {
    val n = 300
    val rnd = new Random(5)
    def nullable[T](v: => T): Any = if (rnd.nextInt(9) == 0) null else v
    val types = Vector(DataType.IntType, DataType.LongType, DataType.FloatType, DataType.DoubleType, DataType.BooleanType,
      DataType.DateType, DataType.TimestampType, DataType.StringType, DataType.BinaryType, DataType.DecimalType(10, 2))
    def column(t: DataType): ColumnVector = {
      val v = ColumnVector.allocate(t, n)
      var r = 0
      while (r < n) {
        val x: Any = t match {
          case DataType.IntType => nullable(rnd.nextInt(7) - 3)
          case DataType.LongType => nullable(rnd.nextLong())
          case DataType.FloatType => nullable(Seq(Float.NaN, -0.0f, 0.0f, 1.5f, rnd.nextFloat())(rnd.nextInt(5)))
          case DataType.DoubleType => nullable(Seq(Double.NaN, -0.0, 0.0, 2.5, rnd.nextDouble())(rnd.nextInt(5)))
          case DataType.BooleanType => nullable(rnd.nextBoolean())
          case DataType.DateType => nullable(java.time.LocalDate.ofEpochDay(rnd.nextInt(20000).toLong))
          case DataType.TimestampType => nullable(rnd.nextLong() / 1000L)
          case DataType.StringType => nullable(s"k${rnd.nextInt(20)}")
          case DataType.BinaryType => nullable(Array[Byte](rnd.nextInt(4).toByte, 7))
          case _ => nullable(java.math.BigDecimal.valueOf(rnd.nextInt(1000).toLong, 2))
        }
        if (x == null) v.setNull(r) else v.setBoxed(r, x)
        r += 1
      }
      v
    }
    val cols = types.map(column)
    val keySets = types.indices.map(i => Array(cols(i))) ++
      Seq(Array(cols(7), cols(1), cols(3)), Array(cols(9), cols(8), cols(5)))
    for (keys <- keySets; shards <- Seq(2, 3, 7);
         policy <- Seq(HashPartitioner.NullsToLast, HashPartitioner.NullsToZero)) {
      val out = new Array[Int](n)
      val nulls = HashPartitioner.shardsOf(keys, n, shards, policy, out)
      val rowWise = (0 until n).map(r => RowWiseShards.shardOf(keys, r, shards, policy))
      assertEquals(s"${keys.map(_.dataType).mkString(",")} at $shards shards, $policy", rowWise, out.toSeq)
      assertEquals((0 until n).count(r => keys.exists(_.isNull(r))), nulls)
    }
  }

  @Test def outputSchemaMatchesChild(): Unit = {
    val plan = new InMemoryPartitionedPlan(pairSchema, Vector(Vector(row(1, 2, 3L))))
    val ex = ExchangeExec(plan, Seq(aKey), numShards = 4)
    assertEquals(pairSchema, ex.outputSchema)
    assertEquals(4, ex.numPartitions)
  }

  // ---- Lazy materialization & determinism ----------------------------------

  @Test def repeatedExecuteCallsAreDeterministicAndReproducible(): Unit = {
    // Call execute(s) twice for the same s; same rows, same order.
    // Also re-create the ExchangeExec and verify the second instance routes
    // identically (the partitioner is pinned).
    val parts = Vector(
      Vector(row(7, 1), row(13, 2), row(7, 3), row(42, 4)),
      Vector(row(13, 5), row(7, 6), row(42, 7), row(13, 8)))
    val plan = new InMemoryPartitionedPlan(intSchema, parts)
    val ex1 = ExchangeExec(plan, Seq(intKey), numShards = 4)

    val first = (0 until 4).map(s => toComparable(drainRows(ex1.execute(s), intSchema))).toVector
    val second = (0 until 4).map(s => toComparable(drainRows(ex1.execute(s), intSchema))).toVector
    assertEquals("same instance, repeated execute", first, second)

    // Independent instance over the same input — must produce same shard
    // contents. Build a fresh plan because `InMemoryPartitionedPlan` is
    // consumed by the first ExchangeExec's materialization.
    val plan2 = new InMemoryPartitionedPlan(intSchema, parts)
    val ex2 = ExchangeExec(plan2, Seq(intKey), numShards = 4)
    val third = (0 until 4).map(s => toComparable(drainRows(ex2.execute(s), intSchema))).toVector
    assertEquals("fresh instance, same routing", first, third)
  }

  /** Convert a Vector[Array[Any]] into a Vector[Vector[Any]] so equality
    * compares by structure rather than array-reference identity. */
  private def toComparable(rows: Vector[Array[Any]]): Vector[Vector[Any]] =
    rows.map(_.toVector)

  @Test def materializesOnlyOnceAcrossConcurrentShardReaders(): Unit = {
    // Many threads calling execute(s) for different s in parallel must
    // share one materialization — the lazy init holds.
    val parts = Vector.tabulate(4) { p =>
      Vector.tabulate(500)(i => row(i % 7, p * 1000 + i))
    }
    val plan = new InMemoryPartitionedPlan(intSchema, parts)
    val K = 8
    val ex = ExchangeExec(plan, Seq(intKey), numShards = K)

    val tasks: Seq[java.util.concurrent.Callable[Vector[Array[Any]]]] = (0 until K).map { s =>
      new java.util.concurrent.Callable[Vector[Array[Any]]] {
        def call(): Vector[Array[Any]] = drainRows(ex.execute(s), intSchema)
      }
    }
    val drained = Scheduler.submitAndAwaitAll(tasks).toVector
    assertEquals(K, drained.length)
    val totalIn = parts.map(_.length).sum
    val totalOut = drained.map(_.length).sum
    assertEquals("concurrent execute preserves total row count", totalIn, totalOut)
    assertKeyCollocated("concurrent execute", drained, _(0))
  }

  @Test(timeout = 20000) def materializesExactlyOnceUnderConcurrentCallers(): Unit = {
    // N >> K external threads race execute(s) on ONE exchange. The CAS claim
    // must admit exactly one materializer, so the child's execute(p) runs
    // child.numPartitions times total — never N x that — and every racer of
    // the same shard sees identical rows.
    val parts = Vector.tabulate(4) { p =>
      Vector.tabulate(250)(i => row(i % 11, p * 1000 + i))
    }
    val counting = new CountingPlan(new InMemoryPartitionedPlan(intSchema, parts))
    val K = 4
    val N = 32
    val ex = ExchangeExec(counting, Seq(intKey), numShards = K)

    val start = new CountDownLatch(1)
    val results = new Array[Vector[Vector[Any]]](N)
    val failures = new ConcurrentLinkedQueue[Throwable]
    val threads = (0 until N).map { i =>
      val t = new Thread(() => {
        try {
          start.await()
          results(i) = toComparable(drainRows(ex.execute(i % K), intSchema))
        } catch { case t: Throwable => failures.add(t) }
      })
      t.start()
      t
    }
    start.countDown()
    threads.foreach(_.join())

    assertTrue(s"racing callers failed: $failures", failures.isEmpty)
    assertEquals("child.execute(p) calls (materialize ran exactly once)",
      counting.numPartitions, counting.executeCalls.get)
    (0 until N).foreach { i =>
      assertEquals(s"caller $i disagrees with another reader of shard ${i % K}",
        results(i % K), results(i))
    }
    assertPermutationOf("racing callers reassemble the input", parts,
      (0 until K).flatMap(s => results(s)).toVector.map(_.toArray))
  }

  @Test(timeout = 20000) def materializationFailurePropagatesToEveryConcurrentCaller(): Unit = {
    // A throwing child fails the single materialize(). The winner AND every
    // latch-waiting loser must observe the child's own exception, its message
    // intact rather than behind a wrapper, and the failed materialization is
    // never retried: the failing partition executes exactly once.
    val marker = "synthetic exchange child failure"
    val child = new ThrowingPlan(intSchema, nParts = 3, failPartition = 1, marker)
    val K = 4
    val N = 32
    val ex = ExchangeExec(child, Seq(intKey), numShards = K)

    val start = new CountDownLatch(1)
    val observed = new ConcurrentLinkedQueue[Throwable]
    val unexpected = new ConcurrentLinkedQueue[String]
    val threads = (0 until N).map { i =>
      val t = new Thread(() => {
        try {
          start.await()
          ex.execute(i % K)
          unexpected.add(s"caller $i succeeded")
        } catch { case t: Throwable => observed.add(t) }
      })
      t.start()
      t
    }
    start.countDown()
    threads.foreach(_.join())

    assertTrue(s"callers unexpectedly succeeded: $unexpected", unexpected.isEmpty)
    assertEquals("every caller observed the failure", N, observed.size)
    val failure = observed.peek()
    assertEquals(marker, failure.getMessage)
    observed.forEach(t => assertSame("every caller observes the child's own failure", failure, t))
    assertEquals("failing partition executed exactly once (no retry)",
      1, child.failCalls.get)
    // A caller arriving after the failure gets the same failure.
    try {
      ex.execute(0)
      fail("expected materialization failure to persist")
    } catch {
      case t: RuntimeException => assertSame(failure, t)
    }
  }

  // ---- preMaterialize (the 02f engine pass) --------------------------------

  @Test def preMaterializePassPublishesADiamondSharedExchangeOnce(): Unit = {
    // CTE inlining shares plan subtrees, so one ExchangeExec instance can have
    // two parents. The pass must walk by identity: one materialization, both
    // parents read the published shards.
    val parts = Vector.tabulate(3) { p =>
      Vector.tabulate(40)(i => row(i % 5, p * 100 + i))
    }
    val counting = new CountingPlan(new InMemoryPartitionedPlan(intSchema, parts))
    val ex = ExchangeExec(counting, Seq(intKey), numShards = 4)
    val diamond = UnionExec(ex, ex)

    PhysicalPlanner.preMaterialize(diamond)
    assertEquals("child drained exactly once by the pass",
      counting.numPartitions, counting.executeCalls.get)

    val drained = (0 until diamond.numPartitions)
      .flatMap(p => drainRows(diamond.execute(p), intSchema)).toVector
    assertEquals("each row appears twice through the two parents",
      2 * parts.map(_.length).sum, drained.length)
    assertEquals("no further child executions on consumption",
      counting.numPartitions, counting.executeCalls.get)
  }

  @Test def preMaterializePassSeesThroughMeteredPlanWrappers(): Unit = {
    // Metrics-enabled plans wrap every operator in MeteredPlan; the pass must
    // still find and publish the exchange underneath before consumers run.
    val parts = Vector.tabulate(2) { p =>
      Vector.tabulate(30)(i => row(i % 3, p * 100 + i))
    }
    val counting = new CountingPlan(new InMemoryPartitionedPlan(intSchema, parts))
    val ex = ExchangeExec(counting, Seq(intKey), numShards = 4)
    val (wrapped, _) = PhysicalPlanner.wrapWithMetrics(ex)

    PhysicalPlanner.preMaterialize(wrapped)
    assertEquals("exchange under MeteredPlan published by the pass",
      counting.numPartitions, counting.executeCalls.get)

    val total = (0 until wrapped.numPartitions)
      .map(s => drainRows(wrapped.execute(s), intSchema).length).sum
    assertEquals("metered consumption reads the published shards",
      parts.map(_.length).sum, total)
  }

  @Test def invalidPartitionIndexThrows(): Unit = {
    val plan = new InMemoryPartitionedPlan(intSchema, Vector(Vector(row(1, 1))))
    val ex = ExchangeExec(plan, Seq(intKey), numShards = 4)
    try {
      ex.execute(4)
      fail("expected IAE for out-of-range partition")
    } catch { case _: IllegalArgumentException => () }
    try {
      ex.execute(-1)
      fail("expected IAE for negative partition")
    } catch { case _: IllegalArgumentException => () }
  }

  @Test def zeroShardsRejectedAtConstruction(): Unit = {
    val plan = new InMemoryPartitionedPlan(intSchema, Vector(Vector(row(1, 1))))
    try {
      ExchangeExec(plan, Seq(intKey), numShards = 0)
      fail("expected IAE for zero shards")
    } catch { case _: IllegalArgumentException => () }
  }

  @Test def distributesRandomKeysAcrossShards(): Unit = {
    // Statistical sanity: 4096 random Int keys across K=8 shards. The
    // distribution shouldn't be perfectly uniform, but every shard should
    // hold at least one row. Catches a partitioner whose modulo collapses
    // to a single shard (the historical `Int.hashCode % K` regression on
    // contiguous small keys, which `fmix32` is meant to fix). Under
    // `--config=hashzero` every key hashes to one shard, by design.
    assumeFalse("every key hashes to 0 under transformer.hash_zero", KeyHash.zero)
    val rnd = new Random(0xCAFEBABEL)
    val parts = Vector.tabulate(4)(_ => Vector.tabulate(1024)(_ => row(rnd.nextInt(), 0)))
    val K = 8
    val shards = runExchange(parts, intSchema, Seq(intKey), numShards = K)
    val sizes = shards.map(_.length)
    assertEquals("total rows", 4096, sizes.sum)
    // Every shard should be hit; if one is empty, the partitioner is
    // pathologically uneven.
    sizes.zipWithIndex.foreach { case (s, i) =>
      assertTrue(s"shard $i must be non-empty under uniform random keys (got $s)", s > 0)
    }
  }

  // ---- Helpers --------------------------------------------------------------

  private def runExchange(
      partitions: Vector[Vector[Array[Any]]],
      schema: Schema,
      partitionBy: Seq[Expr],
      numShards: Int,
      nullPolicy: HashPartitioner.NullPolicy = HashPartitioner.NullsToLast
  ): Vector[Vector[Array[Any]]] = {
    val plan = new InMemoryPartitionedPlan(schema, partitions)
    val ex = ExchangeExec(plan, partitionBy, numShards, nullPolicy)
    (0 until numShards).map(s => drainRows(ex.execute(s), schema)).toVector
  }

  private def drainRows(it: Iterator[ColumnarBatch], schema: Schema): Vector[Array[Any]] = {
    val buf = mutable.ArrayBuffer.empty[Array[Any]]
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
        buf += arr
        r += 1
      }
    }
    buf.toVector
  }

  /** Assert that for every key value, all rows with that key live in exactly
    * one shard. The exchange's central contract: matching keys collocate. */
  private def assertKeyCollocated[K](
      label: String,
      shards: Vector[Vector[Array[Any]]],
      keyExtractor: Array[Any] => K): Unit = {
    val keyToShards = mutable.Map.empty[K, mutable.Set[Int]]
    shards.zipWithIndex.foreach { case (rows, s) =>
      rows.foreach { r =>
        keyToShards.getOrElseUpdate(keyExtractor(r), mutable.Set.empty[Int]).add(s)
      }
    }
    keyToShards.foreach { case (k, ss) =>
      assertEquals(s"$label: key $k spans shards $ss (expected exactly 1)", 1, ss.size)
    }
  }

  /** Assert two batches of rows are identical as multisets — order within and
    * across rows doesn't matter, but every row in one must appear with the
    * same multiplicity in the other. */
  private def assertPermutationOf(
      label: String,
      expected: Vector[Vector[Array[Any]]],
      actual: Vector[Array[Any]]): Unit = {
    val expectedMs = expected.flatten.map(_.toVector).groupBy(identity).view.mapValues(_.size).toMap
    val actualMs = actual.map(_.toVector).groupBy(identity).view.mapValues(_.size).toMap
    assertEquals(s"$label: row multiset", expectedMs, actualMs)
  }

  private def row(values: Any*): Array[Any] = values.toArray

  /** The grace join's bucket mixer is MurmurHash3's 32-bit finalizer, as
    * its comment says (reference values worked from the finalizer's
    * definition); and a TIMESTAMP's or a BIGINT's cell
    * hash is its long's `hashCode`, so values one apart in their low word
    * never share it. Any hash equal on equal keys joins alike, so no answer
    * told these apart (plans/testing/33, W5: m020 and m021 survived). */
  @Test def theJoinsBucketHashIsMurmursFinalizerAndALongsHashCode(): Unit = {
    def reference(h0: Int): Int = {
      var h = h0
      h ^= h >>> 16; h *= 0x85ebca6b; h ^= h >>> 13; h *= 0xc2b2ae35; h ^= h >>> 16
      h
    }
    for (x <- Seq(0, 1, -1, 42, 0x7fffffff, Int.MinValue, 0x12345678, 65536, 65537))
      assertEquals(s"$x", reference(x), HashJoinExec.fmix32(x))
    for (t <- Seq(DataType.TimestampType, DataType.LongType); v <- Seq(1L << 32, (1L << 32) + 1, -5L, Long.MaxValue)) {
      val c = ColumnVector.allocate(t, 1)
      t match {
        case DataType.TimestampType => c.asInstanceOf[TimestampVector].set(0, v)
        case _ => c.asInstanceOf[LongVector].set(0, v)
      }
      assertEquals(s"$t $v", java.lang.Long.hashCode(v), HashJoinExec.columnHashCode(c, 0))
    }
  }

  /** A partitioner of no key sends every row to shard 0, and no row is
    * NULL: no exchange makes one, so only a direct call reaches it
    * (plans/testing/33, W5: m320 and m321 survived). */
  @Test def aPartitionerOfNoKeySendsEveryRowToShardZero(): Unit = {
    val out = Array.fill(5)(7)
    assertEquals(0, HashPartitioner.shardsOf(Array.empty[ColumnVector], 4, 3, HashPartitioner.NullsToLast, out))
    assertEquals(Seq(0, 0, 0, 0, 7), out.toSeq)
  }
}

/** Wraps a plan and counts `execute(p)` calls, so tests can assert the child
  * was drained exactly `numPartitions` times under racing exchange readers. */
private final class CountingPlan(inner: PhysicalPlan) extends PhysicalPlan {
  val executeCalls = new AtomicInteger(0)
  def outputSchema: Schema = inner.outputSchema
  def numPartitions: Int = inner.numPartitions
  def execute(partition: Int): Iterator[ColumnarBatch] = {
    executeCalls.incrementAndGet()
    inner.execute(partition)
  }
}

/** Plan whose partition `failPartition` always throws `marker`; the other
  * partitions yield no batches. Counts attempts on the failing partition so
  * tests can assert a failed materialization is never retried. */
private final class ThrowingPlan(
    schema: Schema,
    nParts: Int,
    failPartition: Int,
    marker: String) extends PhysicalPlan {
  val failCalls = new AtomicInteger(0)
  def outputSchema: Schema = schema
  def numPartitions: Int = nParts
  def execute(partition: Int): Iterator[ColumnarBatch] =
    if (partition == failPartition) {
      failCalls.incrementAndGet()
      throw new RuntimeException(marker)
    } else Iterator.empty
}

/** Hand-rolled [[PhysicalPlan]] that hands back pre-supplied rows partitioned
  * as given. Mirrors the helper in [[SortExecTest]] — kept separate so the
  * two tests stay independent and the helper's behavior never silently
  * changes under another suite. */
private final class InMemoryPartitionedPlan(
    schema: Schema,
    partitions: Vector[Vector[Array[Any]]]) extends PhysicalPlan {
  def outputSchema: Schema = schema
  def numPartitions: Int = partitions.length
  def execute(partition: Int): Iterator[ColumnarBatch] = {
    val rows = partitions(partition)
    val cap = ColumnarBatch.DefaultCapacity
    rows.grouped(cap).map { chunk =>
      val b = new ColumnarBatch(schema, math.max(1, chunk.length))
      var r = 0
      while (r < chunk.length) {
        val row = chunk(r)
        var c = 0
        while (c < schema.length) {
          if (row(c) == null) b.column(c).setNull(r) else b.column(c).setBoxed(r, row(c))
          c += 1
        }
        r += 1
      }
      b.setNumRows(chunk.length)
      b
    }
  }
}

/** The shard a row of key vectors lands in, worked out a row at a time from
  * the definition `HashPartitioner.shardsOf` states: a row with a NULL key
  * goes to the last shard or the first by the policy; any other to its hash's
  * low 31 bits modulo the shards, the hash Murmur3's 32-bit finalizer over
  * `31 * h + cell` of its cells' hashes. The reference the vectorized
  * routing is held to (plans/testing/33, decision 3 (a): a reference a test
  * compares the engine with lives in the test tree). */
object RowWiseShards {
  def shardOf(keyVecs: Array[ColumnVector], row: Int, numShards: Int, nullPolicy: HashPartitioner.NullPolicy): Int =
    if (keyVecs.isEmpty) 0
    else if (keyVecs.exists(_.isNull(row))) nullPolicy match {
      case HashPartitioner.NullsToLast => numShards - 1
      case HashPartitioner.NullsToZero => 0
    }
    else {
      var h = 1
      keyVecs.foreach(c => h = 31 * h + cellHash(c, row))
      (KeyHash(fmix32(h)) & 0x7FFFFFFF) % numShards
    }

  private def cellHash(col: ColumnVector, row: Int): Int = col match {
    case v: IntVector => fmix32(v.values(row))
    case v: LongVector => fmix64ToInt(v.values(row))
    case v: FloatVector => fmix32(KeyCodec.floatKeyBits(v.values(row)))
    case v: DoubleVector => fmix64ToInt(KeyCodec.doubleKeyBits(v.values(row)))
    case v: BooleanVector => if (v.values(row)) 1231 else 1237
    case v: DateVector => fmix32(v.values(row))
    case v: TimestampVector => fmix64ToInt(v.values(row))
    case v: StringVector => v.values(row).hashCode
    case v: BinaryVector => java.util.Arrays.hashCode(v.values(row))
    case v: DecimalVector => HashPartitioner.decimalHash(v.values(row))
    case other => other.getBoxed(row).hashCode
  }

  private def fmix32(h0: Int): Int = {
    var h = h0
    h ^= (h >>> 16)
    h *= 0x85ebca6b
    h ^= (h >>> 13)
    h *= 0xc2b2ae35
    h ^= (h >>> 16)
    h
  }

  private def fmix64ToInt(v: Long): Int = {
    var h = v
    h ^= (h >>> 33)
    h *= 0xff51afd7ed558ccdL
    h ^= (h >>> 33)
    h *= 0xc4ceb9fe1a85ec53L
    h ^= (h >>> 33)
    ((h ^ (h >>> 32)) & 0xffffffffL).toInt
  }
}
