package com.transformer.temporal

import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.time.{Instant, ZoneOffset, ZonedDateTime}
import java.time.format.DateTimeFormatter
import java.time.temporal.IsoFields
import java.util.Locale

class TemplateRendererTest {

  // Reference: 2026-01-01T05:30:21Z. All assertions below are anchored on this instant.
  private val ref = TemporalVariables(Instant.parse("2026-01-01T05:30:21Z"))

  private def r(s: String): String = TemplateRenderer.render(s, ref)

  @Test def todayYesterdayTomorrow(): Unit = {
    assertEquals("20260101", r("{{ today }}"))
    assertEquals("20251231", r("{{ yesterday }}"))
    assertEquals("20260102", r("{{ tomorrow }}"))
  }

  @Test def todayArithmetic(): Unit = {
    assertEquals("20251227", r("{{ today - 5 }}"))
    assertEquals("20260102", r("{{ today + 1 }}"))
    assertEquals("20251202", r("{{ today - 30 }}"))
    // Compounding: yesterday - 1 should be 20251230
    assertEquals("20251230", r("{{ yesterday - 1 }}"))
  }

  @Test def isoDateAndDatetime(): Unit = {
    assertEquals("2026-01-01", r("{{ iso_date }}"))
    assertEquals("2025-12-31", r("{{ iso_date - 1 }}"))
    assertEquals("2026-01-01T05:30:21", r("{{ iso_datetime }}"))
    assertEquals("2026-01-01T05:30:21Z", r("{{ iso_timestamp }}"))
    // iso_datetime arithmetic is in seconds
    assertEquals("2026-01-01T05:30:20", r("{{ iso_datetime - 1 }}"))
  }

  @Test def calendarComponents(): Unit = {
    assertEquals("2026", r("{{ current_year }}"))
    assertEquals("1", r("{{ current_month }}"))
    assertEquals("1", r("{{ current_day }}"))
    assertEquals("5", r("{{ current_hour }}"))
    assertEquals("30", r("{{ current_minute }}"))
    assertEquals("21", r("{{ current_second }}"))
    assertEquals("4", r("{{ current_dow }}"))         // 2026-01-01 is a Thursday
    assertEquals("1", r("{{ current_quarter }}"))
    assertEquals("1", r("{{ current_week }}"))
    assertEquals("1", r("{{ current_doy }}"))
    assertEquals("202601", r("{{ year_month }}"))
  }

  @Test def calendarComponentArithmetic(): Unit = {
    // Subtracting 13 hours from 05:30:21 gives 2025-12-31 16:30:21 -> hour 16.
    assertEquals("16", r("{{ current_hour - 13 }}"))
    // Subtracting 60 minutes from 05:30:21 gives 04:30:21 -> minute 30 (same).
    assertEquals("30", r("{{ current_minute - 60 }}"))
    // Subtracting 31 minutes gives 04:59:21 -> minute 59.
    assertEquals("59", r("{{ current_minute - 31 }}"))
    // Subtracting 1 year -> 2025.
    assertEquals("2025", r("{{ current_year - 1 }}"))
    // Subtracting 1 month -> December (12), year wraps to 2025.
    assertEquals("12", r("{{ current_month - 1 }}"))
    // Subtracting 1 quarter -> Q4 of previous year.
    assertEquals("4", r("{{ current_quarter - 1 }}"))
    // Subtracting 1 day -> 2025-12-31 -> dow 3 (Wed).
    assertEquals("3", r("{{ current_dow - 1 }}"))
  }

  @Test def paddedComponents(): Unit = {
    assertEquals("01", r("{{ current_month_pad }}"))
    assertEquals("01", r("{{ current_day_pad }}"))
    assertEquals("05", r("{{ current_hour_pad }}"))
    assertEquals("30", r("{{ current_minute_pad }}"))
    assertEquals("21", r("{{ current_second_pad }}"))
    assertEquals("01", r("{{ current_week_pad }}"))
    // Padded arithmetic: hour - 13 -> 16 (no leading zero needed, but still 2-digit)
    assertEquals("16", r("{{ current_hour_pad - 13 }}"))
    // Padded arithmetic: hour - 5 -> 0 -> "00"
    assertEquals("00", r("{{ current_hour_pad - 5 }}"))
  }

  @Test def shortAliases(): Unit = {
    assertEquals("2026", r("{{ year }}"))
    assertEquals("1", r("{{ month }}"))
    assertEquals("1", r("{{ day }}"))
    assertEquals("5", r("{{ hour }}"))
    assertEquals("30", r("{{ minute }}"))
    assertEquals("21", r("{{ second }}"))
  }

