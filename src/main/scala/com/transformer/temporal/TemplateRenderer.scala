package com.transformer.temporal

import java.time.{Duration, ZonedDateTime}
import java.time.format.DateTimeFormatter
import java.time.temporal.{IsoFields, WeekFields}
import java.util.Locale
import scala.util.matching.Regex

/** Jinja-style template renderer for SQL strings and output file paths.
  *
  * Variables resolve against a [[TemporalVariables]] reference time; every variable
  * supports `± N` arithmetic in the variable's natural unit. All times are UTC.
  *
  * Examples (reference = 2026-01-01T05:30:21Z):
  * {{{
  *   {{ today }}              -> 20260101
  *   {{ today - 5 }}          -> 20251227
  *   {{ yesterday }}          -> 20251231
  *   {{ current_hour }}       -> 5
  *   {{ current_hour - 13 }}  -> 16
  *   {{ iso_date - 1 }}       -> 2025-12-31
  *   {{ epoch_seconds }}      -> 1767245421
  * }}}
  */
object TemplateRenderer {

  /** The grammar: a name, and an offset written as `+ N` or `- N`, N a
    * whole number. */
  private val Pattern: Regex = """\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*(?:([+-])\s*(\d+))?\s*\}\}""".r

  private final case class Var(
      shift: (ZonedDateTime, Long) => ZonedDateTime,
      format: ZonedDateTime => String,
      preOffset: Long = 0L
  ) {
    def apply(ref: ZonedDateTime, userOffset: Long): String =
      format(shift(ref, Math.addExact(preOffset, userOffset)))
  }

