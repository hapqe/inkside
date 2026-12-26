/**
 * ExtensionBroker (src/extensions.mjs) without a bridge: calls reach a device by the push
 * channel or the chat's own stream, wait for a device that is not connected, are queued and
 * sent again when one connects, run once, and survive a restart. Also the context carried
 * from messages the agent never got (src/unheard.mjs).
 *
 *   node scripts/test_extensions.mjs
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { ExtensionBroker, resultContent } from "../src/extensions.mjs";
import { unheardBefore, unheardNote } from "../src/unheard.mjs";

let failed = 0;
function check(name, ok, detail = "") {
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${!ok && detail ? ` — ${detail}` : ""}`);
  if (!ok) failed++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
// The broker's timers do not hold the process open (the bridge's server does): this does.
const keepAlive = setInterval(() => {}, 1000);

const dir = fs.mkdtempSync(path.join(os.tmpdir(), "inkside-ext-"));
const file = path.join(dir, "extensions.json");
const todo = { id: "todo", name: "To dos", actions: [{ name: "add_todo", description: "add one", parameters: { type: "object" } }] };

/** A push channel with `n` listeners that remembers what it carried. */
function channel() {
  const c = { n: 0, sent: [] };
  c.broadcast = (event, data) => {
    if (c.n > 0) c.sent.push({ event, data });
    return c.n;
  };
  return c;
}

{
  const push = channel();
  const b = new ExtensionBroker({ broadcast: push.broadcast, clientCount: () => push.n, timeoutMs: 300, waitMs: 150, file });
  b.register("pad", "Pad 6", [todo]);

  // Push channel closed, but the chat's stream (the Quick chat) is there.
  const viaStream = [];
  const r1 = b.run("todo", "add_todo", { title: "Call the library" }, "", { via: (call) => (viaStream.push(call), 1), chatId: "c1" });
  check("a call goes down the chat stream when the push channel is closed", viaStream.length === 1 && viaStream[0].args.title === "Call the library");
  b.settle(viaStream[0].id, { ok: true, message: "added" });
  const a1 = await r1;
  check("...and the answer comes back", a1.message === "added" && !a1.queued);

  // Nobody connected: it waits, and a device that connects in time gets it.
  const r2 = b.run("todo", "add_todo", { title: "two" });
  await sleep(50);
  push.n = 1;
  const resent = b.redeliver();
  check("a device that connects while a call waits gets it", resent === 1 && push.sent.at(-1)?.data.args.title === "two");
  b.settle(push.sent.at(-1).data.id, { ok: true, message: "two added" });
  check("...and answers it", (await r2).message === "two added");

  // Nobody at all: queued, not failed.
  push.n = 0;
  const r3 = await b.run("todo", "add_todo", { title: "three" });
  check("a call no device takes is queued, not failed", r3.queued === true && /Queued/.test(r3.message) && b.queue.length === 1);
  check("...and kept on disk", JSON.parse(fs.readFileSync(file, "utf8")).queue.length === 1);
}

