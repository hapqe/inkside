/**
 * The "ask" extension: a handwritten question read by the magic button is answered here, to be
 * spoken on the device. The magic reader only reads the question; the answer is written here.
 */
export const ASK_SYSTEM_PROMPT =
  "You answer one question a university student wrote by hand. Your answer is only spoken aloud, never shown " +
  "on a page: answer in the question's language, in one to three short sentences of plain spoken words, the " +
  "answer first. No LaTeX, no Markdown, no symbols, no links: say maths in words. You have no tools; if it " +
  "needs current information or their files, say so in one sentence. " +
  "If the answer to it is a yes or a no (also: right or wrong, true or false), put a first line before the spoken words " +
  "with nothing but YES or NO, in English; the answer itself starts on the next line. For \"2 + 2 = 5?\" that line is NO. " +
  "Without a clear yes or no there is no such line.";

/** The reply's words, and "yes" or "no" when its first line says so (the pen's LED shows that). */
export function splitVerdict(reply) {
  const text = String(reply || "").trim();
  const m = text.match(/^[*_"'\[]*(YES|NO)[*_"'\].:]*[ \t]*(?:\n+|$)/);
  if (!m) return { text, verdict: "" };
  return { text: text.slice(m[0].length).trim() || (m[1] === "YES" ? "Ja." : "Nein."), verdict: m[1].toLowerCase() };
}

export const ASK_MAX_QUESTION = 600;

export function isAsk(result) {
  return result?.kind === "ext" && result.extension === "ask" && result.action === "answer";
}

/**
 * The action's arguments with the answer in them, and `verdict` ("yes" or "no") when it is one of the two.
 * @param {string} question
 * @param {{ answer: (q: string) => Promise<string> }} deps
 */
export async function answerAsk(question, { answer }) {
  const q = String(question || "").trim().slice(0, ASK_MAX_QUESTION);
  if (!q) throw new Error("no question could be read");
  const { text, verdict } = splitVerdict(await answer(q));
  if (!text) throw new Error("no answer");
  return { question: q, answer: text, ...(verdict ? { verdict } : {}) };
}
