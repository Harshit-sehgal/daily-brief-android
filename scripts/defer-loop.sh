#!/usr/bin/env bash
# Measurement only: repeat the journey that failed once, and keep what it saw when it fails.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 16M || true
C=com.example.AppJourneyInstrumentedTest
end=$((SECONDS + 2700)); n=0; bad=0
while [ $SECONDS -lt $end ]; do
  n=$((n + 1))
  # The failure came as the fifth test of a fresh install, so half the rounds start fresh.
  if [ $((n % 2)) = 1 ]; then adb shell pm clear $PKG >/dev/null; t=$C; else t=$C#deferringAnEventKeepsTheCurrentDayOpen; fi
  # Two of the four parts keep the emulator busy, as a slow runner would.
  if [ $(($1 % 2)) = 0 ]; then for k in 1 2 3; do adb shell 'timeout 60 dd if=/dev/zero of=/dev/null bs=64k' >/dev/null 2>&1 & done; fi
  adb logcat -c || true
  timeout 400 adb shell am instrument -w -e notAnnotation com.example.CaptureOnly -e class $t $PKG.test/androidx.test.runner.AndroidJUnitRunner > /tmp/out.txt 2>&1
  adb logcat -d -s DEFER:I > /tmp/defer.txt
  echo "ROUND $n $(grep -c 'OK|' /tmp/defer.txt) ok, $(grep -E '^(OK|Tests run|FAILURES|INSTRUMENTATION_CODE)' /tmp/out.txt | tr '\n' ' ')"
  if grep -q 'STATE' /tmp/defer.txt; then
    bad=$((bad + 1)); echo "=== DEFER FAILED round $n"; [ $bad -le 3 ] && cut -c1-600 /tmp/defer.txt | sed 's/.*DEFER *: //' | head -400
    [ $bad -le 2 ] && { echo "=== app log"; adb logcat -d | grep -iE 'room|sqlite|Alarm|choreo|exception' | tail -60 | cut -c1-300; }
  fi
  grep -E '^[0-9]+\) ' /tmp/out.txt | sed 's/^/  failed: /'
done
echo "TOTAL rounds=$n deferFailures=$bad"
