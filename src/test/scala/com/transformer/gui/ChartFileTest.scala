package com.transformer.gui

import com.transformer.core.{ColumnarBatch, DataType, Field, Schema}

import org.junit.Assert._
import org.junit.Test

import java.nio.file.Files
import javax.imageio.ImageIO

/** What saving a chart writes, with no JavaFX (ChartFile): the name it is
  * offered under, and the PNG of its pixels. */
class ChartFileTest {

  private def chart(spec: ChartSpec, s: Schema, rows: Seq[Any]*): ChartData = {
    val b = new ColumnarBatch(s, math.max(1, rows.size))
    rows.zipWithIndex.foreach { case (row, r) => row.zipWithIndex.foreach { case (v, c) => b.column(c).setBoxed(r, v) } }
    b.setNumRows(rows.size)
    ChartData.build(s, spec, Iterator(b)).fold(e => throw new AssertionError(e), identity)
  }

  @Test def aChartIsNamedAfterWhatItDraws(): Unit = {
    val s = Schema(Vector(Field("month", DataType.StringType), Field("revenue", DataType.DoubleType)))
    val d = chart(ChartSpec(ChartType.Bar, "month", Seq("revenue"), Aggregation.Sum, None), s, Seq("jan", 1.0))
    assertEquals("revenue_by_month.png", ChartFile.fileName(d))
    val odd = Schema(Vector(Field("a b/c", DataType.StringType), Field("n %", DataType.DoubleType)))
    val e = chart(ChartSpec(ChartType.Bar, "a b/c", Seq("n %"), Aggregation.Sum, None), odd, Seq("x", 1.0))
    assertEquals("what a file name cannot hold is one underscore", "n_by_a_b_c.png", ChartFile.fileName(e))
  }

  @Test def thePngHoldsThePixels(): Unit = {
    val f = Files.createTempFile("chart-", ".png")
    try {
      val red = 0xffff0000
      val blue = 0xff0000ff
      ChartFile.writePng(ChartFile.Pixels(2, 1, Array(red, blue)), f.toFile)
      val img = ImageIO.read(f.toFile)
      assertEquals((2, 1), (img.getWidth, img.getHeight))
      assertEquals(red, img.getRGB(0, 0))
      assertEquals(blue, img.getRGB(1, 0))
    } finally Files.deleteIfExists(f)
  }
}
