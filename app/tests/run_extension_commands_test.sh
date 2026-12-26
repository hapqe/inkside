#!/bin/bash
# Needs a build first (../build.sh): ExtensionCommands refers to the app's classes.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
CLASSES="${INKSIDE_CLASSES:-../build/classes}"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "$JSON_JAR:$CLASSES:$PLATFORM" \
  ../src/me/hapke/inkside/ExtensionCommands.java ExtensionCommandsTest.java
"$JAVA_BIN/java" -cp "$OUT:$JSON_JAR:$CLASSES" me.hapke.inkside.ExtensionCommandsTest
