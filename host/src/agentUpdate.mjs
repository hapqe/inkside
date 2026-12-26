/**
 * Keeps the agent's Claude Code current.
 *
 * The agent is the Claude Code that ships with @anthropic-ai/claude-agent-sdk (its native
 * binary is a platform package of the SDK). Now and then the host asks the npm registry for
 * the newest release of the SDK in the range package.json allows (same minor: 0.3.x, so an
 * update never brings a breaking API), installs it, checks that it loads and that its
 * Claude Code starts, and otherwise puts the old one back. A host only uses what it loaded
 * at start, so it then restarts itself as soon as nothing is running: no reply, script or
 * request is cut off. Hosts sharing this folder notice the new version on disk and restart
 * too.
 *
 * INKSIDE_AUTO_UPDATE=0 turns it off.
 */

import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { promisify } from "node:util";

const execFileP = promisify(execFile);
const PKG = "@anthropic-ai/claude-agent-sdk";
const CHECK_EVERY_MS = 6 * 60 * 60 * 1000;
const DISK_EVERY_MS = 10 * 60 * 1000;
const IDLE_POLL_MS = 30 * 1000;
/** Nothing may have run for this long before the host restarts for an update. */
const IDLE_FOR_MS = 60 * 1000;
const LOCK_STALE_MS = 15 * 60 * 1000;

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch {
    return null;
  }
}

/** [major, minor, patch] of a plain release, or null for anything else (pre-releases). */
export function parseVersion(v) {
  const m = /^(\d+)\.(\d+)\.(\d+)$/.exec(String(v || "").trim());
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
}

export function compareVersions(a, b) {
  const x = parseVersion(a);
  const y = parseVersion(b);
  if (!x || !y) return 0;
  for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] - y[i];
  return 0;
}

/**
 * The newest release in {@code versions} that {@code current} may move to: same major,
 * and for 0.x the same minor (what a caret range allows). Null when none is newer.
 */
export function pickUpdate(current, versions) {
  const cur = parseVersion(current);
  if (!cur) return null;
  let best = null;
  for (const v of versions) {
    const p = parseVersion(v);
    if (!p || p[0] !== cur[0]) continue;
    if (cur[0] === 0 && p[1] !== cur[1]) continue;
    if (compareVersions(v, current) <= 0) continue;
    if (!best || compareVersions(v, best) > 0) best = v;
  }
  return best;
}

