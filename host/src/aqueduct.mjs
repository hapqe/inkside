/**
 * TU Wien's Aqueduct AI gateway (https://datalab.tuwien.ac.at/aiml/aqueduct/) as a model
 * provider.
 *
 * Aqueduct speaks OpenAI's API (/v1/chat/completions, /v1/models); the chat agent (Claude
 * Code) speaks Anthropic's Messages API. A relay on 127.0.0.1 translates between them, so a
 * run only has to point ANTHROPIC_BASE_URL at the relay. The relay also holds the key: the
 * CLI and everything it starts only get a random per-bridge token that is worthless off
 * this computer, and the key never travels back to a device.
 *
 * Which models there are comes from Aqueduct itself (/v1/models, the lineup changes every
 * few months). What the docs say about the ones known on 2026-12-05 (context, reasoning
 * efforts, which can see images) is in KNOWN_MODELS; an unknown chat model still works,
 * with a conservative context and no effort choice.
 */
import fs from "node:fs";
import fsp from "node:fs/promises";
import http from "node:http";
import crypto from "node:crypto";
import path from "node:path";

export const AQUEDUCT_BASE_URL = (process.env.INKSIDE_AQUEDUCT_URL || "https://aqueduct.ai.datalab.tuwien.ac.at/v1").replace(/\/+$/, "");

/**
 * From the "Available Models" page and the model-compatibility report (2026-12-04).
 * Efforts are the page's "Reasoning efforts" column, plus "off" where the model really stops
 * thinking when asked to (the page's `enable_thinking: false`; tried against Aqueduct on
 * 2026-12-06: Qwen and DeepSeek do, GLM 5.3 thinks anyway, with every switch there is).
 */
const KNOWN_MODELS = {
  "deepseek-v4-vision-exp-284b": { label: "DeepSeek V4 (TU Wien)", context: 393216, efforts: ["off", "low", "high", "max"], vision: false },
  "glm-5.3-744b-experimental": { label: "GLM 5.3 (TU Wien)", context: 262144, efforts: ["low", "high", "max"], vision: false },
  "qwen-3.8-27b": { label: "Qwen 3.8 27B (TU Wien)", context: 262144, efforts: ["off", "low", "medium", "xhigh"], vision: true },
};
/** Aliases of a model already listed (qwen-3.8-27b is also "vision" and "ocr"). */
const ALIASES = new Set(["vision", "ocr"]);
/** Not chat models: speech, images, embeddings, the decision model. */
const NOT_CHAT = /embed|whisper|tts|speech|transcri|image|dall|rerank|voxtral|kokoro|piper|^d1-/i;
const FALLBACK_CONTEXT = 131072;

export function modelInfo(model) {
  const k = KNOWN_MODELS[model];
  return {
    label: k?.label || `${model} (TU Wien)`,
    context: k?.context || FALLBACK_CONTEXT,
    efforts: k?.efforts || [],
    // Unknown: pass images on and let Aqueduct say no.
    vision: k ? k.vision : true,
  };
}

/**
 * The effort a run asks for: the one given if the model has it. Without one (the Quick chat,
 * an old app) a model whose own default is its highest level gets Medium instead: Qwen
 * thinks at Extra high unasked, which kept a Professor mode answer silent for 90 s.
 */
export function defaultEffort(info, effort) {
  if (effort && info.efforts.includes(effort)) return effort;
  if (!info.efforts.includes("high") && info.efforts.includes("medium")) return "medium";
  return null;
}

/** Pretty much what OpenAI's tokenizers give for mixed text; only used for count_tokens. */
function roughTokens(s) {
  return Math.ceil(String(s || "").length / 3.5);
}

/**
 * @param {{ keyFile: string, log?: (msg: string) => void }} opts
 */
