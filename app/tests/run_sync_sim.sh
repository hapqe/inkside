#!/bin/bash
# Several devices running the app's real sync code against a real host over a bad network
# (sim/SyncSim.java). Needs a build first (../build.sh) and node with host/node_modules.
#
#   run_sync_sim.sh [seed]                 about a minute
#   SECONDS_BUSY=600 run_sync_sim.sh 5     a soak
#   CHAOS=none|light|heavy  DEVICES=3  SPEED=25  HOST_SRC=…/host/src  APP_SRC=…/app/src  SIM_LOG=1
set -euo pipefail
cd "$(dirname "$0")"
JAVA_BIN="/opt/homebrew/opt/openjdk@17/bin"
PLATFORM="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
JSON_JAR="$(find "$HOME/.gradle/caches" -name 'json-2*.jar' | head -1)"
SRC="${APP_SRC:-../src}/me/hapke/inkside"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
EXTRA=()
[ -f "$SRC/ChatSync.java" ] && EXTRA+=("$SRC/ChatSync.java")
"$JAVA_BIN/javac" -nowarn -Xlint:none -d "$OUT" -cp "sim/stubs:$JSON_JAR:../build/classes:$PLATFORM" \
  $(find sim/stubs -name '*.java') sim/ChaosProxy.java sim/SyncSim.java ${EXTRA[@]+"${EXTRA[@]}"} \
  "$SRC"/{RemoteSync,BridgeClient,LocalWorkspace,DocumentStateStore,SyncMerge,InkMerge,AppStateStore,ChangedOnlyWriter,ReadAhead,Pools}.java
"$JAVA_BIN/java" -Xmx1g -Dhost="${HOST_SRC:-$(cd ../../host/src && pwd)}" -Dseed="${1:-1}" \
  -Dseconds="${SECONDS_BUSY:-25}" -Ddevices="${DEVICES:-3}" -Dchaos="${CHAOS:-heavy}" -Dspeed="${SPEED:-25}" \
  -cp "$OUT:$JSON_JAR:../build/classes:$PLATFORM" me.hapke.inkside.SyncSim
