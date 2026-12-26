import { mathSpeech } from "./speechMath.mjs";
import { DE_LETTER_NAMES, letterName, mathSignsToWords } from "./speechLetters.mjs";

/**
 * Speech text normalization for voice mode: what the TTS model should be given so it says
 * the words right. Pocket TTS reads raw text; its German model cannot read digits, units or
 * acronyms at all ("14:30" came back from speech recognition as "Gruitum"), so numbers,
 * dates, times, units, abbreviations, acronyms, identifiers and symbols are written out
 * as words in the language of the segment. English reads digits well, so it gets less.
 */

// ---- German numbers -----------------------------------------------------------------

const DE_ONES = ["null", "eins", "zwei", "drei", "vier", "fünf", "sechs", "sieben", "acht", "neun", "zehn",
  "elf", "zwölf", "dreizehn", "vierzehn", "fünfzehn", "sechzehn", "siebzehn", "achtzehn", "neunzehn"];
const DE_TENS = ["", "", "zwanzig", "dreißig", "vierzig", "fünfzig", "sechzig", "siebzig", "achtzig", "neunzig"];

function deBelow1000(n, final) {
  // final: the number ends here, so 1 is "eins" (not the "ein" of "einhundert", "einundzwanzig").
  let s = "";
  const h = Math.floor(n / 100);
  const r = n % 100;
  if (h) s += (h === 1 ? "ein" : DE_ONES[h]) + "hundert";
  if (r === 0) return s || (final ? "null" : "");
  if (r < 20) s += r === 1 ? (final ? "eins" : "ein") : DE_ONES[r];
  else {
    const u = r % 10;
    s += (u ? (u === 1 ? "ein" : DE_ONES[u]) + "und" : "") + DE_TENS[Math.floor(r / 10)];
  }
  return s;
}

/** 21 → "einundzwanzig", 1200 → "eintausendzweihundert", 2_000_000 → "zwei Millionen". */
export function deCardinal(n) {
  n = Math.floor(Math.abs(n));
  if (n === 0) return "null";
  if (n >= 1e12) return String(n).split("").map((d) => DE_ONES[+d]).join(" ");
  const parts = [];
  const big = [
    [1e9, "Milliarde", "Milliarden"],
    [1e6, "Million", "Millionen"],
  ];
  for (const [v, one, many] of big) {
    const k = Math.floor(n / v);
    if (k) {
      parts.push(k === 1 ? `eine ${one}` : `${deBelow1000Big(k)} ${many}`);
      n %= v;
    }
  }
  let rest = "";
  const t = Math.floor(n / 1000);
  if (t) rest += (t === 1 ? "ein" : deBelow1000(t, false)) + "tausend";
  const u = n % 1000;
  if (u) rest += deBelow1000(u, true);
  if (rest) parts.push(rest);
  return parts.join(" ");
}
function deBelow1000Big(k) {
  return deBelow1000(k, false).replace(/ein$/, "eine") || "null";
}

/** Years read the way they are said: 1990 → "neunzehnhundertneunzig", 2026 → "zweitausendsechsundzwanzig". */
export function deYear(n) {
  if (n >= 1100 && n < 2000) {
    const r = n % 100;
    return deBelow1000(Math.floor(n / 100), false) + "hundert" + (r ? deBelow1000(r, true) : "");
  }
  return deCardinal(n);
}

/** The ordinal stem: 1 → "ers", 3 → "drit", 20 → "zwanzigs"; add "te", "ten", "ter"… */
function deOrdinalStem(n) {
  const r = n % 100;
  if (n >= 20 && (r === 0 || r >= 20)) return deCardinal(n) + "s";
  const head = n - r ? deCardinal(n - r) : "";
  const small = { 1: "ers", 3: "drit", 7: "sieb", 8: "ach" }[r] ?? DE_ONES[r];
  return head + small + (n >= 20 && r === 0 ? "s" : "");
}
export function deOrdinal(n, ending = "te") {
  return deOrdinalStem(n) + ending;
}

/** The ordinal's ending after the word before it: "am 3." → "dritten", "der 3." → "dritte". */
function deOrdinalEnding(before) {
  const w = (before.match(/([\p{L}]+)\s*$/u)?.[1] || "").toLowerCase();
  if (/^(am|im|vom|zum|beim|dem|den|des|einem|einen|eines|seit|ab|bis|ihrem|seinem|meinem|deinem|unserem|diesem|jedem)$/.test(w)) return "ten";
  if (/^(ein|zur|einer)$/.test(w)) return w === "ein" ? "ter" : "ten";
  return "te";
}

const DE_MONTHS = ["Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember"];
const EN_MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];

function deDecimal(intPart, frac) {
  const i = deCardinal(Number(intPart.replace(/\./g, "")));
  if (frac === "5" && intPart !== "0" && intPart.length <= 2) return `${i} Komma fünf`;
  return `${i} Komma ${frac.split("").map((d) => DE_ONES[+d]).join(" ")}`;
}

/** A plain German number token ("1.200", "2,5", "42") as words. */
function deNumber(tok) {
  if (/^\d{1,3}(\.\d{3})+$/.test(tok)) return deCardinal(Number(tok.replace(/\./g, "")));
  const m = tok.match(/^(\d+)[,.](\d+)$/);
  if (m) return deDecimal(m[1], m[2]);
  return deCardinal(Number(tok));
}

