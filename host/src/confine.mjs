/**
 * Keeping everything a device can reach inside the workspace.
 *
 * Three layers, so that one mistake is not enough:
 *
 * 1. HTTP paths (`resolveInside`): lexically inside the workspace, *and* inside it after
 *    symlinks are resolved, *and* not in the host's own machinery (dot folders other
 *    than the ones the app syncs). The agent can create symlinks; a link pointing out of
 *    the workspace must never become a way to read or write outside it.
 * 2. The host's own writes into the workspace (`writeFileAtomic`, `writeFileNoFollow`,
 *    `createFileExclusive`) never follow a symlink someone planted at the target.
 * 3. On a shared host (see server.mjs, SHARED), the agent and scripts run in the OS
 *    sandbox (`agentSandbox`, `scriptSandboxSettings`): writes only in the workspace, no
 *    reads of home directories or the host's files, no network beyond an allowlist, no
 *    credentials in the environment. `createToolGuard` holds the agent's in-process
 *    file tools (Read, Write, Edit, Glob, Grep), which the OS sandbox does not cover, to
 *    the same rule. With internet on (`createInternetGate`), the agent may reach any public
 *    host, but never this computer, its LAN or its tailnet.
 */
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import dns from "node:dns/promises";
import net from "node:net";

export function isInside(child, parent) {
  return child === parent || child.startsWith(parent.endsWith(path.sep) ? parent : parent + path.sep);
}

/**
 * The real path of `abs`, resolving symlinks in every component that exists. The part
 * that does not exist yet (a file about to be written) is appended unchanged.
 */
export function realpathLoose(abs) {
  let head = path.resolve(abs);
  const tail = [];
  for (;;) {
    try {
      const real = fs.realpathSync.native(head);
      return tail.length ? path.join(real, ...tail.reverse()) : real;
    } catch (e) {
      if (e?.code !== "ENOENT" && e?.code !== "ENOTDIR") throw e;
      const parent = path.dirname(head);
      if (parent === head) return path.join(head, ...tail.reverse());
      tail.push(path.basename(head));
      head = parent;
    }
  }
}

/**
 * Dot names a device may see or change over HTTP. Everything else that starts with a dot
 * is the host's (chat sessions, agent ids, the trash index, learner model) or a tool's
 * (.git, .claude, .venv) and stays out of reach.
 */
const HTTP_DOT_DIRS = new Set([".inkside", ".artifacts"]);
const HTTP_DOT_FILES = new Set([".projects.json", ".ccproject"]);

export function httpPathAllowed(rel) {
  const parts = String(rel).split(/[/\\]+/).filter((p) => p && p !== ".");
  return parts.every((p, i) => {
    if (!p.startsWith(".")) return true;
    if (p === "..") return false;
    return HTTP_DOT_DIRS.has(p) || (i === parts.length - 1 && HTTP_DOT_FILES.has(p));
  });
}

function refuse(message, status = 400) {
  const err = new Error(message);
  err.status = status;
  return err;
}

/**
 * @param {string} workspace absolute workspace root
 * @returns {(relOrAbs: string, opts?: { internal?: boolean }) => string} resolves a
 *   device-supplied path to an absolute one under `workspace`, or throws (status 400).
 *   `internal` skips the dot-name policy, for paths the host builds itself.
 */
export function createWorkspaceResolver(workspace) {
  const root = path.resolve(workspace);
  const realRoot = realpathLoose(root);
  return function resolveInside(relOrAbs, { internal = false } = {}) {
    const raw = String(relOrAbs ?? "");
    if (raw.includes("\0")) throw refuse("bad path");
    const abs = path.resolve(root, raw);
    if (!isInside(abs, root)) throw refuse("path outside workspace");
    if (!internal && !httpPathAllowed(path.relative(root, abs))) throw refuse("path not available");
    if (!isInside(realpathLoose(abs), realRoot)) throw refuse("path outside workspace");
    return abs;
  };
}

const O_NOFOLLOW = fs.constants.O_NOFOLLOW ?? 0;

/**
 * Write a file in place without following a symlink at the target (it fails with ELOOP
 * instead). Parent directories must already have been checked by the resolver.
 */
export async function writeFileNoFollow(abs, data) {
  const fh = await fsp.open(abs, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_TRUNC | O_NOFOLLOW, 0o644);
  try {
    await fh.writeFile(data);
  } finally {
    await fh.close();
  }
}

/** Create a new file; fails if anything (a file or a planted symlink) is already there. */
export async function createFileExclusive(abs, data) {
  await fsp.writeFile(abs, data, { flag: "wx" });
}

