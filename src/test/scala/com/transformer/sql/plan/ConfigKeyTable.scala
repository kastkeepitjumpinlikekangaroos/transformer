package com.transformer.sql.plan

import com.transformer.core.ExecutionOptions
import com.transformer.job.{DirectoryJobLoader, InputFilePath, OutputFilePath}
import com.transformer.sql.plan.Semantics.Generated

import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** `config_keys.txt`: every key a directory job's config files take, from
  * the loader's own lists (`InputFilePath.ConfigKeys` and `optionKeys`,
  * `OutputFilePath.ConfigKeys` and `optionKeys`), each with the format it
  * applies to, values of each JSON type it is given here, and what
  * `DirectoryJobLoader` makes of each: what it loads as, or its refusal in
  * the loader's words (plans/testing/30, W8). A key the lists hold and
  * [[Probes]] gives no values fails the generation, so a new key has its
  * lines from its first commit. */
object ConfigKeyTable {

  val File = "config_keys.txt"

  /** Where a key is written: an input's `config.json`, a table's
    * `output.json`, or the `options` of either, for an input or an output of
    * a format. */
  sealed trait Place { def keys: Seq[String]; def title: String }
  case object InputConfig extends Place {
    val keys: Seq[String] = InputFilePath.ConfigKeys
    val title = "config.json, an input's"
  }
  final case class InputOptions(format: String) extends Place {
    val keys: Seq[String] = InputFilePath.optionKeys(format)
    val title = s"config.json's options, a $format input's"
  }
  case object OutputConfig extends Place {
    val keys: Seq[String] = OutputFilePath.ConfigKeys
    val title = "output.json, a table's"
  }
  final case class OutputOptions(format: String) extends Place {
    val keys: Seq[String] = OutputFilePath.optionKeys(format)
    val title = s"output.json's options, a $format output's"
  }

  val Places: Seq[Place] = Seq(InputConfig, InputOptions("csv"), InputOptions("parquet"), OutputConfig,
    OutputOptions("csv"), OutputOptions("parquet"))

  /** The values each key is given, as JSON text: one or more it takes, and
    * ones of the wrong type or out of its range. */
  val Probes: Map[String, Seq[String]] = {
    val bool = Seq("true", "\"FALSE\"", "\"yes\"", "1")
    val size = Seq("1048576", "\"1048576\"", "\"0\"", "\"64MB\"", "-1")
    Map(
      "path" -> Seq("\"data/t.csv\"", "\"data/*.csv\"", "\"\"", "1", "null"),
      "format" -> Seq("\"csv\"", "\"PARQUET\"", "\"tsv\"", "1"),
      "cache" -> Seq("false", "\"false\"", "\"no\"", "0"),
      "options" -> Seq("{}", "\"x\"", "{\"header\": {\"x\": 1}}"),
      "inferSchema" -> Seq("true", "\"false\"", "\"yes\""),
      "header" -> bool,
      "delimiter" -> Seq("\";\"", "\"\\t\"", "\"ab\"", "\"\"", "\"\\n\""),
      "quote" -> Seq("\"'\"", "\",\""),
      "escape" -> Seq("\"\\\\\"", "\",\""),
      "nullValue" -> Seq("\"NA\"", "\"\"", "\",\""),
      "charset" -> Seq("\"ISO-8859-1\"", "\"nope\""),
      "maxRowChars" -> size,
      InputFilePath.PartitionSizeKey -> size,
      InputFilePath.ParquetBinaryAsStringKey -> bool,
      InputFilePath.ParquetMaxPageBytesKey -> size,
      "partitionBy" -> Seq("\"day={{ today }}\"", "\"\"", "1"),
      "maxPartitions" -> Seq("4", "\"4\"", "0", "1.5", "\"x\""),
      "lineEnding" -> Seq("\"\\r\\n\"", "\"\\r\"", "\"x\""),
      "compression" -> Seq("\"gzip\"", "\"NONE\"", "\"lz4\""),
      "parquet_row_group_size" -> size,
      "parquet_write_parallelism" -> Seq("\"4\"", "\"0\"", "\"x\""),
      ExecutionOptions.SpillKey -> bool,
      ExecutionOptions.SpillThresholdKey -> size,
      ExecutionOptions.SpillMaxRunsKey -> Seq("\"8\"", "\"1\"", "\"0\""),
      ExecutionOptions.MetricsKey -> bool)
  }

