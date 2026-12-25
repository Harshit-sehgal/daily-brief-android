#!/usr/bin/env bash
# Measurement only: before/after for reading the device calendar.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 8M || true
fail=0
for c in DeviceCalendarFetchInstrumentedTest CalendarBench; do
  echo "== $c"
  adb logcat -c || true
  timeout 1200 adb shell am instrument -w -e class com.example.$c $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee /tmp/out | tail -60
  grep -q '^OK' /tmp/out || fail=1
  adb logcat -d -s DBENCH:I | grep RESULT | sed 's/.*DBENCH *: /DBENCH /'
done
exit $fail
