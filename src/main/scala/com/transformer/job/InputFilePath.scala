package com.transformer.job

import com.transformer.core.{OptionValues, PathScheme}
import com.transformer.read.csv.CsvOptions
import com.transformer.read.parquet.ParquetReader

import java.util.Locale

/** Description of one input source.
  *
  * `path` may be a literal file, a directory, or a glob. A path with a scheme
  * other than `file://` (`gs://`, `s3://`, `s3a://`, `hdfs://`, in any case)
  * is recognized but unsupported in v1, and fails its load
  * ([[com.transformer.core.PathScheme]]); a `file://` path is a local one.
  *
  * `baseDir` is the directory a relative `path` resolves under, read as it
  * is: its name is never a pattern, so a job directory under `Projects
  * [work]/` reads its inputs. A directory job's inputs have their job
  * directory, and their `path` joined to it; without one a relative path
  * resolves under the working directory. What the config wrote is a pattern
  * only when it names no file ([[com.transformer.read.csv.PathGlob]]).
  *
  * `options` is a flat string-keyed bag; semantics depend on the file format.
  * For CSV see [[com.transformer.read.csv.CsvOptions.fromMap]]. A format
  * other than csv or parquet, an option the format does not read and a value
  * that is none of its option's are errors when the input is declared, from
  * a directory job's config file, from code or from the GUI: each used to be
  * ignored, or to fall back to a default (plans/robustness/27).
  */
final case class InputFilePath(
    path: String,
    viewName: String,
    options: Map[String, String] = Map.empty,
    cache: Boolean = true,
    format: Option[String] = None,
    baseDir: Option[String] = None
) {
  InputFilePath.check(this)

  def detectedFormat: String = format.map(_.toLowerCase(Locale.ROOT)).getOrElse {
    val lower = path.toLowerCase(Locale.ROOT)
    if (lower.endsWith(".parquet")) "parquet"
    else if (lower.endsWith(".csv")) "csv"
    else if (lower.contains(".parquet")) "parquet"  // matches globs like *.parquet
    else if (lower.contains(".csv")) "csv"
    else "csv" // pragmatic default; user can override with `format`
  }

  /** Whether `path` is one v1 does not read: a scheme other than `file`. */
  def isCloud: Boolean = PathScheme.isRemote(path)
}

object InputFilePath {

  /** The keys of an input's config file; its directory gives `viewName`. */
  val ConfigKeys: Seq[String] = Seq("path", "options", "cache", "format")

  /** The formats an input is read as and an output written as. */
  val Formats: Seq[String] = Seq("csv", "parquet")

  /** An input's target bytes per partition: a parquet file's row groups, or
    * a UTF-8 CSV file's text. */
  val PartitionSizeKey: String = "read_partition_size_bytes"

  /** A parquet input's: read each `BINARY` column with no annotation as a
    * `STRING` of its UTF-8 bytes, as Spark's option of the name does, for the
    * text older writers (Impala, old Hive) stored unannotated. Off by
    * default, when such a column is a `BINARY`. */
  val ParquetBinaryAsStringKey: String = "binaryAsString"

  /** A parquet input's: the most bytes one page of it may hold uncompressed,
    * a whole number of 1 or more; a page whose header gives more is refused
    * before anything is allocated for it, naming the option. 1 GiB by
    * default (`ParquetReader.DefaultMaxPageBytes`). */
  val ParquetMaxPageBytesKey: String = ParquetReader.MaxPageBytesOption

  /** The option keys an input of `format` reads. */
  def optionKeys(format: String): Seq[String] =
    if (format == "parquet") Seq(PartitionSizeKey, ParquetBinaryAsStringKey, ParquetMaxPageBytesKey)
    else CsvOptions.Keys :+ PartitionSizeKey

  /** `format`, when it names one of [[Formats]]; `role` says whose. */
  private[job] def checkFormat(format: Option[String], role: String): Unit =
    format.foreach { f =>
      if (!Formats.contains(f.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException(
        s"Unsupported format '$f'; an $role is ${Formats.mkString(" or ")}")
    }

  /** An option `accepted` does not hold, named with the keys it does. */
  private[job] def refuseUnknown(options: Map[String, String], accepted: Seq[String], whose: String): Unit =
    OptionValues.unknown(options, accepted).headOption.foreach { key =>
      throw new IllegalArgumentException(s"Unknown option '$key' for $whose, which reads ${accepted.mkString(", ")}")
    }

  private def check(in: InputFilePath): Unit = {
    checkFormat(in.format, "input")
    val format = in.detectedFormat
    refuseUnknown(in.options, optionKeys(format), s"a $format input")
    in.options.get(PartitionSizeKey).foreach(OptionValues.positiveLong(PartitionSizeKey, _))
    if (format == "parquet") {
      in.options.get(ParquetBinaryAsStringKey).foreach(OptionValues.bool(ParquetBinaryAsStringKey, _))
      in.options.get(ParquetMaxPageBytesKey).foreach(OptionValues.positiveLong(ParquetMaxPageBytesKey, _))
    } else if (!CsvOptions.fromMap(in.options).inferSchema) throw new IllegalArgumentException(
      "Option 'inferSchema' false reads a CSV file by declared column types, which an input cannot declare, so its " +
        "load always failed; leave it true, and CAST a column whose inferred type is not the one wanted")
  }
}
