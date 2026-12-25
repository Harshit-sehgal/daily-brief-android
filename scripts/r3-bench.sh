#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the R3 log tag.
set -uo pipefail
apks=$1
set_=$2
pkg=com.aistudio.dailybrief.jxhvqy
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
adb logcat -G 8M || true
echo "cpu: $(nproc) heap: $(adb shell getprop dalvik.vm.heapgrowthlimit)"

install() {
  adb uninstall $pkg >/dev/null 2>&1
  adb install -r -t "$apks/$1/app.apk"
  adb install -r -t "$apks/$1/app-androidTest.apk"
  adb shell cmd package compile -m speed -f "$pkg"
}
cell() { # variant cell n [d]
  adb logcat -c
  timeout 420 adb shell am instrument -w -e class com.example.R3Data \
    -e n "$3" -e d "${4:-1500}" -e cell "$2" -e variant "$1" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s R3:I | grep -o 'R3B .*' || true
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "R3B CELL_FAILED variant=$1 cell=$2 n=$3 d=${4:-1500}"
    head -c 900 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E art:E | grep -v "	at " | cut -c1-300 | head -14
    adb shell am force-stop "$pkg"
  fi
}
variants=$(ls "$apks")
[ "$(echo $variants)" = "base final" ] && variants="base final final base"
for v in $variants; do
  install $v
  case $set_ in
  screens)
    for n in 0 300 3000 10000; do cell $v home $n; done
    cell $v home 3000 100
    cell $v home 20000
    cell $v outline 3000
    cell $v gantt 3000
    ;;
  data)
    for n in 200 1000; do cell $v typing $n; done
    for n in 200 1000; do cell $v settings $n; done
    for n in 300 1000 5000; do cell $v sync $n; done
    cell $v secrets 1
    for n in 200 1000; do cell $v widget $n; done
    for n in 1000 5000; do cell $v backup $n; done
    for n in 900 1500 3000; do cell $v columns $n; done
    cell $v idle 3000
    cell $v soak 3000
    ;;
  esac
done
