package com.transformer.fuzz

import org.junit.Assert._
import org.junit.Test

import scala.collection.mutable

/** The property runner's replay of `regressions.seeds`: a property's listed
  * seeds before its fixed block, in the file's order, and a property with no
  * line runs its block unchanged. */
class PropsTest {

  /** The value `gen` draws first from seed `s`, which tells the seeds apart. */
  private def first(s: Long): Long = new Rng(s).nextLong()

  private def drawn(name: String, replayed: Map[String, Vector[Long]]): Vector[Long] = {
    val seen = mutable.ArrayBuffer.empty[Long]
    Props.forSeeds[Long](name, _.nextLong(), _ => Iterator.empty, Props.seeds(name, replayed, base = 100L, count = 3)) {
      v => seen += v
    }
    seen.toVector
  }

  @Test def aPropertysReplayedSeedsRunBeforeItsFixedBlock(): Unit = {
    val replayed = Map("p" -> Vector(77L, 5L), "q" -> Vector(9L))
    assertEquals(Vector(77L, 5L, 100L, 101L, 102L).map(first), drawn("p", replayed))
  }

  @Test def aPropertyWithNoLineRunsItsBlockUnchanged(): Unit = {
    assertEquals(Vector(100L, 101L, 102L).map(first), drawn("r", Map("p" -> Vector(77L))))
    assertEquals(Vector(100L, 101L, 102L).map(first), drawn("r", Map.empty))
  }

  @Test def aReplayedSeedThatFailsSaysItCameFromTheFile(): Unit = {
    val failing = first(5L)
    val e = assertThrows(classOf[AssertionError], () =>
      Props.forSeeds[Long]("p", _.nextLong(), _ => Iterator.empty, Props.seeds("p", Map("p" -> Vector(5L)), 100L, 3)) {
        v => assertTrue("the replayed seed's value fails", v != failing)
      })
    assertTrue(e.getMessage, e.getMessage.startsWith("[fuzz:p] property failed.\n  seed = 5 "))
    assertTrue(e.getMessage, e.getMessage.contains("a seed of regressions.seeds, replayed before the block"))
  }

  @Test def theReplayFileReadsAsNamesAndSeeds(): Unit = {
    assertEquals(Map("tlp" -> Vector(20261110000417L, 3L), "norec" -> Vector(-2L)),
      Replay.parse("# a comment\n\ntlp 20261110000417\n  norec   -2  \ntlp 3\ntlp 3\n"))
    Seq("tlp", "tlp 1 2", "tlp x", "tlp 1.5").foreach { line =>
      val e = assertThrows(classOf[IllegalArgumentException], () => { val _ = Replay.parse(s"# c\n$line\n") })
      assertTrue(e.getMessage, e.getMessage.startsWith("regressions.seeds line 2: not a property's name and a seed"))
    }
    // The file this library carries reads.
    val _ = Replay.seeds
  }
}
