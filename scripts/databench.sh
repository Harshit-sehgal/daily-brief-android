#!/usr/bin/env bash
# Measurement only: today's reminder pass against the new one, then a real force-stop.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 8M || true
run() {
  adb logcat -c || true
  echo "== $1"
  timeout 1200 adb shell am instrument -w -e class com.example.AlarmBench#$1 $PKG.test/androidx.test.runner.AndroidJUnitRunner | tail -12
  adb logcat -d -s DBENCH:I | grep RESULT | sed 's/.*DBENCH *: /DBENCH /'
}
held() { echo "DBENCH HELD|$1|$(adb shell dumpsys alarm | grep -oE "Alarm\{[^}]*$PKG\}" | sort -u | wc -l)"; }
run a_compare
run b_arm; held "armed 40 + maintenance"
adb shell am force-stop $PKG; sleep 3; held "after force-stop"
run c_onePass; held "one ordinary pass in a new process"
run d_clear; held "cleared"
