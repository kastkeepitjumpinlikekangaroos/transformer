package com.transformer.gui

import com.transformer.core.{Json, JsonArray, JsonNumber, JsonObject, JsonString}
import com.transformer.fuzz.VimKeyGen

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.jdk.CollectionConverters._

/** Records Neovim's answers for the vim engine's corpus (src/test/data/vim/),
  * by hand and offline, as the agreed corpus is recorded:
  *
  * {{{
  * bazel run //src/test/scala/com/transformer/gui:vim_corpus -- generated [first-seed count]
  * bazel run //src/test/scala/com/transformer/gui:vim_corpus -- vscodevim
  * }}}
  *
  * `generated` draws [[VimKeyGen]]'s cases (seeds 0 to 1999 unless given)
  * and writes `neovim.txt`; `vscodevim` reads the inputs of VSCodeVim's tests
  * from `vscodevim/cases.txt` and writes `vscodevim.txt`, each case with the
  * answer VSCodeVim's test gives beside Neovim's. Each case runs in a fresh
  * `nvim --clean --headless -u NONE -n -i NONE` (`vim_record.lua` says how), so
  * no state is carried between cases and nothing of the user's Neovim is read
  * or written. A decision a written file cites (its seventh field) is kept
  * for a case whose keys and text are the same. Needs `nvim` on `PATH`.
  */
object VimCorpus {

  private val Driver = "src/test/scala/com/transformer/gui/vim_record.lua"
  private val Dir = "src/test/data/vim"
  private val TimeoutSeconds = 20L

  /** A case's input: the text with its cursor, and the keys. */
  final case class Input(id: String, text: String, cursor: Int, keys: String, extra: Vector[(String, String)])

  def main(args: Array[String]): Unit = {
    val root = Option(System.getenv("BUILD_WORKSPACE_DIRECTORY")).map(Paths.get(_)).getOrElse(Paths.get("."))
    val nvimVersion = version()
    args.toList match {
      case "generated" :: rest =>
        val (first, count) = rest match {
          case f :: c :: Nil => (f.toLong, c.toInt)
          case Nil => (0L, 2000)
          case _ => usage()
        }
        val inputs = (first until first + count).map { s =>
          val c = VimKeyGen.generate(s)
          Input(s"g$s", c.text, c.cursor, c.keys, Vector.empty)
        }.toVector
        val out = root.resolve(Dir).resolve("neovim.txt")
        val header = Vector(
          "# Neovim's answers to VimKeyGen's cases (plans/testing/31, W2): src/test/data/vim/README.md says how",
          s"# they are recorded and read. Recorded with $nvimVersion, a fresh",
          "# `nvim --clean --headless -u NONE -n -i NONE` a case, shiftwidth=2 expandtab, its default mappings on.",
          s"# Seeds $first to ${first + count - 1}.",
          "# Fields: id, text before (| at the cursor), keys, text after, mode, bell, decision, registers.")
        record(root, inputs, out, header)
      case "vscodevim" :: Nil =>
        val source = root.resolve(Dir).resolve("vscodevim/cases.txt")
        val inputs = Files.readAllLines(source, StandardCharsets.UTF_8).asScala.toVector
          .filter(l => l.nonEmpty && !l.startsWith("#"))
          .map { l =>
            val f = l.split("\t", -1)
            val (text, cursor) = VimCases.unescape(f(1)) match {
              case (t, Some(c)) => (t, c)
              case _ => throw new IllegalArgumentException(s"no cursor in $l")
            }
            Input(f(0), text, cursor, f(2), Vector("vscodevim" -> f(3), "vscodevim-mode" -> f(4)))
          }
        val out = root.resolve(Dir).resolve("vscodevim.txt")
        val header = Vector(
          "# Neovim's answers to the inputs of VSCodeVim's tests (vscodevim/README.md), each with the answer",
          "# VSCodeVim's test gives (vscodevim=, vscodevim-mode=). src/test/data/vim/README.md says how they are",
          s"# recorded and read. Recorded with $nvimVersion, a fresh",
          "# `nvim --clean --headless -u NONE -n -i NONE` a case, shiftwidth=2 expandtab, its default mappings on.",
          "# Fields: id, text before (| at the cursor), keys, text after, mode, bell, decision, registers, VSCodeVim's.")
        record(root, inputs, out, header)
      case _ => usage()
    }
  }

  private def usage(): Nothing = {
    System.err.println("usage: vim_corpus generated [first-seed count] | vim_corpus vscodevim")
    sys.exit(2)
  }

