package com.transformer.fuzz

import com.transformer.core._
import com.transformer.fuzz.ParquetGen.{ParquetCase, PqFile, Stats}
import com.transformer.fuzz.oracle.{ParquetDifferential, PushdownDifferential}
import com.transformer.read.parquet.{ExternalParquet, ParquetFilterTranslator, ParquetReader}
import com.transformer.sql.exec.CteResolver
import com.transformer.sql.plan.{LogicalBuilder, LogicalFilter, LogicalOptimizer, LogicalPlan, LogicalScan}
import com.transformer.write.parquet.{ParquetWriter => EngineWriter}

import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.util.control.NonFatal

/** Cases for the pushdown property (`ParquetPushdownFuzzTest`): a glob of
  * [[ParquetGen]]'s files, written by parquet-mr with the statistics its
  * [[Stats]] say or by the engine's own writer, and queries over it whose
  * WHERE clauses [[PushdownSql]] draws from each column's values and bounds.
  */
object PushdownGen {

  /** Who writes a case's files. */
  sealed trait Writer
  object Writer {
    /** parquet-mr, each file's statistics as its [[Stats]] say. */
    case object ParquetMr extends Writer
    /** The engine's own writer (`write.parquet.ParquetWriter`), a row group
      * a group of the case's, each file with a column [[RowId]] numbering its
      * rows across the glob, so parquet-mr's reader can say which rows it
      * read. */
    case object Engine extends Writer
  }

  /** The column numbering an engine-written case's rows. */
  val RowId: String = "__row"

  /** A query a case runs: what it selects, and its WHERE clause. */
  final case class Query(select: String, predicate: PushdownSql.Predicate) {
    def sql(where: String): String = s"SELECT $select FROM t WHERE $where"
  }

  final case class PushdownCase(data: ParquetCase, writer: Writer, queries: Vector[Query]) {
    override def toString: String =
      s"PushdownCase(writer=$writer\n$data\n  queries:\n${queries.map(q => "    " + q.sql(q.predicate.sql)).mkString("\n")}\n)"
  }

  def generate(rng: Rng): PushdownCase = {
    val data = ParquetGen.generate(rng.split())
    val queryRng = rng.split()
    val writer = if (queryRng.bool(0.3) && engineWritable(data)) Writer.Engine else Writer.ParquetMr
    val cols = columns(data)
    val queries = Vector.fill(queryRng.between(2, 4)) {
      val predicate = PushdownSql.draw(queryRng, cols)
      val one = PushdownSql.quoted(queryRng, queryRng.oneOf(cols).name)
      Query(queryRng.weighted((4, "*"), (2, "COUNT(*)"), (2, one)), predicate)
    }
    PushdownCase(data, writer, queries)
  }

  /** Whether the engine's writer can write every value of `data`: none past
    * what an engine value holds. */
  def engineWritable(data: ParquetCase): Boolean =
    data.files.forall(f => f.groups.forall(_.rows.forall(row =>
      row.indices.forall(i => row(i) == null || !f.columns(i).kind.unreadable(row(i))))))

  /** The view's columns as [[PushdownSql]] draws on them: each one's engine
    * type, the values it holds (the engine values the format says they are),
    * and the bounds a file's statistics may give it, each row group's least
    * and greatest value, a float's with and without NaN, and a string's cut
    * short where its file's statistics are. */
  def columns(data: ParquetCase): Vector[PushdownSql.Column] = data.viewColumns.map { name =>
    val dt = data.files.head.columns.find(_.name == name).get.kind.engineType
    val groups: Seq[(PqFile, Seq[Any])] = for {
      f <- data.files
      i = f.columns.indexWhere(_.name == name)
      g <- f.groups
    } yield (f, g.rows.map(_(i)).filter(v => v != null && !f.columns(i).kind.unreadable(v)).map(f.columns(i).kind.expected))
    val held = groups.flatMap(_._2).distinct.take(40).toVector
    val bounds = groups.flatMap { case (f, vs) =>
      val numbers = vs.filterNot(PushdownSql.isNaN)
      val ends = Seq(vs, numbers).filter(_.nonEmpty).flatMap(xs => Seq(xs.min(PushdownSql.Order), xs.max(PushdownSql.Order)))
      f.statistics match {
        case Stats.Truncated(n) => ends ++ ends.collect { case s: String => PushdownSql.prefixOfBytes(s, n) }
        case _ => ends
      }
    }.distinct.toVector
    PushdownSql.Column(name, dt, held, bounds)
  }