export function createAqueduct({ keyFile, log = (m) => console.log(m) }) {
  const relayToken = crypto.randomBytes(24).toString("hex");
  let relayPort = 0;
  /** @type {string[]} chat models Aqueduct listed last time */
  let models = [];
  let lastError = null;
  let refreshing = null;

  function readKey() {
    if (process.env.AQUEDUCT_API_KEY) return process.env.AQUEDUCT_API_KEY.trim();
    try {
      return fs.readFileSync(keyFile, "utf8").trim() || null;
    } catch {
      return null;
    }
  }

  const hasKey = () => Boolean(readKey());

  async function fetchModels(key) {
    const r = await fetch(`${AQUEDUCT_BASE_URL}/models`, {
      headers: { authorization: `Bearer ${key}` },
      signal: AbortSignal.timeout(15000),
    });
    if (r.status === 401 || r.status === 403) throw Object.assign(new Error("Aqueduct did not accept this key"), { status: 400 });
    if (!r.ok) throw Object.assign(new Error(`Aqueduct answered ${r.status}`), { status: 502 });
    const body = await r.json();
    const ids = (Array.isArray(body?.data) ? body.data : []).map((m) => String(m?.id || "")).filter(Boolean);
    return ids.filter((id) => !ALIASES.has(id) && !NOT_CHAT.test(id));
  }

  /** Ask Aqueduct for its lineup again (at start, after a new key, every 30 minutes). */
  function refresh() {
    if (refreshing) return refreshing;
    const key = readKey();
    if (!key) {
      models = [];
      lastError = null;
      return Promise.resolve();
    }
    refreshing = fetchModels(key)
      .then((ids) => {
        models = ids;
        lastError = null;
      })
      .catch((e) => {
        lastError = e?.message || String(e);
        // A key Aqueduct refuses offers nothing; a network hiccup keeps the last list.
        if (e?.status === 400) models = [];
        log(`[aqueduct] could not list models: ${lastError}`);
      })
      .finally(() => {
        refreshing = null;
      });
    return refreshing;
  }

  /** Check the key with Aqueduct, then keep it (only the bridge's user can read it). */
  async function saveKey(raw) {
    const key = String(raw || "").trim();
    if (!/^[\x21-\x7e]{8,512}$/.test(key)) throw Object.assign(new Error("That does not look like an API key"), { status: 400 });
    const ids = await fetchModels(key);
    await fsp.mkdir(path.dirname(keyFile), { recursive: true, mode: 0o700 });
    const tmp = `${keyFile}.${process.pid}.tmp`;
    await fsp.writeFile(tmp, key + "\n", { mode: 0o600 });
    await fsp.rename(tmp, keyFile);
    models = ids;
    lastError = null;
  }

  async function removeKey() {
    await fsp.rm(keyFile, { force: true });
    models = [];
    lastError = null;
  }

  function status() {
    return {
      keySet: hasKey(),
      // Set in the bridge's environment: the app cannot change or remove it.
      fromEnvironment: Boolean(process.env.AQUEDUCT_API_KEY),
      models: models.length,
      error: lastError,
    };
  }

  /** Flag settings for one CLI run on `model`. */
  function runSettings(model, effort) {
    const info = modelInfo(model);
    const base = `http://127.0.0.1:${relayPort}/e/${defaultEffort(info, effort) || "-"}`;
    return {
      env: {
        ANTHROPIC_BASE_URL: base,
        ANTHROPIC_MODEL: model,
        ANTHROPIC_DEFAULT_OPUS_MODEL: model,
        ANTHROPIC_DEFAULT_SONNET_MODEL: model,
        ANTHROPIC_DEFAULT_HAIKU_MODEL: model,
        ANTHROPIC_DEFAULT_FABLE_MODEL: model,
        CLAUDE_CODE_SUBAGENT_MODEL: model,
        ANTHROPIC_AUTH_TOKEN: relayToken,
        ANTHROPIC_API_KEY: "",
        // The context includes the answer; leave room for it before compacting.
        CLAUDE_CODE_AUTO_COMPACT_WINDOW: String(Math.max(16384, info.context - 32768)),
        CLAUDE_CODE_MAX_OUTPUT_TOKENS: "32000",
        CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
        // Deferred tools need Anthropic's tool_reference blocks, which OpenAI's API lacks.
        ENABLE_TOOL_SEARCH: "false",
      },
    };
  }

  const relay = http.createServer((req, res) => {
    handle(req, res).catch((e) => {
      log(`[aqueduct] relay: ${e?.stack || e}`);
      sendError(res, 502, "api_error", `Aqueduct relay: ${e?.message || e}`);
    });
  });

  async function handle(req, res) {
    const url = new URL(req.url, "http://relay");
    const m = /^\/e\/([a-z-]+)(\/v1\/messages(?:\/count_tokens)?)$/.exec(url.pathname);
    const auth = String(req.headers.authorization || "").replace(/^Bearer\s+/i, "");
    const given = [auth, String(req.headers["x-api-key"] || "")];
    if (!given.some((t) => t.length === relayToken.length && crypto.timingSafeEqual(Buffer.from(t), Buffer.from(relayToken)))) {
      return sendError(res, 401, "authentication_error", "not this bridge's token");
    }
    if (req.method !== "POST" || !m) return sendError(res, 404, "not_found_error", `no ${req.method} ${url.pathname}`);
    const body = JSON.parse((await readBody(req)).toString("utf8") || "{}");
    if (m[2].endsWith("count_tokens")) {
      const n = roughTokens(JSON.stringify([body.system, body.messages, body.tools]));
      return sendJson(res, 200, { input_tokens: n });
    }
    const key = readKey();
    if (!key) return sendError(res, 401, "authentication_error", "No Aqueduct API key on this computer: add one in Settings → AI assistant");

    const effort = m[1] === "-" ? null : m[1];
    const timing = { t0: Date.now(), model: body.model, effort, messages: (body.messages || []).length };
    const upstreamBody = toOpenAI(body, { effort, vision: modelInfo(body.model).vision });
    const ctl = new AbortController();
    res.on("close", () => {
      if (!res.writableFinished) ctl.abort();
    });
    const payload = JSON.stringify(upstreamBody);
    let up;
    try {
      up = await hedgedFetch(
        () => ({
          url: `${AQUEDUCT_BASE_URL}/chat/completions`,
          init: { method: "POST", headers: { authorization: `Bearer ${key}`, "content-type": "application/json" }, body: payload },
        }),
        { signal: ctl.signal, hedgeAfterMs: hedgeDelay(payload), log, label: body.model },
      );
    } catch (e) {
      if (ctl.signal.aborted) return;
      return sendError(res, 502, "api_error", `Aqueduct is not reachable: ${e?.cause?.message || e?.message || e}`);
    }
    if (!up.ok) {
      const text = await up.text().catch(() => "");
      let msg = text.slice(0, 500);
      try {
        msg = JSON.parse(text)?.error?.message || msg;
      } catch {
        /* not JSON */
      }
      const type =
        up.status === 401 || up.status === 403 ? "authentication_error"
          : up.status === 429 ? "rate_limit_error"
            : up.status === 400 || up.status === 422 ? "invalid_request_error"
              : up.status >= 500 ? "api_error" : "invalid_request_error";
      if (up.status === 401) msg = `Aqueduct did not accept the API key (${msg})`;
      if (up.status === 429) msg = `Aqueduct's rate limit for this key is reached, try again later (${msg})`;
      // 5xx from Aqueduct → 529-ish "overloaded" makes the CLI retry; keep it a plain error.
      return sendError(res, up.status, type, `Aqueduct: ${msg}`);
    }
    timing.headers = Date.now() - timing.t0;
    if (body.stream) {
      await streamBack(up, res, body.model, timing);
      return logTiming(log, timing);
    }
    const data = await up.json();
    timing.usage = data?.usage;
    logTiming(log, timing);
    sendJson(res, 200, fromOpenAI(data, body.model));
  }

  function start() {
    return new Promise((resolve) => {
      relay.on("error", (e) => log(`[aqueduct] relay: ${e.message}`));
      relay.listen(0, "127.0.0.1", () => {
        relayPort = relay.address().port;
        resolve(relayPort);
      });
      // Long reasoning answers: never time a request out here.
      relay.requestTimeout = 0;
      relay.headersTimeout = 60000;
    });
  }

  /**
   * One plain OpenAI chat completion on Aqueduct, outside any chat run (the snip check,
   * snipCheck.mjs): the key stays here like for the relay. Returns the parsed answer.
   */
  async function complete(openaiBody, { signal, label = openaiBody?.model || "" } = {}) {
    const key = readKey();
    if (!key) throw Object.assign(new Error("No Aqueduct API key on this computer"), { status: 503 });
    const payload = JSON.stringify(openaiBody);
    const up = await hedgedFetch(
      () => ({
        url: `${AQUEDUCT_BASE_URL}/chat/completions`,
        init: { method: "POST", headers: { authorization: `Bearer ${key}`, "content-type": "application/json" }, body: payload },
      }),
      { signal, hedgeAfterMs: hedgeDelay(payload), log, label },
    );
    if (!up.ok) {
      const text = await up.text().catch(() => "");
      throw Object.assign(new Error(`Aqueduct answered ${up.status}: ${text.slice(0, 200)}`), { status: 502 });
    }
    return up.json();
  }

  return {
    hasKey,
    saveKey,
    complete,
    removeKey,
    refresh,
    status,
    runSettings,
    start,
    models: () => models.slice(),
    stop: () => relay.close(),
  };
}

