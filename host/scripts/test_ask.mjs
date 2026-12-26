// The "ask" extension's answer (src/ask.mjs) without a model.
import assert from "node:assert";
import { ASK_MAX_QUESTION, answerAsk, isAsk, splitVerdict } from "../src/ask.mjs";

assert(isAsk({ kind: "ext", extension: "ask", action: "answer" }));
assert(!isAsk({ kind: "ext", extension: "duck", action: "answer" }));
assert(!isAsk({ kind: "calc" }));

assert.deepEqual(splitVerdict("NO\nNein, vier."), { text: "Nein, vier.", verdict: "no" });
assert.deepEqual(splitVerdict(" **YES**\n\nYes, it is."), { text: "Yes, it is.", verdict: "yes" });
assert.deepEqual(splitVerdict("YES"), { text: "Ja.", verdict: "yes" });
// Only a line of its own counts, never the answer's own words.
for (const t of ["No, it is not.", "Nein.", "NO one knows.", "NOTHING\nx", "Yes and no.\nBoth."]) assert.deepEqual(splitVerdict(t), { text: t, verdict: "" });

const run = (answer) => answerAsk("Warum?", { answer });
assert.deepEqual(await run(async () => "Ja."), { question: "Warum?", answer: "Ja." });
assert.deepEqual(await run(async () => "NO\nFünf ist falsch."), { question: "Warum?", answer: "Fünf ist falsch.", verdict: "no" });
await assert.rejects(run(async () => { throw new Error("x"); }));
await assert.rejects(run(async () => " "));
await assert.rejects(answerAsk("  ", {}));
let got = "";
await answerAsk("x".repeat(ASK_MAX_QUESTION + 50), { answer: async (q) => ((got = q), "ok") });
assert.equal(got.length, ASK_MAX_QUESTION);
console.log("ok");
