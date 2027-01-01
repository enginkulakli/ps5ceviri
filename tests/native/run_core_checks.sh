#!/usr/bin/env bash
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
: "${KOTLIN_COMPILER_DIR:?Set this to the Kotlin compiler lib directory}"
: "${NATIVE_TEST_CLASSPATH:?Set this to Kotlin stdlib, Java-WebSocket, and SLF4J API jars}"
build_dir=$(mktemp -d)
trap 'rm -rf "$build_dir"' EXIT
core=frontend/modules/ps5-translator/android/src/main/java/expo/modules/ps5translator/core

for check in tests/native/*DiscoveryChecks.java; do
  [[ -f "$check" ]] || continue
  javac -sourcepath "$core/../../../.." -d "$build_dir" "$check"
  name=$(basename "$check" .java)
  java -cp "$build_dir" "expo.modules.ps5translator.$name"
done

java -cp "$KOTLIN_COMPILER_DIR/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -classpath "$NATIVE_TEST_CLASSPATH" -d "$build_dir/harness.jar" \
  "$core"/*.kt tests/native/{Harness,PairingInterop,StabilityChecks,SmartOverlayChecks,V32SubtitleChecks,V32FullScreenChecks,V32DiscoveryChecks,V321LatencyComparison,V322PhoneChecks,V41SmartTranslationChecks,V415Checks,V420Checks,GtaPhoneChecks,Gta28Checks,Gta29Checks,Gta30Checks,Gta31Checks,Gta32Checks,Gta33Checks,Gta34Checks,Gta35Checks}.kt
printf 'QUIT\n' | java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" HarnessKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" V321LatencyComparisonKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" V322PhoneChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" V420ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" GtaPhoneChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta28ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta29ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta30ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta31ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta32ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta33ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta34ChecksKt
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" Gta35ChecksKt
if [[ -n "${TIZEN_INTEROP_TEST:-}" && -n "${GITHUB_ENV:-}" ]]; then
  cp "$build_dir/harness.jar" "$RUNNER_TEMP/live.jar"
  echo "LIVE_CP=$RUNNER_TEMP/live.jar:$NATIVE_TEST_CLASSPATH" >> "$GITHUB_ENV"
fi
java -cp "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH" V41SmartTranslationChecksKt
node --test tests/native/*.test.mjs
python3 -m unittest tests/native/test_auto_ip_discovery.py
python3 -m unittest tests/native/test_v41_smart_translation.py

if [[ -n "${TIZEN_INTEROP_TEST:-}" ]]; then
  node "$TIZEN_INTEROP_TEST" "$build_dir/harness.jar:$NATIVE_TEST_CLASSPATH"
fi
