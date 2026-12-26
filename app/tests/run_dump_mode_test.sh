#!/bin/bash
# Needs a build first (../build.sh): DumpMode writes through LocalWorkspace. BUILD_CLASSES
# overrides where the compiled app classes are (a scratch build elsewhere).
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
CLASSES="${BUILD_CLASSES:-../build/classes}"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "$CLASSES:$PLATFORM" \
  ../src/me/hapke/inkside/QuickNotes.java ../src/me/hapke/inkside/DumpMode.java DumpModeTest.java
"$JAVA_BIN/java" -cp "$OUT:$CLASSES:$PLATFORM" me.hapke.inkside.DumpModeTest "$@"
