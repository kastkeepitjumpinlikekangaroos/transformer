package com.transformer.core

import java.io.{IOException, InputStream, OutputStream, UncheckedIOException}
import java.nio.CharBuffer
import java.nio.channels.{Channels, FileChannel}
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{AtomicMoveNotSupportedException, Files, LinkOption, Path, StandardCopyOption, StandardOpenOption}
import java.util.concurrent.atomic.LongAdder
import scala.jdk.CollectionConverters._

/** The one door every file the product opens, lists, makes, renames or
  * deletes goes through (plans/testing/26, W1): a CSV or parquet file read or
  * written, a spill run, a record, a job's own files, a SQL script. It routes
  * the operation, not the bytes: it opens a channel and hands it back, and the
  * reads and writes on it are the caller's, so no read or write gains a call.
  * Each operation is counted by its kind ([[count]]).
  *
  * Bytecode rule R13 (`bytecode/BytecodeRules.scala`) holds that no other
  * class of the product calls `Files`, `FileChannel.open` or a `java.io` file
  * stream to do any of these. Asking about a file (whether it exists, is a
  * directory, its size) is no operation and goes straight to `Files`.
  */
object IoDoor {

  /** What an operation does to a file. */
  sealed abstract class Op(val name: String)
  object Op {
    /** A file opened for reading. */
    case object Open extends Op("open")
    /** A file opened for writing: made, or emptied, or written in place. */
    case object Create extends Op("create")
    /** A directory's entries read. */
    case object List extends Op("list")
    /** A directory made, with any parent it lacks. */
    case object MakeDirectory extends Op("mkdir")
    /** A file renamed, replacing what had the new name. */
    case object Rename extends Op("rename")
    /** A file or an empty directory deleted. */
    case object Delete extends Op("delete")

    val All: Vector[Op] = Vector(Open, Create, List, MakeDirectory, Rename, Delete)
  }

  private val counts: Map[Op, LongAdder] = Op.All.iterator.map(_ -> new LongAdder).toMap

  /** How many operations of kind `op` this JVM has made through the door. */
  def count(op: Op): Long = counts(op).sum()

  /** `body`, the operation `op` on `path`, counted. */
  private def run[A](op: Op, path: Path)(body: => A): A = {
    counts(op).increment()
    body
  }

  // ---------------------------------------------------------------------------
  // Reading
  // ---------------------------------------------------------------------------

  /** `path` opened for reading. */
  def openRead(path: Path): FileChannel = run(Op.Open, path)(FileChannel.open(path, StandardOpenOption.READ))

  /** `path` opened for reading, as a stream: `Files.newInputStream`'s. */
  def inputStream(path: Path): InputStream = Channels.newInputStream(openRead(path))

  /** Every byte of `path`. */
  def readAllBytes(path: Path): Array[Byte] = run(Op.Open, path)(Files.readAllBytes(path))

  // ---------------------------------------------------------------------------
  // Writing
  // ---------------------------------------------------------------------------

  /** `path` opened for writing from its start: a new file, or with `replace`
    * the file there emptied first. */
  def create(path: Path, replace: Boolean): FileChannel = run(Op.Create, path)(
    if (replace) FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE)
    else FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))

  /** `path` opened for writing as a stream, the file there emptied first:
    * `Files.newOutputStream`'s. */
  def outputStream(path: Path): OutputStream = Channels.newOutputStream(create(path, replace = true))

  /** `path`, an existing file, opened to be read and written in place. */
  def openForUpdate(path: Path): FileChannel =
    run(Op.Create, path)(FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE))

  /** `text` as `target`'s whole content, in UTF-8, in one rename: written to
    * `<target>.tmp` beside it, then renamed over `target`, atomically where
    * the file system can (a run record). */
  def replace(target: Path, text: String): Unit =
    replace(target, text, target.resolveSibling(target.getFileName.toString + ".tmp"))

  /** `text` as `target`'s whole content, written to `tmp` and renamed over
    * `target`, as [[replace]] does. */
  def replace(target: Path, text: String, tmp: Path): Unit = {
    // As Files.writeString encodes: a character UTF-8 cannot hold, half of a
    // surrogate pair, throws rather than becoming '?'.
    val bytes = StandardCharsets.UTF_8.newEncoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .encode(CharBuffer.wrap(text))
    val channel = create(tmp, replace = true)
    try while (bytes.hasRemaining) { val _ = channel.write(bytes) }
    finally channel.close()
    renameReplacing(tmp, target)
  }

  // ---------------------------------------------------------------------------
  // Directories
  // ---------------------------------------------------------------------------

  /** `dir` made, with every parent it lacks; nothing when it is a directory
    * already. */
  def createDirectories(dir: Path): Path = run(Op.MakeDirectory, dir)(Files.createDirectories(dir))

  /** The entries of `dir`, in the order the file system gives them. */
  def list(dir: Path): Vector[Path] = run(Op.List, dir) {
    val s = Files.list(dir)
    try s.iterator().asScala.toVector finally s.close()
  }

  /** `start` and everything under it, a directory before what it holds, links
    * not followed. */
  def walk(start: Path): Vector[Path] = run(Op.List, start) {
    val s = Files.walk(start)
    try s.iterator().asScala.toVector
    catch { case e: UncheckedIOException => throw e.getCause }
    finally s.close()
  }

  // ---------------------------------------------------------------------------
  // Renames and deletes
  // ---------------------------------------------------------------------------

  /** `from` renamed to `to` in one step, replacing what `to` was: a staged
    * part's commit. */
  def rename(from: Path, to: Path): Unit = run(Op.Rename, from) {
    val _ = Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  /** `from` renamed to `to`, replacing it, atomically where the file system
    * can and as a plain replacing move where it cannot. */
  def renameReplacing(from: Path, to: Path): Unit = run(Op.Rename, from) {
    try { val _ = Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
    catch {
      case _: AtomicMoveNotSupportedException =>
        val _ = Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
    }
  }

  /** `path` deleted, a file or an empty directory; false when nothing was
    * there. */
  def deleteIfExists(path: Path): Boolean = run(Op.Delete, path)(Files.deleteIfExists(path))

  /** `path` and everything under it deleted, as far as each delete succeeds:
    * a file that cannot be deleted is left, and so is the directory holding
    * it. A directory that cannot be listed throws. A link is deleted, never
    * followed. */
  def deleteTree(path: Path): Unit = {
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) list(path).foreach(deleteTree)
    try { val _ = deleteIfExists(path) } catch { case _: IOException => () }
  }
}