  /** The columns of the file at `path`, read as `held`, as [[PushdownSql]]
    * draws on them: up to 40 values each holds, and the bounds its footer's
    * statistics give it in each row group, as parquet-mr's reader makes them,
    * where they are engine values of its type (an INT32 as an INT or a DATE,
    * an INT64 as a BIGINT, a FLOAT, a DOUBLE, a STRING's UTF-8, a BOOLEAN). */
  def columnsOfFile(path: Path, held: CatalogView): Vector[PushdownSql.Column] = {
    val stats = ExternalParquet.statistics(path)
    val values = Array.fill(held.schema.length)(mutable.LinkedHashSet.empty[Any])
    (0 until held.numPartitions).foreach { p =>
      held.readPartition(p).foreach { b =>
        var c = 0
        while (c < b.columns.length) {
          var r = 0
          while (r < b.numRows && values(c).size < 40) {
            if (!b.column(c).isNull(r)) values(c) += b.column(c).getBoxed(r)
            r += 1
          }
          c += 1
        }
      }
    }
    held.schema.fields.indices.map { i =>
      val f = held.schema.fields(i)
      val bounds = stats.flatMap(g => if (i < g.length) boundsOf(g(i), f.dataType) else Nil)
      PushdownSql.Column(f.name, f.dataType, values(i).toVector, bounds.distinct.toVector)
    }.toVector
  }

  private def boundsOf(s: org.apache.parquet.column.statistics.Statistics[_], dt: DataType): Seq[Any] =
    if (s == null || !s.hasNonNullValue) Nil
    else Seq[Any](s.genericGetMin, s.genericGetMax).flatMap { v =>
      (v, dt) match {
        case (i: java.lang.Integer, DataType.IntType) => Some(i.intValue)
        case (i: java.lang.Integer, DataType.DateType) => Some(java.time.LocalDate.ofEpochDay(i.longValue))
        case (l: java.lang.Long, DataType.LongType) => Some(l.longValue)
        case (x: java.lang.Float, DataType.FloatType) => Some(x.floatValue)
        case (x: java.lang.Double, DataType.DoubleType) => Some(x.doubleValue)
        case (b: org.apache.parquet.io.api.Binary, DataType.StringType) => Some(b.toStringUsingUTF8)
        case (b: java.lang.Boolean, DataType.BooleanType) => Some(b.booleanValue)
        case _ => None
      }
    }

  /** Every file of `data` written to `dir` by the engine's writer: each
    * column of its engine type, nullable where the file allows a NULL, a row
    * group a group, and [[RowId]] numbering the rows across the files in
    * order. */
  def writeWithEngine(dir: Path, data: ParquetCase): Unit = {
    var next = 0
    data.files.foreach { f =>
      val schema = Schema(f.columns.map(c => Field(c.name, c.kind.engineType, nullable = !c.required)) :+
        Field(RowId, DataType.IntType, nullable = false))
      val batches = f.groups.map { g =>
        val b = new ColumnarBatch(schema, math.max(1, g.rows.length))
        g.rows.zipWithIndex.foreach { case (row, r) =>
          row.indices.foreach { i =>
            if (row(i) == null) b.column(i).setNull(r) else b.column(i).setBoxed(r, f.columns(i).kind.expected(row(i)))
          }
          b.column(row.length).setBoxed(r, next)
          next += 1
        }
        b.setNumRows(g.rows.length)
        b
      }
      EngineWriter.writeAll(dir.resolve(f.name), schema, batches.iterator, Map("parquet_row_group_size" -> "1"))
    }
  }

  /** What a case's check saw, for the guards. */
  final case class Report(
      unreadable: Boolean,
      queries: Int,
      rejected: Int,
      pushed: Int,
      skipping: Int,
      skipped: Long,
      parquetMrReads: Int)

