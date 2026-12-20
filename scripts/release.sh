#!/bin/sh
# This public source build produces an unsigned release APK.
set -eu
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
node --test tests/*.test.mjs
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
apk=app/build/outputs/apk/release/app-release-unsigned.apk
"$ANDROID_HOME/build-tools/37.0.0/zipalign" -c -P 16 4 "$apk"
printf 'Unsigned APK at %s\n' "$apk"
