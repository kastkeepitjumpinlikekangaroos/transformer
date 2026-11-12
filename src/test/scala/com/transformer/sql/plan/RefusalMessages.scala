package com.transformer.sql.plan

import com.transformer.bytecode.{ClassFile, MemberRef, Use}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable

/** Every message a refusal in `sql/plan` and `sql/parse` can raise, read off
  * their class files, and the tests that read each one's text
  * (plans/testing/28, W4).
  *
  * A message's site is a construction of an [[IllegalArgumentException]], or
  * of a subclass of it, or of PlanSql's `UnprintablePlanException`: the text
  * it is made of is the string constants built into its argument between the
  * `new` and the constructor's call, and where the argument is a helper's
  * (`FunctionCatalog.unknownFunction(...)`), the helper's own. A site's
  * template is those fragments in order, `{}` where a value goes; its key is
  * the longest fragment, which a test that reads the message holds. */
object RefusalMessages {

  /** The exceptions whose construction is a refusal's message. */
  val Refusals: Set[String] = Set(
    "java/lang/IllegalArgumentException",
    "com/transformer/sql/plan/UnsupportedClauseException",
    "com/transformer/sql/parse/NestingLimitException",
    "com/transformer/sql/plan/PlanSql$UnprintablePlanException")

  /** The packages whose refusals are listed. */
  val Packages: Seq[String] = Seq("com/transformer/sql/plan/", "com/transformer/sql/parse/")

  /** A place a refusal's message is made: `where` its class and method
    * (`LogicalBuilder.bindFrameBound`), `line` its source line, `template` its
    * text. */
  final case class Site(where: String, line: Int, template: String) {
    /** The longest fixed fragment of the text, trimmed. */
    def key: String = fragments.maxByOption(_.length).getOrElse("")
    def fragments: Seq[String] = template.split("\\{\\}", -1).toSeq.map(_.trim).filter(_.nonEmpty)
    /** How a ledger line names the site. */
    def id: String = s"$where\t$template"
  }

  /** Every site of the classes in `files`. */
  def sites(files: Seq[ClassFile]): Seq[Site] = {
    val inPackages = files.filter(f => Packages.exists(f.name.startsWith))
    val methods: Map[(String, String), Seq[String]] = inPackages.flatMap { f =>
      f.methods.map(m => (f.name, m.name) -> m.strings.flatMap(pieces))
    }.toMap
    inPackages.flatMap { f =>
      f.methods.flatMap { m =>
        constructions(m).map { w =>
          val own = w.strings.flatMap(pieces)
          val helpers = w.calls.filter(c => c.descriptor.endsWith(")Ljava/lang/String;") &&
            Packages.exists(c.owner.startsWith)).flatMap(c => methods.getOrElse((c.owner, c.name), Nil))
          val fragments = (own ++ helpers).map(_.replace("\n", " "))
          Site(s"${simpleName(f.name)}.${methodName(m.name)}", m.line(w.at).getOrElse(0),
            if (fragments.isEmpty) "{}" else fragments.mkString("{}"))
        }
      }
    }.distinct
  }

  /** What a refusal's construction holds: where its `new` is, the strings and
    * the calls between it and the constructor. */
  private final case class Construction(at: Int, strings: Seq[String], calls: Seq[MemberRef])

  private final class Open(val cls: String, val at: Int) {
    val strings = mutable.ArrayBuffer.empty[String]
    val calls = mutable.ArrayBuffer.empty[MemberRef]
  }

  private def constructions(m: com.transformer.bytecode.Method): Seq[Construction] = {
    val open = mutable.ArrayBuffer.empty[Open]
    val out = mutable.ArrayBuffer.empty[Construction]
    def refusal: Option[Open] = open.reverseIterator.find(o => Refusals(o.cls))
    m.uses.foreach {
      case Use.New(cls, at) => open += new Open(cls, at)
      case Use.StringConstant(s, _) => refusal.foreach(_.strings += s)
      case Use.Reference(ref, _) if ref.name == "<init>" =>
        val i = open.lastIndexWhere(_.cls == ref.owner)
        if (i >= 0) {
          val o = open.remove(i)
          if (Refusals(o.cls)) out += Construction(o.at, o.strings.toSeq, o.calls.toSeq)
          open.dropRightInPlace(open.size - i)
        }
      case Use.Reference(ref, _) => refusal.foreach(_.calls += ref)
      case _ => ()
    }
    out.toSeq
  }

  /** A string constant's fixed pieces: a concatenation's recipe split where
    * its arguments go (`\u0001`, `\u0002`). */
  private def pieces(s: String): Seq[String] = s.split("[\u0001\u0002]", -1).toSeq

  private def simpleName(internal: String): String = internal.substring(internal.lastIndexOf('/') + 1).stripSuffix("$")

  /** A method's name as written: a lambda's body is the method it is in. */
  private def methodName(name: String): String =
    if (name.startsWith("$anonfun$")) name.stripPrefix("$anonfun$").takeWhile(_ != '$') else name

  // ---------------------------------------------------------------------------
  // The tests that read them
  // ---------------------------------------------------------------------------

  /** The test sources and scripts a message's text is looked for in, as one
    * text, each file's after its name: a Scala string written over lines
    * joined again, and an slt regex's backslashes dropped. */
  final class Readers(files: Seq[(String, String)]) {
    private val text = new StringBuilder
    private val starts = files.map { case (name, content) =>
      val at = text.length
      text ++= content.replaceAll("\"\\s*\\+\\s*\\n\\s*\"", "").replace("\\", "") += '\n'
      (at, name)
    }.toVector
    private val all = text.result()

    /** The file a test that reads `site`'s text is in: one holding its key,
      * or a fragment of at least [[Window]] characters, or its first or last
      * [[Window]] characters, or the fragments in order, a value of up to a
      * line between each, where the key alone is too short to be one
      * message's. None for a text too short to be told from another's. */
    def readerOf(site: Site): Option[String] = {
      val key = site.key
      val windows = (if (key.length >= MinimumKey) Seq(key) else Nil) ++
        site.fragments.filter(_.length >= Window).flatMap(f => Seq(f, f.take(Window), f.takeRight(Window)))
      windows.iterator.map(all.indexOf(_)).find(_ >= 0).map(fileAt).orElse {
        if (site.fragments.map(_.length).sum < MinimumKey) None
        else site.fragments.map(java.util.regex.Pattern.quote).mkString("[^\\n]{0,120}?").r
          .findFirstMatchIn(all).map(m => fileAt(m.start))
      }
    }

    private def fileAt(offset: Int): String = starts.takeWhile(_._1 <= offset).last._2
  }

  def readers(paths: Seq[Path], root: Path): Readers =
    new Readers(paths.map { p =>
      val text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
      root.relativize(p).toString -> (if (p.toString.endsWith(".test")) runRecords(text) else text)
    })

  /** The records of an slt script the engine runs: a record another engine
    * alone runs (`onlyif datafusion`), or this one skips (`skipif
    * transformer`), holds that engine's words, not this one's. */
  private def runRecords(script: String): String =
    script.split("\\n\\s*\\n").iterator.filterNot { record =>
      record.linesIterator.exists(l => (l.startsWith("onlyif ") && !l.startsWith("onlyif transformer")) ||
        l.startsWith("skipif transformer"))
    }.mkString("\n\n")

  /** A text shorter than this says too little to be found as one message's. */
  val MinimumKey: Int = 12

  /** How much of a long key a test that reads the message is taken to hold
    * at least, at its start or at its end: a test asserts part of a message
    * (`contains("OFFSET given twice")`), or the message with its values. */
  val Window: Int = 24
}
