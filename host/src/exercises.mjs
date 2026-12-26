/**
 * The exercises of a PDF, cut out of its text once and kept ready for the agent.
 *
 * A worksheet's tasks start with a heading ("Aufgabe 3", "Exercise 2.1", "Problem 4
 * (5 points)"). Each exercise is the text from its heading to the next one, with the
 * page it starts on. The agent gets them as plain text — in the prompt when the
 * student names one, by label through mcp__docs__exercise otherwise — so it never
 * reads or parses the PDF itself to find a task.
 */
import { pageText } from "./pdfTools.mjs";

const KEYWORDS =
  "Übungsaufgabe|Hausaufgabe|Präsenzaufgabe|Tutoriumsaufgabe|Zusatzaufgabe|Bonusaufgabe|Programmieraufgabe|" +
  "Aufgabe|Übung|Exercise|Exercice|Problem|Task|Question|Frage";
// Headings are matched case-sensitively (so "sei" after a number reads as prose), in
// Title and UPPER case.
const HEAD_WORDS = KEYWORDS.split("|").flatMap((w) => [w, w.toUpperCase()]).join("|");
const NUM = "([A-Z]?\\d+(?:[.\\-]\\d+)*[a-z]?)";
// "Aufgabe 3", "Exercise 2.1:", "Problem 4 (5 points)" — not "Problem 3 shows that …".
const HEAD = new RegExp(`^[\\s*#•–-]*(${HEAD_WORDS})\\s*(?:Nr\\.?\\s*)?${NUM}(?=$|\\s*[:.)(\\-–—*]|\\s+[^a-zäöüß\\s])`, "u");
// "3. Aufgabe (4 Punkte)"
const HEAD_NUM_FIRST = new RegExp(`^[\\s*#•–-]*(\\d+)\\.\\s*(${HEAD_WORDS})(?![\\wäöüß])`, "u");

/** Characters kept per exercise; a longer one is cut and says so. */
const MAX_TEXT = 4_000;

/**
 * Exercises in a document's page texts: `[{ label, num, page, text }]`, in order.
 * `num` is the lower-cased number used to match the student's "3b" or "Aufgabe 3".
 */
export function findExercises(pageTexts) {
  const out = [];
  let cur = null;
  const close = () => {
    if (!cur) return;
    let t = cur.lines.join("\n").replace(/\n{3,}/g, "\n\n").trim();
    if (t.length > MAX_TEXT) t = `${t.slice(0, MAX_TEXT)}\n… (cut; the rest is on the following page)`;
    out.push({ label: cur.label, num: cur.num, page: cur.page, text: t });
    cur = null;
  };
  pageTexts.forEach((pt, i) => {
    for (const line of String(pt || "").split("\n")) {
      let m = HEAD.exec(line);
      let label = null;
      let num = null;
      if (m) {
        num = m[2];
        label = `${m[1]} ${m[2]}`;
      } else if ((m = HEAD_NUM_FIRST.exec(line))) {
        num = m[1];
        label = `${m[2]} ${m[1]}`;
      }
      if (label) {
        close();
        cur = { label: label.replace(/\s+/g, " "), num: num.toLowerCase().replace(/[.\-]$/, ""), page: i + 1, lines: [line.trim()] };
      } else if (cur) {
        cur.lines.push(line);
      }
    }
  });
  close();
  // The same label twice (two sheets in one file): tell them apart by page.
  const seen = new Map();
  for (const e of out) seen.set(e.label, (seen.get(e.label) || 0) + 1);
  for (const e of out) if (seen.get(e.label) > 1) e.label = `${e.label} (p. ${e.page})`;
  return out;
}

/** Exercises are cut once per extracted text: the page array is the cache key. */
const memo = new WeakMap();

/** The exercises of the PDF at `abs`, from the PDF index's cached text. */
export async function exercisesOf(pdfIndex, abs) {
  if (!/\.pdf$/i.test(String(abs || ""))) return [];
  let pages;
  try {
    pages = await pdfIndex.pages(abs);
  } catch {
    return [];
  }
  let ex = memo.get(pages);
  if (!ex) {
    ex = findExercises(pages.map(pageText));
    memo.set(pages, ex);
  }
  return ex;
}

/**
 * Exercise numbers a message names: "Aufgabe 3", "exercise 2.1", "Nr. 4", "3b",
 * "2.1c". A bare number only counts with a word that says it is an exercise.
 */
export function mentionedNumbers(message) {
  const msg = String(message || "");
  const nums = new Set();
  const kw = new RegExp(`(?:${KEYWORDS}|aufg\\.?|ex\\.?|nr\\.?|no\\.?|#)\\s*${NUM}`, "giu");
  for (const m of msg.matchAll(kw)) nums.add(baseNum(m[1]));
  // "3b", "2.1", "2.1c" on their own.
  for (const m of msg.matchAll(/(?<![\w.,])(\d+(?:\.\d+)+[a-z]?|\d+[a-z])(?![\w.,])/giu)) nums.add(baseNum(m[1]));
  return [...nums].filter(Boolean);
}

/** "3b" → "3", "2.1c" → "2.1", "A1" → "a1". */
function baseNum(n) {
  const s = String(n || "").toLowerCase();
  return /\d[a-z]$/.test(s) ? s.slice(0, -1) : s;
}

/** The exercises of `list` whose number the student named. */
export function pickExercises(list, nums) {
  if (!nums.length) return [];
  return list.filter((e) => nums.includes(e.num) || nums.includes(baseNum(e.num)));
}

/** One line listing a document's exercises, for the prompt. */
export function exerciseIndexLine(doc, list, max = 40) {
  if (!list.length) return null;
  const shown = list.slice(0, max).map((e) => `${e.label} (p. ${e.page})`);
  return `Exercises in ${doc}: ${shown.join(", ")}${list.length > max ? `, … ${list.length - max} more` : ""}.`;
}

/** Exercises as prompt text, verbatim. */
export function formatExercises(doc, list) {
  return list.map((e) => `----- ${e.label} — ${doc}, p. ${e.page} -----\n${e.text}`).join("\n\n");
}
