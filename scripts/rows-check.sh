#!/usr/bin/env bash
# Measurement branch only: runs each row behaviour test alone, so one crash does not hide the rest.
set -uo pipefail
pkg=com.aistudio.dailybrief.jxhvqy
adb install -r -t "$(find apps/android/build/outputs/apk/debug -name '*.apk' | head -1)"
adb install -r -t "$(find apps/android/build/outputs/apk/androidTest -name '*.apk' | head -1)"
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
bad=0
for t in $(grep -A3 '@Test' apps/android/src/androidTest/java/com/example/ScheduleMapRowsInstrumentedTest.kt | grep -o 'fun [a-zA-Z]*' | cut -d' ' -f2); do
  timeout 300 adb shell am instrument -w -e class "com.example.ScheduleMapRowsInstrumentedTest#$t" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/out.txt 2>&1
  if grep -q '^OK' /tmp/out.txt; then echo "ROWS PASS $t $(grep '^OK' /tmp/out.txt)"
  else echo "ROWS FAIL $t"; grep -vE '^\s+at (androidx|java|android|kotlin|org)' /tmp/out.txt | head -c 1800; bad=1; fi
done
exit $bad
