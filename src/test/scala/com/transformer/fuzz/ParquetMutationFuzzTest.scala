package com.transformer.fuzz

import com.transformer.fuzz.ParquetMutants.Mutant
import com.transformer.fuzz.oracle.ParquetMutation
import org.junit.Assert._
import org.junit.Test

import scala.collection.mutable

/** A malformed parquet file ends in a refusal (plans/testing/23, W3): byte
  * mutants of small valid files ([[ParquetMutants]]) each read to rows or to
  * the reader's refusal, within a time and an allocation bound, never
  * another throwable and never a hang ([[oracle.ParquetMutation]]).
  *
  * The survey's audit read 4,800 such mutants with the reader of the time
  * and one ran a 1 GB heap out: a 4.8 KB file whose footer said a chunk was
  * 17 GB. Budgets scale with `-Dfuzz.seeds=N` / `FUZZ_SEEDS=N` against
  * `parquet_mutation_fuzz_campaign`.
  */
class ParquetMutationFuzzTest {
  import ParquetMutationFuzzTest._

  /** Default budget: a mutant reads in a millisecond or two. */
  private val DefaultSeeds: Int = 2000

  @Test def fuzzMalformedParquet(): Unit = {
    ParquetMutation.readAll(ParquetMutants.Root.resolve(ParquetMutants.vendored.head))
    Props.forAll[Mutant](
      name = "parquet-mutation",
      gen = ParquetMutants.generate,
      shrink = ParquetMutants.shrink,
      count = Props.seedCountOr(DefaultSeeds)
    ) { m => ParquetMutation.check(m); () }
  }

  /** Coverage guard over real reads: the checks that refuse the mutants,
    * counted by the guard each names, reach each of the page decoder's
    * checks a file's bytes can reach and each of the footer walk's, the
    * plan's findings 2 and 4, which no test had made fire, and the size
    * checks of W1; and a share of mutants reads, a share is refused by a
    * CRC. Each count is printed. */
  @Test def mutantsReachEveryCheck(): Unit = {
    ParquetMutation.readAll(ParquetMutants.Root.resolve(ParquetMutants.vendored.head))
    val n = Props.seedCountOr(12000)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    var rows, worstAllocated, worstMillis = 0L
    var i = 0
    while (i < n) {
      val o = ParquetMutation.check(ParquetMutants.generate(new Rng(Props.baseSeed + 500000 + i)))
      if (o.rows.isDefined) rows += 1
      o.guards.foreach(g => counts(g) += 1)
      worstAllocated = math.max(worstAllocated, o.allocated)
      worstMillis = math.max(worstMillis, o.millis)
      i += 1
    }
    println(s"[parquet-mutation] over $n mutants: $rows read; most allocated $worstAllocated bytes, slowest $worstMillis ms")
    counts.toSeq.sortBy(_._1).foreach { case (g, c) => println(f"  $c%6d  $g") }
    val missing = Required.filter(counts(_) == 0)
    assertTrue(s"checks no mutant reached in $n: ${missing.mkString(", ")}", missing.isEmpty)
    assertTrue(s"$rows of $n read", rows >= n / 20)
    assertTrue(s"${counts("checksum")} of $n refused by a CRC", counts("checksum") >= n / 100)
  }

  /** The seed is the repro key: the same seed rebuilds the same mutant and
    * the same bytes. */
  @Test def sameSeedReproduces(): Unit = {
    val a = ParquetMutants.generate(new Rng(77L))
    val b = ParquetMutants.generate(new Rng(77L))
    assertEquals(a, b)
    assertArrayEquals(ParquetMutants(a)._1, ParquetMutants(b)._1)
  }

  /** A mutant's changed bytes are those where it differs from its source:
    * a byte one edit sets and a later one puts back is no change. The
    * closing nightly's `parquet_mutation` campaign (2026-11-24, seed
    * 20261124873418) drew `Mutant(Drawn(19,true), PageStart(...,0,129),
    * ExtremeInt(...,0))`: the first edit set the first byte of a page that
    * carries a CRC, 0, to 129, and the second wrote four zeros over it, so
    * the mutant was its source, which reads, where the property took that
    * byte for changed and the read for a CRC the reader had not checked. */
  @Test def aByteAnEditPutsBackIsNoChange(): Unit = {
    val source = ParquetMutants.Drawn(19, checksums = true)
    val original = ParquetMutants.bytesOf(source)
    val (from, _, crc) = ParquetMutants.layoutOf(source).pages.head
    assertTrue("the drawn file's pages carry CRCs", crc)
    val m = Mutant(source, Vector(ParquetMutants.SetByte(from, (original(from) + 1) & 0xff),
      ParquetMutants.SetByte(from, original(from) & 0xff)))
    val (bytes, changed) = ParquetMutants(m)
    assertArrayEquals(original, bytes)
    assertEquals(Some(Set.empty[Int]), changed)
    assertTrue("the mutant reads", ParquetMutation.check(m).rows.isDefined)
  }

  /** The shrinker drops an edit at a time and keeps one. */
  @Test def shrinkerDropsEdits(): Unit = (0 until 50).foreach { s =>
    val m = ParquetMutants.generate(new Rng(s.toLong))
    ParquetMutants.shrink(m).foreach { k =>
      assertEquals(m.source, k.source)
      assertTrue(k.edits.nonEmpty && k.edits.length == m.edits.length - 1)
    }
  }
}

object ParquetMutationFuzzTest {

  /** The checks a mutant must reach, each reached over the guard's 12,000
    * mutants (measured 2026-11-13: 1 to 1,527 times each): every one of the
    * page decoder's (finding 2) but `RleHybrid.reset`'s width, which no page
    * reaches; the footer walk's (finding 4) but its depth, which needs 65
    * nested structs no byte mutant makes (`read/parquet:parquet_footer_test`
    * makes it fire); and the size checks W1 added. */
  val Required: Seq[String] = Seq(
    "chunk-ends-early", "levels-length", "dictionary-missing", "dictionary-index-width", "booleans-length",
    "length-past-page", "rle-ends", "rle-header", "rle-value", "booleans-ends", "binary-length",
    "binary-length-converted", "dictionary-size-negative", "plain-ends",
    "footer bytes-end", "footer varint-length", "footer count-past-bytes", "footer double-past-bytes", "footer type",
    "chunk-past-file", "page-header", "page-past-chunk", "page-levels-past-page", "page-size-negative",
    "page-size-not-its-frames", "page-size-past-its-bytes", "dictionary-size-past-its-bytes", "ceiling",
    "zstd-frame", "snappy-length", "gzip-past-its-size", "lz4-frame", "delta-header", "delta-prefix",
    "checksum", "library")
}
