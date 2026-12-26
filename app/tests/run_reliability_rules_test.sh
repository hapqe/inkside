#!/bin/bash
# The rules that keep sync calm and safe on a bad network. Needs a build first (../build.sh).
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
"$JAVA_BIN/javac" -nowarn -Xlint:none -d "$OUT" -cp "$JSON_JAR:../build/classes:$PLATFORM" \
  ../src/me/hapke/inkside/{RemoteSync,BridgeClient,ChatSync}.java ReliabilityRulesTest.java
"$JAVA_BIN/java" -cp "$OUT:$JSON_JAR:../build/classes:$PLATFORM" me.hapke.inkside.ReliabilityRulesTest
