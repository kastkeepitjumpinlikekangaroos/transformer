package com.transformer.bytecode

import java.util.regex.Pattern

/** The engine's one-rule-per-concept decisions that a compiled class can
  * show, as data. Each rule names what it bans, in which modules, the advice
  * its failure prints, and the methods allowed to do it anyway, each with its
  * reason. [[BytecodeRulesTest]] holds every rule over the compiled jars: a
  * banned use no entry allows fails it, and so does an entry that allows
  * nothing any more, so an exception cannot outlive its reason.
  *
  * A rule holds calls, not meaning: a banned call made through a helper in a
  * module the rule does not read is invisible to it. The behavioural guards of
  * the same rules (`fuzz/oracle/KeyEquality`, `--config=hashzero`,
  * `--config=zone`) stay. */
object BytecodeRules {

  /** A module's jar, found on the test's class path by a class file it holds. */
  final case class Module(target: String, classFile: String)

  /** What a rule bans, as its failure names it, and what to write instead
    * when one call replaces it. */
  final case class Ban(what: String, matches: Use => Boolean, instead: String = "")

  /** A method allowed to do what a rule bans, and why. `cls` is the binary
    * name (`com.transformer.core.Ops$` for an object's methods); `method` is
    * the method as written, and covers the lambdas written in it
    * (`$anonfun$<method>$1`), its local defs (`<method>$1`), its default
    * arguments (`<method>$default$1`) and its specialized copies
    * (`<method>$mcD$sp`). `*` allows the whole class: every method of it does
    * what the rule bans for the one reason. */
  final case class Allow(cls: String, method: String, reason: String)

  /** A rule. `allowed` are its decided exceptions. `held` are methods it
    * found that no decision covers: each is allowed until the user decides,
    * and says why it is held. */
  final case class Rule(
      id: String,
      title: String,
      scope: Seq[Module],
      bans: Seq[Ban],
      advice: String,
      allowed: Seq[Allow] = Nil,
      held: Seq[Allow] = Nil) {

    def entries: Seq[Allow] = allowed ++ held
  }

  // ---------------------------------------------------------------------------
  // The modules
  // ---------------------------------------------------------------------------

  private def module(target: String, classFile: String): Module =
    Module(s"//src/main/scala/com/transformer/$target", s"com/transformer/$classFile.class")

  /** The engine: what reads, plans, runs and writes a query and a job. */
  val Engine: Seq[Module] = Seq(
    module("core", "core/Catalog"),
    module("sql/parse", "sql/parse/SqlParser"),
    module("sql/plan", "sql/plan/LogicalBuilder"),
    module("sql/exec", "sql/exec/SqlEngine"),
    module("read/csv", "read/csv/CsvReader"),
    module("read/parquet", "read/parquet/ParquetReader"),
    module("write/csv", "write/csv/CsvWriter"),
    module("write/parquet", "write/parquet/ParquetWriter"),
    module("job", "job/DataJob"),
    module("temporal", "temporal/TemplateRenderer"))

  /** Every module a job, the CLI or a reopened run executes. */
  val JobModules: Seq[Module] = Engine ++ Seq(
    module("cli", "cli/Cli"),
    module("gui:session", "gui/JobSession"))

  /** The desktop GUI's and the data viewer's modules. */
  val Desktop: Seq[Module] = Seq(
    module("gui:vim", "gui/VimKey"),
    module("gui:chart", "gui/ChartData"),
    module("gui:rows", "gui/RowSample"),
    module("gui:components", "gui/SqlHighlighter"),
    module("gui", "gui/TaskDetailsPanel"),
    module("viewer:model", "viewer/ViewerSession"),
    module("viewer", "viewer/ViewerApp"))

  val AllModules: Seq[Module] = JobModules ++ Desktop

  // ---------------------------------------------------------------------------
  // What a rule can ban
  // ---------------------------------------------------------------------------

  /** A call of, or a field access to, `owner.name`: with `descriptor` when
    * one is given, with any descriptor when not. */
  def member(owner: String, name: String, descriptor: String = "", instead: String = ""): Ban =
    Ban(s"$owner.$name$descriptor", {
      case Use.Reference(r, _) => r.owner == owner && r.name == name && (descriptor.isEmpty || r.descriptor == descriptor)
      case _ => false
    }, instead)

  /** Each of `names` on `owner`, any descriptor. */
  def members(owner: String, names: String*): Seq[Ban] = names.map(member(owner, _))

  /** Each of `names` on `owner`, any descriptor, with what to write instead. */
  def membersInstead(owner: String, instead: String, names: String*): Seq[Ban] =
    names.map(member(owner, _, instead = instead))

  /** Any member of `owner`, its constructors too. */
  def anyMember(owner: String, instead: String = ""): Ban =
    Ban(s"$owner (any member)", {
      case Use.Reference(r, _) => r.owner == owner
      case _ => false
    }, instead)

  /** A member named `name` of any owner: an instance method is referenced
    * through its receiver's static type (`java/io/IOException.printStackTrace`). */
  def anyOwner(name: String, instead: String = ""): Ban =
    Ban(s"*.$name", {
      case Use.Reference(r, _) => r.name == name
      case _ => false
    }, instead)

  /** A string constant all of which `regex` matches. */
  def stringConstant(regex: String, what: String, instead: String = ""): Ban = {
    val pattern = Pattern.compile(regex)
    Ban(what, {
      case Use.StringConstant(s, _) => pattern.matcher(s).matches()
      case _ => false
    }, instead)
  }

