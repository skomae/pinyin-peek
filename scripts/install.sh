#!/usr/bin/env bash
# Builds, installs over the existing app, and makes sure the models are ready.
# Usage: scripts/install.sh [adb-serial]   (serial needed if several devices are attached)
set -euo pipefail
cd "$(dirname "$0")/.."

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
# Gradle 8.14 doesn't run on the newest JDKs.
JDK21=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
if [ -d "$JDK21" ]; then export JAVA_HOME="$JDK21"; fi

adb=(adb)
if [ $# -gt 0 ]; then adb=(adb -s "$1"); fi

./gradlew assembleDebug
since=$("${adb[@]}" shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')
"${adb[@]}" install -r app/build/outputs/apk/debug/app-debug.apk

wait_ready() {
    for _ in $(seq "$1"); do
        if "${adb[@]}" logcat -d -T "$since" -s PinyinPeek:D | grep -m1 "models: ready"; then return 0; fi
        sleep 1
    done
    return 1
}

# The app prepares itself when Android tells it that it was updated.
if wait_ready 20; then exit 0; fi
echo "No update broadcast (first install, or the phone blocked it); opening the app to prepare models."
"${adb[@]}" shell am start -n com.pinyinpeek/.MainActivity >/dev/null
wait_ready 180 || { echo "Models are NOT ready; check the phone's connection." >&2; exit 1; }
