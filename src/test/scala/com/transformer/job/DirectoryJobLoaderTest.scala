package com.transformer.job

import com.transformer.temporal.TemporalVariables
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path}
import java.time.Instant
import scala.jdk.CollectionConverters._

class DirectoryJobLoaderTest {

  private def tmpDir(prefix: String): Path = Files.createTempDirectory(prefix)

  private def writeFile(p: Path, contents: String): Path = {
    if (p.getParent != null) Files.createDirectories(p.getParent)
    Files.writeString(p, contents)
    p
  }

  /** Read all part files inside an output directory, preserving the header once. */
  private def readPartFiles(dir: Path): String = {
    val files = Files.list(dir)
    try {
      val parts = files.iterator().asScala.toVector
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-"))
        .sortBy(_.getFileName.toString)
      if (parts.isEmpty) ""
      else {
        val first = Files.readString(parts.head)
        val headerEnd = first.indexOf('\n')
        val header = if (headerEnd < 0) first else first.substring(0, headerEnd + 1)
        val sb = new java.lang.StringBuilder()
        sb.append(first)
        parts.tail.foreach { p =>
          val c = Files.readString(p)
          if (c.startsWith(header)) sb.append(c.substring(header.length))
          else sb.append(c)
        }
        sb.toString
      }
    } finally files.close()
  }

