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
}
