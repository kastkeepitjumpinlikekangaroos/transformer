package com.transformer.core

import org.junit.Assert._
import org.junit.Test

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, StandardCharsets}
import java.nio.file.{Files, Path}

/** The file door ([[IoDoor]], plans/testing/26 W1): each operation does what
  * the `Files` call it stands for did, and is counted under its kind.
  * Bytecode rule R13 (`bytecode:bytecode_rules_test`) holds that nothing else
  * opens, lists, makes, renames or deletes a file. */
class IoDoorTest {

  private val dir: Path = Files.createTempDirectory("io-door-")

  /** How many operations of each kind `body` made. */
  private def counted(body: => Unit): Map[IoDoor.Op, Long] = {
    val before = IoDoor.Op.All.map(op => op -> IoDoor.count(op)).toMap
    body
    IoDoor.Op.All.map(op => op -> (IoDoor.count(op) - before(op))).filter(_._2 != 0).toMap
  }

  private def utf8(path: Path): String = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)

  @Test def eachOperationIsCountedUnderItsKind(): Unit = {
    import IoDoor.Op._
    val sub = dir.resolve("a").resolve("b")
    assertEquals(Map(MakeDirectory -> 1L), counted { val _ = IoDoor.createDirectories(sub) })
    val f = sub.resolve("f.txt")
    assertEquals(Map(Create -> 1L), counted {
      val out = IoDoor.outputStream(f)
      try out.write("hello".getBytes(StandardCharsets.UTF_8)) finally out.close()
    })
    assertEquals(Map(Open -> 1L), counted {
      val ch = IoDoor.openRead(f)
      try assertEquals(5L, ch.size) finally ch.close()
    })
    assertEquals(Map(Open -> 1L), counted { assertEquals("hello", new String(IoDoor.readAllBytes(f), StandardCharsets.UTF_8)) })
    assertEquals(Map(Open -> 1L), counted {
      val in = IoDoor.inputStream(f)
      try assertEquals('h'.toInt, in.read()) finally in.close()
    })
    assertEquals(Map(Create -> 1L), counted {
      val ch = IoDoor.openForUpdate(f)
      try { val _ = ch.write(ByteBuffer.wrap("J".getBytes(StandardCharsets.UTF_8)), 0L) } finally ch.close()
    })
    assertEquals("Jello", utf8(f))
    assertEquals(Map(List -> 1L), counted { assertEquals(Vector(f), IoDoor.list(sub)) })
    assertEquals(Map(List -> 1L), counted { assertEquals(Vector(dir.resolve("a"), sub, f), IoDoor.walk(dir.resolve("a"))) })
    val g = sub.resolve("g.txt")
    assertEquals(Map(Rename -> 1L), counted(IoDoor.rename(f, g)))
    assertFalse(Files.exists(f))
    assertEquals(Map(Create -> 1L, Rename -> 1L), counted(IoDoor.replace(g, "replaced")))
    assertEquals("replaced", utf8(g))
    assertEquals(Map(Delete -> 1L), counted(assertTrue(IoDoor.deleteIfExists(g))))
    assertEquals(Map(Delete -> 1L), counted(assertFalse(IoDoor.deleteIfExists(g))))
  }

  /** A file created new refuses one that is there; one replaced is emptied
    * first. */
  @Test def createIsNewOrEmptiedFirst(): Unit = {
    val f = dir.resolve("c.bin")
    Files.write(f, Array[Byte](1, 2, 3))
    val there = assertThrows(classOf[IoDoor.FileFailure], () => IoDoor.create(f, replace = false).close())
    assertEquals(s"cannot write $f: a file of that name is there already", there.getMessage)
    assertTrue(there.getCause.isInstanceOf[java.nio.file.FileAlreadyExistsException])
    val ch = IoDoor.create(f, replace = true)
    try { val _ = ch.write(ByteBuffer.wrap(Array[Byte](9))) } finally ch.close()
    assertArrayEquals(Array[Byte](9), Files.readAllBytes(f))
  }

  /** `replace` writes the whole text in UTF-8 through `<target>.tmp`, which it
    * leaves nowhere; text UTF-8 cannot hold throws, as `Files.writeString`
    * did, and leaves the target as it was. */
  @Test def replaceWritesTheWholeTextInOneRename(): Unit = {
    val f = dir.resolve("_run.json")
    IoDoor.replace(f, "first " + 0xe9.toChar)
    IoDoor.replace(f, "second")
    assertEquals("second", utf8(f))
    assertEquals(Vector(f), IoDoor.list(dir).filter(_.getFileName.toString.startsWith("_run")))
    val lone = "half of a pair " + 0xd800.toChar
    assertThrows(classOf[CharacterCodingException], () => IoDoor.replace(f, lone))
    assertEquals("second", utf8(f))
    val tmp = dir.resolve(".named.tmp")
    IoDoor.replace(dir.resolve("named"), "by its own temp", tmp)
    assertFalse(Files.exists(tmp))
    assertEquals("by its own temp", utf8(dir.resolve("named")))
  }

  /** `deleteTree` deletes a tree, and a link in it rather than what the link
    * names. */
  @Test def deleteTreeDeletesALinkNotWhatItNames(): Unit = {
    val outside = Files.createDirectories(dir.resolve("outside"))
    Files.writeString(outside.resolve("keep.txt"), "kept")
    val tree = Files.createDirectories(dir.resolve("tree").resolve("deep"))
    Files.writeString(tree.resolve("x.txt"), "x")
    Files.createSymbolicLink(tree.resolve("link"), outside)
    IoDoor.deleteTree(dir.resolve("tree"))
    assertFalse(Files.exists(dir.resolve("tree")))
    assertEquals("kept", utf8(outside.resolve("keep.txt")))
    IoDoor.deleteTree(dir.resolve("nothing-here"))
  }

  /** A failed operation says what was being done, to which file, and why
    * (plans/testing/26, W3): the JDK's own exception, its cause, names the
    * path alone. A walk's unchecked failure is said the same way. */
  @Test def aFailureSaysTheOperationTheFileAndWhy(): Unit = {
    val absent = dir.resolve("absent")
    def failure(body: => Any): IoDoor.FileFailure = assertThrows(classOf[IoDoor.FileFailure], () => { val _ = body })
    val walked = failure(IoDoor.walk(absent))
    assertEquals(s"cannot list $absent: no such file or directory", walked.getMessage)
    assertTrue(walked.getCause.isInstanceOf[java.nio.file.NoSuchFileException])
    assertEquals(s"cannot list $absent: no such file or directory", failure(IoDoor.list(absent)).getMessage)
    assertEquals(s"cannot read $absent: no such file or directory", failure(IoDoor.openRead(absent)).getMessage)
    assertEquals(s"cannot rename $absent to ${dir.resolve("b")}: no such file or directory",
      failure(IoDoor.rename(absent, dir.resolve("b"))).getMessage)
    val file = dir.resolve("plain")
    Files.writeString(file, "x")
    assertEquals(s"cannot create the directory ${file.resolve("d")}: not a directory",
      failure(IoDoor.createDirectories(file.resolve("d"))).getMessage)
    // A directory where a file is read: the JDK says "Is a directory".
    assertEquals(s"cannot read $dir: is a directory", failure(TextFile.read(dir)).getMessage)
    val full = new java.nio.file.FileSystemException(file.toString, null, "No space left on device")
    assertEquals(s"cannot write $file: no space left on device", IoDoor.failed(IoDoor.Op.Write, file, full).getMessage)
    val interrupted = new java.nio.channels.ClosedByInterruptException
    assertSame("an interruption stays as it is", interrupted, IoDoor.failed(IoDoor.Op.Read, file, interrupted))
  }

  /** `transformer.fault=io:<n>:<action>` (plans/testing/26, W2): armed, every
    * operation of the door is counted, and so is each read and write on a
    * channel it opened; the nth fails as that operation fails, through the
    * door's words, or a read or a write comes back short. Unarmed, the
    * door hands back the JDK's own channel. */
  @Test def theNthOperationFailsAsThatOperationDoes(): Unit = {
    val f = dir.resolve("counted.bin")
    Files.write(f, Array.tabulate[Byte](64)(_.toByte))
    assertEquals("unarmed, the JDK's channel", "sun.nio.ch.FileChannelImpl", { val c = IoDoor.openRead(f); try c.getClass.getName finally c.close() })
    def run(): Unit = {
      val c = IoDoor.openRead(f)
      try { val _ = c.read(ByteBuffer.allocate(16), 0L) } finally c.close()
      val w = IoDoor.create(dir.resolve("out.bin"), replace = true)
      try { val _ = w.write(ByteBuffer.wrap(Array[Byte](1, 2, 3, 4))) } finally w.close()
      val _ = IoDoor.list(dir)
    }
    Faults.arm(Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Throw))
    try {
      run()
      import IoDoor.Op._
      assertEquals(Map(Open -> 1, Read -> 1, Create -> 1, Write -> 1, List -> 1), Faults.ioKinds)
      assertEquals(5, Faults.reached)
    } finally Faults.disarm()
    def thrownAt(n: Int): Throwable = {
      Faults.arm(Faults.Arming(Faults.Io, n, Faults.Action.Throw))
      try assertThrows(classOf[java.io.IOException], () => run()) finally Faults.disarm()
    }
    assertEquals(s"cannot read $f: no such file or directory", thrownAt(1).getMessage)
    // A read on a channel the door opened is the caller's, which says it.
    assertEquals("Input/output error", thrownAt(2).getMessage)
    assertEquals(s"cannot write ${dir.resolve("out.bin")}: no space left on device", thrownAt(3).getMessage)
    assertEquals("No space left on device", thrownAt(4).getMessage)
    assertEquals(s"cannot list $dir: permission denied", thrownAt(5).getMessage)
    // Short: the read gives half what it had room for, and so does the write.
    Faults.arm(Faults.Arming(Faults.Io, 2, Faults.Action.Short))
    try {
      val c = IoDoor.openRead(f)
      try assertEquals(8, c.read(ByteBuffer.allocate(16), 0L)) finally c.close()
    } finally Faults.disarm()
    Faults.arm(Faults.Arming(Faults.Io, 2, Faults.Action.Short))
    try {
      val w = IoDoor.create(dir.resolve("short.bin"), replace = true)
      try assertEquals(2, w.write(ByteBuffer.wrap(Array[Byte](1, 2, 3, 4)))) finally w.close()
      assertEquals(Some(Faults.IoHit(IoDoor.Op.Write, dir.resolve("short.bin"))), Faults.ioHit)
    } finally Faults.disarm()
    assertEquals(Faults.Arming(Faults.Io, 7, Faults.Action.Short), Faults.Arming.parse("io:7:short"))
    assertThrows(classOf[IllegalArgumentException], () => Faults.Arming(Faults.FirstBatch, 1, Faults.Action.Short))
  }

  /** While the io fault is armed the door hands back its counting channel,
    * which is the JDK's for every call the engine makes and every call it
    * does not: a gathering write and a scattering read count as one operation
    * each, and position, truncate, force, transfer, map and lock are the inner
    * channel's own. A short read at the file's end leaves the buffer where it
    * was. (plans/testing/33, W2: no test made these calls.) */
  @Test def theCountingChannelIsTheJdksForEveryCall(): Unit = {
    val f = dir.resolve("whole.bin")
    Files.write(f, Array.tabulate[Byte](32)(_.toByte))
    Faults.arm(Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Throw))
    try {
      val c = IoDoor.openForUpdate(f)
      try {
        assertEquals("com.transformer.core.CountedChannel", c.getClass.getName)
        assertEquals(c, c.position(28L))
        assertEquals(4L, c.write(Array(ByteBuffer.wrap(Array[Byte](9, 9)), ByteBuffer.wrap(Array[Byte](8, 8))), 0, 2))
        assertEquals(32L, c.size())
        val parts = Array(ByteBuffer.allocate(2), ByteBuffer.allocate(2))
        assertEquals(c, c.position(28L))
        assertEquals(4L, c.read(parts, 0, 2))
        assertEquals(Seq[Byte](9, 9, 8, 8), parts.toSeq.flatMap(_.array.toSeq))
        assertEquals(c, c.truncate(16L))
        assertEquals(16L, c.size())
        c.force(true)
        val copy = dir.resolve("copy.bin")
        val out = java.nio.channels.FileChannel.open(copy, java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.READ)
        try {
          assertEquals(16L, c.transferTo(0L, 16L, out))
          val _ = out.position(0L)
          assertEquals(16L, c.transferFrom(out, 16L, 16L))
        } finally out.close()
        assertEquals(32L, c.size())
        val mapped = c.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0L, 4L)
        assertEquals(3.toByte, mapped.get(3))
        val lock = c.lock(0L, 4L, false)
        try assertTrue(lock.isValid) finally lock.release()
        val tried = c.tryLock(4L, 4L, false)
        try assertTrue(tried.isValid) finally tried.release()
      } finally c.close()
      assertEquals(Seq[Byte](0, 1, 2, 3), Files.readAllBytes(f).take(4).toSeq)
    } finally Faults.disarm()
    Faults.arm(Faults.Arming(Faults.Io, 2, Faults.Action.Short))
    try {
      val c = IoDoor.openRead(f)
      try {
        val buf = ByteBuffer.allocate(8)
        assertEquals(-1, c.read(buf, 100L))
        assertEquals("a read at the end moves nothing", 0, buf.position)
      } finally c.close()
    } finally Faults.disarm()
  }

  /** `transformer.fault` read as `<point>:<n>:<action>`, and refused naming
    * the setting and the part it cannot read: an action no fault has, a count
    * that is no number, a value of other parts. (plans/testing/33, W2: no test
    * wrote one wrong.) */
  @Test def aFaultSettingItCannotReadIsRefusedNamingThePart(): Unit = {
    def refused(text: String): String =
      assertThrows(classOf[IllegalArgumentException], () => { val _ = Faults.Arming.parse(text) }).getMessage
    assertTrue(refused("io:3:explode"), refused("io:3:explode").contains("no fault action is named 'explode'"))
    assertTrue(refused("io:three:throw"), refused("io:three:throw").contains("'three' is no count"))
    assertTrue(refused("io:3"), refused("io:3").contains("must be <point>:<n>:<action>, not 'io:3'"))
    assertTrue(refused("nowhere:1:throw"), refused("nowhere:1:throw").contains("no fault point is named 'nowhere'"))
  }

  /** The hooks a test reads say nothing while no fault is armed, and the io
    * kinds nothing while a point other than io is. (plans/testing/33, W2: a
    * test read them only armed.) */
  @Test def theFaultHooksSayNothingUnarmed(): Unit = {
    Faults.disarm()
    assertEquals((None, Map.empty, false, 0), (Faults.ioHit, Faults.ioKinds, Faults.fired, Faults.reached))
    Faults.arm(Faults.Arming(Faults.Points.head, 1, Faults.Action.Throw))
    try assertEquals(Map.empty, Faults.ioKinds) finally Faults.disarm()
    // A named point armed for its second time does nothing the first.
    Faults.arm(Faults.Arming(Faults.Points.head, 2, Faults.Action.Throw))
    try {
      Faults.at(Faults.Points.head)
      assertFalse(Faults.fired)
      assertThrows(classOf[java.io.IOException], () => Faults.at(Faults.Points.head))
    } finally Faults.disarm()
    // A named point armed to run out of heap throws as a full heap would.
    Faults.arm(Faults.Arming(Faults.Points.head, 1, Faults.Action.Oom))
    try assertThrows(classOf[OutOfMemoryError], () => Faults.at(Faults.Points.head)) finally Faults.disarm()
  }

  /** Only the whole byte-order mark, EF BB BF, is skipped: a text whose first
    * character's bytes begin EF BF (U+FFFD) or EF BB 80 (U+FEC0), and one of
    * two bytes, read as written. (plans/testing/33, W2: no test read one.) */
  @Test def onlyAWholeByteOrderMarkIsSkipped(): Unit = {
    def ch(c: Int): String = new String(Character.toChars(c))
    for (text <- Seq(ch(0xFFFD) + "a", ch(0xFEC0) + "a", "ab")) {
      val f = dir.resolve("text.txt")
      Files.write(f, text.getBytes(StandardCharsets.UTF_8))
      assertEquals(text, TextFile.read(f))
    }
  }

  /** A failure's reason when the JDK's exception gives none of its own: a
    * file system's exception with no reason says its message, one with no
    * message its class; a message that starts with an abbreviation keeps its
    * capital; and a throwable that is no I/O failure is handed back as it is.
    * (plans/testing/33, W2: no test met these.) */
  @Test def aReasonFallsBackToTheMessageThenTheClass(): Unit = {
    val f = dir.resolve("f")
    def why(e: java.io.IOException): String = IoDoor.failed(IoDoor.Op.Read, f, e).getMessage
    assertEquals(s"cannot read $f: other.txt", why(new java.nio.file.FileSystemException("other.txt")))
    assertEquals(s"cannot read $f: IOException", why(new java.io.IOException()))
    assertEquals(s"cannot read $f: EOF before the header", why(new java.io.IOException("EOF before the header")))
    assertEquals(s"cannot read $f: the disk is gone", why(new java.io.IOException("The disk is gone")))
    assertEquals(s"cannot read $f: X", why(new java.io.IOException("X")))
    assertEquals(s"cannot read $f: FileSystemException", why(new java.nio.file.FileSystemException(null, null, "")))
    assertEquals(s"cannot read $f: IOException", why(new java.io.IOException("")))
    val bug = new IllegalStateException("not an I/O failure")
    assertSame(bug, IoDoor.failed(IoDoor.Op.Read, f, bug))
  }
}
