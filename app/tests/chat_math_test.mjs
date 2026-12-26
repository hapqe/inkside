// Renders chat text with the chat page's own extractMath/formatBody, KaTeX and marked.
//   node app/tests/chat_math_test.mjs
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const dir = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "assets", "chat");
const html = fs.readFileSync(path.join(dir, "index.html"), "utf8");
const ctx = { window: {}, console };
ctx.self = ctx.window;
vm.createContext(ctx);
vm.runInContext(fs.readFileSync(path.join(dir, "katex.min.js"), "utf8"), ctx);
if (!ctx.katex) ctx.katex = ctx.window.katex;
vm.runInContext(fs.readFileSync(path.join(dir, "marked.min.js"), "utf8"), ctx);
ctx.window.marked = ctx.marked;

/** A top-level function of the page, up to its closing brace at four spaces. */
const pick = (name) => {
  const i = html.indexOf("    function " + name + "(");
  if (i < 0) throw new Error("no function " + name);
  return html.slice(i, html.indexOf("\n    }\n", i) + 6);
};
const consts = html.match(/const MATH_OPEN[\s\S]*?const CODE_CLOSE = '\\uE003';/)[0];
const envs = html.match(/const MATH_ENVS =[\s\S]*?;\n/)[0];
vm.runInContext(consts + envs +
  ["esc", "extractMath", "renderMathSlot", "renderMathHtml", "markdownToHtml", "expandEmbeds", "formatBody", "stableSplit"]
    .map(pick).join("\n") + ";this.formatBody=formatBody;this.stableSplit=stableSplit;", ctx);

let failed = 0;
const check = (what, ok) => {
  if (!ok) failed++;
  console.log(ok ? "ok  " : "FAIL", what);
};
const render = (t) => ctx.formatBody(t);
const count = (h, re) => (h.match(re) || []).length;
const placeholders = (h) => /[\uE000-\uE003]/.test(h);

let h = render(
  "- Die Phasenmatrix ist unitär, denn $U^\\dagger U = \\begin{pmatrix}1&0\\\\0&e^{-i\\varphi}\\end{pmatrix}" +
  "\\begin{pmatrix}1&0\\\\0&e^{i\\varphi}\\end{pmatrix} = I$.\n" +
  "- Das Hadamard-Gatter $H=\\tfrac1{\\sqrt2}\\begin{pmatrix}1&1\\\\1&-1\\end{pmatrix}$ ist unitär, da $H = H^\\dagger$.");
check("a matrix inside $…$ in a list renders", !placeholders(h) && count(h, /class="katex"/g) === 3 && !/katex-error|math-error/.test(h));

h = render("Run `echo $HOME $PATH` now\n\n```sh\nA=$1\nB=$2\n```\n\nand $x^2$ stays math.");
check("dollars in code stay code", h.includes("echo $HOME $PATH") && h.includes("A=$1") && count(h, /class="katex"/g) === 1);

h = render("$$\\begin{aligned}a&=b\\end{aligned}$$ and \\begin{cases}1\\\\2\\end{cases}");
check("display maths and a bare environment", !placeholders(h) && count(h, /class="katex"/g) === 2);

h = render("Bad: $\\frac{1}{$ and $\\undefinedmacro x$");
check("broken TeX shows as an error, never as placeholders", !placeholders(h) && /katex-error|math-error/.test(h));

const split = (s) => s.slice(0, ctx.stableSplit(s));
check("live split waits for \\[ … \\]", split("One.\n\n\\[\na\n\nb\n\\]\nmore") === "One.\n\n");
check("live split waits for \\begin … \\end", split("One.\n\n\\begin{align}\na\n\nb\\end{align}\n\nNext") ===
  "One.\n\n\\begin{align}\na\n\nb\\end{align}\n\n");

// The streamed tail and code blocks.
const from = html.indexOf("    const HASH_LANGS"), to = html.indexOf("    function dressCode");
vm.runInContext(html.slice(from, to) + pick("closeOpenMarks") + pick("nextLiveText") +
  ";this.highlightCode=highlightCode;this.closeOpenMarks=closeOpenMarks;this.nextLiveText=nextLiveText;", ctx);
check("bold and code still open are closed", ctx.closeOpenMarks("a **bo") === "a **bo**" &&
  ctx.closeOpenMarks("x `co") === "x `co`" && ctx.closeOpenMarks("a **") === "a " && ctx.closeOpenMarks("a **b** `c`") === "a **b** `c`");
check("an open fence is left alone", ctx.closeOpenMarks("```py\na = b ** 2") === "```py\na = b ** 2");
h = ctx.highlightCode("s = '<b>' # it's", "python");
check("code is coloured and escaped", h === "s = <span class=\"ts\">'&lt;b&gt;'</span> <span class=\"tc\"># it's</span>");
check("unknown languages stay plain", ctx.highlightCode("if <x>", "text") === "if &lt;x&gt;");
{
  const full = "Eine Antwort, die in Klumpen kommt. ".repeat(30);
  let shown = "", ticks = 0, grows = true;
  while (shown !== full && ticks < 500) {
    const next = ctx.nextLiveText(shown, full);
    grows = grows && next.length > shown.length && full.startsWith(next);
    shown = next; ticks++;
  }
  check("streamed text catches up evenly", grows && shown === full && ticks < 40);
  check("another text replaces it at once", ctx.nextLiveText("abc", "xyz abc def") === "xyz abc def");
}

console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
