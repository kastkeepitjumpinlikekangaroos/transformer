package com.transformer.core

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters._

/** `--config=metamorphic` (plans/testing/21, W3): CockroachDB's metamorphic
  * constants. Each size the engine names (architecture §3k) is read through
  * [[int]] or [[long]] as its default. Without a seed that is the default;
  * under `-Dtransformer.metamorphic=<seed>` ([[Settings.MetamorphicSeed]], an
  * internal setting), read once per JVM, it is drawn from the size's legal
  * range by a generator seeded from the seed and the size's name, so every JVM
  * given one seed draws the same sizes, whichever it uses first: the default a
  * quarter of the time, otherwise a value whose bit length is drawn evenly
  * between the range's ends, so a size of a few bytes is as likely as one of
  * many thousands.
  *
  * A drawn size is printed to the standard error stream at its first use,
  * which a test's log keeps, and [[describe]] lists every size drawn so far,
  * for a failure's report (the fuzz harness's). Off, a size is its default and
  * nothing is printed.
  */
object Metamorphic {

  /** The seed, when `-Dtransformer.metamorphic=<seed>` sets one. */
  val seed: Option[Long] = Settings.MetamorphicSeed.get

  /** Whether the sizes are drawn. */
  val enabled: Boolean = seed.isDefined

  /** Each size drawn so far, by name: its value and its default. */
  private val drawn = new ConcurrentHashMap[String, (Long, Long)]()

  /** The size `name`, `default` unless a seed draws it from `min` to `max`,
    * each 1 or more and `default` between them. */
  def int(name: String, default: Int, min: Int, max: Int): Int = long(name, default.toLong, min.toLong, max.toLong).toInt

  /** [[int]] for a size a `Long` holds. */
  def long(name: String, default: Long, min: Long, max: Long): Long = seed match {
    case None => default
    case Some(s) =>
      require(1L <= min && min <= default && default <= max, s"$name's range [$min, $max] does not hold its default $default")
      val v = draw(s, name, default, min, max)
      if (drawn.putIfAbsent(name, (v, default)) == null) report(s"$name = $v (default $default)")
      v
  }

  /** The draw for `name` under `seed`: the default a quarter of the time,
    * else a value of a bit length drawn evenly from `min`'s to `max`'s. */
  private[core] def draw(seed: Long, name: String, default: Long, min: Long, max: Long): Long = {
    val random = new java.util.SplittableRandom(seed * 0x9E3779B97F4A7C15L ^ name.hashCode.toLong)
    if (min == max || random.nextInt(4) == 0) default
    else {
      val lowest = 64 - java.lang.Long.numberOfLeadingZeros(min)
      val highest = 64 - java.lang.Long.numberOfLeadingZeros(max)
      val bits = lowest + random.nextInt(highest - lowest + 1)
      val from = math.max(min, 1L << (bits - 1))
      val until = if (bits >= 63) max else math.min(max, (1L << bits) - 1)
      from + random.nextLong(until - from + 1)
    }
  }

  /** Every size drawn so far, for a failure's report: the seed, then each
    * size by name with its default; empty when nothing is drawn. */
  def describe: String = seed.fold("") { s =>
    val sizes = drawn.asScala.toSeq.sortBy(_._1).map { case (n, (v, d)) => s"$n=$v (default $d)" }
    s"transformer.metamorphic=$s: " + (if (sizes.isEmpty) "no size drawn yet" else sizes.mkString(", "))
  }

  /** A size's first draw, on the standard error stream, which a test's log
    * keeps beside its failure. */
  private def report(line: String): Unit = System.err.println(s"transformer.metamorphic=${seed.getOrElse(0L)}: $line")
}
