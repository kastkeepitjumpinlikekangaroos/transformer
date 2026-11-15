package com.transformer.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{Callable, Executors}
import scala.jdk.CollectionConverters._

/** The transcripts under `src/test/transcripts` ([[Transcript]]), run as the
  * program, the deploy jar, a child JVM a command: held by
  * `cli:transcript_test`, and written back by
  * {{{
  *   bazel run //src/test/scala/com/transformer/cli:transcripts -- --update [name...]
  * }}}
  * in the commit that changes what the program prints, whose diff is then the
  * review. Without `--update` it prints each transcript's differences, if
  * any; with names, it runs those transcripts alone. */
object Transcripts {

  /** Where the files are: the runfiles tree under Bazel. */
  val Dir: Path = Paths.get("src/test/transcripts")

  /** The deploy jar, `bazel build //:transformer_deploy.jar`, in the runfiles. */
  val Jar: Path = Paths.get("transformer_deploy.jar")

  /** Transcripts run at once, each a child JVM at a time. */
  val Threads = 3

  def files(dir: Path = Dir): Vector[Path] = {
    val s = Files.list(dir)
    try s.iterator.asScala.filter(_.getFileName.toString.endsWith(".txt")).toVector.sortBy(_.getFileName.toString)
    finally s.close()
  }

  /** A transcript's run: its file, what it holds, and each command's result
    * and milliseconds. */
  final case class Outcome(file: Path, transcript: Transcript, results: Vector[Transcript.Result],
      millis: Vector[Long]) {
    def expected: String = new String(Files.readAllBytes(file), UTF_8)
    def actual: String = transcript.render(results)
    def diff: Option[String] = Transcript.diff(file.getFileName.toString, expected, actual)
  }

  /** Whether the transcript `file` copies the jaffle-shop example, whose run
    * needs the default key hash to end in time. */
  def copiesTheExample(file: Path): Boolean =
    Transcript.read(file).items.exists { case c: Transcript.Copy => c.from.startsWith("examples/"); case _ => false }

  /** Run `files`, [[Threads]] at once, each in a directory of its own under
    * a new one in `scratch`, which is deleted once they have run. */
  def runAll(files: Seq[Path], scratch: Path): Vector[Outcome] = {
    val root = Files.createTempDirectory(scratch, "transcripts-")
    val runner = new Transcript.Runner(Jar.toAbsolutePath, Paths.get("").toAbsolutePath, root)
    val pool = Executors.newFixedThreadPool(Threads)
    try {
      // The longest first, so the others fill in beside it.
      val parsed = files.map(f => f -> Transcript.read(f)).sortBy { case (_, t) => -t.commands.size }
      val futures = parsed.map { case (f, t) =>
        pool.submit(new Callable[Outcome] {
          def call(): Outcome = { val (r, ms) = runner.run(t); Outcome(f, t, r, ms) }
        })
      }
      futures.map(_.get()).toVector.sortBy(_.file.getFileName.toString)
    } finally {
      pool.shutdownNow()
      delete(root)
    }
  }

  /** `dir` and everything under it. */
  private def delete(dir: Path): Unit = if (Files.exists(dir)) {
    val walk = Files.walk(dir)
    try walk.iterator.asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p)) finally walk.close()
  }

  /** The scratch directory a test has, else the JVM's. */
  def scratch: Path = Paths.get(sys.env.getOrElse("TEST_TMPDIR", System.getProperty("java.io.tmpdir")))

  /** One line a transcript: its commands and how long they took. */
  def timings(outcomes: Seq[Outcome]): String = outcomes.map { o =>
    val ms = o.millis
    s"${o.transcript.name}: ${ms.size} commands in ${ms.sum} ms (longest ${if (ms.isEmpty) 0 else ms.max} ms)"
  }.mkString("\n")

  def main(args: Array[String]): Unit = {
    val update = args.contains("--update")
    val names = args.filterNot(_.startsWith("--")).toSet
    // Under `bazel run` the workspace is where the files are written.
    val workspace = Option(System.getenv("BUILD_WORKSPACE_DIRECTORY")).map(Paths.get(_).resolve(Dir)).getOrElse(Dir)
    val chosen = files().filter(f => names.isEmpty || names(f.getFileName.toString.stripSuffix(".txt")))
    if (names.nonEmpty && chosen.size != names.size)
      throw new IllegalArgumentException(s"no transcript is named ${(names -- chosen.map(_.getFileName.toString.stripSuffix(".txt"))).mkString(", ")}")
    val outcomes = runAll(chosen, scratch)
    outcomes.foreach { o =>
      val name = o.file.getFileName.toString
      if (update) {
        val unchanged = o.diff.isEmpty
        Files.write(workspace.resolve(name), o.actual.getBytes(UTF_8))
        println(s"$name: ${o.results.size} commands, ${if (unchanged) "unchanged" else "written"}")
      } else println(o.diff.getOrElse(s"$name: ${o.results.size} commands, as the program prints them"))
    }
    println(timings(outcomes))
  }
}
