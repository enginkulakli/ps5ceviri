#!/usr/bin/env bash
set -euo pipefail
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
android="$ANDROID_HOME/platforms/android-34/android.jar"
javac --release 11 -encoding UTF-8 -cp "$android" -d "$tmp" tests/native/HistoryCheck.java
"$ANDROID_HOME/build-tools/35.0.0/d8" --min-api 34 --lib "$android" --output "$tmp/check.jar" "$tmp/HistoryCheck.class"
pkg=com.emergent.psaltyazicevirmen.g218pl
adb shell am force-stop "$pkg"
em=/data/local/tmp/history25
adb shell mkdir -p "$em"
adb push "$tmp/check.jar" "$em/"
adb shell chmod 0444 "$em/check.jar"
apk=$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package:\(.*\/base.apk\)$/\1/p')
[[ "$apk" == /data/app/* ]]
adb shell "CLASSPATH=$em/check.jar:$apk app_process /system/bin HistoryCheck $em"
# Only copy this synthetic example into the fresh emulator, never into the APK.
for try in 1 2 3; do adb root && break; sleep 3; done
adb wait-for-device
dir=/data/user/0/$pkg/no_backup
adb shell "set -e; test ! -f $dir/recent-translations.json; mkdir -p $dir; uid=\$(stat -c %u /data/user/0/$pkg); cp $em/recent-translations.json $dir/; chown \$uid:\$uid $dir $dir/recent-translations.json; chmod 600 $dir/recent-translations.json; restorecon -RF $dir"
adb unroot
adb wait-for-device
