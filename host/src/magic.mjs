/**
 * The magic brush: handwriting that acts as code. The app groups magic-brush strokes into
 * blocks and sends each new block as a picture whose ink colour is its role; the model
 * turns it into Julia, and the page's blocks then run in order in one Julia session, so a
 * block can use what earlier ones defined.
 *
 * Roles (the colours the app draws the picture with, whatever the theme shows):
 * - math (blue): mathematical notation — Σ, ∏, fractions, [a, b] as a range
 * - eval (red): an expression whose value is shown, e.g. f(2)
 * - code (green): programming syntax — [1, 2, 3] is an array
 */
import crypto from "node:crypto";
import fsp from "node:fs/promises";
import path from "node:path";

export const MAGIC_SYSTEM_PROMPT = `You turn handwriting into Julia code. Each picture is one block of handwriting from a canvas, on white. The ink colour tells what the writing means:

- BLUE ink is mathematical notation. Write the Julia that computes it:
  Σ with limits → sum(... for i in a:b); ∏ → prod(...); fractions → /; xⁿ → x^n; √x → sqrt(x);
  |x| → abs(x); n! → factorial(n); implicit multiplication 2x → 2x; x ∈ S → x in S;
  square brackets [a, b] are a closed range → a:b; f(n) = … defines a function → f(n) = …;
  x = … (not a function) assigns a variable; π → pi, e → ℯ (exp(1)).
- RED ink is an evaluation: an expression whose value should be shown, e.g. f(2) → f(2).
- GREEN ink is programming syntax and means what it means in code: [1, 2, 3] is a Vector,
  = assigns, (a, b) is a tuple, ranges written as a:b, function calls, indexing x[i], etc.

One block can mix colours: e.g. a red f(2) means "show f(2)"; a green [1, 2, 3] inside blue
math is an array literal while a blue [1, 3] is the range 1:3.

Names defined in earlier blocks of the page are in scope; their Julia is given for reference.
Use single-letter names exactly as written. Prefer plain, readable Julia (one statement per line).

Reply with JSON only, no prose and no code fence:
{"code": "<the Julia>", "evaluate": <true if the block has red ink (its last line's value is shown), else false>, "reading": "<what you read, in plain text with Unicode math>"}
If nothing in the picture is legible, reply {"code": "", "evaluate": false, "reading": ""}.`;

/**
 * The selection's magic button: one picture of circled handwriting, no ink colours to go by.
 * The model works out what is wanted and names it as an action ("kind"). Only "calc" exists
 * so far; new actions are added here and in the app's InkMagic.
 */
export const MAGIC_AUTO_SYSTEM_PROMPT = `You are the magic button of a handwriting notes app. The picture is handwriting the user circled on their page, drawn on white. They pressed one button that should do the obvious useful thing with it. Work out what they most likely want and answer with exactly one action.

Actions:

- "calc": the writing is something to work out. Arithmetic or an expression (with or without a trailing "="), a sum, product, fraction, root, power, factorial, a definition followed by something to evaluate, or an equation to solve for its one unknown.
  Write Julia whose last line's value is the answer. Notation: Σ with limits → sum(... for i in a:b); ∏ → prod(...); fractions → /; xⁿ → x^n; √x → sqrt(x); |x| → abs(x); n! → factorial(n); implicit multiplication 2x → 2x; π → pi; e → ℯ. Plain, readable Julia without packages, one statement per line. Prefer exact results where they are natural (integers stay integers); round nothing yourself.
  "lead" is what is written before the value on the page: "= " for an expression; for an equation solved for x, "x = " (then the last line's value is the solution; several solutions as a tuple).

- "none": there is nothing to work out: ordinary notes, a heading, a drawing, or nothing legible. Say in "note", in a few plain words, what you see (e.g. "Just a note, nothing to calculate").

Reply with JSON only, no prose and no code fence. For "calc" and "none":
{"kind": "calc", "code": "<the Julia>", "lead": "= ", "reading": "<what you read, plain text with Unicode math>"}
{"kind": "none", "note": "<a few words>", "reading": "<what you read>"}`;

/** The user message for the magic button's picture. */
export const MAGIC_AUTO_PROMPT = "Here is what I circled.";

/**
 * The same with a second picture: the whole page the circled writing is on. The app sends it
 * only when an installed extension has an action that reads the page (`"page": true`).
 */
