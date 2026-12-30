#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK_DIR" ]; then
  if [ -d "$HOME/Android/Sdk" ]; then
    SDK_DIR="$HOME/Android/Sdk"
  elif [ -d "$HOME/Library/Android/sdk" ]; then
    SDK_DIR="$HOME/Library/Android/sdk"
  fi
fi

if [ -n "$SDK_DIR" ] && [ ! -f "$REPO_ROOT/local.properties" ]; then
  printf 'sdk.dir=%s\n' "$SDK_DIR" > "$REPO_ROOT/local.properties"
fi

GRADLE_ARGS=(test assembleDebug --no-daemon)
if [ -n "${JAVA_HOME:-}" ]; then
  GRADLE_ARGS+=("-Porg.gradle.java.installations.paths=$JAVA_HOME")
fi

./gradlew "${GRADLE_ARGS[@]}"

APK_PATH="$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$APK_PATH" ]; then
  echo "ERROR: Expected debug APK not found at $APK_PATH" >&2
  exit 1
fi

AAPT2_BIN=""
if command -v aapt2 >/dev/null 2>&1; then
  AAPT2_BIN="$(command -v aapt2)"
elif [ -n "$SDK_DIR" ] && [ -d "$SDK_DIR/build-tools" ]; then
  AAPT2_BIN="$(find "$SDK_DIR/build-tools" -name aapt2 -type f 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [ -n "$AAPT2_BIN" ]; then
  echo "=== APK BADGING ==="
  BADGING="$("$AAPT2_BIN" dump badging "$APK_PATH")"
  echo "$BADGING" | grep -E "^package:|^(minSdkVersion|sdkVersion):|^targetSdkVersion:|^application-label:" || true
  if ! echo "$BADGING" | grep -qE "^(minSdkVersion|sdkVersion):'29'$"; then
    echo "ERROR: Expected minSdkVersion:'29' in APK badging!" >&2
    exit 1
  fi
  echo "Verified APK minSdkVersion: 29"
else
  echo "WARN: aapt2 not found on PATH or under ANDROID_HOME/build-tools; skipping badging check." >&2
fi

ls -lh "$APK_PATH"
