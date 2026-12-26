// Unit test for editing a sent message: where planRewind cuts the agent's conversation.
// Run: node scripts/test_chat_rewind.mjs
import assert from "node:assert/strict";
import { planRewind, promptText } from "../src/chatRewind.mjs";

let n = 0;
const user = (text) => ({ type: "user", uuid: `u${++n}`, parent_tool_use_id: null, message: { role: "user", content: text } });
const userBlocks = (content) => ({ type: "user", uuid: `u${++n}`, parent_tool_use_id: null, message: { role: "user", content } });
const asst = (text) => ({ type: "assistant", uuid: `a${++n}`, parent_tool_use_id: null, message: { content: [{ type: "text", text }] } });
const toolUse = () => ({ type: "assistant", uuid: `a${++n}`, parent_tool_use_id: null, message: { content: [{ type: "tool_use", id: "t", name: "Read", input: {} }] } });
const toolResult = () => userBlocks([{ type: "tool_result", tool_use_id: "t", content: "x" }]);
const host = (msg) => `Open files on canvas: a.pdf\nUser request:\n${msg}`;

const tests = [];
const test = (name, fn) => tests.push([name, fn]);

test("prompts: tool results and markers are not prompts", () => {
  assert.equal(promptText(toolResult()), null);
  assert.equal(promptText(user("[Request interrupted by user]")), null);
  assert.equal(promptText(user("hi")), "hi");
  assert.equal(promptText(userBlocks([{ type: "image", source: {} }, { type: "text", text: "see" }])), "see");
  assert.equal(promptText(userBlocks([{ type: "image", source: {} }])), "");
  assert.equal(promptText(asst("x")), null);
});

test("edit the last message: fork just before it", () => {
  const m = [user(host("one")), asst("1"), user(host("two")), toolUse(), toolResult(), asst("2")];
  assert.deepEqual(planRewind(m, { text: "two", after: 0 }), { action: "fork", upTo: m[1].uuid, dropped: 1 });
});

test("edit a middle message: it and all after go", () => {
  const m = [user(host("one")), asst("1"), user(host("two")), toolUse(), toolResult(), asst("2"), user(host("three")), asst("3")];
  assert.deepEqual(planRewind(m, { text: "two", after: 1 }), { action: "fork", upTo: m[1].uuid, dropped: 2 });
});

test("edit the first message: start over", () => {
  const m = [user(host("one")), asst("1"), user(host("two")), asst("2")];
  assert.deepEqual(planRewind(m, { text: "one", after: 1 }), { action: "fresh", dropped: 2 });
});

test("the same text twice: the one at the device's place", () => {
  const m = [user(host("go on")), asst("1"), user(host("go on")), asst("2"), user(host("x")), asst("3")];
  assert.equal(planRewind(m, { text: "go on", after: 2 }).upTo, undefined); // fresh
  assert.equal(planRewind(m, { text: "go on", after: 2 }).action, "fresh");
  assert.equal(planRewind(m, { text: "go on", after: 1 }).upTo, m[1].uuid);
});

test("a failed attempt before the retry goes too; an answered one stays", () => {
  const m = [user(host("one")), asst("1"), user(host("two")), user(host("two")), asst("2")];
  assert.deepEqual(planRewind(m, { text: "two", after: 0 }), { action: "fork", upTo: m[1].uuid, dropped: 2 });
});

test("the toggle's extra request after the text still matches", () => {
  const m = [user(host("a")), asst("1"), user(host("plot sin\n\n(Make a visualization.)")), asst("2")];
  assert.equal(planRewind(m, { text: "plot sin", after: 0 }).upTo, m[1].uuid);
});

test("lean prompts (no User request line) match on the message", () => {
  const m = [user("hello"), asst("1"), user("===== a.txt =====\nx\n===== end of a.txt =====\n\nsummarize"), asst("2")];
  assert.equal(planRewind(m, { text: "summarize", after: 0 }).upTo, m[1].uuid);
});

test("not found (already rewound): nothing is cut", () => {
  const m = [user(host("one")), asst("1"), user(host("two, edited")), asst("2")];
  assert.equal(planRewind(m, { text: "two original", after: 0 }).action, "none");
  assert.equal(planRewind([], { text: "x", after: 0 }).action, "none");
});

test("images only: by position", () => {
  const m = [user(host("one")), asst("1"), userBlocks([{ type: "image", source: {} }, { type: "text", text: host("(see attached image(s)/document(s))") }]), asst("2")];
  assert.equal(planRewind(m, { text: "", after: 0 }).upTo, m[1].uuid);
  assert.equal(planRewind(m, { text: "", after: 5 }).action, "none");
});

let failed = 0;
for (const [name, fn] of tests) {
  try {
    fn();
    console.log(`ok   ${name}`);
  } catch (e) {
    failed++;
    console.log(`FAIL ${name}\n${e.message}`);
  }
}
if (failed) process.exit(1);
console.log(`${tests.length} passed`);
