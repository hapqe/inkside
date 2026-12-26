#!/usr/bin/env node
/**
 * What the host does when things go wrong or pile up: unreadable folders, killed workers, writes
 * that race, devices that stop reading, floods, cut uploads, kill -9 in the middle.
 *
 *   node scripts/test_reliability.mjs                 # ~20 s, offline, throwaway workspace
 *   HOST_SRC=/other/checkout/host/src node scripts/…  # the live part against another version
 *   SEED=7 node scripts/…                             # the random parts, repeatable
 */
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import fsp from "node:fs/promises";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import zlib from "node:zlib";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SRC = process.env.HOST_SRC || path.join(HERE, "..", "src");
const SEED = Number(process.env.SEED || 1);
const alive = setInterval(() => {}, 1000);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let passed = 0, failed = 0;
async function test(name, fn) {
  const t0 = Date.now();
  try {
    const note = await fn();
    passed++;
    console.log(`  ok   ${name}${note ? `  (${note})` : ""}`);
  } catch (e) {
    failed++;
    console.log(`  FAIL ${name} [${Date.now() - t0} ms]\n       ${String(e?.stack || e).split("\n").slice(0, 4).join("\n       ")}`);
  }
}
let seed = SEED;
const rnd = () => ((seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff);
const pick = (a) => a[Math.floor(rnd() * a.length)];
const tmp = (n) => fsp.mkdtemp(path.join(os.tmpdir(), `inkside-rel-${n}-`));
const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
const until = async (what, ms, fn) => {
  const end = Date.now() + ms;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}`);
    await sleep(30);
  }
};

// ---- units ----------------------------------------------------------------------------------
if (!process.env.HOST_SRC) {
  const { SyncManifest, walkWorkspace, manifestDelta } = await import("../src/syncManifest.mjs");
  const { LatestWriter, CappedLog, NewestTextWriter, deltaGap, listenPatiently } = await import("../src/reliable.mjs");
  const { PdfIndex } = await import("../src/pdfIndex.mjs");
  const opts = { maxBytes: 64e6, projectMarker: ".ccproject" };

  console.log("\nthe sync list");
  const ws = await tmp("list");
  for (const f of ["a/1.md", "a/b/2.md", "c/3.md", ".inkside/chats/x.json", ".secret/no", "node_modules/m/no.js", "t.tmp", ".projects.json"]) {
    await fsp.mkdir(path.dirname(path.join(ws, f)), { recursive: true });
    await fsp.writeFile(path.join(ws, f), f);
  }
  const failing = (code, on, op = "readdir") => ({ ...fsp, [op]: (p, o) => p.endsWith(on) ? Promise.reject(Object.assign(new Error(code), { code })) : fsp[op](p, o) });

  await test("lists what is mirrored and nothing else, sorted", async () => {
    assert.deepEqual((await walkWorkspace(ws, opts)).map((f) => f.path), [".inkside/chats/x.json", ".projects.json", "a/1.md", "a/b/2.md", "c/3.md"]);
  });
  for (const code of ["EMFILE", "EACCES", "EIO", "EPERM"]) {
    await test(`${code} on a folder fails the list (a short one deletes files on the devices)`, () =>
      assert.rejects(walkWorkspace(ws, { ...opts, fsp: failing(code, "/b") }), (e) => e.status === 503 && /a\/b/.test(e.message)));
  }
  await test("EIO on a file fails the list too", () => assert.rejects(walkWorkspace(ws, { ...opts, fsp: failing("EIO", "2.md", "stat") }), /2\.md/));
  await test("a file or folder deleted during the walk is just not in it", async () => {
    assert.equal((await walkWorkspace(ws, { ...opts, fsp: failing("ENOENT", "2.md", "stat") })).length, 4);
    assert.equal((await walkWorkspace(ws, { ...opts, fsp: failing("ENOENT", "/b") })).length, 4);
  });
  await test("a workspace that is not there is an error, never an empty list", () => assert.rejects(walkWorkspace(ws + "-gone", opts), /the workspace/));

  await test("the changes since a device's list always rebuild the whole one (300 random rounds)", () => {
    let files = Array.from({ length: 60 }, (_, i) => ({ path: `f${i}`, size: i, mtimeMs: 1 }));
    for (let r = 0; r < 300; r++) {
      const before = files;
      files = files.filter(() => rnd() > 0.05).map((f) => rnd() < 0.1 ? { ...f, mtimeMs: f.mtimeMs + 1, ...(rnd() < 0.2 ? { tooLarge: true } : {}) } : f);
      while (rnd() < 0.7) files = [...files, { path: `n${r}-${files.length}-${Math.floor(rnd() * 1e6)}`, size: 3, mtimeMs: r }];
      const byPath = (a, b) => (a.path < b.path ? -1 : 1);
      const d = manifestDelta([...before].sort(byPath), [...files].sort(byPath));
      const built = new Map(before.map((f) => [f.path, f]));
      for (const p of d.removed) built.delete(p);
      for (const f of d.changed) built.set(f.path, f);
      const s = (a) => [...a].sort((x, y) => (x.path < y.path ? -1 : 1));
      assert.deepEqual(s(built.values()), s(files));
    }
  });
  await test("askers during a walk share the next one, and see their own change", async () => {
    const m = new SyncManifest(ws, opts);
    const first = m.current();
    // At once, so that the first walk is certainly still running when the others ask.
    fs.writeFileSync(path.join(ws, "a/new.md"), "n");
    const rest = await Promise.all(Array.from({ length: 50 }, () => m.current()));
    await first;
    assert.equal(m.walks, 2);
    assert.ok(rest.every((r) => r.files.some((f) => f.path === "a/new.md")));
    const failingOnce = new SyncManifest(ws + "-gone", opts);
    await assert.rejects(failingOnce.current());
    failingOnce.root = ws;
    assert.ok((await failingOnce.current()).files.length);
  });

  console.log("\nsaves, logs, streams, ports");
  await test("saves of one thing end on the newest, however long each write takes", async () => {
    const disk = new Map();
    let running = 0, most = 0, writes = 0;
    const w = new LatestWriter(async (k, v) => {
      most = Math.max(most, ++running);
      writes++;
      await sleep(rnd() * 8);
      disk.set(k, v);
      running--;
      if (v === 7) throw new Error("disk full");
    });
    let last;
    for (let i = 1; i <= 200; i++) {
      last = w.save("s", i);
      if (i % 20 === 0) await sleep(5);
    }
    await last;
    assert.equal(disk.get("s"), 200);
    assert.equal(most, 1);
    assert.ok(writes < 60, `${writes} writes`);
    assert.equal(w.busy.size, 0);
    return `${writes} writes for 200 saves`;
  });
  await test("a log is turned over at its limit and keeps every line of a burst", async () => {
    const dir = await tmp("log");
    const f = path.join(dir, "l.log");
    const log = new CappedLog(f, { maxBytes: 5000 });
    for (let i = 0; i < 1000; i++) {
      log.line(`line ${i}\n`);
      if (i % 50 === 0) await sleep(1);
    }
    await log.line("end\n");
    assert.ok(fs.statSync(f).size < 12000 && fs.existsSync(f + ".1"));
    assert.match(fs.readFileSync(f, "utf8"), /end\n$/);
    const stuck = new CappedLog(f, { fsp: { stat: () => new Promise(() => {}) } });
    for (let i = 0; i < 20_000; i++) stuck.line("x");
    assert.ok(stuck.buffer.length <= 10_000);
  });
  await test("a device that stops reading costs bounded memory and still gets the end", async () => {
    let res;
    const server = http.createServer((_q, r) => { res = r; r.writeHead(200); r.flushHeaders(); }).listen(0);
    await new Promise((r) => server.once("listening", r));
    const sock = net.connect(server.address().port, "127.0.0.1");
    sock.write("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
    await until("the request", 2000, () => res);
    sock.pause();
    const w = new NewestTextWriter(res);
    let text = "";
    let peak = 0;
    for (let i = 0; i < 3000; i++) {
      text += "words and words ";
      w.write({ type: "delta", text });
      if (i % 100 === 0) w.write({ type: "tool", n: i });
      peak = Math.max(peak, res.writableLength);
      if (i % 50 === 0) await sleep(0);
    }
    const all = 3000 * text.length / 2;
    w.write({ type: "done", text });
    res.end();
    let got = "";
    sock.on("data", (d) => (got += d));
    sock.resume();
    await until("the end", 5000, () => got.includes('"done"') && got.includes("0\r\n\r\n"));
    const lines = got.split("\n").filter((l) => l.startsWith("{")).map((l) => { try { return JSON.parse(l); } catch { return {}; } });
    assert.equal(lines.filter((l) => l.type === "tool").length, 30);
    assert.equal(lines.at(-1).text, text);
    server.close();
    assert.ok(peak < 3e6, `${peak} bytes waited`);
    return `at most ${(peak / 1e6).toFixed(1)} MB waited of ${(all / 1e6).toFixed(0)} MB written`;
  });
  await test("a long answer's updates cost far less than the square of its length", () => {
    const cost = (gap) => { let t = 0, next = 0, sent = 0; for (let n = 0; n < 20000; n += 20) { t += 20; if (t >= next) { sent += n; next = t + gap(n); } } return sent; };
    const before = cost(() => 30) * 2, now = cost(deltaGap);
    assert.ok(now * 8 < before);
    assert.equal(deltaGap(100), 30);
    return `20 KB answer: ${(before / 1e6).toFixed(1)} → ${(now / 1e6).toFixed(1)} MB, simulated`;
  });
  await test("a port another host holds is taken once it is free", async () => {
    const a = net.createServer().listen(0, "127.0.0.1");
    await new Promise((r) => a.once("listening", r));
    const { port } = a.address();
    const b = net.createServer();
    const said = [];
    listenPatiently(b, port, "127.0.0.1", { firstMs: 20, log: (m) => said.push(m) });
    await sleep(120);
    assert.ok(!b.listening);
    a.close();
    await until("the port", 3000, () => b.listening);
    b.close();
    assert.equal(said.length, 2);
  });

  console.log("\nthe kept text of PDFs");
  await test("memory stays bounded, warming reads each only once, orphans go and live ones stay", async () => {
    const dir = await tmp("pdf");
    const ix = new PdfIndex(dir);
    const { PDFDocument } = await import("pdf-lib");
    const d = await PDFDocument.create();
    d.addPage();
    const bytes = await d.save();
    for (const n of ["a.pdf", "b.pdf"]) await fsp.writeFile(path.join(dir, n), bytes);
    await ix.warm();
    let loads = 0;
    const real = ix.pages.bind(ix);
    ix.pages = (p) => (loads++, real(p));
    await ix.warm();
    assert.equal(loads, 0);
    const live = await ix.listPdfs();
    const orphan = path.join(ix.cacheDir, "0123456789abcdef0123.json"), young = path.join(ix.cacheDir, "f123456789abcdef0123.json"), other = path.join(ix.cacheDir, "notes.json");
    for (const f of [orphan, young, other]) await fsp.writeFile(f, "{}");
    for (const f of [orphan, other, ix.cacheFile(live[0])]) await fsp.utimes(f, 1, 1);
    assert.equal(await ix.prune([], { force: true }), 0);
    assert.equal(await ix.prune(live, { force: true }), 1);
    assert.ok(!fs.existsSync(orphan) && fs.existsSync(young) && fs.existsSync(other) && fs.existsSync(ix.cacheFile(live[0])));
    for (let i = 0; i < 100; i++) ix.keep(`p${i}`, "s", [], 1_000_000);
    assert.ok(ix.memoryBytes <= 24e6 && ix.memory.size === 24);
    ix.keep("p99", "s2", [], 500);
    assert.equal([...ix.memory.values()].reduce((n, e) => n + e.bytes, 0), ix.memoryBytes);
  });
}

// ---- a real host ----------------------------------------------------------------------------
console.log(`\na real host (${SRC})`);
const ws = await tmp("ws");
const state = await tmp("state");
const PORT = await new Promise((r) => { const s = net.createServer().listen(0, () => { const p = s.address().port; s.close(() => r(p)); }); });
const BASE = `http://127.0.0.1:${PORT}`;
const TOKEN = "reliability-test-token-0123456789";
let host, log = "";
async function start() {
  host = spawn(process.execPath, [path.join(SRC, "server.mjs")], {
    env: { ...process.env, PORT: String(PORT), HOST: "127.0.0.1", WORKSPACE_ROOT: ws, BRIDGE_LOG_DIR: path.join(state, "logs"), BRIDGE_TOKEN: TOKEN,
      INKSIDE_STATE_DIR: state, INKSIDE_AUTO_UPDATE: "0", INKSIDE_IMPROVE: "0", INKSIDE_SHARED: "0",
      JULIA_BIN: "/usr/bin/false" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  host.stdout.on("data", (d) => (log += d));
  host.stderr.on("data", (d) => (log += d));
  const me = host;
  await until("the host", 20_000, async () => {
    if (me.exitCode !== null) throw new Error(`the host ended: ${log.slice(-800)}`);
    return (await fetch(BASE + "/health").catch(() => null))?.ok;
  });
}
const H = { authorization: `Bearer ${TOKEN}` };
const get = (p, headers = {}) => fetch(BASE + p, { headers: { ...H, ...headers } });
const post = (p, body, headers = {}) => fetch(BASE + p, { method: "POST", headers: { ...H, "content-type": "application/json", ...headers }, body: typeof body === "string" || Buffer.isBuffer(body) ? body : JSON.stringify(body) });
const put = (p, data, extra = {}) => post("/file/write-binary", { path: p, base64: Buffer.from(data).toString("base64"), sha256: sha(data), ...extra });
const up = async () => assert.ok(host.exitCode === null && (await get("/workspace")).ok, `host is down: ${log.slice(-500)}`);

try {
  await start();
  await fsp.mkdir(path.join(ws, "proj/deep"), { recursive: true });
  await fsp.writeFile(path.join(ws, "proj/deep/keep.md"), "k");

  await test("a folder it cannot read: no list, rather than one without its files", async () => {
    await fsp.chmod(path.join(ws, "proj/deep"), 0);
    try {
      const r = await get("/sync/manifest");
      if (r.ok) assert.fail(`answered ${r.status} without proj/deep/keep.md: ${await r.text()}`);
      assert.equal(r.status, 503);
    } finally {
      await fsp.chmod(path.join(ws, "proj/deep"), 0o755);
    }
    assert.match(await (await get("/sync/manifest")).text(), /keep\.md/);
  });

  await test("files coming and going while it lists: every list comes back, none fails", async () => {
    let go = true;
    const churn = (async () => { for (let i = 0; go; i++) { const f = path.join(ws, "proj", `c${i % 200}.md`); await fsp.writeFile(f, "x"); await fsp.rm(path.join(ws, "proj", `c${(i + 100) % 200}.md`), { force: true }); } })();
    let bad = 0;
    for (let i = 0; i < 60; i++) {
      const r = await get("/sync/manifest");
      if (!r.ok || !(await r.text()).includes("keep.md")) bad++;
    }
    go = false;
    await churn;
    assert.equal(bad, 0);
  });

  await test("a device that names its list gets only what changed", async () => {
    for (let i = 0; i < 400; i++) await fsp.writeFile(path.join(ws, "proj", `many${i}.md`), "x");
    const a = await get("/sync/manifest");
    const whole = await a.json(), etag = a.headers.get("etag");
    assert.equal((await get("/sync/manifest", { "if-none-match": etag })).status, 304);
    await put("proj/one.md", "1");
    await fsp.rm(path.join(ws, "proj/many3.md"));
    const b = await get("/sync/manifest", { "if-none-match": etag, "x-inkside-manifest-base": etag });
    const d = await b.json();
    assert.equal(d.delta, true);
    assert.deepEqual([d.changed.map((f) => f.path), d.removed, d.count], [["proj/one.md"], ["proj/many3.md"], whole.files.length]);
    const c = await (await get("/sync/manifest", { "x-inkside-manifest-base": '"m-unknown"' })).json();
    assert.equal(c.files.length, d.count);
  });

  await test("40 devices sending one file at once: one wins, the rest are told, it is whole", async () => {
    const all = await Promise.all(Array.from({ length: 40 }, (_, i) => put("race.md", `v${i}`.repeat(5000), { expect: { absent: true }, mtimeMs: 1.8e12 + i })));
    assert.deepEqual([all.filter((r) => r.status === 200).length, all.filter((r) => r.status === 409).length], [1, 39]);
    assert.match(await fsp.readFile(path.join(ws, "race.md"), "utf8"), /^(v\d+)\1{4999}$/);
  });

  await test("the same upload twice (its answer got lost) changes nothing the second time", async () => {
    const send = () => put("twice.md", "hello", { mtimeMs: 1.8e12, expect: { absent: true } });
    assert.equal((await send()).status, 200);
    assert.equal((await send()).status, 409);
    assert.equal(await fsp.readFile(path.join(ws, "twice.md"), "utf8"), "hello");
  });

  await test("cut, garbled and nonsense requests: refused, nothing written, still up", async () => {
    const good = JSON.stringify({ path: "cut.md", base64: Buffer.alloc(200_000, 65).toString("base64") });
    for (let i = 0; i < 30; i++) {
      await new Promise((done) => {
        const s = net.connect(PORT, "127.0.0.1", () => {
          s.write(`POST /file/write-binary HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${TOKEN}\r\nContent-Type: application/json\r\nContent-Length: ${good.length}\r\n\r\n` + good.slice(0, Math.floor(rnd() * good.length)));
          setTimeout(() => s.destroy(), rnd() * 10);
        });
        s.on("close", done).on("error", () => {});
      });
    }
    const gz = zlib.gzipSync(good);
    gz[gz.length >> 1] ^= 0xff;
    assert.equal((await post("/file/write-binary", gz, { "content-encoding": "gzip" })).status, 400);
    assert.equal((await post("/file/write-binary", gz.subarray(0, 60), { "content-encoding": "gzip" })).status, 400);
    assert.equal((await post("/file/write-binary", "{nope")).status, 400);
    assert.equal((await put("cut.md", "abc", { sha256: sha("abd") })).status, 400);
    for (const r of ["/file/patch-binary", "/fs/delete", "/fs/restore", "/canvas/ack", "/extensions/result", "/extensions/register", "/pdf/reorder", "/chat/cancel", "/study/reviews", "/client/crash"]) {
      for (const b of ["null", "[]", "7", '{"path":{"a":1},"id":[],"batchId":3}']) assert.ok((await post(r, b)).status < 600);
    }
    assert.ok(!fs.existsSync(path.join(ws, "cut.md")));
    await up();
  });

  await test("a program that ends before reading what it is sent does not take the host down", async () => {
    const blocks = Array.from({ length: 4 }, (_, i) => ({ id: `b${i}`, code: "x = 1 # " + "y".repeat(400_000), evaluate: true }));
    for (let i = 0; i < 5; i++) await (await post("/magic/julia", { blocks })).text();
    await sleep(200);
    await up();
  });

  await test("devices that connect, stop reading or vanish: let go, the others still hear", async () => {
    const socks = [];
    for (let i = 0; i < 120; i++) {
      const s = net.connect(PORT, "127.0.0.1", () => s.write(`GET /events HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${TOKEN}\r\n\r\n`));
      s.on("error", () => {});
      if (i % 3 === 0) setTimeout(() => s.destroy(), rnd() * 200);
      else if (i % 3 === 1) s.pause();
      else { s.got = ""; s.on("data", (d) => (s.got += d)); }
      socks.push(s);
    }
    await sleep(500);
    await fsp.writeFile(path.join(ws, "proj/heard.md"), String(Date.now()));
    await until("everyone hearing", 5000, () => socks.filter((s) => s.got !== undefined).every((s) => /event: files/.test(s.got)));
    const listeners = async () => (await (await get("/health")).json()).listeners;
    if (!process.env.HOST_SRC) assert.equal(await listeners(), 80);
    for (const s of socks) s.destroy();
    if (!process.env.HOST_SRC) await until("nobody left", 5000, async () => (await listeners()) === 0);
  });

  await test("600 mixed requests at once, 40 at a time: all answered", async () => {
    let i = 0, worst = 0;
    const codes = {};
    await Promise.all(Array.from({ length: 40 }, async () => {
      while (i < 600) {
        const n = i++, t0 = Date.now();
        const r = await pick([() => get("/sync/manifest"), () => get("/files?path=proj"), () => put(`load/${n}.bin`, crypto.randomBytes(20_000)), () => get("/library"), () => get("/file/binary?path=race.md"), () => post("/fs/delete", { path: `load/${n - 80}.bin` })])();
        await r.arrayBuffer();
        codes[r.status] = (codes[r.status] || 0) + 1;
        worst = Math.max(worst, Date.now() - t0);
      }
    }));
    assert.ok(Object.keys(codes).every((c) => c < 500), JSON.stringify(codes));
    return `slowest ${worst} ms`;
  });

  await test("kill -9 in the middle of uploads, 6 times: every file whole, every confirmed one there", async () => {
    const confirmed = new Map();
    for (let round = 0; round < 6; round++) {
      let stop = false;
      const jobs = Array.from({ length: 6 }, async (_, j) => {
        for (let n = 0; !stop; n++) {
          const name = `kill/${j}.json`, data = JSON.stringify({ round, n, pad: "z".repeat(300_000) });
          try {
            if ((await put(name, data)).ok) confirmed.set(name, { round, n });
          } catch { return; }
        }
      });
      await sleep(80 + rnd() * 250);
      host.kill("SIGKILL");
      stop = true;
      await Promise.all(jobs);
      await start();
      for (const [name, c] of confirmed) {
        const on = JSON.parse(await fsp.readFile(path.join(ws, name), "utf8"));
        assert.ok(on.round > c.round || (on.round === c.round && on.n >= c.n), `${name} went back`);
      }
      const listed = await (await get("/sync/manifest")).text();
      assert.ok(!listed.includes(".tmp"));
    }
    return `${confirmed.size} files`;
  });

  await test("asked to stop while devices hang on: gone within 8 s", async () => {
    const s = net.connect(PORT, "127.0.0.1", () => s.write(`GET /events HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${TOKEN}\r\n\r\n`));
    s.on("error", () => {});
    await sleep(200);
    const t0 = Date.now();
    const ended = new Promise((r) => host.once("exit", r));
    host.kill("SIGTERM");
    await Promise.race([ended, sleep(8000).then(() => { throw new Error("still running"); })]);
    return `${Date.now() - t0} ms`;
  });
} finally {
  host?.kill("SIGKILL");
  if (failed) console.log(log.split("\n").slice(-15).join("\n"));
  for (const d of [ws, state]) await fsp.rm(d, { recursive: true, force: true }).catch(() => {});
}
console.log(`\n${passed} passed, ${failed} failed (seed ${SEED})`);
process.exit(failed ? 1 : 0);
