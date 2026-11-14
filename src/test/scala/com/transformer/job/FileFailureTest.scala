package com.transformer.job

import org.junit.Assert._
import org.junit.Assume.assumeFalse
import org.junit.Test

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}

/** A failed file operation says what was being done, to which file, and why
  * (plans/testing/26, W3; finding 4): `cannot <do> <path>: <reason>`, the
  * door's words (`core/IoDoor.FileFailure`). Before, the JDK's own message
  * was the path alone: a read-only task directory failed its task with
  * `.../t/_run.json.tmp`, an unreadable input's warning ended in its path, and
  * an unreadable `main.sql` failed the job naming nothing but the path. Each
  * case is the real condition, a permission or a file where a directory
  * should be, not a fault the harness throws; the permission cases skip where
  * permissions stop nothing (a root user). `core:io_door_test` reads a
  * directory as a text file. */
class FileFailureTest {

  private def tmpDir(prefix: String): Path = Files.createTempDirectory(prefix)

  /** `path` with `perms` (`r-x------`) while `body` runs, then as before. */
  private def withPermissions[A](path: Path, perms: String)(body: => A): A = {
    val before = Files.getPosixFilePermissions(path)
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms))
    try body finally Files.setPosixFilePermissions(path, before)
  }

  private def input(in: Path): Path = {
    val f = in.resolve("a.csv")
    Files.writeString(f, "x\n1\n2\n")
    f
  }

  private def oneTask(in: Path, out: Path): DataJob = DataJob(
    inputs = Seq(InputFilePath(in.resolve("a.csv").toString, viewName = "src")),
    sql = Seq(SQLTask(name = Some("t"), viewName = Some("t"), sqlString = Some("SELECT x FROM src"),
      outputFile = Some(OutputFilePath(out.resolve("t").toString, format = Some("csv"))))))

  @Test def aReadOnlyTaskDirectoryFailsTheTaskNamingTheWrite(): Unit = {
    val in = tmpDir("ff-in-")
    input(in)
    val out = tmpDir("ff-out-")
    val dir = Files.createDirectories(out.resolve("t"))
    val result = withPermissions(dir, "r-x------") {
      assumeFalse("permissions stop nothing here", Files.isWritable(dir))
      oneTask(in, out).run()
    }
    assertEquals(Seq(TaskStatus.Failed(s"cannot write ${dir.resolve("_run.json.tmp")}: permission denied")),
      result.tasks.map(_.status))
  }

  @Test def anOutputPathThatIsAFileFailsTheTaskNamingTheDirectory(): Unit = {
    val in = tmpDir("ff-in-")
    input(in)
    val out = tmpDir("ff-out-")
    Files.writeString(out.resolve("t"), "a file where the task's directory goes")
    val result = oneTask(in, out).run()
    assertEquals(Seq(TaskStatus.Failed(
      s"cannot create the directory ${out.resolve("t")}: a file of that name is there already")),
      result.tasks.map(_.status))
  }

  @Test def anUnreadableInputIsAWarningNamingTheRead(): Unit = {
    val in = tmpDir("ff-in-")
    val f = input(in)
    val out = tmpDir("ff-out-")
    val result = withPermissions(f, "---------") {
      assumeFalse("permissions stop nothing here", Files.isReadable(f))
      oneTask(in, out).run()
    }
    assertEquals(Seq(s"failed to load input 'src': cannot read $f: permission denied"), result.warnings)
    assertEquals(Seq(TaskStatus.Skipped(s"failed to load input 'src': cannot read $f: permission denied")),
      result.tasks.map(_.status))
  }

  /** A directory job with one task, `t`, whose SQL is `main.sql`. */
  private def directoryJob(): (Path, Path) = {
    val job = tmpDir("ff-job-")
    val in = Files.createDirectories(job.resolve("inputs").resolve("src"))
    Files.writeString(in.resolve("config.json"), "{\"path\": \"a.csv\"}")
    input(job)
    val t = Files.createDirectories(job.resolve("tables").resolve("t"))
    Files.writeString(t.resolve("main.sql"), "SELECT x FROM src\n")
    (job, t.resolve("main.sql"))
  }

  @Test def anUnreadableMainSqlFailsTheJobNamingTheRead(): Unit = {
    val (job, sql) = directoryJob()
    val result = withPermissions(sql, "---------") {
      assumeFalse("permissions stop nothing here", Files.isReadable(sql))
      DirectoryJobLoader.load(job).run()
    }
    assertFalse(result.succeeded)
    val error = result.error.getOrElse(fail(s"no error: $result").toString)
    assertTrue(error, error.contains(s"task 't' (its main SQL): cannot read $sql: permission denied"))
  }

  /** A record the run's closing checks cannot read is said so, with why:
    * it was warned `missing _run.json` whatever kept it from being read
    * (plans/testing/26's loop). The record is made unreadable once its task
    * has finished, before the checks read it. */
  @Test def aRecordTheClosingChecksCannotReadIsSaidUnreadable(): Unit = {
    val in = tmpDir("ff-in-")
    input(in)
    val out = tmpDir("ff-out-")
    val record = out.resolve("t").resolve(TaskRunRecord.FileName)
    val hide = new TaskProgressListener {
      def onTaskStart(taskIndex: Int, taskName: String): Unit = ()
      def onTaskFinish(taskIndex: Int, result: TaskResult): Unit =
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("---------"))
    }
    com.transformer.sql.exec.SqlEngine.init()
    val result = try oneTask(in, out).run(com.transformer.core.SqlExecutorRegistry.get, hide)
      finally Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))
    assumeFalse("permissions stop nothing here", result.warnings.isEmpty)
    assertEquals(Seq(s"task 't': its _run.json in ${out.resolve("t")} is unreadable: cannot read $record: permission denied"),
      result.warnings)
  }
}

