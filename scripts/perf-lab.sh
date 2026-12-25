#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the PERFLAB log tag.
set -uo pipefail
apks=$1
n=$2
pkg=com.aistudio.dailybrief.jxhvqy
install() {
  adb install -r -t "$apks/$1/app.apk"
  adb install -r -t "$apks/$1/app-androidTest.apk"
  adb shell cmd package compile -m speed -f "$pkg"
}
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

# base is main's own source, final is the pull request's. Twice, in mirrored order, so neither
# always runs on the warmer emulator.
for variant in base final final base; do
  install $variant
  for screen in planner outline map; do cell $screen $variant 10; done
done
