package com.transformer.cli

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.TimeUnit
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** A transcript: the program as a user starts it, held to what it prints
  * (docs/testing.md, "Transcripts"). A file under `src/test/transcripts/` is
  * a working directory's files, then commands, each followed by what it
  * printed on standard output (`1>` lines) and standard error (`2>` lines)
  * and the code it exited with:
  *
  * {{{
  * # What this transcript holds.
  * file data/t.csv
  * | k,s
  * | 1,x
  * copy examples/jaffle_shop/job job
  * replace job/tables/customers/main.sql 'returning' 'repeat'
  * $ transformer query --table t=data/t.csv --format csv "SELECT * FROM t"
  * 1> k,s
  * 1> 1,x
  * exit 0
  * }}}
  *
  * The items run in order, in a directory of their own: `file` writes the `|`
  * lines after it, `copy` copies a file or directory of the repository,
  * `replace` changes the one place a file holds a text, and `$` runs a
  * command. A command is a shell's words (single and double quotes, a
  * backslash, a line continued after one or inside a quote), `transformer`
  * first, standing for `java -jar` of the deploy jar; `< file` gives it
  * standard input, which is otherwise empty, and a final `| head -n N` closes
  * its standard output after N lines, as `head` does. Standard output's lines
  * come before standard error's: the two are pipes, and their order between
  * each other is not the program's to keep.
  *
  * A line holds no character a reader cannot see: a control character, a
  * format character (a direction control among them), a line or paragraph
  * separator, a space other than U+0020, a private-use or unassigned code
  * point, and a line's last space are written `<U+XXXX>`, a byte that is no
  * part of a UTF-8 character `<0xHH>`, and a `<` that would read as either is
  * written `<U+003C>`. A text or file that does not end with a line break
  * ends with the line `\ no newline at the end`.
  *
  * What cannot be fixed is replaced before the comparison ([[Transcript.filter]]):
  * the scratch directory, the home directory and the temporary directory the
  * child runs in, a duration, the instant a run that names none takes, the
  * order `run` reports tasks in (as they finish, in parallel), and the lines
  * a whole-suite configuration adds to standard error. Everything else is
  * fixed: the zone, locale and encodings, the home directory, and the heap.
  */
final case class Transcript(name: String, items: Vector[Transcript.Item]) {

  /** The file's text, each command followed by `results`' result for it, in
    * order, or by the one it holds when `results` is shorter. */
  def render(results: Seq[Transcript.Result] = Nil): String = {
    val sb = new java.lang.StringBuilder
    var k = 0
    items.foreach {
      case c: Transcript.Command =>
        c.raw.foreach(l => sb.append(l).append('\n'))
        Transcript.renderResult(if (k < results.size) results(k) else c.expected, sb)
        k += 1
      case other => other.raw.foreach(l => sb.append(l).append('\n'))
    }
    sb.toString
  }

  def commands: Vector[Transcript.Command] = items.collect { case c: Transcript.Command => c }
}

object Transcript {

  sealed trait Item { def raw: Vector[String] }
  /** A comment or a blank line, kept as written. */
  final case class Text(raw: Vector[String]) extends Item
  /** `file <path>`: the bytes its `|` lines hold. */
  final case class FileItem(raw: Vector[String], path: String, bytes: Array[Byte]) extends Item
  /** `copy <from> <to>`: a file or directory of the repository, copied. */
  final case class Copy(raw: Vector[String], from: String, to: String) extends Item
  /** `replace <path> <old> <new>`: the one place `path` holds `old`, made `new`. */
  final case class Replace(raw: Vector[String], path: String, old: String, replacement: String) extends Item
  /** `$ transformer <args>`, its standard input from `stdin` when given, its
    * output closed after `head` lines when given, and the result it holds. */
  final case class Command(raw: Vector[String], args: Vector[String], stdin: Option[String], head: Option[Int],
      expected: Result) extends Item {
    /** The command as the transcript writes it, on one line. */
    def text: String = raw.mkString("\n").stripPrefix("$ ")
  }

  /** What a command printed and how it exited, filtered. */
  final case class Result(out: Array[Byte], err: Array[Byte], exit: Int) {
    def outText: String = new String(out, UTF_8)
    def errText: String = new String(err, UTF_8)
  }

  val NoNewline = "\\ no newline at the end"

