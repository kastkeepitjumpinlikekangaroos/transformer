package com.transformer.core

import java.time.{Instant, LocalDate, LocalDateTime, OffsetDateTime, ZoneOffset}
import java.time.chrono.IsoChronology
import java.time.format.{DateTimeFormatter, DateTimeFormatterBuilder, DateTimeParseException, ResolverStyle}
import java.time.temporal.ChronoField

/** The text of a date and of a timestamp, read one way wherever text becomes
  * one: a CSV field (`CsvValues`) and a CAST from a string, which reads a
  * `DATE '...'` or `TIMESTAMP '...'` literal and a string beside a date too
  * (`Casts`). The grammar is ISO 8601's extended format, read strictly:
  *
  *   - DATE: `yyyy-MM-dd`, a year past 9999 or before 1 with a sign
  *     (`+10000-01-01`, `-0001-06-15`).
  *   - TIMESTAMP: a date, then optionally `T` and a time `HH:mm`, `HH:mm:ss`
  *     or `HH:mm:ss` with up to nine digits of a fraction, then optionally
  *     `Z` or an offset of hours and minutes (`+02:00`, `-05:30`, `+02`). A
  *     date alone is its midnight, and a time with no zone is UTC.
  *
  * The letters are capitals, the hour is 0 to 23 and the second 0 to 59:
  * `2024-01-01t12:00:00z`, `T24:00:00` and the leap second `23:59:60` are
  * none (plans/testing/24, decision 5), where a CSV column, which read
  * `Instant.parse`'s grammar, took the first as noon, the second as the next
  * day's midnight and the third as `23:59:59`, and a CAST refused all three.
  * An offset with seconds (`+02:00:30`) is none either, as ISO 8601 has
  * none, and a zone after a time with no seconds (`T12:00Z`) is read, which
  * a CSV column refused. A CAST's text may write a space where ISO writes the
  * `T` (`2024-01-01 12:00:00`), as SQL does; a CSV field's may not, so a
  * column of such text is a STRING, as it always was. Each reader returns the
  * value or throws [[NotATime]], which carries no stack; the caller names the
  * text and the type in an error of its own. */
object DateTimeText {

  /** Text that is no value of the type it was read as. */
  object NotATime extends RuntimeException(null, null, false, false)

  /** The date `s` writes. */
  def date(s: String): LocalDate =
    try LocalDate.parse(s, Date)
    catch { case _: DateTimeParseException => throw NotATime }

  /** The instant `s` writes, to the nanosecond: a date alone its midnight
    * UTC, a time with no zone UTC. With `spaceSeparator` a space may stand
    * where ISO writes the `T`, as a CAST's text may write it. */
  def timestamp(s: String, spaceSeparator: Boolean): Instant = {
    val iso = if (spaceSeparator && s.length > 10 && s.charAt(10) == ' ') s.substring(0, 10) + "T" + s.substring(11) else s
    val parsed =
      try Timestamp.parse(iso)
      catch { case _: DateTimeParseException => throw NotATime }
    if (parsed.isSupported(ChronoField.OFFSET_SECONDS)) OffsetDateTime.from(parsed).toInstant
    else if (parsed.isSupported(ChronoField.HOUR_OF_DAY)) LocalDateTime.from(parsed).toInstant(ZoneOffset.UTC)
    else LocalDate.from(parsed).atStartOfDay(ZoneOffset.UTC).toInstant
  }

  /** `yyyy-MM-dd`, case and resolution strict. */
  private val Date: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

  /** A date, then optionally `T`, a time and then optionally `Z` or an
    * offset. Neither part reads letters in another case: the JDK's
    * `ISO_LOCAL_DATE_TIME` and `ISO_INSTANT` read them case-insensitively,
    * and the second reads 24:00 and a leap second too. */
  private val Timestamp: DateTimeFormatter = new DateTimeFormatterBuilder()
    .append(DateTimeFormatter.ISO_LOCAL_DATE)
    .optionalStart()
    .appendLiteral('T')
    .append(DateTimeFormatter.ISO_LOCAL_TIME)
    .optionalStart().appendOffset("+HH:mm", "Z").optionalEnd()
    .optionalEnd()
    .toFormatter()
    .withChronology(IsoChronology.INSTANCE)
    .withResolverStyle(ResolverStyle.STRICT)
}
