#!/bin/bash
# Totp is plain Java: compiled and run on its own (RFC 6238 test vectors).
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
OUT="$(mktemp -d)"
"$JAVA_BIN/javac" -nowarn -d "$OUT" ../src/me/hapke/inkside/Totp.java TotpTest.java
"$JAVA_BIN/java" -cp "$OUT" me.hapke.inkside.TotpTest "$@"