/**
 * How long to wait for Aqueduct's first byte before asking a second time. Measured on
 * 2026-12-06: a request either answers within a few seconds (a 36k-token prompt not in the
 * cache: ~4.5 s) or now and then sits 15-65 s in Aqueduct before its first byte, at random,
 * and a second, identical request sent meanwhile usually comes back at once. Larger prompts
 * get a little longer, since a first byte only comes after the whole prompt is read.
 * INKSIDE_AQUEDUCT_HEDGE_MS sets the base (0 = never ask twice).
 */
function hedgeDelay(payload) {
  const env = process.env.INKSIDE_AQUEDUCT_HEDGE_MS;
  const base = env != null && env !== "" ? Number(env) : 8000;
  if (!(base > 0)) return 0;
  return base + Math.min(30000, Math.round(roughTokens(payload) / 10)); // +1 s per 10k tokens
}

/**
 * fetch() that, when no answer has come after `hedgeAfterMs`, sends the same request once
 * more and takes whichever answers first; the other one is aborted (Aqueduct then stops it).
 * A non-OK answer only wins when no other attempt is still under way.
 * Exported for the test.
 */
export function hedgedFetch(make, { signal, hedgeAfterMs = 0, log = () => {}, label = "" } = {}) {
  return new Promise((resolve, reject) => {
    const t0 = Date.now();
    const attempts = [];
    let settled = false;
    let timer = null;
    let held = null; // the first non-OK answer or error, used when no attempt does better

    const finish = (outcome) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
      for (const a of attempts) if (!outcome.response || a.response !== outcome.response) a.ctl.abort();
      if (outcome.error) reject(outcome.error);
      else resolve(outcome.response);
    };
    const onAbort = () => finish({ error: Object.assign(new Error("aborted"), { name: "AbortError" }) });
    const bad = (a, outcome) => {
      a.done = true;
      if (settled) return;
      if (!held) held = outcome;
      else outcome.response?.body?.cancel().catch(() => {});
      // Before a second attempt is under way this answer stands; after, wait for the other.
      if (attempts.every((x) => x.done)) finish(held);
    };

    const start = (n) => {
      const a = { ctl: new AbortController(), done: false, response: null };
      attempts.push(a);
      const { url, init } = make();
      fetch(url, { ...init, signal: a.ctl.signal }).then(
        (response) => {
          if (settled) return void response.body?.cancel().catch(() => {});
          a.response = response;
          if (!response.ok) return bad(a, { response });
          a.done = true;
          if (attempts.length > 1) {
            const secs = ((Date.now() - t0) / 1000).toFixed(1);
            log(`[aqueduct] ${label}: ${n ? "the second request" : "the first request after all"} answered first (${secs} s)`);
          }
          finish({ response });
        },
        (error) => bad(a, { error }),
      );
    };

    if (signal?.aborted) return onAbort();
    signal?.addEventListener("abort", onAbort);
    start(0);
    if (hedgeAfterMs > 0) {
      timer = setTimeout(() => {
        if (settled) return;
        log(`[aqueduct] ${label}: no answer after ${(hedgeAfterMs / 1000).toFixed(0)} s, asking a second time`);
        start(1);
      }, hedgeAfterMs);
      if (typeof timer.unref === "function") timer.unref();
    }
  });
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function sendJson(res, status, obj) {
  if (res.headersSent) return res.end();
  res.writeHead(status, { "content-type": "application/json" });
  res.end(JSON.stringify(obj));
}

