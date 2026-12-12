#!/bin/bash
# Compiles app/src/main/java/com/localai/latas/net/HttpCore.kt (no Android classes) with the Kotlin compiler that comes with Gradle and runs
# tools/NetCoreTest.kt on a PC.   Usage: tools/test_net_core.sh
set -e
cd "$(dirname "$0")/.."
G=$(ls -d ~/.gradle/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/lib | head -1)
OUT=${TMPDIR:-/tmp}/netcore_test; rm -rf "$OUT"; mkdir -p "$OUT"
CP="$G/*"
java -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$G/kotlin-stdlib-2.0.20.jar" \
  app/src/main/java/com/localai/latas/net/HttpCore.kt app/src/main/java/com/localai/latas/net/CertBuilder.kt app/src/main/java/com/localai/latas/net/Json.kt app/src/main/java/com/localai/latas/net/ApiHandler.kt app/src/main/java/com/localai/latas/net/ApiServer.kt app/src/main/java/com/localai/latas/net/Tls.kt app/src/main/java/com/localai/latas/net/AppLink.kt app/src/main/java/com/localai/latas/net/HostFinder.kt tools/NetCoreTest.kt tools/ApiTest.kt tools/AppLinkTest.kt -d "$OUT" 2>&1 | grep -v "^warning" || true
java -cp "$OUT:$G/kotlin-stdlib-2.0.20.jar" NetCoreTestKt
java -cp "$OUT:$G/kotlin-stdlib-2.0.20.jar" ApiTestKt