// ---- units, abbreviations, acronyms --------------------------------------------------

// [unit, German singular, German plural, gender of the German word (for "ein/eine")]
const DE_UNITS = {
  ms: ["Millisekunde", "Millisekunden", "f"],
  s: ["Sekunde", "Sekunden", "f"],
  sek: ["Sekunde", "Sekunden", "f"],
  min: ["Minute", "Minuten", "f"],
  h: ["Stunde", "Stunden", "f"],
  std: ["Stunde", "Stunden", "f"],
  KB: ["Kilobyte", "Kilobyte", "n"],
  kB: ["Kilobyte", "Kilobyte", "n"],
  MB: ["Megabyte", "Megabyte", "n"],
  GB: ["Gigabyte", "Gigabyte", "n"],
  TB: ["Terabyte", "Terabyte", "n"],
  Mbit: ["Megabit", "Megabit", "n"],
  "Mbit/s": ["Megabit pro Sekunde", "Megabit pro Sekunde", "n"],
  "MB/s": ["Megabyte pro Sekunde", "Megabyte pro Sekunde", "n"],
  km: ["Kilometer", "Kilometer", "m"],
  "km/h": ["Kilometer pro Stunde", "Kilometer pro Stunde", "m"],
  m: ["Meter", "Meter", "m"],
  cm: ["Zentimeter", "Zentimeter", "m"],
  mm: ["Millimeter", "Millimeter", "m"],
  kg: ["Kilogramm", "Kilogramm", "n"],
  g: ["Gramm", "Gramm", "n"],
  l: ["Liter", "Liter", "m"],
  ml: ["Milliliter", "Milliliter", "m"],
  Hz: ["Hertz", "Hertz", "n"],
  kHz: ["Kilohertz", "Kilohertz", "n"],
  MHz: ["Megahertz", "Megahertz", "n"],
  GHz: ["Gigahertz", "Gigahertz", "n"],
  W: ["Watt", "Watt", "n"],
  kW: ["Kilowatt", "Kilowatt", "n"],
  kWh: ["Kilowattstunde", "Kilowattstunden", "f"],
  V: ["Volt", "Volt", "n"],
  mAh: ["Milliamperestunde", "Milliamperestunden", "f"],
  px: ["Pixel", "Pixel", "n"],
  dp: ["De Pe", "De Pe", "n"],
  fps: ["Bild pro Sekunde", "Bilder pro Sekunde", "n"],
  "%": ["Prozent", "Prozent", "n"],
  "€": ["Euro", "Euro", "m"],
  EUR: ["Euro", "Euro", "m"],
  "$": ["Dollar", "Dollar", "m"],
  USD: ["Dollar", "Dollar", "m"],
  "°C": ["Grad Celsius", "Grad Celsius", "n"],
  "°": ["Grad", "Grad", "n"],
  Mio: ["Million", "Millionen", "f"],
  "Mio.": ["Million", "Millionen", "f"],
  Mrd: ["Milliarde", "Milliarden", "f"],
  "Mrd.": ["Milliarde", "Milliarden", "f"],
  Tsd: ["tausend", "tausend", "n"],
  "Tsd.": ["tausend", "tausend", "n"],
  Uhr: ["Uhr", "Uhr", "f"],
};
const EN_UNITS = {
  ms: "milliseconds", s: "seconds", min: "minutes", h: "hours",
  KB: "kilobytes", kB: "kilobytes", MB: "megabytes", GB: "gigabytes", TB: "terabytes",
  km: "kilometers", "km/h": "kilometers per hour", cm: "centimeters", mm: "millimeters", kg: "kilograms",
  Hz: "hertz", kHz: "kilohertz", MHz: "megahertz", GHz: "gigahertz", mAh: "milliamp hours", px: "pixels",
  dp: "D P", fps: "frames per second", "°C": "degrees Celsius", "€": "euros", EUR: "euros",
};
const unitAlt = (o) => Object.keys(o).sort((a, b) => b.length - a.length).map((u) => u.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|");
const DE_UNIT_RE = unitAlt(DE_UNITS);
const EN_UNIT_RE = unitAlt(EN_UNITS);

// Abbreviations, the dots optional and the inner spaces too ("z. B.", "z.B.").
const DE_ABBR = [
  ["z. B.", "zum Beispiel"], ["z. T.", "zum Teil"], ["d. h.", "das heißt"], ["u. a.", "unter anderem"],
  ["v. a.", "vor allem"], ["o. Ä.", "oder Ähnliches"], ["u. U.", "unter Umständen"], ["i. d. R.", "in der Regel"],
  ["s. o.", "siehe oben"], ["s. u.", "siehe unten"], ["u. Ä.", "und Ähnliches"], ["m. E.", "meines Erachtens"],
  ["bzw.", "beziehungsweise"], ["ca.", "circa"], ["usw.", "und so weiter"], ["ggf.", "gegebenenfalls"],
  ["inkl.", "inklusive"], ["exkl.", "exklusive"], ["evtl.", "eventuell"], ["etc.", "et cetera"], ["vgl.", "vergleiche"],
  ["bspw.", "beispielsweise"], ["sog.", "sogenannte"], ["max.", "maximal"], ["min.", "mindestens"],
  ["Nr.", "Nummer"], ["Abb.", "Abbildung"], ["Kap.", "Kapitel"], ["Bd.", "Band"], ["Tel.", "Telefon"],
  ["Dr.", "Doktor"], ["Prof.", "Professor"], ["Hr.", "Herr"], ["Fr.", "Frau"], ["Str.", "Straße"],
  ["Mo.", "Montag"], ["Di.", "Dienstag"], ["Mi.", "Mittwoch"], ["Do.", "Donnerstag"], ["Sa.", "Samstag"], ["So.", "Sonntag"],
  ["Jh.", "Jahrhundert"], ["Std.", "Stunden"], ["gem.", "gemäß"], ["zzgl.", "zuzüglich"], ["insb.", "insbesondere"],
  ["allg.", "allgemein"], ["eigtl.", "eigentlich"], ["ehem.", "ehemals"], ["Mrd.", "Milliarden"], ["Mio.", "Millionen"],
];
const EN_ABBR = [
  ["e.g.", "for example"], ["i.e.", "that is"], ["etc.", "et cetera"], ["approx.", "approximately"],
  ["vs.", "versus"], ["no.", "number"], ["Nr.", "number"], ["min.", "minimum"], ["max.", "maximum"],
];
function abbrRegex(a) {
  // "z. B." also matches "z.B." and "z.B"; a word boundary before, no letter after.
  const body = a.split(/\.\s*/).filter(Boolean).map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  const tail = a.endsWith(".") ? "\\." : "";
  return new RegExp(`(?<![\\p{L}\\d])${body.join("\\.\\s?")}${tail}(?![\\p{L}])`, "gu");
}
const DE_ABBR_RES = DE_ABBR.map(([a, w]) => [abbrRegex(a), w]);
const EN_ABBR_RES = EN_ABBR.map(([a, w]) => [abbrRegex(a), w]);

// German letter names: spaced out ("Peh Deh Eff") is what the German model says right
// (speechLetters.mjs has the measured spellings).
const DE_LETTERS = DE_LETTER_NAMES;
// All-caps words said as words (or in their usual way), not letter by letter.
const DE_ACRONYM_WORDS = {
  RAM: "Ram", JSON: "Jason", NASA: "Nasa", NATO: "Nato", GIF: "Gif", PIN: "Pin", SIM: "Sim", TAN: "Tan",
  WLAN: "We Lan", NEOS: "Neos", OK: "okay", TODO: "To-do", ASCII: "Aski", UNESCO: "Unesko", AIDS: "Aids", FIFA: "Fifa",
  DAX: "Dax", BAföG: "Bafög", LAN: "Lan", YAML: "Jamel", ROM: "Rom", CAD: "Kad", PAC: "Päck", PACs: "Päcks",
  WIP: "Wip", MOOC: "Muk", SAML: "Samel", GUI: "Gui", IDE: "I De E", OS: "O Es", iOS: "Ei O Es", macOS: "Mäck O Es",
  GmbH: "Ge Em Be Ha", AG: "A Ge", EU: "E U", USA: "U Es A", UK: "U Ka", TU: "Te U", HTML: "Ha Te Em El",
  CSS: "Ze Es Es", JS: "Jott Es", URL: "U Er El", SDK: "Es De Ka", CPU: "Ze Pe U", GPU: "Ge Pe U",
};
const EN_ACRONYM_WORDS = { TODO: "to-do", WIP: "work in progress", JSON: "Jason" };

function spellDe(letters) {
  return letters.split("").map((c) => DE_LETTERS[c.toUpperCase()] || c).join(" ");
}

// Lowercase tokens with no vowel are names to spell ("yt-dlp", "npm", "adb").
const NO_VOWEL = /^[bcdfghjklmnpqrstvwxyz]{2,5}$/;

// File extensions as said.
const DE_EXT = {
  java: "Java", js: "Jott Es", mjs: "Em Jott Es", ts: "Te Es", py: "Pe Üpsilon", md: "Markdown", json: "Jason",
  pdf: "Pe De Ef", txt: "Text", html: "Ha Te Em El", css: "Ze Es Es", xml: "Ix Em El", kt: "Ka Te", sh: "Es Ha",
  png: "Pe En Ge", jpg: "Jott Peg", jpeg: "Jott Peg", svg: "Es Fau Ge", mp4: "Em Pe vier", mp3: "Em Pe drei",
  apk: "A Pe Ka", zip: "Zip", csv: "Ze Es Fau", docx: "Doks", xlsx: "Excel", pptx: "Powerpoint", yml: "Jamel",
  yaml: "Jamel", plist: "P List", jsonl: "Jason El", inkext: "Inkext", wav: "Wav", log: "Log", c: "Ze", cpp: "Ze Plus Plus",
};
const EN_EXT = {
  js: "J S", mjs: "M J S", ts: "T S", py: "P Y", md: "markdown", json: "Jason", kt: "K T", sh: "S H",
  mp4: "M P 4", jsonl: "Jason L", yml: "yaml", plist: "P list",
};

// ---- the passes -----------------------------------------------------------------------

/** Code-like tokens read as words: paths → their last part, camelCase and snake_case split, file names, hashes. */
function identifiers(t, lang) {
  // Commit hashes and other hex ids (a digit and a letter, 7–40 hex chars) are not read.
  t = t.replace(/(?<![\p{L}\d])(?=[0-9a-f]*\d)(?=[0-9a-f]*[a-f])[0-9a-f]{7,40}(?![\p{L}\d])/gu, "");
  t = t.replace(/\(\s*\)|\[\s*\]/g, "");
  // Paths: ~/Projects/neopen, host/src/tts.mjs, /data/local/tmp → the last part.
  t = t.replace(/(?<![\p{L}\d])(?:~?\/)?(?:[\w.@-]+\/){1,}([\w.@-]+)\/?(?![\p{L}\d])/gu, (m, last) =>
    /^\d+\/\d+$/.test(m) || /^[\p{L}]+\/[\p{L}]+$/u.test(m) && !m.includes(".") && !m.startsWith("~") ? m : last);
  // Function calls: foo() → foo.
  t = t.replace(/([\w$]+)\(\)/g, "$1");
  // File names: name.ext (ext a known one) → "name Punkt ext".
  const ext = lang === "german" ? DE_EXT : EN_EXT;
  t = t.replace(/(?<![\p{L}\d])([\p{L}\d_-]+)\.([a-z0-9]{1,6})(?![\p{L}\d])/gu, (m, name, e) => {
    if (/^\d+$/.test(name) && /^\d+$/.test(e)) return m; // a number
    const known = ext[e] ?? (lang === "german" ? DE_EXT[e] && null : null);
    if (!(e in DE_EXT) && !(/^[a-z]{1,4}$/.test(e) && /[a-z]/.test(name) && name.length >= 2)) return m;
    const said = known || (lang === "german" ? spellDe(e) : e.toUpperCase().split("").join(" "));
    return `${name} ${lang === "german" ? "Punkt" : "dot"} ${said}`;
  });
  // snake_case and dotted.names → words.
  t = t.replace(/([\p{L}\d])_+(?=[\p{L}\d])/gu, "$1 ");
  // camelCase / PascalCase: MiniChatWindow → Mini Chat Window (not "iPhone"-style names, not ALLCAPS).
  t = t.replace(/(?<![\p{L}])([\p{L}][\p{Ll}\d]*(?:[\p{Lu}][\p{Ll}\d]+)+)(?![\p{L}])/gu, (w) =>
    /^(i|e)[\p{Lu}]/u.test(w) || /^(Mc|Mac)[\p{Lu}]/u.test(w) ? w : w.replace(/([\p{Ll}\d])(?=[\p{Lu}])/gu, "$1 "));
  return t;
}

function deUnitWords(numWords, unit, n) {
  const [one, many, gender] = DE_UNITS[unit];
  if (unit === "Uhr") return `${numWords} Uhr`;
  if (n === 1) return `${gender === "f" ? "eine" : "ein"} ${one}`;
  return `${numWords} ${many}`;
}

function german(t) {
  for (const [re, w] of DE_ABBR_RES) t = t.replace(re, w);
  // "S. 12" → Seite zwölf.
  t = t.replace(/(?<![\p{L}])S\.\s?(?=\d)/gu, "Seite ");
  // Number signs: "#12" → Nummer zwölf.
  t = t.replace(/#(\d+)/g, "Nummer $1");
  // Dates: 15.11.2026, 15.11.26, 15.11., ISO 2026-11-24.
  const date = (before, d, m, y) => {
    if (d < 1 || d > 31 || m < 1 || m > 12) return null;
    const end = deOrdinalEnding(before);
    let s = `${deOrdinal(d, end)} ${DE_MONTHS[m - 1]}`;
    if (y != null) s += ` ${deYear(y < 100 ? 2000 + y : y)}`;
    return s;
  };
  t = t.replace(/(^|.{0,20}?)(?<![\d.])(\d{4})-(\d{2})-(\d{2})(?![\d])/gsu, (m, b, y, mo, d) =>
    b + (date(b, +d, +mo, +y) ?? m.slice(b.length)));
  t = t.replace(/(^|[^\d.]{0,20}?)(?<![\d.])(\d{1,2})\.\s?(\d{1,2})\.(?:\s?(\d{4}|\d{2})(?!\d))?(?![\d])/gsu, (m, b, d, mo, y) => {
    if (y == null && !/(?:^|[^\p{L}])(am|vom|zum|bis|ab|seit|den|dem|der|ist|war|Montag|Dienstag|Mittwoch|Donnerstag|Freitag|Samstag|Sonntag|Termin|Datum|Frist|Deadline)[\s,]*$/iu.test(b)) return m;
    return b + (date(b, +d, +mo, y != null ? +y : null) ?? m.slice(b.length));
  });
  // Times: 14:30 (Uhr) → vierzehn Uhr dreißig; 9:05 → neun Uhr fünf.
  t = t.replace(/(?<![\d:])([01]?\d|2[0-3]):([0-5]\d)(?::[0-5]\d)?(\s?Uhr)?(?![\d:])/g, (m, h, mi) =>
    `${deCardinal(+h)} Uhr${+mi ? " " + deCardinal(+mi) : ""}`);
  // Versions: 1.1.0, v4.5.0 → eins Punkt eins Punkt null.
  t = t.replace(/(?<![\p{L}\d.])v?(\d+(?:\.\d+){2,})(?![\d])/gu, (m, v) => v.split(".").map((p) => deCardinal(+p)).join(" Punkt "));
  t = t.replace(/(Version|Android|iOS|Python|Java|Node|Release|Stufe|Kapitel|Abschnitt|Folie|Seite|Ver\.)\s+(\d+)\.(\d+)(?![\d.])/g,
    (m, w, a, b) => `${w} ${deCardinal(+a)} Punkt ${deCardinal(+b)}`);
  // Ranges: 4–6, 4-6 Sekunden, 2020–2026 → vier bis sechs.
  t = t.replace(/(?<![\d.,:])(\d+(?:[.,]\d+)?)\s?[–—-]\s?(\d+(?:[.,]\d+)?)(?![\d.,:]*\d)/g, (m, a, b) => `${a} bis ${b}`);
  // Signs before numbers.
  t = t.replace(/(^|[\s(])[-−](?=\d)/g, "$1minus ");
  t = t.replace(/(^|[\s(])\+(?=\d)/g, "$1plus ");
  t = t.replace(/(^|[\s(])[~≈](\s?)(?=\d)/g, "$1ungefähr ");
  t = t.replace(/(^|[\s(])±\s?(?=\d)/g, "$1plus minus ");
  // Currency in front: $5, €3 → 5 Dollar.
  t = t.replace(/([$€])\s?(\d+(?:[.,]\d+)?)/g, "$2 $1");
  // Arithmetic between numbers.
  t = t.replace(/(\d)\s?[×x*·]\s?(?=\d)/g, "$1 mal ");
  t = t.replace(/(\d)\s?\+\s?(?=\d)/g, "$1 plus ");
  t = t.replace(/(\d)\s[-−]\s(?=\d)/g, "$1 minus ");
  t = t.replace(/(\d)\s?[÷:]\s(?=\d)/g, "$1 geteilt durch ");
  t = t.replace(/(\d)\s?\/\s?(?=\d)/g, "$1 von ");
  t = t.replace(/\s?(=|==)\s?/g, " gleich ");
  t = t.replace(/\s?≠\s?/g, " ungleich ");
  t = t.replace(/\s?(≤|<=)\s?/g, " kleiner gleich ");
  t = t.replace(/\s?(≥|>=)\s?/g, " größer gleich ");
  t = t.replace(/(\S)\s?<\s?(?=\S)/g, "$1 kleiner als ");
  t = t.replace(/(\S)\s?>\s?(?=\S)/g, "$1 größer als ");
  t = t.replace(/(\d)²/g, "$1 hoch zwei").replace(/(\d)³/g, "$1 hoch drei");
  t = t.replace(/\^(\d+)/g, " hoch $1");
  // Numbers with a unit: 220 ms, 1,2 MB, 99 %, 16GB.
  t = t.replace(new RegExp(`(?<![\\p{L}\\d.,])(\\d{1,3}(?:\\.\\d{3})+|\\d+(?:[.,]\\d+)?)\\s?(${DE_UNIT_RE})(?![\\p{L}\\d])`, "gu"), (m, num, unit) => {
    const n = Number(num.replace(/\.(?=\d{3})/g, "").replace(",", "."));
    return deUnitWords(deNumber(num), unit, n);
  });
  // Ordinals: "der 3. Versuch", "am 2. Tag", but not a sentence ending in a number ("… 2026. Dann").
  t = t.replace(/(^|.{0,20}?)(?<![\d.,])(\d{1,4})\.(?=\s+[\p{Ll}]|\s+(?:[\p{Lu}][\p{Ll}]+)\s+[\p{Ll}])/gsu, (m, b, n) => {
    const prev = (b.match(/([\p{L}]+)\s*$/u)?.[1] || "").toLowerCase();
    if (!/^(der|die|das|den|dem|des|am|im|zum|zur|vom|beim|ein|eine|einer|einem|einen|jeder|jede|jedes|ihr|sein|mein|dein|unser|seit|ab|bis|ihrem|seinem|meinem)$/.test(prev)) return m;
    return b + deOrdinal(+n, deOrdinalEnding(b));
  });
  // Remaining numbers ("2.5" in a German reply is a decimal written the English way; "1.200" is a thousand).
  t = t.replace(/(?<![\p{L}\d])(\d{1,3}(?:\.\d{3})+(?![\d,])|\d+\.\d+|\d+(?:,\d+)?)(?![\d])/gu, (m) => deNumber(m));
  t = t.replace(/(?<![\p{L}])(\d+)(?![\d])/gu, (m, n) => (n.length > 1 && n[0] === "0" ? n.split("").map((d) => DE_ONES[+d]).join(" ") : deCardinal(+n)));
  return t;
}

function acronymsDe(t) {
  // Words with letters and digits glued (M1, GPT-5 is handled as GPT + 5).
  t = t.replace(/(?<![\p{L}\d])([A-ZÄÖÜ]{1,4})(\d+)(?![\p{L}\d])/gu, (m, l, d) => `${spellDe(l)} ${deCardinal(+d)}`);
  t = t.replace(/(?<![\p{L}\d])(\d+)([A-Z])(?![\p{L}\d])/gu, (m, d, l) => `${deCardinal(+d)} ${spellDe(l)}`);
  return t.replace(/(?<![\p{L}\d])([A-ZÄÖÜ][A-ZÄÖÜ\d]{1,5}|[a-z]+[A-Z]{2,}|GmbH|BAföG)(s?)(?![\p{L}\d])/gu, (m, w, pl) => {
    if (DE_ACRONYM_WORDS[m]) return DE_ACRONYM_WORDS[m];
    if (DE_ACRONYM_WORDS[w]) return DE_ACRONYM_WORDS[w] + pl;
    if (!/^[A-ZÄÖÜ]+$/.test(w)) return m;
    // All-caps words that can be said as words are (TUWEL, NEOS, NASA); short or unsayable ones are spelled.
    const word = w[0] + w.slice(1).toLowerCase();
    if (w.length >= 5 && /[AEIOUÄÖÜ]/.test(w) && !/[^AEIOUÄÖÜ]{3}/.test(w)) return word;
    if (w.length === 4 && /^(?:[^AEIOUÄÖÜ][AEIOUÄÖÜ]){2}$|^[AEIOUÄÖÜ][^AEIOUÄÖÜ][AEIOUÄÖÜ][^AEIOUÄÖÜ]$/.test(w)) return word;
    return spellDe(w) + pl;
  })
    .replace(/(?<![\p{L}\d])(\p{Ll}{2,5})(?![\p{L}\d])/gu, (m) => (NO_VOWEL.test(m) && !DE_KEEP_LOWER.has(m) ? spellDe(m) : m));
}
const DE_KEEP_LOWER = new Set(["st", "pst", "hm", "hmm", "nm"]);

function english(t) {
  for (const [re, w] of EN_ABBR_RES) t = t.replace(re, w);
  t = t.replace(/(?<![\d.])(\d{4})-(\d{2})-(\d{2})(?!\d)/g, (m, y, mo, d) =>
    +mo >= 1 && +mo <= 12 && +d >= 1 && +d <= 31 ? `${EN_MONTHS[+mo - 1]} ${+d}, ${y}` : m);
  t = t.replace(/(?<![\p{L}\d.])v?(\d+(?:\.\d+){2,})(?![\d])/gu, (m, v) => v.split(".").join(" point "));
  t = t.replace(/(?<![\d.,:])(\d+(?:\.\d+)?)\s?[–—]\s?(\d+(?:\.\d+)?)(?![\d])/g, "$1 to $2");
  t = t.replace(/(?<![\p{L}\d-])(\d+(?:\.\d+)?)-(\d+(?:\.\d+)?)(?=\s?(?:[\p{L}%]))/gu, "$1 to $2");
  t = t.replace(/(\d)\s?[×x*·]\s?(?=\d)/g, "$1 times ");
  t = t.replace(/(^|[\s(])[~≈]\s?(?=\d)/g, "$1about ");
  t = t.replace(/\s?(≤|<=)\s?/g, " at most ").replace(/\s?(≥|>=)\s?/g, " at least ").replace(/\s?≠\s?/g, " is not ");
  t = t.replace(/(\d)\s?\/\s?(?=\d)/g, "$1 of ");
  t = t.replace(/\s?(=|==)\s?/g, " equals ");
  t = t.replace(new RegExp(`(?<![\\p{L}\\d.,])(\\d+(?:\\.\\d+)?)\\s?(${EN_UNIT_RE})(?![\\p{L}\\d])`, "gu"), (m, num, unit) =>
    `${num} ${num === "1" ? EN_UNITS[unit].replace(/s$/, "") : EN_UNITS[unit]}`);
  t = t.replace(/#(\d+)/g, "number $1");
  t = t.replace(/(?<![\p{L}\d])(TODO|WIP|JSON)(?![\p{L}\d])/gu, (m) => EN_ACRONYM_WORDS[m]);
  // "y" is a vowel in English words ("by", "my", "why", "try"), so those are not spelled.
  t = t.replace(/(?<![\p{L}\d])(\p{Ll}{2,5})(?![\p{L}\d])/gu, (m) => (NO_VOWEL.test(m) && !m.includes("y") && !EN_KEEP_LOWER.has(m) ? m.toUpperCase().split("").join(" ") : m));
  return t;
}
const EN_KEEP_LOWER = new Set(["hmm", "hm", "psst", "shh", "brr", "nth", "pfft"]);

/** Symbols left over that the model would skip or mangle. */
function symbols(t, lang) {
  const de = lang === "german";
  return t
    .replace(/\s?&\s?/g, de ? " und " : " and ")
    .replace(/\s\+\s/g, " plus ")
    .replace(/§\s?/g, de ? "Paragraf " : "section ")
    .replace(/(?<![\p{L}\d])€(?![\p{L}\d])/gu, "Euro")
    .replace(/(?<![\p{L}\d])%(?![\p{L}\d])/gu, de ? "Prozent" : "percent")
    .replace(/(?<=\s|^)@(?=\p{L})/gu, "")
    .replace(/[*_#`|\\^{}[\]<>~]/g, " ")
    .replace(/\s+([.,!?:;])/g, "$1")
    .replace(/([.,!?:;])(?=[\p{L}])/gu, "$1 ")
    .replace(/,\s*,/g, ",")
    .replace(/\s{2,}/g, " ")
    .trim();
}

/**
 * Maths written as plain text (the professor says formulas in words, but "f(x)", "f'", "x²",
 * "aRb", Greek letters and signs still turn up): into words before the other passes.
 */
function plainMaths(t, lang) {
  const de = lang === "german";
  // A relation between two letters: aRb, xSy → a R b.
  t = t.replace(/(?<![\p{L}\d])([a-z])([A-Z])([a-z])(?![\p{L}\d])/gu, "$1 $2 $3");
  // f(x), g'(t), P(A) → "f von x" (one letter right before the bracket).
  t = t.replace(/(?<![\p{L}\d])([A-Za-z])('{0,3})\(([^()\n]{1,40})\)/gu, (m, f, primes, arg) =>
    `${f}${primes} ${de ? "von" : "of"} ${arg}`);
  // Primes: f' → f Strich, f'' → f zwei Strich (not the apostrophe of "geht's").
  t = t.replace(/(?<![\p{L}\d'])([A-Za-z])('{1,3})(?![\p{L}\d'])/gu, (m, f, p) =>
    de ? `${f} ${["", "", "zwei ", "drei "][p.length]}Strich` : `${f} ${["", "", "double ", "triple "][p.length]}prime`);
  // Powers of a letter or a bracket: x², (a+b)^2, x^n.
  t = t.replace(/(?<=[\p{L})])\s?(?:²|\^2(?!\d))/gu, de ? " Quadrat" : " squared");
  t = t.replace(/(?<=[\p{L})])\s?(?:³|\^3(?!\d))/gu, de ? " hoch drei" : " cubed");
  t = t.replace(/(?<=[\p{L})])\s?\^\{?(-?[\p{L}\d]{1,3})\}?/gu, (m, e) => (de ? ` hoch ${e}` : ` to the power of ${e}`));
  return mathSignsToWords(t, lang);
}

/**
 * Single letters left over are variables or labels ("f von x", "Teil (b)", "a R b"): the German
 * model cannot read a bare letter, so each becomes its German name.
 */
function lettersDe(t) {
  return t.replace(/(?<![\p{L}\d'])([A-Za-z])(?![\p{L}\d'])(?!-Shirt)/gu, (m, c) => letterName(c, "german"));
}

/**
 * English reads letters right except "a", which it says as the article. "a" is the letter where
 * the article cannot be: before an operator, a verb, "and"/"or", a bracket or the end.
 */
function lettersEn(t) {
  return t.replace(
    /(?<![\p{L}\d'])a(?=\s*(?:[.,;:!?)]|$)|\s+(?:plus|minus|times|equals|over|squared|cubed|prime|inverse|transposed|divided|divides|mod|to|is|are|be|and|or|of|from|in|R)\b)/gu,
    "A",
  );
}

/** Text of one language made speakable for that language's model. */
export function normalizeForSpeech(text, lang) {
  let t = String(text || "");
  // Formulas kept by speakableText as ⟦hex⟧ are read in this language (a long one is only named).
  // "$x$-Achse" stays one word: "Ix-Achse", not "Ix -Achse".
  t = t.replace(/⟦([0-9a-f]*)⟧(\s*(?=-\p{L}))?/gu, (m, hex, glued) => {
    const said = mathSpeech(Buffer.from(hex, "hex").toString("utf8"), lang);
    const w = said == null ? (lang === "german" ? "eine Formel" : "a formula") : said;
    return glued !== undefined ? ` ${w}` : ` ${w} `;
  });
  t = t.replace(/[“”„‟«»]/g, '"').replace(/[‘’‚‛′″]/g, (c) => (c === "″" ? "''" : "'"));
  t = plainMaths(t, lang);
  t = identifiers(t, lang);
  t = t.replace(/U\+[0-9A-Fa-f]{4,6}/g, "");
  if (lang === "german") {
    // Acronym + number first (M1, GPT-5, 4K), then any other letters glued to digits are split (lec2, x86, seWS26).
    t = t.replace(/(?<![\p{L}\d])([A-ZÄÖÜ]{1,4})-?(\d+)(?![\p{L}\d.,])/gu, (m, l, d) => `${spellDe(l)} ${deCardinal(+d)}`);
    t = t.replace(/(?<![\p{L}\d])(\d+)([A-Z])(?![\p{L}\d])/gu, (m, d, l) => `${deCardinal(+d)} ${spellDe(l)}`);
    t = t.replace(/(?<=[\p{L}])(?=\d)|(?<=\d)(?=[\p{L}])(?!(?:ms|s|h|min|GB|MB|KB|kB|TB|km|cm|mm|kg|g|m|px|dp|fps|Hz|kHz|MHz|GHz|W|V|mAh|kW|kWh)(?![\p{L}]))/gu, " ");
    t = german(t);
    t = acronymsDe(t);
    t = lettersDe(t);
  } else {
    t = english(t);
    t = lettersEn(t);
  }
  t = symbols(t, lang);
  return t;
}

// ---- language per sentence ------------------------------------------------------------

const DE_MARKERS = new Set(("der die das und ist nicht ich du sie wir ihr ein eine einen einem einer dem den des zu mit auf für "
  + "von im sind war hast habe hat kann wird werden auch noch nur schon dass wenn aber oder wie was wo hier jetzt "
  + "bitte danke ja nein mal sich es über unter bei nach aus vor dann doch mehr sehr gut neue neu datei ordner "
  + "sein seine ihre deine meine mir mich dir dich uns euch kein keine keinen man soll sollte muss musst müssen "
  + "kannst können geht gibt wurde wurden waren bin bist also weil damit darf dort heute morgen gestern immer "
  + "wieder etwas alles alle diese dieser dieses diesen jede jeder jedes beim zum zur vom ins am um gegen ohne "
  + "durch bis seit zwischen während trotzdem eigentlich vielleicht genau richtig falsch noch weiter erst "
  // Maths as the professor says it (formulas in words).
  + "gleich ungleich kleiner größer hoch quadrat wurzel strich liegt gilt folgt heißt steht nimm nehmen schau sieh "
  + "siehst denn ob einen zwei drei eins null menge teilmenge vektor matrix funktion ableitung widerspruch also daraus "
  + "somit deshalb dann weil").split(" "));
// Not "in", "an", "a": German words too, or a variable ("a R b").
const EN_MARKERS = new Set(("the and is are not you we they of to on for with that this it was were have "
  + "has can will would should be been do does did what where when here now please thanks yes no just also but or "
  + "if then more very good new file folder there which your my me our their them he she his her its been being "
  + "shall must may might could from by at as into than these those some any each every all how why who whom "
  + "because about after before over under again still only even never always it's don't doesn't i'm you're "
  + "isn't aren't won't can't let's").split(" "));

/** A formula as speakableText keeps it, to be read later in the segment's language. */
export function mathMarker(tex) {
  return `⟦${Buffer.from(String(tex), "utf8").toString("hex")}⟧`;
}

function langScore(text) {
  text = String(text || "").replace(/⟦[0-9a-f]*⟧/g, " ");
  const words = text.toLowerCase().match(/[\p{L}']+/gu) || [];
  let de = 0;
  let en = 0;
  for (const w of words) {
    // A single letter is a variable ("a R b"), not the English article.
    if (w.length === 1) continue;
    if (DE_MARKERS.has(w)) de++;
    if (EN_MARKERS.has(w)) en++;
  }
  de += (String(text).match(/[äöüß]/gi) || []).length * 0.5;
  return { de, en, words: words.length };
}

/** "german" | "english" | null (no clear sign). `margin`: how far ahead a language must be. */
export function detectLang(text, margin = 1) {
  const { de, en, words } = langScore(text);
  if (words < 3 && de + en < 2) return null;
  if (de - en >= margin) return "german";
  if (en - de >= margin) return "english";
  return null;
}

/** Sentences of a paragraph (keeps "z. B.", "Nr. 3", "1.5", "3." inside one sentence). */
function sentences(p) {
  const out = [];
  let start = 0;
  const re = /([.!?…]+["')\]]*)\s+(?=["'(\[]?[\p{Lu}\d])/gu;
  let m;
  while ((m = re.exec(p))) {
    const before = p.slice(start, m.index + 1);
    const lastWord = before.match(/(\S+)$/)?.[1] || "";
    // An abbreviation or an ordinal is not a sentence end.
    if (/^(?:[\p{L}]\.){1,3}$|^(?:Nr|bzw|ca|vgl|Dr|Prof|Abb|Kap|ggf|usw|etc|inkl|evtl|bspw|sog|max|min|S|St|Mio|Mrd|vs|e\.g|i\.e|no)\.$|^\d{1,3}\.$/iu.test(lastWord)) continue;
    out.push(p.slice(start, m.index + m[1].length).trim());
    start = m.index + m[0].length;
  }
  out.push(p.slice(start).trim());
  return out.filter(Boolean);
}

/**
 * Pieces of a paragraph in their language: the paragraph's own language (judged without its
 * quotes), sentences that are clearly the other one, and quoted passages of 3+ words that are.
 * A single foreign word or a loanword never switches.
 */
export function languagePieces(paragraph, fallback) {
  const unquoted = paragraph.replace(/"[^"\n]{0,400}"/g, " ");
  const base = detectLang(unquoted) || detectLang(paragraph) || fallback;
  const pieces = [];
  const push = (lang, text) => {
    text = text.trim();
    if (!text) return;
    const last = pieces[pieces.length - 1];
    if (last && last.lang === lang) last.text += " " + text;
    else pieces.push({ lang, text });
  };
  for (const s of sentences(paragraph)) {
    const sl = detectLang(s.replace(/"[^"\n]{0,400}"/g, " "), 2);
    const own = sl && sl !== base && langScore(s).words >= 4 ? sl : base;
    // Quotes inside the sentence in the other language get their own model.
    let rest = s;
    const re = /"([^"\n]{3,400})"/g;
    let at = 0;
    let m;
    while ((m = re.exec(s))) {
      const q = m[1];
      const ql = detectLang(q, 1);
      if (ql && ql !== own && langScore(q).words >= 3) {
        push(own, s.slice(at, m.index));
        push(ql, q.replace(/[,;:]?\s*$/, "") + (/[.!?]$/.test(q) ? "" : "."));
        at = m.index + m[0].length;
      }
    }
    rest = s.slice(at).replace(/^\s*[,;:.]\s*/, "");
    push(own, rest);
  }
  return pieces;
}
