#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the PERFLAB log tag.
set -uo pipefail
apks=$1
n=$2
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
    -e n "$n" -e screen "$1" -e variant "$2" -e reps "$3" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s PERFLAB:I | grep -o 'PERFLAB api=.*' || true
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "CELL_FAILED n=$n screen=$1 variant=$2"
    head -c 2500 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E | head -40
    adb shell am force-stop "$pkg"
  fi
}

for variant in base flow; do cell outline $variant 10; cell board $variant 10; done
for variant in base flow both; do cell planner $variant 10; done
for variant in base flow both; do cell map $variant 10; done
