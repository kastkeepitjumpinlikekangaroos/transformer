package com.transformer.core

import java.nio.file.{FileSystem, FileSystems}
import java.util.Locale

/** What a path's scheme says of it: the one rule every place that reads or
  * writes a path asks (plans/testing/30, decision 2), and the one class that
  * names a scheme (`bytecode_rules_test`'s R11).
  *
  * A path is written with a scheme when it starts with one, a letter and then
  * letters, digits, `+`, `-` or `.`, two characters or more, followed by
  * `://`; one letter is a Windows drive (`C://data` is no scheme). With no
  * scheme, or with `file://` in any case, a path is on this machine. With any
  * other, whatever its case (`gs://`, `s3://`, `S3://`, `s3a://`, `hdfs://`,
  * `abfs://`, `https://`), it is a remote path, which v1 neither reads nor
  * writes, so it is refused as `gs://` and `s3://` always were. Only `gs://`
  * and a lowercase `s3://` used to count: `transformer run job --output
  * s3a://bucket/out` wrote `./s3a:/bucket/out`, and said the job succeeded.
  */
object PathScheme {

  /** The scheme `path` is written with, as written; None when it has none. */
  def of(path: String): Option[String] = {
    val end = path.indexOf("://")
    if (end < 2) None
    else {
      val scheme = path.substring(0, end)
      val valid = scheme.head.isLetter && scheme.head < 0x80 &&
        scheme.forall(c => c < 0x80 && (c.isLetterOrDigit || c == '+' || c == '-' || c == '.'))
      if (valid) Some(scheme) else None
    }
  }

  /** Whether `path` names a place v1 neither reads nor writes: a scheme other
    * than `file`, or a `file://` path that names another machine. */
  def isRemote(path: String): Boolean = localOrNone(path, FileSystems.getDefault).isEmpty

  /** `path` as a path on this machine: as it is without a scheme, and a
    * `file://` path's own (`file:///data/x.csv` and
    * `file://localhost/data/x.csv` are `/data/x.csv`, `file:///C:/data` is
    * `C:/data` on Windows). A remote path throws [[refused]]'s exception. */
  def local(path: String): String = local(path, FileSystems.getDefault)

  /** [[local]] by the rules of `fs`. */
  def local(path: String, fs: FileSystem): String =
    localOrNone(path, fs).getOrElse(throw refused(path))

  /** Why a remote `path` is not read: the refusal a `gs://` input always
    * had, which every remote path now gets. */
  def refused(path: String): UnsupportedOperationException = new UnsupportedOperationException(
    s"Cloud paths are not yet implemented (v1.1). Got: '$path'. " +
      "For v1, download files locally first or use a local path.")

  private def localOrNone(path: String, fs: FileSystem): Option[String] = of(path) match {
    case None => Some(path)
    case Some(scheme) if scheme.toLowerCase(Locale.ROOT) == "file" =>
      val rest = path.substring(scheme.length + "://".length)
      val onThisMachine =
        if (rest.startsWith("/")) Some(rest)
        else if (rest.toLowerCase(Locale.ROOT).startsWith("localhost/")) Some(rest.substring("localhost".length))
        else None
      // `file:///C:/data` names `C:/data` where a path has a drive.
      onThisMachine.map { p =>
        val drive = p.length >= 3 && p(1).isLetter && p(2) == ':'
        if (drive && fs.getSeparator == "\\") p.substring(1) else p
      }
    case Some(_) => None
  }
}