/** Append to a file without following a symlink at the target. */
export async function appendFileNoFollow(abs, data) {
  const fh = await fsp.open(abs, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_APPEND | O_NOFOLLOW, 0o644);
  try {
    await fh.appendFile(data);
  } finally {
    await fh.close();
  }
}

/**
 * Replace a file atomically: write a fresh temp file next to it (exclusive create, so a
 * planted symlink cannot redirect it), then rename over the target (rename replaces a
 * symlink rather than writing through it). With `realRoot`, the folder it lands in must
 * really be inside that root (a folder swapped for a symlink is refused).
 */
export async function writeFileAtomic(abs, data, realRoot = null, { mtimeMs = 0 } = {}) {
  if (realRoot && !isInside(realpathLoose(path.dirname(abs)), realRoot)) {
    throw refuse("path outside workspace");
  }
  const tmp = `${abs}.${crypto.randomBytes(6).toString("hex")}.tmp`;
  try {
    await fsp.writeFile(tmp, data, { flag: "wx" });
    // Its time before its place: put right afterwards, a list made in between had another one.
    if (Number.isFinite(mtimeMs) && mtimeMs > 0) await fsp.utimes(tmp, new Date(), new Date(mtimeMs)).catch(() => {});
    await fsp.rename(tmp, abs);
  } catch (e) {
    await fsp.rm(tmp, { force: true }).catch(() => {});
    throw e;
  }
}

/** Workspace paths only the host writes, even where the agent may otherwise write. */
export const PROTECTED_WORKSPACE_PATHS = [
  ".canvas/agent-map.json",
  ".canvas/agent-settings.json",
  ".canvas/agent-refs.json",
  ".canvas/sessions",
  ".canvas/state.json",
  ".canvas/pdf-text",
  ".learning",
  ".study",
  ".trash",
  ".improve",
  ".inbox",
  ".claude",
  ".mcp.json",
];

/**
 * Tools the agent gets on a shared host. No web tools that run here (WebFetch fetches from
 * this computer, unsandboxed), no subagents. The server adds WebSearch, which runs on
 * Anthropic's side, and with internet on WebFetch, held to public hosts by the guard.
 */
export const SHARED_AGENT_TOOLS = ["Bash", "Read", "Write", "Edit", "Glob", "Grep", "NotebookEdit", "TodoWrite"];

/** Which input field holds a path, and whether the tool writes there. */
const PATH_FIELDS = {
  Read: [["file_path", false]],
  Write: [["file_path", true]],
  Edit: [["file_path", true]],
  MultiEdit: [["file_path", true]],
  NotebookEdit: [["notebook_path", true]],
  Glob: [["path", false]],
  Grep: [["path", false]],
};

function expandHome(p) {
  if (p === "~" || p.startsWith("~/")) return path.join(os.homedir(), p.slice(1));
  return p;
}

/** The fixed directory part of a glob ("/a/b/**\/*.py" → "/a/b"). */
function globBase(pattern) {
  const parts = pattern.split("/");
  const fixed = [];
  for (const part of parts) {
    if (/[*?[\]{}]/.test(part)) break;
    fixed.push(part);
  }
  return fixed.join("/") || (pattern.startsWith("/") ? "/" : ".");
}

/**
 * A PreToolUse hook: allows only `allowedTools` (plus `mcpPrefixes`), and holds every
 * path a file tool touches inside the workspace, symlinks resolved. Writes to the host's
 * own files are refused too. Runs for subagents as well.
 *
 * @param {{ workspace: string, allowedTools: string[], mcpPrefixes?: string[], protectedPaths?: string[] }} opts
 */
