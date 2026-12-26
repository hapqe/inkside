/**
 * Claude login from a device (src/claudeLogin.mjs) without signing anyone in: Claude's token
 * endpoint and the CLI are faked, then (unless --no-cli) the real CLI is given a refresh token
 * that cannot work, in a throwaway CLAUDE_CONFIG_DIR, to show it trades it without a browser
 * and the computer's real login is left alone.
 *
 *   node scripts/test_claude_login.mjs [--no-cli]
 */
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  createClaudeLogin,
  parseCallback,
  findClaudeCli,
  CLIENT_ID,
  MANUAL_REDIRECT_URL,
} from "../src/claudeLogin.mjs";

let failed = 0;
function check(name, ok, detail = "") {
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${!ok && detail ? ` — ${detail}` : ""}`);
  if (!ok) failed++;
}
async function rejects(p) {
  try {
    await p;
    return null;
  } catch (e) {
    return e;
  }
}

// parseCallback
{
  const a = parseCallback(`${MANUAL_REDIRECT_URL}?code=abc&state=xyz`);
  check("callback URL parsed", a?.code === "abc" && a?.state === "xyz");
  const b = parseCallback("abc#xyz");
  check("pasted code#state parsed", b?.code === "abc" && b?.state === "xyz");
  check("no code → null", parseCallback(`${MANUAL_REDIRECT_URL}?error=access_denied`) === null);
  check("empty → null", parseCallback("") === null);
}

// start → authorize URL
const calls = [];
let tokenReply = { status: 200, body: { access_token: "AT", refresh_token: "RT-1", scope: "user:profile user:inference" } };
let loggedIn = false;
const fakeFetch = async (url, init) => {
  calls.push({ url, body: JSON.parse(init.body), ua: init.headers["User-Agent"] });
  return new Response(JSON.stringify(tokenReply.body), { status: tokenReply.status });
};
const cliCalls = [];
const fakeCli = async (args, env = {}) => {
  cliCalls.push({ args, env });
  if (args[0] === "--version") return { code: 0, stdout: "2.1.346 (Claude Code)\n", stderr: "" };
  if (args.join(" ") === "auth status") {
    return { code: 0, stdout: JSON.stringify({ loggedIn, authMethod: "claude.ai", email: "a@b.c", subscriptionType: "pro" }), stderr: "" };
  }
  if (args.join(" ") === "auth login") {
    if (env.CLAUDE_CODE_OAUTH_REFRESH_TOKEN === "RT-1" && env.CLAUDE_CODE_OAUTH_SCOPES) {
      loggedIn = true;
      return { code: 0, stdout: "Login successful.\n", stderr: "" };
    }
    return { code: 1, stdout: "", stderr: "Couldn't log in: Request failed with status code 400\n" };
  }
  return { code: 2, stdout: "", stderr: "unexpected" };
};
const login = createClaudeLogin({ fetch: fakeFetch, runCli: fakeCli });

{
  const { id, url } = login.start({ email: "a@b.c" });
  const u = new URL(url);
  const pend = login._pending.get(id);
  check("authorize URL carries the CLI's client", u.searchParams.get("client_id") === CLIENT_ID);
  check("redirect is the manual callback", u.searchParams.get("redirect_uri") === MANUAL_REDIRECT_URL);
  const challenge = crypto.createHash("sha256").update(pend.verifier).digest("base64url");
  check("PKCE S256 challenge matches the kept verifier", u.searchParams.get("code_challenge") === challenge && u.searchParams.get("code_challenge_method") === "S256");
  check("verifier is not in the URL", !url.includes(pend.verifier));
  check("login_hint passed", u.searchParams.get("login_hint") === "a@b.c");

  // A foreign state is refused and the code is not spent.
  const e1 = await rejects(login.finish(id, `${MANUAL_REDIRECT_URL}?code=C&state=other`));
  check("foreign state refused", e1 && /does not belong/.test(e1.message) && calls.length === 0);

  const s = await login.finish(id, `${MANUAL_REDIRECT_URL}?code=C&state=${u.searchParams.get("state")}`);
  const tok = calls[0];
  check("token request: authorization_code + verifier", tok?.body.grant_type === "authorization_code" && tok.body.code === "C" && tok.body.code_verifier === pend.verifier);
  check("token request looks like the CLI", /^claude-cli\/2\.1\.346/.test(tok?.ua || ""));
  const lg = cliCalls.find((c) => c.args.join(" ") === "auth login");
  check("CLI got the refresh token + scopes", lg?.env.CLAUDE_CODE_OAUTH_REFRESH_TOKEN === "RT-1" && lg.env.CLAUDE_CODE_OAUTH_SCOPES === "user:profile user:inference");
  check("finish reports the login", s.loggedIn && s.email === "a@b.c" && s.last?.ok);
  check("tokens not in the reply", !JSON.stringify(s).includes("RT-1") && !JSON.stringify(s).includes("AT\""));

  const e2 = await rejects(login.finish(id, `${MANUAL_REDIRECT_URL}?code=C&state=x`));
  check("a sign-in finishes once", e2?.status === 410);
}

{
  tokenReply = { status: 400, body: { error: "invalid_grant", error_description: "Invalid 'code' in request." } };
  const { id, url } = login.start();
  const st = new URL(url).searchParams.get("state");
  const e = await rejects(login.finish(id, `code9#${st}`));
  check("rejected code → clear error", e?.status === 502 && /Invalid 'code'/.test(e.message));
  const s = await login.status();
  check("status remembers the failure", s.last && s.last.ok === false);
}

// Real CLI, throwaway config dir: refresh token is traded without a browser, and fails cleanly.
if (!process.argv.includes("--no-cli")) {
  const hostDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
  const cli = findClaudeCli(hostDir);
  if (!cli) {
    check("claude CLI found", false);
  } else {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "claude-login-test-"));
    const real = createClaudeLogin({
      cli,
      configDir: dir,
      fetch: async () => new Response(JSON.stringify({ access_token: "x", refresh_token: "not-a-real-token", scope: "user:profile user:inference" }), { status: 200 }),
    });
    const { id, url } = real.start();
    const st = new URL(url).searchParams.get("state");
    const t0 = Date.now();
    const e = await rejects(real.finish(id, `c#${st}`));
    check("real CLI: bad refresh token fails quickly, no browser", e && /could not store the login/.test(e.message) && Date.now() - t0 < 60_000, e?.message);
    const s = await real.status();
    check("real CLI: throwaway dir still logged out", s.loggedIn === false, JSON.stringify(s));
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

console.log(failed ? `\n${failed} failed` : "\nall passed");
process.exit(failed ? 1 : 0);