  @Test def epochVariables(): Unit = {
    val expectedSecs = ref.executionTime.getEpochSecond.toString
    assertEquals(expectedSecs, r("{{ epoch_seconds }}"))
    val expectedMillis = ref.executionTime.toEpochMilli.toString
    assertEquals(expectedMillis, r("{{ epoch_millis }}"))
    // 60 seconds earlier
    val expectedPrev = (ref.executionTime.getEpochSecond - 60).toString
    assertEquals(expectedPrev, r("{{ epoch_seconds - 60 }}"))
  }

  @Test def multipleSubstitutionsInOneTemplate(): Unit = {
    val out = r("s3://bucket/day={{ today }}/hour={{ current_hour_pad }}/file_{{ epoch_seconds }}.csv")
    assertEquals("s3://bucket/day=20260101/hour=05/file_" + ref.executionTime.getEpochSecond + ".csv", out)
  }

  @Test def noWhitespaceIsAccepted(): Unit = {
    assertEquals("20260101", r("{{today}}"))
    assertEquals("20251227", r("{{today-5}}"))
    assertEquals("20260102", r("{{today+1}}"))
  }

  @Test def unknownVariableThrows(): Unit = {
    try {
      r("{{ no_such_var }}")
      fail("expected IllegalArgumentException")
    } catch {
      case e: IllegalArgumentException =>
        assertTrue(e.getMessage.contains("no_such_var"))
    }
  }

  @Test def sqlStringSubstitution(): Unit = {
    val sql = "SELECT * FROM t WHERE day = '{{ today }}' AND hour = {{ current_hour }}"
    assertEquals("SELECT * FROM t WHERE day = '20260101' AND hour = 5", r(sql))
  }

  /** A template expression the grammar does not read is an error naming it
    * and the grammar. Each was left in the text, so a filter compared against
    * the template's own text and a path made a directory of it, and `{{ today
    * 5 }}` was read as `+ 5` (plans/robustness/28). A `}}` alone, as nested
    * JSON in a string literal ends, is no template. */
  @Test def anExpressionTheGrammarDoesNotReadIsAnError(): Unit = {
    def refused(t: String): String =
      try { r(t); fail(s"$t rendered"); "" } catch { case e: IllegalArgumentException => e.getMessage }
    for ((t, fragment) <- Seq(
           "'{{ today - 1d }}'" -> "{{ today - 1d }}",
           "'{{ today * 2 }}'" -> "{{ today * 2 }}",
           "'{{ today | ds }}'" -> "{{ today | ds }}",
           "'{{}}'" -> "{{}}",
           "'{{ today'" -> "{{ today'",
           "{{ today 5 }}" -> "{{ today 5 }}",
           "a {{ today }} b {{ today + }}" -> "{{ today + }}"))
      assertEquals(s"The template expression '$fragment' is none the renderer reads; it reads {{ name }}, " +
        "{{ name + N }} and {{ name - N }} with N a whole number", refused(t))
    assertEquals("""SELECT '{"a":{"b":1}}' AS j""", r("""SELECT '{"a":{"b":1}}' AS j"""))
    // An offset no BIGINT holds, or one that moves the time past what a date
    // can be, is the same kind of error, where the first threw
    // NumberFormatException.
    assertEquals("The offset in '{{ today + 99999999999999999999 }}' is past what a BIGINT holds",
      refused("{{ today + 99999999999999999999 }}"))
    assertEquals("'{{ today + 999999999999 }}' moves the time past what a date can be",
      refused("{{ today + 999999999999 }}"))
    assertEquals("'{{ epoch_seconds - 9223372036854775807 }}' moves the time past what a date can be",
      refused("{{ epoch_seconds - 9223372036854775807 }}"))
  }

  @Test def yearMonthFormat(): Unit = {
    // year_month should give 6-digit yyyyMM
    assertEquals("202601", r("{{ year_month }}"))
    assertEquals("202512", r("{{ year_month - 1 }}"))
  }

  // ---- every variable, several instants, every offset ---------------------------------