export function createAgentUpdater({ hostDir, isIdle, restart, log = console.log, enabled = true }) {
  const modulesDir = path.join(hostDir, "node_modules");
  const installedVersion = () => readJson(path.join(modulesDir, PKG, "package.json"))?.version || null;
  const loadedVersion = installedVersion();
  const lockFile = path.join(hostDir, ".agent-update.lock");
  let restartPending = false;
  let idleSince = 0;
  let checking = false;
  let lastError = null;
  let lastChecked = 0;
  let latestSeen = null;
  const timers = [];

  function binaryPath() {
    const plat = `${PKG}-${process.platform}-${process.arch}`;
    const dir = path.join(modulesDir, plat);
    for (const name of ["claude", "claude.exe"]) {
      const p = path.join(dir, name);
      if (fs.existsSync(p)) return p;
    }
    return null;
  }

  /** Claude Code version of the installed binary, e.g. "2.1.302"; null when it will not start. */
  async function claudeCodeVersion() {
    const bin = binaryPath();
    if (!bin) return null;
    try {
      const { stdout } = await execFileP(bin, ["--version"], { timeout: 30_000 });
      return (/(\d+\.\d+\.\d+)/.exec(stdout) || [])[1] || null;
    } catch {
      return null;
    }
  }

  async function registryVersions() {
    const res = await fetch(`https://registry.npmjs.org/${PKG}`, {
      headers: { Accept: "application/vnd.npm.install-v1+json" },
      signal: AbortSignal.timeout(20_000),
    });
    if (!res.ok) throw new Error(`registry answered ${res.status}`);
    const doc = await res.json();
    return Object.keys(doc.versions || {});
  }

  function takeLock() {
    try {
      const st = fs.statSync(lockFile);
      if (Date.now() - st.mtimeMs < LOCK_STALE_MS) return false;
      fs.rmSync(lockFile, { force: true });
    } catch {
      // No lock yet.
    }
    try {
      fs.writeFileSync(lockFile, String(process.pid), { flag: "wx" });
      return true;
    } catch {
      return false;
    }
  }

  async function npmInstall(version) {
    const npm = process.platform === "win32" ? "npm.cmd" : "npm";
    await execFileP(npm, ["install", `${PKG}@^${version}`, "--no-audit", "--no-fund"], {
      cwd: hostDir,
      timeout: 5 * 60_000,
      env: process.env,
    });
  }

  /** The SDK loads and its Claude Code starts: in a fresh process, not this one. */
  async function verifyInstall() {
    try {
      await execFileP(process.execPath, ["-e", `import(${JSON.stringify(PKG)}).then(m => { if (typeof m.query !== "function") process.exit(2); })`], {
        cwd: hostDir,
        timeout: 60_000,
      });
    } catch {
      return false;
    }
    return (await claudeCodeVersion()) != null;
  }

  async function check() {
    if (checking || restartPending) return;
    checking = true;
    try {
      const onDisk = installedVersion();
      if (onDisk && loadedVersion && onDisk !== loadedVersion) {
        // Another host sharing this folder updated it.
        log(`[agent-update] ${PKG} ${onDisk} is installed; restarting when idle (running ${loadedVersion})`);
        restartPending = true;
        return;
      }
      if (!loadedVersion) return;
      const target = pickUpdate(loadedVersion, await registryVersions());
      lastChecked = Date.now();
      latestSeen = target || loadedVersion;
      if (!target) return;
      if (!takeLock()) return;
      try {
        log(`[agent-update] updating ${PKG} ${loadedVersion} → ${target}`);
        try {
          await npmInstall(target);
        } catch (e) {
          throw new Error(`npm install failed: ${String(e.stderr || e.message || e).slice(0, 300)}`);
        }
        if (!(await verifyInstall())) {
          log(`[agent-update] ${target} did not start; going back to ${loadedVersion}`);
          try {
            await npmInstall(loadedVersion);
          } catch (e) {
            log(`[agent-update] could not go back to ${loadedVersion}: ${e.message || e}`);
          }
          throw new Error(`${target} did not start`);
        }
        log(`[agent-update] ${PKG} ${target} (Claude Code ${await claudeCodeVersion()}) installed; restarting when idle`);
        restartPending = true;
      } finally {
        fs.rmSync(lockFile, { force: true });
      }
      lastError = null;
    } catch (e) {
      lastError = String(e.message || e);
      log(`[agent-update] ${lastError}`);
    } finally {
      checking = false;
    }
  }

  function idleTick() {
    if (!restartPending) return;
    if (!isIdle()) {
      idleSince = 0;
      return;
    }
    if (!idleSince) idleSince = Date.now();
    if (Date.now() - idleSince < IDLE_FOR_MS) return;
    restartPending = false;
    restart(`Claude Code update (${PKG} ${installedVersion()})`);
  }

  function start() {
    if (!enabled) return;
    const first = setTimeout(() => void check(), 60_000);
    first.unref();
    timers.push(first);
    for (const [fn, ms] of [[check, CHECK_EVERY_MS], [() => {
      const onDisk = installedVersion();
      if (onDisk && loadedVersion && onDisk !== loadedVersion && !restartPending) void check();
    }, DISK_EVERY_MS], [idleTick, IDLE_POLL_MS]]) {
      const t = setInterval(() => void fn(), ms);
      t.unref();
      timers.push(t);
    }
  }

  return {
    start,
    check,
    claudeCodeVersion,
    state: () => ({
      enabled,
      sdkVersion: loadedVersion,
      installed: installedVersion(),
      latest: latestSeen,
      lastChecked: lastChecked || null,
      restartPending,
      error: lastError,
    }),
  };
}
