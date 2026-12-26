#!/bin/bash
# Needs a build first (../build.sh): LocalWorkspace refers to the app's classes.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
CLASSES="${INKSIDE_CLASSES:-../build/classes}"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "stubs:$CLASSES:$PLATFORM" \
  stubs/android/os/Handler.java stubs/android/os/Looper.java stubs/android/util/Log.java \
  ../src/me/hapke/inkside/LocalWorkspace.java SharedFilesTest.java
"$JAVA_BIN/java" -cp "$OUT:$CLASSES:$PLATFORM" me.hapke.inkside.SharedFilesTest
