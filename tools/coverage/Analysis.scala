package com.transformer.tools.coverage

import org.jacoco.core.analysis.{Analyzer, CoverageBuilder, ICounter}
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.internal.analysis.OwnBranches
import org.jacoco.core.internal.data.CRC64
import org.jacoco.core.internal.instr.InstrSupport
import org.jacoco.core.tools.ExecFileLoader

import java.nio.file.{Files, Path}
import java.util.jar.JarFile
import scala.jdk.CollectionConverters._

/** A line of a source file with code on it, as JaCoCo reads the classes
  * compiled from it against what a run executed: whether any of its
  * instructions ran, and its branches, all and those never taken. A branch is
  * a side of a conditional jump the compiler wrote, a `match` and a
  * `lazy val` included; `missedOwn` counts only those never taken of the
  * jumps someone wrote ([[org.jacoco.core.internal.analysis.OwnBranches]]). */
final case class Line(number: Int, run: Boolean, branches: Int, missedBranches: Int, missedOwn: Int)

/** One source file's lines with code, in order, the first line of each
  * method compiled from it (not a lambda's), and the methods that never
  * return (they return `Nothing`), each its name and first line. `path` is
  * the file under the source root, `com/transformer/sql/exec/SortExec.scala`. */
final case class SourceFile(path: String, lines: Vector[Line], methodStarts: Set[Int] = Set.empty,
    neverReturn: Vector[(String, Int)] = Vector.empty) {
  lazy val byNumber: Map[Int, Line] = lines.map(l => l.number -> l).toMap
}

/** JaCoCo's analysis of compiled classes against execution data, through the
  * JaCoCo inside Bazel's own Java tools (plans/testing/33, decision 1 (a)). */
object Analysis {

  /** Every class file in `locations` (jars or class directories) whose name
    * `include` takes, as (name, bytes), each name once: the first location
    * that holds it wins. */
  def classFiles(locations: Seq[Path], include: String => Boolean): Vector[(String, Array[Byte])] = {
    val seen = scala.collection.mutable.LinkedHashMap.empty[String, Array[Byte]]
    locations.foreach { loc =>
      val found: Iterator[(String, () => Array[Byte])] =
        if (Files.isDirectory(loc)) {
          val walk = Files.walk(loc)
          try walk.iterator.asScala.filter(p => Files.isRegularFile(p) && p.toString.endsWith(".class")).toVector
            .map(p => loc.relativize(p).toString.replace('\\', '/') -> (() => Files.readAllBytes(p))).iterator
          finally walk.close()
        } else {
          val jar = new JarFile(loc.toFile)
          try jar.entries.asScala.filter(_.getName.endsWith(".class")).toVector.map { e =>
            val bytes = jar.getInputStream(e).readAllBytes()
            e.getName -> (() => bytes)
          }.iterator
          finally jar.close()
        }
      found.foreach { case (name, bytes) => if (include(name) && !seen.contains(name)) seen(name) = bytes() }
    }
    seen.toVector
  }

  /** The lines of every source file the classes were compiled from, as the
    * execution data of every file of `execs` together reads them (a probe
    * any file set counts as run). A class the data holds under another
    * build of it (its bytes differ) counts as never run: [[mismatched]]
    * names such classes. */
  def analyze(execs: Seq[Path], classes: Vector[(String, Array[Byte])]): Vector[SourceFile] = {
    val (builder, store) = coverage(execs, classes)
    def pathOf(pkg: String, name: String): String = if (pkg.isEmpty) name else s"$pkg/$name"
    val sourceOf: Map[String, String] = builder.getClasses.asScala.toVector.filter(_.getSourceFileName != null)
      .map(c => c.getName -> pathOf(c.getPackageName, c.getSourceFileName)).toMap
    val own = scala.collection.mutable.Map.empty[(String, Int), Int]
    classes.foreach { case (_, bytes) =>
      val data = store.get(CRC64.classId(bytes))
      val name = InstrSupport.classReaderFor(bytes).getClassName
      sourceOf.get(name).foreach { path =>
        OwnBranches.missed(bytes, if (data == null) null else data.getProbes).foreach { case (line, n) =>
          own((path, line)) = own.getOrElse((path, line), 0) + n
        }
      }
    }
    val byPath = builder.getClasses.asScala.toVector.filter(_.getSourceFileName != null)
      .groupBy(c => pathOf(c.getPackageName, c.getSourceFileName))
    val starts: Map[String, Set[Int]] = byPath.map { case (path, cs) =>
      path -> cs.flatMap(_.getMethods.asScala).filterNot(m => m.getName.startsWith("$anonfun$") ||
        m.getName.startsWith("lambda$")).map(_.getFirstLine).filter(_ > 0).toSet
    }
    val nothing: Map[String, Vector[(String, Int)]] = byPath.map { case (path, cs) =>
      // A lambda that throws (`getOrElse(throw ...)`'s) runs to its throw,
      // where JaCoCo has a probe, so it hides no line: a named method alone
      // leaves its caller's line with no probe after the call.
      path -> cs.flatMap(_.getMethods.asScala).filter(m => m.getDesc.endsWith(")Lscala/runtime/Nothing$;") &&
        m.getFirstLine > 0 && !m.getName.startsWith("$anonfun$") && !m.getName.startsWith("lambda$"))
        .map(m => (m.getName, m.getFirstLine)).sortBy(_._2)
    }
    builder.getSourceFiles.asScala.toVector.map { sf =>
      val path = pathOf(sf.getPackageName, sf.getName)
      val lines = (sf.getFirstLine to sf.getLastLine).iterator.flatMap { n =>
        val l = sf.getLine(n)
        if (l.getStatus == ICounter.EMPTY) None
        else Some(Line(n, l.getInstructionCounter.getCoveredCount > 0, l.getBranchCounter.getTotalCount,
          l.getBranchCounter.getMissedCount, own.getOrElse((path, n), 0)))
      }.toVector
      SourceFile(path, lines, starts.getOrElse(path, Set.empty), nothing.getOrElse(path, Vector.empty))
    }.filter(_.lines.nonEmpty).sortBy(_.path)
  }

  /** The classes the execution data holds a record of under the same name
    * but another id: data from another build of the classes, which reads as
    * nothing run. */
  def mismatched(execs: Seq[Path], classes: Vector[(String, Array[Byte])]): Vector[String] =
    coverage(execs, classes)._1.getNoMatchClasses.asScala.toVector.map(_.getName).sorted

  private def coverage(execs: Seq[Path], classes: Vector[(String, Array[Byte])]): (CoverageBuilder, ExecutionDataStore) = {
    val loader = new ExecFileLoader
    execs.foreach(e => loader.load(e.toFile))
    val builder = new CoverageBuilder
    val analyzer = new Analyzer(loader.getExecutionDataStore, builder)
    classes.foreach { case (name, bytes) => analyzer.analyzeClass(bytes, name) }
    (builder, loader.getExecutionDataStore)
  }
}
