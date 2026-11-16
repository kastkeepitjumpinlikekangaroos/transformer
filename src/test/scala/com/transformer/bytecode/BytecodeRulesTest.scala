package com.transformer.bytecode

import com.transformer.bytecode.BytecodeRules._
import org.junit.Assert._
import org.junit.Test

/** Every rule of [[BytecodeRules]], held over the compiled classes of every
  * module a job runs and of the desktop GUI and the data viewer, which this
  * target reads at run time only (BUILD's `runtime_deps`). Runs under tr-TR,
  * as `job:locale_independence_test` does. */
class BytecodeRulesTest {
  import BytecodeRulesTest._

  @Test def runsUnderATurkishLocale(): Unit =
    assertEquals("the BUILD jvm_flags must set tr-TR", "tr", java.util.Locale.getDefault.getLanguage)

  /** Each module is its own jar, and holds classes. */
  @Test def readsEveryModule(): Unit = {
    val jars = AllModules.map(m => ClassFiles.locationOf(m.classFile, loader))
    assertEquals(s"each module a jar of its own: $jars", AllModules.size, jars.distinct.size)
    AllModules.foreach(m => assertTrue(s"${m.target} holds no classes", classes(m).nonEmpty))
  }

  /** A class a scanned class names is in a scanned module, so a new module
    * that a job, the GUI or the viewer uses cannot go unread: add it to
    * `BytecodeRules`' modules and to this target's `runtime_deps`. */
  @Test def everyTransformerClassAModuleNamesIsInAModuleTheRulesRead(): Unit = {
    val read = AllModules.iterator.flatMap(classes).map(_.name).toSet
    val missing = for {
      m <- AllModules
      c <- classes(m)
      named <- c.classes.map(n => n.stripPrefix("[").dropWhile(_ == '[').stripPrefix("L").stripSuffix(";"))
      if named.startsWith("com/transformer/") && !read.contains(named)
    } yield s"${c.name} (${m.target}) names $named"
    assertTrue(missing.distinct.mkString("\n"), missing.isEmpty)
  }

  /** The rules read methods, so a reference the pool holds that no method's
    * code reaches would be one no rule sees. */
  @Test def everyReferenceIsFoundInAMethod(): Unit = {
    val unattributed = AllModules.flatMap(classes).filter(_.unattributed.nonEmpty)
      .map(c => s"${c.name}: ${c.unattributed.mkString(", ")}")
    assertTrue(unattributed.mkString("\n"), unattributed.isEmpty)
  }

  /** An entry covers its method and the lambdas written in it; a site no
    * entry covers fails; an entry whose method does nothing the rule bans
    * fails as stale; `*` covers a whole class. */
  @Test def allowlistEntriesCoverTheirMethodsAndGoStale(): Unit = {
    val path = "com/transformer/bytecode/RuleFixture$.class"
    val fixture = ClassFiles.in(ClassFiles.locationOf(path, loader)).collect { case (`path`, b) => ClassFile.read(b) }
    val cls = "com.transformer.bytecode.RuleFixture$"
    def rule(entries: Allow*): Rule =
      Rule("T", "test", Nil, Seq(member("java/lang/Double", "compare")), "advice", allowed = entries)
    def found(r: Rule): (Seq[String], Seq[String]) = {
      val (breaking, stale) = check(r, fixture)
      (breaking.map(_.method).sorted, stale.map(_.method))
    }
    assertEquals((Seq("$anonfun$inALambda$1", "direct"), Nil), found(rule()))
    assertEquals((Nil, Nil), found(rule(Allow(cls, "direct", "r"), Allow(cls, "inALambda", "r"))))
    assertEquals((Seq("$anonfun$inALambda$1"), Seq("unrelated")),
      found(rule(Allow(cls, "direct", "r"), Allow(cls, "unrelated", "r"))))
    assertEquals((Nil, Nil), found(rule(Allow(cls, "*", "r"))))
    assertTrue(failure(rule(Allow(cls, "unrelated", "r")), check(rule(), fixture)._1, Seq(Allow(cls, "unrelated", "r")))
      .exists(f => f.contains("(BytecodeRulesTest.scala:") && f.contains("remove each") && f.contains("Why: advice")))
  }

