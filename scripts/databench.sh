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

# Reminders armed soon after a force-stop: does Android drop any late, and does main lose the same?
quiet() { timeout 300 adb shell am instrument -w -e class com.example.AlarmBench#$1 $PKG.test/androidx.test.runner.AndroidJUnitRunner >/dev/null; }
count() { adb shell dumpsys alarm > /tmp/dump; echo "DBENCH FS|$1|held=$(grep -oE "Alarm\{[^}]*$PKG\}" /tmp/dump | sort -u | wc -l)|distinct=$(grep -oE "Alarm\{[^}]*$PKG\}" /tmp/dump | grep -oE "(when|origWhen) [0-9]+" | sort -u | wc -l)|lines=$(grep -c "Alarm{.*$PKG" /tmp/dump)"; }
for rep in 1 2 3; do for wait in 0 1 5; do for who in f_old f_new; do
  quiet $who; count "$who wait$wait armed"
  adb shell am force-stop $PKG; sleep $wait
  quiet $who; count "$who wait$wait relaunched"
  sleep 6; count "$who wait$wait relaunched+6s"
  [ $rep = 1 ] && [ $wait = 0 ] && { echo "DUMP $who"; grep -E "Alarm\{.*$PKG" /tmp/dump | cut -c1-170 | sed 's/^/DUMP /'; }
  quiet f_clear
done; done; done
adb shell dumpsys alarm | grep -A3 -iE "removal history|removed" | head -60 | sed 's/^/REM /'
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
timeout 900 adb shell am instrument -w -e class com.example.EventReminderAlarmsInstrumentedTest $PKG.test/androidx.test.runner.AndroidJUnitRunner | tail -40 | sed 's/^/TEST /'