export function createToolGuard({
  workspace,
  allowedTools,
  mcpPrefixes = [],
  protectedPaths = PROTECTED_WORKSPACE_PATHS,
}) {
  const root = path.resolve(workspace);
  const realRoot = realpathLoose(root);
  const allowed = new Set(allowedTools);
  const protectedReal = protectedPaths.map((p) => path.join(realRoot, p));

  const deny = (reason) => ({
    hookSpecificOutput: {
      hookEventName: "PreToolUse",
      permissionDecision: "deny",
      permissionDecisionReason: reason,
    },
  });

  function checkPath(raw, cwd, writes) {
    if (typeof raw !== "string" || !raw) return null;
    if (raw.includes("\0") || raw.includes("$")) return "that path is not allowed here";
    const abs = path.resolve(cwd, expandHome(raw));
    let real;
    try {
      real = realpathLoose(abs);
    } catch {
      return "that path cannot be resolved";
    }
    if (!isInside(real, realRoot)) return "only files inside the workspace are available";
    if (writes && protectedReal.some((p) => isInside(real, p))) return "that file belongs to the host";
    return null;
  }

  return async function guard(input) {
    if (input?.hook_event_name !== "PreToolUse") return { continue: true };
    const name = String(input.tool_name || "");
    const args = input.tool_input || {};
    if (!allowed.has(name) && !mcpPrefixes.some((p) => name.startsWith(p))) {
      return deny(`the ${name} tool is not available on this computer`);
    }
    let cwd = typeof input.cwd === "string" && input.cwd ? input.cwd : root;
    try {
      if (!isInside(realpathLoose(cwd), realRoot)) cwd = root;
    } catch {
      cwd = root;
    }
    for (const [field, writes] of PATH_FIELDS[name] || []) {
      const why = checkPath(args[field], cwd, writes);
      if (why) return deny(why);
    }
    if (name === "Glob" && typeof args.pattern === "string") {
      const pattern = expandHome(args.pattern);
      if (pattern.split(/[/\\]/).includes("..")) return deny("only files inside the workspace are available");
      const base = path.resolve(typeof args.path === "string" && args.path ? path.resolve(cwd, expandHome(args.path)) : cwd, globBase(pattern));
      const why = checkPath(base, cwd, false);
      if (why) return deny(why);
    }
    if (name === "Grep" && typeof args.glob === "string" && args.glob.split(/[/\\]/).includes("..")) {
      return deny("only files inside the workspace are available");
    }
    if (name === "WebFetch") {
      let host = "";
      try {
        host = new URL(String(args.url || "")).hostname;
      } catch {
        return deny("that is not a web address");
      }
      const why = await hostRefusal(host);
      if (why) return deny(`only public web addresses can be fetched: ${why}`);
    }
    return { continue: true };
  };
}

/** Whether `ip` is on the public internet: not loopback, private, link-local, CGNAT/tailnet or multicast. */
export function isPublicIp(ip) {
  if (net.isIPv4(ip)) {
    const [a, b] = ip.split(".").map(Number);
    if (a === 0 || a === 10 || a === 127 || a >= 224) return false;
    if (a === 100 && b >= 64 && b < 128) return false;
    if (a === 169 && b === 254) return false;
    if (a === 172 && b >= 16 && b < 32) return false;
    if (a === 192 && b === 168) return false;
    if (a === 198 && (b === 18 || b === 19)) return false;
    return true;
  }
  if (net.isIPv6(ip)) {
    const v = ip.toLowerCase();
    const mapped = v.match(/^::ffff:(\d+\.\d+\.\d+\.\d+)$/);
    if (mapped) return isPublicIp(mapped[1]);
    if (v === "::" || v === "::1") return false;
    if (/^f[cd]/.test(v) || /^fe[89ab]/.test(v) || v.startsWith("ff")) return false;
    return true;
  }
  return false;
}

/** Whether `host` (a name or an address) resolves only to public addresses. */
export async function isPublicHost(host) {
  return (await hostRefusal(host)) === null;
}

/**
 * Why `host` may not be reached from here, or null if it resolves only to public
 * addresses. A public name that resolves to 0.0.0.0 or loopback is blocked on this
 * computer (an /etc/hosts entry or a blocker), which the reason says, so the agent does
 * not blame the sandbox.
 */
export async function hostRefusal(host) {
  const h = String(host || "").toLowerCase().replace(/^\[|\]$/g, "").replace(/\.$/, "");
  const local = `${h || "that host"} is on this computer, its LAN or tailnet`;
  if (!h || h === "localhost" || /\.(localhost|local|internal|lan|home|ts\.net)$/.test(h)) return local;
  if (net.isIP(h)) return isPublicIp(h) ? null : local;
  if (!h.includes(".")) return local;
  let addrs;
  try {
    addrs = await dns.lookup(h, { all: true, verbatim: true });
  } catch {
    return `${h} could not be resolved`;
  }
  if (!addrs.length) return `${h} could not be resolved`;
  if (addrs.every((a) => isPublicIp(a.address))) return null;
  const sink = addrs.find((a) => /^(0\.0\.0\.0|::|::1|127\.\d+\.\d+\.\d+)$/.test(a.address));
  if (sink) {
    return `${h} is blocked on this computer: it resolves to ${sink.address} here (an /etc/hosts entry or a blocker), so it cannot be reached from it. The sandbox is not the cause.`;
  }
  return `${h} resolves to an address on this computer, its LAN or tailnet`;
}

