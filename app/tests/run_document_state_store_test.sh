#!/bin/bash
# Usage: run_document_state_store_test.sh [base.json screen.json pulled.json pageWidth pageHeight pdfPages]
# Needs a build first (../build.sh): the merge code refers to a constant of the app's classes.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "stubs:$JSON_JAR:../build/classes:$PLATFORM" \
  stubs/android/util/Base64.java stubs/android/util/Log.java stubs/android/os/Looper.java stubs/android/os/Handler.java \
  ../src/me/hapke/inkside/ReadAhead.java \
  ../src/me/hapke/inkside/InkMerge.java ../src/me/hapke/inkside/SyncMerge.java \
  ../src/me/hapke/inkside/AppStateStore.java ../src/me/hapke/inkside/ChangedOnlyWriter.java \
  ../src/me/hapke/inkside/DocumentStateStore.java DocumentStateStoreTest.java
"$JAVA_BIN/java" -Xmx3g -cp "$OUT:$JSON_JAR" me.hapke.inkside.DocumentStateStoreTest "$@"
