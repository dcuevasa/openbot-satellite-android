#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

if [ ! -f "$REPO_ROOT/gradlew" ]; then
  if [ -f "/home/cuevas/workspace/openbot/apps/mobile/android/gradlew" ]; then
    mkdir -p "$REPO_ROOT/gradle"
    cp -a /home/cuevas/workspace/openbot/apps/mobile/android/gradlew "$REPO_ROOT/"
    cp -a /home/cuevas/workspace/openbot/apps/mobile/android/gradlew.bat "$REPO_ROOT/" 2>/dev/null || true
    cp -a /home/cuevas/workspace/openbot/apps/mobile/android/gradle/wrapper "$REPO_ROOT/gradle/"
    chmod +x "$REPO_ROOT/gradlew"
  else
    echo "ERROR: gradlew missing and cached wrapper not found." >&2
    exit 1
  fi
fi

export JAVA_HOME="/home/cuevas/.local/share/jdks/jdk17"
export ANDROID_HOME="/home/cuevas/Android/Sdk"
export PATH="$JAVA_HOME/bin:$PATH"

if [ ! -f "$REPO_ROOT/local.properties" ]; then
  echo "sdk.dir=$ANDROID_HOME" > "$REPO_ROOT/local.properties"
fi

./gradlew test assembleDebug --no-daemon -Porg.gradle.java.installations.paths="$JAVA_HOME"

APK_PATH="$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$APK_PATH" ]; then
  echo "=== APK BADGING ==="
  BADGING="$("$ANDROID_HOME/build-tools/37.0.0/aapt2" dump badging "$APK_PATH")"
  echo "$BADGING" | grep -E "^package:|^(minSdkVersion|sdkVersion):|^targetSdkVersion:|^application-label:" || true
  if ! echo "$BADGING" | grep -qE "^(minSdkVersion|sdkVersion):'29'$"; then
    echo "ERROR: Expected minSdkVersion:'29' (or sdkVersion:'29') in APK badging!" >&2
    exit 1
  fi
  echo "Verified APK minSdkVersion: 29"
  ls -lh "$APK_PATH"
fi
