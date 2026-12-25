#!/usr/bin/env bash
# Measurement branch only: does the map keep working after the font scale changes?
set -uo pipefail
pkg=com.aistudio.dailybrief.jxhvqy
v=${VARIANT:-?}
adb install -r -t "$(find apps/android/build/outputs/apk/debug -name '*.apk' | head -1)"
adb install -r -t "$(find apps/android/build/outputs/apk/androidTest -name '*.apk' | head -1)"
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
one() { # mode page scale direct
  adb logcat -c
  adb shell settings put system font_scale 1.0
  timeout 90 adb shell am instrument -w -e class "com.example.FontScaleLoopBench#$1" \
    -e page "$2" -e scale "$3" -e direct "$4" -e label "FS[$v,$1,page=$2,scale=$3,direct=$4]" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/out.txt 2>&1
  adb logcat -d -s FSLOOP:I | grep -o 'FS\[.*'
  grep -m3 -E 'Error|Exception' /tmp/out.txt | cut -c1-300
  adb shell am force-stop $pkg
}
for i in 1 2 3; do
  one bare true 2.0 false
  one ruled true 2.0 false
done
one bare true 1.3 false
one ruled true 2.0 true
one ruled true 1.3 false
one bare false 2.0 false
one ruled false 2.0 false
exit 0
