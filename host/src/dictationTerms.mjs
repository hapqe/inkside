/**
 * Dictation words: names and terms the speech model should hear (Inkside, Quick Sort, …).
 *
 * Two things make them come out right:
 *  1. The worker boosts them while decoding (parakeet-mlx beam search with a word booster;
 *     Whisper gets them as its initial prompt), so "Quick Sort" wins over "quick sword".
 *  2. A pass over the finished text replaces what the model is known to hear instead
 *     ("heard as", e.g. "quick short") and puts every term in its own spelling
 *     ("ink side", "inkside" → "Inkside").
 *
 * Kept per computer in <workspace>/.canvas/dictation-terms.json:
 *   { "terms": [ { "term": "Quick Sort", "heard": ["quick sword", "quick short"] }, … ] }
 * Until someone edits the list, DEFAULT_TERMS apply.
 */
import fs from "node:fs";
import path from "node:path";

export const DEFAULT_TERMS = [
  { term: "Inkside", heard: [] },
  { term: "Quick Sort", heard: ["quick sword", "quick short"] },
];

export const MAX_TERMS = 200;
const MAX_LEN = 60;

function clean(s) {
  return String(s ?? "").replace(/\s+/g, " ").trim().slice(0, MAX_LEN);
}

/** A list from anything a device sends; drops empties and duplicates (case-insensitive). */
export function normalizeTerms(list) {
  const out = [];
  const seen = new Set();
  for (const raw of Array.isArray(list) ? list : []) {
    const entry = typeof raw === "string" ? parseTermLine(raw) : raw;
    const term = clean(entry?.term);
    if (!term || seen.has(term.toLowerCase())) continue;
    seen.add(term.toLowerCase());
    const heard = [];
    const seenHeard = new Set([term.toLowerCase()]);
    for (const h of Array.isArray(entry.heard) ? entry.heard : []) {
      const c = clean(h);
      if (c && !seenHeard.has(c.toLowerCase())) {
        seenHeard.add(c.toLowerCase());
        heard.push(c);
      }
    }
    out.push({ term, heard: heard.slice(0, 20) });
    if (out.length >= MAX_TERMS) break;
  }
  return out;
}

/** "Quick Sort = quick sword, quick short" → { term, heard }. */
export function parseTermLine(line) {
  const s = String(line ?? "");
  const eq = s.indexOf("=");
  if (eq < 0) return { term: clean(s), heard: [] };
  return {
    term: clean(s.slice(0, eq)),
    heard: s.slice(eq + 1).split(",").map(clean).filter(Boolean),
  };
}

export class DictationTerms {
  constructor(workspace, { writeFileAtomic, workspaceReal } = {}) {
    this.file = path.join(workspace, ".canvas", "dictation-terms.json");
    this.writeFileAtomic = writeFileAtomic;
    this.workspaceReal = workspaceReal;
    this.cache = null;
    this.mtime = -1;
  }

  /** The current list (re-read when the file changed, e.g. synced or edited by hand). */
  list() {
    let st = null;
    try {
      st = fs.statSync(this.file);
    } catch {
      return DEFAULT_TERMS.map((t) => ({ ...t, heard: [...t.heard] }));
    }
    if (this.cache && st.mtimeMs === this.mtime) return this.cache;
    try {
      const data = JSON.parse(fs.readFileSync(this.file, "utf8"));
      this.cache = normalizeTerms(data?.terms);
    } catch {
      this.cache = DEFAULT_TERMS.map((t) => ({ ...t, heard: [...t.heard] }));
    }
    this.mtime = st.mtimeMs;
    return this.cache;
  }

  async save(list) {
    const terms = normalizeTerms(list);
    await fs.promises.mkdir(path.dirname(this.file), { recursive: true });
    const body = JSON.stringify({ terms }, null, 2) + "\n";
    if (this.writeFileAtomic) await this.writeFileAtomic(this.file, body, this.workspaceReal);
    else await fs.promises.writeFile(this.file, body);
    this.cache = null;
    return this.list();
  }
}

function escapeRe(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

// Letters and digits of any script count as part of a word (umlauts too).
const WB_START = "(?<![\\p{L}\\p{N}])";
const WB_END = "(?![\\p{L}\\p{N}])";

/** A phrase matched case-insensitively, any run of spaces/hyphens between its words. */
function phrasePattern(phrase) {
  return phrase.split(/[\s-]+/).filter(Boolean).map(escapeRe).join("[\\s-]+");
}

/**
 * A term as the model may split it: "ink side", "ink-side", "Quick  sort". Between any
 * two letters of a word there may be one space or hyphen; between words, any run of them.
 */
function termPattern(term) {
  return term
    .split(/[\s-]+/)
    .filter(Boolean)
    .map((w) => [...w].map(escapeRe).join("[\\s-]?"))
    .join("[\\s-]+");
}

/** The text with known mishearings replaced and every term in its own spelling. */
export function correctTranscript(text, terms) {
  let out = String(text ?? "");
  if (!out || !terms?.length) return out;
  // Longest first, so "quick short" is not half-eaten by a shorter alias.
  const heard = [];
  for (const t of terms) for (const h of t.heard || []) heard.push([h, t.term]);
  heard.sort((a, b) => b[0].length - a[0].length);
  for (const [h, term] of heard) {
    out = out.replace(new RegExp(WB_START + phrasePattern(h) + WB_END, "giu"), term);
  }
  const byLength = [...terms].sort((a, b) => b.term.length - a.term.length);
  for (const t of byLength) {
    out = out.replace(new RegExp(WB_START + termPattern(t.term) + WB_END, "giu"), t.term);
  }
  return out;
}