function sendError(res, status, type, message) {
  sendJson(res, status, { type: "error", error: { type, message } });
}

// ---------------------------------------------------------------------------
// Anthropic Messages → OpenAI Chat Completions

function textOf(content) {
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return "";
  return content
    .map((b) => (b?.type === "text" ? b.text : b?.type === "document" ? documentText(b) : ""))
    .filter(Boolean)
    .join("\n\n");
}

function documentText(b) {
  const s = b.source || {};
  if (s.type === "text") return `${b.title ? `# ${b.title}\n` : ""}${s.data || ""}`;
  return `[${b.title || "a document"} is attached but this model cannot read it here]`;
}

function imagePart(b, vision) {
  const s = b.source || {};
  if (!vision) return { type: "text", text: "[an image is attached, but this model cannot see images]" };
  if (s.type === "base64") return { type: "image_url", image_url: { url: `data:${s.media_type};base64,${s.data}` } };
  if (s.type === "url") return { type: "image_url", image_url: { url: s.url } };
  return { type: "text", text: "[an image this model cannot be shown]" };
}

/** User blocks → OpenAI parts; a plain string when there is only text. */
function userParts(blocks, vision) {
  const parts = [];
  for (const b of blocks) {
    if (b?.type === "text" && b.text) parts.push({ type: "text", text: b.text });
    else if (b?.type === "image") parts.push(imagePart(b, vision));
    else if (b?.type === "document") parts.push({ type: "text", text: documentText(b) });
  }
  if (parts.every((p) => p.type === "text")) return parts.map((p) => p.text).join("\n\n");
  return parts;
}