  /** Two floats or doubles compared raw (`fcmpl`, `fcmpg`, `dcmpl`, `dcmpg`),
    * neither side a constant: `a < b`, `a == b` between two values. One side
    * a constant (`x > 0.0`, `x == 3`) is not this. */
  val RawFloatComparison: Ban = Ban("a raw <, <=, >, >=, == or != between two floats or doubles", {
    case Use.FloatComparison(_, false, _) => true
    case _ => false
  }, instead = "Ops.floatCompare(a, b)")

  // ---------------------------------------------------------------------------
  // The rules
  // ---------------------------------------------------------------------------

  /** The default-locale case folds. */
  private val DefaultLocaleFolds: Seq[Ban] = Seq(
    member("java/lang/String", "toLowerCase", "()Ljava/lang/String;", instead = "toLowerCase(Locale.ROOT)"),
    member("java/lang/String", "toUpperCase", "()Ljava/lang/String;", instead = "toUpperCase(Locale.ROOT)"))

  val R1Locale: Rule = Rule("R1", "locale: case folds and formats in the modules a job runs", JobModules, DefaultLocaleFolds ++ Seq(
    member("java/lang/String", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
      instead = "String.format(Locale.ROOT, ...)"),
    member("java/lang/String", "formatted", "([Ljava/lang/Object;)Ljava/lang/String;",
      instead = "String.format(Locale.ROOT, ...)"),
    member("scala/collection/StringOps$", "format$extension",
      "(Ljava/lang/String;Lscala/collection/immutable/Seq;)Ljava/lang/String;",
      instead = "\"...\".formatLocal(Locale.ROOT, ...) (an f\"...\" interpolator formats in the default locale)"),
    member("java/time/format/DateTimeFormatter", "ofPattern", "(Ljava/lang/String;)Ljava/time/format/DateTimeFormatter;",
      instead = "DateTimeFormatter.ofPattern(pattern, Locale.ROOT)"),
    member("java/text/NumberFormat", "getInstance", "()Ljava/text/NumberFormat;", instead = "an explicit Locale"),
    member("java/text/NumberFormat", "getNumberInstance", "()Ljava/text/NumberFormat;", instead = "an explicit Locale")),
    advice = "A module a job runs folds case and formats in Locale.ROOT, never the JVM's default locale: under tr-TR " +
      "\"I\".toLowerCase() is a dotless i, so a function, a view or a CAST type named with an I stops matching, and " +
      "some locales print digits that are not ASCII (docs/conventions.md, \"Case folding and formatting name " +
      "Locale.ROOT\").")

  val R1DesktopFolds: Rule = Rule("R1 (desktop)", "locale: case folds in the desktop GUI and the data viewer", Desktop,
    DefaultLocaleFolds,
    advice = "The desktop GUI and the data viewer fold the names, keywords and keys they match in Locale.ROOT, as a job " +
      "does: under tr-TR the SQL highlighter read PARTITION as no keyword. Their display text may format a number " +
      "in the user's locale (plans/testing/04, decision 6).")

  val R2FloatOrder: Rule = Rule("R2", "float ordering and equality", Engine,
    membersInstead("java/lang/Double", "Ops.floatCompare (a double slot) or Ops.cmp (boxed)", "compare", "compareTo",
      "equals") ++
      membersInstead("java/lang/Float", "Ops.floatCompare (a float slot) or Ops.cmp (boxed)", "compare", "compareTo",
        "equals") :+
      RawFloatComparison,
    advice = "Anything that orders or matches two values compares through the one total order: Ops.cmp boxed, " +
      "Ops.floatCompare on a primitive float or double slot, where NaN equals NaN and sorts above every number and " +
      "-0.0 equals 0.0. A raw < or == is false both ways on NaN, so the answer moves with the order rows arrive " +
      "in, and java.lang.Double.compare puts -0.0 below 0.0; MinMaxState's accumulator, evalVec's comparisons and " +
      "WindowExec.sameKey each broke the rule so (docs/conventions.md, \"Anything that ORDERS values\"). A " +
      "comparison with a constant (x > 0.0) is not banned.",
    allowed = Seq(
      Allow("com.transformer.sql.plan.Ops$", "floatCompare",
        "the one total order on a primitive float or double, the comparison every other site makes"),
      Allow("com.transformer.sql.exec.MinMaxState", "offerDouble",
        "decided: of two zeros Ops.cmp calls equal, Double.compare orders -0.0 below 0.0, so MIN and MAX of " +
          "equal zeros do not move with row order (docs/conventions.md); every update and merge of the state " +
          "goes through it"),
      Allow("com.transformer.sql.plan.Funcs$", "pickByOrdering",
        "decided: GREATEST and LEAST break a tie between two zeros as MAX and MIN do, by Double.compare and " +
          "Float.compare, once Ops.cmp has called them equal"),
      Allow("com.transformer.sql.plan.Funcs$", "apply",
        "POWER's domain test, math.floor(y) != y: whether an exponent is whole, comparing no two SQL values"),
      Allow("com.transformer.sql.exec.PhysicalPlanner$", "shouldBuildRight",
        "compares two row estimates to choose a join's build side, no SQL value")),
    held = Seq(
      Allow("com.transformer.sql.plan.FunctionCatalog$", "Entries",
        "held: POWER's domain test again, math.floor(y) != y, in the catalog's description of when POWER is " +
          "NULL (plans/testing/09 wrote this copy after the plan's measurement). The same exception as " +
          "Funcs.apply's, for the user to confirm")))