  private val yyyyMMdd: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT)
  private val yyyy_MM_dd: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
  private val isoDateTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
  private val isoTimestamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
  private val yyyyMM: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMM", Locale.ROOT)

  private val plusDays: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusDays(n)
  private val plusMonths: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusMonths(n)
  private val plusYears: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusYears(n)
  private val plusHours: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusHours(n)
  private val plusMinutes: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusMinutes(n)
  private val plusSeconds: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusSeconds(n)
  private val plusWeeks: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusWeeks(n)
  // A quarter is three months, the product checked as a month's offset is:
  // unchecked, `current_quarter + 6148914691236517206` wrapped round to 2.
  private val plusQuarters: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plusMonths(Math.multiplyExact(n, 3L))
  private val plusMillis: (ZonedDateTime, Long) => ZonedDateTime = (z, n) => z.plus(Duration.ofMillis(n))

  private val vars: Map[String, Var] = Map(
    // -------- Compact yyyyMMdd dates --------
    "today" -> Var(plusDays, _.format(yyyyMMdd)),
    "yesterday" -> Var(plusDays, _.format(yyyyMMdd), preOffset = -1L),
    "tomorrow" -> Var(plusDays, _.format(yyyyMMdd), preOffset = 1L),

    // -------- ISO dates/times --------
    "iso_date" -> Var(plusDays, _.format(yyyy_MM_dd)),
    "iso_datetime" -> Var(plusSeconds, _.format(isoDateTime)),
    "iso_timestamp" -> Var(plusSeconds, _.format(isoTimestamp)),

    // -------- Calendar components (unpadded) --------
    "current_year" -> Var(plusYears, _.getYear.toString),
    "current_month" -> Var(plusMonths, _.getMonthValue.toString),
    "current_day" -> Var(plusDays, _.getDayOfMonth.toString),
    "current_hour" -> Var(plusHours, _.getHour.toString),
    "current_minute" -> Var(plusMinutes, _.getMinute.toString),
    "current_second" -> Var(plusSeconds, _.getSecond.toString),
    "current_dow" -> Var(plusDays, _.getDayOfWeek.getValue.toString),
    "current_doy" -> Var(plusDays, _.getDayOfYear.toString),
    "current_week" -> Var(plusWeeks, z => z.get(WeekFields.ISO.weekOfWeekBasedYear).toString),
    "current_quarter" -> Var(plusQuarters, z => z.get(IsoFields.QUARTER_OF_YEAR).toString),
    "year_month" -> Var(plusMonths, _.format(yyyyMM)),

    // -------- Calendar components (zero-padded to 2) --------
    "current_month_pad" -> Var(plusMonths, z => "%02d".formatLocal(Locale.ROOT, z.getMonthValue)),
    "current_day_pad" -> Var(plusDays, z => "%02d".formatLocal(Locale.ROOT, z.getDayOfMonth)),
    "current_hour_pad" -> Var(plusHours, z => "%02d".formatLocal(Locale.ROOT, z.getHour)),
    "current_minute_pad" -> Var(plusMinutes, z => "%02d".formatLocal(Locale.ROOT, z.getMinute)),
    "current_second_pad" -> Var(plusSeconds, z => "%02d".formatLocal(Locale.ROOT, z.getSecond)),
    "current_week_pad" -> Var(plusWeeks, z => "%02d".formatLocal(Locale.ROOT, z.get(WeekFields.ISO.weekOfWeekBasedYear))),

    // -------- Short aliases --------
    "year" -> Var(plusYears, _.getYear.toString),
    "month" -> Var(plusMonths, _.getMonthValue.toString),
    "day" -> Var(plusDays, _.getDayOfMonth.toString),
    "hour" -> Var(plusHours, _.getHour.toString),
    "minute" -> Var(plusMinutes, _.getMinute.toString),
    "second" -> Var(plusSeconds, _.getSecond.toString),

    // -------- Epoch --------
    "epoch_seconds" -> Var(plusSeconds, _.toEpochSecond.toString),
    "epoch_millis" -> Var(plusMillis, _.toInstant.toEpochMilli.toString)
  )

  /** The names of every variable, sorted: README's table lists each
    * (template_renderer_test holds it to them). */
  def variables: Seq[String] = vars.keys.toSeq.sorted

  /** Substitute every `{{ … }}` expression in `template` against `vars.executionTime` (UTC).
    *
    * @throws IllegalArgumentException if a template references an unknown
    *   variable, an offset is past a BIGINT or moves the time past what a date
    *   can be, or a `{{` is left that starts no expression of the grammar.
    *   Airflow renders its own `{{ }}` before a job reads the text, so one left
    *   is always a mistake, which used to stay in the text: a filter compared
    *   against the template, and a path made a directory of it
    *   (plans/robustness/28). A `}}` alone, as a JSON object ends, is text.
    */
  def render(template: String, variables: TemporalVariables): String =
    render(template, variables.zonedExecutionTime)

  def render(template: String, ref: ZonedDateTime): String = {
    val rendered = Pattern.replaceAllIn(template, m => {
      val name = m.group(1).toLowerCase(Locale.ROOT)
      val v = vars.getOrElse(
        name,
        throw new IllegalArgumentException(
          s"Unknown template variable '{{ $name }}'. Known variables: [${vars.keys.toSeq.sorted.mkString(", ")}]"
        )
      )
      val offset: Long = Option(m.group(3)) match {
        case None => 0L
        case Some(n) =>
          val magnitude =
            try java.lang.Long.parseLong(n)
            catch {
              case _: NumberFormatException =>
                throw new IllegalArgumentException(s"The offset in '${m.matched}' is past what a BIGINT holds")
            }
          if (m.group(2) == "-") -magnitude else magnitude
      }
      val value =
        try v(ref, offset)
        catch {
          case _: java.time.DateTimeException | _: ArithmeticException =>
            throw new IllegalArgumentException(s"'${m.matched}' moves the time past what a date can be")
        }
      // Replacement is fed to Matcher#appendReplacement which interprets $ and \.
      Regex.quoteReplacement(value)
    })
    // Each `{{` left starts an expression the grammar does not read: up to
    // its `}}`, or the end of the text when it has none.
    val open = rendered.indexOf("{{")
    if (open >= 0) {
      val close = rendered.indexOf("}}", open)
      val fragment = if (close < 0) rendered.substring(open) else rendered.substring(open, close + 2)
      throw new IllegalArgumentException(
        s"The template expression '$fragment' is none the renderer reads; it reads {{ name }}, {{ name + N }} " +
          "and {{ name - N }} with N a whole number")
    }
    rendered
  }
}
