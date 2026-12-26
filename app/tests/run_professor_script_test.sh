#!/bin/bash
# Usage: run_professor_script_test.sh
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
S=../src/me/hapke/inkside
"$JAVA_BIN/javac" -nowarn -d "$OUT" $S/ProfessorScript.java $S/ProfessorCommand.java $S/ProfessorPen.java \
    $S/TexInk.java $S/HandFont.java $S/InkThinning.java ProfessorScriptTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.ProfessorScriptTest "$@"