  val R3FloatKeyBits: Rule = Rule("R3", "float key bits", Engine,
    membersInstead("java/lang/Double", "KeyCodec.doubleKeyBits", "doubleToLongBits", "doubleToRawLongBits") ++
      membersInstead("java/lang/Float", "KeyCodec.floatKeyBits", "floatToIntBits", "floatToRawIntBits"),
    advice = "A float key's bits are KeyCodec.floatKeyBits / doubleKeyBits: -0.0 as the 0.0 = calls it equal, and " +
      "every NaN as one. The raw bits separate two values = calls equal, so a map, a shard or a spill bucket keyed " +
      "by them splits one group in two (docs/conventions.md, \"Anything that HASHES, GROUPS or DE-DUPLICATES " +
      "values agrees with Ops.eq\").",
    allowed = Seq(
      Allow("com.transformer.core.KeyCodec$", "floatKeyBits", "the sanctioned bits of a FLOAT key, -0.0 read as 0.0"),
      Allow("com.transformer.core.KeyCodec$", "doubleKeyBits", "the sanctioned bits of a DOUBLE key, -0.0 read as 0.0"),
      Allow("com.transformer.sql.exec.HashPartitioner$", "decimalHash",
        "the bits of a decimal's doubleValue, which equal decimals share whatever their scales; no float key"),
      Allow("com.transformer.write.parquet.ColumnEncoder", "write",
        "a parquet column stores each FLOAT and DOUBLE as itself, -0.0 apart from 0.0 and every NaN as the one " +
          "parquet-mr's plain writer writes: its dictionary keys values to store, not values = compares"),
      Allow("com.transformer.sql.plan.LitExpr$", "bits",
        "decided (plans/testing/28, decision 1): two literals are the same expression when they are of one type " +
          "with the same bits, every NaN one, so -0.0 and 0.0, which print differently, are two; it matches " +
          "expressions the binder reads, never two values a query compares")))

  val R4StringOrder: Rule = Rule("R4", "string ordering", Engine,
    membersInstead("java/lang/String", "Ops.cmp(a, b)", "compareTo", "compareToIgnoreCase") ++
      membersInstead("scala/collection/StringOps$", "Ops.cmp(a, b)", "compare$extension", "$less$extension",
        "$less$eq$extension", "$greater$extension", "$greater$eq$extension"),
    advice = "Two strings order through Ops.cmp, the one total order ORDER BY, every comparison, MIN and MAX, a " +
      "window's peers and every sorted key follow; a second string order beside it lets two operators disagree " +
      "on which of two strings comes first (docs/conventions.md, \"Anything that ORDERS values\").",
    allowed = Seq(Allow("com.transformer.sql.plan.Ops$", "stringCompare",
      "the one total order's comparison of two strings, which Ops.cmp and a sort's typed order (KeyOrder) call")))

  val R7Quiet: Rule = Rule("R7", "library code does not print, exit or sleep", Engine,
    Seq(
      member("java/lang/System", "out", instead = "a warning in the run's result, or an exception"),
      member("java/lang/System", "err", instead = "a warning in the run's result, or an exception"),
      anyOwner("printStackTrace", instead = "the exception, thrown or in the task's status"),
      member("java/lang/System", "exit", instead = "an exception"),
      member("java/lang/Runtime", "exit", instead = "an exception"),
      member("java/lang/Runtime", "halt", instead = "an exception"),
      member("scala/sys/package$", "exit", instead = "an exception"),
      member("java/lang/Thread", "sleep", instead = "a wait on what is awaited"),
      member("java/util/concurrent/TimeUnit", "sleep", instead = "a wait on what is awaited")) ++
      membersInstead("scala/Console$", "a warning in the run's result", "println", "print", "printf", "out", "err") ++
      membersInstead("scala/Predef$", "a warning in the run's result", "println", "print", "printf"),
    advice = "The engine is a library: what a run meets is a warning in its result and its job.json, or an exception, " +
      "never a line on standard output or error, which a program embedding it can neither see nor silence " +
      "(plans/robustness/08: a warning never fails a run). It never ends the JVM, and never sleeps to wait. The CLI " +
      "and the examples print and exit.",
    allowed = Seq(
      Allow("com.transformer.core.Faults$", "halt",
        "plans/testing/06's fault hook, a named point's or plans/testing/26's io point's: an armed halt says where " +
          "it halts and ends the JVM, the crash it injects, only where a test armed it"),
      Allow("com.transformer.core.Metamorphic$", "report",
        "decided (plans/testing/21, W3): under -Dtransformer.metamorphic a size drawn is printed at its first use, " +
          "so a failing test's log says what was drawn; off unless the setting is set")),
    held = Seq(
      Allow("com.transformer.core.LeakAudit$", "exit",
        "held: plans/testing/17's exit audit, on only under -Dtransformer.audit_leaks, prints what a JVM left open " +
          "and halts it with status 117 so Bazel fails the target. Written after this rule's plan, so no decision " +
          "names it")))

