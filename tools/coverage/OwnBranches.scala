// In JaCoCo's own package: the instruction builder that maps probes to each
// instruction, and the method analyzer that feeds it, are package-private
// there. The ASM is the one Bazel's coverage runner relocates.
package org.jacoco.core.internal.analysis

import com.google.testing.coverage.jarjar.org.objectweb.asm.{MethodVisitor, Opcodes}
import com.google.testing.coverage.jarjar.org.objectweb.asm.tree.{AbstractInsnNode, JumpInsnNode, LabelNode, MethodNode}
import org.jacoco.core.internal.flow.{ClassProbesAdapter, ClassProbesVisitor, MethodProbesVisitor}
import org.jacoco.core.internal.instr.InstrSupport

import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** For tools/coverage (docs/testing.md, "Coverage"): each source line's
  * branches never taken among the conditional jumps someone wrote, as JaCoCo
  * reads a class's probes an instruction at a time. Left out are the jumps
  * scalac writes for a `==` or `!=` between references (`x == y` tests
  * `x` for null first: `dup; ifnonnull`, then the null path's own test), a
  * pattern's type test (a jump just after `instanceof`), and a `match`'s
  * table or lookup switch. A line's raw branches, JaCoCo's line counters,
  * keep every jump. */
object OwnBranches {

  /** Each line of the class `bytes` with a branch never taken among its own
    * jumps, and how many; `probes` is the class's execution data, null for
    * a class no run loaded. */
  def missed(bytes: Array[Byte], probes: Array[Boolean]): Map[Int, Int] = {
    val reader = InstrSupport.classReaderFor(bytes)
    if ((reader.getAccess & (Opcodes.ACC_MODULE | Opcodes.ACC_SYNTHETIC)) != 0) Map.empty
    else {
      val out = mutable.Map.empty[Int, Int]
      val visitor = new ClassProbesVisitor {
        override def visitMethod(access: Int, name: String, desc: String, signature: String,
            exceptions: Array[String]): MethodProbesVisitor = {
          val builder = new InstructionsBuilder(probes)
          new MethodAnalyzer(builder) {
            override def accept(node: MethodNode, mv: MethodVisitor): Unit = {
              super.accept(node, mv)
              count(node, builder.getInstructions, out)
            }
          }
        }
        override def visitTotalProbeCount(count: Int): Unit = ()
      }
      reader.accept(new ClassProbesAdapter(visitor, false), 0)
      out.toMap
    }
  }

  private def count(node: MethodNode, instructions: java.util.Map[AbstractInsnNode, Instruction],
      out: mutable.Map[Int, Int]): Unit = {
    var previous = -1
    var nullPathEnd = Option.empty[LabelNode]
    node.instructions.iterator.asScala.foreach { n =>
      n match {
        case l: LabelNode if nullPathEnd.contains(l) => nullPathEnd = None
        case _ =>
      }
      if (n.getOpcode >= 0) {
        val op = n.getOpcode
        val generated = n match {
          case j: JumpInsnNode if (op == Opcodes.IFNONNULL || op == Opcodes.IFNULL) && previous == Opcodes.DUP =>
            if (nullPathEnd.isEmpty) nullPathEnd = Some(j.label)
            true
          case _: JumpInsnNode => nullPathEnd.nonEmpty || previous == Opcodes.INSTANCEOF
          case _ => true
        }
        val isBranch = n.isInstanceOf[JumpInsnNode] || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH
        if (isBranch && !generated) {
          val i = instructions.get(n)
          if (i != null) {
            val m = i.getBranchCounter.getMissedCount
            if (m > 0) out(i.getLine) = out.getOrElse(i.getLine, 0) + m
          }
        }
        previous = op
      }
    }
  }
}
