#!/usr/bin/env bash
# Builds with every cache and artifact on the external Data disk.
#   ./build.sh                 -> assembleDebug
#   ./build.sh assembleRelease -> any Gradle task(s)
set -euo pipefail
export MUX_BUILD_ROOT="${MUX_BUILD_ROOT:-/Volumes/Data/mux-shell-build}"
export GRADLE_USER_HOME="$MUX_BUILD_ROOT/gradle-home"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
mkdir -p "$GRADLE_USER_HOME"
cd "$(dirname "$0")"
./gradlew --project-cache-dir "$MUX_BUILD_ROOT/project-cache" \
  -Pkotlin.project.persistent.dir="$MUX_BUILD_ROOT/kotlin" "${@:-assembleDebug}"
echo "APK: $MUX_BUILD_ROOT/out/app/outputs/apk/"