  @Test def loadsAndRunsBasicJob(): Unit = {
    val jobDir = tmpDir("djl-basic-")
    writeFile(jobDir.resolve("data/events.csv"), "id,value\n1,a\n2,b\n")
    writeFile(jobDir.resolve("inputs/events/config.json"),
      """{"path": "data/events.csv"}""")
    writeFile(jobDir.resolve("tables/passthrough/main.sql"),
      "SELECT * FROM events")

    val outputDir = tmpDir("djl-basic-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))

    assertEquals(1, job.inputs.length)
    assertEquals("events", job.inputs.head.viewName)
    assertEquals(1, job.sql.length)
    assertEquals(Some("passthrough"), job.sql.head.viewName)

    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
    val outSubdir = outputDir.resolve("passthrough")
    assertTrue(s"$outSubdir should be a directory", Files.isDirectory(outSubdir))
    assertEquals("id,value\n1,a\n2,b\n", readPartFiles(outSubdir))
  }

  @Test def relativeInputPathIsResolvedAgainstJobDir(): Unit = {
    val jobDir = tmpDir("djl-rel-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n7\n")
    writeFile(jobDir.resolve("inputs/x/cfg.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n * 2 AS m FROM x")
    val outputDir = tmpDir("djl-rel-out-")

    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    // The resolved input path should start with the absolute job dir, not just "data/x.csv".
    val abs = jobDir.toAbsolutePath.normalize().toString
    assertTrue(
      s"Expected input path to be resolved under $abs but was ${job.inputs.head.path}",
      job.inputs.head.path.startsWith(abs)
    )
    assertTrue(job.run().succeeded)
    assertEquals("m\n14\n", readPartFiles(outputDir.resolve("t")))
  }

  @Test def absoluteInputPathIsLeftAlone(): Unit = {
    val dataFile = writeFile(tmpDir("djl-data-").resolve("d.csv"), "v\n1\n")
    val jobDir = tmpDir("djl-abs-")
    writeFile(jobDir.resolve("inputs/d/cfg.json"),
      s"""{"path":"${dataFile.toString}"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT * FROM d")
    val outputDir = tmpDir("djl-abs-out-")

    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    assertEquals(dataFile.toString, job.inputs.head.path)
    assertTrue(job.run().succeeded)
  }

  /** A job under a directory whose name holds a pattern character runs, its
    * relative inputs read under it as it is: under `Projects [work]/` both
    * inputs of the directory example failed, `No CSV files matched`, and under
    * `star*dir/` beside `starXdir/` a pattern input read both directories'
    * files (plans/testing/30, finding 1). */
  @Test def aJobUnderADirectoryWhoseNameHoldsAPatternCharacterReadsItsOwnInputs(): Unit = {
    val root = tmpDir("djl-glob-dir-")
    val decoys = Map("star*dir" -> "starXdir", "what?dir" -> "whatXdir", "a{b,c}" -> "ab")
    Seq("Projects [work]", "a]b", "Projects {work}", "a}b", "a{b,c}", "star*dir", "what?dir").foreach { name =>
      def job(dir: Path, events: Int): Path = {
        writeFile(dir.resolve("data/users.csv"), "id\n1\n2\n3\n")
        (1 to events).foreach(i => writeFile(dir.resolve(s"data/events/e$i.csv"), s"id\n$i\n"))
        writeFile(dir.resolve("inputs/users/config.json"), """{"path": "data/users.csv"}""")
        writeFile(dir.resolve("inputs/events/config.json"), """{"path": "data/events/*.csv"}""")
        writeFile(dir.resolve("tables/counts/main.sql"),
          "WITH u AS (SELECT COUNT(*) AS n FROM users), e AS (SELECT COUNT(*) AS n FROM events) " +
            "SELECT u.n AS users, e.n AS events FROM u CROSS JOIN e")
        dir
      }
      val jobDir = job(root.resolve(name).resolve("job"), events = 2)
      decoys.get(name).foreach(d => job(root.resolve(d).resolve("job"), events = 5))
      val out = tmpDir("djl-glob-dir-out-")
      val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
      assertTrue(s"$name: ${result.warnings} ${result.tasks}", result.succeeded)
      assertEquals(name, "users,events\n3,2\n", readPartFiles(out.resolve("counts")))
    }
  }

  /** An input whose file's own name holds a pattern character reads that
    * file, where `data/users[1].csv` was the pattern for `users1.csv`; and a
    * written pattern that also names a file reads the file, as decision 1 has
    * it, where `data/c*.csv` read `cX.csv` beside it. */
  @Test def anInputWhoseFileNameHoldsAPatternCharacterReadsThatFile(): Unit = {
    val jobDir = tmpDir("djl-glob-file-")
    writeFile(jobDir.resolve("data/users[1].csv"), "id\n1\n")
    writeFile(jobDir.resolve("data/a{b}.csv"), "id\n1\n2\n")
    writeFile(jobDir.resolve("data/c*.csv"), "id\n1\n2\n3\n")
    writeFile(jobDir.resolve("data/cX.csv"), "id\n9\n")
    writeFile(jobDir.resolve("inputs/u/config.json"), """{"path": "data/users[1].csv"}""")
    writeFile(jobDir.resolve("inputs/b/config.json"), """{"path": "data/a{b}.csv"}""")
    writeFile(jobDir.resolve("inputs/c/config.json"), """{"path": "data/c*.csv"}""")
    writeFile(jobDir.resolve("tables/counts/main.sql"),
      "WITH nu AS (SELECT COUNT(*) AS n FROM u), nb AS (SELECT COUNT(*) AS n FROM b), " +
        "nc AS (SELECT COUNT(*) AS n FROM c) SELECT nu.n AS u, nb.n AS b, nc.n AS c FROM nu CROSS JOIN nb CROSS JOIN nc")
    val out = tmpDir("djl-glob-file-out-")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertTrue(s"${result.warnings} ${result.tasks}", result.succeeded)
    assertEquals("u,b,c\n1,2,3\n", readPartFiles(out.resolve("counts")))
  }

  /** A job's SQL and config files are read as UTF-8 by plans/testing/24's
    * rule: a leading byte-order mark is skipped, where a `main.sql` with one
    * failed to parse at line 1, column 1 and a `config.json` with one at
    * position 0; bytes that are not UTF-8 are refused naming the file and
    * where, where a Latin-1 file failed as `Input length = 1`, naming none
    * (plans/testing/30, W3). */
  @Test def aJobsSqlAndConfigFilesAreUtf8WithAByteOrderMarkSkipped(): Unit = {
    val bom = Array(0xef, 0xbb, 0xbf).map(_.toByte)
    def bytes(text: String): Array[Byte] = text.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val jobDir = tmpDir("djl-bom-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n7\n")
    Files.createDirectories(jobDir.resolve("inputs/x"))
    Files.write(jobDir.resolve("inputs/x/config.json"), bom ++ bytes("""{"path": "data/x.csv"}"""))
    Files.createDirectories(jobDir.resolve("tables/t/validations"))
    Files.write(jobDir.resolve("tables/t/main.sql"), bom ++ bytes("SELECT n * 2 AS m FROM x"))
    Files.write(jobDir.resolve("tables/t/validations/positive.sql"), bom ++ bytes("SELECT m FROM t WHERE m < 0"))
    Files.write(jobDir.resolve("tables/t/output.json"), bom ++ bytes("""{"format": "csv"}"""))
    val out = tmpDir("djl-bom-out-")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertTrue(s"${result.error} ${result.tasks}", result.succeeded)
    assertEquals("m\n14\n", readPartFiles(out.resolve("t")))

    // A Latin-1 main.sql: the job does not start, naming the task, the file and the byte.
    val latin1 = jobDir.resolve("tables/t/main.sql")
    Files.write(latin1, "SELECT 'caf\u00e9' AS m FROM x".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
    val failed = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertFalse(failed.succeeded)
    assertEquals(Nil, failed.tasks)
    assertEquals(Some("The job did not start: the SQL of 1 task cannot be read:\n" +
      s"  task 't' (its main SQL): $latin1 is not UTF-8 text: the byte at offset 11, 0xE9, is no part of a UTF-8 " +
      "character; save the file as UTF-8"), failed.error)

    // A Latin-1 config.json: the load fails, naming the input, the file and the byte.
    Files.write(jobDir.resolve("inputs/x/config.json"),
      "{\"path\": \"data/caf\u00e9.csv\"}".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
    val refused = try { DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertEquals(s"input 'x' (config.json): ${jobDir.resolve("inputs/x/config.json")} is not UTF-8 text: the byte " +
      "at offset 18, 0xE9, is no part of a UTF-8 character; save the file as UTF-8", refused)
  }

  /** A table whose `partitionBy` leads out of its directory into another
    * table's does not start the job: `a` with `"../b"` beside `b` ran, and a
    * run could leave `out/b/_run.json` naming `a` with `a`'s rows
    * (plans/testing/30, finding 4). */
  @Test def aTableWhosePartitionLeadsIntoAnotherTablesDirectoryDoesNotStartTheJob(): Unit = {
    val jobDir = tmpDir("djl-collide-")
    writeFile(jobDir.resolve("tables/a/main.sql"), "SELECT 1 AS k")
    writeFile(jobDir.resolve("tables/a/output.json"), """{"partitionBy": "../b"}""")
    writeFile(jobDir.resolve("tables/b/main.sql"), "SELECT 2 AS k")
    val out = tmpDir("djl-collide-out-")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertFalse(result.succeeded)
    assertEquals(Nil, result.tasks)
    assertEquals(Some(s"Tasks at index 0 ('a') and index 1 ('b') both write to '$out/a/../b' ('$out/b' is the same " +
      "directory)"), result.error)
    assertFalse(Files.exists(out.resolve("b")))
  }

  /** The config keys no job test named, each read for what it does
    * (plans/testing/30, finding 9): an input's `"inferSchema"` true reads typed
    * columns, and false is refused as the job loads, as no config can declare
    * the types it would read by, where its input always failed to load; an
    * input's `"binaryAsString"` reads a parquet `BINARY` column as text; an
    * output's `"lineEnding"` ends each line it writes; and
    * `"parquet_write_parallelism"` writes every part file of a parquet output,
    * one at a time. Every key's every value is a line of
    * src/test/semantics/config_keys.txt. */
  @Test def eachConfigKeyDoesWhatItSays(): Unit = {
    val jobDir = tmpDir("djl-keys-")
    writeFile(jobDir.resolve("data/n.csv"), "n\n1\n2\n")
    val bytes = com.transformer.core.Schema(com.transformer.core.Field("b", com.transformer.core.DataType.BinaryType))
    val batch = new com.transformer.core.ColumnarBatch(bytes, 1)
    batch.column(0).setBoxed(0, "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8))
    batch.setNumRows(1)
    Files.createDirectories(jobDir.resolve("data"))
    com.transformer.write.parquet.ParquetWriter.writeAll(jobDir.resolve("data/b.parquet"), bytes, Iterator(batch))
    writeFile(jobDir.resolve("inputs/n/config.json"), """{"path": "data/n.csv", "options": {"inferSchema": "true"}}""")
    writeFile(jobDir.resolve("inputs/b/config.json"), """{"path": "data/b.parquet", "options": {"binaryAsString": "true"}}""")
    writeFile(jobDir.resolve("tables/doubled/main.sql"), "SELECT n * 2 AS m FROM n")
    writeFile(jobDir.resolve("tables/doubled/output.json"), """{"options": {"lineEnding": "\r\n"}}""")
    writeFile(jobDir.resolve("tables/upper/main.sql"), "SELECT UPPER(b) AS u FROM b")
    writeFile(jobDir.resolve("tables/wide/main.sql"), "SELECT n FROM n UNION ALL SELECT m FROM doubled")
    writeFile(jobDir.resolve("tables/wide/output.json"),
      """{"format": "parquet", "options": {"parquet_write_parallelism": "1"}}""")
    val out = tmpDir("djl-keys-out-")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertTrue(s"${result.warnings} ${result.tasks}", result.succeeded)
    assertEquals("m\r\n2\r\n4\r\n", readPartFiles(out.resolve("doubled")))
    assertEquals("u\nABC\n", readPartFiles(out.resolve("upper")))
    val wide = TaskRunRecord.read(out.resolve("wide")).get
    assertEquals((4L, wide.outputFiles.size), (wide.rowsProduced, TaskRunRecord.listPartFiles(out.resolve("wide")).size))
    // Without binaryAsString the column is a BINARY, which UPPER refuses.
    writeFile(jobDir.resolve("inputs/b/config.json"), """{"path": "data/b.parquet"}""")
    val binary = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-keys-out-").toString)).run()
    assertTrue(binary.tasks.find(_.taskName == "upper").exists(_.status.isInstanceOf[TaskStatus.Failed]))
    // inferSchema false is refused as the job loads.
    writeFile(jobDir.resolve("inputs/n/config.json"), """{"path": "data/n.csv", "options": {"inferSchema": false}}""")
    val refused = try { DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertEquals("input 'n' (config.json): Option 'inferSchema' false reads a CSV file by declared column types, " +
      "which an input cannot declare, so its load always failed; leave it true, and CAST a column whose inferred " +
      "type is not the one wanted", refused)
  }

  /** An input's `"maxRowChars"` is the most characters one of its rows may
    * hold: a quote left open past it fails the input naming the line the
    * quote opens on, where it read the rest of the file into memory as one
    * row, and rows within it read (plans/testing/24, decision 6). */
  @Test def anInputsMaxRowCharsRefusesARowPastIt(): Unit = {
    val jobDir = tmpDir("djl-row-limit-")
    writeFile(jobDir.resolve("data/n.csv"), "k,v\n1,a\n2,\"open\n" + "x,y\n" * 20)
    writeFile(jobDir.resolve("inputs/n/config.json"), """{"path": "data/n.csv", "options": {"maxRowChars": 40}}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT k FROM n")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-row-limit-out-").toString)).run()
    assertFalse(result.succeeded)
    val said = (result.warnings ++ result.tasks.map(_.status.toString)).mkString("\n")
    assertTrue(said, said.contains("the quoted field that opens on line 3 runs past 40 characters, the most a row may " +
      "hold (option maxRowChars); is its closing quote missing?"))
    writeFile(jobDir.resolve("data/n.csv"), "k,v\n1,a\n2,\"closed\"\n")
    val within = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-row-limit-out-").toString)).run()
    assertTrue(s"${within.warnings} ${within.tasks}", within.succeeded)
  }

