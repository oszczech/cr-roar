#!/usr/bin/env bash
# Build (and by default install + launch) CR-ROAR through Gradle.
#   ./build.sh                      debug build + install + launch
#   ./build.sh --no-install         build only
#   VARIANT=Release ./build.sh      release build (requires release signing config)
# ADB_SERIAL selects the phone (e.g. 192.168.1.50:5555); without it adb uses the only device.
# ANDROID_SDK (or ANDROID_HOME) points at the SDK; falls back to android/local.properties or ../../android-sdk.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
LOCAL_SDK=""
if [ -f "$HERE/../local.properties" ]; then
    LOCAL_SDK="$(sed -n 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "$HERE/../local.properties" | head -n 1 | tr -d '\r' | sed 's/\\:/:/g; s/\\\\/\\/g')"
fi
SDK="${ANDROID_SDK:-${ANDROID_HOME:-${LOCAL_SDK:-$HERE/../../android-sdk}}}"
if [ -d "$SDK" ]; then
    SDK="$(cd "$SDK" && pwd)"
    export ANDROID_HOME="$SDK"
    [ -d "$SDK/jdk17" ] && export JAVA_HOME="$SDK/jdk17"
fi
VARIANT="${VARIANT:-Debug}"
if [ -n "$SDK" ] && [ -x "$SDK/platform-tools/adb" ]; then
    ADB="$SDK/platform-tools/adb"
else
    ADB="$(command -v adb || echo adb)"
fi

cd "$HERE/.."
if [ "${1:-}" = "--no-install" ]; then
    ./gradlew ":CRROAR:assemble$VARIANT"
else
    [ -n "${ADB_SERIAL:-}" ] && export ANDROID_SERIAL="$ADB_SERIAL"
    ./gradlew ":CRROAR:install$VARIANT"
    "$ADB" ${ADB_SERIAL:+-s "$ADB_SERIAL"} shell am start -n com.crroar.bridge/.MainActivity >/dev/null
fi
TYPE="$(echo "$VARIANT" | tr 'A-Z' 'a-z')"
ls "$HERE/build/outputs/apk/$TYPE/"*.apk