  // ---------------------------------------------------------------------------
  // Reading and writing a transcript
  // ---------------------------------------------------------------------------

  def read(file: Path): Transcript =
    parse(file.getFileName.toString.stripSuffix(".txt"), new String(Files.readAllBytes(file), UTF_8))

  def parse(name: String, text: String): Transcript = {
    val lines = {
      val all = text.split("\n", -1).toVector
      if (all.lastOption.contains("")) all.dropRight(1) else all
    }
    val items = Vector.newBuilder[Item]
    var i = 0
    def fail(why: String): Nothing = throw new IllegalArgumentException(s"$name.txt, line ${i + 1}: $why")
    /** The `prefix` lines from line `i` on, as text, and the lines they take. */
    def content(prefix: String): (Vector[String], String) = {
      val raw = Vector.newBuilder[String]
      val sb = new java.lang.StringBuilder
      var any = false
      var ended = false
      while (i < lines.size && !ended && (lines(i) == prefix || lines(i).startsWith(prefix + " "))) {
        if (any) sb.append('\n')
        sb.append(lines(i).drop(prefix.length + 1))
        any = true
        raw += lines(i)
        i += 1
        if (i < lines.size && lines(i) == NoNewline) { raw += lines(i); i += 1; ended = true }
      }
      (raw.result(), if (!any) "" else if (ended) sb.toString else sb.append('\n').toString)
    }
    while (i < lines.size) {
      val l = lines(i)
      if (l.isEmpty || l.startsWith("#")) { items += Text(Vector(l)); i += 1 }
      else if (l.startsWith("file ")) {
        val path = l.drop(5)
        i += 1
        val (raw, body) = content("|")
        items += FileItem(l +: raw, path, Escape.bytes(body))
      } else if (l.startsWith("copy ")) {
        Words.split(l.drop(5)) match {
          case Right(Seq(from, to)) => items += Copy(Vector(l), from, to)
          case _ => fail("copy takes a path of the repository and a path in the directory")
        }
        i += 1
      } else if (l.startsWith("replace ")) {
        Words.split(l.drop(8)) match {
          case Right(Seq(path, old, now)) => items += Replace(Vector(l), path, Escape.text(old), Escape.text(now))
          case _ => fail("replace takes a path, the text it holds and the text that replaces it")
        }
        i += 1
      } else if (l.startsWith("$ ")) {
        val raw = mutable.ArrayBuffer(l)
        var words = Words.split(l.drop(2))
        i += 1
        while (words.isLeft && i < lines.size) {
          raw += lines(i)
          words = Words.split(raw.mkString("\n").drop(2))
          i += 1
        }
        val ws = words.fold(why => fail(why), identity)
        if (ws.headOption.forall(_ != "transformer")) fail("a command starts with transformer")
        var args = ws.drop(1)
        var head = Option.empty[Int]
        var stdin = Option.empty[String]
        args match {
          case init :+ "|" :+ "head" :+ "-n" :+ n if n.toIntOption.exists(_ >= 0) => args = init; head = n.toIntOption
          case _ => ()
        }
        args match {
          case init :+ "<" :+ file => args = init; stdin = Some(file)
          case _ => ()
        }
        if (args.contains("<") || args.contains("|")) fail("< file and | head -n N go at the end of a command")
        val (_, out) = content("1>")
        val (_, err) = content("2>")
        val exit =
          if (i < lines.size && lines(i).startsWith("exit ")) { val e = lines(i).drop(5).toIntOption; i += 1; e }
          else None
        items += Command(raw.toVector, args.map(Escape.text), stdin.map(Escape.text), head,
          // A command written without its result yet, which `--update` fills in.
          Result(Escape.bytes(out), Escape.bytes(err), exit.getOrElse(Int.MinValue)))
      } else fail(s"'$l' is no item: a comment, file, copy, replace or a $$ command")
    }
    Transcript(name, items.result())
  }

  private def renderResult(r: Result, sb: java.lang.StringBuilder): Unit = {
    def stream(prefix: String, bytes: Array[Byte]): Unit = Escape.lines(bytes).foreach { case (line, last) =>
      sb.append(prefix)
      if (line.nonEmpty) sb.append(' ').append(line)
      sb.append('\n')
      if (last) sb.append(NoNewline).append('\n')
    }
    stream("1>", r.out)
    stream("2>", r.err)
    sb.append("exit ").append(r.exit).append('\n')
  }