{
  // A restart: the devices and the queue are still there.
  const push = channel();
  const b = new ExtensionBroker({ broadcast: push.broadcast, clientCount: () => push.n, timeoutMs: 300, waitMs: 150, file });
  check("what a device has installed survives a restart", b.list().some((e) => e.id === "todo" && e.device === "pad"));
  check("...and so does the queue", b.queue.length === 1);

  // The device opens a chat stream: its queued call goes there, marked as queued.
  const got = [];
  check("a chat stream of another device gets nothing", b.redeliver({ device: "phone", write: (c) => got.push(c) }) === 0);
  check("a chat stream without a device gets nothing", b.redeliver({ write: (c) => got.push(c) }) === 0);
  b.redeliver({ device: "pad", write: (c) => got.push(c) });
  check("the device's own chat stream gets its queued call, marked as queued", got.length === 1 && got[0].queued === true && got[0].args.title === "three");
  // And the push channel too (the app takes each id once).
  push.n = 1;
  b.redeliver();
  check("a push channel that connects gets it as well", push.sent.some((f) => f.data.id === got[0].id));
  check("the device's answer takes it off the queue", b.settle(got[0].id, { ok: true, message: "three added" }) && b.queue.length === 0);
  check("a second answer for it is refused", b.settle(got[0].id, { ok: true }) === false);

  // Delivered but not answered (app busy, then closed): queued too, to be answered later.
  const r = b.run("todo", "add_todo", { title: "slow" });
  const sentId = push.sent.at(-1).data.id;
  const late = await r;
  check("a call the device got but did not answer in time is kept, not failed", late.queued === true && /Not confirmed/.test(late.message));
  check("...and its late answer is taken", b.settle(sentId, { ok: true, message: "slow added" }) && b.queue.length === 0);

  // Under way (a sign-in waiting for the user's fingerprint): the device says so, the agent keeps waiting.
  {
    const slow = new ExtensionBroker({ broadcast: push.broadcast, clientCount: () => push.n, timeoutMs: 300, waitMs: 150, maxMs: 1000 });
    slow.register("pad", "Pad", [todo]);
    const r2 = slow.run("todo", "add_todo", { title: "signing in" });
    const id2 = push.sent.at(-1).data.id;
    let doneEarly = false;
    r2.then(() => (doneEarly = true));
    for (let i = 0; i < 3; i++) {
      await new Promise((res) => setTimeout(res, 200));
      check(`a call the device says is under way keeps waiting (${i + 1})`, slow.progress(id2) === true && !doneEarly);
    }
    slow.settle(id2, { ok: true, message: "added after signing in" });
    const a2 = await r2;
    check("...and its answer reaches the agent", a2.message === "added after signing in" && !a2.queued);
    check("progress for an unknown call is refused", slow.progress("nope") === false);
    const r3 = slow.run("todo", "add_todo", { title: "forever" });
    const id3 = push.sent.at(-1).data.id;
    const t0 = Date.now();
    const beat = setInterval(() => slow.progress(id3), 100);
    const a3 = await r3;
    clearInterval(beat);
    check("...but not for longer than maxMs", a3.queued === true && Date.now() - t0 >= 1000 && Date.now() - t0 < 2000);
  }

  // Expiry.
  b.queue.push({ call: { id: "old", device: "pad", extension: "todo", action: "add_todo", args: {} }, chatId: "", at: Date.now() - 25 * 3600_000 });
  push.sent.length = 0;
  b.redeliver();
  check("a queued call older than a day is dropped", b.queue.length === 0 && !push.sent.length);

  // Unknown things still fail at once.
  let err = "";
  await b.run("nope", "x").catch((e) => (err = e.message));
  check("an extension that is not installed still fails at once", /No extension "nope"/.test(err));
  await b.run("todo", "nope").catch((e) => (err = e.message));
  check("an action it does not have still fails at once", /has no action "nope"/.test(err));
}

{
  // Messages the agent never got.
  check("a turn that reached the agent carries nothing", unheardBefore({ reached: true, request: "x" }).length === 0);
  check("an old record (no flag) carries nothing", unheardBefore({ request: "x" }).length === 0);
  const held = unheardBefore({ reached: false, request: "Call the library", status: "cancelled" });
  check("a message stopped before it ran is carried", held.length === 1 && /stopped/.test(held[0].why));
  const stopped = unheardBefore({ reached: false, request: "Call the library", status: "cancelled", unheard: held });
  check("...with what that one carried, and a stopped one", stopped.length === 2 && /stopped/.test(stopped[1].why));
  const many = unheardBefore({ reached: false, request: "e", status: "cancelled", unheard: [1, 2, 3, 4].map((i) => ({ text: String(i), why: "w" })) });
  check("at most three are carried", many.length === 3 && many[2].text === "e");
  const note = unheardNote(held);
  check("the note quotes the message and says not to answer it on its own", note.includes('"Call the library"') && /Do not answer/.test(note));
  check("no note without messages", unheardNote([]) === "");
}

{
  // Pictures an action sends (a page of handwriting) reach the agent as images, not as text.
  const r = resultContent({ message: "Page 1", data: { strokes: 3, images: [{ base64: "data:image/png;base64,iVBORw0K", type: "image/png" }] } });
  check("an action's picture becomes an image block", r.content.length === 2 && r.content[1].type === "image" && r.content[1].data === "iVBORw0K");
  check("...and is not repeated in the text", !/iVBOR/.test(r.content[0].text) && /"pictures":1/.test(r.content[0].text));
  const plain = resultContent({ message: "Done", data: { a: 1 } });
  check("an answer without pictures is text as before", plain.content.length === 1 && plain.content[0].text === 'Done\n{"a":1}');
  check("no data: just the message", resultContent({ message: "x", data: null }).content[0].text === "x");
}

clearInterval(keepAlive);
fs.rmSync(dir, { recursive: true, force: true });
console.log(failed ? `\n${failed} failed` : "\nall passed");
process.exit(failed ? 1 : 0);
