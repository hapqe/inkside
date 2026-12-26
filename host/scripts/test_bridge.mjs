#!/usr/bin/env node
/**
 * Bridge smoke tests.
 *
 * Starts a bridge on a scratch port against a throwaway workspace, exercises the
 * push channel, the canvas command queue and the study store, then tears down.
 *
 *   node scripts/test_bridge.mjs          # offline checks only, no API calls
 *   node scripts/test_bridge.mjs --agent  # also drives a real Claude query (costs credit)
 */

import { spawn } from "node:child_process";
import http from "node:http";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { encodeConnectToken, decodeConnectToken } from "../src/connectToken.mjs";
import { createAuth } from "../src/auth.mjs";
import { LearningStore } from "../src/learning.mjs";
import { splitDocument, readSlice, sliceFileName, PAGE_GAP } from "../src/inkSplit.mjs";
import { PDFDocument } from "pdf-lib";
import { isPublicIp, isPublicHost, createInternetGate, createNetworkNotes, createToolGuard } from "../src/confine.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.join(__dirname, "..", "src", "server.mjs");
const PORT = Number(process.env.TEST_PORT || 8799);
const BASE = `http://127.0.0.1:${PORT}`;
const WITH_AGENT = process.argv.includes("--agent");

let passed = 0;
let failed = 0;