  val R8Settings: Rule = Rule("R8", "settings", Engine,
    Seq(
      stringConstant("""transformer\.[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*""", "a transformer.* setting's name",
        instead = "a Settings entry"),
      stringConstant("""TRANSFORMER_[A-Z0-9_]+""", "a TRANSFORMER_* setting's name", instead = "a Settings entry")) ++
      membersInstead("java/lang/System", "a Settings entry", "getProperty", "getProperties", "getenv") ++
      membersInstead("java/lang/Boolean", "a Settings entry", "getBoolean") ++
      membersInstead("java/lang/Integer", "a Settings entry", "getInteger") ++
      membersInstead("java/lang/Long", "a Settings entry", "getLong") ++
      membersInstead("scala/sys/package$", "a Settings entry", "props", "env"),
    advice = "Every setting the engine reads from outside the program is an entry of core/Settings.scala: its " +
      "system property transformer.<name>, its environment twin TRANSFORMER_<NAME>, its default and how its value " +
      "parses, with a row in README's Settings table that core:settings_test holds to it. No other class of the " +
      "engine reads a system property or an environment variable, or names a setting (plans/testing/18, " +
      "decision 3).",
    allowed = Seq(
      Allow("com.transformer.core.Settings$", "*",
        "decided: the one place, every setting with its name, its default and how it parses"),
      Allow("com.transformer.core.Settings$Setting", "value",
        "decided: reads a setting's system property, then its environment twin")))

  val R9DateDoors: Rule = Rule("R9", "dates enter vectors through one door", Engine, Seq(
    member("java/time/LocalDate", "toEpochDay", instead = "DateVector.epochDay(d)"),
    member("java/time/Instant", "getEpochSecond", instead = "TimestampVector.epochMicros(i)"),
    member("java/time/Instant", "getNano", instead = "TimestampVector.epochMicros(i)"),
    member("java/time/temporal/ChronoUnit", "between", instead = "DateVector.epochDay / TimestampVector.epochMicros")),
    advice = "A date or a timestamp enters a vector through DateVector.epochDay and TimestampVector.epochMicros, " +
      "which give the INT of days or the BIGINT of microseconds it is stored as and an error past it; " +
      "toEpochDay.toInt and getEpochSecond * 1000000L wrap it round to another date (docs/conventions.md, \"A " +
      "date or a timestamp enters a vector\"; plans/robustness/25). Out of a vector, or into a duration, is not " +
      "banned.",
    allowed = Seq(
      Allow("com.transformer.core.DateVector$", "epochDay", "the one door a date enters a vector by"),
      Allow("com.transformer.core.TimestampVector$", "epochMicros", "the one door a timestamp enters a vector by")))

  val R5Clock: Rule = Rule("R5", "clock", JobModules, Seq(
    member("java/lang/System", "currentTimeMillis"),
    Ban("java/time/*.now", {
      case Use.Reference(r, _) => r.owner.startsWith("java/time/") && r.name == "now"
      case _ => false
    })) ++ members("java/time/Clock", "systemUTC", "systemDefaultZone", "system"),
    advice = "No module a job runs reads the wall clock but where a decision says: a clock read inside an operator " +
      "or a function makes a query's answer move with the time it runs. CURRENT_DATE and CURRENT_TIMESTAMP read " +
      "the statement's start once, as it binds (README, \"SQL features\"), a job's templates read its execution " +
      "time, and a run's records stamp when things happened. System.nanoTime, for a duration, is not banned.",
    allowed = Seq(
      Allow("com.transformer.sql.plan.LogicalBuilder$", "build",
        "decided: CURRENT_DATE and CURRENT_TIMESTAMP read the wall clock once, at the statement's start"),
      Allow("com.transformer.temporal.TemporalVariables$", "*",
        "decided: a job's execution time defaults to now (the default of the constructor's and apply's argument)"),
      Allow("com.transformer.job.DataJob", "*",
        "a run's records stamp when the run, each task and each record began and ended; no answer reads them"),
      Allow("com.transformer.job.DataJob$$anon$2", "call",
        "the same stamps, in the task the runner submits for each SQL task"),
      Allow("com.transformer.cli.Cli$", "parse", "`transformer run`'s execution time defaults to now"),
      Allow("com.transformer.gui.JobSession", "<init>", "a session's execution time starts as now, as the GUI shows it")))

  val R6Random: Rule = Rule("R6", "randomness", JobModules, Seq(
    anyMember("java/util/Random"),
    anyMember("java/util/concurrent/ThreadLocalRandom"),
    anyMember("java/util/SplittableRandom"),
    anyMember("scala/util/Random"),
    anyMember("scala/util/Random$"),
    member("java/lang/Math", "random"),
    member("java/lang/StrictMath", "random"),
    member("scala/math/package$", "random"),
    member("java/util/UUID", "randomUUID")),
    advice = "RAND() is the engine's one random source, and the planner keeps it off the paths that read an " +
      "expression twice, an exchange's or a spill bucket's key (Expr.readsRandom; docs/conventions.md, \"An " +
      "operator that reads an expression twice\"). A second source would not be kept off them, and its answers " +
      "would not repeat.",
    allowed = Seq(
      Allow("com.transformer.sql.plan.Funcs$", "apply", "decided: RAND() and RAND(seed), the one random source"),
      Allow("com.transformer.sql.plan.Funcs$$anon$1", "initialValue", "RAND()'s generator, one per thread"),
      Allow("com.transformer.core.Metamorphic$", "draw",
        "decided (plans/testing/21, W3): under -Dtransformer.metamorphic a size is drawn from a generator seeded " +
          "from the seed and its name, once a JVM; it moves a buffer's, a chunk's or a page's size, never a value, " +
          "and is off unless the setting is set")),
    held = Seq(
      Allow("com.transformer.core.Chaos$", "draw",
        "held: plans/testing/17's chaos points draw nothing, a yield or a sleep from a generator seeded per thread " +
          "from -Dtransformer.chaos; they move when a thread runs, never a value, and are off unless the setting is " +
          "set. Written after this rule's plan, so no decision names it"),
      Allow("com.transformer.core.Chaos$ThreadState", "<init>", "held: the chaos points' generator, made per thread")))

