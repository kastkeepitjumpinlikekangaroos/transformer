package com.transformer.fuzz.oracle

import com.transformer.fuzz.ParquetMutants
import com.transformer.fuzz.ParquetMutants.Mutant
import com.transformer.read.parquet.ParquetReader

import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path}
import java.util.concurrent.{Callable, ExecutorService, Executors, TimeUnit, TimeoutException}
import scala.util.control.NonFatal

/** What reading a mutated parquet file may do (plans/testing/23, W3): end in
  * rows, or in the reader's refusal ([[ParquetRefusal]]), within
  * [[TimeLimitSeconds]] and with every thread of the JVM allocating less
  * than [[AllocationBound]]; never another throwable, never a hang. A file
  * with no CRC has no check of its values, so a mutant may read as other
  * rows (decision 2 of plans/testing/23); a mutant whose every changed byte
  * lies in the bytes of pages that carry a CRC must be refused, and one that
  * changed nothing must read.
  */
object ParquetMutation {

  /** Ten times the slowest read of a mutant the survey's audit measured
    * (1.5 s, of 4,800); this property's slowest is a few milliseconds. */
  val TimeLimitSeconds: Long = 15L

  /** An order of magnitude past the most a read of a mutant allocated on
    * every thread once each check held its size (12 MB over 12,000 mutants,
    * plans/testing/23, W1); a read allocated up to 17 GB before. */
  val AllocationBound: Long = 128L << 20

  /** How a read ended, and the checks of the reader's that refused it, by
    * the guard each names ([[guardsOf]]). */
  final case class Outcome(rows: Option[Long], guards: Seq[String], allocated: Long, millis: Long)

  private lazy val threads = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  /** The bytes every live thread has allocated. */
  def allocated(): Long = threads.getThreadAllocatedBytes(threads.getAllThreadIds).iterator.filter(_ > 0).sum

  @volatile private var reader: ExecutorService = newReader()

  private def newReader(): ExecutorService = Executors.newSingleThreadExecutor { (r: Runnable) =>
    val t = new Thread(r, "parquet-mutation-read"); t.setDaemon(true); t
  }

  /** Every row of every partition of the file at `file`, as a view reads it. */
  def readAll(file: Path): Long = {
    val view = ParquetReader.fromPath(file.toString)
    var n = 0L
    (0 until view.numPartitions).foreach { p =>
      val it = view.readPartition(p)
      while (it.hasNext) n += it.next().numRows
    }
    n
  }

  /** Read `m` and hold it to the rule; throws `AssertionError` naming the
    * mutant on a read that breaks it. */
  def check(m: Mutant): Outcome = {
    val (bytes, changed) = ParquetMutants(m)
    val dir = Files.createTempDirectory("parquet-mutant-")
    val file = dir.resolve("mutant.parquet")
    try {
      Files.write(file, bytes)
      val before = allocated()
      val started = System.nanoTime
      val f = reader.submit(new Callable[Either[Throwable, Long]] {
        def call(): Either[Throwable, Long] = try Right(readAll(file)) catch { case e: Throwable => Left(e) }
      })
      val result =
        try f.get(TimeLimitSeconds, TimeUnit.SECONDS)
        catch {
          case _: TimeoutException =>
            f.cancel(true)
            reader.shutdownNow()
            reader = newReader()
            throw new AssertionError(s"[parquet-mutation] not read or refused within $TimeLimitSeconds s: $m")
        }
      val millis = (System.nanoTime - started) / 1000000
      val spent = allocated() - before
      def violation(why: String, cause: Throwable = null): Nothing = {
        val e = new AssertionError(s"[parquet-mutation] $why\n  mutant = $m\n  allocated = $spent bytes, $millis ms")
        if (cause != null) e.initCause(cause)
        throw e
      }
      if (spent > AllocationBound) violation(s"every thread allocated $spent bytes reading it, past $AllocationBound")
      val layout = ParquetMutants.layoutOf(m.source)
      result match {
        case Right(rows) =>
          changed.foreach { c =>
            if (c.nonEmpty && c.forall(i => layout.pages.exists { case (from, until, crc) => crc && i >= from && i < until }))
              violation(s"read $rows rows, where every byte it changed lies in pages that carry a CRC")
          }
          Outcome(Some(rows), Nil, spent, millis)
        case Left(e) =>
          if (changed.contains(Set.empty)) violation("refused, where it changed no byte of a file that reads", e)
          ParquetRefusal.problems(file, e).foreach(p => violation(p, e))
          Outcome(None, guardsOf(e), spent, millis)
      }
    } finally {
      Files.deleteIfExists(file)
      Files.deleteIfExists(dir)
    }
  }