  def generate(): Generated = {
    val missing = Places.flatMap(_.keys).distinct.filterNot(Probes.contains)
    require(missing.isEmpty, s"keys the loader takes with no values in ConfigKeyTable.Probes: ${missing.mkString(", ")}")
    val body = Places.flatMap { place =>
      val unknown = place match {
        case InputConfig | OutputConfig => Seq("formatt" -> "\"csv\"")
        case InputOptions(f) => Seq((if (f == "csv") "binaryAsString" else "header") -> "true")
        case OutputOptions(f) => Seq((if (f == "csv") "compression" else "lineEnding") -> "\"gzip\"")
      }
      val rows = place.keys.flatMap(k => Probes(k).map(k -> _)) ++ unknown
      val width = rows.map { case (k, v) => k.length + v.length }.max + 3
      ("" +: s"# ${place.title}: ${place.keys.mkString(", ")}" +: rows.map { case (key, value) =>
        val shown = s"$key: $value"
        s"${shown.padTo(width, ' ')}-> ${outcome(place, key, value)}"
      })
    }
    Generated(Semantics.header(File, About) ++ body.drop(1), Vector.empty, Vector.empty)
  }

  private val About: Seq[String] = Seq(
    "Every key a directory job's config files take (plans/testing/30, W8): each key the loader lists, under the file",
    "and the format it applies to, given values of each JSON type, and what DirectoryJobLoader makes of each: what it",
    "loads as, or its refusal in the loader's words. Each file holds just that key beside what it needs: an input",
    "config `{\"path\": \"data/t.csv\"}` (`data/t.parquet` for a parquet input's options) and a table `q` reading it;",
    "a key no file takes is refused too. Job tests read each key's effect (semantics_tables_test names them).")

  /** `s` with a tab and the line breaks written as JSON writes them, so a
    * value holding one stays on its line. */
  private def visible(s: String): String = s.replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")

  /** What the loader makes of `key: value` in `place`. */
  private def outcome(place: Place, key: String, value: String): String = {
    val dir = Files.createTempDirectory("config-keys-")
    try {
      def write(rel: String, text: String): Unit = {
        val p = dir.resolve(rel)
        Files.createDirectories(p.getParent)
        Files.writeString(p, text)
      }
      val input = place match {
        case InputOptions("parquet") => "data/t.parquet"
        case _ => "data/t.csv"
      }
      write("tables/q/main.sql", "SELECT * FROM t")
      place match {
        case InputConfig =>
          val others = if (key == "path") "" else s""""path": "$input", """
          write("inputs/t/config.json", s"{$others\"$key\": $value}")
        case InputOptions(_) => write("inputs/t/config.json", s"""{"path": "$input", "options": {"$key": $value}}""")
        case OutputConfig =>
          write("inputs/t/config.json", s"""{"path": "$input"}""")
          write("tables/q/output.json", s"{\"$key\": $value}")
        case OutputOptions(f) =>
          write("inputs/t/config.json", s"""{"path": "$input"}""")
          write("tables/q/output.json", s"""{"format": "$f", "options": {"$key": $value}}""")
      }
      try {
        val job = DirectoryJobLoader.load(dir, outputDir = Some(dir.resolve("out").toString))
        val in = job.inputs.head
        val out = job.sql.head.outputFile.get
        val read = place match {
          case InputConfig => key match {
            case "path" => s"path ${in.path}"
            case "format" => s"format ${in.format.getOrElse("")}"
            case "cache" => s"cache ${in.cache}"
            case _ => s"options ${in.options}"
          }
          case InputOptions(_) => s"options ${in.options}"
          case OutputConfig => key match {
            case "partitionBy" => s"output ${out.path}"
            case "format" => s"format ${out.detectedFormat}"
            case "maxPartitions" => s"maxPartitions ${out.maxPartitions.getOrElse("")}"
            case _ => s"options ${out.options}"
          }
          case OutputOptions(_) => s"options ${out.options}"
        }
        "loads: " + visible(read.replace(dir.toString, "<job>"))
      } catch {
        case NonFatal(e) => "refused: " + visible(Semantics.message(e).replace(dir.toString, "<job>"))
      }
    } finally {
      val s = Files.walk(dir)
      try s.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(Files.deleteIfExists(_))
      finally s.close()
    }
  }
}
