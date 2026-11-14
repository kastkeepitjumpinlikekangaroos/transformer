package com.transformer.fuzz

import com.transformer.gui.VimKey

import scala.collection.mutable

/** Key sequences for the SQL editor's vim engine, a seed a case: a small text,
  * a cursor in it, and a few commands drawn from the keys README's vim section
  * lists (plans/testing/31, W2). Neovim answers each case once, offline
  * (`//src/test/scala/com/transformer/gui:vim_corpus`), and `vim_engine_test`
  * holds the engine to the answers recorded in `src/test/data/vim/`.
  *
  * A case is a few commands as a user types them: a motion; an operator with
  * a motion, a text object or itself doubled; a command of its own; an insert
  * with the keys typed in it and `<Esc>`; a visual selection and what is done
  * with it; an undo, a redo or a `.`; a macro recorded and played; a search;
  * or an ex command. Counts go before a command, after an operator, or both,
  * and before a register, after it, or around it; registers are drawn from
  * every kind README lists. Most cases end in normal mode; a few leave an
  * insert or a selection open, so the mode they end in is held too.
  *
  * Never drawn: what leaves the editor (`:w`, `:q`, `ZZ`, `ZQ` and their
  * kin, which `VimEngineTest.writeAndQuit` holds through its host), and keys
  * README does not list. The text is ASCII, so a character is a byte, as
  * Neovim counts columns.
  *
  * Each case names what it drew ([[Case.features]]): every listed key, each
  * count and register form and each text object, which the guard
  * (`VimCorpusTest.generatorDrawsEveryListedKey`) holds over the corpus's
  * seeds.
  */
object VimKeyGen {

  /** One case: `text` with the cursor at `cursor`, a character offset where
    * normal mode's cursor can be, and `keys` in vim's notation as
    * [[VimKey.render]] writes them. */
  final case class Case(seed: Long, text: String, cursor: Int, keys: String, features: Set[String])

  def generate(seed: Long): Case = new Draw(new Rng(seed), seed).run()

  /** Every feature a case can name; the guard expects each over the corpus's
    * seeds. A key's feature is `key:` and the key; one typed in insert mode
    * `key:i_` and the key; a search pattern's `key:re_` and its kind. */
  val Features: Vector[String] = {
    val keys = Vector(
      // Modes.
      "i", "a", "I", "A", "o", "O", "gi", "gI", "R", "v", "V", "gv", "v_o", ":", "/", "?",
      // Motions.
      "h", "j", "k", "l", "w", "b", "e", "ge", "W", "B", "E", "gE", "0", "^", "$", "g_", "gg", "G",
      "f", "t", "F", "T", ";", ",", "%", "{", "}", "H", "M", "L", "+", "-", "_", "<CR>",
      "<C-d>", "<C-u>", "<C-f>", "<C-b>", "n", "N", "*", "#",
      // Operators, doubled, and the commands of their own.
      "d", "c", "y", ">", "<", "g~", "gu", "gU", "dd", "cc", "yy", ">>", "<<", "g~~", "guu", "gUU",
      "x", "X", "s", "S", "D", "C", "Y", "p", "P", "gp", "gP", "r", "J", "gJ", "~", "<C-a>", "<C-x>",
      // Undo, repeat, macros.
      "u", "<C-r>", ".", "q", "@", "@@", "@:",
      // Ex commands.
      ":n", ":s", ":s_g", ":s_i", ":%", ":'<,'>", ":range", "&", ":d", ":y", ":j", ":>", ":<",
      // Insert mode.
      "i_<C-w>", "i_<C-u>", "i_<C-t>", "i_<C-d>", "i_<C-r>", "i_<Left>", "i_<Right>", "i_<Up>",
      "i_<Down>", "i_<BS>", "i_<CR>", "i_<Tab>",
      // Search patterns.
      "re_group", "re_or", "re_word", "re_count", "re_ignorecase")
    val objects = Vector("iw", "aw", "iW", "aW", "ip", "ap", "i(", "a(", "ib", "ab", "i[", "a[", "i{", "a{",
      "iB", "aB", "i<", "a<", "i\"", "a\"", "i'", "a'", "i`", "a`")
    val counts = Vector("before", "operator", "beforeRegister", "afterRegister", "aroundRegister")
    val registers = Vector("named", "append", "numbered", "small", "blackhole", "clipboard+", "clipboard*",
      "unnamed")
    keys.map("key:" + _) ++ objects.map("object:" + _) ++ counts.map("count:" + _) ++
      registers.map("register:" + _) ++ Vector("ends:insert", "ends:visual")
  }

