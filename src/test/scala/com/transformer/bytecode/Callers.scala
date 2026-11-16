package com.transformer.bytecode

/** Which methods of a set of classes nothing in the set calls: what rule R14
  * holds (plans/testing/33, W3), that no method of `src/main` lacks a caller
  * in `src/main`.
  *
  * A method is called when a method of the set (not itself) refers to it: an
  * invoke, or a method handle (a lambda's body, a method passed as a value),
  * through its own class, a class that inherits it or a supertype it
  * overrides, so a call through an interface calls every implementation. A
  * method that overrides one of a type outside the set (`toString`, a
  * `Runnable`'s `run`, a JavaFX `Application`'s `start`) is called by that
  * framework. Not counted, as no line of source is theirs or they are data:
  * bridges and synthetic methods, `<clinit>`, the static forwarders scalac
  * writes beside an object, the members scalac writes for a case class or a
  * case object and its companion, a local case class's companion and the
  * `LazyRef` accessor of a local object, a val's accessor (the class reads
  * the field), the accessor of a `final val` of a literal (scalac writes the
  * value at each use), a default argument's getter (a default only tests
  * lean on is the declaration's), a specialized copy (`$mc...$sp`), and
  * serialization's `readResolve` and `writeReplace`. An entry point, a `main(String[])`, has
  * no caller by design. The analysis is one level: a method whose only caller
  * has none itself is found once its caller is gone. */
object Callers {

  /** A method of the set: its class's internal name, its name and descriptor. */
  final case class Id(cls: String, name: String, descriptor: String)

  /** The members scalac writes for a case class or a case object (which
    * implement `scala.Product`). */
  private val CaseMembers = Set("productArity", "productElement", "productPrefix", "productIterator",
    "productElementName", "productElementNames", "canEqual", "copy", "equals", "hashCode", "toString",
    "readResolve", "writeReplace")

  /** The members scalac writes for a case class's companion object. */
  private val CompanionMembers = Set("apply", "unapply", "toString", "readResolve", "writeReplace", "curried", "tupled")

  private val Serialization = Set("readResolve", "writeReplace", "$deserializeLambda$")

