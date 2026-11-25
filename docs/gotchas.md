# Gotchas and intentional non-features

The library/JVM/Bazel/JSqlParser footguns we've already stepped on, plus the
list of features deliberately left out of v1. Add to either list when you
ship a fix or move something from "not done" to "done".

## Known gotchas

- **JSqlParser 5.2 parses TRUE and FALSE as a `BooleanValue` in every
  position**, where 5.0 parsed them as column names and the binder read a
  column named `true` before the literal. Such a column is written in quotes,
  `"true"`, and `t.true` is a parse error.
- **No JSqlParser version parses two signs in a row**, `- -3` or `5 * - + 2`.
  `SqlParser.parseFailure` refuses the text naming the run when writing each
  run as one sign would parse; `5 - -3` (an operator, then one sign) parses
  as it is.
- **JSqlParser 5.2 cannot read three nested parentheses around a `BETWEEN`
  bound**: `a BETWEEN ( ( ( 0 ) ) ) AND 2`, `a BETWEEN 0 AND ( ( ( 2 ) ) )` and
  the `NOT BETWEEN` forms are `SQL parse error: Encountered unexpected token:
  "(" "("`. Two parse, as do any number around the tested value, after `LIKE`
  or beside `=`. SQLite's corpus writes the shape 13 times in 5.3 million
  records; write fewer parentheses.
- **JSqlParser 5.2 does not read every chain of conditions it should.** Deep
  in an AND/OR chain, `(((IF(TRUE, a <= b, NULL) AND ...` is `Encountered
  unexpected token: "("` and `... OR (a = a) IS NULL)` is `Encountered
  unexpected token: "IS"`, where the same pieces shallower parse, and a deep
  condition written twice can run past its time limit, as can a CASE, an IF or
  a NOT added inside parentheses nested five deep (seconds a query). A plan
  the binder made from text that parsed prints as text that parses (the
  `reprinted` modes pass every script), but a plan `oracle/Eet` rewrote holds
  parentheses no written query had: the `rewritten` slt mode runs a query
  nested five deep as written, and one whose rewrite does not parse, and the
  EET properties count the second (`unparsed`); a form that writes its
  expression twice takes one of twelve nodes or fewer.
- **JSqlParser 5.2 reads a CAST of a condition only in parentheses.**
  `CAST((a = b) AS VARCHAR)` parses; `CAST(a = b AS VARCHAR)` is `SQL parse
  error: Encountered unexpected token: "="`, and so is a CAST whose operand is
  an IS NULL, an IN, a LIKE, a BETWEEN, an AND or an OR (a NOT parses bare).
  `PlanSql` writes such an operand in parentheses (`castOperand`).
- **No JSqlParser 5.2 literal holds a backslash before a quote.** In
  `'a\''b'` the parser reads `'a\'` as the literal and `'b'` as an alias, and
  `'a\'b'` does not parse at all, so text holding `\'` cannot be written as a
  literal; a backslash anywhere else, at the end included (`'a\'`), is itself.
  `PlanSql` refuses to print a plan with such a value
  (`UnprintablePlanException`); no literal written to the binder can make one.
- **A word no JSqlParser keyword list holds can still be read as one.**
  `FROM t CURRENT_TIMESTAMP` aliases `t` so, but `CURRENT_TIMESTAMP.c1` is
  the clock and a parse error; the reserved list (`ParserKeywordsUtils`) does
  not have it. `PlanSql.identifier` writes a plain word bare only if a test
  statement using it as a CTE, a table, an alias, a qualifier and a column
  reads it back as each, once a word, and quotes it otherwise.
- **The binder's casts to DECIMAL and BINARY print as their operand.** The
  binder inserts both (an INT beside a DECIMAL, a NULL beside a BINARY), and
  `PlanSql` prints such a cast as its operand, which the binder casts again in
  the same place, since the operand's types are the same. SQL cannot write a
  cast to BINARY, and the cast to DECIMAL it writes, `CAST(x AS DECIMAL(p,s))`,
  is another node (`DecimalCastExpr`): it rounds its value to the type and
  fails past its digits, where the binder's reads a number exactly, so printing
  the binder's as a written one would change what it answers. A string literal
  under a written one stays the text it is in the plan, so it prints back as
  the cast it was. A plan with a DECIMAL literal where no DECIMAL stands beside
  it, which the binder never makes, would print as a DOUBLE.
- **An INT or BIGINT beside a FLOAT meets it as a DOUBLE** (plans/testing/10,
  decision 2, taken overnight as recommended, not yet confirmed by the user).
  `DataType.widerNumeric` ranked a FLOAT above a BIGINT, so all three
  families (a comparison, a result both become, arithmetic) made such a pair a
  FLOAT, which holds no odd integer past 16777216:
  `CAST(16777217 AS INT) = CAST(16777216 AS FLOAT)` was TRUE, and
  `COALESCE(CAST(NULL AS FLOAT), 2147483647)` was 2.1474836E9. A DOUBLE holds
  every INT, and it is Spark's type for a comparison and a branch of the two.
  It changed the type of queries that ran before: `int_col * float_col`, and
  a FLOAT column times an integer literal, are DOUBLEs, and so is an output
  column that holds one. A BIGINT past 2^53 still loses its last digits beside
  a FLOAT or a DOUBLE, as in every engine. Pinned by `types/float_equality.test`
  and the coercion tables.
- **A CAST to DECIMAL fails two ways, by what it reads.** A number past the
  type is `Decimal overflow: ... does not fit decimal(p,s)`, an
  `ArithmeticException` while the query runs, as arithmetic's is (a FLOAT or
  DOUBLE named as it prints, `1.0E300`, not by every digit of its decimal).
  Text past the type is `Cannot cast '...' to decimal(p,s)`, an
  `IllegalArgumentException`, as text past an INT's range is, because a string
  literal under the cast is read when the query is bound, where an
  `ArithmeticException` would be no clean refusal. NaN and the infinities are
  `Cannot cast NaN to decimal(p,s)`, the binder's own cast's words for them.
  A number written in the query is read as the decimal it is written as
  (`decimalConstant`), so `CAST(1.0000000000000000001 AS DECIMAL(20,19))`
  keeps its last digit, which a DOUBLE would round away; one no DECIMAL holds
  (`1e-400`) stays the DOUBLE it binds as alone.
- **`EXPLAIN` is read off the text before JSqlParser sees it.**
  `SqlParser.explained` finds the `EXPLAIN` token and `VERBOSE` after it, and
  the query is the text that follows, bound as any query is, so every check the
  parser and binder make of a query holds for it too; JSqlParser's own
  `ExplainStatement`, which would carry the query past `refuseLostTailClauses`
  and the rejection pass, is never built. Anything that reads a task's SQL for
  its views must unwrap an EXPLAIN first, as `TaskDag.viewsRead` does.
- **A printed plan nests deeper than its query.** `PlanSql` writes the casts
  the binder inserted and parentheses around operands, so a query within
  `SqlParser.MaxNesting` can print as text past it. `PlanRoundTrip` reports
  that as a verdict of its own (`TooDeep`), which the slt `reprinted` mode
  runs as written and the fuzz guard counts.
- **The slt spill modes write a run a batch, with no limit.** At a one-byte
  threshold every batch an operator holds is a run, and `Modes.Spill` lifts
  `spill_max_runs` so tenk1's 10,000 rows fit (about 1,700 runs a partition in
  two-row batches, 10,000 at `--config=batch1`). An aggregate and a window read
  their runs one at a time, but `SortExec` merges every run at once, a file
  open for each: a script that sorts thousands of rows in a spill mode holds
  that many files open, past a 1,024-file `ulimit -n`.
- **JSqlParser's `AllTableColumns` is a subtype of `AllColumns`.** Pattern-match
  `AllTableColumns` first or you'll never reach the `table.*` branch.
- **JSqlParser's `SelectItem<? extends Expression>` generics confuse Scala
  inference.** `LogicalBuilder.buildSelect` annotates the list as
  `Seq[SelectItem[_ <: Expression]]` to keep `getExpression` typed.
- **`COUNT(*)` in JSqlParser is a `Function` with `AllColumns` in its
  parameter list, not an empty parameter list — and `Function.isAllColumns` is
  not the star.** JSqlParser sets `isAllColumns` for the `ALL` quantifier:
  `COUNT(ALL a)` arrives with `isAllColumns = true` and `a` in its parameters,
  while `COUNT(*)` leaves it false. `ALL` is the default quantifier, so the binder
  never reads the flag (`UnsupportedClauses` lists it as inert) and finds the
  star only as an `AllColumns` parameter. It used to read the flag as the star,
  which made `COUNT(ALL a)` count NULLs.
- **JSqlParser parses `(a - b)` as a `ParenthesedExpressionList`, not a
  parenthesized binary expression.** There is no parenthesis node in the 5.2 AST
  at all: the deprecated `Parenthesis` class still ships but nothing in the jar
  constructs it, so `(expr)` reaches the binder as a one-element list and
  `(a, b)` as a two-element one. Anything in `LogicalBuilder` that walks the AST
  therefore has to see through the one-element case or a paren the user wrote
  for grouping changes what the query means. `LogicalBuilder.Grouped` is that
  one rule, and every walk matches on it — see "grouping parentheses" below for
  the five sites and what happens if you add a sixth walk without it. A list of
  two or more elements is a row-value constructor (`(a, b) = (c, d)`), which the
  binder does not support and refuses as one (`A row value (a, b, ...) is not
  supported`).
- **Aggregate inside HAVING / ORDER BY** must be rebound against the aggregate
  output, not the source schema. `LogicalBuilder.bindExprWithAggs` takes an
  `aggResolver: Function => Option[Expr]` that returns a `ColRefExpr` into the
  aggregate output for known aggregates. The plain `bindExpr` passes
  `_ => None` and fails on any agg. "Known" means collected first:
  `buildAggregation` collects aggregates from the SELECT list, HAVING **and
  ORDER BY**. ORDER BY was missing from that list, so an aggregate named only
  there (`SELECT g ... GROUP BY g ORDER BY SUM(a)`) had no slot and binding died
  with a `NoSuchElementException`. The same parameter pattern is used for
  window functions via `windowResolver: AnalyticExpression => Option[Expr]`.
- **A `HAVING` decides the path, not just the filter.** `buildSelect`
  takes the aggregate path when there is a `GROUP BY`, an aggregate in the
  SELECT list, **or a `HAVING`**, and only that path reads `getHaving`. The third
  term was missing, so `SELECT 1 AS x FROM t HAVING COUNT(*) > 10` took the plain
  path and returned every row with the HAVING silently dropped — a getter read in
  one context and ignored in another, which the reflection test cannot see (see
  the plans/robustness/01 entry below). With no `GROUP BY` the aggregate has no
  keys, so it is one group even over an empty input, and a column outside an
  aggregate fails to resolve.
- **`AnalyticExpression` is its own JSqlParser node, NOT a `Function`.** So
  `SUM(x) OVER (...)` won't match `case f: Function` in `containsAggregate`
  / `childExpressions`. Both helpers explicitly short-circuit on
  `AnalyticExpression` so the window's inner expressions don't leak into
  outer-scope aggregate collection.
- **`COUNT(*) OVER ()` parses with `getExpression` returning an
  `AllColumns`, and `isAllColumns` false.** As on `Function` (above),
  `AnalyticExpression.isAllColumns` is the `ALL` quantifier, so
  `LogicalBuilder.bindAnalytic` finds the star as `getExpression instanceof
  AllColumns` alone and never reads the flag.
- **JSqlParser attaches a UNION's trailing `ORDER BY` / `LIMIT` / `OFFSET` /
  `FETCH` inconsistently.** When the tail starts with `ORDER BY` it lands on the
  `SetOperationList`; without one, `LIMIT` and `OFFSET` land on the last arm's
  `PlainSelect`; `FETCH` always lands on the list, so `OFFSET 1 ROWS FETCH NEXT 2
  ROWS ONLY` splits — the OFFSET on the arm, the FETCH on the list. In standard SQL
  every one of them applies to the whole union, so
  `LogicalBuilder.buildSetOperationList` hoists ORDER BY, LIMIT and OFFSET off a
  bare last arm. A clause the arm and the list both carry was written twice
  after the last arm (`... SELECT a FROM u LIMIT 1 LIMIT 2` gives the arm
  `LIMIT 1` and the list `LIMIT 2`), and is refused. A parenthesized last arm
  keeps its own (it parses as a `ParenthesedSelect`, which the hoist skips), and
  so does a `TOP n`, which is part of its arm's SELECT and limits that arm alone.
- **JSqlParser drops text and leaves no trace of it in the AST**, so the parser
  façade and the binder look for each way it does (plans/robustness/12):
  - `CCJSqlParserUtil.parse` parses one statement and stops at the `;` after
    it, so `SELECT a FROM t; DROP TABLE t` parsed as its first half.
    `SqlParser.parse` lexes the text with the parser's own token manager and
    refuses anything after that `;` but more of them and comments. Lex through
    `CCJSqlParserUtil.newParser(text).getNextToken()`, not a bare
    `CCJSqlParserTokenManager`: the token manager reads the parser's feature
    configuration for a string holding `\'`, which a bare one does not have.
  - A query's ORDER BY, LIMIT, OFFSET and FETCH are parsed by more than one
    production (`PlainSelect`, `SetOperationList`, and the `Select` around
    either), and a clause written twice sets the same field twice, so the AST
    keeps the last. `SqlParser.refuseLostTailClauses` counts each clause's
    keyword token in the text and in the statement rendered back with
    `toString`, and refuses the clause the rendering has fewer of. A token scan
    of the text alone cannot do it: JSqlParser takes `limit`, `offset` and
    `order` as column names, which appear in both counts. After a bare UNION
    arm the second LIMIT or OFFSET is split onto the arm instead (above).
  - Any number of ONs on any join: `t JOIN u` has none (it ran as a cross
    join), `t CROSS JOIN u ON c` and `t, u ON c` have one (each ran as an
    inner join), `t JOIN u ON c1 ON c2` has two (they were ANDed), and the
    standard's nested `t JOIN u JOIN v ON c1 ON c2` arrives as a join with none
    and one with two. `LogicalBuilder.joinConditions` refuses each.
  - A `NOT` hung on an operator's left side: `NOT NOT a = 1` parses as
    `NOT ((NOT a) = 1)`. JSqlParser 5.0 parsed a lone `NOT a = 1` so too as the
    argument of a call that takes one (`COUNT_IF`, `MAX`, `UPPER`, a window
    function's); 5.2 reads it as SQL does. Parentheses always reach the AST,
    so a `NotExpression` that is an operator's left operand was written without
    them, and `LogicalBuilder.leftSide` refuses it. Three NOTs in a row do not
    parse at all.
  - A WITH that defines a name twice kept the second in the scope map.
- **JSqlParser keeps a literal's text and a name's quotes, not what they mean**
  (plans/robustness/13), so the binder reads past each getter:
  - `StringValue.getValue` is the text between the quotes as written, each
    quote in it doubled (`it''s`); `getNotExcapedValue`, spelled so, is the
    value (`it's`). The audit once listed the second as inert with the reason
    the wrong way round, and `LENGTH('it''s')` was 5. A backslash is no escape
    in JSqlParser's default lexer: `'it\'s'` is a lexical error.
  - Every identifier getter keeps the quotes: `Column.getColumnName`,
    `Table.getName` and `Alias.getName` return `"a"` and `` `a` `` as written,
    and `Table.getNameParts` each part with its quotes. Every place the binder
    matches a name reads it through `SqlParser.unquote`; a name it builds and
    must read back exactly (a `*` expanded into its columns) goes through
    `SqlParser.quote`. An `@` inside quotes is part of a name, not a database
    link. `TablesNamesFinder`, which `TaskDag` reads a task's tables with,
    keeps the quotes too, and leaves a CTE out of the tables only where the
    reference is spelled exactly as the CTE (`WITH Q ... FROM q` and `WITH "q"
    ... FROM q` named `q` a table, and the job failed as an unknown view), and
    from where it first meets the definition on, its own body included, so
    `TaskDag` unquotes what it finds and scopes each CTE's name itself, as the
    binder does (`ScopedTableNames`).
- **`TablesNamesFinder` reads every window frame as `BETWEEN ... AND ...`,
  and every CTE as a query.** It throws a `NullPointerException` on a frame
  written as its start alone (`ROWS 1 PRECEDING`, `ROWS UNBOUNDED PRECEDING`),
  which failed a job at its start naming no task, `CREATE VIEW` in
  `transformer query`, and a query reading a view or a viewer table; and a
  `ClassCastException` on a CTE that changes a table (`WITH c AS (INSERT
  ...)`, which `WithItem.getSelect` casts), where the binder's refusal names
  the clause. `TaskDag`'s subclass of the finder reads a window's parts and a
  CTE's statement itself (plans/testing/28's property found both).
  - An `Alias` can be a string literal: `SELECT 'a' 'b'` parses as `'a' AS
    'b'`, and `FROM t AS 'x'` and `SELECT a AS 'x y'` parse too, `getName`
    returning the quotes. The binder refuses each.
  - `LongValue.getValue` is a `long`, and throws `NumberFormatException` past
    BIGINT; `getBigIntegerValue` holds every literal. A minus is never part of
    the literal, so `-9223372036854775808` arrives as a minus over
    9223372036854775808, which no BIGINT holds: `LogicalBuilder.IntegerLiteral`
    folds that one minus in.
  - `DoubleValue.getValue` is the DOUBLE the digits round to: `1e400` is
    `Infinity`, `1E-400` is 0, `1.0000000000000000001` is 1.0. Its `toString`
    returns the digits as written, which is where `LogicalBuilder` reads a
    number beside a DECIMAL from.
  - `toString` renders a node as written. The binder matches a SELECT item
    to a GROUP BY key by that text, and lower-cased all of it, which made
    `s || 'a'` the key `s || 'A'`; `LogicalBuilder.canonicalText` lower-cases
    only what is no literal and unquotes the names.
- **Every walk over a parsed statement recurses, so a query nests at most
  `SqlParser.MaxNesting` (256) levels** (plans/robustness/14). JSqlParser's
  parser, its `toString` (which `SqlParser` renders a statement with),
  `TablesNamesFinder` (which `TaskDag` reads a task's tables with),
  `UnsupportedClauses.reject`, the binder, the optimizer's passes and
  expression evaluation all recurse a level of the tree at a time, and past a
  few hundred levels one of them overflows its stack. Where it did moved with
  the machine: a thread gets 1 MB of stack on Linux and 2 MB on macOS, the
  JIT shrinks frames as it compiles, and the shallowest overflow measured
  (`-Xss1m`, cold) was at about 600 levels, 300 nested CASEs or 300 levels of
  `a + (...)`. So `SqlParser.parse` measures the tree first, iteratively, and
  refuses one deeper than 256, which every walk clears on any machine. Two
  long shapes are regrouped instead, since each is associative: an AND or OR
  chain into a balanced tree of its operator (`SqlParser.regroupChains`,
  before the depth is measured), and the arms of a UNION into a balanced tree
  per run of one kind (`LogicalBuilder.balancedUnion`). A pass that splits a
  predicate into its conjuncts and joins what it keeps must rebuild a balanced
  tree too (`JoinSideAnalysis.conjunction`): `FilterPushdown` and the
  planner's join residual folded them left-deep, which undid the regrouping
  and overflowed `ColumnProjectionPushdown` on a 5000-term WHERE. A new walk
  that recurses more per level than these, or a new rewrite that rebuilds a
  long list left-deep, needs measuring at `-Xss1m`.
- **JSqlParser backtracks, and some nesting costs it seconds.** Unclosed
  parentheses did: `SELECT (((a +` took seven seconds to fail and `((((a +`
  ran it past its time limit (`Time out occurred.`), so `SqlParser` checks the
  text's parentheses before the parser sees them, lexing it with the parser's
  own token manager so a parenthesis in a string, a quoted name or a comment
  does not count. Balanced nesting can still be slow: 25 nested CASTs time
  out, 10 nested IFs take three seconds, 200 nested SUBSTRINGs four. Nothing
  outside the parser can make that faster; the timeout's message says what
  causes it. The parser's thread also keeps working for a few seconds after
  its time limit fails the parse.
- **`Fetch.getRowCount` throws unless the count is an integer literal.** It
  unboxes the `LongValue` behind `getExpression`, so `FETCH FIRST ROW ONLY` (no
  count), `FETCH FIRST ? ROWS ONLY` and `FETCH FIRST -1 ROWS ONLY` all throw a
  `NullPointerException` from it. The binder reads `getExpression` (a missing
  count means one) and the audit lists `getRowCount` as inert, so the rejection
  walk never calls it either.
- **A DATE boxes to `LocalDate` and a TIMESTAMP to `Instant`, on both
  evaluation paths.** That is what `DateVector.getBoxed` and
  `TimestampVector.getBoxed` return, so every row-path value of those types must
  be the same class, or `Ops.eq` calls it unequal to a column's value and
  `Ops.cmp` throws. `Casts.cast` returned an epoch-day `Int` for DATE, which the
  vector path absorbed (`setBoxed` takes an `Int`) and `ExprBatchTest`'s
  `normalize` hid; `{ts '...'}` bound to a `LocalDateTime`, which
  `TimestampVector.setBoxed` rejects. Both box canonically now, and
  `castToDateAndTimestampBoxLikeTheVector` compares the classes, not just the
  normalized values.
- **Values of different types meet only as numbers, or through a string
  literal.** `Analyzer.unify` types every set of operands that meet: a
  comparison, arithmetic and a `CASE` switch (through `promotePair`, its
  two-operand case), a `BETWEEN`'s three, an IN list and NULLIF's two. Numbers widen to the
  widest among them, a string literal beside another type is read as that type
  at bind time through `Casts`, and every other mix is an error, naming the CAST
  to write where one would say what is meant. The rule it replaced coerced the
  other side of any comparison with a string to text, so `9 < '10'` was false
  (`'9'` sorts after `'1'`), `1.0 = '1'` was false, and `2026-01-01T05:30:21Z`
  met `'2026-01-01 06:00:00'` character by character, its `T` meeting a space at
  index 10. IN lists had a rule of their own that cast every item to the left
  side's type, so `i IN (9.5)` matched a 9, and so did `i IN (4294967305)`, by
  overflow. Promoting a DATE beside a TIMESTAMP to its midnight, as some engines
  do, would make `d = ts` match only midnight, and a boolean beside a number
  would have to mean 1 and 0, which is why those pairs need a CAST too. The same
  strictness runs through `CAST`: a string literal under one is read at bind
  time (folded, or under a CAST to DECIMAL checked and kept as its text), text
  that is no number fails as `Cannot cast 'x' to int` rather than
  Java's `NumberFormatException`, BOOLEAN reads only `true` and `false` (Java's
  `parseBoolean` read every other text as false, and `WHERE NOT s` returned
  every row), `Analyzer.checkCast` refuses numbers and booleans to or from
  either temporal type, and a DATE reads only an ISO date.
  `Analyzer.checkArithmetic` makes arithmetic on anything but a number a bind
  error, unary minus included, where it used to throw `IllegalStateException`
  mid-drain. A `DECIMAL` is the widest number, so the rest widen to it through
  `Casts`: an integer exactly, a `FLOAT` or `DOUBLE` as the decimal it prints as
  (`Casts.toDecimal`; `0.1` is `0.1`, not the binary fraction nearest it), and
  `NaN` or an infinity is an error naming it. That cast used to be missing, so
  `price = 1` threw `CAST to decimal(10,3) not implemented` mid-drain.
  Arithmetic is the one place a `DECIMAL` meets the rest differently
  (`Analyzer.arithmetic`): its result's type is built from both sides' digits,
  so an integer is read as the `DECIMAL` its every value fits rather than as the
  other side's, and a `FLOAT` or `DOUBLE` that is not written in the query is a
  bind error, since no `DECIMAL` it could be read as says how much of it the
  result keeps (a number written in the query is the decimal of its digits, and
  arithmetic on numbers alone is computed in `DECIMAL` there, rebound from the
  parse tree by `LogicalBuilder.decimalConstant`, since a bound `1 + 0.05` is a
  `DOUBLE` whose implicit CASTs look like a written one). A
  `BINARY` casts to nothing else, explicitly or implicitly (`checkCast`, and
  `implicitCast` and `branches` beside any other type), so `Analyzer.checkText`
  keeps it off `||`, `LIKE` and the string functions and `Analyzer.condition`
  out of a condition, as they keep off every type but their own: each read the
  array's identity hash as text. When a new type meets these rules, extend them;
  do not loosen them (see the strictness entry in [conventions.md](conventions.md)).
- **Values that become one result meet through `Analyzer.branches`.** The
  `THEN` and `ELSE` values of a `CASE`, the arguments of `COALESCE`, `GREATEST`
  and `LEAST`, `IF`'s two values, `LAG`'s or `LEAD`'s value and default, and
  each column across a `UNION`'s arms (`LogicalBuilder.unifyArms`) meet by
  `unify`'s rule, through the same `meet`, but for a `DECIMAL`. A comparison
  only reads its operands; these values are kept, under the type found, so it
  must hold each of them. Two decimals meet as `Decimals.holding`, the longer
  integer part and the larger scale (Spark's `widerDecimalType`), given way
  past 38 digits as `Decimals.resultType` does; an integer as the `DECIMAL` its
  every value fits; a number written in the query as the decimal it is
  (`writtenDecimal`, with a constant rebound through `decimalConstant` by
  `LogicalBuilder.bindBranches`); and a `FLOAT` or `DOUBLE` that is not written
  in the query is a bind error, as in arithmetic. Each used to take its first
  value's type (plans/robustness/09): a cast between decimals kept the value,
  so a later branch with more digits sat under a type that could not hold it
  and the parquet writer refused it when the result was written or spilled;
  `THEN 1 ELSE 2.5` was the `INT` 2; `COALESCE` and `IF` cast nothing, so
  `IF(p, TRUE, 0)` and `COALESCE(d, ts)` failed mid-drain setting the first
  type's vector; and a `UNION` declared its first arm's types over the other
  arms' values as they were. A CAST between two DECIMALs is now a value of the
  target (`Decimals.fit`: rounded half up, an error past its digits), so a
  comparison of two decimals reads both as `Decimals.wider`, the holding type
  with no bound on its digits: a comparison's operands are never stored, and a
  bounded type would round one of them. Any other number the binder casts to a
  `DECIMAL` is still read exactly (an integer at the target's scale), since a
  comparison reads an `INT` beside a `DECIMAL(5,2)` as it is; a query's own
  `CAST(x AS DECIMAL(p,s))` is another node, which fits every value
  (plans/testing/10). A `UNION` arm that ends in
  its SELECT list is retyped in place, so a literal there is read as the type it
  meets; any other arm is wrapped in a casting projection. NULLIF compares
  through `unify` and returns its first operand as it is, the one place the
  binder leaves `Ops.decimalCompare` a mixed pair.
- **A condition is a BOOLEAN, and an argument is the kind its function
  declares.** Every place a truth value is read (WHERE, HAVING, ON, CASE WHEN,
  IF's first argument, COUNT_IF as an aggregate and as a window, each side of
  AND, OR and NOT) binds it through `Analyzer.condition`: a BOOLEAN as it is,
  NULL cast to one, and anything else a bind error naming the comparison or the
  `CAST(x AS BOOLEAN)` to write. Most of those sites used to take
  `implicitCast(_, BooleanType)`, so a number was TRUE where it was not 0 (NaN
  included), text was parsed on every row, and a DATE or TIMESTAMP went through
  `Casts`' fallback, its text compared with `"true"`, so `WHERE d` kept no rows;
  a join's single ON condition and IF's condition took no cast at all and died
  on their first row with a `ClassCastException` (`IF(NULL, 1, 2)` too, on the
  vector path, where `VecFuncs.iff` casts its condition's vector). A function
  declares what each argument must be beside its arity, in its
  `FunctionCatalog` entry (`Param.Number`, `Param.Integer` for a scale, a
  position, a length or a seed, `Param.Text`, `Param.Condition` for a truth
  value, and for the flow functions `Param.Branch` and `Param.Compared`, which
  `branches` and `unify` type), and `LogicalBuilder` checks each argument
  against it through `Analyzer.checkArgument`; the aggregates that add their
  values up check theirs in `bindAgg` and `bindAnalytic`, by the same entries.
  `Funcs.signature` replaced a `returnType` that matched on the argument count
  alone, so `SUM(s)`
  and the math functions over a date bound and threw `ClassCastException`
  inside the worker, `ABS` of a date fell through to `case _ => null` and
  answered NULL on every row, `ROUND(x, 1.5)` cut its scale with `intValue`,
  `SUBSTRING(s, 3000000000)` wrapped its position to a negative INT and answered
  the whole string, and `ROUND(x, 1, 2)` ignored its third argument. A NULL
  scale, position, length or seed answers NULL on both paths, where `ROUND`'s,
  `SUBSTRING`'s and `RAND`'s threw `NullPointerException`. `ROUND` and `TRUNC`
  are `Rounding.apply` on both paths, exact: a number is rounded as the decimal
  it is (a DOUBLE as the decimal it prints as), and NaN and the infinities are
  their own answer, where the old double arithmetic's `math.round` of the
  scaled value clamped to a long past 2^63 (`ROUND(1e10, 10)` was
  922337203.6854776) and read NaN as 0, and `math.pow(10, scale)` overflowed to
  an infinity or underflowed to 0 for a scale of 400 or -400.
- **The clock keywords are a `TimeKeyExpression`, spelled as written.**
  `current_date`, `CURRENT_DATE()` and DB2's `CURRENT DATE` arrive as three
  different strings, and `CURRENT_DATE ()`, with a space, arrives as a
  zero-argument `Function` instead. `UnsupportedClauses.clockKeyword` folds the
  spellings for the audit and the binder alike, and the binder sends the call
  form to the same place. That place is `LogicalBuilder.clockLiteral`, which
  builds the literal by the keyword's `FunctionCatalog` entry (kind `Clock`),
  not `Funcs`: `build` captures one instant per statement and both keywords
  bind to a `LitExpr` of it, which is what keeps them equal across rows, partitions and
  CTE references. A `Funcs` entry would read the clock per row and stamp a large
  result with many instants. The instant is truncated to microseconds, the unit
  a `TimestampVector` holds, so the literal also equals a stored copy of itself
  on the row path.
- **Parquet `MessageType` constructor takes `java.util.List[Type]`, but a
  `Vector[PrimitiveType].asJava` gives `java.util.List[PrimitiveType]`.**
  Scala won't unify because of Java type invariance. `ParquetSchema.toMessageType`
  maps `_.asInstanceOf[Type]` first.
- **No circular module deps.** `read/parquet` and `write/parquet` do not
  depend on each other, and `job/` depends on both. Each holds its own half of
  the type mapping on purpose: `ParquetSchema` is what transformer writes, and
  `ParquetColumns` reads whatever the file says, which for a file another tool
  wrote is often something `ParquetSchema` would never produce (see "A
  parquet scan reads each file's columns as that file stores them" below).
- **`CsvWriter`'s encoders must be initialized before the header is written.**
  Class-body order matters: `checker` and `out` sit above the
  `if (options.header)` block, whose `formatField` calls use both.
- **Output paths are directories, not files.** Anything Spark/Hive-y you might
  expect (`output/foo.csv`) is now a directory of `part-NNNNN.csv` files; older
  examples that wrote a single named file have been renamed. Path-based format
  detection still looks for `.csv` / `.parquet` substrings, so an ext-less
  directory path (e.g. `output/totals`) needs `format = Some("parquet")` or
  the default (CSV) wins. `DirectoryJobLoader` sets `format` explicitly to keep
  the per-table dir name clean (`output/<view>/...` rather than `output/<view>.csv/...`).
  The tasks after a task read exactly the part files its run wrote, by name,
  and a directory holding part files no `_run.json` names is refused before
  a write: such files used to join the output, so a stray `part-00007.csv`
  added its row to a downstream count (plans/robustness/29).
- **A failed run left part files and no record, and its rerun refused them.**
  Each part was renamed into place the moment its own partition ended, a
  failure elsewhere deleted only temp files, a validation that threw or a
  final record that could not be written (swallowed, so the task said
  `Succeeded`) came after every part was in place, and `clearIfMarked`
  deleted the record before the files. So a later partition overflowing, a
  validation failing to run, a full disk or a kill left `part-*` files that no
  `_run.json` names, which the next run refused as someone else's until a
  person deleted them, and a reader outside the job read the partial table.
  A run now marks the directory `Running` first, stages every part and
  renames them together, writes the final record last and fails the task when
  it cannot, and clears a failed run's files under its record
  (`OutputDirectory`, architecture.md §3a; plans/testing/06). The GUI's Persist
  had its own copy of the old steps and wrote over stray parts, naming them
  all in its record; it goes through the same protocol now. The fault
  matrices then found the order a skipped task (or one failing before it
  wrote) used, its record first and the earlier parts deleted after, leaving
  a `Skipped` or `Failed` record beside parts when the clear stopped part
  way; such a run marks the directory `Running` first now, as decision 1
  says of any run that deletes a file there.
- **A kill as a run creates a task's directory leaves it with no record.** A
  run creates a fresh output directory as it writes the first record there
  (`TaskRunRecord.write`: the directory, then `_run.json.tmp`, then the
  rename); a halt in between, in another thread than the one a fault halted,
  leaves the directory empty or holding only `_run.json.tmp`. That holds
  nothing a reader takes for output and nothing the next run refuses (no
  part file), and its mark clears the temp file; closing the window would
  need the directory and its record created in one rename. The crash
  campaign found it, and its directory invariant allows exactly that.
- **Two runs writing one output directory at once are unsupported.** A
  `Running` record from a live run in another process looks the same as one a
  killed run left, so a second run started meanwhile clears the first's
  files. Schedule one run per output directory at a time.
- **An outside reader of an output directory checks its `_run.json`.** No part
  file appears before the run commits, and staged parts and records start with
  `.` or `_`, which Spark, DuckDB and the engine's own `PathGlob` skip; but a
  crash during the commit's renames leaves some parts under a `Running`
  record. Read a directory when its record says `Succeeded` or
  `ValidationFailed`, and then the files it names.
- **A build from before `Running` reads that record as no record.** Its
  `TaskRunRecord.read` returns None for a status it does not know, as for any
  record it cannot read, so it shows the task as not run. `isMarked` asks only
  whether `_run.json` exists, so its next run still clears the directory
  rather than refusing it.
- **Hadoop-common pre-3.4.3 breaks on JDK 24+.** `UserGroupInformation.getCurrentUser()`
  in 3.3.x/3.4.0/.1/.2 calls `Subject.getSubject(AccessControlContext)`, which
  throws `UnsupportedOperationException` once JEP 486 (Security Manager
  permanently disabled) lands — default in JDK 24+, hard-fails in JDK 25.
  3.4.3 switches to `SubjectUtil.current()` via HADOOP-18583. Any use of
  Hadoop's file systems goes through UGI (`FileSystem.get` makes every file
  system on the classpath, and `ViewFileSystem`'s constructor logs the user
  in), so a reader on one would blow up on older Hadoop + new JDKs. Parquet
  reads go through `java.nio` (`LocalParquetFile`) and writes through
  `LocalOutputFile`, so neither makes one today; if one comes back and you
  need to pin Hadoop lower than 3.4.3, hold the runtime to JDK 23.
- **Welford's variance moves with row order, so integers sum exactly.**
  `VAR` and `STDDEV` kept a running mean and sum of squared deviations in
  doubles, whose last bit depends on the order rows arrive in: a forced join
  order fed a `UNION`'s `VAR_SAMP` of integers its rows in another order, the
  two arms' answers came out a bit apart, and DISTINCT kept both rows
  (`forced_plan_fuzz_campaign` seed 601791). `MomentState` now keeps an
  integer argument's sum and sum of squares exactly (a 128-bit sum and a
  192-bit sum of squares, in longs) and a decimal's in `BigDecimal`, and
  divides once at the end, so no plan, shard, spill or order changes the
  answer, which is the double nearest the exact one. A `FLOAT` or `DOUBLE`
  argument keeps Welford's update, as every engine does.
- **A Hadoop file system costs a query 0.12 s, and parquet-mr reads a
  footer it is given only through one.** `FileSystem.get` makes every file
  system on the classpath (`ViewFileSystem`'s constructor logs the user in
  through JAAS and Kerberos's classes), and Hadoop's `Configuration` loads an
  XML parser in its static initializer: 1,270 classes before a query's first
  footer. `ParquetReader` reads a file through `java.nio`
  (`LocalParquetFile`) and parquet-mr's plain read options, and a partition's
  reader decodes the footer again, filtered to its own row groups
  (`openGroups`), since the only constructor that takes a footer takes a
  Hadoop `Path`. parquet-mr's range filter places a group by the middle of
  its bytes, from its first column chunk's offset, which takes a dictionary
  page offset of 0 as the group's start; so the reader is checked to hold
  just the partition's groups, and a file that fails the check is opened
  whole and its first groups skipped. A partition opens its file only at
  the first group its statistics do not rule out; opened eagerly, the
  polymarket job's 360 ruled-out orderbook partitions each decoded a 495 KB
  footer, 1.5 s of CPU on a 21-file scan. Only a codec other than SNAPPY and
  ZSTD still makes a Hadoop `Configuration`.
- **Hadoop's `LocalFileSystem` writes hidden `.crc` sidecars** alongside any
  Parquet temp file; the atomic rename leaves them stranded inside the output
  directory. A task's own re-read names its part files and never sees them;
  `PathGlob.expand`, which an input reading such a directory goes through,
  skips dotfiles and `_`-prefixed files so those reads ignore them too (and
  macOS `.DS_Store`, and the `_run.json` records + per-task
  `_validation-<slug>.csv` failure samples we stamp per task — see
  [architecture.md §4](architecture.md#4-run-records-and-historical-run-discovery)).
- **JavaFX 21+ ships classes only in platform-classifier jars.** The bare
  `org.openjfx:javafx-{base,controls,graphics}` artifacts are metadata-only —
  depending on them alone gives "not found: type Stage" at compile time. The
  `gui/` BUILD lists the `mac-aarch64` classifier jars and not the bare ones,
  which hold no class, so the unused-dependency checker refuses them. Add
  other platforms (`win`, Linux) the same way when building
  cross-platform binaries. The product jar (`//:transformer`) lists the
  `mac-aarch64` and `win` classifiers, so `transformer gui` runs on Apple
  Silicon macOS and Windows only. On Linux and Intel macOS the GUI fails to
  start, but `transformer run` (which never touches JavaFX) works.
- **A jar's main class must not be a JavaFX `Application`.** When the class
  `java -jar` starts extends `javafx.application.Application`, the launcher
  insists on JavaFX being on the module path and stops with "JavaFX runtime
  components are missing", though every JavaFX class is in the jar. So each
  jar starts a plain object that calls `Application.launch`:
  `TransformerMain` for `//:transformer`, `ViewerMain` for
  `//:transformer_viewer`, `GuiAppLauncher` for `//examples/gui_app`.
- **The data viewer names a table `<dataset>__<table>` because the catalog is
  flat.** The binder refuses a qualified name (`FROM other.t` is "A qualified
  table name" in `UnsupportedClauses`), and a quoted `"a.b"` would read as a
  dataset and a table where it is one name. `QueryCatalog.catalogFor` turns
  `jaffle_shop.customers` into an error naming `jaffle_shop__customers` before
  the engine sees it. Schema-qualified names would be an engine change, in
  the binder and in its audit.
- **The viewer draws lineage only from records that carry it.** A `job.json`
  written before runs recorded `inputs`, `readsInputs` and `readsTasks` opens
  with its tables and no edges, so a table's Lineage view is the table alone;
  the view, its Details and its box say the lineage was not recorded
  (`LineageCanvas.notRecorded`), since a lone card reads as a table with no
  upstreams. Before then `runFile` was
  as relative as the run's `--output`, so `RunFolder.locateRunFile` looks for a
  relative one under the run's directory and each directory above it. A
  folder moved since its runs keeps its records' old absolute paths: the
  viewer finds each table under the run's directory now, and matches inputs
  against the paths as recorded, so lineage survives the move. A path through
  a symbolic link (`/tmp` is `/private/tmp` on macOS) matches the path it
  leads to.
- **JavaFX fires a scene accelerator only for a key no node consumed.**
  `KeyboardShortcutsHandler` runs accelerators in the bubbling phase, after
  the focused node. So the SQL editor's vim mode, which consumes every key it
  reads, keeps them from the window: Esc never presses a dialog's Cancel while
  an editable editor has focus (by design), and on Windows, where Ctrl is the
  shortcut key, Ctrl+R in an editor is vim's redo rather than Run. On macOS
  vim reads Ctrl and the window keeps Cmd. A key the editor should leave to
  the window is `Pressed.PassThrough` in `VimKeyEvents`.
- **CSS names one font family, with no fallback list.** A family that is not
  installed falls back to the default UI font, so `-fx-font-family:
  "JetBrains Mono"` in a stylesheet sets code in a proportional font on a
  machine without it. `Theme.monoFamily` picks the first installed family of a
  preferred list, and `Theme.style` adds a generated stylesheet naming it.
- **A stylesheet added to the main scene does not reach a dialog.** Each
  `Dialog` and `Alert` has a scene of its own. The theme reaches them as the
  user-agent stylesheet, but `transformer.css` (the editor's colours, the
  chips, the cards) only through `Theme.style(dialog)`.
- **AtlantaFX is pinned at 2.0.1.** 2.1.0 declares `javafx-controls` 23, and
  rules_jvm_external's resolution takes the highest version, which would lift
  the whole GUI off JavaFX 21.0.1; 3.0.0 is Java 25 bytecode. Check
  `bazel query 'deps(@maven//:io_github_mkpaz_atlantafx_base)' --output build`
  for the JavaFX version before moving it.
- **RichTextFX's line highlighter can stay drawn after it is turned off.** A
  `CodeArea` made editable and then read-only kept a highlighted band on a
  line, so the editor marks the current line in the gutter instead.
- **An `HBox` too narrow for its children cuts a button's label to an
  ellipsis.** It takes the shortfall from every child in equal shares, down to
  each one's minimum width, and a `Button`'s minimum is its ellipsis; `hgrow`
  only shares out extra space. A `FlowPane` prefers at least its
  `prefWrapLength` (400px) however few children it holds, so the "Inspect
  validations" button beside the validation chips showed "Inspect v...". A
  button whose label must stay whole gets `setMinWidth(Region.USE_PREF_SIZE)`
  (as `ControlsPanel`'s do) and a row where nothing wide competes with it.
- **A button's text loses its first underscore.** `Button`, `MenuButton`,
  `CheckBox` and the other `ButtonBase` controls read `_` as the mark before a
  mnemonic key and drop it, so a column named `count_lifetime_orders` showed
  as `countlifetime_orders` in the chart's Y menu. Text that is data (a column
  or table name) goes into such a control with `setMnemonicParsing(false)`; a
  `Label`, a `ComboBox`'s cells and a canvas show it as it is.
- **A snapshot of a canvas scaled up is blurred.** A `Canvas` is a bitmap the
  size of its node, so `snapshot` with a scale transform enlarges the pixels.
  `ChartCanvas.image` paints the chart again into a canvas twice the size,
  under `gc.scale(2, 2)`, and snapshots that for Save PNG…. A canvas's
  `GraphicsContext` also keeps what the last paint set (text alignment,
  baseline, line width, caps), so each `ChartCanvas` paint sets them back
  before it starts.
- **A scene on Monocle, JavaFX's headless platform, needs what a screen
  gives for free.** The scene smoke tests ([testing.md](testing.md#the-scene-smoke-tests))
  met four things. Its default screen, 1280x800, is smaller than the job
  GUI's window and fails its repaints, so the targets pass
  `-Dheadless.geometry=1920x1200-32`. A button whose action opens a modal
  dialog (`showAndWait`, as Persist results… does) returns only once the
  dialog closes, so a test fires it without waiting (`Fx.later`) and then
  waits for the new window. The vim editor reads a printable key from its
  `KEY_TYPED` event and every other key from `KEY_PRESSED`, so a test sends a
  key as a keyboard does, pressed and then typed. And Java's preferences, where
  the editor's vim setting and the viewer's last folder live, are the user's
  unless the JVM is given others: `FileSystemPreferencesFactory`, the usual
  way to put them in a directory, throws `UnsatisfiedLinkError` on macOS,
  whose JDK has none of its native methods, so `Fx.start` installs an
  in-memory factory (`MemoryPreferences`) through
  `java.util.prefs.PreferencesFactory` before anything reads them. That error
  is a `LinkageError`, which `NonFatal` does not match: a task on the FX
  thread that caught only `NonFatal` lost it and left the test waiting out its
  bound, so `Fx.onFx` hands back whatever its task threw.
- **Bazel prints a compiler warning only when its target compiles.** A cached
  target prints nothing, so a warning that does not fail the build is seen
  once, by whoever changed the file, if they look. That is why every warning
  is an error here ([conventions.md](conventions.md)); the ones the toolchain
  leaves off print with `--extra_toolchains=//:scala_toolchain_all_warnings`,
  which changes every compile action and so recompiles every target.
- **A `-Wconf:src=` filter matches a source's real path.** scalac reads the
  canonical path, which resolves Bazel's sandbox and execroot symlinks to the
  file in the workspace (or under the output base's `external/` for another
  repository's source), and with no `-rootdir` the regex need only match a
  suffix that starts at a path segment. So `src/test/scala/.*` matches every
  test source wherever the checkout lives, and `execroot/_main/src/.*`
  matches nothing (Bazel 7.4.1, rules_scala 7.0.0).
- **The root module's Scala toolchain compiles rules_scala's sources too.**
  `register_toolchains("//:scala_toolchain")` in MODULE.bazel is tried before
  the toolchains rules_scala registers, so ours wins resolution, and
  rules_scala's own Scala targets (the JUnit runner's test discovery, the
  dependency analyzer) compile with it: its Stream and JavaConverters
  deprecations would fail the build, hence the toolchain's
  `-Wconf:src=external/rules_scala[^/]*/.*:s`.
  `bazel cquery <target> --toolchain_resolution_debug='@@rules_scala~//scala:toolchain_type'`
  shows the choice (`Selected //:scala_toolchain_impl`); if rules_scala's
  default won, the options would do nothing and nothing would fail.
- **An interface jar makes a body-only change cheap to build, not to test.**
  rules_scala compiles each Scala library to a jar and an interface jar
  (`plan-ijar.jar`), and dependents compile against the interface. A change
  inside a method body, such as a mutant (testing.md, "Mutation testing"),
  recompiles its own library alone; every dependent's compile action is a
  cache hit. But each test target holds the full jar in its runfiles, so every
  test that depends on the library runs again. A changed constant (`final val
  X = 1`) is in the interface and recompiles the dependents too.
- **Bazel's action cache holds one result per output, not per input.** After
  a build of a changed file, the cache entry for its library's jar is the
  changed one's, so putting the file back recompiles the library: the
  unmutated jar is gone. A disk cache (`--disk_cache`) is keyed by the
  action's inputs and gives the old outputs back, which is why the mutation
  runner keeps one: each kill reruns its target on the unmutated file, and the
  next mutant may be in another library.
- **JUnit prints its total time in the JVM's locale.** Under tr-TR,
  `job:locale_independence_test`'s log ends `Time: 0,688`, which a parser
  reading `,` as a thousands separator takes for 688 seconds. Read a test's
  duration from its `test.xml` or Bazel's build event protocol
  (`testAttemptDurationMillis`), as the mutation runner does.
- **A mutated loop condition can hang a test.** `while (!done)` with its `!`
  dropped never runs its body, and a reader that returns an empty row instead
  of the end of its input loops forever. Each stage of a mutation campaign
  runs under `--test_timeout`, three times its slowest target's baseline (at
  least 60 s), and such a mutant's outcome is `timeout`.
- **A constant pool does not say which method calls.** A class file's pool
  lists every class, field and method the class refers to, and holds no code:
  a reference is placed in a method only by decoding the method's Code
  attribute an instruction at a time (`bytecode/ClassFile.scala`), and a raw
  `<` between two doubles is a `dcmpg` instruction there, no reference at all.
  A rule read off the pool alone could only allow a whole class, and could not
  see the comparison.
- **A lambda's body is a method of its own.** scalac compiles a function
  literal in method `m` to a static method `$anonfun$m$1` (with a boxing
  adapter, `$anonfun$m$1$adapted`), and `m` holds only an `invokedynamic`
  whose bootstrap arguments are a handle on it. A local def `go` in `m`
  compiles to `go$1`, a default argument to `m$default$1`, a specialized copy
  to `m$mcD$sp`, and a constructor's default argument, in the companion, to
  `$lessinit$greater$default$1`. A bytecode rule's allowlist entry names `m`
  and covers each of them; a lambda in a `val`'s initializer is
  `$anonfun$<val>$1`.
- **A string `match` calls `hashCode`.** Scala 2.13 compiles
  `s match { case "a" => ...; case "b" => ... }` to a `lookupswitch` on
  `s.hashCode`, then `equals` against each case. So a scan for hash calls finds
  every string match and every case class's synthesized `hashCode`: when
  plans/testing/18 measured it, 53 of the 59 classes of `core`, `sql`, `read`
  and `write` that called a hash function did so only that way. That is why no
  bytecode rule holds "every key hash goes through `KeyHash`";
  `--config=hashzero` holds it by behaviour.
- **`java -jar` ignores a `scala_binary`'s `jvm_flags`.** `//:transformer`
  sets `-XX:MaxRAMPercentage=75.0`, but that only applies to the
  `bazel-bin/transformer` wrapper script. Users running
  `transformer_deploy.jar` get the JVM default heap (often 25% of RAM) unless
  they pass `-Xmx`. README and `site/setup.html` say so.
- **Airflow renders `{{ ... }}` in a `bash_command` before transformer sees
  it.** An `--output` path holding transformer's `{{ today }}` arrives with
  Airflow's value instead (or empty, since Airflow has no `today`). Use
  Airflow's own `{{ ds_nodash }}` in the command line. Templates inside the
  job directory (`config.json`, `main.sql`, `output.json`) are never seen by
  Airflow, so they are unaffected.
- **`TaskDag` / `TaskDagNode` are public** despite living next to runner
  internals — the GUI needs them to render structure without re-implementing
  the analyzer. Don't accidentally narrow visibility when refactoring.
- **Parquet write parallelism is heap-bounded, not `cores`-bounded.**
  Each in-flight `ParquetWriter` pins a 32MB row-group buffer plus per-column
  dictionary pages (≈1MB × column count). `defaultWriteParallelism = min(cores,
  maxHeap / 256MB)` — on a 2GB heap that's 8; on a 12GB heap (the GUI default
  via `-XX:MaxRAMPercentage=75.0` on a 16GB box) it's `min(cores, 48)`.
  Override per-task via `options("parquet_write_parallelism")` and
  `options("parquet_row_group_size")` if the schema is narrow enough that you
  can push harder.
- **Default parquet write compression is `snappy`** (matches Spark / pyarrow
  / DuckDB). The intuition "snappy is just CPU overhead, intermediate parquet
  on SSD is fine uncompressed" is wrong for high-cardinality string columns:
  dictionary encoding (always on) makes the dictionary pages dominate the
  on-disk bytes, and snappy compresses those 30-50% — net write time goes
  DOWN under snappy on snapshots-shaped data (`market_id`-style 66-char hex
  strings repeated millions of times). Benchmark from one ~5M-row write:
  uncompressed 9.1s/86MB vs snappy 7.3s/54MB. For genuinely narrow-numeric
  tables (orderbook prices + timestamps) override per-table via
  `output.json`'s `options.compression = "uncompressed"`; the legacy alias
  `NONE` is accepted for symmetry with Spark.
- **Parquet decode is vectorized**, not row-at-a-time, and not parquet-mr's.
  parquet-mr reads a row group's pages; `ColumnChunkReader` decodes them in
  bulk straight into `ColumnarBatch` vectors — no `ColumnReader`, no
  `Group`/`SimpleGroup` allocations, no `Integer`/`Long` boxing per cell. To
  read a new kind of column, add a `ParquetColumns.Decoding` case, the
  annotation that selects it in `ParquetColumns.decoding`, and its case in
  `ColumnChunkReader.decodeValues` (which reads the page's values as their
  physical type and converts them); to write a new `DataType`, extend
  `ParquetSchema.toMessageType` and `RowGroupEncoder.writeColumn`. The decode match
  is over a sealed type, so a missing case is a compiler warning; a missing
  write case is a runtime `UnsupportedOperationException`. A new value
  encoding needs nothing to read correctly (an encoding the decoder does not
  know goes through parquet-mr's `ValuesReader` for it, a value at a time),
  only to read fast: a `Values` of its own in `ColumnChunkReader`.
- **A parquet scan reads each file's columns as that file stores them.**
  `ParquetPartitionIterator` asks parquet-mr for the view's columns with
  `setRequestedSchema`, and parquet-mr decodes each column chunk as whatever
  type the request names, not as the file stores it. The request used to be
  rebuilt from the view's engine types with the writer's mapping
  (`ParquetSchema.toMessageType`), so a projected scan — any query that reads
  some of a file's columns — decoded an `INT96` timestamp as `INT64` (dates
  thousands of years off) and threw on any `FIXED_LEN_BYTE_ARRAY` column it
  requested as `BINARY`, while scans of the whole file, which skipped the
  request, were fine. And with no request at all, a whole-file scan decoded
  columns by position, so a glob whose second file put two `INT32` columns in
  the other order swapped their values silently. Every file written by
  transformer's own writer hid both: they store exactly what the mapping
  says, in the first file's order. `ParquetColumns.resolve` now builds the
  request from the file's own column types, matched to the view's by name,
  and `parquet_external_format_test` pins each case against files parquet-mr
  wrote.
- **A self-consistent round-trip cannot catch a wrong reading of an external
  format.** The parquet reader never read a `TIMESTAMP`'s unit: every `INT64`
  timestamp went straight into a `TimestampVector`, which holds microseconds,
  so a `MILLIS` file (Spark writes one under
  `spark.sql.parquet.outputTimestampType=TIMESTAMP_MILLIS`) read 1000x too
  small, `2024-03-15` landing in January 1970, and a `NANOS` file (recent
  pyarrow) 1000x too large. `parquet_roundtrip_test` passed throughout, because `ParquetWriter`
  writes `MICROS`: a writer and reader that share an assumption agree with
  each other however wrong it is. So a reader of a format someone else
  writes needs fixtures someone else wrote; `read/parquet:external_parquet`
  writes them with parquet-mr itself. The unit now travels with the column
  (`ParquetColumns.Decoding.Timestamps`, decided per file, since one glob can
  mix units). `NANOS` truncates with `Math.floorDiv`, not `/`: the two differ
  before 1970, and only `floorDiv` agrees with how every other path into the
  engine drops sub-microsecond digits (`Instant.truncatedTo` for CAST and
  literals, `getNano / 1000` for CSV and `TimestampVector.setBoxed`), and
  with the `INT96` decoder.

  Plan 06 made the same rule a property in both directions. `fuzz/parquet_fuzz_test`
  writes every file with parquet-mr and, before consulting our reader, asks
  parquet-mr to read each one back: a generator's reading of the spec that our
  reader shared would agree with the reader and still disagree with parquet-mr's
  stringifier. `fuzz/csv_fuzz_test` writes CSV text itself, from fields it knows,
  rather than taking the text from `CsvWriter`.

  Decimals had no mapping at all. A parquet `DECIMAL` fell through to its
  physical type, so `123.45` stored as `INT32` read as the `INT` `12345`, and
  one stored as `FIXED_LEN_BYTE_ARRAY` or `BINARY` as raw two's-complement
  bytes; and `ParquetWriter` could not write a `DecimalType`, so no operator
  could spill a `DECIMAL` column (sort, aggregate key, DISTINCT, grace-hash
  join and window spill all threw). `ParquetColumns` now reads all four
  layouts as `DECIMAL(p,s)`, and `ParquetWriter` writes the spec's layout by
  precision. A decimal that spills reads back at its column's declared scale,
  like a GROUP BY key.
- **Every parquet annotation is decided; none falls through to its physical
  type.** The reader used to map a few annotations and read everything else
  as its physical type, so the annotation that says what the bits mean was
  dropped: an unsigned `INT32` or `INT64` read as signed, so its upper half
  came back negative; `JSON` text read as `BINARY`; a `TIME` as a bare `INT`
  or `BIGINT`; `FLOAT16` and `INTERVAL` as raw bytes; and a `REPEATED` column
  (a list per row) as one value per row, misaligning its rows.
  `ParquetColumns.decoding` now lists every pairing it reads and fails,
  naming the column, on anything else. An unsigned `INT32` widens to `BIGINT`
  and an unsigned `INT64` to `DECIMAL(20,0)`, Spark's mapping, since both hold
  every value exactly; `JSON` and `ENUM` read as `STRING`; `FLOAT16` widens to
  `FLOAT` (`Float.float16ToFloat`, exact). `BSON` and `UUID` stay `BINARY` by
  decision: a BSON document is binary, not text, so reading it as UTF-8 would
  mangle it. `TIME`, `INTERVAL` and `REPEATED` columns have no engine type and
  make the file unreadable, even to a query that does not name them, because
  the view's schema is the file's. Where a decode changes the stored value,
  the column's row-group statistics bound the stored bits rather than the
  engine's values, so `ParquetFilterTranslator` pushes no comparison on it
  (`Decoding.pushesComparisons` is false; see the next item for the other way
  it can be false). Without that rule the
  widened columns would push a `Long` bound against `INT32` statistics, and
  stay correct only because parquet-mr throws a `ClassCastException`
  comparing the two, which the iterator's stats check swallows.
- **A parquet file orders its statistics in its own way, which is not always
  the engine's.** parquet-mr judges a pushed comparison against a column's
  minimum and maximum in the column's order, and two orders differed from the
  engine's (both found by `fuzz/parquet_fuzz_test`, both wrong answers):
  - A string column is ordered by its UTF-8 bytes, which is code point order,
    and the engine orders strings by UTF-16 code unit (`String.compareTo`). They
    disagree only where a character from U+E000 to U+FFFF meets one past
    U+FFFF, which UTF-16 stores as a surrogate pair below U+E000: an emoji sorts
    below U+FFFD for the engine and above it in the file, so `s < '\uFFFD'`
    skipped the row group holding the emoji. A range now pushes only against a
    literal with every character below U+D800, which decides each comparison
    at a character on which both orders agree (`ParquetFilterTranslator.ordersAlike`);
    equality and IN push on any literal, since a group holding the literal has
    it between its bounds in either order.
  - An unsigned 8- or 16-bit integer reads as the `INT` it is, but its file
    orders it unsigned, so parquet-mr reads a negative bound as a huge one, and
    `u8 > '-1'` skipped every group (the binder reads the quoted `'-1'` as the
    INT -1; a bare `-1` is a negation, which is not pushed). Its decoding
    (`UnsignedNarrowInts`) pushes no comparison.
  - A float column's bounds may leave `NaN` out. The format says a writer
    should, Arrow does (pyarrow's `floats.parquet` has a maximum of
    `Infinity` beside a `NaN`), and parquet-mr does not: it keeps `NaN` as
    the maximum, and its reader then sets the bounds aside. The engine orders
    `NaN` above every number, so a pushed `d > x`, judged by the maximum, skipped
    a group of Arrow's whose `NaN` it holds for (finding 1 of
    [plans/testing/22](../plans/testing/22-pushdown-soundness.md)). A float
    column pushes only `<`, `<=` and `=` now
    (`ParquetFilterTranslator.floatComparisonPushes`). The floats were probed
    when the string order was found, against parquet-mr's files alone, whose
    bounds a `NaN` never lies outside.
- **Predicate pushdown into parquet is best-effort partial.** The translator
  in `ParquetFilterTranslator` handles `c <op> lit` and its swapped form,
  `c IS NULL` / `c IS NOT NULL`, `c IN (lit, lit, …)` / `c NOT IN (…)` over
  homogeneous literal lists, `c BETWEEN lo AND hi` (because LogicalBuilder
  already lowers it to `c >= lo AND c <= hi`), `c LIKE 'prefix%'` as the
  range of strings that start with its prefix, and `NOT`/`AND`/`OR` over
  those, a `NOT` taken inward by the translator itself. `IN` with a NULL literal in the list bails out — SQL three-valued
  logic on NULL-in-list interacts with row-group skipping in a way the
  current translator can't safely approximate; let the residual FilterExec
  handle it. Computed expressions (`a - b > 0`), two-column predicates
  (`a > b`), a `LIKE` with no literal prefix, `NOT LIKE` and `NOT` of a
  `LIKE`, decimal columns, `IN` with non-literal items, `>`, `>=`
  and `<>` on a float column, and a float comparison with a zero or `NaN`
  literal (a file orders `-0.0` below `0.0`, which the engine calls equal, and
  may leave `NaN` out of its statistics: the float rule above) are
  also dropped from the AND-chain, and so is any comparison on a timestamp
  column, whatever the literal (an `Instant` from `CURRENT_TIMESTAMP` or a
  count): a parquet TIMESTAMP's statistics are in the unit its file stores,
  which varies by file, and a legacy INT96 is no INT64 at all, so a skip
  decided in microseconds could over-prune. `ts IS NULL` still pushes, since
  null counts have no unit. For the same reason no comparison pushes on a
  column some file stores as other bits than the engine reads it as (an
  unsigned `INT32` read as `BIGINT`, a `FLOAT16` read as `FLOAT`):
  `ParquetReader` passes the translator the columns every file stores as
  their engine values. Nothing at all pushes on a column whose name holds a
  dot, `IS NULL` included: parquet-mr reads the name as a path into a nested
  column (`ParquetFilterTranslator.reachable`, below). A date literal arrives as a `LocalDate`
  (`CURRENT_DATE`, `DATE '...'`, `{d '...'}`, or a string literal compared with a
  date, all read at bind time) and is pushed as INT32 epoch days, which every
  parquet DATE is. A string literal beside a number is read as that number at
  bind time too, so `i = '9'` pushes exactly as `i = 9` does, and since
  plans/testing/22 so does any constant the binder makes (a CAST of a
  literal, a negation), beside a column or a column it widened without
  changing a value. The `FilterExec`
  always stays above the scan to catch per-row precision — stats can prove a
  row group doesn't match but can't prove it does. Don't add a "predicate is
  fully pushed, skip the FilterExec" optimization without proving the
  translator handles every conjunct shape; missing one means rows that don't
  match the SQL filter sneak through.
- **The planner may swap join build sides relative to how the SQL is
  written.** `PhysicalPlanner` consults `LogicalPlanCardinality.estimate`
  and the join kind to pick which side ends up as the build side of the
  resulting `HashJoinExec`. INNER joins with a left side significantly
  smaller than the right (`leftEst × 2 ≤ rightEst`) swap so the smaller
  side is built; RIGHT outer joins always swap (matched-build tracking
  preserves right-side rows); LEFT outer and FULL outer never swap.
  `HashJoinExec.buildRight` carries the decision; output schema and
  column order are always `left ++ right` regardless of swap. Downstream
  operators don't see the swap, but EXPLAIN-style debug code that peeks
  at a join's `buildRight` flag (test fixtures, future planner tracing)
  will notice that the build side is no longer 1:1 with how the user
  wrote `FROM a JOIN b`. See
  [architecture.md §8](architecture.md#8-hash-join-build-side-selection).
- **A broadcast join runs in its probe side's partitions** (plans/perf/13).
  A planned INNER, LEFT or RIGHT join under the broadcast threshold builds its
  build side once, in the pre-materialization pass that `SqlEngine.execute`
  runs, and streams each probe partition against it as that partition is
  pulled; it held its whole result, built and probed inside
  `SqlEngine.execute`, on one partition. What follows: a job table over such
  a join writes a part file per probe partition (18 for a polymarket
  orderbook day; `maxPartitions: 1` writes one), as a table over the scan
  would; an aggregate over it merges a partial per probe partition, so a
  `DOUBLE` `SUM` or `AVG` over a join can differ in its last digits from one
  computed in one partial; a probe-side failure surfaces where its partition
  is read (a writer task, an aggregate's partial, the CLI's printer), not in
  `SqlEngine.execute`, while a build-side failure still surfaces there; a
  `LIMIT` over a join stops after its rows, a full output batch of them, so
  a condition that fails on a later row is not reached (as join order can
  move it), while a residual condition is evaluated over a chunk of
  candidate pairs at once, so one failing on a candidate past the rows a
  `LIMIT` keeps can fail it; and a consumer that reads one stream (OFFSET
  without LIMIT, a validation's rows, a `COPY` of one file) probes mostly a
  partition at a time. A FULL join, which keeps the build rows no probe row
  matched, runs on one partition in waves, its
  rows in wave chunks and then the unmatched build rows, where they came in
  probe order. A RIGHT join still builds its left side whatever its size, so
  `ob RIGHT JOIN markets` builds the orderbook (EXPLAIN VERBOSE says "builds
  the left side"); building an outer join's smaller side is a follow-up.
- **Non-equi joins are refused over large known inputs.** When a join's
  ON clause has no equality conjunct, `HashJoinExec` runs as a
  degenerate hash (one bucket = whole build side) — correct nested-loop
  semantics but O(N*M). `PhysicalPlanner.enforceNestedLoopGuard` throws the
  `IllegalArgumentException` every refusal is (`A join without an equality
  between its two sides in ON is refused when both sides hold more than 5000
  rows (left=…, right=…); add one to the ON condition`) when both sides expose a
  `CatalogView.exactRowCount` and the smaller of the two exceeds 5000
  rows. It also refuses one over the output of another such join, directly
  or through joins on an equality, when the two would pair more than 25
  million rows, since a chain multiplies where each side alone looks small
  (a join's cardinality estimate is its larger side): three 300-row tables
  paired 27 million rows and ran a 1.2 GB heap out (plans/robustness/14). A
  join on an equality is sized by that estimate over its sides' bounds, so a
  pairing below it still counts (plans/testing/04). A single small side
  against a large one, a range join of buckets against a fact table, still
  runs. CSV-rooted joins
  (no exactRowCount) keep working because the guard refuses to refuse
  without evidence. If you hit this on a
  workload that genuinely needs the cartesian, either add a
  redundant-but-cheap equality conjunct (`ON 1 = 1` won't help — it has
  no side info) or restructure the predicate so the planner can extract
  one. There's deliberately no per-task escape hatch — the threshold is
  the contract. Below the bound a pairing costs time, not memory: it pairs
  a wave at a time (`HashJoinExec.executeInWaves`, which a FULL join on a key
  runs on too), holding the build side and one wave's pairs; it held every
  pair before its first batch, and 25 million wide ones filled a heap of a
  few GB (plans/testing/05).
- **Hadoop's local file system runs `chmod` in a process of its own for each
  file it creates**, since Hadoop's native library is never loaded here
  (`RawLocalFileSystem.setPermission` falls back to a shell): 2.5 ms a file,
  nearly all of what writing a spill file or a small part file cost.
  `ParquetWriter` writes through `java.nio` (parquet-mr's `LocalOutputFile`)
  instead, which writes no `.crc` sidecar either. Reading through Hadoop's
  `RawLocalFileSystem` is still cheap: it sets no permissions.
- **parquet-mr's `ParquetFileReader.open(file)` builds a fresh Hadoop
  `Configuration`** for its read options (`ParquetReadOptions.builder()`),
  which parses Hadoop's default resources: 2.2 ms an open, and a parquet
  view opens each file twice (its footer, then each partition). Open through
  `ParquetReader.open`, which builds the options from the configuration the
  file was opened with; build those per reader, not once, since the codec
  factory they hold is not safe to share. A new `Configuration()` costs the
  same, so the reader and the writer each copy one built once.
- **parquet-mr fails on a file it cannot read with whatever its code met
  first**, and none of it names the file: a logical type newer than it (a
  `GEOMETRY`, a `VARIANT`) is a `NullPointerException`, `Cannot invoke
  "org.apache.parquet.format.LogicalType$_Fields.ordinal()"`, because its
  generated Thrift union drops a member it does not know and its converter
  switches on the missing one; an enum value it does not know (the `ALP`
  encoding) or a corrupt schema is Thrift's `Required field 'type' was not
  present! Struct: ...`, the struct and its statistics bytes printed; an
  annotation on the wrong physical type is its own `UUID can only annotate
  FIXED_LEN_BYTE_ARRAY(16)`; a missing codec library is a
  `NoClassDefFoundError`, an `Error`, which `NonFatal` does not catch. So the
  reader wraps every call into the library (`ParquetReader.libraryFailure`
  decides what to wrap) and diagnoses a footer again itself
  (`ParquetFooter`), never matching parquet-mr's text: a library upgrade
  changes its words, and the tests read the reader's only. The generated
  Thrift classes cannot say what a newer writer wrote, so the diagnosis
  walks the footer's compact Thrift as plain values (`CompactThrift`), every
  length bounded by the bytes left. A row group that fails is pinned to its
  column by reading each chunk alone: parquet-mr reads a group's chunks
  together, and its error names none.
- **A native codec library costs a query 170 ms before its first page.**
  zstd-jni and snappy-java each copy their library out of the jar to a new
  temporary file the first time a JVM uses them, delete it as the JVM exits,
  and load it, and macOS checks a library it has not seen before it loads:
  0.17 s of every query over a `ZSTD` file (all of the polymarket dataset)
  and 0.18 s of the first `SNAPPY` page a run wrote. `PageCodecs` decodes
  `SNAPPY` in Java and `ZSTD` in Java until zstd-jni has loaded on a thread
  of its own; the writer compresses `SNAPPY` in Java
  (`RowGroupEncoder.SnappyPages`), so a page compresses to the same bytes on
  every run. aircompressor's `ZSTD` decodes slower than zstd-jni's (a top-n
  over three orderbook columns 0.6 s slower in Java alone), which is why a
  long scan still switches to the library. Which decoder takes a page
  depends on when the library finished loading, so a test chooses it a page
  at a time (`ParquetReader.zstdDecoder`): every ZSTD file `parquet_fuzz_test`
  draws reads alike in Java, by zstd-jni and by the two in turn, page by page
  (plans/testing/25, W3). Loading the library from a fixed
  copy kept between runs would skip the check after the first, but a fixed
  path in a shared temporary directory is one another user can plant a
  library at. An empty `SNAPPY` or `ZSTD` input decompressing to no bytes is
  no block or frame, which a data page v2 of no values holds and parquet-mr's
  codecs read as nothing; `PageCodecs` reads it so too.
- **parquet's `LZ4` is Hadoop's frame; `BROTLI` and `LZO` have no codec
  here.** parquet-mr decompresses `LZ4` through Hadoop's `Lz4Codec`, which
  calls `net.jpountz.lz4` (lz4-java), a dependency Hadoop leaves optional, so
  without it every `LZ4` file failed with a `NoClassDefFoundError`, an
  `Error`; and Hadoop's frame reader allocated each chunk at the length the
  frame gave before reading it. The reader decodes the frame itself
  (`PageCodecs.Lz4Hadoop`, every length checked against the bytes left,
  each chunk by aircompressor), so `read/parquet` no longer needs lz4-java;
  `read/parquet:external_parquet` keeps `at.yawk.lz4:lz4-java` (the
  coordinates `org.lz4:lz4-java` relocate there past 1.8.0) to write `LZ4`
  fixtures through parquet-mr. An `LZ4` file early parquet-cpp wrote as bare
  blocks fails as a page that does not decode (pyarrow falls back to bare
  blocks; parquet-testing's `non_hadoop_lz4_compressed.parquet`). `BROTLI` needs a
  codec class with a native library, and `LZO` one under the GPL, so neither
  ships: `ParquetReader.decompresses` asks parquet-mr for a decompressor once
  a codec, and a column in one it cannot make fails the view as it opens,
  naming the codec.
- **parquet-mr reads no page's CRC unless asked.** A page header may carry
  a CRC32 of its bytes (parquet-mr writes one on every page, Arrow none by
  default), and `parquet.page.verify-checksum.enabled` is off by default, in
  pyarrow too, so a page whose bytes rotted decoded to whatever they now
  said: parquet-testing's `datapage_v1-corrupt-checksum.parquet` read as
  data. `ParquetReader.open` asks for the check (`usePageChecksumVerification`),
  which parquet-mr makes as it reads a row group's page headers, so a
  mismatch fails `readNextRowGroup`, and the refusal finds its column by
  reading each alone, with the check and then without: one that reads
  without it is the column whose page does not match. CRC32 is an intrinsic,
  far cheaper than the decompression beside it; on the polymarket job,
  whose inputs carry none but whose task outputs, read back by the tasks
  after them, do, it was within the run-to-run spread (plans/testing/13,
  decision 2).
- **A footer's sizes are a writer's claim, never a reason to skip rows.**
  `ParquetReader.packRowGroups` packs a file's row groups into partitions by
  their bytes. It packed by `total_byte_size` alone and emitted a partition
  only when its bytes were above 0, so a file whose writer left the field 0
  (parquet-testing's `nation.dict-malformed.parquet`, 25 rows) read as empty,
  its `COUNT(*)` 0, and a zero-byte group after a full partition was dropped
  the same way, silently. A group now counts as the larger of
  `total_byte_size` and its column chunks' compressed bytes, and one byte at
  least, and the last partition closes whenever it holds a group, so every
  group lands in exactly one partition and `exactRowCount` is the footer's
  row count (`parquet_external_format_test`,
  `aRowGroupIsReadWhateverBytesItsFooterGivesIt`, edits a footer with
  `ExternalParquet.rewriteFooter`).
- **Spill files use positional column names, never the logical schema's.**
  Every spill-capable breaker (`HashJoinExec`, `HashAggregateExec`, `SortExec`,
  `DistinctExec`, `WindowExec`) writes its working set to temp parquet and reads
  it back by column INDEX. Parquet addresses columns by name-path, so a spilled
  schema with two equal field names — a join output like `[k, v, k, v]`, or
  name-colliding GROUP BY keys (`GROUP BY t0.k, t1.k` → `[k, k, ...]`) — used to
  write a file the reader couldn't disambiguate: the second column's pages came
  back null and `ParquetPartitionIterator.loadNextGroup` NPE'd dereferencing a
  null `DataPage`. This crashed on the repro below (`spill_threshold_bytes = 1`)
  and was the bug the metamorphic fuzzer gated around:

  ```
  a(k,v) = {(1,1)},  b(k,v) = {(1,9)}
  SELECT t2.v FROM a t0 JOIN b t1 ON t0.k = t1.k JOIN b t2 ON t1.k = t2.k
  ```

  Fixed by writing spill files through `Spill.positionalSchema` (`_c0`, `_c1`,
  ...); `AggSpiller.spillSchema` renames the group-key columns to `_k0`, `_k1`,
  ... too. **If you add a spill write site, wrap its schema the same way** — the
  read paths are all index-only, so names carry nothing and duplicates break the
  round-trip. This is spill-only: real (non-spill) `ParquetWriter` output keeps
  its real column names. Regression coverage is a duplicate-named spill case in
  each operator's `*SpillTest`, the end-to-end repro in `SqlEngineTest`, and the
  metamorphic + sharded fuzzers, which now run the spill mode on join queries
  (`MetaModeDifferential` no longer skips `hasAnyJoin`).

  **A NULL-typed column has no parquet type either, and used to fail every
  spill — fixed.** An untyped `NULL` is NULL-typed, and so is an aggregate over
  one (`SUM(NULL)`, `MIN(NULL)`), and `ParquetSchema` has no mapping for the
  type, so a sort over `SUM(NULL)`, a `GROUP BY` or `DISTINCT` with a NULL key,
  and a grace-hash join or `UNION` carrying a NULL column all threw `Writing null
  to Parquet not supported in v1` under spill while the same query ran without
  it. Every spill schema now goes through `Spill.storedType`, which stores a
  NULL-typed column as a BOOLEAN with no values: the writer skips a NULL cell
  whatever the column's type, and every read path rebuilds rows cell by cell into
  the operator's own schema. `positionalSchema` applies it, so a new write site
  that wraps its schema as above is covered. The six-type fuzz corpora never
  wrote an untyped `NULL` (each typed NULL was a `CAST`), so the defect was
  unreachable to them; it is the only NULL a BINARY has, since nothing casts to
  one, and the only one the generators write for a DECIMAL (a query may write
  `CAST(NULL AS DECIMAL(p,s))` since plans/testing/10), and widening the mode-differential
  corpus to every type
  ([plan 04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)) found it
  at seed 1796. Pinned by `SqlEngineTest.nullTypedColumnsSpillEndToEnd` (every
  spilling operator, with and without spill) and `SpillTest`.
- **`SELECT COUNT(*) FROM <view>` short-circuits to footer metadata** when
  the view's `CatalogView.exactRowCount` is defined (parquet + in-memory).
  The planner emits `CountStarMetadataExec` directly; no scan happens. The
  pattern is strict — any WHERE / GROUP BY / HAVING / extra agg sends it back
  through `HashAggregateExec`. Adding new readers? Implementing
  `exactRowCount` is "free" when you already know the row count, "expensive"
  if you'd have to count rows yourself — return None and the slow path runs.
- **Column projection push-down rewrites `ColRefExpr` indices.** Before
  `PhysicalPlanner.plan`, `ColumnProjectionPushdown` walks the logical tree
  to figure out which scan columns each ancestor actually references, asks
  the view for a pruned variant via `CatalogView.withProjectedColumns`,
  and remaps every column-ref index above the new scan. The remap is local —
  Project and Aggregate emit their own schemas, so above them positions are
  identity. Joins prune through too: parent-needed names get split by side,
  the join condition's own ColRef indices are remapped, and the parent
  receives a combined remap covering both halves. Self-joins (both sides
  sharing column names) keep both sides' refs pessimistically — name-based
  filtering can't distinguish `l.x` from `r.x`, so we keep them all; the
  result stays correct, just with one extra column per name-collision.
  Pruning is still skipped under unions and window operators (their output
  positions interact with sibling schemas / synthetic `_winN` columns).
  Parquet pushes the projection via `setRequestedSchema`; CSV (and any
  other view leaving the default `None`) is a no-op. The shaved decode
  cost is 5–20× on wide schemas with one big unused column — the snapshots
  dataset's `data` blob is the canonical case. When the consumer references
  *zero* columns (e.g. `COUNT(1) FROM t`, `SELECT 1 FROM t LIMIT n`), the
  pushdown still projects to a single column picked by `narrowestColumn` —
  fixed-size primitives win over strings/binaries. The scan has to drive
  batches forward to feed row counts; decoding one Long instead of a
  multi-MB JSON blob makes `COUNT(1)` 20–25× faster on snapshots-shaped
  data. `ParquetReader.withProjectedColumns` reuses the parent's
  footer-derived partition layout so the pruned variant doesn't re-open
  every file. The pass guards itself with a plan-time `verify` that
  asserts every rewritten `ColRefExpr` lines up with its child's schema
  by index range and `dataType` — index bugs surface as targeted
  `IllegalStateException`s at plan time instead of `ArrayIndexOutOfBoundsException`s
  deep inside the executor.
- **Filter push-down sinks WHERE conjuncts through joins.** Before
  projection pruning, `FilterPushdown` walks the logical tree, splits any
  `LogicalFilter(LogicalJoin(...), pred)` by `JoinSideAnalysis.sideOf`,
  and pushes each conjunct under the matching child where the join kind
  allows. Inner joins push both sides; LEFT outer pushes left-only
  conjuncts (right-side ones must NOT be pushed — they'd kill the
  null-extended rows that LEFT JOIN preserves when the right side has
  no match); RIGHT outer is symmetric; FULL outer pushes nothing.
  Conjuncts touching both sides join an inner join's condition (so a comma
  join's WHERE equality is its hash key) and stay above an outer join.
  Stacked Filter(Filter(...))
  is flattened before the split, and a conjunct that lands above a deeper
  join cascades further on the recursive call. The win compounds with
  parquet predicate pushdown — a filter that sinks all the way to a
  parquet scan often triggers row-group skipping in
  `ParquetReader.withPushdownFilter`. **Do not extend the pass to push
  filters on the null-extended side of an outer join.** A `LEFT JOIN`
  with `WHERE r.x IS NULL` is a classic anti-join shape and depends on
  the post-join filter seeing null-extended rows; pushing the IS NULL
  into the right child destroys the semantics. The pass is conservative
  by construction — if you find yourself trying to push on the outer
  null-extended side, stop.
- **Don't do I/O on the FX thread during a run.** Every parallel call in this
  library funnels through `Scheduler.pool` (a `2 × cores`-sized `ForkJoinPool`
  by default; configurable via `transformer.scheduler.parallelism`). When
  a job is running, those workers are tied up scanning + writing partitions.
  An FX-thread caller that submits to the pool via
  `Scheduler.submitAndAwaitAll` (e.g. `ParquetReader.fromPath` reading footers
  for a schema chip) will block on `.get()` waiting for a worker — and since
  the FX thread is NOT a `ForkJoinWorkerThread`, FJP compensation doesn't
  apply. The whole GUI freezes for as long as the pool is busy. The pattern
  this came from was `SqlConsolePanel.refreshViewsListing` rebuilding the
  catalog (which opens every input + output to read schemas) on every
  `notifyListeners` fire — 60+ rebuilds per run, each blocking FX. Fix: guard
  with `if (session.isRunning) return` so listener-driven catalog rebuilds
  wait until `endRun` fires its single post-run `notifyListeners`. Same rule
  applies to any future panel that wants to do I/O off a session listener —
  either gate on `isRunning` or spawn a background thread and marshal results
  back via `FxHelpers.onFx`.

- **Sharded execution at K>1 used to hard-deadlock the shared pool — FIXED
  for engine execution by bottom-up exchange pre-materialization
  (plans/bugfixes/02f); sharding stays off by default; never `managedBlock`
  these waits; never drain lazily-nested exchanges from pool tasks.** (Hazard
  surfaced by the metamorphic fuzzer; investigated in plans/bugfixes/02a,
  which refuted it at small fuzz budgets; a compensation "fix" attempted in
  02b was reverted; the exchange monitor was removed in 02d — whose pre-change
  baseline campaign then REPRODUCED the hang, see plans/bugfixes/02e; 02f then
  removed the wait the cycle needs.) Sharding is off by default
  (`MinShardableSize = Long.MaxValue`, `BroadcastBuildThreshold = 1M`), so nothing
  users run reaches this. With sharding forced on, every breaker (`ExchangeExec`,
  `HashJoinExec`, `DistinctExec`, `HashAggregateExec`) materialises by blocking on
  the shared bounded `Scheduler.pool` while awaiting per-partition sub-tasks, and
  sharded plans nest breakers deeply (exchange over join over exchange over
  distinct ...). The historical "14 workers parked on two exchange monitors, 0%
  CPU" reading was first refuted on JDK 21 at default/1500-seed fuzz budgets,
  then confirmed REAL at 20000-seed campaign volume (2026-07-23: permanent
  wedge ~3 minutes in, 0% CPU, identical wait set across thread dumps 90s
  apart). Three mechanisms:
  - **Monitor across a pool-blocking call — the throughput cliff, FIXED
    (plans/bugfixes/02d).** `ExchangeExec.ensureMaterialized` used to be
    `synchronized`, holding the instance monitor across its pool-driven
    `materialize()`: one consumer held the monitor + blocked inside
    `materialize()` while the rest blocked *entering* the monitor (invisible to
    the pool) — serialising concurrent shard-readers of one exchange, and a
    standing violation of the "no JVM monitor across a `Scheduler.pool`-blocking
    call" convention. It is now a CAS claim + published `CountDownLatch`: exactly
    one winner runs `materialize()` with no monitor held, losers park on a plain
    **uncompensated** `ready.await()` and wake together on `countDown`, and a
    materialization failure latches and is thrown to every caller as itself
    (`Scheduler.rethrowable`), never retried. The loser-wait is deliberately NOT
    `managedBlock` — that was 02b's regression.
  - **Nested blocking on a bounded pool — rescued by work-helping, for
    TREES.** `Scheduler.submitAndAwaitAll` waits via `ForkJoinTask.get()`. From a
    pool worker `.get()` does not merely park — it work-*helps*, stealing and
    running the very sub-tasks it awaits, descending the breaker tree depth-first
    on one worker's stack, so a single worker alone materialises an arbitrarily
    deep *tree* of exchanges. Workers that block on I/O (e.g. parquet spill)
    rather than on a pool task ARE compensated by the FJP. The external top-level
    drain thread parks without consuming a pool worker.
  - **`helpJoin` breaks stack discipline — the real deadlock (FIXED by 02f:
    engine plans no longer contain the wait the cycle needs).** Helping
    is not restricted to descendants of the awaited task: `ForkJoinTask.get()`'s
    helpJoin path runs tasks from stealers' queues wholesale. In the captured
    wedge, an exchange's materializing winner awaited one of its shard tasks on
    a worker whose own nested `.get()` (a join build fan-out inside the shard
    task) had inlined a *consumer* of that same exchange — a sibling probe task
    of the join above it — beneath the shard-task frame; the guest then waited
    for the exchange. Cycle: winner → shard task → inlined consumer → exchange →
    winner. The cycle is monitor-agnostic: under the old `synchronized` DCL the
    guest blocks entering the monitor, under 02d's CAS+latch it parks on the
    `ready` latch — either way the winner can never finish. This is why 02a's
    "acyclic plan topology ⇒ no cycle" argument fails: helping can interleave
    two plan paths on one stack, so lock/latch acquisition does not follow the
    plan topology. (Descendant helping participates too: a winner help-running
    its own shard task can walk into a *nested* exchange and park there as a
    loser — the post-02d probe dump shows both edge types feeding one wedge.)
    The same inlining can also land the consumer on the
    winner's OWN stack — there the old reentrant monitor silently
    double-materialized (live), and a naive CAS+latch self-deadlocks against
    its own latch (this bit 02d's first cut: the default-seed fuzzer, green
    for months, timed out). The claim (`SharedOnce.get` since plans/perf/13,
    which an exchange's shards and a broadcast join's build side share)
    therefore detects winner-reentrancy via a `claimer` thread check and
    computes a private unpublished copy (duplicate work, live). The
    cross-thread variant admits
    no such point escape (a cross-exchange pair of hosts evades any
    "am I above a producer of THIS exchange" check), which is why the fix
    removes the wait instead: every deadlock cycle must pass through an
    exchange-readiness wait — the one wait that does not follow the
    task-creation tree — and `PhysicalPlanner.preMaterialize` publishes
    every shared result (each exchange, and since plans/perf/13 each
    broadcast join's build side) bottom-up at the drain choke points
    (`SqlEngine`'s two execute paths, `CteResolver.materialize`) before any
    consumer task exists, so no worker ever performs that wait
    (plans/bugfixes/02f).

  Investigation (plan 02a; JDK 21, 8-core): the sharded fuzzer runs GREEN at
  multi-shard K for small budgets — the `shard_count=4` pin, default K
  (= `Scheduler.parallelism` = 16), and the worst realistic regime
  (`parallelism=2`, `shard_count=8`, 1500 seeds of joins / self-joins /
  CTEs-referenced-twice / windows). Direct probes — a 6-deep sharded plan
  drained by K concurrent *external* threads, and a diamond where two breakers
  share one `ExchangeExec` instance — also complete, and the same nested
  fan-out with a NON-helping wait (`CountDownLatch.await()` in place of
  `.get()`) deadlocks a 2-thread pool immediately, so `.get()` work-helping is
  load-bearing. Those measurements stand, but the conclusion drawn from them
  ("no hard deadlock for the shapes we generate") was a sampling artifact:
  the 02d pre-change baseline campaign (`sharded_mode_fuzz_campaign`,
  `FUZZ_SEEDS=20000`, K=4, default pool) wedged permanently ~3 minutes in —
  the helpJoin cycle above needs campaign-scale volume to hit the right steal
  interleaving. Full dump analysis and repro: plans/bugfixes/02e.

  **A compensation "fix" (02b) was attempted and reverted.** 02b tried to (a) wrap
  every pool wait in a `ForkJoinPool.ManagedBlocker` and (b) replace the exchange
  monitor with a CAS-claim + `CountDownLatch`, on the theory that managed blocking
  is safer insurance than the work-helping implementation detail. In practice it
  REGRESSED K>1 from green (4.3s) into a hard hang: under deep K-shard nesting the
  `managedBlock` compensation spawned a spare-thread storm that wedged the pool (a
  timeout thread dump showed every worker idle in `awaitWork` while the external
  submitter parked on an un-run task). Bisection (plans/bugfixes/02c): reverting
  only the managed-blocking waits — back to plain `.get()` / `latch.await()` —
  restores green, isolating `managedBlock` as the sole culprit. 02b was reverted in
  full to reach a known-good baseline; the monitor-free exchange half (B) was later
  re-landed alone as plans/bugfixes/02d, with the loser-wait a plain uncompensated
  `ready.await()`. Lesson: for THIS workload work-helping is not merely adequate,
  it is *better* than compensation — `managedBlock` turns a bounded nested fan-out
  into unbounded thread creation.

  Net: 02d's CAS+latch removed the monitor-serialisation cliff (losers wake
  together on `countDown`; no JVM monitor is held across a pool wait anywhere
  in the tree); 02f removed the deadlock itself for engine execution by making
  the exchange-readiness wait unreachable — the pre-materialization pass runs
  at both drain choke points, and plans with zero exchanges (the shipping
  default) walk and find nothing. The 20000-seed K=4 campaign that wedged
  HEAD in ~1-3 minutes completes under 02f. Guards:
  `//src/test/scala/com/transformer/core:scheduler_test` pins the tree-shaped
  work-helping mechanism (the same depth-5/fan-4 fan-out completes on a
  2-thread pool via `submitAndAwaitAll`'s `.get()` and wedges through a
  non-helping `CountDownLatch`); `exchange_exec_test` pins exactly-once
  materialization + failure propagation under racing readers plus the pass
  itself (diamond-shared exchange publishes once; `MeteredPlan` wrappers are
  transparent); `sql/exec:exchange_deadlock_stress_test` re-drives the exact
  captured wedge topology through the pass under heavy steal churn (green
  ~2s in the default suite; `STRESS_LAZY=1` skips the pass and reproduces the
  historical wedge in seconds as a manual red instrument; its inner joins now
  publish their builds through the pass too). RESIDUAL: the lazy `SharedOnce`
  fallback still exists for directly-constructed exchanges and broadcast
  joins, and draining lazily-NESTED shared results from pool tasks without
  the pass can still wedge — don't do that; run
  `PhysicalPlanner.preMaterialize` first like the engine does. A plan built in
  code that skips it builds a broadcast join's side in the join's first
  `execute(p)`, on the calling thread, which is safe when that thread is not a
  pool worker waiting on another's work (a test's, `SqlEngine`'s). The
  general rules stand: never hold a JVM monitor across a
  `Scheduler.pool`-blocking call (`SharedOnce.get` is the
  in-tree exemplar of the compliant pattern), and do not reach for
  `ForkJoinPool.managedBlock` as a blanket wrapper on pool-task waits (02b's
  mistake — it wedges the pool even faster).
- **Per-thread allocation accounting is HotSpot-specific.** The
  instrumentation framework reads
  `com.sun.management.ThreadMXBean.getThreadAllocatedBytes` to surface
  `allocBytes` in `_perf.json`. That class is an Oracle / OpenJDK
  extension to the standard `java.lang.management.ThreadMXBean`. On
  Oracle / OpenJDK / Temurin (i.e. every JVM we test against) it works;
  on a hypothetical non-HotSpot JVM the `isInstanceOf` guard in
  `MetricsCollector.currentAllocatedBytes` falls back to `-1` so
  `allocBytes: -1` in `_perf.json` is the documented "unsupported" sentinel
  rather than a measurement bug. Other fields in `_perf.json` remain
  accurate. Same story for `cpuNanos`: we enable
  `setThreadCpuTimeEnabled(true)` once at class load; if the JVM refuses,
  the field is `-1`.
- **Metrics opt-in is per-task by default, with sysprop / env-var
  override.** `options.metrics = "true"` on a task's `output.json` wins
  over `transformer.metrics.enabled` / `TRANSFORMER_METRICS_ENABLED`.
  An explicit `options.metrics = "false"` overrides the global default;
  unset falls through to the global default. The override pattern
  matches what `options.spill` does — same parser, same semantics. The
  same precedence rule applies to the macro bench's
  `transformer.macro.force_spill` sysprop, which is a global override
  that flips `spillEnabled = true` on every task regardless of the
  per-task config. See [docs/benchmarking.md](benchmarking.md) for the
  full enablement matrix.
- **`eval` and `evalVec` used to disagree on `NaN` / `-0.0` — fixed, and the
  two operator families deliberately follow different rules.** Numeric
  *ordering* (`< <= > >=`) and `IN`-list membership each took different code in
  the two paths and diverged, in opposite directions, on exactly the operands a
  float/double column can carry but the finite generators never produced
  (`0.0 / 0.0`, `-1.0 * 0.0`):

  - **Ordering.** The row path (`Ops.cmp`) uses `java.lang.Double.compare` — a
    total order, `NaN` above everything and equal to itself, `-0.0 < 0.0` —
    while the vector path's numeric comparison compared raw IEEE (`NaN` false everywhere,
    `-0.0 == 0.0`). The vector path now goes through `Double.compare` too. The
    direction was forced: `Ops.cmp` also backs the sort comparators, and IEEE
    comparison is not a total order, so it cannot satisfy the `Comparator`
    contract. `Double.compare` takes primitive `double`s, so this costs no
    boxing. `Float` has no branch of its own — `VecOps.asDoubles` widens it
    exactly as `Number.doubleValue` does on the row side.
  - **`IN`-list membership.** The row path calls `Ops.eq` (primitive `==`:
    `NaN` matches nothing, `-0.0 == 0.0`), while `InListExpr.evalVec`'s
    literal-hoisting fast path boxed into a `HashSet[java.lang.Double]` and so
    inherited `Double.equals` — bit-pattern equality, the opposite on *both*
    counts. The set now keys through `InListExpr.setKey`, which collapses
    `-0.0` to `0.0`, and a `NaN` probe skips the set entirely. Skipping (rather
    than answering FALSE) is what keeps three-valued logic intact: a `NaN` that
    matches nothing still falls into the NULL-item branch, so
    `NaN IN (1.0, NULL)` is NULL, not FALSE.

  That fix left equality and ordering answering differently on the same
  operands by design (`NaN = NaN` FALSE while `NaN <= NaN` TRUE), and the keys a
  third way. Since plans/robustness/21 all three follow `Ops.floatCompare`, as
  Postgres and Spark do: `NaN` equals `NaN` and `-0.0` equals `0.0` (see
  "Floats used to have three equalities" below).

  `ExprParityFuzzTest` used to hold out three things at once: float/double
  ordering, float/double `IN`, *and* every `NaN`/`Inf`/`-0.0` value (normalized
  to `0.0` in `ExprGen.genValue`). All three are gone, and
  `generatorReachesIeeeSpecialValues` asserts both the shapes and the values are
  reached — removing the shape gates alone would have left the fuzzer green over
  a corpus that could not break them.

- **`MIN`/`MAX` over a `NaN`-carrying float column used to be order-dependent —
  fixed.** `MinMaxState` kept a primitive `doubleCur` accumulator for
  `Float`/`Double` and advanced it with raw IEEE `v < doubleCur` /
  `v > doubleCur`, in `updateAt`, `updateBatchAt` *and* `merge`
  (`AggregateExec.scala`). Every `NaN` comparison is false, so the result
  depended on where the `NaN` landed: seen **first** it became the accumulator
  and stuck forever (nothing could beat it), seen **later** it was skipped
  entirely. `MAX(x)` over `[NaN, 5.0]` was `NaN`; over `[5.0, NaN]` it was
  `5.0`. Because `merge` had the same shape, the answer also moved with
  partition fan-out and spill flush order, not just row order within a batch.

  All three sites now advance through `java.lang.Double.compare`, the total
  order the class's own reference-type branch already used (`Ops.cmp`), and the
  one `ORDER BY` (`SortKey.compare` and its typed twin `SortKey.order`) and `GREATEST`/`LEAST`
  (`Funcs.pickByOrdering`) follow. So **`MAX` of a column containing `NaN` is
  `NaN` and `MIN` of one is the smallest non-`NaN`**, agreeing with
  `ORDER BY x DESC LIMIT 1` and with Postgres; `-0.0` sorts below `0.0` on the
  same order, so `MIN` over signed zeros is `-0.0` rather than whichever arrived
  first. `compare` takes primitive doubles, so the fix costs no boxing in loops
  the primitive slots exist to keep allocation-free — `Ops.cmp(a: Any, b: Any)`
  would have. This is a user-visible semantic change to an aggregate, not just a
  determinism fix.

  It was **not** an `eval`/`evalVec` parity bug — both paths use the same
  accumulator and agreed with each other — which is why none of the
  `ExprBatchTest` / `ExprParityFuzzTest` gates reached it. It is a
  layout-dependence bug of exactly the kind the mode-differential and
  metamorphic fuzzers exist to catch, and they missed it only because the
  corpora were all-finite. Fixing the comparison was therefore half the work:
  `DataGen` (the mode-differential corpus) and `MetaQueryGen.payloadDomain` (the
  metamorphic and sharded corpora, which build their relations from their own
  pool and do **not** call `DataGen.generate`) now draw `NaN`, `-0.0` and
  `±Infinity` into a quarter of float columns through the shared
  `DataGen.withSpecialDoubles`, and two coverage guards
  (`generatorReachesMinMaxOverIeeeSpecialValues`,
  `aggDecompositionReachesIeeeSpecialValues`) assert the values really reach a
  `MIN`/`MAX`. Deterministic regressions in `hash_aggregate_spill_test` pin row
  order, batch shape, partition split and spill flush order. One residue worth
  knowing: `RowOracle`'s tolerant comparator treats `+0.0` and `-0.0` as equal
  (it must — reordering a `SUM` over signed zeros legitimately flips the sign of
  a zero), so a signed-zero `MIN`/`MAX` divergence is invisible to the
  layout-differential properties and is pinned by the deterministic regression
  instead.

- **`RANK`/`DENSE_RANK` used to rank tied rows separately when the ORDER BY key
  was `NaN` — fixed.** `WindowExec.sameKey` decided whether two rows were ORDER BY
  peers and compared them with `Ops.eq`, but the rows were sorted with `Ops.cmp`
  (`sortPartition`). The two disagree on exactly the values the rest of the
  engine reconciles: `Ops.eq(NaN, NaN)` is FALSE where the sort ties them, so
  tied rows got different ranks; `Ops.eq(-0.0, 0.0)` is TRUE where the sort
  separates them, so strictly-ordered rows shared a rank. The `NaN` direction was
  a plainly wrong answer — `DENSE_RANK()` over a partition whose rows all tie
  must be `1` for every row, and it was not; the rank then moved with the order
  rows reached the window in, which is how a join-commutativity flip surfaced it.

  `sameKey` then compared with `Ops.cmp(av, bv) == 0`, and the peer test is now
  the sort's own comparator (`Partition.peers`), so it IS the
  tie predicate of the sort that produced the order (the comparator's ASC/DESC
  flip negates the sign, which leaves `== 0` alone). Two nulls stay peers,
  matching the comparator's `(null, null) => 0`. The `-0.0` half of that fix
  (`-0.0` and `0.0` ranked 1 and 2, as the sort then ordered them) was reversed
  by plans/robustness/21: the sort now ties them, so they share a rank again,
  as they share a GROUP BY group and `=`.
  Only `RANK` and `DENSE_RANK` ask for peers; `ROW_NUMBER`, `LAG`/`LEAD` and
  every ROWS frame bound are positional, and `PARTITION BY` keys as the key
  codecs do (`JoinKeys.sameGroup`; see [architecture.md](architecture.md) §2a) — so one operator
  deliberately applies two different float rules, identity for partitioning and
  the total order for peers.

  Third instance of one family, after the `evalVec` ordering comparisons and
  `MinMaxState`'s accumulator: an ordering site that reached for raw IEEE
  instead of the engine's one total order. Found by `metamorphic_fuzz_campaign`
  and `sharded_mode_fuzz_campaign`, both red at seed 16502 immediately after the
  `MIN`/`MAX` fix above widened the corpora to carry `NaN` — the bug was older
  than that widening, which only made it reachable. Pinned by three regressions
  in `window_exec_spill_test` and by
  `MetamorphicFuzzTest.rankWindowsReachIeeeSpecialOrderKeys`, which measures the
  thinnest chain in the corpus: a rank window lands on ~2% of seeds, a float
  ORDER BY key on ~0.3%, and one carrying a `NaN` on ~0.04%. See
  [plan 06](../plans/followups/06-window-rank-peer-total-order.md).

- **Byte arrays, decimals and BIGINTs past 2^53 used to compare wrongly, and
  hashing disagreed with `=` — fixed.** `Ops.eq` / `Ops.cmp` dispatched on the
  boxed value's class. A byte array is neither a `Number` nor `Comparable`, so
  `=` was reference equality (two equal-content arrays were unequal) and
  `ORDER BY` compared `toString` of the identity hash, an order that changed
  run to run. A `BigDecimal` and a `Long` are both `Number`s, so both went
  through `doubleValue` and lost every digit past double's 53-bit mantissa:
  `10000000000000000001 = 10000000000000000002` and `9007199254740993 =
  9007199254740992` were TRUE, `<` between them FALSE, and `MIN`/`MAX` over
  decimals that collide as doubles kept whichever arrived first, so the answer
  moved with row order, partition fan-out and spill flush order (the bug-06
  shape). The hash side disagreed with the comparison side in both directions:
  `HashKeys` compared byte arrays by content but decimals with
  `BigDecimal.equals`, which includes the scale, so `GROUP BY` collapsed rows
  `=` called different and split `1.0` from `1.00`, which `=` called equal.
  An equi-join written as a join key and the same join written as a residual
  predicate gave different answers, for all three types. Behind the codec were
  three more sites with the same defect: `CountDistinctState` and
  `DistinctState` kept a raw `HashSet` (identity for arrays, scale for
  decimals), `HashPartitioner`'s cell hash routed `1.0` and `1.00` to different
  shards, and `HashJoinExec.columnHashCode`, which routes grace-hash join and
  window spill buckets, hashed a byte array by identity, so two equal keys
  landed in different buckets and never met.

  Now every comparison is by value. `Ops` compares two integers as longs, a
  decimal against any number with `compareTo` (exact, scale-blind) and byte
  arrays with `Arrays.equals` / `Arrays.compareUnsigned`; pairs with a `FLOAT`
  or `DOUBLE` in them are untouched, NaN rules included. The vectorized twin
  moves with it: `VecOps.compare` compares two integers as longs
  (`asLongs`) and sends any pair with a decimal to the generic path, and
  `InListExpr`'s hoisted literal set keys integers on `longValue` and leaves a
  decimal to the `Ops.eq` scan (its old `Double` set held `10000000000000000002`
  for `10000000000000000001`). Every hash agrees: the codecs store a decimal as
  `KeyCodec.decimalKey` (the value at its column's declared scale when it can be
  written there exactly, else without trailing zeros, so every spelling of a
  value is one key), the DISTINCT sets hold `DistinctElement`s (a byte array in
  a `BytesKey`), and both routing hashes hash a byte array's content and a
  decimal's nearest double (`HashPartitioner.decimalHash`, which is
  scale-free, needs no declared scale, and costs only balance on decimals a
  double cannot tell apart). A decimal key reads back at the declared scale,
  and `MinMaxState.finish` spells a decimal extremum the same way, so neither
  depends on which spelling arrived first; a plain projection still shows the
  stored spelling, since the column's declared scale is not enforced on what
  it holds. The fourth instance of one family (after the three float bugs
  above), widened from "an ordering site" to "an equality, hash or dedup site
  that does not agree with `=`"; see [conventions.md](conventions.md). Found
  by a hand audit of the four `DataType`s the fuzz corpora never draw
  ([plan 02](../plans/robustness/02-total-order-for-decimal-and-binary.md));
  BIGINT turned up while checking the codec's equality claim against `Ops.eq`.
  Deterministic regressions in `sql_engine_test`, `hash_aggregate_spill_test`
  (row order, partition split, spill), `agg_state_serde_test`,
  `exchange_exec_test`, `hash_join_spill_test`, `window_exec_spill_test`,
  `hash_keys_test` and `expr_batch_test`, and every fuzz corpus now draws
  decimal and binary columns, as join keys too
  ([plan 04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)), with a
  guard per type asserting the pairs above (equal content, one value at two
  scales, two values of one double) reach every site.

- **`ABS` of a `DECIMAL` used to compute in `DOUBLE` — fixed.** `Funcs.apply`
  took a decimal's `doubleValue` like any other number's, and `VecFuncs.abs`
  wrote the result into a `DoubleVector` whatever the declared type, so
  `ABS(k)` over a `DECIMAL(38,18)` lost every digit past double's precision
  (`1.000000000000000001` came back `1.0`) and read back as a `Double` in a
  `DECIMAL` column. The vector's class was the worse half: `MIN` / `MAX` picks
  its accumulator slot from the declared type and the vector picks which slot
  it fills, so `MAX(ABS(k))` filled the double slot, finished from the empty
  decimal one, and answered NULL. `ABS` of a decimal is now `BigDecimal.abs` on
  both paths, at the value's own scale. It was `SUM`'s defect (a function that
  keeps its input's type while computing in another) in a function small
  enough to fix first; `SUM` is fixed too, in the next entry. Found when
  [plan 04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md) widened
  the expression corpus to every type: `expr_parity_fuzz_test` reached it at
  seed 98, as an `evalVec` vector of the wrong type. Pinned by
  `ExprBatchTest.funcAbsDecimal` and `SqlEngineTest.absOfADecimalIsExact`.

- **`DECIMAL` arithmetic used to throw, and `SUM` / `AVG` over one to compute
  in `DOUBLE` — fixed.** `+ - * / %` and unary minus on a `DECIMAL` threw
  `IllegalStateException: Arithmetic on decimal(5,2) not supported` from
  `Ops.arith` / `VecOps.arith` / `UnaryOpExpr` while the query ran, an internal
  exception class for a missing feature. `SumState.init` picked
  `DoubleSumState` for anything but an integer, so `SUM` over two
  `10000000000000000001`s came back `20000000000000000000`, and since
  `AggExprSum.resultType` kept its input's `DECIMAL(p,s)` the sum also held
  digits that type does not (`0.30000000000000004`, or `19.98` in a
  `DECIMAL(3,2)`), which `ParquetWriter` refuses rather than rounds, so writing
  or spilling a decimal `SUM` failed. `AVG` was a `DOUBLE`. Now each result has
  a declared type that holds it (`Decimals`, Spark's and SQL Server's rules,
  see [architecture §5](architecture.md#5-expression-evaluation)), the value is
  computed exactly and fitted to that type (rounded half up; an integer part
  too long for it is an `ArithmeticException` naming the value, never a NULL or
  a wrapped number), `SUM` of a `DECIMAL(p,s)` is a `DECIMAL(38,s)` and `AVG` a
  `DECIMAL(p+4,s+4)`. Both aggregates add `BigDecimal`s, so the answer no
  longer moves with row order, partition count or spill, which is what let the
  fuzz corpora draw decimals a `DOUBLE` cannot add. Two choices worth knowing:
  a `FLOAT` or `DOUBLE` column beside a `DECIMAL` in arithmetic is a bind error
  (CAST the `DECIMAL` to `DOUBLE`), where comparisons widen it; and division
  or remainder by zero is NULL, as for integers. `AVG` keeps its four extra
  digits by giving way on scale past 38 digits rather than overflowing, where
  Spark's `DECIMAL(min(38,p+4), min(38,s+4))` would overflow an average of
  `DECIMAL(38,18)` values with 17 or more integer digits. Pinned by
  `ExprBatchTest.binOpArithDecimal*` and `unaryMinusDecimal`,
  `AggStateSerdeTest.decimalSumAndAvgRoundtrip`, and `SqlEngineTest`'s
  `decimalSumAndAvgAreExact`, `decimalArithmeticIsExactAndTyped`,
  `decimalOverflowIsAnError` and `decimalResultsSpill`.

- **Arithmetic on NULL alone used to throw — fixed.** `NULL + NULL` binds with
  the NULL type, and `VecOps.arith` and `VecOps.negate`, which a projection, a
  WHERE and an aggregate's argument run on, had no case for it: `Arithmetic on
  null not supported` and `Unary - on null`, internal `IllegalStateException`s,
  where the row path answered NULL. Both now return an all-NULL vector. An
  untyped NULL beside a `DECIMAL` takes its type, so decimal arithmetic in a
  query reaches `NULL * NULL` as soon as both sides are an untyped NULL. Pinned by `ExprBatchTest.arithOnNullAloneIsNull` and
  `SqlEngineTest.arithmeticOnNullAloneIsNull`.

- **Mode-differential comparison is a multiset with a floating-point tolerance.**
  The `mode_differential_fuzz_test` (and the metamorphic `MetaModeDifferential`)
  assert one `(data, query)` gives the same result across spill on/off, metrics
  on/off, and partition/batch layouts. Two comparison gotchas, both in
  `RowOracle.multisetEquals`:
  - **Multiset, not positional.** A sort returns the stable sort of its input
    read partition by partition, so spill on and off agree row for row
    (`sort_exec_spill_test`, `sort_parity_fuzz_test`), but two layouts read the
    same rows in different orders and return rows that tie on every key in
    those orders, and the collapsing aggregate emits groups in a
    layout-dependent order, so equality across layouts is over multisets, never
    row positions. For an `ORDER BY` query the oracle additionally checks each
    run is *sorted* (the multiset check alone would not catch an unsorted
    result).
  - **Floating-point (`Double` and `Float`) columns use a `NaN`-aware tolerant
    comparator; every other column compares exactly.** The order-dependent
    aggregates (`SUM`/`AVG`/`COVAR`/`CORR`, and `STDDEV`/`VAR` of a `FLOAT` or
    `DOUBLE`; of an integer or a decimal they are exact) accumulate in `double`,
    so a different reduction order (a different layout or spill flush order)
    yields a `Double` result that differs by rounding — those columns compare
    within a small relative+absolute tolerance. `Float` columns do NOT reorder (a
    `Float` reduction stays bit-identical across modes), but a *computed* `Float`
    projection can produce `NaN` (a float divide-by-zero), and a boxed `NaN`
    cannot be an exact grouping key — Scala's `==` on a boxed `NaN` is `false`, so
    two identical `NaN` rows would fail to match themselves. So `Float` is routed
    through the same comparator purely for `NaN`-awareness; the tolerance itself
    is never exercised for it (a bit-identical `Float` still compares equal).
    Treating `Float` as an exact key was a latent harness bug the metamorphic
    fuzzer surfaced; `Float` now shares the `Double` path. Every
    non-floating-point column (integer `SUM` in `Long`, `COUNT`, `MIN`/`MAX`,
    projected/group-key values) is bit-identical and compares exactly, so the
    tolerance can never mask a wrong group or a dropped row. A DISTINCT aggregate
    (`COUNT`, `SUM` or `AVG(DISTINCT …)`) silently disables spill (it is not
    spillable), so the spill-on run takes the in-memory path — parity still holds,
    and the fuzzer does not special-case it.
  - **"Exactly" is the engine's `=`, not the JVM's.** A byte array is compared
    and hashed by content: Scala's `==` on two arrays is reference equality and
    their `hashCode` is their identity, so every pair of BINARY cells would read
    as different. A decimal is compared by value whatever its scale, the
    `compareTo` that `Ops.eq` uses, because the engine does not keep a value's
    spelling: a spilled decimal reads back at its column's declared scale while
    the in-memory run keeps `1.5`, and a `LIMIT` cutoff between tied `1.0` and
    `1.00` keeps either. A DATE and a TIMESTAMP compare as the `LocalDate` and
    `Instant` both paths box, with no conversion from an epoch count, because
    `Ops.eq` calls an epoch-day `Int` unequal to the date it counts. All three are
    pinned by `fuzz/row_oracle_test`. A decimal `SUM`, `AVG` or arithmetic
    result compares exactly too: each is computed exactly and fitted to its
    declared type, so none moves with the layout, as a `DOUBLE` sum of the same
    values would, and the comparison needs no tolerance. The SQL corpora's
    decimal pools (`DataGen.DecimalPools`) hold values a `DOUBLE` adds wrong
    (`0.1` and `0.2`), so an answer computed through `doubleValue` would show.
    Decimal arithmetic reaches the values of `COALESCE`, `IF` and `CASE` too,
    beside a value of another `DECIMAL` type, the shape that took its first
    value's type and kept a wider decimal there unrounded until
    [plans/robustness/09](../plans/robustness/09-branch-result-types.md),
    which a spill could not write. Drawn independently, the two meet on a few
    seeds in a thousand and mostly answer with the first, so the generators
    draw it on purpose (`genDecimalBranches`): a product or a quotient beside
    the narrowest decimal column, half the time a column by a number whose
    digits do not cancel under a condition that takes it wherever the column
    has a value. A `COALESCE(c, c * x)` alone would never answer with the
    product: it reaches it only where `c` is NULL. Run against the plan's base
    commit, the mode-differential property fails within its first 1300 seeds.

- **The metamorphic TLP oracle partitions the query OUTPUT, never decomposes an
  aggregate.** `Tlp` checks `Q ≡ (Q WHERE p) ⊎ (Q WHERE NOT p) ⊎ (Q WHERE p IS
  NULL)`. Pushing that partition into the *input* of an aggregate (the
  "aggregate-TLP" form — split the input three ways, aggregate each, recombine)
  is UNSOUND for non-distributive aggregates (`COUNT(DISTINCT)`, `AVG`, `STDDEV`,
  and others do not recombine by union). So the oracle wraps the whole query and
  partitions its OUTPUT — `WITH q AS (<body>) SELECT * FROM q WHERE <partition>`
  (`MetaQuery.tlpBase`) — which is sound for every shape (aggregate, window,
  union, join) because it splits a finished result multiset with no aggregate
  algebra. Input-level and aggregate-decomposition TLP are deliberately NOT used.
  The same wrap could be a derived-table subquery in FROM, but the binder rejects
  those (see "No subqueries" below), so the CTE form is the only route. The
  partition column is also restricted to type-reliable output columns (a bare
  column, a group key, an aggregate, a window): a computed `Int`-labelled column
  can reparse to `Double` (`-1.0 % c`), so a literal or a column of its
  declared type may not be what it meets. A FLOAT or DOUBLE column partitions
  like any other since plans/robustness/21 gave floats one equality and one
  order: a `NaN` row is TRUE or FALSE under every comparison, where under
  IEEE's it fell into none of the three partitions (plans/testing/15 removed the
  gate that kept floats out, and showed TLP catching IEEE comparisons put
  back).

- **The sharding gates are frozen at class load, so testing the sharded path
  needs a separate JVM.** `LogicalPlanCardinality.MinShardableSize`
  (aggregate/distinct exchange) and `BroadcastBuildThreshold`
  (broadcast-vs-shuffle join) are `val`s resolved once from system properties /
  env vars at class load. A test cannot flip them mid-JVM to compare
  collapsing-vs-sharded plans — the `val` is already bound, and a
  `System.setProperty` in `@Before` runs too late. So the sharded path gets its
  own target, `sharded_mode_fuzz_test`, with `jvm_flags` setting both to `1`; its
  `shardingGateIsActive` test asserts the flags took effect. This is the same gate
  `ModeDifferential` notes it cannot toggle as an in-JVM mode. See
  [testing.md](testing.md#property-based-testing-fuzz).

- **The SQL frontend used to reject grouping parentheses and `TRIM(x)` —
  fixed.** `SELECT (a + b) * c`, `WHERE (x = y)`, `ON (a = b)`,
  `HAVING (COUNT(*) > 1)` and `TRIM(name)` all bind now. Two things are worth
  knowing about the shape of that fix.

  **A grouping paren is transparent at five walks, not one.** Adding the
  `ParenthesedExpressionList` case to `bindExprWithAggs` alone leaves the engine
  reporting a *misleading* error rather than the honest one: `childExpressions`
  is a second walk over the same AST (it drives `containsAggregate`, the
  aggregate `collect`, and `collectWindows`), and with no paren case there it
  returns `Nil` silently — so `SELECT (SUM(x)) FROM t` never collects its
  aggregate and dies with "Aggregate 'SUM' used in non-aggregating position",
  and `SELECT (ROW_NUMBER() OVER (ORDER BY x))` with "Window function used in
  non-window position". Three more walks matter: the post-aggregation `rebind`
  in `buildAggregation` matches a projection to a group key by canonical text,
  so without a paren case `SELECT (a + b) ... GROUP BY a + b` fails with
  "Unknown column 'a'. Available: [a + b]"; `deriveAlias` decides the output
  column name, so `SELECT (a)` would be named `(a)` rather than `a`; and
  `selectListOrdinal` decides what counts as a position, so `ORDER BY (1)` would
  quietly become a constant sort key. All five match `LogicalBuilder.Grouped`;
  a new walk over the AST must too.

  **Only single-argument `TRIM(x)` is supported, and the rejection is
  deliberate.** JSqlParser gives TRIM its own `TrimFunction` node (not the
  generic `Function` node `UPPER`/`LOWER` get) so it can carry
  `TRIM([LEADING|TRAILING|BOTH] [remstr] FROM str)` and MySQL's
  `TRIM(str, remstr)`. Its accessors are a trap: `getExpression` is the
  **remstr**, not the string being trimmed, in every extended form —
  `TRIM(BOTH ' ' FROM x)` gives `getExpression=' '`, `getFromExpression=x`, and
  `TRIM(LEADING FROM x)` gives `getExpression=null`. Binding `getExpression`
  blindly (the obvious-looking implementation) trims the wrong operand
  silently: `TRIM(BOTH 'x' FROM 'xxaxx')` returns `x`. `TRIM(x, 'a')` is worse,
  because it sets neither the specification nor the FROM keyword — the remstr
  just lands in `getFromExpression` and gets dropped. So `Funcs` implements the
  single-argument whitespace trim (TRIM's `FunctionCatalog` entry takes one
  argument, and `applyVec` gates it on one too) and the binder rejects every
  other form with "Only the single-argument TRIM(x) is supported", the message
  its entry gives the arities it refuses. `LTRIM`/`RTRIM` parse as ordinary `Function`s and are simply
  unknown functions.

  `QueryGen` / `MetaQueryGen` still render paren-free but for decimal
  arithmetic — that is now an unused widening opportunity rather than a
  constraint (see [testing.md](testing.md#property-based-testing-fuzz)).
  Decimal arithmetic takes the parentheses its shape needs and no more,
  because JSqlParser rejects some statements with three stacked: `SELECT
  IF(c0 LIKE '%', 1, 2) AS p0, ABS((((c1 - c1) * c1) % 1.0)) AS p1 FROM t`
  fails to parse, while either select item alone, or the same item with one
  pair fewer, parses (`SqlRender.decimalSide`).

- **Keys and values that could not change the answer used to run — fixed.** A
  sort, group or partition key that reads no column orders, groups or
  partitions nothing, and the binder took one: `ORDER BY 'b'` (what a query
  that meant the column `"b"` says, a MySQL habit) and `ORDER BY +1`, `NULL`,
  `1.5` or `1 + 0` kept the rows' order, `GROUP BY 1.5` or `CURRENT_DATE` made
  one group, and `PARTITION BY 'a'` one partition. `LogicalBuilder.isConstant`
  (no column, no `RAND()`; `RAND(seed)` is one value) decides, and
  `refuseConstantKey` refuses one at every key site, naming it and the
  spellings of a column and a position; a position, and a name of an output
  column, read a column whatever it holds. Beside them, a LIKE pattern that
  ends in its escape character escaped nothing and matched the character
  itself (`'a!' ESCAPE '!'`), and `SUBSTRING(s, 2, -1)` was the empty string:
  each is now an error, as in Postgres, at bind time when it is a constant
  (`constantValue` computes one there) and on the row otherwise
  (plans/robustness/23).

- **`ORDER BY` used to read every name in the input — fixed.** Without a
  `DISTINCT` the sort sat below the projection and bound its keys there, so a
  name was the input column of that name even where an output column had it:
  `SELECT -b AS b FROM t ORDER BY b` sorted by the input `b`, `SELECT b AS a FROM
  t ORDER BY a` by the input `a`, `SELECT a, b AS a FROM t ORDER BY a`, which SQL
  calls ambiguous, by the input `a`, and an alias the input lacks (`ORDER BY n`
  for `COUNT(*) AS n`, `ORDER BY total` for `a + b AS total`) was an unknown
  column or an ungrouped one. Only an ordinal reached the output, by binding the
  item's expression a second time below the projection, so `SELECT RAND() AS r
  ... ORDER BY 1` sorted by another draw. `LogicalBuilder.OrderScope` reads a
  bare name as the output column first, refuses two output columns of the name
  unless they are one column, and refuses, inside an expression, a name that is
  an input column and the alias of something else, which Postgres and Spark read
  differently; `sortOverProjection` sorts over the projection, which computes a
  key that is no output column beside the output columns, and drops it above the
  sort, so a key that names an output column sorts by the values returned. Past
  a `DISTINCT` or a `UNION` the scope is the output alone, as it was.
  `MetaQueryGen.totalOrderKeys` still orders a top-n query by its source
  columns, which mean the same, and emits no `LIMIT` for a `DISTINCT`, windowed,
  aggregate or `UNION` shape; ordering those by output names or positions would
  give them a total order too, an open widening opportunity (plans/robustness/22).

- **Generator-rendered SQL covers only the supported grammar; the frontend
  needs a text corpus.** `QueryGen` and `MetaQueryGen` build a typed AST and
  render it, so they can never write a clause the engine does not implement, a
  second spelling of one it does, or a query that does not parse — and every
  oracle over them asks whether the answer is right, never how a query fails.
  Three hand-found frontend bug families (`ORDER BY <ordinal>`, grouping
  parentheses, plan 01's eighteen dropped clauses) hid there. `SqlTextGen`
  writes text: the clause table spliced into every context and position,
  honoured clauses with their clause-free twins, equivalent spellings, and
  mutations of every generator's output. Widening an AST generator cannot
  replace it, since anything an AST can say is already grammar the generator
  knows; when you add a construct to the engine, add its spellings and
  positions to `SqlTextGen` as well as to the AST generators.

- **A hot implicit exception has no message, and `ForkJoinTask.get` throws a
  copy.** HotSpot throws a `ClassCastException`, `NullPointerException` or
  `ArithmeticException` that one site throws often as a preallocated instance
  with no message and no stack (`-XX:+OmitStackTraceInFastThrow`, on by default),
  so an oracle that recognizes a failure by such a message misses it after
  warm-up; `oracle/CleanRejection` recognizes by class and bound plan. And
  `ForkJoinTask.get` rethrows a task's exception as a copy made on the waiting
  thread (the same class, the original as its cause, the original's `toString`
  as the message, or no message when the class has no cause constructor) inside
  an `ExecutionException`, and a nested fan-out adds a `RuntimeException` around
  a task's checked exception. That chain of class names was what a failing
  query reported and what a job recorded in `_run.json` (`ExecutionException:
  java.lang.ArithmeticException` for a decimal overflow under a sort) until
  `Scheduler.Submitted.await`, which `submitAndAwaitAll` uses too, began
  rethrowing the task's own exception, with the waiting thread's stack as a
  suppressed one ([plans/robustness/10](../plans/robustness/10-error-messages-name-internals.md)).
  Wait for pool work through those, never through `ForkJoinTask.get` directly;
  `CleanRejection` calls a wrapped failure a finding. A fatal error stays
  wrapped in an `ExecutionException` there, so a caller that catches only
  `NonFatal`, as `DataJob`'s task runner does, still catches it. A
  `StackOverflowError` is not `NonFatal`: catch it explicitly where a deep
  expression can raise it.

- **A clause the binder does not read used to vanish — every one is now
  rejected, and a test keeps it that way.** `LogicalBuilder` binds the
  JSqlParser AST by calling the getters it knows about, so a clause carried by
  any other getter never errored: it was dropped, and the query answered a
  different question from the one asked. The 2026-09-10 audit
  ([plans/robustness/01](../plans/robustness/01-reject-or-honor-every-clause.md))
  found eighteen, five of them badly wrong: `JOIN ... USING` and `NATURAL JOIN`
  ran as cartesian products, `LEFT SEMI JOIN` as a left outer join,
  `SUM(DISTINCT x)` ignored `DISTINCT`, and `agg FILTER (WHERE p)` dropped the
  predicate and stopped the aggregate collapsing. Classifying every getter
  found many more: a bare `OUTER JOIN` and Oracle's `a = b(+)` ran as INNER
  joins, `x NOTNULL` ran as `x IS NULL`, `RLIKE` / `REGEXP` ran as `LIKE`,
  `LIMIT 1, 2` dropped its offset, `ORDER BY` / `LIMIT` after a parenthesized
  query were dropped, `COUNT(UNIQUE x)` ignored `UNIQUE`, `ROW_NUMBER(a)` and
  `SUM(a, 2) OVER ()` ignored arguments, `SUM(a) WITHIN GROUP (...)` computed a
  running sum, and `CAST(x AS INT[])`, `t.s[1]`, `* EXCEPT (c)` and
  `FROM other.t` dropped the array type, the subscript, the exclusion and the
  schema.

  `sql/plan/UnsupportedClauses.scala` is the fix. For every AST class the binder
  reaches, each getter the binder does not read is listed either as a rejection
  (the clause, advice, and SQL that reaches it) or as inert (a spelling such as
  `!` for `NOT`, a structural accessor, another view of a value the binder
  reads), with the reason. `LogicalBuilder.build` runs `UnsupportedClauses.reject`
  before binding. It walks the statement reflectively and descends only through
  the getters the binder reads, so it inspects exactly the nodes binding would
  and in every position they occur — `NULLS LAST` inside `OVER (...)` meets the
  same entry as in the outer `ORDER BY`. A `SELECT` with no `FROM` (an internal
  `NullPointerException` before) reads one row with no columns now, and
  `GROUPING SETS` no longer leaks the `_agg0` slot name into its error.

  **The guard is `sql/plan:unsupported_clauses_test`, and it is mechanical.** It
  reads which getters the binder calls out of `LogicalBuilder`'s compiled class
  files — the constant pool names every class the binder matches on and every
  method it calls — and requires every public getter and field of every audited
  class to be read, rejected or inert, exactly once; every class the binder
  reaches, and every JSqlParser subclass of an audited class, to be audited; and
  every rejection's example to reach that rejection. A JSqlParser upgrade that
  adds a getter fails it until someone decides what the getter means, and so
  does a binder change that starts reading a rejected getter without deleting
  the rejection. **What it cannot see is a getter the binder reads in one
  context and ignores in another**: `DISTINCT` is honoured in `COUNT` and was
  dropped in `SUM`; an argument is read for `LAG` and was ignored for
  `ROW_NUMBER`. Those are *partial* rejections, found by reading the binder. When
  you teach the binder to read a getter for one function or one position, check
  what it does in the others. `fuzz/frontend_fuzz_test` is the generative net
  over that blind spot: its NoSilentDrop property splices every entry into every
  context and position and requires it refused, and checks that every clause
  plan 01 honoured keeps its meaning in every context. It also found what no
  getter carries at all (see "Generator-rendered SQL covers only the supported
  grammar" below), and that one inert reason was backwards:
  `StringValue.getNotExcapedValue`, listed as "the literal before quote
  unescaping", is the unescaped value, and the binder read the escaped one, so
  `'it''s'` was five characters. It reads the value now
  ([plans/robustness/13](../plans/robustness/13-literals-are-read-as-written.md);
  see "JSqlParser keeps a literal's text" above). An inert reason is a claim
  the test cannot check: read the getter before writing one.

  Three JSqlParser traps the audit stepped on: `Table.getDBLinkName` returns the
  table's own name when there is no `@link` and `getDatabase` is a non-null empty
  object for an unqualified table, so "the getter returned something" is not
  presence for either; `Function.getAttributeName` throws on every call without
  an attribute; and `TRY_CAST` / `SAFE_CAST` differ from `CAST` only in
  `CastExpression.keyword`, a public field with no getter, which is why the test
  audits public fields as well as getters. A fourth, found by the frontend
  fuzzer: `CastExpression.toString` throws for a ROW-type CAST, and the binder's
  catch-all rendered the node it refused, so a ROW cast under a node the pass
  does not audit (`CAST(a AS ROW(x INT)) IS FALSE`) was a
  `NullPointerException`; the same `toString` keys the text that matches a
  HAVING or a SELECT item to its GROUP BY key. The binder now refuses a
  construct by the name `UnsupportedClauses.refusal` gives it (`IS FALSE is not
  supported`), never by its class or its `toString`, and that matching text
  falls back to matching only the node itself when `toString` throws
  ([plans/robustness/10](../plans/robustness/10-error-messages-name-internals.md)).
  `sql/plan:unsupported_clauses_test` requires a name for every JSqlParser
  expression, FROM item and set operation the audit does not cover.

- **`ORDER BY <ordinal>` used to parse and then silently not sort — fixed.**
  `ORDER BY 2 DESC` returned scan order, because the ordinal bound as an integer
  literal (a constant sort key, which the comparator can never use to separate
  two rows) rather than as the second output column. `GROUP BY <ordinal>` always
  resolved positionally; ORDER BY never got the equivalent treatment at any of
  its three binding sites — the plain sort (then below a `Project`), above a
  `Distinct`, and above a `Union`. All three now resolve through `LogicalBuilder.selectListOrdinal`, and
  an out-of-range position is a hard error (`ORDER BY position 5 is not in select
  list (size 2)`) instead of a no-op. Two shape rules the resolver inherits from
  `GROUP BY`, and one that differs: only a **bare** integer literal is an
  ordinal, so `ORDER BY +1` (a JSqlParser `SignedExpression`) is no position but
  a constant, which plans/robustness/23 refuses; an ORDER BY position **may** point at an aggregate
  (`SELECT a, SUM(b) ... ORDER BY 2` is standard SQL) where a GROUP BY position
  may not; and parens used to be clause-dependent, because JSqlParser drops them
  in `GROUP BY (1)` (a bare `LongValue`, so it *does* resolve positionally,
  despite what the old doc comment claimed) but keeps `ORDER BY (1)` as a
  `ParenthesedExpressionList`. Now that the binder accepts grouping parens the
  resolver strips them first, so both clauses agree and `ORDER BY (1)` is
  position 1 — which is also what Postgres and MySQL do, since their grammars
  drop a redundant paren before the positional check ever runs. Leaving the
  paren opaque there would have made `ORDER BY (1)` a constant sort key: a
  silent no-op, the exact bug this entry records fixing.

- **Layout invariance is a property of the window FUNCTION, not of "has a
  window".** The mode-agreement oracles compare result multisets across
  partition/batch layouts, so they may only run a query whose output multiset is
  layout-independent. `MetaQueryGen` used to exclude every windowed query from
  them, which left `WindowExec` — and the sharded window path, where the planner
  puts an `ExchangeExec` under it — checked by `Tlp` on a single fixed layout
  only. The distinction that matters is whether two rows TIED on the window's
  `ORDER BY` can get different values: `ROW_NUMBER`, `LAG`/`LEAD` and an
  aggregate over a `ROWS` frame can, while `RANK`/`DENSE_RANK` cannot (peers share
  a rank, and a rank depends only on the multiset of order-key values in the
  partition), and neither can an aggregate window with no `ORDER BY` (its frame is
  the whole partition) or one over a `RANGE` frame, the default with an `ORDER BY`
  included, whose frame takes every peer (until plans/robustness/20 RANGE ran as
  ROWS, and every running aggregate was tie-sensitive). `WinItem.tieSensitive` carries the classification and
  `MetaQuery.isLayoutInvariant` reads it, so the tie-insensitive shapes now flow
  through mode agreement and join commutativity. The `invariantWindows` coverage
  guard in `generatorCoversShapes` is what stops the blind spot returning.

  The classification is only as sound as the engine's peer test: while
  `WindowExec.sameKey` compared ORDER BY peers with IEEE equality, `RANK` over a
  `NaN` key WAS tie-sensitive, and the relations duly reported the disagreement
  (the `sameKey` entry above). Classifying a function as tie-insensitive is
  therefore a claim about the engine, not only about SQL.

- **The job runner's event loop waits for an event per task and per input,
  so every worker posts one whatever its work throws.** Each worker posted its
  event only after its work returned, and caught `NonFatal` throwables alone,
  so an `Error` (a `StackOverflowError` from a deep query, a `LinkageError`,
  an `OutOfMemoryError` on the task's own thread) ended it without one:
  `job.run()` waited in `LinkedBlockingQueue.take` for ever, with idle
  workers and nothing logged (plans/robustness/14). Now a worker catches
  every `Throwable` and posts in a `finally`. A stack overflow or any other
  `Error` fails its task; a failure of the JVM itself, any
  `VirtualMachineError` but a stack overflow, stops the run, since it can
  leave shared state half-written: no task starts after it (a worker reads
  the stop before it starts its task), each that had not started is
  `Skipped` saying so, and `JobResult.error` and `job.json`'s `errorMessage`
  name it. An input that runs out of memory loading is a failed input, as
  any other failure to load is (its warning says to stream it with
  `cache: false`). `oracle/DagSchedule`'s corpus throws a `LinkageError` from
  half its injected failures, so the property holds the loop to this.
- **`job.json`'s `runFile` follows the task's CONFIG, not its result.** The
  aggregate manifest indexes each task's full `_run.json`, and `JobSession`
  hydration follows that pointer to rebuild a finished run (timestamps, per-
  validation records, the output directory) — falling back to the compact
  summary when it is absent. `DataJob.writeJobRecord` used to derive the pointer
  from `TaskResult.outputPath`, which is `None` for a `Failed` or `Skipped`
  task even when that task has an `outputFile` and the runner stamped a record
  there (`writeFailedRecord` / `writeSkippedRecord` both do). So those records
  sat on disk unreachable from the manifest that exists to index them,
  contradicting `JobTaskSummary`'s own scaladoc. The pointer is now derived from
  `SQLTask.outputFile` (rendered, cloud paths excluded — those write no record),
  so it is present for every terminal status. Found by
  `fuzz/dag_scheduler_fuzz_test`.

- **A reopened task is the `TaskResult` its run returned, field for field.**
  `JobSession.stateFromRecord` rebuilds each task from its `_run.json`
  when a job directory is opened, and it used to get two fields wrong for every
  reopened run. It dropped the record's `enqueuedAt`, so the task came back
  enqueued at the epoch and `queueWaitMillis` was the start time in epoch
  milliseconds: the DAG canvas and the details panel showed every task of a
  reopened run "queued" for fifty-six years. And it gave a `Failed` or
  `Skipped` task its record's directory as `outputPath`, which the run reports
  as `None` (nothing was written), so the details panel said "Wrote to" a
  directory holding only the record, where the live run had said "Will write
  to". The output path now follows the record's status, as the runner sets it.
  A record from before records carried `enqueuedAt` still reopens at the epoch,
  and `TaskResult.queueWaitMillis` now reads the epoch as unknown (0), which its
  scaladoc already promised. Found by the `Hydration` oracle in
  `fuzz/dag_scheduler_fuzz_test`; regressions in `gui/job_session_test`.

- **"Newest first" compares whole instants.** `JobOutputLayout.detect` orders
  a multi-run directory by each `job.json`'s `finishedAt`, and
  `TaskRunRecord.discover` orders a task's partitions by each record's
  `writtenAt`. Both sorted on `toEpochMilli`, so two runs or two partitions
  inside one millisecond tied, and the tie fell to the directory listing's
  order — on APFS a hash order, not the name. The GUI's run picker then listed
  an older run first, and a task the manifest did not cover reopened from an
  older partition than the newest (`JobSession` takes the head of `discover`).
  A small job run twice in a row finishes both runs inside one millisecond,
  which is how the `Hydration` oracle found it. Both sorts now compare the
  `Instant`s themselves, which carry microseconds; regressions in
  `job/job_output_layout_test` and `job/data_job_test`.

- **A run record holds any string, half a surrogate pair included.** Every
  record is hand-written JSON, and the writers escaped the quote, the backslash
  and the control characters and put everything else in raw. Half a surrogate
  pair (what `SUBSTRING` leaves of a character past the Basic Multilingual
  Plane, and a task name or failure message can carry) is a character UTF-8
  cannot encode, so `Files.writeString` threw — and since a record write never
  fails a run, the task's `_run.json`, the job's `job.json` and the task's
  `_perf.json` were silently never written. The five copies of the escape (the
  two records and `JobFiles`' config writer in `job`, the perf record and its
  operator tree in `core/metrics`) are now one, `core/Json.escape`, which
  writes such a character as a `\u` hex escape that the one reader decodes
  back. Found by the `Hydration` oracle's adversarial task names; regressions
  in `core/json_test`, `job/data_job_test` and
  `core/metrics/metrics_collector_test`.

- **A failed validation's sample rows have a file of their own.** The runner
  names a sample `_validation-<slug>.csv` after the validation, and two
  validations whose names reduce to one slug (`a b` and `a.b`, or any two made
  of punctuation, which fall back to `validation`) wrote the same file: the
  second sample overwrote the first, so the first failure reopened with the
  second's rows. And a long name made a file name past the 255 bytes a file
  system takes, so the sample was never written and the record said there was
  none. The slug now keeps its first 100 characters, and one already taken by
  another failed validation of the task gets `-2`, `-3`, ... (the record's
  `sampleFile` names the file, so readers are unaffected). Found by the
  `Hydration` oracle's adversarial validation names; regressions in
  `job/data_job_test`.

- **A reopened task without its own record shows what survives, and says
  what does not.** `JobSession` used to rebuild a task whose `_run.json` was
  missing or unreadable — or that had none, a memory-only task — from
  `job.json`'s compact entry, which held no timestamps and no failed validation
  names: every timestamp came back at the epoch (a 0 ms duration) and a
  `ValidationFailed` task listed no failure, so every validation card read
  PASSED beside a VALIDATION FAILED status. It trusted a record that named
  another task (two swapped records showed each task as the other), preferred
  the entry to the task's own record when the pointer led nowhere, and said
  nothing in any of these cases. The user decided what it should do
  ([plans/robustness/15](../plans/robustness/15-what-a-reopened-run-shows-without-its-record.md)):
  `job.json`'s entries now carry the three timestamps and each failed
  validation's name and row count, so an entry rebuilds everything but the
  failing rows; only a record that names a task is that task's; a pointer that
  fails falls back to the task's own record of the same run; and the run log
  names every record that could not be used, and a run directory with no
  readable `job.json`. A `job.json` from before carries neither field, and a
  task rebuilt from it shows its duration and failed validations as unknown.
  Found by the `Hydration` oracle's corruption mode; regressions in
  `gui/job_session_test`.

- **Every input that fails to load is a warning, even one no task reads.**
  The scheduler fans an input's load failure out to the tasks that read it,
  which it skips, and to nothing else. An input no task reads (left declared
  after its last reader went, or a typo in an input nothing uses yet) has no
  one to fan out to, so its failure used to vanish: the run said `succeeded`,
  with no warning and nothing in `job.json`, though `onInputFinish` had seen
  the failure. The user decided
  ([plans/robustness/08](../plans/robustness/08-unconsumed-input-failure-is-swallowed.md))
  that every input that fails to load is a warning in `JobResult.warnings` and
  `job.json`, in declared order, whether or not a task reads it (a task
  skipped by two failed inputs names only the first in its reason, so the
  warnings are the one place both appear), and that a warning never fails a
  run: an unread input's failure leaves the run green, and its warning says no
  task reads it. Found by the DAG-scheduler fuzzer, whose generator then gave
  every input a reader, since an unread one's failure was invisible to its
  oracle; it now also declares an input no task reads, and `DagSchedule` holds
  the warnings to one per failed input. Regressions in `job/data_job_test`.

- **A task with no `outputFile` can feed downstream views and validations.**
  It could not until recently: `DataJob.materializeIfNeeded` threw
  `UnsupportedOperationException("v1 requires an outputFile ...")` whenever a
  memory-only task had a DAG dependent or a validation, even though `SQLTask`'s
  own scaladoc advertised memory-only feeder tasks. Worse, it threw at RUN time,
  from inside the worker, so half the DAG had already executed and every
  downstream task cascaded to `Skipped` — a structural mistake surfacing as a
  mid-run failure rather than at `DataJob.buildDag()` like every other one
  (cycles, unknown views, duplicate output paths). The limitation is gone: such a
  task's result is drained into a `MaterializedView` via
  `MaterializedView.fromQuery` and published like any other view. The trade is
  explicit — the whole result stays in heap for the rest of the run, the same
  deal `cache = true` inputs and materialized CTEs make — so a task that writes
  an `outputFile` still publishes by re-reading its own output rather than
  holding it twice. Found by `fuzz/dag_scheduler_fuzz_test`.

- **An `AggState`'s accumulator slot must match its spill format, per type.**
  `MinMaxState` keeps a typed extremum in one of three slots — `longCur`,
  `doubleCur`, or `currentBoxed` — chosen from the result `DataType`. `MIN`/`MAX`
  over a `BooleanType` column used to return NULL under spill (and the right
  answer off-spill) because `updateAt` stored the boolean boxed while
  `writeSelf`/`readSelf` wrote and read `longCur`: the restored state had
  `hasValue = true` and a null boxed value. Booleans now ride `longCur` as 0/1 on
  every path (update / merge / finish / serde), which also orders them the SQL
  way, FALSE < TRUE. Found by `mode_differential_fuzz_test`. When adding a type
  to any `AggState`, change all four paths together — the on-disk format is the
  only one a global aggregate never exercises, so the mismatch is invisible until
  a grouped query spills. `fuzz/metamorphic_fuzz_test`'s `agg-decomposition`
  relation is the general guard.

- **A CSV decoder reads ahead of the parser.** A `BufferedReader` over a
  decoder fills 8192 characters at a time, so bytes that are no text in the
  charset fail the read while the parser is still several lines before them.
  The parser therefore names only the file (`CsvRowParser.InvalidText`), and
  `CsvReader` finds the line by decoding the file again, chunk by chunk,
  counting line breaks up to the bytes that failed. `CsvByteParser` decodes a
  field only as it reads it, and fails the same way, so the message is the
  same whichever parser read the file.
- **A large CSV file is several partitions.** A UTF-8 file with ASCII
  separators past `read_partition_size_bytes` (64 MB) is read as ranges cut
  where rows start, a partition each (`CsvSplit`), so a job table that reads
  one as it is writes a part file per range, as one over a large parquet file
  writes one per ~256 MB of row groups; cap it with `maxPartitions`. A range's
  rows come in file order, and so do the ranges. Where a row starts cannot be
  read off the bytes near a cut (a quoted field may hold line breaks, and a
  quote in an unquoted field opens nothing), so each chunk is scanned from
  every state the parser could be in at its start and the states chained in
  file order; a range's first line is counted only when one of its rows fails,
  by counting the line breaks before it. A header is the first row that is not
  blank, and the blank lines before it are skipped with it, so with a header
  every range that starts before the header's row ends joins the first
  (`CsvReader.withHeader`): a later range read them, and the header, as rows.
- **A one-column CSV file writes a NULL as a blank line.** With the default
  null string a NULL is an empty field, and a row of one empty field is a blank
  line, so a reader that skips blank lines loses the row. Blank lines are rows
  in a one-column file and skipped in a wider one (where no written row is
  blank), and a column name that is empty is quoted, so a header is never a
  blank line. Whether a line is blank is the parser's to say (`blank`), whether
  it is a row the reader's, which knows how many columns the file has.
- **A malformed template expression used to stay in the text — fixed.**
  `TemplateRenderer` substituted what its pattern matched and left every other
  `{{ ... }}` as written, so a task filtering `WHERE CAST(day AS STRING) =
  '{{ today - 1d }}'` Succeeded with 0 rows, comparing against the template's
  own text, and an output path made a directory named `{{ today - 1d }}`; `{{
  today 5 }}` was read as `+ 5` "defensively", and a huge offset threw
  `NumberFormatException`. Now any `{{` left after substitution is an error
  naming the expression and the grammar, and an offset past a BIGINT or one
  that moves the time past what java.time represents is a clean error
  (plans/robustness/28). A `}}` alone stays text: nested JSON in a string
  literal ends that way, while `{{` never appears in JSON.
- **Job configs used to skip the keys they did not know — fixed.**
  `DirectoryJobLoader` read the keys it knew, each options reader read its own
  from one shared map, `ExecutionOptions` documented that "typos should fall
  back to the safe default", and the JSON parser kept a repeated key's last
  value. So a job with a typo in every config file Succeeded: `"formatt"` and
  `"partiton_by"` were skipped, `"delimeter": ";"` read `a;b` as one column,
  `"spill": "yes"` ran without spill and `"64MB"` as a threshold was ignored.
  Now an unknown key, a repeated one, an option its format does not read
  (`InputFilePath.optionKeys`, `OutputFilePath.optionKeys`), a value that is
  none of its option's (`OptionValues`: `true` or `false`, a whole number of
  1 or more, a charset the JVM has) and a format other than csv or parquet
  fail the load, naming the file, the key and what it takes. The checks run
  where an input or output is declared, so a job built in code, and the GUI
  through `JobFiles`, refuse the same (plans/robustness/27). The global
  metrics switch (`transformer.metrics.enabled` / `TRANSFORMER_METRICS_ENABLED`) is no config
  file and keeps its own reading.
- **A task's output and a CSV header used to repeat a column name — fixed.**
  Names match regardless of case, so `a` and `A` are one name, yet a task
  returning `SELECT a, a, b AS A` Succeeded and wrote three columns named a,
  and the task reading it failed with `Ambiguous column reference 'a' matches 3
  columns`, naming neither the task nor its columns; a CSV header `a,a,,B,b`
  loaded too. `Schema.repeatedName` finds such a name, and `DataJob` fails a
  task whose result has one before it writes, while `CsvReader.checkHeader`
  fails an inferred input's load on a repeated or empty header name; Spark and
  DuckDB rename them, this engine refuses rather than guess
  (plans/robustness/26). A query that is no task's result, a CTE included, may
  repeat names as SQL allows, and a reference to one is the ambiguity error.
- **A date or a timestamp past its column's range used to wrap — fixed.** A
  DATE is stored as an INT of days and a TIMESTAMP as a BIGINT of
  microseconds, but text is read into a `LocalDate` or an `Instant`, which
  reach much further, and narrowed with `toEpochDay.toInt` and
  `getEpochSecond * 1000000L`: `CAST('+999999999-12-31' AS DATE)` was
  `+466210-05-14` in a vector and the date itself on the row path, and an
  INT96 parquet day past the range another instant. Every narrowing now goes
  through `DateVector.epochDay` / `TimestampVector.epochMicros`, which fail
  naming the value, and a CAST checks its result (plans/robustness/25). The
  CSV reader already checked, but its timestamp product overflowed before the
  fraction brought the earliest microsecond back into range; the shared
  conversion borrows the second.
- **SQL's CAST used to read numbers with Java's grammar and CSV with a plain
  one — fixed.** CSV moved to plain decimals in plan 06; CAST kept
  `java.lang.Double.parseDouble` and its kin, so `CAST(' 5' AS DOUBLE)` and
  `CAST('5d' AS DOUBLE)` were 5.0, `'0x1p3'` was 8.0, Arabic-Indic digits an
  `INT`, and a string literal beside a number read the same way. Neither
  grammar checked a float's range: `'1e400'` was an infinity and `'1e-400'` 0,
  in a CAST and in a CSV column alike. `core/NumberText` is now the one grammar
  both read through, and a number the type cannot hold is none of its values
  (plans/robustness/24); `csv_fuzz_test`'s cast property holds the two readers
  to one answer, so a third grammar fails it.
- **A quote never closed buffered the rest of its range — fixed.** The byte
  parser read a row again from a fuller buffer until it held the row whole,
  doubling the buffer each time, with no limit, so a quote left open read the
  rest of the file into memory before the `never closed` error, and the text
  parser did the same into a `StringBuilder` (plans/testing/24, finding 6).
  A row may hold `maxRowChars` characters now, 64 Mi by default, an input's
  option (decision 6 (a), taken as recommended while the user was away, not
  yet confirmed): past them both parsers refuse it in the same words, naming
  the line of the quoted field open at its first character past the limit,
  else the line the row starts on. The byte parser counts a row's characters
  only once its bytes pass the limit, so a row within it costs a comparison.
  `csv_byte_parser_test` holds both parsers to one answer at every limit
  from 1 past each text's length, every buffer and cut.
- **A run record's unreadable reason named no file — fixed.** A `_run.json`
  or `job.json` that was no JSON, or held a time that is no instant, loaded
  as `unreadable: JSON parse error at position 40: ...`, naming no file;
  found by `csv_fuzz_test`'s mutation property (plans/testing/24, W8), the
  reason names the record now where its own words do not.
- **A script's encoding was each door's own — fixed.** `transformer query
  --file` on a Latin-1 file died with an uncaught `MalformedInputException`
  and a Java stack trace, `.read` of one said `Error: Input length = 1`, a
  byte-order mark failed a script by `--file` or standard input with a
  lexical error at line 1, column 1, and standard input's bytes that are not
  UTF-8 were each replaced by U+FFFD, so `printf "SELECT 'caf\xe9'"` answered
  `caf` and a replacement character with exit 0, where a CSV input fails on
  the same bytes (plans/testing/24, finding 3). Every door is `core/TextFile`
  now (decision 2 (a), taken as recommended while the user was away, not yet
  confirmed): `--file`, `.read`, standard input, a job's SQL and config
  files, the run records and the GUI's dialogs read UTF-8, a leading mark
  skipped and a bad byte refused naming the file, or standard input, and its
  offset. Bytecode rule R12 holds that nothing else reads a file or a stream
  as text.
- **Two JSON parsers that had parted — fixed.** The job module read its
  config files and run records with `job/Json.scala`, and the metrics read
  `_perf.json` with `core/metrics/JsonMini.scala`, a copy kept below the job
  module in the dependency graph: one refused a key written twice and the
  other kept the last, the second's comment said numbers read as a `Long`
  when they fit where both read a DOUBLE (a count past 2^53 lost digits),
  and both took Java's grammar for a number and its words for an error
  (`multiple points`, `For input string: "ZZZZ" under radix 16`), read
  `"\u-001"` as U+FFFF, accepted a raw tab inside a string, and overflowed the
  stack on 200,000 nested `[`. The bench tools held two more hand-rolled
  scanners. `core/Json.scala` is the one now (plans/testing/24, decision 1
  (a), taken as recommended while the user was away, not yet confirmed):
  RFC 8259's grammar and nothing else, every refusal `JSON parse error at
  position N` in its own words, nesting refused past 512 levels (a level is
  one stack frame of the parser and of the writer, measured on a 512 KB
  thread), a number kept as its text so a whole one reads back exact, a key
  written twice refused, and one escape for every writer. JSONTestSuite holds
  it (`core:json_test`): every file a parser must read is read but the two
  that write a key twice, which the decision refuses, each a `MANIFEST` line;
  every file it must refuse is refused at a position. A config file
  stricter JSON refuses fails the job's load as any malformed one did; every
  example's config and every record format the writer has had (plans/testing/30's
  fixtures) reads as before. `tools/mutation`'s reader of Bazel's build
  events stays its own, since that tool links nothing of the engine it
  mutates.
- **A template's quarter offset wrapped round — fixed.** `plusQuarters`
  multiplied the offset by 3 unchecked, so `{{ current_quarter +
  6148914691236517206 }}` moved the time by 2 months and rendered `1`, where
  the same offset of months was refused as past what a date can be; the
  product is checked now (`Math.multiplyExact`), and so is a variable's own
  offset added to the one written (`tomorrow + 9223372036854775807`). The
  renderer's tests used one instant, 2026-01-01, where the month, the day, the
  quarter, the week and the day of the year all render 1, so a variable
  showing another of them passed; they render every variable at six instants
  with offsets either way now, and README's table of variables is held to the
  renderer (plans/testing/24, W7).
- **A CSV column and a CAST read a timestamp by two grammars — fixed.** A CSV
  column read the JDK's `Instant.parse`, then `LocalDateTime.parse`, which read
  `2024-01-01T24:00:00Z` as the next day's midnight, `2024-01-01t12:00:00z` and
  `2024-01-01t12:00:00` (both case-insensitive) as noon, the leap second
  `2016-12-31T23:59:60Z` as `23:59:59`, and an offset with seconds
  (`+02:00:30`), and refused a zone after a time with no seconds
  (`2024-01-01T12:00Z`) and an offset of hours alone (`+02`); a CAST refused
  the first four and read the last two. `core/DateTimeText` is the one grammar
  both read through now, a CAST's own (plans/testing/24, decision 5 (a), taken
  while the user was away, not yet confirmed): **a CSV input that held one of
  the first four forms reads it no more**: an inferred column of them is a
  STRING, and in a TIMESTAMP column one fails the read naming it, while the
  last two are read. A CAST's space before the time stays its own, which a
  CSV field may not write. `csv_fuzz_test`'s cast property reads DATE,
  TIMESTAMP and DECIMAL text both ways, with a guard for each form.
- **A DECIMAL's text with a long exponent hung a CAST and a CSV read —
  fixed.** `CAST('1e100000000' AS DECIMAL(10,2))` and `'1e-300000000'` were
  still running after 90 s, a literal as the query bound and a CSV cell as it
  ran, and so was a wide-integer column whose value past the sample was
  `1e100000000`: the text was read as a `BigDecimal` and its scale set
  (`Decimals.fit`, `CsvValues.decimal`), which computes 10 to the exponent
  first. A DOUBLE cast and a number literal were refused at once. One cell
  could hang a job. `NumberText.decimal` now judges the text by its digits and
  exponent before any power of ten is computed: past the type's integer
  digits it is refused, below a tenth of the scale's last digit it is 0 (a
  CAST) or refused (a CSV column, which reads exactly), and otherwise at most
  the type's 38 digits and one more are read, so any text reads in time
  linear in its length (plans/testing/24, W1). `csv_fuzz_test`'s bounded
  property reads exponents of up to twelve digits as every numeric type
  within a time bound, so a reader that computes a power first fails it.
- **Names, functions and `UPPER` / `LOWER` used to depend on the JVM's locale
  — fixed.** Every name the engine matches without regard to case went through
  `String.toLowerCase()` or `toUpperCase()`, which read the default locale; under
  a Turkish or Azerbaijani one, `I` lowers to a dotless i and `i` uppers to a
  dotted I. So on such a machine `SELECT id FROM items` failed (`View 'items' is
  not registered`: the catalog had stored `Items` under a dotless i), as did `min(...)`, `sin(...)`, `CAST(x
  AS int)`, a template's `{{ ISO_DATE }}`, a task reading `Indexed` as `indexed`
  and parquet's `"compression": "gzip"`, while `UPPER` and `LOWER` answered
  differently. And `"part-%05d"`-style formats print a locale's own digits, so a
  locale with non-ASCII numerals named part files and `{{ current_month_pad }}`
  in them. Every such call now names `Locale.ROOT`, and
  `job/locale_independence_test` runs under tr-TR (six of its tests failed at
  the code before), and rule R1 of `bytecode/bytecode_rules_test` reads every
  module's compiled classes for the default-locale forms, so a new one fails
  the suite. The desktop GUI and the data viewer are held to case folding
  only, since their display text may format a number in the user's locale;
  they folded keywords and input names in the default locale until
  plans/testing/04 (below). See
  [plans/robustness/16](../plans/robustness/16-locale-dependent-names.md).
- **A `CASE`, `IF` or `COALESCE` used to evaluate every branch on every row
  — fixed.** `CaseExpr.evalVec` evaluated each branch's value over the whole
  batch before choosing per row, on the grounds that every `Expr` is side-effect
  free; but an expression can throw, so `CASE WHEN s = 'q' THEN CAST(s AS INT)
  ELSE 0 END` failed with `Cannot cast 'x' to int` though no row is `'q'`, and
  a decimal overflow on a row the `WHEN` excluded failed the query. `IF` and
  `COALESCE` evaluated every argument on both paths, `AND`, `OR` and a
  non-literal `IN` on the vector path. Each now evaluates an operand only where
  the answer needs it (`Operand.evalVec`, architecture §5a). The expression
  fuzzer missed it because its generator was total by construction, building no
  subexpression that fails on some rows and not others; it now builds exactly
  that, a CAST of a guard column under a conditional that keeps it off the rows
  it fails on, and requires a tree it built never to throw. Against the code
  before, it failed at seed 21. See
  [plans/robustness/17](../plans/robustness/17-case-evaluates-every-branch.md).
- **Integer arithmetic, `SUM` and narrowing CASTs used to wrap — fixed.**
  `2147483647 + 1` was -2147483648, `ABS` and unary minus of the smallest INT
  were negative, a `SUM` of large BIGINTs went negative, `CAST(3000000000 AS
  INT)` was -1294967296, and a CAST of a DOUBLE saturated at the type's limit
  with NaN read as 0: plain JVM arithmetic and `Number.intValue`. Each is now an
  `ArithmeticException` naming the operation and the type (`Integers` in
  `Ops.scala`), as a DECIMAL's overflow was. `SUM` keeps a 128-bit running sum
  and checks the true sum once, at the end: checking each partial sum would make
  `Long.MaxValue + 1 - 1` fail in one row order or partition layout and not in
  another. No fuzz property could see the wrap, since every mode and both
  evaluation paths wrapped alike; `ExactIntegers` now holds integer trees and
  SUMs over edge values to the exact answer worked out in `BigInt`, and failed
  at seed 0 at the code before. See
  [plans/robustness/18](../plans/robustness/18-integer-overflow-wraps.md).
- **A global aggregate fails on its data while its query is planned, not
  while it is drained.** `SqlEngine.execute` runs an aggregate with no GROUP BY
  eagerly (`HashAggregateExec.executeCollapsing`), so a `SUM` past a BIGINT
  throws from `execute` itself, where a grouped aggregate's or a projection's
  failure throws from the drain. A test that reads an exception around
  `execute` as a bind rejection and one around the drain as a failure on the
  data misfiles the first, and some failures on the data are
  `IllegalArgumentException`s, as a bind rejection is. The fuzz oracles run a
  query through `RelEngine.answer`, which takes both in one place and tells a
  failure on the data (`CleanRejection.isDataError`) by its message
  (plans/testing/15 W7, where `AggDecomposition` first met it).
- **RANGE frames, the default frame among them, used to run as ROWS —
  fixed.** `WindowExec.frameBoundsFor` mapped every bound to a row offset
  whatever the frame type, so `SUM(x) OVER (PARTITION BY g ORDER BY k)`, whose
  default frame is RANGE UNBOUNDED PRECEDING to CURRENT ROW, gave rows tied on
  `k` different running totals, in the order they happened to arrive, and
  `RANGE BETWEEN 1 PRECEDING AND 1 FOLLOWING` took one row each side, not the
  values within 1. The docs said RANGE "differs only when the ORDER BY has
  ties", which was false for offsets. Frames that select nothing by the kinds
  of their bounds answered NULL on every row, a frame on ROW_NUMBER was
  ignored, and `CURRENT ROW AND 2147483647 FOLLOWING` overflowed `r + k`: the
  first row's frame ran for minutes, every later one's was empty. Now RANGE
  takes peers and measures values (`frameBounds`), ROWS bounds are clamped long
  arithmetic, a running frame is aggregated in one pass, and the impossible
  frames are refused. The window property in `mode_differential_fuzz_test`
  works out each frame by SQL's definition in every layout; against the code
  before it failed at seed 2. See
  [plans/robustness/20](../plans/robustness/20-range-frames-run-as-rows.md).
- **Floats used to have three equalities — fixed.** `=` followed IEEE (`NaN`
  unequal to itself, `-0.0` equal to `0.0`), the sort and `RANK` followed
  `Double.compare` (`NaN` tied with `NaN`, `-0.0` below `0.0`), and GROUP BY,
  DISTINCT, PARTITION BY and join keys went by bit pattern (`NaN` with `NaN`,
  `-0.0` apart from `0.0`). So `fl JOIN fr ON fl.k = fr.k` matched four `NaN`
  pairs that `fl, fr WHERE fl.k = fr.k` rejected and missed two zero pairs it
  kept: one predicate, two answers, by which join the planner chose. The user
  chose Postgres's and Spark's rule: `Ops.floatCompare` (`NaN` equal to `NaN`
  and highest, `-0.0` equal to `0.0`) behind `=`, `IN`, ordering and the peers,
  and keys and hashes through `KeyCodec.floatKeyBits` / `floatKeyValue`.
  Parquet pushdown no longer pushes a float comparison with a zero or `NaN`
  literal, which a file's statistics order differently. No property saw it,
  since every join relation compared a hash join with another;
  `mode_differential_fuzz_test`'s key-equality property holds joins, groups,
  DISTINCT, UNION, PARTITION BY and RANK to `=`, and failed at seed 1 at the
  code before. See
  [plans/robustness/21](../plans/robustness/21-two-float-equalities.md).
- **JLine rewrites a line of SQL unless told not to.** Its `DefaultParser`
  takes `\` for an escape, and `LineReader` drops each one from the line it
  returns, so `'x\ty'` reached the engine as `'xty'`; and its history
  expansion reads `!` as an event, which `a != 1` is not. The shell's
  `StatementParser` escapes nothing (`isEscapeChar` false) and
  `DISABLE_EVENT_EXPANSION` is on. `ShellTest` sends both through.
- **`TerminalBuilder.streams(in, out)` makes a pty, not a dumb terminal.** JLine
  4 builds a `PosixPtyTerminal` that pumps the input through a real pty, echoing
  it, and a short input ends before the reader has read a line of it, so the
  shell saw only end of input. A test of the shell builds a `DumbTerminal`
  over its streams directly (`ShellTest.terminal`).
- **A pty of no size elides JLine's prompt.** Under a pty whose window size was
  never set (columns 0), JLine draws `transformer> ` as `>....`; a terminal
  always has a size, a test pty may not, so a driver sets one (`TIOCSWINSZ`).
- **Java's `user.home` is the account's home, not `$HOME`.** A run of the
  shell with `HOME` pointed at a scratch directory still writes
  `~/.transformer_history`; pass `-Duser.home=...`, or `Shell.run`'s `history`.
- **JLine's native terminal providers warn on newer JDKs.** Its `jni` and `ffm`
  providers call restricted methods, which JDK 24 (JNI) and 22 (FFM) warn of
  without `--enable-native-access`; `Shell.systemTerminal` asks for `exec`
  first on macOS and Linux, which runs `stty` and loads no native code, so only
  Windows loads JLine's native library.
- **A `PrintStream` swallows a closed pipe.** Java ignores SIGPIPE, and a
  `PrintStream` catches the `IOException` a write into a pipe whose reader has
  gone (`| head`) raises, keeping only `checkError`'s flag; so `transformer
  query --format csv "SELECT * FROM big" | head` went on reading every row,
  minutes for polymarket's 326M-row day. `Io.printing` asks `checkError` before
  each batch it prints and stops the statement as Ctrl-C does; a table and
  markdown of several partitions, which print only once every partition is
  read, ask it before they read (`Io.stopIfClosed`), so a script piped into
  `head` stops at its next statement.
- **A parquet string column's intern cache had no bound.** Its keys are slices
  of page buffers, so a column whose values never repeat (a JSON document per
  row) kept every value of a row group and every page of it: polymarket's
  snapshots ran out of a 4 GB heap on a three-group aggregate. The reader now
  caches nothing: a dictionary's values are converted once a chunk, and a
  PLAIN page's strings are each their own (architecture §3c).
- **A stopped query finishes the work that holds its rows.** Ctrl-C in
  `transformer query`'s shell sets `ExecutionOptions.stopped`, which every scan
  asks before each batch (architecture §3g); a sort merging what it read, or a
  probe of a batch already read, runs to its end first. Stopping only the
  thread that prints, as the shell first did, left the query's pool tasks
  running after the prompt returned: a three-way self-join ran the JVM out of
  heap a few seconds after Ctrl-C and took the shell with it.
- **Held: a scan served more than one batch after the stop, once, under a
  heavy load.** `QuerySessionTest.cancellingStopsTheEnginesScansAtTheirNextBatch`
  cancels when an endless three-partition table has served its fifth batch
  and allows three more, one a partition; under `--config=verify` at a load of
  68 to 100 (124 at its peak, another project's builds) it saw 13, at 1e42a09,
  whose plans/testing/34 commits changed nothing on its path. Ten runs of
  `cli_test` under `verify` at a load of 24, and the configuration again at
  43 to 55, were green. Whether a scan or a drain reads past the stop when its
  threads are starved, or the test's bound is too tight for such a load, is
  held for the user.
- **A bounded queue between the pool and a consumer is 02b again.** The
  obvious way to read a result's partitions in parallel and print them in
  order is producer tasks putting batches into an `ArrayBlockingQueue` that the
  printing thread takes from. In JDK 21, `ArrayBlockingQueue`'s and
  `LinkedBlockingQueue`'s `put` and `take` wait in
  `AbstractQueuedSynchronizer.ConditionObject.await`, and `SynchronousQueue` in
  `LinkedTransferQueue`, and both call `ForkJoinPool.managedBlock` on a pool
  worker: a slow consumer (a terminal, `| less`) parks a worker per producer,
  and the pool makes spare threads for them, plans/bugfixes/02b's wedge.
  `ParallelDrain` has no producer that waits: a fill reads a bounded chunk and
  returns, and the consumer submits the next as it takes one (architecture §3,
  conventions.md). Its partitions are claimed before any is read
  (`ExecutedQuery.claim`): a failed read closes every partition no one has read
  yet, and one a fill was about to read could be closed under it, its end read
  as the partition's.
- **What `transformer query` still does on one thread.** Every format's text
  is made on the statement's thread, so CSV, JSON and the other ordered
  formats gain only the decoding the pool takes off it: CSV of a 326M-row
  orderbook day is bound by its text. A one-file `COPY` and `--output` encode
  there too (`PER_PARTITION_OUTPUT true` writes a file a partition on the
  pool instead). A partition's own batches are read in order, one fill after
  another; work inside `execute(p)`, such as a sharded breaker's per-shard
  build, runs as the engine runs it; and `DataJob.runValidations` reads a
  validation's result through `batches`.

## Wrong answers the I/O properties found (2026-10-14, all fixed)

Plan 06 put the file formats under property-based tests (`fuzz/parquet_fuzz_test`,
`fuzz/csv_fuzz_test`), and what they and the probing around them found is fixed
and pinned by named regressions (see [testing.md](testing.md#test-inventory)):

- **Parquet pushdown dropped rows** the predicate kept: a string range against
  a literal past U+D800, and a negative bound on an unsigned 8- or 16-bit column
  (see "A parquet file orders its statistics in its own way" above).
- **A NULL in a one-column CSV table vanished**, written as a blank line the
  reader skipped, in a job's re-read for its downstream tasks too.
- **An empty string read back as NULL**, and so did a string equal to a custom
  null string: both wrote as the bare null string. NULL is now only the
  unquoted null string, and the writer quotes a value that equals it.
- **A BINARY column could not be read back** from the Base64 the writer writes.
- **The writer did not escape a separate escape character**, so `a\b` came back
  `ab` and a quoted value ending in the escape ran into the next field.
- **A delimiter or quote past ASCII crashed the writer**
  (`ArrayIndexOutOfBoundsException` from a 128-entry quoting table).
- **A job re-read its CSV output without the `escape` option**, and **a CSV
  output of no partitions wrote no file**, so the task feeding a downstream one
  failed with `No CSV files matched`.
- **Malformed CSV read silently**: an unclosed quote took the rest of the file
  into one field, a long row lost its extra fields and a short one was padded
  with NULLs. Each now fails naming the file and line.
- **Characters were replaced silently**: the writer printed `?` for one its
  charset lacks, and the reader U+FFFD for bytes that are no text. Both fail.
- **A byte-order mark began the first column's name.**
- **CSV inference typed `1.5` and `true` as a BOOLEAN** and read 1.5 as false:
  its ladder widened past types that cannot read each other's values. And a
  later value that did not fit (past the 1000-row sample, or in a later file)
  threw a bare `NumberFormatException`, or in a BOOLEAN column read as false.
- **A declared DECIMAL kept CSV text's own scale**, so a column held values
  wider than its type, which a parquet write then refused.

## Known wrong answers from the 2026-09-10 audit (all fixed)

An audit of the surfaces the fuzzers cannot reach, executed against
`SqlEngine` at commit `d4bb409` rather than inferred, found three clusters of
wrong answers. All three are fixed, each described above: SQL clauses the
binder silently dropped (see "A clause the binder does not read used to
vanish"), byte-array and decimal comparison (see "Byte arrays, decimals and
BIGINTs past 2^53 used to compare wrongly"), and the parquet reader's
timestamp units, decimals and other annotations (see "A self-consistent
round-trip cannot catch a wrong reading of an external format" and "Every
parquet annotation is decided"). Plans, evidence and repro SQL are in
[`plans/robustness/`](../plans/robustness/README.md).

All three clusters hid for the same reason, and it is the lesson to carry: the
fuzz generators render SQL from their own typed AST (so the corpus is exactly the
supported grammar), `DataGen.ColumnTypes` and `ExprGen.GenTypes` listed six of
the engine's ten `DataType`s, and every file-format fixture was written by our
own writer. Plans 04-07 in that directory close those three holes; plan 05's
frontend fuzzer closed the first, and found the defects in the next section.

## Defects the frontend fuzzer found (2026-10-04, all fixed)

`fuzz/frontend_fuzz_test` writes SQL text rather than rendering an AST, which is
the only way a corpus reaches the frontend's failure paths (see "Generator-
rendered SQL covers only the supported grammar"). Its campaigns and the probing
around them found five families, each recorded in a plan and named in the
fuzzer (a `CleanRejection.Defect`, a `SyntaxEquivalence` known disagreement, or
a `knownPlan` in `SqlTextGen.BeyondTheTable`) with a repro that fails the suite
once the defect is gone. Messages that named the engine's internals
([plans/robustness/10](../plans/robustness/10-error-messages-name-internals.md)),
functions and conditions that bound over types they cannot take
([plans/robustness/11](../plans/robustness/11-functions-bind-over-arguments-they-cannot-take.md),
see "A condition is a BOOLEAN" above), and text the parser accepted and the
binder never saw
([plans/robustness/12](../plans/robustness/12-text-the-binder-never-sees.md),
see "JSqlParser drops text" above), and literals and names read as JSqlParser
keeps their text (`'it''s'` was five characters, `"a"` named no column, an
integer past BIGINT was a raw `NumberFormatException`, `1e400` was `Infinity`;
[plans/robustness/13](../plans/robustness/13-literals-are-read-as-written.md),
see "JSqlParser keeps a literal's text" above), and deep or unbalanced SQL,
whose worst case hung a job for ever with no error (a ~2500-term expression
overflowed the binder's stack, and the job runner waited for the `Error`'s
task; three unclosed parentheses made a parse error take seconds and four ran
the parser into its time limit;
[plans/robustness/14](../plans/robustness/14-pathological-nesting.md), see
"Every walk over a parsed statement recurses" and "The job runner's event loop"
above) are all fixed. `CleanRejection.Defect` and
`SyntaxEquivalence.KnownDefects` are empty, and `BeyondTheTable` holds no
`knownPlan`.

## Defects the third audit found (2026-10-31, all fixed)

The third audit ran the engine against SQLite on generated queries in the
dialect both share (a deterministic wrong answer agrees with itself in every
mode, so only another engine sees it), in default, spill and sharded modes,
and probed windows, aggregates, joins and scalar expressions by hand. The
operators themselves came out clean; the defects were in the binder, the
planner, a few functions and the spill directory. Details and repros are in
[plans/robustness/30](../plans/robustness/30-third-audit.md). The pitfalls
worth carrying:

- **A name the binder gives a slot must not be a name a query can write.** The
  aggregate output named its aggregates `_agg0`, `_agg1`, ... and found each by
  that name, so a column of the input named `_agg0` was taken for the first
  (`SUM(x)` over `GROUP BY _agg0` returned the key), and `HAVING _agg0 > 1` read
  the hidden SUM. Slots are addressed by position now, the names avoid every
  GROUP BY key's, and a column in an aggregate query resolves in the input.
- **A GROUP BY key matched by its text misses its other spellings.** Matched
  as a whole SELECT item by `canonicalSql`, a key written inside a larger
  expression (`UPPER(s) || '!'` over `GROUP BY UPPER(s)`, `HAVING a % 2 = 1`),
  with its table (`t.a + 1` over `a + 1`), or beside another key in
  parentheses (which JSqlParser keeps only then) was refused. The binder now
  asks at every node whether the bound expression is a key.
- **An operator that reads an expression twice must not be given one that
  reads `RAND()`.** An exchange read a GROUP BY or PARTITION BY key to route a
  row and the breaker read it again in the shard; grace-hash and window spill
  read a key to choose a bucket and again inside it; a simple CASE read its
  operand once per WHEN and BETWEEN read its operand twice. `Expr.readsRandom`
  keeps such keys off those paths, and `SwitchCaseExpr` / `BetweenExpr` read a
  RAND() operand once. A sort read its keys at every comparison, so over a
  DISTINCT or a set operation, where the sort reads an `ORDER BY RAND()` key
  itself (a plain SELECT's binder computes it in a column below), its
  comparator answered differently each time and TimSort refused it ("Comparison
  method violates its general contract!") or returned rows in no order. A sort
  and a top-n now read each key once a row (`SortLayout`) and keep it, in a
  spilled run too; `sort_exec_test`'s `aKeyThatReadsRandIsReadOnceARow` holds
  them to it.
- **A sort evaluates a computed key on every row it reads, at once.** It
  evaluates a key that is not a column once a batch, as the row arrives, and
  never again. So a key that fails on some row fails the sort, even one of a
  single row, which no comparison would have read (the sort that evaluated
  keys at each comparison never compared a lone row); a top-n has always read
  every row's keys.
- **Java counts UTF-16 chars, SQL counts characters.** `String.length`,
  `substring` and `trim` (which also strips every char up to U+0020) are not
  SQL's LENGTH, SUBSTRING and TRIM; half of a surrogate pair is no text: a
  spill or a parquet file writes it as `?`, and `CsvWriter` refuses the write,
  naming its row and column; `Pattern.quote` of half a pair matches nothing, so
  a LIKE pattern holding an emoji matched no string. So a STRING never holds
  one (decision 2 of plans/testing/17, taken overnight as recommended, not yet
  confirmed by the user): where one can come in it is refused, a string
  literal (SQL passed through the Scala API as a Java string) at bind time and
  a view built in Scala, a `MaterializedView` when it is built and a
  `CatalogView` of one's own when a scan reads it (`stringsAreText`, which the
  readers and `MaterializedView` say for themselves); no reader gives one, and
  no function makes one of text, so no writer meets one, and
  `--config=verify` flags one at the operator that emits it. The SQL fuzzers'
  `TextPool` draws no half pair.
  String ORDERING is still UTF-16 (see the parquet pushdown entry above).
- **Java's `toUpperCase` and `toLowerCase` map case in full; SQL's `UPPER` and
  `LOWER` map one character to one.** The full mapping turns a sharp s
  (U+00DF) into `SS`, the ligature fi (U+FB01) into `FI` and a capital I with
  a dot above (U+0130) into `i` and a combining dot, so a string's length
  changed under `UPPER`, and `UPPER(s) LIKE UPPER('SS')` matched a sharp s
  that `s ILIKE 'SS'` did not, while `ILIKE`'s regex (`CASE_INSENSITIVE |
  UNICODE_CASE`) compares one character with one. `Funcs.upper` and
  `Funcs.lower` apply `Character.toUpperCase` / `toLowerCase` to each code
  point, Unicode's simple mapping (plans/testing/15, decision 2). What remains:
  a regex folds a character as the small form of its capital, so `ILIKE`
  matches a dotless i (U+0131) and a dotted capital I to `i`, where `LOWER`
  keeps the dotless i and `UPPER` the dotted capital, which is held for a
  decision (plans/testing/15, finding F1). The frontend fuzzer's ILIKE spelling
  shape records it as a known disagreement that applies only where the case's
  text or `t.s` holds such a letter (`SyntaxEquivalence.Known.onlyWhere`,
  `TextPool.unpairedCase`), so a split of any other kind still fails.
- **JSqlParser reads `{d '...'}` through `java.sql.Date.valueOf`, which rolls
  `2026-02-30` over to March.** `SqlParser.escapeLiteralText` reads the
  literal's token text, which goes through the same strict CAST `DATE '...'`
  does.
- **A guard that decides on estimates states guesses as facts.** The nested-loop
  guard refused two one-row filters over 60,000-row tables as joining "6000
  rows to 6000"; its first rule now reads proven counts only. A comma join's
  WHERE equality stayed above the join, so the join was a nested loop the
  guard refused, asking for an ON the comma cannot take.
- **The spill sweep deleted by name prefix beside its own directory.** It
  removed every entry of `java.io.tmpdir` starting `transformer` but its root,
  the jaffle example's output directory among them, and each JVM's exit
  deleted the shared root under any other JVM spilling into it.

## Defects the SQL logic tests found (2026-11-01, all fixed)

The sqllogictest runner (`slt/slt_test`, [testing.md](testing.md#sql-logic-tests))
replays every query of a script under its verification modes (eleven when
these were found, thirteen since plan 05 added the printed plan), and the
[whole-suite configurations](testing.md#whole-suite-configurations) rerun every
test at a batch capacity of 1 and 2 rows, sharded, on one thread and in a
hostile time zone and locale. SQLite's sqllogictest corpus, whose answers five
engines agreed on, returned no wrong answer; the defects were in spill, CSV
globs, the parser, the nested-loop guard and the desktop GUI. Details are in
[plans/testing/04](../plans/testing/04-sql-logic-tests-and-whole-suite-configurations.md).

- **An aggregate with no GROUP BY keys spilled.** Its partial aggregate checked
  the spill threshold like a grouped one, so it wrote its one state to disk and
  read it back, and with no aggregates either (`SELECT 1 FROM t GROUP BY ()`)
  that state had no columns, which parquet cannot hold: every spill failed with
  `Cannot write a schema with an empty group`. Such an aggregate never spills
  now. Found by `slt_test`'s spill mode.
- **CSV inference read the glob's first file alone.** A first file holding a
  header and no rows, which is what a writer leaves for an output partition
  that held none (a sharded GROUP BY of two groups across four shards writes
  two), typed every column STRING, so the next job's `SUM(customers)` was
  refused and an `ORDER BY` of the column would have sorted numbers as text; a
  two-row first file decided every later file's types. The sample is the first
  rows of the files in glob order (the user's choice). Found by the `sharded`
  configuration, through the data viewer's three-job fixture.
- **A later CSV file's header was dropped unchecked**, and its fields read in
  the first file's order, so a file that wrote its columns in another order
  read each value into the other column, silently when the two had one type.
  Each file is read by its own header's names, as parquet globs are, and one
  naming other columns fails (the user's choice).
- **An empty IN list was accepted.** JSqlParser reads `x IN ()`, which standard
  SQL and Postgres refuse, and it ran: `1 NOT IN ()` TRUE but `NULL NOT IN ()`
  NULL, though a list of nothing holds neither. It is refused (the user's
  choice). Found by SQLite's corpus, which allows the empty list.
- **JSqlParser 5.0 could not parse four parentheses deep inside a call**
  (`COALESCE((((a > 1))), FALSE)`), which generated SQL writes; 5.2 can (the
  user's choice to upgrade). It also parses TRUE and FALSE as literals
  everywhere, reads the NOT of a one-argument call's argument as SQL does
  (`COUNT_IF(NOT f > TRUE)`, which 5.0 misread and the binder refused), and
  adds clauses the rejection pass refuses (`PREFERRING`, `TABLESAMPLE` after a
  query, `AS MATERIALIZED`, a CTE that changes a table, `ON OVERFLOW
  TRUNCATE`, `TABLE` before an argument, `IS UNKNOWN`). Not 5.3: it parses
  deep CAST and IF nesting a hundred times faster, but refuses seventeen
  nested parentheses around a value, which 5.2 reads at any depth the
  engine allows.
- **No JSqlParser version parses two signs in a row** (`SELECT - -3`,
  `20 / - - 96`), and it said `Encountered unexpected token: "SELECT"`. The
  refusal now names the signs and says to write `-(-3)`. A sign after an
  operator's, `5 - -3`, is one sign and was always read.
- **The nested-loop guard's bound stopped at a join on an equality.** The
  guard sized such a join with the cardinality estimator, which sizes a
  pairing below it as the pairing's larger side, so `FROM a, b, c, d WHERE
  a.k = c.k` over four 1000-row tables passed: `a` with `b` pairs a million
  rows, the join with `c` keeps them, and `d` makes a billion. A join on an
  equality is sized from its sides' bounds now. Found by SQLite's
  `select5.test`, joins of 4 to 64 ten-row tables each written in three
  orders: 308 of its 732 queries were let through to pair more than 25
  million rows, up to 10^23, and the file never finished; 521 are refused
  now, none of the rest pairs more than ten million, and the file runs in two
  and a half minutes, though two joins of 21 and 25 tables still run a 2 GB
  heap out at ten million wide pairs (the collapsing path held them all,
  which the pairing path no longer does).
  Plan 05 then ordered joins by their equalities (`JoinOrder`), and all 732
  run, in under six seconds.
- **The desktop GUI folded case in the JVM's locale.** Under a Turkish one,
  where `I` lowers to a dotless i, the SQL highlighter read `PARTITION` and
  `INT` as `partıtıon` and `ınt`, no keyword and no type; the task panel and
  the DAG matched an input's name against the job's lowered names in it, so an
  input named with an I showed no task using it; vim's Ctrl-I arrived as
  Ctrl-ı; and the block caret's CSS printed `1,50px`, which CSS cannot read.
  Every case fold names `Locale.ROOT` and the CSS is formatted in it, and rule
  R1 (desktop) of `bytecode/bytecode_rules_test` reads the GUI's and the
  viewer's jars for case folding. Found by `--config=zone`, through the highlighter's test, with two
  tests that folded or printed a parquet type name in the default locale.

## Defects the plan round trip found (2026-11-01, all fixed)

Printing every plan as SQL and binding it again (`PlanSql`, `PlanRoundTrip`,
[architecture.md](architecture.md#plans-as-sql)) holds the binder to its own
output, over every slt script and every query generator. Details are in
[plans/testing/05](../plans/testing/05-plans-as-sql.md).

- **The binder kept an aggregate per spelling.** It keyed each aggregate and
  window function by its text, so `COUNT()` and `COUNT(*)`, `SUM(a)` and
  `SUM(t.a)`, or a window written twice with and without a table, were a slot
  each and computed twice. The answers were right, but the printer writes one
  spelling of each, so the printed query bound to a plan with one slot fewer.
  Each is now computed once, its spellings reading one slot by their text.
  Found by `plan_roundtrip_fuzz_campaign` on a frontend mutation, `SELECT s,
  COUNT() FROM t GROUP BY s ORDER BY COUNT(*), s` (`COUNT()` is now refused,
  below).
- **An IN list of nothing but NULLs lost its type** (2026-11-24). The binder
  folds each NULL of an IN list into a NULL of the list's type (decision 1
  (a) of plans/testing/27), and the printer writes a NULL bare, which the
  list's other operands type again; `CAST(NULL AS FLOAT) IN (CAST(NULL AS
  FLOAT))` has no other operand, so it printed as `NULL IN (NULL)`, a list of
  no type. The answer was the same, NULL. Its left side now prints as the
  cast, `CAST(NULL AS FLOAT) IN (NULL)`. Found by the closing nightly's
  `plan_roundtrip` campaign at seed 20261124008634; `PlanSqlTest` holds it.

## Defects the agreed corpus found (2026-11-02, all fixed)

Running the fuzz generators' queries through Postgres, DuckDB and the engine
under every verification mode
([plans/testing/14](../plans/testing/14-multi-engine-generated-corpus.md))
found one defect no other check had, in the printer rather than in an answer:

- **The plan of a BETWEEN over two DECIMAL types did not bind back.**
  `d2 BETWEEN d18 AND i` over a `DECIMAL(9,2)`, a `DECIMAL(38,18)` and an
  `INT` compares its three operands as the one DECIMAL that holds them all,
  `DECIMAL(38,18)`, and binds as `d2 >= d18 AND d2 <= i` with each operand
  cast to it. `PlanSql` leaves its casts to a DECIMAL to the binder, so it
  printed the two comparisons bare, and bound again each compared its own
  pair, `d2 <= i` as a `DECIMAL(12,2)`: another plan, so the `reprinted` modes
  failed the query and `EXPLAIN` printed SQL that did not bind back to its
  plan. The answers were the same, a DECIMAL comparison being exact at any
  type. The printer now writes that expansion as the `BETWEEN` it came from
  where its operand is cast to a DECIMAL (`PlanSql.DecimalBetween`), which
  binds to the same casts; two comparisons written over one operand with no
  such cast stay two. Found on 8 of the decimal feature's first 600 queries,
  each a `BETWEEN` the corpus's own decimal producer draws over columns of two
  decimal types and an integer; `types/decimal.test` and `PlanSqlTest` hold
  it.

## Defects the literature oracles found (2026-11-02, all fixed)

The relations of [plans/testing/16](../plans/testing/16-literature-oracles.md),
borrowed from the database-testing literature, each hold the engine to an
answer it should give by construction:

- **The plan of a CAST of a condition did not parse.** `SELECT CAST((a = b)
  AS VARCHAR) FROM t` binds, and `PlanSql` printed its plan as `CAST(t.a =
  t.b AS VARCHAR)`, which JSqlParser does not read, so the `reprinted` modes
  would fail such a query and `EXPLAIN` printed SQL that did not parse. The
  same held for an operand that is an IS NULL, an IN, a LIKE, a BETWEEN, an
  AND or an OR. A CAST's operand that binds looser than a concatenation now
  prints in parentheses. Found by the `rewritten` slt mode, whose rewrite
  wrapped a boolean under a CAST in a form that cannot change its value;
  `PlanSqlTest` holds it.
- **With metrics on, a sharded plan ran unsharded.** A join, an aggregate, a
  DISTINCT and a window run per shard when the planner put an exchange under
  them, which each told by its child's class; with metrics on, that child is
  the wrapper that meters the exchange (`MeteredPlan`), so each ran on one
  partition, reading every shard: the same answer, the parallelism the
  exchange was there for gone, and the metrics describing a plan no run
  without them takes. Each now sees through the wrapper (`ExchangeExec.feeds`).
  Found reading a join's path off its plan for plan 16's forced-plan guard;
  `ShardedModeFuzzTest.metricsLeaveAShardedPlanSharded` holds it.
- **The nested-loop guard sized an outer join smaller than the inner join it
  holds** (decision 3 of plans/testing/16, taken overnight as recommended,
  not yet confirmed by the user). The guard counted a join on an equality as
  the estimator sizes it to pick a build side, a LEFT or RIGHT join by its
  preserved side, so `a CROSS JOIN d LEFT JOIN b ON a.k = b.k CROSS JOIN c`
  over 10, 10, 300000 and 100 rows ran while its INNER JOIN, which pairs no
  more rows, was refused: a restriction of a query refused where the query
  ran. Under a grouping the same: a CTE grouping a LEFT JOIN beneath two
  CROSS JOINs ran where its INNER JOIN was refused. The guard now counts a
  join on an equality by its larger side whatever its kind, both sides for
  FULL, under an aggregate or a union too, so it refuses the outer join
  where it refuses the inner one; the estimator's `joinEstimate`, which picks
  build sides, is unchanged. Found by CERT's guard rule
  (`fuzzCertOverJoinShapes`, seed 2 before the change); `JoinSwapTest`'s
  `anOuterJoinCountsNoFewerRowsThanTheInnerJoinItHolds` holds it.

## Defects the whole-suite runtime checks found (2026-11-02, all fixed)

`--config=verify` ([plans/testing/17](../plans/testing/17-whole-suite-runtime-checks.md),
`core/BatchInvariants`) checks every batch every operator emits against the
schema it declares, so a value its type cannot hold fails where it was made:

- **A UNION ALL's right side kept its own column names.** `UnionExec` passed
  the right side's batches through as they were, so they named the right
  side's columns where the union names the left's, and `CsvWriter`, which
  checks each batch's names against the output's, refused `SELECT a AS x
  FROM t UNION ALL SELECT k FROM u` ("Batch schema Schema(k:int?) does not
  match writer schema Schema(x:int?)"), in a job and in `transformer query
  --output` alike; a parquet output, which reads by position, wrote it. The
  union now relabels the right side's batches with its own schema, the same
  vectors. `SqlEngineTest.aUnionAllsBatchesCarryItsNamesAndWriteAsCsv`.
- **`ABS(NULL)` was a DOUBLE vector under a column declared NULL.** The
  vectorized ABS chose its output vector by the result type, with DOUBLE for
  every type it did not name, NULL among them. Every value was NULL, so no
  answer changed. `SqlEngineTest.absOfNullIsANullColumn`.

`--config=leaks` (`core/LeakAudit`) reports at each test JVM's exit what it
left open, and the close protocol (architecture §3h, decision 4) releases it:

- **A query its consumer stopped reading held what it had opened.** A
  parquet partition closed its file only once its last row group was read, a
  CSV partition only when it found no next row, and a spilling operator's
  directory went only when its output was drained, its shutdown hook covering
  the rest. So `LIMIT` (which stopped pulling), a query that failed or was
  stopped part way, and the data viewer's preview (`RowSample.of`, which
  reads the first rows of a partition) left files open until garbage
  collection and spill directories until the JVM exited, which in the GUI,
  the viewer or the `transformer query` shell accumulates. `sql/exec:closing_test`
  holds each case to the JVM's open file count and its spill directory.
- **A failed fan-out returned before its other tasks ended.**
  `Scheduler.submitAndAwaitAll` threw at the first failure, so a sort's or an
  aggregate's other partitions went on reading their inputs, and spilling into
  a directory, after the query had failed. It now waits for every task, then
  throws the first failure.
- **A CSV writer whose header could not be written left its staged file open,
  and on disk.** The header is written as the writer is made, after its staged
  file is opened; a column name the charset cannot encode threw there, and the
  partitioned write, which aborts the writers it has, never had this one.
  `CsvWriterTest.aHeaderTheCharsetCannotEncodeLeavesNoStagedFile`.
- **The tests' spill isolation held for the first test of a JVM only.** The
  spill directory is read once per JVM (`Spill.baseDir`), so the per-test
  `transformer.spill.dir` that fourteen test classes set in `@Before` moved
  nothing after the first, and their `@After` deleted the directory the next
  test spilled into. Bazel sets `java.io.tmpdir` to each target's own
  `TEST_TMPDIR`, under which the default spill directory already lies, so the
  tests set nothing now, and their `@After` checks that no operator's
  directory is left (`Spill.operatorDirsLeft`) rather than deleting it.

## Defects the opt-in checks found (2026-11-10)

The 2026-11-09 survey ran every whole-suite configuration again, for the
first time since the round-3 merge
([plans/testing/20](../plans/testing/20-opt-in-checks-run-and-are-recorded.md)):

- **Every window failed at a batch capacity of 1.** A window holds its rows
  as a sort does, in chunks of a batch's capacity, each row named `chunk <<
  SortRun.Shift | row` in a non-negative `Int`, and refuses more chunks than
  those names tell apart. The limit was `1 << (31 - SortRun.Shift)`: at a
  capacity of 1 the shift is 0, and `1 << 31` is `Int.MinValue`, so every
  window query failed whatever it read, no rows included, with `a window holds
  at most -2147483648 chunks of rows a partition`. README's Settings table
  documents a capacity of 1 and `--config=batch1` runs the suite at it, but
  b0f1742 (2026-11-08), which brought the limit in, ran the default suite,
  jaffle and polymarket and no configuration; the survey's `batch1` run
  failed seventeen targets on it, its message 1,697 times in the log, where
  the suite is green at capacity 1 with the limit fixed. `WindowExec.maxChunks`
  gives the largest `Int` at a shift of 0
  (`WindowExecSpillTest.aWindowHoldsAsManyChunksAsItsNamesTellApart`), and
  `sql/exec:window_exec_batch1_test` runs the window tests at capacity 1 in
  the default suite, so the default suite fails if it returns. The same
  arithmetic held in `SortRun.MaxRows`, which computes in a `Long` and caps
  at the largest `Int`, and in `TopNExec.SlotShift`, which a top-n's own row
  limit sets, not the capacity. The failing windows also left the spill
  directory of the first one that had spilled, which every later test's
  check then reported: a failure path plans/testing/26 owns.
- **The spill-on jaffle guard ran with spill off.** `JaffleRegressionTest`
  set `transformer.macro.force_spill` (and `transformer.metrics.enabled`)
  inside each test method, but `DataJob.forceSpill` and
  `MetricsCollector.globalDefault` are read once a JVM, when their objects
  load. JUnit ran the spill-off method first, so the spill-on method ran with
  `DataJob.forceSpill` false in every iteration (printed on 2026-11-10: the
  property `true`, the flag `false`) and was compared with the spill-on
  baseline, which had not spilled either: captured on 2026-05-20, it has
  every spill counter at 0. The guard is two targets now, each JVM started
  with its own settings (`bench:jaffle_regression_test`,
  `bench:jaffle_spill_regression_test`), the spill-on one failing an
  iteration whose operators spilled nothing; with spill on today jaffle's hash
  joins spill (grace hash) and its aggregates stay under their 64 MiB floor.
  Both baselines were captured again, through the macro bench's documented
  `bazel run` command, which had failed in the runner's runfiles directory
  until it resolved its paths against `BUILD_WORKING_DIRECTORY`
  (benchmarking.md §5). A setting read once a JVM is a target's `jvm_flags`,
  never a `System.setProperty` in a test.

The first night of `tools/checks/checks nightly` (2026-11-10, at 4bb3d89, the
campaigns at seed 20261110000000) found these, each fixed with a named
regression test and its seed taken out of the replay file again:

- **The plan printer wrote the negation of the DECIMAL 9223372036854775808
  bare.** A minus written right before 9223372036854775808 belongs to the
  number, the smallest BIGINT (`LogicalBuilder`'s `IntegerLiteral`), and any
  other minus negates what follows it, so `SELECT -(9223372036854775808)` is
  the negation of a DECIMAL(19,0). `PlanSql` printed that negation, and a
  DECIMAL literal of its value, as `-9223372036854775808`, which bound again
  as the BIGINT, so the printed plan answered `long` where the query answered
  `decimal(19,0)` (`plan-roundtrip-text`, seed 20261110026533). It keeps the
  operand in parentheses now
  (`PlanSqlTest.theNegationOfTheSmallestBigintsMagnitudeStaysADecimal`).
- **The forced-plan oracle took a CTE's failure on its data for its own.** A
  CTE read more than once is computed as its plan is made (`CteResolver`), so
  `ForcedPlans.joinPaths`, which plans a respelled query to read its joins'
  paths, met `-(c1)` overflowing on the smallest BIGINT before any join ran,
  and the exception left the property, where the query's answer meets the
  same failure as its own (`forced-strategies`, seed 20261110027679). The
  property's own guard already counted such a plan as "failed on its data";
  the oracle does too now
  (`ForcedPlanFuzzTest.regressionAFailureOnItsDataAsThePlanIsMadeIsTheQuerysOwn`).

## Wrong answers parquet pushdown gave (2026-11-10, fixed)

The 2026-11-09 survey's parquet audit found a pushed predicate skipping row
groups that held rows it keeps, with no error
([plans/testing/22](../plans/testing/22-pushdown-soundness.md)). No test could
see it: `ParquetDifferential` judged pushdown against statistics parquet-mr
wrote, the vendored files were read whole, and every pushdown test built its
predicate as a literal of the column's own type.

- **A pushed `>`, `>=` or `<>` on a float column dropped `NaN` rows.** Arrow
  leaves `NaN` out of a float column's bounds, as the format says to, and the
  engine orders `NaN` above every number, so a row group of 1.0, `NaN` and
  4.0 had a maximum of 4.0, and `x >= 4.5`, judged by it, skipped the group
  and lost the `NaN`; `"double" > 'Infinity'` returned no row of pyarrow's
  `floats.parquet`, and `x <> 4.0` lost the `NaN` of a group whose bounds were
  both 4.0. `ordersFloatsAlike` refused a zero or `NaN` literal only, though
  its own comment said a file may leave `NaN` out. Decision 1 (a) of the
  plan, taken as recommended while the user was away (2026-11-10, not yet
  confirmed): a float column pushes `<`, `<=` and `=` only
  (`ParquetFilterTranslator.floatComparisonPushes`), each judged by a bound no
  left-out `NaN` lies past
  (`ParquetExternalFormatTest.aPushedFloatComparisonKeepsTheNaNAFilesBoundsLeaveOut`,
  over Arrow's statistics and parquet-mr's, `ParquetTestingTest.aPushedComparisonKeepsTheNaNPyarrowsBoundsLeaveOut`).
- **A column whose name holds a dot lost every row under a pushed
  predicate.** `FilterApi.intColumn(name)` and its siblings take a column's
  path as dotted text and split it at each dot (`ColumnPath.fromDotString`),
  so a predicate on `a.b` named a field `b` inside a group `a`; a flat file
  has none, and parquet-mr's statistics filter takes a column it cannot find
  for one NULL in every row. So `"a.b" = 1`, `"a.b" < 5`, `"a.b" IS NOT NULL`
  and `LIKE` skipped every row group, and `COUNT(*)` was 0 of 9, on a file the
  engine itself had written; a name ending in a dot named another column
  outright (`n.` split to `n`, whose statistics then judged it). Decision 2 (a),
  taken as recommended while the user was away (2026-11-10, not yet
  confirmed): a predicate on a column whose name holds a dot is not pushed
  (`ParquetFilterTranslator.reachable`); parquet-mr 1.14 has no `FilterApi`
  that takes a column's path as its parts, and decision 2 (b), the engine
  judging the statistics itself, was not taken
  (`ParquetExternalFormatTest.aPredicateOnAColumnOfAnyNameAnswersAsItsRowsDo`,
  each pushed shape on `a.b`, `a b`, `"q"`, `été` and `MiXed` over a file the
  engine wrote and one parquet-mr wrote, every name but the dotted one still
  skipping what it rules out;
  `aPredicateOnANameEndingInADotIsNotJudgedByAnotherColumn`).
- **A `NOT` pruned nothing, and a conjunction pruned by the order of its
  sides.** The translator wrapped a negated predicate in parquet-mr's
  `FilterApi.not`; parquet-mr's `StatisticsFilter` throws on one (it expects
  `LogicalInverseRewriter` to have run first), and the scan caught every
  throwable as "keep the group". So `NOT (x < 5)` and `x NOT IN (...)` skipped
  nothing, and `And` judged left to right: on finding 1's file `x >= 4.5 AND
  NOT (x < 4.5)` lost the `NaN` and `NOT (x < 4.5) AND x >= 4.5` did not.
  Running the rewriter would have been worse: a `LIKE` is pushed as the range
  of strings that start with its prefix, which holds on more strings than the
  `LIKE` (`'日本'` is in the range of `LIKE '日'`), and its rewritten negation
  holds on fewer than `NOT LIKE` does; parquet-mr's own reader, given the
  engine's filter for `NOT (c LIKE '日')` over a file the engine wrote, skipped
  two rows the query keeps (found by the pushdown property's parquet-mr pass
  before this fix). The translator takes a `NOT` inward itself now, each step
  an equivalence, and pushes no `LIKE` under one
  (`ParquetFilterTranslatorTest.aNotIsTakenInwardToWhatItNegates`,
  `ParquetExternalFormatTest.aNotPrunesAsWhatItNegatesDoesInEitherOrder`, the
  latter failing at a5a0859 with the translator reverted). And a row group
  whose statistics cannot judge a pushed filter is no longer read in silence:
  it fails the read under `transformer.verify` and is counted in the scan's
  `pruningFailures` otherwise (decision 3 (a), taken as recommended while the
  user was away, 2026-11-10, not yet confirmed;
  `aRowGroupItsStatisticsCannotJudgeFailsUnderVerifyAndIsCountedOtherwise`).
- **A literal the binder cast was never pushed.** The translator matched a
  bare `LitExpr` beside a bare column, and the binder casts a literal to the
  type of the column it meets and a column to the type of a wider literal:
  `big = 5` binds as `big = CAST(5 AS BIGINT)`, `d > 5` as `d > CAST(5 AS
  DOUBLE)`, `f > 0.5` as `CAST(f AS DOUBLE) > 0.5`, and `-5` as a minus over
  the literal 5, so none skipped a row group (finding 4, performance; and why
  the wrong answers stayed out of sight: `"a.b" < 5` on a BIGINT answered
  right because it was not pushed). The translator reads any constant the
  binder made (`constant`: `Expr.constant`, which works a CAST of a literal
  out once, and a negation of one), and a column under a widening that
  changes no value and keeps their order (`operand`: an INT as a BIGINT or a
  DOUBLE, a FLOAT as a DOUBLE), narrowing the bound to the column's own type
  (`narrowed`: `i > 2.5` as `i > 2`, `f < 0.1` against the least FLOAT above
  0.1, a bound an INT cannot hold not pushed). `ParquetPushdownShapesTest`
  counts the row groups each shape README lists skips through SQL; over the
  translator of 3d8b65d a cast literal, a negative one, a widened column and a
  `NOT` skipped none, and decision 1 gave up a float column's `>`.

## Defects in the names a query reads and groups by (2026-11-11, fixed)

Three questions about names were answered in more than one place, and the
answers differed: which views a statement reads, whether two expressions are
the same, and what a name in scope refers to
([plans/testing/28](../plans/testing/28-names-a-query-reads-and-groups-by.md)).

- **A task whose CTE had the name of the table it read lost the dependency.**
  `TaskDag.viewsRead` took every name a WITH defined out of the tables
  everywhere, but in SQL a CTE is not in scope in its own body, so in `WITH
  stg AS (SELECT k, v * 2 AS v FROM stg WHERE k > 1) SELECT * FROM stg` the
  inner `stg` is the table. A job with tables `stg` and `mart` (that SQL)
  ran `mart` beside `stg` and failed it, `View 'stg' is not registered`,
  three runs of three, while `transformer query` over a file `stg` answered;
  over an input it was a race the input's size decided. The same name went
  missing from a viewer query's catalog and from the views `transformer
  query` defined ahead of a statement. `viewsRead` scopes a CTE's name as the
  binder does, and `names_fuzz_test` holds it to binding over every
  generator's queries with CTEs named as their tables; the rule it replaced
  fails that property on 1011 of 1483 statements of its guard
  (`TaskDagTest.aCteNamedAsTheViewItReadsReadsThatView`,
  `DataJobTest.aTaskWhoseCteHasTheNameOfTheTableItReadsWaitsForIt`,
  `QuerySessionTest.aCteNamedAsAViewItReadsReadsTheView`,
  `QueryCatalogTest.aCteNamedAsTheTableItReadsReadsTheTable`). In `transformer
  query` such a statement's views go in a WITH of their own around it, since
  the statement's own WITH defines the name again.
- **Two expressions were the same when their case classes were `==`, and a
  literal compared its boxed value by `=`.** The binder matches a SELECT
  item, a HAVING or ORDER BY key and a window's PARTITION BY key to a GROUP BY
  key, and an aggregate or a window spelled twice to its slot, by `==` on the
  bound expressions, and under `=` on numbers a NaN is not itself and `-0.0`
  is `0.0`. So `SELECT x = 'NaN' AS k, COUNT(*) FROM t GROUP BY x = 'NaN'`
  was refused, `Column 'x' must appear in GROUP BY or inside an aggregate`,
  and `GROUP BY 1` too, while `SELECT COALESCE(x, '-0.0') AS k ... GROUP BY
  COALESCE(x, '0.0')` was accepted and printed `0.0` for the group its SELECT
  item called `-0.0`; `MAX(COALESCE(x, '-0.0'))` beside `MAX(COALESCE(x,
  '0.0'))` read one slot, and so did two windows. Decision 1 (a) of the plan,
  taken as recommended while the user was away (2026-11-10, not yet
  confirmed): two literals are the same when they are of one type with the
  same bits, every NaN one (`LitExpr.equals`), so the first statement binds
  and the second is refused
  (`SqlEngineTest.anExpressionIsTheSameAsOneWrittenAlikeItsNaNsAndZerosIncluded`;
  `NamesFuzzTest.fuzzASelectItemWrittenAsItsGroupByKeyReadsIt`, which fails
  at seed 5 at c16026a). The plan round trip's oracle had the same rule of
  its own (`FloatBits`), which it now reads from `LitExpr`.
- **`SELECT *` over a relation with two columns of one name was refused.**
  The star was written out as its columns' names and bound by them again, so
  `WITH c AS (SELECT g AS a, s AS a FROM t) SELECT * FROM c` failed with
  `Ambiguous column reference 'a' matches 2 columns`, and so did a star over
  a CTE of a join whose tables share a column's name. Decision 2 (a) of the
  plan, taken as recommended while the user was away (2026-11-10, not yet
  confirmed): a star names no column, so each column it writes out reads its
  position (`LogicalBuilder.starColumns`), and only a reference by name is
  ambiguous (`SqlEngineTest.aStarOverTwoColumnsOfOneNameReturnsEachAsItself`,
  failing at 700fae9). A task's output still refuses a repeated name
  (plans/robustness/26).
- **Two refusals in the wrong words.** JSqlParser reads `x > ALL (1, 2)`,
  `= ANY (...)` and `= SOME (...)` over a list as a call of ALL, ANY or SOME,
  so the refusal was `Unknown function 'ALL(int,int)'`, where the form over a
  subquery is refused by name; and a RANGE offset with a minus, `-1
  PRECEDING`, is a minus over the number, which the binder took for no
  number written in the query, so the message for a negative offset never
  ran. Each says what the user wrote now: `ALL (a list of values) is not
  supported; compare with each value and join the comparisons with AND`, and
  `A RANGE frame's PRECEDING offset must not be negative, and -1 is`
  (`SqlEngineTest.aConstructTheBinderDoesNotImplementIsRefusedByName`,
  `aNegativeRangeOffsetIsRefusedAsNegative`).
- **Six LIKE keywords ran as LIKE.** JSqlParser parses `s REGEXP_LIKE 'a.b'`,
  `s MATCH_REGEXP 'a.*'`, `s MATCH_ANY 'x%'`, `MATCH_ALL`, `MATCH_PHRASE` and
  `MATCH_PHRASE_PREFIX` as a `LikeExpression` with that keyword. The binder
  reads ILIKE and takes every other keyword for LIKE, and the rejection pass
  refused RLIKE, REGEXP and SIMILAR TO only, so `'axb' REGEXP_LIKE 'a.b'` was
  false and `'axb' MATCH_ANY 'a%'` true. Each is refused by name now
  (`UnsupportedClauses`' LIKE entries, whose examples reach them); found by
  W5's enum check, which lists every constant of an enum the binder matches
  on.
- **A window frame written as its start alone failed a job at its start.**
  `TaskDag.viewsRead` read a task's tables with JSqlParser's
  `TablesNamesFinder`, which reads every frame as `BETWEEN ... AND ...` and
  threw a `NullPointerException` on `ROWS 1 PRECEDING`: the job printed `Job
  FAILED ()` and the exception's message, naming no task; in `transformer
  query` such a `CREATE VIEW` failed so, and a statement with one reading a
  view, or a viewer query with one, went without its views ("View 'v' is not
  registered"). Found by the plan's W1 property at its 61st seed;
  `TaskDag`'s subclass of the finder reads a window's parts itself
  (`TaskDagTest.aWindowFrameWrittenAsItsStartAloneReadsItsTables`,
  `QuerySessionTest.aWindowFrameWrittenAsItsStartAloneIsReadInAViewAndBesideOne`,
  `QueryCatalogTest.aWindowFrameWrittenAsItsStartAloneReadsItsTable`). The
  same property found the finder casting a CTE that changes a table to a
  query, a `ClassCastException` where the binder refuses the clause by name
  (`TaskDagTest.aCteThatChangesATableReadsTheTablesItNames`).
- **A word JSqlParser looks up among a fixed few was refused in Java's
  words.** The grammar reads a KSQL window's unit, `WINDOW TUMBLING (SIZE 30
  fortnights)`, as any name and then as a constant of its `TimeUnit` enum,
  so a unit it does not know was `SQL parse error: No enum constant
  net.sf.jsqlparser.statement.select.KSQLWindow.TimeUnit.FORTNIGHTS`, the
  parser's class and the word upper-cased, at af3aa00 as since. The refusal
  names the word as the query writes it and where, `SQL parse error: unknown
  word 'fortnights' at line 2, column 26`, or as the parser read it where
  the query writes it twice
  (`SqlEngineTest.aWordTheParserLooksUpAndFindsNoneOfIsNamedAsWritten`). A
  KSQL window with a unit it knows is refused by name, as before. Found by
  the frontend campaign at the plan's last checks (seed 20261112010373).

## Defects at the job runner's edges (2026-11-12, fixed)

The job runner's state machine is held by the DAG fuzzer; what its model left
out is the ground a job stands on: paths, schemes, record formats, listeners,
and what a user is told when one SQL file is wrong
([plans/testing/30](../plans/testing/30-job-runner-edges.md)).

- **A path holding `[`, `]`, `{` or `}` matched no file.** The reader built
  its pattern from the whole path, the job directory included, so the
  directory example copied under `Projects [work]/` failed both inputs, `No
  CSV files matched '.../Projects [work]/job/data/users.csv'`; under
  `star*dir/` beside `starXdir/` a glob input read both directories' files;
  and `data/users[1].csv` was the pattern for `users1.csv`. The GUI's
  partition picker (`TaskRunRecord.discover`) read a templated output path
  the same way and listed no run. Now (decision 1) the directory a relative
  path resolves under is never a pattern (`InputFilePath.baseDir`), a path
  that names a file or a directory that exists is that file or directory,
  and only one that names nothing is a glob (`PathGlob.expand`); `discover`
  reads every character outside a `{{ ... }}` as itself, and walks a pattern
  right under the root from the root, where it walked the working directory
  (plans/testing/19's held m235). The rule changes what a path that matched
  before matches only where it names a file as well as a pattern
  (`path_glob_test` holds every other path of a tree to the old rule). Held,
  not changed: an absolute glob under a directory whose name holds such a
  character still matches nothing (README, Limitations), as does the data
  viewer's re-read of such a recorded glob, which would need the record to
  say where its job directory ends
  (`DirectoryJobLoaderTest.aJobUnderADirectoryWhoseNameHoldsAPatternCharacterReadsItsOwnInputs`,
  `anInputWhoseFileNameHoldsAPatternCharacterReadsThatFile`,
  `JobSessionTest.thePartitionPickerFindsTheRunsOfAJobUnderABracketedDirectory`,
  `JobPathsTest`, `LineageTest.aPathUnderABracketedFolderIsATablesWhenItNamesIt`).
- **Only lowercase `gs://` and `s3://` counted as cloud.** Six classes each
  tested `startsWith("gs://") || startsWith("s3://")`, so `transformer run job
  --output s3a://bucket/out` wrote `./s3a:/bucket/out/...` and printed `Job
  SUCCEEDED`; so did `GS://`, `gcs://`, `hdfs://` and `file:///`, the last
  under `./file:/`. Now (decision 2) `core/PathScheme` is the one rule: any
  scheme but `file://`, in any case, is refused as `gs://` and `s3://` are,
  as an input, an output, a run record, a `--table`, a `.read` and a `COPY`;
  `file://` is a local path. Rule R11 holds that no other class names one
  (`JobPathsTest.everySchemeButFileIsRefusedInEveryCaseAsAnInputAnOutputAndARunRecord`,
  `aFilePathInEveryCaseIsAPathOnThisMachine`,
  `aDirectoryJobsInputWithASchemeIsNeverJoinedToTheJobDirectory`,
  `CliTest.anOutputWithASchemeOtherThanFileFailsTheJob`).
- **A parse error named no task.** With three tables and one `main.sql`
  holding `SELEC`, `transformer run` printed `Job FAILED ()` and the parser's
  message, forty lines of the tokens it expected, naming neither the table nor
  the file; and the line it named left out the file's leading blank lines,
  which `SqlParser.parse` trimmed. Now (decision 3) the job does not start,
  and `TaskDag.build` names every task whose SQL cannot be read, its main SQL
  or a validation, its file, and the parser's line and column in it, the
  expected tokens left out; `run` prints `Job FAILED (did not start)`. A
  task's SQL file and a config file are read by `core/TextFile`, plans/testing/24's rule
  (its decision 2 (a), not yet decided there): a leading byte-order mark is
  skipped, where a `main.sql` with one failed at line 1, column 1 and a
  `config.json` at position 0, and bytes that are not UTF-8 are refused
  naming the file and the offset, where a Latin-1 file failed as `Input length
  = 1`, naming none
  (`TaskDagTest.everyTaskWhoseSqlDoesNotParseIsNamedWithItsFileAndPlace`,
  `aTaskWhoseSqlFileCannotBeReadIsNamedBesideTheOthers`,
  `DirectoryJobLoaderTest.aJobsSqlAndConfigFilesAreUtf8WithAByteOrderMarkSkipped`,
  `CliTest.aTableWhoseSqlDoesNotParseIsNamedAndTheJobDoesNotStart`).
- **Two tasks' outputs were compared as text.** `TaskDag.build` refused two
  tasks writing to the same rendered string only, so table `a` with
  `{"partitionBy": "../b"}` beside table `b` ran: three runs gave two
  outcomes, one of them `out/b/_run.json` naming task `a` with `a`'s rows.
  Now two tasks collide by the directory each writes (`OutputPlace`): made
  absolute and normalized, its existing part with links resolved, and in one
  case on a volume that does not tell case apart (macOS's default, asked of
  the volume by whether a name with its case changed is the same file); the
  same directory, or one inside the other, does not start the job
  (`TaskDagTest.twoTasksCollideByTheDirectoryEachWritesNotItsText`,
  `namesDifferingOnlyByCaseCollideWhereTheVolumeIgnoresCase`,
  `DirectoryJobLoaderTest.aTableWhosePartitionLeadsIntoAnotherTablesDirectoryDoesNotStartTheJob`).
  Two names that differ only in their Unicode normalization, which macOS's
  volume also takes for one, are not compared so.
- **A record's version was written and never read.** `TaskRunRecord.read` and
  `JobRunRecord.read` took `schemaVersion` as they found it, so a version 2
  record read as version 1 whatever its fields meant; the format had grown
  five times at version 1 (`src/test/data/records/MANIFEST`), and the one
  compatibility test typed an old `job.json` inline and wrote the "old"
  `_run.json` with today's writer. Now a record of another version is
  unreadable, saying which, by plans/robustness/15's rules: the GUI reopens
  the task from `job.json` with a run-log line, and `transformer query`
  refuses the directory (a damaged record too, whose part files it read as
  plain files). One output tree per generation, each from its own writer
  built from git history, is read by `record_formats_test`, which holds
  today's writer to a golden and README's two examples, one of which was not
  JSON (`...` in its task entry), to the readers. And `perfManifest` was
  relative for a relative output (`relout/t/_perf.json`) beside an absolute
  `runFile`, where README says every path in a record is absolute; it is now
  (`RecordFormatsTest`, `JobSessionTest.aRecordOfAnotherSchemaVersionReopensFromItsJobJsonEntrySayingSo`,
  `QuerySessionTest.aJobsOutputWhoseRecordCannotBeReadIsRefused`).
- **The listener protocol was unheld.** The DAG fuzzer ran
  `TaskProgressListener.NoOp`, and five hand tests checked sets of indices,
  none the order of the callbacks, that each came once, the thread it came on,
  or a listener that throws, which the run swallowed and said nowhere. The
  scaladoc of `TaskProgressListener` now specifies the protocol, `DagSchedule`
  holds every generated run to it with a recording listener (its tenth
  invariant), and a share of cases draw a listener that throws on every call,
  an exception or an `Error` by turns: the run goes on as the same run, and
  its last warning counts the calls that threw (decision 4;
  `DataJobTest.aListenerThatThrowsIsAWarningAndTheRunGoesOn`,
  `DagSchedulerFuzzTest.generatorCoversThrowingListeners`).
- **The consistency warnings had no test.** `consistencyCheckFlagsMissingPartFile`
  deleted a part file after the run and asserted it was gone; its own comment
  said it never ran the check, and no run executed the three warnings
  `DataJob.runConsistencyChecks` words. Now a listener deletes, as each task
  finishes, a part file, a failed validation's sample and a record; the run's
  warnings are the three, worded as the runner words them, in `job.json`
  too, and a reopened run shows them in its run log
  (`DataJobTest.eachConsistencyCheckWarnsWhenWhatARecordNamesIsGone`,
  `JobSessionTest.aReopenedRunShowsItsConsistencyWarnings`).
- **Config keys had no table, and one only failed.** The strict-key test was
  fourteen hand cases, no job test named `inferSchema`, `lineEnding`,
  `parquet_write_parallelism` or `binaryAsString`, and a comment in
  `DirectoryJobLoader` said parquet output defaults to uncompressed, where the
  writer has snappy. `src/test/semantics/config_keys.txt` now holds every key
  from the loader's own lists with what each value loads as or how it is
  refused, a job test reads each, and README's options table and its strict
  paragraph are held to the lists. Writing the table showed `inferSchema:
  false` in an input loads and then always fails the input's load, `CsvOptions.columns
  must be set when inferSchema = false`, as nothing a config or an
  `InputFilePath` holds can declare the columns; by the strict rule it is now
  refused as the job loads, naming why. Held for the user: an input's `"path":
  ""` loads, as the job directory itself, whose files it then reads
  (`config_keys.txt`'s `path: ""` line), where `JobFiles` refuses an empty
  path; refusing it would change what a config reads.
- **No job read a CSV input in ranges.** `read_partition_size_bytes` on a CSV
  input was only validated, "a part file per range" was pinned by nothing, and
  the DAG fuzzer drew neither ranges nor parquet inputs, so its starved and
  serial campaigns never met `CsvSplit.ranges` submitting its scans to the
  pool from the pool thread loading the input. `JobDagGen` now draws a quarter
  of its inputs as parquet files and a third of the rest as CSV files read in
  ranges of 100 to 400 bytes, padded so each is cut, from a stream of their
  own (`generatorCoversInputFormats`: over 20,000 seeds 9,269 parquet and
  9,356 ranged inputs a task reads, beside 23,034 partitioned outputs), and a
  job test reads one in ranges, a part file a range
  (`DirectoryJobLoaderTest.aCsvInputReadInRangesIsAPartitionARange`).
- **The ground a job stands on had no test.** No job test set a permission,
  used a link, or a directory with a space or a letter past ASCII, and none
  ran by Windows' rules though the jar ships JavaFX for Windows. Probing them
  found one defect: a glob whose walk starts at a link to a directory
  (`data/events/'*'.csv` with `data/events` a link) matched nothing, as
  `Files.walk` follows no link, not even the one it starts at (a literal path
  through the link was read); it now walks the directory. By Windows' rules
  (decision 5 (a), on an in-memory Jimfs file system): a relative glob's
  recorded path stayed relative, `Paths.get` of a `*` being no path there,
  and `JobFiles` wrote a path under the job directory as `data\x.csv` into a
  `config.json`; the first is made absolute up to its pattern
  (`PathGlob.absolute`) and the second is written with `/`
  (`JobPathsTest.aLinkedJobDirectoryAndALinkedDataDirectoryAreRead`,
  `aJobUnderALongPathOrNamesPastAsciiRuns`,
  `anUnwritableOutputAndAnUnreadableInputFailWhatTheyMust`,
  `twoTablesWhoseNamesDifferOnlyByCaseAreRefused`,
  `everyPathTheJobModuleBuildsFromTextFollowsWindowsRules`). A failed file
  operation's message is still only its path (plans/testing/26).
- **A partition could be closed under the reader that had just looked at
  it.** When one partition's read failed, `ExecutedQuery` closed every
  partition no reader had begun, deciding which by a flag the failing thread
  set before it closed each and a reader set as it looked: a reader that
  looked between the two saw a batch, then read the source closed under it,
  and a job's writer reported `CsvPartitionIterator exhausted`, its partition
  coming first, in place of the other partition's integer overflow. Found by
  the DAG campaign at the plan's last checks (seed 20261112307429, about once
  in a hundred replays); a partition's state now moves from unread in one
  step, by its reader or by the failure, never both
  (`ParallelDrainTest.aPartitionAnotherFailureClosesIsNeverReadUnderItsClose`,
  which holds the close open while the reader looks).
- **The benchmark's differential exited 0 on a difference.** `compare.py`
  checks 21 of its 22 queries' rows against DuckDB's and printed `DIFF`, then
  exited 0; `BenchDiff` and `MacroBenchRunner` had no test in the default
  run, and the baselines' per-operator `rowsOut` was compared by nothing. Now
  `compare.py run` exits 1 on a `DIFF` or a failed run, `bench:bench_diff_test`
  holds `BenchDiff` to the two checked-in baselines (four jaffle tasks over a
  fifth slower spilling, no operator's rows changed), and `bench_diff` and
  `macro_bench_runner --baseline` fail on an operator whose rows differ from
  its baseline's.

## Defects the small sizes found (2026-11-12, fixed)

Every size the engine holds is a value its code is given since
[plans/testing/21](../plans/testing/21-metamorphic-constants.md), and the
properties draw them small, so the code past each (a refill, a second chunk, a
fallback) runs in the default suite (architecture §3k), and
`--config=metamorphic` draws them all for the whole suite. Before, no test
crossed them: the largest test input was 160 KB beside the CSV parser's 1 MB
buffer, a sort property stopped at 6,000 rows beside a chunk's 8,192 and no
window test held 5,000, a parquet page needed 20,000 rows or megabytes and a
number's dictionary 131,073 distinct values, 26 of 30 spilling modes ran at a
byte, so a flush was one batch and nothing was left to fold, the grace join's
and the window's 16 buckets and the matrix's pool of 16 never varied, and the
shard count was 4 wherever it was set. What crossing them reached:

- **A CSV parser whose buffer was smaller than three bytes read a byte-order
  mark as text, and a gzipped file as CSV.** The parser looked for both in
  what its first fill held, one buffer, so at a buffer of one or two bytes the
  mark was the first field's text (`\uFEFFa` for the header `a`) and gzip's
  two magic bytes were never seen together. The default buffer, 1 MB, always
  holds the first three bytes of a file's first range, so no read gave a wrong
  answer; a buffer small enough to show it existed only once the tests could
  give one. The parser now reads the file's first three bytes before it looks
  for either (`CsvByteParserTest.aByteOrderMarkAndGzipAreKnownWhateverTheBuffer`).

## Lengths a parquet file gives (2026-11-13, fixed)

The survey's audit read 4,800 single-site byte mutants of twelve small pyarrow
files: 2,839 clean refusals, no hang, and one `OutOfMemoryError`, a 4.8 KB
file whose footer said its last column chunk was 17 GB long. Reading a file
allocated what its sizes said before checking them, in the engine's own
decoder and in parquet-mr's, which the engine calls for every read
([plans/testing/23](../plans/testing/23-malformed-parquet.md), finding 1).
Every size is checked against the bytes that can hold it first now
(architecture §3c); what each place did:

- **parquet-mr allocates a row group's chunks before reading them.**
  `ConsecutivePartList.readAll` makes buffers of the sizes the footer gives
  its chunks, 8 MB at a time, then reads them: the audit's mutant
  (`pyarrow/nulls_at_page_edges.parquet`, bytes 6381 to 6384 set to `ff ff
  ff 7f`, which turn a `total_compressed_size` varint into 17,179,869,164)
  ran a 1 GB heap out. `ParquetReader.checkChunks` refuses a chunk past the
  file's end as the view opens.
- **parquet-mr reads a row group's last chunk past its end.** Its
  `WorkaroundChunk`, for files whose writer left a dictionary page's header
  out of the chunk's length (parquet-mr 1.2.8 and before), reads a page the
  chunk does not hold from the file, allocating what the page's header says
  first: a page claiming 2 GB was 2 GB. Any other chunk's page past its end
  fails without an allocation. `ParquetReader.walkPages` walks every page
  header of the chunks a read reads, in the bytes the read reads, before
  parquet-mr parses one, and lets the last chunk's run on to the file's end,
  no further. parquet-testing's
  `nation.dict-malformed.parquet` is such a file: its column `name` runs 15
  bytes past its chunk, which pyarrow reads by padding every chunk (Arrow's
  PARQUET-816 workaround) and parquet-mr only as the last chunk read.
- **parquet-mr's Thrift allocates what a length says, up to 100 MB, and a
  list of structs of any length.** libthrift checks a byte string's length
  and a list's count against the message's 100 MB budget, not the bytes
  there, and a list of structs not at all (a struct's least size is 0): a
  footer whose row-group list said 50 Mi made a 200 MB list, and a page
  header's statistics string of 90 MB was 90 MB. `CompactThrift.check` walks
  the footer, and `CompactThrift.structAt` each page header, holding every
  count to the bytes left first. libthrift reads a union as one member and then
  one byte it does not look at, so a footer whose union holds a stray byte
  after its member read; the walk, which reads a union as the struct it is,
  refuses it.
- **A page's size uncompressed was allocated as the header gave it.**
  `PageCodecs` decompresses into an array of the header's size, and
  parquet-mr's `GZIP`, `LZ4` and `LZ4_RAW` codecs did the same, Hadoop's `LZ4`
  frame reader also allocating each chunk at the length its frame gave. A
  `SNAPPY` block's own length, a `ZSTD` frame's content size or its blocks,
  and the most a codec can make of a page's bytes (1,032 to 1 for deflate,
  255 to 1 for LZ4) bound it now, and the input's `maxPageBytes` above them
  (decision 1). Hadoop's codecs read the header's size of a page and dropped
  the rest; a page that decompresses to more than its header gives is
  refused, as Arrow refuses it.
- **A bit-packed run past its page read as zeros.** The decoder, as
  parquet-mr's, read the bits of a run its page's bytes do not hold as
  zeros, values never written: a page may leave off its last group's
  padding, but not its values. It reads the values the bytes hold, and a value
  past them fails as data that ends before its values (W6, and P1 below).
  DuckDB's `corrupt/rle_truncated_literal_run.parquet` read so (139,264 rows,
  the missing booleans false, as DuckDB reads it) and is refused now, as
  pyarrow refuses it.
- **A dictionary's arrays were made at its header's count**, before a value
  was read (`ChunkDictionary`): four bytes a value at least, against its
  page's bytes, now.
- **parquet-mr's delta readers allocate what a stream's header says.**
  `DeltaBinaryPackingValuesReader` makes an array of the values its header
  gives, padded to its miniblocks, and one of its miniblocks' widths, before
  reading a value; `DeltaByteArrayReader` makes each value's array, prefix
  and suffix, before copying the prefix out of the value before it, which
  may be shorter. `Deltas.end` walks each delta stream first (a block a
  multiple of 128 values up to 65,536, a miniblock a multiple of 8, its count
  within the page's values, its widths and miniblocks within its bytes), and
  `DeltaStrings` puts a `DELTA_BYTE_ARRAY` value together itself, its prefix
  checked against the value before it.
- **The fuzzers' finds.** Of the 222 files of arrow-testing's and DuckDB's
  corpora (vendored beside parquet-testing's), the reader of e417f92 ran its
  heap out on one, DuckDB's `crafted_rowgroup_huge_columns.parquet` (a
  footer list parquet-mr's Thrift allocated), and read or refused the rest as
  it does now. W1's `GZIP` check first refused DuckDB's three `oob_gzip`
  files whose members end without their trailer, which Hadoop's codec read
  (it never looked at a trailer): a member's trailer cut short or missing,
  once the header's bytes are out, reads again.
- **A row group of fewer than no rows left its file open.** A footer that
  gives a row group a negative row count read as no rows, `COUNT(*)` counted
  it below zero, and the partition that read it said it had no more rows
  without closing the file (`--config=leaks` found it, through the mutation
  property). It is refused as the view opens (`checkChunks`), and a
  partition that has no more rows closes its file however it ends.
- **A read that ran out of heap went out as the JVM's error**, naming no
  file: `libraryFailure` let a fatal error through. It is refused naming the
  file, the column and the row group, as needing more heap.
- **parquet-mr's Thrift reads a 32-bit field's varint whatever its length.**
  libthrift reads a varint of ten bytes into an `int`, its high bits shifted
  round into the low ones, so a page header whose 32-bit field holds a
  64-bit number reads there as some other number. The page walk read it as
  the 64-bit number, and a v2 page's levels' length of `Long.MaxValue` added
  to the repetition levels' went below zero, under the page's bytes, while
  parquet-mr ran the chunk on past its end by 2 GB, three times over (the
  mutation campaign's first block, seed 23014992). The walk refuses a 32-bit
  field past 32 bits.
- **parquet-mr's hybrid decoder reads a zero-length RLE run's value as every
  value after it.** `RunLengthBitPackingHybridDecoder.readInt` reads the next
  run when its count is 0 and then counts it down past 0 without reading
  another, so a stream that holds an RLE run of no values returns that run's
  value for the rest of the page. No writer writes one; the engine's decoder
  reads it as the no values it holds (`read/parquet:page_decoder_test`
  compares such a page with the same page without it).
- **The two `ZSTD` decoders disagree on a corrupt frame.** aircompressor
  decodes a frame zstd-jni refuses, and which one decodes a page depends on
  whether zstd-jni's library has loaded, on a thread of its own: a corrupt
  `ZSTD` page can read as rows in one run and be refused in the next. Both
  are clean outcomes for a file with no CRC (decision 2); a valid frame
  decodes to the same bytes in both.

## Defects the parquet writer property found (2026-11-13, fixed)

`fuzz:parquet_writer_fuzz_test` (plans/testing/25) writes generated tables
through the engine's own writer at sizes drawn small and holds each file to a
second write's bytes, to its pages and footer, to statistics a pass over the
rows computes, and to parquet-mr's reader and the engine's. Before it, one
seed of 30,000 rows held the encoder, and nothing read a written file's
footer as written. Its first seeds found:

- **A page under 64 bytes failed every page of levels or dictionary
  numbers.** `ParquetWriter.PageSizes` takes a page of a byte or more, but
  `ColumnEncoder` gave parquet-mr's RLE / bit-packed hybrid encoder the page
  size as the most its buffer grows to, beside a first slab of 64 bytes, and
  the encoder refuses a most below its first slab (`maxCapacityHint can't be
  less than initialSlabSize 64 27`, seed 0). No default size is that small;
  the encoder takes its first slab as its most now, a hint that changes no
  byte (`ParquetRoundtripTest.aPageOfFewerBytesThanAHybridEncodersFirstSlabIsWritten`).
- **The same rows wrote other bytes from one JVM to the next.** parquet-mr's
  `ParquetFileWriter` gathers a column chunk's encodings in a `HashSet`,
  which iterates the `Encoding` enum's constants by their identity hashes,
  and the footer listed them in that order: identity hashes follow the order
  threads first hash an object, so a chunk listed `PLAIN_DICTIONARY, PLAIN,
  BIT_PACKED, RLE` in one JVM and another order in the next (the perf round
  saw files of equal rows and other bytes, plans/perf/16). Decision 1 (a) of
  plans/testing/25 promises the bytes: the same rows, options and thread count
  give the same file. `ParquetWriter.finish` reads the footer parquet-mr wrote
  as the format's Thrift record and lists each chunk's encodings in the order
  of their numbers; the list keeps its entries, so the footer keeps its length
  and is written where it lies (`ParquetRoundtripTest.theSameRowsAreTheSameBytesInEveryJvm`,
  three other JVMs writing the same file).
- **A partition of empty batches wrote a part of no row group.**
  `ParquetWriter.writePartitioned` writes a part file a partition that has
  rows, and opened one at a partition's first batch, rows or none, so a
  partition whose batches were all empty left a header-only part beside the
  others (seed 1). It now reads to a partition's first batch with rows, as it
  read to its first batch; FilterExec drops the batches it empties, so no
  query of the examples met it
  (`ParquetRoundtripTest.aPartitionWhoseBatchesHoldNoRowsWritesNoPart`).
- **A float chunk's maximum was NaN.** parquet-mr's float statistics order
  NaN above every number, so a chunk holding one wrote NaN as its maximum
  (and as its minimum when it held no number), which the format's rule for
  writers forbids; parquet-mr's reader and the engine's set such bounds
  aside, so it cost pruning, not answers, and the column index of such a
  chunk was dropped. Decision 2 (a) of plans/testing/25: NaN is left out of
  every minimum and maximum, a chunk's and a page's. A page of NaN and no
  other number has no bound and is given to parquet-mr with no statistics,
  which leaves its chunk none and no column index, since the index could only
  call such a page one of NULLs (seed 2; `ParquetRoundtripTest.aFloatsNaNIsLeftOutOfItsBounds`).

## What the parquet writer property held out (2026-11-13, held for the user)

[plans/testing/25](../plans/testing/25-parquet-writer-under-generated-data.md)'s
writer property holds every file to what the format says a writer writes;
two things a reader of the engine's files could meet are choices, held:

- **parquet-mr's own filters skip a NaN row of a file whose bounds leave NaN
  out.** Decision 2 (a) leaves NaN out of a float chunk's minimum and
  maximum, as the format's rule for writers says and as Arrow's files do.
  parquet-mr's statistics filter then judges by the numbers alone, though the
  format's rule for readers says to set the bounds aside when looking for
  NaN: `notEq(d, 5.0)` over a row group of `5.0, NaN, 5.0` reads no row, and
  `not(gt(d, 5.0))`, which parquet-mr rewrites as `ltEq(d, 5.0)`, over one of
  `7.0, NaN` reads none, where parquet-mr's record filter keeps the NaN row
  both times (`NaN != 5.0` and `NOT (NaN > 5.0)` hold in its IEEE
  comparisons); Spark pushes `!=` to parquet-mr as `notEq`. Before, such a
  chunk's maximum was NaN, which parquet-mr's reader sets aside, so every
  filter read every row (measured with the writer of d9d23e6 and of the next
  commit). The engine's own pushdown pushes neither on a float (plans/testing/22).
  Decision 2 (b), no bounds for a chunk that holds NaN, would lose no row in
  any reader, at no pruning parquet-mr's reader had before; or the decision
  stands, and readers of the engine's files are as readers of pyarrow's.
- **A zero's sign in a chunk's bounds.** The format's rule for writers says
  a zero minimum is written `-0.0` and a zero maximum `+0.0`; the writer
  writes the bounds parquet-mr's statistics compute by the total order, so a
  chunk of only `0.0` has a minimum of `0.0`, and one of only `-0.0` a
  maximum of `-0.0`. A reader widens them by the format's rule for readers,
  as parquet-mr's does (and its column index builder does as it writes), and
  the engine pushes no comparison with a zero. Held as a statistic beyond
  decision 2's rule.

## Defects the vector representations found (2026-11-13, fixed)

[plans/testing/27](../plans/testing/27-vector-representations.md) feeds
operators the same values in other physical forms: values under NULL bits,
garbage and stale NULL bits past a batch's rows, a literal as a column, the
row evaluator beside the vector one. A NULL slot's value is unspecified and
stale bits past the rows are allowed (its decisions 2 (a) and 3 (a);
architecture §2), so a reader that reads either is a defect:

- **The exchange counted NULL bits past a batch's rows as NULL keys.**
  `HashPartitioner.shardsOf` ORed each key vector's whole bitset into the
  rows' NULL bits and returned its cardinality, so a key vector with bits set
  past the batch's rows inflated the exchange's `keyNullCount` (finding 8, by
  reading; routing, which stops at the row count, was right). It counts the
  rows' bits alone now
  (`OperatorCountersTest.exchangeExecCountsNoNullBitPastABatchsRows`).

The first run of the whole suite under `--config=scramble` (every operator
handed a copy of each input batch with edge values under its NULL bits and
past its rows) found no operator that reads either: only the two tests that
read a plan's wrappers (`verify_test`, `metrics_plan_wrap_test`) failed, and
see through the new one now. The prototype of the survey had agreed on
40,596 comparisons too.

What the narrow door into the constant kernels kept out (finding 1, no wrong
answer): a constant was a `LitExpr` or a CAST of one, and `-5` bound as a
minus over the literal 5, so `x > -5` compared two columns, and the IN kernel
hoisted its set only for a list of bare literals, which `big IN (1, 2)` (its
items cast to BIGINT) and any list with a negative number are not. The
binder folds both now (decision 1 (a), taken as recommended while the user
was away, not yet confirmed; architecture §5a), but for a cast to a DECIMAL
(below), and the plan round trip compares the folded form with nothing to
normalize: `PlanRoundTrip` folded a chain of negations itself before. A printed plan changes only where a
literal is printed as its own type: an IN list's BIGINT item `CAST(1 AS
BIGINT)` prints as `CAST('1' AS BIGINT)` and its NULL as `NULL`, and a
negation of a BIGINT, FLOAT or DOUBLE written as a CAST prints as the CAST
of the negative value; no golden plan held either
(`PlanSqlTest.aNegatedLiteralAndAnInListsCastLiteralsBindAsLiterals`). Over
the kernel guard's 300 seeds the fold moved `QueryGen`'s comparisons with a
constant from 258 batches to 356 and its hoisted IN sets from 84 to 99 (136
while it folded a cast to a DECIMAL too; `MetaQueryGen` 6 to 12, `SqlTextGen`
12 to 34, the slt guard's scripts 102 to 145). Run beside the general paths, with each literal a column
(`literals-as-columns`, W2), no constant kernel answered otherwise; read a
row at a time through a LAG at offset 0 (W3), no expression answered
otherwise than a batch at a time; and the generators' new shapes (W4: the
binder's two forms over deterministic operands, LIKE patterns of several
runs, strings and decimals met as one instance and as two, strings of one
`hashCode`, keys of nine to twelve columns and of type NULL, a FLOAT `%` by
zero) found none in their default blocks. Each check was proved by a defect
written in for it (docs/testing.md, `vector_forms_fuzz_test`).

The first campaigns at a fresh seed after W4 (20261113270000) found these,
each fixed:

- **A simple CASE and a BETWEEN that read their operand once skipped, a row
  at a time, a WHEN and a bound on a NULL operand's row.** The binder makes
  either only for an operand that reads `RAND()`. The vector path evaluates
  the searched CASE of the comparisons, or their AND, and a comparison reads
  both its sides on every row, a NULL operand's too; the row path
  (`SwitchCaseExpr.eval`, `BetweenExpr.eval`) answered such a row's ELSE, or
  NULL, without reading the WHENs or the low bound, so beside a WHEN that
  fails, `CAST('' AS BIGINT)`, the row path answered where the vector path
  failed. The row path reads them now, as the searched forms do
  (`ExprBatchTest.aFormReadOnceReadsItsWhenAndBoundOnANullOperandsRowAsItsSearchedFormDoes`).
  Found by `expr_parity_fuzz_campaign` at seed 20261113272232, through W4's
  forms over operands that read no `RAND()`.
- **The fold of an IN list's casts made the items of a list that meets as a
  DECIMAL literals the printer could not write back.** `9223372036854775808
  IN (10.0)` meets as a DECIMAL(20,1): an integer past BIGINT is a DECIMAL,
  and `10.0` beside one a DECIMAL of its written digits. Folded (d8cf83d),
  its items printed as `9223372036854775808.0 IN (10.0)`, which binds as two
  DOUBLEs. The binder leaves a cast to a DECIMAL as it is now, which the
  printer writes as its operand, as before the fold; a list of decimals is
  scanned, not hashed, either way
  (`PlanSqlTest.aNegatedLiteralAndAnInListsCastLiteralsBindAsLiterals`).
  Found by `plan_roundtrip_fuzz_campaign` at seed 20261113281712.

## What a failed disk, a short heap and a stop left (2026-11-14)

[plans/testing/26](../plans/testing/26-io-faults-and-small-heaps.md) fails
the engine where the machine fails it: a file operation, the heap, a signal.
Its Nth-operation loop (`fuzz:io_fault_loop_fuzz_test`) fails each of a
small job's 1,236 file operations in turn, thrown as that operation fails or
a read or write come back short, and halted in a child JVM; the entries
below that it found say so. A spill directory whose own deletion fails (its
listing, or a delete in it) is left until the JVM exits, whose hook deletes
it: the deletion is all there is to do, and it failed.

- **A window that failed left its spill directory when nothing closed its
  output.** A spilling sort, window or grace join emits through
  `OperatorSpillDir.closeOnDrain`, which deleted the directory when its
  output was drained or closed. A query's consumer closes it, and a read of a
  query's partition that fails closes it as the failure goes by
  (`ExecutedQuery.partition`), so no consumer of a query left one; but the
  window tests read the operator directly, and their drain closes nothing,
  so the first spilled window that threw (every one at a batch capacity of 1,
  plans/testing/20's finding 8) left its directory for every later test's
  check to report. `closeOnDrain` deletes the directory as a read fails now,
  as the query's partition does.
  `WindowExecSpillTest.aSpilledWindowThatFailsDeletesItsDirectoryAsTheFailureGoesBy`;
  `ClosingTest` holds a window over every row whose input fails or is
  stopped, which no test read before.
- **A spilled window reads its input as its partition is executed**
  (2026-11-24). A grace hash join and a shard of a join do nothing until
  their first pull, but a window on the spill path routes its whole input
  into its buckets in `execute(p)`, as a sort sorts its input into runs
  there, and each emits from its spill files, so a partition executed and
  never read holds the directory until it is closed. `SqlEngine` closes the
  partitions it executed when a later one fails; the tests that run a plan
  they made executed every partition and closed none, so a UNION ALL of two
  spilled windows whose second arm overflowed left the first arm's directory,
  two in the closing nightly's `forced_plan` campaign (one for each strategy
  with spill on), which the class's check saw only once the property ended.
  Those tests run their plans through `RelEngine.executed` now, which closes
  them as `SqlEngine` does, and the forced-plan properties check after every
  case; `ForcedPlanFuzzTest.aPartitionExecutedBeforeOneThatFailsIsClosed`.
- **A file operation that failed said only its path.** The JDK's file system
  exceptions put the path in the message and the reason elsewhere, or
  nowhere: a read-only task directory failed its task with
  `relout/t/_run.json.tmp`, an unreadable input warned `failed to load input
  'src': /.../a.csv`, and an unreadable `main.sql` failed the job naming its
  path and no more. The file door says each as `cannot <do> <path>:
  <reason>` (`cannot write .../t/_run.json.tmp: permission denied`), and the
  reads and writes on its channels say theirs the same way (W3).
  `job:file_failure_test`, each case the real condition (a permission, a file
  where a directory goes).
- **A CSV file whose text could not be read named no file.** A schema is
  inferred from a file's decoded text, and a file a range cannot cut is read
  whole the same way, through a stream; a read of it that failed said
  `Input/output error` and nothing more, the warning of an input that then
  failed to load too. `CsvReader.naming`, which already named the line of
  bytes no charset holds, says such a read as the door does now (`cannot read
  <file>: input/output error`). Found by plans/testing/26's Nth-operation loop, at a
  read of a CSV input as it loaded. `CsvReaderTest.aReadThatFailsNamesTheFile`
  fails every read the reader makes in turn.
- **A record the run's closing checks could not read was warned missing.**
  Once every task has finished, the run reads each task's record back and
  warns of what it names that is gone. A record that was there but could not
  be read, its open failed or its text no record, was warned `task 't':
  missing _run.json in <dir>`, whatever kept it from being read. It is
  warned `task 't': its _run.json in <dir> is unreadable: <why>` now, the why
  the file door's (`cannot read <file>: permission denied`) or the record
  reader's. Found by the Nth-operation loop at the open of a record as the
  checks read it. `FileFailureTest.aRecordTheClosingChecksCannotReadIsSaidUnreadable`.
- **A parquet write that failed said parquet-mr's words.** parquet-mr's file
  writer wraps a failed write it meets in words of its own, `can not write
  PageHeader(type:DICTIONARY_PAGE, ...)` or `can not write ColumnIndex(...)`,
  naming no file, so a full disk under
  a spilled window's bucket or a task's part said that. The writer throws the
  door's failure parquet-mr wrapped now (`ParquetWriter.toFile`,
  `IoDoor.fileFailureIn`): `cannot write <staged file>: no space left on
  device`. Found by the Nth-operation loop at a window's bucket write.
  `ParquetRoundtripTest.aWriteThatFailsNamesTheStagedFile` fails every write
  a file takes in turn.
- **Five writes beside a run's outputs failed with no word anywhere.** A
  task's `Failed` or `Skipped` record (and the `Running` record and the
  clear before either), a failed validation's sample, `_perf.json` and
  `job.json` fail no task when they cannot be written, by design: the next
  run clears what a missing record leaves, and the rest are a task's
  extras. Each was swallowed, so a run whose `job.json` was not written
  reported nothing, and the GUI showed the run before it as the latest. Each
  is a warning in the run's result now, as every problem a run meets is
  (plans/robustness/08): `task 'f': its Failed record was not written:
  <why>`, `task 'v': the sample of validation 'v1' was not written: <why>`,
  `task 't': its _perf.json was not written: <why>`, and `the job-run record
  was not written: <why>`, the result's last warning, as `job.json` holds
  the others. Found by the Nth-operation loop at `job.json`'s create.
  `DataJobTest.aWriteBesideTheOutputsThatFailsIsAWarning`; the DAG fuzzer's
  fault cases hold a fault that fails no task to one such warning.
- **A parquet write made one write fewer in some JVMs.** The writer reads
  back the footer parquet-mr wrote to list each chunk's encodings in the
  format's order (plans/testing/25), and wrote it back only when
  parquet-mr's `HashSet` had listed them out of that order. The `HashSet`'s
  order follows the enum constants' identity hashes, so in a JVM whose
  hashes listed every chunk's in order each file took one write fewer: of
  four child JVMs running the loop's job, one made 1,198 operations and
  three 1,239, the 41 parquet files (spill files among them) the same bytes
  in each. A halt the loop aimed at the last operations of one JVM's count
  never came in another (the first two nightly blocks, seeds 26111553 and
  26111534), and a seed kept in `regressions.seeds` could fail another
  operation in the JVM that replays it. The footer is written back in order
  or not now, so a write makes the same file operations in every JVM, as it
  writes the same bytes: eight child JVMs made 1,239 operations each. Found
  by the loop's campaign; JFR's file-write events, recorded in four
  children, named the files. `ParquetRoundtripTest.theFooterIsWrittenBackInOrderOrNot`;
  the loop's `theLoopReachesEveryKindOfOperation` holds a child JVM's count
  of each kind to its own JVM's.
- **Nothing is synced, so a committed run survives a killed process and not
  a power cut** (held for the user, decision 1). No code calls `force`: a
  part's bytes and a record's are in the page cache when the record's rename
  commits them, and the crash tests' `halt` keeps the page cache, though
  `Faults` said it stopped the JVM "as a kill or a power cut would". Syncing
  each staged part and each record's temp file before the rename that
  commits it, and the directory, with the halt cutting every file back to
  what its last sync put on the disk, was built and measured (decision 1
  (a)): `data_job_test`'s halt matrix and the Nth-operation loop's halts held
  with it and failed without its syncs, but on macOS, where a sync is
  `F_FULLFSYNC` (3.4 ms a file, 3 ms a directory here), jaffle-shop went from
  1.33 to 1.55 s (16%) and from 1.40 to 1.56 s (11%) syncing directories only
  before a commit, polymarket from 21.2 to 22.9 s, interleaved at loads of 4
  to 12. Over the 10% the decision allowed, so it is not landed; README and
  `Faults` say what a commit survives.
- **The stop path was outside every generated run.** A task that runs out
  of memory stops the run, and the tasks it had not started are skipped `not
  run`; the DAG fuzzer's oracle held every run to having no error, and one
  hand test, by timing, reached the stop. The fuzzer draws a run stopped so
  in a tenth of its cases with no fault now, and `job:out_of_memory_test`
  reaches the runner's skip of a task queued before the stop, and
  `DataJob.oomHint`, a cached input that runs out of memory, which nothing
  reached. They found nothing wrong.
- **Only a kill was tested.** A run stopped by SIGTERM runs the JVM's
  shutdown hooks, which no test ran. `job:sigterm_test` sends TERM to a child
  JVM mid-task (held 0.6 s after it starts): it exits 143, its spill directory
  goes with its own hook, and
  its task's directory holds the `Running` record a killed run leaves, which
  the next run clears. It found nothing wrong.
- **Running out of memory was only simulated, and spill does not bound a
  GROUP BY or a DISTINCT** (held for the user, decision 2 (a)). Every
  `OutOfMemoryError` a test met was thrown by the test. `job:small_heap_test`
  runs each operator that holds rows in a child JVM at a heap too small for
  a million rows: each runs out cleanly (exit 1, the failure with what to do,
  its `Failed` record alone, no spill directory) and reruns clean. A sort
  then completes at 64 MB with spill and a join at 128 MB. A GROUP BY and a
  DISTINCT fold every spilled run back into one map before they emit their
  first row (`AggregateExec`, `DistinctExec`), so with more groups than the
  heap holds they run out with spill as without: README offered spill as
  the remedy. The audit's probe at HEAD, 25 million groups from a 5,000-row
  table crossed with itself (`transformer query`, counting the groups):
  out of memory at `-Xmx1g` (6.7 s with `--spill`, 2.2 s without) and
  `-Xmx1400m` (7.8 s, 3.3 s); 7.5 s and 3.6 s at `-Xmx2g`, 2.2 GB resident.
  Folding a hash partition at a time, as the grace join does, is decision
  2 (a), held: engine work on a perf plan's scale, not done in plan 26.
  README's Limitations say what spill bounds.
- **A spilling join or window holds its bucket writers' pages.** Their spill
  writes the rows to sixteen bucket files at once, each a parquet writer
  holding its pages (a row group of up to 32 MB, with a page and a
  dictionary of up to 1 MB a column) until its bucket closes. So the spill
  path needs that room besides one bucket: a million-row partitioned window
  ran out at 96 MB with spill as without and completed at 112 MB either way,
  and a million-row join ran out at 64 MB with spill and completed at 128 MB.
  Small row groups for spill buckets would bound it; held for the user, as
  it trades the buckets' encoding for heap.

## What the engine-against-engine checks could not see (2026-11-14)

Most oracles compare the engine with itself: one mode with another, the row
path with the vector path, a query with its rewrite. Such a check is blind to
anything both sides share. [plans/testing/29](../plans/testing/29-independent-references.md)
holds the places where both sides shared nearly everything to a reference
the engine is not:

- **Key equality where rows move.** `fuzzKeyEquality` ran only in the
  unsharded JVM, where no row moves between shards, and
  `exchange_exec_test`'s float check compared two functions that both hash
  through `KeyCodec.floatKeyBits`. A `HashPartitioner` that hashed a float's
  raw bits would have sent `0.0` and `-0.0`, or two NaNs, to two shards, two
  groups of one key, and failed nothing. The property runs in
  `sharded_mode_fuzz_test` now, and `collocatesEqualKeysInOneShard` holds
  float keys of both zeros and three NaN payloads; that partitioner fails
  both (W5).
- **Metrics were held to nothing.** The fuzzers took a metrics snapshot and
  dropped it, and an operator's `rowsIn` is its `rowsOut` by construction, so
  a counter that counted batches, or a scan that read its rows twice, failed
  nothing. Every metrics mode holds its drained operators to the rows now
  (`oracle/Counters`, architecture §2d), under sharding, spill and a LIMIT
  that stops early (`fuzzCountersUnderALimit`); the slt `metrics` mode holds
  the operators by their names alone, as `SqlEngine` planned them. Counting
  batches for rows fails `fuzzModeDifferential` and the LIMIT property at
  seed 0 and `fuzzModeAgreement` at seed 2. No counter was found wrong (W6).
- **`AggDecomposition` never merged.** Its header said it drove the states'
  merges, but both its sides ran over one partition of one batch, where no
  state merges, and under spill it wrote one run and folded it into an empty
  map. Its grouped side runs over the layouts and spill now, and the exact
  `AVG`, `VAR` and `STDDEV` are held a group at a time; `AggMerges` counts
  every merge, into an empty state and of two (W4). No merge was found
  wrong.
- **Operators had no value table.** `comparisons.txt`, `branches.txt` and
  `arithmetic.txt` hold types read off the bound plan, with no data; the
  values of `= < + - * / ||`, AND, OR, NOT, IN, BETWEEN, LIKE, IS NULL and
  CASE rested on `eval` agreeing with `evalVec`, which share every kernel.
  `operators.txt` gives each operator's values over its kinds' edges, each
  written with a literal on either side too, held to a reference written in
  the test where one is cheap (W2). Read by hand, the 814 cells no reference reaches (a BIGINT beside a DOUBLE, a DOUBLE beside a DECIMAL(5,2), a FLOAT beside a DECIMAL(38,10), a DOUBLE beside a decimal literal, under `=` and `<`) agree with the documented rules. They show finding T1 (below, held for the user) at two more edges: a float column beside a DECIMAL column fails on NaN and the infinities even on a row where the DECIMAL is NULL, and a DECIMAL written in the query beside a FLOAT compares as a DOUBLE, so FLOAT 2.7 and DECIMAL 2.7 are equal as two columns and not with the decimal written as a constant. No reference disagreed with the engine once its own two misreadings were fixed (a decimal literal `-0.0` is the DOUBLE -0.0 beside a DOUBLE; a decimal literal's type follows its written digits, so two forms of a quotient keep different scales).
- **`JoinOrder` never ran alone, and no estimate was held to the rows.** The
  slt modes ran no optimizer, filter pushdown alone, projection pushdown
  alone, or all three; with filter pushdown always first, `JoinOrder`'s remap
  of a `LogicalFilter` met a predicate that reads columns only above an outer
  join. `slt_passes_test` runs `JoinOrder` alone and each pass left out
  (W7). The estimate report (`bazel run //tools/checks:estimates`) prints
  each plan node's estimate beside its rows; it is no gate. Its first report: a join's estimate is within two times of its rows for 57% of joins, and TPC-H's are estimated up to 3,003 times their rows (6,005 for 1).
- **No exact oracle for a dropped row.** TLP, NoREC and the mode relations
  are metamorphic: a filter or a join that drops the same row on both sides
  of a relation passes each. `fuzzPivot` and `fuzzPivotJoin` choose a row
  first and rectify a condition to hold on it, by the row evaluator, so the
  row must come back: from every layout, from a parquet scan the condition's
  comparison is pushed into, and from every join kind and path (W1). They
  found nothing dropped.
- **A window's own sorter had no reference order.** `ROW_NUMBER`, `RANK`,
  `DENSE_RANK`, `LAG` and `LEAD`, several keys, and string, date or boolean
  keys were compared engine against engine only (`WindowCrossCheck`, tables
  of up to 24 rows); `NameSorter`'s long-prefix path was named by no test.
  `fuzzWindowReference` holds them to their definitions over rows a
  comparator written in the test sorts, every key type, one to three keys,
  either direction and NULL placement, at chunks of one to three rows and
  under spill (W3). It found nothing wrong; a value read back from a spilled
  run is at its column's declared scale, as README says, so the reference
  compares decimals by value.

## Defects in the vim engine (2026-11-14, fixed)

The 2026-11-09 survey ran 2,000 generated key sequences through the vim
engine and through `nvim --clean --headless` a case at a time
([plans/testing/31](../plans/testing/31-gui-under-test.md)). What it found
that was a defect, not a difference of behaviour:

- **A bracket text object at the end of the text threw.** `di(`, `ci{`,
  `yib` or `vab` in an empty editor, or on the empty line after a last line
  break, started its search for the open bracket one character past the end
  (`VimText.bracketObject`) and raised `StringIndexOutOfBoundsException` out
  of `handleKey`; the GUI's key handler lost the key. The search starts at the
  text's last character there now, so the object finds nothing and fails as
  Neovim's does: the text and the mode stay, `c` does not insert, and `v`
  stays in visual mode (`VimEngineTest.anObjectAtTheEndOfTheTextFindsNothing`,
  every bracket and quote object). The quote objects look at the cursor's
  line alone and never threw.
- **A count before a register was typed into the text.** The command parser
  read `["x][count]` only, so in `2"ap` the `"` after the count was no
  command, `a` began an append and `p` was typed: `"ayiw`, `w`, `2"ap` on
  `foo bar` left `foo bpar` where Neovim leaves `foo bfoofooar`. It reads a
  count before the register, after it, or both now, the counts multiplied
  (`2"a3p` puts six), and of two registers the last (`"a2"b2yy` yanks four
  lines into `b`), as Neovim does (`VimEngineTest.aCountAroundARegister`).
- **The engine answered otherwise than Neovim in 666 of 2,000 generated
  cases.** Its reference is Neovim with its defaults (docs/conventions.md),
  so W3 of plans/testing/31 matched it, and 511 of them agree now
  (`VimEngineTest.neovimsAnswersTheEngineMissed` holds one of each kind).
  Where Neovim fails a command the engine now fails it too, rings the bell
  and stops a macro (decision 3 (a)): a count of lines from the last line
  (`2dd`, `2gUU`, `2>>`), a count of paragraphs past the first or last
  (`2{`, `3}`), too few words for `3daw` or paragraphs for `2dip`, `:join`
  on the last line, `u` and `<C-r>` with nothing to undo or redo, `w` from
  the text's last character, a visual put with nothing to put (which still
  deletes the selection, as vim deletes before it puts), and in insert mode
  an arrow key that cannot move, `<C-r>` of an empty register and `<C-w>` or
  `<C-u>` at the text's start (the bell only: the insert goes on). Where both
  acted but differently, the engine now acts as Neovim: `Y` is `y$` and `&`
  is `:&&` (Neovim's default mappings); visual `*` and `#` search for the
  selection (the same); a bracket object with no pair around the cursor
  takes the next one, across lines, and its inner part stops before a close
  bracket's line; word objects are vim's current_word (across lines, a
  failed one leaving the cursor where its search stopped, a wider visual
  selection grown, a visual line selection made characterwise, `VawU`);
  paragraph objects are vim's current_par (white lines may hold blanks);
  Enter drops the blanks that would lead the new line, a new line's indent
  is spaces, and a line holding only its autoindent loses it through
  `<C-t>`, `<C-d>`, `<BS>` and Enter as it does through `<Esc>`; `smarttab`
  (a tab after text reaches the next multiple of eight, `<BS>` in an indent
  goes back a shiftwidth, `<C-t>` and `<C-d>` round the indent); replace
  mode's `<C-w>` and `<C-u>` put back what they pass over, and a tab
  overwrites one character; `2O` puts its second line below the first;
  `.` repeats a `gi` as an `i`; a delete from a line's indent to a line's
  end takes the lines whole (vim's op_delete: `d2e` from an empty line);
  `h` and `l` with an operator at the line's edge cover nothing rather than
  fail (`x` on an empty line rings no bell); deleting nothing writes no
  register; a count of lines past the last or first line stops there
  (`5+`, `5$`); `gp` of lines at the end stays on the last line; `<C-f>`
  and `<C-b>` scroll the view a page as vim's onepage does and fail at its
  ends; and after any command but a motion, the column `j` and `k` aim for
  is where the cursor is. The other 155 cite the vim ledger's `vim-held`
  row below, held for the user.

## What the plan round trip held out (2026-11-13, held for the user)

The first `plan_roundtrip_fuzz_campaign` at a fresh seed after
[plans/testing/27](../plans/testing/27-vector-representations.md)'s W4
found a plan the printer cannot write back, whose fix is a choice:

- **A NULLIF whose first argument is a DOUBLE literal beside a DECIMAL
  compares by digits its plan does not keep.** NULLIF returns its first
  argument as it is (the one place the binder leaves `Ops.decimalCompare` a
  mixed pair, above), so in `NULLIF(1.0000, 0.10 - c2)`, `c2` a
  DECIMAL(9,2), the literal stays the DOUBLE 1.0, while the comparison reads
  it as the DECIMAL(5,4) of its written digits, as a number beside a DECIMAL
  is read, and casts `0.10 - c2` to the DECIMAL(12,4) the two meet as. The
  printer writes the DOUBLE as `1.0`, which meets `0.10 - c2` as a
  DECIMAL(10,2), so the printed query binds to another plan (seed
  20261113279279). The two answer alike but for values near a DECIMAL's 38
  digits, where the two casts overflow at different sizes. Either NULLIF
  returns such a literal as the DECIMAL the comparison reads it as (a result
  type changes: `NULLIF(1.0000, d)` is a DECIMAL(5,4), not a DOUBLE), or a
  literal keeps its written digits for the printer to write (a field of
  `LitExpr`). Until one is chosen, `PlanRoundTrip` sets aside the cast on the
  second argument of a NULLIF whose first is a DOUBLE literal.

## What the literature oracles held out (2026-11-02, held for the user)

Three findings of [plans/testing/16](../plans/testing/16-literature-oracles.md)'s
relations are choices rather than defects, so they are held for the user, each
with its repro, and the relation that found it reports it rather than failing:

- **T1. A DECIMAL compares with a float as a decimal, and fails on NaN.** An
  INT or BIGINT beside a FLOAT or DOUBLE column is read as a DOUBLE, so `i >
  f` over `f = NaN` answers (NaN sorts above every number); a DECIMAL beside
  one reads the float as a decimal (`Ops`: a decimal against any number as
  decimals), so `d > f`, `d = f`, `d IN (f)` and `d BETWEEN f AND x` fail
  while running with `Cannot cast NaN to decimal(10,0)`, and so do the
  infinities. Arithmetic, CASE, COALESCE and GREATEST refuse a DECIMAL beside
  a FLOAT as the query binds instead (`a FLOAT has no scale for a DECIMAL
  result to keep`). The options: refuse the comparison at bind time as the
  others are, compare as a DOUBLE as the integers do, or keep it. TypeCheck
  counts it (`float as a decimal`).
- **G1. The nested-loop guard's bound depends on the order the optimizer
  joins in.** It counts a join on an equality as its larger side, whatever
  pairing comes before it, so a key joined before a CROSS JOIN counts their
  product where joined after it does not, and a restriction that lets
  `JoinOrder` bring the key forward (an outer join made INNER joins a run; a
  WHERE equality keys a table) can be refused where the query is not:
  `SELECT x.k AS a FROM x CROSS JOIN t1 INNER JOIN t2 ON x.k = t2.k CROSS JOIN
  t3 RIGHT JOIN t4 ON t2.k = t4.k` (x a CTE of five rows, t1 4000, t2 0, t3
  3, t4 5001 rows) runs, and with the RIGHT JOIN made INNER is refused.
  Decision 3 made the guard monotone in the query's own join order only. CERT
  counts it (`refused only in the order the optimizer chose`).
- **E1. A restriction can be estimated larger once optimized.** The
  estimator sizes an inner join by its larger side, so a filter the
  optimizer pushes under one to the smaller side stops counting, where above
  the join it cut the estimate: a FULL JOIN made LEFT lets a WHERE on the
  left through, so `... FULL JOIN r0 AS t2 ON t0.c0 = t2.c0 WHERE t0.c1 = 3`
  over two million-row tables is estimated larger as a LEFT JOIN. The bound
  plans' estimates stay monotone, which CERT holds; it counts the optimized
  ones.

## Answers the PostgreSQL port settled (2026-11-01, all decided)

Porting Postgres's regression tests (`src/test/slt/postgres/`, with
Postgres's answers) found five answers that no decision covered, four in the
first four files and one in float8.sql. Their records were held out of the
scripts until each was decided; they are in the scripts now, a logarithm's
and an underflow's as `skipif transformer` with the id of its rule in the
[ledger below](#answers-that-differ-from-other-engines-by-design). Details are
in [plans/testing/05](../plans/testing/05-plans-as-sql.md).

- **`COUNT()` with no argument was `COUNT(*)`**, as SQLite and DuckDB read
  it, on purpose in `LogicalBuilder` and in no doc. Postgres refuses it, and so
  does the engine now, as an aggregate and in a window, naming `COUNT(*)` and
  `COUNT(x)`.
- **A ROWS frame offset past INT was refused**, where a RANGE offset of any
  size ran. A ROWS offset is now any `BIGINT`, and `WindowExec.rowsBound`
  stops a row's position plus its `FOLLOWING` offset at `Long.MaxValue`, past
  which the sum wrapped to a frame that ended before its row.
- **A square root or a logarithm outside its domain was `NaN`**, or
  `-Infinity` at zero: `SQRT` of less than zero, `LN`, `LOG10` and `LOG2` of
  zero or less, and `LOG` to a base of zero or less or of 1, which Postgres
  refuses. Each is now NULL, as a division by zero is; `NaN` stays `NaN`.
  After the round the rule took in every math function Postgres refuses an
  argument of: `ASIN` and `ACOS` past -1 or 1, `SIN`, `COS` and `TAN` of an
  infinity, and `POWER` of zero to a negative power and of a negative number
  to a finite power that is not whole (Java's `NaN` or infinity). `POWER` is
  otherwise C's `pow`: 1 to any power, and -1 to an infinite one, is 1, as
  Postgres, DuckDB and SQLite answer, where Java's `pow` gave `NaN`.
- **One-argument `LOG(x)` was the natural logarithm**, as in MySQL, Spark and
  SQL Server, where Postgres, SQLite and DuckDB read base 10. It is now
  refused, naming `LN(x)`, `LOG10(x)` and `LOG(base, x)`.
- **A `DOUBLE` (or `FLOAT`) result too small to hold was 0, and still is**:
  `EXP(-1000.0)`, `POWER(0.5, 2000.0)` and `1e-200 * 1e-200` are 0.0, -0.0
  when negative, where Postgres raises `value out of range: underflow`
  (float8.sql:188 and 196). No rule said so. It stays IEEE's answer, as in
  Java, Spark, DuckDB, SQLite and MySQL: the counterpart of a result past the
  range being an infinity (`1e308 * 10`), so neither end of the range is an
  error. A subnormal result is kept, as in Postgres, and text or a literal
  too small for a `DOUBLE` (`'1e-400'`, `1e-400`) is still refused, as is a
  narrowing `CAST` to `FLOAT` that would be 0. `types/float_equality.test`
  pins it.

## What the Spark port left out (2026-11-02, held for the user)

Porting Spark's SQL query tests (`src/test/slt/spark/`, with Spark's ANSI
answers, [plans/testing/10](../plans/testing/10-spark-typing-ports.md)) took
three decisions overnight, as recommended and not yet confirmed by the user: a
query writes `CAST(x AS DECIMAL(p,s))`; an `INT` or `BIGINT` beside a `FLOAT`
is a `DOUBLE`; and a `BIGINT` beside a `DECIMAL` stays a `DECIMAL(19,0)`
(`bigint-decimal`). Every other answer the engine gives otherwise is a rule of
the ledger below, decided before the port. What the scripts leave out:

- **Records that need what the engine lacks** (1,317 statements):
  `TINYINT`, `SMALLINT`, `BINARY` and `X''` literals, `INTERVAL` (and text
  minus a date or a timestamp, an `INTERVAL` in Spark), `TIME`, arrays and
  maps, Spark's functions and operators (`pmod`, `div`, `<=>`, `date()`,
  `string()` and the rest), the literal suffixes `Y`, `S`, `L` and `D`, a bare
  `DECIMAL` (Spark's `DECIMAL(10,0)`), and decimalArithmeticOperations.sql's
  half under `allowPrecisionLoss=false`, which gives a NULL or an error past 38
  digits where the engine, like Spark by default, gives way on the scale.
- **Records both engines refuse, for different reasons** (42), held out as
  findings, since one engine's refusal for another reason is no agreement. In
  each the engine refuses by a decided rule before it reaches what Spark
  refuses. 32 are decimalPrecision.sql's timestamps written with the operator
  under test for their dashes (`cast('2017*12*11 09:30:00.0' as timestamp) *
  ...`, as Spark's input has them): Spark refuses the operator's types without
  reading the text, the engine reads a CAST's string literal when the query is
  bound and refuses the text first. 7 are `cast('1' as boolean) IN (...)` with a
  number or a date in the list, where Spark refuses the list's types and the
  engine `'1'` as no BOOLEAN first (`bool-text`). 3 are RANGE frames ordered by
  a STRING, a BOOLEAN or a TIMESTAMP, where Spark refuses the frame's type and
  the engine `PARTITION BY 1` first (`window-constant-key`). No answer differs
  in any of them, and the recommendation is to leave them out as they are.
- **Records whose outcome changes with the JVM's locale** (3), held out as a
  defect: implicitTypeCasts.sql writes `like` in lower case (`select 1 like
  '%'`), and under a Turkish default locale, as the whole-suite configuration
  `zone` runs, JSqlParser upper-cases the keyword to `LİKE`, which is no
  constant of its `LikeExpression.KeyWord`, and the query is a parse error
  naming the parser's class. Upper-case `LIKE` parses in every locale. The
  converter runs each record in that locale too and holds out any whose
  outcome changes. The recommendation is for the parser to read SQL in a
  locale-independent way (the user's choice how: plans/testing/10's Outcome).
  DuckDB's scripts and Calcite's operator checks write the keyword in lower
  case too (8 records of `src/test/slt/duckdb/`, the 6 run all in
  `test_ilike_escape.test`, and 134 of `semantics/calcite.txt`'s checks, 29 of
  which the engine answers), and there the runner writes `like`, `ilike`,
  `rlike` and `similar` upper-case before the engine reads them
  (`Dialect.upperLikes`, plans/testing/34), which cannot change what a query
  means, so they run under `zone` as in the default: the parser's defect stays
  held, and those records do not show it.

## What the second PostgreSQL port held out (2026-11-02, held for the user)

Porting ten more of Postgres's regression tests (`src/test/slt/postgres/`,
[plans/testing/11](../plans/testing/11-postgres-ports-round-two.md)) took its
five decisions overnight, as recommended and not yet confirmed by the user:
REL_18_6 for every port, a SMALLINT value written as an INT where no answer
depends on SMALLINT's range, a `CHAR(n)` column a STRING holding each value
unpadded, Postgres's output vendored and checked in `slt_test`, and the ten
files of the plan. Every other answer the engine gives otherwise is a rule of
the ledger below, decided before the port (`int-text` joined it as a row of
plans/robustness/24's rule). What the scripts hold out:

- **Records both engines refuse, for different reasons**, held out as Spark's
  were, since one engine's refusal for another reason is no agreement. In
  each the engine refuses by a decided rule before it reaches what Postgres
  refuses: int4.sql's and int8.sql's six texts each of a number one past
  `INT`'s or `BIGINT`'s range in base 2, 8 or 16 (`int4 '0x80000000'`), out of
  range for Postgres and no integer of the engine's grammar (`int-text`); and
  date.sql's 31 texts Postgres reads in a DateStyle format and finds a field
  out of range in (`1/8/1999` under YMD), or a date past one end of its range
  (`4714-11-23 BC`, `5874898-01-01`), all no ISO date of the engine's grammar
  (`date-text-iso`). No answer differs. The recommendation is to leave them
  out.
- **A number immediately followed by a letter is read as the number and an
  alias** (numerology.sql:48-52, 78): `SELECT 0.a`, `0.0a`, `.0a`, `0.0e1a`
  and `0.0e` answer 0.0 in a column named `a` or `e`, where Postgres refuses
  each (`trailing junk after numeric literal`), and `SELECT .000_005` answers
  0.0 in a column `_005`, where Postgres reads 0.000005. These are silent
  misreads: a query that looks like a number gets another one. The
  recommendation is to refuse a numeric literal immediately followed by a
  letter or `_`, as Postgres 15 and later do, naming the text.
- **A number Postgres 16 reads is refused as an unknown column or a parse
  error** (26 of numerology.sql's statements): binary and octal integer
  literals (`0b100101`, `0o273`) are `Unknown column '0b100101'. Available:
  []`, and digits with `_` between them are an unknown column (`1_000_000`,
  `0x1EEE_FFFF`) or a parse error in the parser's words (`1_000.000_005`,
  `1_000.`, `1_000.5e0_1`). A hexadecimal integer (`0x42F`) is refused as such
  (`refused-hex-literal`), and those records are skipped under that rule. No
  decision says whether the others are numbers. The options: read them as
  Postgres 16 does, or refuse each by name as the hexadecimal literal is
  (recommended: a refusal that names the literal, so the text is not taken
  for a column, with reading them a later choice).
- **Text Postgres refuses as a malformed number, the engine refuses as
  something else** (18): `123abc`, `0x0o`, `0b`, `1b`, `0x`, `1x`, `100_`,
  `1_000._5` and the rest are an unknown column, and `0.0e+a`, `1_000_.5`,
  `1_000.5_` and `1_000.5e_1` a parse error, where Postgres says `trailing
  junk after numeric literal` or `invalid binary integer`. Both refuse; the
  engine's words name a column the text is not. They are held out with the
  rest of numerology.sql's literals, and settle with the decision above.
- **`GROUP BY` an output column's name is refused** (numerology.sql:172):
  `SELECT f1 AS two, ... GROUP BY two` is `Unknown column 'two'`, where
  Postgres groups by the output column when no input column has the name, as
  MySQL, SQLite and DuckDB do; SQL-92 does not allow it. The README states
  how `ORDER BY` reads a name and says nothing of `GROUP BY`. The options:
  accept it, under `ORDER BY`'s rule (an output column first, refused where
  it is ambiguous), or keep refusing it and say so in the README, where a
  `GROUP BY` key is described (recommended: accept it, since the engine
  already resolves output names in `ORDER BY`).
- **An alias named `minus` is a parse error.** JSqlParser 5.2 reserves
  `MINUS`, Oracle's spelling of `EXCEPT`, so `SELECT q1 - q2 AS minus FROM
  INT8_TBL` (int8.sql:66 and 69), which Postgres runs, fails with `SQL parse
  error: Encountered unexpected token: "minus" "MINUS"`, the parser's words;
  `AS "minus"` runs, and the port writes it so, a rewrite that cannot change
  what the query means. No doc lists the words a name must quote for the
  parser. The recommendation is to say so where the README describes names
  (`MINUS` with the words the parser reserves), and to name the word in the
  refusal rather than the parser's tokens.

## What CockroachDB's logic tests held out (2026-11-02, held for the user)

Vendoring thirty of CockroachDB v23.2.0's logic tests (`src/test/slt/cockroach/`,
[plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md))
took the plan's decisions overnight, as recommended and not yet confirmed by
the user: the files vendored as they are and read through a dialect, a column
of a type the engine has not left out of its table and a record that reads it
skipped under a `no-<type>` rule, every record under every mode. Records the
engine answers otherwise by a decided rule are skipped under it (two rows
joined the ledger as rows of rules already decided: `avg-sum-int`, since v1,
and `names-ignore-case`, the user's of 2026-10-30); what the engine or the
runner lacks is held, `onlyif cockroachdb # needs ...`. What no decision covers
is held as a finding, `onlyif cockroachdb # held: finding C<n>`, and runs once
in `slt_test`, which fails once the engine gives CockroachDB's answer:

- **C1. An alias after a qualified star is dropped** (`select`, 1): `SELECT
  kv.* AS foo FROM kv` returns `kv`'s columns under their own names, where
  CockroachDB refuses it (`"kv.*" cannot be aliased`). The binder reads no
  alias there, and nothing refuses it, so the clause vanishes, which
  plans/robustness/01 set out to stop. The options: refuse `t.* AS x` by name,
  as `UnsupportedClauses` refuses the other clauses the binder does not read
  (recommended); or keep it.
- **C2. A DOUBLE or FLOAT cast to text prints as Java prints it** (`float` 4,
  `cast` 1): `CAST(f AS STRING)` is `0.0`, `1.2345678901234567E-4`,
  `1.2345678901234568E22` and, for a FLOAT, `0.33333334`, where CockroachDB
  and Postgres write `0`, `0.00012345678901234567`, `1.2345678901234568e+22`
  and the float's shortest decimal. The options: print a float's text as
  Postgres does, the shortest digits with no trailing `.0` and an exponent only
  past its range (recommended, since text a CAST makes is compared, joined and
  written out); or keep Java's and state it with the cast rules.
- **C3. A TIMESTAMP cast to text prints as an ISO instant** (`datetime`, 1):
  `CAST(TIMESTAMP '2016-02-10 19:46:33.306157' AS STRING)` is
  `2016-02-10T19:46:33.306157Z`, where CockroachDB and Postgres write
  `2016-02-10 19:46:33.306157`. The options as C2's: SQL's form (recommended),
  or keep it and say so.
- **C4. Text with a UTC offset cast to TIMESTAMP moves to UTC** (`datetime`, 3):
  `CAST('2015-08-25 05:45:45-01:00' AS TIMESTAMP)` is `06:45:45`, where
  CockroachDB and Postgres, whose `TIMESTAMP` has no time zone, drop the offset
  (`05:45:45`). The options: refuse an offset in text cast to a TIMESTAMP, as a
  CAST reads its text strictly (recommended: the value is a `TIMESTAMPTZ`'s,
  which the engine has not); drop it as Postgres does; or keep converting.
- **C5. A DATE before 4714 BC is a date** (`datetime`, 1): `CAST('-5632-12-26'
  AS DATE)` answers, where CockroachDB and Postgres refuse it as out of range.
  The options: keep the wider range and give it a ledger row (recommended); or
  refuse a date outside Postgres's range.
- **C6. An unquoted name names its output column as written** (`select` 2,
  `case_sensitive_names` 1): `SELECT -488 AS OF` names its column `OF` and
  `SELECT x, X` names them `x` and `X`, where CockroachDB and Postgres fold an
  unquoted name to lower case (`of`, `x`). The options: keep the written case,
  as Spark and DuckDB do, beside the user's rule that names match regardless
  of case, with a ledger row (recommended); or fold unquoted names.
- **C7. Records both engines refuse, for different reasons** (15): in each the
  engine refuses by a rule of its own before it reaches CockroachDB's reason:
  a `LIMIT` or `OFFSET` that is no literal (`LIMIT sum(v)`, `LIMIT x`, 6),
  `HAVING k` over a `k` outside `GROUP BY` (CockroachDB: not a boolean),
  `WHERE 'hello'` (a STRING condition), text that is no ISO date of the
  engine's grammar (`4714-11-24 BC`, `infinity`, `5874897-12-31`,
  `05-07-2020`, 6, where CockroachDB finds a date out of range), and a BIGINT
  cast to TIMESTAMP, which the engine has no cast for. No answer differs. The
  recommendation is to leave them held, as the Spark and Postgres ports did.

## What DataFusion's sqllogictest files held out (2026-11-02, held for the user)

Vendoring 27 of Apache DataFusion's sqllogictest files at `934691e`
(`src/test/slt/datafusion/`,
[plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md))
took the same decisions overnight. DataFusion's answers outside `pg_compat`
are one engine's, so each difference was read before it was put down to a
rule: most are the ledger's (`nulls-sort-low`, since DataFusion sorts NULL
last under `ASC`; `div-zero-null` and `math-domain-null`, where DataFusion
answers an infinity or NaN or raises an error; `decimal-result-type`), and its
`EXPLAIN` records print DataFusion's own plans and are held for it. What no
decision covers, held as `onlyif datafusion # held: finding D<n>`:

- **D1. `ROUND` takes a number of places past INT** (`math`, `scalar`, 2):
  `round(1.25, 2147483648)` answers 1.25, where DataFusion refuses the places
  as past its i32. The options: refuse places past INT, naming them
  (recommended, beside the README's LIMIT and OFFSET past BIGINT); or keep it.
- **D2. `CONCAT` of no arguments is the empty string** (`scalar`, 1), where
  DataFusion refuses it. The options: refuse it, as `COUNT()` is refused
  (recommended); or keep it.
- **D3. `CONCAT(NULL)` is NULL** (`expr`, 1), where DataFusion, like Postgres's
  `concat()`, skips a NULL argument and answers the empty string. The engine's
  `CONCAT` is `||` by another name. The options: keep it and say so where the
  README lists the string functions (recommended); or skip NULLs as Postgres's
  `concat()` does.
- **D4. Two output columns may share a name** (`aggregate`, 1): `SELECT state,
  sum(salary) AS state ... GROUP BY state` answers, where DataFusion refuses
  the second `state`. Postgres answers too. The recommendation is to keep it,
  with a ledger row.
- **D5. A window frame that starts after it ends is empty** (`window`, 2):
  `RANGE BETWEEN 1 PRECEDING AND 2 PRECEDING` counts no rows, where DataFusion
  refuses the frame; Postgres answers as the engine does. The recommendation
  is to keep it, with a ledger row.
- **D6. A sliding window's `VAR` and `STDDEV` agree with DataFusion's to 11
  digits** (`window`, 1), not the 15 a DOUBLE is compared at: the engine's
  answer over the integer column is exact, the double nearest 46721⅓, and
  DataFusion's `46721.33333333174` is not. No change is recommended; the
  record stays held, as one engine's less exact answer.
- **D7. Records both engines refuse, for different reasons** (27): the engine
  refuses by a rule of its own first (a NOT of an integer, a string condition,
  a `LIMIT` that is no literal, `HAVING` or `GROUP BY` an output name, a LAG
  offset that is no literal, a RANGE offset written as text, a self-join with
  no aliases, a numeric literal past `DECIMAL`'s 38 digits), where DataFusion
  refuses for its own. The recommendation is to leave them held.

## What the external file fixtures held out (2026-11-02, held for the user)

Vendoring apache/parquet-testing's files (`src/test/data/parquet-testing/`)
and DuckDB's, PapaParse's and csv-spectrum's CSV inputs (`src/test/data/csv/`,
[plans/testing/13](../plans/testing/13-external-file-fixtures.md)), and
comparing the engine's reading of each with pyarrow 26's, DuckDB 2.0's and the
other parsers', found what no decision covers yet. Each is held in its
manifest with a `# held` comment beside the engine's present answer, so the
test fails if that answer changes.

- **P1. A column chunk whose stated length leaves out its dictionary page's
  header is read alone wrong, by parquet-mr** (`nation.dict-malformed.parquet`,
  written by an old parquet-cpp: the `name` chunk is given 322 bytes, and its
  pages, from the dictionary page's 15-byte header to the end of its data
  page, take 337). Read with the file's other columns, parquet-mr fails on
  the row group, and the engine refuses it cleanly (`row group 0 cannot be
  read`) where pyarrow reads its 25 rows. Read alone, `SELECT name FROM t`,
  parquet-mr decodes rows 8 to 24 as `ALGERIA`, with no error, where pyarrow
  reads `INDIA`, `INDONESIA` and the rest: a silent wrong answer. The options:
  check each chunk's page headers against its stated length before reading
  it, and refuse a chunk whose pages run past it, naming the column
  (recommended: the wrong answer becomes a refusal, at the cost of walking a
  chunk's page headers, which parquet-mr reads anyway); read past the stated
  length as pyarrow does; or keep it. Measured again by
  [plans/testing/23](../plans/testing/23-malformed-parquet.md) (W6): the
  wrong answer was still there, and was half the engine's own. parquet-mr's
  `WorkaroundChunk` reads the 15 bytes a page runs past its chunk into a
  buffer it never flips, so the page it hands over holds none of them
  (`BytesInput.from` counts each buffer's remaining bytes), and the engine's
  decoder, as parquet-mr's, read the bit-packed indices those bytes held as
  zeros, index 0, `ALGERIA`. The decoder reads only the values a page's bytes
  hold now (`RleHybrid.unpackBlock`), so `SELECT name FROM t` is refused
  (`... column 'name', row group 0: a page does not decode: RLE / bit-packed
  data ends before its values`) as the whole file is, and no read gives a
  wrong answer; pyarrow, which pads every chunk of a file this old writer
  wrote (Arrow's PARQUET-816 workaround), reads its 25 rows. Which of the
  first two options, the refusal or reading past the stated length as
  pyarrow does, is still the user's.
- **P2. `LZ4` written as bare blocks is refused** (`non_hadoop_lz4_compressed.parquet`):
  early parquet-cpp wrote `LZ4` pages without Hadoop's framing, which Hadoop's
  codec reads as a corrupt frame, so the page does not decode; pyarrow tries
  Hadoop's framing and falls back to a bare block. The options: keep the
  refusal (recommended: the format's `LZ4` is Hadoop's, and guessing the
  framing is how pyarrow reads it); or fall back to a bare block as pyarrow
  does, which `PageCodecs.Lz4Hadoop` could do around aircompressor's LZ4.
- **P3. A `STRING` column whose bytes are not UTF-8 reads with U+FFFD**: a
  value `C3 28` reads as `�(`, through parquet-mr's `toStringUsingUTF8`, where
  a CSV file's bytes that are no text fail the read, naming the line, and so
  does such a value of a column `binaryAsString` reads. The options: fail the
  read, naming the column and row, as both of those do (recommended); or keep
  it, and say so in the README's parquet section.

- **C1. An escape before a character that is not the quote is dropped**
  (PapaParse's "Custom escape character not used for escaping",
  `papaparse/parse/076.csv`): with `escape` `\`, the quoted field `"c\d"`
  reads `cd`, where PapaParse reads `c\d`, an escape escaping only the quote
  (and itself). The README says an escape that is not the quote "escapes the
  quote and itself inside quotes", and nothing of the escape before another
  character. The options: keep the escape before any other character as text,
  as PapaParse and DuckDB do (recommended: the README's rule, read
  literally); or say in the README that it escapes any character.

The CSV corpus found nothing else no decision covers: under the engine's
options DuckDB reads its files as the engine does, value for value, but where
a ledger rule parts them, and PapaParse's and csv-spectrum's readings differ
only by the ledger's CSV rules (`csv-empty-null`, `csv-blank-line`,
`csv-text-after-quote`, `csv-line-ends`, `csv-inference`, and the refusals of
ragged rows, unclosed quotes and repeated header names). csv-spectrum's
`location_coordinates` pair is held as a defect of the fixture: its JSON holds
no row of its CSV.

## What the agreed corpus held out (2026-11-02, held for the user)

The corpus of answers Postgres and DuckDB agree on (`src/test/slt/agreed/`,
[plans/testing/14](../plans/testing/14-multi-engine-generated-corpus.md)) took
the plan's five decisions overnight, as recommended and not yet confirmed by
the user: the fuzz generators through a portable renderer, in a testonly Scala
tool running `psql` and `duckdb` as subprocesses; about 3,000 records near
1 MB; a DOUBLE agreeing exactly where both references give the same shortest
value, else to 15 significant digits as `T`, else not at all; a record both
references answer one way and the engine another by a decided rule written
`skipif transformer <id>` with its twin; and Postgres and DuckDB as the
references. A record the engine answers otherwise by a rule no decision covers
is held out, unwritten, once Postgres, given the query with the engine's rule
written in (`PortableSql.HeldRules`), gives the engine's answer; any other
difference would be a finding of its own, and there was none:

- **A1. A SUBSTRING position before the first character counts from the
  first** (new; 12 records, 11 of them under D3 too): `SUBSTRING('abc', 0, 2)`
  is `ab` and `SUBSTRING('abc', 0, 1)` is `a`, where Postgres and DuckDB count
  the positions before the first character toward the length, `a` and the
  empty string, as the standard's `SUBSTRING('abc' FROM 0 FOR 2)` does. A
  negative start parts the two references (Postgres counts it the same way,
  DuckDB from the string's end), so only a start of 0 is a record. The README
  states the engine's rule, which is Spark's. The options: keep it, with a
  ledger row (recommended: it is stated, and the generated queries that meet
  it are otherwise right); or count the positions before the first character,
  as the standard and Postgres do.
- **D3 of [plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md),
  `CONCAT` of a NULL is NULL** (35 records): `CONCAT('a', NULL, 'b')` is NULL,
  where both references skip the NULL argument (`ab`, and `CONCAT(NULL)` the
  empty string). Held there already, with its options.
- **C3 of plans/testing/12, a TIMESTAMP cast to text is its ISO instant** (9
  records): `2024-03-10T07:00:00.000001Z`, where both references write
  `2024-03-10 07:00:00.000001`. Held there already, with its options; the
  engine's CSV writer writes the same instant text, so the cast is consistent
  with what the engine writes. C2, a float's text, is a construct the renderer
  does not draw (each of the three prints a float its own way).

Where the two references disagree with each other the record is dropped, 11
times in all, each a place where the engine's docs should say which it
follows: DuckDB computes a DECIMAL quotient in DOUBLE, so the `%`, the
`ROUND`, the comparison or the `DISTINCT` over one, or its last digits, differ
from Postgres's exact numeric (4; the engine is exact, as Postgres is, and the
README says so); a `SUBSTRING` from a negative position (3; A1 above); a
`STDDEV` past its 15th digit (1; `double-precision`); a `CORR` of no variance,
NULL in Postgres and the engine and NaN in DuckDB (1; the README does not
say); and a lone `NULL` beside a `bytea`, which Postgres types as text and
refuses (2; the engine's NULL takes the type it meets, as the README says). What the
renderer does not draw because the references part by their rules is counted
in testing.md ("The agreed corpus"): Postgres has no `MIN` or `MAX` of a
boolean or a `bytea`, no `%` of a float, no `SUBSTRING` or `ROUND` position
of a BIGINT and no cast from a boolean but to an integer; it rounds a float
half to even where DuckDB and the engine round half away; and each engine
widens a `REAL` in arithmetic its own way.

The by-design records the corpus writes cite their rules: 51
`decimal-result-type`, a DECIMAL the engine rounds inside a query to the type
its rules give (a quotient's six places and more under a product, an average,
a scale given way past 38 digits), each confirmed by Postgres computing the
query with the engine's types written in; and one `double-precision`, a
`VAR_SAMP` whose last digits the engine's DOUBLE arithmetic moves. One more
query, a `STDDEV_SAMP` whose 15th digit moved under the `spill` mode, the order
its partial results merge in, was not written: no defect, the
`double-precision` rule again, which the runner's own CockroachDB and
DataFusion comparisons allow for.

## What the bytecode rules hold out (2026-11-02, held for the user)

[plans/testing/18](../plans/testing/18-one-rule-per-concept-in-bytecode.md)'s
rules found methods that do what a rule bans and that no decision names. None
is a defect. Each is allowed in its rule's `held` list in
`bytecode/BytecodeRules.scala`, saying why, until the user decides:

- **R2: `FunctionCatalog`'s POWER domain.** `math.floor(y) != y`, whether an
  exponent is whole, in the catalog's description of when POWER is NULL
  (`FunctionCatalog.Entries`): the test `Funcs.apply` makes, which R2 allows,
  written a second time by plans/testing/09.
- **R6: the chaos points' generator.** `Chaos.draw` and the per-thread state
  it draws from (`Chaos$ThreadState`) make nothing, a yield or a sleep of 0 to
  2 ms from a `SplittableRandom` seeded per thread from `-Dtransformer.chaos`
  (plans/testing/17). It moves when a thread runs, never a value, and is off
  unless the setting is set; it was written after the rule's plan, so no
  decision names it.
- **R7: the leak audit's exit report.** `LeakAudit.exit`, under
  `-Dtransformer.audit_leaks=true` only (plans/testing/17), prints what a JVM
  left open to standard error and halts it with status 117, so Bazel fails the
  target: a report at exit that no warning can carry. Written after the rule's
  plan, so no decision names it.

## What the mutation campaign held out (2026-11-02, held for the user)

[plans/testing/19](../plans/testing/19-mutation-testing.md)'s campaign gave
every surviving mutant a test or a ledger line where it could
([testing.md](testing.md#the-2026-11-02-campaign)). Ten are held instead.

**A latent defect, fixed since by plans/testing/30** (its walk starts at the
root for such a pattern; `JobPathsTest.discoverWalksAPatternRightUnderTheRootFromTheRoot`
writes at the root of an in-memory file system). `TaskRunRecord.discover`, which the GUI's partition
picker calls, found its walk's root by `splitAtFirstWildcard`: everything
before the last `/` ahead of the first `*`. For a pattern whose first
templated segment sits right under `/`, that is the empty string, which
`Paths.get("")` reads as the working directory:

```scala
TaskRunRecord.discover("/day={{ today }}")
// splitAtFirstWildcard("/day=*") is ("", "day=*"): the walk starts in the
// working directory, not at /, so /day=20260101/_run.json is never found.
```

The mutant `lastSep <= 0`, which takes that case for a pattern with no `/`
at all, gives `"."`, the same directory, and survived every test. Held:
writing under `/` takes privileges no test has (macOS's system volume is
read-only), and the fix (the root `/` when the separator is the first
character) changes what the picker shows.

**Nine survivors believed equivalent**, held out of
`tools/mutation/equivalent.tsv` by the rule that no more than a quarter of a
file's survivors go there (conventions.md, "A surviving mutant gets a test or
a ledger line"): a file with one or two survivors may put none there. Each
changes no answer, as far as reading the code shows:

- `Funcs.substring`, `length <= 0` as `< 0`: a length of 0 takes the other
  branch, which takes 0 code points, the same empty string.
- `WindowExec.rowsBound`, a frame's start at UNBOUNDED PRECEDING as row 1: a
  frame from UNBOUNDED PRECEDING is aggregated from its first row, reading
  only each row's end.
- `LongHashMap`'s first threshold as `math.min(1, ...)`: the map resizes at
  its second entry, and the resize sets the threshold anew.
- `CsvValues.classify`'s count of digits with the sign added, or never taken
  off: the count only decides when to skip an INT or BIGINT parse, whose
  answer is the same.
- `DataJob`'s event loop without its chaos point: chaos is off in the suite,
  and under `chaos_job_test` the other two `JobEvent` points still pass.
- `DataJob`'s allocation delta with a reading of 0 counted as none (`<= 0`
  twice, `< 1`): a task thread's allocated bytes are never 0 at its start or
  its end.

## What the 2026-11-23 mutation campaign held out (held for the user)

[plans/testing/33](../plans/testing/33-coverage-and-mutation-again.md)'s
campaign ([testing.md](testing.md#the-2026-11-23-campaign)) gave 17 of its 37
survivors a test and one a ledger line. Nineteen are held, none a defect.

**Fifteen believed equivalent**, held out of `tools/mutation/equivalent.tsv`
by the rule that no more than a quarter of a file's survivors go there
(conventions.md, "A surviving mutant gets a test or a ledger line"). Each
changes no answer, as far as reading the code shows:

- `SortExec`'s merge tree, `if (k == 1) 0 else winners(1)` as `k == 0`: a
  merge has a cursor at least, and for one the leaf `winners(1)` is cursor 0.
- `WindowExec`'s `peakBuffered` starting at 1: any row buffered sets it to 1
  at least, and the window spills only rows it holds; `putLong`'s
  `name >>> shift` as `>>`: a row's name is never negative.
- `ColumnEncoder`'s dictionary ids growing by one where they doubled: the
  cost alone changes; `Math.toIntExact` of a page's levels' size as `toInt`:
  a page's levels are far below 2^31 bytes.
- `KeyedRows`' groups copied to `2g - 1` where `2g`: the array starts at 16,
  so group `g` still fits; the hash under the hashzero configuration 1 where
  0: one constant serves as well as another.
- `ParallelDrain.eachPartition`'s `math.min(inFlight, n)` as `min(n,
  inFlight)`: the function is symmetric. W4's `argument` operator should
  leave a symmetric function's arguments alone (`math.min`, `math.max`).
- `KeyOrder`'s NULL order given `nullsFirst` and `asc` swapped: every value
  of a NULL-typed key is NULL, and two NULLs tie.
- `PageCodecs`' ZSTD block header `>>> 3` as `>> 3`, `ParquetFooter`'s
  compact-thrift field header `>>> 4` as `>> 4`: both read bytes as 0 to 255
  (three bytes and one), never negative.
- `IoDoor.readAllBytes`' armed loop going on at a read of 1 byte or more
  where 0 or more: a file channel's read into a buffer with room returns -1
  or a byte at least.
- `PathGlob`'s lead of a path that starts with a pattern character taken as
  the whole path: neither names an absolute path, so neither has a root.
- `ExchangeExec`'s NULL-key counter added to at 0 rows too: adding 0 leaves
  it as it was.
- `HashPartitioner`'s loop for a vector of another class one row longer: no
  key's vector reaches that arm, and a NULL vector's would set one NULL bit
  past the rows, which nothing reads.

**Four out of a test's reach**, not equivalent:

- `WindowExec`'s refusal of more chunks than a window takes: it needs a
  partition past 2^31 rows, or chunks of 2^30 rows each, which no test's heap
  holds (a chunk is allocated whole); past it the rows' names would wrap.
- `ScrambledPlan`'s choice of stale or fresh bits each batch, as stale every
  batch: the plan wraps operators only under `-Dtransformer.scramble`, and no
  test asks which kind each batch was handed.
- `ParquetWriter`'s draw of `parquet_page_bytes` from 2 KB where 1 KB: only a
  seeded JVM draws, and no test pins which size a seed draws.
- `ParquetFooter.FileBytes`' block limit as the larger of its capacity and
  the bytes left: it reads a file for a page walk the stream did not see
  whole, which no file the tests read needs (W2's `Untested:` lines of
  `ParquetReader` and `ParquetFooter`).

## Defects the GUI's tests found (2026-11-14, fixed)

[plans/testing/31](../plans/testing/31-gui-under-test.md) drove the job GUI's
session from a real run and its windows on a headless platform:

- **A task that failed or was skipped showed no record until the job was
  reopened.** `JobSession.markTaskFinished` read a finished task's
  `_run.json` from the output path its result gives, which only a task that
  wrote output has, so the record the runner writes where a failed or
  skipped task writes was missing from the session that ran it and there
  once the job was opened again. It reads the record where the task writes
  now, when the record names the task, as a reopen does
  (`JobSessionLiveTest`, which fails before the fix, and the DAG fuzzer's
  `checkLive`, a session fed each generated run's callbacks and held to a
  reopen of its output).

## What the program's transcripts and its docs found (2026-11-15)

[plans/testing/32](../plans/testing/32-product-transcripts-and-docs-as-tests.md)
ran the program as a user starts it, a child JVM a command, and held what it
prints (`cli:transcript_test`), printed every format of a generated table and
read it back (`fuzz:print_read_back_fuzz_test`):

- **A column's name broke a table's header — fixed.** A CSV header can give a
  column any characters. A table's header and line mode printed a name as it
  is, so a name holding a line break split the header across two lines and a
  tab misaligned it; Markdown escaped it. A name now shows as a value does
  (`ResultPrinterTest.aColumnsNameIsShownAsAValueIs`, which fails before the
  fix).
- **What a table shows as an escape.** A table, line mode and Markdown show a
  value, and a column's name, as the CSV writer writes it, but for the
  characters `ResultPrinter.escaped` names, which each print as an escape
  (`\n`, `\r`, `\t`, else `\u` and four hex digits): the ISO control
  characters; the line and paragraph separators U+2028 and U+2029, which a
  terminal or an editor may break a line at; and Unicode's bidirectional
  controls, the marks U+061C, U+200E and U+200F, the embeddings and overrides
  U+202A to U+202E and the isolates U+2066 to U+2069, each of which reorders
  the text after it on a terminal, the table's bars included (decision 1 (a),
  taken while the user was away, 2026-11-10, not yet confirmed). Other
  invisible characters (a zero-width joiner, U+FEFF, a no-break space) show as
  they are: they take the columns JLine's width table gives them, and the
  table lines up by those. CSV, TSV, JSON and JSON Lines write every character
  as it is, as data. `print_read_back_fuzz_test` holds a table and Markdown to
  one display width a line and to none of these characters raw.
- **A backslash just before a doubled quote ends a string literal — held.**
  README has a `\` escape nothing and a doubled quote inside a literal be one
  quote, so `'a\''b'` is `a\'b` and `'C:\'''` is `C:\'`. JSqlParser's lexer
  reads the quote after a backslash as the literal's end and the next as
  another literal's start, so the engine refuses both
  (`SELECT 'a\''b' AS v`: `Encountered unexpected token: "AS"`, the second
  literal read as an alias). `'a\'` alone is `a\`, as README says. How a
  script is cut into statements is the same either way (the characters inside
  quotes are the same), and `slt:statement_split_test` holds the cut to that
  lexer. Held for the user: the engine would have to read string literals
  ahead of JSqlParser.

## What the outside corpora of 2026-11-15 found

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) ran DuckDB's
own scripts, Spark's golden files, PostgreSQL's remaining regression files and
Calcite's operator checks against the engine:

- **`COUNT(t.*)` and `COUNT(DISTINCT *)` read as `COUNT(*)` — fixed.** README's
  grammar gives `COUNT(*)`, `COUNT(col)` and `COUNT(DISTINCT col)`, and the
  binder refuses a star anywhere else ("only COUNT(*) and the SELECT list take
  one"), but a qualified star is an `AllColumns` in JSqlParser's tree, so
  `COUNT(t.*)` took the star's branch: it counted an outer join's padded rows,
  where PostgreSQL and DuckDB count only the rows `t` gave (DuckDB's
  `count_qualified_star.test`: `COUNT(b.*)` over a `LEFT JOIN` 1 for 0), and
  took a table the query does not have (`COUNT(zz.*)`); and `COUNT(DISTINCT
  *)`, which neither PostgreSQL nor DuckDB reads, dropped its `DISTINCT` and
  counted every row. Both are refused, in an aggregate and in a window, naming
  what `COUNT(*)` and `COUNT(x)` count (`refused/messages.test`, which fails
  before the fix). CockroachDB's `count(kv.*)` record is held for it.
- **`//` read as a comment — fixed.** JSqlParser's lexer reads `//` as a
  comment to the end of its line, which standard SQL has not and README did
  not say, so `SELECT 7 // 2 AS a` answered 7 under the name `7` and dropped
  the alias, where DuckDB divides (`(i//64)%2` in its
  `sparse_clustered_aggregation.test`) and Postgres has no such operator. A
  `//` outside a string, a quoted name and a comment is refused, naming its
  line and column (`SqlParser.refuseSlashComments`; `refused/messages.test`,
  which fails before the fix), and `transformer query` reads one as the lexer
  does when it cuts a script into statements, so a `;` after it ends nothing.
- **A DOUBLE in a CAST to a DECIMAL printed as a DECIMAL — fixed.** The binder
  folds `'100'::DOUBLE` into a DOUBLE literal, and `PlanSql` printed it bare,
  `CAST(100.0 AS DECIMAL(2,0))`, where a number written in a CAST to a DECIMAL
  is the decimal of its digits: the printed plan bound to another one, and the
  `reprinted` mode failed on four records of DuckDB's `decimal_try_cast.test`
  (the answers alike). Such a DOUBLE prints as the cast of its text,
  `CAST(CAST('100.0' AS DOUBLE) AS DECIMAL(2,0))`, which the binder folds back
  (`PlanSqlTest.aDoubleInACastToADecimalStaysADouble`, which fails before the
  fix).

## What DuckDB's scripts held out (2026-11-15, held for the user)

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) vendored
DuckDB's scripts of six directories under `src/test/slt/duckdb/`. Twelve of
their records answer otherwise than DuckDB with no rule of the ledger saying
why, and are held, `onlyif duckdb # held: ...`, each still run once to check
that it differs; none is settled by changing the engine (decision 4):

- **K1. A FLOAT times an INT is a DOUBLE** (1, `overflow/test_numeric_overflow.test`):
  `SELECT 2e38::REAL*2` is DuckDB's FLOAT `inf`, past a FLOAT's range, and here
  the DOUBLE 3.999999872114277E38: an INT or BIGINT beside a FLOAT meets it as a
  DOUBLE (plans/testing/10's decision 2, taken while the user was away and not
  confirmed, so no ledger rule cites it).
- **K2. A DECIMAL with no integer digits as text** (1,
  `types/decimal/test_decimal.test`): `'0.1'::DECIMAL(3, 3)::VARCHAR` is
  DuckDB's `.100` and the engine's `0.100`, as Postgres writes it.
- **K3. A DECIMAL's text whose exponent is far below its scale** (2,
  `types/decimal/decimal_exponent.test`): `'1e-9999999999'::DECIMAL` is refused
  by DuckDB and rounds to `0.000` here, the text read by its digits and
  exponent (plans/testing/24) and rounded to the type's scale as any other.
- **K4. `CONCAT()` of no argument** (1, `function/string/test_concat.test`):
  the empty string here, refused by DuckDB and by Postgres; Spark gives the
  empty string too.
- **K5. `CORR` of one row** (1, `aggregate/aggregates/test_corr.test`):
  `corr(1,1)` is NULL here and DuckDB's NaN.
- **D3 of plans/testing/12, `CONCAT` of a NULL** (6,
  `function/string/test_concat.test` and `test_concat_function.test`): NULL
  here, where DuckDB skips the argument (`CONCAT('hello', ' ', NULL)` is
  `hello `), as the agreed corpus's references and DataFusion do.

## What Spark's golden files held out (2026-11-15, held for the user)

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) (W1) ported
sixteen more of Spark's SQL query tests. Thirteen records answer otherwise
than Spark, or both engines refuse them for different reasons, with no rule of
the ledger saying why; the converter holds them out of the scripts (decision
4), as plans/testing/10's 45:

- **S1. A GROUP BY position of a constant** (3): `SELECT 'foo', COUNT(a) FROM
  testData GROUP BY 1` (group-by.sql:22, and :25) and `select a, 1, sum(b)
  from data group by 1, 2` (group-by-ordinal.sql:20) answer as Spark does, but
  a key that reads no column is refused when written (`GROUP BY 'foo'`), so the
  plan the engine prints back does not bind, or binds the `1` as a position:
  the `reprinted` mode fails. Refusing a position that names a constant, as the
  constant is refused, would be one rule.
- **S2. A constant GROUP BY key** (3): `group by 1 + 0` and `group by -1`
  (group-by-ordinal.sql:29, :117) and `GROUP BY COALESCE(1, 1)` (having.sql:111)
  group every row as one in Spark and are refused here, a key that reads no
  column (a rule Claude chose and reported on 2026-10-31, with no ledger row).
- **S3. A GROUP BY position out of range, refused as a constant** (2):
  `group by -1` beside other keys (group-by-ordinal.sql:32, :84), which Spark
  refuses as a position past the SELECT list and the engine as a key that
  reads no column.
- **S4. A GROUP BY position beside a star** (1): `select * from data group
  by a, b, 1` (group-by-ordinal.sql:46) is refused by Spark
  (`STAR_GROUP_BY_POS`) and answered here.
- **S5. GROUP BY an output name** (1): `group by k, 1` (group-by-ordinal.sql:55),
  plans/testing/11's finding, held in `names.txt`.
- **S6. Two columns whose names differ by case** (1, cte.sql:295): a CTE of
  `COLNAME` and `colname` read by name is ambiguous here, where Spark answers.
- **S7. A text past a DECIMAL's digits** (1, cast.sql:95): `cast('123.45' as
  decimal(4, 2))` is refused by both, by Spark as a value out of range and by
  the engine as text that is no `DECIMAL(4,2)`.
- **A1 of plans/testing/14** (1, string-functions.sql:63): `substring('Spark
  SQL', -3)` is `SQL` in Spark and `Spark SQL` here.

Spark's `postgreSQL/` files, converted after (`spark/postgresql/`), hold out
22 more:

- **S8. An ESCAPE character that is `%` or `_`, used inside the pattern** (8,
  strings.sql:307 to :317): `'maca' LIKE 'm%aca' ESCAPE '%'` and its NOT LIKE,
  and the same with `_`, which Spark refuses (`INVALID_FORMAT.ESC_IN_THE_MIDDLE`)
  and the engine answers as Postgres does (`postgres/strings.test` holds
  them with Postgres's answers).
- **S9. A UNION of a number with a point and an integer** (5, union.sql:45
  to :59): `SELECT 1.1 UNION SELECT 2` is a `DECIMAL(2,1)` here, the integer
  typed by its written digits as a number beside a `DECIMAL` is (plans/testing/13),
  and a `DECIMAL(11,1)` in Spark, the integer an `INT`'s `DECIMAL(10,0)`; the
  values agree.
- **S10. The ranking functions' type** (4, window_part1.sql:60, :62, :64,
  :170): `row_number()`, `rank()` and `dense_rank()` are `BIGINT` here and
  `INT` in Spark; the values agree.
- **S11. AVG of a DECIMAL** (1, numeric.sql:693): `AVG` of a `DECIMAL(38,10)`
  is a `DECIMAL(38,10)` here, SQL Server's type, and a `DECIMAL(38,14)` in
  Spark; the value agrees. Whether `decimal-result-type` covers it is the
  user's call.
- **S12. A column outside GROUP BY, refused for two reasons** (3,
  select_having.sql:46, select_implicit.sql:35 and :115): `HAVING a > 1` with
  no GROUP BY and `GROUP BY a ORDER BY b`, which Spark refuses as a column it
  cannot resolve after grouping and the engine as one outside GROUP BY; one
  reason in two words, held as plans/testing/10 holds every refusal for two.
- **S13. A division by zero in a WHERE** (1, select_having.sql:54): `WHERE
  1/a = 1 HAVING 1 < 2`, where Spark raises `DIVIDE_BY_ZERO` and the engine's
  NULL (`div-zero-null`) drops the row and answers 1; the rule explains it,
  but the answer holds no NULL for the converter to see.

## What Calcite's operator checks held out (2026-11-15, held for the user)

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) (W4) holds the
engine to Apache Calcite's operator checks, `src/test/semantics/calcite.txt`.
Eight answer otherwise with no rule of the ledger saying why, and stay in the
table as `differs` or `fails`, so a change of the engine's answer shows;
none is settled by changing the engine (decision 4):

- **L1. A cast to a DECIMAL of fewer places rounds** (5): `cast('1.29' as
  decimal(2,1))` is 1.3 here and Calcite's 1.2, `cast('-1.25' as
  decimal(2,1))` -1.3 and -1.2, `CAST(100.55e0 AS DECIMAL(4, 1))` 100.6 and
  100.5 (and its negative), and `cast(9.99 as decimal(2,1))` overflows here,
  rounded to 10.0, where Calcite truncates to 9.9; Postgres and DuckDB round as
  the engine does.
- **L2. A CAST to CHAR with no length** (1): `CAST(CAST('32767.4' AS FLOAT) AS
  CHAR)` is the STRING `32767.4` here and Calcite's CHAR(1) `3`.
- **L3. A CAST to TIMESTAMP keeps the fraction of a second** (2):
  `cast('1945-02-24 12:42:25.34' as TIMESTAMP)` keeps `.34` here, where
  Calcite's TIMESTAMP is TIMESTAMP(0).

## What PostgreSQL's aggregates.sql held out (2026-11-15, held for the user)

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) (W3, resumed)
ported the aggregates the engine has from PostgreSQL's `aggregates.sql`
(`postgres/aggregates.test`). One record answers otherwise, with no rule of
the ledger saying why, and is held out of the script:

- **P1. SUM of a FLOAT** (1, aggregates.sql:42): `SELECT sum(b) FROM aggtest`
  over a `FLOAT` (float4) column is the `DOUBLE` 431.77260909229517 here, where
  Postgres keeps a real and prints 431.773 (six digits, under
  `extra_float_digits = 0`); Spark's `sum` of a float is a double as the
  engine's is.

## What the unrun lines hid (2026-11-23)

plans/testing/33's W2 gave every line of the engine no test ran, and every
side of a hand-written condition none took, a test, a deletion or a line of
`tools/coverage/unreached.tsv` (docs/testing.md, "Coverage"). It found no
wrong answer; what it found was about the measure and about code no caller
needed:

- **A `try` in the middle of an expression is invisible to coverage.**
  scalac lifts a `try` whose value is used inside a larger expression
  (`cause = try ... catch ...`, `val (r, skip) = try ...`) into a synthetic
  method, `liftedTreeN$M`, and JaCoCo leaves synthetic methods out: their
  lines count as no code, neither run nor never run, in every figure. The
  engine has 18 (DataJob's input load, the parquet partition iterator's
  three, the CSV reader's and writer's, `IoDoor`'s among them). What the
  report shows of such a line is a lambda on it, a `getOrElse`'s default,
  which then reads as never run though the line ran.
- **A pair taken apart from a pair the line builds** (`val (a, b) = if (c)
  (x, y) else (y, x)`) keeps scalac's null test of the tuple, whose other side
  throws `MatchError`; the coverage tool counts that jump as hand-written. Two
  lines hold one (`TaskDag`'s nested outputs, the parquet iterator's open).
- **A helper that never returns hides the lines that call it**: JaCoCo
  counts a line run when a probe after it fires, and none after a call of a
  method returning `Nothing` does. The ten such helpers return their
  exception now and their callers throw it (docs/conventions.md); the report
  names any that comes back.
- **Default arguments no caller used** are methods of their own, never run:
  eight went (`Scramble.vector`'s salt, `ParquetWriter.slicesInFlight`'s
  slice groups, `TaskRunRecord.writeValidationSample`'s taken names, the
  parquet partition iterator's label, `PageCodecs`' three ceilings and
  `bindExprWithAggs`'s window resolver), with a `toString` nothing printed
  (`Settings.Setting`'s and three of `FunctionCatalog`'s) and a clause of
  `Analyzer.findColumn` that read `&& false`.
- **Behaviour pinned where no test looked**: a job of inputs and no tables
  runs no task and prints `Job SUCCEEDED ()` (held for the user: the
  parentheses hold nothing); a DOUBLE cast to FLOAT below a FLOAT's range is
  an underflow error a batch at a time as a value at a time; `NOT EXISTS` is
  refused as `EXISTS` is, since JSqlParser reads it as NOT around an EXISTS.

## What the memory and disk measures found (2026-11-24)

The machine the suite runs on (16 GB, beside a virtual machine of 6 to 8 GB
and other sessions' builds) went into swap, and macOS killed processes for
want of memory, four times in two days; testing.md's
[Memory and disk](testing.md#memory-and-disk) has the measures.

- **On macOS the JVM's temp directory is the user's, whatever `TMPDIR` says.**
  `java.io.tmpdir` comes from `confstr(_CS_DARWIN_USER_TEMP_DIR)`
  (`/var/folders/.../T`); a JVM started with `TMPDIR` set elsewhere still
  says that. Bazel's launcher gives a test JVM `-Djava.io.tmpdir=$TEST_TMPDIR`,
  but a genrule's tool, a `bazel run` binary and a JVM a test starts with
  `java` get the user's. The JMH generator, a genrule's tool, left a
  `jmh-gen-*` directory there at every build of the benchmarks (79 by
  2026-11-24, two of 2.9 MB), and the agreed corpus's generator an `agreed-*`
  directory a case (4,845 on 2026-11-15); each deletes its own now.
- **A test JVM's heap grows toward its maximum whatever it holds.** With no
  `-Xmx` a JVM may take a quarter of the machine's memory (4 GB here), and G1
  grows its heap to keep its collections a small share of the time, not with
  what it holds: the suite's test JVMs keep at most 269 MB after a collection
  (an `slt_test` shard), the median 15 MB, yet at four test JVMs at once
  `csv_byte_parser_test` committed 2.0 GB for 9 MB live and `csv_fuzz_test`
  2.0 GB for 17 MB. With eight at once every collection takes longer and every
  heap grows: eight test JVMs of one run held 2.9 to 3.5 GB each 40 s in
  (2026-11-22). `.bazelrc` gives every test JVM `-Xmx768m` and the serial
  collector, which grows a heap as what it holds grows.
- **The serial collector can halve the speed of a walk over a linked
  structure.** Under `--config=hashzero` every key of a hash map has one hash,
  so `java.util.HashMap` keeps them in one tree bin and a lookup of a key
  that is not `Comparable` walks the whole tree: `spill_stress_test`'s
  DISTINCT of 200,000 keys took 119 s alone under G1 and 235 s under the
  serial collector, with 4 young collections and 1 full in all, so the time
  is the walk's, bound by memory; the serial collector copies breadth first,
  which likely lays a tree's nodes farther apart than G1's copy does. That
  target names G1 in its BUILD file; in the runs measured no other target
  was slower under the serial collector.
- **The launcher Bazel writes for a `scala_junit_test` reads `JVM_FLAGS`.**
  rules_scala's and rules_java's `java_stub_template` append
  `-Djava.io.tmpdir=$TEST_TMPDIR` to a `JVM_FLAGS` they never set, and put it
  on java's command line ahead of the target's `jvm_flags`, so a `--test_env`
  of it reaches every test JVM and a target's own `-Xmx` wins. A default
  could not go in `JAVA_TOOL_OPTIONS`, which every configuration sets whole
  (the later `--test_env` of a name replaces the earlier); `JDK_JAVA_OPTIONS`
  and `JAVA_TOOL_OPTIONS` each make the JVM print a `Picked up` line, which
  the transcripts filter out of their children's output. A JVM a test starts
  with `java` reads none of them.
- **A persistent compiler worker keeps its memory between commands.** After
  a build of everything Bazel's four Scalac workers held 1.3 GB at rest, and
  the jetsam reports of 2026-11-24 show the main tree's workers (one of
  0.9 GB, four of 0.23 GB) idle for six and a half hours, through every run
  of the checks. `--worker_quit_after_build` ends them with each command.
- **Spill files are most of the suite's file churn.** A run of
  `bazel test //...` made about 600,000 file events under the output base
  (creations, writes, renames, deletions; fseventsd takes in every one), two
  thirds of them in the spill directories of the tests that spill at a byte or
  a few hundred, a file a batch: `slt_test` 82,000, `metamorphic_fuzz_test`
  66,000, `streaming_join_test`'s grace hash join 64,000 and again 65,000 in
  `streaming_join_pool2_test`, `io_fault_loop_fuzz_test` 50,000. The pool of
  two leaves that join out now: it runs on one partition, where the pool's
  threads change nothing. A spill file is written as an output is, staged
  under a hidden name and renamed to its own (`ParquetWriter.commit`), so it
  is two paths' events, not one: 69% of the run's events carry the rename
  flag. Writing spill files in place would take out about a third of the
  suite's events (an estimate), but it changes the numbered file operations of
  every job that spills, which the fault tests count: held for the user.

## Keys the vim engine answers otherwise than Neovim

The SQL editor's vim engine takes Neovim, with its defaults and
`shiftwidth=2 expandtab`, as its reference (docs/conventions.md), and
`gui:vim_engine_test` holds it to Neovim's recorded answers
(`src/test/data/vim/README.md`). A case it answers otherwise on purpose cites
a row of this table, the vim ledger, by its id in the corpus's decision field;
the test reads the table (`VimLedger`), fails a case citing an id that is no
row, and fails a citing case the engine now answers as Neovim does, so no
citation outlives its reason.

| id | rule | stated in | decided in |
|---|---|---|---|
| `vim-held` | Held for the user: a case the engine still answers otherwise than Neovim, 155 of the generated corpus's 2,000 after [plans/testing/31](../plans/testing/31-gui-under-test.md)'s W3 matched Neovim on the rest, and 83 of the 938 inputs of VSCodeVim's tests (`vscodevim.txt`), each with keys README lists. Among the generated: `%` as vim's own, where Neovim's default plugin matchit rings no bell when nothing matches and moves an operator otherwise; keys README does not list (a sentence motion `(`, a normal-mode `U`) that a command which failed left to run as commands; a buffer every line was deleted from, which vim marks empty; page scrolling after another move; replace mode's `<C-t>` and `<C-d>`; visual `*` and `#` over a selection that ends on a line break; and kinds not yet examined. Among VSCodeVim's: a visual selection that reaches a line's break (`v$`, `j` or `k` onto a shorter line, a count before `v`), which Neovim includes; a count before a visual put; a bracket object repeated in visual mode, which Neovim widens; `i{` from a line's indent, and a visual bracket object's register, charwise in Neovim; `2i"`, which takes the quotes; a quote escaped with a backslash; `<C-a>` and `<C-x>` on hex and zero-padded numbers and after a sign; `n` after `/$`; `\?` in a `?` search; `:d` and `:y` with a count, and `:ya`; `@@` after `@:`; a count before `<C-u>` and `<C-d>`, which Neovim keeps; `.` after an insert that read a register, and through the numbered registers; `u` after a macro, which Neovim undoes whole; a change of nothing, which writes no register in Neovim; `f<Tab>`; `%` on `<`; replace mode's `<BS>` after `<CR>` or an arrow; the cursor after undoing `:s` and after a redo; a recorded macro pasted, whose `<Esc>` Neovim keeps as the byte. Each is a defect to fix or a choice to make. | [plans/testing/31](../plans/testing/31-gui-under-test.md), W3 and decision 2 | Held for the user (plans/testing/31) |
| `vim-unlisted` | The keys use a command README's vim section does not list, which the engine does not have, so it answers otherwise than Neovim: what the engine covers, the engine's choice, held for the user. 135 of the inputs of VSCodeVim's tests: `[(`, `])`, `[{` and `]}` (22), the tag objects `at` and `it` (20), marks (13), `]p` and `[p` (12), the sentence objects `as` and `is` (11), `gq` (10), search offsets such as `/pat/e` (8), `gj` and `gk` (6), insert mode's `<C-a>` (6), `U` (6), `g;` and `g,` (4), visual mode's `<C-a>` and `g<C-a>` (4), `:c` (4), `|` (2), `go` (2), `<Del>` (2), `\%V` (2) and `:co` (1). | [plans/testing/31](../plans/testing/31-gui-under-test.md), decision 2 | The engine's choice, held for the user (plans/testing/31) |

## Answers that differ from other engines by design

The engine answers some queries otherwise than another engine does, on
purpose: it refuses a construct the other engine runs, or answers by a rule of
its own. Each such rule is a row of the table below, the ledger, and has an id
that the [SQL logic tests](testing.md#sql-logic-tests) cite. A record of
another engine's answer that the engine does not give is `skipif transformer
<id>` in a script, and `slt_test` still runs it, once, and fails when it no
longer diverges as its rule says, so a skip cannot outlive its reason. A rule
whose id starts `refused-` is a construct the engine refuses, and `refusal`
is the text its refusal must contain. Under any other rule a skipped record is
followed by its twin, `onlyif transformer <id>` before the same SQL with the
engine's own answer. `pinned by` names the script of this repo's own that
holds a record of the engine's answer under the rule, `onlyif transformer
<id>` before it; a rule about files another program wrote rather than about
SQL (`refused-parquet-...`, `csv-...`) is pinned by the manifest of a fixture
directory under `src/test/data`, which lists a file read or refused under it,
`by-design <id>`, and whose test holds the file to the rule.

The table is the only list of these rules. The build reads it
(`src/test/scala/com/transformer/slt/Ledger.scala`), so its columns are fixed
and a row it cannot read fails the tests, naming the line; a `|` in a cell is
written `\|`. A new rule gets a row and a pin in the commit that decides it.
In `decided in`, "the user" marks a rule the user chose, "Claude, reported" one
Claude chose by the same principles and reported to the user, who did not
choose it, and "since v1" one the engine has had from the start.

| id | rule | refusal | stated in | decided in | pinned by |
|---|---|---|---|---|---|
| `refused-subquery` | A subquery is refused, in `IN` or `EXISTS`, in `FROM` or as a value: a `WITH` names it instead. | `subquery` | [README](../README.md#sql-features), "Subqueries"; [not done](#whats-intentionally-not-done), "No subqueries" | Not implemented, by design since v1 ([robustness index](../plans/robustness/README.md), "deliberately NOT planned"); each refusal named by [robustness/10](../plans/robustness/10-error-messages-name-internals.md), 2026-10-17 | `refused/unsupported.test` |
| `refused-except-intersect` | `EXCEPT` and `INTERSECT` are refused: only `UNION` and `UNION ALL` combine queries. | `only UNION and UNION ALL are supported` | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | Not implemented, by design since v1 ([robustness index](../plans/robustness/README.md), "deliberately NOT planned"); the refusal named by [robustness/10](../plans/robustness/10-error-messages-name-internals.md), 2026-10-17 | `refused/unsupported.test` |
| `refused-text-arithmetic` | Arithmetic is on numbers only, so a `STRING` operand is refused, where SQLite reads text as a number. | `Arithmetic on STRING is not supported` | [README](../README.md#sql-features), "Values of different types meet only as numbers, or through a string literal" | The user, 2026-10-03: no text is read as a number unasked (584995f) | `refused/messages.test` |
| `refused-empty-in` | An `IN` or `NOT IN` list holds at least one value, as in standard SQL, so SQLite's `x IN ()` is refused. | `needs at least one value in its list` | [README](../README.md#sql-features), "Operators" | The user, 2026-11-01 ([testing/04](../plans/testing/04-sql-logic-tests-and-whole-suite-configurations.md)) | `refused/messages.test` |
| `refused-hex-literal` | A hexadecimal literal, `x'303132'`, is refused. | `A hexadecimal literal is not supported` | [not done](#whats-intentionally-not-done), "No SQL beyond the README's grammar", whose `UnsupportedClauses.scala` lists it | Outside the grammar, by design ([robustness/01](../plans/robustness/01-reject-or-honor-every-clause.md), 2026-10-01); the refusal named by [robustness/10](../plans/robustness/10-error-messages-name-internals.md), 2026-10-17 | `refused/messages.test` |
| `refused-parenthesized-join` | A join written in parentheses in `FROM` is refused: the joins are written without them. | `A parenthesized join in FROM is not supported` | [not done](#whats-intentionally-not-done), "No SQL beyond the README's grammar", whose `UnsupportedClauses.scala` lists it | Outside the grammar, by design ([robustness/01](../plans/robustness/01-reject-or-honor-every-clause.md), 2026-10-01); the refusal named by [robustness/10](../plans/robustness/10-error-messages-name-internals.md), 2026-10-17 | `refused/messages.test` |
| `div-zero-null` | A division or `%` by zero is NULL, for every number type, where Postgres raises an error. |  | [README](../README.md#sql-features), "`INT` and `BIGINT` arithmetic is exact, or an error" and "`DECIMAL` arithmetic is exact" | Integers since v1; `DECIMAL` by the user, 2026-10-04 ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)); `FLOAT` and `DOUBLE` by the user, 2026-10-31 ([robustness/30](../plans/robustness/30-third-audit.md)) | `types/float_equality.test` |
| `math-domain-null` | A math function of a number outside its domain is NULL, as a division by zero is: a square root of less than zero, a logarithm of zero or less or to a base of zero or less or of 1, `ASIN` or `ACOS` past 1, the sine, cosine or tangent of an infinity, zero to a negative power, and a negative number to a finite power that is not whole. |  | [README](../README.md#sql-features), "Scalar functions"; [the PostgreSQL port](#answers-the-postgresql-port-settled-2026-11-01-all-decided) | Square roots and logarithms by the user, 2026-11-01 ([testing/05](../plans/testing/05-plans-as-sql.md), W9); the rest by Claude the same day, reported (28a51a5) | `types/float_equality.test` |
| `cast-truncates` | A `CAST` of a number to `INT` or `BIGINT` truncates its fraction toward zero, where Postgres rounds. |  | [README](../README.md#sql-features), "Types in CAST" | Kept and documented with the overflow rule, by the user, 2026-10-31 ([robustness/18](../plans/robustness/18-integer-overflow-wraps.md)) | `types/integer_overflow.test` |
| `bool-text` | Text casts to `BOOLEAN` from `true` and `false` alone, in any case and with no spaces around them, where Postgres also reads `t`, `yes`, `on`, `1` and the rest. |  | [README](../README.md#sql-features), "Types in CAST" | The user, 2026-10-03: a CAST reads its text strictly ([robustness/05](../plans/robustness/05-frontend-robustness-fuzzer.md)) | `types/casts.test` |
| `double-text` | Text casts to `FLOAT` or `DOUBLE` by CSV's number grammar: `NaN`, `Infinity` and `-Infinity` as written, and no spaces around a number. |  | [README](../README.md#sql-features), "Types in CAST" | Claude, reported, 2026-10-31 ([robustness/24](../plans/robustness/24-cast-reads-javas-number-grammar.md)), on the grammar the user chose for CSV, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `types/casts.test` |
| `int-text` | Text casts to `INT` or `BIGINT` by CSV's integer grammar, an optional sign and ASCII digits with no spaces around them, where Postgres also reads spaces around the number, `0x`, `0o` and `0b` prefixes and `_` between digits. |  | [README](../README.md#sql-features), "Types in CAST" | Claude, reported, 2026-10-31 ([robustness/24](../plans/robustness/24-cast-reads-javas-number-grammar.md)), on the grammar the user chose for CSV, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `types/casts.test` |
| `date-text-iso` | Text casts to `DATE` from an ISO date alone, `yyyy-MM-dd`, a year past 9999 or before 1 with a sign, where Postgres also reads the formats its `DateStyle` names (`January 8, 1999`, `1/8/1999`, `19990108`, `1999.008`, `J2451187`) and a year followed by `BC`. |  | [README](../README.md#sql-features), "Types in CAST" | The user, 2026-10-03: a CAST reads its text strictly ([robustness/05](../plans/robustness/05-frontend-robustness-fuzzer.md)) | `types/casts.test` |
| `double-range` | A `FLOAT` or `DOUBLE` result past the type's range is an infinity, and one too small for it 0, not an error. |  | [README](../README.md#sql-features), "`INT` and `BIGINT` arithmetic is exact, or an error"; [the PostgreSQL port](#answers-the-postgresql-port-settled-2026-11-01-all-decided) | Past the range by the user, 2026-10-31 ([robustness/30](../plans/robustness/30-third-audit.md)); too small by the user, 2026-11-01 ([testing/05](../plans/testing/05-plans-as-sql.md)) | `types/float_equality.test` |
| `double-literal` | A number written with a point or an exponent is a `DOUBLE`, and beside a `DECIMAL` the decimal it is written as, where Postgres reads a numeric. |  | [README](../README.md#sql-features), "Literals and names mean what SQL writes" | Since v1; the decimal beside a `DECIMAL` by the user, 2026-10-30 ([robustness/13](../plans/robustness/13-literals-are-read-as-written.md)) | `types/decimal.test` |
| `double-precision` | The math functions and the statistics compute in `DOUBLE`, over a `DECIMAL` too, and a `DOUBLE` holds 15 to 17 significant digits, where Postgres computes them in numeric. |  | [README](../README.md#limitations), "`DECIMAL` math functions and statistics compute in `DOUBLE`"; [not done](#whats-intentionally-not-done) | Since v1, and left so by [robustness/19](../plans/robustness/19-rounding-through-double.md), 2026-10-31, which made the rounding functions exact | `types/decimal.test` |
| `decimal-result-type` | `DECIMAL` arithmetic takes Spark's and SQL Server's result types, so a quotient has `max(6, s1 + p2 + 1)` places, where Postgres keeps as many as each value needs. |  | [README](../README.md#sql-features), "`DECIMAL` arithmetic is exact, and declares a type that holds its result" | The user, 2026-10-04 ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)) | `types/decimal.test` |
| `window-constant-key` | A window's `ORDER BY` or `PARTITION BY` key that reads no column is refused, as such a key of a query's `ORDER BY` or `GROUP BY` is. |  | [README](../README.md#sql-features), "A key that reads no column orders, groups and partitions nothing" | Claude, reported, 2026-10-31 ([robustness/23](../plans/robustness/23-clauses-that-cannot-change-the-answer.md)) | `refused/messages.test` |
| `nulls-sort-low` | A NULL sorts as the smallest value, first under `ASC` and last under `DESC`, where Postgres, DataFusion and CockroachDB sort it last under `ASC`. |  | [README](../README.md#sql-features), "A NULL sorts as the smallest value unless the key says otherwise" | Since v1, kept when `NULLS FIRST` and `NULLS LAST` landed ([robustness/01](../plans/robustness/01-reject-or-honor-every-clause.md), 2026-10-01) | `select/order_by.test` |
| `int-is-int` | A whole number an `INT` holds is an `INT`, and `INT` arithmetic past its range is an error, where SQLite's integers are 64-bit. |  | [README](../README.md#sql-features), "Literals and names mean what SQL writes" and "`INT` and `BIGINT` arithmetic is exact, or an error" | Since v1; an integer past `BIGINT` a `DECIMAL` by the user, 2026-10-30 ([robustness/13](../plans/robustness/13-literals-are-read-as-written.md)), and overflow an error by the user, 2026-10-31 ([robustness/18](../plans/robustness/18-integer-overflow-wraps.md)) | `types/integer_overflow.test` |
| `branch-double` | The values that become one result take a type that holds each of them, so a `CASE` or `COALESCE` with a `DOUBLE` branch is a `DOUBLE`, where SQLite keeps each value's own type and CockroachDB refuses an integer beside a decimal. |  | [README](../README.md#sql-features), "Values that become one result take a type that holds each of them" | The user, 2026-10-16 ([robustness/09](../plans/robustness/09-branch-result-types.md)) | `conditional/case.test` |
| `refused-text-comparison` | Text meets a value of another type only as a string literal, read as that type when the query is bound, and a `DECIMAL` reads none (write the number): a `STRING` expression compared with a number, a `BOOLEAN`, a `DATE` or a `TIMESTAMP`, and a string literal beside a `DECIMAL` in a comparison or in arithmetic, are refused, where Spark casts the text. | `with STRING` | [README](../README.md#sql-features), "Values of different types meet only as numbers, or through a string literal" | The user, 2026-10-03: a number or a boolean compares only with its own type (584995f, [robustness/05](../plans/robustness/05-frontend-robustness-fuzzer.md)) | `refused/messages.test` |
| `refused-text-branch` | Values that become one result meet as a comparison's operands do, so a `STRING` expression beside a value of another type in a `CASE`, `IF`, `COALESCE`, `GREATEST`, `LEAST` or a `UNION` column is refused, where Spark casts the text. | `and STRING` | [README](../README.md#sql-features), "Values that become one result take a type that holds each of them" | The user, 2026-10-16 ([robustness/09](../plans/robustness/09-branch-result-types.md)) | `refused/messages.test` |
| `refused-date-beside-timestamp` | A `DATE` beside a `TIMESTAMP` takes a `CAST` either way, in a comparison and in a result both become, where Spark reads the date as its midnight. | `a DATE as a TIMESTAMP is its midnight` | [README](../README.md#sql-features), "Values of different types meet only as numbers, or through a string literal" | The user, 2026-10-03 for comparisons (584995f, [robustness/05](../plans/robustness/05-frontend-robustness-fuzzer.md)), and 2026-10-16 for results ([robustness/09](../plans/robustness/09-branch-result-types.md)) | `refused/messages.test` |
| `refused-decimal-beside-float` | A `DECIMAL` beside a `FLOAT` or `DOUBLE` that is not written in the query is refused in arithmetic and in a result both become, where Spark computes in `DOUBLE`: a `DOUBLE` has no scale for a `DECIMAL` result to keep. The two compare, as the decimal each value prints as. | `has no scale for a DECIMAL result to keep` | [README](../README.md#sql-features), "`DECIMAL` arithmetic is exact, and declares a type that holds its result" | The user, 2026-10-04 for arithmetic ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)), and 2026-10-16 for results ([robustness/09](../plans/robustness/09-branch-result-types.md)) | `refused/messages.test` |
| `refused-implicit-text` | Only a `STRING` is text: `LIKE`, `ILIKE`, `\|\|`, `CONCAT` and the string functions refuse any other type, where Spark reads its text. | `CAST it to STRING` | [README](../README.md#sql-features), "Every condition is a BOOLEAN, and every function takes the types it computes on" | The user, 2026-10-18 ([robustness/11](../plans/robustness/11-functions-bind-over-arguments-they-cannot-take.md)) | `refused/messages.test` |
| `refused-implicit-number` | The math functions and the aggregates that add their values up take a number, so text takes a `CAST` to the number type meant, where Spark reads it as a `DOUBLE`. | `CAST it to a number` | [README](../README.md#sql-features), "Every condition is a BOOLEAN, and every function takes the types it computes on" | The user, 2026-10-18 ([robustness/11](../plans/robustness/11-functions-bind-over-arguments-they-cannot-take.md)) | `refused/messages.test` |
| `division-keeps-type` | `/` keeps its operands' type, as in Postgres: integer division for an `INT` or a `BIGINT` (`10 / 4` is 2), a `FLOAT` for two `FLOAT`s, where Spark's `/` is always a `DOUBLE` or a `DECIMAL`, and CockroachDB's of two integers a `DECIMAL`. |  | [README](../README.md#sql-features), "`DECIMAL` arithmetic is exact, and declares a type that holds its result" ("`10 / 4` is 2 there as anywhere") | Since v1, as Postgres has it; kept for integer constants beside a `DECIMAL` by the user, 2026-10-04 ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)) | `types/integer_overflow.test` |
| `text-literal-typed` | A string literal beside a value of another type is read as that type when the query is bound, so `'1' + i` over an `INT` is an `INT` and `'1' + f` over a `FLOAT` a `FLOAT`, where Spark reads the text as a `BIGINT` or a `DOUBLE`. |  | [README](../README.md#sql-features), "Values of different types meet only as numbers, or through a string literal" | The user, 2026-10-03 (584995f, [robustness/05](../plans/robustness/05-frontend-robustness-fuzzer.md)) | `types/casts.test` |
| `bigint-decimal` | A `BIGINT` beside a `DECIMAL` counts as the `DECIMAL(19,0)` its every value fits, as SQL Server has it, where Spark counts it as a `DECIMAL(20,0)`, so each result type has a digit fewer. |  | [README](../README.md#sql-features), "`DECIMAL` arithmetic is exact, and declares a type that holds its result" | The user, 2026-10-04 ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)); kept by [testing/10](../plans/testing/10-spark-typing-ports.md)'s decision 3, taken overnight as recommended, not yet confirmed by the user | `types/decimal.test` |
| `rounding-keeps-type` | `ROUND`, `TRUNC`, `FLOOR` and `CEIL` keep an `INT` and a `BIGINT` their type, and a `DECIMAL` a `DECIMAL` of the scale the query writes and the digits its value needs, where Spark makes `FLOOR` and `CEIL` of an integer a `BIGINT` and gives `TRUNC` of a `DECIMAL` a digit more: the value is the same, its type another. |  | [README](../README.md#sql-features), "`ROUND`, `TRUNC`, `FLOOR` and `CEIL` are exact" | The user, 2026-10-31 ([robustness/19](../plans/robustness/19-rounding-through-double.md)) | `semantics/functions.test` |
| `avg-sum-int` | `AVG` of integers is a `DOUBLE` and `SUM` of integers a `BIGINT`, where Postgres and CockroachDB make each a numeric: the value is the same where a `DOUBLE` holds it, but prints otherwise. | | [README](../README.md#sql-features), "Aggregates" ("`SUM` is a `BIGINT` over integers", "`AVG` is a `DOUBLE`") | Since v1; a `DECIMAL`'s exact `SUM` and `AVG` by the user, 2026-10-04 ([robustness/04](../plans/robustness/04-widen-fuzz-corpus-to-every-type.md)) | `aggregate/group_by.test` |
| `names-ignore-case` | Every name, quoted or bare, matches regardless of case, so `"A"` names a column `a`, where Postgres and CockroachDB keep a quoted name's case and refuse it. | | [README](../README.md#sql-features), "Literals and names mean what SQL writes" ("Quotes do not make a name case-sensitive") | The user, 2026-10-30 ([robustness/13](../plans/robustness/13-literals-are-read-as-written.md)) | `select/order_by.test` |
| `no-interval` | The engine has no `INTERVAL` type: an `INTERVAL` literal or a `CAST` to one is refused, and a table of a script of another engine's leaves its `INTERVAL` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-array` | The engine has no array types: an array, an array type and a subscript are refused, and a table of a script of another engine's leaves its array columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-uuid` | The engine has no `UUID` type: a `CAST` to one is refused, and a table of a script of another engine's leaves its `UUID` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-timestamptz` | The engine has no `TIMESTAMPTZ` type, a timestamp with a time zone: a `CAST` to one is refused, and a table of a script of another engine's leaves its `TIMESTAMPTZ` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-time` | The engine has no `TIME` type, a time of day: a `CAST` to one is refused, and a table of a script of another engine's leaves its `TIME` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-bytes` | The engine has no `BYTES` type of CockroachDB (its `BINARY` takes no `CAST`): a `CAST` to one is refused, and a table of a script of another engine's leaves its `BYTES` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `no-json` | The engine has no `JSON` or `JSONB` type: a `CAST` to one is refused, and a table of a script of another engine's leaves its `JSONB` columns out, so a record that reads one, or selects `*` from its table, answers otherwise. | | [README](../README.md#sql-features), "SQL outside this grammar is rejected, not ignored" | The type, not implemented since v1; its columns left out by [testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `refused/messages.test` |
| `csv-empty-null` | A CSV field that is the null string, unquoted, is NULL, in a `STRING` column too, and the null string is empty by default, so an unquoted empty field is NULL; a quoted empty field is the empty string in a `STRING` column, where PapaParse and csv-spectrum read both as the empty string. | | [README](../README.md#csv), "A field is NULL when it is the null string unquoted" | The user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)): Postgres's rule | `src/test/data/csv/MANIFEST` |
| `csv-blank-line` | A blank line of a CSV file is a row only in a file of one column, the row whose one field is empty, and is skipped in a wider file; the line break that ends the last line adds no row, where PapaParse reads each blank line, and a last line break, as a row of one empty field. | | [README](../README.md#csv), "A blank line is a row only in a one-column file" | The user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `src/test/data/csv/MANIFEST` |
| `csv-text-after-quote` | Text after a CSV field's closing quote joins the field (`"a" b` is `a b`), and a quote inside an unquoted field is a character of it, where PapaParse drops spaces after a closing quote and DuckDB refuses such a file unless told not to be strict. | | [README](../README.md#csv), "Text after a closing quote joins the field" | Claude, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)), not put to the user; reported again by [testing/13](../plans/testing/13-external-file-fixtures.md) | `src/test/data/csv/MANIFEST` |
| `csv-line-ends` | A CSV line ends at `\n`, `\r\n` or a lone `\r`, each line by itself, where PapaParse ends every line as the file's first line ends and reads any other break as text. | | [README](../README.md#csv), "Malformed text fails the read" (and the parser's lines) | Since v1 | `src/test/data/csv/MANIFEST` |
| `csv-inference` | A CSV column's type is inferred from its text by the engine's grammar, so `08123` in a column of integers is the `INT` 8123, where csv-spectrum and PapaParse keep each field as text. | | [README](../README.md#csv), "Schema inference" | Inference since v1; its joins by the user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `src/test/data/csv/MANIFEST` |
| `refused-csv-ragged` | A CSV row with more or fewer fields than the file has columns (its header, the schema, or its first row) fails the read, naming the file and the line, where PapaParse reads it and reports an error, and DuckDB pads or skips it when told to. | `field` | [README](../README.md#csv), "Malformed text fails the read" | The user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `src/test/data/csv/MANIFEST` |
| `refused-csv-unclosed-quote` | A CSV quote that is never closed fails the read, naming the line it opens on, where PapaParse reads the rest of the file as the field and reports an error. | `is never closed` | [README](../README.md#csv), "Malformed text fails the read" | The user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `src/test/data/csv/MANIFEST` |
| `refused-csv-header-name` | A CSV header with an empty name, or a name it gives twice regardless of case, fails the read with inferred types, naming the columns, where DuckDB and PapaParse rename them. | `in its header` | [README](../README.md#csv), "Options" (`header`) | [robustness/26](../plans/robustness/26-duplicate-column-names.md), 2026-10-31 | `src/test/data/csv/MANIFEST` |
| `refused-csv-charset` | Bytes of a CSV file that are no text in its `charset` (UTF-8 by default) fail the read, naming the line, where DuckDB reads the file in the encoding it is told. | `is not valid` | [README](../README.md#csv), "Malformed text fails the read" | The user, 2026-10-14 ([robustness/06](../plans/robustness/06-io-roundtrip-and-external-fixtures.md)) | `src/test/data/csv/MANIFEST` |
| `refused-csv-compressed` | A CSV file that starts with gzip's magic bytes is refused as compressed, naming the file, where DuckDB decompresses it. | `is compressed with gzip` | [README](../README.md#csv), "Malformed text fails the read" | [testing/13](../plans/testing/13-external-file-fixtures.md)'s finding 6, fixed without asking: it was refused as text that is not UTF-8 | `src/test/data/csv/MANIFEST` |
| `refused-parquet-nested` | A parquet column that is nested, a group (a struct, a list or a map), or repeated, a list of values in each row, makes its file unreadable, where pyarrow reads lists, maps and structs: a column holds one value a row. | `only flat schemas are supported` | [README](../README.md#parquet), "Types read" | Flat schemas since v1; a repeated column by [robustness/03](../plans/robustness/03-parquet-external-format-fidelity.md), 2026-10-03 | `src/test/data/parquet-testing/MANIFEST` |
| `refused-parquet-type` | A parquet column whose annotation has no engine type makes its file unreadable, never read as its physical type: `TIME`, `INTERVAL`, and an annotation newer than the reader (`VARIANT`, `GEOMETRY`, `GEOGRAPHY`, or one it has no name for), where pyarrow reads `TIME`, and an annotation it does not know as its physical type. | `which has no transformer type` | [README](../README.md#parquet), "Types read" | `TIME` and `INTERVAL` by [robustness/03](../plans/robustness/03-parquet-external-format-fidelity.md), 2026-10-03; an annotation newer than the reader by [testing/13](../plans/testing/13-external-file-fixtures.md)'s decision 1, taken overnight as recommended, not yet confirmed by the user | `src/test/data/parquet-testing/MANIFEST` |
| `refused-parquet-annotation` | A parquet annotation the format does not allow on its column's physical type (a `UUID` on an `INT32`, a `TIMESTAMP` on a `FIXED_LEN_BYTE_ARRAY`) makes its file unreadable, as parquet-mr has it, where pyarrow reads the physical type and drops the annotation. | `which the format does not allow` | [README](../README.md#parquet), "Types read" | Claude, reported, 2026-11-02 ([testing/13](../plans/testing/13-external-file-fixtures.md)), by robustness/03's rule that no annotation falls through to its physical type | `src/test/data/parquet-testing/MANIFEST` |
| `refused-parquet-codec` | A parquet column compressed with a codec the reader does not have, `BROTLI` or `LZO`, fails the view as it opens, naming the file, the column and the codec, where pyarrow reads `BROTLI`. | `which transformer cannot decompress` | [README](../README.md#parquet), "Codecs read" | [testing/13](../plans/testing/13-external-file-fixtures.md)'s decision 4, taken overnight as recommended, not yet confirmed by the user | `src/test/data/parquet-testing/MANIFEST` |
| `refused-parquet-checksum` | A parquet page whose bytes do not match the CRC its header carries fails the read, naming the file, the column and the row group, where pyarrow and parquet-mr check no CRC unless asked. | `does not match its checksum` | [README](../README.md#parquet), "A page whose header carries a CRC" | [testing/13](../plans/testing/13-external-file-fixtures.md)'s decision 2, taken overnight as recommended, not yet confirmed by the user | `src/test/data/parquet-testing/MANIFEST` |
| `refused-parquet-timestamp-range` | A parquet `TIMESTAMP(MILLIS)` or `INT96` value with no microsecond value, more than about 292,000 years from 1970, fails the read, naming the file and the column, where pyarrow reads an `INT96` as nanoseconds. | `past the range of a timestamp in microseconds` | [README](../README.md#parquet), "A parquet `TIMESTAMP` reads as the instant it stores" | `MILLIS` by [robustness/03](../plans/robustness/03-parquet-external-format-fidelity.md), 2026-10-03; `INT96` by [robustness/25](../plans/robustness/25-dates-past-the-storable-range.md), 2026-10-31 | `src/test/data/parquet-testing/MANIFEST` |

## What's intentionally NOT done

- **The fuzz corpora draw no FLOAT or DOUBLE at the ends of its range.**
  Integers, decimals, dates and timestamps take their types' edges on a share
  of datasets (`DataGen.Edges`, plans/testing/15 W7), and the layout relations
  hold every layout to fail alike on them. A float `SUM` near the end of the
  range overflows to an infinity or not as the rows arrive (`MAX + MAX - MAX`
  is an infinity in one order and `MAX` in another), and no layout relation
  can call those equal, so the float pools stay where they are: NaN, -0.0 and
  the infinities, but no finite value that sums past the range.

- **Join order has no cost model.** `JoinOrder` keeps the written order but
  where the next table has no equality with those joined so far, so it never
  weighs one keyed order against another by the tables' sizes, starts from
  the first written table even when another would make a smaller first join,
  and does not move a table that nothing connects to (`FROM a, b, c WHERE b.k
  = c.k` still pairs `a` with `b` first). Reordering changes which rows a
  condition is evaluated on, never the answer, so a condition that fails on a
  row (an integer overflow, a CAST of text that is no number) may fail in one
  order and not in another.
- **Spill-to-disk** is implemented for `SortExec`, `HashAggregateExec`,
  `DistinctExec`, `HashJoinExec` (grace hash, equi-join only), and
  `WindowExec` (bucketed by PARTITION BY) but **disabled by default**.
  Opt in per-task via `output.json`'s `options.spill = "true"` (with
  optional `spill_threshold_bytes` and `spill_max_runs`). See
  `plans/perf/09-spill-to-disk.md` for the full design. Caveats:
  - Non-equi joins (cartesian-shaped) ignore the spill option — they're
    rejected above [[PhysicalPlanner.NestedLoopMaxRows]] anyway.
  - DISTINCT aggregates (`COUNT`, `SUM` and `AVG(DISTINCT …)`) fall back to
    the in-memory path even when spill is enabled — the underlying HashSet
    state doesn't round-trip through a typed schema in v1, so a query mixing
    one with other aggregates silently disables spill for that operator.
    Document the heap limit if a workload is hitting it.
  - `WindowExec` spill requires a non-empty PARTITION BY that's
    consistent across every window spec in the projection. Empty
    PARTITION BY (whole-result window) or mixed PARTITION BYs silently
    fall back to the in-memory path — there's no key set to bucket by.
  - Grace hash and window spill both use a fixed bucket count of 16
    (no recursive bucketing). Hot keys whose bucket exceeds heap will
    still OOM at probe/process time; that's a v1.1 issue.
- **A `DECIMAL` is exact in arithmetic, `SUM`, `AVG`, `ABS` and rounding, but
  not in the other math functions or the statistics.** `ROUND`, `TRUNC`,
  `FLOOR` and `CEIL` are exact over a `DECIMAL` and an integer and keep the
  type (`Rounding` in `Funcs.scala`, plans/robustness/19; they computed in
  `DOUBLE`, so `ROUND` of a `DECIMAL` 1.005 to two places was 1.0). `SQRT`,
  `POWER` and the rest take a decimal's `doubleValue` and return a `DOUBLE`,
  so their type says what they kept; `STDDEV` / `VARIANCE` sum a decimal
  exactly and return the `DOUBLE` nearest the exact answer. There
  is no `CAST` to a `DECIMAL` either (`parseTypeName` reads no `DECIMAL(p,s)`),
  so a query cannot choose a decimal result's type; `Decimals.resultType`
  chooses it.
- **No whole-stage codegen**, no Janino, no LLVM. The closest analogue is
  `Expr.evalVec` (see [architecture §5a](architecture.md#5a-vectorized-expression-evaluation-evalvec))
  — one call per Expr per batch, primitive-array inner loops, no codegen step.
  `ProjectExec` and `FilterExec` use it, and so does a hash join's residual
  condition, over a chunk of candidate pairs (its output is gathered a column
  at a time, no row boxed, plans/perf/13), and so does a sort's computed key,
  once a batch, its rows held and compared typed (plans/perf/15); everything
  a window holds its rows typed too, and evaluates only a LAG or LEAD value and
  an aggregate's arguments with boxed `eval(batch, row)`, at the rows its frames
  take, so no row that no frame reads is evaluated.
- **No multi-statement SQL.** `SqlParser.parse` takes one statement: a trailing
  `;` is fine, and anything after it is refused (`Only one statement is
  supported; remove the text after ';'`), in a task's SQL when the job builds
  its DAG. `SqlParser.parseSelect` then requires that statement to be a SELECT.
- **CTEs (`WITH`) are supported and non-recursive; multiply-referenced ones are
  materialized.** `LogicalBuilder` emits a placeholder `PendingCteView` scan per
  outermost-scope CTE and `CteResolver` (a pass between build and optimize)
  resolves each reference: a CTE referenced **&ge; 2 times** is executed once
  into an in-memory `MaterializedView` that every reference scans (compute-once
  + an optimization fence for non-deterministic bodies); a CTE referenced
  **&le; 1 time** is inlined, exactly as before (a declared-but-unused CTE is
  never executed). The optimizer, physical planner, and pushdowns are untouched
  — they only ever see an inlined body subtree or a `LogicalScan` over a
  `MaterializedView`. Caveats: materialization **buffers the whole body in heap**
  (no spill yet — see [plan 09](../plans/perf/09-spill-to-disk.md)); only
  **outermost-scope** CTEs are materialization candidates, so a CTE declared
  *inside* another CTE body is always inlined regardless of its reference count;
  and there is still no result caching *across* SQL statements (use `viewName`
  chaining for that). `WITH RECURSIVE` is rejected with a clear error. See
  [architecture §6b](architecture.md#6b-cte-resolution-inline-vs-materialize).
- **No subqueries** (scalar, IN, EXISTS, derived tables in FROM). A derived
  table in FROM still throws from `LogicalBuilder.fromItem`; reach for a `WITH`
  CTE where the shape allows.
- **No SQL beyond the README's grammar.** `QUALIFY`, `GROUPING SETS`,
  `FILTER (WHERE ...)`, `PIVOT`, `USING` joins and the rest are rejected with an
  error naming the clause, never ignored; `sql/plan/UnsupportedClauses.scala`
  lists every one with its reason.
- **Window frames: ROWS and RANGE, no GROUPS or EXCLUDE.** A RANGE offset
  needs one numeric ORDER BY key (a DATE would need an INTERVAL). Supported
  window functions: ROW_NUMBER, RANK,
  DENSE_RANK, LAG, LEAD, plus aggregates SUM/AVG/MIN/MAX/COUNT(*)/COUNT(expr)/COUNT_IF(pred)
  and the univariate stats STDDEV/STDDEV_SAMP/STDDEV_POP/VARIANCE/VAR_SAMP/VAR_POP.
  No FIRST_VALUE/LAST_VALUE/NTH_VALUE/PERCENT_RANK/CUME_DIST/NTILE yet, and
  COVAR_SAMP/COVAR_POP/CORR are GROUP BY only (no OVER form yet — JSqlParser's
  `AnalyticExpression` exposes a single argument slot).
- **No dynamic column-value partitioning.** The multi-file output we *do*
  support is along the executor's partition axis (file-per-input-file for
  CSV; file-per-row-group for Parquet), capped by `OutputFilePath.maxPartitions`.
  Path-template partitioning per task IS supported (`DirectoryJobLoader`'s
  per-table `output.json` `partitionBy` field, or the user templating the
  path themselves) — but the partition value is fixed for the whole job
  (it's the run's executionTime), not bucketed per row by a column value
  like Spark's `partitionBy("col")`.
- **No top-n past 10,000 rows.** `ORDER BY ... LIMIT n` keeps only its rows
  while `n` and its `OFFSET` add up to at most `TopNExec.MaxRows`; past that
  it is a sort of every row, which spills when spill is on, as a heap of a
  million rows on each thread would not. `LIMIT 0` is a sort too, which reads
  every row as before.
- **No INFORMATION_SCHEMA / catalog introspection.** Views are
  programmatically registered via `DataJob.inputs`. `transformer query` lists
  its tables and their columns with `.tables` and `.schema`, not in SQL; no
  `DESCRIBE` or `SHOW TABLES`.
- **No file paths in SQL.** `transformer query` reads a file only under the name
  `--table` (or `.table`) gives it; `FROM 'data.csv'` and `read_csv(...)`, which
  JSqlParser parses as DuckDB writes them, stay refused, in a job and in the
  CLI alike, so a job's DAG and lineage name every file it reads. The CLI's own
  statements (`CREATE VIEW`, `DROP VIEW`, `COPY ... TO`) wrap a query rather
  than extend the dialect: there is no `COPY ... FROM`, `CREATE TABLE`, or
  `INSERT`, and `COPY` writes one file, or with `PER_PARTITION_OUTPUT true` a
  directory of a parquet file a partition with no `_run.json`, never CSV part
  files.
- **No bytecode-level optimizations.** Hot loops use `while` and indexed
  arrays. That's enough.
- **Heap is not fully exercised under the default config.** Each in-flight
  parquet writer pins ~32MB row group buffer + a few MB of column dictionaries;
  with the default fan-out of `min(cores, heap/256MB)` only ~`cores × 50MB` of
  heap is in flight at any moment. For huge-heap boxes you can bump the row
  group cap via `options("parquet_row_group_size")` (per-task in `output.json`),
  but there's no automatic "use all the heap" mode yet.
