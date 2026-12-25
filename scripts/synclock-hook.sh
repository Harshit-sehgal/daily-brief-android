#!/usr/bin/env bash
# Measurement branch only: the same fake Notion in whichever source tree is in place.
set -euo pipefail
api=apps/android/src/main/java/com/example/data/api
cp scripts/BenchNotion.kt $api/BenchNotion.kt
sed -i 's/^    OkHttpClient.Builder()$/    OkHttpClient.Builder().addInterceptor(BenchNotion)/' $api/NotionClient.kt
test "$(grep -c 'addInterceptor(BenchNotion)' $api/NotionClient.kt)" = 1
