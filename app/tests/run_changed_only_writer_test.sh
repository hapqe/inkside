#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
"$JAVA_BIN/javac" -nowarn -d "$OUT" "${APP_SRC:-../src}/me/hapke/inkside/ChangedOnlyWriter.java" ChangedOnlyWriterTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.ChangedOnlyWriterTest
