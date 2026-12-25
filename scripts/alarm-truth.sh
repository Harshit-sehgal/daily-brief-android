#!/usr/bin/env bash
# Measurement only: what Android holds against what the stored events ask for.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
SET=$1
APK=apps/android/build/outputs/apk/debug/app-debug.apk
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
adb root; sleep 3; adb wait-for-device
grants() { for p in READ_CALENDAR WRITE_CALENDAR POST_NOTIFICATIONS; do adb shell pm grant $PKG android.permission.$p >/dev/null 2>&1; done; }
adb install -r -t $APK
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 16M || true
adb shell settings put global hide_error_dialogs 1; adb shell settings put global auto_time 0; adb shell settings put global auto_time_zone 0
grants
instrument() { # timeout method args...
  adb logcat -c || true
  timeout $1 adb shell am instrument -w -e class com.example.AlarmTruthBench#$2 "${@:3}" $PKG.test/androidx.test.runner.AndroidJUnitRunner > /tmp/out.txt 2>&1
  adb logcat -d -s ALARMTRUTH:I | grep -E 'ALARMTRUTH' | grep -v '^---' | sed 's/.*ALARMTRUTH *: //' | cut -c1-500
  grep -q '^OK' /tmp/out.txt || { echo "RUN FAILED $2 ${*:3}"; grep -m5 -E 'Error|Exception|shortMsg' /tmp/out.txt | cut -c1-300; adb logcat -d | grep -A8 'FATAL EXCEPTION' | head -20 | cut -c1-250; }
}
booted() { adb wait-for-device; for i in $(seq 1 120); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && [ "$(adb shell getprop init.svc.bootanim 2>/dev/null | tr -d '\r')" = stopped ] && break; sleep 2; done; adb root >/dev/null 2>&1; sleep 3; adb wait-for-device; adb shell input keyevent 82; }
launch() { adb shell am start -W -n $PKG/com.example.MainActivity > /dev/null; }
settime() { adb shell "date @$1 >/dev/null 2>&1 || date -s @$1 >/dev/null 2>&1 || date \$(date -d @$1 +%m%d%H%M%Y.%S)" >/dev/null 2>&1; }
zone() { if [ "$API" -ge 34 ]; then adb shell cmd alarm set-timezone "$1" >/dev/null 2>&1; else adb shell service call alarm 3 s16 "$1" >/dev/null 2>&1; fi; }
if [ "$SET" = own ]; then
  for with in notifications-only notifications-and-calendar; do
    adb shell pm clear $PKG >/dev/null
    [ $with = notifications-only ] && for p in READ_CALENDAR WRITE_CALENDAR; do adb shell pm revoke $PKG android.permission.$p >/dev/null 2>&1; done
    adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
    [ $with = notifications-and-calendar ] && grants
    echo "=== $with"
    timeout 900 adb shell am instrument -w -e class com.example.EventReminderAlarmsInstrumentedTest $PKG.test/androidx.test.runner.AndroidJUnitRunner | grep -vE '^\s+at ' | tail -25 | cut -c1-300
  done
fi
if [ "$SET" = random ]; then
  n=0; S0=$SECONDS
  echo "CLOCK $(adb shell date +%s) $(adb shell getprop persist.sys.timezone)"
  while [ $((SECONDS - S0)) -lt 3000 ]; do
    n=$((n + 1)); seed=$((API * 1000 + n))
    [ $n = 6 ] && instrument 120 fillPastTheLimit
    [ $n = 9 ] && instrument 200 clear
    instrument 900 useTheAppAtRandom -e seed $seed -e steps 25 -e label "api$API#$n"
    case $((n % 9)) in
      1) w="process killed"; launch; sleep 4; adb shell input keyevent 3; sleep 2; adb shell am kill $PKG; adb shell "kill -9 \$(pidof $PKG)" 2>/dev/null; sleep 2;;
      2) w="force-stopped, then opened"; adb shell am force-stop $PKG; sleep 2; launch; sleep 5;;
      3) w="app updated"; adb install -r -t $APK >/dev/null; sleep 8;;
      4) w="clock 3 days on"; launch; sleep 3; settime $(($(adb shell date +%s | tr -d '\r') + 259200)); sleep 8;;
      5) w="time zone"; launch; sleep 3; zone Asia/Kolkata; sleep 8;;
      6) w="restarted Android"; adb shell stop; sleep 3; adb shell start; sleep 5; booted; sleep 15;;
      7) w="clock 2 days back"; launch; sleep 3; settime $(($(adb shell date +%s | tr -d '\r') - 172800)); sleep 8;;
      8) w="time zone, app closed"; adb shell am kill $PKG; zone America/New_York; sleep 8;;
      0) w="reboot"; adb reboot; sleep 10; booted; sleep 15;;
    esac
    grants
    instrument 200 look -e label "api$API#$n after $w"
  done
  echo "=== the PR's own tests on this version"
  adb shell pm clear $PKG >/dev/null; grants
  timeout 900 adb shell am instrument -w -e class com.example.EventReminderAlarmsInstrumentedTest $PKG.test/androidx.test.runner.AndroidJUnitRunner | grep -vE '^\s+at ' | tail -25 | cut -c1-300
fi
if [ "$SET" = fire ]; then
  fired() { adb logcat -d -s ALARMFIRE:I | grep -o 'FIRED|.*' > /tmp/fired.txt; }
  try() { # name scheduler doze first gap count wait
    instrument 120 clear >/dev/null
    adb shell dumpsys battery reset >/dev/null
    instrument 120 armSoon -e scheduler $2 -e first $4 -e gap $5 -e count $6 -e label "$1" > /tmp/due.txt
    grep -v '^DUE' /tmp/due.txt
    adb logcat -c || true
    if [ $3 = doze ]; then adb shell dumpsys battery unplug >/dev/null; adb shell input keyevent 223; sleep 2; adb shell dumpsys deviceidle force-idle | tail -1; fi
    sleep $7
    fired
    [ $3 = doze ] && { adb shell dumpsys deviceidle get deep 2>/dev/null; adb shell dumpsys deviceidle unforce >/dev/null 2>&1; adb shell dumpsys battery reset >/dev/null; adb shell input keyevent 224; }
    python3 - "$1 $2 $3" <<'P'
import sys
due={l.split('|')[2]:(int(l.split('|')[3]),l.strip().split('|')[4]) for l in open('/tmp/due.txt') if l.startswith('DUE')}
got={}
twice=0
for l in open('/tmp/fired.txt'):
    p=l.strip().split('|'); twice+=p[2] in got; got.setdefault(p[2],(int(p[1]),p[3]))
late=[round((got[k][0]-due[k][0])/1000,1) for k in due if k in got]
print("FIRE|%s|due=%d arrived=%d twice=%d strange=%d wrongTitle=%d|late s each=%s|missing=%s"%(sys.argv[1],len(due),len(late),twice,len(set(got)-set(due)),sum(got[k][1]!=due[k][1] for k in due if k in got),late,sorted(set(due)-set(got))))
P
  }
  for s in new old; do try "api$API" $s doze 60 60 6 1500; done
fi
exit 0
