/**
 * process.exit that cannot hang.
 *
 * Node's exit joins the libuv thread-pool workers (uv__threadpool_cleanup). On 2026-11-29
 * the pool wedged (the same lost wakeup as 2026-11-26: requests queued, every worker idle);
 * the io watchdog saw it and called process.exit(1), and the exit itself blocked forever in
 * pthread_join. The dead host kept its port, so every restart died with EADDRINUSE and the
 * bridge was down for three hours.
 *
 * A detached `kill -9` is armed first (spawning doesn't touch the thread pool), then the
 * normal exit runs; if it hasn't finished within {@code graceMs}, the kill ends it.
 * {@link hardExit} skips the normal exit entirely, for when the pool is known to be wedged.
 */
import { spawn } from "node:child_process";

export function armKill(graceMs = 3000, pid = process.pid) {
  try {
    const secs = Math.max(1, Math.ceil(graceMs / 1000));
    const killer = spawn("/bin/sh", ["-c", `sleep ${secs}; kill -9 ${pid} 2>/dev/null`], {
      detached: true,
      stdio: "ignore",
    });
    killer.unref();
    return true;
  } catch {
    return false;
  }
}

export function exitSurely(code = 0, graceMs = 3000) {
  armKill(graceMs);
  process.exit(code);
}

/** The thread pool is wedged: a normal exit would hang, so don't try one. */
export function hardExit() {
  process.kill(process.pid, "SIGKILL");
}
