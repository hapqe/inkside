/**
 * Claude login from a device: when Claude Code on this computer has lost its
 * login, the tablet or phone signs in to Claude in an in-app browser and this host restores the
 * login of the computer's Claude Code with it.
 *
 * The flow is Claude Code's own OAuth sign-in (PKCE, the "paste the code" variant):
 *   1. start(): the host makes a code verifier and gives the device the authorize URL.
 *   2. The device opens it in a WebView; after signing in, claude.ai sends the browser to
 *      MANUAL_REDIRECT_URL?code=…&state=…. The device catches that address and hands it back.
 *   3. finish(): the host trades the code for tokens (the verifier never left the host), then
 *      gives the refresh token to `claude auth login` (CLAUDE_CODE_OAUTH_REFRESH_TOKEN), so the
 *      CLI itself stores the login in the Keychain in its own format, with its own profile.
 *   4. `claude auth status` tells whether it worked and who is signed in.
 *
 * Nothing secret travels to the device: it only ever sees the authorize URL and the one-time code
 * it got from claude.ai itself. The tokens never leave this computer and are never logged.
 */
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFile, execFileSync } from "node:child_process";

/** Claude Code's OAuth client (the same ids the CLI uses; checked against CLI 2.1.346). */
export const CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e";
export const AUTHORIZE_URL = "https://claude.ai/oauth/authorize";
export const TOKEN_URL = "https://platform.claude.com/v1/oauth/token";
export const MANUAL_REDIRECT_URL = "https://platform.claude.com/oauth/code/callback";
/** What a `claude login` on this computer was granted (Keychain entry, 2026-12). */
export const SCOPES = [
  "user:profile",
  "user:inference",
  "user:sessions:claude_code",
  "user:mcp_servers",
  "user:file_upload",
];
/** An unfinished sign-in is forgotten after this long. */
const PENDING_MS = 30 * 60 * 1000;

const b64url = (buf) => Buffer.from(buf).toString("base64url");

/** The `claude` the bridge's runs use: the SDK's own binary, else one on PATH. */
export function findClaudeCli(hostDir) {
  const candidates = [
    process.env.INKSIDE_CLAUDE_CLI,
    hostDir && path.join(hostDir, "node_modules/@anthropic-ai/claude-agent-sdk-darwin-arm64/claude"),
    "/opt/homebrew/bin/claude",
    "/usr/local/bin/claude",
    path.join(os.homedir(), ".local/bin/claude"),
    path.join(os.homedir(), ".claude/local/claude"),
  ].filter(Boolean);
  for (const c of candidates) {
    try {
      fs.accessSync(c, fs.constants.X_OK);
      return c;
    } catch {
      /* next */
    }
  }
  try {
    return execFileSync("/bin/sh", ["-lc", "command -v claude"], { encoding: "utf8", timeout: 5000 }).trim() || null;
  } catch {
    return null;
  }
}

/**
 * Pull code and state out of what the device sends back: the callback address
 * (…/oauth/code/callback?code=…&state=…), or the "code#state" the callback page shows.
 */
export function parseCallback(input) {
  const s = String(input ?? "").trim();
  if (!s) return null;
  if (/^https?:\/\//i.test(s)) {
    let u;
    try {
      u = new URL(s);
    } catch {
      return null;
    }
    const code = u.searchParams.get("code");
    if (!code) return null;
    return { code, state: u.searchParams.get("state") || "", error: null };
  }
  const [code, state = ""] = s.split("#");
  return code ? { code: code.trim(), state: state.trim(), error: null } : null;
}

/**
 * @param {object} opts
 * @param {string} [opts.cli]       the claude binary
 * @param {string} [opts.configDir] CLAUDE_CONFIG_DIR for the CLI (tests); default: the CLI's own
 * @param {Function} [opts.fetch]   for tests
 * @param {Function} [opts.runCli]  (args, env) => Promise<{code, stdout, stderr}>, for tests
 */