  private def version(): String = {
    val p = new ProcessBuilder("nvim", "--version").redirectErrorStream(true).start()
    val first = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8).linesIterator.nextOption()
    p.waitFor()
    first.getOrElse(throw new IllegalStateException("nvim --version printed nothing"))
  }

  private def record(root: Path, inputs: Vector[Input], out: Path, header: Vector[String]): Unit = {
    val kept: Map[String, (String, String, Option[String])] =
      if (Files.exists(out)) VimCases.read(out)._2.map(c => c.id -> (VimCases.mark(c.before, c.cursor), c.keys, c.decision)).toMap
      else Map.empty
    val driver = root.resolve(Driver).toAbsolutePath
    val scratch = Files.createTempDirectory("vim-corpus-")
    val pool = Executors.newFixedThreadPool(math.max(1, math.min(8, Runtime.getRuntime.availableProcessors() / 2)))
    val started = System.nanoTime()
    try {
      val futures = inputs.map(in => pool.submit(new Callable[Either[String, VimCase]] {
        def call(): Either[String, VimCase] = runOne(driver, scratch, in)
      }))
      val results = futures.map(_.get())
      val failures = results.collect { case Left(e) => e }
      failures.foreach(e => System.err.println(s"[vim-corpus] $e"))
      val cases = results.collect { case Right(c) => c }.map { c =>
        kept.get(c.id) match {
          case Some((before, keys, decision)) if before == VimCases.mark(c.before, c.cursor) && keys == c.keys =>
            c.copy(decision = decision)
          case _ => c
        }
      }
      VimCases.write(out, header, cases)
      val secs = (System.nanoTime() - started) / 1e9
      println(f"[vim-corpus] ${cases.size} cases written to $out (${failures.size} not recorded) in $secs%.1f s")
    } finally {
      pool.shutdownNow()
      deleteRecursively(scratch)
    }
  }

  private def runOne(driver: Path, scratch: Path, in: Input): Either[String, VimCase] = {
    val dir = Files.createTempDirectory(scratch, "case-")
    try {
      val lines = in.text.split("\n", -1).toVector
      val row = in.text.substring(0, in.cursor).count(_ == '\n') + 1
      val col = in.cursor - (in.text.lastIndexOf('\n', in.cursor - 1) + 1)
      val registers = VimCases.namedRegisters(in.keys)
      val json = JsonObject(
        "lines" -> JsonArray(lines.map(JsonString(_))),
        "row" -> JsonNumber(row.toString),
        "col" -> JsonNumber(col.toString),
        "keys" -> JsonString(in.keys),
        "registers" -> JsonArray(registers.map(r => JsonString(r.toString))))
      val caseFile = dir.resolve("case.json")
      val outFile = dir.resolve("out.json")
      Files.write(caseFile, Json.write(json).getBytes(StandardCharsets.UTF_8))
      val pb = new ProcessBuilder("nvim", "--clean", "--headless", "-u", "NONE", "-n", "-i", "NONE",
        "-c", s"luafile ${driver}")
      pb.directory(dir.toFile)
      pb.environment().put("VIM_CASE", caseFile.toString)
      pb.environment().put("VIM_OUT", outFile.toString)
      // Nothing for Neovim to read but the keys the script feeds it.
      pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
      pb.redirectErrorStream(true).redirectOutput(dir.resolve("nvim.log").toFile)
      val p = pb.start()
      if (!p.waitFor(TimeoutSeconds, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        return Left(s"${in.id}: nvim did not finish in $TimeoutSeconds s: ${in.keys}")
      }
      if (!Files.exists(outFile)) return Left(s"${in.id}: nvim wrote no answer (exit ${p.exitValue}): ${in.keys}")
      Right(answer(in, registers, Json.parse(new String(Files.readAllBytes(outFile), StandardCharsets.UTF_8)).asObject("answer")))
    } finally deleteRecursively(dir)
  }

  private def answer(in: Input, registers: Vector[Char], o: JsonObject): VimCase = {
    def num(k: String): Int = o.field(k, "answer").asLong(k).toInt
    val lines = o.field("lines", "answer").asArray("lines").map(_.asString("line"))
    val after = lines.mkString("\n")
    def offset(row: Int, col: Int): Int = lines.take(row - 1).map(_.length + 1).sum + col
    val nvimMode = o.requiredString("mode", "answer")
    val mode = nvimMode match {
      case "n" | "no" | "i" | "R" | "c" | "v" | "V" => nvimMode
      case m if m.startsWith("no") => "no"
      case other => throw new IllegalStateException(s"${in.id}: Neovim ended in mode '$other'")
    }
    val cursor = offset(num("row"), num("col"))
    val anchor = if (mode == "v" || mode == "V") Some(offset(num("vrow"), num("vcol"))) else None
    val regs = o.field("registers", "answer") match {
      case r: JsonObject => r
      case _ => JsonObject() // an empty table encodes as []
    }
    val read = registers.map { r =>
      regs.get(r.toString) match {
        case Some(v: JsonObject) =>
          val text = v.requiredString("text", "register")
          val kind = v.requiredString("type", "register")
          // An empty clipboard reads as empty whatever its type, as the
          // engine's clipboard holds text or nothing.
          if (text.isEmpty && (kind.isEmpty || r == '+' || r == '*')) (r, None)
          else (r, Some((text, kind == "V")))
        case _ => (r, None)
      }
    }
    VimCase(in.id, in.text, in.cursor, in.keys, after, math.min(cursor, after.length), mode, anchor,
      bell = num("beeps") > 0 || o.requiredString("error", "answer").nonEmpty, decision = None, registers = read,
      extra = in.extra)
  }

  private def deleteRecursively(p: Path): Unit =
    if (Files.exists(p)) {
      val s = Files.walk(p)
      try s.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
      finally s.close()
    }
}
