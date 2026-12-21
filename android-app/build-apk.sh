#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
export ANDROID_SDK_ROOT="/opt/homebrew/share/android-commandlinetools"
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH"

./gradlew clean testDebugUnitTest assembleDebug --no-daemon
rm -f ../OmniLive-android-v1.0.0.apk ../OmniLive-android-v1.0.1.apk
cp app/build/outputs/apk/debug/app-debug.apk ../OmniLive-android-v1.0.2.apk
cp app/build/outputs/apk/debug/app-debug.apk ../OmniLive-android-latest.apk
ls -lh ../OmniLive-android-v1.0.2.apk
echo "Clean APK built successfully: $(cd .. && pwd)/OmniLive-android-v1.0.2.apk"
