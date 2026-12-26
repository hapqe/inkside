// Voice mode's text preparation (no model needed): node scripts/test_tts.mjs
import assert from "node:assert/strict";
import { speakableText, speechSegments, detectLanguage } from "../src/tts.mjs";

const md = `## Was ich geändert habe

Die Datei \`server.mjs\` wird jetzt **neu geladen**, siehe [Doku](https://x.y/z).

- Erster Punkt
- Zweiter Punkt → fertig ✅

\`\`\`js
console.log("never read");
\`\`\`

Formel $x^2$ und https://example.com Ende.

OK.

Here is a short summary in English: the build passes and the APK is installed on the tablet.`;

const t = speakableText(md);
assert.ok(!t.includes("console.log"), "code blocks are not read");
assert.ok(!t.includes("https://"), "URLs are not read");
assert.ok(!t.includes("**") && !t.includes("`") && !t.includes("#"), "Markdown marks go");
assert.ok(t.includes("Was ich geändert habe."), "a heading ends its sentence");
assert.ok(t.includes("Erster Punkt. Zweiter Punkt, fertig."), "list items end their sentence");
assert.ok(t.includes("siehe Doku."), "links keep their words");

const segs = speechSegments(md);
assert.equal(segs[0].lang, "german");
assert.equal(segs.at(-1).lang, "english");
assert.ok(!segs.some((s) => s.text === "OK."), "a lone OK. joins its neighbours");

assert.equal(detectLanguage("Sure, I will look at it now."), "english");
assert.equal(detectLanguage("Klar, ich schaue es mir jetzt an."), "german");
assert.deepEqual(speechSegments("```\nonly code\n```"), []);
assert.ok(speechSegments("x ".repeat(5000) + ".").reduce((n, s) => n + s.text.length, 0) <= 6000);

console.log("tts: ok");

// Maths said in words: no bare letter reaches the German model ("f von x" came out as "fef von x").
const de = (s) => speechSegments(s).map((x) => x.text).join(" ");
assert.equal(de("Die Funktion f von x ist stetig, und g ist es auch."), "Die Funktion Eff von Ix ist stetig, und Geh ist es auch.");
assert.equal(de("Die Funktion f(x) ist stetig."), "Die Funktion Eff von Ix ist stetig.");
assert.equal(de("Dann ist f'(x) positiv, aber f'' nicht. Das geht's."), "Dann ist Eff Strich von Ix positiv, aber Eff zwei Strich nicht. Das geht's.");
assert.equal(de("Wir leiten $f'(x)=2x$ ab."), "Wir leiten Eff Strich von Ix gleich zwei Ix ab.");
assert.equal(de("Also gilt $aRb$ und aRb."), "Also gilt A Err Beh und A Err Beh.");
assert.equal(de("Der Kern ist die $x$-Achse und x² ≥ 0 für alle x ∈ ℝ."), "Der Kern ist die Ix-Achse und Ix Quadrat größer gleich null für alle Ix in Err.");
assert.equal(de("Die Skizze für (b) kommt rechts, λ ist ein Eigenwert, $\\mu$ der Mittelwert."), "Die Skizze für (Beh) kommt rechts, Lambda ist ein Eigenwert, Mü der Mittelwert.");
assert.equal(de("Ich kaufe ein T-Shirt."), "Ich kaufe ein T-Shirt.");
// A sentence of letters and German words stays German ("a", "in" are not English here).
assert.deepEqual(speechSegments("Gut.\n\na R b und a gleich b.\n\nu liegt in V_1, minus u in V_2 — ein Widerspruch.").map((x) => x.lang), ["german"]);
// English: "a" as a letter is "A"; "by", "my", "why" are words, not letters.
assert.equal(speechSegments("Let a be a number, so f(x) = a plus b. Why? Move it by delta x.")[0].text,
  "Let A be a number, so f of x equals A plus b. Why? Move it by delta x.");
console.log("tts maths: ok");
