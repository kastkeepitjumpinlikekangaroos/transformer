#!/bin/bash
# gen_fixtures.sh <commit>...: the record fixtures of src/test/data/records,
# each written by the writer of its commit (plans/testing/30, W5).
#
# For each commit: `git archive` its engine (src/main/scala's core, job, read,
# sql, temporal and write), compile it with the Bazel output base's scalac
# 2.13.16 beside RecordsDriver.scala, against JSqlParser 5.0 (the version
# those commits pinned; a 5.0 jar from a Bazel output base's maven cache) and
# the other jars of today's deploy jar, and run the driver's fixed job with it
# under OUTROOT/<commit>. Copy OUTROOT/<commit>/out to
# src/test/data/records/<date>-<commit>/out. Nothing is installed or written
# in the repo.
#
#   DEPS_JAR=bazel-bin/transformer_deploy.jar JSQLPARSER_5_0=<jsqlparser-5.0.jar> \
#     OUTROOT=<scratch dir> tools/records/gen_fixtures.sh d3c7234 b23364e
set -u
REPO=$(cd "$(dirname "$0")/../.." && pwd)
OB=$(cd "$REPO" && bazel info output_base 2>/dev/null)
JAVA=$OB/external/rules_java~~toolchains~remotejdk21_macos_aarch64/bin/java
SCALA=$OB/external/rules_scala~~scala_deps~io_bazel_rules_scala_scala
SC=${SCALA}_compiler_2_13_16/scala-compiler-2.13.16.jar
SL=${SCALA}_library_2_13_16/scala-library-2.13.16.jar
SR=${SCALA}_reflect_2_13_16/scala-reflect-2.13.16.jar
: "${DEPS_JAR:?the deploy jar whose third-party jars the old engine runs on}"
: "${JSQLPARSER_5_0:?jsqlparser-5.0.jar}"
: "${OUTROOT:?where each commit's job writes}"
WORK=$(mktemp -d)
for c in "$@"; do
  W=$WORK/$c
  mkdir -p "$W/src" "$W/classes"
  git -C "$REPO" archive "$c" src/main/scala/com/transformer/core src/main/scala/com/transformer/job \
    src/main/scala/com/transformer/read src/main/scala/com/transformer/sql src/main/scala/com/transformer/temporal \
    src/main/scala/com/transformer/write | tar -x -C "$W/src"
  find "$W/src" -name '*.scala' > "$W/files.txt"
  echo "$REPO/tools/records/RecordsDriver.scala" >> "$W/files.txt"
  "$JAVA" -Xss8m -Xmx3g -cp "$SC:$SL:$SR" scala.tools.nsc.Main -nowarn -d "$W/classes" \
    -cp "$JSQLPARSER_5_0:$DEPS_JAR" @"$W/files.txt" || { echo "$c: does not compile"; continue; }
  mkdir -p "$OUTROOT/$c"
  "$JAVA" -cp "$W/classes:$JSQLPARSER_5_0:$DEPS_JAR" recordsdriver.RecordsDriver "$OUTROOT/$c"
done
echo "built in $WORK; delete it when done"
