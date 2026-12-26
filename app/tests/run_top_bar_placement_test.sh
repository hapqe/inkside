#!/bin/bash
# Usage: run_top_bar_placement_test.sh
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/TopBarPlacement.java TopBarPlacementTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.TopBarPlacementTest "$@"
