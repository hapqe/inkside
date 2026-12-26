#!/bin/bash
# CountCommand is plain Java: compiled and run on its own.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/CountCommand.java CountCommandTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.CountCommandTest "$@"
