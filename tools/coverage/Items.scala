package com.transformer.tools.coverage

import com.transformer.tools.mutation.{Lexer, Token}

/** What a line of an item is: never run, or run with a hand-written
  * conditional on it whose one side was never taken. */
sealed trait Kind {
  def describe: String
}

object Kind {
  case object NeverRun extends Kind { val describe = "never run" }
  case object SideNeverTaken extends Kind { val describe = "a side never taken" }
}

/** A line of an item: its number, its text and what it is. */
final case class ItemLine(number: Int, text: String, kind: Kind)

/** What a coverage run asks a disposition of (docs/testing.md, "Coverage"):
  * a run of a source file's lines with code, each never run or holding a
  * hand-written conditional with a side never taken, with no other line of
  * code between them, in one method (a lambda is part of the method it is
  * written in). `file` is the path under the engine's root,
  * `sql/exec/SortExec.scala`. An item is known by the text of its first line,
  * as `unreached.tsv` names it, so a disposition survives edits elsewhere in
  * the file. */
final case class Item(file: String, lines: Vector[ItemLine]) {
  def first: Int = lines.head.number
  def last: Int = lines.last.number
  def text: String = lines.head.text.trim
  def where: String = if (first == last) s"$file:$first" else s"$file:$first-$last"
  def neverRun: Int = lines.count(_.kind == Kind.NeverRun)
  def sidesNeverTaken: Int = lines.count(_.kind == Kind.SideNeverTaken)
}

object Items {

  /** The root every path of the engine's sources is under. */
  val Root = "com/transformer/"

  /** `com/transformer/sql/exec/SortExec.scala` as `sql/exec/SortExec.scala`. */
  def short(path: String): String = path.stripPrefix(Root)

  /** The lines of `src` that hold a conditional someone wrote: an `if`, a
    * `while`, a `&&` or a `||` in code (not in a string or a comment), or a
    * line that goes on from one ending in `&&` or `||`. A branch on any other
    * line is one the compiler made (a `match`'s type tests, a `lazy val`'s
    * check, a case class's `equals`), counted with the raw branches only. */
  def conditionalLines(src: String): Set[Int] = {
    val code = Lexer.tokens(src).filter(_.kind != Token.Comment)
    val own = code.filter(t => t.is(Token.Ident, "if") || t.is(Token.Ident, "while") || t.is(Token.Operator, "&&") ||
      t.is(Token.Operator, "||")).map(_.line).toSet
    val goesOn = code.indices.collect {
      case i if i + 1 < code.length && code(i).line != code(i + 1).line &&
        (code(i).is(Token.Operator, "&&") || code(i).is(Token.Operator, "||")) => code(i + 1).line
    }.toSet
    own ++ goesOn
  }

  /** The items of one source file, `src` its text. */
  def of(file: SourceFile, src: String): Vector[Item] = {
    val text = src.split("\n", -1)
    val conditional = conditionalLines(src)
    def lineText(n: Int): String = if (n >= 1 && n <= text.length) text(n - 1).stripLineEnd else ""
    val marked: Vector[Option[ItemLine]] = file.lines.map { l =>
      if (!l.run) Some(ItemLine(l.number, lineText(l.number), Kind.NeverRun))
      else if (l.missedOwn > 0 && conditional(l.number)) Some(ItemLine(l.number, lineText(l.number), Kind.SideNeverTaken))
      else None
    }
    val out = Vector.newBuilder[Item]
    var run = Vector.empty[ItemLine]
    marked.foreach {
      case Some(l) =>
        if (run.nonEmpty && file.methodStarts(l.number)) {
          out += Item(short(file.path), run)
          run = Vector.empty
        }
        run :+= l
      case None =>
        if (run.nonEmpty) out += Item(short(file.path), run)
        run = Vector.empty
    }
    if (run.nonEmpty) out += Item(short(file.path), run)
    out.result()
  }
}
