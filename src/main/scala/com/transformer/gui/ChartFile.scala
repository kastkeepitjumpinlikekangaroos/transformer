package com.transformer.gui

import java.awt.image.BufferedImage
import java.io.{File, IOException}
import javax.imageio.ImageIO

/** What saving a chart writes, worked out with no JavaFX: the file name a
  * chart's PNG is offered under, and the PNG itself from its pixels.
  * `ChartPane` reads the pixels off its canvas and asks where to save. */
object ChartFile {

  /** A file name for a chart, after what it draws: `revenue_by_month.png`. */
  def fileName(d: ChartData): String = {
    val what = if (d.yTitle.nonEmpty) d.yTitle else d.series.map(_.name).mkString("_")
    val name = s"${what}_by_${d.xTitle}".replaceAll("[^A-Za-z0-9_-]+", "_").replaceAll("_+", "_")
      .stripPrefix("_").stripSuffix("_")
    s"${if (name.isEmpty) "chart" else name.take(80)}.png"
  }

  /** An image's pixels, a row after another, each as ARGB. */
  final case class Pixels(width: Int, height: Int, argb: Array[Int])

  /** Write `image` to `file` as a PNG, on any thread. */
  def writePng(image: Pixels, file: File): Unit = {
    val out = new BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
    out.setRGB(0, 0, image.width, image.height, image.argb, 0, image.width)
    if (!ImageIO.write(out, "png", file)) throw new IOException("this Java has no PNG writer")
  }
}