  /** `file`'s `|` lines for `bytes`, as a transcript writes them. */
  def fileLines(bytes: Array[Byte]): Vector[String] = Escape.lines(bytes).flatMap { case (line, last) =>
    Vector(if (line.isEmpty) "|" else "| " + line) ++ (if (last) Vector(NoNewline) else Vector.empty)
  }

  // ---------------------------------------------------------------------------
  // What a line may hold
  // ---------------------------------------------------------------------------

  object Escape {
    private val Code = """<U\+([0-9A-F]{4,6})>|<0x([0-9A-F]{2})>""".r

    /** Whether code point `cp` is written as an escape: a reader cannot see it. */
    def hidden(cp: Int): Boolean = Character.getType(cp) match {
      case Character.CONTROL | Character.FORMAT | Character.LINE_SEPARATOR | Character.PARAGRAPH_SEPARATOR |
          Character.PRIVATE_USE | Character.SURROGATE | Character.UNASSIGNED => true
      case Character.SPACE_SEPARATOR => cp != ' '
      case _ => false
    }

    /** `s` with its escapes read: a `<U+XXXX>` the character, and no `<0xHH>`. */
    def text(s: String): String = {
      val b = bytes(s)
      val back = new String(b, UTF_8)
      if (!java.util.Arrays.equals(back.getBytes(UTF_8), b))
        throw new IllegalArgumentException(s"'$s' holds a byte that is no part of a UTF-8 character")
      back
    }

    /** The bytes `s` stands for: its text as UTF-8, a `<U+XXXX>` its
      * character's, a `<0xHH>` that byte. */
    def bytes(s: String): Array[Byte] = {
      val out = new ByteArrayOutputStream()
      var at = 0
      Code.findAllMatchIn(s).foreach { m =>
        out.write(s.substring(at, m.start).getBytes(UTF_8))
        if (m.group(1) != null) out.write(new String(Character.toChars(Integer.parseInt(m.group(1), 16))).getBytes(UTF_8))
        else out.write(Integer.parseInt(m.group(2), 16))
        at = m.end
      }
      out.write(s.substring(at).getBytes(UTF_8))
      out.toByteArray
    }

    /** `bytes` as the lines a transcript writes, each with whether it is a
      * last line no line break ends. */
    def lines(bytes: Array[Byte]): Vector[(String, Boolean)] = {
      if (bytes.isEmpty) return Vector.empty
      val units = decode(bytes)
      val lines = Vector.newBuilder[(String, Boolean)]
      var from = 0
      var k = 0
      while (k <= units.length) {
        if (k == units.length || units(k) == '\n'.toInt) {
          if (k < units.length) lines += (line(units, from, k) -> false)
          else if (from < units.length) lines += (line(units, from, k) -> true)
          from = k + 1
        }
        k += 1
      }
      lines.result()
    }

    /** The code points of `bytes`, a byte that is no part of a UTF-8
      * character as its value minus 256 (so below zero). */
    private def decode(b: Array[Byte]): Array[Int] = {
      val out = mutable.ArrayBuilder.make[Int]
      val n = b.length
      var i = 0
      def cont(j: Int, lo: Int = 0x80, hi: Int = 0xbf): Boolean = j < n && (b(j) & 0xff) >= lo && (b(j) & 0xff) <= hi
      while (i < n) {
        val b0 = b(i) & 0xff
        // RFC 3629's table: the first byte decides the second's range.
        val (len, lo, hi) =
          if (b0 < 0x80) (1, 0, 0)
          else if (b0 >= 0xc2 && b0 <= 0xdf) (2, 0x80, 0xbf)
          else if (b0 == 0xe0) (3, 0xa0, 0xbf)
          else if ((b0 >= 0xe1 && b0 <= 0xec) || b0 == 0xee || b0 == 0xef) (3, 0x80, 0xbf)
          else if (b0 == 0xed) (3, 0x80, 0x9f)
          else if (b0 == 0xf0) (4, 0x90, 0xbf)
          else if (b0 >= 0xf1 && b0 <= 0xf3) (4, 0x80, 0xbf)
          else if (b0 == 0xf4) (4, 0x80, 0x8f)
          else (0, 0, 0)
        val ok = len == 1 || (len > 1 && cont(i + 1, lo, hi) && (len < 3 || cont(i + 2)) && (len < 4 || cont(i + 3)))
        if (!ok) { out += (b0 - 256); i += 1 }
        else {
          val cp = len match {
            case 1 => b0
            case 2 => ((b0 & 0x1f) << 6) | (b(i + 1) & 0x3f)
            case 3 => ((b0 & 0x0f) << 12) | ((b(i + 1) & 0x3f) << 6) | (b(i + 2) & 0x3f)
            case _ => ((b0 & 0x07) << 18) | ((b(i + 1) & 0x3f) << 12) | ((b(i + 2) & 0x3f) << 6) | (b(i + 3) & 0x3f)
          }
          out += cp
          i += len
        }
      }
      out.result()
    }