/**
 * `canUseTool` for a shared host with internet on. The sandbox asks before a command
 * reaches a host outside its allowlist: any public host is allowed. Everything else not
 * already allowed is refused, as under permissionMode "dontAsk". Refused hosts and why are
 * kept in `canUseTool.refusals` (see createNetworkNotes).
 */
export function createInternetGate() {
  const refusals = new Map();
  async function canUseTool(name, input) {
    if (name === "SandboxNetworkAccess") {
      const host = String(input?.host || "");
      const why = await hostRefusal(host);
      if (!why) return { behavior: "allow", updatedInput: input };
      refusals.set(host.toLowerCase(), why);
      console.warn(`[sandbox] network to ${host} refused: ${why}`);
      return { behavior: "deny", message: why };
    }
    return { behavior: "deny", message: `the ${name} tool is not available on this computer` };
  }
  canUseTool.refusals = refusals;
  return canUseTool;
}

/**
 * PostToolUse hook: the sandbox reports a refused connection only as
 * "deny network-outbound host:port (user denied)". When the gate refused that host, this
 * tells the agent why, so it can tell the user.
 */
export function createNetworkNotes(gate) {
  return async function notes(input) {
    const event = input?.hook_event_name;
    if ((event !== "PostToolUse" && event !== "PostToolUseFailure") || !gate?.refusals?.size) return { continue: true };
    const out = String(event === "PostToolUse" ? JSON.stringify(input.tool_response ?? "") : input.error ?? "").toLowerCase();
    if (!out.includes("network-outbound")) return { continue: true };
    const reasons = [...gate.refusals].filter(([host]) => out.includes(host)).map(([, why]) => why);
    if (!reasons.length) return { continue: true };
    return {
      hookSpecificOutput: {
        hookEventName: event,
        additionalContext: `Network refused: ${reasons.join(" ")}`,
      },
    };
  };
}

/** Environment variable names that look like secrets. */
const SECRET_NAME = /(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|AUTH|COOKIE|SESSION)/i;

export function secretEnvNames(env) {
  return Object.keys(env).filter((k) => SECRET_NAME.test(k));
}

/** Directories no sandboxed process may read (the workspace is re-opened by allowRead). */
export function sandboxDenyRead(extra = []) {
  const homes = process.platform === "darwin" ? ["/Users", "/var/root"] : ["/home", "/root"];
  return [...new Set([...homes, os.homedir(), ...extra].map((p) => path.resolve(p)))];
}

/**
 * The SDK's `sandbox` option for a shared host: Bash runs under Seatbelt (macOS) or
 * bubblewrap (Linux); if the sandbox cannot start, the run fails instead of running
 * unsandboxed.
 *
 * @param {{ workspace: string, denyRead: string[], allowedDomains: string[], secretEnv: string[], internet?: boolean }} opts
 */
export function agentSandbox({ workspace, denyRead, allowedDomains, secretEnv, internet = false }) {
  const realRoot = realpathLoose(workspace);
  return {
    enabled: true,
    failIfUnavailable: true,
    autoAllowBashIfSandboxed: true,
    allowUnsandboxedCommands: false,
    filesystem: {
      allowWrite: [realRoot],
      denyWrite: PROTECTED_WORKSPACE_PATHS.map((p) => path.join(realRoot, p)),
      denyRead,
      allowRead: [realRoot],
    },
    network: {
      allowedDomains,
      // With internet on, other hosts are asked about (createInternetGate) instead of refused.
      strictAllowlist: !internet,
      allowLocalBinding: false,
      allowAllUnixSockets: false,
    },
    credentials: {
      envVars: secretEnv.map((name) => ({ name, mode: "deny" })),
    },
  };
}

/** The same rules for sandbox-runtime (`srt --settings`), which runs /run scripts. */
export function scriptSandboxSettings({ workspace, denyRead, allowedDomains }) {
  const realRoot = realpathLoose(workspace);
  return {
    filesystem: {
      allowWrite: [realRoot],
      denyWrite: PROTECTED_WORKSPACE_PATHS.map((p) => path.join(realRoot, p)),
      denyRead,
      allowRead: [realRoot],
    },
    network: {
      allowedDomains,
      deniedDomains: [],
    },
  };
}

/** A minimal environment for a sandboxed script: nothing secret, nothing of the host's. */
export function scriptEnv(extra = {}) {
  const env = {};
  for (const k of ["PATH", "LANG", "LC_ALL", "LC_CTYPE", "TZ"]) {
    if (process.env[k]) env[k] = process.env[k];
  }
  return { ...env, ...extra };
}
