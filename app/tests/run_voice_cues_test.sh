#!/bin/bash
# Usage: run_voice_cues_test.sh
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/VoiceCues.java ../src/me/hapke/inkside/SpeechChunker.java \
  ../src/me/hapke/inkside/ProfessorScript.java VoiceCuesTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.VoiceCuesTest "$@"
