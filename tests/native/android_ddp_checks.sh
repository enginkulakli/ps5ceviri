#!/usr/bin/env bash
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
source_path=frontend/modules/ps5-translator/android/src/main/java/expo/modules/ps5translator/ConsoleDdp.java
main=expo.modules.ps5translator.Ps5DiscoveryChecks
for revision in baseline current; do
  mkdir -p "$tmp/$revision/classes"
  if [[ $revision == baseline ]]; then
    git show "e09892c4cf1f0efff9b9f1ff84d769de9b26877b:tests/native/Ps5DiscoveryChecks.java" > "$tmp/$revision/Ps5DiscoveryChecks.java"
    git show "198f15fc6104b7dc3d9661a8af35216949e83b23:$source_path" > "$tmp/$revision/ConsoleDdp.java"
  else
    cp tests/native/Ps5DiscoveryChecks.java "$tmp/$revision/Ps5DiscoveryChecks.java"
    cp "$source_path" "$tmp/$revision/ConsoleDdp.java"
  fi
  javac --release 11 -d "$tmp/$revision/classes" "$tmp/$revision/ConsoleDdp.java" "$tmp/$revision/Ps5DiscoveryChecks.java"
  jar cf "$tmp/$revision/classes.jar" -C "$tmp/$revision/classes" .
  "$ANDROID_HOME/build-tools/35.0.0/d8" --min-api 35 --lib "$ANDROID_HOME/platforms/android-35/android.jar" \
    --output "$tmp/$revision/test.jar" "$tmp/$revision/classes.jar"
  jar_path="/data/local/tmp/ddp-$revision.jar"
  adb push "$tmp/$revision/test.jar" "$jar_path"
  adb shell chmod 0444 "$jar_path"
  if [[ $revision == baseline ]]; then
    adb logcat -c
    if adb shell "CLASSPATH=$jar_path app_process /system/bin $main --occupied-port" > "$tmp/old.log" 2>&1; then
      echo "This Android runtime recovered from the original bind failure."
    else
      adb logcat -d -s AndroidRuntime:E >> "$tmp/old.log"
      cat "$tmp/old.log"
      grep -i 'socket.*closed' "$tmp/old.log"
    fi
  else
    adb shell "CLASSPATH=$jar_path app_process /system/bin $main"
  fi
done
