#!/bin/bash
# Usage: run_sync_merge_test.sh [<base slice.json> <thinned copy.json>]  (made-up ink without them)
# Needs a build first (../build.sh): the merge code refers to a constant of the app's classes.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "stubs:$JSON_JAR:../build/classes:$PLATFORM" \
  stubs/android/util/Base64.java ../src/me/hapke/inkside/InkMerge.java ../src/me/hapke/inkside/SyncMerge.java \
  ../src/me/hapke/inkside/AppStateStore.java SyncMergeTest.java
"$JAVA_BIN/java" -Xmx2g -cp "$OUT:$JSON_JAR" me.hapke.inkside.SyncMergeTest "$@"