  /** Write `c`'s files and hold each query, and its mirror, to
    * [[PushdownDifferential]]; over the engine's files, hold parquet-mr's own
    * reader to every row each query keeps, too. */
  def check(c: PushdownCase): Report = {
    val dir = Files.createTempDirectory("parquet-pushdown-")
    try {
      c.writer match {
        case Writer.ParquetMr => ParquetGen.writeTo(dir, c.data)
        case Writer.Engine => writeWithEngine(dir, c.data)
      }
      val view = ParquetReader.fromPath(dir.toString, c.data.read.batchSize, c.data.read.targetBytes)
      // A value no engine value holds fails every read of its column, which
      // the external-format differential checks; nothing is pushed then.
      val held =
        try MaterializedView.materializeInParallel(view)
        catch { case e: Throwable if NonFatal(e) && !engineWritable(c.data) => return Report(unreadable = true, 0, 0, 0, 0, 0L, 0) }
      var queries, rejected, pushed, skipping, parquetMrReads = 0
      var skipped = 0L
      c.queries.foreach { q =>
        Seq(q.predicate.sql, q.predicate.mirror).distinct.foreach { where =>
          val o = PushdownDifferential.check(q.sql(where), view, held, c.toString)
          queries += 1
          if (o.rejected) rejected += 1
          if (o.pushed) pushed += 1
          if (o.skipped > 0) skipping += 1
          skipped += o.skipped
        }
        if (c.writer == Writer.Engine && parquetMrKeepsEveryRow(dir, q, view, held, c)) parquetMrReads += 1
      }
      Report(unreadable = false, queries, rejected, pushed, skipping, skipped, parquetMrReads)
    } finally ParquetDifferential.deleteRecursively(dir)
  }

  /** Over the engine's files, parquet-mr's own reader, given the filter the
    * engine pushes for `q` and trusting the footer the engine wrote (its
    * statistics, dictionaries and column indexes; no row filtered), reads
    * every row `q` keeps. Whether it read any (the query bound and pushed a
    * filter). */
  private def parquetMrKeepsEveryRow(dir: Path, q: Query, view: CatalogView, held: CatalogView, c: PushdownCase): Boolean =
    pushedFilter(q.sql(q.predicate.sql), view) match {
      case None => false
      case Some(filter) =>
        val kept = PushdownDifferential.run(s"SELECT \"$RowId\" FROM t WHERE ${q.predicate.sql}", held, metrics = false) match {
          case Right(a) => a.rows.map(_.head.asInstanceOf[Int]).toSet
          case Left(e) => throw new AssertionError(s"[parquet-pushdown] the rows ${q.predicate.sql} keeps could not be read: $e\n$c")
        }
        val read = c.data.files.iterator.flatMap(f => ExternalParquet.idsRead(dir.resolve(f.name), filter, RowId)).toSet
        val lost = kept -- read
        if (lost.nonEmpty) throw new AssertionError(
          s"[parquet-pushdown] parquet-mr's reader, trusting the footer the engine wrote, skips rows " +
            s"${lost.toSeq.sorted.take(10).mkString(", ")} that ${q.predicate.sql} keeps, under the filter $filter\n$c")
        true
    }

  /** The filter the engine pushes to the scan of `sql`'s plan, if it pushes
    * one: its WHERE clause bound and optimized as a query's is, and
    * translated. Every column of an engine-written file is stored as its
    * engine value, so every one is comparable. */
  private def pushedFilter(sql: String, view: CatalogView): Option[org.apache.parquet.filter2.predicate.FilterPredicate] = {
    val catalog = new Catalog
    catalog.register("t", view)
    val plan =
      try LogicalOptimizer.optimize(CteResolver.resolve(LogicalBuilder.build(sql, catalog), ExecutionOptions.Default))
      catch { case e: Throwable if NonFatal(e) => return None }
    def find(p: LogicalPlan): Option[LogicalFilter] = p match {
      case f @ LogicalFilter(LogicalScan(_, _: ParquetReader, _), _) => Some(f)
      case other => other.children.iterator.flatMap(find).nextOption()
    }
    find(plan).flatMap(f => ParquetFilterTranslator.translate(f.predicate))
  }
}