  val R10Defaults: Rule = Rule("R10", "default charset and zone", AllModules, Seq(
    member("java/lang/String", "getBytes", "()[B", instead = "getBytes(StandardCharsets.UTF_8)"),
    member("java/lang/String", "<init>", "([B)V", instead = "new String(bytes, StandardCharsets.UTF_8)"),
    member("java/lang/String", "<init>", "([BII)V", instead = "new String(bytes, offset, length, StandardCharsets.UTF_8)"),
    member("java/io/InputStreamReader", "<init>", "(Ljava/io/InputStream;)V", instead = "a charset argument"),
    member("java/io/OutputStreamWriter", "<init>", "(Ljava/io/OutputStream;)V", instead = "a charset argument"),
    member("java/io/FileReader", "<init>", "(Ljava/lang/String;)V", instead = "Files.newBufferedReader(path, charset)"),
    member("java/io/FileReader", "<init>", "(Ljava/io/File;)V", instead = "Files.newBufferedReader(path, charset)"),
    member("java/io/FileReader", "<init>", "(Ljava/io/FileDescriptor;)V", instead = "a charset argument"),
    member("java/io/FileWriter", "<init>", "(Ljava/lang/String;)V", instead = "Files.newBufferedWriter(path, charset)"),
    member("java/io/FileWriter", "<init>", "(Ljava/lang/String;Z)V", instead = "Files.newBufferedWriter(path, charset)"),
    member("java/io/FileWriter", "<init>", "(Ljava/io/File;)V", instead = "Files.newBufferedWriter(path, charset)"),
    member("java/io/FileWriter", "<init>", "(Ljava/io/File;Z)V", instead = "Files.newBufferedWriter(path, charset)"),
    member("java/io/FileWriter", "<init>", "(Ljava/io/FileDescriptor;)V", instead = "a charset argument"),
    member("java/io/PrintStream", "<init>", "(Ljava/io/OutputStream;)V", instead = "a charset argument"),
    member("java/io/PrintStream", "<init>", "(Ljava/io/OutputStream;Z)V", instead = "a charset argument"),
    member("java/io/PrintStream", "<init>", "(Ljava/lang/String;)V", instead = "a charset argument"),
    member("java/io/PrintStream", "<init>", "(Ljava/io/File;)V", instead = "a charset argument"),
    member("java/nio/charset/Charset", "defaultCharset", instead = "StandardCharsets.UTF_8"),
    member("java/util/TimeZone", "getDefault", instead = "an explicit zone, ZoneOffset.UTC"),
    member("java/time/ZoneId", "systemDefault", instead = "an explicit zone, ZoneOffset.UTC"),
    member("java/time/Clock", "systemDefaultZone", instead = "an explicit zone, ZoneOffset.UTC")),
    advice = "Text is read and written in a charset the code names, and a time is placed in a zone the code names: " +
      "the JVM's default charset and zone are the machine's, so a file or a value would change with where it runs. " +
      "Every template variable is UTC (TemporalVariables); --config=zone runs the suite in a half-hour zone, but " +
      "only where a test reaches.")

  val R11Schemes: Rule = Rule("R11", "a path's scheme", AllModules, Seq(
    stringConstant("""(?s).*://.*""", "a string holding :// (gs://, file:///, or the separator alone)",
      instead = "PathScheme.of, isRemote or local")),
    advice = "Whether a path has a scheme, and whether the engine reads or writes it, is core/PathScheme's one rule " +
      "(plans/testing/30, decision 2): a scheme other than file://, in any case, is refused as gs:// and s3:// are, " +
      "and a file:// path is a path on this machine. Six classes each tested startsWith(\"gs://\") || " +
      "startsWith(\"s3://\"), so s3a://, GS://, hdfs:// and file:/// were written under the working directory as " +
      "relative paths, and the run said it succeeded.",
    allowed = Seq(
      Allow("com.transformer.core.PathScheme$", "*", "decided: the one rule, which names the schemes it reads"),
      Allow("com.transformer.write.parquet.ParquetWriter$", "baseConf",
        "Hadoop's own default file system, file:///, on the configuration parquet-mr's writer reads its codec " +
          "settings from; files are written through java.nio, and no path a user wrote is in it")))