export const MAGIC_AUTO_PAGE_PROMPT =
  "The first picture is what I circled. The second is the whole page it is on (the document with all my handwriting), " +
  "for an action that works on what is on the page: fill its arguments from the page as its description says. " +
  "What I want is what I circled; the page alone asks for nothing.";

/**
 * For a double tap with the smartpen on paper (the app's NeoPenMagic): nothing is circled, the
 * picture shows the paper around the tap with a ring where it was. {@code page}: the whole page
 * comes along as a second picture.
 */
export function magicTapPrompt(page) {
  return (
    "This time nothing is circled. I write on paper with a smartpen and double-tapped on something with it: " +
    "the orange ring (not part of the writing) marks where. " +
    (page
      ? "The first picture is the paper around the tap, the second the whole page with the same ring. "
      : "The picture is the paper around the tap. ") +
    "My handwriting is blue; anything else is printed, and I may have tapped on that too. " +
    "What I want is the one thing I tapped on. Take it whole: the ring may sit on any part of it, a word or drawing that says " +
    "what it is may stand before, above or below it, and a text may run over several lines. " +
    "Take nothing else: other sums, wishes or notes around it are not meant, and the page alone asks for nothing. " +
    "If the ring is on ordinary notes, the answer is \"none\"."
  );
}

/**
 * The JSON object in a model's reply: the whole text from the first "{" to the last "}" when that
 * parses, else the first balanced {...} that does (prose around the answer may hold braces of its
 * own, "the set {a, b}"). Null when there is none.
 */
function replyObject(s) {
  const start = s.indexOf("{");
  const end = s.lastIndexOf("}");
  if (start < 0 || end <= start) return null;
  try {
    const o = JSON.parse(s.slice(start, end + 1));
    if (o && typeof o === "object" && !Array.isArray(o)) return o;
  } catch {
    // look closer
  }
  for (let i = start; i >= 0 && i < s.length; i = s.indexOf("{", i + 1)) {
    let depth = 0;
    let inString = false;
    for (let j = i; j < s.length; j++) {
      const c = s[j];
      if (inString) {
        if (c === "\\") j++;
        else if (c === '"') inString = false;
      } else if (c === '"') inString = true;
      else if (c === "{") depth++;
      else if (c === "}" && --depth === 0) {
        try {
          const o = JSON.parse(s.slice(i, j + 1));
          if (o && typeof o === "object") return o;
        } catch {
          // not this one
        }
        break;
      }
    }
  }
  return null;
}

/**
 * The magic button's reply as {kind, code, evaluate, lead, note, reading}. {@code pickExt}
 * checks an "ext" reply against the installed extensions and answers {extension, action, args}.
 */
export function parseMagicAutoReply(text, pickExt = null) {
  const s = String(text || "").trim();
  let o = replyObject(s);
  if (!o) {
    // No JSON after all: a bare fence is still a calculation.
    const fence = s.match(/```(?:julia)?\s*\n([\s\S]*?)```/);
    o = fence ? { kind: "calc", code: fence[1] } : { kind: "none" };
  }
  const reading = String(o.reading || "").trim();
  const ext = o.kind === "ext" && pickExt ? pickExt(o) : null;
  if (ext) return { kind: "ext", code: "", evaluate: false, lead: "", note: "", reading, ...ext };
  const code = String(o.code || "").trim();
  const kind = o.kind === "calc" && code ? "calc" : "none";
  return {
    kind,
    code: kind === "calc" ? code : "",
    evaluate: kind === "calc",
    lead: kind === "calc" ? String(o.lead ?? "= ").slice(0, 24) || "= " : "",
    note: kind === "none" ? String(o.note || "").trim().slice(0, 160) : "",
    reading,
  };
}

/** The user message for one block: the earlier blocks' Julia, then the picture. */
export function magicPrompt(earlierCode) {
  const ctx = earlierCode.filter((c) => c && c.trim()).join("\n");
  return ctx
    ? `Earlier blocks on this page, already in Julia:\n${ctx}\n\nTranslate the block in the picture.`
    : "Translate the block in the picture.";
}

/** The model's reply as {code, evaluate, reading}; tolerant of a fence or stray prose. */
export function parseMagicReply(text) {
  const s = String(text || "").trim();
  const o = replyObject(s);
  if (o) {
    return {
      code: String(o.code || "").trim(),
      evaluate: !!o.evaluate,
      reading: String(o.reading || "").trim(),
    };
  }
  const fence = s.match(/```(?:julia)?\s*\n([\s\S]*?)```/);
  return { code: fence ? fence[1].trim() : "", evaluate: false, reading: "" };
}