    private def line(units: Array[Int], from: Int, until: Int): String = {
      val sb = new java.lang.StringBuilder
      var k = from
      while (k < until) {
        val u = units(k)
        if (u < 0) sb.append("<0x%02X>".formatLocal(Locale.ROOT, u + 256))
        else if (hidden(u) || (u == ' ' && k == until - 1) || (u == '<' && readsAsCode(units, k + 1, until)))
          sb.append("<U+%04X>".formatLocal(Locale.ROOT, u))
        else sb.appendCodePoint(u)
        k += 1
      }
      sb.toString
    }

    /** Whether the code points from `k` would read, after a `<`, as an escape. */
    private def readsAsCode(units: Array[Int], k: Int, until: Int): Boolean = {
      val rest = new java.lang.StringBuilder("<")
      var j = k
      while (j < until && j < k + 9 && units(j) >= 0) { rest.appendCodePoint(units(j)); j += 1 }
      Code.findPrefixOf(rest).isDefined
    }
  }

  // ---------------------------------------------------------------------------
  // A command's words, as a shell splits them
  // ---------------------------------------------------------------------------

  object Words {

    /** `s` cut into words as `sh` cuts them, quotes and backslashes read and
      * no expansion made; Left when a quote or a line is left open. */
    def split(s: String): Either[String, Vector[String]] = {
      val words = Vector.newBuilder[String]
      val word = new java.lang.StringBuilder
      var inWord = false
      var i = 0
      val n = s.length
      while (i < n) {
        val c = s.charAt(i)
        if (c == '\\') {
          if (i + 1 >= n) return Left("the command ends with a backslash")
          if (s.charAt(i + 1) != '\n') { word.append(s.charAt(i + 1)); inWord = true }
          i += 2
        } else if (c == '\'') {
          val close = s.indexOf('\'', i + 1)
          if (close < 0) return Left("a single quote is never closed")
          word.append(s, i + 1, close)
          inWord = true
          i = close + 1
        } else if (c == '"') {
          i += 1
          var closed = false
          while (i < n && !closed) {
            val d = s.charAt(i)
            if (d == '"') { closed = true; i += 1 }
            else if (d == '\\' && i + 1 < n && "\"\\$`\n".indexOf(s.charAt(i + 1).toInt) >= 0) {
              if (s.charAt(i + 1) != '\n') word.append(s.charAt(i + 1))
              i += 2
            } else { word.append(d); i += 1 }
          }
          if (!closed) return Left("a double quote is never closed")
          inWord = true
        } else if (c == ' ' || c == '\t' || c == '\n') {
          if (inWord) { words += word.toString; word.setLength(0); inWord = false }
          i += 1
        } else { word.append(c); inWord = true; i += 1 }
      }
      if (inWord) words += word.toString
      Right(words.result())
    }
  }

  // ---------------------------------------------------------------------------
  // Running a transcript
  // ---------------------------------------------------------------------------

  /** Runs transcripts as the program: `jar`, the deploy jar, started by this
    * JVM's `java` in a child JVM for each command; `repo` the directory a
    * `copy` reads from (the runfiles tree, which holds the repository's
    * files a test names as data); `scratch` where each transcript gets its
    * directories. */
  final class Runner(jar: Path, repo: Path, scratch: Path, timeoutSeconds: Long = Runner.TimeoutSeconds) {

    private val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString

    /** Run every item of `t` in order, in a directory of its own: each
      * command's result, filtered, and how many milliseconds each took. */
    def run(t: Transcript): (Vector[Result], Vector[Long]) = {
      val root = Files.createTempDirectory(scratch, t.name + "-")
      val dir = Files.createDirectories(root.resolve("work"))
      val home = Files.createDirectories(root.resolve("home"))
      val tmp = Files.createDirectories(root.resolve("tmp"))
      val places = Seq(dir -> "$SCRATCH", home -> "$HOME", tmp -> "$TMP")
      val results = Vector.newBuilder[Result]
      val millis = Vector.newBuilder[Long]
      t.items.foreach {
        case f: FileItem =>
          val p = dir.resolve(f.path)
          Files.createDirectories(p.getParent)
          Files.write(p, f.bytes)
        case c: Copy => copy(repo.resolve(c.from), dir.resolve(c.to))
        case r: Replace =>
          val p = dir.resolve(r.path)
          val before = new String(Files.readAllBytes(p), UTF_8)
          val at = before.indexOf(r.old)
          if (at < 0 || before.indexOf(r.old, at + 1) >= 0)
            throw new IllegalArgumentException(s"${t.name}: ${r.path} holds '${r.old}' ${if (at < 0) "nowhere" else "twice"}")
          Files.write(p, (before.substring(0, at) + r.replacement + before.substring(at + r.old.length)).getBytes(UTF_8))
        case c: Command =>
          val started = System.nanoTime()
          val raw = exec(c, dir, home, tmp)
          millis += (System.nanoTime() - started) / 1000000L
          results += filter(raw, c, places)
        case _: Text => ()
      }
      (results.result(), millis.result())
    }

    private def copy(from: Path, to: Path): Unit =
      if (!Files.isDirectory(from)) { Files.createDirectories(to.getParent); Files.copy(from, to) }
      else {
        val walk = Files.walk(from)
        try walk.iterator.asScala.toVector.foreach { p =>
          val target = to.resolve(from.relativize(p).toString)
          if (Files.isDirectory(p)) Files.createDirectories(target)
          else { Files.createDirectories(target.getParent); Files.copy(p, target) }
        } finally walk.close()
      }

    /** `c` as a child JVM in `dir`: what it printed and its exit code. */
    private def exec(c: Command, dir: Path, home: Path, tmp: Path): Result = {
      val cmd = Vector(java) ++ Runner.JvmFlags ++ Vector(s"-Duser.home=$home", s"-Djava.io.tmpdir=$tmp", "-jar",
        jar.toString) ++ c.args
      val pb = new ProcessBuilder(cmd.asJava).directory(dir.toFile)
      pb.environment().put("HOME", home.toString)
      c.stdin.foreach(f => pb.redirectInput(dir.resolve(f).toFile))
      val p = pb.start()
      if (c.stdin.isEmpty) p.getOutputStream.close()
      val err = drain(p.getErrorStream, None)
      val out = drain(p.getInputStream, c.head)
      val ended = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
      if (!ended) {
        p.destroyForcibly()
        throw new AssertionError(s"'${c.text}' did not end within $timeoutSeconds s")
      }
      Result(out.get(), err.get(), p.exitValue)
    }

    /** Read `in` to its end on a thread of its own, or its first `lines`
      * lines, closing it then, as `head` does. */
    private def drain(in: InputStream, lines: Option[Int]): Drained = {
      val d = new Drained(in, lines)
      d.start()
      d
    }
  }

  object Runner {
    /** The seconds a command may take: each took 0.2 to 2 s (2026-11-15). */
    val TimeoutSeconds = 120L

    /** Every child's flags, after `JAVA_TOOL_OPTIONS`, which a whole-suite
      * configuration sets and these override: the zone, locale and encodings
      * a transcript is written in, and a small heap. */
    val JvmFlags: Vector[String] = Vector("-Xmx256m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
      "-Duser.timezone=UTC", "-Duser.language=en", "-Duser.country=US", "-Dfile.encoding=UTF-8",
      "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
  }

  private final class Drained(in: InputStream, lines: Option[Int]) extends Thread {
    setDaemon(true)
    private val buf = new ByteArrayOutputStream()
    @volatile private var failure: Throwable = null

    override def run(): Unit =
      try {
        lines match {
          case None => in.transferTo(buf)
          case Some(n) =>
            var seen = 0
            var b = if (n == 0) -1 else in.read()
            while (b >= 0) {
              buf.write(b)
              if (b == '\n') seen += 1
              b = if (seen >= n) -1 else in.read()
            }
            in.close()
        }
      } catch { case t: Throwable => failure = t }

