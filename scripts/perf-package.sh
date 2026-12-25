#!/usr/bin/env bash
# Measurement branch only: turns the debug APKs into a non-debuggable pair signed with one key.
set -euo pipefail
tools="$ANDROID_HOME/build-tools/36.0.0"
out=build/perf-apks
mkdir -p "$out"
app=$(find apps/android/build/outputs/apk/debug -name '*.apk' | head -1)
test=$(find apps/android/build/outputs/apk/androidTest -name '*.apk' | head -1)
keytool -genkeypair -keystore "$out/../perf.jks" -storepass perflab -keypass perflab -alias perf \
  -keyalg RSA -keysize 2048 -validity 30 -dname CN=perf
python3 -I scripts/perf-nondebuggable.py "$app" "$out/../stripped.apk"
"$tools/zipalign" -P 16 -f 4 "$out/../stripped.apk" "$out/app.apk"
cp "$test" "$out/app-androidTest.apk"
for apk in "$out"/*.apk; do
  "$tools/apksigner" sign --ks "$out/../perf.jks" --ks-pass pass:perflab --key-pass pass:perflab "$apk"
done
if "$tools/aapt2" dump badging "$out/app.apk" | grep -q application-debuggable; then
  echo "still debuggable"; exit 1
fi
