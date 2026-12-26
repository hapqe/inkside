/**
 * Snip check (src/snipCheck.mjs): verdict parsing, image input, who may call it.
 * `node scripts/test_snip_check.mjs` — offline, Aqueduct is faked.
 */
import assert from "node:assert/strict";
import { parseVerdict, readImage, createSnipCheck, SNIP_CHECK_TESTER } from "../src/snipCheck.mjs";

assert.equal(parseVerdict('{"verdict":"richtig"}'), "richtig");
assert.equal(parseVerdict('```json\n{"verdict": "falsch"}\n```'), "falsch");
assert.equal(parseVerdict("\n\nFalsch."), "falsch");
assert.equal(parseVerdict(""), "unklar");
assert.equal(parseVerdict("keine Ahnung"), "unklar");

const png = Buffer.from("89504e470d0a1a0a", "hex").toString("base64");
assert.deepEqual(readImage({ image: `data:image/jpeg;base64,${png}` }), { mime: "image/jpeg", b64: png });
assert.deepEqual(readImage({ image: png }), { mime: "image/png", b64: png });
assert.throws(() => readImage({}), /no image/);
assert.throws(() => readImage({ image: "not base64!" }), /no image/);

let sent = null;
const aqueduct = {
  hasKey: () => true,
  complete: async (body) => {
    sent = body;
    return { choices: [{ message: { content: '{"verdict":"falsch"}' } }] };
  },
};
const sc = createSnipCheck({ aqueduct, log: () => {} });
const r = await sc.check({ image: png });
assert.equal(r.verdict, "falsch");
assert.equal(sent.messages[1].content[0].image_url.url, `data:image/png;base64,${png}`);

function fakeRes() {
  const res = { code: 200, body: null };
  res.status = (c) => ((res.code = c), res);
  res.json = (b) => ((res.body = b), res);
  return res;
}
for (const [tester, code] of [["owner", 200], [SNIP_CHECK_TESTER, 200], ["someone", 403], [undefined, 403]]) {
  const res = fakeRes();
  await sc.handler({ tester, body: { image: png } }, res);
  assert.equal(res.code, code, `tester ${tester}`);
}
const noKey = createSnipCheck({ aqueduct: { ...aqueduct, hasKey: () => false }, log: () => {} });
const res = fakeRes();
await noKey.handler({ tester: "owner", body: { image: png } }, res);
assert.equal(res.code, 503);
console.log("snip check: ok");
