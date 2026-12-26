import { greekName, letterName } from "./speechLetters.mjs";

/**
 * Inline LaTeX read aloud: "v\ne0" → "Fau ungleich null", "\binom{n}{k}" → "En über Ka".
 * Numbers are left as digits (the language's number pass writes them out afterwards).
 * Returns null when the formula is too long or too unusual to be worth hearing.
 */

const GREEK = ["alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta", "theta", "vartheta", "iota",
  "kappa", "lambda", "mu", "nu", "xi", "pi", "rho", "sigma", "tau", "upsilon", "phi", "varphi", "chi", "psi", "omega"];

// command → [German, English]
const WORDS = {
  ne: ["ungleich", "is not equal to"], neq: ["ungleich", "is not equal to"],
  le: ["kleiner gleich", "is at most"], leq: ["kleiner gleich", "is at most"],
  ge: ["größer gleich", "is at least"], geq: ["größer gleich", "is at least"],
  lt: ["kleiner als", "is less than"], gt: ["größer als", "is greater than"],
  approx: ["ungefähr", "is approximately"], sim: ["ähnlich", "similar to"], equiv: ["äquivalent zu", "is equivalent to"],
  cong: ["kongruent zu", "is congruent to"], propto: ["proportional zu", "is proportional to"],
  in: ["in", "in"], notin: ["nicht in", "not in"], ni: ["enthält", "contains"],
  subset: ["echte Teilmenge von", "a proper subset of"], subseteq: ["Teilmenge von", "a subset of"],
  supset: ["Obermenge von", "a superset of"], supseteq: ["Obermenge von", "a superset of"],
  cup: ["vereinigt", "union"], cap: ["geschnitten", "intersect"], setminus: ["ohne", "minus"],
  emptyset: ["leere Menge", "the empty set"], varnothing: ["leere Menge", "the empty set"],
  to: ["nach", "to"], rightarrow: ["nach", "to"], mapsto: ["wird abgebildet auf", "maps to"],
  Rightarrow: ["daraus folgt", "implies"], implies: ["daraus folgt", "implies"], Leftarrow: ["folgt aus", "follows from"],
  iff: ["genau dann, wenn", "if and only if"], Leftrightarrow: ["genau dann, wenn", "if and only if"],
  leftrightarrow: ["genau dann, wenn", "if and only if"],
  wedge: ["und", "and"], land: ["und", "and"], vee: ["oder", "or"], lor: ["oder", "or"],
  neg: ["nicht", "not"], lnot: ["nicht", "not"], forall: ["für alle", "for all"], exists: ["es gibt", "there exists"],
  cdot: ["mal", "times"], times: ["mal", "times"], ast: ["Stern", "star"], star: ["Stern", "star"],
  circ: ["verknüpft mit", "composed with"], oplus: ["direkte Summe", "direct sum"], otimes: ["Tensor", "tensor"],
  pm: ["plus minus", "plus or minus"], mp: ["minus plus", "minus or plus"], div: ["geteilt durch", "divided by"],
  mid: ["teilt", "divides"], nmid: ["teilt nicht", "does not divide"], bmod: ["modulo", "mod"], mod: ["modulo", "mod"],
  infty: ["unendlich", "infinity"], partial: ["partiell", "partial"], nabla: ["Nabla", "nabla"],
  sum: ["die Summe", "the sum"], prod: ["das Produkt", "the product"], int: ["das Integral", "the integral"],
  lim: ["der Limes", "the limit"], sup: ["Supremum", "supremum"], inf: ["Infimum", "infimum"],
  max: ["Maximum", "max"], min: ["Minimum", "min"], log: ["Logarithmus", "log"], ln: ["natürlicher Logarithmus", "ln"],
  exp: ["Exponential", "exp"], sin: ["Sinus", "sine"], cos: ["Kosinus", "cosine"], tan: ["Tangens", "tangent"],
  det: ["Determinante", "determinant"], dim: ["Dimension", "dimension"], ker: ["Kern", "kernel"], deg: ["Grad", "degree"],
  gcd: ["ggT", "gcd"], rank: ["Rang", "rank"], tr: ["Spur", "trace"], im: ["Bild", "image"], span: ["Spann", "span"],
  dots: ["bis", "through"], ldots: ["bis", "through"], cdots: ["bis", "through"], vdots: ["bis", "through"],
  lightning: ["Widerspruch", "contradiction"], preceq: ["vor oder gleich", "precedes or equals"], prec: ["vor", "precedes"],
  succeq: ["nach oder gleich", "succeeds or equals"], succ: ["nach", "succeeds"],
  perp: ["senkrecht auf", "perpendicular to"], parallel: ["parallel zu", "parallel to"],
  angle: ["Winkel", "angle"], triangle: ["Dreieck", "triangle"], dagger: ["Dagger", "dagger"],
  hbar: ["Ha quer", "h bar"], ell: ["El", "ell"], top: ["transponiert", "transposed"],
  langle: ["Skalarprodukt von", "the inner product of"], rangle: ["", ""],
  lfloor: ["abgerundet", "the floor of"], rfloor: ["", ""], lceil: ["aufgerundet", "the ceiling of"], rceil: ["", ""],
  lvert: ["Betrag von", "the absolute value of"], rvert: ["", ""], vert: ["", ""], "|": ["Norm von", "the norm of"],
  lVert: ["Norm von", "the norm of"], rVert: ["", ""], qed: ["", ""], square: ["", ""], blacksquare: ["", ""],
};
// Commands that only change the look; their argument is read as it is.
const STYLE = new Set(["mathbb", "mathrm", "mathcal", "mathbf", "mathit", "mathsf", "mathtt", "mathfrak", "boldsymbol",
  "textbf", "textit", "textrm", "texttt", "emph", "mbox", "operatorname", "text"]);