  private val yyyyMMdd = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT)
  private val dashed = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
  private val local = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
  private val zoned = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
  private val yyyyMM = DateTimeFormatter.ofPattern("yyyyMM", Locale.ROOT)
  private def pad(n: Int): String = "%02d".formatLocal(Locale.ROOT, n)

  /** A variable as README defines it: what it shows of a time, and the unit
    * its offset moves the time by, stated here apart from the renderer. */
  private final class Definition(val shift: (ZonedDateTime, Long) => ZonedDateTime, val show: ZonedDateTime => String)
  private def Definition(shift: (ZonedDateTime, Long) => ZonedDateTime, show: ZonedDateTime => String): Definition =
    new Definition(shift, show)

  private val days = (z: ZonedDateTime, n: Long) => z.plusDays(n)
  private val months = (z: ZonedDateTime, n: Long) => z.plusMonths(n)
  private val seconds = (z: ZonedDateTime, n: Long) => z.plusSeconds(n)

  private val Definitions: Map[String, Definition] = {
    val current = Seq(
      "year" -> Definition((z, n) => z.plusYears(n), _.getYear.toString),
      "month" -> Definition(months, _.getMonthValue.toString),
      "day" -> Definition(days, _.getDayOfMonth.toString),
      "hour" -> Definition((z, n) => z.plusHours(n), _.getHour.toString),
      "minute" -> Definition((z, n) => z.plusMinutes(n), _.getMinute.toString),
      "second" -> Definition(seconds, _.getSecond.toString))
    val padded = Seq(
      "month" -> Definition(months, z => pad(z.getMonthValue)),
      "day" -> Definition(days, z => pad(z.getDayOfMonth)),
      "hour" -> Definition((z, n) => z.plusHours(n), z => pad(z.getHour)),
      "minute" -> Definition((z, n) => z.plusMinutes(n), z => pad(z.getMinute)),
      "second" -> Definition(seconds, z => pad(z.getSecond)),
      "week" -> Definition((z, n) => z.plusWeeks(n), z => pad(z.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))))
    Map(
      "today" -> Definition(days, _.format(yyyyMMdd)),
      "yesterday" -> Definition(days, z => z.minusDays(1).format(yyyyMMdd)),
      "tomorrow" -> Definition(days, z => z.plusDays(1).format(yyyyMMdd)),
      "iso_date" -> Definition(days, _.format(dashed)),
      "iso_datetime" -> Definition(seconds, _.format(local)),
      "iso_timestamp" -> Definition(seconds, _.format(zoned)),
      "current_dow" -> Definition(days, _.getDayOfWeek.getValue.toString),
      "current_doy" -> Definition(days, _.getDayOfYear.toString),
      "current_week" -> Definition((z, n) => z.plusWeeks(n), _.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR).toString),
      "current_quarter" -> Definition((z, n) => z.plusMonths(Math.multiplyExact(n, 3L)), z => ((z.getMonthValue + 2) / 3).toString),
      "year_month" -> Definition(months, _.format(yyyyMM)),
      "epoch_seconds" -> Definition(seconds, _.toEpochSecond.toString),
      "epoch_millis" -> Definition((z, n) => z.plus(java.time.Duration.ofMillis(n)), _.toInstant.toEpochMilli.toString)) ++
      current.flatMap { case (k, d) => Seq(s"current_$k" -> d, k -> d) } ++
      padded.map { case (k, d) => s"current_${k}_pad" -> d }
  }

  /** The instants a variable is easy to get wrong at: README's reference, a
    * leap day, a quarter's last day, the last second of a year (31 December
    * of a year with an ISO week 53), the Sunday that ends that week in the
    * next year, and the epoch with milliseconds. At 2026-01-01 the month, the
    * day, the quarter, the week and the day of the year are all 1, so a
    * variable that showed another of them passed. */
  private val Instants: Seq[Instant] = Seq("2026-01-01T05:30:21Z", "2024-02-29T12:00:00Z", "2026-09-30T08:15:00Z",
    "2026-12-31T23:59:59Z", "2027-01-03T00:00:00Z", "1970-01-01T00:00:00.999Z").map(Instant.parse)

  /** Every variable the renderer reads shows what README says of each
    * instant, and each offset moves the time by the variable's unit, either
    * way: eighteen variables had no offset test and every other was tested at
    * one instant (plans/testing/24, finding 5). */
  @Test def everyVariableShowsItsDefinitionAtEveryInstantAndOffset(): Unit = {
    assertEquals("the variables README defines", Definitions.keySet, TemplateRenderer.variables.toSet)
    for (instant <- Instants; (name, d) <- Definitions.toSeq.sortBy(_._1)) {
      val z = instant.atZone(ZoneOffset.UTC)
      assertEquals(s"{{ $name }} at $instant", d.show(z), TemplateRenderer.render(s"{{ $name }}", z))
      for (n <- Seq(1L, 13L, 400L)) {
        assertEquals(s"{{ $name + $n }} at $instant", d.show(d.shift(z, n)), TemplateRenderer.render(s"{{ $name + $n }}", z))
        assertEquals(s"{{ $name - $n }} at $instant", d.show(d.shift(z, -n)), TemplateRenderer.render(s"{{ $name - $n }}", z))
      }
    }
  }

  /** A quarter's offset is checked as a month's is: it multiplied by 3
    * unchecked, so `{{ current_quarter + 6148914691236517206 }}` wrapped
    * round to an offset of 2 and rendered `1`, where the same offset of
    * months was refused (plans/testing/24, finding 5). */
  @Test def aQuartersOffsetIsCheckedAsAMonthsIs(): Unit = {
    def refused(t: String): String =
      try { r(t); fail(s"$t rendered"); "" } catch { case e: IllegalArgumentException => e.getMessage }
    for (t <- Seq("{{ current_quarter + 6148914691236517206 }}", "{{ current_quarter - 3074457345618258603 }}",
        "{{ current_month + 6148914691236517206 }}", "{{ tomorrow + 9223372036854775807 }}",
        "{{ yesterday - 9223372036854775807 }}"))
      assertEquals(s"'$t' moves the time past what a date can be", refused(t))
  }

  /** README's table of variables is what the renderer gives: each template it
    * lists renders the result it shows at its reference time, an alias as the
    * variable it names, each offset moves the time by the unit the table
    * gives, and the table lists every variable the renderer reads. */
  @Test def readmesTableOfVariablesIsWhatTheRendererGives(): Unit = {
    val readme = new String(Files.readAllBytes(Paths.get("README.md")), StandardCharsets.UTF_8).replace("\r\n", "\n")
    val section = readme.split("\n## ").find(_.startsWith("Temporal templating\n"))
      .getOrElse(throw new AssertionError("README.md has no \"## Temporal templating\" section"))
    val rows = section.split("\n").filter(_.startsWith("| `{{")).toSeq
    assertTrue(s"README's table has ${rows.size} rows", rows.size >= 20)
    val Template = """\{\{ ([a-z_]+)(?: ([+-]) (\d+))? \}\}""".r
    val ref = Instant.parse("2026-01-01T05:30:21Z").atZone(ZoneOffset.UTC)
    val units = Map[String, (ZonedDateTime, Long) => ZonedDateTime](
      "days" -> days, "seconds" -> seconds, "months" -> months, "years" -> ((z, n) => z.plusYears(n)),
      "hours" -> ((z, n) => z.plusHours(n)), "minutes" -> ((z, n) => z.plusMinutes(n)),
      "weeks" -> ((z, n) => z.plusWeeks(n)), "quarters (= 3 months)" -> ((z, n) => z.plusMonths(3 * n)),
      "milliseconds" -> ((z, n) => z.plus(java.time.Duration.ofMillis(n))))
    val listed = rows.flatMap { row =>
      val cells = row.split("\\|", -1).map(_.trim)
      val (templates, result, unit) = (Template.findAllMatchIn(cells(1)).toSeq, cells(2), cells(3))
      val results = "`([^`]*)`".r.findAllMatchIn(result).map(_.group(1)).toSeq
      if (result.startsWith("aliases for `current_*`"))
        templates.foreach { t =>
          val v = t.group(1)
          for (i <- Instants; z = i.atZone(ZoneOffset.UTC); n <- Seq(0L, 13L))
            assertEquals(s"README's alias {{ $v }}", TemplateRenderer.render(s"{{ current_$v + $n }}", z),
              TemplateRenderer.render(s"{{ $v + $n }}", z))
        }
      else {
        assertEquals(s"README's row $row: as many results as templates", templates.size, results.size)
        templates.zip(results).foreach { case (t, want) => assertEquals(s"README's ${t.matched}", want, r(t.matched)) }
        val shift = units.getOrElse(unit, throw new AssertionError(s"README's row $row names no unit the test knows"))
        templates.filter(_.group(2) == null).foreach { t =>
          for (n <- Seq(1L, -1L))
            assertEquals(s"README's unit for {{ ${t.group(1)} }}", TemplateRenderer.render(s"{{ ${t.group(1)} }}", shift(ref, n)),
              TemplateRenderer.render(s"{{ ${t.group(1)} ${if (n > 0) "+" else "-"} 1 }}", ref))
        }
      }
      templates.map(_.group(1))
    }.toSet
    assertEquals("the variables README's table lists", TemplateRenderer.variables.toSet, listed)
  }
}
