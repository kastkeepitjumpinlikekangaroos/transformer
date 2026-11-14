package com.transformer.core

import java.io.{IOException, InputStream, InterruptedIOException, OutputStream, UncheckedIOException}
import java.nio.CharBuffer
import java.nio.channels.{Channels, ClosedChannelException, FileChannel}
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{AccessDeniedException, AtomicMoveNotSupportedException, DirectoryNotEmptyException,
  FileAlreadyExistsException, FileSystemException, FileSystemLoopException, Files, LinkOption, NoSuchFileException,
  NotDirectoryException, Path, StandardCopyOption, StandardOpenOption}
import java.util.Locale
import java.util.concurrent.atomic.LongAdder
import scala.jdk.CollectionConverters._

/** The one door every file the product opens, lists, makes, renames or
  * deletes goes through (plans/testing/26, W1): a CSV or parquet file read or
  * written, a spill run, a record, a job's own files, a SQL script. It routes
  * the operation, not the bytes: it opens a channel and hands it back, and the
  * reads and writes on it are the caller's, so no read or write gains a call.
  * Each operation is counted by its kind ([[count]]). One that fails throws
  * a [[FileFailure]], saying what was being done, to which file, and why: the
  * JDK's own exceptions name the path alone, so a read-only output directory
  * failed a task with `relout/t/_run.json.tmp` and nothing else
  * (plans/testing/26, W3). A read or a write on a channel the door opened
  * is the caller's, which says its failure the same way ([[failed]]).
  *
  * Bytecode rule R13 (`bytecode/BytecodeRules.scala`) holds that no other
  * class of the product calls `Files`, `FileChannel.open` or a `java.io` file
  * stream to do any of these. Asking about a file (whether it exists, is a
  * directory, its size) is no operation and goes straight to `Files`.
  */
object IoDoor {

  /** What an operation does to a file, `verb` as its failure says it. */
  sealed abstract class Op(val name: String, val verb: String)
  object Op {
    /** A file opened for reading. */
    case object Open extends Op("open", "read")
    /** A file opened for writing: made, or emptied, or written in place. */
    case object Create extends Op("create", "write")
    /** A directory's entries read. */
    case object List extends Op("list", "list")
    /** A directory made, with any parent it lacks. */
    case object MakeDirectory extends Op("mkdir", "create the directory")
    /** A file renamed, replacing what had the new name. */
    case object Rename extends Op("rename", "rename")
    /** A file or an empty directory deleted. */
    case object Delete extends Op("delete", "delete")
    /** Bytes read from a channel the door opened: the caller's call. */
    case object Read extends Op("read", "read")
    /** Bytes written to a channel the door opened: the caller's call. */
    case object Write extends Op("write", "write")

    /** The operations the door makes, each counted. */
    val All: Vector[Op] = Vector(Open, Create, List, MakeDirectory, Rename, Delete)
  }

  /** A file operation that failed: `op` on `path` (renamed to `to`), and
    * why, the JDK's exception its cause. */
  final class FileFailure private[IoDoor] (val op: Op, val path: Path, val to: Option[Path], val reason: String,
      cause: Throwable)
      extends IOException(s"cannot ${op.verb} $path${to.fold("")(t => s" to $t")}: $reason", cause)

  /** `e`, which `op` on `path` threw, as a [[FileFailure]] saying so. One
    * already is one, and an interruption, a channel another thread closed or
    * text the charset cannot hold is no failure of the file, and stays as it
    * is. */
  def failed(op: Op, path: Path, e: Throwable): Throwable = failed(op, path, None, e)

  private def failed(op: Op, path: Path, to: Option[Path], e: Throwable): Throwable = e match {
    case u: UncheckedIOException if u.getCause != null => failed(op, path, to, u.getCause)
    case _: FileFailure | _: ClosedChannelException | _: InterruptedIOException | _: CharacterCodingException => e
    case io: IOException => new FileFailure(op, path, to, reasonOf(io), io)
    case _ => e
  }

  /** Why the JDK's `e` says an operation failed, in words. */
  def reasonOf(e: IOException): String = e match {
    case _: NoSuchFileException => "no such file or directory"
    case _: AccessDeniedException => "permission denied"
    case _: FileAlreadyExistsException => "a file of that name is there already"
    case _: DirectoryNotEmptyException => "the directory is not empty"
    case _: NotDirectoryException => "not a directory"
    case _: FileSystemLoopException => "its links form a cycle"
    case f: FileSystemException if f.getReason != null && f.getReason.nonEmpty => lowerFirst(f.getReason)
    case _ if e.getMessage != null && e.getMessage.nonEmpty => lowerFirst(e.getMessage)
    case _ => e.getClass.getSimpleName
  }

  /** `s` with its first letter lower case, unless the second is upper case
    * too (an abbreviation). */
  private def lowerFirst(s: String): String =
    if (s.length > 1 && Character.isUpperCase(s.charAt(0)) && !Character.isUpperCase(s.charAt(1)))
      s.substring(0, 1).toLowerCase(Locale.ROOT) + s.substring(1)
    else s

  private val counts: Map[Op, LongAdder] = Op.All.iterator.map(_ -> new LongAdder).toMap

  /** How many operations of kind `op` this JVM has made through the door. */
  def count(op: Op): Long = counts(op).sum()

  /** `body`, the operation `op` on `path` (renamed to `to`), counted; a
    * failure throws as a [[FileFailure]]. */
  private def run[A](op: Op, path: Path, to: Path = null)(body: => A): A = {
    counts(op).increment()
    try body
    catch { case e @ (_: IOException | _: UncheckedIOException) => throw failed(op, path, Option(to), e) }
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
    try {
      try while (bytes.hasRemaining) { val _ = channel.write(bytes) }
      catch { case e: IOException => throw failed(Op.Write, tmp, e) }
    } finally channel.close()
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
    try s.iterator().asScala.toVector finally s.close()
  }

  // ---------------------------------------------------------------------------
  // Renames and deletes
  // ---------------------------------------------------------------------------

  /** `from` renamed to `to` in one step, replacing what `to` was: a staged
    * part's commit. */
  def rename(from: Path, to: Path): Unit = run(Op.Rename, from, to) {
    val _ = Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  /** `from` renamed to `to`, replacing it, atomically where the file system
    * can and as a plain replacing move where it cannot. */
  def renameReplacing(from: Path, to: Path): Unit = run(Op.Rename, from, to) {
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
