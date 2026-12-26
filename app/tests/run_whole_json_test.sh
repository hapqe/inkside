#!/bin/bash
# Checks RemoteSync's test for a whole JSON file (a pull cut short must never be written).
# Needs a build first (../build.sh).
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "../build/classes:$PLATFORM" \
  ../src/me/hapke/inkside/RemoteSync.java WholeJsonTest.java
"$JAVA_BIN/java" -cp "$OUT:../build/classes:$PLATFORM" me.hapke.inkside.WholeJsonTest
