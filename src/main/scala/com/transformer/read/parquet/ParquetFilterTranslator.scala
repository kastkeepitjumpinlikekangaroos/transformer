package com.transformer.read.parquet

import com.transformer.core._
import com.transformer.sql.plan._

import org.apache.parquet.filter2.predicate.{FilterApi, FilterPredicate}
import org.apache.parquet.io.api.Binary

/** Best-effort translator from a transformer [[Expr]] (the bound predicate
  * sitting above a parquet [[ScanExec]]) to a parquet-mr
  * [[FilterPredicate]] suitable for `ParquetFileReader.setFilter`.
  *
  * The translation is intentionally partial: it walks the AND-chain of
  * conjuncts and emits a parquet predicate for the ones it understands,
  * dropping the rest. The full transformer-side `FilterExec` always still
  * runs on top of the scan, so a dropped conjunct just means parquet doesn't
  * help us skip row groups on that condition — correctness is preserved.
  *
  * Pushed forms (with `c` a column ref and `lit` a literal of a supported
  * scalar type):
  *
  *   - `c = lit`, `c != lit`, `c < lit`, `c <= lit`, `c > lit`, `c >= lit`
  *     (and the swapped `lit OP c` forms)
  *   - `c IS NULL` / `c IS NOT NULL` — translates to `FilterApi.eq(col, null)`
  *     / `FilterApi.notEq(col, null)`. The stats filter then uses
  *     `numNulls` / `numRows` to drop row groups that are proven all-null
  *     (for IS NOT NULL) or contain no nulls (for IS NULL). Big win on
  *     sparse columns: e.g. polymarket's `data` JSON blob is empty in many
  *     rows, so `WHERE data IS NOT NULL` skips entire row groups.
  *   - `c IN (lit1, lit2, …)` over a homogeneous literal list — lowered to
  *     `(c = lit1) OR (c = lit2) OR …`, and `NOT IN` to `c <> lit1 AND …`.
  *   - `c BETWEEN lo AND hi` — already lowered to `c >= lo AND c <= hi` by
  *     the LogicalBuilder, so both halves go through the standard comparator
  *     path. Verified by [[ParquetFilterTranslatorTest]].
  *   - `c LIKE 'prefix%...'`, case-sensitive, as the range of the strings
  *     that start with its literal prefix (see [[likePrefix]])
  *   - `NOT(<above>)`, taken inward by the engine to the comparison it
  *     negates (see [[translateOne]]), but for a `LIKE`
  *   - `<above> AND <above>`, `<above> OR <above>`
  *
  * Not pushed (left as residual in the FilterExec):
  *   - predicates over computed expressions (`a - b > 0`)
  *   - predicates referencing two columns (`a > b`)
  *   - `NOT LIKE` (and `NOT` of a `LIKE`), `ILIKE`, and a `LIKE` pattern
  *     that starts with a wildcard or ends in its escape character
  *   - `IN (…)` with a NULL literal in the list — SQL semantics for NULL in
  *     the list interact with three-valued logic in ways a row-group skip
  *     can't safely approximate (see [[translateInList]] for the bailout
  *     and the test that pins the behaviour).
  *   - `IN (…)` with non-literal items
  *   - comparisons on a timestamp column (`IS NULL` still pushes): its
  *     statistics are in whatever unit its file stores
  *   - comparisons on any column the caller does not call `comparable`: its
  *     statistics bound stored bits that are not the engine's values
  *   - a range (`<`, `<=`, `>`, `>=`) on a string column against a literal
  *     with a character at or past U+D800: parquet orders strings by code
  *     point and the engine by UTF-16 code unit, which disagree there (see
  *     [[ordersAlike]])
  *   - decimal columns
  *   - on a float or double column, `>`, `>=` and `<>`, and any comparison
  *     with a zero or NaN literal: a file's statistics may leave NaN out of a
  *     column's bounds, and may hold either zero as one (see
  *     [[floatComparisonPushes]])
  *
  * Returns None when nothing could be pushed.
  */
object ParquetFilterTranslator {

