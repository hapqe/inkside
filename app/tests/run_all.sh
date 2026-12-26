#!/bin/bash
# Every app test, four at a time. Needs a build first (../build.sh).
#   run_all.sh           the tests and a short sync simulation (about a minute)
#   SOAK=600 run_all.sh  also a simulation of that many seconds
set -uo pipefail
cd "$(dirname "$0")"
LOGS="$(mktemp -d)"
one() {
  local name="$1"; shift
  if "$@" > "$LOGS/$name.log" 2>&1; then echo "ok    $name"; else echo "FAIL  $name  ($LOGS/$name.log)"; fi
}
{
  for t in run_*_test.sh; do
    while [ "$(jobs -rp | wc -l)" -ge 4 ]; do sleep 0.2; done
    one "$t" "./$t" &
  done
  one chat_math_test.mjs node chat_math_test.mjs &
  wait
  # On its own: it measures time, and a busy computer would make it wait.
  one run_sync_sim.sh env SECONDS_BUSY=15 ./run_sync_sim.sh
  [ -n "${SOAK:-}" ] && one soak env SECONDS_BUSY="$SOAK" ./run_sync_sim.sh "$RANDOM"
} | tee "$LOGS/summary"
if grep -q '^FAIL' "$LOGS/summary"; then
  grep -h '^ *FAIL' "$LOGS"/*.log
  exit 1
fi
echo "all passed"
