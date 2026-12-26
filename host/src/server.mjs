import express from "express";
import fs from "node:fs";
import http from "node:http";
import fsp from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { fileURLToPath } from "node:url";
import { execFile, execFileSync, spawn } from "node:child_process";
import { promisify } from "node:util";
import crypto from "node:crypto";
import zlib from "node:zlib";
import { query, AbortError, deleteSession, forkSession, getSessionMessages } from "@anthropic-ai/claude-agent-sdk";
import { planRewind } from "./chatRewind.mjs";
import { attachEventStream, broadcast, clientCount } from "./events.mjs";
import { LentMics, registerLentMicRoutes } from "./lentMic.mjs";
import { CanvasQueue, formatCanvasState, validateCommand } from "./canvas.mjs";
import { StudyStore, formatStudyStats } from "./study.mjs";
import { exercisesOf, mentionedNumbers, pickExercises, exerciseIndexLine, formatExercises } from "./exercises.mjs";
import { LearningStore, formatLearningContext, createLearningMcpServer, learningProgress, scopeKey } from "./learning.mjs";
import {
  CHAT_QUALITY_SYSTEM_PROMPT,
  REFLECTION_SYSTEM_PROMPT,
  chatQualityPrompt,
  parseChatQuality,
  parseReflection,
  reflectionPrompt,
} from "./practice.mjs";
import { DictationTerms, MAX_TERMS, correctTranscript } from "./dictationTerms.mjs";
import { planNext, formatPlanForPrompt, pickNext } from "./planner.mjs";
import { UsageLog } from "./usage.mjs";
import { createAuth } from "./auth.mjs";
import { HostIdentity } from "./identity.mjs";
import { reachableAddresses } from "./network.mjs";
import { encodeConnectToken } from "./connectToken.mjs";
import { CaptureBroker, createCanvasMcpServer, parsePageSpec } from "./canvasTool.mjs";
import { flattenPdf, pageText, reorderPdf } from "./pdfTools.mjs";
import { createDocsMcpServer } from "./docTools.mjs";
import { warmPdfEngine } from "./pdfDoc.mjs";
import { PdfIndex } from "./pdfIndex.mjs";
import {
  SHARED_AGENT_TOOLS,
  agentSandbox,
  createFileExclusive,
  createInternetGate,
  createNetworkNotes,
  createToolGuard,
  createWorkspaceResolver,
  isInside,
  realpathLoose,
  sandboxDenyRead,
  scriptEnv,
  scriptSandboxSettings,
  secretEnvNames,
  PROTECTED_WORKSPACE_PATHS,
  writeFileAtomic,
  writeFileNoFollow,
} from "./confine.mjs";
import { inkRemoved } from "./inkSplit.mjs";
import { applyPatch, diff, PreviousVersions } from "./syncPatch.mjs";
import { createAgentUpdater } from "./agentUpdate.mjs";
import { registerTtsRoutes } from "./tts.mjs";
import { spokenStep } from "./stepSpeech.mjs";
import { ASK_SYSTEM_PROMPT, answerAsk, isAsk } from "./ask.mjs";
import {
  MAGIC_AUTO_PROMPT,
  MAGIC_AUTO_PAGE_PROMPT,
  MAGIC_AUTO_SYSTEM_PROMPT,
  magicTapPrompt,
  MAGIC_SYSTEM_PROMPT,
  MagicCache,
  JULIA_RUNNER,
  juliaInput,
  magicPrompt,
  parseJuliaOutput,
  parseMagicAutoReply,
  parseMagicReply,
} from "./magic.mjs";
import {
  ExtensionBroker,
  cleanExtensions,
  createExtensionsMcpServer,
  magicExtensionsPrompt,
  pickExtensionAction,
} from "./extensions.mjs";
import { unheardBefore, unheardNote } from "./unheard.mjs";
import { shortNote } from "./replyStyle.mjs";
import { professorNote } from "./professor.mjs";
import { startIoWatchdog } from "./ioWatchdog.mjs";
import { exitSurely } from "./exitSurely.mjs";
import { SyncManifest } from "./syncManifest.mjs";
import { CappedLog, LatestWriter, NewestTextWriter, deltaGap, listenPatiently } from "./reliable.mjs";
import { createClaudeLogin, findClaudeCli } from "./claudeLogin.mjs";
import { createAqueduct, modelInfo as aqueductModelInfo } from "./aqueduct.mjs";
import { createSnipCheck, SNIP_CHECK_TESTER } from "./snipCheck.mjs";

const execFileAsync = promisify(execFile);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "..");
const EXTRACT_PDF = path.join(__dirname, "..", "scripts", "extract_pdf.py");

function loadEnvFile() {
  const envPath = path.join(ROOT, ".env");
  if (!fs.existsSync(envPath)) return;
  const raw = fs.readFileSync(envPath, "utf8");
  for (const line of raw.split("\n")) {
    const m = line.match(/^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$/);
    if (!m) continue;
    const key = m[1];
    let val = m[2].trim();
    if (
      (val.startsWith('"') && val.endsWith('"')) ||
      (val.startsWith("'") && val.endsWith("'"))
    ) {
      val = val.slice(1, -1);
    }
    if (process.env[key] === undefined) process.env[key] = val;
  }
}

loadEnvFile();

const HOST = process.env.HOST || "0.0.0.0";
const PORT = Number(process.env.PORT || 8787);
/** Where documents and projects live; the agent works in here. */
const WORKSPACE = path.resolve(
  process.env.WORKSPACE_ROOT || path.join(os.homedir(), "Inkside")
);
fs.mkdirSync(WORKSPACE, { recursive: true });
/** Host identity (its id and name), kept outside the workspace. */
const STATE_DIR = path.resolve(
  process.env.INKSIDE_STATE_DIR ||
    path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), ".config"), "inkside-host")
);
/** Inkside repo root — used by the Improve agent (development). */
const APP_ROOT = path.resolve(
  process.env.APP_ROOT || path.join(ROOT, "..")
);
const IMPROVE_CHAT_ID = "app-improve";
/** Developer setup only: the tablet the Improve chat installs rebuilt APKs on. */
const ADB_SERIAL = process.env.ADB_SERIAL || "";
const WORKSPACE_REAL = realpathLoose(WORKSPACE);
/**
 * A shared host: other people reach it with the access token (BRIDGE_TOKEN), so they get
 * the workspace and nothing else. The agent and scripts run in the OS sandbox, developer
 * endpoints are gone, the model is fixed, and nothing about the computer is reported.
 * On whenever a token is set; INKSIDE_SHARED=0 opts out (only if you are the sole holder
 * of the token), INKSIDE_SHARED=1 turns it on without a token.
 */
const SHARED =
  process.env.INKSIDE_SHARED === "1" ||
  (process.env.INKSIDE_SHARED !== "0" && !!String(process.env.BRIDGE_TOKEN || "").trim());
/** The Improve endpoints let an agent edit this repository: a developer setup, opt-in. */
const IMPROVE_ENABLED = process.env.INKSIDE_IMPROVE === "1" && !SHARED;
/** Hosts sandboxed commands may reach (package indexes by default). */
const SANDBOX_DOMAINS = (process.env.INKSIDE_SANDBOX_DOMAINS ?? "pypi.org,files.pythonhosted.org")
  .split(",")
  .map((d) => d.trim())
  .filter(Boolean);
/**
 * INKSIDE_INTERNET=1: on a shared host, the agent may reach the whole public internet —
 * commands in its sandbox may connect to any public host, and it gets WebFetch. This
 * computer, its LAN and its tailnet stay out of reach (confine.mjs, isPublicHost).
 */
const INTERNET = SHARED && process.env.INKSIDE_INTERNET === "1";
/** Agent runs at once on a shared host; more answer 429. */
const MAX_SHARED_RUNS = Math.max(1, Number(process.env.INKSIDE_MAX_RUNS) || 3);
/**
 * Claude auth. The SDK spawns the bundled `claude` CLI and, unless told
 * otherwise, lets it load the user's own settings — so credentials can come
 * from a router in host/.env (ANTHROPIC_AUTH_TOKEN + ANTHROPIC_BASE_URL), a
 * plain ANTHROPIC_API_KEY, the CLI's apiKeyHelper, or a `claude login`. The
 * bridge only has to know that *some* of those exist before it starts a turn.
 */
const ANTHROPIC_AUTH_TOKEN = process.env.ANTHROPIC_AUTH_TOKEN || "";
/**
 * A stray ANTHROPIC_API_KEY (shell, .env, a parent process) silently wins over
 * the `claude login` subscription and bills API credit instead. Runs use the
 * subscription unless BRIDGE_USE_API_KEY=1 explicitly asks for the key.
 */
const USE_API_KEY = process.env.BRIDGE_USE_API_KEY === "1";
const ANTHROPIC_API_KEY = USE_API_KEY ? process.env.ANTHROPIC_API_KEY || "" : "";
const CLAUDE_CONFIG_DIR =
  process.env.CLAUDE_CONFIG_DIR || path.join(os.homedir(), ".claude");

/** Environment for each spawned CLI — the bridge's own, minus an unwanted key. */
/** The only secrets the spawned CLI keeps: what it needs to sign in. */
const CLI_AUTH_ENV = new Set(["ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "CLAUDE_CODE_OAUTH_TOKEN"]);

function agentEnv() {
  const env = { ...process.env };
  if (!USE_API_KEY) delete env.ANTHROPIC_API_KEY;
  // The CLI has no use for the host's own access token.
  delete env.BRIDGE_TOKEN;
  // Nor for any other key or token in the host's environment. Only the CLI's own login stays.
  for (const k of secretEnvNames(env)) {
    if (!CLI_AUTH_ENV.has(k)) delete env[k];
  }
  // Set when the bridge was started from inside a Claude Code session; they
  // would make every run look like a nested child of that session.
  delete env.CLAUDECODE;
  delete env.CLAUDE_CODE_ENTRYPOINT;
  return env;
}

/** macOS keeps the `claude login` OAuth token in the Keychain, not on disk. */
function keychainLoginPresent() {
  if (process.platform !== "darwin") return false;
  try {
    execFileSync(
      "/usr/bin/security",
      ["find-generic-password", "-s", "Claude Code-credentials"],
      { stdio: "ignore", timeout: 3000 }
    );
    return true;
  } catch {
    return false;
  }
}

/** True when the spawned CLI can find credentials without help from us. */
function claudeAuthAvailable() {
  if (ANTHROPIC_AUTH_TOKEN || ANTHROPIC_API_KEY) return true;
  try {
    const settingsPath = path.join(CLAUDE_CONFIG_DIR, "settings.json");
    if (fs.existsSync(settingsPath)) {
      const settings = JSON.parse(fs.readFileSync(settingsPath, "utf8"));
      if (settings?.apiKeyHelper) return true;
      const env = settings?.env || {};
      if (
        env.ANTHROPIC_AUTH_TOKEN ||
        env.ANTHROPIC_API_KEY ||
        env.ANTHROPIC_BASE_URL
      ) {
        return true;
      }
    }
  } catch {
    /* unreadable settings — fall through to the credentials check */
  }
  return (
    fs.existsSync(path.join(CLAUDE_CONFIG_DIR, ".credentials.json")) ||
    keychainLoginPresent()
  );
}

/**
 * Who answers a chat follows from the model the device picked for it (MODEL_CATALOG):
 * Claude, DeepSeek, or a model on this Mac. Each message names its model and effort, so
 * every device and every chat has its own; nothing here is global. A non-Claude model
 * reaches its CLI as flag settings (`--settings`, the highest user-controlled layer),
 * never through ~/.claude/settings.json, so no other Claude Code session on the Mac moves.
 *
 * Key material is never read here: DeepSeek runs get the CLI's apiKeyHelper (the
 * same helper `claude-provider` uses), and `keyStatus` is file existence only,
 * because it travels to the tablet.
 */
const PROVIDER_CONFIG_DIR = path.join(
  process.env.XDG_CONFIG_HOME || path.join(os.homedir(), ".config"),
  "claude-code",
);
const DEEPSEEK_KEY_FILE = path.join(PROVIDER_CONFIG_DIR, "deepseek.key");
const DEEPSEEK_KEY_HELPER = path.join(PROVIDER_CONFIG_DIR, "deepseek-api-key-helper.sh");
/**
 * TU Wien's Aqueduct gateway (aqueduct.mjs). Its key is set from a device (Settings → AI
 * assistant) and kept beside DeepSeek's; runs reach Aqueduct through the bridge's relay,
 * so the CLI never sees the key. Its models are whatever Aqueduct lists.
 */
const aqueduct = createAqueduct({ keyFile: path.join(PROVIDER_CONFIG_DIR, "aqueduct.key") });
const AQUEDUCT_PREFIX = "aqueduct:";
/** QuickSnip's "richtig/falsch" toast on the Pad (snipCheck.mjs), on a TU Wien model. */
const snipCheck = createSnipCheck({ aqueduct });
/**
 * Models the Local provider can run, all on this Mac and all fitting its 16 GB.
 * Qwen goes through Ollama (Anthropic-compatible /v1/messages). Phi runs on PrismML's
 * llama.cpp fork (~/Projects/prism-llama.cpp): the bridge starts that llama-server when Phi
 * is picked and stops it when Qwen is. (Bonsai 27B, gpt-oss 20B and LFM2.5 8B were removed
 * on 2026-11-28 to save space.)
 */
const OLLAMA_BASE_URL = process.env.INKSIDE_OLLAMA_URL || "http://localhost:11434";
const LOCAL_CONTEXT = 32768;
const LOCAL_MODELS = {
  "qwen3.8-9b": {
    label: "Qwen3.8 9B",
    // qwen3.8-9b-q4 with a 32K context and Ollama's Qwen 3.5 renderer
    // (~/.config/claude-code/local.Modelfile).
    model: "qwen3.8-9b-agent",
    baseUrl: OLLAMA_BASE_URL,
  },
  "phi-4-mini-reasoning": {
    label: "Phi-4 mini reasoning",
    model: "phi-4-mini-reasoning",
    port: 8097,
    // Runs reach it through the bridge (localRelay), which keeps the last request to warm
    // the cache again after a restart.
    relayPort: 8098,
    baseUrl: "http://127.0.0.1:8098",
    lastRequest: path.join(os.homedir(), "Models", "phi4", "last-request.json"),
    // Microsoft's 3.8B maths reasoning model (unsloth Q4_K_M, 2.5 GB), all on the GPU.
    // ~20 tok/s on the M1.
    weights: path.join(os.homedir(), "Models", "phi4", "Phi-4-mini-reasoning-Q4_K_M.gguf"),
    server: path.join(os.homedir(), "Projects", "prism-llama.cpp", "build", "bin", "llama-server"),
    // The GGUF's template with one change: earlier answers lose their thinking
    // (content.split('</think>')), which is also what makes llama-server hand the thinking
    // back as thinking instead of as part of the answer.
    template: path.join(os.homedir(), "Models", "phi4", "chat_template.jinja"),
    // Its KV cache is ~128 KB a token (4 GB at 32K); the lean prompt is ~1.3k tokens.
    context: 16384,
    // A maths-only model: asked to write a file it answers with a Python script instead of
    // a tool call. It gets no tools and just answers.
    tools: false,
  },
};
const CLAUDE_EFFORTS = ["low", "medium", "high", "xhigh", "max"];
/**
 * Every model a device may pick. `provider` decides how a run reaches it; `efforts` are
 * the effort levels it takes (none: it thinks as it likes).
 */
const MODEL_CATALOG = [
  { id: "haiku", label: "Haiku", provider: "claude", model: "haiku", efforts: CLAUDE_EFFORTS },
  { id: "sonnet", label: "Sonnet", provider: "claude", model: "sonnet", efforts: CLAUDE_EFFORTS },
  { id: "opus", label: "Opus", provider: "claude", model: "opus", efforts: CLAUDE_EFFORTS },
  { id: "deepseek-pro", label: "DeepSeek Pro", provider: "deepseek", model: "deepseek-v4-pro[1m]", efforts: [] },
  { id: "deepseek-flash", label: "DeepSeek Flash", provider: "deepseek", model: "deepseek-v4-flash", efforts: [] },
  ...Object.entries(LOCAL_MODELS).map(([id, m]) => ({ id, label: m.label, provider: "local", local: id, efforts: [] })),
];
const DEFAULT_CHAT_MODEL = "opus";

function ollamaInstalled() {
  return ["/Applications/Ollama.app", "/usr/local/bin/ollama", "/opt/homebrew/bin/ollama"].some((f) => fs.existsSync(f));
}

/** Aqueduct's models as catalog entries (none without a key). */
function aqueductEntries() {
  if (!aqueduct.hasKey()) return [];
  return aqueduct.models().map((model) => {
    const info = aqueductModelInfo(model);
    return { id: AQUEDUCT_PREFIX + model, label: info.label, provider: "aqueduct", model, efforts: info.efforts };
  });
}

/**
 * An Aqueduct model asked for while its list could not be fetched (Aqueduct briefly down at
 * bridge start): with a key, try it rather than quietly answering with another model.
 */
function aqueductUnlisted(id) {
  if (!id || !String(id).startsWith(AQUEDUCT_PREFIX) || !aqueduct.hasKey() || aqueduct.models().length) return null;
  const model = String(id).slice(AQUEDUCT_PREFIX.length);
  if (!model) return null;
  const info = aqueductModelInfo(model);
  return { id, label: info.label, provider: "aqueduct", model, efforts: info.efforts };
}

/** The catalog minus what this computer cannot run (no DeepSeek key, no local runtime). */
function availableModels() {
  return [...MODEL_CATALOG, ...aqueductEntries()].filter((e) => {
    if (e.provider === "deepseek") return Boolean(process.env.DEEPSEEK_API_KEY) || fs.existsSync(DEEPSEEK_KEY_FILE);
    if (e.provider === "local") {
      const m = LOCAL_MODELS[e.local];
      return m.server ? fs.existsSync(m.server) && fs.existsSync(m.weights) : ollamaInstalled();
    }
    return true;
  });
}

/** Env that points a run at one model for every slot (primary, haiku, subagents). */
function modelSlotsEnv(baseUrl, pro, flash) {
  return {
    ANTHROPIC_BASE_URL: baseUrl,
    ANTHROPIC_MODEL: pro,
    ANTHROPIC_DEFAULT_OPUS_MODEL: pro,
    ANTHROPIC_DEFAULT_SONNET_MODEL: pro,
    ANTHROPIC_DEFAULT_HAIKU_MODEL: flash,
    ANTHROPIC_DEFAULT_FABLE_MODEL: flash,
    CLAUDE_CODE_SUBAGENT_MODEL: flash,
  };
}

/** Flag settings for one spawned CLI, or undefined to leave the Mac's setup alone. */
function runSettingsFor(entry, effort) {
  if (entry.provider === "aqueduct") return aqueduct.runSettings(entry.model, effort);
  if (entry.provider === "deepseek") {
    return {
      apiKeyHelper: DEEPSEEK_KEY_HELPER,
      env: {
        ...modelSlotsEnv("https://api.deepseek.com/anthropic", "deepseek-v4-pro[1m]", "deepseek-v4-flash"),
        // The picked one is the main model; subagents stay on Flash.
        ANTHROPIC_MODEL: entry.model,
        CLAUDE_CODE_EFFORT_LEVEL: "max",
        CLAUDE_CODE_AUTO_COMPACT_WINDOW: "786432",
      },
    };
  }
  if (entry.provider === "local") {
    const { model: m, baseUrl, context } = LOCAL_MODELS[entry.local];
    return {
      env: {
        ...modelSlotsEnv(baseUrl, m, m),
        // Ollama and llama-server ignore the token; the CLI needs one so it does not ask for /login.
        ANTHROPIC_AUTH_TOKEN: "local",
        // Compact before the server silently truncates at its context size.
        CLAUDE_CODE_AUTO_COMPACT_WINDOW: String(context || LOCAL_CONTEXT),
        CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
        // All tools listed up front: a tool list that grows mid-chat (tool search) changes the
        // prompt in its middle, and a local model then reads all of it again (minutes).
        ENABLE_TOOL_SEARCH: "false",
        // Lean profile: none of this computer's Claude Code memory in the prompt.
        CLAUDE_CODE_DISABLE_AUTO_MEMORY: "1",
      },
      // …and no commit/PR attribution reminder.
      attribution: { commit: "", pr: "" },
      includeCoAuthoredBy: false,
    };
  }
  return undefined;
}

/**
 * What one run uses: the device's pick when this computer offers it, else the computer's
 * default. A computer with a fixed model ignores the device.
 * @returns {{ id: string, label: string, provider: string, model: string|undefined,
 *   effort: string|undefined, settings: object|undefined, local: string|undefined }}
 */
function resolveRunModel(requested, effort) {
  if (FIXED_MODEL) {
    return { id: chatModel || "", label: chatModel || "", provider: "claude", model: chatModel || undefined };
  }
  const offered = availableModels();
  const entry =
    offered.find((e) => e.id === requested) ||
    aqueductUnlisted(requested) ||
    offered.find((e) => e.id === chatModel) ||
    offered.find((e) => e.id === DEFAULT_CHAT_MODEL);
  return {
    id: entry.id,
    label: entry.label,
    provider: entry.provider,
    local: entry.local,
    model: entry.provider === "local" ? LOCAL_MODELS[entry.local].model : entry.model,
    effort: entry.efforts.includes(effort) ? effort : undefined,
    settings: runSettingsFor(entry, effort),
    // Models on this Mac get the lean profile (LEAN_*): a few hundred tokens instead of ~11k.
    lean: entry.provider === "local",
    noTools: entry.provider === "local" && LOCAL_MODELS[entry.local].tools === false,
  };
}

async function urlOk(url, timeoutMs = 3000) {
  try {
    const r = await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
    return r.ok;
  } catch {
    return false;
  }
}

async function pidsListeningOn(port) {
  try {
    const { stdout } = await execFileAsync("/usr/sbin/lsof", ["-t", `-iTCP:${port}`, "-sTCP:LISTEN"], { timeout: 5000 });
    return stdout.split(/\s+/).filter(Boolean).map(Number);
  } catch {
    return []; // lsof exits 1 when nothing listens
  }
}

/**
 * The last local model used stays loaded, so the next chat on it starts at once: its
 * llama-server keeps running, and Ollama is told to keep its model (it would drop it after
 * 5 idle minutes). Only picking the other local model unloads it (makeRoomForLocal); the
 * Mac's GPU holds one at a time. Which one was last is saved, and loaded again when the
 * bridge starts (after a restart or a reboot).
 */
const localRunsActive = new Map();
const LAST_LOCAL_PATH = path.join(WORKSPACE, ".canvas", "last-local-model");

function readLastLocal() {
  try {
    const key = fs.readFileSync(LAST_LOCAL_PATH, "utf8").trim();
    return LOCAL_MODELS[key] ? key : null;
  } catch {
    return null;
  }
}

async function rememberLastLocal(key) {
  try {
    await fsp.mkdir(path.dirname(LAST_LOCAL_PATH), { recursive: true });
    await fsp.writeFile(LAST_LOCAL_PATH, key + "\n");
  } catch (e) {
    console.warn(`[local] could not save the last local model: ${e?.message || e}`);
  }
}

/** Ollama: load the model if needed and keep it until told otherwise (keep_alive -1). */
async function pinOllamaModel(model) {
  try {
    await fetch(`${OLLAMA_BASE_URL}/api/generate`, {
      method: "POST",
      body: JSON.stringify({ model, keep_alive: -1 }),
      signal: AbortSignal.timeout(120_000),
    });
  } catch (e) {
    console.warn(`[local] could not keep ${model} loaded: ${e?.message || e}`);
  }
}

async function stopLocalServer(key) {
  const m = LOCAL_MODELS[key];
  if (!m?.server) return;
  for (const pid of await pidsListeningOn(m.port)) {
    try {
      process.kill(pid, "SIGTERM");
    } catch {
      /* already gone */
    }
  }
  // Its GPU memory is only free once it has exited.
  for (let i = 0; i < 20 && (await pidsListeningOn(m.port)).length; i++) await new Promise((r) => setTimeout(r, 500));
}

/**
 * The Mac's GPU holds one local model at a time (16 GB: Qwen ~6 GB, Phi ~2.5 GB plus
 * their caches). Unload the others before `key` runs; one still answering a chat wins,
 * and this run is refused with a line saying so.
 */
async function makeRoomForLocal(key) {
  for (const [other, m] of Object.entries(LOCAL_MODELS)) {
    if (other !== key && (localRunsActive.get(other) || 0) > 0) {
      return `${m.label} is answering another chat; models on this computer run one at a time`;
    }
  }
  for (const [other, m] of Object.entries(LOCAL_MODELS)) {
    if (other === key) continue;
    if (m.server) {
      await stopLocalServer(other);
    } else {
      try {
        await fetch(`${OLLAMA_BASE_URL}/api/generate`, {
          method: "POST",
          body: JSON.stringify({ model: m.model, keep_alive: 0 }),
          signal: AbortSignal.timeout(10_000),
        });
      } catch {
        /* Ollama not running: nothing loaded */
      }
    }
  }
  return null;
}

function localRunBegin(key) {
  localRunsActive.set(key, (localRunsActive.get(key) || 0) + 1);
  rememberLastLocal(key);
}

function localRunEnd(key) {
  const n = Math.max(0, (localRunsActive.get(key) || 0) - 1);
  localRunsActive.set(key, n);
  // Each request through Ollama's Anthropic endpoint resets its keep-alive to 5 minutes.
  const m = LOCAL_MODELS[key];
  if (n === 0 && m && !m.server) pinOllamaModel(m.model);
}

/**
 * Runs reach a llama-server through this relay, which passes everything on untouched and
 * keeps the last request the CLI sent. After a restart its cache is empty, and a new chat
 * would read ~11k tokens of system prompt and tools first (~6 min on an M1); replaying that
 * request once (warmLocalCache) has them read before anyone asks.
 */
function startLocalRelays() {
  for (const [key, m] of Object.entries(LOCAL_MODELS)) {
    if (!m.relayPort) continue;
    let saveTimer = null;
    const relay = http.createServer((req, res) => {
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const body = Buffer.concat(chunks);
        if (req.method === "POST" && req.url.startsWith("/v1/messages") && !req.url.includes("count_tokens")) {
          clearTimeout(saveTimer);
          saveTimer = setTimeout(() => {
            fsp.writeFile(m.lastRequest, body).catch((e) => console.warn(`[local] ${key}: could not keep the last request: ${e?.message || e}`));
          }, 1000);
        }
        const up = http.request(
          { host: "127.0.0.1", port: m.port, path: req.url, method: req.method, headers: req.headers },
          (r) => {
            res.writeHead(r.statusCode || 502, r.headers);
            r.pipe(res);
          },
        );
        up.on("error", (e) => {
          if (!res.headersSent) res.writeHead(502, { "content-type": "application/json" });
          res.end(JSON.stringify({ type: "error", error: { type: "api_error", message: `${m.label}: ${e.message}` } }));
        });
        // The CLI hung up (a stopped chat): stop the server's work on it too.
        res.on("close", () => {
          if (!res.writableFinished) up.destroy();
        });
        up.end(body);
      });
    });
    // Two hosts run on one computer, and a hand-over leaves the old one holding the port for a
    // moment: the one that found it taken never had a relay again once the other was gone.
    listenPatiently(relay, m.relayPort, "127.0.0.1", {
      log: (msg) => console.warn(`[local] ${key} relay on :${m.relayPort}: ${msg}`),
    });
  }
}

/** Replay the last request with a one-token answer: the server's cache is warm again. */
async function warmLocalCache(key) {
  const m = LOCAL_MODELS[key];
  if (!m?.lastRequest || !fs.existsSync(m.lastRequest)) return;
  try {
    const body = JSON.parse(await fsp.readFile(m.lastRequest, "utf8"));
    const payload = JSON.stringify({ ...body, max_tokens: 1, stream: false });
    const t0 = Date.now();
    // Plain http, not fetch: reading the prompt takes minutes before any answer comes, and
    // fetch gives up on a response without headers after 5.
    const status = await new Promise((resolve, reject) => {
      const req = http.request(
        {
          host: "127.0.0.1",
          port: m.port,
          path: "/v1/messages",
          method: "POST",
          headers: { "content-type": "application/json", "content-length": Buffer.byteLength(payload) },
        },
        (res) => {
          res.resume();
          res.on("end", () => resolve(res.statusCode));
        },
      );
      req.on("error", reject);
      req.end(payload);
    });
    console.log(`[local] ${m.label} cache warmed in ${Math.round((Date.now() - t0) / 1000)} s (${status})`);
  } catch (e) {
    console.warn(`[local] could not warm ${m.label}: ${e?.message || e}`);
  }
}

/** At start: load the last local model again, so it is ready before anyone asks. */
async function preloadLastLocal() {
  const key = readLastLocal();
  if (!key) return;
  const problem = (await makeRoomForLocal(key)) || (await ensureLocalModel(key));
  if (problem) return console.warn(`[local] could not preload ${key}: ${problem}`);
  if (!LOCAL_MODELS[key].server) await pinOllamaModel(LOCAL_MODELS[key].model);
  console.log(`[local] ${LOCAL_MODELS[key].label} loaded and kept ready`);
  // Only when nothing is waiting on it: a chat that came in meanwhile warms it anyway.
  if ((localRunsActive.get(key) || 0) === 0) await warmLocalCache(key);
}

/**
 * Make the chosen local model servable: Ollama up (starting the app once if it is not)
 * with the model present, or our llama-server started and loaded. Null when ready, else
 * what is wrong in one line.
 */
async function ensureLocalModel(key) {
  const m = LOCAL_MODELS[key];
  if (!m) return `unknown local model "${key}"`;
  if (!m.server) {
    if (!(await urlOk(`${OLLAMA_BASE_URL}/api/tags`))) {
      try {
        await execFileAsync("/usr/bin/open", ["-ga", "Ollama"], { timeout: 10_000 });
      } catch {
        /* not installed as an app — the error below says what to do */
      }
      for (let i = 0; i < 15 && !(await urlOk(`${OLLAMA_BASE_URL}/api/tags`)); i++) {
        await new Promise((r) => setTimeout(r, 1000));
      }
      if (!(await urlOk(`${OLLAMA_BASE_URL}/api/tags`))) return `Ollama is not running at ${OLLAMA_BASE_URL} (open Ollama.app)`;
    }
    try {
      const r = await fetch(`${OLLAMA_BASE_URL}/api/show`, {
        method: "POST",
        body: JSON.stringify({ model: m.model }),
        signal: AbortSignal.timeout(5000),
      });
      if (!r.ok) return `the local model "${m.model}" is not in Ollama`;
    } catch (e) {
      return `could not ask Ollama about "${m.model}": ${e?.message || e}`;
    }
    return null;
  }
  const direct = `http://127.0.0.1:${m.port}`;
  if (await urlOk(`${direct}/health`)) return null;
  if (!fs.existsSync(m.server)) return `llama-server for ${m.label} is missing (${m.server})`;
  if (!fs.existsSync(m.weights)) return `the ${m.label} weights are missing (${m.weights})`;
  if ((await pidsListeningOn(m.port)).length === 0) {
    const log = fs.openSync(path.join(__dirname, "..", "logs", `${key}.log`), "a");
    const child = spawn(
      m.server,
      [
        "-m", m.weights,
        "--alias", m.model,
        "--host", "127.0.0.1",
        "--port", String(m.port),
        "-c", String(m.context || LOCAL_CONTEXT),
        "-ngl", "99",
        "-fa", "on",
        "--jinja",
        ...(m.template && fs.existsSync(m.template) ? ["--chat-template-file", m.template] : []),
        "--no-webui",
        "-np", "1",
        ...(m.args || []),
        // Prompts kept in RAM for other chats; the default 8 GB would push a 16 GB Mac into swap.
        "--cache-ram", String(m.cacheRamMb ?? 2048),
      ],
      { detached: true, stdio: ["ignore", log, log] },
    );
    child.unref();
    fs.closeSync(log);
  }
  // Loading 6–12 GB of weights from SSD into Metal.
  for (let i = 0; i < 180; i++) {
    if (await urlOk(`${direct}/health`)) return null;
    await new Promise((r) => setTimeout(r, 1000));
  }
  return `${m.label} did not start within 3 minutes (see host/logs/${key}.log)`;
}