  /** Each method of `classes` with no caller among them, as (class, method).
    * `loader` loads a supertype outside the set, to find the methods a
    * framework calls; one it cannot load is taken to call every method of
    * the class that extends it. */
  def uncalled(classes: Seq[ClassFile], loader: ClassLoader): Vector[(ClassFile, Method)] = {
    val byName = classes.map(c => c.name -> c).toMap
    def supers(c: String): Seq[String] = byName.get(c).toSeq.flatMap(cf => cf.superName.toSeq ++ cf.interfaces)
    val ancestors = scala.collection.mutable.Map.empty[String, Set[String]]
    def ancestorsOf(c: String): Set[String] = ancestors.getOrElseUpdate(c, {
      val direct = supers(c).toSet
      direct ++ direct.flatMap(ancestorsOf)
    })
    def related(a: String, b: String): Boolean = a == b || ancestorsOf(a)(b) || ancestorsOf(b)(a)

    // A static forwarder scalac writes in a class beside its object, which
    // only Java calls: it reads the object's MODULE$ and calls the object's
    // method of its name and descriptor, and nothing else. Its call of the
    // object's method is no caller.
    def forwarder(c: ClassFile, m: Method): Boolean = m.isStatic && byName.contains(c.name + "$") && {
      val refs = m.references
      refs.size == 2 && refs.contains(MemberRef(c.name + "$", "MODULE$", s"L${c.name}$$;")) &&
        refs.exists(r => r.owner == c.name + "$" && r.name == m.name && r.descriptor == m.descriptor)
    }

    val callers: Map[(String, String), Vector[(String, Id)]] = (for {
      c <- classes.toVector
      m <- c.methods
      if !forwarder(c, m)
      r <- m.references
    } yield (r.name, r.descriptor) -> (r.owner, Id(c.name, m.name, m.descriptor))).groupMap(_._1)(_._2)

    /** The case classes of the set: they implement `scala.Product`. */
    def isCaseClass(internal: String): Boolean = byName.get(internal).exists(_.interfaces.contains("scala/Product"))

    val external = new External(loader)
    def overridesExternal(c: ClassFile, m: Method): Boolean =
      ancestorsOf(c.name).filterNot(byName.contains).exists(s => external.declares(s, m.name, m.descriptor))

    def generated(c: ClassFile, m: Method): Boolean = {
      val product = c.interfaces.contains("scala/Product")
      val companionOfCase = c.name.endsWith("$") && isCaseClass(c.name.dropRight(1))
      // A local case class's companion (`Done$2$` beside `Done$1`): its
      // `apply` and `unapply` take or give the case class, and the method it
      // is in reaches it through a `LazyRef` accessor (`Done$3`).
      val localCompanion = c.name.endsWith("$") && (m.name == "apply" || m.name == "unapply") &&
        """L([^;]+);""".r.findAllMatchIn(m.descriptor).exists(t => isCaseClass(t.group(1)))
      val lazyModule = m.descriptor.startsWith("(Lscala/runtime/LazyRef;)") && m.name.matches(""".*\$\d+""")
      // A val's accessor: the class reads its field itself, so a val only
      // a test reads is data, no code of its own (a case class's fields among
      // them, read by its equals, hashCode, toString and patterns).
      val accessor = m.descriptor.startsWith("()") && c.fields.contains(m.name)
      val defaultArgument = m.name.contains("$default$")
      m.isSynthetic || m.name == "<clinit>" || forwarder(c, m) || accessor || constant(m) || localCompanion ||
        lazyModule || defaultArgument || Serialization(m.name) ||
        (m.name.contains("$mc") && m.name.endsWith("$sp")) ||
        (product && (CaseMembers(m.name) || m.name.startsWith("copy$default$"))) ||
        (companionOfCase && (CompanionMembers(m.name) || m.name.startsWith("$lessinit$greater$default$") ||
          m.name.startsWith("apply$default$") || m.name == "<init>"))
    }

    def entryPoint(m: Method): Boolean = m.name == "main" && m.descriptor == "([Ljava/lang/String;)V"

    // A `final val` of a literal: scalac writes its value at each use, so its
    // accessor, final and returning the literal, is never called though the
    // value is read.
    def constant(m: Method): Boolean = m.isFinal && m.descriptor.startsWith("()") && m.code.size == 2 &&
      ClassFile.pushesConstant(m.code(0).opcode) && m.code(1).opcode >= 0xac && m.code(1).opcode <= 0xb0

    for {
      c <- classes.toVector
      if !c.isSynthetic
      m <- c.methods
      if !generated(c, m) && !entryPoint(m)
      self = Id(c.name, m.name, m.descriptor)
      if !callers.getOrElse((m.name, m.descriptor), Vector.empty).exists { case (owner, from) =>
        from != self && related(owner, c.name)
      }
      if !overridesExternal(c, m)
    } yield (c, m)
  }

  /** The methods of types outside the set, read by reflection. */
  private final class External(loader: ClassLoader) {
    private val declared = scala.collection.mutable.Map.empty[String, Option[Set[(String, String)]]]

    /** Whether `cls` (an internal name) or a supertype of it declares
      * `name` with `descriptor`; true for a type that does not load. */
    def declares(cls: String, name: String, descriptor: String): Boolean =
      declared.getOrElseUpdate(cls, load(cls)).forall(_.contains((name, descriptor)))

    private def load(cls: String): Option[Set[(String, String)]] =
      try {
        val k = Class.forName(cls.replace('/', '.'), false, loader)
        def all(t: Class[_]): Seq[java.lang.reflect.Method] =
          if (t == null) Nil
          else t.getDeclaredMethods.toSeq ++ all(t.getSuperclass) ++ t.getInterfaces.toSeq.flatMap(all)
        Some(all(k).map(m => m.getName -> descriptor(m)).toSet)
      } catch {
        case _: ClassNotFoundException | _: LinkageError => None
      }

    private def descriptor(m: java.lang.reflect.Method): String =
      m.getParameterTypes.map(typeDescriptor).mkString("(", "", ")") + typeDescriptor(m.getReturnType)

    private def typeDescriptor(t: Class[_]): String =
      if (t.isArray) "[" + typeDescriptor(t.getComponentType)
      else if (t.isPrimitive) t match {
        case java.lang.Integer.TYPE => "I"
        case java.lang.Long.TYPE => "J"
        case java.lang.Double.TYPE => "D"
        case java.lang.Float.TYPE => "F"
        case java.lang.Boolean.TYPE => "Z"
        case java.lang.Byte.TYPE => "B"
        case java.lang.Short.TYPE => "S"
        case java.lang.Character.TYPE => "C"
        case _ => "V"
      }
      else "L" + t.getName.replace('.', '/') + ";"
  }
}
