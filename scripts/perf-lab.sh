#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the PERFLAB log tag.
set -uo pipefail
apks=$1
pkg=com.aistudio.dailybrief.jxhvqy
adb install -r -t "$(find "$apks" -name '*.apk' ! -name '*androidTest*' | head -1)"
adb install -r -t "$(find "$apks" -name '*androidTest*.apk' | head -1)"
adb shell cmd package compile -m speed -f "$pkg"
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
echo "cpu: $(nproc) $(grep -m1 'model name' /proc/cpuinfo)"

cell() {
  adb logcat -c
  timeout 420 adb shell am instrument -w -e class com.example.PerfBenchTest \
    -e n "$1" -e screen "$2" -e variant "$3" -e reps "${4:-10}" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s PERFLAB:I | grep -o 'PERFLAB api=.*' || true
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "CELL_FAILED n=$1 screen=$2 variant=$3"
    head -c 3000 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E | head -60
  fi
}

for n in 100 1000 3000; do
  for variant in base flow both; do cell $n map $variant; done
  for variant in base flow; do cell $n outline $variant; cell $n board $variant; done
  for variant in base flow both; do cell $n planner $variant 5; done
done
cell 40 day base
cell 200 day base