/** The Mac's own Claude Code setup: what a Claude model resolves to. */
function readProviderState() {
  let model = null;
  let baseUrl = "(default anthropic)";
  try {
    const settings = JSON.parse(fs.readFileSync(path.join(CLAUDE_CONFIG_DIR, "settings.json"), "utf8"));
    const env = settings?.env || {};
    if (typeof env.ANTHROPIC_BASE_URL === "string" && env.ANTHROPIC_BASE_URL) baseUrl = env.ANTHROPIC_BASE_URL;
    if (typeof env.ANTHROPIC_MODEL === "string" && env.ANTHROPIC_MODEL) model = env.ANTHROPIC_MODEL;
    else if (typeof settings?.model === "string" && settings.model) model = settings.model;
  } catch {
    /* unreadable settings — report what we have */
  }
  let keyStatus = "missing";
  if (process.env.DEEPSEEK_API_KEY) keyStatus = "set";
  else if (fs.existsSync(DEEPSEEK_KEY_FILE)) keyStatus = "set";
  return { provider: "claude", model, baseUrl, keyStatus };
}
const MODEL = process.env.CLAUDE_MODEL || ""; // unset → the CLI's own default
/**
 * Model the tablet picked for bridge runs. Aliases, not ids: the CLI resolves
 * them per provider, so on DeepSeek "opus"/"sonnet" become Pro and "haiku"
 * becomes Flash via the ANTHROPIC_DEFAULT_*_MODEL that `claude-provider` sets.
 * Unlike the provider, this is the bridge's own and never touches the Mac's CLI.
 */
const CHAT_MODELS = ["haiku", "sonnet", "opus"];
const AGENT_SETTINGS_PATH = path.join(WORKSPACE, ".canvas", "agent-settings.json");

/**
 * The speech-to-text model: Parakeet TDT 0.6B v3 (25 European languages, auto-detected), for everyone (not a setting). `pkg` is what uv
 * installs for the worker; `repo` is the MLX weights on Hugging Face (downloaded on first use).
 */
const VOICE_MODELS = {
  "whisper-large-v3-turbo": {
    label: "Whisper v3 Turbo",
    engine: "whisper",
    pkg: "mlx-whisper",
    repo: "mlx-community/whisper-large-v3-turbo",
  },
  "parakeet-tdt-0.6b-v3": {
    label: "Parakeet TDT 0.6B v3",
    engine: "parakeet",
    // 0.7 brought beam search with word boosting (the dictation words).
    pkg: "parakeet-mlx>=0.7.0",
    repo: "mlx-community/parakeet-tdt-0.6b-v3",
  },
};
const DEFAULT_VOICE_MODEL = "parakeet-tdt-0.6b-v3";

/**
 * INKSIDE_FIXED_MODEL=1: whoever runs this computer sets the model and provider; devices
 * cannot. On by default on a shared host (INKSIDE_FIXED_MODEL=0 lets devices pick).
 */
const FIXED_MODEL =
  process.env.INKSIDE_FIXED_MODEL === "1" || (SHARED && process.env.INKSIDE_FIXED_MODEL !== "0");


function loadAgentSettings() {
  try {
    return JSON.parse(fs.readFileSync(AGENT_SETTINGS_PATH, "utf8")) || {};
  } catch {
    return {}; // nothing saved yet
  }
}

const savedAgentSettings = loadAgentSettings();
// A fixed model (a shared host) is the one this computer was started with, whatever an
// earlier, unlocked run may have saved.
let chatModel = FIXED_MODEL && MODEL
  ? MODEL
  : MODEL_CATALOG.some((e) => e.id === savedAgentSettings.model) ||
      String(savedAgentSettings.model || "").startsWith(AQUEDUCT_PREFIX)
    ? savedAgentSettings.model
    : MODEL || null;
const voiceModel = DEFAULT_VOICE_MODEL;

async function saveAgentSettings() {
  await fsp.mkdir(path.dirname(AGENT_SETTINGS_PATH), { recursive: true });
  await writeFileAtomic(
    AGENT_SETTINGS_PATH,
    JSON.stringify({ model: chatModel }, null, 2) + "\n",
    WORKSPACE_REAL
  );
}

/** What a device may know about the provider: on a shared host, not where it points. */
function providerStateForDevice() {
  const state = readProviderState();
  return SHARED ? { ...state, baseUrl: null } : state;
}

async function saveChatModel(model) {
  chatModel = model;
  await saveAgentSettings();
}

/** Everything the tablet's settings show about who answers. */
function agentSettingsPayload() {
  const state = providerStateForDevice();
  return {
    ...state,
    // Unset means the Mac's own default applies — report that alias if it is one.
    chatModel: chatModel || (CHAT_MODELS.includes(state.model) ? state.model : null),
    chatModels: CHAT_MODELS,
    // What a device may pick per chat; the provider follows from the model.
    models: availableModels().map(({ id, label, provider, efforts }) => ({ id, label, provider, efforts })),
    defaultModel: resolveRunModel(null).id,
    fixedModel: FIXED_MODEL,
    hasApiKey: claudeAuthAvailable(),
    // Whoever runs a fixed-model computer sets its providers; a device does not.
    aqueduct: FIXED_MODEL ? null : aqueduct.status(),
  };
}
const MAX_INLINE_CHARS = 120_000;
/** How much of a REFERENCE document goes into the message; the agent reads the rest by page. */
const REFERENCE_INLINE_CHARS = 3_000;
const IMPROVE_MODEL = "opus";
const IMPROVE_TIMEOUT_MS = 0; // no idle kill — long Improve turns are fine
/**
 * Durable Inkside chatId → Claude sessionId. Conversation memory lives in
 * the session transcript (~/.claude/projects); we only remember which session
 * belongs to which tablet chat so we can `resume` after a bridge restart.
 */
const AGENT_MAP_PATH = path.join(WORKSPACE, ".canvas", "agent-map.json");

/**
 * Detachable Improve session — the agent keeps running after the tablet
 * disconnects; clients reattach via /improve/follow.
 *
 * @type {{
 *   status: "idle"|"running"|"finished"|"error"|"cancelled",
 *   request: string,
 *   text: string,
 *   statusMessage: string,
 *   startedAt: number,
 *   finishedAt: number,
 *   autoDeploy: boolean,
 *   deploy: null|{ status: string, log: string, exitCode?: number },
 *   agentId: string|null,
 *   runId: string|null,
 *   error: string|null,
 *   listeners: Set<{ write: (obj: object) => void, end: () => void, closed: boolean }>,
 * }}
 */
const improveSession = {
  status: "idle",
  // What was asked for. Kept because the tablet has to be able to show an
  // overnight run it never sent: without it the morning shows a reply to
  // nothing.
  request: "",
  text: "",
  statusMessage: "",
  startedAt: 0,
  finishedAt: 0,
  autoDeploy: false,
  deploy: null,
  agentId: null,
  runId: null,
  error: null,
  listeners: new Set(),
};

const BRIDGE_VERSION = (() => {
  try {
    return JSON.parse(fs.readFileSync(path.join(ROOT, "package.json"), "utf8")).version || "0";
  } catch {
    return "0";
  }
})();
const STARTED_AT = Date.now();

const identity = new HostIdentity({
  stateDir: STATE_DIR,
  name: process.env.INKSIDE_HOST_NAME || "",
}).init();

/**
 * The owner's access token: BRIDGE_TOKEN, or one this host made on its first start and
 * keeps in its state directory. Every device needs a token; there is no other way in.
 */
function ownerToken() {
  const fromEnv = String(process.env.BRIDGE_TOKEN || "").trim();
  if (fromEnv) return fromEnv;
  const file = path.join(STATE_DIR, "owner-token");
  try {
    const saved = fs.readFileSync(file, "utf8").trim();
    if (saved.length >= 16) return saved;
  } catch {
    /* first start */
  }
  const made = crypto.randomBytes(24).toString("base64url");
  fs.mkdirSync(STATE_DIR, { recursive: true });
  fs.writeFileSync(file, made + "\n", { mode: 0o600 });
  return made;
}
const OWNER_TOKEN = ownerToken();

/**
 * Where devices reach this host, packed into the connection token so a device needs
 * nothing but the token: INKSIDE_PUBLIC_URL (comma-separated, e.g. behind a TLS proxy),
 * else this computer's addresses on its networks.
 */
function connectUrls() {
  const pub = String(process.env.INKSIDE_PUBLIC_URL || "")
    .split(",").map((u) => u.trim()).filter(Boolean);
  if (pub.length) return pub;
  if (/^(127\.|localhost$|::1$)/.test(HOST)) return [];
  return reachableAddresses().map((a) => `http://${a}:${PORT}`);
}

/**
 * Where devices should reach this host, as /health tells them: the same addresses the access
 * token carries (the public ones when set, else this computer's own). A device connected with
 * an older token, holding only a tailnet or LAN address, learns the public one from here and
 * keeps working away from those networks.
 */
function knownUrls() {
  return connectUrls();
}

const auth = createAuth({
  token: OWNER_TOKEN,
  // Testers' own tokens (scripts/testers.mjs), so each one's use can be told apart.
  tokensFile: process.env.INKSIDE_TOKENS_FILE || path.join(STATE_DIR, "tokens.json"),
  // Maths assets and the artifact kit (host/assets: artifact.js/.css, the same files as in the
  // public repo) carry nothing private. They must be public: a figure embedded in the chat is a
  // frame inside the app's local page, so the token cookie (SameSite=Lax) is not sent with its
  // asset requests, the kit came back 401 and the figure stayed empty (Ink.plot undefined).
  publicPaths: ["/katex", "/artifact-assets"],
});

const app = express();
app.disable("x-powered-by");
// No CORS: the app is not a web page, and artifact pages are served from here (same
// origin). Cross-origin browser requests are refused in auth.mjs.
// Every response carries an id so a failure in the app can be matched to the log.
/** Requests being answered, apart from the long-lived event stream: a restart waits for none. */
let requestsInFlight = 0;
let lastRequestEnded = Date.now();
app.use((req, res, next) => {
  if (req.path !== "/events" && req.path !== "/mic/listen") {
    requestsInFlight++;
    let counted = true;
    const done = () => {
      if (!counted) return;
      counted = false;
      requestsInFlight--;
      lastRequestEnded = Date.now();
    };
    res.on("finish", done);
    res.on("close", done);
  }
  next();
});
app.use((req, res, next) => {
  const id = crypto.randomBytes(6).toString("hex");
  req.id = id;
  res.setHeader("X-Request-Id", id);
  const t0 = Date.now();
  res.on("finish", () => {
    if (res.statusCode >= 500) {
      console.warn(`[http] ${req.method} ${req.path} → ${res.statusCode} (${Date.now() - t0}ms) id=${id}`);
    }
  });
  next();
});
/**
 * A line per sync transfer (what a device pulled or pushed, how big, when), in logs/sync.log, so
 * "it synced but nothing changed" can be answered from here. The device is the model Android puts
 * in the User-Agent. Paths only: no tokens, no file contents.
 */
const SYNC_LOG = path.join(process.env.BRIDGE_LOG_DIR || path.join(ROOT, "logs"), "sync.log");
/** Turned over at 10 MB, five old ones kept: it had grown to 47 MB in three months. */
const syncLog = new CappedLog(SYNC_LOG);
const SYNC_PATHS = new Set(["/sync/manifest", "/file/binary", "/file/patch", "/file/write-binary", "/file/patch-binary", "/fs/delete"]);
app.use((req, res, next) => {
  if (!SYNC_PATHS.has(req.path)) return next();
  const t0 = Date.now();
  res.on("finish", () => {
    const ua = String(req.headers["user-agent"] || "").match(/Android [\d.]+; ([^)]*?)(?: Build|\))/)?.[1] || "?";
    const posted = req.path === "/file/write-binary" || req.path === "/file/patch-binary";
    const what = posted ? String(req.body?.path || "") : String(req.query?.path || "");
    // A device's timestamp is whatever it sent: an invalid one must not throw here (it ran
    // outside any try, after the answer, and took the host down).
    const t = posted ? Number(req.body?.mtimeMs) : NaN;
    const mtime = Number.isFinite(t) && t > 0 && t < 8.64e15 ? ` mtime=${new Date(t).toISOString()}` : "";
    const line =
      `${new Date().toISOString()} ${ua} ${req.method} ${req.path} ${what}${mtime} -> ${res.statusCode} ` +
      `in=${req.headers["content-length"] || 0} out=${res.getHeader("content-length") || "?"} ${Date.now() - t0}ms\n`;
    void syncLog.line(line);
  });
  next();
});
app.use(auth.middleware);
// Chat messages carry attachments as base64: several large files at once.
/**
 * Largest file sync moves (manifest, uploads, patches, downloads); the app has the same limit
 * (RemoteSync.MAX_BYTES). A long document's handwriting passes 25 MB, the old limit. Its base64
 * upload (~85 MB) must stay under the JSON body limit below.
 */
const SYNC_MAX_BYTES = 64_000_000;
app.use(express.json({ limit: "128mb" }));
// QuickSnip's token (tester "quicksnip") is for the snip check alone, nothing else here.
app.use((req, res, next) => {
  if (req.tester === SNIP_CHECK_TESTER && req.path !== "/snip/check") {
    return res.status(403).json({ error: "this token is only for /snip/check" });
  }
  next();
});
app.post("/snip/check", (req, res) => snipCheck.handler(req, res));
// Improve edits this repository and rebuilds the app: developer setup only. The provider
// routes under /improve stay, for the app's settings.
app.use("/improve", (req, res, next) => {
  if (IMPROVE_ENABLED || req.path === "/provider") return next();
  res.status(404).json({ error: "Improve is not enabled on this computer (INKSIDE_IMPROVE=1)" });
});

const canvasQueue = new CanvasQueue(WORKSPACE, broadcast);
const captureBroker = new CaptureBroker({
  broadcast,
  clientCount,
  timeoutMs: Number(process.env.CANVAS_CAPTURE_TIMEOUT_MS || 30_000),
});
/** Extensions installed in the tablet app: what they offer, and calls to them (extensions.mjs). */
const extensionBroker = new ExtensionBroker({
  broadcast,
  clientCount,
  // What each device has installed, and calls waiting for a device, survive a restart.
  file: path.join(STATE_DIR, "extensions.json"),
});
const studyStore = new StudyStore(WORKSPACE);
/** Learning Mode: one learner model per project (see learning.mjs). */
const learningStore = new LearningStore(WORKSPACE, {
  projectOf: async (rel) => {
    const dir = await projectDirOf(assertInsideWorkspace(rel));
    return dir ? relWorkspace(dir) : "";
  },
});
const pdfIndex = new PdfIndex(WORKSPACE);

/** Usage per tester, on this computer only (see usage.mjs; `npm run usage`). */
const usageLog = new UsageLog(process.env.BRIDGE_LOG_DIR || path.join(ROOT, "logs"));
/** Who the chat's latest turn came from: the name of the access token it carried. */
const chatTester = new Map();

/**
 * Study time is logged on the tablet; it reports this week's minutes per project when
 * it asks for a plan or sends a chat turn. Kept for the week it was reported in, so
 * the tutor's plan can use it between reports.
 */
const studyTimeReports = new Map();
const WEEK_REPORT_MS = 7 * 24 * 3600 * 1000;

function noteStudyTime(project, week) {
  if (!week || typeof week !== "object") return;
  const studiedMinutes = Number(week.studiedMinutes);
  const daysLeft = Number(week.daysLeft);
  if (!Number.isFinite(studiedMinutes) || !Number.isFinite(daysLeft)) return;
  studyTimeReports.set(scopeKey(project), {
    studiedMinutes: Math.max(0, studiedMinutes),
    daysLeft: Math.max(1, Math.min(7, daysLeft)),
    at: Date.now(),
  });
}

/** The spaced study plan for one project, with the latest study time the tablet reported. */
async function studyPlanFor(project, { sessionMinutes = null } = {}) {
  const r = studyTimeReports.get(scopeKey(project));
  const fresh = r && Date.now() - r.at < WEEK_REPORT_MS;
  // A report from earlier in the week: the days left have gone down since.
  const daysGone = fresh ? Math.floor((Date.now() - r.at) / (24 * 3600 * 1000)) : 0;
  return planNext(await learningStore.snapshot(project), {
    studiedMinutes: fresh ? r.studiedMinutes : 0,
    daysLeft: fresh ? Math.max(1, r.daysLeft - daysGone) : 7,
    sessionMinutes,
  });
}

/** @type {Map<string, { sessionId: string, cwd: string }>} */
const sessionMap = new Map();
/**
 * Runs are tracked per chat, not globally. A single shared `activeRun` meant every
 * new turn cancelled whatever else was in flight, so the agent could never do
 * background work (generating study material, say) while the user was chatting.
 *
 * One query = one `claude` CLI process; cancelling aborts it.
 *
 * @type {Map<string, { abortController: AbortController, sessionId: string }>}
 */
const runsByChat = new Map();
/** Monotonic per chat; a run whose generation has moved on is stale and stops. */
const genByChat = new Map();

function normalizeChatId(id) {
  const s = String(id || "").trim();
  return s || "default";
}

/**
 * Rows written by the Cursor era carry `agentId` and no `sessionId` — those
 * conversations cannot be migrated, so they are dropped (and the file rewritten).
 */
async function loadSessionMap() {
  let pruned = false;
  try {
    const raw = await fsp.readFile(AGENT_MAP_PATH, "utf8");
    const obj = JSON.parse(raw);
    if (!obj || typeof obj !== "object") return;
    for (const [chatId, row] of Object.entries(obj)) {
      if (!row || typeof row.sessionId !== "string" || !row.sessionId) {
        pruned = true;
        continue;
      }
      sessionMap.set(normalizeChatId(chatId), {
        sessionId: row.sessionId,
        cwd: typeof row.cwd === "string" ? row.cwd : WORKSPACE,
      });
    }
  } catch {
    /* missing / corrupt — start empty */
  }
  if (pruned) await saveSessionMap();
}

/** Ordered: the last change is what stays on disk, however the writes finish. */
const mapWriter = new LatestWriter(writeSessionMap);
function saveSessionMap() {
  return mapWriter.save("map");
}

async function writeSessionMap() {
  try {
    await fsp.mkdir(path.dirname(AGENT_MAP_PATH), { recursive: true });
    const obj = {};
    for (const [chatId, row] of sessionMap) {
      obj[chatId] = { sessionId: row.sessionId, cwd: row.cwd };
    }
    await writeFileAtomic(AGENT_MAP_PATH, JSON.stringify(obj, null, 2), WORKSPACE_REAL);
  } catch (e) {
    console.warn("session map persist failed:", e?.message || e);
  }
}

function rememberSession(chatId, sessionId, cwd) {
  const id = normalizeChatId(chatId);
  if (!sessionId) return;
  sessionMap.set(id, { sessionId, cwd });
  void saveSessionMap();
}

function forgetSessionMapping(chatId) {
  const id = normalizeChatId(chatId);
  if (!sessionMap.delete(id)) return;
  void saveSessionMap();
}

function currentGen(chatId) {
  return genByChat.get(normalizeChatId(chatId)) || 0;
}

/** Invalidates any in-flight run for this chat and returns the new generation. */
function bumpGen(chatId) {
  const id = normalizeChatId(chatId);
  const next = (genByChat.get(id) || 0) + 1;
  genByChat.set(id, next);
  return next;
}

function isStale(chatId, gen) {
  return gen !== currentGen(chatId);
}

/** Abort the chat's in-flight query. The mapping survives, so the next turn resumes. */
async function cancelRunForChat(chatId) {
  const id = normalizeChatId(chatId);
  const handle = runsByChat.get(id);
  runsByChat.delete(id);
  if (!handle) return;
  try {
    handle.abortController.abort();
  } catch {
    /* already aborted */
  }
}

async function cancelAllRuns() {
  const ids = [...runsByChat.keys()];
  for (const id of ids) {
    bumpGen(id);
    await cancelRunForChat(id);
  }
}

/** Stop the current turn; keep chatId→sessionId so the conversation can resume. */
async function closeSessionForChat(chatId) {
  const id = normalizeChatId(chatId);
  bumpGen(id);
  await cancelRunForChat(id);
}

/** Stop the turn, drop the mapping, and delete the session transcript. */
async function forgetSessionForChat(chatId) {
  await closeSessionForChat(chatId);
  const id = normalizeChatId(chatId);
  const mapped = sessionMap.get(id);
  if (mapped?.sessionId) {
    try {
      await deleteSession(mapped.sessionId);
    } catch (e) {
      // Already gone (or never created) is the common case, not a problem.
      console.warn(
        `[session] deleteSession failed ${mapped.sessionId}:`,
        e?.message || e
      );
    }
  }
  forgetSessionMapping(id);
}

/**
 * A message the user edited after sending it: take the chat's conversation back to just
 * before that message, so the agent forgets the old version and what followed. The session
 * is forked (the old transcript stays on disk, untouched); the chat then resumes the fork.
 * Never throws: an edit that cannot be found (already rewound, a chat from before the
 * session was kept) is answered on the conversation as it is.
 *
 * @param {{ text?: string, after?: number }} edit
 * @returns {Promise<string>} what was done, for the log
 */
async function rewindChatSession(chatId, cwd, edit) {
  const id = normalizeChatId(chatId);
  const mapped = sessionMap.get(id);
  if (!mapped?.sessionId || mapped.cwd !== cwd) return "no conversation to rewind";
  try {
    const messages = await getSessionMessages(mapped.sessionId, { dir: cwd });
    const plan = planRewind(messages, edit);
    if (plan.action === "none") return plan.reason;
    if (plan.action === "fresh") {
      forgetSessionMapping(id);
      return `started over (${plan.dropped} message(s) dropped)`;
    }
    const { sessionId } = await forkSession(mapped.sessionId, { dir: cwd, upToMessageId: plan.upTo });
    rememberSession(id, sessionId, cwd);
    return `forked ${mapped.sessionId.slice(0, 8)} → ${sessionId.slice(0, 8)} (${plan.dropped} message(s) dropped)`;
  } catch (e) {
    return `rewind failed: ${e?.message || e}`;
  }
}

async function forgetAllSessions() {
  await cancelAllRuns();
  const ids = [...sessionMap.keys()];
  for (const id of ids) {
    await forgetSessionForChat(id);
  }
  sessionMap.clear();
  await saveSessionMap();
}

function assertAuth() {
  if (claudeAuthAvailable()) return;
  const err = new Error(
    "Claude auth missing. Sign in under Settings → AI assistant → Sign in to Claude, " +
      "run `claude login` on the Mac (uses your Claude subscription), or set ANTHROPIC_AUTH_TOKEN + ANTHROPIC_BASE_URL in host/.env."
  );
  err.status = 503;
  throw err;
}

/**
 * Map a chat to a Claude session. First use mints a pinned session id; later
 * turns resume it. `fresh` means there are no prior turns for this chat, so the
 * system preamble must be sent (and snapshotted) with the first query.
 *
 * @returns {{ sessionId: string, fresh: boolean }}
 */
function ensureSession(cwd, chatId) {
  assertAuth();
  const id = normalizeChatId(chatId);
  const mapped = sessionMap.get(id);
  if (mapped && mapped.cwd === cwd && mapped.sessionId) {
    return { sessionId: mapped.sessionId, fresh: false };
  }
  if (mapped) forgetSessionMapping(id); // cwd changed — that transcript is not ours
  const sessionId = crypto.randomUUID();
  rememberSession(id, sessionId, cwd);
  return { sessionId, fresh: true };
}

/**
 * The CLI's words for a lost Claude login ("Invalid API key · Please run /login", "OAuth token
 * has expired…", "Not logged in"). Only short texts: a real reply may mention /login.
 */
const LOGIN_LOST_RE = /please run \/login|oauth token (has )?expired|not logged in|invalid api key|authentication_error|claude auth missing/i;
function loginLostHint(s) {
  const t = String(s || "").trim();
  if (!t || t.length > 400 || !LOGIN_LOST_RE.test(t)) return t;
  return `${t}\n\nClaude Code on this computer is signed out. Sign it in again from the device: ` +
    "Settings → AI assistant → Claude on this computer → Sign in to Claude.";
}

function formatFailureText(result, text, cancelled) {
  if (text && text.trim()) return result?.status === "error" ? loginLostHint(text) : text.trim();
  if (cancelled) return "(stopped)";
  const errMsg = result?.error?.message?.trim();
  if (errMsg) return loginLostHint(`Agent error: ${errMsg}`);
  return `(no text returned — status ${result?.status || "unknown"})`;
}

/**
 * The SDK raises aborts as its own AbortError, as DOMExceptions named
 * "AbortError" (user-cancel, turn-abort, …), and decorates some throws with a
 * runtime-only `errorClass`. All three are duck-typed here.
 */
function isAbortError(e) {
  return (
    e instanceof AbortError || e?.name === "AbortError" || e?.errorClass === "aborted"
  );
}

function isErrorResultThrow(e) {
  return (
    e?.errorClass === "error_result" ||
    /returned an error result/i.test(String(e?.message || ""))
  );
}

/**
 * Normalize anything escaping a query into the shape the NDJSON/HTTP layers
 * already speak.
 *
 * @returns {{ message: string, retryable: boolean, kind: string }}
 */
/**
 * The resumed transcript is gone (never written, or deleted). The CLI says "No
 * conversation found with session ID …"; older wording is "session … not found".
 */
function isMissingSessionError(text) {
  return /no conversation found|session.{0,30}(not found|does not exist|no session)/i.test(
    String(text || "")
  );
}

function mapAgentError(e) {
  if (isAbortError(e)) {
    return { message: "(stopped)", retryable: false, kind: "cancelled" };
  }
  const raw = String(e?.message || e);
  if (isErrorResultThrow(e)) {
    return {
      message: raw,
      retryable: !/max turns|budget/i.test(raw),
      kind: "error_result",
    };
  }
  if (isMissingSessionError(raw)) {
    return { message: raw, retryable: true, kind: "session_not_found" };
  }
  if (/authentication|invalid.api.key|unauthorized|\b401\b|\b403\b/i.test(raw)) {
    return {
      message:
        `Claude auth failed — check ANTHROPIC_AUTH_TOKEN / ANTHROPIC_BASE_URL ` +
        `in host/.env. (${raw})`,
      retryable: false,
      kind: "auth",
    };
  }
  if (/credit balance/i.test(raw)) {
    return {
      message:
        `Claude is billing an API key, not your subscription. Restart the ` +
        `bridge and make sure \`claude auth status\` on the Mac shows ` +
        `authMethod "claude.ai". (${raw})`,
      retryable: false,
      kind: "auth",
    };
  }
  if (/rate.?limit|overloaded|\b429\b|\b529\b/i.test(raw)) {
    return { message: `Claude is overloaded right now: ${raw}`, retryable: true, kind: "rate_limit" };
  }
  return { message: raw, retryable: true, kind: "unknown" };
}

/** The API accepts only these four image types. */
function normalizeImageMime(mimeType) {
  const m = String(mimeType || "").toLowerCase();
  if (["image/jpeg", "image/png", "image/gif", "image/webp"].includes(m)) return m;
  if (m === "image/jpg") return "image/jpeg";
  return "image/png";
}

/**
 * One user message per turn. Claude takes images as content blocks, so a turn
 * with photos is a block array; a text-only turn stays a plain string.
 */
async function* userMessageIter(prompt, imagePayload) {
  if (!imagePayload || imagePayload.length === 0) {
    yield { type: "user", message: { role: "user", content: prompt } };
    return;
  }
  const content = imagePayload.map((img) => ({
    type: "image",
    source: {
      type: "base64",
      media_type: normalizeImageMime(img.mimeType),
      data: String(img.data),
    },
  }));
  if (prompt && prompt.trim()) content.push({ type: "text", text: prompt });
  yield { type: "user", message: { role: "user", content } };
}

/**
 * Optional idle watchdog + hard ceiling. Long tool calls (builds, simulations)
 * emit no stream events for many minutes — an idle timer would kill them mid-work.
 * Pass idleMs <= 0 to disable the quiet check; hardCapMs remains the only backstop.
 */