/** Separates blocks on the runner's stdin; never in source text the model writes. */
const BLOCK_SEP = "\u001e";
/** Starts a block's report on the runner's stdout. */
const MARK = "\u001d";

/**
 * Runs the blocks (read from stdin, separated by BLOCK_SEP) in one session, in order.
 * For each it prints MARK + "i ok" and the value's display, or MARK + "i err" and the error.
 */
export const JULIA_RUNNER = `
const SEP = '\\u1e'
const MARK = "\\u1d"
const INLINE = "\\u1f"
blocks = split(read(stdin, String), SEP)
for (i, code) in enumerate(blocks)
    try
        # What a block prints itself is not its value, and would land in the previous block's
        # report (its marker comes after it runs): only the value is shown.
        v = redirect_stdout(devnull) do
            Base.invokelatest(include_string, Main, String(code), "block$i")
        end
        print(MARK, i, " ok\\n")
        if v !== nothing
            Base.invokelatest(show, IOContext(stdout, :limit => true), MIME"text/plain"(), v)
            print(INLINE)
            # A definition's value (the function itself) is nothing to show beside it.
            v isa Function || Base.invokelatest(show, IOContext(stdout, :limit => true, :compact => true), v)
        end
        print("\\n")
    catch e
        print(MARK, i, " err\\n")
        Base.invokelatest(showerror, IOContext(stdout, :limit => true), e)
        print("\\n")
    end
    flush(stdout)
end
`;

export function juliaInput(codes) {
  return codes.map((c) => String(c || "").replaceAll(BLOCK_SEP, "")).join(BLOCK_SEP);
}

/** Between a value's full display and its one-line form. */
const INLINE = "\u001f";

/** The runner's stdout as [{value, inline, error}] by block index (0-based). */
export function parseJuliaOutput(stdout, count) {
  const out = Array.from({ length: count }, () => ({ value: "", inline: "", error: "" }));
  const parts = String(stdout || "").split(MARK);
  for (const part of parts.slice(1)) {
    const nl = part.indexOf("\n");
    const head = (nl < 0 ? part : part.slice(0, nl)).trim();
    const body = (nl < 0 ? "" : part.slice(nl + 1)).replace(/\n+$/, "");
    const m = head.match(/^(\d+) (ok|err)$/);
    if (!m) continue;
    const i = Number(m[1]) - 1;
    if (i < 0 || i >= count) continue;
    if (m[2] === "ok") {
      const cut = body.indexOf(INLINE);
      out[i].value = cut < 0 ? body : body.slice(0, cut);
      out[i].inline = cut < 0 ? "" : body.slice(cut + 1).replace(/\s*\n\s*/g, " ");
    } else {
      out[i].error = body;
    }
  }
  return out;
}

/** Translations by picture, kept on disk: the same block never costs a second call. */
export class MagicCache {
  constructor(file, max = 2000) {
    this.file = file;
    this.max = max;
    this.map = null;
    this.saving = null;
  }

  static key(imageB64) {
    return crypto.createHash("sha256").update(String(imageB64)).digest("hex");
  }

  async load() {
    if (this.map) return this.map;
    this.map = new Map();
    try {
      const o = JSON.parse(await fsp.readFile(this.file, "utf8"));
      for (const [k, v] of Object.entries(o)) this.map.set(k, v);
    } catch {
      // first use
    }
    return this.map;
  }

  async get(key) {
    return (await this.load()).get(key) || null;
  }

  async set(key, value) {
    const map = await this.load();
    map.delete(key);
    map.set(key, value);
    while (map.size > this.max) map.delete(map.keys().next().value);
    // One write at a time: blocks of a page are translated in parallel.
    const write = async () => {
      await fsp.mkdir(path.dirname(this.file), { recursive: true });
      const tmp = `${this.file}.${process.pid}.${crypto.randomUUID()}.tmp`;
      await fsp.writeFile(tmp, JSON.stringify(Object.fromEntries(map)));
      await fsp.rename(tmp, this.file);
    };
    this.saving = (this.saving || Promise.resolve()).then(write, write);
    await this.saving;
  }
}