  val R12TextFiles: Rule = Rule("R12", "a text file is read through TextFile", AllModules, Seq(
    member("java/nio/file/Files", "readString", instead = "TextFile.read(path)"),
    member("java/nio/file/Files", "readAllLines", instead = "TextFile.read(path)"),
    member("java/nio/file/Files", "lines", instead = "TextFile.read(path)"),
    member("java/nio/file/Files", "newBufferedReader", instead = "TextFile.read(path)"),
    member("java/nio/file/Files", "readAllBytes", instead = "TextFile.read(path), or a FileChannel for bytes that are no text"),
    member("java/io/InputStream", "readAllBytes", instead = "TextFile.readStream(in, source)"),
    member("java/io/InputStreamReader", "<init>", instead = "TextFile.read(path) or TextFile.readStream(in, source)"),
    anyMember("java/io/FileReader", instead = "TextFile.read(path)"),
    anyMember("scala/io/Source$", instead = "TextFile.read(path)")),
    advice = "A text file the product is given, a SQL script, a task's main.sql or a validation, a config file, a run " +
      "record, or standard input, is read through core/TextFile (plans/testing/24, decision 2 (a)): UTF-8, a leading " +
      "byte-order mark skipped, and bytes that are not UTF-8 refused naming the file and the first bad byte's offset. " +
      "Files.readString threw MalformedInputException, which ended `transformer query --file` with a Java stack " +
      "trace and named no file in a job's error, and decoding standard input with new String replaced every bad byte " +
      "with U+FFFD unsaid.",
    allowed = Seq(
      Allow("com.transformer.core.TextFile$", "*", "decided (plans/testing/24, decision 2 (a)): the one door"),
      Allow("com.transformer.core.IoDoor$", "readAllBytes",
        "the bytes TextFile.read decodes by this rule: the file door (R13, plans/testing/26) opens and reads the " +
          "file, TextFile makes it text"),
      Allow("com.transformer.read.csv.CsvReader$", "open",
        "a CSV input is decoded in the charset its options name, every byte that is no text in it refused " +
          "(the CSV reader's own rule, csv-semantics decision 4); its rows are data, not a text file the product reads")))

  val R13FileDoor: Rule = Rule("R13", "a file is opened, listed, made, renamed or deleted through the door",
    AllModules,
    membersInstead("java/nio/file/Files", "IoDoor", "newInputStream", "newOutputStream", "newByteChannel",
      "newBufferedReader", "newBufferedWriter", "newDirectoryStream", "readAllBytes", "readString", "readAllLines",
      "lines", "write", "writeString", "copy", "move", "delete", "deleteIfExists", "createDirectory",
      "createDirectories", "createFile", "createTempFile", "createTempDirectory", "createLink", "createSymbolicLink",
      "list", "walk", "walkFileTree", "find") ++
      Seq(
        member("java/nio/channels/FileChannel", "open", instead = "IoDoor.openRead, create or openForUpdate"),
        member("java/nio/channels/AsynchronousFileChannel", "open", instead = "IoDoor"),
        member("java/io/FileInputStream", "<init>", instead = "IoDoor.openRead or inputStream"),
        member("java/io/FileOutputStream", "<init>", instead = "IoDoor.create or outputStream"),
        member("java/io/RandomAccessFile", "<init>", instead = "IoDoor.openRead or openForUpdate"),
        member("java/io/FileReader", "<init>", instead = "TextFile.read(path)"),
        member("java/io/FileWriter", "<init>", instead = "IoDoor.outputStream"),
        member("java/io/PrintWriter", "<init>", "(Ljava/lang/String;)V", instead = "IoDoor.outputStream"),
        member("java/io/PrintWriter", "<init>", "(Ljava/io/File;)V", instead = "IoDoor.outputStream"),
        member("java/io/PrintStream", "<init>", "(Ljava/lang/String;)V", instead = "IoDoor.outputStream"),
        member("java/io/PrintStream", "<init>", "(Ljava/io/File;)V", instead = "IoDoor.outputStream")) ++
      membersInstead("java/io/File", "IoDoor", "delete", "deleteOnExit", "mkdir", "mkdirs", "renameTo", "list",
        "listFiles", "createNewFile", "createTempFile") ++
      membersInstead("java/nio/file/spi/FileSystemProvider", "IoDoor", "newByteChannel", "newFileChannel",
        "newAsynchronousFileChannel", "newInputStream", "newOutputStream", "newDirectoryStream", "delete",
        "deleteIfExists", "copy", "move", "createDirectory") ++
      Seq(
        anyMember("org/apache/hadoop/fs/FileSystem", instead = "IoDoor"),
        anyMember("org/apache/parquet/io/LocalOutputFile", instead = "ParquetWriter.StagedFile"),
        anyMember("org/apache/parquet/io/LocalInputFile", instead = "LocalParquetFile"),
        anyMember("org/apache/parquet/hadoop/util/HadoopOutputFile", instead = "ParquetWriter.StagedFile"),
        anyMember("org/apache/parquet/hadoop/util/HadoopInputFile", instead = "LocalParquetFile")),
    advice = "Every file the product opens, lists, makes, renames or deletes goes through core/IoDoor " +
      "(plans/testing/26, W1), where the operation is counted. The door routes the open, not the bytes: it hands " +
      "back the channel, so no read or write gains a call. Asking about a file (exists, isDirectory, size) is no " +
      "operation, and is not banned.",
    allowed = Seq(Allow("com.transformer.core.IoDoor$", "*", "decided (plans/testing/26, W1): the one door")))

  val All: Seq[Rule] = Seq(R1Locale, R1DesktopFolds, R2FloatOrder, R3FloatKeyBits, R4StringOrder, R5Clock, R6Random,
    R7Quiet, R8Settings, R9DateDoors, R10Defaults, R11Schemes, R12TextFiles, R13FileDoor)

