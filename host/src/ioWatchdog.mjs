/**
 * Exits the host when its file operations stop finishing.
 *
 * On 2026-11-26 the personal host's libuv thread pool wedged: hundreds of fs and DNS
 * requests queued, every worker idle, nothing ever completed. /health (no disk) still
 * answered, so ensure_bridge.sh saw a healthy host while every sync, file and library
 * request from both devices hung for two hours.
 *
 * Every {@code intervalMs} the workspace is stat'ed. If the stat from the tick before has
 * still not come back, that counts as a miss; {@code missLimit} misses in a row and the
 * process exits, and launchd (KeepAlive, or the ensure_bridge.sh interval) starts a fresh
 * one. A wedged pool doesn't recover by itself, and a host that can't touch its disk
 * can't answer a chat either. The exit is a SIGKILL: a normal exit waits for the wedged
 * pool and never finishes (see exitSurely.mjs).
 */
import fsp from "node:fs/promises";
import { hardExit } from "./exitSurely.mjs";

export function startIoWatchdog({
  dir,
  intervalMs = 15_000,
  missLimit = 3,
  log = console,
  // Not process.exit: it joins the wedged pool's workers and hangs forever (2026-11-29).
  exit = () => hardExit(),
} = {}) {
  const state = { stalled: false, misses: 0, lastOkAt: Date.now() };
  let pending = false;

  function tick() {
    if (pending) {
      state.misses++;
      state.stalled = true;
      log.warn(`[io-watchdog] file access stalled: no answer for ${state.misses * intervalMs / 1000} s`);
      if (state.misses >= missLimit) {
        log.error("[io-watchdog] file access is stuck; exiting so the host is restarted");
        exit(1);
      }
      return;
    }
    pending = true;
    fsp.stat(dir).catch(() => {}).finally(() => {
      pending = false;
      state.misses = 0;
      state.stalled = false;
      state.lastOkAt = Date.now();
    });
  }

  const timer = setInterval(tick, intervalMs);
  timer.unref();
  tick();
  return { state, tick, stop: () => clearInterval(timer) };
}
