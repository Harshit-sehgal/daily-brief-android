#!/usr/bin/env bash
# Measurement branch only: one instrumentation run per cell, results on the R2 log tag.
set -uo pipefail
apks=$1
set_=$2
pkg=com.aistudio.dailybrief.jxhvqy
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
echo "cpu: $(nproc) $(grep -m1 'model name' /proc/cpuinfo)"
adb shell getprop dalvik.vm.heapgrowthlimit
adb shell cat /proc/meminfo | head -1

install() {
  adb uninstall $pkg >/dev/null 2>&1
  adb install -r -t "$apks/$1/app.apk"
  adb install -r -t "$apks/$1/app-androidTest.apk"
  adb shell cmd package compile -m speed -f "$pkg"
}
cell() { # variant cell n
  adb logcat -c
  timeout 240 adb shell am instrument -w -e class com.example.R2Bench \
    -e n "$3" -e cell "$2" -e variant "$1" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/instrument.txt 2>&1
  adb logcat -d -s R2:I | grep -o 'R2B .*' || true
  adb logcat -d | grep -A14 'Could not decrypt backup' | cut -c1-220 | head -16
  if ! grep -q '^OK' /tmp/instrument.txt; then
    echo "R2B CELL_FAILED variant=$1 cell=$2 n=$3"
    head -c 900 /tmp/instrument.txt
    adb logcat -d -s AndroidRuntime:E ActivityManager:E | grep -v "	at " | cut -c1-300 | head -14
    adb shell am force-stop "$pkg"
  fi
}
cold() { # label
  for i in $(seq 1 14); do
    adb shell am force-stop $pkg
    sleep 2
    echo "R2B START $1 $(adb shell am start -S -W -n $pkg/com.example.MainActivity | grep TotalTime | tr -d '\r')"
  done
}
case $set_ in
ui)
  for variant in base final final base; do
    install $variant
    for n in 200 1000 2500 5000; do
      for c in parent depPicker depRows unplanned compare; do cell $variant $c $n; done
    done
  done
  ;;
data)
  for variant in base final final base; do
    install $variant
    for n in 1000 5000 20000; do cell $variant history $n; done
    for n in 1000 5000; do cell $variant baselines $n; done
    for n in 3000 6000; do cell $variant bigBaseline $n; done
    for n in 1000 5000; do cell $variant bigUndo $n; done
    for n in 100 500 1000 2000 5000; do cell $variant png $n; done
  done
  install base
  for n in 1000 5000; do cell base misc $n; done
  ;;
uibase)
  # What the first run was cut off before: the second pass over main's code.
  install base
  for n in 200 1000 2500 5000; do
    for c in parent depPicker depRows unplanned compare; do cell base $c $n; done
  done
  ;;
extra)
  for variant in base final final base; do
    install $variant
    for n in 200 1000 2000; do cell $variant export $n; done
    for n in 1000 1500 2000; do cell $variant pngTail $n; done
    for n in 100 400; do cell $variant bigHistory $n; done
  done
  install base
  for n in 20 100 250 500 1000; do cell base backup $n; done
  ;;
start)
  adb install -r "$apks/release/app.apk"
  sleep 20
  for round in 1 2; do
    adb shell cmd package compile --reset $pkg; cold release-asinstalled-$round
    adb shell cmd package compile -m verify -f $pkg; cold release-verify-$round
    adb shell cmd package compile -m speed-profile -f $pkg; cold release-speedprofile-$round
    adb shell cmd package compile -m speed -f $pkg; cold release-speed-$round
  done
  ;;
esac
