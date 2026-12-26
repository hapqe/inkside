// Dictation words: the corrections applied to every transcript (src/dictationTerms.mjs).
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { DEFAULT_TERMS, DictationTerms, correctTranscript, normalizeTerms, parseTermLine } from "../src/dictationTerms.mjs";

const T = DEFAULT_TERMS;
assert.equal(correctTranscript("I put it in the quick sword.", T), "I put it in the Quick Sort.");
assert.equal(correctTranscript("Ask the quick short tonight", T), "Ask the Quick Sort tonight");
assert.equal(correctTranscript("open ink side now", T), "open Inkside now");
assert.equal(correctTranscript("check the ink-side", T), "check the Inkside");
assert.equal(correctTranscript("Quick  sort, quick-sort", T), "Quick Sort, Quick Sort");
// Whole words only.
assert.equal(correctTranscript("quick sorts and inksiders", T), "quick sorts and inksiders");
assert.equal(correctTranscript("", T), "");

assert.deepEqual(parseTermLine(" Tuwel = to well, tu well "), { term: "Tuwel", heard: ["to well", "tu well"] });
assert.deepEqual(normalizeTerms(["a", "A", "", { term: "x", heard: ["x", "y", "Y"] }]), [
  { term: "a", heard: [] },
  { term: "x", heard: ["y"] },
]);

const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dict-terms-"));
const store = new DictationTerms(dir);
assert.deepEqual(store.list().map((t) => t.term), DEFAULT_TERMS.map((t) => t.term));
const saved = await store.save(["Tuwel = to well", "Inkside"]);
assert.deepEqual(saved, [{ term: "Tuwel", heard: ["to well"] }, { term: "Inkside", heard: [] }]);
assert.deepEqual(new DictationTerms(dir).list(), saved);
await store.save([]);
assert.deepEqual(store.list(), []); // an emptied list stays empty, the defaults don't come back
fs.rmSync(dir, { recursive: true, force: true });
console.log("dictation terms: ok");