/**
 * Claude Code opens its system prompt with "x-anthropic-billing-header: cc_version=….<hash>",
 * and the hash differs from run to run (each chat message is a run). Aqueduct reuses what it
 * already read of a prompt only up to the first character that differs, so with that line
 * in it re-read the whole ~30k-token system prompt and tool list for every message. It means
 * nothing to Aqueduct: it is left out.
 */
const BILLING_LINE = /^\s*x-anthropic-billing-header:[^\n]*(\n+|$)/;

function systemText(system) {
  const blocks = typeof system === "string" ? [{ type: "text", text: system }] : Array.isArray(system) ? system : [];
  return textOf(
    blocks
      .map((b) => (b?.type === "text" && typeof b.text === "string" ? { ...b, text: b.text.replace(BILLING_LINE, "") } : b))
      .filter((b) => !(b?.type === "text" && !b.text.trim())),
  );
}

export function toOpenAI(body, { effort = null, vision = true } = {}) {
  const messages = [];
  const system = systemText(body.system);
  if (system) messages.push({ role: "system", content: system });
  for (const msg of body.messages || []) {
    const blocks = typeof msg.content === "string" ? [{ type: "text", text: msg.content }] : msg.content || [];
    if (msg.role === "assistant") {
      const text = blocks.filter((b) => b.type === "text").map((b) => b.text).join("");
      const calls = blocks
        .filter((b) => b.type === "tool_use")
        .map((b) => ({ id: b.id, type: "function", function: { name: b.name, arguments: JSON.stringify(b.input ?? {}) } }));
      if (!text && !calls.length) continue;
      const out = { role: "assistant", content: text || null };
      if (calls.length) out.tool_calls = calls;
      messages.push(out);
      continue;
    }
    // A user turn: tool results first (OpenAI wants them right after the calls), then the rest.
    const rest = [];
    const images = [];
    for (const b of blocks) {
      if (b?.type !== "tool_result") {
        rest.push(b);
        continue;
      }
      const inner = typeof b.content === "string" ? [{ type: "text", text: b.content }] : b.content || [];
      let text = inner.filter((x) => x.type === "text").map((x) => x.text).join("\n");
      const pics = inner.filter((x) => x.type === "image");
      if (pics.length) {
        text += `${text ? "\n" : ""}[${pics.length === 1 ? "the image follows" : `${pics.length} images follow`} below]`;
        images.push(...pics);
      }
      if (b.is_error) text = `Error: ${text}`;
      messages.push({ role: "tool", tool_call_id: b.tool_use_id, content: text || "(no output)" });
    }
    // Tool results cannot carry images in OpenAI's API: they come as a user message after.
    const content = userParts([...images, ...rest], vision);
    if (typeof content === "string" ? content : content.length) messages.push({ role: "user", content });
  }

  const out = {
    model: body.model,
    messages,
    stream: Boolean(body.stream),
  };
  if (body.stream) out.stream_options = { include_usage: true };
  if (body.max_tokens) out.max_tokens = body.max_tokens;
  if (typeof body.temperature === "number") out.temperature = body.temperature;
  if (typeof body.top_p === "number") out.top_p = body.top_p;
  if (Array.isArray(body.stop_sequences) && body.stop_sequences.length) out.stop = body.stop_sequences.slice(0, 4);
  const tools = (body.tools || []).filter((t) => t?.name && t.input_schema);
  if (tools.length) {
    out.tools = tools.map((t) => ({
      type: "function",
      function: { name: t.name, description: t.description || "", parameters: t.input_schema },
    }));
    const tc = body.tool_choice;
    if (tc?.type === "any") out.tool_choice = "required";
    else if (tc?.type === "tool") out.tool_choice = { type: "function", function: { name: tc.name } };
    else if (tc?.type === "none") out.tool_choice = "none";
    if (tc?.disable_parallel_tool_use) out.parallel_tool_calls = false;
  }
  // Aqueduct takes the reasoning effort as a chat-template argument (its docs). "off" turns
  // thinking off: Qwen's template reads enable_thinking, DeepSeek's reads thinking.
  if (effort === "off") out.chat_template_kwargs = { enable_thinking: false, thinking: false };
  else if (effort) out.chat_template_kwargs = { reasoning_effort: effort, enable_thinking: true };
  return out;
}

