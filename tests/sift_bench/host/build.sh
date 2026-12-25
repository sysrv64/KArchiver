#!/bin/sh
# build.sh REPO KOTLIN_COMPILER_AND_DEPENDENCY_JARS OUTPUT_JAR
set -eu
repo=$(cd "$1" && pwd)
jars=$(cd "$2" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
src=$repo/app/src/main/java/com/kerneldroid/karchiver/data
cp="$jars/kotlin-stdlib.jar:$jars/json.jar:$jars/kotlinx-coroutines-core-jvm.jar:$jars/junit.jar:$jars/hamcrest-core.jar"
out="$3"
sources=$(find "$src/search" -maxdepth 1 -name 'Sift*.kt')
sifttest=$(find "$repo/app/src/test/java/com/kerneldroid/karchiver/data/search" -name "Sift*Test.kt")
tmp=$(mktemp -d)
trap 'rm -f "$tmp/BenchOptions.kt"; rmdir "$tmp"' EXIT
candidate=''
opt='maxScanBytes=262_144'
if test -f "$src/search/SiftIndex.kt"; then opt="$opt, maxArchiveScanBytes=16_777_216"; candidate="$here/../candidate/JniProbe.kt"; fi
printf '%s\n' 'package com.kerneldroid.karchiver.data.search' "internal fun benchOptions()=SearchOptions($opt)" >"$tmp/BenchOptions.kt"
java -cp "$jars/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$cp" \
  -d "$out" "$src/search/FileSearch.kt" "$src/search/ContentSearch.kt" "$src/search/DeepSearch.kt" "$src/trash/TrashPaths.kt" \
  $sources $candidate "$tmp/BenchOptions.kt" "$here/"*.kt "$repo"/app/src/test/java/com/kerneldroid/karchiver/data/search/FileSearchTest.kt "$repo"/app/src/test/java/com/kerneldroid/karchiver/data/search/ContentSearchTest.kt $sifttest