  // ---- what texts are made of ----

  private val Words = Vector("foo", "bar", "baz", "x", "ab", "a_b", "Foo", "SELECT", "id", "y2")
  private val Numbers = Vector("1", "42", "-7", "0", "9", "10")
  private val Pieces = Vector("f(a)", "g(a, b)", "[1]", "{k}", "<t>", "'s'", "\"q\"", "`c`", "(x (y) z)",
    "\"a b\"", "f(g(1), [2])", "x.y", "a,", "b;", "=", "+", "*", "a-b")
  private val Typed = "abcxyz XYZ12,.()_"
  private val ReplaceWith = "xZ1 ."

  private val PlainMotions = Vector("h", "j", "k", "l", "w", "b", "e", "ge", "W", "B", "E", "gE", "0", "^",
    "$", "g_", "gg", "G", "%", "{", "}", "H", "M", "L", "+", "-", "_", "<CR>", "n", "N", "*", "#", ";", ",")

  private val Objects = Vector("iw", "aw", "iW", "aW", "ip", "ap", "i(", "a(", "ib", "ab", "i[", "a[", "i{",
    "a{", "iB", "aB", "i<", "a<", "i\"", "a\"", "i'", "a'", "i`", "a`", "i)", "a]", "i}", "a>")

  private final class Draw(rng: Rng, seed: Long) {
    private val features = mutable.Set.empty[String]
    private val keys = Vector.newBuilder[VimKey]
    private var text: String = ""
    /** Registers a command of the case has written, for `@` and `<C-r>`. */
    private val written = mutable.LinkedHashSet.empty[Char]
    private var visualEver = false

    def run(): Case = {
      text = drawText()
      val cursor = drawCursor()
      val n = rng.weighted((3, 1), (4, 2), (3, 3), (2, 4))
      var k = 0
      while (k < n) {
        command(last = k == n - 1)
        k += 1
      }
      Case(seed, text, cursor, VimKey.render(keys.result()), features.toSet)
    }

    private def feature(name: String): Unit = features += name
    private def key(name: String): Unit = feature("key:" + name)
    private def typed(s: String): Unit = s.foreach(c => keys += VimKey.Typed(c))
    private def put(k: VimKey): Unit = keys += k
    private def choose(options: (Int, () => Unit)*): Unit = rng.weighted(options: _*)()

    // ---- text ----

    private def drawText(): String = {
      val lines = rng.weighted((2, 1), (4, 2), (4, 3), (2, 4), (1, 6))
      val body = (0 until lines).map(_ => drawLine()).mkString("\n")
      if (rng.bool(0.2)) body + "\n" else body
    }

    private def drawLine(): String = {
      if (rng.bool(0.15)) return ""
      val indent = rng.weighted((12, ""), (5, "  "), (2, "    "), (1, "\t"))
      val n = rng.weighted((2, 1), (4, 2), (3, 3), (2, 4), (1, 6))
      val words = (0 until n).map(_ => rng.weighted((6, Words), (2, Numbers), (5, Pieces))).map(rng.oneOf(_))
      val sep = if (rng.bool(0.1)) "  " else " "
      val open = if (rng.bool(0.08)) " f(" else ""
      val trailing = if (rng.bool(0.05)) " " else ""
      val line = indent + words.mkString(sep) + open + trailing
      if (rng.bool(0.06)) ")" + (if (line.trim.isEmpty) "" else " " + line.trim) else line
    }

    /** A position the cursor can rest on in normal mode: a character of its
      * line, or the start of an empty one. */
    private def drawCursor(): Int = {
      if (text.isEmpty) return 0
      val p = rng.nextInt(text.length + 1)
      val start = if (p == 0) 0 else text.lastIndexOf('\n', p - 1) + 1
      val end0 = text.indexOf('\n', p)
      val end = if (end0 < 0) text.length else end0
      if (end == start) start else math.min(p, end - 1)
    }

