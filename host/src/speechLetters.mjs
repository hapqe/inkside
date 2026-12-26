/**
 * Letters and maths signs as the voice model should be given them, shared by the plain-text
 * pass (speechText.mjs) and the formula reader (speechMath.mjs).
 *
 * Pocket TTS cannot say a bare letter: its German model read "f von x" as something speech
 * recognition heard as "Fens" (the user heard "fef von x"). Spelled as German letter names
 * it is said right. The spellings below are the ones that came back right most often in
 * host/scripts/tts_letters_bench.py and a letter-by-letter run (Pocket TTS → Parakeet, 4 voices × 2 runs, Dec 2026);
 * see host/docs/voice-mode.md.
 */

export const DE_LETTER_NAMES = {
  A: "A", B: "Beh", C: "Zeh", D: "Deh", E: "E", F: "Eff", G: "Geh", H: "Hah", I: "I", J: "Jott", K: "Kah",
  L: "Ell", M: "Emm", N: "Enn", O: "O", P: "Peh", Q: "Kuh", R: "Err", S: "Ess", T: "Teh", U: "U", V: "Fau",
  W: "Weh", X: "Ix", Y: "Ypsilon", Z: "Zett", Ä: "Ä", Ö: "Ö", Ü: "Ü",
};

/**
 * English: the model says most letters right, but "a" as the article ("uh"). A capital "A" is
 * said as the letter (8 of 8 in the bench; "ay" came back as "i" in 6 of 8).
 */
export const EN_LETTER_NAMES = { a: "A" };

/** One Latin letter as said in that language (the letter itself when nothing is needed). */
export function letterName(c, lang) {
  if (lang === "german") return DE_LETTER_NAMES[c.toUpperCase()] || c;
  return EN_LETTER_NAMES[c] || c;
}

/** Letters spaced out: "PDF" → "Peh Deh Eff". */
export function spellLetters(letters, lang) {
  return letters.split("").map((c) => letterName(c, lang)).join(" ");
}

// Greek letters: [German, English].
const GREEK = {
  α: ["Alpha", "alpha"], β: ["Beta", "beta"], γ: ["Gamma", "gamma"], δ: ["Delta", "delta"], ε: ["Epsilon", "epsilon"],
  ϵ: ["Epsilon", "epsilon"], ζ: ["Zeta", "zeta"], η: ["Eta", "eta"], θ: ["Theta", "theta"], ϑ: ["Theta", "theta"],
  ι: ["Iota", "iota"], κ: ["Kappa", "kappa"], λ: ["Lambda", "lambda"], μ: ["Mü", "mu"], ν: ["Nü", "nu"], ξ: ["Xi", "xi"],
  π: ["Pi", "pi"], ρ: ["Rho", "rho"], σ: ["Sigma", "sigma"], ς: ["Sigma", "sigma"], τ: ["Tau", "tau"],
  υ: ["Ypsilon", "upsilon"], φ: ["Phi", "phi"], ϕ: ["Phi", "phi"], χ: ["Chi", "chi"], ψ: ["Psi", "psi"], ω: ["Omega", "omega"],
  Γ: ["groß Gamma", "capital gamma"], Δ: ["Delta", "delta"], Θ: ["groß Theta", "capital theta"], Λ: ["groß Lambda", "capital lambda"],
  Ξ: ["groß Xi", "capital xi"], Π: ["groß Pi", "capital pi"], Σ: ["groß Sigma", "capital sigma"], Φ: ["groß Phi", "capital phi"],
  Ψ: ["groß Psi", "capital psi"], Ω: ["Omega", "omega"],
};

/**
 * The German model's reading of Greek names: "Mü", "Nü" (not "Mu"/"Nu"), "Ypsilon"; the rest
 * as written. Used for \mu etc. in formulas too.
 */
export function greekName(name, lang) {
  const n = name.toLowerCase();
  if (lang !== "german") return n === "upsilon" ? "upsilon" : n;
  if (n === "mu") return "Mü";
  if (n === "nu") return "Nü";
  if (n === "upsilon") return "Ypsilon";
  return n[0].toUpperCase() + n.slice(1);
}

// Signs that turn up in plain text (not in $…$): [German, English], said with spaces around.
const SIGNS = {
  "∞": ["unendlich", "infinity"], "√": ["Wurzel aus", "the square root of"], "∑": ["die Summe", "the sum"],
  "∫": ["das Integral", "the integral"], "∂": ["partiell", "partial"], "∇": ["Nabla", "nabla"],
  "∈": ["in", "in"], "∉": ["nicht in", "not in"], "⊆": ["Teilmenge von", "a subset of"], "⊂": ["echte Teilmenge von", "a proper subset of"],
  "⊇": ["Obermenge von", "a superset of"], "⊃": ["Obermenge von", "a superset of"], "∪": ["vereinigt", "union"],
  "∩": ["geschnitten", "intersect"], "∖": ["ohne", "minus"], "∅": ["leere Menge", "the empty set"],
  "∀": ["für alle", "for all"], "∃": ["es gibt", "there exists"], "∄": ["es gibt kein", "there is no"],
  "¬": ["nicht", "not"], "∧": ["und", "and"], "∨": ["oder", "or"], "⇒": ["daraus folgt", "implies"],
  "⟹": ["daraus folgt", "implies"], "⇔": ["genau dann, wenn", "if and only if"], "⟺": ["genau dann, wenn", "if and only if"],
  "↦": ["wird abgebildet auf", "maps to"], "≈": ["ungefähr gleich", "is approximately"], "≡": ["äquivalent zu", "is equivalent to"],
  "∝": ["proportional zu", "is proportional to"], "±": ["plus minus", "plus or minus"], "∓": ["minus plus", "minus or plus"],
  "·": ["mal", "times"], "×": ["mal", "times"], "÷": ["geteilt durch", "divided by"], "∘": ["verknüpft mit", "composed with"],
  "⊕": ["direkte Summe", "direct sum"], "⊗": ["Tensor", "tensor"], "⊥": ["senkrecht auf", "perpendicular to"],
  "∥": ["parallel zu", "parallel to"], "∠": ["Winkel", "angle"], "ℝ": ["Err", "R"], "ℕ": ["Enn", "N"], "ℤ": ["Zett", "Z"],
  "ℚ": ["Kuh", "Q"], "ℂ": ["Zeh", "C"], "ħ": ["Hah quer", "h bar"], "⟨": ["", ""], "⟩": ["", ""],
};
const GREEK_RE = new RegExp(`[${Object.keys(GREEK).join("")}]`, "gu");
const SIGN_RE = new RegExp(`\\s*[${Object.keys(SIGNS).join("")}]\\s*`, "gu");

/** Greek letters and maths signs in plain text → words in that language. */
export function mathSignsToWords(t, lang) {
  const L = lang === "german" ? 0 : 1;
  return t
    .replace(GREEK_RE, (c) => ` ${GREEK[c][L]} `)
    .replace(SIGN_RE, (m) => {
      const w = SIGNS[m.trim()][L];
      return w ? ` ${w} ` : " ";
    });
}
