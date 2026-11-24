package com.transformer.core

import org.junit.Assert._
import org.junit.Test

import scala.util.Random

/** [[IndexSort]] orders as `Arrays.sort` of boxed indices does under the same
  * comparator: a stable sort's order under one comparator is the only one,
  * so the permutations are equal, ties included. Over 0 to 10^5 elements,
  * heavy ties, input already in order and reversed, and the lengths around
  * the insertion sort's cutoff. */
class IndexSortTest {

  /** Rows `0 until n` ordered by `keys(row)`, ties left to the sort. */
  private def byKeys(keys: Array[Int]): IntComparator = new IntComparator {
    def compare(a: Int, b: Int): Int = Integer.compare(keys(a), keys(b))
  }

  private def check(label: String, keys: Array[Int], start: Array[Int]): Unit = {
    val cmp = byKeys(keys)
    val boxed = start.map(Integer.valueOf)
    java.util.Arrays.sort(boxed, (a: Integer, b: Integer) => cmp.compare(a.intValue, b.intValue))
    val perm = start.clone()
    IndexSort.sort(perm, perm.length, cmp)
    assertArrayEquals(label, boxed.map(_.intValue), perm)
  }

  private def identity(n: Int): Array[Int] = Array.tabulate(n)(i => i)

  @Test def ordersAsAStableSortOfBoxedIndices(): Unit = {
    val rng = new Random(15)
    val sizes = Seq(0, 1, 2, 3, 7, 31, 32, 33, 63, 64, 65, 100, 1000, 4095, 4096, 4097, 65537, 100000)
    for (n <- sizes; domain <- Seq(1, 2, 3, 10, n max 1, Int.MaxValue)) {
      val keys = Array.fill(n)(if (domain == Int.MaxValue) rng.nextInt() else rng.nextInt(domain))
      check(s"n $n, $domain keys, in order", keys, identity(n))
      check(s"n $n, $domain keys, reversed", keys, identity(n).reverse)
      check(s"n $n, $domain keys, shuffled", keys, rng.shuffle(identity(n).toSeq).toArray)
    }
  }

  @Test def inputAlreadySortedOrReversedByKey(): Unit = {
    for (n <- Seq(5, 32, 33, 1000, 100000)) {
      val ascending = Array.tabulate(n)(i => i / 3)
      check(s"n $n ascending keys", ascending, identity(n))
      val descending = Array.tabulate(n)(i => (n - i) / 3)
      check(s"n $n descending keys", descending, identity(n))
      val sawtooth = Array.tabulate(n)(i => i % 17)
      check(s"n $n sawtooth keys", sawtooth, identity(n))
    }
  }

  /** Only the first `n` elements are sorted; the rest are left alone. */
  @Test def sortsAPrefixOfTheArray(): Unit = {
    val keys = Array(5, 4, 3, 2, 1, 0)
    val perm = identity(6)
    IndexSort.sort(perm, 4, byKeys(keys))
    assertArrayEquals(Array(3, 2, 1, 0, 4, 5), perm)
    assertThrows(classOf[IllegalArgumentException], () => IndexSort.sort(perm, 7, byKeys(keys)))
  }

  /** A range sorted through a shared auxiliary array: each range ordered as a
    * sort of it alone orders it, the elements outside it left alone, one
    * auxiliary array serving ranges sorted in turn. */
  @Test def sortsRangesThroughOneAuxiliaryArray(): Unit = {
    val rng = new Random(23)
    val n = 3000
    val keys = Array.fill(n)(rng.nextInt(40))
    val start = rng.shuffle(identity(n).toSeq).toArray
    val perm = start.clone()
    val aux = Array.fill(n)(-7)
    val cuts = (0 +: Seq.fill(30)(rng.nextInt(n + 1)) :+ n).sorted
    cuts.zip(cuts.tail).foreach { case (from, until) => IndexSort.sortRange(perm, from, until, byKeys(keys), aux) }
    cuts.zip(cuts.tail).foreach { case (from, until) =>
      val alone = start.slice(from, until)
      IndexSort.sort(alone, alone.length, byKeys(keys))
      assertArrayEquals(s"range $from until $until", alone, perm.slice(from, until))
    }
    val untouched = start.clone()
    IndexSort.sortRange(untouched, 10, 20, byKeys(keys), aux)
    assertArrayEquals(start.take(10), untouched.take(10))
    assertArrayEquals(start.drop(20), untouched.drop(20))
    assertThrows(classOf[IllegalArgumentException], () => IndexSort.sortRange(perm, 5, 4, byKeys(keys), aux))
    assertThrows(classOf[IllegalArgumentException], () => IndexSort.sortRange(perm, 0, n, byKeys(keys), new Array[Int](n - 1)))
  }

  /** Every element compares by the comparator alone: two rows the comparator
    * ties keep their order whatever their numbers. */
  @Test def tiesKeepTheOrderTheyAreGivenIn(): Unit = {
    val n = 5000
    val start = new Random(7).shuffle(identity(n).toSeq).toArray
    val perm = start.clone()
    IndexSort.sort(perm, n, new IntComparator { def compare(a: Int, b: Int): Int = 0 })
    assertArrayEquals(start, perm)
  }

  /** A sort is refused a count or a range outside the permutation or its
    * scratch. (plans/testing/33, W2: no caller passes one.) */
  @Test def aSortOutsideThePermutationIsRefused(): Unit = {
    val cmp = byKeys(Array(3, 1, 2))
    for (n <- Seq(-1, 4))
      assertThrows(s"$n", classOf[IllegalArgumentException], () => IndexSort.sort(Array(0, 1, 2), n, cmp))
    for ((from, until, aux) <- Seq((-1, 2, 3), (2, 1, 3), (0, 4, 4), (0, 3, 2)))
      assertThrows(s"$from until $until through $aux", classOf[IllegalArgumentException],
        () => IndexSort.sortRange(Array(0, 1, 2), from, until, cmp, new Array[Int](aux)))
  }

  /** A range whose halves come out in order is copied whole: 64 keys, the
    * first half in order and the second's largest first, sort as the JDK
    * sorts them, where a copy one short left the range's original last key
    * in place (plans/testing/33, W5: m162 survived the random inputs). */
  @Test def aRangeWhoseHalvesComeOutInOrderIsCopiedWhole(): Unit = {
    val keys = ((0 until 32) ++ (63 +: (32 until 63))).toArray
    val perm = Array.tabulate(64)(i => i)
    IndexSort.sort(perm, 64, byKeys(keys))
    assertEquals((0 until 64).toSeq, perm.toSeq.map(keys(_)))
  }
}
