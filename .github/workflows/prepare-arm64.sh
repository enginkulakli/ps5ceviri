#!/usr/bin/env bash
# Google APIs x86_64 AVD supports ARM translation, but SoLoader looks inside
# base.apk!/lib/x86_64. Populate the AVD's extracted library directory with
# the exact ARM64 binaries from the installed artifact. Never re-sign the APK.
set -euo pipefail
apk=$1
pkg=com.emergent.psaltyazicevirmen.g218pl
for try in 1 2 3; do adb root && break; sleep 3; done
adb wait-for-device
test "$(adb shell id -u | tr -d '\r')" = 0
adb install -r "$apk"
base=$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package:\(.*\)\/base.apk$/\1/p')
[[ "$base" == /data/app/* ]]
libs=$(mktemp -d)
unzip -qj "$apk" 'lib/arm64-v8a/*.so' -d "$libs"
adb shell mkdir -p "$base/lib/arm64"
adb push "$libs/." "$base/lib/arm64/"
adb shell "chmod 755 '$base'/lib/arm64/*.so && restorecon -RF '$base/lib'"
adb unroot
adb wait-for-device
