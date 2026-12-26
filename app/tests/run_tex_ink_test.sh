#!/bin/bash
# Usage: run_tex_ink_test.sh [out.png]   (with a path, the samples are drawn into it)
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/HandFont.java ../src/me/hapke/inkside/TexInk.java TexInkTest.java
"$JAVA_BIN/java" -Djava.awt.headless=true -cp "$OUT" me.hapke.inkside.TexInkTest "$@"