const SKIP = new Set(["left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr", "displaystyle",
  "textstyle", "quad", "qquad", "limits", "nolimits", "middle", ",", ";", ":", "!", " ", "phantom"]);
// Accents: [German after, English before/after]
const ACCENT = {
  overline: ["quer", "bar"], bar: ["quer", "bar"], hat: ["Dach", "hat"], widehat: ["Dach", "hat"], tilde: ["Schlange", "tilde"],
  widetilde: ["Schlange", "tilde"], vec: ["Vektor", "vector"], dot: ["Punkt", "dot"], underline: ["", ""],
};
const SYMBOL = {
  "=": ["gleich", "equals"], "+": ["plus", "plus"], "-": ["minus", "minus"], "<": ["kleiner als", "is less than"],
  ">": ["größer als", "is greater than"], "/": ["durch", "over"], "*": ["mal", "times"], "!": ["Fakultät", "factorial"],
  "'": ["Strich", "prime"], ":=": ["ist definiert als", "is defined as"], "≤": ["kleiner gleich", "is at most"],
  "≥": ["größer gleich", "is at least"], "≠": ["ungleich", "is not equal to"], "→": ["nach", "to"], "·": ["mal", "times"],
  "×": ["mal", "times"], "∈": ["in", "in"], "…": ["bis", "through"],
};

const BIG = new Set(["sum", "prod", "int", "lim", "bigcup", "bigcap", "max", "min", "sup", "inf"]);

function tokenize(s) {
  const out = [];
  const re = /\\([a-zA-Z]+)|\\(.)|(:=)|(\d+(?:\.\d+)?)|([a-zA-Z])|(\s+)|(.)/gsy;
  let m;
  while ((m = re.exec(s))) {
    if (m[1]) out.push({ cmd: m[1] });
    else if (m[2]) out.push({ cmd: m[2] });
    else if (m[3]) out.push({ ch: ":=" });
    else if (m[4]) out.push({ num: m[4] });
    else if (m[5]) out.push({ letter: m[5] });
    else if (m[6]) continue;
    else out.push({ ch: m[7] });
  }
  return out;
}

