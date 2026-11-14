package com.transformer.gui

import com.transformer.core.{CatalogView, Closing, ColumnarBatch, DataType, Schema}

import java.util.Arrays
import scala.collection.mutable

/** Up to some number of a view's rows, each an array of its values in schema
  * order; `truncated` when the view holds more. What a grid of rows
  * ([[DataGrid]]) shows, worked out with no JavaFX. */
final case class RowSample(schema: Schema, rows: Seq[Array[Any]], truncated: Boolean)

object RowSample {

  /** How many rows a preview of a table reads. */
  val PreviewRows: Int = 1000

  /** A cell's value as text: a decimal in full (`1E+3` as `1000`), bytes by
    * their count, anything else as itself. */
  def format(v: Any): String = v match {
    case null => ""
    case s: String => s
    case bd: java.math.BigDecimal => bd.toPlainString
    case bytes: Array[Byte] => s"<binary ${bytes.length} bytes>"
    case other => String.valueOf(other)
  }

  /** The first `max` rows of `view`, read a partition at a time, stopping as
    * soon as it has them. */
  def of(view: CatalogView, max: Int = PreviewRows): RowSample = {
    val rows = mutable.ArrayBuffer.empty[Array[Any]]
    var truncated = false
    var p = 0
    while (p < view.numPartitions && !truncated) {
      // A partition read in part is closed, its file with it ([[Closing]]).
      Closing.draining(view.readPartition(p)) { it =>
        while (it.hasNext && !truncated) truncated = append(it.next(), rows, max)
        if (rows.size >= max && (it.hasNext || p + 1 < view.numPartitions)) truncated = true
      }
      p += 1
    }
    RowSample(view.schema, rows.toSeq, truncated)
  }

  /** Append `batch`'s rows to `out` up to `max`; true when some did not fit. */
  def append(batch: ColumnarBatch, out: mutable.ArrayBuffer[Array[Any]], max: Int): Boolean = {
    val width = batch.schema.length
    var r = 0
    while (r < batch.numRows && out.size < max) {
      val arr = new Array[Any](width)
      var c = 0
      while (c < width) {
        val col = batch.column(c)
        arr(c) = if (col.isNull(r)) null else col.getBoxed(r)
        c += 1
      }
      out += arr
      r += 1
    }
    r < batch.numRows
  }

  /** The order a sorted column shows its values in: NULL first, then the
    * values by their own order (a column holds one type: numbers by value,
    * dates by time, bytes unsigned), and anything else by its text. */
  val ValueOrdering: java.util.Comparator[Any] = (a: Any, b: Any) => (a, b) match {
    case (null, null) => 0
    case (null, _) => -1
    case (_, null) => 1
    case (x: Array[Byte], y: Array[Byte]) => Arrays.compareUnsigned(x, y)
    case (x: Comparable[_], y) if x.getClass == y.getClass => x.asInstanceOf[Comparable[Any]].compareTo(y)
    case _ => format(a).compareTo(format(b))
  }

  /** A column's width in pixels: as wide as its header (name and type) and
    * the values of its first 200 rows, at 7.6 pixels a character and 28 of
    * padding, between 70 and 360. */
  def columnWidth(name: String, dataType: DataType, rows: Seq[Array[Any]], index: Int): Double = {
    val widest = rows.iterator.take(200).map(r => if (index < r.length) format(r(index)).length else 0)
      .foldLeft(math.max(name.length, DataType.sqlName(dataType).length))(math.max)
    math.max(70.0, math.min(360.0, widest * 7.6 + 28))
  }

  /** Rows as the grid copies them: tab-separated, the header first, NULL as
    * nothing, a line each. */
  def tabSeparated(fieldNames: Seq[String], rows: Iterable[Array[Any]]): String = {
    val sb = new StringBuilder()
    sb.append(fieldNames.mkString("", "\t", "\n"))
    rows.foreach(row => sb.append(row.iterator.map(v => if (v == null) "" else format(v)).mkString("", "\t", "\n")))
    sb.toString
  }
}
