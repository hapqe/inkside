#!/usr/bin/env node
/**
 * Unit tests for sync (patches, previous versions, ink loss detection, page lists) and the
 * agent's plumbing (canvas command queue, capture and extension brokers, the tool guard, page
 * specs, updates). No host is started and nothing calls a model.
 *
 *   node scripts/test_sync_agent.mjs
 */
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { applyPatch, diff, PreviousVersions } from "../src/syncPatch.mjs";
import { inkRemoved, parsePageList, splitSlice, documentPages, PAGE_GAP } from "../src/inkSplit.mjs";
import { validateCommand, CanvasQueue, formatCanvasState, canvasInstructions } from "../src/canvas.mjs";
import { parsePageSpec, CaptureBroker, MAX_CAPTURE_PAGES } from "../src/canvasTool.mjs";
import { cleanExtensions, describeExtensions, pickExtensionAction, ExtensionBroker, magicExtensionsPrompt, todayLine } from "../src/extensions.mjs";
import { createToolGuard, isInside, realpathLoose, httpPathAllowed, createWorkspaceResolver } from "../src/confine.mjs";
import { parseVersion, compareVersions, pickUpdate } from "../src/agentUpdate.mjs";
import { parseMagicAutoReply, parseMagicReply, magicPrompt, magicTapPrompt, juliaInput, parseJuliaOutput, JULIA_RUNNER, MagicCache } from "../src/magic.mjs";
import { parsePages } from "../src/docTools.mjs";
import { spawnSync } from "node:child_process";

// The code under test unrefs its timers: without this the process ended in the middle of a test
// that waits on one, and the 400 lines after it never ran.
const alive = setInterval(() => {}, 1000);
let passed = 0;
let failed = 0;
let section = "";
const test = async (name, fn) => {
  try {
    await fn();
    passed++;
    console.log(`  ok   ${name}`);
  } catch (e) {
    failed++;
    console.log(`  FAIL ${name}\n       ${String(e?.stack || e).split("\n").slice(0, 3).join("\n       ")}`);
  }
};
const group = (name) => {
  section = name;
  console.log(`\n${section}`);
};