export function createClaudeLogin(opts = {}) {
  const pending = new Map();
  const doFetch = opts.fetch || globalThis.fetch;
  let busy = false;
  let last = null; // { at, ok, message }

  function cliEnv(extra = {}) {
    const env = { ...process.env, ...extra };
    // A key in the environment would win over the login this sets up; none of the bridge's own
    // secrets belong in the CLI either.
    delete env.ANTHROPIC_API_KEY;
    delete env.ANTHROPIC_AUTH_TOKEN;
    delete env.CLAUDE_CODE_OAUTH_TOKEN;
    delete env.BRIDGE_TOKEN;
    delete env.CLAUDECODE;
    delete env.CLAUDE_CODE_ENTRYPOINT;
    if (opts.configDir) env.CLAUDE_CONFIG_DIR = opts.configDir;
    return env;
  }

  const runCli =
    opts.runCli ||
    ((args, extraEnv = {}, timeoutMs = 90_000) =>
      new Promise((resolve) => {
        const cli = opts.cli || findClaudeCli();
        if (!cli) return resolve({ code: 127, stdout: "", stderr: "claude CLI not found on this computer" });
        execFile(
          cli,
          args,
          { env: cliEnv(extraEnv), timeout: timeoutMs, maxBuffer: 1 << 20, cwd: os.homedir() },
          (err, stdout, stderr) =>
            resolve({
              code: err ? (typeof err.code === "number" ? err.code : 1) : 0,
              stdout: String(stdout || ""),
              stderr: String(stderr || (err && !stdout ? err.message : "") || ""),
            }),
        ).stdin?.end();
      }));

  let cliVersion = null;
  async function userAgent() {
    if (!cliVersion) {
      const r = await runCli(["--version"], {}, 15_000).catch(() => null);
      cliVersion = (r?.stdout.match(/\d+\.\d+\.\d+/) || ["2.1.0"])[0];
    }
    return `claude-cli/${cliVersion} (external, cli)`;
  }

  function sweep() {
    const now = Date.now();
    for (const [id, p] of pending) if (now - p.created > PENDING_MS) pending.delete(id);
  }

  /** What the computer's Claude Code says about its login (no secrets in it). */
  async function status() {
    const r = await runCli(["auth", "status"], {}, 20_000);
    let s = null;
    try {
      s = JSON.parse(r.stdout);
    } catch {
      /* older CLIs print text */
    }
    return {
      loggedIn: !!s?.loggedIn,
      authMethod: s?.authMethod || null,
      email: s?.email || null,
      subscriptionType: s?.subscriptionType || null,
      expiresAt: s?.loginExpiresAt || null,
      cliError: r.code !== 0 && !s ? (r.stderr || r.stdout).trim().slice(0, 300) : null,
      busy,
      last,
    };
  }

  /** A new sign-in: the address the device opens, and the id it finishes with. */
  function start({ email } = {}) {
    sweep();
    const verifier = b64url(crypto.randomBytes(32));
    const challenge = b64url(crypto.createHash("sha256").update(verifier).digest());
    const state = b64url(crypto.randomBytes(32));
    const id = b64url(crypto.randomBytes(12));
    pending.set(id, { verifier, state, created: Date.now() });
    const params = new URLSearchParams({
      code: "true",
      client_id: CLIENT_ID,
      response_type: "code",
      redirect_uri: MANUAL_REDIRECT_URL,
      scope: SCOPES.join(" "),
      code_challenge: challenge,
      code_challenge_method: "S256",
      state,
    });
    if (email && /^[^\s@]+@[^\s@]+$/.test(String(email))) params.set("login_hint", String(email));
    return { id, url: `${AUTHORIZE_URL}?${params}`, callbackPrefix: MANUAL_REDIRECT_URL };
  }

  /** Trade the code for tokens and hand the login to the computer's Claude Code. */
  async function finish(id, callback) {
    sweep();
    const p = pending.get(String(id || ""));
    if (!p) throw Object.assign(new Error("This sign-in has expired. Start it again."), { status: 410 });
    const got = parseCallback(callback);
    if (!got) throw Object.assign(new Error("No sign-in code came back from Claude."), { status: 400 });
    if (got.state && got.state !== p.state) {
      throw Object.assign(new Error("The sign-in answer does not belong to this sign-in. Start it again."), { status: 400 });
    }
    if (busy) throw Object.assign(new Error("A sign-in is already being finished."), { status: 409 });
    pending.delete(id); // a code is good for one try
    busy = true;
    try {
      const res = await doFetch(TOKEN_URL, {
        method: "POST",
        headers: { "Content-Type": "application/json", "User-Agent": await userAgent() },
        body: JSON.stringify({
          grant_type: "authorization_code",
          code: got.code,
          state: got.state || p.state,
          client_id: CLIENT_ID,
          redirect_uri: MANUAL_REDIRECT_URL,
          code_verifier: p.verifier,
        }),
        signal: AbortSignal.timeout(30_000),
      });
      const text = await res.text();
      let body = null;
      try {
        body = JSON.parse(text);
      } catch {
        /* not JSON */
      }
      if (!res.ok || !body?.refresh_token) {
        const why =
          body?.error_description || body?.error?.message || (typeof body?.error === "string" ? body.error : "") || `HTTP ${res.status}`;
        throw Object.assign(new Error(`Claude did not accept the sign-in: ${why}`), { status: 502 });
      }
      const scopes = String(body.scope || SCOPES.join(" "));
      // The CLI trades the refresh token itself and stores the login where it always does.
      const r = await runCli(["auth", "login"], {
        CLAUDE_CODE_OAUTH_REFRESH_TOKEN: body.refresh_token,
        CLAUDE_CODE_OAUTH_SCOPES: scopes,
      });
      if (r.code !== 0) {
        const why = (r.stderr || r.stdout).trim().split("\n").pop()?.slice(0, 300) || `exit ${r.code}`;
        throw Object.assign(new Error(`Claude Code could not store the login: ${why}`), { status: 500 });
      }
      const s = await status();
      if (!s.loggedIn) throw Object.assign(new Error("Claude Code still reports no login."), { status: 500 });
      last = { at: new Date().toISOString(), ok: true, message: `Signed in as ${s.email || "your account"}` };
      return { ...s, busy: false, last };
    } catch (e) {
      last = { at: new Date().toISOString(), ok: false, message: e?.message || String(e) };
      throw e;
    } finally {
      busy = false;
    }
  }

  return { start, finish, status, _pending: pending };
}