  /** The checks of the reader's that refused a file, by the guard each
    * names: a page check's (`ParquetReader.Malformed`), the footer walk's
    * (`footer <guard>`), the page ceiling, a CRC; `library` when none did and
    * parquet-mr's own failure, or a decoder's, is the cause. */
  def guardsOf(e: Throwable): Seq[String] = {
    val all = CleanRejection.causes(e).flatMap(t => t +: t.getSuppressed.toSeq)
    // The footer walk's failure and the ceiling's are the reader's own,
    // named by their classes, which are private to the reader's package.
    def guard(t: Throwable): String = t.getClass.getMethod("guard").invoke(t).asInstanceOf[String]
    val named = all.collect {
      case m: ParquetReader.Malformed => m.guard
      case t if t.getClass.getName == "com.transformer.read.parquet.CompactThrift$Malformed" => s"footer ${guard(t)}"
      case t if t.getClass.getName == "com.transformer.read.parquet.PageCodecs$PastCeiling" => "ceiling"
    }
    if (named.nonEmpty) named.distinct
    else if (String.valueOf(e.getMessage).contains("does not match its checksum")) Seq("checksum")
    else if (e.isInstanceOf[ParquetReader.OutOfRange]) Seq("value out of range")
    else Seq("library")
  }

  /** Delete `dir` and what it holds. */
  def deleteQuietly(dir: Path): Unit =
    try ParquetDifferential.deleteRecursively(dir) catch { case NonFatal(_) => () }
}

/** The rule every refusal of a parquet file keeps. */
object ParquetRefusal {

  /** What a library's failure shows: its classes, its code, Thrift's dump of
    * a struct. */
  val LibraryWords: Seq[String] = Seq("org.apache", "shaded.", "java.", "Exception", "Cannot invoke", "Struct:")

  /** What is wrong with `thrown` as the refusal of `file`: anything but an
    * `IllegalArgumentException` (or an `ArithmeticException`, a value past
    * what the engine holds) whose message starts `Parquet file '<file>'`, the
    * path the reader was given, which a glob may have made absolute, and
    * holds, outside the names it quotes from the file, none of
    * [[LibraryWords]], no bare `null` and none of the clean-rejection rule's
    * internal markers. */
  def problems(file: Path, thrown: Throwable): Option[String] = {
    val msg = thrown.getMessage
    val unquoted = if (msg == null) "" else msg.replaceAll("'[^']*'", "''")
    if (!thrown.isInstanceOf[IllegalArgumentException] && !thrown.isInstanceOf[ArithmeticException])
      Some(s"refused with an internal exception class, ${thrown.getClass.getName}: $msg")
    else if (msg == null || msg.trim.isEmpty) Some("refused with no message")
    else if (!msg.startsWith("Parquet file '") || !msg.drop("Parquet file '".length).takeWhile(_ != '\'').endsWith(file.toString))
      Some(s"the refusal does not name the file first: $msg")
    else LibraryWords.find(unquoted.contains).map(w => s"the refusal shows '$w': $msg")
      .orElse(if ("""\bnull\b""".r.findFirstIn(unquoted).isDefined) Some(s"the refusal holds a bare null: $msg") else None)
      .orElse(CleanRejection.leaks("", unquoted).headOption.map(l => s"the refusal carries $l: $msg"))
  }
}