// ---------------------------------------------------------------------------
// OpenAI Chat Completions → Anthropic Messages

const STOP = { stop: "end_turn", length: "max_tokens", tool_calls: "tool_use", function_call: "tool_use", content_filter: "refusal" };

/**
 * Thinking blocks need a signature; only this relay ever reads them back (and drops them:
 * Aqueduct's models do not get earlier reasoning again), so any fixed one does.
 */
const THINKING_SIGNATURE = "aqueduct-relay";

function msgId() {
  return `msg_aq_${crypto.randomBytes(12).toString("hex")}`;
}

function parseArgs(s) {
  if (!s) return {};
  try {
    const v = JSON.parse(s);
    return v && typeof v === "object" ? v : { value: v };
  } catch {
    return { _raw: s };
  }
}

export function fromOpenAI(data, model) {
  const choice = data?.choices?.[0] || {};
  const msg = choice.message || {};
  const content = [];
  const reasoning = msg.reasoning_content || msg.reasoning;
  if (reasoning) content.push({ type: "thinking", thinking: reasoning, signature: THINKING_SIGNATURE });
  if (msg.content) content.push({ type: "text", text: msg.content });
  for (const c of msg.tool_calls || []) {
    content.push({ type: "tool_use", id: c.id || `toolu_aq_${crypto.randomBytes(8).toString("hex")}`, name: c.function?.name, input: parseArgs(c.function?.arguments) });
  }
  const toolUsed = content.some((b) => b.type === "tool_use");
  return {
    id: msgId(),
    type: "message",
    role: "assistant",
    model,
    content,
    stop_reason: toolUsed ? "tool_use" : STOP[choice.finish_reason] || "end_turn",
    stop_sequence: null,
    usage: { input_tokens: data?.usage?.prompt_tokens || 0, output_tokens: data?.usage?.completion_tokens || 0 },
  };
}

/**
 * One line per request in the bridge log: how long Aqueduct took to the first byte, the first
 * thought and the first word of the answer, and how much of the prompt it had cached.
 */
function logTiming(log, t) {
  const s = (ms) => (ms == null ? "–" : `${(ms / 1000).toFixed(1)} s`);
  const u = t.usage || {};
  const prompt = u.prompt_tokens || 0;
  const cached = u.prompt_tokens_details?.cached_tokens || 0;
  log(
    `[aqueduct] ${t.model}${t.effort ? ` (${t.effort})` : ""}: ${t.messages} messages, ` +
      `${(prompt / 1000).toFixed(1)}k tokens in (${(cached / 1000).toFixed(1)}k cached), ${u.completion_tokens || 0} out; ` +
      `first byte ${s(t.headers)}, thinking ${s(t.firstThink)}, text ${s(t.firstText)}, tool ${s(t.firstTool)}, done ${s(Date.now() - t.t0)}`,
  );
}

