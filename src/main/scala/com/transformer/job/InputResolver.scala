package com.transformer.job

import com.transformer.core.{CatalogView, OptionValues, PathScheme}
import com.transformer.read.csv.{CsvOptions, CsvReader, PathGlob}
import com.transformer.read.parquet.ParquetReader

import java.nio.file.{Path, Paths}

/** Resolves an [[InputFilePath]] into a concrete [[CatalogView]] backed by a reader. */
object InputResolver {

  def resolve(input: InputFilePath): CatalogView = {
    if (input.isCloud) throw PathScheme.refused(input.path)
    input.detectedFormat match {
      case "csv" =>
        val target = input.options.get(InputFilePath.PartitionSizeKey)
          .map(OptionValues.positiveLong(InputFilePath.PartitionSizeKey, _))
          .getOrElse(CsvOptions.DefaultPartitionBytes)
        val files = filesOf(input)
        if (files.isEmpty) throw new IllegalArgumentException(s"No CSV files matched '${input.path}'")
        new CsvReader(files, CsvOptions.fromMap(input.options).copy(partitionBytes = target))
      case "parquet" =>
        val target = input.options.get(InputFilePath.PartitionSizeKey)
          .map(OptionValues.positiveLong(InputFilePath.PartitionSizeKey, _))
          .getOrElse(ParquetReader.DefaultTargetBytesPerPartition)
        val binaryAsString = input.options.get(InputFilePath.ParquetBinaryAsStringKey)
          .exists(OptionValues.bool(InputFilePath.ParquetBinaryAsStringKey, _))
        val maxPageBytes = input.options.get(InputFilePath.ParquetMaxPageBytesKey)
          .map(OptionValues.positiveLong(InputFilePath.ParquetMaxPageBytesKey, _))
          .getOrElse(ParquetReader.DefaultMaxPageBytes)
        val files = filesOf(input)
        if (files.isEmpty) throw new IllegalArgumentException(s"No Parquet files matched '${input.path}'")
        ParquetReader.fromFiles(files, com.transformer.core.ColumnarBatch.DefaultCapacity, target, binaryAsString,
          maxPageBytes)
      case other =>
        throw new IllegalArgumentException(
          s"Unsupported format '$other' for path '${input.path}'. Supported: csv, parquet."
        )
    }
  }

  /** The files `input` names, its base directory read as it is. */
  private def filesOf(input: InputFilePath): IndexedSeq[Path] =
    PathGlob.expand(input.baseDir.map(Paths.get(_)), input.path).toIndexedSeq
}
