#!/usr/bin/env bash
# Measurement only: main's map as the reference for the lazy one.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
SET=$1
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 16M || true
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true; adb shell input keyevent 82
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
echo "DEVICE api=$API talkback=$(adb shell pm list packages | grep -iE 'talkback|accessibility' | tr -d '\r' | tr '\n' ' ')"
instrument() { timeout "$1" adb shell am instrument -w -e class "com.example.MapReferenceBench#$2" "${@:3}" $PKG.test/androidx.test.runner.AndroidJUnitRunner > /tmp/out.txt 2>&1; }
one() { # label size density font tasks page rtl parts
  echo "=== $1"
  if [ "$2" = real ]; then adb shell wm size reset; adb shell wm density reset; else adb shell wm size $2; adb shell wm density $3; fi
  adb shell settings put system font_scale $4
  sleep 4
  adb shell pm clear $PKG >/dev/null; adb logcat -c || true
  instrument 1500 compare -e tasks $5 -e page $6 -e rtl $7 -e parts $8 -e label "api$API:$1"
  adb logcat -d -s MAPREF:I | sed 's/.*MAPREF *: //' | grep -v '^---' > /tmp/ref.txt
  grep -vE '^(SAME|  outcome)' /tmp/ref.txt | cut -c1-1500
  grep -E '^SAME' /tmp/ref.txt | cut -d'|' -f3 | tr '\n' ';' | sed 's/^/SAME LIST: /'; echo
  grep -E '^  outcome' /tmp/ref.txt | cut -c1-230
  grep -E '^OK' /tmp/out.txt || { echo "RUN FAILED $1"; grep -m6 -E 'Error|Exception|shortMsg|crash' /tmp/out.txt | cut -c1-400; adb logcat -d | grep -A12 'FATAL EXCEPTION' | head -30 | cut -c1-250; }
}
ALL=geometry,pixels,gestures,keyboard,reader
dump() { adb shell uiautomator dump /sdcard/d.xml >/dev/null 2>&1; adb shell cat /sdcard/d.xml | sed 's/>/>\n/g'; }
names() { dump | grep -oE 'text="Ref [0-9]{4}[^"]*"' | sort -u | head -40 | tr '\n' ' '; }
tapText() { # finds a node by text and taps its middle
  local b; b=$(dump | grep -E "(text|content-desc)=\"$1" | head -1 | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | tr '[],' '   ')
  set -- $b; [ $# -eq 4 ] && adb shell input tap $((($1+$3)/2)) $((($2+$4)/2)); }
if [ "$SET" = a ]; then
  one phone-tab-100 real - 1.0 100 false false $ALL
  one phone-page-100 real - 1.0 100 true false $ALL
  one phone-page-300 real - 1.0 300 true false $ALL
  one font2-page-100 real - 2.0 100 true false $ALL
fi
if [ "$SET" = b ]; then
  one small-360x640-tab-100 720x1280 320 1.0 100 false false $ALL
  one small-308x685-page-100 616x1370 320 1.0 100 true false $ALL
  one tablet-1280x800-page-100 2560x1600 320 1.0 100 true false $ALL
  one tablet-1280x800-tab-100 2560x1600 320 1.0 100 false false geometry,gestures,reader
  one rtl-page-100 real - 1.0 100 true true $ALL
  adb shell wm size reset; adb shell wm density reset; adb shell settings put system font_scale 1.0; sleep 4
  # A real process death, on each map.
  for map in main lazy; do
    adb shell pm clear $PKG >/dev/null
    adb shell settings put global dailybrief_map $map
    instrument 200 seedOnly -e tasks 100
    adb shell am force-stop $PKG; sleep 2
    adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $PKG/com.example.MainActivity >/dev/null; sleep 6
    tapText Plan; sleep 5
    [ -z "$(names)" ] && { tapText Gantt; sleep 4; }
    S=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1); W=${S%x*}; H=${S#*x}
    for i in 1 2 3; do adb shell input swipe $((W/8)) $((H*3/4)) $((W/8)) $((H/2)) 900; sleep 1; done
    before=$(names); p1=$(adb shell pidof $PKG | tr -d '\r')
    adb shell input keyevent 3; sleep 4
    adb shell am kill $PKG; sleep 2; mid=$(adb shell pidof $PKG | tr -d '\r')
    adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $PKG/com.example.MainActivity >/dev/null; sleep 7
    after=$(names); p2=$(adb shell pidof $PKG | tr -d '\r')
    echo "DEATH $map pid $p1 -> '$mid' -> $p2"; echo "  before: $before"; echo "  after:  $after"
    [ "$before" = "$after" ] && echo "DEATH $map SAME PLACE" || echo "DEATH $map MOVED"
  done
  adb shell settings delete global dailybrief_map
fi
if [ "$SET" = talkback ]; then
  adb shell pm list packages | grep -iE 'talkback|accessib|marvin'
  adb shell dumpsys accessibility | head -40 | cut -c1-300
  adb shell getprop ro.build.type
  adb root; adb shell getevent -pl | grep -E 'add device|name|ABS_MT' | head -40
fi
exit 0