/** Turn Aqueduct's SSE chunks into Anthropic's stream events, as they arrive. */
async function streamBack(up, res, model, timing = {}) {
  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache", connection: "keep-alive" });
  const send = (event, data) => res.write(`event: ${event}\ndata: ${JSON.stringify({ type: event, ...data })}\n\n`);
  const tr = createStreamTranslator(model, send);
  const reader = up.body.getReader();
  const dec = new TextDecoder();
  let buf = "";
  // While the model only reasons nothing reaches the CLI; a ping now and then keeps it waiting.
  const ping = setInterval(() => send("ping", {}), 15000);
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let i;
      while ((i = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, i).replace(/\r$/, "");
        buf = buf.slice(i + 1);
        if (!line.startsWith("data:")) continue;
        const payload = line.slice(5).trim();
        if (!payload || payload === "[DONE]") continue;
        let chunk;
        try {
          chunk = JSON.parse(payload);
        } catch {
          continue;
        }
        if (chunk.usage) timing.usage = chunk.usage;
        const d = chunk.choices?.[0]?.delta;
        if (d && timing.t0) {
          const now = Date.now() - timing.t0;
          if (timing.firstThink == null && (d.reasoning_content || d.reasoning)) timing.firstThink = now;
          if (timing.firstText == null && d.content) timing.firstText = now;
          if (timing.firstTool == null && d.tool_calls?.length) timing.firstTool = now;
        }
        if (chunk.error) {
          send("error", { error: { type: "api_error", message: `Aqueduct: ${chunk.error.message || JSON.stringify(chunk.error)}` } });
          tr.failed = true;
          continue;
        }
        tr.chunk(chunk);
      }
    }
  } catch (e) {
    if (!res.destroyed) send("error", { error: { type: "api_error", message: `Aqueduct stream broke off: ${e?.message || e}` } });
    tr.failed = true;
  } finally {
    clearInterval(ping);
  }
  if (!tr.failed) tr.finish();
  res.end();
}

/** Exported for the test: feed OpenAI chunks, get Anthropic events through `send`. */
export function createStreamTranslator(model, send) {
  let started = false;
  let index = -1;
  let open = null; // { kind: "thinking" } | { kind: "text" } | { kind: "tool", key }
  const tools = new Map(); // OpenAI tool index → our block index
  let finish = null;
  let usage = { input_tokens: 0, output_tokens: 0 };
  let toolUsed = false;

  function begin() {
    if (started) return;
    started = true;
    send("message_start", {
      message: { id: msgId(), type: "message", role: "assistant", model, content: [], stop_reason: null, stop_sequence: null, usage: { input_tokens: 0, output_tokens: 0 } },
    });
  }
  function close() {
    if (open?.kind === "thinking") send("content_block_delta", { index, delta: { type: "signature_delta", signature: THINKING_SIGNATURE } });
    if (open) send("content_block_stop", { index });
    open = null;
  }

  const api = {
    failed: false,
    chunk(c) {
      begin();
      if (c.usage) usage = { input_tokens: c.usage.prompt_tokens || 0, output_tokens: c.usage.completion_tokens || 0 };
      const ch = c.choices?.[0];
      if (!ch) return;
      const d = ch.delta || {};
      // The reasoning goes on as Anthropic thinking: the chat shows "thinking…" at once
      // instead of "requesting" until the answer itself starts, which can take minutes.
      // Aqueduct sends it twice per chunk (reasoning_content and reasoning): one is enough.
      const thought = [d.reasoning_content, d.reasoning].find((x) => typeof x === "string" && x) || "";
      if (thought) {
        if (open?.kind !== "thinking") {
          close();
          index++;
          open = { kind: "thinking" };
          send("content_block_start", { index, content_block: { type: "thinking", thinking: "", signature: "" } });
        }
        send("content_block_delta", { index, delta: { type: "thinking_delta", thinking: thought } });
      }
      if (typeof d.content === "string" && d.content) {
        if (open?.kind !== "text") {
          close();
          index++;
          open = { kind: "text" };
          send("content_block_start", { index, content_block: { type: "text", text: "" } });
        }
        send("content_block_delta", { index, delta: { type: "text_delta", text: d.content } });
      }
      for (const t of d.tool_calls || []) {
        const k = t.index ?? 0;
        if (!tools.has(k) || open?.kind !== "tool" || open.key !== k) {
          if (!tools.has(k)) {
            close();
            index++;
            tools.set(k, index);
            open = { kind: "tool", key: k };
            toolUsed = true;
            send("content_block_start", {
              index,
              content_block: { type: "tool_use", id: t.id || `toolu_aq_${crypto.randomBytes(8).toString("hex")}`, name: t.function?.name || "", input: {} },
            });
          } else {
            // Arguments for a call already closed: Anthropic's stream cannot go back to it.
            continue;
          }
        }
        const args = t.function?.arguments;
        if (args) send("content_block_delta", { index, delta: { type: "input_json_delta", partial_json: args } });
      }
      if (ch.finish_reason) finish = ch.finish_reason;
    },
    finish() {
      begin();
      close();
      send("message_delta", {
        delta: { stop_reason: toolUsed ? "tool_use" : STOP[finish] || "end_turn", stop_sequence: null },
        usage,
      });
      send("message_stop", {});
    },
  };
  return api;
}
