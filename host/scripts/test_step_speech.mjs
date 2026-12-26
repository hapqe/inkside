// node scripts/test_step_speech.mjs — what voice mode says for a slow step.
import assert from "node:assert/strict";
import { spokenStep } from "../src/stepSpeech.mjs";

const cases = [
  [["mcp__extensions__run", { extension: "todo", action: "add_todo" }],
    { en: "Now I'm adding the to-do.", de: "Jetzt trage ich das To-do ein." }],
  [["mcp__extensions__run", { extension: "todo", action: "add_todo" }], "Now I'm adding the to-do."],
  [["mcp__extensions__run", { extension: "tuwel", action: "courses" }], "Now I'm checking TUWEL."],
  [["mcp__extensions__run", { extension: "new-thing", action: "x" }], "Now I'm asking the new thing extension."],
  [["mcp__extensions__list", {}], "Now I'm checking your extensions."],
  [["mcp__docs__search_pdf", { query: "x" }], "Now I'm looking in your documents."],
  [["mcp__canvas__view_pages", {}], "Now I'm looking at your page."],
  [["Bash", { command: "ls -la /tmp" }], "Now I'm running a command."],
  [["Read", { file_path: "/a/b.md" }], "Now I'm reading a file."],
  [["WebSearch", { query: "q" }], "Now I'm searching the web."],
  [["SomethingNew", {}], "Now I'm working on it."],
];
for (const [[name, args], want] of cases) {
  const got = spokenStep(name, args);
  if (typeof want === "string") assert.equal(got.en, want, name);
  else assert.deepEqual(got, want, name);
  assert.ok(got.de && !/[\/`$]/.test(got.de + got.en), `${name}: plain sentences`);
}
assert.equal(spokenStep("TodoWrite", {}), null);
console.log(`ok ${cases.length + 2} step lines`);