  /** `comparable(c)` says whether column `c`'s row-group statistics bound
    * the engine's own values, so that a comparison on it may be pushed (a
    * `ParquetReader` knows from each file's footer). `IS NULL` needs no such
    * promise: a null count means the same however the values are stored.
    * Nothing is pushed on a column parquet-mr would not find by its name
    * ([[reachable]]). */
  def translate(predicate: Expr, comparable: String => Boolean = _ => true): Option[FilterPredicate] = {
    val conjuncts = splitAnd(predicate)
    val pushable = (name: String) => reachable(name) && comparable(name)
    val translated = conjuncts.flatMap(translateOne(_, pushable))
    if (translated.isEmpty) None
    else Some(translated.reduceLeft((a, b) => FilterApi.and(a, b)))
  }

  /** Whether parquet-mr finds column `name` by it. `FilterApi` takes a
    * column's path as text and splits it at each dot
    * (`ColumnPath.fromDotString`), so it looked for a column named `a.b` as a
    * field `b` inside a group `a`, which a flat file does not have, and took
    * the column it did not find for one NULL in every row: `"a.b" = 1` and
    * `"a.b" IS NOT NULL` skipped every row group and returned nothing
    * (plans/testing/22, finding 2). A name ending in a dot named another
    * column, the split dropping the empty field after it. A predicate on a
    * column whose name holds a dot is not pushed (decision 2 (a)); any other
    * name is one field, the one parquet-mr's path names. */
  private def reachable(name: String): Boolean = name.indexOf('.') < 0

  private def splitAnd(e: Expr): Seq[Expr] = e match {
    case BinOpExpr("AND", l, r, _) => splitAnd(l) ++ splitAnd(r)
    case other => Seq(other)
  }

  /** `e`, or its negation when `negated`, as a predicate the statistics can
    * judge: one that holds on every row `e` (or `NOT e`) holds on, so that a
    * row group it rules out holds no row the query keeps.
    *
    * The engine negates; no `FilterApi.not` is made. A `NOT` is taken inward
    * as SQL's three-valued logic allows, every step an equivalence: `NOT (a
    * AND b)` is `NOT a OR NOT b`, `NOT (a OR b)` is `NOT a AND NOT b`, `NOT
    * NOT a` is `a`, `NOT (c < v)` is `c >= v` in the engine's total order
    * (NULL either way for a NULL `c`), `NOT (c IS NULL)` is `c IS NOT NULL`,
    * and `NOT (c IN (...))` is `c <> ...` of each. parquet-mr's statistics
    * filter throws on a `not` (it wants `LogicalInverseRewriter` run first),
    * and the scan took the throw for "keep the group", so a `NOT` pruned
    * nothing and the conjunct order decided what was pruned
    * (plans/testing/22, finding 3); and its rewriter negates a `LIKE`'s
    * prefix range, which holds on more rows than the `LIKE` does, into a
    * range that holds on fewer than `NOT LIKE` does. A `LIKE` under a `NOT`
    * is not pushed.
    *
    * Under a conjunction either side may stay in the residual filter, which
    * makes the predicate hold on more rows; under a disjunction both sides
    * must translate, or a row only the dropped side holds on would be lost. */
  private def translateOne(e: Expr, comparable: String => Boolean, negated: Boolean = false): Option[FilterPredicate] =
    e match {
      case UnaryOpExpr("NOT", c, _) => translateOne(c, comparable, !negated)
      case BinOpExpr(op @ ("AND" | "OR"), l, r, _) =>
        val a = translateOne(l, comparable, negated)
        val b = translateOne(r, comparable, negated)
        if ((op == "AND") != negated) (a, b) match {
          case (Some(x), Some(y)) => Some(FilterApi.and(x, y))
          case (x, None) => x
          case (None, y) => y
        }
        else for (x <- a; y <- b) yield FilterApi.or(x, y)
      case BinOpExpr(op, ColRefExpr(_, name, dt), LitExpr(v, _), _) if comparable(name) =>
        compareToLiteral(name, dt, if (negated) inverse(op) else op, v)
      case BinOpExpr(op, LitExpr(v, _), ColRefExpr(_, name, dt), _) if comparable(name) =>
        // Swap the comparator so it reads "column OP literal" — e.g. `5 > x`
        // becomes `x < 5`.
        compareToLiteral(name, dt, if (negated) inverse(swap(op)) else swap(op), v)
      case IsNullExpr(ColRefExpr(_, name, dt), isNotNull) if reachable(name) =>
        nullPredicate(name, dt, isNotNull != negated)
      case InListExpr(ColRefExpr(_, name, dt), items, notIn) if comparable(name) =>
        translateInList(name, dt, items, notIn != negated)
      case LikeExpr(ColRefExpr(_, name, DataType.StringType), LitExpr(pattern: String, _), notLike, syntax)
          if notLike == negated && comparable(name) && !syntax.caseInsensitive =>
        likePrefix(name, pattern, syntax.escape)
      case _ => None
    }

