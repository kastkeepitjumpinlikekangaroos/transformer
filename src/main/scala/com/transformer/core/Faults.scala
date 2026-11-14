package com.transformer.core

import java.io.IOException
import java.nio.file.{FileSystemException, Path}
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Fault points: every place a run changes the disk, by name, where a test can
  * make the change fail. A run calls [[at]] just before each change: a
  * partition's staged file after its first batch, each rename that commits a
  * part, each record written (`Running`, final, `Failed`, `Skipped`), each file
  * deleted while a directory is cleared, the validation samples, `_perf.json`
  * and `job.json`. The calls are per file, never per row.
  *
  * Unarmed, [[at]] is one volatile read. Armed, the `nth` time its point is
  * reached it acts, once, as the [[Action]] says: [[Action.Throw]] and
  * [[Action.Enospc]] throw the `IOException` a failed write would, and
  * [[Action.Halt]] stops the JVM where it stands, so no `finally` block runs,
  * as a killed process stops: what the run wrote stays in the page cache, as
  * after a kill. A power cut would take what no sync had put on the disk, and
  * the engine syncs nothing (plans/testing/26, decision 1: syncing each
  * commit cost jaffle-shop 11 to 16%, so it is held), so a halt is no power
  * cut.
  *
  * One more point, [[Io]], is no place but a count: every operation the file
  * door makes ([[IoDoor]]: an open, a create, a listing, a directory made, a
  * rename, a delete, and while it is armed each read and write on a channel
  * the door opened), so `io:<n>:<action>` fails the nth operation of the JVM,
  * whatever it is, with what that operation raises (plans/testing/26, W2), as
  * SQLite's I/O-error loop fails the nth call. Unarmed, the door's operations
  * pass it with one volatile read, and the door hands back the JDK's channels
  * as they are.
  *
  * Armed two ways: in this JVM through [[arm]] (tests), or in a child JVM
  * through `-Dtransformer.fault=<point>:<n>:<action>` ([[Settings.Fault]]),
  * read once when this object loads, as `transformer.hash_zero` is
  * ([[KeyHash]]). A value that
  * names no point or action fails the run loudly rather than arming nothing.
  */
object Faults {

  /** A partition's staged part file, once its first batch is written. */
  val FirstBatch: String = "first-batch"
  /** A staged part renamed to its part name, as the write commits. */
  val Commit: String = "commit"
  /** The `Running` record that marks a directory before a run changes it. */
  val RunningRecord: String = "running-record"
  /** The final record, `Succeeded` or `ValidationFailed`: the commit. */
  val FinalRecord: String = "final-record"
  /** The `Failed` record of a task that failed. */
  val FailedRecord: String = "failed-record"
  /** The `Skipped` record of a task whose upstream failed. */
  val SkippedRecord: String = "skipped-record"
  /** A file deleted while a directory is cleared of an earlier run's files. */
  val ClearDelete: String = "clear-delete"
  /** A failed validation's sample rows, `_validation-<name>.csv`. */
  val ValidationSample: String = "validation-sample"
  /** A task's metrics, `_perf.json`. */
  val PerfRecord: String = "perf-record"
  /** The job's manifest, `job.json`. */
  val JobRecord: String = "job-record"

  /** Every point, in the order a run reaches them. */
  val Points: Vector[String] = Vector(RunningRecord, ClearDelete, FirstBatch, Commit, ValidationSample, PerfRecord,
    FinalRecord, FailedRecord, SkippedRecord, JobRecord)

  /** Every operation of the file door, counted while it is armed: no point
    * of [[Points]], which a run reaches by name. */
  val Io: String = "io"

  /** What an armed point does. Serializable, as an [[Arming]] is, so a test
    * can hand one to a child JVM. */
  sealed abstract class Action(val name: String) extends Serializable
  object Action {
    /** An `IOException` naming the point. */
    case object Throw extends Action("throw")
    /** An `IOException` reading `No space left on device`, as a full disk's
      * write fails. */
    case object Enospc extends Action("enospc")
    /** `Runtime.halt`: the JVM stops at once, no `finally` block runs. */
    case object Halt extends Action("halt")
    /** At [[Io]]: a read or a write comes back short, with fewer bytes than
      * it was given room for, as a channel's read and write may; any other
      * operation goes on. */
    case object Short extends Action("short")
    /** An `OutOfMemoryError`, as a JVM whose heap ran out throws wherever it
      * stands: the stop path a test cannot reach by running out of heap on
      * purpose (plans/testing/26, W6). */
    case object Oom extends Action("oom")

    val All: Vector[Action] = Vector(Throw, Enospc, Halt, Short, Oom)
  }

  /** The exit status of a JVM a [[Action.Halt]] stopped. */
  val HaltStatus: Int = 113

  /** `action` the `nth` time `point` is reached, counting from 1. */
  final case class Arming(point: String, nth: Int, action: Action) {
    require(Points.contains(point) || point == Io,
      s"${Settings.Fault.property}: no fault point is named '$point'; the points are ${(Points :+ Io).mkString(", ")}")
    require(nth >= 1, s"${Settings.Fault.property}: a point is reached for the first time at 1, not $nth")
    require(action != Action.Short || point == Io,
      s"${Settings.Fault.property}: a read or a write comes back short at $Io, not at '$point'")

    override def toString: String = s"$point:$nth:${action.name}"
  }

