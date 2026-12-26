/**
 * Voice mode: the chat's replies read aloud by a local text-to-speech model.
 *
 * One long-lived Python worker (scripts/tts_worker.py, Kyutai's Pocket TTS on the CPU)
 * holds the models; the bridge turns a reply's Markdown into plain sentences, picks
 * English or German per paragraph, and streams the audio to the tablet as it is made:
 *
 *   POST /tts {text, voice, lang?} → 200 audio/pcm (s16le, mono, X-Sample-Rate,
 *                                    X-Speech-Lang), chunked
 *   GET  /tts/voices        → {voices: [{id, label}], default}
 *
 * The tablet hanging up stops the generation. See host/docs/voice-mode.md.
 */
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { detectLang, languagePieces, mathMarker, normalizeForSpeech } from "./speechText.mjs";
import { stripProfessorCommands } from "./professor.mjs";

/**
 * The voices offered in the app's settings (all speak every language of their model).
 * `engine`: which worker speaks it. Pocket TTS ("pocket") streams and starts at once;
 * Supertonic 3 ("supertonic", ids "st-…") sounds more natural but makes each sentence whole,
 * so an answer starts ~1-2 s later. The narrators are LibriVox readers (Pocket's Voice-Zero
 * set). Chosen by measurement, Dec 2026: host/docs/voice-mode.md.
 */
export const TTS_VOICES = [
  { id: "eve", label: "Eve" },
  { id: "alba", label: "Alba" },
  { id: "jane", label: "Jane" },
  { id: "anna", label: "Anna" },
  { id: "marius", label: "Marius" },
  { id: "jean", label: "Jean" },
  { id: "michael", label: "Michael" },
  { id: "juergen", label: "Jürgen" },
  { id: "vera", label: "Vera" },
  { id: "george", label: "George" },
  { id: "mary", label: "Mary" },
  { id: "caro_davy", label: "Caro", group: "narrators" },
  { id: "peter_yearsley", label: "Peter", group: "narrators" },
  { id: "bill_boerst", label: "Bill", group: "narrators" },
  { id: "st-f1", label: "Lena", engine: "supertonic", group: "supertonic" },
  { id: "st-f3", label: "Sophie", engine: "supertonic", group: "supertonic" },
  { id: "st-f5", label: "Clara", engine: "supertonic", group: "supertonic" },
  { id: "st-m1", label: "Felix", engine: "supertonic", group: "supertonic" },
  { id: "st-m2", label: "Jonas", engine: "supertonic", group: "supertonic" },
  { id: "st-m4", label: "Max", engine: "supertonic", group: "supertonic" },
];
export const DEFAULT_TTS_VOICE = "eve";
const VOICE_IDS = new Set(TTS_VOICES.map((v) => v.id));
const engineOf = (voice) => TTS_VOICES.find((v) => v.id === voice)?.engine || "pocket";
/** The id the worker knows: "st-m4" → "M4"; Pocket's as it is. */
const workerVoice = (voice) => (engineOf(voice) === "supertonic" ? voice.slice(3).toUpperCase() : voice);

/** Longest reply read out; the rest is cut at a sentence end. */
const MAX_CHARS = 6000;

// ---- text → speech text -------------------------------------------------------------

/**
 * A chat reply as it should be heard: no code, no Markdown marks, no URLs. Formulas stay as
 * markers (mathMarker) and are read in the language of their sentence by normalizeForSpeech.
 * Paragraph breaks stay (they become segments).
 */
