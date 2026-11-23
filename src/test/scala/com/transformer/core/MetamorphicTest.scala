package com.transformer.core

import org.junit.Assert._
import org.junit.Test

/** [[Metamorphic]]'s draw (plans/testing/21, W3): one value a seed and a
  * name, whichever JVM draws it; within the size's range; the default a
  * quarter of the time; every bit length of the range about as often, so a
  * small size is as likely as a large one; and off, without a seed, the
  * default and nothing drawn. */
class MetamorphicTest {

  private val MiB = 1 << 20

  @Test def offASizeIsItsDefault(): Unit = {
    assumeOff()
    assertEquals(MiB, Metamorphic.int("a size", MiB, 1, MiB))
    assertEquals("", Metamorphic.describe)
  }

  @Test def aDrawIsTheSeedsAndTheNamesAlone(): Unit = {
    for (seed <- 0L until 200L; name <- Seq("csv_buffer_bytes", "chunk_rows")) {
      val a = Metamorphic.draw(seed, name, MiB, 1, MiB)
      assertEquals(s"seed $seed, $name", a, Metamorphic.draw(seed, name, MiB, 1, MiB))
      assertTrue(s"seed $seed, $name: $a", a >= 1 && a <= MiB)
    }
    assertNotEquals("two names, two draws", (0L until 50L).map(Metamorphic.draw(_, "a", MiB, 1, MiB)),
      (0L until 50L).map(Metamorphic.draw(_, "b", MiB, 1, MiB)))
  }

  @Test def aDrawIsTheDefaultAQuarterOfTheTimeAndEveryBitLengthAsOften(): Unit = {
    val n = 20000
    val draws = (0 until n).map(seed => Metamorphic.draw(seed.toLong, "csv_buffer_bytes", MiB, 1, MiB))
    val defaults = draws.count(_ == MiB)
    assertTrue(s"the default $defaults of $n", defaults > n / 5 && defaults < n / 3)
    // Bit lengths 1 to 20 of the other draws, about n * 3 / 4 / 21 each; the
    // 21st holds the default alone.
    val byLength = draws.filter(_ != MiB).groupBy(v => 64 - java.lang.Long.numberOfLeadingZeros(v)).map { case (b, vs) => b -> vs.size }
    (1 to 20).foreach(b => assertTrue(s"bit length $b: ${byLength.getOrElse(b, 0)}", byLength.getOrElse(b, 0) > n / 50))
    assertTrue("a byte, now and then", draws.contains(1L))
  }

  @Test def aRangeOfOneValueIsThatValue(): Unit = {
    assertEquals(1L, Metamorphic.draw(7L, "chunk_rows", 1, 1, 1))
    assertEquals(16L, Metamorphic.draw(7L, "spill_buckets", 16, 16, 16))
  }

  private def assumeOff(): Unit =
    org.junit.Assume.assumeFalse("a size is drawn under --config=metamorphic", Metamorphic.enabled)

  /** A range up to a long's largest draws its top bit length up to the
    * range's end. (plans/testing/33, W2: no size's range reaches it.) */
  @Test def aRangeToTheLargestLongDrawsItsTopBitLength(): Unit = {
    val draws = (0L until 2000L).map(Metamorphic.draw(_, "far", 1L, 1L, Long.MaxValue))
    assertTrue(draws.exists(_ >= (1L << 62)))
  }
}
