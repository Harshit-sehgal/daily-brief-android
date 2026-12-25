#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the R3S log tag.
set -uo pipefail
apks=$1
pkg=com.aistudio.dailybrief.jxhvqy
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
echo "cpu: $(nproc) $(grep -m1 'model name' /proc/cpuinfo)"
cell() { # variant round net cell n
  adb logcat -c
  timeout 420 adb shell am instrument -w -e class com.example.SyncLockBench \
    -e variant "$1" -e round "$2" -e net "$3" -e cell "$4" -e n "$5" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s R3S:I | grep -o 'R3S .*' || true
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "R3S CELL_FAILED variant=$1 net=$3 cell=$4"
    head -c 1200 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E | cut -c1-300 | head -14
    adb shell am force-stop "$pkg"
  fi
}
round=0
mkdir -p shots
for variant in base final final base; do
  round=$((round + 1))
  adb uninstall $pkg >/dev/null 2>&1
  adb install -r -t "$apks/$variant/app.apk"
  adb install -r -t "$apks/$variant/app-androidTest.apk"
  adb shell pm grant $pkg android.permission.READ_CALENDAR
  adb shell pm grant $pkg android.permission.WRITE_CALENDAR
  adb shell cmd package compile -m speed -f "$pkg"
  cell $variant $round normal uiSave 5
  cell $variant $round stalled uiSave 3
  adb pull /data/local/tmp/miss-$variant-$round.png shots/ 2>/dev/null
  for rep in 1 2 3; do
    cell $variant $round none afterMoves 5
    cell $variant $round none afterMoves 12
  done
  cell $variant $round normal move 5
  cell $variant $round normal edit 5
done
