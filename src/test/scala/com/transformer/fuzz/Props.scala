package com.transformer.fuzz

import scala.util.control.NonFatal

/** The property runner shared by every fuzz property.
  *
  * [[forAll]] runs first the seeds the replay file lists for its property
  * ([[Replay]]: seeds a campaign found failing, kept until a named
  * regression test distils them), then `count` iterations with generator
  * seeds `base, base + 1, ...`. Each iteration builds a value `a` from a fresh
  * [[Rng]] and runs `prop(a)`; the first iteration whose `prop` throws is
  * greedily minimized via `shrink` and then reported through a JUnit failure
  * that prints the failing seed (the exact repro key), the minimized
  * counterexample, and the original throwable.
  *
  * Seed budget and base seed come from system properties (falling back to
  * environment variables, then defaults), so CI runs a small fixed batch while
  * a long campaign is just `--jvmopt='-Dfuzz.seeds=100000'`:
  *   - `fuzz.seeds` / `FUZZ_SEEDS` — iteration count (default [[DefaultSeeds]]).
  *   - `fuzz.seed` / `FUZZ_SEED` — base seed (default [[DefaultBaseSeed]]).
  *
  * `shrink` must yield strictly-smaller candidates (the `Expr` shrinker filters
  * to a decreasing node count); a hard [[MaxShrinkSteps]] cap backstops any
  * shrinker that does not.
  */
object Props {

  /** Iterations per property in the default (unconfigured) run. Small enough to
    * keep `bazel test //...` fast, large enough that a reverted `evalVec`
    * override is caught — see the sensitivity note in
    * `ExprParityFuzzTest`. Override with `-Dfuzz.seeds=N` for a campaign. */
  val DefaultSeeds: Int = 400

  /** Base seed for the default run. Fixed so CI explores the same trees every
    * time; iteration `i` uses seed `DefaultBaseSeed + i`. */
  val DefaultBaseSeed: Long = 0L

  /** Backstop so a misbehaving shrinker cannot loop forever. */
  val MaxShrinkSteps: Int = 2000

  def seedCount: Int = intConfig("fuzz.seeds", "FUZZ_SEEDS", DefaultSeeds)
  def baseSeed: Long = longConfig("fuzz.seed", "FUZZ_SEED", DefaultBaseSeed)

  /** The configured `fuzz.seeds` budget if the user set one, else `default`.
    * Lets a heavier property (e.g. one that runs the engine several times per
    * case) keep a smaller default budget while still scaling under an explicit
    * `-Dfuzz.seeds=N` campaign. */
  def seedCountOr(default: Int): Int = intConfig("fuzz.seeds", "FUZZ_SEEDS", default)

  /** `default`, or a `share`th of the configured `fuzz.seeds` budget (one at
    * least) when one is set: for a property whose case runs the engine about
    * `share` times as often as its class's cheap ones, so a campaign's count
    * gives each property about the same time (plans/testing/29: the merges,
    * the pivots and the window reference). */
  def seedShareOr(default: Int, share: Int): Int =
    rawConfig("fuzz.seeds", "FUZZ_SEEDS").flatMap(s => scala.util.Try(s.trim.toInt).toOption)
      .map(n => math.max(1, n / share)).getOrElse(default)

  /** The block a bind-rejection guard reads: `default`, or `fuzz.probe_seeds` /
    * `FUZZ_PROBE_SEEDS` when set. A generator change that touches typing or
    * rendering is probed at 20000 seeds or more, since a rejection is counted
    * rather than failed and a rare one hides in the default block. */
  def probeSeedsOr(default: Int): Int = intConfig("fuzz.probe_seeds", "FUZZ_PROBE_SEEDS", default)

  /** Run `prop` over the seeds the replay file lists for `name`, then over
    * `count` generated values (default: the global [[seedCount]]). On the
    * first failure, minimize and fail the enclosing JUnit test. */
  def forAll[A](name: String, gen: Rng => A, shrink: A => Iterator[A], count: Int = seedCount)(prop: A => Unit): Unit =
    forSeeds(name, gen, shrink, seeds(name, Replay.seeds, baseSeed, count))(prop)

  /** One seed a property runs, and whether it came from the replay file. */
  private[fuzz] final case class Seed(value: Long, replayed: Boolean)

  /** [[forAll]] for a property whose case is its seed's own, not a draw:
    * seed `s`'s case is `at(s)`, and a failure is not shrunk. A loop over the
    * nth of something (plans/testing/26's file operations) runs every n in a
    * block of consecutive seeds, from any base, so a campaign's block is the
    * whole loop and the default block a sample of it. */
  def forEachSeed[A](name: String, at: Long => A, count: Int = seedCount)(prop: A => Unit): Unit =
    seeds(name, Replay.seeds, baseSeed, count).foreach { seed =>
      val value = at(seed.value)
      runProp(prop, value).foreach(failure => fail(name, seed, value, failure))
    }

  /** The seeds [[forAll]] runs for `name`: those `replayed` lists for it, in
    * its order, then `count` from `base`. */
  private[fuzz] def seeds(name: String, replayed: Map[String, Vector[Long]], base: Long, count: Int): Iterator[Seed] =
    replayed.getOrElse(name, Vector.empty).iterator.map(Seed(_, replayed = true)) ++
      Iterator.range(0, count).map(i => Seed(base + i, replayed = false))