  /** The comparison that holds exactly where `op` does not, on every value
    * but NULL: the engine orders every type totally (a float's NaN above
    * every number, -0.0 equal to 0.0), so `NOT (c < v)` is `c >= v`. Any
    * other operator has no inverse here, and is no comparison
    * [[compareToLiteral]] pushes. */
  private def inverse(op: String): String = op match {
    case "<" => ">="
    case "<=" => ">"
    case ">" => "<="
    case ">=" => "<"
    case "=" => "<>"
    case "!=" | "<>" => "="
    case _ => ""
  }

  /** `c LIKE pattern` as the strings that start with the pattern's literal
    * prefix, the text before its first unescaped `%` or `_`: `c >= prefix AND
    * c < next`, where `next` is the least byte string past every one that
    * starts with the prefix's UTF-8 bytes. A string starts with the prefix
    * exactly when its UTF-8 bytes start with the prefix's, and parquet orders
    * a string column's statistics by unsigned bytes, so a row group whose
    * bounds lie outside that range holds no match. Starting with a prefix is
    * the same in every order, so the engine's UTF-16 order (see
    * [[ordersAlike]]) does not come into it. A pattern with no prefix, or one
    * ending in its escape (which the filter refuses), pushes nothing. */
  private def likePrefix(name: String, pattern: String, escape: Option[Char]): Option[FilterPredicate] = {
    val prefix = new java.lang.StringBuilder
    var i = 0
    var done = false
    while (!done && i < pattern.length) {
      val c = pattern.charAt(i)
      if (escape.contains(c)) {
        if (i + 1 == pattern.length) return None
        prefix.append(pattern.charAt(i + 1))
        i += 2
      } else if (c == '%' || c == '_') done = true
      else { prefix.append(c); i += 1 }
    }
    if (prefix.length == 0) return None
    val bytes = prefix.toString.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val col = FilterApi.binaryColumn(name)
    val atLeast = FilterApi.gtEq(col, Binary.fromConstantByteArray(bytes))
    // The successor: drop trailing 0xFF bytes, which UTF-8 never holds, and
    // raise the last byte left.
    var end = bytes.length
    while (end > 0 && bytes(end - 1) == 0xff.toByte) end -= 1
    if (end == 0) Some(atLeast)
    else {
      val next = java.util.Arrays.copyOf(bytes, end)
      next(end - 1) = (next(end - 1) + 1).toByte
      Some(FilterApi.and(atLeast, FilterApi.lt(col, Binary.fromConstantByteArray(next))))
    }
  }

  /** Build `column IS NULL` (or `IS NOT NULL` when `negated`). Parquet-mr's
    * `FilterApi.eq(col, null)` is the "match null" predicate; the statistics
    * filter then uses `numNulls` to drop whole row groups (groups with zero
    * nulls can't satisfy IS NULL; groups whose every row is null can't
    * satisfy IS NOT NULL).
    *
    * The `null.asInstanceOf[java.lang.Integer]` shape is the price of the
    * Java overload set: `FilterApi.eq` is generic over the column's element
    * type `T extends Comparable<T>`, and Scala's untyped `null` doesn't
    * satisfy the bound until we ascribe it.
    */
  private def nullPredicate(name: String, dt: DataType, negated: Boolean): Option[FilterPredicate] = {
    dt match {
      case DataType.IntType | DataType.DateType =>
        val col = FilterApi.intColumn(name)
        val nullLit = null.asInstanceOf[java.lang.Integer]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case DataType.LongType | DataType.TimestampType =>
        val col = FilterApi.longColumn(name)
        val nullLit = null.asInstanceOf[java.lang.Long]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case DataType.FloatType =>
        val col = FilterApi.floatColumn(name)
        val nullLit = null.asInstanceOf[java.lang.Float]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case DataType.DoubleType =>
        val col = FilterApi.doubleColumn(name)
        val nullLit = null.asInstanceOf[java.lang.Double]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case DataType.BooleanType =>
        val col = FilterApi.booleanColumn(name)
        val nullLit = null.asInstanceOf[java.lang.Boolean]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case DataType.StringType | DataType.BinaryType =>
        val col = FilterApi.binaryColumn(name)
        val nullLit = null.asInstanceOf[Binary]
        Some(if (negated) FilterApi.notEq(col, nullLit) else FilterApi.eq(col, nullLit))
      case _: DataType.DecimalType | DataType.NullType => None
    }
  }