    /** A character of the text, or now and then one it does not hold. */
    private def someChar(): Char = {
      val visible = text.filter(c => c != '\n' && c != '\t')
      if (visible.isEmpty || rng.bool(0.1)) rng.oneOf("q;)") else visible.charAt(rng.nextInt(visible.length))
    }

    /** A word of the text, or letters it does not hold. */
    private def someWord(): String = {
      val words = "[A-Za-z0-9_]+".r.findAllIn(text).toVector
      if (words.isEmpty || rng.bool(0.1)) "zq" else rng.oneOf(words)
    }

    // ---- counts and registers ----

    private def number(): Int = rng.weighted((10, 2), (6, 3), (3, 4), (2, 5), (1, 7), (1, 10), (1, 12))

    /** A count before a command, with chance `p`. */
    private def countBefore(p: Double): Unit =
      if (rng.bool(p)) { typed(number().toString); feature("count:before") }

    private def register(): Char = rng.weighted(
      (8, () => { feature("register:named"); rng.oneOf("abcq") }),
      (3, () => { feature("register:append"); rng.oneOf("ABC") }),
      (3, () => { feature("register:numbered"); rng.oneOf("0123456789") }),
      (1, () => { feature("register:small"); '-' }),
      (2, () => { feature("register:blackhole"); '_' }),
      (1, () => { feature("register:clipboard+"); '+' }),
      (1, () => { feature("register:clipboard*"); '*' }),
      (1, () => { feature("register:unnamed"); '"' })
    )()

    /** What may come before a command that takes a register and a count: a
      * count, a register, or both, the count before the register, after it,
      * or both. */
    private def prefix(registers: Boolean, countP: Double): Unit =
      if (registers && rng.bool(0.3)) {
        val r = register()
        if (r != '_') written += r.toLower
        choose(
          (5, () => typed("\"" + r)),
          (2, () => { typed(number().toString + "\"" + r); feature("count:beforeRegister") }),
          (2, () => { typed("\"" + r + number()); feature("count:afterRegister") }),
          (1, () => { typed(number().toString + "\"" + r + number()); feature("count:aroundRegister") }))
      } else countBefore(countP)

    // ---- commands ----

    private def command(last: Boolean): Unit = choose(
      (20, () => motionCommand()),
      (24, () => operatorCommand()),
      (14, () => simpleCommand()),
      (12, () => insertCommand(last)),
      (12, () => visualCommand(last)),
      (7, () => undoCommand()),
      (4, () => macroCommand()),
      (9, () => exCommand()))

    /** A motion's keys. `page` allows the four that scroll, which are no
      * operator's motion; `counted` leaves out `0`, which after a count's
      * digits is another digit. */
    private def motion(page: Boolean, counted: Boolean): Unit = {
      val plain = if (counted) PlainMotions.filter(_ != "0") else PlainMotions
      val options = Vector[(Int, () => Unit)](
        (30, () => {
          val m = rng.oneOf(plain)
          key(m)
          if (m == "<CR>") put(VimKey.Enter) else typed(m)
        }),
        (6, () => {
          val f = rng.oneOf("fFtT")
          key(f.toString)
          typed(f.toString)
          put(VimKey.Typed(someChar()))
        }),
        (4, () => search())) ++ (if (page) Vector[(Int, () => Unit)]((4, () => {
          val (name, c) = rng.oneOf(Vector(("<C-d>", 'd'), ("<C-u>", 'u'), ("<C-f>", 'f'), ("<C-b>", 'b')))
          key(name)
          put(VimKey.Ctrl(c))
        })) else Vector.empty)
      choose(options: _*)
    }

    private def search(): Unit = {
      val forward = rng.bool(0.7)
      key(if (forward) "/" else "?")
      typed(if (forward) "/" else "?")
      val w = someWord()
      val pattern = rng.weighted[() => String](
        (8, () => w),
        (2, () => { key("re_word"); "\\<" + w + "\\>" }),
        (2, () => { key("re_or"); w + "\\|" + someWord() }),
        (2, () => { key("re_group"); "\\(" + w.take(2) + "\\)" + w.drop(2) }),
        (2, () => { key("re_count"); w.take(1) + "\\{1,2}" }),
        (2, () => { key("re_ignorecase"); w.toUpperCase + "\\c" }),
        (1, () => w.take(1) + "." + w.drop(2)))()
      typed(pattern)
      put(VimKey.Enter)
    }

