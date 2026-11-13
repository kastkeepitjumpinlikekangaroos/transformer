package com.transformer.sql.plan

import java.util.concurrent.atomic.LongAdder

/** How many batches each fast path of the expression kernels took in this
  * JVM, a family at a time: read only by tests, which guard that a corpus
  * reaches each family, so that a check comparing a fast path with the
  * general path it stands for compares something (plans/testing/27, W2: the
  * slt `literals-as-columns` mode and `fuzz:literals_as_columns_fuzz_test`
  * feed each the general path's input as well). One `LongAdder` increment a
  * batch, where a family's loop does a batch's work.
  *
  * A new fast path for a constant or a column of no NULL is a family here,
  * with its guard and the form that feeds its general twin
  * (docs/extending.md, "Add an expression kernel"). */
object Kernels {

  sealed abstract class Family(val id: Int, val name: String) {
    override def toString: String = name
  }

  object Family {
    /** A column compared with a constant ([[VecOps.compareScalar]]). */
    case object CompareScalar extends Family(0, "compareScalar")
    /** An INT, BIGINT or FLOAT column widened to DOUBLE as it is compared
      * with a constant ([[VecOps.compareWidenedScalar]]). */
    case object CompareWidenedScalar extends Family(1, "compareWidenedScalar")
    /** A string column answered once a distinct `String` instance
      * ([[VecOps.answerByInstance]]): a comparison with a constant and a
      * LIKE of a constant pattern. */
    case object AnswerByInstance extends Family(2, "answerByInstance")
    /** A constant LIKE pattern matched as literal text between `%`s
      * ([[LikeExpr.Segments]]). */
    case object LikeSegments extends Family(3, "LIKE Segments")
    /** A CAST of a constant worked out once and spread over the batch
      * ([[CastExpr]]'s `folded`). */
    case object FoldedCast extends Family(4, "a folded CAST")
    /** An IN list of constants as a set built once a batch
      * ([[InListExpr]]). */
    case object HoistedIn extends Family(5, "a hoisted IN set")
    /** Arithmetic over two columns with no NULL in the batch's rows, which
      * asks nothing of a row (`VecOps.arith`). */
    case object NoNullArithmetic extends Family(6, "a no-NULL loop")

    val All: Seq[Family] =
      Seq(CompareScalar, CompareWidenedScalar, AnswerByInstance, LikeSegments, FoldedCast, HoistedIn, NoNullArithmetic)
  }

  private val counts: Array[LongAdder] = Array.fill(Family.All.size)(new LongAdder)

  /** One batch through `f`. */
  def reached(f: Family): Unit = counts(f.id).increment()

  /** The batches each family took in this JVM so far. */
  def snapshot(): Map[Family, Long] = Family.All.map(f => f -> counts(f.id).sum).toMap

  /** The batches each family took between two snapshots. */
  def since(before: Map[Family, Long]): Map[Family, Long] =
    snapshot().map { case (f, n) => f -> (n - before.getOrElse(f, 0L)) }
}
