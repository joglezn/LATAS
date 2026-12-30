#!/bin/bash
# Compiles the meaning search (DenseIndex, Bm25: no Android classes) and runs tools/DenseSearchTest.kt on a PC.   Usage: tools/test_dense.sh
set -e
cd "$(dirname "$0")/.."
G=$(ls -d ~/.gradle/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/lib /opt/gradle-8.14.9/lib 2>/dev/null | head -1)
KS=$(ls "$G"/kotlin-stdlib-*.jar | head -1)
OUT=${TMPDIR:-/tmp}/dense_test; rm -rf "$OUT"; mkdir -p "$OUT"
K=app/src/main/java/com/localai/latas/knowledge
java -cp "$G/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$KS" \
  $K/Tokenizer.kt $K/Bm25.kt $K/DenseIndex.kt tools/DenseSearchTest.kt -d "$OUT" 2>&1 | grep -v "^warning\|^Picked" || true
java -cp "$OUT:$KS" DenseSearchTestKt
