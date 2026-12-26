#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" -cp "stubs:$JSON_JAR" \
  stubs/android/util/Base64.java ../src/me/hapke/inkside/NeoPenTap.java NeoPenTapTest.java
"$JAVA_BIN/java" -cp "$OUT:$JSON_JAR" me.hapke.inkside.NeoPenTapTest "$@"