export function mathSpeech(tex, lang) {
  const de = lang === "german";
  const L = de ? 0 : 1;
  const toks = tokenize(String(tex).trim());
  if (!toks.length || toks.length > 80) return null;
  let i = 0;
  let unknown = 0;
  const letter = (c) => letterName(c, lang);

  function group() {
    // One argument: {…} or a single token (one digit of a number: \binom11 is 1 over 1).
    const t0 = toks[i];
    if (t0?.num && t0.num.length > 1 && !t0.num.includes(".")) {
      toks.splice(i, 1, { num: t0.num[0] }, { num: t0.num.slice(1) });
    }
    if (toks[i]?.ch === "{") {
      i++;
      const r = seq("}");
      i++;
      return r;
    }
    if (toks[i]?.letter) return letter(toks[i++].letter); // x^n y: the exponent is one letter
    return atom() || "";
  }
  function rawText() {
    // \text{…}: the words as they are.
    if (toks[i]?.ch !== "{") return group();
    let depth = 0;
    let s = "";
    for (; i < toks.length; i++) {
      const t = toks[i];
      if (t.ch === "{") { if (depth++) s += "{"; continue; }
      if (t.ch === "}") { if (--depth === 0) { i++; break; } s += "}"; continue; }
      s += t.letter ?? t.num ?? t.ch ?? (t.cmd ? " " : "");
      if (t.letter && toks[i + 1] && !toks[i + 1].letter) s += "";
    }
    return s.replace(/\s+/g, " ").trim();
  }
  function atom() {
    const t = toks[i];
    if (!t) return null;
    if (t.num) { i++; return t.num; }
    if (t.letter) {
      // A run of letters: 3+ with a vowel is a word ("sum", "old"), else letter by letter ("xo" → "x o").
      let j = i;
      let w = "";
      while (toks[j]?.letter) w += toks[j++].letter;
      i = j;
      // Only all lowercase (or Capitalised) is a word: aRb, xRy, AB are letters.
      if (w.length >= 3 && /[aeiou]/i.test(w) && /^[A-Za-z][a-z]+$/.test(w)) return w;
      return w.split("").map(letter).join(" ");
    }
    if (t.cmd) {
      i++;
      const c = t.cmd;
      if (SKIP.has(c)) return "";
      if (c === "frac" || c === "tfrac" || c === "dfrac") {
        const a = group(), b = group();
        return `${a} ${de ? "durch" : "over"} ${b}`;
      }
      if (c === "binom" || c === "tbinom" || c === "dbinom") {
        const a = group(), b = group();
        return `${a} ${de ? "über" : "choose"} ${b}`;
      }
      if (c === "sqrt") {
        let n = null;
        if (toks[i]?.ch === "[") { i++; n = seq("]"); i++; }
        const a = group();
        if (n) return de ? `${n}-te Wurzel aus ${a}` : `the ${n}th root of ${a}`;
        return de ? `Wurzel aus ${a}` : `the square root of ${a}`;
      }
      if (c === "pmod") return `${de ? "modulo" : "mod"} ${group()}`;
      if (STYLE.has(c)) {
        const s = c === "text" || c === "mbox" || c.startsWith("text") ? rawText() : group();
        return s;
      }
      if (ACCENT[c]) {
        const a = group();
        const [dw, ew] = ACCENT[c];
        if (!dw) return a;
        return de ? (c === "vec" ? `Vektor ${a}` : `${a} ${dw}`) : c === "vec" ? `vector ${a}` : `${a} ${ew}`;
      }
      if (GREEK.includes(c.toLowerCase())) {
        const g = c.replace(/^var/, "");
        // \Gamma, \Sigma …: the capital letter.
        const big = /^[A-Z]/.test(g) && !["Delta", "Omega"].includes(g) ? (de ? "groß " : "capital ") : "";
        return big + greekName(g, lang);
      }
      if (WORDS[c]) return WORDS[c][L];
      if (c === "{" || c === "}") return "";
      if (c === "\\") return ",";
      unknown++;
      return c;
    }
    if (t.ch) {
      i++;
      if (t.ch === "{") { const r = seq("}"); i++; return r; }
      if (t.ch === "|") return de ? "Betrag" : "abs";
      if (SYMBOL[t.ch]) return SYMBOL[t.ch][L];
      if (t.ch === "(" || t.ch === ")" || t.ch === "[" || t.ch === "]") return t.ch === "(" || t.ch === "[" ? "(" : ")";
      if (t.ch === ",") return ",";
      if (t.ch === "." || t.ch === ";" || t.ch === ":") return t.ch === ":" ? (de ? ":" : ":") : ",";
      if (t.ch === "&" || t.ch === "~") return "";
      if (t.ch === "^" || t.ch === "_") return null;
      return t.ch;
    }
    i++;
    return "";
  }
  function power(base) {
    // ^2 squared, ^{-1} inverse, ^T transposed, ^n "hoch n".
    const start = i;
    const e = group();
    const raw = toks.slice(start, i).map((t) => t.num ?? t.letter ?? t.ch ?? t.cmd).join("");
    const r = raw.replace(/[{}]/g, "");
    if (r === "2") return de ? `${base} Quadrat` : `${base} squared`;
    if (r === "3") return de ? `${base} hoch drei` : `${base} cubed`;
    if (r === "-1") return de ? `${base} invers` : `${base} inverse`;
    if (r === "T" || r === "top") return de ? `${base} transponiert` : `${base} transposed`;
    if (r === "*" || r === "ast") return de ? `${base} Stern` : `${base} star`;
    if (r === "dagger") return `${base} dagger`;
    if (r === "'" || r === "prime") return de ? `${base} Strich` : `${base} prime`;
    return de ? `${base} hoch ${e}` : `${base} to the power of ${e}`;
  }
  let limitEnd = -1;
  function seq(end) {
    const parts = [];
    let absOpen = false;
    while (i < toks.length && !(end && toks[i].ch === end)) {
      const t = toks[i];
      if ((t.ch === "^" || t.ch === "_") && (BIG.has(toks[i - 1]?.cmd) || i === limitEnd)) {
        // \sum_{i=1}^n → "die Summe für i gleich 1 bis n".
        i++;
        const lim = group();
        limitEnd = i;
        parts.push(t.ch === "_" ? `${de ? "für" : "from"} ${lim}` : `${de ? "bis" : "to"} ${lim}`);
        continue;
      }
      if (t.ch === "^" || t.ch === "_") {
        i++;
        const base = parts.pop() ?? "";
        if (t.ch === "^") parts.push(power(base));
        else parts.push(`${base} ${group()}`);
        continue;
      }
      if (t.ch === "|") {
        // |x| → "Betrag von x"; the closing bar says nothing.
        i++;
        if (!absOpen) parts.push(de ? "Betrag von" : "the absolute value of");
        absOpen = !absOpen;
        continue;
      }
      // f(x) → "f von x" (one letter right before a bracket).
      if (t.ch === "(" && parts.length && /^[\p{L}]{1,8}( (Strich|Stern|prime|star))?$/u.test(parts[parts.length - 1]) &&
          (toks[i - 1]?.letter || (toks[i - 1]?.ch === "'" || toks[i - 1]?.cmd === "prime") && toks[i - 2]?.letter)) {
        i++;
        const inner = seq(")");
        i++;
        parts.push(`${de ? "von" : "of"} ${inner}`);
        continue;
      }
      const a = atom();
      if (a === null) break;
      if (a !== "") parts.push(a);
    }
    return parts.join(" ");
  }
  const said = seq(null)
    .replace(/,?\s*\b(bis|through)\b\s*,?/g, " $1 ")
    .replace(/\s+([,):])/g, "$1")
    .replace(/\(\s+/g, "(")
    .replace(/\s{2,}/g, " ")
    .replace(/[()]/g, "")
    .trim()
    // A trailing \dots ("5.33\dots", "1, 2, 3, \dots") goes on, it does not run "to" something.
    .replace(/\s*\b(bis|through)$/, de ? " und so weiter" : " and so on");
  if (unknown > 2 || said.length > 220) return null;
  return said;
}