  /** A parquet input's `"maxPageBytes"` is the most bytes one of its pages
    * may hold uncompressed: a page past it fails the input naming the
    * column, the row group, the page's size and the option, and a page
    * within it reads (plans/testing/23, decision 1). */
  @Test def anInputsMaxPageBytesRefusesAPagePastIt(): Unit = {
    val jobDir = tmpDir("djl-page-limit-")
    val schema = com.transformer.core.Schema(com.transformer.core.Field("n", com.transformer.core.DataType.LongType))
    val batch = new com.transformer.core.ColumnarBatch(schema, 1000)
    (0 until 1000).foreach(i => batch.column(0).setBoxed(i, i.toLong))
    batch.setNumRows(1000)
    Files.createDirectories(jobDir.resolve("data"))
    com.transformer.write.parquet.ParquetWriter.writeAll(jobDir.resolve("data/n.parquet"), schema, Iterator(batch))
    writeFile(jobDir.resolve("inputs/n/config.json"), """{"path": "data/n.parquet", "options": {"maxPageBytes": 100}}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT SUM(n) AS s FROM n")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-page-limit-out-").toString)).run()
    assertFalse(result.succeeded)
    val said = (result.warnings ++ result.tasks.map(_.status.toString)).mkString("\n")
    assertTrue(said, said.contains("column 'n', row group 0: a page holds ") &&
      said.contains(" bytes uncompressed, past the 100 bytes the input's maxPageBytes allows; raise maxPageBytes to read it"))
    writeFile(jobDir.resolve("inputs/n/config.json"), """{"path": "data/n.parquet", "options": {"maxPageBytes": 1048576}}""")
    val within = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-page-limit-out-").toString)).run()
    assertTrue(s"${within.warnings} ${within.tasks}", within.succeeded)
  }

  /** A CSV input read in ranges (`read_partition_size_bytes`) is one
    * partition a range, and a table over it writes a part file a partition,
    * every row once: no job read a CSV input in ranges (plans/testing/30,
    * finding 10). */
  @Test def aCsvInputReadInRangesIsAPartitionARange(): Unit = {
    val jobDir = tmpDir("djl-ranges-")
    writeFile(jobDir.resolve("data/n.csv"), (0 until 200).map(i => s"$i,${i * 10}\n").mkString("k,v\n", "", ""))
    writeFile(jobDir.resolve("inputs/n/config.json"),
      """{"path": "data/n.csv", "cache": false, "options": {"read_partition_size_bytes": 300}}""")
    writeFile(jobDir.resolve("tables/copied/main.sql"), "SELECT k, v FROM n")
    val out = tmpDir("djl-ranges-out-")
    val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
    assertTrue(s"${result.warnings} ${result.tasks}", result.succeeded)
    val bytes = Files.size(jobDir.resolve("data/n.csv"))
    val parts = TaskRunRecord.read(out.resolve("copied")).get.outputFiles
    assertEquals(((bytes + 299) / 300).toInt, parts.size)
    val rows = readPartFiles(out.resolve("copied")).split("\n").drop(1).map(_.split(",")(0).toInt).sorted.toSeq
    assertEquals((0 until 200).toSeq, rows)
  }

  @Test def loadsValidationsFromValidationsDir(): Unit = {
    val jobDir = tmpDir("djl-val-")
    writeFile(jobDir.resolve("data/x.csv"), "id\n1\n2\n")
    writeFile(jobDir.resolve("inputs/x/cfg.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT * FROM x")
    writeFile(jobDir.resolve("tables/t/validations/no_negatives.sql"),
      "SELECT * FROM t WHERE id < 0")
    writeFile(jobDir.resolve("tables/t/validations/non_empty.sql"),
      "SELECT * FROM t WHERE 1=0")
    val outputDir = tmpDir("djl-val-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))

    val validations = job.sql.head.validations.map(_.name).toSet
    assertEquals(Set("no_negatives", "non_empty"), validations)

    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
  }

  @Test def validationFailureAbortsAsExpected(): Unit = {
    val jobDir = tmpDir("djl-valfail-")
    writeFile(jobDir.resolve("data/x.csv"), "id,kind\n1,ok\n2,bad\n")
    writeFile(jobDir.resolve("inputs/src/cfg.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/clean/main.sql"), "SELECT * FROM src")
    writeFile(jobDir.resolve("tables/clean/validations/no_bad.sql"),
      "SELECT * FROM clean WHERE kind = 'bad'")
    val outputDir = tmpDir("djl-valfail-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))

    val result = job.run()
    assertFalse(result.succeeded)
    result.tasks.head.status match {
      case TaskStatus.ValidationFailed(failures) =>
        assertEquals("no_bad", failures.head.validationName)
        assertEquals(1L, failures.head.rowCount)
      case other => fail(s"Expected ValidationFailed, got $other")
    }
  }

  @Test def templatedInputPathsAndOutputDir(): Unit = {
    val jobDir = tmpDir("djl-tmpl-")
    writeFile(jobDir.resolve("data/2026-01-01.csv"), "id\n10\n")
    writeFile(jobDir.resolve("inputs/x/cfg.json"),
      """{"path":"data/{{ iso_date }}.csv"}""")
    writeFile(jobDir.resolve("tables/derived/main.sql"),
      "SELECT '{{ today }}' AS d, id FROM x")
    val outputBase = tmpDir("djl-tmpl-out-")
    val vars = TemporalVariables(Instant.parse("2026-01-01T00:00:00Z"))
    val job = DirectoryJobLoader.load(
      jobDir,
      outputDir = Some(outputBase.toString + "/day={{ today }}"),
      temporalVariables = Some(vars))

    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
    val outDir = outputBase.resolve("day=20260101").resolve("derived")
    assertTrue(s"$outDir should be a directory", Files.isDirectory(outDir))
    assertEquals("d,id\n20260101,10\n", readPartFiles(outDir))
  }

  @Test def downstreamTableCanReferenceUpstreamAlphabetically(): Unit = {
    val jobDir = tmpDir("djl-chain-")
    writeFile(jobDir.resolve("data/in.csv"), "x\n10\n20\n30\n")
    writeFile(jobDir.resolve("inputs/src/cfg.json"), """{"path":"data/in.csv"}""")
    writeFile(jobDir.resolve("tables/a_doubled/main.sql"),
      "SELECT x * 2 AS x2 FROM src")
    writeFile(jobDir.resolve("tables/b_summed/main.sql"),
      "SELECT SUM(x2) AS s FROM a_doubled")
    val outputDir = tmpDir("djl-chain-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
    assertEquals("s\n120\n", readPartFiles(outputDir.resolve("b_summed")))
  }

  @Test def defaultOutputDirIsUnderJobDir(): Unit = {
    val jobDir = tmpDir("djl-default-out-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n42\n")
    writeFile(jobDir.resolve("inputs/x/cfg.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT * FROM x")
    val job = DirectoryJobLoader.load(jobDir)
    assertTrue(job.run().succeeded)
    val expected = jobDir.toAbsolutePath.normalize().resolve("output").resolve("t")
    assertTrue(s"$expected should be a directory", Files.isDirectory(expected))
  }

  @Test def jsonScalarOptionsBecomeStringMap(): Unit = {
    val jobDir = tmpDir("djl-mapopts-")
    writeFile(jobDir.resolve("inputs/raw/cfg.json"),
      """{"path":"data/foo.csv","options":{"header":false,"delimiter":";"}}""")
    writeFile(jobDir.resolve("inputs/rows/cfg.json"),
      """{"path":"data/foo.parquet","options":{"read_partition_size_bytes":2048}}""")
    Files.createDirectories(jobDir.resolve("tables"))

    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-mapopts-out-").toString))
    val opts = job.inputs.map(i => i.viewName -> i.options).toMap
    assertEquals("false", opts("raw")("header"))
    assertEquals(";", opts("raw")("delimiter"))
    assertEquals("2048", opts("rows")("read_partition_size_bytes"))
  }

  /** A config key, an option or a value the loader cannot read fails the
    * load, naming the file, the key and what it takes. Each was ignored, or
    * read as a default, so a job with a typo in every config file Succeeded
    * having done something else (plans/robustness/27). */
  @Test def aKeyOrValueTheLoaderCannotReadFailsTheLoad(): Unit = {
    def failure(input: String, output: Option[String] = None): String = {
      val jobDir = tmpDir("djl-strict-")
      writeFile(jobDir.resolve("data/t.csv"), "a;b\n1;2\n")
      writeFile(jobDir.resolve("inputs/t/config.json"), input)
      writeFile(jobDir.resolve("tables/q/main.sql"), "SELECT * FROM t")
      output.foreach(o => writeFile(jobDir.resolve("tables/q/output.json"), o))
      try { DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-strict-out-").toString)); fail("loaded"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    }
    val ok = """{"path": "data/t.csv"}"""
    assertEquals("input 't' (config.json): unknown key 'formatt'; an input's config takes path, options, cache, format",
      failure("""{"path": "data/t.csv", "formatt": "parquet"}"""))
    assertEquals("input 't' (config.json): Unknown option 'delimeter' for a csv input, which reads inferSchema, " +
      "header, delimiter, quote, escape, nullValue, charset, maxRowChars, read_partition_size_bytes",
      failure("""{"path": "data/t.csv", "options": {"delimeter": ";"}}"""))
    assertEquals("input 't' (config.json): Option 'read_partition_size_bytes' must be a whole number, 1 or more, " +
      "not '0'",
      failure("""{"path": "data/t.csv", "options": {"read_partition_size_bytes": "0"}}"""))
    assertEquals("input 't' (config.json): Option 'header' must be true or false, not 'yes'",
      failure("""{"path": "data/t.csv", "options": {"header": "yes"}}"""))
    assertEquals("input 't' (config.json): Unsupported format 'tsv'; an input is csv or parquet",
      failure("""{"path": "data/t.csv", "format": "tsv"}"""))
    assertTrue(failure("""{"path": "data/t.csv", "path": "missing.csv"}""")
      .contains("the key \"path\" is written twice in one object"))
    assertEquals("table 'q' (output.json): unknown key 'partiton_by'; a table's output.json takes partitionBy, " +
      "format, maxPartitions, options",
      failure(ok, Some("""{"partiton_by": "day={{ today }}"}""")))
    assertEquals("table 'q' (output.json): unknown key 'maxPartition'; a table's output.json takes partitionBy, " +
      "format, maxPartitions, options",
      failure(ok, Some("""{"maxPartition": 1}""")))
    assertEquals("table 'q' (output.json): Option 'spill' must be true or false, not 'yes'",
      failure(ok, Some("""{"options": {"spill": "yes"}}""")))
    assertEquals("table 'q' (output.json): Option 'spill_threshold_bytes' must be a whole number, 1 or more, not '64MB'",
      failure(ok, Some("""{"options": {"spill_threshold_bytes": "64MB"}}""")))
    assertEquals("table 'q' (output.json): Unknown option 'compresion' for a parquet output, which reads " +
      "compression, parquet_row_group_size, parquet_write_parallelism, spill, spill_threshold_bytes, " +
      "spill_max_runs, metrics",
      failure(ok, Some("""{"format": "parquet", "options": {"compresion": "gzip"}}""")))
    assertEquals("table 'q' (output.json): Option 'compression' must be snappy, gzip, uncompressed or none, not 'lz4'",
      failure(ok, Some("""{"format": "parquet", "options": {"compression": "lz4"}}""")))
    assertEquals("table 'q' (output.json): Unknown option 'compression' for a csv output, which reads header, " +
      "delimiter, quote, escape, nullValue, charset, lineEnding, spill, spill_threshold_bytes, spill_max_runs, metrics",
      failure(ok, Some("""{"options": {"compression": "gzip"}}""")))
    assertEquals("table 'q' (output.json): Unsupported format 'json'; an output is csv or parquet",
      failure(ok, Some("""{"format": "json"}""")))
    // What each config takes still loads.
    val jobDir = tmpDir("djl-strict-ok-")
    writeFile(jobDir.resolve("data/t.csv"), "a;b\n1;2\n")
    writeFile(jobDir.resolve("inputs/t/config.json"),
      """{"path": "data/t.csv", "format": "CSV", "cache": false, "options": {"delimiter": ";", "header": "TRUE", "charset": "UTF-8"}}""")
    writeFile(jobDir.resolve("tables/q/main.sql"), "SELECT * FROM t")
    writeFile(jobDir.resolve("tables/q/output.json"),
      """{"format": "parquet", "partitionBy": "p", "maxPartitions": 2, "options": {"compression": "gzip", "spill": true, "spill_threshold_bytes": 1048576, "metrics": false}}""")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("djl-strict-ok-out-").toString))
    assertEquals(Some(2), job.sql.head.outputFile.get.maxPartitions)
  }

  @Test def errorsWhenInputHasNoJsonConfig(): Unit = {
    val jobDir = tmpDir("djl-no-cfg-")
    Files.createDirectories(jobDir.resolve("inputs/empty"))
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("empty"))
  }

  @Test def errorsWhenInputHasMultipleJsonConfigs(): Unit = {
    val jobDir = tmpDir("djl-multi-cfg-")
    writeFile(jobDir.resolve("inputs/dup/one.json"), """{"path":"x"}""")
    writeFile(jobDir.resolve("inputs/dup/two.json"), """{"path":"x"}""")
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("multiple"))
  }

  @Test def errorsWhenTableHasNoMainSql(): Unit = {
    val jobDir = tmpDir("djl-no-main-")
    Files.createDirectories(jobDir.resolve("tables/incomplete"))
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("main.sql"))
  }

  @Test def acceptsEmptyJobDir(): Unit = {
    val jobDir = tmpDir("djl-empty-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString))
    assertEquals(0, job.inputs.length)
    assertEquals(0, job.sql.length)
  }

  @Test def errorsWhenJobDirMissing(): Unit = {
    val notReal = java.nio.file.Paths.get("/nonexistent/path/that/does/not/exist/" + System.nanoTime())
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(notReal, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("does not exist"))
  }

  @Test def perTableOutputJsonPartitionByExtendsOutputPath(): Unit = {
    val jobDir = tmpDir("djl-part-")
    writeFile(jobDir.resolve("data/events.csv"), "id\n1\n2\n")
    writeFile(jobDir.resolve("inputs/events/config.json"),
      """{"path": "data/events.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT id FROM events")
    writeFile(jobDir.resolve("tables/t/output.json"),
      """{"partitionBy": "day={{today}}"}""")

    val outputDir = tmpDir("djl-part-out-")
    val job = DirectoryJobLoader.load(
      jobDir,
      outputDir = Some(outputDir.toString),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-05-17T00:00:00Z")))
    )

    val task = job.sql.head
    val path = task.outputFile.get.path
    assertTrue(s"path should end with /t/day={{today}}, got '$path'",
      path.endsWith("/t/day={{today}}"))

    // Running the job materializes the rendered partition under day=20260517.
    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
    val rendered = outputDir.resolve("t/day=20260517")
    assertTrue(s"$rendered should be a directory", Files.isDirectory(rendered))
    assertTrue("_run.json expected in partitioned dir",
      Files.isRegularFile(rendered.resolve("_run.json")))
    // Default jobRunOutput now lives in the output dataset folder so the
    // dir is a self-contained snapshot of the run.
    assertTrue("job.json should land in <outputDir>",
      Files.isRegularFile(outputDir.resolve("job.json")))
  }

  @Test def defaultJobRunOutputLandsInOutputDir(): Unit = {
    val jobDir = tmpDir("djl-jrr-default-")
    writeFile(jobDir.resolve("data/events.csv"), "id\n1\n2\n")
    writeFile(jobDir.resolve("inputs/events/config.json"),
      """{"path": "data/events.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT id FROM events")
    val outputDir = tmpDir("djl-jrr-default-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    // The loader's default puts job.json directly in the output dataset
    // folder. Programmatic callers still control this via the `jobRunOutput`
    // parameter.
    assertEquals(
      outputDir.resolve("job.json").toString,
      job.jobRunOutput.map(_.path).orNull
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(none)"), result.succeeded)
    assertTrue("job.json should be on disk at the default location",
      Files.isRegularFile(outputDir.resolve("job.json")))
  }

  @Test def perTableOutputJsonAbsentLeavesPathUnchanged(): Unit = {
    val jobDir = tmpDir("djl-no-part-")
    writeFile(jobDir.resolve("data/events.csv"), "id\n1\n")
    writeFile(jobDir.resolve("inputs/events/config.json"), """{"path":"data/events.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT id FROM events")
    val outputDir = tmpDir("djl-no-part-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    val path = job.sql.head.outputFile.get.path
    assertTrue(s"path should end with /t (no partition), got '$path'", path.endsWith("/t"))
  }

  @Test def perTableOutputJsonFormatOverridesDefault(): Unit = {
    val jobDir = tmpDir("djl-fmt-")
    writeFile(jobDir.resolve("data/events.csv"), "id\n1\n")
    writeFile(jobDir.resolve("inputs/events/config.json"), """{"path":"data/events.csv"}""")
    writeFile(jobDir.resolve("tables/csv_t/main.sql"), "SELECT id FROM events")
    writeFile(jobDir.resolve("tables/pq_t/main.sql"), "SELECT id FROM events")
    writeFile(jobDir.resolve("tables/pq_t/output.json"), """{"format":"parquet"}""")
    val outputDir = tmpDir("djl-fmt-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    val byView = job.sql.map(t => t.viewName.get -> t.outputFile.get.format).toMap
    assertEquals(Some("csv"), byView("csv_t"))
    assertEquals(Some("parquet"), byView("pq_t"))
  }

  @Test def perTableOutputJsonOptionsThreadThrough(): Unit = {
    // Per-table options block (e.g. `compression`, `parquet_row_group_size`)
    // must reach the writer via OutputFilePath.options. Regression test for
    // the wiring added when parquet compression was made per-table.
    val jobDir = tmpDir("djl-opts-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n1\n")
    writeFile(jobDir.resolve("inputs/x/config.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n FROM x")
    writeFile(jobDir.resolve("tables/t/output.json"),
      """{"format":"parquet","options":{"compression":"snappy","parquet_row_group_size":67108864}}""")
    val outputDir = tmpDir("djl-opts-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    val opts = job.sql.head.outputFile.get.options
    assertEquals(Some("snappy"), opts.get("compression"))
    assertEquals(Some("67108864"), opts.get("parquet_row_group_size"))
  }

  @Test def perTableOutputJsonMaxPartitionsThreadsThrough(): Unit = {
    val jobDir = tmpDir("djl-maxp-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n1\n2\n3\n")
    writeFile(jobDir.resolve("inputs/x/config.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n FROM x")
    writeFile(jobDir.resolve("tables/t/output.json"), """{"maxPartitions": 3}""")
    val outputDir = tmpDir("djl-maxp-out-")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(outputDir.toString))
    assertEquals(Some(3), job.sql.head.outputFile.get.maxPartitions)
  }

  @Test def perTableOutputJsonMaxPartitionsRejectsZero(): Unit = {
    val jobDir = tmpDir("djl-maxp-zero-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n1\n")
    writeFile(jobDir.resolve("inputs/x/config.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n FROM x")
    writeFile(jobDir.resolve("tables/t/output.json"), """{"maxPartitions": 0}""")
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("maxPartitions"))
  }

  @Test def perTableOutputJsonMaxPartitionsRejectsNonNumeric(): Unit = {
    val jobDir = tmpDir("djl-maxp-str-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n1\n")
    writeFile(jobDir.resolve("inputs/x/config.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n FROM x")
    writeFile(jobDir.resolve("tables/t/output.json"), """{"maxPartitions": "two"}""")
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.contains("maxPartitions"))
  }

  @Test def perTableOutputJsonMalformedThrows(): Unit = {
    val jobDir = tmpDir("djl-bad-part-")
    writeFile(jobDir.resolve("data/x.csv"), "n\n1\n")
    writeFile(jobDir.resolve("inputs/x/config.json"), """{"path":"data/x.csv"}""")
    writeFile(jobDir.resolve("tables/t/main.sql"), "SELECT n FROM x")
    writeFile(jobDir.resolve("tables/t/output.json"), "not valid json")
    val ex = assertThrows(classOf[IllegalArgumentException], () =>
      DirectoryJobLoader.load(jobDir, outputDir = Some(tmpDir("o-").toString)))
    assertTrue(ex.getMessage, ex.getMessage.toLowerCase.contains("json"))
  }

  /** An output directory given ending in `/` joins a table's name and its
    * partition with one slash, and an empty `partitionBy` writes the table's
    * own directory. (plans/testing/33, W2) */
  @Test def anOutputDirEndingInASlashJoinsOnceAndAnEmptyPartitionIsNone(): Unit = {
    val jobDir = tmpDir("loader-slash-")
    writeFile(jobDir.resolve("tables/a/main.sql"), "SELECT 1 AS k")
    writeFile(jobDir.resolve("tables/a/output.json"), """{"partitionBy": "p"}""")
    writeFile(jobDir.resolve("tables/b/main.sql"), "SELECT 1 AS k")
    writeFile(jobDir.resolve("tables/b/output.json"), """{"partitionBy": ""}""")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some("/out/"))
    assertEquals(Seq("/out/a/p", "/out/b"), job.sql.sortBy(_.displayName).map(_.outputFile.get.path))
  }
}