  /** R14 (plans/testing/33, W3; the plan's "R11", a number plans/testing/30's
    * scheme rule took first): every method of `src/main` has a caller in
    * `src/main` ([[Callers]] says what counts as one). It bans no use, so it
    * is held by [[uncalled]], not by [[check]]; its allowlist says why each
    * method on it has none: an entry point of the library README documents,
    * a framework's callback no supertype names, a hook a test drives. */
  object R14Callers {
    val id = "R14"
    val title = "every method of src/main has a caller in src/main"
    /** Every module, and the product's entry point beside the CLI, which
      * calls the CLI's commands. */
    val scope: Seq[Module] = AllModules :+ module("cli:main", "cli/TransformerMain")
    val advice: String = "A method nothing in src/main calls is code no run of the product reaches: delete it, or, " +
      "when a test compares the engine with it as a reference, move it into the test tree beside its callers " +
      "(plans/testing/33, decision 3 (a)). A method the library's users call (README's \"Embedding in Scala\"), or " +
      "a framework calls by a name no supertype declares, is an entry in R14's allowlist with the reason."
    val allowed: Seq[Allow] = Seq(
      // The library's surface README documents.
      Allow("com.transformer.job.DataJob", "run",
        "README's Embedding in Scala: `job.run()`; and a run on another executor, which the job tests give"),
      Allow("com.transformer.job.DirectoryJobLoader$", "load", "README's Loading a job directory from code"),
      Allow("com.transformer.sql.exec.SqlEngine$", "explain", "README's Plans and SQL: SqlEngine.explain(query, catalog)"),
      Allow("com.transformer.core.Catalog", "isEmpty",
        "README's Running a query: the catalog of views a user of the library fills and empties, as the SQL logic " +
          "tests' runner does"),
      Allow("com.transformer.core.Catalog", "remove", "the same catalog, as the fuzz harness and the GUI's tests empty it"),
      Allow("com.transformer.core.Json$", "write",
        "the writer half of the one JSON reader and writer (plans/testing/24, decision 1 (a)): json_test holds the " +
          "reader to it, and the vim corpus writes its cases with it"),
      // Hooks a test drives, reads or arms: what a test asserts by, kept beside
      // what it reads.
      Allow("com.transformer.cli.QuerySession", "addTable",
        "private[cli]: a view a test built, named in a session (the shell, transcript and README tests)"),
      Allow("com.transformer.cli.TableSlices", "mostRowsHeld", "result_printer_test: the rows a table held at once"),
      Allow("com.transformer.core.Chaos$", "lastPoints", "the DAG fuzzer's schedule check: the chaos points passed"),
      Allow("com.transformer.core.Chaos$", "passed", "chaos_test and chaos_job_test: how often the points were passed"),
      Allow("com.transformer.core.EmptyKeyCodec$", "numKeys",
        "KeyCodec's key count, which hash_keys_test reads of every codec (the others' is a val)"),
      Allow("com.transformer.core.Faults$", "arm", "the fault points' hook, which a test arms (plans/testing/06, 26)"),
      Allow("com.transformer.core.Faults$", "disarm", "the fault points' hook, which a test disarms"),
      Allow("com.transformer.core.Faults$", "fired", "the fault points' hook: whether an armed fault fired"),
      Allow("com.transformer.core.Faults$", "reached", "the fault points' hook: the points a run reached"),
      Allow("com.transformer.core.Faults$", "ioHit", "the io fault's hook: the operation it failed"),
      Allow("com.transformer.core.Faults$", "ioKinds", "the io fault's hook: the operations a run made, by kind"),
      Allow("com.transformer.core.IoDoor$", "count", "io_door_test: the operations the door counted, by kind"),
      Allow("com.transformer.core.LeakAudit$", "openNow", "the closing tests: what the leak audit holds open now"),
      Allow("com.transformer.core.LeakAudit$", "openedSoFar",
        "parquet_roundtrip_test: a scan whose every group is ruled out opens no file (plans/testing/25)"),
      Allow("com.transformer.core.Metamorphic$", "describe", "the sizes drawn, which a failing property prints"),
      Allow("com.transformer.core.Scramble$", "readers", "scramble_test: the operators handed copies"),
      Allow("com.transformer.core.metrics.OperatorMetrics", "counter",
        "an operator's counter by its name, which the metrics and counters tests read"),
      Allow("com.transformer.core.metrics.TaskMetricsRecord$", "read",
        "a `_perf.json` read back, which the jaffle regression guard and the job tests read"),
      Allow("com.transformer.gui.JobSession", "inputStates", "job_session_live_test: the inputs' states"),
      Allow("com.transformer.gui.JobSession", "selectTask", "scene_smoke_test: a task selected, as a click selects it"),
      Allow("com.transformer.gui.VimEngine", "anchorOffset", "the vim corpus test: the state Neovim's answers record"),
      Allow("com.transformer.gui.VimEngine", "bells", "the vim tests: the commands that failed"),
      Allow("com.transformer.gui.VimEngine", "cursorOffset", "the vim corpus test: the state Neovim's answers record"),
      Allow("com.transformer.gui.VimEngine", "isOperatorPending", "vim_engine_test: an operator waiting for its motion"),
      Allow("com.transformer.gui.VimEngine", "registerContent", "the vim corpus test: the registers Neovim's answers record"),
      Allow("com.transformer.gui.VimEngine", "statusText", "vim_engine_test: the mode the status line shows"),
      Allow("com.transformer.gui.VimKey$", "parse", "the vim tests: keys written as text, `<Esc>` and `<C-r>` among them"),
      Allow("com.transformer.read.parquet.ParquetReader$", "zstdDecoder_$eq",
        "the zstd decoder a test swaps (plans/testing/25)"),
      Allow("com.transformer.sql.exec.AggMerges$", "counting_$eq",
        "merges counted only while a test turns counting on (plans/testing/29)"),
      Allow("com.transformer.sql.exec.AggMerges$", "snapshot", "the merges counted, which the counters tests read"),
      Allow("com.transformer.sql.exec.KeyedRows$Grouped", "groups", "keyed_rows_test: one group a key"),
      Allow("com.transformer.sql.exec.PhysicalPlanner$", "wrapWithMetrics",
        "private[exec]: a plan wrapped in metrics alone, which the exchange and streaming join tests run"),
      Allow("com.transformer.sql.plan.FunctionCatalog$Entry", "explainsNull",
        "the catalog's account of when a function gives NULL, which the function sweep checks every cell by"),
      Allow("com.transformer.sql.plan.FunctionCatalog$Entry", "explainsNullOver",
        "the same for an aggregate, which the aggregate sweep checks every cell by"),
      Allow("com.transformer.sql.plan.FunctionCatalog$RuntimeError", "matches",
        "whether an error is one its catalog entry declares, which the aggregate sweep checks"),
      Allow("com.transformer.sql.plan.Kernels$", "since",
        "the kernels' counts since a mark, which the vector forms and kernel reach tests read (plans/testing/27)"),
      Allow("com.transformer.sql.plan.UnsupportedClauses$", "fields",
        "unsupported_clauses_test: every JSqlParser field the binder is held to read or refuse"),
      Allow("com.transformer.temporal.TemplateRenderer$", "variables",
        "template_renderer_test holds README's table of variables to it"),
      Allow("com.transformer.viewer.Box", "centerX", "lineage_test: a box hit at its centre"),
      Allow("com.transformer.viewer.QueryCatalog", "entry", "query_catalog_test: an entry by its node"))
  }

