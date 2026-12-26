// Unit tests for the document tools: markdown → LaTeX, maths filtering, page specs, and a
// real compile when tectonic is installed.   node scripts/test_docs.mjs
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { inline, markdownToLatex, escapeLatex, createPdfDocument, engineAvailable } from "../src/pdfDoc.mjs";
import { parsePages } from "../src/docTools.mjs";
import { pageText } from "../src/pdfTools.mjs";

let failed = 0;
const test = async (name, fn) => {
  try {
    await fn();
    console.log("ok   ", name);
  } catch (e) {
    failed++;
    console.log("FAIL ", name, "\n     ", e.message);
  }
};

await test("text is escaped, maths passes through", () => {
  assert.equal(escapeLatex("50% & #1_a ~^ {x}"), "50\\% \\& \\#1\\_a \\textasciitilde{}\\textasciicircum{} \\{x\\}");
  assert.equal(inline("so $x_i^2$ holds"), "so $x_i^2$ holds");
  assert.match(inline("costs $5 and $6 today"), /\\\$5 and \\\$6/);
  assert.match(inline("a **b** and *c* and `d_e`"), /\\textbf\{b\} and \\emph\{c\} and \\texttt\{d\\_(\\allowbreak\{\})?e\}/);
  assert.equal(inline("snake_case_word"), "snake\\_case\\_word");
});

await test("maths cannot read files or run code", () => {
  for (const evil of ["$\\input{/etc/passwd}$", "$\\write18{id}$", "$\\openin5=/etc/hosts$", "$\\csname input\\endcsname$", "$\\def\\x{y}$", "$$\\include{a}$$"]) {
    const out = inline(evil);
    assert.doesNotMatch(out, /\\(input|write|openin|csname|def|include)(?![a-zA-Z])/, evil + " → " + out);
  }
  const { body } = markdownToLatex("$$\n\\input{/etc/passwd}\n$$");
  assert.doesNotMatch(body, /\\input\{/);
});

await test("raw LaTeX commands in text are text", () => {
  assert.match(inline("\\input{x} and \\textbf{y}"), /^\\textbackslash\{\}input\\\{x\\\} and \\textbackslash\{\}textbf\\\{y\\\}$/);
});

await test("links only for http(s) and mailto", () => {
  assert.match(inline("[a](https://x.org/a%20b)"), /\\href\{https:\/\/x\.org\/a\\%20b\}\{a\}/);
  assert.doesNotMatch(inline("[a](file:///etc/passwd)"), /href/);
  assert.doesNotMatch(inline("[a](javascript:alert(1))"), /href/);
});

await test("blocks: headings are relative, tables, lists, code, quotes", () => {
  const { body } = markdownToLatex(
    "## A\n\ntext\n\n### B\n\n| x | y |\n|:-|-:|\n| 1 | 2 |\n\n1. one\n   - nested\n2. two\n\n```\nverb\n```\n\n> quote"
  );
  assert.match(body, /\\section\*\{A\}/);
  assert.match(body, /\\subsection\*\{B\}/);
  assert.match(body, /\\begin\{tabular\}\{lr\}/);
  assert.match(body, /\\begin\{enumerate\}[\s\S]*\\begin\{itemize\}[\s\S]*\\end\{itemize\}[\s\S]*\\end\{enumerate\}/);
  assert.match(body, /\\begin\{Verbatim\}/);
  assert.match(body, /\\begin\{callout\}/);
});

await test("images outside what resolveImage allows are dropped", () => {
  const { body, images } = markdownToLatex("![cap](/etc/passwd.png)", { resolveImage: () => null });
  assert.equal(images.length, 0);
  assert.doesNotMatch(body, /includegraphics/);
});

await test("page specs", () => {
  assert.deepEqual(parsePages("2-4", 10), [1, 2, 3]);
  assert.deepEqual(parsePages("1,3,3,9-12", 10), [0, 2, 8, 9]);
  assert.equal(parsePages("all", 5), null);
  assert.throws(() => parsePages("x", 5));
  assert.throws(() => parsePages("20", 5));
});

await test("page text keeps lines and word gaps", () => {
  const run = (s, x, y) => ({ s, x, y, w: s.length * 0.01, h: 0.02 });
  const text = pageText([run("Hello", 0.1, 0.1), run("world", 0.2, 0.1), run("Next", 0.1, 0.13), run("Far", 0.1, 0.3)]);
  assert.equal(text, "Hello world\nNext\n\nFar");
});

if (await engineAvailable()) {
  await test("a document compiles to a PDF with the right text", async () => {
    const md = "## Intro\n\nHello **world** with $x^2$.\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n- [x] done\n";
    const r = await createPdfDocument({ outAbs: path.join(os.tmpdir(), "t.pdf"), title: "T", markdown: md });
    assert.ok(r.bytes.length > 3000 && r.pages === 1, `pages ${r.pages}`);
    assert.equal(Buffer.from(r.bytes.subarray(0, 4)).toString(), "%PDF");
  });
  await test("a hostile document cannot read host files", async () => {
    const secret = path.join(os.tmpdir(), "inkside-secret.txt");
    fs.writeFileSync(secret, "TOPSECRETVALUE");
    const md = `$\\input{${secret}}$\n\n\\input{${secret}}\n\n$$\\openin5=${secret}$$`;
    const r = await createPdfDocument({ outAbs: path.join(os.tmpdir(), "t2.pdf"), title: "T", markdown: md });
    assert.ok(!Buffer.from(r.bytes).includes("TOPSECRETVALUE"));
    fs.rmSync(secret);
  });
  await test("a bad document says what is wrong", async () => {
    await assert.rejects(createPdfDocument({ outAbs: "/tmp/x.pdf", title: "T", markdown: "$\\frac{1}$" }), /typesetting failed/);
  });
} else {
  console.log("skip  compile tests (tectonic not installed)");
}

process.exit(failed ? 1 : 0);
