#!/bin/bash
# Needs no build. Arguments blank=<file> / content=<file> also check real PDFs.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/BlankPdf.java BlankPdfTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.BlankPdfTest "$@"