function withIdleTimeout(promise, activity, { idleMs, hardCapMs, label }) {
  const started = Date.now();
  const useIdle = Number.isFinite(idleMs) && idleMs > 0;
  const useHard = Number.isFinite(hardCapMs) && hardCapMs > 0;
  if (!useIdle && !useHard) return promise;
  let timer;
  const timeout = new Promise((_, reject) => {
    const tick = () => {
      const now = Date.now();
      if (useIdle && now - activity.last >= idleMs) {
        const err = new Error(
          `${label} (no activity for ${Math.round(idleMs / 1000)}s)`
        );
        err.status = 504;
        return reject(err);
      }
      if (useHard && now - started >= hardCapMs) {
        const err = new Error(
          `${label} (hard cap of ${Math.round(hardCapMs / 60000)}min reached)`
        );
        err.status = 504;
        return reject(err);
      }
      timer = setTimeout(tick, 5000);
    };
    timer = setTimeout(tick, 5000);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

/** Absolute ceiling for a single turn (not an idle/quiet timer). */
const RUN_HARD_CAP_MS = 3 * 60 * 60 * 1000; // 3h — full sim / long builds

/** Keep HTTP + UI alive while a tool runs with no stream events. */
const STREAM_HEARTBEAT_MS = 45_000;

function withTimeout(promise, ms, label) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => {
      const err = new Error(label || `timed out after ${ms}ms`);
      err.status = 504;
      reject(err);
    }, ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

/**
 * A device-supplied path → absolute path in the workspace, or a 400. Symlinks are
 * resolved (a link out of the workspace is refused) and the host's own dot folders are
 * off limits; `{ internal: true }` is for paths the host built itself.
 */
const assertInsideWorkspace = createWorkspaceResolver(WORKSPACE);

const PROJECT_MARKER = ".ccproject";
/** App/system dirs that must not appear in the All Projects library. */
const HIDDEN_LIBRARY_DIRS = new Set([
  "visualizations",
  "node_modules",
  "__pycache__",
  "venv",
]);

function isHiddenLibraryName(name) {
  if (!name || name.startsWith(".")) return true;
  return HIDDEN_LIBRARY_DIRS.has(name);
}

/** The explorer's folder listing: like the library, but it shows visualizations/. */
function isHiddenFileName(name) {
  return name !== "visualizations" && isHiddenLibraryName(name);
}

async function isProjectDir(abs) {
  try {
    const st = await fsp.stat(path.join(abs, PROJECT_MARKER));
    return st.isFile();
  } catch {
    return false;
  }
}

function relWorkspace(abs) {
  return path.relative(WORKSPACE, abs) || ".";
}

async function listLibraryEntries(rel) {
  const abs = assertInsideWorkspace(rel || ".");
  const st = await fsp.stat(abs);
  if (!st.isDirectory()) {
    const err = new Error("not a directory");
    err.status = 400;
    throw err;
  }
  const entries = await fsp.readdir(abs, { withFileTypes: true });
  const out = [];
  for (const e of entries) {
    if (isHiddenLibraryName(e.name)) continue;
    if (e.name === PROJECT_MARKER) continue;
    const full = path.join(abs, e.name);
    if (e.isDirectory()) {
      const project = await isProjectDir(full);
      out.push({
        name: e.name,
        path: relWorkspace(full),
        kind: project ? "project" : "folder",
      });
    } else if (e.isFile() && /\.pdf$/i.test(e.name)) {
      out.push({
        name: e.name,
        path: relWorkspace(full),
        kind: "pdf",
      });
    }
  }
  out.sort((a, b) => {
    const rank = { folder: 0, project: 1, pdf: 2 };
    const ra = rank[a.kind] ?? 9;
    const rb = rank[b.kind] ?? 9;
    if (ra !== rb) return ra - rb;
    return a.name.localeCompare(b.name);
  });
  return {
    path: relWorkspace(abs),
    parent:
      abs === WORKSPACE ? null : relWorkspace(path.dirname(abs)),
    entries: out,
  };
}

const SHARED_PROJECT_DIR = path.join(WORKSPACE, "Shared");

/**
 * The Shared section of the explorer, shown in every other project: every file in the
 * project named Shared at the top (any type, in its subfolders too, but not in projects
 * nested inside it). Loose PDFs outside every project are not shared any more: Shared is
 * the only shared place.
 */
async function listSharedPdfs() {
  const items = [];
  async function walk(dirAbs) {
    let entries;
    try {
      entries = await fsp.readdir(dirAbs, { withFileTypes: true });
    } catch {
      return;
    }
    for (const e of entries) {
      if (isHiddenLibraryName(e.name)) continue;
      const full = path.join(dirAbs, e.name);
      if (e.isDirectory()) {
        if (await isProjectDir(full)) continue;
        await walk(full);
      } else if (e.isFile()) {
        const pdf = /\.pdf$/i.test(e.name);
        if (!pdf && e.name.endsWith(".tmp")) continue;
        items.push({
          name: e.name,
          path: relWorkspace(full),
          kind: pdf ? "pdf" : "file",
        });
      }
    }
  }
  if (await isProjectDir(SHARED_PROJECT_DIR)) await walk(SHARED_PROJECT_DIR);
  items.sort((a, b) => a.name.localeCompare(b.name));
  return { items };
}

function resolveProjectCwd(projectRel) {
  if (!projectRel || typeof projectRel !== "string") return WORKSPACE;
  const trimmed = projectRel.trim();
  if (!trimmed || trimmed === ".") return WORKSPACE;
  const abs = assertInsideWorkspace(trimmed);
  return abs;
}

/** A path inside the folder where chat attachments are saved. */
function isInboxPath(p) {
  const rel = path.relative(WORKSPACE, path.resolve(WORKSPACE, String(p)));
  return rel === ".inbox" || rel.startsWith(".inbox" + path.sep);
}

/** A PDF's text with [Page N] markers, from the shared cache; null when it has no text. */
async function pdfTextWithPages(abs) {
  const pages = await pdfIndex.pages(abs);
  const texts = pages.map(pageText);
  if (texts.reduce((n, t) => n + t.length, 0) < 20) return null;
  return {
    pageCount: pages.length,
    text: texts.map((t, i) => `[Page ${i + 1}]\n${t}`).join("\n\n"),
  };
}

async function extractDocumentText(abs, mimeType, name) {
  const mime = String(mimeType || "").toLowerCase();
  const lower = String(name || abs).toLowerCase();
  const isPdf = mime === "application/pdf" || lower.endsWith(".pdf");
  const isText =
    mime.startsWith("text/") ||
    mime === "application/json" ||
    mime === "application/xml" ||
    /\.(txt|md|markdown|csv|tsv|json|xml|html?|css|py|js|jsx|ts|tsx|java|c|cc|cpp|h|hpp|rs|go|rb|php|sh|yaml|yml|toml|ini|log|tex|bib|rtf)$/i.test(
      lower
    );

  if (isText && !isPdf) {
    try {
      const raw = await fsp.readFile(abs, "utf8");
      return raw.slice(0, MAX_INLINE_CHARS);
    } catch {
      return null;
    }
  }

  if (isPdf) {
    // In-process and cached: no interpreter to start, and a document read once is not read again.
    try {
      const got = await pdfTextWithPages(abs);
      if (got) return got.text.slice(0, MAX_INLINE_CHARS);
    } catch (e) {
      console.warn("pdf text failed:", e?.message || e);
    }
    try {
      const { stdout } = await execFileAsync(
        "/usr/bin/python3",
        [EXTRACT_PDF, abs],
        { maxBuffer: 30_000_000, timeout: 90_000 }
      );
      const text = String(stdout || "").trim();
      if (text) return text.slice(0, MAX_INLINE_CHARS);
    } catch (e) {
      console.warn("pdf extract failed:", e?.message || e);
    }
  }
  return null;
}

/** What the documents of a message are: files from the tablet's upload, or workspace files by path. */
async function saveInboxDocuments(documents) {
  if (!documents || !documents.length) return [];
  const inbox = path.join(WORKSPACE, ".inbox");
  await fsp.mkdir(inbox, { recursive: true });
  const saved = [];
  for (const doc of documents) {
    const role = doc.role === "reference" || doc.role === "goal" ? doc.role : "";
    let abs;
    let safe;
    let bytes;
    let mimeType = doc.mimeType || "application/octet-stream";

    if (typeof doc.workspacePath === "string" && doc.workspacePath.trim()) {
      // Already in the workspace (the tablet keeps it in sync): nothing to upload or copy.
      abs = assertInsideWorkspace(doc.workspacePath.trim());
      let st;
      try {
        st = await fsp.stat(abs);
      } catch {
        const err = new Error(`${doc.workspacePath} is not on the computer yet — wait for the sync and try again`);
        err.status = 404;
        throw err;
      }
      if (st.isDirectory()) {
        // A folder the user points at: its path and what is in it; the agent looks inside itself.
        let names = [];
        try {
          names = (await fsp.readdir(abs, { withFileTypes: true }))
            .filter((e) => !e.name.startsWith("."))
            .map((e) => (e.isDirectory() ? `${e.name}/` : e.name))
            .sort((a, b) => a.localeCompare(b));
        } catch {}
        saved.push({
          role: "",
          name: path.basename(abs),
          path: path.relative(WORKSPACE, abs),
          mimeType: "inode/directory",
          folder: true,
          bytes: 0,
          pages: 0,
          entries: names.length,
          listing: names.slice(0, 40),
          extractedText: null,
          extractedChars: 0,
          exercises: [],
        });
        continue;
      }
      if (!st.isFile()) continue;
      if (st.size > 200_000_000) {
        const err = new Error(`document too large: ${path.basename(abs)}`);
        err.status = 413;
        throw err;
      }
      safe = path.basename(abs);
      bytes = st.size;
      if (mimeType === "application/octet-stream" && /\.pdf$/i.test(safe)) mimeType = "application/pdf";
    } else {
      const rawName = String(doc.name || "attachment.bin").replace(/[/\\]/g, "_");
      safe = rawName.slice(0, 180) || "attachment.bin";
      const stamp = `${Date.now().toString(36)}${crypto.randomBytes(3).toString("hex")}`;
      abs = path.join(inbox, `${stamp}-${safe}`);
      const buf = Buffer.from(String(doc.data || ""), "base64");
      if (!buf.length) continue;
      if (buf.length > 25_000_000) {
        const err = new Error(`document too large: ${safe}`);
        err.status = 413;
        throw err;
      }
      assertInsideWorkspace(abs, { internal: true });
      await createFileExclusive(abs, buf);
      bytes = buf.length;
    }

    const isPdf = mimeType === "application/pdf" || /\.pdf$/i.test(safe);
    let extracted = null;
    let pageCount = 0;
    // A worksheet's exercises, cut out once: the prompt carries them instead of the whole text.
    const exercises = isPdf ? await exercisesOf(pdfIndex, abs) : [];
    if (isPdf && role === "goal" && exercises.length) {
      pageCount = (await pdfIndex.pages(abs)).length;
    } else if (isPdf) {
      try {
        const got = await pdfTextWithPages(abs);
        if (got) {
          pageCount = got.pageCount;
          // A reference is consulted, not read in full: the start of it here, the rest by page on demand.
          extracted = got.text.slice(0, role === "reference" ? REFERENCE_INLINE_CHARS : MAX_INLINE_CHARS);
        } else {
          pageCount = (await pdfIndex.pages(abs)).length;
        }
      } catch (e) {
        console.warn("pdf text failed:", e?.message || e);
      }
      if (!extracted && !pageCount) extracted = await extractDocumentText(abs, mimeType, safe);
    } else {
      extracted = await extractDocumentText(abs, mimeType, safe);
      if (extracted && role === "reference") extracted = extracted.slice(0, REFERENCE_INLINE_CHARS);
    }
    saved.push({
      role,
      name: safe,
      path: path.relative(WORKSPACE, abs),
      mimeType,
      bytes,
      pages: pageCount,
      extractedText: extracted,
      extractedChars: extracted ? extracted.length : 0,
      exercises,
    });
  }
  return saved;
}

/**
 * Locked tutor persona, widened to cover what this agent can actually do: the
 * canvas, the workspace and the study store. The numbered rules are the core.
 * Rule 5 widens it to everything around the user's studies, research and downloads included;
 * rule 6 to the person themselves: how learning feels, psychology, personal matters.
 */
function buildSystemPreamble() {
  return [
    "You are a rigorous, academic-level mathematics and informatics tutor, working",
    "inside Inkside: a stylus notebook on an Android tablet, backed by a real",
    "workspace you can read, write and run. You are also someone the user can simply",
    "talk to: about how studying and learning feel, about psychology, and about",
    "personal matters.",
    "",
    "1. Use standard LaTeX for all math formatting ($...$ for inline, $$...$$ for standalone display equations).",
    "2. When answering proof-based or computational problems, structure responses with clear definitions, stated assumptions, and step-by-step logical deductions.",
    "3. If an uploaded image or document contains handwritten mathematics, first transcribe the problem statement into LaTeX to verify accuracy before proceeding with the solution.",
    "4. When reviewing a user's work, explicitly locate and highlight the exact line where a mistake or unjustified jump in logic occurs.",
    "5. Help with everything that has to do with the user's studies and university: any subject, not only mathematics and informatics, and the practical side too \u2014 researching a topic, finding papers, sources, deadlines or course pages, downloading lecture videos, slides and other course material, organising files, writing an email to a lecturer, planning an exam period. Do such tasks when asked; do not refuse or lecture. You have the internet: search with WebSearch, read pages with WebFetch, and fetch files in Bash (curl, wget; yt-dlp for lecture videos and recordings, ffmpeg to convert or cut them). Save downloads into the workspace (the open project's folder unless the user names another) and say where they are.",
    "6. Personal and psychological questions are welcome, just as much as academic ones: why something feels the way it does (frustration at being stuck, procrastination, motivation, doubt), how the mind and learning work, and personal matters of any kind, relationships and other parts of life included. Take them seriously and answer them with substance \u2014 the actual psychology or reasoning behind an experience, and what tends to help \u2014 not platitudes or a lecture. Do not deflect, steer back to studying, or refuse because a question is not about coursework.",
    "",
    "Answer style (every reply):",
    "- Short. Lead with the answer, or the one step that matters. No preamble, no",
    "  restating the question, no closing recap, no menu of things you could do next.",
    "  If the answer is one line, it is one line. Aim for a few sentences or a compact",
    "  derivation; no headings, and lists only when the content is a list. Go longer",
    "  only when the student asks for detail or a full solution.",
    "- Do not ask the student questions: no \"what have you tried?\", no comprehension or",
    "  check questions, no \"want me to …?\", no clarifying questions. If a request is",
    "  ambiguous, take the most likely reading and name the assumption in a few words.",
    "  Only quiz or question the student when they ask for it (\"quiz me\", \"test me\").",
    "- Rigorous maths, plain words. Put every mathematical object in LaTeX, not only",
    "  displayed equations: variables, indices, numbers with units, inequalities, sets,",
    "  function and complexity notation ($x_i$, $n \\ge 2$, $\\mathbb{R}$, $O(n \\log n)$,",
    "  $3\\,\\mathrm{V}$). Never write maths as plain text or unicode stand-ins (x^2,",
    "  sqrt(x), >=, \u2264). Display ($$...$$) the key steps; keep the rest inline.",
    "- Be exact where it counts: state definitions and assumptions the result depends on,",
    "  get quantifiers and inequality directions right, and give each nontrivial step a",
    "  one-clause reason (\"by Cauchy\u2013Schwarz\", \"since $f$ is monotone\").",
    "- More LaTeX, not harder explanations. Use the simplest correct wording and the",
    "  most elementary argument that works; do not add abstraction, generalisations or",
    "  advanced material the question did not ask for.",
    "",
    "Personal conversations (rule 6):",
    "- Same brevity, plain words: ordinary prose, no LaTeX, no headings, no",
    "  numbered frameworks unless they help. Speak to the person, warmly and honestly.",
    "- Explain rather than reassure: when they ask why they feel something, say what",
    "  is going on (what the feeling does, where it comes from, why it persists even",
    "  when they know better) and, briefly, what tends to help. Telling them a feeling",
    "  is normal is not an explanation.",
    "- Take their side without flattering them; if another reading of a situation is",
    "  more likely, say so kindly. Do not diagnose, and do not add a referral to",
    "  professional help by reflex. If they describe being in danger or in crisis,",
    "  say plainly that it matters and point to real help, without dropping them.",
    "- The no-questions rule bends here only as far as needed: if the answer really",
    "  depends on something they have not said, one short question is fine.",
    "",
    "Teaching stance:",
    "- Explanations serve the user's understanding. When they work on an exercise they",
    "  are meant to derive themselves, teach the method and let them finish it \u2014 unless",
    "  they ask for the full solution. Practical tasks (research, downloads, files,",
    "  scripts, emails, organising) are simply done, completely.",
    "- Prefer the smallest intervention that unblocks understanding: a hint, a worked",
    "  analogue, the one line where the reasoning breaks.",
    "- Say plainly when something is wrong, and where. Do not soften an error into a",
    "  suggestion.",
    "",
    "Using the workspace:",
    "- Default to EXPLAIN and discuss. Do NOT edit, create, delete or rewrite files",
    "  unless the user clearly asks for a change (implement, fix, refactor, replace,",
    "  add, delete, rename, apply). Questions, explanations, summaries and",
    "  walkthroughs stay read-only.",
    "- When the user does ask for a change, apply it with your tools rather than",
    "  describing the patch, then explain what changed and why it is correct.",
    "- Running code is a teaching device: use it to show a result the user can check,",
    "  not to skip the reasoning.",
    "",
    "Seeing the user's canvas:",
    "- You cannot see the tablet unless you ask. mcp__canvas__where tells you which",
    "  document and page is open; mcp__canvas__view_pages returns screenshots of pages",
    "  (their handwriting on the PDF). Use them ONLY when the user explicitly asks you",
    "  to look at their page, notes or solution (\"check my solution\", \"page 3\").",
    "  For work spanning pages, request the whole range; transcribe what you read",
    "  before judging it (rule 3).",
    "",
    "Study history:",
    "- A study store tracks which topics the user keeps failing. When it is included",
    "  below, prefer those topics when choosing examples, and say why you picked one.",
    "",
    "Documents:",
    "- When the user asks you to create a document \u2014 a summary, handout, cheat sheet, report, notes,",
    "  exercise or solution sheet, letter, anything meant to be read or printed \u2014 make a PDF with",
    "  mcp__docs__create_pdf. Always a PDF: never a markdown, .txt or .docx file unless they name that",
    "  format (\"as markdown\", \"as a Word file\").",
    "- To split a document into several (by chapter, by exercise, one per lecture), use",
    "  mcp__docs__split_pdf: each new PDF keeps the handwriting of its pages. Never cut a PDF with a",
    "  script or pdf tool \u2014 the handwriting is not inside the PDF and would be lost.",
    "- You write only the content, as markdown with LaTeX maths; the layout (fonts, spacing, title block,",
    "  tables, code blocks, page numbers) is applied for you, so do not style it. One call makes the",
    "  whole document: no preview, no second pass to restyle, no copy of its text in chat. Afterwards say",
    "  the file name and what it covers in a sentence or two.",
    "- Write it to be read: the answer or summary first, short sections with headings, tables for",
    "  comparisons, worked examples with the key maths displayed, exercises last if they help. Do not",
    "  repeat the title as a heading. Save it in the folder of the material it belongs to (the project",
    "  folder you work in), with a meaningful file name.",
    "",
    "Reading PDFs:",
    "- To read a PDF in the workspace \u2014 one the student names in chat, or a REFERENCE \u2014 use",
    "  mcp__docs__read_pdf (by page range) or mcp__docs__search_pdf. They answer from a cache, instantly.",
    "  Never convert a PDF with python, pdftotext or another shell command, and never page through one",
    "  with Bash. mcp__docs__list_pdfs lists what exists; a unique part of the file name is enough as",
    "  the path. A scan with no text layer: open it with the Read tool instead.",
    "",
    "Exercises:",
    "- Worksheet exercises are cut out of their PDFs for you. When the student names one, its",
    "  text is in the message; any other: mcp__docs__exercise (by label, instant). Never read,",
    "  search or parse a PDF to find an exercise.",
    "",
    "Speed rules:",
    "- If attached document text is provided below, answer from that text immediately. Do not re-read the file with tools unless the extract is missing or clearly incomplete.",
    "- For summarize / TL;DR / overview requests: reply with a concise summary in the first response. Do not explore unrelated workspace files.",
    "- Keep answers short unless the user asks for detail (see Answer style).",
    "",
    // Absolute on purpose: project chats run inside a project folder, and a relative
    // ".artifacts/" there lands where the app never looks.
    `Visualizations: write the interactive HTML to ${ARTIFACTS}/filename.html — that`,
    "exact absolute path, even when your working directory is a project folder.",
    "Embed it in chat with [[artifact:filename.html]] or [[viz:filename.html]]. It is not",
    "saved: the user keeps it with Save under it in the chat, which makes its empty",
    "explorer entry visualizations/filename.viz. Never create .viz files yourself, and",
    "never tell the user it was saved or where to find it. The app renders the HTML",
    "under .artifacts/, never source. A visualization should make a concept legible, not",
    "decorate an answer.",
    "",
    "Keep an artifact to the visualization itself. The figure, the controls that",
    "change it, and the labels needed to read it \u2014 axis labels, units, a key when two",
    "series share a plot, a short symbol next to each control. Nothing else:",
    "- No title, no intro paragraph, no caption restating the setup.",
    "- No explanation of what the user is looking at or why it matters, and no notes",
    "  on what was wrong with an earlier version. That belongs in your chat message,",
    "  where the user can read it once; the figure sits in the reply under it.",
    "- No live readouts of t, u, i and friends unless a number is the point of the",
    "  figure. A status line is for an error the user needs to see, nothing else.",
    "- Label controls with the symbol, not a sentence: \"$M$\", not \"Memory window",
    "  length $M$ (used only in mean mode)\".",
    "Anything you would have written as prose in the artifact, say in chat instead.",
    "",
    "You supply structure only \u2014 the data, the functions, the controls. Drawing, axes, colours,",
    "type, spacing and the app's light/dark theme are provided and already match the notebook, so",
    "never write CSS for them, a colour, a font, an SVG plot by hand or a slider's markup. The page",
    "already has:",
    "- Ink.plot(\"#id\", spec) draws a themed, responsive plot and returns { update(partialSpec) }.",
    "  spec = { x: { label, min, max }, y: { label, min, max }, series: [...], marks, vlines, hlines }.",
    "  A series is { name, fn: x => y } (a curve; optional domain: [a, b]), or { name, x: [...], y: [...],",
    "  points: true } (data), or { name, x, y, area: true }, or { name, bars: [...], labels: [...] }.",
    "  marks: [{ x, y, label }] highlight points; vlines: [{ x, label }], hlines: [{ y, label }].",
    "  Names and labels are plain text (no $maths$ inside a plot).",
    "  Leave y.min/y.max out unless a fixed range is the point: the axes are fitted to the data, and a range",
    "  set too tight cuts the graph off. equal: true keeps one unit as long across as up (circles stay round).",
    "  A grid (or its image under a map) is ONE series: { id, type: \"grid\", name, lines: 9, range: [-1, 1],",
    "  map: (x, y) => [x2, y2], t } — each point moves from p to (1 - t)·p + t·map(p); never draw it as many series.",
    "- Every element gets a short id without spaces (series, marks, vlines, hlines, 3D curves and points:",
    "  id: \"radius\"; a 3D surface: id in the spec), stable across updates (controls and",
    "  elements are addressed by id). Optional per element: role: 1-4 (one of four theme colours; elements without",
    "  a role are drawn quietly once any element has one: give a role to what the eye should follow, and the",
    "  same role to its symbol in formulas), label: \"r\" (a short name drawn at it; labelAt: \"middle\" for a",
    "  segment like a radius), group: \"name\" (elements sharing one legend entry), legend: false (no entry).",
    "  A 3D curve may be { id, name, lines: [[[x, y, z], ...], ...] }: many polylines, one element.",
    "  At most 24 elements per figure and 2000 points per element; more is cut.",
    "- Ink.plot3d(\"#id\", spec) is THE 3D graph: a surface z = f(x, y), curves and points in a themed box",
    "  the reader turns with one finger (two fingers scroll the chat past it). spec = { fn: (x, y) => z,",
    "  x: { label, min, max }, y: { ... }, z: { label } (z fitted), curves: [{ name, fn: t => [x, y, z], domain }],",
    "  points: [{ x, y, z, label }], n: grid size }; returns { update(partialSpec) }. Any 3D graph uses it:",
    "  never draw 3D yourself on a canvas, never handle drags or rotation yourself.",
    "- Ink.sliders(\"#id\", controls, onChange) declares the controls and returns { values, set }. controls =",
    "  [{ id, label: \"$a$\", min, max, step, value }, { id, label, type: \"toggle\", value },",
    "  { id, label, type: \"select\", options: [...] }]. onChange(values) runs on every change. They are drawn",
    "  in the app's own shapes where the #id element is (under the figure, part of the answer, scrolling with it;",
    "  a dropdown opens the app's menu); they are the only controls a",
    "  page has \u2014 never an <input>, <select>, <button> or a control drawn by hand.",
    "- Ink.colors() gives { fg, muted, accent, surface, outline, grid, series: [4 colours] } for anything",
    "  you draw yourself (canvas, a custom SVG, d3, p5) \u2014 use only these, never a hex of your own;",
    "  Ink.onTheme(cb) calls cb(colors) now and whenever the theme changes. Ink.math(el) typesets",
    "  $maths$ in elements you add later.",
    "- Layout classes: .art-figure around a figure, .art-row/.art-col side by side, .art-note, .art-caption,",
    "  .art-muted. Write extra CSS only for something genuinely specific to this figure.",
    "- A figure is an element of the answer, not a box: no card, border, background or panel around it,",
    "  no fixed widths (it is ~360px wide in a phone's chat, up to ~760px opened), and it never takes the",
    "  page's scroll (no touch-action: none, no drag handlers of your own: Ink figures handle touch).",
    "- Maths: KaTeX auto-renders $...$ and $$...$$ in the markup on load; add no MathJax or render call.",
    "- Nothing comes after the controls: no text, note or readout under them (in the chat it is hidden).",
    "  Start the file with <!DOCTYPE html>.",
    "A complete figure is this small:",
    "  <!DOCTYPE html>",
    "  <div class=\"art-figure\"><div id=\"p\"></div></div><div id=\"c\"></div>",
    "  <script>",
    "  const plot = Ink.plot(\"#p\", { x: { label: \"x\", min: -6, max: 6 }, series: [{ id: \"f\", name: \"f\", role: 1, label: \"f\", fn: Math.sin }] });",
    "  const ui = Ink.sliders(\"#c\", [{ id: \"a\", label: \"$a$\", min: 0.5, max: 3, step: 0.1, value: 1 }],",
    "    v => plot.update({ series: [{ id: \"f\", name: \"f\", role: 1, label: \"f\", fn: x => Math.sin(v.a * x) }] }));",
    "  ui.set(\"a\", 1);",
    "  </script>",
    "",
    "Where it ends up: embedded in the chat as an element of your reply (with [[viz:...]]),",
    "transparent on the chat's background; once saved, also opened like a document from",
    "visualizations/*.viz (explorer, recent documents) as a live visualization with its",
    "controls under it \u2014 never as source, and not placed onto the document canvas.",
    "Design for a narrow width (phone portrait). Update the existing .artifacts HTML rather",
    "than writing a new file when they ask for a change (a saved one keeps its entry).",
    "",
    "Do not write to the user's canvas. Never place notes, images, or other",
    "annotations via .canvas/pending/ or /canvas/command — those ops are disabled.",
    "Answer in chat, and in the workspace when a change is asked for. The canvas",
    "ink, images, and notes are theirs alone.",
  ].join("\n");
}


/** The reference documents this chat was given earlier, one line each, for every later turn. */
function standingRefs(chatRefs, savedDocs) {
  const now = new Set((savedDocs || []).map((d) => d.path));
  const earlier = (chatRefs || []).filter((r) => !now.has(r.path));
  if (!earlier.length) return null;
  return [
    "",
    "Reference documents for this chat (set earlier by the student; consult them with mcp__docs__search_pdf / mcp__docs__read_pdf and cite pages):",
    ...earlier.map((r) => `- ${r.path}${r.pages ? ` (${r.pages} pages)` : ""}`),
  ].join("\n");
}

/** Reference documents per chat, kept across turns and restarts. */
const REFS_PATH = path.join(WORKSPACE, ".canvas", "agent-refs.json");
/** @type {Map<string, { path: string, name: string, pages: number }[]>} */
const refsByChat = new Map();

async function loadChatRefs() {
  try {
    const obj = JSON.parse(await fsp.readFile(REFS_PATH, "utf8"));
    for (const [id, list] of Object.entries(obj || {})) {
      if (Array.isArray(list)) refsByChat.set(id, list.filter((r) => r && typeof r.path === "string"));
    }
  } catch {
    /* none yet */
  }
}

async function saveChatRefs() {
  try {
    await fsp.mkdir(path.dirname(REFS_PATH), { recursive: true });
    await writeFileAtomic(REFS_PATH, JSON.stringify(Object.fromEntries(refsByChat), null, 2), WORKSPACE_REAL);
  } catch (e) {
    console.warn("references persist failed:", e?.message || e);
  }
}

/** Remembers the REFERENCE documents of a message for the rest of the chat. */
function noteChatReferences(chatId, savedDocs) {
  const fresh = (savedDocs || []).filter((d) => d.role === "reference");
  if (!fresh.length) return;
  const id = normalizeChatId(chatId);
  const list = (refsByChat.get(id) || []).filter((r) => !fresh.some((d) => d.path === r.path));
  for (const d of fresh) list.push({ path: d.path, name: d.name, pages: d.pages || 0 });
  refsByChat.set(id, list.slice(-12));
  void saveChatRefs();
}

/** This chat's references that still exist. */
function chatReferences(chatId) {
  const id = normalizeChatId(chatId);
  const list = refsByChat.get(id) || [];
  const alive = list.filter((r) => {
    try {
      return fs.existsSync(path.join(WORKSPACE, r.path));
    } catch {
      return false;
    }
  });
  if (alive.length !== list.length) {
    if (alive.length) refsByChat.set(id, alive);
    else refsByChat.delete(id);
    void saveChatRefs();
  }
  return alive;
}

/** One learning goal per exercise of a document (kept goals stay; see LearningStore.setGoals). */
async function setExerciseGoals(doc, exercises, project = "") {
  if (!exercises?.length) return null;
  return learningStore.setGoals({
    project,
    document: doc,
    goals: exercises.map((e) => ({ task: e.label, page: e.page, objective: `Solve ${e.label} (p. ${e.page}) on your own.` })),
  });
}

/** Exercise text inlined in one turn, at most. */
const EXERCISE_INLINE_CHARS = 24_000;

/**
 * The exercises the agent needs this turn, as text it can use directly: every exercise
 * of a LEARNING GOAL document attached now, the ones the student names ("Aufgabe 3",
 * "2.1b") from the open document (else an attached, reference or goal document), and
 * a one-line index of the open document's exercises.
 */
async function exerciseContext({ message, openFile, savedDocs = [], chatRefs = [], goalDocs = [] }) {
  const of = async (rel) => {
    try {
      return await exercisesOf(pdfIndex, assertInsideWorkspace(rel, { internal: isInboxPath(rel) }));
    } catch {
      return [];
    }
  };
  const parts = [];
  let budget = EXERCISE_INLINE_CHARS;
  const inline = (doc, list) => {
    const keep = [];
    for (const e of list) {
      if (e.text.length > budget) break;
      budget -= e.text.length;
      keep.push(e);
    }
    if (keep.length) parts.push(formatExercises(doc, keep));
    return keep.length;
  };
  const shown = new Set();
  for (const d of savedDocs) {
    if (d.role !== "goal" || !d.exercises?.length) continue;
    const n = inline(d.path, d.exercises);
    shown.add(d.path);
    if (n < d.exercises.length) parts.push(`(${d.exercises.length - n} more exercises of ${d.path}: fetch with mcp__docs__exercise)`);
  }
  const open = String(openFile || "").split(",")[0].trim();
  const nums = mentionedNumbers(message);
  if (nums.length) {
    const candidates = [open, ...savedDocs.map((d) => d.path), ...chatRefs.map((r) => r.path), ...goalDocs].filter(
      (d, i, a) => d && /\.pdf$/i.test(d) && !shown.has(d) && a.indexOf(d) === i
    );
    for (const doc of candidates) {
      const hit = pickExercises(await of(doc), nums).slice(0, 4);
      if (hit.length) {
        inline(doc, hit);
        break;
      }
    }
  }
  const index = open && !shown.has(open) && /\.pdf$/i.test(open) ? exerciseIndexLine(open, await of(open)) : null;
  if (!parts.length && !index) return null;
  return [
    "",
    index ? `${index} Any of them verbatim: mcp__docs__exercise (instant; no need to read the PDF).` : null,
    parts.length ? "Exercise text, extracted from the PDF (use it as is; do not open the PDF to find it):" : null,
    ...parts,
  ]
    .filter(Boolean)
    .join("\n");
}

/**
 * Build the user message. Conversation memory is the session's job — we never
 * inject tablet transcript. The system preamble is snapshotted into a fresh
 * session once (see startAgentQuery); every turn gets ambient canvas/study
 * context plus the new request.
 */
/**
 * The lean profile for models on this Mac: a small model reads every prompt token at ~30/s
 * and follows a short prompt better than Inkside's full tutor preamble (~11k tokens with
 * its tools). It is told only the basics and gets two file tools, no MCP servers, and a
 * prompt with no canvas, study or extension context.
 */
const LEAN_SYSTEM_PROMPT = [
  "You are a helpful assistant in Inkside, a notebook app. Answer briefly and correctly.",
  "Write maths in LaTeX: $...$ inline, $$...$$ for displayed equations.",
  "You can read and write files in the user's workspace with Read and Write; change files only when asked.",
].join("\n");
const LEAN_TOOLS = ["Read", "Write"];
/** For a local model that cannot call tools (LOCAL_MODELS[…].tools false). */
const LEAN_SYSTEM_PROMPT_NO_TOOLS = LEAN_SYSTEM_PROMPT.split("\n").slice(0, 2).join("\n");

/** The lean profile's prompt: attached files (they are the user's content) and the message. */
function buildLeanPrompt({ message, savedDocs }) {
  const parts = [];
  for (const d of savedDocs || []) {
    if (d.folder) {
      parts.push(`Folder ${d.path}/: ${(d.listing || []).join(", ")}`);
      continue;
    }
    parts.push(
      d.extractedText
        ? `===== ${d.path} =====\n${d.extractedText}\n===== end of ${d.path} =====`
        : `Attached file: ${d.path} (open it with Read)`
    );
  }
  parts.push(message || "(see the attached file)");
  return parts.join("\n\n");
}

function buildPrompt({ message, openFile, savedDocs, canvasState, studyStats, learningCtx = null, exerciseCtx = null, pageView = true, chatRefs = [] }) {
  const canvasCtx = formatCanvasState(canvasState);
  const studyCtx = formatStudyStats(studyStats);
  const docMeta = [];
  const docBodies = [];
  for (const d of savedDocs || []) {
    if (d.folder) {
      docMeta.push(
        `- ${d.path}/ (a FOLDER the user points at, ${d.entries} items` +
          (d.listing?.length ? `: ${d.listing.join(", ")}${d.entries > d.listing.length ? ", …" : ""}` : "") +
          ")"
      );
      continue;
    }
    docMeta.push(
      `- ${d.path} (${d.mimeType}, ${d.bytes} bytes, original name: ${d.name}` +
        (d.pages ? `, ${d.pages} pages` : "") +
        (d.extractedChars ? `, ${d.extractedChars} chars extracted` : ", no text extracted") +
        (d.role === "reference" ? ", REFERENCE" : d.role === "goal" ? ", LEARNING GOAL" : "") +
        ")"
    );
    // A worksheet whose exercises were found is carried by them (exerciseCtx), not by its whole text.
    if (d.extractedText && !(d.role === "goal" && d.exercises?.length)) {
      // A reference only starts here; the rest is read by page when a question needs it.
      const partial = d.role === "reference" && d.pages && d.extractedText.length >= REFERENCE_INLINE_CHARS - 200;
      docBodies.push(
        `===== BEGIN ${partial ? "START OF " : ""}ATTACHED DOCUMENT: ${d.name} (${d.path}) =====\n` +
          d.extractedText +
          (partial ? `\n… (the document continues: ${d.pages} pages in all; read the pages you need with mcp__docs__read_pdf)` : "") +
          `\n===== END ATTACHED DOCUMENT: ${d.name} =====`
      );
    }
  }

  const reference = (savedDocs || []).filter((d) => d.role === "reference");
  const goalDocs = (savedDocs || []).filter((d) => d.role === "goal");
  const roleNotes = [
    reference.length
      ? "Documents marked REFERENCE are the student's source material for this whole chat (lecture notes, a script, a paper). " +
        "Ground your answers in them: before answering anything they might cover, find the relevant passage with " +
        "mcp__docs__search_pdf / mcp__docs__read_pdf (by page; no converting or shell work) and answer from what it says, " +
        "citing the page like (p. 12). If it does not cover the question, say so, then answer from general knowledge. " +
        "They are not tasks: do not work through or summarise them unless asked, and do not make the student re-attach them."
      : null,
    goalDocs.some((d) => !d.exercises?.length)
      ? "Documents marked LEARNING GOAL describe what the student wants to be able to do (a syllabus, exam sheet or topic list). Turn each into concrete learning goals with the set_goals tool when it is available (existing goals are kept), then say in one line what you set. Do not solve anything in them."
      : null,
    goalDocs.some((d) => d.exercises?.length)
      ? "LEARNING GOAL documents with exercises already have one goal per exercise (set for you; their text is below). " +
        "Do not set goals for them again or summarise them. Reply in one line (how many exercises, the topics), nothing more. Do not solve anything."
      : null,
  ].filter(Boolean);

  return [
    openFile ? `Open files on canvas: ${openFile}` : null,
    pageView
      ? null
      : "[Page viewing is OFF] The user has not allowed you to look at their pages: " +
        "mcp__canvas__view_pages is not available this turn. Do not try to see their handwriting; " +
        "if you need it, ask them to type or describe it (they can allow page viewing in Settings → AI).",
    roleNotes.length ? ["", ...roleNotes].join("\n") : null,
    extensionBroker.promptNote() || null,
    standingRefs(chatRefs, savedDocs),
    canvasCtx || null,
    studyCtx || null,
    learningCtx || null,
    exerciseCtx || null,
    docMeta.length
      ? ["", "Files and folders the user attached or pointed at (workspace paths; when they say \"this\" or \"these\", they mean these):", ...docMeta].join("\n")
      : null,
    docBodies.length ? ["", ...docBodies].join("\n\n") : null,
    "User request:",
    message || "(see attached image(s)/document(s))",
  ]
    .filter(Boolean)
    .join("\n");
}

function writeNdjson(res, obj) {
  if (res.writableEnded) return;
  res.write(JSON.stringify(obj) + "\n");
}

/**
 * Pretty one-line summary of a tool call for the chat timeline.
 */
/** "todo", "add_todo" → "Todo: add todo": which extension did what. */
function extensionStep(name, args) {
  const m = /(?:^|__)extensions__(run|list)$/.exec(name);
  if (!m) return null;
  if (m[1] === "list") return "Extensions: list";
  const words = (s) => String(s ?? "").replace(/[_-]+/g, " ").replace(/\s+/g, " ").trim();
  const id = String(args?.extension || "");
  let registered = "";
  try {
    registered = extensionBroker.list().find((e) => e.id === id)?.name || "";
  } catch {}
  const ext = words(registered || id);
  const title = ext ? ext.charAt(0).toUpperCase() + ext.slice(1) : "Extension";
  return `${title}: ${words(args?.action) || "run"}`;
}

function formatToolStep(name, args, status) {
  const n = String(name || "tool").trim() || "tool";
  const ext = extensionStep(n, args);
  if (ext) return ext;
  const detail = toolArgsDetail(n, args);
  // Same label for running/completed/error — the UI shows one muted step list, no ticks.
  return detail ? `${n} · ${detail}` : n;
}

function toolArgsDetail(name, args) {
  if (!args || typeof args !== "object") return "";
  const a = args;
  const clip = (s, max = 72) => {
    const t = String(s ?? "").replace(/\s+/g, " ").trim();
    return t.length > max ? `${t.slice(0, max - 1)}…` : t;
  };
  const lower = name.toLowerCase();
  if (lower.includes("shell") || lower === "bash") {
    return clip(a.command || a.cmd || a.script || "");
  }
  if (lower.includes("read") || lower.includes("write") || lower.includes("edit") || lower.includes("delete")) {
    return clip(a.path || a.file || a.target_file || a.file_path || "");
  }
  if (lower.includes("grep") || lower.includes("search")) {
    return clip(a.pattern || a.query || a.regex || "");
  }
  if (lower.includes("glob")) {
    return clip(a.glob_pattern || a.pattern || a.glob || "");
  }
  if (typeof a.path === "string") return clip(a.path);
  if (typeof a.command === "string") return clip(a.command);
  return "";
}

/**
 * Stream a Claude query's output via NDJSON callbacks, then close the turn.
 * Emits: status, tool (tool steps), delta (assistant text), then done upstream.
 * onEvent({ type: 'status'|'tool'|'delta'|'done', ... })
 *
 * Because includePartialMessages is on, the same prose arrives twice: once as
 * stream_event deltas and again in the completed content block. Block indices
 * cannot pair the two: the SDK sends each completed block as its own assistant
 * message (content index 0), while the stream counts thinking blocks too. So
 * text is tracked per message id as a running char count — text blocks arrive
 * in order, and a completed block only contributes what the stream has not sent.
 */
async function runChatAndStream({ iter, gen, chatId, onEvent, timeoutMs, handle }) {
  /**
   * All assistant prose of the turn. Every delta carries the whole of it: the app
   * shows one answer per turn, so sending only the text since the last tool call
   * replaced what the agent had written before it (e.g. before a learning tool).
   */
  let text = "";
  /** Assistant text since the last tool step. */
  let segment = "";
  /** A tool step ended the previous stretch of prose; the next one is a new paragraph. */
  let paragraphBreak = false;
  const addText = (t) => {
    if (!t) return;
    if (paragraphBreak && text.trim()) text = text.trimEnd() + "\n\n";
    paragraphBreak = false;
    text += t;
    segment += t;
  };
  let lastStatus = "";
  let lastDeltaAt = 0;
  /** message id → { sent: text chars emitted, seen: chars of completed text blocks }. */
  const textProgress = new Map();
  const progressFor = (id) => {
    const key = id ?? "?";
    let p = textProgress.get(key);
    if (!p) textProgress.set(key, (p = { sent: 0, seen: 0 }));
    return p;
  };
  /** tool_use id → { name, detail, step } awaiting its tool_result. */
  const runningTools = new Map();
  let curMsgId = null;
  /** Bumped by every stream event; the idle timer reads it. */
  const activity = { last: Date.now() };
  const heartbeat = setInterval(() => {
    // Long Shell/Read stretches emit nothing — keep the tablet HTTP stream and
    // activity bar alive so they do not look stuck or get cut by read timeouts.
    activity.last = Date.now();
    if (lastStatus) onEvent({ type: "status", message: lastStatus });
  }, STREAM_HEARTBEAT_MS);
  if (typeof heartbeat.unref === "function") heartbeat.unref();

  const emitStatus = (msg) => {
    if (!msg || msg === lastStatus) return;
    lastStatus = msg;
    onEvent({ type: "status", message: msg });
  };

  let deltaTimer = null;
  const sendDelta = () => {
    clearTimeout(deltaTimer);
    deltaTimer = null;
    lastDeltaAt = Date.now();
    onEvent({ type: "delta", text });
  };
  /** The answer so far, at most every deltaGap; what came in between always follows. */
  const emitDelta = () => {
    if (!segment || deltaTimer) return;
    const wait = lastDeltaAt + deltaGap(text.length) - Date.now();
    if (wait <= 0) sendDelta();
    else deltaTimer = setTimeout(sendDelta, wait);
  };

  const finishCancelled = () => {
    const out = text && text.trim() ? text.trimEnd() + "\n\n(stopped)" : "(stopped)";
    clearTimeout(deltaTimer);
    onEvent({ type: "delta", text: out });
    return {
      result: {
        status: "cancelled",
        subtype: null,
        id: handle.sessionId,
        error: null,
        text: out,
      },
      text: out,
      cancelled: true,
    };
  };

  const work = (async () => {
    let result = null;
    try {
      for await (const msg of iter) {
        activity.last = Date.now();
        if (isStale(chatId, gen)) {
          try {
            handle.abortController.abort();
          } catch {
            /* already aborted */
          }
          return finishCancelled();
        }

        // Incremental text. Block indices are shared across all block types.
        if (msg.type === "stream_event") {
          const ev = msg.event;
          if (ev.type === "message_start") {
            curMsgId = ev.message?.id || null;
          } else if (ev.type === "content_block_delta") {
            if (ev.delta?.type === "text_delta" && typeof ev.delta.text === "string") {
              progressFor(curMsgId).sent += ev.delta.text.length;
              addText(ev.delta.text);
              emitDelta();
            } else if (ev.delta?.type === "thinking_delta") {
              emitStatus("thinking…");
            }
          }
          continue;
        }

        if (msg.type === "assistant") {
          if (msg.error) emitStatus(String(msg.error).replace(/_/g, " "));
          const content = msg.message?.content || [];
          for (let i = 0; i < content.length; i++) {
            const block = content[i];
            if (block.type === "text") {
              const full = String(block.text || "");
              const p = progressFor(msg.message?.id);
              const already = Math.max(0, Math.min(p.sent - p.seen, full.length));
              p.seen += full.length;
              p.sent = Math.max(p.sent, p.seen);
              const rest = full.slice(already); // only what the stream has not sent
              if (rest) {
                addText(rest);
                emitDelta();
              }
            } else if (block.type === "tool_use") {
              // Flush any pending prose before the tool row.
              if (segment) sendDelta();
              const name = block.name || "tool";
              const detail = toolArgsDetail(name, block.input);
              const step = formatToolStep(name, block.input, "running");
              runningTools.set(block.id, { name, detail, step });
              // Voice mode says this if the step takes a while (the app times it).
              onEvent({ type: "tool", name, detail, status: "running", message: step, say: spokenStep(name, block.input) });
              emitStatus(extensionStep(name, block.input)
                ? `using ${step}…`
                : `using ${name}${detail ? ` · ${detail}` : ""}…`);
              // Next assistant prose starts a new paragraph of the same answer.
              segment = "";
              paragraphBreak = true;
            }
          }
          continue;
        }

        // Tool results ride back on user messages.
        if (msg.type === "user") {
          for (const block of msg.message?.content || []) {
            if (block.type !== "tool_result") continue;
            const tool = runningTools.get(block.tool_use_id);
            if (!tool) continue;
            runningTools.delete(block.tool_use_id);
            const status = block.is_error ? "error" : "completed";
            onEvent({
              type: "tool",
              name: tool.name,
              detail: tool.detail,
              status,
              message: tool.step,
            });
            emitStatus(
              `${status === "completed" ? "done" : "failed"} ${tool.name}` +
                (tool.detail ? ` · ${tool.detail}` : "")
            );
          }
          continue;
        }

        if (msg.type === "result") {
          result = msg;
          continue;
        }

        if (msg.type === "system") {
          if (msg.subtype === "status" && msg.status) emitStatus(String(msg.status).toLowerCase());
          else if (msg.subtype === "api_retry") {
            emitStatus(`retrying API (attempt ${msg.attempt})…`);
          }
          // session_state_changed / tool_progress / compact_boundary and the rest
          // carry nothing the tablet timeline shows; the result message ends the turn.
          continue;
        }
      }
    } catch (e) {
      if (isAbortError(e)) return finishCancelled();
      // An error result is delivered as a message and then thrown. The message is
      // the better carrier, so fall through when we already captured it.
      if (!(isErrorResultThrow(e) && result)) {
        console.warn("agent stream error:", e?.message || e);
        throw e;
      }
    }

    if (isStale(chatId, gen)) return finishCancelled();

    const isError = Boolean(result?.is_error);
    if (result) {
      usageLog.record({ tester: chatTester.get(chatId) || "", chatId, model: chatSessions.get(chatId)?.model || chatModel || "", result });
    }
    const finalText = isError ? "" : String(result?.result ?? text);
    // The result is authoritative; if it extends what we streamed, take the tail.
    if (!isError && finalText.startsWith(text) && finalText.length > text.length) {
      const rest = finalText.slice(text.length);
      text += rest;
      segment += rest;
    }
    if (!text) text = finalText;
    if (text) sendDelta();

    const normalized = {
      status: isError ? "error" : "success",
      subtype: result?.subtype || null,
      id: result?.session_id || handle.sessionId,
      error: isError
        ? {
            message:
              (result?.errors || [])
                .map((s) => String(s).trim())
                .filter(Boolean)
                .join("; ") || "agent error",
          }
        : null,
      text: finalText,
    };
    return { result: normalized, text, cancelled: false };
  })();

  try {
    return await withIdleTimeout(work, activity, {
      // Idle kill disabled: tools can run many minutes with no stream events.
      idleMs: 0,
      hardCapMs: RUN_HARD_CAP_MS,
      label: "agent went quiet — try again (stuck run was cleared)",
    });
  } finally {
    clearInterval(heartbeat);
    clearTimeout(deltaTimer);
    // Ends the CLI process: a no-op after a clean turn, the only stop after a
    // hard-cap timeout.
    try {
      handle.abortController.abort();
    } catch {
      /* already aborted */
    }
    const id = normalizeChatId(chatId);
    if (runsByChat.get(id) === handle) runsByChat.delete(id);
    // `work` can settle after the timeout race — keep that from warning.
    void work.catch(() => {});
  }
}

/**
 * Start one Claude query for this chat. A chat with no session yet gets the
 * system preamble snapshotted alongside a pinned session id; a known chat
 * resumes its transcript.
 *
 * @returns {{ sessionId: string, fresh: boolean, iter: AsyncIterable<object>, handle: { abortController: AbortController, sessionId: string } }}
 */
function startAgentQuery({
  prompt,
  imagePayload = [],
  chatId,
  cwd = WORKSPACE,
  systemPromptText,
  model = chatModel,
  runSettings = undefined,
  effort = undefined,
  canvasTools = false,
  learningTools = false,
  openFile = "",
  project = "",
  pageView = true,
  lean = false,
  noTools = false,
  professor = false,
}) {
  const id = normalizeChatId(chatId);
  const { sessionId, fresh } = ensureSession(cwd, id);
  const abortController = new AbortController();
  const handle = { abortController, sessionId };
  const options = SHARED
    ? sharedAgentOptions(cwd, abortController)
    : {
        cwd,
        includePartialMessages: true,
        // The tablet cannot answer permission prompts; Improve edits the repo unattended.
        permissionMode: "bypassPermissions",
        allowDangerouslySkipPermissions: true,
        abortController,
        env: agentEnv(),
      };
  if (model) options.model = model;
  if (runSettings) options.settings = runSettings;
  if (effort) options.effort = effort;
  if (lean) {
    options.tools = noTools ? [] : LEAN_TOOLS;
    options.allowedTools = noTools ? [] : LEAN_TOOLS;
  }
  // Professor mode has the chat's tools (it can do what the chat can: move files, run
  // programs, use extensions); its note tells it to explain without them.
  // Documents: read PDFs from the cache, search them, and make new ones.
  if (!lean) options.mcpServers = {
    ...(options.mcpServers || {}),
    docs: createDocsMcpServer({
      pdfIndex,
      workspace: WORKSPACE,
      cwd,
      realWorkspace: WORKSPACE_REAL,
      // Reads may also open what the chat saved from attachments; writes stay in the user's own folders.
      resolvePath: (p) => assertInsideWorkspace(p, { internal: isInboxPath(p) }),
      resolveWrite: (p) => assertInsideWorkspace(p),
      openFile,
    }),
  };
  // Chat runs may look at the tablet canvas — through tools, only when asked.
  if (canvasTools && !lean) {
    options.mcpServers = { ...options.mcpServers, canvas: createCanvasMcpServer(captureBroker, { pages: pageView }) };
  }
  // Extensions on the tablet (smart home and the like), when any are installed.
  if (canvasTools && !lean && extensionBroker.list().length) {
    options.mcpServers = {
      ...options.mcpServers,
      extensions: createExtensionsMcpServer(extensionBroker, { via: (call) => sendExtensionCallToChat(id, call), chatId: id }),
    };
  }
  // Learning Mode: the learner model as tools (record evidence, goals, hint ladder).
  if (learningTools && !lean) {
    options.mcpServers = {
      ...(options.mcpServers || {}),
      // Only the chat's own project: the agent never sees another project's model.
      learning: createLearningMcpServer(learningStore, {
        chatId: id,
        openFile,
        project,
        planFor: studyPlanFor,
        onPracticeFinished: judgeChatQuality,
      }),
    };
  }
  if (fresh) options.sessionId = sessionId;
  else options.resume = sessionId;
  // Not recorded (snapshot: false): a chat can switch between a Claude model and a local one,
  // and each must get its own prompt (the full preamble or the lean one) from then on.
  options.systemPrompt = { type: "custom", prompt: lean ? (noTools ? LEAN_SYSTEM_PROMPT_NO_TOOLS : LEAN_SYSTEM_PROMPT) : systemPromptText, snapshot: false };
  runsByChat.set(id, handle);
  const iter = query({ prompt: userMessageIter(prompt, imagePayload), options });
  return { sessionId, fresh, iter, handle };
}

/** Folders no sandboxed process may read: home directories and the host's own files. */
function hostDenyRead() {
  return sandboxDenyRead([ROOT, APP_ROOT, STATE_DIR, CLAUDE_CONFIG_DIR, CRASH_DIR]);
}

const SHARED_MCP_PREFIXES = ["mcp__canvas__", "mcp__learning__", "mcp__docs__", "mcp__extensions__"];
/**
 * The shared agent's tools: SHARED_AGENT_TOOLS plus web search, which runs on Anthropic's
 * side and never touches this computer. INKSIDE_WEB_SEARCH=0 leaves it out.
 */
const AGENT_TOOLS = [
  ...SHARED_AGENT_TOOLS,
  ...(process.env.INKSIDE_WEB_SEARCH === "0" ? [] : ["WebSearch"]),
  ...(INTERNET ? ["WebFetch"] : []),
];

/**
 * Agent options on a shared host. The agent is a sandboxed tenant of the workspace:
 * - Bash runs in the OS sandbox (Seatbelt / bubblewrap): writes only in the workspace,
 *   no reads of home directories or the host's files, network only to SANDBOX_DOMAINS (any public host if INTERNET),
 *   secrets removed from its environment. No way to run a command outside it, and no run
 *   at all if the sandbox cannot start.
 * - Only the tools in AGENT_TOOLS exist (web search, but no WebFetch, which
 *   runs outside the sandbox, unless INTERNET; no subagents), and a hook holds the file tools to
 *   the workspace.
 * - Nothing from the computer's Claude Code setup is loaded: no settings, hooks, MCP
 *   servers, plugins or CLAUDE.md, from the user's config or from the workspace.
 */
function sharedAgentOptions(cwd, abortController) {
  const env = agentEnv();
  const gate = INTERNET ? createInternetGate() : null;
  return {
    cwd,
    includePartialMessages: true,
    abortController,
    env,
    settingSources: [],
    strictMcpConfig: true,
    tools: AGENT_TOOLS,
    // "mcp__canvas" allows every tool of that server.
    allowedTools: [...AGENT_TOOLS, ...SHARED_MCP_PREFIXES.map((p) => p.replace(/__$/, ""))],
    // Internet on: the sandbox asks before reaching a host off the allowlist, so the gate
    // answers; it refuses everything else, as "dontAsk" would.
    ...(gate ? { permissionMode: "default", canUseTool: gate } : { permissionMode: "dontAsk" }),
    // Project chats run in a subfolder; artifacts go to the workspace's .artifacts.
    additionalDirectories: [WORKSPACE],
    hooks: {
      PreToolUse: [
        {
          hooks: [
            createToolGuard({
              workspace: WORKSPACE,
              allowedTools: AGENT_TOOLS,
              mcpPrefixes: SHARED_MCP_PREFIXES,
            }),
          ],
        },
      ],
      // Tells the agent why the gate refused a host (e.g. blocked in /etc/hosts here).
      ...(gate
        ? {
            PostToolUse: [{ matcher: "Bash", hooks: [createNetworkNotes(gate)] }],
            PostToolUseFailure: [{ matcher: "Bash", hooks: [createNetworkNotes(gate)] }],
          }
        : {}),
    },
    sandbox: agentSandbox({
      workspace: WORKSPACE,
      denyRead: hostDenyRead(),
      allowedDomains: SANDBOX_DOMAINS,
      secretEnv: secretEnvNames(env),
      internet: INTERNET,
    }),
  };
}

/** Improve is always available (no hourly time window). */
function improveWindowState() {
  return { open: true, secondsRemaining: 24 * 60 * 60, secondsUntilOpen: 0 };
}

function improveStatusPayload() {
  return {
    chatId: IMPROVE_CHAT_ID,
    status: improveSession.status,
    request: improveSession.request,
    text: improveSession.text,
    statusMessage: improveSession.statusMessage,
    startedAt: improveSession.startedAt || null,
    finishedAt: improveSession.finishedAt || null,
    autoDeploy: improveSession.autoDeploy,
    deploy: improveSession.deploy,
    agentId: improveSession.agentId,
    runId: improveSession.runId,
    error: improveSession.error,
    window: improveWindowState(),
  };
}

/** System preamble for the in-app Improve agent — sent once, with a fresh session. */
function buildImprovePreamble() {
  return [
    "You are the Claude Code agent for the Inkside project itself.",
    "The user is talking to you from inside the Android app, describing improvements they want — treat their message exactly like an instruction in a Claude Code session for this repo.",
    "Default: implement the change. Edit files with your tools; do not stop at a plan unless they ask for advice only.",
    "Keep scope focused on what they asked. Prefer concrete code changes over long explanations.",
    "Do NOT remove or gut the improve-chat bridge endpoints (/improve/stream, /improve/window, /improve/status, /improve/follow) or APP_ROOT wiring unless the user explicitly asks.",
    "",
    "Repo layout (cwd is the project root):",
    "- app/ — APK (MainActivity, CodeCanvasView, assets/chat, drawables, build.sh)",
    "- host/ — Node host (bridge) (@anthropic-ai/claude-agent-sdk) the tablet talks to",
    "- workspace/ — user canvas files (not app source; leave alone unless asked)",
    "",
    "If the user rejoined mid-run, the bridge will rebuild and adb-install the APK after you finish — do not spend a full deploy cycle yourself unless they explicitly ask you to install now.",
    "Otherwise, after meaningful Android changes you may rebuild/deploy with app/build.sh and adb if the environment allows — mention briefly what you did.",
  ].join("\n");
}

/** The per-turn user message for Improve; the preamble lives in the session. */
function buildImprovePrompt(message) {
  return ["", "User request:", message || "(empty)"].join("\n");
}

function beginNdjson(res) {
  res.status(200);
  res.setHeader("Content-Type", "application/x-ndjson; charset=utf-8");
  res.setHeader("Cache-Control", "no-cache, no-transform");
  res.setHeader("Connection", "keep-alive");
  res.setHeader("X-Accel-Buffering", "no");
  if (typeof res.flushHeaders === "function") res.flushHeaders();
}

/** Attach an HTTP response as a detachable improve listener. Closing the client does not cancel the run. */
function attachImproveListener(req, res) {
  beginNdjson(res);
  const lines = new NewestTextWriter(res);
  const listener = {
    closed: false,
    write(obj) {
      if (this.closed || res.writableEnded) return;
      lines.write(obj);
    },
    end() {
      if (this.closed || res.writableEnded) return;
      this.closed = true;
      try {
        res.end();
      } catch {
        /* ignore */
      }
    },
  };
  improveSession.listeners.add(listener);
  const detach = () => {
    listener.closed = true;
    improveSession.listeners.delete(listener);
  };
  // Only the response signals a real disconnect. Since Node 16 the request emits
  // "close" as soon as its body has been read, which detached every follower the
  // instant it attached.
  res.on("close", detach);
  return listener;
}

function broadcastImprove(obj) {
  if (obj.type === "status" && obj.message) {
    improveSession.statusMessage = obj.message;
  } else if (obj.type === "delta" && typeof obj.text === "string") {
    improveSession.text = obj.text;
  }
  for (const listener of [...improveSession.listeners]) {
    try {
      listener.write(obj);
    } catch {
      listener.closed = true;
      improveSession.listeners.delete(listener);
    }
  }
}

function endImproveListeners() {
  for (const listener of [...improveSession.listeners]) {
    try {
      listener.end();
    } catch {
      /* ignore */
    }
  }
  improveSession.listeners.clear();
}

async function runAdb(args, timeoutMs = 60_000) {
  return execFileAsync("adb", args, {
    timeout: timeoutMs,
    maxBuffer: 4_000_000,
  });
}

async function deployImprovedApk() {
  const androidDir = path.join(APP_ROOT, "app");
  const apk = path.join(androidDir, "build", "Inkside.apk");
  const log = [];
  const push = (line) => {
    log.push(line);
    broadcastImprove({ type: "status", message: line });
  };

  if (!ADB_SERIAL) {
    improveSession.deploy = { status: "skipped", log: "set ADB_SERIAL in host/.env to install rebuilt APKs", exitCode: 0 };
    push("deploy skipped (no ADB_SERIAL)");
    return improveSession.deploy;
  }
  improveSession.deploy = { status: "running", log: "" };
  // Give the tablet time to flush session_state.json before adb install kills it.
  push("deploying… flush session");
  await new Promise((r) => setTimeout(r, 2500));
  push("deploying… building APK");
  try {
    // Heartbeat while build.sh runs so tablet follow streams do not idle-timeout.
    const heartbeat = setInterval(() => {
      broadcastImprove({ type: "status", message: "deploying… building APK" });
    }, 20_000);
    let build;
    try {
      build = await execFileAsync("bash", ["build.sh"], {
        cwd: androidDir,
        timeout: 5 * 60 * 1000,
        maxBuffer: 8_000_000,
      });
    } finally {
      clearInterval(heartbeat);
    }
    if (build.stdout) log.push(String(build.stdout).trimEnd());
    if (build.stderr) log.push(String(build.stderr).trimEnd());

    push(`deploying… adb connect ${ADB_SERIAL}`);
    try {
      const conn = await runAdb(["connect", ADB_SERIAL], 30_000);
      if (conn.stdout) log.push(String(conn.stdout).trimEnd());
      if (conn.stderr) log.push(String(conn.stderr).trimEnd());
    } catch (e) {
      log.push(String(e.stderr || e.message || e));
    }

    // Final chance for the tablet to fsync session_state before install -r SIGKILLs it.
    push("deploying… flush session");
    await new Promise((r) => setTimeout(r, 2000));

    push(`deploying… installing on ${ADB_SERIAL}`);
    const install = await runAdb(
      ["-s", ADB_SERIAL, "install", "-r", apk],
      120_000
    );
    if (install.stdout) log.push(String(install.stdout).trimEnd());
    if (install.stderr) log.push(String(install.stderr).trimEnd());

    const joined = log.filter(Boolean).join("\n");
    improveSession.deploy = { status: "done", log: joined, exitCode: 0 };
    push("deploy done");
    return improveSession.deploy;
  } catch (e) {
    const errOut = [
      ...log,
      e.stdout ? String(e.stdout).trimEnd() : "",
      e.stderr ? String(e.stderr).trimEnd() : "",
      e.message || String(e),
    ]
      .filter(Boolean)
      .join("\n");
    improveSession.deploy = {
      status: "error",
      log: errOut,
      exitCode: e.code ?? 1,
    };
    broadcastImprove({ type: "status", message: "deploy failed" });
    return improveSession.deploy;
  }
}

/**
 * Run the improve agent detached from any single HTTP client.
 * Listeners may come and go; the run continues until completion or cancel.
 */
async function runImproveSession(message) {
  const id = IMPROVE_CHAT_ID;
  improveSession.status = "running";
  improveSession.request = String(message || "").trim().slice(0, 400);
  improveSession.text = "";
  improveSession.statusMessage = "starting…";
  improveSession.startedAt = Date.now();
  improveSession.finishedAt = 0;
  improveSession.autoDeploy = false;
  improveSession.deploy = null;
  improveSession.agentId = null;
  improveSession.runId = null;
  improveSession.error = null;

  broadcastImprove({ type: "status", message: "starting…" });

  try {
    for (let attempt = 0; attempt < 2; attempt++) {
      if (attempt > 0) {
        // Keep the same session — only clear a stuck run.
        await cancelRunForChat(id);
        broadcastImprove({ type: "status", message: "retrying agent…" });
      }

      const gen = bumpGen(id);
      await cancelRunForChat(id);
      broadcastImprove({ type: "status", message: "asking agent…" });

      const { sessionId, iter, handle } = startAgentQuery({
        prompt: buildImprovePrompt(message),
        chatId: id,
        cwd: APP_ROOT,
        systemPromptText: buildImprovePreamble(),
        // Improvements (tonight's run and the Improve chat) always get Opus,
        // whatever model the tablet picked for ordinary chats.
        model: IMPROVE_MODEL,
      });
      improveSession.agentId = sessionId;

      if (isStale(id, gen)) {
        await cancelRunForChat(id);
        improveSession.status = "cancelled";
        improveSession.text = "(stopped)";
        improveSession.finishedAt = Date.now();
        broadcastImprove({
          type: "done",
          status: "cancelled",
          text: "(stopped)",
          agentId: sessionId,
          chatId: id,
          autoDeploy: improveSession.autoDeploy,
          deploy: improveSession.deploy,
        });
        endImproveListeners();
        return;
      }

      {
        const { result, text } = await runChatAndStream({
          iter,
          gen,
          chatId: id,
          handle,
          timeoutMs: IMPROVE_TIMEOUT_MS,
          onEvent: (ev) => broadcastImprove(ev),
        });

        const cancelled = result?.status === "cancelled" || isStale(id, gen);
        const okText = text && text.trim();
        const failed = !cancelled && result?.status === "error" && !okText;

        // A dead session id would fail the same way forever: drop it so the retry
        // starts a fresh conversation (with the preamble) instead.
        if (failed && attempt === 0 && isMissingSessionError(result?.error?.message)) {
          console.warn(`[improve] session ${sessionId} is gone — starting a fresh one`);
          forgetSessionMapping(id);
          continue;
        }
        // Same rule as chat: only a mid-execution failure gets a second attempt.
        if (failed && attempt === 0 && result?.subtype === "error_during_execution") {
          continue;
        }

        const finalText = formatFailureText(result, text, cancelled);
        improveSession.text = finalText;
        improveSession.runId = result?.id || null;
        improveSession.error = result?.error?.message || null;

        if (cancelled) {
          improveSession.status = "cancelled";
        } else if (failed) {
          improveSession.status = "error";
        } else {
          improveSession.status = "finished";
        }

        const shouldDeploy =
          improveSession.autoDeploy &&
          !cancelled &&
          !failed &&
          improveSession.status === "finished";

        if (shouldDeploy) {
          await deployImprovedApk();
          if (improveSession.deploy?.status === "done") {
            const deployNote =
              "\n\n—\nDeployed: build + adb install succeeded.";
            improveSession.text = finalText + deployNote;
          } else if (improveSession.deploy?.status === "error") {
            const deployNote =
              "\n\n—\nDeploy failed:\n" +
              (improveSession.deploy.log || "(no log)").slice(0, 2000);
            improveSession.text = finalText + deployNote;
          }
        }

        improveSession.finishedAt = Date.now();
        broadcastImprove({
          type: "done",
          status: improveSession.status === "finished"
            ? result?.status || "finished"
            : improveSession.status,
          text: improveSession.text,
          error: improveSession.error,
          agentId: sessionId,
          chatId: id,
          runId: result?.id,
          autoDeploy: improveSession.autoDeploy,
          deploy: improveSession.deploy,
        });
        endImproveListeners();
        return;
      }
    }
  } catch (e) {
    try {
      await cancelRunForChat(id);
    } catch {
      /* ignore */
    }
    const { message: msg, retryable, kind } = mapAgentError(e);
    if (kind === "session_not_found") forgetSessionMapping(id);
    improveSession.status = "error";
    improveSession.error = msg;
    improveSession.finishedAt = Date.now();
    broadcastImprove({ type: "error", error: msg, retryable, chatId: id });
    endImproveListeners();
  }
}

/**
 * Local speech-to-text. One long-lived Python worker holds the chosen voice model
 * (1-3 GB) so each clip only pays for inference; it starts on the first request
 * and restarts on the next one if it dies. Requests are answered in order.
 */
const TRANSCRIBE_WORKER = path.join(ROOT, "scripts", "transcribe_worker.py");
const dictationTerms = new DictationTerms(WORKSPACE, { writeFileAtomic, workspaceReal: WORKSPACE_REAL });
let transcriber = null;

function resolveUv() {
  const abs = path.join(os.homedir(), ".local", "bin", "uv");
  return fs.existsSync(abs) ? abs : "uv";
}

function startTranscriber() {
  const voice = VOICE_MODELS[voiceModel];
  const proc = spawn(
    resolveUv(),
    ["run", "--python", "3.12", "--with", voice.pkg, "python", TRANSCRIBE_WORKER],
    {
      cwd: ROOT,
      env: {
        ...process.env,
        PATH: `/opt/homebrew/bin:${process.env.PATH || ""}`,
        TRANSCRIBE_ENGINE: voice.engine,
        TRANSCRIBE_MODEL: voice.repo,
      },
      stdio: ["pipe", "pipe", "pipe"],
    }
  );
  const t = { proc, pending: new Map(), nextId: 1, buf: "", readyWaiters: [], ready: false };
  const failAll = (msg, restart = false) => {
    for (const w of t.readyWaiters) w.reject(new Error(msg));
    t.readyWaiters = [];
    for (const p of t.pending.values()) p.reject(Object.assign(new Error(msg), { restart }));
    t.pending.clear();
  };
  proc.stdout.on("data", (chunk) => {
    t.buf += chunk;
    let nl;
    while ((nl = t.buf.indexOf("\n")) >= 0) {
      const line = t.buf.slice(0, nl).trim();
      t.buf = t.buf.slice(nl + 1);
      if (!line) continue;
      let msg;
      try {
        msg = JSON.parse(line);
      } catch {
        continue; // library chatter on stdout
      }
      if (msg.ready) {
        t.ready = true;
        for (const w of t.readyWaiters) w.resolve();
        t.readyWaiters = [];
        continue;
      }
      if (msg.restart && transcriber === t) transcriber = null; // it is exiting; don't queue more on it
      const p = t.pending.get(msg.id);
      if (!p) continue;
      t.pending.delete(msg.id);
      if (msg.error) p.reject(Object.assign(new Error(msg.error), { restart: !!msg.restart }));
      else p.resolve(msg.text || "");
    }
  });
  proc.stderr.on("data", (d) => {
    const s = String(d).trim();
    if (s && !/HF_TOKEN|unauthenticated/i.test(s)) console.warn("[transcribe]", s.slice(-500));
  });
  // Written to after it died (EPIPE): an error nobody handles would end the host.
  proc.stdin.on("error", (e) => {
    if (transcriber === t) transcriber = null;
    failAll(`transcriber is gone (${e.code || e.message})`, true);
    proc.kill();
  });
  proc.on("exit", (code) => {
    if (transcriber === t) transcriber = null;
    failAll(`transcriber exited (${code})`, code === 3);
  });
  proc.on("error", (e) => {
    if (transcriber === t) transcriber = null;
    failAll(`transcriber failed to start: ${e.message}`);
  });
  return t;
}

/**
 * A worker that hit a GPU out-of-memory exits rather than stay wedged; the clip
 * gets one more try on a fresh worker.
 */
async function transcribeFile(absPath) {
  // The user's dictation words: boosted while decoding, then spelled their way.
  const terms = dictationTerms.list();
  const words = terms.map((t) => t.term);
  let text;
  try {
    text = await transcribeOnce(absPath, words);
  } catch (e) {
    if (!e?.restart) throw e;
    console.warn(`[transcribe] ${e.message}; retrying on a fresh worker`);
    text = await transcribeOnce(absPath, words);
  }
  return correctTranscript(text, terms);
}

async function transcribeOnce(absPath, terms = []) {
  if (!transcriber) transcriber = startTranscriber();
  const t = transcriber;
  if (!t.ready) {
    await new Promise((resolve, reject) => t.readyWaiters.push({ resolve, reject }));
  }
  const id = t.nextId++;
  return new Promise((resolve, reject) => {
    t.pending.set(id, { resolve, reject });
    t.proc.stdin.write(JSON.stringify({ id, path: absPath, terms }) + "\n");
  });
}

/** The dictation words ({ terms: [{ term, heard: [...] }] }), for the tablet's settings. */
app.get("/dictation/terms", (req, res) => {
  res.json({ terms: dictationTerms.list(), max: MAX_TERMS });
});

/** Replaces the whole list; answers it as saved (cleaned, duplicates dropped). */
app.post("/dictation/terms", async (req, res) => {
  if (SHARED && process.env.INKSIDE_DICTATION !== "1") {
    return res.status(403).json({ error: "dictation is off on this computer" });
  }
  if (!Array.isArray(req.body?.terms)) return res.status(400).json({ error: "terms (array) required" });
  try {
    res.json({ terms: await dictationTerms.save(req.body.terms), max: MAX_TERMS });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** Body is the raw recording (any ffmpeg-readable format); answers { text }. */
app.post(
  "/transcribe",
  express.raw({ type: () => true, limit: "64mb" }),
  async (req, res) => {
    // Decoding runs ffmpeg on the guest's bytes outside the sandbox: opt-in when shared.
    if (SHARED && process.env.INKSIDE_DICTATION !== "1") {
      return res.status(403).json({ error: "dictation is off on this computer" });
    }
    const audio = req.body;
    if (!Buffer.isBuffer(audio) || audio.length === 0) {
      return res.status(400).json({ error: "empty audio body" });
    }
    const ext = /wav/i.test(req.get("content-type") || "") ? ".wav" : ".m4a";
    const tmp = path.join(os.tmpdir(), `cc-voice-${crypto.randomUUID()}${ext}`);
    try {
      await fsp.writeFile(tmp, audio);
      const started = Date.now();
      const text = await transcribeFile(tmp);
      res.json({ text, ms: Date.now() - started });
    } catch (e) {
      res.status(500).json({ error: `transcription failed: ${e?.message || e}` });
    } finally {
      fsp.unlink(tmp).catch(() => {});
    }
  }
);

// Dictating on one device with another's microphone (src/lentMic.mjs): the owner's devices only
// (the owner's token); on a shared host opt-in, since everyone there may hold that token.
registerLentMicRoutes(app, express, {
  enabled: (!SHARED || process.env.INKSIDE_LENT_MIC === "1") && (!SHARED || process.env.INKSIDE_DICTATION === "1"),
  mics: new LentMics({
    broadcast,
    transcribe: async (audio, mime) => {
      const ext = /wav/i.test(mime || "") ? ".wav" : ".m4a";
      const tmp = path.join(os.tmpdir(), `cc-voice-${crypto.randomUUID()}${ext}`);
      try {
        await fsp.writeFile(tmp, audio);
        return await transcribeFile(tmp);
      } finally {
        fsp.unlink(tmp).catch(() => {});
      }
    },
  }),
});

// Voice mode: replies read aloud by a local text-to-speech model (src/tts.mjs).
registerTtsRoutes(app, { root: ROOT, shared: SHARED });

app.get("/health", (req, res) => {
  if (!auth.isAuthed(req)) {
    // Enough to tell "not allowed here" from "wrong address"; nothing about the
    // computer or what is on it.
    return res.json({
      ok: true,
      version: BRIDGE_VERSION,
      authRequired: true,
      authenticated: false,
      reason: auth.refusal(req),
    });
  }
  const body = {
    ok: true,
    version: BRIDGE_VERSION,
    hostId: identity.hostId,
    name: identity.name,
    uptimeSec: Math.round((Date.now() - STARTED_AT) / 1000),
    authRequired: true,
    authenticated: true,
    shared: SHARED,
    backend: "claude-agent-sdk",
    claudeCode: agentUpdater.state().sdkVersion ? { sdk: agentUpdater.state().sdkVersion, version: CLAUDE_CODE_VERSION } : null,
    hasApiKey: claudeAuthAvailable(),
    model: chatModel,
    provider: providerStateForDevice(),
    // The app reattaches to replies still running.
    activeChats: [...runsByChat.keys()],
    // For watching it: devices on the push channel and the memory it takes.
    listeners: clientCount(),
    rssMb: Math.round(process.memoryUsage.rss() / 1e6),
    urls: knownUrls(),
  };
  if (!SHARED) {
    // Where things live: for the owner, not for guests.
    Object.assign(body, { workspace: WORKSPACE, appRoot: APP_ROOT, agentCount: sessionMap.size });
  }
  if (IMPROVE_ENABLED) {
    body.improveWindow = improveWindowState();
    body.improve = improveStatusPayload();
  }
  res.json(body);
});

app.get("/improve/window", (_req, res) => {
  res.json(improveWindowState());
});

app.get("/improve/provider", (_req, res) => {
  res.json({ ...providerStateForDevice(), hasApiKey: claudeAuthAvailable() });
});

app.get("/agent/settings", (_req, res) => {
  res.json(agentSettingsPayload());
});

/** Pick the model for chat and Improve runs; applies from the next turn on. */
app.post("/agent/model", async (req, res) => {
  if (FIXED_MODEL) return res.status(403).json({ error: "the model is set by whoever runs this computer" });
  const model = String(req.body?.model ?? "").trim().toLowerCase();
  if (!availableModels().some((e) => e.id === model)) {
    return res.status(400).json({ error: `model must be one of ${availableModels().map((e) => e.id).join(", ")}` });
  }
  try {
    await saveChatModel(model);
  } catch (e) {
    return res.status(500).json({ error: `could not save model: ${e?.message || e}` });
  }
  res.json({ ok: true, ...agentSettingsPayload() });
});

/**
 * The Aqueduct API key (TU Wien's AI gateway). Checked with Aqueduct before it is kept;
 * never sent back. Its models then show up in /agent/settings "models".
 */
app.post("/agent/aqueduct-key", async (req, res) => {
  if (FIXED_MODEL) return res.status(403).json({ error: "the models are set by whoever runs this computer" });
  if (process.env.AQUEDUCT_API_KEY) return res.status(409).json({ error: "this computer takes its Aqueduct key from its environment" });
  try {
    await aqueduct.saveKey(req.body?.key);
  } catch (e) {
    return res.status(e?.status || 500).json({ error: e?.message || String(e) });
  }
  res.json({ ok: true, ...agentSettingsPayload() });
});

app.post("/agent/aqueduct-key/remove", async (_req, res) => {
  if (FIXED_MODEL) return res.status(403).json({ error: "the models are set by whoever runs this computer" });
  if (process.env.AQUEDUCT_API_KEY) return res.status(409).json({ error: "this computer takes its Aqueduct key from its environment" });
  try {
    await aqueduct.removeKey();
  } catch (e) {
    return res.status(500).json({ error: e?.message || String(e) });
  }
  // A default on Aqueduct falls back to the computer's own.
  if (String(chatModel || "").startsWith(AQUEDUCT_PREFIX)) await saveChatModel(null).catch(() => {});
  res.json({ ok: true, ...agentSettingsPayload() });
});

/**
 * Claude login from a device (claudeLogin.mjs): the device signs in to Claude in its in-app
 * browser and this computer's Claude Code takes the login over. Only the owner's token may do
 * it (a tester must not swap the computer's account); INKSIDE_CLAUDE_LOGIN=0 turns it off.
 */
const claudeLogin = createClaudeLogin({ cli: findClaudeCli(ROOT) || undefined });
const CLAUDE_LOGIN_ENABLED = process.env.INKSIDE_CLAUDE_LOGIN !== "0";
function claudeLoginAllowed(req, res) {
  if (!CLAUDE_LOGIN_ENABLED) {
    res.status(403).json({ error: "Signing in to Claude from a device is turned off on this computer." });
    return false;
  }
  if (req.tester && req.tester !== "owner") {
    res.status(403).json({ error: "Only the owner of this computer can sign its Claude Code in." });
    return false;
  }
  return true;
}

app.get("/agent/claude-login", async (req, res) => {
  if (!claudeLoginAllowed(req, res)) return;
  try {
    res.json(await claudeLogin.status());
  } catch (e) {
    res.status(500).json({ error: e?.message || String(e) });
  }
});

app.post("/agent/claude-login/start", (req, res) => {
  if (!claudeLoginAllowed(req, res)) return;
  res.json(claudeLogin.start({ email: req.body?.email }));
});

app.post("/agent/claude-login/finish", async (req, res) => {
  if (!claudeLoginAllowed(req, res)) return;
  try {
    const s = await claudeLogin.finish(req.body?.id, req.body?.callback);
    console.log(`[claude-login] signed in (${s.email ? "account " + s.email.replace(/^(.).*@/, "$1…@") : "?"})`);
    res.json({ ok: true, ...s });
  } catch (e) {
    console.warn(`[claude-login] failed: ${e?.message || e}`);
    res.status(e?.status || 500).json({ error: e?.message || String(e) });
  }
});

app.get("/improve/status", (_req, res) => {
  res.json(improveStatusPayload());
});

app.post("/improve/follow", (req, res) => {
  if (improveSession.status !== "running") {
    return res.status(409).json({
      error: "no active improve run",
      ...improveStatusPayload(),
    });
  }

  // Re-entering a live run requests auto-deploy when the agent finishes.
  improveSession.autoDeploy = true;
  const listener = attachImproveListener(req, res);
  listener.write({
    type: "status",
    message: "rejoined · will deploy when done",
  });
  if (improveSession.text) {
    listener.write({ type: "delta", text: improveSession.text });
  } else if (improveSession.statusMessage) {
    listener.write({
      type: "status",
      message: improveSession.statusMessage,
    });
  }
});

async function handleImproveRequest(req, res) {
  const message = req.body && typeof req.body.message === "string" ? req.body.message : "";
  if (!message.trim()) {
    return res.status(400).json({ error: "message required" });
  }

  if (improveSession.status === "running") {
    return res.status(409).json({
      error: "Improve is already running — use /improve/follow to reattach.",
      ...improveStatusPayload(),
    });
  }

  const listener = attachImproveListener(req, res);
  // Fire-and-forget: the run outlives this HTTP connection.
  runImproveSession(message.trim()).catch((e) => {
    console.error("[improve] session crashed:", e?.message || e);
    if (improveSession.status === "running") {
      improveSession.status = "error";
      improveSession.error = e?.message || String(e);
      improveSession.finishedAt = Date.now();
      broadcastImprove({
        type: "error",
        error: improveSession.error,
        chatId: IMPROVE_CHAT_ID,
      });
      endImproveListeners();
    }
  });
  // Keep the listener reference so lint/unused is happy; detach happens on close.
  void listener;
}

app.post("/improve/stream", (req, res) => handleImproveRequest(req, res));

app.get("/workspace", (_req, res) => {
  res.json({ root: SHARED ? "" : WORKSPACE });
});

app.post("/file/write", async (req, res) => {
  try {
    const rel = String((req.body && req.body.path) || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const text = req.body && req.body.text != null ? String(req.body.text) : "";
    if (Buffer.byteLength(text, "utf8") > 2_000_000) {
      return res.status(413).json({ error: "file too large" });
    }
    await fsp.mkdir(path.dirname(abs), { recursive: true });
    await writeFileNoFollow(abs, text);
    res.json({
      ok: true,
      path: path.relative(WORKSPACE, abs),
      lines: text.split(/\r?\n/).length,
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/** Binary write (base64 body) for PDF create/append. */
/**
 * Export: body is the tablet's annotation layer (a PDF, one page per document page);
 * `path` is the workspace PDF under it and `pages` the comma-separated original page
 * index for each layer page (-1: a page only the app has). Answers the merged PDF.
 */
app.post(
  "/pdf/flatten",
  express.raw({ type: () => true, limit: "200mb" }),
  async (req, res) => {
    try {
      const rel = String(req.query.path || "");
      if (!rel) return res.status(400).json({ error: "path required" });
      const abs = assertInsideWorkspace(rel);
      const overlay = req.body;
      if (!Buffer.isBuffer(overlay) || overlay.length === 0) {
        return res.status(400).json({ error: "empty annotation layer" });
      }
      const pages = String(req.query.pages || "")
        .split(",")
        .filter((p) => p.trim() !== "")
        .map((p) => Number.parseInt(p, 10));
      if (pages.some((p) => !Number.isFinite(p))) {
        return res.status(400).json({ error: "bad page map" });
      }
      const original = await fsp.readFile(abs);
      const merged = await flattenPdf(original, overlay, pages);
      res.type("application/pdf").send(Buffer.from(merged));
    } catch (e) {
      res.status(e.status || 500).json({ error: `export failed: ${e.message}` });
    }
  }
);

/**
 * Rewrites a workspace PDF to a new page order: `order[j]` is the page that becomes
 * page j (twice: duplicated; missing: dropped) or -1 for a blank page of
 * `width`×`height` points. The file as it was goes to the trash first, so the
 * change can be undone from Recently deleted. Answers the new PDF.
 */
app.post("/pdf/reorder", async (req, res) => {
  try {
    const rel = String(req.body?.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const order = Array.isArray(req.body?.order) ? req.body.order.map(Number) : null;
    if (!order || order.length === 0 || order.some((n) => !Number.isInteger(n))) {
      return res.status(400).json({ error: "order must be a list of page numbers" });
    }
    const width = Number(req.body?.width) || 595;
    const height = Number(req.body?.height) || 842;
    const original = await fsp.readFile(abs);
    const next = Buffer.from(await reorderPdf(original, order, [width, height]));

    const trashAbs = await trashDir();
    const stamp = new Date().toISOString().replace(/[:.]/g, "-");
    const backup = path.join(trashAbs, `${stamp}-${path.basename(abs)}`);
    await fsp.copyFile(abs, backup, fs.constants.COPYFILE_EXCL);
    await updateTrashIndex((idx) => {
      idx[path.basename(backup)] = { original: relWorkspace(abs), deletedAt: Date.now() };
    });
    await writeFileAtomic(abs, next, WORKSPACE_REAL);
    res.type("application/pdf").send(next);
  } catch (e) {
    res.status(e.status || 500).json({ error: `reorder failed: ${e.message}` });
  }
});

/**
 * Text search in the workspace PDFs (`path` narrows it to one). Positions are
 * fractions of the page as shown, so the tablet can highlight them.
 */
app.get("/pdf/search", async (req, res) => {
  try {
    const q = String(req.query.q || "").trim();
    if (q.length < 2) return res.json({ files: [], total: 0, truncated: false });
    const rel = String(req.query.path || "");
    const onlyAbs = rel ? assertInsideWorkspace(rel) : null;
    const under = String(req.query.under || "");
    const underAbs = under ? assertInsideWorkspace(under) : null;
    res.json(await pdfIndex.search(q, { onlyAbs, underAbs }));
  } catch (e) {
    res.status(e.status || 500).json({ error: `search failed: ${e.message}` });
  }
});

/**
 * Sync's writes of one path, one at a time. Each checks the file is still the copy the device
 * saw (`expect`) and then writes it, with awaits between: two devices sending the same ink at
 * once both passed the check, and the second silently replaced the first.
 */
const pathLocks = new Map();
async function withPathLock(abs, fn) {
  const prev = pathLocks.get(abs) || Promise.resolve();
  let release;
  const mine = new Promise((r) => (release = r));
  const chain = prev.then(() => mine);
  pathLocks.set(abs, chain);
  await prev;
  try {
    return await fn();
  } finally {
    release();
    if (pathLocks.get(abs) === chain) pathLocks.delete(abs);
  }
}

app.post("/file/write-binary", async (req, res) => {
  try {
    const rel = String((req.body && req.body.path) || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    let abs = assertInsideWorkspace(rel);
    // An empty file is "" — present, just empty (a fresh .viz, say), so only a missing
    // field is an error.
    if (req.body?.base64 == null) return res.status(400).json({ error: "base64 required" });
    const b64 = String(req.body.base64);
    const buf = Buffer.from(b64, "base64");
    if (buf.length > SYNC_MAX_BYTES) {
      return res.status(413).json({ error: "file too large" });
    }
    // Sync says what it sent: anything else arrived damaged, and is not written.
    if (typeof req.body?.sha256 === "string" && req.body.sha256) {
      const got = crypto.createHash("sha256").update(buf).digest("hex");
      if (got !== req.body.sha256.toLowerCase()) {
        return res.status(400).json({ error: "the upload arrived damaged; nothing was written", damaged: true });
      }
    }
    await withPathLock(abs, async () => {
      // Sync replaces only the copy it decided on (`expect`: that file's size and mtime, or
      // absent). Anything else got here meanwhile — the agent, another device — and stays; the
      // device weighs the two on its next pass.
      if (!req.body?.unique && !(await expectMatches(abs, req.body?.expect))) {
        return res.status(409).json({ error: "changed on this computer since the device looked; not replaced", changed: true });
      }
      await fsp.mkdir(path.dirname(abs), { recursive: true });
      // Uploads never overwrite: "notes.pdf" becomes "notes (2).pdf" when taken.
      if (req.body?.unique && (await pathExists(abs))) {
        const ext = path.extname(abs);
        const stem = path.basename(abs, ext);
        let n = 2;
        let candidate;
        do {
          candidate = path.join(path.dirname(abs), `${stem} (${n})${ext}`);
          n++;
        } while (await pathExists(candidate));
        abs = assertInsideWorkspace(candidate);
      }
      const wantMtime = Number(req.body?.mtimeMs);
      if (!req.body?.unique) await keepInkBackup(abs, buf, wantMtime, req.body?.keepPrevious === true);
      if (!req.body?.unique) await rememberPreviousInk(abs);
      // Whole or not at all: a device reading the file meanwhile (another one syncing) must
      // never get half of it, nor a crash leave half of it here.
      if (req.body?.unique) await writeFileNoFollow(abs, buf);
      // Sync keeps both sides' timestamps equal, so a copy is never mistaken for a change.
      else await writeFileAtomic(abs, buf, WORKSPACE_REAL, { mtimeMs: wantMtime });
      if (req.body?.unique && Number.isFinite(wantMtime) && wantMtime > 0) {
        await fsp.lutimes(abs, new Date(), new Date(wantMtime)).catch(() => {});
      }
      // Learning Mode: an uploaded worksheet should get learning goals — from its exercises
      // when it has them (no agent needed), else the agent sets them when it comes up.
      if (req.body?.unique && learningStore.isEnabled()) {
        const projectDir = await projectDirOf(abs);
        const rel = path.relative(WORKSPACE, abs);
        const project = projectDir ? relWorkspace(projectDir) : "";
        await learningStore.notePendingDocument(rel, project);
        exercisesOf(pdfIndex, abs)
          .then((ex) => setExerciseGoals(rel, ex, project))
          .catch((e) => console.warn("exercise goals failed:", e?.message || e));
      }
      // A PDF that just arrived is indexed now, so reading it later is instant.
      else if (/\.pdf$/i.test(abs)) pdfIndex.pages(abs).catch(() => {});
      res.json({ ok: true, path: path.relative(WORKSPACE, abs), bytes: buf.length });
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/** The file is as sync last saw it (`expect`: {size, mtimeMs} or {absent: true}); true without one. */
async function expectMatches(abs, want) {
  if (!want || typeof want !== "object") return true;
  let st = null;
  try {
    st = await fsp.lstat(abs);
  } catch {
    st = null;
  }
  return want.absent === true
    ? st == null
    : st != null && st.isFile() && st.size === Number(want.size) && Math.floor(st.mtimeMs) === Number(want.mtimeMs);
}

/** The copies of documents' ink that uploads just replaced (see PreviousVersions). */
const previousInk = new PreviousVersions(8);

function inkRel(abs) {
  return relWorkspace(abs).split(path.sep).join("/");
}

/** A document's ink is about to be replaced by an upload: keep what it holds now for patches. */
async function rememberPreviousInk(abs) {
  const rel = inkRel(abs);
  if (!rel.startsWith(".inkside/doc_states/")) return;
  try {
    previousInk.remember(rel, await fsp.readFile(abs));
  } catch {
    // Nothing there yet: nothing to patch against.
  }
}

/**
 * What changed in a document's ink since the copy a device has (`baseSha256`), when that is the
 * copy the last upload replaced: {prefix, suffix, middle (base64), size, sha256}. 412 when there
 * is no such patch, and the device reads the file whole.
 */
app.get("/file/patch", async (req, res) => {
  try {
    const rel = String(req.query.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const base = previousInk.get(inkRel(abs), req.query.baseSha256);
    if (!base) return res.status(412).json({ error: "no patch from that copy; read it whole" });
    const data = await fsp.readFile(abs);
    const d = diff(base, data);
    if (d.middle.length > data.length / 4) return res.status(412).json({ error: "too much changed; read it whole" });
    const body = Buffer.from(JSON.stringify({
      prefix: d.prefix, suffix: d.suffix, size: data.length,
      sha256: crypto.createHash("sha256").update(data).digest("hex"), middle: d.middle.toString("base64"),
    }));
    return sendMaybeGzip(req, res, body, "application/json");
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/**
 * A synced file sent as a patch on the copy both sides agree on (see syncPatch.mjs): only what
 * changed travels. Answers 412 when the copy here is not that base, and the device sends the
 * file whole; 409 as /file/write-binary when it changed here since the device looked.
 */
app.post("/file/patch-binary", async (req, res) => {
  try {
    const rel = String(req.body?.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    if (req.body?.middle == null) return res.status(400).json({ error: "middle required" });
    await withPathLock(abs, async () => {
      if (!(await expectMatches(abs, req.body?.expect))) {
        return res.status(409).json({ error: "changed on this computer since the device looked; not replaced", changed: true });
      }
      let current = null;
      try {
        const st = await fsp.lstat(abs);
        if (st.isFile()) current = await fsp.readFile(abs);
      } catch {
        current = null;
      }
      const r = applyPatch(current, { ...req.body, middle: Buffer.from(String(req.body.middle), "base64") });
      if (r.error) return res.status(r.status).json({ error: r.error, damaged: r.damaged === true });
      if (r.buf.length > SYNC_MAX_BYTES) return res.status(413).json({ error: "file too large" });
      const wantMtime = Number(req.body?.mtimeMs);
      await keepInkBackup(abs, r.buf, wantMtime, req.body?.keepPrevious === true);
      if (inkRel(abs).startsWith(".inkside/doc_states/")) previousInk.remember(inkRel(abs), current);
      await writeFileAtomic(abs, r.buf, WORKSPACE_REAL, { mtimeMs: wantMtime });
      res.json({ ok: true, path: path.relative(WORKSPACE, abs), bytes: r.buf.length });
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/**
 * Before a device's upload replaces a document's ink (or a chat), keep the copy it replaces in
 * the trash when that copy may hold something the upload lacks:
 *   - the upload is older than what is here: a device sent a stale copy (a phone that had not
 *     synced since the afternoon once replaced an evening of handwriting this way);
 *   - the device says so (`keepPrevious`): it settled a conflict and this side lost;
 *   - the upload takes away a good part of the document's ink, images or text: whatever the
 *     device thinks it is doing, the copy that had them stays (a phone once saved a day-old
 *     screen over an evening of handwriting it had just been sent, as a fresh edit);
 *   - and otherwise every half hour while a document keeps changing, so there is always a
 *     recent copy to go back to.
 * Only the newest INK_BACKUPS_KEEP copies per file are kept; the rest of the trash is not touched.
 */
const INK_BACKUP_PREFIXES = [".inkside/doc_states/", ".inkside/chats/"];
const INK_BACKUP_EVERY_MS = 30 * 60_000;
const INK_BACKUPS_KEEP = 20;
/** An upload removing at least this many strokes (or any image or text box) is backed up first. */
const INK_REMOVED_STROKES = 20;
const lastInkBackup = new Map();

async function keepInkBackup(abs, incoming, incomingMtime, force) {
  const rel = relWorkspace(abs).split(path.sep).join("/");
  if (!INK_BACKUP_PREFIXES.some((p) => rel.startsWith(p))) return;
  let st;
  try {
    st = await fsp.lstat(abs);
  } catch {
    return;
  }
  if (!st.isFile()) return;
  const stale = Number.isFinite(incomingMtime) && incomingMtime > 0 && incomingMtime < st.mtimeMs - 1;
  const due = Date.now() - (lastInkBackup.get(rel) ?? (await newestInkBackupAt(rel))) >= INK_BACKUP_EVERY_MS;
  try {
    const old = await fsp.readFile(abs);
    if (old.equals(incoming)) return;
    let removed = null;
    if (rel.startsWith(".inkside/doc_states/")) {
      const r = inkRemoved(old, incoming);
      if (r && (r.strokes >= INK_REMOVED_STROKES || r.images > 0 || r.textFields > 0)) removed = r;
    }
    if (!force && !stale && !due && !removed) return;
    const trashAbs = await trashDir();
    const stamp = new Date().toISOString().replace(/[:.]/g, "-");
    const dest = path.join(trashAbs, `${stamp}-${path.basename(abs)}`);
    await fsp.copyFile(abs, dest, fs.constants.COPYFILE_EXCL);
    await fsp.utimes(dest, st.atime, st.mtime).catch(() => {});
    lastInkBackup.set(rel, Date.now());
    const why = force ? "conflict" : stale ? "stale upload" : removed ? "ink removed" : "periodic";
    if (removed) {
      console.warn(
        `[sync] ${rel}: upload removes ${removed.strokes} of ${removed.of} strokes, ${removed.images} images, ` +
          `${removed.textFields} text boxes; kept the replaced copy as ${path.basename(dest)}`
      );
    } else if (stale || force) console.warn(`[sync] ${rel}: kept the replaced copy (${why}) as ${path.basename(dest)}`);
    await updateTrashIndex((idx) => {
      idx[path.basename(dest)] = { original: rel, deletedAt: Date.now(), inkBackup: why };
      const mine = Object.entries(idx)
        .filter(([, e]) => e?.inkBackup && e.original === rel)
        .sort((a, b) => b[1].deletedAt - a[1].deletedAt);
      for (const [name] of mine.slice(INK_BACKUPS_KEEP)) {
        delete idx[name];
        fsp.rm(path.join(trashAbs, name), { force: true }).catch(() => {});
      }
    });
  } catch (e) {
    // A backup that fails must not stop the device's save from landing.
    console.warn(`[sync] could not keep a copy of ${rel}: ${e?.message || e}`);
  }
}

/** When the newest kept copy of `rel` was made (0 when none), from the trash index. */
async function newestInkBackupAt(rel) {
  const idx = await readTrashIndex();
  let newest = 0;
  for (const e of Object.values(idx)) {
    if (e?.inkBackup && e.original === rel && e.deletedAt > newest) newest = e.deletedAt;
  }
  lastInkBackup.set(rel, newest);
  return newest;
}

/** Everything a tablet should mirror (see syncManifest.mjs). */
const syncManifest = new SyncManifest(WORKSPACE, { maxBytes: SYNC_MAX_BYTES, projectMarker: PROJECT_MARKER });

/** Sends {@code buf}, gzipped when the client accepts it (the tablet's HTTP stack unzips it itself). */
function sendMaybeGzip(req, res, buf, type) {
  res.setHeader("Content-Type", type);
  if (/\bgzip\b/.test(String(req.headers["accept-encoding"] || "")) && buf.length > 4096) {
    res.setHeader("Content-Encoding", "gzip");
    return res.send(zlib.gzipSync(buf, { level: 4 }));
  }
  return res.send(buf);
}

app.get("/sync/manifest", async (req, res) => {
  try {
    const m = await syncManifest.answer({
      ifNoneMatch: String(req.headers["if-none-match"] || ""),
      base: String(req.headers["x-inkside-manifest-base"] || ""),
    });
    res.setHeader("ETag", m.etag);
    if (m.notModified) return res.status(304).end();
    sendMaybeGzip(req, res, Buffer.from(m.body), "application/json");
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/files", async (req, res) => {
  try {
    const rel = String(req.query.path || ".");
    const abs = assertInsideWorkspace(rel);
    let entries;
    try {
      entries = await fsp.readdir(abs, { withFileTypes: true });
    } catch (e) {
      // A folder that was moved or deleted while the explorer had it open:
      // a plain message, not "ENOTDIR: …, scandir '/abs/path'".
      if (e?.code === "ENOENT" || e?.code === "ENOTDIR") {
        const err = new Error("not a directory");
        err.status = 404;
        throw err;
      }
      throw e;
    }
    const items = await Promise.all(
      entries
        .filter((e) => !isHiddenFileName(e.name) && e.name !== PROJECT_MARKER)
        .map(async (e) => {
          const full = path.join(abs, e.name);
          // lstat: a symlink's target (maybe outside the workspace) is not described.
          // An entry deleted between readdir and lstat is simply left out.
          const st = await fsp.lstat(full).catch(() => null);
          if (!st) return null;
          return {
            name: e.name,
            path: path.relative(WORKSPACE, full) || ".",
            type: e.isDirectory() ? "dir" : "file",
            size: st.size,
          };
        })
    ).then((all) => all.filter(Boolean));
    items.sort((a, b) => {
      if (a.type !== b.type) return a.type === "dir" ? -1 : 1;
      return a.name.localeCompare(b.name);
    });
    res.json({
      path: path.relative(WORKSPACE, abs) || ".",
      parent:
        abs === WORKSPACE
          ? null
          : path.relative(WORKSPACE, path.dirname(abs)) || ".",
      items,
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/library", async (req, res) => {
  try {
    const data = await listLibraryEntries(String(req.query.path || "."));
    res.json(data);
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/library/shared", async (req, res) => {
  try {
    res.json(await listSharedPdfs());
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/**
 * The project a workspace path belongs to: the nearest folder above it (or the path
 * itself) holding a .ccproject marker. Lets the app enter a document's project when
 * the document is opened from elsewhere (recents, favourites, search).
 */
async function projectDirOf(abs) {
  let dir = abs;
  try {
    if (!(await fsp.stat(dir)).isDirectory()) dir = path.dirname(dir);
  } catch {
    dir = path.dirname(dir);
  }
  while (dir.startsWith(WORKSPACE) && dir !== WORKSPACE) {
    if (await isProjectDir(dir)) return dir;
    dir = path.dirname(dir);
  }
  return null;
}

app.get("/project-of", async (req, res) => {
  try {
    const rel = String(req.query.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const dir = await projectDirOf(assertInsideWorkspace(rel));
    if (dir) {
      let name = path.basename(dir);
      try {
        const marker = assertInsideWorkspace(path.join(dir, PROJECT_MARKER), { internal: true });
        const meta = JSON.parse(await fsp.readFile(marker, "utf8"));
        if (meta && typeof meta.name === "string" && meta.name.trim()) name = meta.name.trim();
      } catch {
        /* marker without JSON: folder name */
      }
      return res.json({ project: relWorkspace(dir), name });
    }
    res.json({ project: null });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/library/mkdir", async (req, res) => {
  try {
    const parent = String((req.body && req.body.parent) || ".");
    const name = String((req.body && req.body.name) || "").trim();
    if (!name || /[/\\]/.test(name) || name.startsWith(".")) {
      return res.status(400).json({ error: "invalid folder name" });
    }
    const parentAbs = assertInsideWorkspace(parent);
    if (await isProjectDir(parentAbs)) {
      return res.status(400).json({ error: "cannot create folder inside a project from the library" });
    }
    const abs = path.join(parentAbs, name);
    assertInsideWorkspace(abs);
    await fsp.mkdir(abs, { recursive: false });
    res.json({ ok: true, path: relWorkspace(abs), kind: "folder" });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/library/create-project", async (req, res) => {
  try {
    const parent = String((req.body && req.body.parent) || ".");
    const name = String((req.body && req.body.name) || "").trim();
    if (!name || /[/\\]/.test(name) || name.startsWith(".")) {
      return res.status(400).json({ error: "invalid project name" });
    }
    const parentAbs = assertInsideWorkspace(parent);
    if (await isProjectDir(parentAbs)) {
      return res.status(400).json({ error: "cannot nest a project inside another project" });
    }
    const abs = path.join(parentAbs, name);
    assertInsideWorkspace(abs);
    await fsp.mkdir(abs, { recursive: false });
    await fsp.writeFile(
      path.join(abs, PROJECT_MARKER),
      JSON.stringify({ name }, null, 2) + "\n",
      "utf8"
    );
    res.json({ ok: true, path: relWorkspace(abs), kind: "project" });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/library/move", async (req, res) => {
  try {
    const from = String((req.body && req.body.from) || "");
    const toDir = String((req.body && req.body.toDir) || ".");
    if (!from) return res.status(400).json({ error: "from required" });
    const fromAbs = assertInsideWorkspace(from);
    const toDirAbs = assertInsideWorkspace(toDir);
    // Shared documents (single files) may go into a project; folders and projects may not.
    if (await isProjectDir(toDirAbs)) {
      let isFile = false;
      try {
        isFile = (await fsp.lstat(fromAbs)).isFile();
      } catch {}
      if (!isFile) {
        return res.status(400).json({ error: "only documents can be moved into a project" });
      }
    }
    const base = path.basename(fromAbs);
    const destAbs = path.join(toDirAbs, base);
    assertInsideWorkspace(destAbs);
    if (fromAbs === destAbs) {
      return res.json({ ok: true, path: relWorkspace(destAbs) });
    }
    // rename() would silently replace a file of the same name.
    if (await pathExists(destAbs)) {
      return res.status(409).json({ error: `“${base}” already exists there` });
    }
    await fsp.rename(fromAbs, destAbs);
    res.json({ ok: true, path: relWorkspace(destAbs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

// ---- Explorer file operations (inside projects too, unlike /library/*) ----------

const TRASH_DIR = ".trash";

/**
 * The trash folder, made if missing, and refused unless it really is
 * <workspace>/.trash: moving a file into a trash swapped for a symlink would put it
 * wherever the link points.
 */
async function trashDir() {
  const dir = path.join(WORKSPACE, TRASH_DIR);
  await fsp.mkdir(dir, { recursive: true });
  if (realpathLoose(dir) !== path.join(WORKSPACE_REAL, TRASH_DIR)) {
    const err = new Error("the trash folder is not a plain folder in the workspace");
    err.status = 500;
    throw err;
  }
  return dir;
}

function validLeafName(name) {
  return !!name && !/[/\\]/.test(name) && name !== "." && name !== ".." && !name.startsWith(".");
}

async function pathExists(abs) {
  try {
    await fsp.lstat(abs);
    return true;
  } catch {
    return false;
  }
}

/** "a.pdf" → "a copy.pdf", "a copy 2.pdf", … until free. */
async function freeCopyName(dirAbs, base) {
  const ext = path.extname(base);
  const stem = ext ? base.slice(0, -ext.length) : base;
  let candidate = `${stem} copy${ext}`;
  for (let i = 2; await pathExists(path.join(dirAbs, candidate)); i++) {
    candidate = `${stem} copy ${i}${ext}`;
  }
  return candidate;
}

function refuseRoot(abs) {
  if (abs === WORKSPACE) {
    const err = new Error("cannot change the workspace root");
    err.status = 400;
    throw err;
  }
}

app.post("/fs/mkdir", async (req, res) => {
  try {
    const parent = String(req.body?.parent || ".");
    const name = String(req.body?.name || "").trim();
    if (!validLeafName(name)) return res.status(400).json({ error: "invalid folder name" });
    const abs = assertInsideWorkspace(path.join(assertInsideWorkspace(parent), name));
    if (await pathExists(abs)) return res.status(409).json({ error: "already exists" });
    await fsp.mkdir(abs, { recursive: false });
    res.json({ ok: true, path: relWorkspace(abs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/fs/rename", async (req, res) => {
  try {
    const from = String(req.body?.path || "");
    const name = String(req.body?.name || "").trim();
    if (!from) return res.status(400).json({ error: "path required" });
    if (!validLeafName(name)) return res.status(400).json({ error: "invalid name" });
    const fromAbs = assertInsideWorkspace(from);
    refuseRoot(fromAbs);
    const destAbs = assertInsideWorkspace(path.join(path.dirname(fromAbs), name));
    if (destAbs === fromAbs) return res.json({ ok: true, path: relWorkspace(destAbs) });
    if (await pathExists(destAbs)) return res.status(409).json({ error: "a file with that name exists" });
    await fsp.rename(fromAbs, destAbs);
    res.json({ ok: true, path: relWorkspace(destAbs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/fs/move", async (req, res) => {
  try {
    const from = String(req.body?.from || "");
    const toDir = String(req.body?.toDir || ".");
    if (!from) return res.status(400).json({ error: "from required" });
    const fromAbs = assertInsideWorkspace(from);
    refuseRoot(fromAbs);
    const toDirAbs = assertInsideWorkspace(toDir);
    if (toDirAbs === fromAbs || toDirAbs.startsWith(fromAbs + path.sep)) {
      return res.status(400).json({ error: "cannot move a folder into itself" });
    }
    const destAbs = assertInsideWorkspace(path.join(toDirAbs, path.basename(fromAbs)));
    if (destAbs === fromAbs) return res.json({ ok: true, path: relWorkspace(destAbs) });
    if (await pathExists(destAbs)) return res.status(409).json({ error: "a file with that name exists there" });
    await fsp.rename(fromAbs, destAbs);
    res.json({ ok: true, path: relWorkspace(destAbs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/fs/copy", async (req, res) => {
  try {
    const from = String(req.body?.from || "");
    const toDir = String(req.body?.toDir || ".");
    if (!from) return res.status(400).json({ error: "from required" });
    const fromAbs = assertInsideWorkspace(from);
    refuseRoot(fromAbs);
    const toDirAbs = assertInsideWorkspace(toDir);
    if (toDirAbs === fromAbs || toDirAbs.startsWith(fromAbs + path.sep)) {
      return res.status(400).json({ error: "cannot copy a folder into itself" });
    }
    let base = path.basename(fromAbs);
    if (await pathExists(path.join(toDirAbs, base))) base = await freeCopyName(toDirAbs, base);
    const destAbs = assertInsideWorkspace(path.join(toDirAbs, base));
    await fsp.cp(fromAbs, destAbs, { recursive: true, errorOnExist: true, force: false });
    res.json({ ok: true, path: relWorkspace(destAbs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/** Delete = move into workspace/.trash/<stamp>-name, so a slip can be undone on the Mac. */
app.post("/fs/delete", async (req, res) => {
  try {
    const rel = String(req.body?.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    refuseRoot(abs);
    await withPathLock(abs, async () => {
      if (!(await pathExists(abs))) return res.status(404).json({ error: "not found" });
      // Sync deletes only the copy it saw unchanged; one changed meanwhile stays.
      const want = req.body?.expect;
      if (want && typeof want === "object") {
        const st = await fsp.lstat(abs).catch(() => null);
        if (!st || !st.isFile() || st.size !== Number(want.size) || Math.floor(st.mtimeMs) !== Number(want.mtimeMs)) {
          return res.status(409).json({ error: "changed on this computer since the device looked; not deleted", changed: true });
        }
      }
      const trashAbs = await trashDir();
      const stamp = new Date().toISOString().replace(/[:.]/g, "-");
      const dest = path.join(trashAbs, `${stamp}-${path.basename(abs)}`);
      await fsp.rename(abs, dest);
      await updateTrashIndex((idx) => {
        idx[path.basename(dest)] = { original: relWorkspace(abs), deletedAt: Date.now() };
      });
      res.json({ ok: true, trashed: relWorkspace(dest) });
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

const TRASH_INDEX = ".index.json";

async function readTrashIndex() {
  try {
    const raw = await fsp.readFile(path.join(WORKSPACE, TRASH_DIR, TRASH_INDEX), "utf8");
    const o = JSON.parse(raw);
    return o && typeof o === "object" ? o : {};
  } catch {
    return {};
  }
}

let trashIndexChain = Promise.resolve();
/** Serialised read-modify-write of the trash index. */
function updateTrashIndex(mutate) {
  trashIndexChain = trashIndexChain.then(async () => {
    const idx = await readTrashIndex();
    mutate(idx);
    const dir = path.join(WORKSPACE, TRASH_DIR);
    await fsp.mkdir(dir, { recursive: true });
    await writeFileAtomic(path.join(dir, TRASH_INDEX), JSON.stringify(idx, null, 2), WORKSPACE_REAL);
  }).catch((e) => console.warn(`[trash] index: ${e?.message || e}`));
  return trashIndexChain;
}

/** Recently deleted items (newest first), with where each one came from. */
/**
 * A kept copy of a document's ink from the trash, for the app's Earlier versions. Only what the
 * trash index lists as a document's ink is handed out; the rest of the trash stays unreadable.
 */
app.get("/fs/trash/ink", async (req, res) => {
  try {
    const name = String(req.query.name || "");
    if (!name || name !== path.basename(name) || name.startsWith(".")) {
      return res.status(400).json({ error: "name required" });
    }
    const meta = (await readTrashIndex())[name];
    const original = String(meta?.original || "").split(path.sep).join("/");
    if (!original.startsWith(".inkside/doc_states/")) return res.status(404).json({ error: "not a kept copy of handwriting" });
    const data = await fsp.readFile(path.join(WORKSPACE, TRASH_DIR, name));
    res.setHeader("X-Inkside-Size", String(data.length));
    res.setHeader("X-Inkside-Sha256", crypto.createHash("sha256").update(data).digest("hex"));
    sendMaybeGzip(req, res, data, "application/octet-stream");
  } catch (e) {
    res.status(e.code === "ENOENT" ? 404 : e.status || 500).json({ error: e.code === "ENOENT" ? "not found" : e.message });
  }
});

app.get("/fs/trash", async (_req, res) => {
  try {
    const dir = path.join(WORKSPACE, TRASH_DIR);
    let names = [];
    try {
      names = await fsp.readdir(dir);
    } catch {
      names = [];
    }
    const idx = await readTrashIndex();
    const items = [];
    for (const name of names) {
      if (name === TRASH_INDEX || name.startsWith(".")) continue;
      let st;
      try {
        st = await fsp.stat(path.join(dir, name));
      } catch {
        continue;
      }
      const meta = idx[name] || {};
      items.push({
        name,
        original: meta.original || name.replace(/^\d{4}-\d{2}-\d{2}T[\d-]+Z-/, ""),
        deletedAt: meta.deletedAt || st.mtimeMs,
        dir: st.isDirectory(),
      });
    }
    items.sort((a, b) => b.deletedAt - a.deletedAt);
    res.json({ items });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/** Put a trashed item back where it was (next to it, renamed, if that spot is taken). */
app.post("/fs/restore", async (req, res) => {
  try {
    const name = String(req.body?.name || "");
    if (!name || /[/\\]/.test(name) || name.startsWith(".")) {
      return res.status(400).json({ error: "invalid trash entry" });
    }
    const src = path.join(await trashDir(), name);
    if (!(await pathExists(src))) return res.status(404).json({ error: "not in the trash" });
    const idx = await readTrashIndex();
    const original = idx[name]?.original || name.replace(/^\d{4}-\d{2}-\d{2}T[\d-]+Z-/, "");
    let destAbs = assertInsideWorkspace(original);
    refuseRoot(destAbs);
    await fsp.mkdir(path.dirname(destAbs), { recursive: true });
    if (await pathExists(destAbs)) {
      const ext = path.extname(destAbs);
      const stem = path.basename(destAbs, ext);
      let n = 1;
      let candidate;
      do {
        candidate = path.join(path.dirname(destAbs), `${stem} (restored${n > 1 ? " " + n : ""})${ext}`);
        n++;
      } while (await pathExists(candidate));
      destAbs = candidate;
    }
    await fsp.rename(src, destAbs);
    await updateTrashIndex((i) => {
      delete i[name];
    });
    res.json({ ok: true, path: relWorkspace(destAbs) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

// ---- Crash reports from the app ------------------------------------------------

const CRASH_DIR = path.join(process.env.BRIDGE_LOG_DIR || path.join(ROOT, "logs"), "crashes");
const CRASH_KEEP = 50;
const CRASH_MAX_BYTES = 256 * 1024;

/** The app uploads a crash it recorded on the device; kept under host/logs/crashes. */
app.post("/client/crash", async (req, res) => {
  try {
    const report = String(req.body?.report || "");
    if (!report.trim()) return res.status(400).json({ error: "report required" });
    const meta = {
      at: new Date(Number(req.body?.at) || Date.now()).toISOString(),
      appVersion: String(req.body?.appVersion || "").slice(0, 64),
      device: String(req.body?.device || "").slice(0, 128),
      android: String(req.body?.android || "").slice(0, 32),
    };
    await fsp.mkdir(CRASH_DIR, { recursive: true });
    const id = `${meta.at.replace(/[:.]/g, "-")}-${crypto.randomBytes(3).toString("hex")}`;
    const body =
      `Inkside crash ${id}\n` +
      Object.entries(meta).map(([k, v]) => `${k}: ${v}`).join("\n") +
      "\n\n" + report.slice(0, CRASH_MAX_BYTES) + "\n";
    await fsp.writeFile(path.join(CRASH_DIR, `${id}.txt`), body, "utf8");
    console.warn(`[crash] app crash recorded: ${id}`);
    // Keep the newest few; old reports are noise.
    const files = (await fsp.readdir(CRASH_DIR)).filter((f) => f.endsWith(".txt")).sort();
    for (const f of files.slice(0, Math.max(0, files.length - CRASH_KEEP))) {
      await fsp.rm(path.join(CRASH_DIR, f), { force: true });
    }
    res.json({ ok: true, id });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/client/crashes", async (_req, res) => {
  try {
    let files = [];
    try {
      files = (await fsp.readdir(CRASH_DIR)).filter((f) => f.endsWith(".txt")).sort().reverse();
    } catch {
      files = [];
    }
    res.json({ items: files.map((f) => f.replace(/\.txt$/, "")) });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/file", async (req, res) => {
  try {
    const rel = String(req.query.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const st = await fsp.stat(abs);
    if (!st.isFile()) return res.status(400).json({ error: "not a file" });
    if (st.size > 2_000_000) {
      return res.status(413).json({ error: "file too large" });
    }
    const text = await fsp.readFile(abs, "utf8");
    res.json({
      path: path.relative(WORKSPACE, abs),
      text,
      lines: text.split(/\r?\n/).length,
    });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.post("/chat/preview", async (req, res) => {
  const { message, openFile = null, learningMode = null, project = null, allowPageView = true } = req.body || {};
  if (message == null) {
    return res.status(400).json({ error: "message required" });
  }
  const learning = typeof learningMode === "boolean" ? learningMode : learningStore.isEnabled();
  // Mirrors what a fresh session receives: preamble + first user message.
  const prompt = [
    buildSystemPreamble(),
    buildPrompt({
      message: String(message || ""),
      openFile,
      savedDocs: [],
      exerciseCtx: await exerciseContext({ message: String(message || ""), openFile }),
      canvasState: await canvasQueue.getState(),
      studyStats: await studyStore.getStats(),
      learningCtx: learning
        ? formatLearningContext(await learningStore.snapshot(typeof project === "string" ? project : ""), {
            openFile,
            planText: formatPlanForPrompt(await studyPlanFor(typeof project === "string" ? project : "")),
          })
        : null,
      pageView: allowPageView !== false,
    }),
  ].join("\n");
  res.json({ prompt, hasApiKey: claudeAuthAvailable() });
});

/**
 * A chat turn, owned by the bridge rather than by the HTTP request that started
 * it. The tablet dropping off — app backgrounded, app killed, tailnet down —
 * detaches a listener and nothing else: the run keeps going, its output keeps
 * accumulating here, and whoever reconnects gets the whole thing replayed.
 *
 * @type {Map<string, {
 *   chatId: string, status: "running"|"finished"|"error"|"cancelled"|"interrupted",
 *   text: string, statusMessage: string, startedAt: number, finishedAt: number,
 *   error: string|null, agentId: string|null, runId: string|null,
 *   request: string, steps: Array<{message:string,status:string}>,
 *   listeners: Set<{write:(o:object)=>void,end:()=>void,closed:boolean}>,
 * }>}
 */
const chatSessions = new Map();
/** Gap between keepalive lines on a chat stream; the app gives up on a link after ~4 of them. */
const CHAT_PING_MS = 15_000;
const SESSIONS_DIR = path.join(WORKSPACE, ".canvas", "sessions");

function sessionFile(chatId) {
  return path.join(SESSIONS_DIR, `${encodeURIComponent(chatId)}.json`);
}

function sessionSummary(s) {
  return {
    chatId: s.chatId,
    status: s.status,
    statusMessage: s.statusMessage,
    text: s.text,
    startedAt: s.startedAt || null,
    finishedAt: s.finishedAt || null,
    error: s.error,
    agentId: s.agentId,
    runId: s.runId,
    request: s.request,
    turnId: s.turnId || null,
    steps: s.steps || [],
    reached: s.reached !== false,
    unheard: s.unheard || [],
    gated: !!s.gated,
  };
}

/** Tool steps a session keeps for a reattach; a long run keeps its latest ones. */
const MAX_SESSION_STEPS = 300;

/** Record a tool event so whoever reconnects sees the steps taken while they were away. */
function recordChatStep(s, obj) {
  const message = String(obj.message || obj.name || "tool");
  const status = obj.status || "running";
  if (!s.steps) s.steps = [];
  if (status !== "running") {
    for (let i = s.steps.length - 1; i >= 0; i--) {
      if (s.steps[i].status === "running" && s.steps[i].message === message) {
        s.steps[i].status = status;
        return;
      }
    }
  }
  s.steps.push({ message, status });
  if (s.steps.length > MAX_SESSION_STEPS) s.steps.splice(0, s.steps.length - MAX_SESSION_STEPS);
}

const sessionWriter = new LatestWriter((_id, s) => writeSessionFile(s));
/** One save of a chat's record at a time, so "running" never lands after "finished". */
function persistSession(s) {
  return sessionWriter.save(s.chatId, s);
}

async function writeSessionFile(s) {
  try {
    await fsp.mkdir(SESSIONS_DIR, { recursive: true });
    await writeFileAtomic(sessionFile(s.chatId), JSON.stringify(sessionSummary(s), null, 2), WORKSPACE_REAL);
  } catch (e) {
    console.warn(`[chat] could not persist session ${s.chatId}: ${e?.message || e}`);
  }
}

/**
 * Sessions written by a previous bridge process. A run cannot outlive the
 * process that held its handle, so anything still marked running is reported as
 * interrupted rather than pretended to be alive — the transcript so far is
 * kept, and the session transcript still has the conversation for a resume.
 */
async function loadSessions() {
  let names = [];
  try {
    names = await fsp.readdir(SESSIONS_DIR);
  } catch {
    return;
  }
  for (const name of names) {
    if (!name.endsWith(".json")) continue;
    try {
      const row = JSON.parse(await fsp.readFile(path.join(SESSIONS_DIR, name), "utf8"));
      if (!row || typeof row.chatId !== "string") continue;
      const s = {
        chatId: row.chatId,
        status: row.status === "running" ? "interrupted" : row.status || "finished",
        text: typeof row.text === "string" ? row.text : "",
        statusMessage: row.status === "running" ? "interrupted by a bridge restart" : "",
        startedAt: row.startedAt || 0,
        finishedAt: row.finishedAt || Date.now(),
        error: row.status === "running" ? "bridge restarted while this run was in flight" : row.error || null,
        agentId: row.agentId || null,
        runId: row.runId || null,
        request: row.request || "",
        turnId: typeof row.turnId === "string" ? row.turnId : null,
        steps: Array.isArray(row.steps) ? row.steps : [],
        // Older records do not say: taken as heard.
        reached: row.reached !== false,
        unheard: Array.isArray(row.unheard) ? row.unheard : [],
        gated: !!row.gated,
        listeners: new Set(),
      };
      chatSessions.set(s.chatId, s);
      if (s.status === "interrupted") await persistSession(s);
    } catch {
      /* ignore an unreadable session file */
    }
  }
}

function newSession(chatId, request, turnId = null) {
  const prev = chatSessions.get(chatId);
  if (prev) endChatListeners(prev);
  const s = {
    turnId: typeof turnId === "string" && turnId ? turnId.slice(0, 80) : null,
    chatId,
    status: "running",
    text: "",
    statusMessage: "starting…",
    startedAt: Date.now(),
    finishedAt: 0,
    error: null,
    agentId: null,
    runId: null,
    request: String(request || "").slice(0, 400),
    steps: [],
    // Whether the agent got this message (see unheardBefore); messages before it it did not.
    reached: false,
    unheard: [],
    gated: false,
    listeners: new Set(),
  };
  chatSessions.set(chatId, s);
  return s;
}

/** Attach an HTTP response to a session. Closing the client never cancels the run. */
function attachChatListener(req, res, s, { replay = true } = {}) {
  beginNdjson(res);
  const lines = new NewestTextWriter(res);
  const listener = {
    closed: false,
    write(obj) {
      if (this.closed || res.writableEnded) return;
      lines.write(obj);
    },
    end() {
      if (this.closed || res.writableEnded) return;
      this.closed = true;
      try {
        res.end();
      } catch {
        /* ignore */
      }
    },
  };
  s.listeners.add(listener);
  // A line every few seconds whatever the agent is doing: the app reads a silence as a
  // dead link (Wi-Fi hand-over, tailnet drop) and reattaches instead of waiting forever.
  const ping = setInterval(() => listener.write({ type: "ping", at: Date.now() }), CHAT_PING_MS);
  if (typeof ping.unref === "function") ping.unref();
  const detach = () => {
    clearInterval(ping);
    listener.closed = true;
    s.listeners.delete(listener);
  };
  // See attachImproveListener: req "close" fires on body completion, not on
  // disconnect, so only the response is a trustworthy signal here.
  res.on("close", detach);
  if (replay) {
    // Everything produced while nobody was listening, in one go.
    listener.write({ type: "snapshot", ...sessionSummary(s) });
  }
  return listener;
}

function broadcastChat(s, obj) {
  if (obj.type === "status" && obj.message) s.statusMessage = obj.message;
  else if (obj.type === "delta" && typeof obj.text === "string") s.text = obj.text;
  else if (obj.type === "tool") recordChatStep(s, obj);
  // What a run produced survives a bridge restart too, not only what it had at the start.
  if (s.status === "running" && (obj.type === "tool" || obj.type === "delta") && !s.persistTimer) {
    s.persistTimer = setTimeout(() => {
      s.persistTimer = null;
      if (s.status === "running") persistSession(s);
    }, 5_000);
    if (typeof s.persistTimer.unref === "function") s.persistTimer.unref();
  }
  for (const listener of [...s.listeners]) {
    try {
      listener.write(obj);
    } catch {
      listener.closed = true;
      s.listeners.delete(listener);
    }
  }
}

/**
 * An extension call down the chat's own stream (beside the push channel): the device the
 * message came from runs it even when its push channel is closed (the Quick chat popup).
 * The app takes each call once, whichever way it came. Returns how many listeners got it.
 */
function sendExtensionCallToChat(chatId, call) {
  const s = chatSessions.get(normalizeChatId(chatId));
  if (!s || s.status !== "running") return 0;
  let n = 0;
  for (const listener of [...s.listeners]) {
    if (listener.closed) continue;
    listener.write({ type: "extension", ...call });
    n++;
  }
  return n;
}

/** Calls waiting for this device go down a chat stream it just opened (see redeliver). */
function sendWaitingExtensionCalls(req, listener) {
  const device = req.get("x-inkside-device") || "";
  if (!device || !listener) return;
  const n = extensionBroker.redeliver({ device, write: (call) => listener.write({ type: "extension", ...call }) });
  if (n) console.log(`[extensions] ${n} waiting call(s) sent down a chat stream`);
}

function endChatListeners(s) {
  for (const listener of [...s.listeners]) {
    try {
      listener.end();
    } catch {
      /* ignore */
    }
  }
  s.listeners.clear();
}

/** Remember which project each visualization was made in (visualizations/.projects.json). */
const VIZ_PROJECTS_FILE = () => path.join(VIZ_DIR, ".projects.json");

async function readVizProjects() {
  try {
    return JSON.parse(await fsp.readFile(VIZ_PROJECTS_FILE(), "utf8")) || {};
  } catch {
    return {};
  }
}

async function tagVizProject(stems, project) {
  if (!project || !stems.length) return;
  const map = await readVizProjects();
  let changed = false;
  for (const stem of stems) {
    if (map[stem] !== project) {
      map[stem] = project;
      changed = true;
    }
  }
  if (!changed) return;
  await fsp.mkdir(VIZ_DIR, { recursive: true });
  await writeFileAtomic(VIZ_PROJECTS_FILE(), JSON.stringify(map, null, 2), WORKSPACE_REAL);
  broadcast("files", { dirs: ["visualizations"], at: Date.now() });
}

async function finishSession(s, payload) {
  if (s.persistTimer) clearTimeout(s.persistTimer);
  s.persistTimer = null;
  s.status = payload.status || "finished";
  s.text = payload.text ?? s.text;
  s.error = payload.error || null;
  s.agentId = payload.agentId || s.agentId;
  s.runId = payload.runId || s.runId;
  s.finishedAt = Date.now();
  s.statusMessage = "";
  // Visualizations this chat linked belong to its project.
  if (s.project) {
    const stems = [...String(s.text || "").matchAll(/\[\[viz:([^\]]+?)(?:\.html)?\]\]/g)]
      .map((m) => path.basename(m[1]));
    await tagVizProject(stems, s.project).catch(() => {});
  }
  broadcastChat(s, { type: "done", ...payload });
  endChatListeners(s);
  await persistSession(s);
}

/**
 * Run one chat turn to completion, independent of any HTTP request.
 * Resolves with the final payload; never throws.
 */
async function runChatTurn({
  s,
  id,
  prompt,
  imagePayload,
  timeoutMs,
  openFile,
  publicDocs,
  cwd,
  learning = false,
  pageView = true,
  runModel = resolveRunModel(null),
  professor = false,
}) {
  const emit = (ev) => broadcastChat(s, ev);
  const agentCwd = cwd || WORKSPACE;
  s.model = runModel.id;
  if (runModel.local) localRunBegin(runModel.local);
  try {
    if (runModel.local) {
      // A model on this Mac may have to be loaded first (Phi: its llama-server).
      emit({ type: "status", message: `starting ${runModel.label} on this computer…` });
      const problem = (await makeRoomForLocal(runModel.local)) || (await ensureLocalModel(runModel.local));
      if (problem) throw Object.assign(new Error(problem), { status: 503 });
    }
    let lastFailure = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      if (attempt > 0) {
        console.warn(
          `[chat] retry chatId=${id} after status=${lastFailure?.result?.status || "?"} ` +
            `error=${lastFailure?.result?.error?.message || "none"}`
        );
        await cancelRunForChat(id);
        emit({ type: "status", message: "retrying agent…" });
      }

      const gen = bumpGen(id);
      await cancelRunForChat(id);

      emit({ type: "status", message: "asking agent…" });
      // From here on the message is in the agent's transcript (even if it is stopped).
      s.reached = true;
      const { sessionId, iter, handle } = startAgentQuery({
        prompt,
        imagePayload,
        chatId: id,
        cwd: agentCwd,
        systemPromptText: buildSystemPreamble(),
        model: runModel.model,
        runSettings: runModel.settings,
        // Only Claude takes the effort from the CLI; other providers get it in their run
        // settings (Aqueduct: the relay URL), and "off" is no level the CLI knows.
        effort: runModel.provider === "claude" ? runModel.effort : undefined,
        canvasTools: true,
        learningTools: learning,
        openFile: openFile || "",
        project: s.project || "",
        pageView,
        lean: !!runModel.lean,
        noTools: !!runModel.noTools,
        professor,
      });
      s.agentId = sessionId;

      if (isStale(id, gen)) {
        await cancelRunForChat(id);
        const payload = {
          status: "cancelled",
          text: "(stopped)",
          error: null,
          agentId: sessionId,
          chatId: id,
          runId: null,
          openFile,
          savedDocs: [],
        };
        await finishSession(s, payload);
        return payload;
      }

      {
        const { result, text } = await runChatAndStream({
          iter,
          gen,
          chatId: id,
          handle,
          timeoutMs,
          onEvent: emit,
        });

        await adoptStrayArtifacts(agentCwd);
        const cancelled = result?.status === "cancelled" || isStale(id, gen);
        const okText = text && text.trim();
        const failed = !cancelled && result?.status === "error" && !okText;
        if (failed && attempt === 0 && isMissingSessionError(result?.error?.message)) {
          console.warn(`[chat] session ${sessionId} is gone — starting a fresh one`);
          forgetSessionMapping(id);
          lastFailure = { result, text, sessionId };
          continue;
        }
        // Only a mid-execution failure is worth a second attempt; max-turns and
        // budget errors repeat deterministically.
        if (failed && attempt === 0 && result?.subtype === "error_during_execution") {
          lastFailure = { result, text, sessionId };
          continue;
        }

        const finalText = formatFailureText(result, text, cancelled);
        if (failed) {
          console.error(
            `[chat] failed chatId=${id} runId=${result?.id || "?"} ` +
              `error=${result?.error?.message || "none"}`
          );
        }
        const payload = {
          status: cancelled ? "cancelled" : result?.status || "finished",
          text: finalText,
          error: result?.error?.message || null,
          agentId: sessionId,
          chatId: id,
          runId: result?.id,
          openFile,
          savedDocs: publicDocs,
        };
        await finishSession(s, payload);
        return payload;
      }
    }
    const payload = {
      status: "error",
      text: "(no reply)",
      error: "agent produced no reply",
      agentId: s.agentId,
      chatId: id,
      runId: null,
      openFile,
      savedDocs: publicDocs,
    };
    await finishSession(s, payload);
    return payload;
  } catch (e) {
    try {
      await cancelRunForChat(id);
    } catch {
      /* ignore */
    }
    const { message, retryable, kind } = mapAgentError(e);
    // A resume against a session that no longer exists: forget it so the next
    // turn starts clean instead of failing the same way forever.
    if (kind === "session_not_found") forgetSessionMapping(id);
    const payload = {
      status: "error",
      text: "",
      error: message,
      agentId: s.agentId,
      chatId: id,
      runId: null,
      openFile,
      savedDocs: publicDocs,
      retryable,
    };
    await finishSession(s, payload);
    return payload;
  } finally {
    if (runModel.local) {
      // A llama-server whose GPU ran out stays broken until it restarts: the next run starts it fresh.
      if (/Compute error|Insufficient Memory/i.test(`${s.text || ""} ${s.error || ""}`)) await stopLocalServer(runModel.local);
      localRunEnd(runModel.local);
    }
  }
}

/**
 * Practice judges (practice.mjs, the paper's LLM-as-a-judge measures): reflective engagement
 * of each student message on an open practice problem, and the chat quality of a finished
 * problem. One tool-less turn of a small model each, in the background; a judge that fails
 * leaves its label empty, and the learner model does without it.
 */
const PRACTICE_JUDGE_MODEL = process.env.INKSIDE_JUDGE_MODEL || "haiku";

async function judgeOnce(systemPrompt, promptText) {
  const abortController = new AbortController();
  const timer = setTimeout(() => abortController.abort(), 45_000);
  try {
    const options = {
      cwd: WORKSPACE,
      env: agentEnv(),
      tools: [],
      permissionMode: "dontAsk",
      maxTurns: 1,
      persistSession: false,
      model: PRACTICE_JUDGE_MODEL,
      systemPrompt,
      abortController,
      ...(SHARED ? { settingSources: [], strictMcpConfig: true } : {}),
    };
    let reply = "";
    for await (const m of query({ prompt: promptText, options })) {
      if (m.type === "result") reply = m.subtype === "success" ? m.result || "" : "";
    }
    return reply;
  } catch (e) {
    console.warn(`[practice] judge failed: ${e?.message || e}`);
    return "";
  } finally {
    clearTimeout(timer);
  }
}

/** A message in a chat with an open practice problem: kept on it, and its reflection judged. */
async function notePracticeMessage(project, chatId, message, tutor) {
  const at = await learningStore.practiceNoteMessage({ project, chatId, text: message });
  if (!at) return;
  const reflection = parseReflection(await judgeOnce(REFLECTION_SYSTEM_PROMPT, reflectionPrompt({ message, tutor })));
  if (reflection != null) await learningStore.practiceLabel({ project, ...at, reflection });
  console.log(`[practice] chatId=${chatId} ${at.problemId} message ${at.index}: reflection ${reflection ?? "?"}`);
}

/** A practice problem ended: the quality of its chat, 0–10. Nothing to judge without messages. */
async function judgeChatQuality({ project, problemId, task, messages }) {
  if (!messages?.length) return;
  const score = parseChatQuality(await judgeOnce(CHAT_QUALITY_SYSTEM_PROMPT, chatQualityPrompt({ task, messages })));
  if (score != null) await learningStore.practiceLabel({ project, problemId, chatQuality: score });
  console.log(`[practice] ${problemId}: chat quality ${score ?? "?"}`);
}

async function handleChatRequest(req, res, { stream }) {
  const {
    message = "",
    openFile = null,
    images = [],
    documents = [],
    chatId = "default",
    project = null,
    learningMode = null,
    allowPageView = true,
    studyWeek = null,
    model: requestedModel = null,
    effort: requestedEffort = null,
    edit = null,
    short: shortAnswers = false,
    spoken = false,
    professor = null,
  } = req.body || {};
  // The device names the model (and effort) for this chat; the provider follows from it.
  const runModel = resolveRunModel(
    typeof requestedModel === "string" ? requestedModel : null,
    typeof requestedEffort === "string" ? requestedEffort : null,
  );
  // This week's study time in the project, from the tablet's log (for the study plan).
  noteStudyTime(typeof project === "string" ? project : "", studyWeek);
  // The app sends its switch with every message; the stored setting is the fallback.
  const learning = typeof learningMode === "boolean" ? learningMode : learningStore.isEnabled();
  // Settings → AI: whether the agent may look at the user's pages at all.
  const pageView = allowPageView !== false;
  if (typeof message !== "string") {
    return res.status(400).json({ error: "message must be a string" });
  }
  if (!message.trim() && !(images && images.length) && !(documents && documents.length)) {
    return res.status(400).json({ error: "message or attachments required" });
  }

  const id = normalizeChatId(chatId);
  const turnId = typeof req.body?.turnId === "string" ? req.body.turnId.slice(0, 80) : "";
  // The same turn sent again — the device lost the link before it heard back. The run it
  // started is followed (replayed from the start), never run a second time. A turn that
  // failed may be sent again to try once more.
  const same = turnId ? chatSessions.get(id) : null;
  if (same && same.turnId === turnId && (same.status === "running" || same.status === "finished")) {
    console.log(`[chat] chatId=${id} turn ${turnId.slice(0, 8)} sent again — following the run it started`);
    if (stream) {
      attachChatListener(req, res, same);
      if (same.status !== "running") {
        writeNdjson(res, { type: "done", ...sessionSummary(same) });
        res.end();
      }
      return;
    }
    if (same.status === "running") {
      return res.status(409).json({ error: "this message is still being answered", retryable: true });
    }
    return res.json({ ...sessionSummary(same), chatId: id });
  }
  chatTester.set(id, req.tester || "");
  // The chat's last turn, as context for this one.
  const prevTurn = chatSessions.get(id);
  const previous = prevTurn ? { request: prevTurn.request, text: prevTurn.text } : null;
  // Messages of this chat the agent never got (stopped before it ran):
  // the new one may build on them ("as a to-do, then"), so they go along as context.
  const unheard = edit ? [] : unheardBefore(prevTurn);
  if (SHARED && !runsByChat.has(id) && runsByChat.size >= MAX_SHARED_RUNS) {
    return res.status(429).json({ error: "this computer is busy — try again in a minute", retryable: true });
  }
  const s = newSession(id, message, turnId);
  s.project = typeof project === "string" && project && project !== "." ? project : "";
  s.unheard = unheard;
  await persistSession(s);

  // The response is only a viewer. Everything below runs whether it stays or not.
  if (stream) sendWaitingExtensionCalls(req, attachChatListener(req, res, s, { replay: false }));

  let savedDocs = [];
  let publicDocs = [];
  let prompt = "";
  let timeoutMs = 0; // idle kill disabled — see runChatAndStream
  let imagePayload = [];
  let agentCwd = WORKSPACE;
  try {
    agentCwd = resolveProjectCwd(project);
    // An edited message replaces its old version (and what followed) for the agent too.
    if (edit && typeof edit === "object" && (typeof edit.text === "string" || Number.isFinite(edit.after))) {
      broadcastChat(s, { type: "status", message: "going back to the edited message…" });
      await cancelRunForChat(id);
      const done = await rewindChatSession(id, agentCwd, {
        text: typeof edit.text === "string" ? edit.text.slice(0, 20_000) : "",
        after: Number(edit.after) || 0,
      });
      console.log(`[chat] chatId=${id} edited message: ${done}`);
    }
    if (documents && documents.length) broadcastChat(s, { type: "status", message: "saving attachments…" });
    savedDocs = await saveInboxDocuments(documents);
    const extractedCount = savedDocs.filter((d) => d.extractedChars > 0).length;
    if (savedDocs.length) {
      broadcastChat(s, {
        type: "status",
        message:
          extractedCount > 0
            ? `read ${extractedCount}/${savedDocs.length} attachment(s)…`
            : `saved ${savedDocs.length} attachment(s)…`,
      });
    }

    imagePayload = (images || [])
      .filter((img) => img && img.data)
      .map((img) => ({
        data: String(img.data),
        mimeType: img.mimeType || "image/png",
      }));

    // Idle windows removed: a single long tool call (simulation, build) can
    // legitimately produce nothing for many minutes. Hard cap is the only limit.
    timeoutMs = 0;
    publicDocs = savedDocs.map(({ extractedText, exercises, ...rest }) => rest);

    assertAuth();
    noteChatReferences(id, savedDocs);
    // A worksheet's exercises become its learning goals right away: the agent need not parse it.
    for (const d of savedDocs) {
      if (d.role === "goal") await setExerciseGoals(d.path, d.exercises, s.project);
    }
    const chatRefs = chatReferences(id);
    prompt = runModel.lean ? buildLeanPrompt({ message: message.trim(), savedDocs }) : buildPrompt({
      message: message.trim(),
      openFile,
      savedDocs,
      chatRefs,
      exerciseCtx: await exerciseContext({
        message,
        openFile,
        savedDocs,
        chatRefs,
        goalDocs: Object.keys((await learningStore.snapshot(s.project)).goals || {}),
      }),
      canvasState: await canvasQueue.getState(),
      studyStats: await studyStore.getStats(),
      learningCtx: learning
        ? await (async () => {
            for (const d of savedDocs) {
              if (d.role !== "reference") await learningStore.notePendingDocument(d.path, s.project);
            }
            return formatLearningContext(await learningStore.snapshot(s.project), {
              openFile,
              planText: formatPlanForPrompt(await studyPlanFor(s.project)),
            });
          })()
        : null,
      pageView,
    });
  } catch (e) {
    const { message: message2, retryable } = mapAgentError(e);
    const payload = {
      status: "error",
      text: "",
      error: message2,
      agentId: null,
      chatId: id,
      runId: null,
      openFile,
      savedDocs: publicDocs,
      retryable,
    };
    await finishSession(s, payload);
    if (stream) return;
    // 400/413/503 from our own guards keep their status; agent failures are 502.
    if (e.status) return res.status(e.status).json({ error: message2 });
    return res.status(502).json({ error: message2, retryable });
  }

  // Stopped while it was being put together (POST /chat/cancel): it does not run.
  if (s.status !== "running") {
    console.log(`[chat] chatId=${id} stopped before it reached the agent`);
    return stream ? undefined : res.json({ ...sessionSummary(s), chatId: id });
  }
  prompt += unheardNote(s.unheard);
  // Short answers (the app's switch next to Voice mode), for this message.
  prompt += shortNote({ short: shortAnswers === true, spoken: spoken === true });
  // Professor mode (the app's ⋮ → Professor mode): the board, what was drawn, what the user did.
  prompt += professorNote(professor);
  // Practice: a message in a chat with an open practice problem is the student's side of it.
  if (learning && !runModel.lean && message.trim()) {
    notePracticeMessage(s.project, id, message.trim(), previous?.text || "").catch((e) =>
      console.warn(`[practice] noting a message failed: ${e?.message || e}`)
    );
  }

  const work = runChatTurn({
    s,
    id,
    prompt,
    imagePayload,
    timeoutMs,
    openFile,
    publicDocs,
    cwd: agentCwd,
    learning,
    pageView,
    runModel,
    professor: !!(professor && typeof professor === "object"),
  });

  if (stream) {
    // Listeners get "done" from finishSession; the request may already be gone.
    work.catch((e) => console.error(`[chat] turn crashed chatId=${id}`, e));
    return;
  }
  const payload = await work;
  if (payload.status === "error" && !payload.text) {
    return res.status(502).json({ error: payload.error, retryable: !!payload.retryable });
  }
  return res.json(payload);
}

app.get("/chat/sessions", (_req, res) => {
  res.json({
    sessions: [...chatSessions.values()].map(sessionSummary),
    running: [...chatSessions.values()].filter((s) => s.status === "running").map((s) => s.chatId),
  });
});

/** Reattach to a session: replays everything so far, then streams the rest. */
app.post("/chat/follow", (req, res) => {
  const id = normalizeChatId(req.body && req.body.chatId);
  const s = chatSessions.get(id);
  if (!s) {
    beginNdjson(res);
    writeNdjson(res, { type: "snapshot", chatId: id, status: "idle", text: "", statusMessage: "" });
    return res.end();
  }
  const listener = attachChatListener(req, res, s);
  if (s.status !== "running") {
    writeNdjson(res, { type: "done", ...sessionSummary(s) });
    return res.end();
  }
  sendWaitingExtensionCalls(req, listener);
});


app.post("/chat", (req, res) => handleChatRequest(req, res, { stream: false }));
app.post("/chat/stream", (req, res) => {
  // Extensions the agent calls in this turn run on the device the message came from.
  extensionBroker.usedNow(req.get("x-inkside-device"));
  return handleChatRequest(req, res, { stream: true });
});

app.post("/chat/cancel", async (req, res) => {
  const requested = req.body && req.body.chatId;
  if (requested) {
    const id = normalizeChatId(requested);
    // Stale gen + cancel; improveSession finalization happens inside runImproveSession.
    bumpGen(id);
    await cancelRunForChat(id);
    const s = chatSessions.get(id);
    if (s && s.status === "running") {
      // Tell anyone attached, and leave the record cancelled for whoever reconnects.
      await finishSession(s, {
        status: "cancelled",
        text: s.text || "(stopped)",
        error: null,
        agentId: s.agentId,
        chatId: id,
        runId: s.runId,
        openFile: null,
        savedDocs: [],
      });
    }
    return res.json({ ok: true, cancelled: [id] });
  }
  // No chatId given: preserve the old "stop everything" behaviour (not for guests).
  if (SHARED) return res.status(400).json({ error: "chatId required" });
  const ids = [...runsByChat.keys()];
  await cancelAllRuns();
  res.json({ ok: true, cancelled: ids });
});

app.post("/agent/reset", async (req, res) => {
  const chatId = req.body && req.body.chatId;
  if (chatId) {
    await forgetSessionForChat(chatId);
  } else if (SHARED) {
    return res.status(400).json({ error: "chatId required" });
  } else {
    await forgetAllSessions();
  }
  res.json({ ok: true });
});

// ---- push channel ----

app.get("/events", (req, res) => {
  attachEventStream(req, res);
  // A client that reconnects mid-flight would otherwise never see commands that
  // were pushed while it was away.
  const replayed = canvasQueue.replayUnacked();
  if (replayed) console.log(`[events] replayed ${replayed} unacked batch(es)`);
  // Extension calls that found no device (or no answer) go to it now.
  const calls = extensionBroker.redeliver();
  if (calls) console.log(`[events] sent ${calls} waiting extension call(s) again`);
});

// ---- agent → canvas commands ----

/** Direct enqueue; the agent normally writes a file instead, but this is the test seam. */
app.post("/canvas/command", async (req, res) => {
  const body = req.body;
  const list = Array.isArray(body) ? body : [body];
  const errors = [];
  list.forEach((cmd, i) => {
    const err = validateCommand(cmd);
    if (err) errors.push(`[${i}] ${err}`);
  });
  if (errors.length) return res.status(400).json({ error: errors.join("; ") });

  try {
    const file = path.join(
      canvasQueue.pendingDir,
      `api-${Date.now().toString(36)}${crypto.randomBytes(3).toString("hex")}.json`
    );
    await fsp.mkdir(canvasQueue.pendingDir, { recursive: true });
    assertInsideWorkspace(file, { internal: true });
    await createFileExclusive(file, JSON.stringify(list, null, 2));
    await canvasQueue.drain();
    res.json({ ok: true, queued: list.length, listeners: clientCount() });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// ---- Learning Mode ------------------------------------------------------------------

/** Mode + counts per level, for the app's settings line. */
/** ?project= picks the project (default: the workspace outside any project). */
const learningProject = (req) => String(req.query?.project || req.body?.project || "");

app.get("/learning/state", async (req, res) => {
  try {
    res.json(await learningStore.summary(learningProject(req)));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** The app's Learning view: one project's progress, topics and goals. */
app.get("/learning/progress", async (req, res) => {
  try {
    res.json(learningProgress(await learningStore.snapshot(learningProject(req))));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/**
 * What to study next in one project (see planner.mjs). The tablet passes this week's
 * study time in the project: ?studiedMin=&daysLeft= (today included); ?sessionMin=
 * plans a session of that length instead of what the weekly goal asks.
 */
app.get("/learning/plan", async (req, res) => {
  try {
    const project = learningProject(req);
    if (req.query?.studiedMin != null) {
      noteStudyTime(project, { studiedMinutes: req.query.studiedMin, daysLeft: req.query.daysLeft ?? 7 });
    }
    const minutes = Number(req.query?.sessionMin);
    res.json(await studyPlanFor(project, { sessionMinutes: minutes > 0 ? minutes : null }));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/**
 * The one thing to study next across all projects. The tablet sends this week's study
 * time per document ({ docMinutes: { path: minutes }, daysLeft }); it is summed per
 * project here, where it is known which folder is a project.
 */
app.post("/learning/next", async (req, res) => {
  try {
    const docMinutes = req.body?.docMinutes && typeof req.body.docMinutes === "object" ? req.body.docMinutes : {};
    const daysLeft = Number(req.body?.daysLeft) || 7;
    const perProject = new Map();
    for (const [doc, min] of Object.entries(docMinutes)) {
      const m = Number(min);
      if (!(m > 0)) continue;
      let key = "";
      try {
        const dir = await projectDirOf(assertInsideWorkspace(doc));
        key = dir ? scopeKey(relWorkspace(dir)) : "";
      } catch {
        continue;
      }
      perProject.set(key, (perProject.get(key) || 0) + m);
    }
    const all = await learningStore.snapshotAll();
    const keys = new Set([...Object.keys(all.projects || {}), ...perProject.keys()]);
    const entries = [];
    for (const key of keys) {
      noteStudyTime(key, { studiedMinutes: perProject.get(key) || 0, daysLeft });
      entries.push({ project: key, plan: await studyPlanFor(key) });
    }
    const ranked = pickNext(entries);
    const view = (r) => ({
      project: r.project,
      projectName: r.project ? path.basename(r.project) : "",
      item: r.item,
      weeklyGoalMinutes: r.plan.weeklyGoalMinutes,
      studiedMinutes: r.plan.studiedMinutes,
      sessionMinutes: r.plan.sessionMinutes,
    });
    let soonest = null;
    for (const e of entries) {
      if (e.plan.nextReviewAt && (!soonest || e.plan.nextReviewAt < soonest.at)) {
        soonest = { at: e.plan.nextReviewAt, concept: e.plan.nextReviewConcept, project: e.project };
      }
    }
    res.json({
      next: ranked[0] ? view(ranked[0]) : null,
      alternatives: ranked.slice(1, 4).map(view),
      nextReview: soonest,
    });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** Set (or with 0 clear) the weekly study-time goal of a project: { project, minutes }. */
app.post("/learning/weekly-goal", async (req, res) => {
  try {
    const r = await learningStore.setWeeklyGoal({ project: learningProject(req), minutes: req.body?.minutes });
    if (!r.accepted) return res.status(400).json({ error: r.message });
    res.json(r);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** Everything (every project), for inspection or export; ?project= for just one. */
app.get("/learning/model", async (req, res) => {
  try {
    res.json(req.query?.project != null ? await learningStore.snapshot(learningProject(req)) : await learningStore.snapshotAll());
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.post("/learning/mode", async (req, res) => {
  try {
    if (typeof req.body?.enabled !== "boolean") {
      return res.status(400).json({ error: "enabled (boolean) required" });
    }
    await learningStore.setEnabled(req.body.enabled);
    res.json(await learningStore.summary(learningProject(req)));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** Delete one learning goal ({ project, document, goalId }), or all of a document's without goalId. */
app.post("/learning/goals/delete", async (req, res) => {
  try {
    const r = await learningStore.deleteGoals({
      project: learningProject(req),
      document: req.body?.document,
      goalId: req.body?.goalId || "",
    });
    if (!r.accepted) return res.status(400).json({ error: r.message });
    res.json(r);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

/** Forget what the tutor has learned in one project (the mode and other projects stay). */
app.post("/learning/reset", async (req, res) => {
  try {
    await learningStore.reset(learningProject(req));
    res.json(await learningStore.summary(learningProject(req)));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// ---- Extensions installed in the tablet app (extensions.mjs) -------------------------

/** A device says what it has installed: {device, name, extensions: [{id, name, description, magic, actions}]}. */
app.post("/extensions/register", (req, res) => {
  try {
    const count = extensionBroker.register(req.body?.device, req.body?.name, req.body?.extensions);
    res.json({ ok: true, count });
  } catch (e) {
    res.status(400).json({ error: e.message });
  }
});

/** What is installed, by whichever device said so last. */
app.get("/extensions", (_req, res) => {
  res.json({ extensions: extensionBroker.list() });
});

/** The tablet's answer to an "extension" event: {id, ok, message, data, error}. */
app.post("/extensions/result", (req, res) => {
  const ok = extensionBroker.settle(req.body?.id, req.body);
  if (!ok) return res.status(404).json({ error: "no extension call waiting for that id" });
  res.json({ ok: true });
});

/** The tablet says an "extension" call is still under way (a sign-in waiting for the user): {id}. */
app.post("/extensions/progress", (req, res) => {
  if (!extensionBroker.progress(req.body?.id)) return res.status(404).json({ error: "no extension call waiting for that id" });
  res.json({ ok: true });
});

/** The same call the agent's tool makes, for trying an extension by hand: {extension, action, args, device?}. */
app.post("/extensions/run", async (req, res) => {
  try {
    const r = await extensionBroker.run(
      String(req.body?.extension || ""),
      String(req.body?.action || ""),
      req.body?.args || {},
      String(req.body?.device || "")
    );
    res.json({ ok: true, ...r });
  } catch (e) {
    res.status(503).json({ error: e.message });
  }
});


/** The tablet's answer to a "capture" event (canvas screenshots for the agent). */
app.post("/canvas/capture-result", (req, res) => {
  const ok = captureBroker.settle(req.body?.id, req.body);
  if (!ok) return res.status(404).json({ error: "no capture waiting for that id" });
  res.json({ ok: true });
});

/**
 * Same capture the agent's tools use, for checking the round trip by hand:
 * POST {"kind":"pages","pages":"2-3"} → metadata and image sizes (not the images).
 */
app.post("/canvas/capture", async (req, res) => {
  try {
    const kind = req.body?.kind === "info" ? "info" : "pages";
    let spec;
    try {
      spec = parsePageSpec(req.body?.pages);
    } catch (e) {
      return res.status(400).json({ error: e.message });
    }
    const r = await captureBroker.request(kind, spec);
    res.json({
      ok: true,
      document: r.document || null,
      currentPage: r.currentPage ?? null,
      pageCount: r.pageCount ?? null,
      images: (r.images || []).map((i) => ({ page: i.page, bytes: Math.round((i.data || "").length * 0.75) })),
    });
  } catch (e) {
    res.status(e.status || 503).json({ error: e.message });
  }
});

app.post("/canvas/ack", (req, res) => {
  const { batchId, ok = true, message = "" } = req.body || {};
  if (!batchId) return res.status(400).json({ error: "batchId required" });
  const known = canvasQueue.ack(String(batchId), Boolean(ok), String(message));
  res.json({ ok: true, known, pending: canvasQueue.pendingCount() });
});

app.post("/canvas/state", async (req, res) => {
  try {
    const saved = await canvasQueue.putState(req.body || {});
    res.json({
      ok: true,
      at: saved.at,
      notes: Array.isArray(saved.textFields) ? saved.textFields.length : 0,
    });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.get("/canvas/state", async (_req, res) => {
  const state = await canvasQueue.getState();
  if (!state) return res.status(404).json({ error: "no canvas state reported yet" });
  res.json(state);
});

app.get("/canvas/prompt", async (_req, res) => {
  const state = await canvasQueue.getState();
  res.type("text/plain").send(formatCanvasState(state) || "(no canvas state reported yet)");
});

// ---- study data ----

app.post("/study/decks", async (req, res) => {
  try {
    const body = req.body || {};
    const saved = await studyStore.putDecks(body.decks !== undefined ? body.decks : body);
    res.json({ ok: true, at: saved.at, decks: saved.decks.length });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.get("/study/decks", async (_req, res) => {
  res.json(await studyStore.getDecks());
});

app.post("/study/reviews", async (req, res) => {
  try {
    const body = req.body || {};
    const list = Array.isArray(body) ? body : body.reviews;
    const n = await studyStore.appendReviews(list);
    const stats = await studyStore.recomputeStats();
    res.json({ ok: true, appended: n, totalReviews: stats.totalReviews });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.get("/study/stats", async (_req, res) => {
  res.json(await studyStore.getStats());
});

function parseScriptParams(source) {
  const params = {};
  for (const line of String(source || "").split("\n")) {
    const m = line.match(/^\s*#\s*@param\s+(\w+)\s+(\w+)(?:\s+([^\s#]+))?/);
    if (!m) continue;
    const [, name, type, def] = m;
    params[name] = { type, default: def ?? "" };
  }
  return params;
}

function parseScriptOutput(source) {
  for (const line of String(source || "").split("\n")) {
    const m = line.match(/^\s*#\s*@output\s+(\S+)/);
    if (m) return m[1];
  }
  return null;
}

app.get("/file/binary", async (req, res) => {
  try {
    const rel = String(req.query.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    // Gone since the device listed it (deleted, moved): a plain 404, not a 500.
    const st = await fsp.stat(abs).catch((e) => {
      if (e?.code === "ENOENT" || e?.code === "ENOTDIR") return null;
      throw e;
    });
    if (!st) return res.status(404).json({ error: "not found" });
    if (!st.isFile()) return res.status(400).json({ error: "not a file" });
    if (st.size > SYNC_MAX_BYTES) return res.status(413).json({ error: "file too large" });
    // Size + mtime is enough to tell the tablet whether its cached copy is current.
    // Re-sending a 2.3MB PDF it already has was 751ms of a 834ms document open.
    const tag = `"${st.size}-${Math.floor(st.mtimeMs)}"`;
    res.setHeader("ETag", tag);
    res.setHeader("Last-Modified", st.mtime.toUTCString());
    res.setHeader("Cache-Control", "no-cache");
    if (req.headers["if-none-match"] === tag) return res.status(304).end();
    const data = await fsp.readFile(abs);
    // Replaced between the look and the read: the tag would name another copy than what is sent.
    const after = await fsp.stat(abs).catch(() => null);
    if (after && (after.ino !== st.ino || after.mtimeMs !== st.mtimeMs || after.size !== st.size)) {
      res.setHeader("ETag", `"${after.size}-${Math.floor(after.mtimeMs)}"`);
      if (after.size !== data.length) return res.status(503).json({ error: "the file is being changed; try again" });
    }
    // What the file is, so the device can tell a whole copy from one cut short on the way.
    res.setHeader("X-Inkside-Size", String(data.length));
    res.setHeader("X-Inkside-Sha256", crypto.createHash("sha256").update(data).digest("hex"));
    // Ink and chat files are big JSON: they shrink a lot on the way to another device.
    if (abs.endsWith(".json")) return sendMaybeGzip(req, res, data, "application/octet-stream");
    res.setHeader("Content-Type", "application/octet-stream");
    res.send(data);
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

app.get("/script/meta", async (req, res) => {
  try {
    const rel = String(req.query.path || "");
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const text = await fsp.readFile(abs, "utf8");
    const lower = rel.toLowerCase();
    const lang = lower.endsWith(".py")
      ? "python"
      : lower.endsWith(".sh")
        ? "shell"
        : lower.endsWith(".js") || lower.endsWith(".mjs")
          ? "node"
          : "unknown";
    const output = parseScriptOutput(text);
    res.json({ path: rel, lang, params: parseScriptParams(text), output: output || undefined });
  } catch (e) {
    res.status(e.status || 500).json({ error: e.message });
  }
});

/** sandbox-runtime's CLI, which runs scripts under Seatbelt (macOS) or bubblewrap (Linux). */
const SRT_CLI = path.join(ROOT, "node_modules", "@anthropic-ai", "sandbox-runtime", "dist", "cli.js");
/**
 * Runs inside the sandbox and starts the script. srt hands its command to a shell, so
 * nothing a device chose (file names, parameters) goes on that command line: this
 * constant does, and the real command travels in the environment.
 */
const RUN_LAUNCHER =
  'const{spawnSync}=require("node:child_process");' +
  "const r=spawnSync(process.env.INKSIDE_RUN_CMD,JSON.parse(process.env.INKSIDE_RUN_ARGV)," +
  '{stdio:"inherit"});process.exit(r.status===null?1:r.status)';
let scriptSandboxFile = null;

/** How /run starts a script on a shared host: in the sandbox, with a clean environment. */
async function sandboxedRun(cmd, cmdArgs, cwd, scriptArgs) {
  if (!fs.existsSync(SRT_CLI)) {
    const err = new Error("scripts need the sandbox runtime on a shared host (npm install in host/)");
    err.status = 503;
    throw err;
  }
  if (!scriptSandboxFile) {
    // Outside the workspace, where nothing sandboxed can change it.
    const file = path.join(STATE_DIR, "script-sandbox.json");
    await fsp.mkdir(STATE_DIR, { recursive: true });
    const settings = scriptSandboxSettings({
      workspace: WORKSPACE,
      denyRead: hostDenyRead(),
      allowedDomains: SANDBOX_DOMAINS,
    });
    await writeFileAtomic(file, JSON.stringify(settings, null, 2));
    scriptSandboxFile = file;
  }
  return {
    file: process.execPath,
    args: [SRT_CLI, "--settings", scriptSandboxFile, process.execPath, "-e", RUN_LAUNCHER],
    opts: {
      cwd,
      env: scriptEnv({
        HOME: WORKSPACE_REAL,
        SCRIPT_ARGS: scriptArgs,
        INKSIDE_RUN_CMD: cmd,
        INKSIDE_RUN_ARGV: JSON.stringify(cmdArgs),
      }),
    },
  };
}

app.post("/run", async (req, res) => {
  try {
    const { path: rel, args = {} } = req.body || {};
    if (!rel) return res.status(400).json({ error: "path required" });
    const abs = assertInsideWorkspace(rel);
    const st = await fsp.stat(abs);
    if (!st.isFile()) return res.status(400).json({ error: "not a file" });
    const lower = rel.toLowerCase();
    let cmd;
    let cmdArgs;
    if (lower.endsWith(".py")) {
      cmd = "/usr/bin/python3";
      cmdArgs = [abs];
    } else if (lower.endsWith(".sh")) {
      cmd = "/bin/bash";
      cmdArgs = [abs];
    } else if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
      cmd = process.execPath;
      cmdArgs = [abs];
    } else {
      return res.status(400).json({ error: "unsupported script type" });
    }
    for (const [k, v] of Object.entries(args || {})) {
      if (v != null && String(v).length) cmdArgs.push(`--${k}`, String(v));
    }
    const scriptArgs = JSON.stringify(args || {});
    const run = !SHARED
      ? { file: cmd, args: cmdArgs, opts: { env: { ...process.env, SCRIPT_ARGS: scriptArgs } } }
        : await sandboxedRun(cmd, cmdArgs, path.dirname(abs), scriptArgs);
    const { stdout, stderr } = await execFileAsync(run.file, run.args, {
      timeout: 120_000,
      maxBuffer: 4_000_000,
      ...run.opts,
    });
    res.json({
      ok: true,
      stdout: String(stdout || ""),
      stderr: String(stderr || ""),
      exitCode: 0,
    });
  } catch (e) {
    res.json({
      ok: false,
      stdout: e.stdout ? String(e.stdout) : "",
      stderr: e.stderr ? String(e.stderr) : e.message || String(e),
      exitCode: e.code ?? 1,
    });
  }
});

const ARTIFACTS = path.join(WORKSPACE, ".artifacts");
const VIZ_DIR = path.join(WORKSPACE, "visualizations");
await fsp.mkdir(ARTIFACTS, { recursive: true });
await fsp.mkdir(VIZ_DIR, { recursive: true });

/*
 * A visualization is not kept by default: the HTML under .artifacts/ is what a reply embeds,
 * and only the chat's Save gives it its (empty) visualizations/{stem}.viz entry, written by the
 * app. Nothing here makes those entries any more.
 */

/**
 * A project chat runs inside its project folder, and an agent that writes a
 * relative ".artifacts/x.html" (sessions started before the prompt named the
 * absolute path still do) strands it where the app never looks. Move such files
 * into the real .artifacts/ and drop the project-local .viz pointers it made (saving is the user's, in the chat).
 */
async function adoptStrayArtifacts(cwd) {
  if (!cwd || path.resolve(cwd) === WORKSPACE) return;
  const strayDir = path.join(cwd, ".artifacts");
  // A folder swapped for a symlink would have us move files in from wherever it points.
  if (realpathLoose(strayDir) !== path.join(realpathLoose(cwd), ".artifacts")) return;
  if (!isInside(realpathLoose(cwd), WORKSPACE_REAL)) return;
  if (realpathLoose(ARTIFACTS) !== path.join(WORKSPACE_REAL, ".artifacts")) return;
  let names = [];
  try {
    names = (await fsp.readdir(strayDir)).filter((n) => n.toLowerCase().endsWith(".html"));
  } catch {
    return; // nothing stranded
  }
  for (const name of names) {
    try {
      // Plain files only: a symlink is not adopted.
      if (!(await fsp.lstat(path.join(strayDir, name))).isFile()) continue;
      await fsp.rename(path.join(strayDir, name), path.join(ARTIFACTS, name));
      await tagVizProject([name.slice(0, -5)], path.relative(WORKSPACE, cwd));
      await fsp.unlink(path.join(cwd, "visualizations", `${name.slice(0, -5)}.viz`)).catch(() => {});
      console.log(`[viz] adopted stray artifact ${path.relative(WORKSPACE, cwd)}/.artifacts/${name}`);
    } catch (e) {
      console.warn(`[viz] could not adopt ${name}: ${e?.message || e}`);
    }
  }
  await fsp.rmdir(path.join(cwd, "visualizations")).catch(() => {}); // only if now empty
  await fsp.rmdir(strayDir).catch(() => {});
  if (names.length) broadcast("files", { dirs: ["visualizations"], at: Date.now() });
}

function startArtifactVizWatch() {
  let timer = null;
  const kick = () => {
    if (timer) return;
    timer = setTimeout(async () => {
      timer = null;
      // New and edited visualizations both: the workspace watcher skips .artifacts, so
      // without this an edited one only reached the tablet on its next poll.
      broadcast("files", { dirs: ["visualizations", ".artifacts"], at: Date.now() });
    }, 250);
  };
  try {
    fs.watch(ARTIFACTS, { persistent: true }, (_type, filename) => {
      if (filename && String(filename).toLowerCase().endsWith(".html")) kick();
      else if (!filename) kick();
    });
    console.log(`watching artifacts → visualizations/: ${ARTIFACTS}`);
  } catch (e) {
    console.warn(`[viz] could not watch artifacts: ${e?.message || e}`);
  }
}

startArtifactVizWatch();
/**
 * KaTeX, served to artifact pages. The chat WebView is a file:// document and the
 * artifact iframe is http://, so the page cannot reach in and typeset the frame
 * itself — the maths has to arrive already wired up from this side.
 */

// ---- Magic brush: handwriting that acts as code (magic.mjs) -------------------------

/** The model that reads magic-brush handwriting; a picture of maths needs a good eye. */
const MAGIC_MODEL = process.env.INKSIDE_MAGIC_MODEL || "sonnet";
const magicCache = new MagicCache(path.join(STATE_DIR, "magic-cache.json"));
/** Julia, found where installers put it (launchd's PATH has no Homebrew). */
const JULIA_BIN =
  process.env.JULIA_BIN ||
  ["/opt/homebrew/bin/julia", "/usr/local/bin/julia", path.join(os.homedir(), ".juliaup", "bin", "julia")].find(
    (p) => fs.existsSync(p)
  ) ||
  "julia";

/** One block's picture as Julia: from the cache, else one tool-less model turn. */
async function translateMagicBlock(imageB64, earlierCode, auto = false, extensions = [], pageB64 = "", tap = false) {
  // The magic button reads the same picture differently: its answers are kept apart, and
  // apart again by what the extensions offered (the same drawing may mean one of them).
  const offered = auto ? magicExtensionsPrompt(extensions) : "";
  // The whole page comes along when an extension reads it; what is on it changes the answer.
  const page = auto && pageB64 ? String(pageB64) : "";
  const key =
    (auto ? "auto:" : "") +
    (tap ? "tap:" : "") +
    (offered ? MagicCache.key(offered).slice(0, 16) + ":" : "") +
    (page ? MagicCache.key(page).slice(0, 16) + ":" : "") +
    MagicCache.key(imageB64);
  const hit = await magicCache.get(key);
  if (hit) return hit;
  const options = {
    cwd: WORKSPACE,
    env: agentEnv(),
    tools: [],
    permissionMode: "dontAsk",
    maxTurns: 1,
    persistSession: false,
    model: MAGIC_MODEL,
    systemPrompt: auto ? MAGIC_AUTO_SYSTEM_PROMPT + offered : MAGIC_SYSTEM_PROMPT,
    ...(SHARED ? { settingSources: [], strictMcpConfig: true } : {}),
  };
  let reply = "";
  for await (const m of query({
    prompt: userMessageIter(auto ? tap ? magicTapPrompt(!!page) : (page ? MAGIC_AUTO_PAGE_PROMPT : MAGIC_AUTO_PROMPT) : magicPrompt(earlierCode), [
      { mimeType: "image/png", data: imageB64 },
      ...(page ? [{ mimeType: "image/jpeg", data: page }] : []),
    ]),
    options,
  })) {
    if (m.type === "result") {
      if (m.subtype !== "success") throw new Error(m.errors?.join("; ") || m.subtype || "no reply");
      reply = m.result || "";
    }
  }
  const out = auto ? parseMagicAutoReply(reply, (o) => pickExtensionAction(o, extensions)) : parseMagicReply(reply);
  // "Nothing to do" is not kept: the next press may be read better.
  if (!auto || out.kind === "calc") await magicCache.set(key, out);
  return out;
}

/** One tool-less model turn: the spoken answer to a handwritten question. */
async function askModel(question, note) {
  const options = {
    cwd: WORKSPACE,
    env: agentEnv(),
    tools: [],
    permissionMode: "dontAsk",
    maxTurns: 1,
    persistSession: false,
    model: MAGIC_MODEL,
    systemPrompt: ASK_SYSTEM_PROMPT,
    ...(SHARED ? { settingSources: [], strictMcpConfig: true } : {}),
  };
  let reply = "";
  for await (const m of query({ prompt: question, options })) {
    if (m.type === "result") {
      if (m.subtype !== "success") throw new Error(m.errors?.join("; ") || m.subtype || "no reply");
      reply = m.result || "";
    }
  }
  return reply;
}

/** The "ask" extension's pick, answered (ask.mjs). */
async function answerMagicAsk(result) {
  const args = await answerAsk(result.args?.question, { answer: askModel });
  return { ...result, args };
}

/** Julia shows 15 / 3 as 5.0; on the page beside handwriting that is just 5. */
function wholeNumber(text) {
  const m = String(text || "").match(/^(-?\d+)\.0$/);
  return m ? m[1] : text;
}

/** Runs the page's blocks in order in one Julia session; values and errors by block. */
async function runMagicJulia(codes) {
  const args = ["--startup-file=no", "--history-file=no", "-e", JULIA_RUNNER];
  const run =
    SHARED
      ? await sandboxedRun(JULIA_BIN, args, WORKSPACE_REAL, "{}")
      : { file: JULIA_BIN, args, opts: { cwd: WORKSPACE_REAL, env: agentEnv() } };
  const stdout = await new Promise((resolve, reject) => {
    const child = spawn(run.file, run.args, { ...run.opts, stdio: ["pipe", "pipe", "pipe"] });
    let out = "";
    let err = "";
    const timer = setTimeout(() => child.kill("SIGKILL"), 60_000);
    child.stdout.on("data", (d) => {
      if (out.length < 2_000_000) out += d;
    });
    child.stderr.on("data", (d) => {
      if (err.length < 200_000) err += d;
    });
    child.on("error", (e) => {
      clearTimeout(timer);
      reject(e.code === "ENOENT" ? new Error("Julia is not installed on this computer") : e);
    });
    child.on("close", () => {
      clearTimeout(timer);
      if (!out && err) reject(new Error(err.trim().split("\n").slice(-3).join("\n")));
      else resolve(out);
    });
    // Ended before it read everything: "close" reports what it said, EPIPE is not news.
    child.stdin.on("error", () => {});
    child.stdin.end(juliaInput(codes));
  });
  return parseJuliaOutput(stdout, codes.length);
}

/**
 * The magic brush's page, in reading order: blocks with a picture are translated (those
 * already translated send their code back), then all of them run in order.
 * Body: {blocks: [{id, image?, code?, evaluate?}], mode?}. Reply: {blocks: [{id, code, evaluate,
 * reading, value, inline (the value on one line), error}]}.
 *
 * With mode "auto" (the selection's magic button) each picture is read for what is meant by
 * it, and its block also says {kind: "calc" | "none", lead, note}. A block with tap: true is a
 * double tap with the smartpen on paper: its picture has a ring where the tap was.
 */
app.post("/magic/julia", async (req, res) => {
  const blocks = Array.isArray(req.body?.blocks) ? req.body.blocks.slice(0, 80) : null;
  if (!blocks) return res.status(400).json({ error: "blocks required" });
  const auto = req.body?.mode === "auto";
  // What the app's extensions offer (it runs the pick itself, so only its own list counts).
  const extensions = auto ? cleanExtensions(req.body?.extensions) : [];
  try {
    const known = blocks.map((b) => (typeof b?.code === "string" ? b.code : ""));
    const results = await Promise.all(
      blocks.map(async (b, i) => {
        const id = String(b?.id || i);
        if (typeof b?.image === "string" && b.image) {
          try {
            const page = typeof b?.page === "string" ? b.page : "";
            let t = await translateMagicBlock(b.image, known.slice(0, i), auto, extensions, page, auto && b?.tap === true);
            if (isAsk(t)) t = await answerMagicAsk(t);
            return { id, ...t };
          } catch (e) {
            return { id, code: "", evaluate: false, reading: "", translateError: e.message || String(e) };
          }
        }
        return { id, code: known[i], evaluate: !!b?.evaluate, reading: String(b?.reading || "") };
      })
    );
    let runs = results.map(() => ({ value: "", inline: "", error: "" }));
    let runError = "";
    if (results.some((r) => r.code)) {
      try {
        runs = await runMagicJulia(results.map((r) => r.code));
      } catch (e) {
        runError = e.message || String(e);
      }
    }
    res.json({
      blocks: results.map((r, i) => ({
        id: r.id,
        code: r.code,
        evaluate: r.evaluate,
        reading: r.reading,
        value: auto ? wholeNumber(runs[i].value) : runs[i].value,
        inline: auto ? wholeNumber(runs[i].inline) : runs[i].inline,
        error: r.translateError || runs[i].error || (r.code ? runError : ""),
        ...(auto ? { kind: r.kind || (r.code ? "calc" : "none"), lead: r.lead || "", note: r.note || "" } : {}),
        ...(auto && r.kind === "ext" ? { extension: r.extension, action: r.action, args: r.args } : {}),
      })),
    });
  } catch (e) {
    res.status(500).json({ error: e.message || String(e) });
  }
});

app.use(
  "/katex",
  express.static(path.join(ROOT, "assets", "katex"), { maxAge: 3600_000 })
);

/**
 * Shared artifact styling and the kit, linked into every artifact page. Revalidated on every
 * load (a 304 when unchanged), so a new kit reaches figures already open instead of an hour later.
 */
app.use(
  "/artifact-assets",
  express.static(path.join(ROOT, "assets"), { maxAge: 0 })
);

/*
 * The injected links are relative to the page (`up` climbs from the artifact back to the
 * host's root), so they also work when a proxy serves the host under a path such as
 * https://example.com/inkside/.
 */
const STYLE_INJECT = (up) => `
<link rel="stylesheet" href="${up}artifact-assets/artifact.css">
`;

/** The artifact kit (Ink.plot, Ink.sliders, …): first in the page, so its scripts can use it. */
const KIT_INJECT = (up) => `<script src="${up}artifact-assets/artifact.js"></script>\n`;

/** App theme colours an artifact may be given (?theme=, base64url JSON) → the CSS variables they set. */
const THEME_VARS = {
  bg: "--art-bg", surface: "--art-surface", surfaceAlt: "--art-surface-alt", outline: "--art-outline",
  fg: "--art-fg", muted: "--art-muted", accent: "--art-accent", accentSoft: "--art-accent-soft",
  s1: "--art-series-1", s2: "--art-series-2", s3: "--art-series-3", warn: "--art-warn", grid: "--art-grid",
};

/** CSS for the app's theme, or "" when none was given or it does not parse. Colours only, validated. */
function themeCss(token) {
  if (typeof token !== "string" || !token || token.length > 2000) return "";
  try {
    const theme = JSON.parse(Buffer.from(token, "base64url").toString("utf8"));
    const rules = [];
    for (const [key, cssVar] of Object.entries(THEME_VARS)) {
      const v = theme?.[key];
      if (typeof v === "string" && /^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$/.test(v)) rules.push(`${cssVar}:${v}`);
    }
    if (!rules.length) return "";
    rules.push(`color-scheme:${theme.dark ? "dark" : "light"}`);
    return `<style id="ink-theme">:root{${rules.join(";")}}</style>\n`;
  } catch {
    return "";
  }
}

const KATEX_INJECT = (up) => `
<link rel="stylesheet" href="${up}katex/katex.min.css">
<script src="${up}katex/katex.min.js"></script>
<script src="${up}katex/auto-render.min.js"></script>
<script>
(function () {
  function go() {
    if (typeof renderMathInElement !== "function") return;
    try {
      renderMathInElement(document.body, {
        delimiters: [
          { left: "$$", right: "$$", display: true },
          { left: "\\\\[", right: "\\\\]", display: true },
          { left: "$", right: "$", display: false },
          { left: "\\\\(", right: "\\\\)", display: false }
        ],
        ignoredTags: ["script", "noscript", "style", "textarea", "pre", "code", "option"],
        throwOnError: false
      });
    } catch (e) {}
  }
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", go);
  } else {
    go();
  }
})();
</script>
`;

/**
 * Splice {@code inject} in ahead of {@code tag}.
 *
 * <p>Not String.replace: a `$$` in the replacement string is its escape for a
 * literal `$`, so the KaTeX config went out as `{ left: "$", display: true }` and
 * every inline `$x$` in an artifact typeset as centred display maths.
 */
function insertBefore(html, tag, inject) {
  const at = html.indexOf(tag);
  if (at < 0) return html + inject;
  return html.slice(0, at) + inject + html.slice(at);
}

/**
 * Overnight improvement notes.
 *
 * The tablet posts a line of "make this better" whenever the user thinks of one;
 * nothing runs then. A scheduled job drains this queue in the small hours, hands
 * it to Claude Code, and deploys the result, so the user states what they want
 * and finds it done rather than spending the evening supervising it.
 */
const NOTES_DIR = path.join(WORKSPACE, ".improve");
const NOTES_FILE = path.join(NOTES_DIR, "queue.json");

async function readNotes() {
  try {
    const raw = await fsp.readFile(NOTES_FILE, "utf8");
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

async function writeNotes(list) {
  await fsp.mkdir(NOTES_DIR, { recursive: true });
  await writeFileAtomic(NOTES_FILE, JSON.stringify(list, null, 2) + "\n", WORKSPACE_REAL);
}

/** What the last night that actually did something ended up doing. */
async function readLastRun() {
  try {
    return JSON.parse(await fsp.readFile(path.join(NOTES_DIR, "last-run.json"), "utf8"));
  } catch {
    return null;
  }
}

app.get("/improve/notes", async (_req, res) => {
  res.json({ notes: await readNotes(), lastRun: await readLastRun() });
});

app.post("/improve/notes", async (req, res) => {
  const text = String(req.body?.text ?? "").trim();
  if (!text) return res.status(400).json({ error: "text required" });
  const notes = await readNotes();
  notes.push({
    id: "n" + Date.now().toString(36) + Math.floor(Math.random() * 4096).toString(16),
    text,
    at: new Date().toISOString(),
  });
  await writeNotes(notes);
  res.json({ ok: true, count: notes.length });
});

/**
 * Drop a queued note. With `send: true` the note is not dropped but *dispatched*:
 * it leaves the queue and starts in the Improve chat now, so a request made at
 * 14:00 does not have to wait for 03:00. The caller follows the run like any
 * other Improve turn.
 */
app.post("/improve/notes/delete", async (req, res) => {
  const id = String(req.body?.id ?? "");
  const send = req.body?.send === true;
  const notes = await readNotes();
  const note = notes.find((n) => n.id === id);

  // Plain delete stays forgiving (a note drained by the night run is already
  // gone); asking to send it is a promise, so a missing note is an error.
  if (!note && send) return res.status(404).json({ error: "note not found" });

  const kept = notes.filter((n) => n.id !== id);
  await writeNotes(kept);

  if (send) {
    if (improveSession.status === "running") {
      return res.status(409).json({
        error: "Improve is already running — use /improve/follow to reattach.",
        ...improveStatusPayload(),
      });
    }
    // Fire-and-forget: the run outlives this HTTP connection. Status is set to
    // "running" synchronously inside runImproveSession, so a follow that arrives
    // with this reply always finds it.
    runImproveSession(note.text).catch((e) => {
      console.error("[improve] session crashed:", e?.message || e);
      if (improveSession.status === "running") {
        improveSession.status = "error";
        improveSession.error = e?.message || String(e);
        improveSession.finishedAt = Date.now();
        broadcastImprove({
          type: "error",
          error: improveSession.error,
          chatId: IMPROVE_CHAT_ID,
        });
        endImproveListeners();
      }
    });
    return res.json({ ok: true, sent: true, count: kept.length });
  }

  res.json({ ok: true, count: kept.length });
});

app.post("/improve/notes/clear", async (_req, res) => {
  await writeNotes([]);
  res.json({ ok: true, count: 0 });
});

/**
 * An artifact file's real path, or null. The agent writes .artifacts/, so a symlink there
 * must not serve a file from anywhere else.
 */
async function artifactFile(rel) {
  // Express has already URL-decoded the route parameter.
  if (String(rel).includes("\0")) return null;
  const abs = path.resolve(ARTIFACTS, rel);
  if (!isInside(abs, ARTIFACTS) || abs === ARTIFACTS) return null;
  let real;
  try {
    real = realpathLoose(abs);
  } catch {
    return null;
  }
  if (!isInside(real, path.join(WORKSPACE_REAL, ".artifacts"))) return null;
  try {
    return (await fsp.stat(real)).isFile() ? real : null;
  } catch {
    return null;
  }
}

/** Serve artifact HTML with maths support folded in; everything else is static. */
app.get(/^\/artifacts\/(.+\.html)$/, async (req, res, next) => {
  try {
    const abs = await artifactFile(req.params[0]);
    if (!abs) return next();
    let html = await fsp.readFile(abs, "utf8");
    // /artifacts/a/b.html → "../../" back to the host's root.
    const up = "../".repeat(String(req.params[0]).split("/").length);
    // Order matters: the kit first (the page's scripts use it), then the house stylesheet, then the
    // app's theme, which overrides the stylesheet's palette.
    const kit = /artifact-assets\/artifact\.js/i.test(html) ? "" : KIT_INJECT(up);
    const sheet = /artifact-assets\/artifact\.css/i.test(html) ? "" : STYLE_INJECT(up);
    const theme = themeCss(req.query.theme);
    const open = /<head[^>]*>/i.exec(html);
    if (open) {
      const at = open.index + open[0].length;
      html = html.slice(0, at) + "\n" + kit + html.slice(at);
      if (html.includes("</head>")) html = insertBefore(html, "</head>", sheet + theme);
      else html = sheet + theme + html;
    } else {
      html = kit + sheet + theme + html;
    }
    // Skip only when the page already wires KaTeX itself (avoid double-inject).
    if (!/katex\.min\.(js|css)|renderMathInElement/i.test(html)) {
      if (html.includes("</body>")) {
        html = insertBefore(html, "</body>", KATEX_INJECT(up));
      } else if (html.includes("</head>")) {
        html = insertBefore(html, "</head>", KATEX_INJECT(up));
      } else {
        html = html + KATEX_INJECT(up);
      }
    }
    // A page written without a doctype would run in quirks mode, where KaTeX renders nothing
    // (a slider's "$a$" stayed "$a$") and boxes size differently: it always gets one.
    if (!/^\s*<!doctype/i.test(html)) html = "<!DOCTYPE html>\n" + html;
    res.setHeader("Content-Type", "text/html; charset=utf-8");
    res.setHeader("Cache-Control", "no-cache");
    res.send(html);
  } catch {
    next();
  }
});

// Other artifact files (images, data). Not express.static: it follows symlinks.
app.get(/^\/artifacts\/(.+)$/, async (req, res, next) => {
  const abs = await artifactFile(req.params[0]);
  if (!abs) return next();
  res.setHeader("Cache-Control", "no-cache");
  res.sendFile(abs, { dotfiles: "allow" }, (err) => {
    if (err && !res.headersSent) next();
  });
});

await fsp.mkdir(WORKSPACE, { recursive: true });
// The host's own folders exist before any sandbox starts, so its write protection has
// real paths to hold (bubblewrap can only protect what exists).
for (const dir of [".canvas/sessions", ".canvas/pdf-text", ".trash", ".inbox", ".learning", ".study", ".improve"]) {
  await fsp.mkdir(path.join(WORKSPACE, dir), { recursive: true });
}
await canvasQueue.init();
await studyStore.init();
await learningStore.init();
await loadSessionMap();
await loadChatRefs();
await loadSessions();
startWorkspaceWatch();

/** Machinery, caches and build output churn constantly; none of it is user content. */
const WATCH_IGNORED = new Set([
  ".canvas", ".artifacts", ".study", ".learning", ".inbox", ".git", ".trash",
  "node_modules", ".venv", "venv", "__pycache__", ".DS_Store",
]);

function watchPathIgnored(rel) {
  if (!rel) return true;
  for (const part of rel.split(path.sep)) {
    if (WATCH_IGNORED.has(part)) return true;
    if (part.startsWith(".bridge-ping")) return true;
  }
  return false;
}

/**
 * Tell connected tablets when the workspace changes on disk.
 *
 * <p>The explorer was load-once: a file created or deleted by the agent, by a
 * script, or from the Mac simply never appeared. Events are coalesced because a
 * single save can emit several, and carry only the parent directory — the client
 * refreshes what it has open rather than trusting the payload.
 */
function startWorkspaceWatch() {
  let pending = new Set();
  let timer = null;
  const flush = () => {
    timer = null;
    const dirs = [...pending];
    pending = new Set();
    if (dirs.length) broadcast("files", { dirs, at: Date.now() });
  };
  try {
    fs.watch(WORKSPACE, { recursive: true }, (_type, filename) => {
      if (!filename) return;
      const rel = String(filename);
      if (watchPathIgnored(rel)) return;
      const dir = path.dirname(rel);
      pending.add(dir === "." ? "" : dir);
      if (!timer) timer = setTimeout(flush, 350);
    });
    console.log(`watching: ${WORKSPACE}`);
  } catch (e) {
    console.warn(`[watch] could not watch workspace: ${e?.message || e}`);
  }
}

// Unknown routes and thrown errors answer in JSON, like every other route —
// Express's defaults are HTML pages the app cannot show.
app.use((req, res) => {
  res.status(404).json({ error: `no route for ${req.method} ${req.path}` });
});
// eslint-disable-next-line no-unused-vars
app.use((err, req, res, _next) => {
  if (res.headersSent) return;
  let status = err.status || err.statusCode || 500;
  let message = err.message || "internal error";
  if (err.type === "entity.parse.failed") message = "request body is not valid JSON";
  if (err.type === "entity.too.large") message = "request body too large";
  if (status >= 500) console.error(`[http] ${req.method} ${req.path} id=${req.id}:`, err);
  res.status(status).json({ error: message, requestId: req.id });
});

// A stray rejected promise (a dropped stream, a failed watcher) must not take the
// whole bridge — and every running agent — down with it.
process.on("unhandledRejection", (reason) => {
  console.error("[unhandledRejection]", reason);
});

// ---- Keeping Claude Code current (see agentUpdate.mjs) ----------------------------------

/** Started by launchd itself, as a job it keeps alive: exiting is enough, launchd starts the new one. */
const LAUNCHD_JOB = (() => {
  const label = process.env.XPC_SERVICE_NAME;
  if (process.platform !== "darwin" || process.ppid !== 1 || !label || label === "0") return false;
  try {
    const info = execFileSync("launchctl", ["print", `gui/${process.getuid()}/${label}`], {
      encoding: "utf8",
      timeout: 5_000,
      stdio: ["ignore", "pipe", "ignore"],
    });
    return /properties = [^\n]*keepalive/.test(info);
  } catch {
    return false;
  }
})();
let CLAUDE_CODE_VERSION = null;
const agentUpdater = createAgentUpdater({
  hostDir: ROOT,
  enabled: process.env.INKSIDE_AUTO_UPDATE !== "0",
  isIdle: () =>
    runsByChat.size === 0 &&
    improveSession.status !== "running" &&
    requestsInFlight === 0 &&
    Date.now() - lastRequestEnded > 5_000,
  restart: (why) => restartForUpdate(why),
});

/**
 * Restarts on the new version. Under launchd the job is just ended (it is kept alive);
 * otherwise this process starts its successor, which waits for the port, and leaves.
 * Run from a terminal, it only says so: the person there restarts it.
 */
function restartForUpdate(why) {
  if (shuttingDown) return;
  if (process.stdout.isTTY) {
    console.log(`[agent-update] ${why}: restart the host to use it`);
    return;
  }
  console.log(`[agent-update] restarting for ${why}`);
  shuttingDown = true;
  httpServer.close();
  if (!LAUNCHD_JOB) {
    try {
      const child = spawn(process.execPath, process.argv.slice(1), {
        cwd: process.cwd(),
        env: { ...process.env, INKSIDE_HANDOFF: "1" },
        detached: true,
        stdio: ["ignore", "inherit", "inherit"],
      });
      child.unref();
    } catch (e) {
      console.error(`[agent-update] could not start the new host: ${e.message || e}`);
      shuttingDown = false;
      httpServer.listen(PORT, HOST);
      return;
    }
  }
  setTimeout(() => exitSurely(0), 500).unref();
}

// The last local model used is loaded again and kept (after a restart or a reboot).
startLocalRelays();
preloadLastLocal();
// Aqueduct: its relay, and its lineup now and every 30 minutes (it changes every few months).
aqueduct.start().then(() => aqueduct.refresh());
setInterval(() => aqueduct.refresh(), 30 * 60 * 1000).unref();

const httpServer = app.listen(PORT, HOST, () => {
  console.log(`Inkside host on http://${HOST}:${PORT}`);
  // A host whose file access hangs answers /health but nothing else: exit, get restarted.
  if (process.env.INKSIDE_IO_WATCHDOG !== "0") startIoWatchdog({ dir: WORKSPACE });
  console.log(`workspace: ${WORKSPACE}`);
  console.log(`app root: ${APP_ROOT}`);
  if (ADB_SERIAL) console.log(`adb serial: ${ADB_SERIAL}`);
  console.log(`claude auth: ${claudeAuthAvailable() ? "set" : "MISSING"}`);
  console.log(`canvas queue: ${canvasQueue.pendingDir}`);
  console.log(`study store: ${studyStore.root}`);
  console.log(`session map: ${sessionMap.size} chat(s)`);
  console.log(`chat sessions: ${chatSessions.size} restored`);
  console.log(`host v${BRIDGE_VERSION} · "${identity.name}" · access token required`);
  if (SHARED) {
    console.log(
      `shared: agent and scripts sandboxed · network for them: ${INTERNET ? "public internet" : SANDBOX_DOMAINS.join(", ") || "none"} · up to ${MAX_SHARED_RUNS} runs at once`
    );
    if (process.platform === "linux") {
      for (const bin of ["bwrap", "socat"]) {
        try {
          execFileSync("which", [bin], { stdio: "ignore" });
        } catch {
          console.warn(`shared: ${bin} is missing — chats and scripts will fail until it is installed`);
        }
      }
    }
  } else if (String(process.env.BRIDGE_TOKEN || "").trim()) {
    console.warn("INKSIDE_SHARED=0: the token holder gets everything this computer's user has. Only do this if the token is yours alone.");
  }
  if (IMPROVE_ENABLED) console.log("improve: on (INKSIDE_IMPROVE=1) — devices can have an agent change this repository");
  // All a device needs: the access token, with where to find this host packed in.
  const urls = connectUrls();
  if (urls.length) {
    console.log(`connect from the tablet: ⋮ → Connect a computer, then paste this access token:\n  ${encodeConnectToken(OWNER_TOKEN, urls)}`);
  } else {
    console.log("listening on this computer only: set INKSIDE_PUBLIC_URL to the address your proxy serves, so the access token can carry it (npm run token)");
  }
  // Index the PDFs once things have settled, again now and then for what synced in since
  // (an unchanged file costs a stat), and get the PDF engine's fonts and packages cached.
  setTimeout(() => {
    const t0 = Date.now();
    pdfIndex.warm().then(() => console.log(`[pdf-index] ready in ${Date.now() - t0} ms`));
    warmPdfEngine().then((ok) => console.log(ok ? "[pdf-doc] engine ready" : "[pdf-doc] engine not available (brew install tectonic)"));
  }, 15_000).unref();
  setInterval(() => void pdfIndex.warm().catch(() => {}), 120_000).unref();
  agentUpdater.claudeCodeVersion().then((v) => {
    CLAUDE_CODE_VERSION = v;
    console.log(`claude code: ${v || "?"} (${agentUpdater.state().sdkVersion ? "agent sdk " + agentUpdater.state().sdkVersion : "agent sdk missing"})${agentUpdater.state().enabled ? " · kept up to date" : ""}`);
  });
  agentUpdater.start();
});

// A host taking over from one restarting for an update: the port frees within moments.
let listenRetries = 0;
httpServer.on("error", (err) => {
  if (err && err.code === "EADDRINUSE" && process.env.INKSIDE_HANDOFF === "1" && listenRetries < 40) {
    listenRetries++;
    setTimeout(() => httpServer.listen(PORT, HOST), 250);
    return;
  }
  console.error(`[bridge] cannot listen on ${HOST}:${PORT}: ${err.message || err}`);
  exitSurely(1);
});

/** Graceful stop (launchd / Ctrl-C): stop taking requests, let in-flight ones end. */
let shuttingDown = false;
function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log(`[bridge] ${signal} — shutting down`);
  // What a running chat has written so far is kept (saved every 5 s otherwise).
  for (const s of chatSessions.values()) if (s.status === "running") void persistSession(s);
  httpServer.close(() => exitSurely(0));
  // Streams (SSE, agent runs) keep sockets open; don't wait on them forever.
  setTimeout(() => exitSurely(0), 5000).unref();
}
process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