export function speakableText(md) {
  // Professor mode's drawing commands are never said (the app takes them out already).
  let t = stripProfessorCommands(String(md || "")).replace(/\r\n?/g, "\n");
  // Fenced code is read as nothing at all; a long displayed formula too.
  t = t.replace(/```[\s\S]*?(```|$)/g, "\n");
  t = t.replace(/~~~[\s\S]*?(~~~|$)/g, "\n");
  const math = (tex, display) => (display && tex.trim().length > 150 ? " " : ` ${mathMarker(tex.trim())} `);
  t = t.replace(/\$\$([\s\S]*?)\$\$/g, (m, x) => math(x, true));
  t = t.replace(/\\\[([\s\S]*?)\\\]/g, (m, x) => math(x, true));
  t = t.replace(/\\\(([\s\S]*?)\\\)/g, (m, x) => math(x, false));
  t = t.replace(/(^|[^\\$])\$([^$\n]{1,200})\$/g, (m, b, x) => b + math(x, false));
  // HTML and the chat's own tags.
  t = t.replace(/<[^>\n]{1,200}>/g, " ");
  // Images go, links keep their words, bare URLs go.
  t = t.replace(/!\[[^\]]*\]\([^)]*\)/g, " ");
  t = t.replace(/\[([^\]]+)\]\([^)]*\)/g, "$1");
  t = t.replace(/\bhttps?:\/\/\S+/g, " ");
  // Inline code keeps its words, without backticks.
  t = t.replace(/`([^`\n]*)`/g, "$1");
  const lines = [];
  for (let line of t.split("\n")) {
    if (/^\s*\|?\s*:?-{3,}/.test(line)) continue; // table rule
    if (/^\s*([-*_]\s*){3,}$/.test(line)) continue; // horizontal rule
    // Headings and list items end their sentence, so items do not run into each other.
    const item = /^\s{0,3}(#{1,6}\s|[-*+•]\s|\d+[.)]\s)/.test(line) || line.includes("|");
    line = line
      .replace(/^\s{0,3}#{1,6}\s+(.*?)\s*#*\s*$/, "$1")
      .replace(/^\s*>\s?/, "")
      .replace(/^\s*[-*+•]\s+(\[[ xX]\]\s+)?/, "")
      .replace(/^\s*(\d+)[.)]\s+/, "$1. ");
    if (line.includes("|")) {
      line = line
        .split("|")
        .map((c) => c.trim())
        .filter(Boolean)
        .join(", ");
    }
    // Emphasis marks.
    line = line
      .replace(/(\*\*|__)(.+?)\1/g, "$2")
      .replace(/(^|[\s(])[*_]([^*_\n]+)[*_](?=[\s).,!?:;]|$)/g, "$1$2")
      .replace(/~~(.+?)~~/g, "$1");
    // Arrows and symbols that would be spelled out or skipped oddly.
    line = line
      .replace(/\s*(→|->|=>)\s*/g, ", ")
      .replace(/[✓✔✅]/g, "")
      .replace(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}\u{FE0F}]/gu, "")
      .replace(/\s+/g, " ")
      .trim();
    if (item && line && !/[.!?:;,]$/.test(line)) line += ".";
    lines.push(line);
  }
  // Lines of one paragraph join; blank lines (and list items) separate paragraphs.
  const paragraphs = [];
  let cur = [];
  const flush = () => {
    if (cur.length) paragraphs.push(cur.join(" "));
    cur = [];
  };
  for (const l of lines) {
    if (!l) flush();
    else cur.push(l);
  }
  flush();
  return paragraphs
    .map((p) => p.replace(/\s+([.,!?:;])/g, "$1").trim())
    .filter((p) => /[\p{L}\p{N}]/u.test(p))
    .join("\n\n");
}

/** "german" or "english" for one piece of text; `fallback` when it cannot tell. */
export function detectLanguage(text, fallback = "english") {
  return detectLang(text) || fallback;
}

/**
 * The reply as segments to speak in order, each in its own language and written out for
 * that language's model (numbers, dates, units, acronyms, formulas as words; see
 * speechText.mjs). The language is the paragraph's, judged without its quotes; a sentence
 * or a quoted passage that is clearly in the other language gets the other model, a single
 * foreign word does not. A paragraph that gives no clue takes the language before it; a
 * text with no clue at all takes `hint` (the language read before it), else English.
 */
export function speechSegments(md, hint) {
  let text = speakableText(md);
  if (text.length > MAX_CHARS) {
    const cut = text.slice(0, MAX_CHARS);
    const end = Math.max(cut.lastIndexOf(". "), cut.lastIndexOf("! "), cut.lastIndexOf("? "), cut.lastIndexOf("\n"));
    text = (end > MAX_CHARS / 2 ? cut.slice(0, end + 1) : cut).replace(/⟦[0-9a-f]*$/, "");
  }
  if (!text) return [];
  const paras = text.split(/\n{2,}/);
  // A paragraph with no clue of its own takes the one before it, else the first one after it.
  // `hint`: the language of the piece read before (a reply read as it is written comes in
  // pieces, some too short to tell).
  const fallback = hint === "german" || hint === "english" ? hint : "english";
  const first = paras.map((p) => detectLang(p)).find(Boolean) || detectLang(text) || fallback;
  const segs = [];
  let prev = first;
  for (const p of paras) {
    for (const piece of languagePieces(p, prev)) {
      const said = normalizeForSpeech(piece.text, piece.lang);
      if (!/[\p{L}\p{N}]/u.test(said)) continue;
      const last = segs[segs.length - 1];
      // Neighbours in one language go as one request: smoother prosody, fewer seams.
      if (last && last.lang === piece.lang && last.text.length + said.length < 1200) last.text += "\n" + said;
      else segs.push({ lang: piece.lang, text: said });
      prev = piece.lang;
    }
  }
  return segs;
}

// ---- the worker ---------------------------------------------------------------------

function resolveUv() {
  const abs = path.join(os.homedir(), ".local", "bin", "uv");
  return fs.existsSync(abs) ? abs : "uv";
}

const KIND_READY = 0;
const KIND_AUDIO = 1;
const KIND_DONE = 2;
const KIND_ERROR = 3;

/** One worker per engine, started on first use. */
const workers = { pocket: null, supertonic: null };
const ENGINES = {
  pocket: { script: "tts_worker.py", with: ["pocket-tts", "tokenizers<1"] },
  supertonic: { script: "tts_worker_supertonic.py", with: ["supertonic", "scipy"] },
};
/** Supertonic is opt-in: its worker quits after this long without a request (~0.7 GB back). */
const SUPERTONIC_IDLE_MS = 10 * 60_000;

function startWorker(root, engine = "pocket") {
  const spec = ENGINES[engine];
  const script = path.join(root, "scripts", spec.script);
  const args = ["run", "--python", "3.12", ...spec.with.flatMap((p) => ["--with", p]), "python", script];
  const proc = spawn(resolveUv(), args, {
    cwd: root,
    env: { ...process.env, PATH: `/opt/homebrew/bin:${process.env.PATH || ""}` },
    stdio: ["pipe", "pipe", "pipe"],
  });
  const w = { engine, proc, ready: false, sampleRate: 24000, waiters: [], jobs: new Map(), nextId: 1, buf: Buffer.alloc(0), idle: null };
  const failAll = (msg) => {
    for (const r of w.waiters) r.reject(new Error(msg));
    w.waiters = [];
    for (const j of w.jobs.values()) j.onError(msg);
    w.jobs.clear();
  };
  proc.stdout.on("data", (chunk) => {
    w.buf = w.buf.length ? Buffer.concat([w.buf, chunk]) : chunk;
    while (w.buf.length >= 9) {
      const kind = w.buf.readUInt8(0);
      const id = w.buf.readUInt32LE(1);
      const len = w.buf.readUInt32LE(5);
      if (w.buf.length < 9 + len) break;
      const payload = w.buf.subarray(9, 9 + len);
      w.buf = w.buf.subarray(9 + len);
      if (kind === KIND_READY) {
        w.ready = true;
        w.sampleRate = Number(payload.toString()) || 24000;
        for (const r of w.waiters) r.resolve();
        w.waiters = [];
        continue;
      }
      const job = w.jobs.get(id);
      if (!job) continue;
      if (kind === KIND_AUDIO) job.onAudio(Buffer.from(payload));
      else {
        w.jobs.delete(id);
        if (kind === KIND_DONE) job.onDone();
        else if (kind === KIND_ERROR) job.onError(payload.toString("utf8"));
      }
    }
  });
  proc.stderr.on("data", (d) => {
    const s = String(d).trim();
    if (s && /error|traceback|exception/i.test(s)) console.warn(`[tts ${engine}]`, s.slice(-500));
  });
  // Written to after it died (EPIPE): an error nobody handles would end the host.
  proc.stdin.on("error", (e) => {
    if (workers[engine] === w) workers[engine] = null;
    failAll(`speech worker is gone (${e.code || e.message})`);
    proc.kill();
  });
  proc.on("exit", (code) => {
    if (workers[engine] === w) workers[engine] = null;
    failAll(`speech worker exited (${code})`);
  });
  proc.on("error", (e) => {
    if (workers[engine] === w) workers[engine] = null;
    failAll(`speech worker failed to start: ${e.message}`);
  });
  return w;
}

async function readyWorker(root, engine = "pocket") {
  if (!workers[engine]) workers[engine] = startWorker(root, engine);
  const w = workers[engine];
  if (!w.ready) await new Promise((resolve, reject) => w.waiters.push({ resolve, reject }));
  return w;
}

/** A request starts or ends on worker `w`: an opt-in worker left without work quits after a while. */
function touchWorker(w) {
  if (w.engine !== "supertonic") return;
  clearTimeout(w.idle);
  w.idle = setTimeout(() => {
    if (w.jobs.size) return touchWorker(w);
    if (workers[w.engine] === w) workers[w.engine] = null;
    try {
      w.proc.stdin.end();
      w.proc.kill();
    } catch {
      /* already gone */
    }
  }, SUPERTONIC_IDLE_MS);
  w.idle.unref?.();
}

/** One segment through the worker; resolves when it is spoken, rejects on an error. */
function speakSegment(w, seg, voice, onAudio, signal) {
  return new Promise((resolve, reject) => {
    const id = w.nextId++;
    const cancel = () => {
      try {
        w.proc.stdin.write(JSON.stringify({ cancel: id }) + "\n");
      } catch {
        /* the worker is gone */
      }
    };
    w.jobs.set(id, {
      onAudio,
      onDone: () => {
        signal.removeEventListener("abort", cancel);
        resolve();
      },
      onError: (m) => {
        signal.removeEventListener("abort", cancel);
        reject(new Error(m));
      },
    });
    signal.addEventListener("abort", cancel, { once: true });
    w.proc.stdin.write(JSON.stringify({ id, text: seg.text, lang: seg.lang, voice: workerVoice(voice) }) + "\n");
  });
}

// ---- routes -------------------------------------------------------------------------

export function registerTtsRoutes(app, { root, shared }) {
  app.get("/tts/voices", (req, res) => {
    // Asked when voice mode is switched on: load the model now, not with the first reply.
    if (req.query.warm === "1" && (!shared || (process.env.INKSIDE_VOICE_MODE ?? process.env.INKSIDE_DICTATION) === "1")) {
      readyWorker(root).catch((e) => console.warn("[tts]", e.message));
    }
    res.json({ voices: TTS_VOICES, default: DEFAULT_TTS_VOICE, model: "Kyutai Pocket TTS, Supertonic 3" });
  });

  app.post("/tts", async (req, res) => {
    // The model runs on this computer's CPU: when shared it is opt-in, like dictation
    // (INKSIDE_VOICE_MODE=1/0, else whatever INKSIDE_DICTATION says).
    const optIn = process.env.INKSIDE_VOICE_MODE ?? process.env.INKSIDE_DICTATION;
    if (shared && optIn !== "1") {
      return res.status(403).json({ error: "voice mode is off on this computer" });
    }
    const voice = VOICE_IDS.has(req.body?.voice) ? req.body.voice : DEFAULT_TTS_VOICE;
    const segs = speechSegments(req.body?.text, req.body?.lang);
    if (!segs.length) return res.status(204).end();

    const ac = new AbortController();
    res.on("close", () => {
      if (!res.writableFinished) ac.abort();
    });
    let w;
    try {
      w = await readyWorker(root, engineOf(voice));
      touchWorker(w);
    } catch (e) {
      return res.status(503).json({ error: `speech is not available: ${e.message}` });
    }
    if (ac.signal.aborted) return;
    res.status(200);
    res.setHeader("Content-Type", `audio/pcm; rate=${w.sampleRate}; channels=1; format=s16le`);
    res.setHeader("X-Sample-Rate", String(w.sampleRate));
    // The language this ends in: the app passes it on as the next piece's `lang`.
    res.setHeader("X-Speech-Lang", segs[segs.length - 1].lang);
    res.setHeader("Cache-Control", "no-store");
    res.flushHeaders();
    try {
      for (const seg of segs) {
        if (ac.signal.aborted) break;
        await speakSegment(w, seg, voice, (pcm) => res.write(pcm), ac.signal);
      }
    } catch (e) {
      console.warn("[tts]", e.message);
    }
    touchWorker(w);
    res.end();
  });
}