  object Arming {
    /** `<point>:<n>:<action>`, as [[Settings.Fault]] holds it. */
    def parse(text: String): Arming = text.split(':') match {
      case Array(point, n, action) =>
        val a = Action.All.find(_.name == action.toLowerCase(Locale.ROOT)).getOrElse(throw new IllegalArgumentException(
          s"${Settings.Fault.property}: no fault action is named '$action'; the actions are ${Action.All.map(_.name).mkString(", ")}"))
        val nth = n.toIntOption.getOrElse(throw new IllegalArgumentException(
          s"${Settings.Fault.property}: '$n' is no count of times a point is reached"))
        Arming(point, nth, a)
      case _ => throw new IllegalArgumentException(s"${Settings.Fault.property} must be <point>:<n>:<action>, not '$text'")
    }
  }

  /** The operation [[Io]] acted at: `op` on `path`. */
  final case class IoHit(op: IoDoor.Op, path: Path) {
    override def toString: String = s"${op.name} $path"
  }

  /** An arming and how often its point has been reached; at [[Io]], each
    * kind of operation counted too, and the one it acted at. */
  private final class Armed(val arming: Arming) {
    val reached = new AtomicInteger()
    @volatile var fired: Boolean = false
    val kinds: Array[AtomicInteger] = Array.fill(IoDoor.Op.Counted.length)(new AtomicInteger())
    @volatile var hit: IoHit = null
  }

  @volatile private var armed: Armed =
    Settings.Fault.get.map(p => new Armed(Arming.parse(p))).orNull

  /** A run is about to change the disk at `point`. */
  def at(point: String): Unit = {
    val a = armed
    if (a != null && a.arming.point == point && a.reached.incrementAndGet() == a.arming.nth) fire(a)
  }

  private def fire(a: Armed): Unit = {
    a.fired = true
    a.arming.action match {
      case Action.Throw => throw new IOException(s"Injected fault at ${a.arming}")
      case Action.Enospc => throw new IOException("No space left on device")
      case Action.Halt => halt(a.arming.toString)
      case Action.Short => ()
      case Action.Oom => throw new OutOfMemoryError(s"Injected fault at ${a.arming}")
    }
  }

  private def halt(where: String): Unit = {
    System.err.println(s"Injected fault at $where: halting")
    System.err.flush()
    Runtime.getRuntime.halt(HaltStatus)
  }

  /** Whether [[Io]] is armed: the door hands back channels that count their
    * reads and writes then. */
  def ioArmed: Boolean = { val a = armed; a != null && a.arming.point == Io }

  /** The door is about to make `op` on `path`. Armed at [[Io]], the nth call
    * acts: [[Action.Throw]] throws what the operation itself raises
    * ([[IoDoor.injected]]: an open finds no file, a create, a directory made
    * or a write finds the disk full, a listing, a rename or a delete is
    * denied, a read meets an I/O error), [[Action.Enospc]] a full disk
    * whatever the operation, [[Action.Halt]] halts, and [[Action.Short]]
    * returns true, for a read or a write to come back short. */
  def io(op: IoDoor.Op, path: Path): Boolean = {
    val a = armed
    if (a == null || a.arming.point != Io) false
    else {
      a.kinds(IoDoor.Op.Counted.indexOf(op)).incrementAndGet()
      if (a.reached.incrementAndGet() != a.arming.nth) false
      else {
        a.fired = true
        a.hit = IoHit(op, path)
        a.arming.action match {
          case Action.Throw => throw IoDoor.injected(op, path)
          case Action.Enospc => throw new FileSystemException(path.toString, null, "No space left on device")
          case Action.Halt => halt(s"${a.arming} (${a.hit})"); false
          case Action.Short => op == IoDoor.Op.Read || op == IoDoor.Op.Write
          case Action.Oom => throw new OutOfMemoryError(s"Injected fault at ${a.arming} (${a.hit})")
        }
      }
    }
  }

  /** The operation [[Io]] acted at, once it has. */
  def ioHit: Option[IoHit] = { val a = armed; if (a == null) None else Option(a.hit) }

  /** How many operations of each kind the door has made since [[Io]] was
    * armed. */
  def ioKinds: Map[IoDoor.Op, Int] = {
    val a = armed
    if (a == null || a.arming.point != Io) Map.empty
    else IoDoor.Op.Counted.indices.map(i => IoDoor.Op.Counted(i) -> a.kinds(i).get).filter(_._2 > 0).toMap
  }

  /** Arm `arming` in this JVM, replacing what was armed. */
  def arm(arming: Arming): Unit = armed = new Armed(arming)

  /** Arm nothing. */
  def disarm(): Unit = armed = null

  /** Whether the point armed now has acted. */
  def fired: Boolean = { val a = armed; a != null && a.fired }

  /** How often the point armed now has been reached since it was armed. */
  def reached: Int = { val a = armed; if (a == null) 0 else a.reached.get }
}