function check(name, ok, detail = "") {
  if (ok) {
    passed++;
    console.log(`  ok   ${name}`);
  } else {
    failed++;
    console.log(`  FAIL ${name}${detail ? ` — ${detail}` : ""}`);
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** The test host's own access token (it makes one on first start); sent on every request. */
let MAIN_TOKEN = "";
const rawFetch = globalThis.fetch;
globalThis.fetch = (url, init = {}) => {
  if (MAIN_TOKEN && String(url).startsWith(BASE)) {
    const headers = new Headers(init.headers || {});
    if (!headers.has("authorization")) headers.set("authorization", `Bearer ${MAIN_TOKEN}`);
    init = { ...init, headers };
  }
  return rawFetch(url, init);
};

async function json(method, route, body) {
  const res = await fetch(BASE + route, {
    method,
    headers: body ? { "Content-Type": "application/json" } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  let parsed = null;
  try {
    parsed = await res.json();
  } catch {
    /* some routes return text */
  }
  return { status: res.status, body: parsed };
}

/** A request with headers fetch() will not send (Host). */
function rawRequest(port, { method = "GET", path: p = "/", headers = {} } = {}) {
  return new Promise((resolve, reject) => {
    const all = { ...(MAIN_TOKEN && port === PORT ? { Authorization: `Bearer ${MAIN_TOKEN}` } : {}), ...headers };
    const req = http.request({ host: "127.0.0.1", port, method, path: p, headers: all }, (res) => {
      let body = "";
      res.on("data", (d) => (body += d));
      res.on("end", () => resolve({ status: res.statusCode, body }));
    });
    req.on("error", reject);
    req.end();
  });
}

/** Collects SSE frames in the background until aborted. */
function openEvents() {
  const ctrl = new AbortController();
  const frames = [];
  const done = (async () => {
    const res = await fetch(BASE + "/events", { signal: ctrl.signal });
    const reader = res.body.getReader();
    const dec = new TextDecoder();
    let buf = "";
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += dec.decode(value, { stream: true });
        let i;
        while ((i = buf.indexOf("\n\n")) >= 0) {
          const raw = buf.slice(0, i);
          buf = buf.slice(i + 2);
          const ev = /^event: (.+)$/m.exec(raw);
          const data = /^data: (.+)$/m.exec(raw);
          if (ev && data) {
            try {
              frames.push({ event: ev[1], data: JSON.parse(data[1]) });
            } catch {
              /* ignore */
            }
          }
        }
      }
    } catch {
      /* aborted */
    }
  })();
  return { frames, close: () => ctrl.abort(), done };
}

async function main() {
  const ws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-bridge-test-"));
  console.log(`workspace: ${ws}\n`);
  // A run the previous host process was in the middle of, with the steps it had taken.
  await fsp.mkdir(path.join(ws, ".canvas", "sessions"), { recursive: true });
  await fsp.writeFile(
    path.join(ws, ".canvas", "sessions", "left-behind.json"),
    JSON.stringify({
      chatId: "left-behind",
      status: "running",
      text: "Half an answer",
      request: "explain this",
      startedAt: Date.now() - 60_000,
      steps: [{ message: "Read notes.md", status: "completed" }, { message: "Shell ls", status: "running" }],
    })
  );
  // A turn the host answered, whose device never heard back.
  await fsp.writeFile(
    path.join(ws, ".canvas", "sessions", "answered.json"),
    JSON.stringify({
      chatId: "answered",
      status: "finished",
      text: "The whole answer",
      request: "continue",
      turnId: "turn-1",
      startedAt: Date.now() - 60_000,
      finishedAt: Date.now() - 30_000,
      steps: [],
    })
  );

  // Session files a crash, an old version or a stray editor could leave behind.
  const sess = path.join(ws, ".canvas", "sessions");
  await fsp.writeFile(path.join(sess, "corrupt.json"), "{\"chatId\": \"corr");
  await fsp.writeFile(path.join(sess, "numeric.json"), JSON.stringify({ chatId: 42, status: "running" }));
  await fsp.writeFile(path.join(sess, "null.json"), "null");
  await fsp.writeFile(path.join(sess, "array.json"), "[1,2]");
  await fsp.writeFile(path.join(sess, "notes.txt"), "not a session");
  await fsp.mkdir(path.join(sess, "folder.json"));
  await fsp.writeFile(path.join(sess, "odd.json"), JSON.stringify({ chatId: "odd", status: "running", steps: "not a list", text: 5, turnId: 7 }));

  const server = spawn(process.execPath, [SERVER], {
    env: {
      ...process.env,
      PORT: String(PORT),
      WORKSPACE_ROOT: ws,
      BRIDGE_LOG_DIR: path.join(ws, ".logs"),
      BRIDGE_TOKEN: "",
      INKSIDE_IMPROVE: "1",
      INKSIDE_STATE_DIR: path.join(ws, ".host-state"),
      INKSIDE_AUTO_UPDATE: "0",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  const logs = [];
  server.stdout.on("data", (d) => logs.push(String(d)));
  server.stderr.on("data", (d) => logs.push(String(d)));

  try {
    // Wait for boot.
    let up = false;
    for (let i = 0; i < 40; i++) {
      try {
        const r = await fetch(BASE + "/health");
        if (r.ok) {
          up = true;
          break;
        }
      } catch {
        /* not yet */
      }
      await sleep(250);
    }
    if (!up) throw new Error(`bridge did not start:\n${logs.join("")}`);
    MAIN_TOKEN = (await fsp.readFile(path.join(ws, ".host-state", "owner-token"), "utf8")).trim();
    check("a host without BRIDGE_TOKEN makes its own access token", MAIN_TOKEN.length >= 16);
    check("and it is required, even from this computer",
      (await rawFetch(BASE + "/files?path=.")).status === 401);

    console.log("health");
    const health = await json("GET", "/health");
    check("responds ok", health.body?.ok === true);
    check("reports per-chat runs", Array.isArray(health.body?.activeChats));
    check("reports claude backend", health.body?.backend === "claude-agent-sdk");
    check("reports improve session", health.body?.improve?.status === "idle");
    check("improve chat id fixed", health.body?.improve?.chatId === "app-improve");
    check(
      "reports the active provider",
      ["claude", "deepseek", "local"].includes(health.body?.provider?.provider)
    );
    // The provider block travels to the tablet, so it may never carry key material.
    check(
      "provider block leaks no key material",
      !JSON.stringify(health.body?.provider || {}).includes("sk-")
    );

    console.log("\nimprove endpoints");
    const win = await json("GET", "/improve/window");
    check("improve window always open", win.body?.open === true);
    check("improve window shape", typeof win.body?.open === "boolean");
    const improveStatus = await json("GET", "/improve/status");
    check("improve status idle", improveStatus.body?.status === "idle");
    check("improve status has window", improveStatus.body?.window?.open === true);
    const followIdle = await json("POST", "/improve/follow", {});
    check("follow rejects when idle", followIdle.status === 409);
    const improveEmpty = await json("POST", "/improve/stream", { message: "" });
    check("improve stream requires message", improveEmpty.status === 400);
    // The tablet renders the user's bubble from this after a night run it never
    // sent, so it must be present even while idle.
    check("improve status carries the request", typeof improveStatus.body?.request === "string");

    console.log("\nimprove notes");
    const addNote = await json("POST", "/improve/notes", { text: "sharpen the eraser" });
    check("note queued", addNote.body?.ok === true && addNote.body?.count === 1);
    check("empty note rejected", (await json("POST", "/improve/notes", { text: "  " })).status === 400);
    const listed = await json("GET", "/improve/notes");
    const note = listed.body?.notes?.[0];
    check("note listed", note?.text === "sharpen the eraser");
    // The panel prints this stamp next to each note, so it has to stay parseable.
    check("note carries an ISO timestamp", typeof note?.at === "string" && !Number.isNaN(Date.parse(note.at)));
    const dropped = await json("POST", "/improve/notes/delete", { id: note?.id });
    check("note deleted by id", dropped.body?.count === 0);
    // Plain delete stays forgiving; a note already drained by the night run is gone.
    const droppedAgain = await json("POST", "/improve/notes/delete", { id: note?.id });
    check("plain delete of a missing note is a no-op", droppedAgain.body?.ok === true);
    // Sending is a promise: a note that is not there is an error, not a silent skip.
    // (Only ever tested with a missing id — a real one would start an agent run.)
    const sendMissing = await json("POST", "/improve/notes/delete", {
      id: "n-does-not-exist",
      send: true,
    });
    check("send of a missing note is refused", sendMissing.status === 404);

    console.log("\nprovider");
    const prov = await json("GET", "/improve/provider");
    check("provider reported", ["claude", "deepseek", "local"].includes(prov.body?.provider));
    check("provider key status is masked", ["set", "missing"].includes(prov.body?.keyStatus));
    check("provider reports auth", typeof prov.body?.hasApiKey === "boolean");
    check(
      "provider response leaks no key material",
      !JSON.stringify(prov.body || {}).includes("sk-")
    );
    // Devices pick a model (and effort) per chat; the provider follows from it.
    const userSettings = path.join(os.homedir(), ".claude", "settings.json");
    const readUserSettings = () => { try { return fs.readFileSync(userSettings, "utf8"); } catch { return null; } };
    const settingsBefore = readUserSettings();
    const agentSettings = await json("GET", "/agent/settings");
    const models = agentSettings.body?.models || [];
    check("models offered", models.length > 0 && models.every((m) => m.id && m.label && m.provider && Array.isArray(m.efforts)));
    check("Claude models carry effort levels", models.filter((m) => m.provider === "claude").every((m) => m.efforts.includes("high")));
    check("a default model is named", models.some((m) => m.id === agentSettings.body?.defaultModel));
    check("no provider switch any more", (await json("POST", "/improve/provider", { provider: "local" })).status === 404);
    const badModel = await json("POST", "/agent/model", { model: "gpt-9" });
    check("unknown default model rejected", badModel.status === 400);
    check("model settings leave ~/.claude/settings.json alone", readUserSettings() === settingsBefore);

    console.log("\ncommand validation");
    const badOp = await json("POST", "/canvas/command", { op: "note.teleport" });
    check("unknown op rejected", badOp.status === 400);
    const disabledCreate = await json("POST", "/canvas/command", { op: "note.create", text: "nope" });
    check("note.create disabled", disabledCreate.status === 400);
    check(
      "note.create error names disable",
      String(disabledCreate.body?.error || "").includes("disabled")
    );
    const disabledImage = await json("POST", "/canvas/command", { op: "image.add", path: "a.png" });
    check("image.add disabled", disabledImage.status === 400);
    const missing = await json("POST", "/canvas/command", { op: "file.open" });
    check("missing required field rejected", missing.status === 400);
    const badField = await json("POST", "/canvas/command", { op: "file.open", path: "a.py", colour: "blue" });
    check("unknown field rejected", badField.status === 400);

    console.log("\npush channel");
    const es = openEvents();
    await sleep(400);
    check("client gets hello", es.frames.some((f) => f.event === "hello"));

    // Placement ops written into pending/ must be rejected, not pushed.
    const pending = path.join(ws, ".canvas", "pending");
    await fsp.mkdir(pending, { recursive: true });
    await fsp.writeFile(
      path.join(pending, "t1.json"),
      JSON.stringify({ op: "note.create", text: "from a file" })
    );
    await sleep(700);
    const canvasFrame = es.frames.find((f) => f.event === "canvas");
    check("note.create file does not reach client", !canvasFrame);
    const rejectedNote = await fsp.readdir(path.join(ws, ".canvas", "rejected")).catch(() => []);
    check(
      "note.create file is quarantined",
      rejectedNote.some((n) => n.includes("t1.json"))
    );

    await fsp.writeFile(
      path.join(pending, "open1.json"),
      JSON.stringify({ op: "file.open", path: "demo.py" })
    );
    await sleep(700);
    const openFrame = es.frames.find((f) => f.event === "canvas");
    check("file.open reaches client", Boolean(openFrame));
    check(
      "command carries an assigned id",
      Boolean(openFrame?.data?.commands?.[0]?.id)
    );
    const batchId = openFrame?.data?.batchId;

    const applied = await fsp.readdir(path.join(ws, ".canvas", "applied")).catch(() => []);
    check("ingested file leaves pending", applied.some((n) => n.endsWith("open1.json")));

    await fsp.writeFile(path.join(pending, "bad.json"), "{not json");
    await sleep(700);
    const rejected = await fsp.readdir(path.join(ws, ".canvas", "rejected")).catch(() => []);
    check("malformed file is quarantined", rejected.length > 0);

    console.log("\nack and replay");
    es.close();
    await sleep(200);
    const es2 = openEvents();
    await sleep(600);
    check(
      "unacked batch replays to a reconnecting client",
      es2.frames.some((f) => f.event === "canvas" && f.data?.replay === true)
    );
    const ack = await json("POST", "/canvas/ack", { batchId, ok: true });
    check("ack accepted", ack.body?.known === true);
    es2.close();
    await sleep(200);
    const es3 = openEvents();
    await sleep(600);
    const stillReplayed = es3.frames.filter(
      (f) => f.event === "canvas" && f.data?.batchId === batchId
    );
    check("acked batch no longer replays", stillReplayed.length === 0);
    es3.close();

    console.log("\ncanvas state");
    await json("POST", "/canvas/state", {
      textFields: [{ id: "n1", text: "a note", cx: 10, cy: 20 }],
      editorPath: "open.py",
      images: [{ cx: 1, cy: 2, png: "BASE64SHOULDNOTPERSIST" }],
      strokes: [{ colorName: "blue", samples: [[1, 2, 3]] }],
    });
    const stateRaw = await fsp.readFile(path.join(ws, ".canvas", "state.json"), "utf8");
    check("base64 image payload stripped", !stateRaw.includes("BASE64SHOULDNOTPERSIST"));
    check("stroke samples stripped", !stateRaw.includes("[1,2,3]") && !stateRaw.includes("[1, 2, 3]"));

    const promptRes = await fetch(BASE + "/canvas/prompt");
    const promptText = await promptRes.text();
    check("prompt lists the note by id", promptText.includes("text id=n1"));
    check("prompt lists the editor file", promptText.includes("open.py"));
    check("prompt does not invent canvas sheets", !promptText.includes("at (0,0)"));

    console.log("\nartifact serving");
    await fsp.mkdir(path.join(ws, ".artifacts"), { recursive: true });
    await fsp.writeFile(
      path.join(ws, ".artifacts", "t.html"),
      "<html><head></head><body><p>inline $x$ and display $$y$$</p></body></html>"
    );
    const artRes = await fetch(BASE + "/artifacts/t.html");
    const artHtml = await artRes.text();
    check("house stylesheet linked", artHtml.includes("/artifact-assets/artifact.css"));
    check("katex wired in", artHtml.includes("renderMathInElement"));
    // String.replace eats `$$` in the replacement, which turned the display
    // delimiter into `$` and typeset every inline `$x$` as centred display maths.
    check(
      "display delimiter survives injection",
      artHtml.includes('{ left: "$$", right: "$$", display: true }')
    );
    check(
      "inline delimiter still inline",
      artHtml.includes('{ left: "$", right: "$", display: false }')
    );
    check("page body kept", artHtml.includes("inline $x$ and display $$y$$"));
    // Relative links, so the host also works under a proxy path (https://example.com/inkside/).
    check("injected links are relative to the page",
      artHtml.includes('href="../artifact-assets/artifact.css"') && artHtml.includes('src="../katex/katex.min.js"'));
    await fsp.mkdir(path.join(ws, ".artifacts", "deep"), { recursive: true });
    await fsp.writeFile(path.join(ws, ".artifacts", "deep", "n.html"), "<html><head></head><body>n</body></html>");
    const nested = await (await fetch(BASE + "/artifacts/deep/n.html")).text();
    check("…and climb back from nested artifacts", nested.includes('href="../../artifact-assets/artifact.css"'));
    // The kit and the app's theme.
    check("artifact kit is served", (await fetch(BASE + "/artifact-assets/artifact.js")).ok);
    const themeToken = Buffer.from(JSON.stringify({ bg: "#101418", accent: "#7FD1C7", fg: "red;}body{x:y", dark: 1 })).toString("base64url");
    await fsp.writeFile(path.join(ws, ".artifacts", "k.html"), "<div id=a></div><script>Ink.plot('#a',{series:[]})</script>");
    const themed = await (await fetch(BASE + "/artifacts/k.html?theme=" + themeToken)).text();
    const iKit = themed.indexOf("artifact-assets/artifact.js");
    const iSheet = themed.indexOf("artifact-assets/artifact.css");
    const iTheme = themed.indexOf('id="ink-theme"');
    check("kit comes first, then the stylesheet, then the theme", iKit >= 0 && iKit < iSheet && iSheet < iTheme, `${iKit} ${iSheet} ${iTheme}`);
    check("theme sets the app's colours", themed.includes("--art-bg:#101418") && themed.includes("--art-accent:#7FD1C7") && themed.includes("color-scheme:dark"));
    check("a theme value that is not a colour is dropped", !themed.includes("body{x:y") && !themed.includes("--art-fg"));
    const plain = await (await fetch(BASE + "/artifacts/k.html?theme=not-base64!!")).text();
    check("a broken theme is ignored", !plain.includes("ink-theme") && plain.includes("artifact.css"));
    await fsp.writeFile(path.join(ws, ".artifacts", "h.html"), "<html><head><script>window.early=1</script></head><body>x</body></html>");
    const withHead = await (await fetch(BASE + "/artifacts/h.html?theme=" + themeToken)).text();
    check("with a head, the kit precedes the page's own scripts",
      withHead.indexOf("artifact.js") < withHead.indexOf("window.early") && withHead.indexOf("artifact.css") < withHead.indexOf('id="ink-theme"'));

    console.log("\nstudy store");
    await json("POST", "/study/reviews", {
      reviews: [
        { topic: "weak", grade: 1 },
        { topic: "weak", grade: 2 },
        { topic: "weak", grade: 5 },
        { topic: "strong", grade: 5 },
        { topic: "strong", grade: 4 },
        { topic: "strong", grade: 5 },
      ],
    });
    const stats = await json("GET", "/study/stats");
    check("reviews counted", stats.body?.totalReviews === 6);
    check("weakest topic ranked first", stats.body?.topics?.[0]?.topic === "weak");
    check("lapse rate computed", Math.abs((stats.body?.topics?.[0]?.lapseRate ?? 0) - 0.667) < 0.01);

    const preview = await json("POST", "/chat/preview", {
      message: "hi",
    });
    const prompt = preview.body?.prompt || "";
    check("prompt carries study history", prompt.includes("[Study history"));
    check("prompt carries canvas contents", prompt.includes("[Document]"));
    check("prompt forbids ink and images", prompt.includes("never place or edit them"));
    check("prompt offers page and text ops", prompt.includes("page.move") && prompt.includes("text.add"));
    check("prompt does not advertise note.create", !prompt.includes("note.create"));
    check("prompt does not inject prior chat turns", !prompt.includes("[Prior turns in this chat"));
    check("weak topic surfaced, strong topic not", prompt.includes("weak") && !/- strong:/.test(prompt));

    console.log("\nlibrary moves into projects");
    await fsp.mkdir(path.join(ws, "libproj"), { recursive: true });
    await fsp.writeFile(path.join(ws, "libproj", ".ccproject"), "", "utf8");
    await fsp.mkdir(path.join(ws, "libfolder"), { recursive: true });
    await fsp.writeFile(path.join(ws, "shared-a.pdf"), "%PDF-1.4", "utf8");
    await fsp.writeFile(path.join(ws, "shared-b.pdf"), "%PDF-1.4 b", "utf8");
    await fsp.writeFile(path.join(ws, "libproj", "shared-b.pdf"), "%PDF-1.4 kept", "utf8");
    const pdfIn = await json("POST", "/library/move", { from: "shared-a.pdf", toDir: "libproj" });
    check("shared PDF moves into a project", pdfIn.status === 200 && pdfIn.body?.path === "libproj/shared-a.pdf"
      && fs.existsSync(path.join(ws, "libproj", "shared-a.pdf")) && !fs.existsSync(path.join(ws, "shared-a.pdf")));
    const pdfClash = await json("POST", "/library/move", { from: "shared-b.pdf", toDir: "libproj" });
    check("library move refuses to overwrite", pdfClash.status === 409
      && fs.readFileSync(path.join(ws, "libproj", "shared-b.pdf"), "utf8") === "%PDF-1.4 kept"
      && fs.existsSync(path.join(ws, "shared-b.pdf")));
    const folderIn = await json("POST", "/library/move", { from: "libfolder", toDir: "libproj" });
    check("folders still cannot move into a project", folderIn.status === 400
      && fs.existsSync(path.join(ws, "libfolder")));

    console.log("\nexplorer file operations");
    await fsp.mkdir(path.join(ws, "proj"), { recursive: true });
    await fsp.writeFile(path.join(ws, "proj", "a.txt"), "hello", "utf8");
    const mk = await json("POST", "/fs/mkdir", { parent: "proj", name: "sub" });
    check("fs mkdir", mk.status === 200 && mk.body?.path === "proj/sub");
    const mkDup = await json("POST", "/fs/mkdir", { parent: "proj", name: "sub" });
    check("fs mkdir refuses existing", mkDup.status === 409);
    const badName = await json("POST", "/fs/mkdir", { parent: "proj", name: "../x" });
    check("fs mkdir rejects path names", badName.status === 400);
    const cp1 = await json("POST", "/fs/copy", { from: "proj/a.txt", toDir: "proj" });
    check("fs copy next to itself gets a copy name", cp1.body?.path === "proj/a copy.txt");
    const mv = await json("POST", "/fs/move", { from: "proj/a copy.txt", toDir: "proj/sub" });
    check("fs move into folder", mv.status === 200 && mv.body?.path === "proj/sub/a copy.txt");
    const intoSelf = await json("POST", "/fs/move", { from: "proj/sub", toDir: "proj/sub" });
    check("fs move refuses folder into itself", intoSelf.status === 400);
    const rn = await json("POST", "/fs/rename", { path: "proj/sub/a copy.txt", name: "b.txt" });
    check("fs rename", rn.status === 200 && rn.body?.path === "proj/sub/b.txt");
    const rnClash = await json("POST", "/fs/rename", { path: "proj/sub/b.txt", name: "b.txt" });
    check("fs rename to same name is a no-op", rnClash.status === 200);
    const del = await json("POST", "/fs/delete", { path: "proj/sub" });
    let gone = false;
    try { await fsp.stat(path.join(ws, "proj", "sub")); } catch { gone = true; }
    check("fs delete moves to trash", del.status === 200 && gone
      && String(del.body?.trashed || "").startsWith(".trash/"));
    const rootDel = await json("POST", "/fs/delete", { path: "." });
    check("fs delete refuses the workspace root", rootDel.status === 400);
    const outside = await json("POST", "/fs/delete", { path: "../etc" });
    check("fs delete refuses paths outside the workspace", outside.status === 400);

    console.log("\ncanvas capture tool");
    const { parsePageSpec } = await import("../src/canvasTool.mjs");
    check("page spec: current by default", parsePageSpec().mode === "current");
    check("page spec: range", JSON.stringify(parsePageSpec("2-4").list) === "[2,3,4]");
    check("page spec: list dedupes", JSON.stringify(parsePageSpec("3,1,3").list) === "[3,1]");
    let specError = false;
    try { parsePageSpec("page five"); } catch { specError = true; }
    check("page spec: rejects nonsense", specError);
    const esCap = openEvents();
    await sleep(300);
    const capPromise = json("POST", "/canvas/capture", { kind: "pages", pages: "2-3" });
    let capFrame = null;
    for (let i = 0; i < 40 && !capFrame; i++) {
      capFrame = esCap.frames.find((f) => f.event === "capture");
      if (!capFrame) await sleep(100);
    }
    check("capture request reaches the tablet channel",
      capFrame?.data?.kind === "pages" && JSON.stringify(capFrame?.data?.pages?.list) === "[2,3]");
    const tinyJpeg = Buffer.from("fake-jpeg-bytes").toString("base64");
    const answer = await json("POST", "/canvas/capture-result", {
      id: capFrame?.data?.id,
      ok: true,
      document: "course/sheet.pdf",
      currentPage: 2,
      pageCount: 5,
      images: [{ page: 2, data: tinyJpeg }, { page: 3, data: tinyJpeg }],
    });
    check("tablet answer accepted", answer.status === 200);
    const capRes = await capPromise;
    check("capture resolves with the tablet's pages",
      capRes.status === 200 && capRes.body?.images?.length === 2 && capRes.body?.currentPage === 2);
    const late = await json("POST", "/canvas/capture-result", { id: capFrame?.data?.id, ok: true });
    check("a second answer for the same id is refused", late.status === 404);
    esCap.close();

    console.log("\nproject of a document");
    await fsp.mkdir(path.join(ws, "courses", "algebra", "week1"), { recursive: true });
    await fsp.writeFile(path.join(ws, "courses", "algebra", ".ccproject"), JSON.stringify({ name: "Algebra" }));
    await fsp.writeFile(path.join(ws, "courses", "algebra", "week1", "sheet.pdf"), "%PDF-1.4");
    const po = await json("GET", "/project-of?path=" + encodeURIComponent("courses/algebra/week1/sheet.pdf"));
    check("finds the enclosing project", po.body?.project === "courses/algebra" && po.body?.name === "Algebra");
    await fsp.writeFile(path.join(ws, "loose.pdf"), "%PDF-1.4");
    const none = await json("GET", "/project-of?path=loose.pdf");
    check("loose documents have no project", none.status === 200 && none.body?.project === null);

    console.log("\nupload without overwriting");
    const up1 = await json("POST", "/file/write-binary", {
      path: "proj/up.txt", base64: Buffer.from("first").toString("base64"), unique: true,
    });
    const up2 = await json("POST", "/file/write-binary", {
      path: "proj/up.txt", base64: Buffer.from("second").toString("base64"), unique: true,
    });
    const firstKept = await fsp.readFile(path.join(ws, "proj", "up.txt"), "utf8").catch(() => "");
    check("first upload keeps its name", up1.body?.path === "proj/up.txt");
    check("second upload gets a free name", up2.body?.path === "proj/up (2).txt" && firstKept === "first");

    console.log("\nsync");
    await fsp.mkdir(path.join(ws, "sync-t", "node_modules"), { recursive: true });
    await fsp.mkdir(path.join(ws, "sync-t", ".secret"), { recursive: true });
    await fsp.writeFile(path.join(ws, "sync-t", "a.txt"), "a");
    await fsp.writeFile(path.join(ws, "sync-t", "node_modules", "x.js"), "x");
    await fsp.writeFile(path.join(ws, "sync-t", ".secret", "k"), "k");
    await fsp.writeFile(path.join(ws, "sync-t", ".hidden"), "h");
    await fsp.mkdir(path.join(ws, ".inkside", "doc_states"), { recursive: true });
    await fsp.writeFile(path.join(ws, ".inkside", "doc_states", "abc.json"), "{}");
    const wantT = 1_700_000_000_000;
    await json("POST", "/file/write-binary", {
      path: "sync-t/stamped.bin", base64: Buffer.from("zz").toString("base64"), mtimeMs: wantT,
    });
    const man = await json("GET", "/sync/manifest");
    const paths = (man.body?.files || []).map((f) => f.path);
    check("the manifest lists documents", paths.includes("sync-t/a.txt"));
    check("it leaves out hidden and dependency folders",
      !paths.some((p) => p.includes("node_modules") || p.includes(".secret") || p.endsWith(".hidden")));
    check("handwriting state is mirrored too", paths.includes(".inkside/doc_states/abc.json"));

    // A long document's handwriting passes 25 MB (lang.pdf: 29 MB); it used to be left out.
    const bigInk = Buffer.alloc(30_000_000, 0x61);
    const upBig = await json("POST", "/file/write-binary", {
      path: ".inkside/doc_states/big.json", base64: bigInk.toString("base64"), mtimeMs: wantT,
    });
    check("30 MB of handwriting uploads", upBig.status === 200, JSON.stringify(upBig.body));
    const man2 = await json("GET", "/sync/manifest");
    const big = (man2.body?.files || []).find((f) => f.path === ".inkside/doc_states/big.json");
    check("and is in the manifest", big?.size === 30_000_000, JSON.stringify(big));
    const down = await fetch(BASE + "/file/binary?path=" + encodeURIComponent(".inkside/doc_states/big.json"));
    check("and downloads", down.status === 200 && (await down.arrayBuffer()).byteLength === 30_000_000);
    await fsp.rm(path.join(ws, ".inkside", "doc_states", "big.json"));
    // Over the limit: still listed (marked), or a device takes it for deleted and deletes its copy.
    await fsp.writeFile(path.join(ws, ".inkside", "doc_states", "huge.json"), Buffer.alloc(64_000_001, 0x61));
    const man3 = await json("GET", "/sync/manifest");
    const huge = (man3.body?.files || []).find((f) => f.path === ".inkside/doc_states/huge.json");
    check("a file over the limit is listed as tooLarge", huge?.tooLarge === true, JSON.stringify(huge));
    const small = (man3.body?.files || []).find((f) => f.path === ".inkside/doc_states/abc.json");
    check("others are not marked", small && !small.tooLarge);
    await fsp.rm(path.join(ws, ".inkside", "doc_states", "huge.json"));

    console.log("\nink a device replaces is kept");
    const inkRel = ".inkside/doc_states/ink.json";
    const inkAbs = path.join(ws, inkRel);
    const inkCopies = async () => {
      const idx = JSON.parse(await fsp.readFile(path.join(ws, ".trash", ".index.json"), "utf8").catch(() => "{}"));
      const names = Object.keys(idx).filter((n) => idx[n].inkBackup && idx[n].original === inkRel).sort();
      return Promise.all(names.map(async (n) => ({ name: n, why: idx[n].inkBackup,
        body: await fsp.readFile(path.join(ws, ".trash", n), "utf8").catch(() => null) })));
    };
    const upInk = (body, mtimeMs, extra = {}) => json("POST", "/file/write-binary",
      { path: inkRel, base64: Buffer.from(body).toString("base64"), mtimeMs, ...extra });
    const evening = 1_790_000_000_000;
    await fsp.writeFile(inkAbs, "evening ink");
    await fsp.utimes(inkAbs, new Date(evening), new Date(evening));
    const staleUp = await upInk("afternoon ink", evening - 6 * 3600_000);
    let copies = await inkCopies();
    check("a stale upload still lands", staleUp.status === 200 && (await fsp.readFile(inkAbs, "utf8")) === "afternoon ink");
    check("...and the newer ink it replaced is in the trash",
      copies.length === 1 && copies[0].body === "evening ink" && copies[0].why === "stale upload", JSON.stringify(copies));
    await upInk("more ink", evening + 60_000);
    check("an ordinary newer save soon after makes no copy", (await inkCopies()).length === 1);
    await upInk("same", evening + 120_000);
    await upInk("same", evening + 180_000, { keepPrevious: true });
    check("re-sending identical content makes no copy", (await inkCopies()).length === 1);
    await upInk("conflict winner", evening + 240_000, { keepPrevious: true });
    copies = await inkCopies();
    check("keepPrevious keeps the loser of a conflict",
      copies.length === 2 && copies.some((c) => c.body === "same" && c.why === "conflict"), JSON.stringify(copies.map((c) => c.body)));
    for (let i = 0; i < 22; i++) await upInk(`v${i}`, evening + 300_000 + i * 1000, { keepPrevious: true });
    await new Promise((r) => setTimeout(r, 200));
    copies = await inkCopies();
    check("only the newest 20 copies per file are kept",
      copies.length === 20 && copies.every((c) => c.body !== null) && !copies.some((c) => c.body === "evening ink"),
      JSON.stringify(copies.map((c) => c.body)));

    console.log("\nink an upload takes away is kept");
    const slice = (n, images = 0) => JSON.stringify({ documentPath: "a.pdf", pageCount: 1,
      strokes: Array.from({ length: n }, (_, i) => ({ color: 1, packed: `s${i}` })),
      images: Array.from({ length: images }, (_, i) => ({ id: `img${i}` })), textFields: [] });
    const bigRel = ".inkside/doc_states/evening.json";
    const bigCopies = async () => {
      const idx = JSON.parse(await fsp.readFile(path.join(ws, ".trash", ".index.json"), "utf8").catch(() => "{}"));
      return Object.keys(idx).filter((n) => idx[n].original === bigRel).map((n) => idx[n].inkBackup);
    };
    const upSlice = (body, mtimeMs) => json("POST", "/file/write-binary",
      { path: bigRel, base64: Buffer.from(body).toString("base64"), mtimeMs });
    await upSlice(slice(100, 2), evening);
    await upSlice(slice(101, 2), evening + 1000);
    const before = (await bigCopies()).length;
    await upSlice(slice(98, 2), evening + 2000);
    check("erasing a few strokes makes no copy", (await bigCopies()).length === before);
    // A device sends a day-old copy as a fresh edit (newer timestamp): the evening's ink is kept.
    await upSlice(slice(40, 0), evening + 3000);
    const after = await bigCopies();
    check("an upload dropping many strokes keeps the copy it replaced",
      after.length === before + 1 && after.includes("ink removed"), JSON.stringify(after));
    await upSlice(slice(40, 1), evening + 4000);
    await upSlice(slice(40, 0), evening + 5000);
    check("...so does one dropping an image", (await bigCopies()).length === before + 2);
    // Earlier versions (the app): the kept copies are listed with their document and readable.
    {
      const trash = await json("GET", "/fs/trash");
      const kept = (trash.body?.items || []).filter((it) => it.original === bigRel);
      check("kept ink copies are listed under their document", kept.length >= 2, JSON.stringify(trash.body).slice(0, 200));
      const one = kept[0];
      const got = one ? await fetch(BASE + "/fs/trash/ink?name=" + encodeURIComponent(one.name)) : null;
      const text = got ? await got.text() : "";
      check("...and can be read back to restore", got?.status === 200 && text.startsWith("{"), String(got?.status));
      const other = await fetch(BASE + "/fs/trash/ink?name=" + encodeURIComponent("../server.mjs"));
      check("...while nothing else in or past the trash can", other.status === 400);
    }
    await json("POST", "/file/write-binary", { path: "sync-t/plain.txt", base64: Buffer.from("1").toString("base64") });
    await json("POST", "/file/write-binary", { path: "sync-t/plain.txt", base64: Buffer.from("2").toString("base64"), mtimeMs: 1 });
    check("other files are not backed up", !(await fsp.readdir(path.join(ws, ".trash"))).some((n) => n.endsWith("plain.txt")));
    const stamped = (man.body?.files || []).find((f) => f.path === "sync-t/stamped.bin");
    check("an upload can keep the sender's timestamp", stamped && stamped.mtimeMs === wantT);

    console.log("\nsync never replaces what it has not seen, nor writes what arrived damaged");
    {
      const crypto = await import("node:crypto");
      const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
      const body = Buffer.from("version one");
      const w1 = await json("POST", "/file/write-binary", {
        path: "sync-t/cas.txt", base64: body.toString("base64"), mtimeMs: 1_000_000, sha256: sha(body), expect: { absent: true },
      });
      check("a new file goes up when nothing is there", w1.status === 200, JSON.stringify(w1.body));
      const w2 = await json("POST", "/file/write-binary", {
        path: "sync-t/cas.txt", base64: Buffer.from("other").toString("base64"), mtimeMs: 2_000_000, expect: { absent: true },
      });
      check("...but not over a file that appeared meanwhile", w2.status === 409 && w2.body?.changed === true);
      const w3 = await json("POST", "/file/write-binary", {
        path: "sync-t/cas.txt", base64: Buffer.from("v2").toString("base64"), mtimeMs: 2_000_000,
        expect: { size: body.length, mtimeMs: 999 },
      });
      check("a copy changed since the device looked is not replaced", w3.status === 409);
      const w4 = await json("POST", "/file/write-binary", {
        path: "sync-t/cas.txt", base64: Buffer.from("v2").toString("base64"), mtimeMs: 2_000_000,
        expect: { size: body.length, mtimeMs: 1_000_000 }, sha256: sha(Buffer.from("v2")),
      });
      check("the copy the device saw is replaced", w4.status === 200, JSON.stringify(w4.body));
      const bad = await json("POST", "/file/write-binary", {
        path: "sync-t/cas.txt", base64: Buffer.from("v3").toString("base64"), mtimeMs: 3_000_000, sha256: sha(Buffer.from("v4")),
      });
      check("an upload whose checksum does not match is not written", bad.status === 400 && bad.body?.damaged === true);
      const got = await fetch(BASE + "/file/binary?path=" + encodeURIComponent("sync-t/cas.txt"));
      const gotBody = Buffer.from(await got.arrayBuffer());
      check("the file is still the last good copy", gotBody.toString() === "v2");
      check("a read says the size and checksum of what it sends",
        got.headers.get("x-inkside-size") === "2" && got.headers.get("x-inkside-sha256") === sha(Buffer.from("v2")));
      const d1 = await json("POST", "/fs/delete", { path: "sync-t/cas.txt", expect: { size: 2, mtimeMs: 1 } });
      check("a delete of a copy changed meanwhile is refused", d1.status === 409);
      const d2 = await json("POST", "/fs/delete", { path: "sync-t/cas.txt", expect: { size: 2, mtimeMs: 2_000_000 } });
      check("...and goes through for the copy the device saw", d2.status === 200, JSON.stringify(d2.body));
    }

    console.log("\nsync sends a changed document as a patch on the copy both sides have");
    {
      const crypto = await import("node:crypto");
      const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
      const base = Buffer.from('{"strokes":[' + '"a",'.repeat(5000) + '"z"],"matrix":[1]}');
      const up = await json("POST", "/file/write-binary", {
        path: ".inkside/doc_states/patch.json", base64: base.toString("base64"), mtimeMs: 5_000_000, sha256: sha(base),
      });
      check("a document goes up whole first", up.status === 200, JSON.stringify(up.body));
      const next = Buffer.from(base.toString().replace('"z"]', '"z","new stroke"]'));
      const prefix = base.indexOf('"z"]') + 3;
      const suffix = base.length - prefix;
      const patch = (over = {}) => json("POST", "/file/patch-binary", {
        path: ".inkside/doc_states/patch.json", mtimeMs: 6_000_000, baseSize: base.length, baseSha256: sha(base),
        prefix, suffix, middle: Buffer.from(',"new stroke"').toString("base64"), sha256: sha(next),
        expect: { size: base.length, mtimeMs: 5_000_000 }, ...over,
      });
      const wrongBase = await patch({ baseSha256: sha(Buffer.from("other")) });
      check("a patch on another copy writes nothing and asks for the whole file", wrongBase.status === 412);
      const damaged = await patch({ sha256: sha(Buffer.from("not it")) });
      check("a patch that does not come out as sent writes nothing", damaged.status === 400 && damaged.body?.damaged === true);
      const moved = await patch({ expect: { size: base.length, mtimeMs: 1 } });
      check("a patch on a copy changed since the device looked is refused", moved.status === 409 && moved.body?.changed === true);
      const ok = await patch();
      check("a patch on the copy here applies", ok.status === 200 && ok.body?.bytes === next.length, JSON.stringify(ok.body));
      const got = Buffer.from(await (await fetch(BASE + "/file/binary?path=" + encodeURIComponent(".inkside/doc_states/patch.json"))).arrayBuffer());
      check("...and the file is the device's copy, byte for byte", got.equals(next));
      const man2 = await json("GET", "/sync/manifest");
      const entry = (man2.body?.files || []).find((f) => f.path === ".inkside/doc_states/patch.json");
      check("...with the device's timestamp", entry && entry.mtimeMs === 6_000_000, JSON.stringify(entry));
      // Another device still has the copy the patch replaced: it reads only what changed.
      const pr = await fetch(BASE + "/file/patch?path=" + encodeURIComponent(".inkside/doc_states/patch.json") + "&baseSha256=" + sha(base));
      const pj = pr.status === 200 ? await pr.json() : null;
      const rebuilt = pj && Buffer.concat([base.subarray(0, pj.prefix), Buffer.from(pj.middle, "base64"), base.subarray(base.length - pj.suffix)]);
      check("a device with the replaced copy reads a patch", pj && pj.middle.length < 64 && rebuilt.equals(next) && pj.sha256 === sha(next),
        JSON.stringify(pj)?.slice(0, 120));
      const none = await fetch(BASE + "/file/patch?path=" + encodeURIComponent(".inkside/doc_states/patch.json") + "&baseSha256=" + sha(Buffer.from("x")));
      check("...and one with another copy is told to read it whole", none.status === 412);
      const whole = Buffer.from(next.toString().replace('"a",', '"b",'));
      await json("POST", "/file/write-binary", {
        path: ".inkside/doc_states/patch.json", base64: whole.toString("base64"), mtimeMs: 7_000_000, sha256: sha(whole),
      });
      const pr2 = await fetch(BASE + "/file/patch?path=" + encodeURIComponent(".inkside/doc_states/patch.json") + "&baseSha256=" + sha(next));
      const pj2 = pr2.status === 200 ? await pr2.json() : null;
      const rebuilt2 = pj2 && Buffer.concat([next.subarray(0, pj2.prefix), Buffer.from(pj2.middle, "base64"), next.subarray(next.length - pj2.suffix)]);
      check("...after a whole upload too", pj2 && rebuilt2.equals(whole), String(pr2.status));
    }

    console.log("\nlearning mode");
    const L = await import("../src/learning.mjs");
    const lws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-learning-"));
    const lStore = new L.LearningStore(lws);
    await lStore.init();
    const tutorExplains = await lStore.recordEvidence({ concept: "Chain rule", level: "explained", source: "tutor" });
    check("tutor may record an explanation", tutorExplains.accepted && tutorExplains.level === "explained");
    const tutorClaims = await lStore.recordEvidence({ concept: "chain rule", level: "applied", source: "tutor", evidence: "I showed it" });
    check("exposure is not understanding: tutor cannot claim 'applied'", !tutorClaims.accepted);
    const noEvidence = await lStore.recordEvidence({ concept: "chain rule", level: "recalled", source: "student" });
    check("student levels need evidence", !noEvidence.accepted);
    const lEarly = await lStore.recordEvidence({ concept: "chain rule", level: "mastered", source: "student", evidence: "x" });
    check("mastered only after transferred", !lEarly.accepted);
    const lApplied = await lStore.recordEvidence({ concept: "Chain  Rule", level: "applied", source: "student", evidence: "derived sin(x^2) alone" });
    check("student evidence raises the level (same concept key)", lApplied.accepted && lApplied.level === "applied");
    const lAgain = await lStore.recordEvidence({ concept: "chain rule", level: "explained", source: "tutor" });
    check("re-explaining never lowers a shown level", lAgain.level === "applied");
    await lStore.recordEvidence({ concept: "chain rule", level: "transferred", source: "student", evidence: "used it on e^(3x)" });
    const lMastered = await lStore.recordEvidence({ concept: "chain rule", level: "mastered", source: "student", evidence: "several correct" });
    check("mastered after transferred", lMastered.accepted && lMastered.level === "mastered");
    const lFailed = await lStore.recordEvidence({ concept: "product rule", level: "not_encountered", source: "student", evidence: "could not recall" });
    check("failed recall is recorded", lFailed.accepted);

    const lGoals = await lStore.setGoals({ document: "c/sheet.pdf", goals: [
      { task: "Exercise 1", concepts: ["chain rule"] },
      { task: "Notes", policy: "reference" },
    ] });
    check("goals defined with ids and self-solve default",
      lGoals.accepted && lGoals.goals[0].id === "g1" && lGoals.goals[0].policy === "self-solve");
    const h1 = await lStore.hintStep({ document: "c/sheet.pdf", goalId: "g1", level: 1 });
    check("first hint rung accepted", h1.accepted && h1.hintLevel === 1);
    const h2noContrib = await lStore.hintStep({ document: "c/sheet.pdf", goalId: "g1", level: 2 });
    check("next rung waits for the student's own contribution", !h2noContrib.accepted);
    const lSkip = await lStore.hintStep({ document: "c/sheet.pdf", goalId: "g1", level: 5, studentContribution: "wrote f'(x)" });
    check("self-solve rungs cannot be skipped without a reason", !lSkip.accepted);
    const h2 = await lStore.hintStep({ document: "c/sheet.pdf", goalId: "g1", level: 2, studentContribution: "named the outer function" });
    check("rung 2 after a contribution", h2.accepted && h2.hintLevel === 2);
    const lDone = await lStore.completeGoal({ document: "c/sheet.pdf", goalId: "g1", by: "student", evidence: "finished it" });
    check("goal solved by the student", lDone.accepted && lDone.status === "solved_by_student");
    const regoal = await lStore.setGoals({ document: "c/sheet.pdf", goals: [{ task: "Exercise 1" }, { task: "Exercise 2" }] });
    check("re-defining goals keeps progress on unchanged tasks",
      regoal.goals.find((g) => g.task === "Exercise 1")?.hintLevel === 2);
    await lStore.notePendingDocument("c/new.pdf");
    const lCtx = L.formatLearningContext(await lStore.snapshot(), { openFile: "c/sheet.pdf" });
    check("prompt block carries policy, model and goals",
      lCtx.includes("Learning Mode is ON") && lCtx.includes("product rule") && lCtx.includes("Exercise 2")
      && lCtx.includes("c/new.pdf"));
    check("the tutor is told not to ask questions", lCtx.includes("Do not ask the student questions"));

    // Exercises are cut out of a worksheet's text for the agent.
    const EX = await import("../src/exercises.mjs");
    const exList = EX.findExercises([
      "Blatt 3\nAufgabe 1 (4 Punkte)\nSei $f$ stetig.\na) x\nAufgabe 2: Reihen\nZeige …\nProblem 3 shows nothing.",
      "AUFGABE 3\nBerechne $x^x$.",
    ]);
    check("exercises are found by their headings, with pages",
      exList.map((e) => `${e.label}@${e.page}`).join(",") === "Aufgabe 1@1,Aufgabe 2@1,AUFGABE 3@2");
    check("an exercise's text runs to the next heading", exList[0].text.includes("a) x") && !exList[0].text.includes("Reihen"));
    check("the student naming an exercise picks it",
      EX.pickExercises(exList, EX.mentionedNumbers("hilf mir bei 3b")).map((e) => e.label).join() === "AUFGABE 3"
      && EX.mentionedNumbers("what is 3+4").length === 0);
    const exGoals = await lStore.setGoals({ project: "ex-only", document: "c/blatt.pdf", goals: exList.map((e) => ({ task: e.label, page: e.page })) });
    check("exercise goals keep their page", exGoals.goals.find((g) => g.task === "AUFGABE 3")?.page === 2);

    // One learner model per project: a chat sees only its own project's.
    await lStore.recordEvidence({ project: "Physics", concept: "Newton's laws", level: "explained", source: "tutor" });
    await lStore.setGoals({ project: "Physics", document: "Physics/ws.pdf", goals: [{ task: "Problem 1" }] });
    const physCtx = L.formatLearningContext(await lStore.snapshot("Physics"), { openFile: "Physics/ws.pdf" });
    check("a project's prompt has its own concepts and goals",
      physCtx.includes("newton's laws") || physCtx.includes("Newton's laws"));
    check("a project's prompt has nothing from other projects",
      !physCtx.includes("- chain rule:") && !physCtx.includes("c/new.pdf") && physCtx.includes("Problem 1"));
    const rootCtx = L.formatLearningContext(await lStore.snapshot(""), { openFile: "c/sheet.pdf" });
    check("the workspace's prompt has nothing from a project", !rootCtx.includes("Newton"));
    check("the tutor's tools stay in the project too",
      !(await lStore.snapshot("Physics/")).concepts["chain rule"]
      && !!(await lStore.snapshot("/Physics")).concepts["newton's laws"]);
    const prog = L.learningProgress(await lStore.snapshot(""));
    check("progress counts topics, mastered ones and goals",
      prog.topics.total >= 2 && prog.topics.mastered === 1 && prog.goals.total === 3
      && prog.goals.solved_by_student === 1 && prog.progress > 0 && prog.progress < 1);
    const physProg = L.learningProgress(await lStore.snapshot("Physics"));
    check("progress is per project",
      physProg.topics.items.every((t) => t.name !== "chain rule" && t.name !== "Chain rule"));
    await lStore.reset("Physics");
    check("reset forgets one project only",
      Object.keys((await lStore.snapshot("Physics")).concepts).length === 0
      && !!(await lStore.snapshot("")).concepts["chain rule"]);
    await fsp.rm(lws, { recursive: true, force: true });

    // Study plan: spaced reviews, prerequisites before goals, sized to the weekly goal.
    const P = await import("../src/planner.mjs");
    const DAY = 24 * 3600 * 1000;
    const now = Date.parse("2026-10-06T12:00:00Z");
    const ev = (daysAgo, level, source = "student") =>
      ({ at: new Date(now - daysAgo * DAY).toISOString(), level, source, note: "x" });
    const planState = {
      weeklyGoalMinutes: 300,
      concepts: {
        "limits": { name: "Limits", level: "recalled", evidence: [ev(10, "explained", "tutor"), ev(5, "recalled")] },
        "derivative": { name: "Derivative", level: "applied", evidence: [ev(1, "applied")] },
        "series": { name: "Series", level: "mastered", evidence: [ev(60, "mastered")] },
      },
      goals: {
        "M/sheet.pdf": { items: [
          { id: "g1", task: "Ex 1", concepts: ["Derivative"], status: "open", hintLevel: 0 },
          { id: "g2", task: "Ex 2", concepts: ["Integrals"], status: "open", hintLevel: 0 },
          { id: "g3", task: "Ex 3", concepts: ["Limits"], status: "open", hintLevel: 2, awaitingStudent: true },
          { id: "g4", task: "Ex 4", concepts: ["Derivative"], status: "solved_by_student", hintLevel: 0 },
        ] },
      },
    };
    const sch = P.reviewSchedule(planState.concepts["limits"], now);
    check("a recalled topic comes back two days after it was last shown", sch.intervalDays === 2 && sch.overdue > 2);
    const sch2 = P.reviewSchedule({ level: "recalled", evidence: [ev(9, "recalled"), ev(5, "recalled")] }, now);
    check("showing it again stretches the interval", sch2.intervalDays > sch.intervalDays);
    check("a slip back starts the spacing over",
      P.reviewSchedule({ level: "explained", evidence: [ev(9, "applied"), ev(1, "explained", "tutor")] }, now).intervalDays === 1);
    const plan = P.planNext(planState, { studiedMinutes: 120, daysLeft: 3, now });
    const titles = plan.items.map((i) => i.title);
    check("the weekly goal sets today's session", plan.sessionMinutes === 60 && plan.remainingWeekMinutes === 180);
    check("due reviews come first and ask for the next rung",
      plan.items[0].kind === "review" && plan.items[0].concept === "Limits" && /Apply/.test(plan.items[0].ask));
    check("a long-overdue mastered topic is reviewed too", titles.includes("Review: Series"));
    check("a topic practised yesterday is not reviewed yet", !titles.includes("Review: Derivative"));
    check("a goal under way is continued", titles.includes("Continue: Ex 3"));
    check("a goal with an unmet topic is not started; the topic is learned first",
      !titles.includes("Work on: Ex 2") && titles.includes("Learn: Integrals"));
    check("finished goals are left alone", !titles.some((t) => t.includes("Ex 4")));
    check("the plan fits the session", plan.plannedMinutes <= plan.sessionMinutes);
    const done = P.planNext(planState, { studiedMinutes: 400, daysLeft: 2, now });
    check("a week already done says so", done.weekDone === true);
    const noGoal = P.planNext({ concepts: {}, goals: {} }, { now });
    check("nothing to do gives an empty plan", noGoal.items.length === 0 && noGoal.weeklyGoalMinutes === 0);
    check("plan items carry a priority", plan.items.every((i) => typeof i.priority === "number"));
    const behind = { ...plan, weeklyGoalMinutes: 300, perDayMinutes: 80, weekDone: false };
    const ahead = { ...plan, weeklyGoalMinutes: 300, perDayMinutes: 10, weekDone: false };
    const picked = P.pickNext([{ project: "A", plan: ahead }, { project: "B", plan: behind }, { project: "C", plan: noGoal }]);
    check("across projects, the one behind its weekly goal goes first",
      picked[0].project === "B" && picked.length === 2);
    const wg = await lStore.setWeeklyGoal({ project: "Physics", minutes: 240 });
    check("a weekly goal is kept per project",
      wg.accepted && (await lStore.snapshot("Physics")).weeklyGoalMinutes === 240
      && !(await lStore.snapshot("")).weeklyGoalMinutes);
    check("the weekly goal is in the progress view", L.learningProgress(await lStore.snapshot("Physics")).weeklyGoalMinutes === 240);
    check("a bad weekly goal is refused", !(await lStore.setWeeklyGoal({ minutes: -5 })).accepted);
    const pCtx = L.formatLearningContext(await lStore.snapshot(""), {
      openFile: "c/sheet.pdf", planText: P.formatPlanForPrompt(plan) });
    check("the plan reaches the tutor's prompt", pCtx.includes("Study plan") && pCtx.includes("Review: Limits"));

    // A model from before projects were kept apart is split up by project.
    const mws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-learning-"));
    await fsp.mkdir(path.join(mws, ".learning"), { recursive: true });
    await fsp.writeFile(path.join(mws, ".learning", "state.json"), JSON.stringify({
      version: 1, enabled: true,
      concepts: {
        "integrals": { name: "Integrals", level: "applied", evidence: [] },
        "loose idea": { name: "Loose idea", level: "explained", evidence: [] },
      },
      goals: { "Math/sheet.pdf": { items: [{ id: "g1", task: "Ex 1", concepts: ["Integrals"], status: "open" }] } },
      pendingDocs: ["Math/new.pdf", "other.pdf"],
    }));
    const mStore = new L.LearningStore(mws, { projectOf: async (doc) => (doc.startsWith("Math/") ? "Math" : "") });
    await mStore.init();
    const mMath = await mStore.snapshot("Math");
    const mRoot = await mStore.snapshot("");
    check("old goals move to their document's project", !!mMath.goals["Math/sheet.pdf"] && !mRoot.goals["Math/sheet.pdf"]);
    check("old concepts follow the goals that name them", !!mMath.concepts["integrals"] && !mRoot.concepts["integrals"]);
    check("other old concepts stay outside projects", !!mRoot.concepts["loose idea"] && !mMath.concepts["loose idea"]);
    check("old pending documents move too", mMath.pendingDocs.includes("Math/new.pdf") && mRoot.pendingDocs.includes("other.pdf"));
    check("the mode survives the move", mStore.isEnabled());
    await fsp.rm(mws, { recursive: true, force: true });

    // Page viewing switched off: no page tool, and the agent is told why.
    const { createCanvasMcpServer: mkCanvas } = await import("../src/canvasTool.mjs");
    const toolNames = (srv) => [...(srv.instance?._registeredTools ? Object.keys(srv.instance._registeredTools) : [])];
    const withPages = toolNames(mkCanvas({}));
    const noPages = toolNames(mkCanvas({}, { pages: false }));
    if (withPages.length) {
      check("page viewing off leaves view_pages out",
        withPages.includes("view_pages") && !noPages.includes("view_pages") && noPages.includes("where"));
    }
    const pvOff = await json("POST", "/chat/preview", { message: "check my page", allowPageView: false });
    check("page viewing off is in the prompt", (pvOff.body?.prompt || "").includes("Page viewing is OFF"));
    const pvOn = await json("POST", "/chat/preview", { message: "check my page" });
    check("page viewing is on by default", !(pvOn.body?.prompt || "").includes("Page viewing is OFF"));

    const lsOff = await json("GET", "/learning/state");
    check("learning mode off by default", lsOff.body?.enabled === false);
    const lsOn = await json("POST", "/learning/mode", { enabled: true });
    check("learning mode can be switched on", lsOn.body?.enabled === true);
    const lpv = await json("POST", "/chat/preview", { message: "help with 1a", openFile: "c/sheet.pdf" });
    check("learning block in the prompt when on", (lpv.body?.prompt || "").includes("Learning Mode is ON"));
    const lpvOff = await json("POST", "/chat/preview", { message: "hi", learningMode: false });
    check("per-request switch overrides the stored mode", !(lpvOff.body?.prompt || "").includes("Learning Mode is ON"));
    const wgSet = await json("POST", "/learning/weekly-goal", { project: "proj", minutes: 180 });
    check("weekly goal can be set over HTTP", wgSet.body?.weeklyGoalMinutes === 180);
    const wgPlan = await json("GET", "/learning/plan?project=proj&studiedMin=60&daysLeft=4");
    check("the plan endpoint uses the reported study time",
      wgPlan.body?.weeklyGoalMinutes === 180 && wgPlan.body?.remainingWeekMinutes === 120 && wgPlan.body?.sessionMinutes === 30);
    const wgBad = await json("POST", "/learning/weekly-goal", { project: "proj", minutes: "lots" });
    const nextAll = await json("POST", "/learning/next", { docMinutes: { "proj/a.pdf": 30, "../x.pdf": 5 }, daysLeft: 3 });
    check("what to do next answers across projects", nextAll.status === 200 && "next" in (nextAll.body || {}));
    check("weekly goal needs a number", wgBad.status === 400);
    const badMode = await json("POST", "/learning/mode", { enabled: "yes" });
    check("mode needs a boolean", badMode.status === 400);
    const lReset = await json("POST", "/learning/reset", {});
    check("reset keeps the mode", lReset.body?.enabled === true && lReset.body?.concepts === 0);
    await json("POST", "/learning/mode", { enabled: false });

    console.log("\ntrash and restore");
    await fsp.writeFile(path.join(ws, "proj", "keep.txt"), "keep me", "utf8");
    await json("POST", "/fs/delete", { path: "proj/keep.txt" });
    const trash = await json("GET", "/fs/trash");
    const entry = (trash.body?.items || []).find((i) => i.original === "proj/keep.txt");
    check("trash lists the deleted file with its origin", !!entry);
    const restored = await json("POST", "/fs/restore", { name: entry?.name });
    const back = await fsp.readFile(path.join(ws, "proj", "keep.txt"), "utf8").catch(() => "");
    check("restore puts it back", restored.status === 200 && back === "keep me");
    await fsp.writeFile(path.join(ws, "proj", "twice.txt"), "one", "utf8");
    await json("POST", "/fs/delete", { path: "proj/twice.txt" });
    await fsp.writeFile(path.join(ws, "proj", "twice.txt"), "two", "utf8");
    const t2 = await json("GET", "/fs/trash");
    const e2 = (t2.body?.items || []).find((i) => i.original === "proj/twice.txt");
    const r2 = await json("POST", "/fs/restore", { name: e2?.name });
    check("restore never overwrites", r2.body?.path === "proj/twice (restored).txt");
    const badRestore = await json("POST", "/fs/restore", { name: "../../etc" });
    check("restore rejects odd names", badRestore.status === 400);

    console.log("\ncrash reports and errors");
    const crash = await json("POST", "/client/crash", {
      report: "java.lang.RuntimeException: boom\n\tat X.y(X.java:1)",
      appVersion: "test",
      device: "Pad",
    });
    check("crash report accepted", crash.status === 200 && !!crash.body?.id);
    const crashes = await json("GET", "/client/crashes");
    check("crash report listed", (crashes.body?.items || []).includes(crash.body?.id));
    const emptyCrash = await json("POST", "/client/crash", { report: "  " });
    check("empty crash report rejected", emptyCrash.status === 400);
    const badJson = await fetch(BASE + "/fs/mkdir", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: "{not json",
    });
    const badJsonBody = await badJson.json().catch(() => null);
    check("malformed JSON answers 400 in JSON", badJson.status === 400 && !!badJsonBody?.error);
    // A document named by path must be a user file inside the workspace.
    for (const bad of ["../outside.txt", "/etc/passwd", ".canvas/state.json", ".inbox/x.pdf", ".learning/goals.json"]) {
      const r = await json("POST", "/chat", { chatId: "pathtest", message: "x", documents: [{ name: "x", workspacePath: bad, role: "reference" }] });
      check(`a document path of "${bad}" is refused`, r.status >= 400 || r.body?.status === "error", JSON.stringify(r.body).slice(0, 120));
    }
    const missingDoc = await json("POST", "/chat", { chatId: "pathtest2", message: "x", documents: [{ name: "x.pdf", workspacePath: "nope/missing.pdf", role: "reference" }] });
    check("a document not yet synced says so", /not on the computer yet/.test(JSON.stringify(missingDoc.body)), JSON.stringify(missingDoc.body).slice(0, 160));
    const unknown = await json("GET", "/definitely/not/a/route");
    check("unknown route answers 404 in JSON", unknown.status === 404 && !!unknown.body?.error);
    check("health reports a version", typeof health.body?.version === "string");
    check("auth is on, and this computer itself is trusted",
      health.body?.authRequired === true && health.body?.authenticated === true);
    check("health names the host", typeof health.body?.hostId === "string" && !!health.body?.name);

    console.log("\nlearning goals: no limit, nothing dropped");
    const lroot = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-learning-"));
    const learning = new LearningStore(lroot);
    await learning.init();
    const many = Array.from({ length: 150 }, (_, i) => ({ task: `Exercise ${i + 1}`, policy: "self-solve" }));
    const first = await learning.setGoals({ document: "sheet.pdf", goals: many });
    check("150 goals are all kept (no cap of 60)", first.accepted && first.total === 150);
    await learning.completeGoal({ document: "sheet.pdf", goalId: "g3", by: "student", evidence: "solved it alone" });
    await learning.hintStep({ document: "sheet.pdf", goalId: "g4", level: 1, studentContribution: "tried" });
    const second = await learning.setGoals({
      document: "sheet.pdf",
      goals: [{ task: "Exercise 4", objective: "Updated wording" }, { task: "Exercise 151" }, { task: "Exercise 152" }],
    });
    check("a later call keeps every existing goal and adds the new ones",
      second.total === 152 && second.added === 2 && second.updated === 1);
    const snap = await learning.snapshot();
    const items = snap.goals["sheet.pdf"].items;
    check("existing goals keep their status and hint progress",
      items.find((g) => g.task === "Exercise 3").status === "solved_by_student"
      && items.find((g) => g.task === "Exercise 4").hintLevel >= 1
      && items.find((g) => g.task === "Exercise 4").objective === "Updated wording");
    check("goal ids stay unique", new Set(items.map((g) => g.id)).size === items.length);
    await fsp.rm(lroot, { recursive: true, force: true });

    console.log("\nstaying inside the workspace");
    // Outside the workspace: a folder and a file the agent might link to.
    const outsideDir = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-outside-"));
    await fsp.writeFile(path.join(outsideDir, "secret.txt"), "TOP-SECRET");
    await fsp.symlink(outsideDir, path.join(ws, "linkdir"));
    await fsp.symlink(path.join(outsideDir, "secret.txt"), path.join(ws, "linkfile.txt"));
    const readLinked = await json("GET", "/file?path=" + encodeURIComponent("linkdir/secret.txt"));
    check("a file behind a symlinked folder cannot be read", readLinked.status === 400
      && !JSON.stringify(readLinked.body).includes("TOP-SECRET"));
    const readLinkFile = await json("GET", "/file?path=linkfile.txt");
    check("a symlink to an outside file cannot be read", readLinkFile.status === 400);
    const binLinked = await fetch(BASE + "/file/binary?path=linkfile.txt");
    check("…nor fetched as binary", binLinked.status === 400 && !(await binLinked.text()).includes("TOP-SECRET"));
    const writeThrough = await json("POST", "/file/write", { path: "linkfile.txt", text: "pwned" });
    check("a write through a symlink is refused", writeThrough.status === 400
      && (await fsp.readFile(path.join(outsideDir, "secret.txt"), "utf8")) === "TOP-SECRET");
    const writeInto = await json("POST", "/file/write", { path: "linkdir/new.txt", text: "x" });
    let landed = true;
    try { await fsp.stat(path.join(outsideDir, "new.txt")); } catch { landed = false; }
    check("a write into a symlinked folder is refused", writeInto.status === 400 && !landed);
    const binThrough = await json("POST", "/file/write-binary", {
      path: "linkdir/b.bin", base64: Buffer.from("x").toString("base64"),
    });
    check("a binary write into a symlinked folder is refused", binThrough.status === 400);
    const copyOut = await json("POST", "/fs/copy", { from: "linkfile.txt", toDir: "." });
    check("a symlink to outside cannot be copied in", copyOut.status === 400);
    const listLinked = await json("GET", "/files?path=linkdir");
    check("a symlinked folder cannot be listed", listLinked.status === 400);
    const pdfLinked = await json("GET", "/pdf/search?q=secret&path=linkdir");
    check("search cannot be pointed through a symlink", pdfLinked.status === 400);
    const underLinked = await json("GET", "/pdf/search?q=secret&under=linkdir");
    check("folder search cannot be pointed through a symlink", underLinked.status === 400);

    const zebraPdf = await PDFDocument.create();
    zebraPdf.addPage([300, 300]).drawText("zebra crossing", { x: 20, y: 200, size: 18 });
    const zebraBytes = await zebraPdf.save();
    for (const dir of ["searchproj/sub", "searchproj2"]) {
      await fsp.mkdir(path.join(ws, dir), { recursive: true });
      await fsp.writeFile(path.join(ws, dir, "zebra.pdf"), zebraBytes);
    }
    const inProject = await json("GET", "/pdf/search?q=zebra&under=searchproj");
    check("folder search finds what is in the folder, and not in a sibling with the same start",
      inProject.status === 200 && inProject.body.files?.length === 1
        && inProject.body.files[0].path === path.join("searchproj", "sub", "zebra.pdf"));

    await fsp.symlink(path.join(outsideDir, "secret.txt"), path.join(ws, ".artifacts", "leak.html"));
    await fsp.symlink(path.join(outsideDir, "secret.txt"), path.join(ws, ".artifacts", "leak.txt"));
    await fsp.symlink(outsideDir, path.join(ws, ".artifacts", "leakdir"));
    const artLeak = await fetch(BASE + "/artifacts/leak.html");
    check("an artifact symlink to outside is not served (html)",
      artLeak.status === 404 && !(await artLeak.text()).includes("TOP-SECRET"));
    const artLeak2 = await fetch(BASE + "/artifacts/leak.txt");
    check("…nor as a static file", artLeak2.status === 404 && !(await artLeak2.text()).includes("TOP-SECRET"));
    const artLeak3 = await fetch(BASE + "/artifacts/leakdir/secret.txt");
    check("…nor through a symlinked folder", artLeak3.status === 404);
    const artDots = await fetch(BASE + "/artifacts/..%2f.canvas%2fstate.json");
    check("artifact paths cannot climb out", artDots.status === 404);
    await fsp.writeFile(path.join(ws, ".artifacts", "data.json"), '{"ok":1}');
    const artData = await fetch(BASE + "/artifacts/data.json");
    check("plain artifact files are still served", artData.status === 200 && (await artData.text()) === '{"ok":1}');

    const hostFile = await json("GET", "/file?path=" + encodeURIComponent(".canvas/agent-map.json"));
    check("the host's own files are not readable", hostFile.status === 400);
    const claudeSettings = await json("POST", "/file/write", { path: ".claude/settings.json", text: "{}" });
    check("no writing agent settings into the workspace", claudeSettings.status === 400);
    const mcpJson = await json("POST", "/file/write", { path: ".mcp.json", text: "{}" });
    check("no writing MCP config into the workspace", mcpJson.status === 400);
    const sessionsWrite = await json("POST", "/file/write-binary", {
      path: ".canvas/sessions/x.json", base64: Buffer.from("{}").toString("base64"),
    });
    check("no writing chat session records", sessionsWrite.status === 400);
    const inksideOk = await json("POST", "/file/write", { path: ".inkside/chats/t.json", text: "{}" });
    check("the app's own synced folder still works", inksideOk.status === 200);

    // A trash folder swapped for a symlink must not receive files.
    await fsp.writeFile(path.join(ws, "victim.txt"), "v");
    await fsp.rename(path.join(ws, ".trash"), path.join(ws, ".trash-real"));
    await fsp.symlink(outsideDir, path.join(ws, ".trash"));
    const delSwapped = await json("POST", "/fs/delete", { path: "victim.txt" });
    const outsideNames = await fsp.readdir(outsideDir);
    check("delete into a swapped trash is refused", delSwapped.status === 500
      && !outsideNames.some((n) => n.includes("victim")));
    await fsp.unlink(path.join(ws, ".trash"));
    await fsp.rename(path.join(ws, ".trash-real"), path.join(ws, ".trash"));

    // Host writes into its own folders never follow a planted symlink.
    const target = path.join(outsideDir, "clobber.txt");
    await fsp.writeFile(target, "ORIGINAL");
    await fsp.mkdir(path.join(ws, ".study"), { recursive: true });
    await fsp.rm(path.join(ws, ".study", "stats.json"), { force: true });
    await fsp.symlink(target, path.join(ws, ".study", "stats.json"));
    await json("POST", "/study/reviews", { reviews: [{ topic: "t", grade: 4 }] });
    const statsLst = await fsp.lstat(path.join(ws, ".study", "stats.json"));
    check("a planted symlink is replaced, not written through",
      (await fsp.readFile(target, "utf8")) === "ORIGINAL" && statsLst.isFile());
    await fsp.rename(path.join(ws, ".study", "reviews.jsonl"), path.join(ws, ".study", "reviews.bak"));
    await fsp.symlink(target, path.join(ws, ".study", "reviews.jsonl"));
    const appendThrough = await json("POST", "/study/reviews", { reviews: [{ topic: "t", grade: 4 }] });
    check("appends never follow a symlink", appendThrough.status === 500
      && (await fsp.readFile(target, "utf8")) === "ORIGINAL");
    await fsp.unlink(path.join(ws, ".study", "reviews.jsonl"));
    await fsp.rename(path.join(ws, ".study", "reviews.bak"), path.join(ws, ".study", "reviews.jsonl"));

    // A canvas command "file" that is a symlink is dropped unread.
    await fsp.writeFile(path.join(outsideDir, "cmd.json"), JSON.stringify({ op: "file.open", path: "x.py" }));
    await fsp.symlink(path.join(outsideDir, "cmd.json"), path.join(ws, ".canvas", "pending", "evil.json"));
    await sleep(900);
    const appliedNow = await fsp.readdir(path.join(ws, ".canvas", "applied"));
    check("a symlinked command file is not ingested",
      !appliedNow.some((n) => n.includes("evil")) && (await fsp.readdir(outsideDir)).includes("cmd.json"));

    const fromPage = await rawRequest(PORT, { path: "/files", headers: { Origin: "https://evil.example" } });
    check("requests from web pages are refused", fromPage.status === 403);
    await fsp.rm(outsideDir, { recursive: true, force: true });

    const emptyWrite = await json("POST", "/file/write-binary", { path: "empty.viz", base64: "" });
    check("an empty file syncs (empty base64 is a file, not a missing one)",
      emptyWrite.status === 200 && (await fsp.stat(path.join(ws, "empty.viz"))).size === 0);
    check("a missing body is still refused",
      (await json("POST", "/file/write-binary", { path: "x.viz" })).status === 400);

    console.log("\naccess tokens only");
    const tokGuard = createAuth({ token: "t0k3n-0123456789abcdef" });
    const tokProbe = (addr, headers, p = "/files") => {
      let passed = false, status = 200;
      const res = { setHeader() {}, status(c) { status = c; return this; }, json() { return this; } };
      tokGuard.middleware({ method: "GET", path: p, headers, socket: { remoteAddress: addr } }, res, () => { passed = true; });
      return passed ? 200 : status;
    };
    check("an access token works from any network", tokProbe("203.0.113.9", { authorization: "Bearer t0k3n-0123456789abcdef" }) === 200);
    check("without it, the same Wi-Fi is refused", tokProbe("192.168.1.5", {}) === 401);
    check("without it, this computer is refused", tokProbe("127.0.0.1", {}) === 401);
    check("health stays reachable without it", tokProbe("203.0.113.9", {}, "/health") === 200);
    const conn = encodeConnectToken("abc-token", ["https://example.org/inkside"]);
    const decoded = decodeConnectToken(conn);
    check("a connection token carries the host's address and token",
      conn.startsWith("ink1.") && decoded.token === "abc-token" && decoded.urls[0] === "https://example.org/inkside");
    check("a plain token decodes as just a token", decodeConnectToken("plain-token").urls.length === 0);
    // Testers' own tokens: each one admitted under its name; the owner's token is "owner".
    const tdir = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-testers-"));
    const tfile = path.join(tdir, "tokens.json");
    await fsp.writeFile(tfile, JSON.stringify({ testers: [{ name: "anna", token: "anna-token-0123456789" }] }));
    const testerGuard = createAuth({ token: "owner-token-0123456789", tokensFile: tfile });
    const who = (tok) => {
      const req = { headers: tok ? { authorization: `Bearer ${tok}` } : {}, socket: { remoteAddress: "203.0.113.9" } };
      return testerGuard.refusal(req) === null ? req.tester : null;
    };
    check("a tester's token is let in under their name", who("anna-token-0123456789") === "anna");
    check("the owner's token is the owner", who("owner-token-0123456789") === "owner");
    check("an unknown token is refused", who("nobody-token-0123456789") === null && who(null) === null);
    const onlyTesters = createAuth({ tokensFile: tfile });
    check("a tester's token works without an owner token, and nothing works without one",
      onlyTesters.refusal({ headers: { authorization: "Bearer anna-token-0123456789" }, socket: {} }) === null
      && onlyTesters.refusal({ headers: {}, socket: { remoteAddress: "192.168.1.5" } }) === "token");
    const U = await import("../src/usage.mjs");
    const ulog = new U.UsageLog(tdir);
    await ulog.record({ tester: "anna", chatId: "c1", model: "sonnet",
      result: { usage: { input_tokens: 100, output_tokens: 50 }, total_cost_usd: 0.01, duration_ms: 900, num_turns: 1 } });
    await ulog.record({ tester: "anna", chatId: "c2", model: "sonnet",
      result: { usage: { input_tokens: 10, output_tokens: 5 }, total_cost_usd: 0.002, duration_ms: 100, num_turns: 1 } });
    const usage = U.summarizeUsage(path.join(tdir, "usage.jsonl"));
    check("usage is summed per tester", usage.length === 1 && usage[0].tester === "anna"
      && usage[0].runs === 2 && usage[0].inputTokens === 110 && Math.abs(usage[0].costUsd - 0.012) < 1e-9);
    await fsp.rm(tdir, { recursive: true, force: true });
    const httpGuard = createAuth({ token: "t0k3n-0123456789abcdef" });
    const why = (headers) => httpGuard.refusal({
      headers: { authorization: "Bearer t0k3n-0123456789abcdef", ...headers }, socket: { remoteAddress: "192.168.1.5" } });
    check("a web page on another origin is refused, token or not", why({ host: "192.168.1.20:8787", origin: "https://evil.example" }) === "origin");
    check("an opaque origin is refused", why({ host: "192.168.1.20:8787", origin: "null" }) === "origin");
    check("the host's own origin is fine", why({ host: "192.168.1.20:8787", origin: "http://192.168.1.20:8787" }) === null);

    console.log("\nshared host token");
    const AUTH_PORT = PORT + 1;
    const AUTH_BASE = `http://127.0.0.1:${AUTH_PORT}`;
    const authServer = spawn(process.execPath, [SERVER], {
      env: {
        ...process.env,
        PORT: String(AUTH_PORT),
        WORKSPACE_ROOT: ws,
        BRIDGE_LOG_DIR: path.join(ws, ".logs"),
        BRIDGE_TOKEN: "s3cret-token",
        SOME_API_KEY: "must-not-reach-scripts",
        INKSIDE_STATE_DIR: path.join(ws, ".host-state-auth"),
        INKSIDE_AUTO_UPDATE: "0",
        // Defined (empty) so this computer's own host/.env cannot switch them for the
        // test: a shared host's defaults are what is being checked.
        INKSIDE_FIXED_MODEL: "",
        INKSIDE_DICTATION: "",
        INKSIDE_SHARED: "",
        INKSIDE_SANDBOX: "",
        INKSIDE_INTERNET: "",
        INKSIDE_PUBLIC_URL: "https://example.org/inkside",
      },
      stdio: ["ignore", "pipe", "pipe"],
    });
    try {
      let authUp = false;
      for (let i = 0; i < 40 && !authUp; i++) {
        try {
          authUp = (await fetch(AUTH_BASE + "/health")).ok;
        } catch {
          await sleep(250);
        }
      }
      check("token bridge starts", authUp);
      const h0 = await (await fetch(AUTH_BASE + "/health")).json();
      check("health without token is minimal", h0.authRequired === true && h0.authenticated === false
        && h0.workspace === undefined);
      const noTok = await fetch(AUTH_BASE + "/files?path=.");
      check("request without token is refused", noTok.status === 401);
      const wrongTok = await fetch(AUTH_BASE + "/files?path=.", {
        headers: { Authorization: "Bearer nope" },
      });
      check("wrong token is refused", wrongTok.status === 401);
      const okTok = await fetch(AUTH_BASE + "/files?path=.", {
        headers: { Authorization: "Bearer s3cret-token" },
      });
      check("bearer token is accepted", okTok.status === 200);
      const h1 = await (await fetch(AUTH_BASE + "/health", {
        headers: { Authorization: "Bearer s3cret-token" },
      })).json();
      check("health with token says it is shared, and not where things live",
        h1.authenticated === true && h1.shared === true && h1.workspace === undefined
        && h1.appRoot === undefined && Array.isArray(h1.activeChats) && h1.provider?.baseUrl === null);
      check("health tells where to reach the host: the public address only",
        JSON.stringify(h1.urls) === JSON.stringify(["https://example.org/inkside"]), JSON.stringify(h1.urls));
      check("health without token names no address", h0.urls === undefined);
      const q = await fetch(AUTH_BASE + "/files?path=.&token=s3cret-token");
      const cookie = q.headers.get("set-cookie") || "";
      check("query token is accepted and sets a cookie", q.status === 200 && cookie.includes("cc_token="));
      const viaCookie = await fetch(AUTH_BASE + "/files?path=.", {
        headers: { Cookie: cookie.split(";")[0] },
      });
      check("cookie authenticates follow-up requests", viaCookie.status === 200);
      check("the cookie covers the whole host when served at the root", /Path=\/;/.test(cookie));
      const prefixed = await fetch(AUTH_BASE + "/files?path=.&token=s3cret-token", {
        headers: { "X-Forwarded-Prefix": "/inkside" },
      });
      check("behind a proxy path the cookie stays on that path",
        /Path=\/inkside;/.test(prefixed.headers.get("set-cookie") || ""));

      console.log("\nshared host (a token means guests)");
      const tok = { Authorization: "Bearer s3cret-token", "Content-Type": "application/json" };
      const call = async (method, route, body) => {
        const r = await fetch(AUTH_BASE + route, { method, headers: tok, body: body ? JSON.stringify(body) : undefined });
        let b = null;
        try { b = await r.json(); } catch { /* not JSON */ }
        return { status: r.status, body: b };
      };
      check("Improve is gone", (await call("POST", "/improve/stream", { message: "x" })).status === 404
        && (await call("GET", "/improve/notes")).status === 404
        && (await call("POST", "/improve/notes/delete", { id: "x", send: true })).status === 404);
      check("the provider cannot be switched", [403, 404].includes((await call("POST", "/improve/provider", { provider: "claude" })).status));
      check("the model cannot be switched", (await call("POST", "/agent/model", { model: "opus" })).status === 403);
      check("one guest cannot stop everyone's chats", (await call("POST", "/chat/cancel", {})).status === 400);
      check("one guest cannot wipe everyone's sessions", (await call("POST", "/agent/reset", {})).status === 400);
      check("the workspace root is not named", (await call("GET", "/workspace")).body?.root === "");
      const dictation = await fetch(AUTH_BASE + "/transcribe", { method: "POST", headers: { ...tok, "Content-Type": "audio/wav" }, body: "RIFF" });
      check("dictation is off unless chosen", dictation.status === 403);

      // Scripts run in the OS sandbox: no home directory, no writes outside, no network,
      // no secrets in the environment.
      const probe = [
        "import os, sys, json, urllib.request",
        "home, port = sys.argv[2], sys.argv[4]",
        "out = {}",
        "try:",
        "    os.listdir(home); out['readHome'] = True",
        "except Exception: out['readHome'] = False",
        "try:",
        "    open(os.path.join(home, '.inkside-sandbox-probe'), 'w').write('x'); out['writeHome'] = True",
        "except Exception: out['writeHome'] = False",
        "try:",
        "    urllib.request.urlopen('http://127.0.0.1:' + port + '/health', timeout=3); out['net'] = True",
        "except Exception: out['net'] = False",
        "out['secrets'] = [k for k in os.environ if 'TOKEN' in k or 'KEY' in k]",
        "open('probe-ok.txt', 'w').write('in workspace'); out['writeWs'] = True",
        "print(json.dumps(out))",
      ].join("\n");
      await fsp.writeFile(path.join(ws, "probe.py"), probe);
      const ran = await call("POST", "/run", { path: "probe.py", args: { home: os.homedir(), port: String(AUTH_PORT) } });
      let verdict = null;
      try { verdict = JSON.parse(String(ran.body?.stdout || "").trim().split("\n").pop()); } catch { /* below */ }
      if (!verdict) console.log(`    (run said: ${JSON.stringify(ran.body).slice(0, 400)})`);
      check("a script runs, and may write in the workspace", verdict?.writeWs === true);
      check("a script cannot read the home directory", verdict?.readHome === false);
      check("a script cannot write outside the workspace", verdict?.writeHome === false);
      check("a script cannot reach the network (not even this host)", verdict?.net === false);
      check("a script sees no secrets", Array.isArray(verdict?.secrets) && verdict.secrets.length === 0,
        JSON.stringify(verdict?.secrets));
      await fsp.rm(path.join(os.homedir(), ".inkside-sandbox-probe"), { force: true });

    } finally {
      authServer.kill("SIGTERM");
      await sleep(200);
      authServer.kill("SIGKILL");
    }

    console.log("\nreattaching to a chat");
    {
      const list = await json("GET", "/chat/sessions");
      const left = (list.body?.sessions || []).find((x) => x.chatId === "left-behind");
      check("a run cut by a host restart is reported interrupted", left?.status === "interrupted", JSON.stringify(left));
      check("its text and tool steps are kept", left?.text === "Half an answer" && left?.steps?.length === 2);
      const odd = list.body?.sessions?.find((x) => x.chatId === "odd");
      check("a session file with odd fields still loads, cleaned up",
        odd?.status === "interrupted" && Array.isArray(odd.steps) && odd.steps.length === 0 && odd.text === "" && odd.turnId === null,
        JSON.stringify(odd));
      check("broken, nameless and non-JSON session files are skipped, not fatal",
        !list.body?.sessions?.some((x) => typeof x.chatId !== "string" || x.chatId === "corr"));
      const res = await fetch(BASE + "/chat/follow", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ chatId: "left-behind" }),
      });
      const lines = (await res.text()).trim().split("\n").map((l) => JSON.parse(l));
      check("follow replays a snapshot with the steps first", lines[0]?.type === "snapshot" && lines[0]?.steps?.[0]?.message === "Read notes.md");
      check("then says the run is over", lines[1]?.type === "done" && lines[1]?.status === "interrupted");

      // The device sends the same turn again: it gets the answer, nothing runs twice.
      const again = await fetch(BASE + "/chat/stream", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ chatId: "answered", message: "continue", turnId: "turn-1" }),
      });
      const replay = (await again.text()).trim().split("\n").map((l) => JSON.parse(l));
      check("a turn sent again is replayed, not run again",
        replay[0]?.type === "snapshot" && replay[0]?.text === "The whole answer" && replay[0]?.turnId === "turn-1",
        JSON.stringify(replay[0]));
      check("and ends with its result", replay[1]?.type === "done" && replay[1]?.text === "The whole answer");
      const after = await json("GET", "/chat/sessions");
      const ans = (after.body?.sessions || []).find((x) => x.chatId === "answered");
      check("the answered session is left as it was", ans?.status === "finished" && ans?.text === "The whole answer");
      // The same words as a new turn are a new message.
      // (Stopped straight away: no agent needs to answer it.)
      const ctrl = new AbortController();
      await fetch(BASE + "/chat/stream", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ chatId: "answered", message: "continue", turnId: "turn-2" }),
        signal: ctrl.signal,
      }).catch(() => {});
      await sleep(200);
      const after2 = await json("GET", "/chat/sessions");
      const ans2 = (after2.body?.sessions || []).find((x) => x.chatId === "answered");
      check("a new turn with the same words starts a new run", ans2?.turnId === "turn-2", JSON.stringify(ans2?.turnId));
      await fetch(BASE + "/chat/cancel", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ chatId: "answered" }),
      }).catch(() => {});
      ctrl.abort();
    }

    console.log("\nsplitting a document keeps its handwriting");
    {
      check("ink files are named as on the tablet", sliceFileName("r.pdf") === "a14fca5d0d1fa0b809fc299e.json");
      const doc = await PDFDocument.create();
      for (let i = 0; i < 3; i++) doc.addPage([600, 800]);
      await fsp.mkdir(path.join(ws, "split"), { recursive: true });
      await fsp.writeFile(path.join(ws, "split", "notes.pdf"), await doc.save());
      const stride = 800 + PAGE_GAP;
      const stroke = (page, y) => {
        const b = Buffer.alloc(24);
        [100, page * stride + y, 2, 120, page * stride + y + 10, 2].forEach((v, i) => b.writeFloatLE(v, i * 4));
        return { color: -16777216, colorName: "black", packed: b.toString("base64") };
      };
      // Four pages: three of the PDF and one added in the app.
      const slice = {
        documentPath: "split/notes.pdf", pageCount: 4, blankPrefix: 0, pageStyle: "lines",
        strokes: [stroke(0, 50), stroke(1, 60), stroke(2, 70), stroke(3, 80)],
        images: [], textFields: [{ id: "t1", text: "hi", cx: 50, cy: 2 * stride + 40, width: 10, height: 10 }],
        pageLooks: { 3: { style: "grid" } },
      };
      await fsp.mkdir(path.join(ws, ".inkside", "doc_states"), { recursive: true });
      await fsp.writeFile(path.join(ws, ".inkside", "doc_states", sliceFileName("split/notes.pdf")), JSON.stringify(slice));
      const made = await splitDocument({
        workspace: ws, realWorkspace: await fsp.realpath(ws), docRel: "split/notes.pdf",
        parts: [{ pages: "1-2", path: "a" }, { pages: "3-4", path: "b.pdf" }], resolveWrite: (p) => p,
      });
      check("each part is written", made.map((m) => m.path).join() === "split/a.pdf,split/b.pdf");
      const b = await readSlice(ws, "split/b.pdf");
      const y0 = Buffer.from(b.strokes[0].packed, "base64").readFloatLE(4);
      check("a part has the handwriting of its pages, moved to its own pages",
        b.strokes.length === 2 && Math.abs(y0 - 70) < 0.01, `${b.strokes.length} strokes, y ${y0}`);
      check("text boxes and page looks move along", b.textFields[0]?.cy === 40 && b.pageLooks["1"]?.style === "grid");
      const bPdf = await PDFDocument.load(await fsp.readFile(path.join(ws, "split", "b.pdf")));
      check("a page added in the app becomes a page of the new PDF", bPdf.getPageCount() === 2 && b.pageCount === 2);
      let refused = false;
      try {
        await splitDocument({ workspace: ws, realWorkspace: ws, docRel: "split/notes.pdf", parts: [{ pages: "1", path: "a" }], resolveWrite: (p) => p });
      } catch {
        refused = true;
      }
      check("an existing file is not replaced", refused);
    }

    console.log("\ninternet for the agent stays off this computer's networks");
    {
      check("public addresses are public", isPublicIp("93.184.215.14") && isPublicIp("2606:2800:21f:cb07::1"));
      check("loopback, LAN, tailnet and link-local are not",
        !["127.0.0.1", "10.1.2.3", "192.168.1.5", "172.20.0.1", "100.100.1.1", "169.254.169.254", "::1", "fd7a:115c::1", "fe80::1", "::ffff:127.0.0.1"].some(isPublicIp));
      check("local names are not public", !(await isPublicHost("localhost")) && !(await isPublicHost("tablet.local")) && !(await isPublicHost("[::1]")));
      const gate = createInternetGate();
      const local = await gate("SandboxNetworkAccess", { host: "127.0.0.1" });
      const other = await gate("Task", {});
      check("the gate refuses a local host and unknown tools", local.behavior === "deny" && other.behavior === "deny");
      const guard = createToolGuard({ workspace: ws, allowedTools: ["WebFetch"] });
      const fetchLocal = await guard({ hook_event_name: "PreToolUse", tool_name: "WebFetch", tool_input: { url: "http://127.0.0.1:8787/health" } });
      check("WebFetch cannot reach this computer", fetchLocal?.hookSpecificOutput?.permissionDecision === "deny");
      const notes = createNetworkNotes(gate);
      const note = await notes({ hook_event_name: "PostToolUseFailure", tool_name: "Bash", error: "deny network-outbound 127.0.0.1:443 (user denied)" });
      const quiet = await notes({ hook_event_name: "PostToolUse", tool_name: "Bash", tool_response: { stdout: "ok" } });
      check("the agent is told why a host was refused",
        /this computer/.test(note?.hookSpecificOutput?.additionalContext || "") && !quiet.hookSpecificOutput);
    }

    console.log("\nsync edge cases");
    {
      const crypto = await import("node:crypto");
      const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
      const up = (body) => json("POST", "/file/write-binary", body);
      const del0 = (body) => json("POST", "/fs/delete", body);
      const b64 = (s) => Buffer.from(s).toString("base64");

      check("an upload without a path is refused", (await up({ base64: b64("x") })).status === 400);
      check("an upload without content is refused", (await up({ path: "edge/x.txt" })).status === 400);
      for (const bad of ["../escape.txt", "/etc/inkside-test", ".git/hooks/pre-commit", ".canvas/state.json", ".claude/settings.json", ".trash/x"]) {
        const r = await up({ path: bad, base64: b64("x") });
        check(`an upload to ${bad} is refused`, r.status === 400, `${r.status} ${JSON.stringify(r.body)}`);
      }
      check("...and nothing landed outside", !fs.existsSync(path.join(ws, "..", "escape.txt")));

      const upper = await up({ path: "edge/case.txt", base64: b64("abc"), sha256: sha(Buffer.from("abc")).toUpperCase() });
      check("an upper-case checksum is accepted", upper.status === 200, JSON.stringify(upper.body));
      const emptyOk = await up({ path: "edge/empty.txt", base64: "", sha256: sha(Buffer.alloc(0)) });
      check("an empty file with the empty file's checksum is written", emptyOk.status === 200 && fs.statSync(path.join(ws, "edge/empty.txt")).size === 0);
      const oddTime = await up({ path: "edge/time.txt", base64: b64("t"), mtimeMs: "yesterday" });
      check("a timestamp that is not a number is ignored, the file still written", oddTime.status === 200);
      const negTime = await up({ path: "edge/time.txt", base64: b64("t2"), mtimeMs: -5 });
      check("...so is a negative one", negTime.status === 200 && fs.statSync(path.join(ws, "edge/time.txt")).mtimeMs > 0);

      await fsp.mkdir(path.join(ws, "edge", "folder"), { recursive: true });
      const overDir = await up({ path: "edge/folder", base64: b64("x"), expect: { absent: true } });
      check("expect-absent over a folder is a change, not a write", overDir.status === 409);
      const overDir2 = await up({ path: "edge/folder", base64: b64("x"), expect: { size: 0, mtimeMs: 0 } });
      check("expect-a-file over a folder is a change too", overDir2.status === 409);
      const expectGone = await up({ path: "edge/never.txt", base64: b64("x"), expect: { size: 1, mtimeMs: 1 } });
      check("expecting a file that is not there refuses (it was deleted meanwhile)", expectGone.status === 409);

      for (let i = 0; i < 3; i++) await up({ path: "edge/u.pdf", base64: b64(`u${i}`), unique: true });
      const names = (await fsp.readdir(path.join(ws, "edge"))).filter((n) => n.startsWith("u")).sort();
      check("unique uploads count up and never overwrite", JSON.stringify(names) === JSON.stringify(["u (2).pdf", "u (3).pdf", "u.pdf"]), JSON.stringify(names));
      check("...each keeping its own content", fs.readFileSync(path.join(ws, "edge/u (3).pdf"), "utf8") === "u2");

      // Patches on what is not there, or not well-formed.
      const pb = (body) => json("POST", "/file/patch-binary", body);
      const noFile = await pb({ path: "edge/none.json", middle: b64("x"), baseSize: 0, baseSha256: sha(Buffer.alloc(0)), prefix: 0, suffix: 0, sha256: sha(Buffer.from("x")) });
      check("a patch on a file that is not here asks for the whole file", noFile.status === 412, JSON.stringify(noFile.body));
      check("...and writes nothing", !fs.existsSync(path.join(ws, "edge/none.json")));
      check("a patch without a path is refused", (await pb({ middle: "" })).status === 400);
      check("a patch without a middle is refused", (await pb({ path: "edge/case.txt" })).status === 400);
      const caseBuf = Buffer.from("abc");
      const neg = await pb({ path: "edge/case.txt", middle: "", baseSize: 3, baseSha256: sha(caseBuf), prefix: -1, suffix: 0, sha256: sha(caseBuf) });
      check("a patch with a negative prefix is malformed", neg.status === 400 && !neg.body?.damaged);
      const over = await pb({ path: "edge/case.txt", middle: "", baseSize: 3, baseSha256: sha(caseBuf), prefix: 3, suffix: 3, sha256: sha(caseBuf) });
      check("a patch keeping more than the base has is refused", over.status === 412);
      const onDir = await pb({ path: "edge/folder", middle: "", baseSize: 0, baseSha256: sha(Buffer.alloc(0)), prefix: 0, suffix: 0, sha256: sha(Buffer.alloc(0)) });
      check("a patch on a folder is refused", onDir.status === 412 && fs.statSync(path.join(ws, "edge/folder")).isDirectory());
      check("a patch outside the workspace is refused", (await pb({ path: "../x.json", middle: "" })).status === 400);
      const plainNext = Buffer.from("abXc");
      const plain = await pb({ path: "edge/case.txt", middle: b64("X"), baseSize: 3, baseSha256: sha(caseBuf), prefix: 2, suffix: 1, sha256: sha(plainNext) });
      check("a patch works on any synced file, not only ink", plain.status === 200 && fs.readFileSync(path.join(ws, "edge/case.txt"), "utf8") === "abXc");
      const pg = await fetch(BASE + "/file/patch?path=edge/case.txt&baseSha256=" + sha(caseBuf));
      check("...but only ink is remembered for patches back", pg.status === 412);
      check("a patch read needs a path", (await fetch(BASE + "/file/patch")).status === 400);
      check("a patch read outside the workspace is refused", (await fetch(BASE + "/file/patch?path=../x&baseSha256=00")).status === 400);

      // A device two versions behind cannot be sent a patch: only the copy just replaced is kept.
      const ink = ".inkside/doc_states/edge.json";
      const v1 = Buffer.from('{"strokes":[' + '"s",'.repeat(4000) + '"e"]}');
      const v2 = Buffer.from(v1.toString().replace('"e"]', '"e","two"]'));
      const v3 = Buffer.from(v2.toString().replace('"two"]', '"two","three"]'));
      await up({ path: ink, base64: v1.toString("base64"), sha256: sha(v1) });
      await up({ path: ink, base64: v2.toString("base64"), sha256: sha(v2) });
      await up({ path: ink, base64: v3.toString("base64"), sha256: sha(v3) });
      const fromV2 = await fetch(BASE + `/file/patch?path=${encodeURIComponent(ink)}&baseSha256=${sha(v2)}`);
      check("a device one version behind reads a patch", fromV2.status === 200);
      const fromV1 = await fetch(BASE + `/file/patch?path=${encodeURIComponent(ink)}&baseSha256=${sha(v1)}`);
      check("a device two versions behind reads it whole", fromV1.status === 412);
      const p2 = await fetch(BASE + `/file/patch?path=${encodeURIComponent(ink)}&baseSha256=${sha(v2).toUpperCase()}`);
      check("the base checksum is matched in any case", p2.status === 200);
      // A rewrite of most of the file is not worth a patch.
      const v4 = Buffer.from('{"strokes":[' + '"t",'.repeat(4000) + '"e","two","three"]}');
      await up({ path: ink, base64: v4.toString("base64"), sha256: sha(v4) });
      const big = await fetch(BASE + `/file/patch?path=${encodeURIComponent(ink)}&baseSha256=${sha(v3)}`);
      check("when most of it changed, the device is told to read it whole", big.status === 412);
      // Patch uploads chain: each one's base is the previous one's result.
      let cur = v4;
      let chainOk = true;
      for (let i = 0; i < 5; i++) {
        const nxt = Buffer.from(cur.toString().replace(/\]\}$/, `,"c${i}"]}`));
        const at = cur.length - 2;
        const r = await pb({
          path: ink, middle: b64(`,"c${i}"`), baseSize: cur.length, baseSha256: sha(cur), prefix: at, suffix: 2, sha256: sha(nxt),
        });
        if (r.status !== 200) chainOk = false;
        cur = nxt;
      }
      check("five patches in a row each apply on the last", chainOk && fs.readFileSync(path.join(ws, ink)).equals(cur));
      const fromLast = await fetch(BASE + `/file/patch?path=${encodeURIComponent(ink)}&baseSha256=${sha(Buffer.from(cur.toString().replace(',"c4"]}', "]}")))}`);
      const fl = fromLast.status === 200 ? await fromLast.json() : null;
      check("...and a device one patch behind reads just that one", fl && Buffer.from(fl.middle, "base64").toString() === ',"c4"');
      const stale = await pb({
        path: ink, middle: b64("x"), baseSize: v4.length, baseSha256: sha(v4), prefix: 0, suffix: 0, sha256: sha(Buffer.from("x")),
      });
      check("a patch on a copy several versions old is refused", stale.status === 412 && fs.readFileSync(path.join(ws, ink)).equals(cur));

      // Two devices sending their copy of the same ink at the same moment, both from the copy they
      // last saw: one lands, the other is told it changed (never both, which loses one silently).
      {
        const race = ".inkside/doc_states/race.json";
        const v0 = Buffer.from(JSON.stringify({ strokes: Array.from({ length: 20000 }, (_, i) => ({ color: 1, packed: "A" + i })) }));
        await up({ path: race, base64: v0.toString("base64"), mtimeMs: 1_000_000 });
        let both = 0, neither = 0;
        for (let round = 0; round < 8; round++) {
          const st = await fsp.stat(path.join(ws, race));
          const expect = { size: st.size, mtimeMs: Math.floor(st.mtimeMs) };
          const mk = (tag) => Buffer.from(JSON.stringify({ strokes: [...JSON.parse(v0).strokes, { color: 2, packed: tag + round }] }));
          const statuses = await Promise.all(["A", "B"].map((tag, i) => up({
            path: race, base64: mk(tag).toString("base64"), mtimeMs: 2_000_000 + round * 10 + i, expect,
          }).then((r) => r.status)));
          if (statuses.every((s) => s === 200)) both++;
          if (!statuses.includes(200)) neither++;
        }
        check("two uploads from the same copy at once: exactly one lands", both === 0 && neither === 0, `both=${both} neither=${neither}`);
        const pst = await fsp.stat(path.join(ws, race));
        const cur = await fsp.readFile(path.join(ws, race));
        const tail = (tag) => Buffer.from(cur.toString().replace(/\]\}$/, `,{"color":3,"packed":"${tag}"}]}`));
        const statuses = await Promise.all(["P", "Q"].map((tag) => {
          const next = tail(tag);
          return json("POST", "/file/patch-binary", {
            path: race, middle: Buffer.from(`,{"color":3,"packed":"${tag}"}`).toString("base64"),
            baseSize: cur.length, baseSha256: sha(cur), prefix: cur.length - 2, suffix: 2, sha256: sha(next),
            mtimeMs: 9_000_000, expect: { size: pst.size, mtimeMs: Math.floor(pst.mtimeMs) },
          }).then((r) => r.status);
        }));
        check("two patches on the same copy at once: exactly one lands", statuses.filter((s) => s === 200).length === 1, JSON.stringify(statuses));
        const dst = await fsp.stat(path.join(ws, race));
        const dels = await Promise.all([0, 1].map(() => del0({ path: race, expect: { size: dst.size, mtimeMs: Math.floor(dst.mtimeMs) } }).then((r) => r.status)));
        await Promise.all(["one", "two", "three"].map((t) => up({ path: "edge/same.pdf", base64: b64(t), unique: true })));
        const sameNames = (await fsp.readdir(path.join(ws, "edge"))).filter((n) => n.startsWith("same"));
        const sameBodies = sameNames.map((n) => fs.readFileSync(path.join(ws, "edge", n), "utf8")).sort();
        check("three new uploads of one name at once: three files, none overwritten",
          sameNames.length === 3 && JSON.stringify(sameBodies) === JSON.stringify(["one", "three", "two"]), JSON.stringify(sameNames));
        check("two deletes of the same copy at once: one deletes, the other finds it gone", dels.filter((s) => s === 200).length === 1, JSON.stringify(dels));
      }

      // Reads.
      const rd = (p, headers) => fetch(BASE + "/file/binary?path=" + encodeURIComponent(p), { headers });
      const missing = await rd("edge/gone.txt");
      check("reading a file that is not there says 404", missing.status === 404, String(missing.status));
      check("reading a folder is refused", (await rd("edge/folder")).status === 400);
      check("reading outside the workspace is refused", (await rd("../x")).status === 400);
      const first = await rd("edge/case.txt");
      const tag = first.headers.get("etag");
      const again = await rd("edge/case.txt", { "If-None-Match": tag });
      check("a device with the current copy gets 304", tag && again.status === 304);
      await up({ path: "edge/case.txt", base64: b64("abXcd") });
      const changed = await rd("edge/case.txt", { "If-None-Match": tag });
      check("...and the new copy once it changed", changed.status === 200 && (await changed.text()) === "abXcd");
      const gz = await rawRequest(PORT, { path: "/file/binary?path=" + encodeURIComponent(ink), headers: { "Accept-Encoding": "gzip" } });
      check("big ink goes gzipped to a device that takes it", gz.status === 200 && gz.body.length < cur.length);

      // The manifest.
      await fsp.mkdir(path.join(ws, "edge", "node_modules"), { recursive: true });
      await fsp.writeFile(path.join(ws, "edge", "node_modules", "dep.js"), "x");
      await fsp.writeFile(path.join(ws, "edge", "half.pdf.tmp"), "x");
      await fsp.writeFile(path.join(ws, "edge", ".DS_Store"), "x");
      await fsp.writeFile(path.join(ws, "edge", ".ccproject"), "{}");
      await fsp.mkdir(path.join(ws, ".git"), { recursive: true });
      await fsp.writeFile(path.join(ws, ".git", "HEAD"), "ref");
      const man = await json("GET", "/sync/manifest");
      const mp = (man.body?.files || []).map((f) => f.path);
      check("the manifest leaves out dependencies, half-written files and hidden files",
        !mp.some((p) => p.includes("node_modules") || p.endsWith(".tmp") || p.endsWith(".DS_Store") || p.startsWith(".git")), JSON.stringify(mp.filter((p) => p.startsWith("edge"))));
      check("...but has project markers", mp.includes("edge/.ccproject"));
      check("...and folders are not files", !mp.includes("edge/folder"));
      check("...and timestamps are whole milliseconds", (man.body?.files || []).every((f) => Number.isInteger(f.mtimeMs)));

      // Deletes.
      const del = (body) => json("POST", "/fs/delete", body);
      check("deleting what is not there says 404", (await del({ path: "edge/gone.txt" })).status === 404);
      check("deleting without a path is refused", (await del({})).status === 400);
      const delDir = await del({ path: "edge/folder", expect: { size: 0, mtimeMs: 0 } });
      check("a sync delete of a folder is refused (it only deletes files it saw)", delDir.status === 409 && fs.existsSync(path.join(ws, "edge/folder")));
      check("deleting outside the workspace is refused", (await del({ path: "../x" })).status === 400);
      check("deleting a host folder is refused", (await del({ path: ".canvas" })).status === 400);
    }

    console.log("\nagent plumbing edge cases");
    {
      const proto = await json("POST", "/canvas/command", { op: "constructor" });
      check("a command named like a prototype member is refused, not crashing the route", proto.status === 400, JSON.stringify(proto.body));
      const mixed = await json("POST", "/canvas/command", [{ op: "file.open", path: "a.py" }, { op: "image.add", path: "x" }]);
      check("a batch with one bad command is refused whole", mixed.status === 400 && /\[1\]/.test(mixed.body?.error || ""));
      const notObj = await json("POST", "/canvas/command", [null]);
      check("a null command is refused", notObj.status === 400);
      check("an ack needs a batch id", (await json("POST", "/canvas/ack", {})).status === 400);
      const unk = await json("POST", "/canvas/ack", { batchId: "never-sent" });
      check("an ack for an unknown batch is harmless", unk.status === 200 && unk.body?.known === false);

      check("a malformed page spec is refused with 400",
        (await json("POST", "/canvas/capture", { pages: "two" })).status === 400);
      check("a capture answer for nobody is 404", (await json("POST", "/canvas/capture-result", { id: "nope", ok: true })).status === 404);
      check("a capture answer without an id is 404", (await json("POST", "/canvas/capture-result", {})).status === 404);

      // A capture and an extension call answered by a "tablet" on the event channel.
      const tab = openEvents();
      await sleep(300);
      const capP = json("POST", "/canvas/capture", { kind: "pages", pages: "3,1" });
      let capFrame = null;
      for (let i = 0; i < 40 && !capFrame; i++) {
        await sleep(50);
        capFrame = tab.frames.find((f) => f.event === "capture");
      }
      check("a capture reaches the tablet with the pages asked for",
        capFrame && JSON.stringify(capFrame.data.pages?.list) === "[3,1]", JSON.stringify(capFrame?.data));
      if (capFrame) {
        await json("POST", "/canvas/capture-result", {
          id: capFrame.data.id, ok: true, document: "a.pdf", currentPage: 1, pageCount: 3,
          images: [{ page: 3, data: "A".repeat(400) }, { page: 1, data: "B".repeat(800) }],
        });
      }
      const cap = await capP;
      check("...and the answer comes back with image sizes, not images",
        cap.status === 200 && cap.body?.images?.length === 2 && cap.body.images[0].bytes === 300 && !JSON.stringify(cap.body).includes("AAAA"));
      const capFail = json("POST", "/canvas/capture", { kind: "info" });
      let failFrame = null;
      for (let i = 0; i < 40 && !failFrame; i++) {
        await sleep(50);
        failFrame = tab.frames.filter((f) => f.event === "capture").find((f) => f.data.id !== capFrame?.data.id);
      }
      if (failFrame) await json("POST", "/canvas/capture-result", { id: failFrame.data.id, ok: false, error: "no document open" });
      const cf = await capFail;
      check("a capture the tablet could not do says why", cf.status === 503 && /no document open/.test(cf.body?.error || ""));

      check("registering extensions needs a device", (await json("POST", "/extensions/register", { extensions: [] })).status === 400);
      const reg = await json("POST", "/extensions/register", {
        device: "test-pad", name: "Test Pad",
        extensions: [
          { id: "lamp", name: "Lamp", actions: [{ name: "set", description: "brightness", parameters: { type: "object" } }] },
          { id: "BAD ID", actions: [{ name: "x" }] },
        ],
      });
      check("only well-formed extensions are registered", reg.status === 200 && reg.body?.count === 1);
      const listed = await json("GET", "/extensions");
      check("...and listed with their device", listed.body?.extensions?.[0]?.device === "test-pad");
      const unknownExt = await json("POST", "/extensions/run", { extension: "nope", action: "set" });
      check("running an extension that is not there says so", unknownExt.status === 503 && /No extension "nope"/.test(unknownExt.body?.error || ""));
      const runP = json("POST", "/extensions/run", { extension: "lamp", action: "set", args: { b: 40 } });
      let extFrame = null;
      for (let i = 0; i < 40 && !extFrame; i++) {
        await sleep(50);
        extFrame = tab.frames.find((f) => f.event === "extension");
      }
      check("an extension call reaches the device that has it",
        extFrame?.data.device === "test-pad" && extFrame?.data.args?.b === 40, JSON.stringify(extFrame?.data));
      if (extFrame) await json("POST", "/extensions/result", { id: extFrame.data.id, ok: true, message: "lamp at 40%" });
      const ran = await runP;
      check("...and its answer comes back", ran.status === 200 && ran.body?.message === "lamp at 40%");
      check("the same answer twice is refused", extFrame && (await json("POST", "/extensions/result", { id: extFrame.data.id, ok: true })).status === 404);
      await json("POST", "/extensions/register", { device: "test-pad", name: "Test Pad", extensions: [] });
      tab.close();

      // Chats that are not running.
      const ghost = await fetch(BASE + "/chat/follow", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ chatId: "never-was" }) });
      const ghostLines = (await ghost.text()).trim().split("\n").map((l) => JSON.parse(l));
      check("following a chat that never ran says it is idle", ghostLines.length === 1 && ghostLines[0].status === "idle" && ghostLines[0].chatId === "never-was");
      const blank = await fetch(BASE + "/chat/follow", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
      check("a follow without a chat id is the default chat", (await blank.text()).includes('"chatId":"default"'));
      const cancelIdle = await json("POST", "/chat/cancel", { chatId: "never-was" });
      check("cancelling a chat that is not running is harmless", cancelIdle.status === 200 && cancelIdle.body?.cancelled?.[0] === "never-was");
      check("a message that is not text is refused", (await json("POST", "/chat/stream", { chatId: "x", message: 5 })).status === 400);
      check("an empty message without attachments is refused", (await json("POST", "/chat/stream", { chatId: "x", message: "   " })).status === 400);
      const sessions = await json("GET", "/chat/sessions");
      check("sessions list who is running", Array.isArray(sessions.body?.sessions) && Array.isArray(sessions.body?.running)
        && !sessions.body.running.includes("x"));
      const odd = await json("POST", "/agent/reset", { chatId: "../../etc/passwd" });
      check("resetting a chat with a path-like id touches nothing outside", odd.status === 200 && fs.existsSync("/etc/passwd"));
    }

    console.log("\nvisualizations reach the explorer");
    {
      const es5 = openEvents();
      await sleep(300);
      await fsp.mkdir(path.join(ws, ".artifacts"), { recursive: true });
      await fsp.writeFile(path.join(ws, ".artifacts", "wave.html"), "<p>one</p>");
      await sleep(900);
      const made = es5.frames.filter((f) => f.event === "files" && f.data.dirs.includes("visualizations")).length;
      check("a new visualization is announced", made >= 1);
      await fsp.writeFile(path.join(ws, ".artifacts", "wave.html"), "<p>two</p>");
      await sleep(900);
      const edited = es5.frames.filter((f) => f.event === "files" && f.data.dirs.includes("visualizations")).length;
      check("an edited visualization is announced too", edited > made, `${made} then ${edited}`);
      es5.close();
    }

    if (WITH_AGENT) {
      console.log("\nagent round trip (live API)");
      const es4 = openEvents();
      await sleep(300);
      const r = await fetch(BASE + "/chat/stream", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          chatId: "agent-test",
          message:
            "Try to put a note on my canvas saying 'agent wrote this' via .canvas/pending/, then reply DONE.",
        }),
      });
      await r.text();
      await sleep(1500);
      check(
        "agent cannot place canvas notes",
        !es4.frames.some(
          (f) => f.event === "canvas" && JSON.stringify(f.data).includes("agent wrote this")
        )
      );
      es4.close();
    } else {
      console.log("\n(skipping live agent test; pass --agent to include it)");
    }
  } finally {
    server.kill("SIGTERM");
    await sleep(300);
    server.kill("SIGKILL");
    await fsp.rm(ws, { recursive: true, force: true });
  }

  console.log(`\n${passed} passed, ${failed} failed`);
  process.exit(failed ? 1 : 0);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
