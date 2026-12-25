#!/usr/bin/env bash
# Measurement branch only: runs each row behaviour test alone, so one crash does not hide the rest.
set -uo pipefail
pkg=com.aistudio.dailybrief.jxhvqy
mkdir -p rows-out
adb install -r -t "$(find apps/android/build/outputs/apk/debug -name '*.apk' | head -1)"
adb install -r -t "$(find apps/android/build/outputs/apk/androidTest -name '*.apk' | head -1)"
adb root; sleep 3; adb wait-for-device
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
bad=0
one() {
  adb shell am instrument -w -e class "com.example.ScheduleMapRowsInstrumentedTest#$1" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > /tmp/out.txt 2>&1 &
  local run=$! waited=0
  while kill -0 $run 2>/dev/null; do
    sleep 2; waited=$((waited + 2))
    if [ $waited -ge 100 ]; then
      echo "ROWS HUNG $1"
      adb exec-out screencap -p > "rows-out/hung_$1.png"
      adb shell 'rm -f /data/anr/*; kill -3 $(pidof '"$pkg"')'; sleep 5
      adb shell 'cat /data/anr/*' > "rows-out/hung_$1.txt"
      grep -A45 -E '^"main"|Instr:' "rows-out/hung_$1.txt" | head -130
      adb shell am force-stop $pkg; adb shell settings put system font_scale 1.0; adb shell wm size reset; adb shell wm density reset
      break
    fi
  done
  wait $run
  if grep -q '^OK' /tmp/out.txt; then echo "ROWS PASS $1 $(grep '^OK' /tmp/out.txt)"
  else echo "ROWS FAIL $1"; grep -vE '^\s+at (java|android|kotlin|org)' /tmp/out.txt | head -c 2500; bad=1; fi
}
for t in $(grep -A3 '@Test' apps/android/src/androidTest/java/com/example/ScheduleMapRowsInstrumentedTest.kt | grep -o 'fun [a-zA-Z]*' | cut -d' ' -f2); do one $t; done
for i in 1 2 3 4; do one linksMeetTheirBarsAtAnyFontSizeAndAnyDepth; done
for i in 1 2; do one rotatingKeepsThePlaceInThePlanAndTheMoveInProgress; one aScreenReaderFindsOneListReadInOrderToTheLastTask; done
adb pull /sdcard/Android/data/$pkg/files rows-out/ || true
exit $bad
