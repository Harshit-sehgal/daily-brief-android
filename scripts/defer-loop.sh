#!/usr/bin/env bash
# Measurement only: repeat two map journeys whose Cancel tap was lost, with a dump on failure.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
P=com.example; end=$((SECONDS + 2700)); n=0; bad=0
while [ $SECONDS -lt $end ]; do
  n=$((n + 1))
  [ $((n % 2)) = 1 ] && adb shell pm clear $PKG >/dev/null
  if [ $(($1 % 2)) = 0 ]; then for k in 1 2 3; do adb shell 'timeout 60 dd if=/dev/zero of=/dev/null bs=64k' >/dev/null 2>&1 & done; fi
  timeout 400 adb shell am instrument -w -e class $P.ScheduleMapPageInstrumentedTest,$P.GanttDirectManipulationJourneyInstrumentedTest $PKG.test/androidx.test.runner.AndroidJUnitRunner > /tmp/out.txt 2>&1
  echo "ROUND $n $(grep -E '^(OK|Tests run)' /tmp/out.txt | tr '\n' ' ')"
  if ! grep -q '^OK' /tmp/out.txt; then bad=$((bad+1)); [ $bad -le 6 ] && grep -vE '^\s+at (android|java|sun|org\.junit|androidx\.test)' /tmp/out.txt | cut -c1-900 | head -50; fi
done
echo "TOTAL rounds=$n bad=$bad"