const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
const B = (s) => Buffer.from(s);
/** A patch from `prev` to `next`, as a device sends it. */
const patchOf = (prev, next) => {
  const d = diff(prev, next);
  return { baseSize: prev.length, baseSha256: sha(prev), prefix: d.prefix, suffix: d.suffix, middle: d.middle, sha256: sha(next) };
};
/** Deterministic pseudo-random bytes. */
function rng(seed) {
  let s = seed >>> 0 || 1;
  return () => {
    s ^= s << 13;
    s >>>= 0;
    s ^= s >>> 17;
    s ^= s << 5;
    s >>>= 0;
    return s / 0x100000000;
  };
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------------------------------
group("sync patch: diff");

await test("identical files: everything is prefix, nothing in the middle", () => {
  const a = B("hello world");
  const d = diff(a, a);
  assert.equal(d.prefix, a.length);
  assert.equal(d.suffix, 0);
  assert.equal(d.middle.length, 0);
});

await test("both empty", () => {
  const d = diff(B(""), B(""));
  assert.deepEqual([d.prefix, d.suffix, d.middle.length], [0, 0, 0]);
});

await test("from empty: the whole new file is the middle", () => {
  const d = diff(B(""), B("abc"));
  assert.deepEqual([d.prefix, d.suffix, d.middle.toString()], [0, 0, "abc"]);
});

await test("to empty: nothing kept, nothing new", () => {
  const d = diff(B("abc"), B(""));
  assert.deepEqual([d.prefix, d.suffix, d.middle.length], [0, 0, 0]);
});

await test("append at the end", () => {
  const d = diff(B("abc"), B("abcdef"));
  assert.deepEqual([d.prefix, d.suffix, d.middle.toString()], [3, 0, "def"]);
});

await test("insert at the start", () => {
  const d = diff(B("abc"), B("xyzabc"));
  assert.deepEqual([d.prefix, d.suffix, d.middle.toString()], [0, 3, "xyz"]);
});

await test("prefix and suffix never overlap on repeated bytes (aaaa → aaaaa)", () => {
  const prev = B("aaaa"), next = B("aaaaa");
  const d = diff(prev, next);
  assert.ok(d.prefix + d.suffix <= prev.length, JSON.stringify(d));
  assert.ok(d.prefix + d.suffix <= next.length);
  assert.ok(applyPatch(prev, patchOf(prev, next)).buf.equals(next));
});

await test("shrinking on repeated bytes (aaaaa → aaa) still rebuilds", () => {
  const prev = B("aaaaa"), next = B("aaa");
  const r = applyPatch(prev, patchOf(prev, next));
  assert.ok(r.buf && r.buf.equals(next), JSON.stringify(r));
});

await test("a change in the middle sends only the middle", () => {
  const prev = B("x".repeat(1000) + "OLD" + "y".repeat(1000));
  const next = B("x".repeat(1000) + "NEWER" + "y".repeat(1000));
  const d = diff(prev, next);
  assert.equal(d.middle.toString(), "NEWER");
});

await test("completely different files: the middle is the whole new file", () => {
  const d = diff(B("abc"), B("xyz"));
  assert.deepEqual([d.prefix, d.suffix, d.middle.toString()], [0, 0, "xyz"]);
});

await test("multi-byte UTF-8 split by the diff still rebuilds byte for byte", () => {
  const prev = B('{"t":"Grüße ä"}'), next = B('{"t":"Grüße ö"}');
  const r = applyPatch(prev, patchOf(prev, next));
  assert.ok(r.buf.equals(next));
});

await test("fuzz: 500 random edits rebuild exactly", () => {
  const rand = rng(42);
  for (let n = 0; n < 500; n++) {
    const len = Math.floor(rand() * 300);
    const prev = Buffer.alloc(len);
    for (let i = 0; i < len; i++) prev[i] = Math.floor(rand() * 4); // few symbols: many repeats
    const cut = Math.floor(rand() * (len + 1));
    const del = Math.floor(rand() * Math.min(20, len - cut + 1));
    const ins = Buffer.alloc(Math.floor(rand() * 20));
    for (let i = 0; i < ins.length; i++) ins[i] = Math.floor(rand() * 4);
    const next = Buffer.concat([prev.subarray(0, cut), ins, prev.subarray(cut + del)]);
    const p = patchOf(prev, next);
    assert.ok(p.prefix + p.suffix <= prev.length, `case ${n}`);
    const r = applyPatch(prev, p);
    assert.ok(r.buf && r.buf.equals(next), `case ${n}: ${JSON.stringify(r)}`);
  }
});

// ------------------------------------------------------------------------------------------
group("sync patch: applyPatch refuses what it cannot vouch for");

const base = B("the quick brown fox");
const good = () => patchOf(base, B("the quick red fox"));

await test("a well-formed patch applies", () => {
  assert.equal(applyPatch(base, good()).buf.toString(), "the quick red fox");
});

await test("an upper-case checksum is accepted", () => {
  const p = good();
  p.baseSha256 = p.baseSha256.toUpperCase();
  p.sha256 = p.sha256.toUpperCase();
  assert.ok(applyPatch(base, p).buf);
});

await test("no file here: 412 (send it whole)", () => {
  assert.equal(applyPatch(null, good()).status, 412);
});

await test("a base of another size: 412", () => {
  assert.equal(applyPatch(B("the quick brown fox!"), good()).status, 412);
});

await test("a base of the same size but other bytes: 412", () => {
  assert.equal(applyPatch(B("the quick brown cat"), good()).status, 412);
});

await test("prefix + suffix larger than the base: 412, nothing read past the end", () => {
  const p = good();
  p.prefix = base.length;
  p.suffix = 5;
  assert.equal(applyPatch(base, p).status, 412);
});

for (const [name, over] of [
  ["a negative prefix", { prefix: -1 }],
  ["a fractional suffix", { suffix: 1.5 }],
  ["a prefix that is not a number", { prefix: "abc" }],
  ["a NaN base size", { baseSize: NaN }],
  ["a middle that is not bytes", { middle: "plain string" }],
]) {
  await test(`${name}: 400 malformed`, () => {
    const r = applyPatch(base, { ...good(), ...over });
    assert.equal(r.status, 400);
    assert.match(r.error, /malformed/);
  });
}

await test("numeric strings for sizes are fine (they come from JSON either way)", () => {
  const p = good();
  const r = applyPatch(base, { ...p, prefix: String(p.prefix), suffix: String(p.suffix), baseSize: String(p.baseSize) });
  assert.ok(r.buf);
});

await test("a result whose checksum differs: 400 damaged", () => {
  const r = applyPatch(base, { ...good(), sha256: sha(B("something else")) });
  assert.equal(r.status, 400);
  assert.equal(r.damaged, true);
});

await test("a missing result checksum is damaged, not trusted", () => {
  const p = good();
  delete p.sha256;
  assert.equal(applyPatch(base, p).damaged, true);
});

await test("a missing base checksum is a base mismatch", () => {
  const p = good();
  delete p.baseSha256;
  assert.equal(applyPatch(base, p).status, 412);
});

await test("an empty base and empty result", () => {
  const r = applyPatch(B(""), patchOf(B(""), B("")));
  assert.ok(r.buf && r.buf.length === 0);
});

// ------------------------------------------------------------------------------------------
group("sync patch: previous versions");

await test("the remembered copy is returned for its checksum only", () => {
  const pv = new PreviousVersions();
  pv.remember("a", B("one"));
  assert.ok(pv.get("a", sha(B("one"))).equals(B("one")));
  assert.equal(pv.get("a", sha(B("two"))), null);
  assert.equal(pv.get("b", sha(B("one"))), null);
});

await test("checksums are matched case-insensitively; a missing one finds nothing", () => {
  const pv = new PreviousVersions();
  pv.remember("a", B("one"));
  assert.ok(pv.get("a", sha(B("one")).toUpperCase()));
  assert.equal(pv.get("a", undefined), null);
  assert.equal(pv.get("a", ""), null);
});

await test("a newer copy of the same file replaces the older one", () => {
  const pv = new PreviousVersions();
  pv.remember("a", B("one"));
  pv.remember("a", B("two"));
  assert.equal(pv.get("a", sha(B("one"))), null);
  assert.ok(pv.get("a", sha(B("two"))));
});

await test("only the newest `max` files are kept", () => {
  const pv = new PreviousVersions(3);
  for (const k of ["a", "b", "c", "d"]) pv.remember(k, B(k));
  assert.equal(pv.get("a", sha(B("a"))), null);
  for (const k of ["b", "c", "d"]) assert.ok(pv.get(k, sha(B(k))), k);
});

await test("remembering a file again makes it the newest (it is not the next to go)", () => {
  const pv = new PreviousVersions(3);
  for (const k of ["a", "b", "c"]) pv.remember(k, B(k));
  pv.remember("a", B("a2"));
  pv.remember("d", B("d"));
  assert.ok(pv.get("a", sha(B("a2"))), "a was refreshed");
  assert.equal(pv.get("b", sha(B("b"))), null, "b was the oldest");
});

await test("the byte budget drops the oldest", () => {
  const pv = new PreviousVersions(10, 10);
  pv.remember("a", Buffer.alloc(6, 1));
  pv.remember("b", Buffer.alloc(6, 2));
  assert.equal(pv.get("a", sha(Buffer.alloc(6, 1))), null);
  assert.ok(pv.get("b", sha(Buffer.alloc(6, 2))));
});

await test("one file bigger than the whole budget is still kept (the latest is the useful one)", () => {
  const pv = new PreviousVersions(10, 10);
  const big = Buffer.alloc(50, 7);
  pv.remember("big", big);
  assert.ok(pv.get("big", sha(big)));
});

// ------------------------------------------------------------------------------------------
group("ink an upload takes away (inkRemoved)");

const ink = (o) => B(JSON.stringify(o));
await test("not JSON on either side: null", () => {
  assert.equal(inkRemoved(B("not json"), ink({ strokes: [] })), null);
  assert.equal(inkRemoved(ink({ strokes: [] }), B("{")), null);
});

await test("JSON without strokes (not a document's ink): null", () => {
  assert.equal(inkRemoved(ink({ messages: [] }), ink({ strokes: [] })), null);
  assert.equal(inkRemoved(ink({ strokes: [] }), ink({ other: 1 })), null);
  assert.equal(inkRemoved(B("null"), ink({ strokes: [] })), null);
});

await test("added ink takes nothing away", () => {
  const r = inkRemoved(ink({ strokes: [{ color: 1, packed: "a" }] }), ink({ strokes: [{ color: 1, packed: "a" }, { color: 2, packed: "b" }] }));
  assert.deepEqual(r, { strokes: 0, images: 0, textFields: 0, of: 1 });
});

await test("strokes, images and text boxes that went are counted", () => {
  const old = {
    strokes: [{ color: 1, packed: "a" }, { color: 1, packed: "b" }, { color: 2, packed: "a" }],
    images: [{ id: "i1" }, { id: "i2" }],
    textFields: [{ id: "t1" }],
  };
  const r = inkRemoved(ink(old), ink({ strokes: [{ color: 1, packed: "a" }], images: [{ id: "i2" }] }));
  assert.deepEqual(r, { strokes: 2, images: 1, textFields: 1, of: 3 });
});

await test("a stroke recoloured is one taken away (colour is part of what a stroke is)", () => {
  const r = inkRemoved(ink({ strokes: [{ color: 1, packed: "a" }] }), ink({ strokes: [{ color: 9, packed: "a" }] }));
  assert.equal(r.strokes, 1);
});

await test("images or text fields that are not arrays count as none", () => {
  const r = inkRemoved(ink({ strokes: [], images: "x", textFields: null }), ink({ strokes: [], images: 3 }));
  assert.deepEqual(r, { strokes: 0, images: 0, textFields: 0, of: 0 });
});

await test("strokes in the old samples form (no packed) are compared whole", () => {
  const s = { color: 1, samples: [[1, 2, 3]] };
  assert.equal(inkRemoved(ink({ strokes: [s] }), ink({ strokes: [s] })).strokes, 0);
  assert.equal(inkRemoved(ink({ strokes: [s] }), ink({ strokes: [{ ...s, samples: [[1, 2, 4]] }] })).strokes, 1);
});

// ------------------------------------------------------------------------------------------
group("page lists for splitting a document");

await test("single pages, ranges and lists, 0-based out", () => {
  assert.deepEqual(parsePageList("1", 5), [0]);
  assert.deepEqual(parsePageList("2-4", 5), [1, 2, 3]);
  assert.deepEqual(parsePageList("1,3,5", 5), [0, 2, 4]);
});

await test("a falling range runs backwards (pages in that order)", () => {
  assert.deepEqual(parsePageList("4-2", 5), [3, 2, 1]);
});

await test("a page past the end is refused with the page count", () => {
  assert.throws(() => parsePageList("6", 5), /page 6 does not exist.*5 pages/);
  assert.throws(() => parsePageList("1", 1) && parsePageList("2", 1), /1 page$/);
});

await test("page 0 is refused", () => {
  assert.throws(() => parsePageList("0", 5), /page 0 does not exist/);
});

await test("words are refused", () => {
  assert.throws(() => parsePageList("first", 5), /pages must be/);
});

// ------------------------------------------------------------------------------------------
group("splitting a slice");

await test("a slice with blank pages above the PDF maps them to -1", () => {
  const map = documentPages({ pageCount: 4, blankPrefix: 1 }, 2);
  assert.deepEqual(map, [-1, 0, 1, -1]);
});

await test("no slice: one page per PDF page", () => {
  assert.deepEqual(documentPages(null, 3), [0, 1, 2]);
});

await test("ink is moved with its page and ink on other pages stays behind", () => {
  const H = 100, S = H + PAGE_GAP;
  const slice = {
    pageCount: 3,
    strokes: [
      { color: 1, samples: [[10, 0 * S + 10, 4], [20, 0 * S + 20, 4]] },
      { color: 2, samples: [[10, 2 * S + 10, 4], [20, 2 * S + 30, 4]] },
    ],
    images: [{ id: "i", cx: 5, cy: 2 * S + 50 }],
    textFields: [{ id: "t", cx: 5, cy: 1 * S + 5 }],
    pageLooks: { 2: { style: "grid" } },
  };
  const part = splitSlice(slice, [2], H, "x.pdf", 3);
  assert.equal(part.strokes.length, 1);
  assert.equal(part.strokes[0].color, 2);
  assert.equal(part.images.length, 1);
  assert.equal(part.images[0].cy, 50);
  assert.equal(part.textFields.length, 0);
  assert.equal(part.pageLooks["0"]?.style, "grid");
});

// ------------------------------------------------------------------------------------------
group("agent canvas commands: validation");

await test("each allowed op with its required fields passes", () => {
  for (const c of [
    { op: "file.open", path: "a.py" },
    { op: "file.open", path: "a.py", x: 1, y: "2" },
    { op: "pdf.open", path: "a.pdf" },
    { op: "pdf.create" },
    { op: "pdf.create", path: "n.pdf" },
    { op: "script.add", path: "s.py", anchor: { relativeTo: "n1", position: "below" } },
    { op: "pdf.add", path: "a.pdf", note: "why" },
  ]) {
    assert.equal(validateCommand(c), null, JSON.stringify(c));
  }
});

await test("not an object, no op, op not a string", () => {
  for (const c of [null, undefined, 3, "file.open", {}, { op: 5 }, { op: ["file.open"] }]) {
    assert.ok(validateCommand(c), JSON.stringify(c));
  }
});

await test("every element op stays disabled, even when well-formed", () => {
  for (const op of ["note.create", "note.update", "note.delete", "image.add", "view.focus"]) {
    assert.match(validateCommand({ op, text: "x", id: "n1" }), /disabled/);
  }
});

await test("ops that look like allowed ones are unknown (case, spaces, prototype names)", () => {
  for (const op of ["File.Open", " file.open", "file.open ", "constructor", "__proto__", "toString", "hasOwnProperty"]) {
    assert.match(validateCommand({ op, path: "a" }) || "", /unknown op/, op);
  }
});

await test("a required field that is empty, null or missing is refused", () => {
  for (const path of [undefined, null, ""]) assert.match(validateCommand({ op: "pdf.open", path }), /requires "path"/);
});

await test("a path of 0 or false is present (only empty means missing)", () => {
  assert.equal(validateCommand({ op: "file.open", path: 0 }), null);
});

await test("an extra field is refused, even a harmless-looking one", () => {
  assert.match(validateCommand({ op: "pdf.open", path: "a.pdf", x: 1 }), /does not accept "x"/);
  assert.match(validateCommand({ op: "file.open", path: "a", id: "mine" }), /does not accept "id"/);
});

await test("coordinates must be numbers; numeric strings pass", () => {
  assert.match(validateCommand({ op: "file.open", path: "a", x: "left" }), /"x" must be a number/);
  assert.match(validateCommand({ op: "file.open", path: "a", y: Infinity }), /"y" must be a number/);
  assert.match(validateCommand({ op: "file.open", path: "a", y: NaN }), /"y" must be a number/);
  assert.equal(validateCommand({ op: "file.open", path: "a", x: "12.5" }), null);
});

await test("anchors: must be an object with relativeTo, and a known position", () => {
  const c = (anchor) => validateCommand({ op: "script.add", path: "s", anchor });
  assert.match(c(null), /anchor must be an object/);
  assert.match(c("below"), /anchor must be an object/);
  assert.match(c({ position: "below" }), /relativeTo is required/);
  assert.match(c({ relativeTo: "n", position: "inside" }), /position must be one of/);
  assert.equal(c({ relativeTo: "n" }), null);
});

// ------------------------------------------------------------------------------------------
group("agent canvas commands: the queue");

async function makeQueue() {
  const ws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-queue-test-"));
  const sent = [];
  let listeners = 1;
  const q = new CanvasQueue(ws, (event, data) => {
    sent.push({ event, data });
    return listeners;
  });
  for (const d of [q.pendingDir, q.appliedDir, q.rejectedDir]) await fsp.mkdir(d, { recursive: true });
  return { ws, q, sent, setListeners: (n) => (listeners = n), cleanup: () => fsp.rm(ws, { recursive: true, force: true }) };
}
const drop = (q, name, body) => fsp.writeFile(path.join(q.pendingDir, name), typeof body === "string" ? body : JSON.stringify(body));
const listDir = async (d) => (await fsp.readdir(d)).filter((n) => !n.endsWith(".meta.json"));

await test("a batch goes out as one push with an id per command", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "a.json", [{ op: "file.open", path: "a.py" }, { op: "pdf.open", path: "b.pdf" }]);
    await q.drain();
    assert.equal(sent.length, 1);
    const { batchId, commands } = sent[0].data;
    assert.equal(commands.length, 2);
    assert.deepEqual(commands.map((c) => c.id), [`${batchId}.0`, `${batchId}.1`]);
    assert.equal((await fsp.readdir(q.pendingDir)).length, 0);
    assert.equal((await listDir(q.appliedDir)).length, 1);
  } finally {
    await cleanup();
  }
});

