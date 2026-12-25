#!/usr/bin/env bash
# Measurement only: drives ApplyPlanBench on a booted emulator.
set -uo pipefail
PKG=com.aistudio.dailybrief.jxhvqy
adb install -r -t apps/android/build/outputs/apk/debug/app-debug.apk
adb install -r -t apps/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -G 8M || true
adb logcat -c || true
timeout 1500 adb shell am instrument -w -e class com.example.ApplyPlanBench,com.example.PlanApplyProposalsInstrumentedTest $PKG.test/androidx.test.runner.AndroidJUnitRunner | tail -40
adb logcat -d -s DBENCH:I | grep RESULT | sed 's/.*DBENCH *: /DBENCH /'