  /** [[forAll]] over the seeds given. */
  private[fuzz] def forSeeds[A](name: String, gen: Rng => A, shrink: A => Iterator[A], seeds: Iterator[Seed])(prop: A => Unit): Unit =
    seeds.foreach { seed =>
      val value = gen(new Rng(seed.value))
      runProp(prop, value) match {
        case None => () // passed
        case Some(failure) =>
          val (minimized, minFailure) = minimize(prop, shrink, value, failure)
          fail(name, seed, minimized, minFailure)
      }
    }

  /** Returns `Some(throwable)` if `prop(value)` failed, `None` if it passed.
    * Fatal throwables propagate (a VM error is not a property counterexample). */
  private def runProp[A](prop: A => Unit, value: A): Option[Throwable] =
    try { prop(value); None }
    catch { case NonFatal(t) => Some(t) }

  /** Greedy shrink: repeatedly replace the failing value with the first smaller
    * candidate that still fails, until nothing smaller fails (or the step cap
    * trips). */
  private def minimize[A](
      prop: A => Unit,
      shrink: A => Iterator[A],
      start: A,
      startFailure: Throwable): (A, Throwable) = {
    var current = start
    var failure = startFailure
    var steps = 0
    var progressed = true
    while (progressed && steps < MaxShrinkSteps) {
      progressed = false
      val candidates = shrink(current)
      while (candidates.hasNext && !progressed) {
        val cand = candidates.next()
        steps += 1
        runProp(prop, cand) match {
          case Some(t) => current = cand; failure = t; progressed = true
          case None => ()
        }
      }
    }
    (current, failure)
  }

  private def fail[A](name: String, seed: Seed, minimized: A, failure: Throwable): Nothing = {
    // Under --config=metamorphic the sizes the engine drew are part of the
    // repro: the seed they were drawn from, and what each was.
    val sizes = com.transformer.core.Metamorphic.seed.fold("")(s => s" -Dtransformer.metamorphic=$s")
    val repro = s"--jvmopt='-Dfuzz.seed=${seed.value} -Dfuzz.seeds=1$sizes'"
    val from = if (seed.replayed) s", a seed of ${Replay.Resource}, replayed before the block" else ""
    val drawn =
      if (com.transformer.core.Metamorphic.enabled) s"\n  sizes drawn: ${com.transformer.core.Metamorphic.describe}" else ""
    val msg =
      s"""[fuzz:$name] property failed.
         |  seed = ${seed.value}   (reproduce: bazel test <target> $repro$from)$drawn
         |  minimized counterexample:
         |    $minimized
         |  original failure: ${failure.getClass.getName}: ${failure.getMessage}""".stripMargin
    val err = new AssertionError(msg)
    err.initCause(failure)
    throw err
  }

  private def intConfig(prop: String, env: String, default: Int): Int =
    rawConfig(prop, env).flatMap(s => scala.util.Try(s.trim.toInt).toOption).getOrElse(default)

  private def longConfig(prop: String, env: String, default: Long): Long =
    rawConfig(prop, env).flatMap(s => scala.util.Try(s.trim.toLong).toOption).getOrElse(default)

  private def rawConfig(prop: String, env: String): Option[String] =
    Option(System.getProperty(prop)).orElse(Option(System.getenv(env))).filter(_.trim.nonEmpty)
}

/** What a property's cases came to, counted by name as it runs and printed
  * when it ends, pass or fail: how many were checked, refused at bind time
  * (by the reason's first words) or had nothing to check, and the shapes they
  * reached. A campaign or a probe at a large count reads it from the log, as
  * a guard's tallies are read at its own block (plans/testing/29). */
final class CaseTally(name: String) {
  private val counts = scala.collection.mutable.LinkedHashMap.empty[String, Long]
  def apply(what: String): Unit = counts(what) = counts.getOrElse(what, 0L) + 1L
  def print(): Unit = println(s"[$name] tally: " + counts.toSeq.sortBy(_._1).map { case (k, n) => s"$k $n" }.mkString(", "))
  /** Run `block`, then print, whether it passed or threw. */
  def around(block: => Unit): Unit = try block finally print()
}

/** `regressions.seeds`, a resource of the fuzz library
  * (`src/test/scala/com/transformer/fuzz/regressions.seeds`): a line a seed a
  * campaign found failing, its property's name (as [[Props.forAll]] names it)
  * and the seed, which `//tools/checks` appends; blank lines and lines starting
  * `#` are comments. [[Props.forAll]] replays a property's seeds before its
  * block in every run, the default suite's included, so a defect a night found
  * fails the suite until it is fixed; the commit that distils a seed into a
  * named regression test removes its line (docs/conventions.md). */
private[fuzz] object Replay {

  val Resource = "regressions.seeds"

  /** Each property's seeds, in the file's order; read once a JVM. A file that
    * is not on the classpath, or holds a line that is not a name and a whole
    * number, fails every property. */
  lazy val seeds: Map[String, Vector[Long]] = {
    val in = getClass.getResourceAsStream(Resource)
    if (in == null) throw new IllegalStateException(s"$Resource is not on the classpath beside ${getClass.getName}")
    try parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
    finally in.close()
  }

  def parse(text: String): Map[String, Vector[Long]] = {
    val entries = text.linesIterator.zipWithIndex.flatMap { case (raw, i) =>
      val line = raw.trim
      if (line.isEmpty || line.startsWith("#")) None
      else line.split("\\s+") match {
        case Array(name, seed) if seed.toLongOption.isDefined => Some(name -> seed.toLong)
        case _ => throw new IllegalArgumentException(s"$Resource line ${i + 1}: not a property's name and a seed: $raw")
      }
    }.toVector
    entries.groupMap(_._1)(_._2).map { case (name, ss) => name -> ss.distinct }
  }
}