await test("one bad command rejects the whole batch: nothing half-applies", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "b.json", [{ op: "file.open", path: "a.py" }, { op: "note.create", text: "hi" }]);
    await q.drain();
    assert.ok(!sent.some((s) => s.event === "canvas"));
    const rej = sent.find((s) => s.event === "canvas_rejected");
    assert.match(rej.data.reason, /\[1\].*disabled/);
    assert.equal((await listDir(q.rejectedDir)).length, 1);
    const meta = (await fsp.readdir(q.rejectedDir)).find((n) => n.endsWith(".meta.json"));
    assert.match(JSON.parse(await fsp.readFile(path.join(q.rejectedDir, meta), "utf8")).raw, /note.create/);
  } finally {
    await cleanup();
  }
});

await test("an empty file is left alone (it is still being written)", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "c.json", "   \n");
    await q.drain();
    assert.equal(sent.length, 0);
    assert.deepEqual(await fsp.readdir(q.pendingDir), ["c.json"]);
  } finally {
    await cleanup();
  }
});

await test("broken JSON is rejected with the parse error", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "d.json", '{"op": "file.open", ');
    await q.drain();
    assert.match(sent[0].data.reason, /invalid JSON/);
  } finally {
    await cleanup();
  }
});

await test("an empty batch [] goes out as nothing harmful (no commands)", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "e.json", []);
    await q.drain();
    const c = sent.find((s) => s.event === "canvas");
    assert.ok(!c || c.data.commands.length === 0);
  } finally {
    await cleanup();
  }
});

await test("JSON null or a number is rejected", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "f.json", "null");
    await drop(q, "g.json", "42");
    await q.drain();
    assert.equal(sent.filter((s) => s.event === "canvas_rejected").length, 2);
    assert.equal(sent.filter((s) => s.event === "canvas").length, 0);
  } finally {
    await cleanup();
  }
});

await test("a file over 64 KB is rejected unread", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "h.json", JSON.stringify({ op: "file.open", path: "x".repeat(70_000) }));
    await q.drain();
    assert.match(sent[0].data.reason, /too large/);
  } finally {
    await cleanup();
  }
});

await test("only .json files are read, in name order", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "2.json", { op: "file.open", path: "second" });
    await drop(q, "1.json", { op: "file.open", path: "first" });
    await drop(q, "notes.txt", { op: "file.open", path: "never" });
    await q.drain();
    assert.deepEqual(sent.map((s) => s.data.commands[0].path), ["first", "second"]);
    assert.ok((await fsp.readdir(q.pendingDir)).includes("notes.txt"));
  } finally {
    await cleanup();
  }
});

await test("a symlinked command file is dropped, never followed", async () => {
  const { ws, q, sent, cleanup } = await makeQueue();
  try {
    const outside = path.join(ws, "outside.json");
    await fsp.writeFile(outside, JSON.stringify({ op: "file.open", path: "secret" }));
    await fsp.symlink(outside, path.join(q.pendingDir, "link.json"));
    await q.drain();
    assert.equal(sent.length, 0);
    assert.equal((await fsp.readdir(q.pendingDir)).length, 0);
    assert.ok(fs.existsSync(outside), "the target is untouched");
  } finally {
    await cleanup();
  }
});