    def get(): Array[Byte] = {
      join(TimeUnit.SECONDS.toMillis(Runner.TimeoutSeconds))
      if (failure != null) throw failure
      buf.toByteArray
    }
  }

  // ---------------------------------------------------------------------------
  // What cannot be fixed
  // ---------------------------------------------------------------------------

  /** `r` with what cannot be fixed replaced: each of `places` written by its
    * name, the lines a whole-suite configuration adds to standard error, the
    * order of `run`'s task lines, durations, and the execution time a run
    * that names none takes, its start. */
  def filter(r: Result, c: Command, places: Seq[(Path, String)]): Result = {
    def paths(s: String): String = places.foldLeft(s) { case (acc, (p, name)) =>
      val real = p.toRealPath().toString
      acc.replace(real, name).replace(p.toString, name)
    }
    val instantGiven = c.args.contains("--execution-time")
    val out = runLines(paths(r.outText)).map { l =>
      if (TaskLine.matches(l)) l.replaceAll("""\s+\d+ ms$""", "  # ms")
      else if (!instantGiven && l.startsWith("Execution time: ")) "Execution time: <now>"
      else l
    }
    val err = paths(r.errText).split("\n", -1).toVector.filterNot(ConfigurationLines.matches)
      .map(_.replaceAll("""^Run time: \d+\.\d+ s$""", "Run time: # s"))
    Result(out.mkString("\n").getBytes(UTF_8), err.mkString("\n").getBytes(UTF_8), r.exit)
  }

  /** A line a whole-suite configuration's `JAVA_TOOL_OPTIONS` adds: the
    * JVM's note that it read them, and a drawn size `metamorphic` reports. */
  private object ConfigurationLines {
    def matches(l: String): Boolean =
      l.startsWith("Picked up JAVA_TOOL_OPTIONS: ") || l.startsWith("Picked up _JAVA_OPTIONS: ") ||
        l.matches("""transformer\.metamorphic=-?\d+: .*""")
  }

  private val TaskLine = """  (Succeeded|Failed|ValidationFailed|Skipped|Pending) +(\S+) +rows=.*""".r

  /** `text`'s lines with each run of `run`'s task lines, a task's line and
    * the lines under it, in the order of the tasks' names. */
  private def runLines(text: String): Vector[String] = {
    val lines = text.split("\n", -1).toVector
    val out = Vector.newBuilder[String]
    var i = 0
    while (i < lines.size) {
      if (TaskLine.matches(lines(i))) {
        val blocks = mutable.ArrayBuffer.empty[(String, Vector[String])]
        while (i < lines.size && TaskLine.matches(lines(i))) {
          val TaskLine(_, name) = lines(i): @unchecked
          val block = Vector.newBuilder[String] += lines(i)
          i += 1
          while (i < lines.size && lines(i).startsWith("    ")) { block += lines(i); i += 1 }
          blocks += (name -> block.result())
        }
        blocks.sortBy(_._1).foreach(b => out ++= b._2)
      } else { out += lines(i); i += 1 }
    }
    out.result()
  }

  // ---------------------------------------------------------------------------
  // Comparing
  // ---------------------------------------------------------------------------

  /** Where `actual` differs from `expected`, lines of each around the
    * first and last difference, or None. */
  def diff(name: String, expected: String, actual: String, context: Int = 3): Option[String] =
    if (expected == actual) None
    else {
      val a = expected.split("\n", -1)
      val b = actual.split("\n", -1)
      var s = 0
      while (s < a.length && s < b.length && a(s) == b(s)) s += 1
      var e = 0
      while (e < a.length - s && e < b.length - s && a(a.length - 1 - e) == b(b.length - 1 - e)) e += 1
      val from = math.max(0, s - context)
      val sb = new StringBuilder(s"--- $name (expected)\n+++ $name (actual)\n@@ line ${from + 1} @@\n")
      (from until s).foreach(k => sb.append("  ").append(a(k)).append('\n'))
      (s until a.length - e).foreach(k => sb.append("- ").append(a(k)).append('\n'))
      (s until b.length - e).foreach(k => sb.append("+ ").append(b(k)).append('\n'))
      (a.length - e until math.min(a.length, a.length - e + context)).foreach(k => sb.append("  ").append(a(k)).append('\n'))
      Some(sb.toString)
    }
}
