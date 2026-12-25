#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the S3 log tag.
set -uo pipefail
apks=$1
set_=$2
pkg=com.aistudio.dailybrief.jxhvqy
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
adb logcat -G 8M
echo "cpu: $(nproc) $(grep -m1 'model name' /proc/cpuinfo)"

install() {
  adb uninstall $pkg >/dev/null 2>&1
  adb install -r -t "$apks/$1/app.apk"
  adb install -r -t "$apks/$1/app-androidTest.apk"
  adb shell cmd package compile -m speed -f "$pkg"
}
cell() { # variant cell tasks busyDay perDay
  adb logcat -c
  timeout 420 adb shell am instrument -w -e class com.example.S3Bench \
    -e n "$3" -e day "$4" -e per "$5" -e cell "$2" -e variant "$1" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s S3:I | grep -o 'S3B .*' || true
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "S3B CELL_FAILED variant=$1 cell=$2 n=$3 day=$4"
    head -c 900 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E | grep -v "	at " | cut -c1-300 | head -14
    adb shell am force-stop "$pkg"
  fi
}
cells="fields"
for variant in base final; do
  install "$variant"
  echo "S3B NEWTEST variant=$variant"
  adb shell am instrument -w -e class com.example.PlanAdaptiveWorkspaceInstrumentedTest#theFilterKeepsEveryLetterWhileTheStoredQueryLagsBehind \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | grep -v "	at " | cut -c1-300 | head -20
  case $set_ in
  normal) for c in $cells; do cell "$variant" $c 100 15 15; done ;;
  large)
    for c in $cells; do cell "$variant" $c 1000 60 14; done
    for c in typing; do cell "$variant" $c 3000 60 14; done
    ;;
  esac
done