  /** What holding R14 over `classes` finds: each method with no caller that
    * no entry allows, as a site, and each entry that allows no such method. */
  def uncalled(classes: Seq[ClassFile], loader: ClassLoader, allowed: Seq[Allow]): (Seq[String], Seq[Allow]) = {
    val found = Callers.uncalled(classes, loader).map { case (c, m) =>
      val where = c.sourceFile.getOrElse("?") + m.lines.headOption.fold("")(l => s":${l._2}")
      (c.name.replace('/', '.'), m.name, s"${c.name.replace('/', '.')}.${m.name}${m.descriptor} ($where)")
    }
    val breaking = found.filterNot { case (cls, method, _) => allowed.exists(covers(_, cls, method)) }.map(_._3)
    val stale = allowed.filterNot(e => found.exists { case (cls, method, _) => covers(e, cls, method) })
    (breaking.distinct.sorted, stale)
  }

  // ---------------------------------------------------------------------------
  // Holding a rule
  // ---------------------------------------------------------------------------

  /** A use a rule bans, and where: the class's binary name, the method as
    * compiled, and the source file and line. */
  final case class Site(cls: String, method: String, source: String, ban: Ban) {
    def describe: String =
      s"$cls.$method ($source): ${ban.what}" + (if (ban.instead.isEmpty) "" else s" [write ${ban.instead}]")
  }

  /** Whether `entry` allows `method` of `cls`: the method itself, a lambda
    * written in it, a local def, a default argument or a specialized copy. */
  def covers(entry: Allow, cls: String, method: String): Boolean =
    entry.cls == cls && (entry.method == "*" || method == entry.method || method.startsWith(entry.method + "$") ||
      method.startsWith("$anonfun$" + entry.method + "$"))

  /** Every use in `classes` that a ban of `rule` matches. */
  def sites(rule: Rule, classes: Seq[ClassFile]): Seq[Site] =
    for {
      c <- classes
      m <- c.methods
      u <- m.uses
      ban <- rule.bans.find(_.matches(u))
    } yield Site(c.name.replace('/', '.'), m.name, c.sourceFile.getOrElse("?") + m.line(u.offset).fold("")(l => s":$l"), ban)

  /** What holding `rule` over `classes` finds: each site no entry allows, and
    * each entry that allows no site. */
  def check(rule: Rule, classes: Seq[ClassFile]): (Seq[Site], Seq[Allow]) = {
    val found = sites(rule, classes)
    val breaking = found.filterNot(s => rule.entries.exists(covers(_, s.cls, s.method)))
    val stale = rule.entries.filterNot(e => found.exists(s => covers(e, s.cls, s.method)))
    (breaking.distinct, stale)
  }

  /** The failure `check` gives, or None when the rule holds. */
  def failure(rule: Rule, breaking: Seq[Site], stale: Seq[Allow]): Option[String] =
    if (breaking.isEmpty && stale.isEmpty) None
    else {
      val uses =
        if (breaking.isEmpty) Nil
        else Seq(s"${count(breaking.size, "use")} the rule bans:") ++ breaking.map("  " + _.describe) ++ Seq(
          s"Why: ${rule.advice}",
          s"An exception the user decided is an entry in the allowlist of rule ${rule.id} in " +
            "src/test/scala/com/transformer/bytecode/BytecodeRules.scala: the class, the method and the reason.")
      val entries =
        if (stale.isEmpty) Nil
        else "Allowlist entries whose method no longer does what the rule bans (remove each):" +:
          stale.map(e => s"  ${e.cls}.${e.method}: ${e.reason}")
      Some((s"Rule ${rule.id}, ${rule.title}:" +: (uses ++ entries)).mkString("\n"))
    }

  private def count(n: Int, noun: String): String = if (n == 1) s"1 $noun" else s"$n ${noun}s"
}
