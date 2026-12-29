#!/bin/bash
# Compiles the knowledge search (Tokenizer, Chunker, Bm25: no Android classes) and runs tools/KnowledgeSearchTest.kt on a PC.   Usage: tools/test_knowledge.sh [rag <corpus dir> <questions.tsv>]
set -e
cd "$(dirname "$0")/.."
G=$(ls -d ~/.gradle/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/lib | head -1)
OUT=${TMPDIR:-/tmp}/knowledge_test; rm -rf "$OUT"; mkdir -p "$OUT"
K=app/src/main/java/com/localai/latas/knowledge
java -cp "$G/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$G/kotlin-stdlib-2.0.20.jar" \
  $K/Tokenizer.kt $K/Chunker.kt $K/Bm25.kt $K/Synonyms.kt $K/SourceFooter.kt tools/stubs/AndroidStubs.kt tools/stubs/L10nStub.kt tools/KnowledgeSearchTest.kt -d "$OUT" 2>&1 | grep -v "^warning" || true
java -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 -cp "$OUT:$G/kotlin-stdlib-2.0.20.jar" KnowledgeSearchTestKt "$@"