  /** `c IN (lit1, lit2, …)` as `c = lit1 OR c = lit2 OR …`, each disjunct
    * judged by the statistics, every one of which must translate; `c NOT IN
    * (…)` (`negated`) as `c <> lit1 AND c <> lit2 AND …`, of which any that
    * does not translate stays in the residual filter.
    *
    * Nothing is pushed for an empty list (the grammar has none), an item that
    * is not a literal, or a NULL literal among the items: `x IN (1, NULL)` is
    * NULL where `x` is not 1, and `x NOT IN (…, NULL)` NULL for every row,
    * which the residual filter decides.
    */
  private def translateInList(
      name: String,
      dt: DataType,
      items: Seq[Expr],
      negated: Boolean
  ): Option[FilterPredicate] = {
    if (items.isEmpty) return None
    val lits = new scala.collection.mutable.ArrayBuffer[Any](items.length)
    val it = items.iterator
    while (it.hasNext) {
      it.next() match {
        case LitExpr(null, _) => return None  // NULL in list — bail (3VL).
        case LitExpr(v, _)    => lits += v
        case _                => return None  // non-literal — bail.
      }
    }
    if (negated) {
      val notEqs = lits.iterator.flatMap(v => compareToLiteral(name, dt, "<>", v)).toIndexedSeq
      if (notEqs.isEmpty) None else Some(notEqs.reduceLeft((a, b) => FilterApi.and(a, b)))
    } else {
      val eqs = lits.iterator.flatMap(v => compareToLiteral(name, dt, "=", v)).toIndexedSeq
      if (eqs.length != lits.length) None else Some(eqs.reduceLeft((a, b) => FilterApi.or(a, b)))
    }
  }

  /** Whether `c op lit`, on a FLOAT or DOUBLE column `c`, may be judged
    * against a file's statistics: the rule every float comparison is pushed
    * by.
    *
    * The engine orders floats with NaN above every number and equal to
    * itself, and -0.0 equal to 0.0 (`Ops.floatCompare`). A file's statistics
    * order them as `Double.compare` does, and may leave NaN out of a column's
    * minimum and maximum: the format says to, and Arrow does (parquet-mr
    * keeps a NaN as the maximum, and its reader then sets the bounds aside).
    * So a row group's maximum may lie below a NaN the group holds, and its
    * minimum is never above a value it holds but NaN, which is above them
    * all:
    *
    *   - `<` and `<=` are judged by the minimum, and are pushed: a group whose
    *     minimum is at or past `lit` holds no value below it, a NaN included.
    *   - `=` is judged by both bounds, and is pushed: a NaN equals no number.
    *   - `>`, `>=` and `<>` are not: each is judged by the maximum (`<>` by the
    *     minimum equal to the maximum), which may have left out a NaN that
    *     holds them. A `>` on `x > 4.5` skipped a group of 1.0, NaN and 4.0
    *     whose maximum was 4.0, and lost the NaN.
    *   - a zero or NaN literal is pushed by no operator: a file orders -0.0
    *     below 0.0, which the engine calls equal, so `x = 0.0` could skip a
    *     group of -0.0s, and NaN is no bound a file need keep.
    *
    * Away from zero and NaN the two orders agree on which side of `lit` every
    * number lies. */
  private def floatComparisonPushes(op: String, lit: Double): Boolean =
    lit != 0.0 && !lit.isNaN && (op == "<" || op == "<=" || op == "=")

