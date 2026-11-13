package com.transformer.slt

import com.transformer.sql.plan.Kernels
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** The slt corpus reaches every kernel family ([[Kernels.Family]]), so the
  * `literals-as-columns` mode compares each fast path for a constant with the
  * general path it stands for (plans/testing/27, W2). `slt_test` runs its
  * scripts a shard at a time, and a shard's scripts need not reach every
  * family; here the agreed scripts, which the fuzz generators drew, and this
  * repo's own scripts of types, NULLs and conditionals run in the baseline
  * and that mode alone, each passing, and each family's batches counted. */
class KernelReachTest {

  private val Root: Path = Paths.get("src/test/slt")

  /** The scripts the guard runs: every one under these directories. */
  private val Dirs: Seq[String] = Seq("agreed", "types", "null", "conditional")

  @Test def theScriptsReachEveryKernelFamily(): Unit = {
    val mode = Modes.Verification.find(_.text == Modes.Text.LiteralsAsColumns)
      .getOrElse(throw new AssertionError("no literals-as-columns mode"))
    val ledger = Ledger.load(Ledger.DefaultPath)
    val scripts = Dirs.flatMap { d =>
      val walk = Files.walk(Root.resolve(d))
      try walk.iterator.asScala.filter(_.toString.endsWith(".test")).toVector.sortBy(_.toString)
      finally walk.close()
    }
    assertTrue(s"no scripts under ${Dirs.mkString(", ")}", scripts.nonEmpty)
    val before = Kernels.snapshot()
    val failed = scripts.flatMap { path =>
      val name = Root.relativize(path).toString.replace('\\', '/')
      val result = new Runner(Dialect.forPath(name), ledger, modes = Seq(mode)).run(name, path)
      if (result.problems.isEmpty) None else Some(s"$name: ${result.summary}")
    }
    assertTrue(s"scripts fail in the literals-as-columns mode:\n  ${failed.mkString("\n  ")}", failed.isEmpty)
    val reached = Kernels.since(before)
    val report = Kernels.Family.All.map(f => s"$f ${reached(f)}").mkString(", ")
    println(s"[kernel-reach] ${scripts.size} scripts: $report")
    Kernels.Family.All.foreach(f => assertTrue(s"the scripts rarely reach $f: $report", reached(f) >= Floor))
  }

  /** The fewest batches each family takes over the scripts. */
  private val Floor: Long = 10
}
