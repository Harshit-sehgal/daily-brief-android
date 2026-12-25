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
instrument() { timeout "$1" adb shell am instrument --user 0 -w -e class "com.example.MapReferenceBench#$2" "${@:3}" $PKG.test/androidx.test.runner.AndroidJUnitRunner > /tmp/out.txt 2>&1; }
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
    echo "DEATH $map pid $p1 -> '$mid' -> $p2"; echo "  before: $before"; echo "  after:  $after"; echo "  on screen: $(dump | grep -oE 'text="[^"]+"' | head -12 | tr '\n' ' ')"
    [ "$before" = "$after" ] && echo "DEATH $map SAME PLACE" || echo "DEATH $map MOVED"
  done
  adb shell settings delete global dailybrief_map
fi
if [ "$SET" = talkback ]; then
  TB=$(adb shell pm list packages | tr -d '\r' | grep -x 'package:com.google.android.marvin.talkback')
  if [ -z "$TB" ]; then echo "TALKBACK is not on this image"; exit 0; fi
  adb shell dumpsys package com.google.android.marvin.talkback | grep -m2 -E 'versionName|versionCode'
  adb root; sleep 3; adb wait-for-device
  DEV=$(adb shell getevent -pl | tr -d '\r' | awk '/add device/{d=$4} /virtio_input_multi_touch_1"/{print d}' | head -1)
  [ -z "$DEV" ] && DEV=$(adb shell getevent -pl | tr -d '\r' | awk '/add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')
  echo "TOUCH device $DEV"
  adb shell chmod 666 "$DEV"; adb shell setenforce 0
  python3 - "$DEV" <<'P'
import struct,sys,os
dev=sys.argv[1]
ev=lambda t,c,v: struct.pack('<qqHHi',0,0,t,c,v)
def down(x,y,i): return ev(3,0x2f,0)+ev(3,0x39,i)+ev(3,0x35,x)+ev(3,0x36,y)+ev(3,0x3a,500)+ev(3,0x30,60)+ev(0,0,0)
def move(x,y): return ev(3,0x2f,0)+ev(3,0x35,x)+ev(3,0x36,y)+ev(0,0,0)
def up(): return ev(3,0x2f,0)+ev(3,0x39,-1)+ev(0,0,0)
os.makedirs('/tmp/g',exist_ok=True)
def write(name,frames):
    sh=[]
    for k,(b,wait) in enumerate(frames):
        open(f'/tmp/g/{name}{k}.bin','wb').write(b); sh.append(f'cat /data/local/tmp/{name}{k}.bin > {dev}\nsleep {wait}')
    open(f'/tmp/g/{name}.sh','w').write('\n'.join(sh)+'\n')
y=16000
write('right',[(down(8000,y,71),0.01)]+[(move(8000+2500*k,y),0.01) for k in range(1,7)]+[(up(),0)])
write('left',[(down(24000,y,72),0.01)]+[(move(24000-2500*k,y),0.01) for k in range(1,7)]+[(up(),0)])
write('doubletap',[(down(16000,y,73),0.03),(up(),0.07),(down(16000,y,74),0.03),(up(),0)])
P
  adb push /tmp/g/. /data/local/tmp/ >/dev/null; adb shell chmod 666 '/data/local/tmp/*.bin' '/data/local/tmp/*.sh'
  adb unroot; sleep 3; adb wait-for-device; adb shell getenforce; adb shell ls -l "$DEV"
  adb shell pm clear $PKG >/dev/null
  adb shell pm grant com.google.android.marvin.talkback android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
  adb shell settings put secure enabled_accessibility_services com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService
  adb shell settings put secure accessibility_enabled 1
  sleep 12
  echo "TOP $(adb shell dumpsys activity activities | grep -m1 -i resumed | cut -c1-200)"
  adb shell dumpsys accessibility | grep -iE 'touchExploration|Bound services|Enabled services' | head -4 | cut -c1-250
  adb shell input keyevent 3; sleep 2
  for page in false true; do
    adb logcat -c || true; adb shell pm clear $PKG >/dev/null
    instrument 1500 talkBack -e tasks 100 -e page $page -e label "api$API:talkback-page-$page"
    adb logcat -d -s MAPREF:I | sed 's/.*MAPREF *: //' | grep -v '^---' | cut -c1-900
    grep -E '^OK' /tmp/out.txt || { echo "RUN FAILED"; grep -m6 -E 'Error|Exception|shortMsg' /tmp/out.txt | cut -c1-400; }
  done
fi
exit 0
