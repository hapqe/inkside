#!/bin/bash
# AppendCommand is plain Java: compiled and run on its own.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/AppendCommand.java AppendCommandTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.AppendCommandTest "$@"
