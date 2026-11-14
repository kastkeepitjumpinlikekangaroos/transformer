package com.transformer.gui

import com.transformer.core.{CatalogView, ColumnarBatch, DataType, Field, MaterializedView, Schema}

import org.junit.Assert._
import org.junit.Test

import java.time.LocalDate
import scala.collection.mutable

/** What a grid of rows shows, with no JavaFX (RowSample): a view's first
  * rows a partition at a time, a cell's text, how a column sorts, how wide
  * a column is, and what a copy of rows holds. */
class RowSampleTest {

  private val schema = Schema(Vector(Field("id", DataType.LongType), Field("name", DataType.StringType)))

  private def batch(rows: (Any, Any)*): ColumnarBatch = {
    val b = new ColumnarBatch(schema, math.max(1, rows.size))
    rows.zipWithIndex.foreach { case ((a, n), r) =>
      if (a == null) b.column(0).setNull(r) else b.column(0).setBoxed(r, a)
      if (n == null) b.column(1).setNull(r) else b.column(1).setBoxed(r, n)
    }
    b.setNumRows(rows.size)
    b
  }

  private def view(partitions: Seq[ColumnarBatch]*): MaterializedView =
    new MaterializedView(schema, partitions.map(_.toIndexedSeq).toIndexedSeq)

  @Test def aSampleReadsPartitionsInOrderUpToItsRows(): Unit = {
    val v = view(Seq(batch(1L -> "a", 2L -> "b")), Seq(batch(3L -> "c")))
    val all = RowSample.of(v, max = 10)
    assertEquals(Seq(1L, 2L, 3L), all.rows.map(_(0)))
    assertFalse(all.truncated)
    val some = RowSample.of(v, max = 2)
    assertEquals(Seq(1L, 2L), some.rows.map(_(0)))
    assertTrue("a partition left unread is rows left out", some.truncated)
    val exactly = RowSample.of(view(Seq(batch(1L -> "a", 2L -> "b"))), max = 2)
    assertFalse("all the rows fit", exactly.truncated)
    assertEquals(schema, all.schema)
  }

  @Test def aSampleStopsReadingOnceItHasItsRows(): Unit = {
    var opened = 0
    val inner = view(Seq(batch(1L -> "a")), Seq(batch(2L -> "b")), Seq(batch(3L -> "c")))
    val counting = new CatalogView {
      def schema: Schema = inner.schema
      def numPartitions: Int = inner.numPartitions
      def readPartition(p: Int): Iterator[ColumnarBatch] = { opened += 1; inner.readPartition(p) }
    }
    assertTrue(RowSample.of(counting, max = 1).truncated)
    assertEquals("partitions read for one row", 1, opened)
  }

  @Test def appendTakesRowsUpToItsMaxAndSaysWhatDidNotFit(): Unit = {
    val out = mutable.ArrayBuffer.empty[Array[Any]]
    assertFalse(RowSample.append(batch(1L -> null), out, max = 5))
    assertEquals(null, out.head(1))
    assertTrue(RowSample.append(batch(2L -> "b", 3L -> "c"), out, max = 2))
    assertEquals(Seq(1L, 2L), out.map(_(0)).toSeq)
  }

  @Test def aCellIsItsTextWithADecimalInFullAndBytesByCount(): Unit = {
    assertEquals("", RowSample.format(null))
    assertEquals("1000", RowSample.format(new java.math.BigDecimal("1E+3")))
    assertEquals("<binary 3 bytes>", RowSample.format(Array[Byte](1, 2, 3)))
    assertEquals("2026-11-14", RowSample.format(LocalDate.of(2026, 11, 14)))
    assertEquals("x", RowSample.format("x"))
  }

  @Test def aColumnSortsNullFirstThenByValue(): Unit = {
    val sorted = Seq[Any](10L, null, 9L, 100L).sortWith((a, b) => RowSample.ValueOrdering.compare(a, b) < 0)
    assertEquals(Seq[Any](null, 9L, 10L, 100L), sorted)
    assertTrue("bytes compare unsigned",
      RowSample.ValueOrdering.compare(Array[Byte](1), Array[Byte](-1)) < 0)
    assertTrue("mixed types by their text", RowSample.ValueOrdering.compare(2L, "10") > 0)
  }

  @Test def aColumnIsAsWideAsItsHeaderAndValuesWithinLimits(): Unit = {
    assertEquals(70.0, RowSample.columnWidth("id", DataType.IntType, Seq(Array[Any](1)), 0), 0.0)
    assertEquals("the type's name counts", 6 * 7.6 + 28,
      RowSample.columnWidth("id", DataType.LongType, Seq(Array[Any](1L)), 0), 1e-9)
    assertEquals(360.0, RowSample.columnWidth("x", DataType.StringType, Seq(Array[Any]("y" * 500)), 0), 0.0)
    assertEquals(20 * 7.6 + 28, RowSample.columnWidth("x", DataType.StringType, Seq(Array[Any]("y" * 20)), 0), 1e-9)
    assertEquals("a value past the row's end counts nothing",
      70.0, RowSample.columnWidth("x", DataType.IntType, Seq(Array[Any]()), 3), 0.0)
  }

  @Test def aCopyIsTabSeparatedWithTheHeaderAndNullAsNothing(): Unit =
    assertEquals("id\tname\n1\t\n2\tb\n",
      RowSample.tabSeparated(Seq("id", "name"), Seq(Array[Any](1L, null), Array[Any](2L, "b"))))
}