  /** Build a parquet `FilterPredicate` for `<column> <op> <literal>`.
    *
    * Returns None for type/op combinations that don't translate (decimal
    * columns, unsupported operators, null literals, etc.) so the caller can
    * drop the conjunct.
    */
  private def compareToLiteral(name: String, dt: DataType, op: String, value: Any): Option[FilterPredicate] = {
    if (value == null) return None
    dt match {
      case DataType.IntType | DataType.DateType =>
        val col = FilterApi.intColumn(name)
        // A DATE is INT32 days since the epoch in every parquet file, and a
        // date literal (CURRENT_DATE, `DATE '...'`, a string read as a date)
        // arrives as a LocalDate.
        val lit = java.lang.Integer.valueOf(value match {
          case d: java.time.LocalDate => DateVector.epochDay(d)
          case n: Number => n.intValue
          case _ => return None
        })
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "!=" | "<>" => Some(FilterApi.notEq(col, lit))
          case "<" => Some(FilterApi.lt(col, lit))
          case "<=" => Some(FilterApi.ltEq(col, lit))
          case ">" => Some(FilterApi.gt(col, lit))
          case ">=" => Some(FilterApi.gtEq(col, lit))
          case _ => None
        }
      case DataType.LongType =>
        val col = FilterApi.longColumn(name)
        val lit = java.lang.Long.valueOf(value match {
          case n: Number => n.longValue
          case _ => return None
        })
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "!=" | "<>" => Some(FilterApi.notEq(col, lit))
          case "<" => Some(FilterApi.lt(col, lit))
          case "<=" => Some(FilterApi.ltEq(col, lit))
          case ">" => Some(FilterApi.gt(col, lit))
          case ">=" => Some(FilterApi.gtEq(col, lit))
          case _ => None
        }
      case DataType.FloatType =>
        val col = FilterApi.floatColumn(name)
        val lit = java.lang.Float.valueOf(value.asInstanceOf[Number].floatValue)
        if (!floatComparisonPushes(op, lit.doubleValue)) return None
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "<" => Some(FilterApi.lt(col, lit))
          case "<=" => Some(FilterApi.ltEq(col, lit))
          case _ => None
        }
      case DataType.DoubleType =>
        val col = FilterApi.doubleColumn(name)
        val lit = java.lang.Double.valueOf(value.asInstanceOf[Number].doubleValue)
        if (!floatComparisonPushes(op, lit.doubleValue)) return None
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "<" => Some(FilterApi.lt(col, lit))
          case "<=" => Some(FilterApi.ltEq(col, lit))
          case _ => None
        }
      case DataType.BooleanType =>
        val col = FilterApi.booleanColumn(name)
        val lit = java.lang.Boolean.valueOf(value.asInstanceOf[Boolean])
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "!=" | "<>" => Some(FilterApi.notEq(col, lit))
          case _ => None
        }
      case DataType.StringType =>
        val text = value.asInstanceOf[String]
        val col = FilterApi.binaryColumn(name)
        val lit = Binary.fromString(text)
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "!=" | "<>" => Some(FilterApi.notEq(col, lit))
          case "<" | "<=" | ">" | ">=" if !ordersAlike(text) => None
          case "<" => Some(FilterApi.lt(col, lit))
          case "<=" => Some(FilterApi.ltEq(col, lit))
          case ">" => Some(FilterApi.gt(col, lit))
          case ">=" => Some(FilterApi.gtEq(col, lit))
          case _ => None
        }
      case DataType.BinaryType =>
        val col = FilterApi.binaryColumn(name)
        val lit = Binary.fromConstantByteArray(value.asInstanceOf[Array[Byte]])
        op match {
          case "=" => Some(FilterApi.eq(col, lit))
          case "!=" | "<>" => Some(FilterApi.notEq(col, lit))
          case _ => None
        }
      // A TIMESTAMP compares with nothing here, whatever the literal. Its
      // statistics are in the unit its file stores (MILLIS, MICROS or NANOS,
      // or a legacy INT96 that is no INT64 at all), which varies by file, so
      // a bound in the engine's microseconds would misjudge every file not
      // stored in MICROS. The residual filter decides those rows.
      case DataType.TimestampType => None
      case _: DataType.DecimalType => None
      case DataType.NullType => None
    }
  }

  /** Whether every string orders against `literal` the same way in the
    * engine as in a parquet file's statistics. Parquet orders strings by their
    * UTF-8 bytes, which is code point order, and the engine by UTF-16 code
    * unit (`String.compareTo`). The two disagree only where a character from
    * U+E000 to U+FFFF meets one past U+FFFF, which UTF-16 stores as a
    * surrogate pair below U+E000: an emoji sorts below U+FFFD for the engine
    * and above it in the file. A literal with every character below the
    * surrogates decides each comparison at a character on which both orders
    * agree, so a range against it can be judged by the statistics. Equality
    * needs no such promise: a group holding the literal has it between its
    * minimum and maximum in either order. */
  private def ordersAlike(literal: String): Boolean = literal.forall(_ < Character.MIN_SURROGATE)

  private def swap(op: String): String = op match {
    case "<" => ">"
    case "<=" => ">="
    case ">" => "<"
    case ">=" => "<="
    case _ => op
  }
}
