/**
 * LentMics (src/lentMic.mjs) without a bridge: the tablet dictates with the phone's microphone.
 * Start waits for the phone's answer, stop brings back the words, levels reach the push channel,
 * a phone that goes away or never answers fails the dictation instead of hanging it.
 *
 *   node scripts/test_lent_mic.mjs
 */
import { LentMics } from "../src/lentMic.mjs";

let failed = 0;
function check(name, ok, detail = "") {
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${!ok && detail ? ` — ${detail}` : ""}`);
  if (!ok) failed++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const keepAlive = setInterval(() => {}, 1000);

const pushed = [];
const transcribed = [];
const mics = new LentMics({
  broadcast: (event, data) => (pushed.push({ event, data }), 1),
  transcribe: async (audio, mime) => (transcribed.push(mime), `heard ${audio.length} bytes`),
  ackMs: 150,
  resultMs: 200,
  maxSessionMs: 2000,
});

/** A lender's stream: what the phone was told. */
function phone(id, name) {
  const told = [];
  const gone = mics.lend(id, name, (event, data) => (told.push({ event, ...data }), true));
  return { told, gone };
}

const marble = phone("marble-id", "Phone");
check("a lent microphone is offered to the other devices", mics.devices("pad-id").length === 1 && mics.devices("pad-id")[0].name === "Phone");
check("...not to the phone itself", mics.devices("marble-id").length === 0);

{
  const started = mics.start("marble-id", "pad-id", "Pad 6");
  const start = marble.told.at(-1);
  check("start tells the phone to record, saying for whom", start?.action === "start" && start.from === "Pad 6");
  check("the phone is busy meanwhile", mics.devices("pad-id")[0].busy === true);
  mics.ack(start.session, "marble-id", true);
  const s = await started;
  check("start answers once the phone records", s.session === start.session && s.name === "Phone");

  mics.level(s.session, "marble-id", 0.7);
  check("the phone's loudness reaches the push channel for the tablet", pushed.at(-1)?.event === "mic" && pushed.at(-1).data.level === 0.7 && pushed.at(-1).data.device === "pad-id");
  check("another device cannot post for the phone", mics.level(s.session, "pad-id", 1) === false);

  const words = mics.stop(s.session, "pad-id", true);
  check("stop tells the phone to stop", marble.told.at(-1)?.action === "stop");
  await mics.audio(s.session, "marble-id", Buffer.from("abcd"), "audio/mp4");
  const r = await words;
  check("the phone's recording comes back as words", r.text === "heard 4 bytes" && transcribed.at(-1) === "audio/mp4");
  check("the phone is free again", mics.devices("pad-id")[0].busy === false);
  const again = await mics.stop(s.session, "pad-id", true);
  check("a repeated stop gets the same words", again.text === "heard 4 bytes");
}

{
  // The phone never answers.
  let e = null;
  try {
    await mics.start("marble-id", "pad-id", "Pad 6");
  } catch (x) {
    e = x;
  }
  check("a phone that does not answer fails the start", e?.status === 504);
  check("...and is told to drop it", marble.told.at(-1)?.action === "cancel");
  check("...and is free for the next try", mics.devices("pad-id")[0].busy === false);
}

{
  // The phone cannot record (the mic is taken by a call).
  const p = mics.start("marble-id", "pad-id", "Pad 6");
  mics.ack(marble.told.at(-1).session, "marble-id", false, "microphone in use");
  let e = null;
  try {
    await p;
  } catch (x) {
    e = x;
  }
  check("a phone that cannot record says why", e?.message === "microphone in use");
}

{
  // Dropped: the tablet's discard button.
  const p = mics.start("marble-id", "pad-id", "Pad 6");
  const id = marble.told.at(-1).session;
  mics.ack(id, "marble-id", true);
  await p;
  const r = await mics.stop(id, "pad-id", false);
  check("a dropped clip tells the phone to cancel", r.text === "" && marble.told.at(-1)?.action === "cancel");
  check("...and a late upload is refused", (await mics.audio(id, "marble-id", Buffer.from("x"), "audio/mp4")) === false);
}

{
  // The phone stops lending mid-recording.
  const p = mics.start("marble-id", "pad-id", "Pad 6");
  const id = marble.told.at(-1).session;
  mics.ack(id, "marble-id", true);
  await p;
  const words = mics.stop(id, "pad-id", true);
  marble.gone();
  let e = null;
  try {
    await words;
  } catch (x) {
    e = x;
  }
  check("a phone that stops lending fails the waiting dictation", /stopped lending/.test(e?.message || ""));
  check("...and is no longer offered", mics.devices("pad-id").length === 0);
  let e2 = null;
  try {
    await mics.start("marble-id", "pad-id", "Pad 6");
  } catch (x) {
    e2 = x;
  }
  check("starting on a microphone that is not lent fails at once", e2?.status === 404);
}

{
  // Upload never comes after stop.
  const ph = phone("marble-id", "Phone");
  const p = mics.start("marble-id", "pad-id", "Pad 6");
  const id = ph.told.at(-1).session;
  mics.ack(id, "marble-id", true);
  await p;
  let e = null;
  try {
    await mics.stop(id, "pad-id", true);
  } catch (x) {
    e = x;
  }
  check("a recording that never arrives fails the stop", e?.status === 504);
  check("...and the tablet's voice bars hear about it", pushed.at(-1)?.data?.error && pushed.at(-1).data.session === id);
  let e3 = null;
  try {
    await mics.stop(id, "other-id", true);
  } catch (x) {
    e3 = x;
  }
  check("another device cannot stop someone else's dictation", e3?.status === 404);
  ph.gone();
}

await sleep(10);
clearInterval(keepAlive);
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
