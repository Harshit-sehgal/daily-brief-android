#!/usr/bin/env bash
# Measurement only: drives DataBench on a booted emulator and times cold starts.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 8M || true
adb logcat -c || true
cold() {
  for i in $(seq 1 12); do
    adb shell am force-stop $PKG
    sleep 2
    echo "DBENCH START|$1|$(adb shell am start -S -W -n $PKG/com.example.MainActivity | grep -E 'TotalTime' | tr -d '\r')"
  done
}
cold empty
adb shell am force-stop $PKG
for t in a_applyPlan b_calendarFetch c_alarms d_scheduleLock e_journal f_baselineSize z_leaveSeeded; do
  echo "== $t"
  timeout 900 adb shell am instrument -w -e class com.example.DataBench#$t $PKG.test/androidx.test.runner.AndroidJUnitRunner | tail -25
  adb logcat -d -s DBENCH:I | grep -E 'RESULT|PLAN|SIZE|OUTCOME' | sed 's/.*DBENCH *: /DBENCH /'
  adb logcat -c || true
done
cold seeded1000