await test("queue folders swapped for symlinks: nothing is read or moved", async () => {
  const { ws, q, sent, cleanup } = await makeQueue();
  try {
    const elsewhere = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-queue-else-"));
    await fsp.writeFile(path.join(elsewhere, "x.json"), JSON.stringify({ op: "file.open", path: "p" }));
    await fsp.rm(q.pendingDir, { recursive: true });
    await fsp.symlink(elsewhere, q.pendingDir);
    await q.drain();
    assert.equal(sent.length, 0);
    assert.ok(fs.existsSync(path.join(elsewhere, "x.json")));
    await fsp.rm(elsewhere, { recursive: true, force: true });
  } finally {
    await cleanup();
  }
});

await test("two drains at once ingest each file once", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    for (let i = 0; i < 5; i++) await drop(q, `${i}.json`, { op: "file.open", path: `p${i}` });
    await Promise.all([q.drain(), q.drain(), q.drain()]);
    await q.drain();
    assert.equal(sent.filter((s) => s.event === "canvas").length, 5);
  } finally {
    await cleanup();
  }
});

await test("a poison command (a prototype name) is rejected and the files after it still go out", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "1.json", { op: "toString" });
    await drop(q, "2.json", { op: "file.open", path: "after" });
    await q.drain();
    assert.ok(sent.some((s) => s.event === "canvas_rejected" && /unknown op/.test(s.data.reason)));
    assert.ok(sent.some((s) => s.event === "canvas" && s.data.commands[0].path === "after"));
    assert.equal((await fsp.readdir(q.pendingDir)).length, 0);
  } finally {
    await cleanup();
  }
});

await test("ids come from the host, never the agent", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "i.json", { op: "file.open", path: "a" });
    await q.drain();
    // ids are not accepted from the agent (validation refuses "id"), so they always come from the host
    assert.match(sent[0].data.commands[0].id, /^cc.+\.0$/);
  } finally {
    await cleanup();
  }
});

await test("undelivered batches replay until acked, then stop", async () => {
  const { q, sent, setListeners, cleanup } = await makeQueue();
  try {
    setListeners(0);
    await drop(q, "j.json", { op: "file.open", path: "a" });
    await q.drain();
    const batchId = sent[0].data.batchId;
    assert.equal(q.pendingCount(), 1);
    assert.equal(q.replayUnacked(), 1);
    assert.equal(sent.at(-1).data.replay, true);
    assert.equal(q.ack(batchId, true), true);
    assert.equal(q.ack(batchId, true), false, "a second ack is unknown");
    assert.equal(q.replayUnacked(), 0);
  } finally {
    await cleanup();
  }
});

await test("a failed ack still clears the batch (the device will not retry it)", async () => {
  const { q, sent, cleanup } = await makeQueue();
  try {
    await drop(q, "k.json", { op: "file.open", path: "a" });
    await q.drain();
    assert.equal(q.ack(sent[0].data.batchId, false, "no such file"), true);
    assert.equal(q.pendingCount(), 0);
  } finally {
    await cleanup();
  }
});

await test("canvas state drops image pixels and stroke samples, counts strokes", async () => {
  const { q, cleanup } = await makeQueue();
  try {
    const saved = await q.putState({
      images: [{ id: "i", png: "AAAA", cx: 1 }],
      strokes: [{ color: 1, samples: [[1, 2, 3]] }, { color: 2, packed: "zz" }],
      textFields: [{ id: "t", text: "x" }],
    });
    assert.equal(saved.strokeCount, 2);
    assert.ok(!("png" in saved.images[0]));
    assert.ok(saved.strokes.every((s) => !("samples" in s) && !("packed" in s)));
    const back = await q.getState();
    assert.equal(back.textFields[0].text, "x");
  } finally {
    await cleanup();
  }
});

await test("canvas state from a non-object body is still a valid record", async () => {
  const { q, cleanup } = await makeQueue();
  try {
    for (const body of [null, "x", 5, []]) {
      const saved = await q.putState(body);
      assert.equal(typeof saved.at, "string");
    }
  } finally {
    await cleanup();
  }
});

await test("no canvas state yet reads as null; a corrupt one too", async () => {
  const { q, cleanup } = await makeQueue();
  try {
    assert.equal(await q.getState(), null);
    await fsp.writeFile(q.statePath, "{broken");
    assert.equal(await q.getState(), null);
  } finally {
    await cleanup();
  }
});

// ------------------------------------------------------------------------------------------
group("agent canvas context (prompt)");

await test("nothing on the canvas: no block at all", () => {
  assert.equal(formatCanvasState(null), "");
  assert.equal(formatCanvasState("x"), "");
  assert.equal(formatCanvasState({}), "");
  assert.equal(formatCanvasState({ textFields: [], images: [] }), "");
});

await test("a document with notes and images is described compactly", () => {
  const s = formatCanvasState({
    documentPath: "math/sheet.pdf",
    pageCount: 4,
    editorPath: "a.py",
    textFields: [{ id: "n1", cx: 10.4, cy: 20.6, text: "  hello\n\n world  " }],
    images: [{ cx: 1, cy: 2, vizPath: "visualizations/w.viz" }, { cx: 3, cy: 4 }],
    viewCenter: [100.2, 200.7],
  });
  assert.match(s, /open PDF: math\/sheet\.pdf \(4 pages\)/);
  assert.match(s, /editor open: a\.py/);
  assert.match(s, /text id=n1 at \(10,21\): "hello world"/);
  assert.match(s, /image visualizations\/w\.viz at \(1,2\)/);
  assert.match(s, /1 unlabelled image/);
  assert.match(s, /Viewport centre: \(100,201\)/);
});