    private def motionCommand(): Unit = {
      val counted = rng.bool(0.3)
      if (counted) { typed(number().toString); feature("count:before") }
      motion(page = true, counted)
    }

    private def textObject(): Unit = {
      val o = rng.oneOf(Objects)
      feature("object:" + (o match {
        case "i)" => "i("
        case "a]" => "a["
        case "i}" => "i{"
        case "a>" => "a<"
        case other => other
      }))
      typed(o)
    }

    private def operatorCommand(): Unit = {
      val op = rng.oneOf(Vector("d", "c", "y", ">", "<", "g~", "gu", "gU"))
      prefix(registers = op == "d" || op == "c" || op == "y", countP = 0.3)
      key(op)
      typed(op)
      val counted = rng.bool(0.15)
      if (counted) { typed(number().toString); feature("count:operator") }
      choose(
        (10, () => motion(page = false, counted)),
        (8, () => textObject()),
        (4, () => {
          key(op + op.last)
          typed(if (op.length == 2 && rng.bool(0.7)) op.drop(1) else op)
        }))
      if (op == "c") typeInsert(close = true)
    }

    private def simpleCommand(): Unit = {
      val cmd = rng.oneOf(Vector("x", "X", "s", "S", "D", "C", "Y", "p", "P", "gp", "gP", "r", "J", "gJ", "~",
        "<C-a>", "<C-x>"))
      prefix(registers = !Set("r", "J", "gJ", "~", "<C-a>", "<C-x>").contains(cmd), countP = 0.35)
      key(cmd)
      cmd match {
        case "<C-a>" => put(VimKey.Ctrl('a'))
        case "<C-x>" => put(VimKey.Ctrl('x'))
        case "r" =>
          typed("r")
          put(if (rng.bool(0.15)) VimKey.Enter else VimKey.Typed(rng.oneOf(ReplaceWith)))
        case other => typed(other)
      }
      if (cmd == "s" || cmd == "S" || cmd == "C") typeInsert(close = true)
    }

    /** Keys typed in insert mode, then `<Esc>` unless the case leaves the
      * insert open. */
    private def typeInsert(close: Boolean): Unit = {
      val n = rng.weighted((3, 1), (4, 2), (2, 4), (1, 6))
      var k = 0
      while (k < n) {
        choose(
          (12, () => typed(rng.oneOf(Typed).toString)),
          (3, () => { key("i_<CR>"); put(VimKey.Enter) }),
          (2, () => { key("i_<BS>"); put(VimKey.Backspace) }),
          (1, () => { key("i_<Tab>"); put(VimKey.Tab) }),
          (1, () => { key("i_<C-w>"); put(VimKey.Ctrl('w')) }),
          (1, () => { key("i_<C-u>"); put(VimKey.Ctrl('u')) }),
          (1, () => { key("i_<C-t>"); put(VimKey.Ctrl('t')) }),
          (1, () => { key("i_<C-d>"); put(VimKey.Ctrl('d')) }),
          (1, () => {
            key("i_<C-r>")
            put(VimKey.Ctrl('r'))
            put(VimKey.Typed(if (written.nonEmpty && rng.bool(0.7)) rng.oneOf(written.toSeq) else rng.oneOf("a\"0-")))
          }),
          (2, () => {
            val (name, k) = rng.oneOf(Vector(("<Left>", VimKey.Left), ("<Right>", VimKey.Right),
              ("<Up>", VimKey.Up), ("<Down>", VimKey.Down)))
            key("i_" + name)
            put(k)
          }))
        k += 1
      }
      if (close) put(VimKey.Esc) else feature("ends:insert")
    }

    private def insertCommand(last: Boolean): Unit = {
      val cmd = rng.oneOf(Vector("i", "a", "I", "A", "o", "O", "gi", "gI", "R"))
      countBefore(0.15)
      key(cmd)
      typed(cmd)
      typeInsert(close = !(last && rng.bool(0.15)))
    }

