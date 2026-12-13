set -eu
adb install tests/dialogue/build/outputs/apk/debug/*debug.apk
adb logcat -c
adb shell am start -n bench.dialogue/.Bench
for i in $(seq 1 180); do
  output=$(adb logcat -d -s QualityBench AndroidRuntime)
  if grep -q DONE <<< "$output"; then
    adb exec-out run-as bench.dialogue cat files/result.tsv >result.tsv
    python3 tests/dialogue/score.py
    exit
  fi
  if grep -Eq 'FAILED|FATAL EXCEPTION' <<< "$output"; then break; fi
  sleep 3
done
echo "$output" | tail -40
exit 1
