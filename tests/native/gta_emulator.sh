#!/usr/bin/env bash
set -euo pipefail
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
tmp=$(mktemp -d)
version=${1:-32}
[[ "$version" == 31 || "$version" == 32 ]]
shared=/data/local/tmp/gta-compare-${GITHUB_RUN_ID:-manual}-${GITHUB_RUN_ATTEMPT:-1}
em="$shared/$version"
android="$ANDROID_HOME/platforms/android-34/android.jar"
javac --release 11 -encoding UTF-8 -cp "$android" -d "$tmp" tests/native/GtaStoreCheck.java
"$ANDROID_HOME/build-tools/35.0.0/d8" --min-api 34 --lib "$android" --output "$tmp/check.jar" "$tmp/GtaStoreCheck.class"
adb shell mkdir -p "$em"
adb push "$tmp/check.jar" "$em/"
adb shell chmod 0444 "$em/check.jar"
apk=$(adb shell pm path com.emergent.psaltyazicevirmen.g218pl | tr -d '\r' | sed -n 's/^package:\(.*\/base.apk\)$/\1/p')
[[ "$apk" == /data/app/* ]]
if [[ "$version" == 31 ]]; then
  trap 'rm -rf "$tmp"' EXIT
  adb shell "CLASSPATH=$em/check.jar:$apk app_process /system/bin GtaStoreCheck $em $apk $version $shared"
  exit
fi
python3 tests/native/gta_http.py &
server=$!
trap 'kill "$server" || true; adb reverse --remove tcp:17827; rm -rf "$tmp"' EXIT
adb reverse tcp:17827 tcp:17827
adb shell "CLASSPATH=$em/check.jar:$apk app_process /system/bin GtaStoreCheck $em $apk $version $shared"
