/**
 * Aqueduct (src/aqueduct.mjs) without TU Wien: a fake OpenAI-compatible gateway stands in.
 * The key is checked before it is kept and never handed out; the relay turns Anthropic
 * Messages into Chat Completions and back (plain and streamed, text and tool calls); and,
 * unless --no-cli, a real Claude Code run through the relay calls a tool and answers.
 *
 *   node scripts/test_aqueduct.mjs [--no-cli]
 */
import http from "node:http";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let failed = 0;
function check(name, ok, detail = "") {
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${!ok && detail ? ` — ${detail}` : ""}`);
  if (!ok) failed++;
}

const GOOD_KEY = "sk-test-aqueduct-key-123";
const seen = [];
/** What the fake model says next, per request: a function of the OpenAI request. */
let script = () => ({ text: "hello" });
/** How many of the next chat requests hang without a byte (Aqueduct now and then does). */
let stallNext = 0;
let stalledClosed = 0;

const fake = http.createServer((req, res) => {
  const chunks = [];
  req.on("data", (c) => chunks.push(c));
  req.on("end", () => {
    if (req.headers.authorization !== `Bearer ${GOOD_KEY}`) {
      res.writeHead(401, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "Authentication Required" } }));
    }
    if (req.url === "/v1/models") {
      res.writeHead(200, { "content-type": "application/json" });
      return res.end(JSON.stringify({ data: ["qwen-3.8-27b", "vision", "whisper-large", "glm-5.3-744b-experimental", "qwen3-embedding-4b"].map((id) => ({ id })) }));
    }
    const body = JSON.parse(Buffer.concat(chunks).toString() || "{}");
    seen.push(body);
    if (stallNext > 0) {
      stallNext--;
      res.on("close", () => stalledClosed++);
      return; // never answers; the relay has to give up on it
    }
    const out = script(body);
    if (!body.stream) {
      res.writeHead(200, { "content-type": "application/json" });
      return res.end(JSON.stringify({
        choices: [{
          message: {
            content: out.text || null,
            tool_calls: out.tool ? [{ id: "call_1", type: "function", function: { name: out.tool.name, arguments: JSON.stringify(out.tool.input) } }] : undefined,
          },
          finish_reason: out.tool ? "tool_calls" : "stop",
        }],
        usage: { prompt_tokens: 10, completion_tokens: 3 },
      }));
    }
    res.writeHead(200, { "content-type": "text/event-stream" });
    const send = (o) => res.write(`data: ${JSON.stringify(o)}\n\n`);
    // Like Aqueduct: the reasoning twice in one chunk, under both names.
    send({ choices: [{ delta: { role: "assistant", reasoning_content: "thinking…", reasoning: "thinking…" } }] });
    if (out.text) for (const piece of out.text.match(/.{1,4}/gs)) send({ choices: [{ delta: { content: piece } }] });
    if (out.tool) {
      const args = JSON.stringify(out.tool.input);
      send({ choices: [{ delta: { tool_calls: [{ index: 0, id: "call_s1", type: "function", function: { name: out.tool.name, arguments: "" } }] } }] });
      send({ choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: args.slice(0, 5) } }] } }] });
      send({ choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: args.slice(5) } }] } }] });
    }
    send({ choices: [{ delta: {}, finish_reason: out.tool ? "tool_calls" : "stop" }] });
    send({ choices: [], usage: { prompt_tokens: 42, completion_tokens: 7 } });
    res.end("data: [DONE]\n\n");
  });
});
await new Promise((r) => fake.listen(0, "127.0.0.1", r));
process.env.INKSIDE_AQUEDUCT_URL = `http://127.0.0.1:${fake.address().port}/v1`;
delete process.env.AQUEDUCT_API_KEY;

const { createAqueduct, toOpenAI, hedgedFetch, modelInfo } = await import("../src/aqueduct.mjs");
const dir = fs.mkdtempSync(path.join(os.tmpdir(), "aqueduct-test-"));
const keyFile = path.join(dir, "cfg", "aqueduct.key");
const aq = createAqueduct({ keyFile, log: () => {} });
const port = await aq.start();

// --- the key
check("no key: nothing offered", !aq.hasKey() && aq.models().length === 0);
let err = null;
await aq.saveKey("sk-wrong-key-000").catch((e) => (err = e));
check("a key Aqueduct refuses is not kept", err?.status === 400 && !fs.existsSync(keyFile), err?.message);
err = null;
await aq.saveKey("short").catch((e) => (err = e));
check("something that is no key is refused", err?.status === 400);
await aq.saveKey(`  ${GOOD_KEY}\n`);
check("a good key is kept, readable only by this user", fs.readFileSync(keyFile, "utf8").trim() === GOOD_KEY && (fs.statSync(keyFile).mode & 0o077) === 0);
check("chat models only (no aliases, speech, embeddings)", JSON.stringify(aq.models()) === JSON.stringify(["qwen-3.8-27b", "glm-5.3-744b-experimental"]), JSON.stringify(aq.models()));
check("status says set, never the key", aq.status().keySet && !JSON.stringify(aq.status()).includes(GOOD_KEY));

const settings = aq.runSettings("qwen-3.8-27b", "xhigh");
const env = settings.env;
check("runs get the relay and its token, not the key", env.ANTHROPIC_BASE_URL === `http://127.0.0.1:${port}/e/xhigh` && !JSON.stringify(settings).includes(GOOD_KEY));
check("an effort Qwen does not take becomes Medium, not its own Extra high", aq.runSettings("qwen-3.8-27b", "max").env.ANTHROPIC_BASE_URL.endsWith("/e/medium") && aq.runSettings("qwen-3.8-27b", null).env.ANTHROPIC_BASE_URL.endsWith("/e/medium"));
check("a model with High keeps its own default when none is given", aq.runSettings("deepseek-v4-vision-exp-284b", null).env.ANTHROPIC_BASE_URL.endsWith("/e/-"));
const token = env.ANTHROPIC_AUTH_TOKEN;

async function relay(body, { tok = token, effort = "-" } = {}) {
  const r = await fetch(`http://127.0.0.1:${port}/e/${effort}/v1/messages?beta=true`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${tok}` },
    body: JSON.stringify(body),
  });
  return { status: r.status, text: await r.text() };
}

// --- the relay
check("the relay refuses a wrong token", (await relay({ model: "qwen-3.8-27b", messages: [] }, { tok: "x".repeat(48) })).status === 401);

script = () => ({ text: "Hi there" });
let r = await relay({ model: "qwen-3.8-27b", max_tokens: 100, system: [{ type: "text", text: "Be brief." }], messages: [{ role: "user", content: "Hello" }] }, { effort: "xhigh" });
let j = JSON.parse(r.text);
check("plain answer comes back as a Message", r.status === 200 && j.content?.[0]?.text === "Hi there" && j.stop_reason === "end_turn" && j.usage.input_tokens === 10, r.text);
const last = seen.at(-1);
check("system prompt and effort reach Aqueduct", last.messages[0].role === "system" && last.messages[0].content === "Be brief." && last.chat_template_kwargs?.reasoning_effort === "xhigh");

// Every level the TU lists per model can be picked, plus "off" where thinking really stops.
check("DeepSeek V4: off, low, high, max", JSON.stringify(modelInfo("deepseek-v4-vision-exp-284b").efforts) === JSON.stringify(["off", "low", "high", "max"]));
check("GLM 5.3: low, high, max (it thinks even when told not to)", JSON.stringify(modelInfo("glm-5.3-744b-experimental").efforts) === JSON.stringify(["low", "high", "max"]));
check("Qwen 3.8: off, low, medium, xhigh", JSON.stringify(modelInfo("qwen-3.8-27b").efforts) === JSON.stringify(["off", "low", "medium", "xhigh"]));
check("off reaches the relay URL", aq.runSettings("qwen-3.8-27b", "off").env.ANTHROPIC_BASE_URL.endsWith("/e/off"));
check("off is not offered where it does nothing", aq.runSettings("glm-5.3-744b-experimental", "off").env.ANTHROPIC_BASE_URL.endsWith("/e/-"));
r = await relay({ model: "qwen-3.8-27b", max_tokens: 100, messages: [{ role: "user", content: "Hello" }] }, { effort: "off" });
check("off turns thinking off, with no effort", r.status === 200 && seen.at(-1).chat_template_kwargs?.enable_thinking === false && seen.at(-1).chat_template_kwargs?.thinking === false && !("reasoning_effort" in seen.at(-1).chat_template_kwargs));
for (const [m, e] of [["deepseek-v4-vision-exp-284b", "max"], ["glm-5.3-744b-experimental", "low"], ["qwen-3.8-27b", "medium"]]) {
  check(`${m} ${e} reaches Aqueduct`, aq.runSettings(m, e).env.ANTHROPIC_BASE_URL.endsWith(`/e/${e}`) && toOpenAI({ model: m, messages: [] }, { effort: e }).chat_template_kwargs.reasoning_effort === e);
}

// A conversation with a tool round and an image in the tool result.
const conv = toOpenAI({
  model: "glm-5.3-744b-experimental",
  messages: [
    { role: "user", content: [{ type: "text", text: "Look at it" }] },
    { role: "assistant", content: [{ type: "thinking", thinking: "hm", signature: "x" }, { type: "text", text: "Reading." }, { type: "tool_use", id: "tu1", name: "Read", input: { file_path: "a.png" } }] },
    { role: "user", content: [{ type: "tool_result", tool_use_id: "tu1", content: [{ type: "text", text: "png" }, { type: "image", source: { type: "base64", media_type: "image/png", data: "AAAA" } }] }, { type: "text", text: "and?" }] },
  ],
  tools: [{ name: "Read", description: "read", input_schema: { type: "object", properties: {} } }],
}, { vision: false });
check("tool calls and results map to OpenAI's", conv.messages[1].tool_calls?.[0]?.function?.name === "Read" && conv.messages[2].role === "tool" && conv.messages[2].tool_call_id === "tu1" && conv.tools[0].function.name === "Read", JSON.stringify(conv.messages));
check("a model that cannot see gets a note instead of the image", conv.messages[3].role === "user" && typeof conv.messages[3].content === "string" && conv.messages[3].content.includes("cannot see"), JSON.stringify(conv.messages[3]));
const seeing = toOpenAI({ model: "qwen-3.8-27b", messages: [{ role: "user", content: [{ type: "image", source: { type: "base64", media_type: "image/png", data: "AAAA" } }, { type: "text", text: "?" }] }] }, { vision: true });
check("a model that can see gets the image", seeing.messages[0].content[0].image_url?.url === "data:image/png;base64,AAAA");

script = () => ({ text: "Done ok", tool: { name: "Bash", input: { command: "ls -la" } } });
r = await relay({ model: "qwen-3.8-27b", max_tokens: 100, stream: true, messages: [{ role: "user", content: "list" }] });
const events = r.text.split("\n\n").filter(Boolean).map((b) => JSON.parse(b.split("\n").find((l) => l.startsWith("data:")).slice(5)));
const types = events.map((e) => e.type);
const text = events.filter((e) => e.delta?.type === "text_delta").map((e) => e.delta.text).join("");
const json = events.filter((e) => e.delta?.type === "input_json_delta").map((e) => e.delta.partial_json).join("");
const toolStart = events.find((e) => e.content_block?.type === "tool_use");
const end = events.find((e) => e.type === "message_delta");
check("stream: Anthropic's event order", types[0] === "message_start" && types.at(-1) === "message_stop" && types.at(-2) === "message_delta", types.join(","));
check("stream: text and tool call arrive whole", text === "Done ok" && toolStart?.content_block?.name === "Bash" && JSON.parse(json).command === "ls -la", `${text} ${json}`);
check("stream: blocks open and close in turn", JSON.stringify(types.filter((t) => t.startsWith("content_block_s"))) === JSON.stringify(["content_block_start", "content_block_stop", "content_block_start", "content_block_stop", "content_block_start", "content_block_stop"]));
const thinking = events.filter((e) => e.delta?.type === "thinking_delta").map((e) => e.delta.thinking).join("");
check("stream: the reasoning comes first, as thinking, once", events.find((e) => e.type === "content_block_start")?.content_block?.type === "thinking" && thinking === "thinking…" && events.some((e) => e.delta?.type === "signature_delta"), thinking);
check("stream: stop reason and usage", end?.delta?.stop_reason === "tool_use" && end?.usage?.output_tokens === 7);

// Claude Code's billing line differs per run; with it Aqueduct could not reuse the prompt it read.
const billed = toOpenAI({ model: "qwen-3.8-27b", system: [{ type: "text", text: "x-anthropic-billing-header: cc_version=2.1.337.ef8; cc_entrypoint=sdk-cli;" }, { type: "text", text: "You are Inkside's agent." }], messages: [{ role: "user", content: "hi" }] });
const billedStr = toOpenAI({ model: "qwen-3.8-27b", system: "x-anthropic-billing-header: cc_version=2.1.337.be9; cc_entrypoint=sdk-cli;\n\nYou are Inkside's agent.", messages: [{ role: "user", content: "hi" }] });
check("the per-run billing line is not sent to Aqueduct", billed.messages[0].content === "You are Inkside's agent." && billedStr.messages[0].content === "You are Inkside's agent.", JSON.stringify([billed.messages[0], billedStr.messages[0]]));

// Aqueduct sometimes sits on a request for a minute: ask a second time and take the first answer.
process.env.INKSIDE_AQUEDUCT_HEDGE_MS = "300";
script = () => ({ text: "Fast" });
stallNext = 1;
stalledClosed = 0;
let t0 = Date.now();
r = await relay({ model: "qwen-3.8-27b", max_tokens: 100, stream: true, messages: [{ role: "user", content: "hi" }] });
await new Promise((res) => setTimeout(res, 100));
check("a hanging request is asked again and the second answers", r.status === 200 && r.text.includes("\"Fast\"") && Date.now() - t0 < 5000, `${r.status} ${Date.now() - t0} ms`);
check("...and the hanging one is let go", stalledClosed === 1, `closed ${stalledClosed}`);
process.env.INKSIDE_AQUEDUCT_HEDGE_MS = "0";

// hedgedFetch on its own: a refusal before the second try stands at once; an abort stops all.
const refuse = http.createServer((q, s) => { s.writeHead(429); s.end("{}"); });
await new Promise((res) => refuse.listen(0, "127.0.0.1", res));
t0 = Date.now();
const refused = await hedgedFetch(() => ({ url: `http://127.0.0.1:${refuse.address().port}/`, init: {} }), { hedgeAfterMs: 2000 });
check("a refusal comes back at once, without a second try", refused.status === 429 && Date.now() - t0 < 1500);
refuse.close();
stallNext = 2;
stalledClosed = 0;
const ac = new AbortController();
const pend = hedgedFetch(() => ({ url: `${process.env.INKSIDE_AQUEDUCT_URL}/chat/completions`, init: { method: "POST", headers: { authorization: `Bearer ${GOOD_KEY}` }, body: "{}" } }), { signal: ac.signal, hedgeAfterMs: 100 });
await new Promise((res) => setTimeout(res, 300));
ac.abort();
const abortedErr = await pend.catch((e) => e);
await new Promise((res) => setTimeout(res, 100));
check("stopping the run lets go of both tries", abortedErr?.name === "AbortError" && stalledClosed === 2, `${abortedErr} closed=${stalledClosed}`);
stallNext = 0;

const ct = await fetch(`http://127.0.0.1:${port}/e/-/v1/messages/count_tokens`, {
  method: "POST", headers: { "content-type": "application/json", "x-api-key": token },
  body: JSON.stringify({ model: "qwen-3.8-27b", messages: [{ role: "user", content: "hello world" }] }),
});
check("count_tokens is answered here", ct.status === 200 && (await ct.json()).input_tokens > 0);

// --- a real CLI run through the relay
if (!process.argv.includes("--no-cli")) {
  const { query } = await import("@anthropic-ai/claude-agent-sdk");
  const work = fs.mkdtempSync(path.join(os.tmpdir(), "aqueduct-cli-"));
  fs.writeFileSync(path.join(work, "note.txt"), "the secret word is PELICAN\n");
  seen.length = 0;
  script = (body) => {
    const sawResult = body.messages.some((m) => m.role === "tool" && String(m.content).includes("PELICAN"));
    if (sawResult) return { text: "The word is PELICAN." };
    if (body.tools?.some((t) => t.function.name === "Read")) return { tool: { name: "Read", input: { file_path: path.join(work, "note.txt") } } };
    return { text: "title" };
  };
  let answer = "";
  let error = null;
  try {
    for await (const m of query({
      prompt: "What is the secret word in note.txt?",
      options: {
        cwd: work,
        model: "qwen-3.8-27b",
        settings: aq.runSettings("qwen-3.8-27b", "low"),
        settingSources: [],
        allowedTools: ["Read"],
        tools: ["Read"],
        permissionMode: "bypassPermissions",
        maxTurns: 4,
      },
    })) {
      if (m.type === "result") {
        answer = m.result || "";
        if (m.is_error) error = m.subtype + " " + (m.errors || []).join(";");
      }
    }
  } catch (e) {
    error = e?.message || String(e);
  }
  check("Claude Code reads a file through Aqueduct's relay and answers", answer.includes("PELICAN") && !error, `${error || ""} answer=${answer.slice(0, 200)} requests=${seen.length}`);
  check("...and Aqueduct got the model and tools", seen.some((b) => b.model === "qwen-3.8-27b" && b.tools?.length));
  fs.rmSync(work, { recursive: true, force: true });
}

await aq.removeKey();
check("removing the key offers nothing again", !aq.hasKey() && aq.models().length === 0 && !fs.existsSync(keyFile));

aq.stop();
fake.close();
fs.rmSync(dir, { recursive: true, force: true });
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
