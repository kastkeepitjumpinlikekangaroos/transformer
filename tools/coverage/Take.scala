package com.transformer.tools.coverage

import org.jacoco.core.JaCoCo

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

/** How a coverage run is taken (docs/testing.md, "Coverage"): the suite in
  * two passes, one a tier, each test JVM with JaCoCo's agent appending to the
  * tier's execution data; the agent found in Bazel's own Java tools at run
  * time (plans/testing/33, decision 1 (a)). */
object Take {

  /** A tier: what its pass runs, and the file its execution data goes to. */
  final case class Tier(name: String, exec: String, targets: Vector[String])

  /** The hand-written tests, then the fuzz properties and SQL logic tests
    * (the default-budget ones the suite runs; the campaigns stay out). */
  val Tiers: Vector[Tier] = Vector(
    Tier("hand-written", "hand-written.exec",
      Vector("--", "//...", "-//src/test/scala/com/transformer/fuzz/...", "-//src/test/scala/com/transformer/slt/...")),
    Tier("generated", "generated.exec",
      Vector("--", "//src/test/scala/com/transformer/fuzz/...", "//src/test/scala/com/transformer/slt/...")))

  /** The version of the JaCoCo the analysis links, `0.8.11`: the agent must
    * be the same, as each version lays its probes out its own way. */
  def version: String = JaCoCo.VERSION.split('.').take(3).mkString(".")

  /** The agent jar of [[version]] in Bazel's Java tools under `outputBase`
    * (`external/rules_java~~toolchains~remote_java_tools/java_tools/
    * third_party/java/jacoco/jacocoagent-0.8.11.jar` in Bazel 7). */
  def agent(outputBase: Path): Path = {
    val external = outputBase.resolve("external")
    val name = s"jacocoagent-$version.jar"
    val list = Files.list(external)
    val found =
      try list.iterator.asScala.filter(d => d.getFileName.toString.contains("remote_java_tools") && Files.isDirectory(d))
        .map(_.resolve("java_tools/third_party/java/jacoco").resolve(name)).filter(Files.isRegularFile(_)).toVector
      finally list.close()
    found.headOption.getOrElse(throw new IllegalStateException(
      s"no $name in Bazel's Java tools under $external: the analysis links JaCoCo ${JaCoCo.VERSION}, and the agent " +
        "must be its version"))
  }

  /** The agent's option for a test JVM: every class of the product's packages
    * (and the tests', which the report reads none of), appending to `exec`.
    * The session id is given, as the agent otherwise resolves the host's
    * name, which a JVM on the product's deploy jar cannot (plans/testing/32's
    * finding). */
  def agentOption(agent: Path, exec: Path): String =
    s"-javaagent:$agent=destfile=$exec,append=true,includes=com.transformer.*,sessionid=coverage"

  /** The JAVA_TOOL_OPTIONS a configuration of `.bazelrc` gives every test
    * JVM (its `test:<name>` line's `--test_env=JAVA_TOOL_OPTIONS=...`), or
    * none for the default. */
  def configurationOptions(bazelrc: String, config: Option[String]): String = config.fold("") { name =>
    val line = ("""^test:""" + java.util.regex.Pattern.quote(name) + """\s+"?--test_env=JAVA_TOOL_OPTIONS=([^"]*)"?\s*$""").r
    bazelrc.linesIterator.flatMap(l => line.findFirstMatchIn(l.trim).map(_.group(1))).toSeq.lastOption.getOrElse(
      throw new IllegalArgumentException(s"no configuration '$name' in .bazelrc that sets JAVA_TOOL_OPTIONS"))
  }

  /** A pass's flags: every test run again (a cached result runs nothing),
    * each JVM with `options` and the agent writing to `exec`, which the
    * sandbox lets it write. */
  def flags(agent: Path, exec: Path, options: String): Vector[String] = Vector(
    "--nocache_test_results",
    s"--sandbox_writable_path=${exec.getParent}",
    s"--test_env=JAVA_TOOL_OPTIONS=${(options.trim + " " + agentOption(agent, exec)).trim}")

  /** The jars the product's classes are compiled into: each library's under
    * `bazel-bin/src/main`, not its interface jar. */
  def classJars(repo: Path): Vector[Path] = jarsUnder(repo.resolve(BinRoot))

  private val BinRoot = "bazel-bin/src/main/scala/com/transformer"

  /** Every jar under `root` but interface and deploy jars. */
  def jarsUnder(root: Path): Vector[Path] = {
    val walk = Files.walk(root)
    try walk.iterator.asScala.filter { p =>
      val n = p.getFileName.toString
      Files.isRegularFile(p) && n.endsWith(".jar") && !n.endsWith("-ijar.jar") && !n.endsWith("_deploy.jar")
    }.toVector.sortBy(_.toString)
    finally walk.close()
  }

  /** Copies the class jars into `dir`, so a report can be made again after
    * the tree is rebuilt: a class whose bytes change no longer matches its
    * execution data. */
  def keepClasses(repo: Path, dir: Path): Vector[Path] = {
    val root = repo.resolve(BinRoot)
    classJars(repo).map { jar =>
      val to = dir.resolve(root.relativize(jar).toString)
      Files.createDirectories(to.getParent)
      Files.copy(jar, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
  }

  /** Every class of the product's packages, not a test's or a tool's. */
  def productClass(name: String): Boolean =
    name.startsWith(Items.Root) && !name.startsWith(Items.Root + "tools/")
}