  /** R14: no method of src/main without a caller in src/main, but those on
    * its allowlist. */
  @Test def everyMethodOfSrcMainHasACallerInSrcMain(): Unit = {
    val (breaking, stale) = uncalled(R14Callers.scope.flatMap(classes), loader, R14Callers.allowed)
    val text = (if (breaking.isEmpty) Nil
      else s"Rule ${R14Callers.id}, ${R14Callers.title}: ${breaking.size} methods nothing in src/main calls:" +:
        breaking.map("  " + _) :+ s"Why: ${R14Callers.advice}") ++
      (if (stale.isEmpty) Nil
       else "Allowlist entries of R14 whose method now has a caller, or went (remove each):" +:
         stale.map(e => s"  ${e.cls}.${e.method}: ${e.reason}"))
    assertTrue(text.mkString("\n"), breaking.isEmpty && stale.isEmpty)
  }

  /** R14's sabotage check: a private method nothing calls, added to a class,
    * breaks the rule, and so does a public one; one a lambda calls, one an
    * override of a library type's, one only called through a supertype and
    * an entry point do not. */
  @Test def anUncalledMethodBreaksR14(): Unit = {
    val prefix = "com/transformer/bytecode/CallersFixture"
    val fixture = ClassFiles.in(ClassFiles.locationOf(s"$prefix$$.class", loader))
      .collect { case (p, b) if p.startsWith(prefix) => ClassFile.read(b) }
    val found = Callers.uncalled(fixture, loader).map { case (c, m) => s"${c.name.stripPrefix("com/transformer/bytecode/")}.${m.name}" }
    assertEquals(Vector("CallersFixture$.nobodyCallsThisPrivateMethod", "CallersFixture$.nobodyCallsThisPublicOne"),
      found.sorted)
  }

  /** Every rule of `BytecodeRules.All`, each failure naming its rule, the
    * sites it found with their source lines, and its advice. */
  @Test def everyRuleHolds(): Unit = {
    val failures = All.flatMap { rule =>
      val (breaking, stale) = check(rule, rule.scope.flatMap(classes))
      failure(rule, breaking, stale)
    }
    assertTrue(failures.mkString("\n\n"), failures.isEmpty)
  }
}

object BytecodeRulesTest {

  private val loader: ClassLoader = classOf[BytecodeRulesTest].getClassLoader

  /** Each module's classes, read once per JVM. */
  private lazy val classes: Map[Module, Vector[ClassFile]] =
    (AllModules ++ R14Callers.scope).distinct.map(m => m -> ClassFiles.read(ClassFiles.locationOf(m.classFile, loader))).toMap
}

/** What [[BytecodeRulesTest.anUncalledMethodBreaksR14]] holds R14 against:
  * `main` calls `viaLambda` through a lambda and `Shape.area` through its
  * trait, which calls `Square.area`; `toString` overrides `Object`'s. Two
  * methods nobody calls. */
object CallersFixture {
  trait Shape { def area: Double }
  final class Square(side: Double) extends Shape {
    def area: Double = side * side
    override def toString: String = s"Square($side)"
  }

  def main(args: Array[String]): Unit = {
    val shapes: Seq[Shape] = Seq(new Square(2))
    val _ = shapes.map(s => viaLambda(s.area))
  }

  def viaLambda(x: Double): Double = x + 1

  @scala.annotation.nowarn("cat=unused-privates")
  private def nobodyCallsThisPrivateMethod(): Int = 1

  def nobodyCallsThisPublicOne(x: Int): Int = x + 2
}

/** What [[BytecodeRulesTest.allowlistEntriesCoverTheirMethodsAndGoStale]]
  * holds a rule against. Never called. */
object RuleFixture {
  def direct(a: Double, b: Double): Int = java.lang.Double.compare(a, b)

  def inALambda(xs: Seq[Double]): Seq[Double] = xs.sortWith((a, b) => java.lang.Double.compare(a, b) < 0)

  def unrelated(a: Double): Double = a + 1
}
