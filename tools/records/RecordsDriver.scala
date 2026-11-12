package recordsdriver

import com.transformer.job.{DataJob, InputFilePath, OutputFilePath, SQLTask, Validation}
import com.transformer.temporal.TemporalVariables

import java.nio.file.{Files, Paths}
import java.time.Instant

/** Runs the one fixed job every record generation's fixture is written by
  * (tools/records/gen_fixtures.sh, src/test/data/records/MANIFEST):
  * a CSV input, and a task of each terminal status, under `args(0)`. */
object RecordsDriver {
  def main(args: Array[String]): Unit = {
    // Before 2026-05-19 a program writing parquet loaded ParquetSupport, whose
    // initializer installed the parquet hooks, as the examples did.
    try { val _ = Class.forName("com.transformer.read.parquet.ParquetSupport$") }
    catch { case _: ClassNotFoundException => () }
    val root = Paths.get(args(0)).toAbsolutePath.normalize()
    Files.createDirectories(root.resolve("data"))
    Files.writeString(root.resolve("data/events.csv"), "k,v\n1,10\n2,20\n3,30\n")
    val out = root.resolve("out")
    def output(view: String, format: String, options: Map[String, String] = Map.empty) =
      Some(OutputFilePath(out.resolve(view).toString, options = options, format = Some(format)))
    val job = DataJob(
      inputs = Seq(InputFilePath(root.resolve("data/events.csv").toString, "events")),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT k, v FROM events"), outputFile = output("kept", "csv", Map("metrics" -> "true")),
          validations = Seq(Validation("no_negative_k", sqlString = Some("SELECT k FROM kept WHERE k < 0"))),
          viewName = Some("kept"), name = Some("kept")),
        SQLTask(sqlString = Some("SELECT k, v * 2 AS doubled FROM kept"), outputFile = output("checked", "parquet"),
          validations = Seq(Validation("k_at_most_1", sqlString = Some("SELECT k FROM checked WHERE k > 1"))),
          viewName = Some("checked"), name = Some("checked")),
        SQLTask(sqlString = Some("SELECT nope FROM events"), outputFile = output("broken", "csv"),
          viewName = Some("broken"), name = Some("broken")),
        SQLTask(sqlString = Some("SELECT k FROM broken"), outputFile = output("skipped", "csv"),
          viewName = Some("skipped"), name = Some("skipped"))),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-01-02T03:04:05Z"))),
      jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString)))
    val result = job.run()
    println(s"succeeded=${result.succeeded} " + result.tasks.map(t => s"${t.taskName}=${t.status.getClass.getSimpleName}").mkString(" "))
  }
}