    private def visualCommand(last: Boolean): Unit = {
      val start = if (visualEver && rng.bool(0.15)) "gv" else rng.weighted((3, "v"), (2, "V"))
      key(start)
      typed(start)
      visualEver = true
      val moves = rng.weighted((2, 1), (3, 2), (1, 3))
      var k = 0
      while (k < moves) {
        choose(
          (8, () => {
            val counted = rng.bool(0.2)
            if (counted) typed(number().toString)
            motion(page = true, counted)
          }),
          (3, () => textObject()),
          (1, () => { key("v_o"); typed("o") }))
        k += 1
      }
      if (last && rng.bool(0.12)) { feature("ends:visual"); return }
      val action = rng.oneOf(Vector("d", "x", "X", "D", "c", "s", "C", "S", "R", "y", "Y", ">", "<", "~", "u",
        "U", "J", "gJ", "p", "P", "r", ":", "<Esc>"))
      if (Set("d", "x", "X", "D", "c", "s", "C", "S", "R", "y", "Y", "p", "P").contains(action) && rng.bool(0.25)) {
        val r = register()
        if (r != '_') written += r.toLower
        typed("\"" + r)
      }
      action match {
        case "<Esc>" => put(VimKey.Esc)
        case "r" => typed("r"); put(VimKey.Typed(rng.oneOf(ReplaceWith)))
        case ":" =>
          key(":'<,'>")
          typed(":")
          exBody(visual = true)
        case other => typed(other)
      }
      if (Set("c", "s", "C", "S", "R").contains(action)) typeInsert(close = true)
    }

    private def undoCommand(): Unit = choose(
      (4, () => { countBefore(0.15); key("u"); typed("u") }),
      (2, () => { countBefore(0.15); key("<C-r>"); put(VimKey.Ctrl('r')) }),
      (4, () => { countBefore(0.2); key("."); typed(".") }))

    private def macroCommand(): Unit = {
      val r = rng.oneOf("abcd")
      key("q")
      typed("q" + r)
      val body = rng.weighted((3, 1), (2, 2))
      var k = 0
      while (k < body) {
        choose((3, () => motionCommand()), (3, () => simpleCommand()), (2, () => operatorCommand()))
        k += 1
      }
      typed("q")
      written += r
      choose(
        (5, () => { key("@"); countBefore(0.4); typed("@" + r) }),
        (2, () => { key("@"); key("@@"); typed("@" + r + "@@") }))
    }

    private def exCommand(): Unit = choose(
      (8, () => { key(":"); typed(":"); exBody(visual = false) }),
      (2, () => { key("&"); typed("&") }),
      (2, () => {
        key(":")
        typed(":")
        exBody(visual = false)
        key("@:")
        typed("@:")
      }))

    /** What follows `:` (after visual mode, the `'<,'>` the command line
      * already holds): a line number, `:s` or a line command, with a range,
      * then `<CR>`. */
    private def exBody(visual: Boolean): Unit = {
      val lines = text.count(_ == '\n') + 1
      def range(): String =
        if (visual) ""
        else rng.weighted[() => String](
          (5, () => ""),
          (2, () => { key(":%"); "%" }),
          (2, () => { key(":range"); s"1,${rng.between(1, lines)}" }),
          (1, () => { key(":range"); ".,$" }),
          (1, () => { key(":range"); ".+1" }))()
      val substitute: () => Unit = () => {
        key(":s")
        typed(range() + "s/")
        val w = someWord()
        typed(if (rng.bool(0.2)) "\\(" + w.take(1) + "\\)" else w.take(rng.between(1, 3)))
        typed("/")
        typed(rng.oneOf(Vector("X", "", "<&>", "\\1", "a\\rb")))
        typed("/")
        if (rng.bool(0.4)) { key(":s_g"); typed("g") }
        if (rng.bool(0.2)) { key(":s_i"); typed("i") }
      }
      val lineCommand: () => Unit = () => {
        val (name, cmd) = rng.oneOf(Vector((":d", "d"), (":y", "y"), (":j", "j"), (":>", ">"), (":<", "<")))
        key(name)
        typed(range() + cmd)
        if ((cmd == "d" || cmd == "y") && rng.bool(0.3)) {
          val r = rng.oneOf("ab")
          written += r
          typed(" " + r)
        }
      }
      if (visual) choose((5, substitute), (5, lineCommand))
      else choose(
        (3, () => { key(":n"); typed(rng.between(1, lines + 1).toString) }),
        (5, substitute),
        (5, lineCommand))
      put(VimKey.Enter)
    }
  }
}