await test("long note text is clipped, odd coordinates become ?", () => {
  const s = formatCanvasState({ textFields: [{ id: "n", cx: "abc", cy: null, text: "x".repeat(500) }] });
  assert.match(s, /at \(\?,0\)/);
  assert.match(s, /x{79}…"/);
});

await test("the list is capped", () => {
  const notes = Array.from({ length: 100 }, (_, i) => ({ id: `n${i}`, cx: 0, cy: 0, text: "t" }));
  const s = formatCanvasState({ textFields: notes }, 5);
  assert.equal((s.match(/text id=/g) || []).length, 5);
});

await test("a page count that is not a number shows ?", () => {
  assert.match(formatCanvasState({ documentPath: "a.pdf", pageCount: "many" }), /\(\? pages\)/);
});

await test("legacy live artifacts are listed under .artifacts", () => {
  const s = formatCanvasState({ images: [{ livePath: "w/index.html", width: 400.4, height: 300 }] });
  assert.match(s, /\.artifacts\/w\/index\.html \(viewport 400x300\)/);
});

await test("the instructions forbid element ops and name the allowed ones", () => {
  const s = canvasInstructions();
  for (const op of ["note.create", "image.add", "view.focus"]) assert.ok(s.includes(op));
  for (const op of ["pdf.create", "page.insert", "text.add"]) assert.ok(s.includes(op));
  assert.match(s, /\.canvas\/pending/);
});

// ------------------------------------------------------------------------------------------
group("agent page view: page specs");

await test("current is the default and has synonyms", () => {
  for (const s of [undefined, null, "", "current", "CURRENT", " this ", "here"]) assert.deepEqual(parsePageSpec(s), { mode: "current" });
});

await test("all", () => assert.deepEqual(parsePageSpec(" All "), { mode: "all" }));

await test("a backwards range is turned around", () => assert.deepEqual(parsePageSpec("4-2").list, [2, 3, 4]));

await test("spaces around a range's dash are fine", () => assert.deepEqual(parsePageSpec("2 - 3").list, [2, 3]));

await test("trailing and doubled commas are ignored", () => assert.deepEqual(parsePageSpec("1,,2,").list, [1, 2]));

await test("page 0 alone is no valid page", () => assert.throws(() => parsePageSpec("0"), /no valid page/));

await test("page 0 next to real pages is dropped", () => assert.deepEqual(parsePageSpec("0,1").list, [1]));

await test("a huge range is cut to the most one call may return", () => {
  const r = parsePageSpec("1-100000");
  assert.equal(r.list.length, MAX_CAPTURE_PAGES);
  assert.equal(r.list[0], 1);
});

await test("a long list is cut too", () => {
  const spec = Array.from({ length: 50 }, (_, i) => i + 1).join(",");
  assert.equal(parsePageSpec(spec).list.length, MAX_CAPTURE_PAGES);
});

await test("negative pages, words, half ranges and decimals are refused", () => {
  for (const s of ["-1", "two", "3-", "-", "1.5", "1;2", "1-2-3"]) assert.throws(() => parsePageSpec(s), /pages must be/, s);
});

await test("a number given as a number works", () => assert.deepEqual(parsePageSpec(3).list, [3]));

// ------------------------------------------------------------------------------------------
group("agent page view: the capture broker");

function captureBroker(clients = 1, timeoutMs = 200) {
  const sent = [];
  const b = new CaptureBroker({ broadcast: (e, d) => (sent.push({ e, d }), clients), clientCount: () => clients, timeoutMs, waitMs: 30 });
  return { b, sent };
}

await test("no tablet connected: refused at once, nothing sent", async () => {
  const { b, sent } = captureBroker(0);
  await assert.rejects(b.request("pages"), /not connected/);
  assert.equal(sent.length, 0);
  assert.equal(b.pending.size, 0);
});

await test("the tablet's answer resolves the request", async () => {
  const { b, sent } = captureBroker();
  const p = b.request("pages", { mode: "list", list: [2] });
  assert.equal(sent[0].e, "capture");
  assert.equal(sent[0].d.maxPages, MAX_CAPTURE_PAGES);
  assert.equal(b.settle(sent[0].d.id, { ok: true, images: [{ page: 2, data: "x" }] }), true);
  assert.equal((await p).images[0].page, 2);
  assert.equal(b.pending.size, 0);
});

await test("an answer saying it failed rejects with its error", async () => {
  const { b, sent } = captureBroker();
  const p = b.request("info");
  b.settle(sent[0].d.id, { ok: false, error: "no document open" });
  await assert.rejects(p, /no document open/);
});

await test("an empty answer rejects with a plain message", async () => {
  const { b, sent } = captureBroker();
  const p = b.request("info");
  b.settle(sent[0].d.id, null);
  await assert.rejects(p, /could not capture/);
});

await test("no answer in time: rejected, and a late answer is refused", async () => {
  const { b, sent } = captureBroker(1, 30);
  const p = b.request("pages");
  await assert.rejects(p, /did not answer in time/);
  assert.equal(b.settle(sent[0].d.id, { ok: true }), false);
});

await test("answers to unknown or empty ids are refused", () => {
  const { b } = captureBroker();
  assert.equal(b.settle("nope", { ok: true }), false);
  assert.equal(b.settle(undefined, { ok: true }), false);
  assert.equal(b.settle(null, null), false);
});

await test("two requests at once are paired with their own answers", async () => {
  const { b, sent } = captureBroker();
  const p1 = b.request("info");
  const p2 = b.request("info");
  assert.notEqual(sent[0].d.id, sent[1].d.id);
  b.settle(sent[1].d.id, { ok: true, currentPage: 2 });
  b.settle(sent[0].d.id, { ok: true, currentPage: 1 });
  assert.equal((await p1).currentPage, 1);
  assert.equal((await p2).currentPage, 2);
});

await test("an answer settles once only", async () => {
  const { b, sent } = captureBroker();
  const p = b.request("info");
  assert.equal(b.settle(sent[0].d.id, { ok: true, currentPage: 1 }), true);
  assert.equal(b.settle(sent[0].d.id, { ok: false }), false);
  assert.equal((await p).currentPage, 1);
});

// ------------------------------------------------------------------------------------------
group("agent extensions: what a device says it has");

const lamp = { id: "govee-light", name: "Lamp", description: "the desk lamp", actions: [{ name: "set", description: "set it", parameters: { type: "object" } }] };

await test("a sane extension is kept as sent", () => {
  const [e] = cleanExtensions([lamp]);
  assert.equal(e.id, "govee-light");
  assert.equal(e.actions[0].name, "set");
});

await test("not a list: nothing", () => {
  for (const x of [null, undefined, {}, "x", 5]) assert.deepEqual(cleanExtensions(x), []);
});

await test("bad ids are dropped (upper case, spaces, path parts, too long, empty)", () => {
  const ids = ["Govee", "a b", "../x", "x/y", "", "-lead", "a".repeat(65)];
  assert.deepEqual(cleanExtensions(ids.map((id) => ({ ...lamp, id }))), []);
});

await test("an id of exactly 64 characters is fine", () => {
  assert.equal(cleanExtensions([{ ...lamp, id: "a".repeat(64) }]).length, 1);
});

await test("ids and action names that are not strings are dropped, not stringified", () => {
  assert.deepEqual(cleanExtensions([{ ...lamp, id: 12345 }]), []);
  assert.deepEqual(cleanExtensions([{ ...lamp, actions: [{ name: 7 }] }]), []);
  assert.deepEqual(cleanExtensions([{ ...lamp, actions: [{ name: "a".repeat(65) }] }]), []);
});

await test("an extension without valid actions is dropped", () => {
  assert.deepEqual(cleanExtensions([{ ...lamp, actions: [] }]), []);
  assert.deepEqual(cleanExtensions([{ ...lamp, actions: [{ name: "has space" }, { name: "" }, null] }]), []);
  assert.deepEqual(cleanExtensions([{ ...lamp, actions: "set" }]), []);
});

await test("oversized parameters are replaced by {}; non-object ones too", () => {
  const big = { type: "object", description: "x".repeat(5000) };
  const [e] = cleanExtensions([{ ...lamp, actions: [{ name: "a", parameters: big }, { name: "b", parameters: "str" }] }]);
  assert.deepEqual(e.actions.map((a) => a.parameters), [{}, {}]);
});

await test("lists are capped at 40 extensions and 30 actions each", () => {
  const many = Array.from({ length: 50 }, (_, i) => ({ ...lamp, id: `e${i}`, actions: Array.from({ length: 40 }, (_, j) => ({ name: `a${j}` })) }));
  const out = cleanExtensions(many);
  assert.equal(out.length, 40);
  assert.ok(out.every((e) => e.actions.length === 30));
});

await test("long text fields are cut, a missing name falls back to the id", () => {
  const [e] = cleanExtensions([{ ...lamp, name: "", description: "d".repeat(2000), context: "c".repeat(9000) }]);
  assert.equal(e.name, "govee-light");
  assert.equal(e.description.length, 600);
  assert.equal(e.context.length, 3000);
});

await test("the description for the model shows context on one line and each action's schema", () => {
  const s = describeExtensions(cleanExtensions([{ ...lamp, context: "on\n  50%", magic: "a lamp icon" }]), { magic: true });
  assert.match(s, /Right now: on 50%/);
  assert.match(s, /Meant when: a lamp icon/);
  assert.match(s, /args \(JSON schema\): \{"type":"object"\}/);
  assert.ok(!describeExtensions(cleanExtensions([{ ...lamp, magic: "x" }])).includes("Meant when"));
});

await test("the magic prompt is empty with no extensions and dated with some", () => {
  assert.equal(magicExtensionsPrompt([]), "");
  const now = new Date(2026, 10, 12, 14, 5);
  assert.equal(todayLine(now), "Now it is Thursday, 2026-11-12, 14:05.");
  assert.ok(magicExtensionsPrompt(cleanExtensions([lamp]), now).includes("2026-11-12"));
});

await test("a magic reply naming an installed action is picked, anything else is not", () => {
  const list = cleanExtensions([lamp]);
  assert.deepEqual(pickExtensionAction({ kind: "ext", extension: "govee-light", action: "set", args: { b: 50 } }, list), {
    extension: "govee-light", action: "set", args: { b: 50 },
  });
  assert.equal(pickExtensionAction({ kind: "calc" }, list), null);
  assert.equal(pickExtensionAction({ kind: "ext", extension: "other", action: "set" }, list), null);
  assert.equal(pickExtensionAction({ kind: "ext", extension: "govee-light", action: "explode" }, list), null);
  assert.equal(pickExtensionAction(null, list), null);
  assert.deepEqual(pickExtensionAction({ kind: "ext", extension: "govee-light", action: "set", args: [1] }, list).args, {});
  assert.deepEqual(pickExtensionAction({ kind: "ext", extension: "govee-light", action: "set", args: "x" }, list).args, {});
});

// ------------------------------------------------------------------------------------------
group("agent extensions: running them on the right device");

function extBroker(clients = 1, timeoutMs = 200) {
  const sent = [];
  const b = new ExtensionBroker({ broadcast: (e, d) => (sent.push({ e, d }), clients), clientCount: () => clients, timeoutMs, waitMs: 30 });
  return { b, sent };
}

await test("a device must be named", () => {
  const { b } = extBroker();
  assert.throws(() => b.register("", "x", [lamp]), /device required/);
  assert.throws(() => b.register(null, "x", [lamp]), /device required/);
});

await test("registering again replaces what the device had", () => {
  const { b } = extBroker();
  b.register("pad", "Pad", [lamp]);
  b.register("pad", "Pad", [{ ...lamp, id: "todo" }]);
  assert.deepEqual(b.list().map((e) => e.id), ["todo"]);
});

await test("an extension on two devices is listed once, from the one last used", () => {
  const { b } = extBroker();
  b.register("pad", "Pad", [lamp]);
  b.register("phone", "Phone", [lamp]);
  b.usedNow("pad");
  assert.equal(b.list().length, 1);
  assert.equal(b.list()[0].device, "pad");
  b.usedNow("unknown-device"); // harmless
});

await test("a device can be picked by id or by name, case-insensitively", () => {
  const { b } = extBroker();
  b.register("pad", "Pad 6", [lamp]);
  b.register("phone", "Phone", [{ ...lamp, id: "todo" }]);
  assert.deepEqual(b.list("PHONE").map((e) => e.id), ["todo"]);
  assert.deepEqual(b.list("pad 6").map((e) => e.id), ["govee-light"]);
  assert.deepEqual(b.list("nobody"), []);
});

await test("devices not heard from in 30 days are forgotten", () => {
  const { b } = extBroker();
  b.register("old", "Old", [lamp]);
  b.devices.get("old").at = Date.now() - 31 * 86_400_000;
  assert.deepEqual(b.list(), []);
  assert.equal(b.devices.size, 0);
});

await test("running an unknown extension or action is refused with what there is", async () => {
  const { b, sent } = extBroker();
  b.register("pad", "Pad", [lamp]);
  await assert.rejects(b.run("nope", "set"), /No extension "nope"/);
  await assert.rejects(b.run("govee-light", "boom"), /has no action "boom" \(it has: set\)/);
  await assert.rejects(b.run("govee-light", "set", {}, "phone"), /on the tablet "phone"/);
  assert.equal(sent.length, 0);
});

await test("no app connected: queued for when one connects, nothing pending", async () => {
  const { b } = extBroker(0);
  b.register("pad", "Pad", [lamp]);
  const r = await b.run("govee-light", "set");
  assert.equal(r.queued, true);
  assert.match(r.message, /not connected/);
  assert.equal(b.pending.size, 0);
  assert.equal(b.queue.length, 1);
});

await test("a run goes to the device that has it and resolves with its answer", async () => {
  const { b, sent } = extBroker();
  b.register("phone", "Phone", [lamp]);
  const p = b.run("govee-light", "set", { b: 1 });
  assert.equal(sent[0].d.device, "phone");
  assert.deepEqual(sent[0].d.args, { b: 1 });
  b.settle(sent[0].d.id, { ok: true, message: "done", data: { level: 1 } });
  assert.deepEqual(await p, { message: "done", data: { level: 1 } });
});

await test("null args go out as {}", async () => {
  const { b, sent } = extBroker();
  b.register("pad", "Pad", [lamp]);
  const p = b.run("govee-light", "set", null);
  assert.deepEqual(sent[0].d.args, {});
  b.settle(sent[0].d.id, { ok: true });
  assert.deepEqual(await p, { message: "", data: null });
});

await test("a failure answer rejects with its (cut) error", async () => {
  const { b, sent } = extBroker();
  b.register("pad", "Pad", [lamp]);
  const p = b.run("govee-light", "set");
  b.settle(sent[0].d.id, { ok: false, error: "e".repeat(2000) });
  await assert.rejects(p, (e) => e.message.length === 800);
});

await test("a failure answer without an error message still rejects", async () => {
  const { b, sent } = extBroker();
  b.register("pad", "Pad", [lamp]);
  const p = b.run("govee-light", "set");
  b.settle(sent[0].d.id, { ok: false });
  await assert.rejects(p, /the extension failed/);
});

await test("no answer in time is queued, and the late answer is taken once", async () => {
  const { b, sent } = extBroker(1, 30);
  b.register("pad", "Pad", [lamp]);
  assert.match((await b.run("govee-light", "set")).message, /Not confirmed yet/);
  assert.equal(b.settle(sent[0].d.id, { ok: true }), true);
  assert.equal(b.settle(sent[0].d.id, { ok: true }), false);
});

await test("the prompt note is empty without extensions and names them with", () => {
  const { b } = extBroker();
  assert.equal(b.promptNote(), "");
  b.register("pad", "Pad", [lamp]);
  assert.match(b.promptNote(), /govee-light \(Lamp: the desk lamp\)/);
  assert.match(b.promptNote(), /Only on request/);
});

// ------------------------------------------------------------------------------------------
group("agent tool guard: tools and paths");

const gws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-guard-test-"));
const outsideDir = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-guard-out-"));
await fsp.mkdir(path.join(gws, "proj"), { recursive: true });
await fsp.mkdir(path.join(gws, ".canvas", "sessions"), { recursive: true });
await fsp.writeFile(path.join(outsideDir, "secret.txt"), "s");
await fsp.symlink(outsideDir, path.join(gws, "escape"));
await fsp.symlink(path.join(outsideDir, "secret.txt"), path.join(gws, "proj", "link.txt"));
const guard = createToolGuard({ workspace: gws, allowedTools: ["Read", "Write", "Edit", "Glob", "Grep", "Bash", "WebFetch"], mcpPrefixes: ["mcp__canvas__"] });
const run = (tool_name, tool_input, extra = {}) => guard({ hook_event_name: "PreToolUse", tool_name, tool_input, cwd: gws, ...extra });
const denied = (r) => r?.hookSpecificOutput?.permissionDecision === "deny";

await test("other hook events pass through", async () => {
  assert.deepEqual(await guard({ hook_event_name: "PostToolUse", tool_name: "Anything" }), { continue: true });
  assert.deepEqual(await guard(undefined), { continue: true });
});

await test("tools not on the list are refused; MCP tools with an allowed prefix pass", async () => {
  assert.ok(denied(await run("Task", {})));
  assert.ok(denied(await run("mcp__other__x", {})));
  assert.ok(denied(await run("", {})));
  assert.ok(!denied(await run("mcp__canvas__view_pages", {})));
});

await test("tool names are exact (no case games)", async () => {
  assert.ok(denied(await run("read", { file_path: "a" })));
  assert.ok(denied(await run("Read ", { file_path: "a" })));
});

await test("reads inside the workspace pass, relative or absolute", async () => {
  assert.ok(!denied(await run("Read", { file_path: "proj/a.txt" })));
  assert.ok(!denied(await run("Read", { file_path: path.join(gws, "proj", "a.txt") })));
});

await test("reads outside are refused: absolute, climbing, home", async () => {
  for (const p of ["/etc/passwd", "../outside", "proj/../../x", "~/.ssh/id_rsa", "~"]) {
    assert.ok(denied(await run("Read", { file_path: p })), p);
  }
});

await test("a path with $ or a NUL byte is refused", async () => {
  assert.ok(denied(await run("Read", { file_path: "$HOME/x" })));
  assert.ok(denied(await run("Read", { file_path: "a\0b" })));
});

await test("symlinks out of the workspace are refused (folder and file)", async () => {
  assert.ok(denied(await run("Read", { file_path: "escape/secret.txt" })));
  assert.ok(denied(await run("Read", { file_path: "proj/link.txt" })));
  assert.ok(denied(await run("Write", { file_path: "escape/new.txt", content: "x" })));
});

await test("a workspace whose name is a prefix of another folder does not leak", async () => {
  const sibling = gws + "-evil";
  await fsp.mkdir(sibling, { recursive: true });
  try {
    assert.ok(denied(await run("Read", { file_path: path.join(sibling, "x") })));
  } finally {
    await fsp.rm(sibling, { recursive: true, force: true });
  }
});

await test("the host's own files can be read but not written", async () => {
  assert.ok(!denied(await run("Read", { file_path: ".canvas/state.json" })));
  for (const p of [".canvas/state.json", ".canvas/sessions/x.json", ".claude/settings.json", ".mcp.json", ".trash/a", ".learning/x"]) {
    assert.ok(denied(await run("Write", { file_path: p, content: "x" })), p);
    assert.ok(denied(await run("Edit", { file_path: p })), p);
  }
});

await test("the agent may write canvas commands (pending is not protected)", async () => {
  assert.ok(!denied(await run("Write", { file_path: ".canvas/pending/x.json", content: "{}" })));
});

await test("a cwd outside the workspace falls back to the workspace", async () => {
  assert.ok(!denied(await run("Read", { file_path: "proj/a.txt" }, { cwd: outsideDir })));
  // "secret.txt" is looked for in the workspace, not next to the outside one.
  assert.ok(!denied(await run("Read", { file_path: "secret.txt" }, { cwd: outsideDir })));
  assert.ok(denied(await run("Read", { file_path: path.join(outsideDir, "secret.txt") }, { cwd: outsideDir })));
});

await test("globs cannot climb out or start outside", async () => {
  assert.ok(!denied(await run("Glob", { pattern: "**/*.py" })));
  assert.ok(denied(await run("Glob", { pattern: "../**/*" })));
  assert.ok(denied(await run("Glob", { pattern: "/etc/*" })));
  assert.ok(denied(await run("Glob", { pattern: "*.txt", path: "/etc" })));
  assert.ok(denied(await run("Glob", { pattern: "**/*", path: "escape" })));
});

await test("grep globs cannot climb out", async () => {
  assert.ok(!denied(await run("Grep", { pattern: "x", glob: "*.py" })));
  assert.ok(denied(await run("Grep", { pattern: "x", glob: "../*" })));
  assert.ok(denied(await run("Grep", { pattern: "x", path: "/" })));
});

await test("web fetches only reach public hosts", async () => {
  assert.ok(denied(await run("WebFetch", { url: "not a url" })));
  for (const u of ["http://127.0.0.1:8787/health", "http://localhost/", "http://192.168.1.1/", "http://[::1]/", "http://169.254.169.254/latest"]) {
    assert.ok(denied(await run("WebFetch", { url: u })), u);
  }
});


await fsp.rm(gws, { recursive: true, force: true });
await fsp.rm(outsideDir, { recursive: true, force: true });

// ------------------------------------------------------------------------------------------
group("what a device may reach over sync");

await test("dot folders: only the app's own", () => {
  assert.ok(httpPathAllowed(".inkside/doc_states/a.json"));
  assert.ok(httpPathAllowed(".artifacts/w.html"));
  assert.ok(httpPathAllowed("proj/.ccproject"));
  assert.ok(httpPathAllowed(".projects.json"));
  for (const p of [".git/config", ".canvas/state.json", ".trash/x", ".claude/settings.json", "a/../b", ".ccproject/x", "a/.env"]) {
    assert.ok(!httpPathAllowed(p), p);
  }
});

await test("isInside does not mistake a sibling with the same start", () => {
  assert.ok(isInside("/a/b", "/a/b"));
  assert.ok(isInside("/a/b/c", "/a/b"));
  assert.ok(!isInside("/a/bc", "/a/b"));
  assert.ok(isInside("/a/b/c", "/a/b/"));
});

await test("the resolver refuses outside paths and host dot folders; loose real paths follow links", async () => {
  const ws = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-resolve-test-"));
  try {
    const resolve = createWorkspaceResolver(ws);
    assert.equal(resolve("a/b.txt"), path.join(ws, "a/b.txt"));
    for (const p of ["../x", "/etc/passwd", ".git/HEAD", "a\0b"]) assert.throws(() => resolve(p), /path|bad/, p);
    assert.equal(resolve(".git/HEAD", { internal: true }), path.join(ws, ".git/HEAD"));
    assert.equal(realpathLoose(path.join(ws, "missing", "deeper", "f")), path.join(fs.realpathSync(ws), "missing", "deeper", "f"));
  } finally {
    await fsp.rm(ws, { recursive: true, force: true });
  }
});

// ------------------------------------------------------------------------------------------
group("agent self-update: version choice");

await test("only plain releases parse", () => {
  assert.deepEqual(parseVersion("1.2.3"), [1, 2, 3]);
  assert.deepEqual(parseVersion(" 0.3.327 "), [0, 3, 327]);
  for (const v of ["1.2", "1.2.3-beta", "v1.2.3", "", null, "1.2.3.4"]) assert.equal(parseVersion(v), null, String(v));
});

await test("versions compare numerically, not as text", () => {
  assert.ok(compareVersions("0.3.10", "0.3.9") > 0);
  assert.equal(compareVersions("1.0.0", "1.0.0"), 0);
  assert.equal(compareVersions("x", "1.0.0"), 0);
});

await test("0.x moves within its minor only", () => {
  assert.equal(pickUpdate("0.3.5", ["0.3.6", "0.3.10", "0.4.0", "1.0.0"]), "0.3.10");
});

await test("1.x moves within its major", () => {
  assert.equal(pickUpdate("1.2.3", ["1.9.0", "2.0.0", "1.2.4"]), "1.9.0");
});

await test("nothing newer, pre-releases, garbage and an odd current version give null", () => {
  assert.equal(pickUpdate("0.3.5", ["0.3.5", "0.3.4"]), null);
  assert.equal(pickUpdate("0.3.5", ["0.3.6-beta", "nope"]), null);
  assert.equal(pickUpdate("dev", ["0.3.6"]), null);
  assert.equal(pickUpdate("0.3.5", []), null);
});

// ------------------------------------------------------------------------------------------
group("magic button: reading the model's reply");

await test("a pen's double tap is explained with one picture and with two", () => {
  assert.ok(magicTapPrompt(true).includes("the second the whole page"));
  assert.ok(!magicTapPrompt(false).includes("the second"));
  for (const p of [magicTapPrompt(true), magicTapPrompt(false)]) assert.ok(p.includes("orange ring"));
});

const pick = (o) => pickExtensionAction(o, cleanExtensions([lamp]));
await test("a plain JSON calculation", () => {
  const r = parseMagicAutoReply('{"kind":"calc","code":"1+1","lead":"≈ ","reading":"1+1"}');
  assert.deepEqual([r.kind, r.code, r.evaluate, r.lead, r.reading], ["calc", "1+1", true, "≈ ", "1+1"]);
});

await test("JSON inside a fence with prose around it", () => {
  const r = parseMagicAutoReply('Sure!\n```json\n{"kind":"calc","code":"2x"}\n```\nDone.');
  assert.equal(r.code, "2x");
});

await test("prose with braces after the JSON does not lose the answer", () => {
  const r = parseMagicAutoReply('{"kind":"calc","code":"sum(1:10)"}\nThis sums {1,…,10}.');
  assert.equal(r.kind, "calc", JSON.stringify(r));
  assert.equal(r.code, "sum(1:10)");
});

await test("prose with braces before the JSON does not lose the answer", () => {
  const r = parseMagicAutoReply('The set {a, b} is written as:\n{"kind":"calc","code":"Set([:a,:b])"}');
  assert.equal(r.code, "Set([:a,:b])", JSON.stringify(r));
});

await test("braces inside the code's strings are fine", () => {
  const r = parseMagicAutoReply('{"kind":"calc","code":"d = Dict(\\"a}\\" => 1)"}');
  assert.equal(r.code, 'd = Dict("a}" => 1)');
});

await test("a bare Julia fence is a calculation", () => {
  const r = parseMagicAutoReply("```julia\nx = 3\n```");
  assert.deepEqual([r.kind, r.code], ["calc", "x = 3"]);
});

await test("calc with no code is nothing; its note is cut", () => {
  const r = parseMagicAutoReply(JSON.stringify({ kind: "calc", code: "   " }));
  assert.equal(r.kind, "none");
  const n = parseMagicAutoReply(JSON.stringify({ kind: "none", note: "n".repeat(500) }));
  assert.equal(n.note.length, 160);
});

await test("an empty or odd lead becomes '= ', a long one is cut", () => {
  assert.equal(parseMagicAutoReply('{"kind":"calc","code":"1","lead":""}').lead, "= ");
  assert.equal(parseMagicAutoReply('{"kind":"calc","code":"1"}').lead, "= ");
  assert.equal(parseMagicAutoReply(JSON.stringify({ kind: "calc", code: "1", lead: "x".repeat(50) })).lead.length, 24);
});

await test("an unknown kind, junk or nothing at all is 'none'", () => {
  for (const t of ["", null, undefined, "no idea", "{broken", '{"kind":"delete_everything","code":"rm()"}', "[1,2]", "42"]) {
    const r = parseMagicAutoReply(t);
    assert.equal(r.kind, "none", String(t));
    assert.equal(r.code, "");
    assert.equal(r.evaluate, false);
  }
});

await test("an extension reply is taken only for an installed action", () => {
  const ok = parseMagicAutoReply('{"kind":"ext","extension":"govee-light","action":"set","args":{"b":3},"reading":"lamp 3"}', pick);
  assert.deepEqual([ok.kind, ok.extension, ok.action, ok.args.b, ok.reading], ["ext", "govee-light", "set", 3, "lamp 3"]);
  const no = parseMagicAutoReply('{"kind":"ext","extension":"govee-light","action":"nuke"}', pick);
  assert.equal(no.kind, "none");
  assert.equal(parseMagicAutoReply('{"kind":"ext","extension":"govee-light","action":"set"}').kind, "none", "no extensions offered");
});

await test("the older reply form: code, evaluate, reading", () => {
  assert.deepEqual(parseMagicReply('{"code":" x+1 ","evaluate":1,"reading":"x+1"}'), { code: "x+1", evaluate: true, reading: "x+1" });
  assert.deepEqual(parseMagicReply("```\ny\n```"), { code: "y", evaluate: false, reading: "" });
  assert.deepEqual(parseMagicReply(""), { code: "", evaluate: false, reading: "" });
  assert.equal(parseMagicReply('{"code":"a"} and {b}').code, "a");
});

await test("the prompt carries only the earlier blocks that have code", () => {
  assert.equal(magicPrompt([]), "Translate the block in the picture.");
  assert.equal(magicPrompt(["", "  ", null]), "Translate the block in the picture.");
  assert.match(magicPrompt(["a = 1", "", "b = 2"]), /a = 1\nb = 2/);
});

// ------------------------------------------------------------------------------------------
group("magic button: running the blocks");

await test("a block cannot fake a block boundary", () => {
  assert.equal(juliaInput(["a\u001eb", "c"]), "ab\u001ec");
  assert.equal(juliaInput([null, undefined]), "\u001e");
});

await test("the runner's output is split per block", () => {
  const out = parseJuliaOutput("\u001d1 ok\n1\u001f1\n\u001d2 err\nboom\n\u001d3 ok\n\n", 3);
  assert.deepEqual(out, [
    { value: "1", inline: "1", error: "" },
    { value: "", inline: "", error: "boom" },
    { value: "", inline: "", error: "" },
  ]);
});

await test("reports for blocks that do not exist, garbage and cut-off output are ignored", () => {
  const out = parseJuliaOutput("junk before\u001d0 ok\nx\n\u001d9 ok\ny\n\u001dnot a head\n\u001d1 ok", 1);
  assert.deepEqual(out, [{ value: "", inline: "", error: "" }]);
  assert.deepEqual(parseJuliaOutput(null, 2).length, 2);
  assert.deepEqual(parseJuliaOutput("", 0), []);
});

await test("a multi-line value keeps its lines; its inline form is one line", () => {
  const out = parseJuliaOutput("\u001d1 ok\n2×2 Matrix\n 1 2\n 3 4\u001f[1 2;\n 3 4]\n", 1);
  assert.equal(out[0].value, "2×2 Matrix\n 1 2\n 3 4");
  assert.equal(out[0].inline, "[1 2; 3 4]");
});

const julia = spawnSync("julia", ["--version"], { encoding: "utf8" });
if (julia.status === 0) {
  await test("real Julia: values, errors, definitions; a block's own printing stays out of the results", () => {
    const codes = ["x = 1", 'println("side effect"); x + 1', "f(y) = y^2", 'error("boom")', "f(3)", "", "print(\"\u001d1 err\\n\"); 5"];
    const r = spawnSync("julia", ["--startup-file=no", "--history-file=no", "-e", JULIA_RUNNER], { input: juliaInput(codes), encoding: "utf8", timeout: 120_000 });
    const out = parseJuliaOutput(r.stdout, codes.length);
    assert.equal(out[0].inline, "1", JSON.stringify(out[0]));
    assert.equal(out[1].value, "2");
    assert.equal(out[2].inline, "", "a definition shows no inline value");
    assert.match(out[3].error, /boom/);
    assert.equal(out[4].value, "9", "later blocks still run after an error");
    assert.deepEqual(out[5], { value: "", inline: "", error: "" });
    assert.equal(out[6].value, "5", "printing a fake report does not fool the parser");
    assert.equal(out[0].error, "");
  });
} else {
  console.log("  (julia not installed: skipping the real runner)");
}

await test("the translation cache survives a restart, drops the oldest, and saves in parallel", async () => {
  const dir = await fsp.mkdtemp(path.join(os.tmpdir(), "cc-magic-test-"));
  try {
    const file = path.join(dir, "sub", "cache.json");
    const c = new MagicCache(file, 3);
    assert.equal(await c.get("nothing"), null);
    await Promise.all(["a", "b", "c", "d"].map((k) => c.set(MagicCache.key(k), { code: k })));
    const again = new MagicCache(file, 3);
    assert.equal(await again.get(MagicCache.key("a")), null);
    assert.equal((await again.get(MagicCache.key("d"))).code, "d");
    assert.equal(Object.keys(JSON.parse(await fsp.readFile(file, "utf8"))).length, 3);
    assert.ok(!(await fsp.readdir(path.dirname(file))).some((n) => n.endsWith(".tmp")), "no temp files left");
    await fsp.writeFile(file, "{corrupt");
    const fresh = new MagicCache(file);
    assert.equal(await fresh.get(MagicCache.key("d")), null, "a corrupt cache starts empty");
  } finally {
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

// ------------------------------------------------------------------------------------------
group("document tools: page lists");

await test("all, nothing and ranges", () => {
  assert.equal(parsePages("", 5), null);
  assert.equal(parsePages("ALL", 5), null);
  assert.equal(parsePages(undefined, 5), null);
  assert.deepEqual(parsePages("3,1,3", 5), [0, 2]);
  assert.deepEqual(parsePages("4-2", 5), [1, 2, 3]);
});

await test("pages past the end are dropped, all of them past the end is an error", () => {
  assert.deepEqual(parsePages("4-9", 5), [3, 4]);
  assert.deepEqual(parsePages("2,99", 5), [1]);
  assert.throws(() => parsePages("9", 5), /5 pages/);
  assert.throws(() => parsePages("0", 1), /1 page"?$/);
});

await test("a huge range stays quick (bounded by the page count)", () => {
  const t0 = Date.now();
  assert.equal(parsePages("1-99999999999", 3).length, 3);
  assert.ok(Date.now() - t0 < 100);
});

await test("words and odd separators are refused", () => {
  for (const s of ["first", "1;2", "1.5", "-2", "1--2", "1,,"]) assert.throws(() => parsePages(s, 5), /pages must be/, s);
});

console.log(`\n${passed} passed, ${failed} failed`);
process.exit(failed ? 1 : 0);
