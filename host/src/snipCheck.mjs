/**
 * Snip check: QuickSnip on the Pad (three-finger triple tap) sends the region it just cut out,
 * and a TU Wien model (Aqueduct, the same gateway and key as Inkside's chat) says whether
 * what is in it is right. The answer is one word, shown as a toast: "richtig", "falsch" or
 * "unklar" (nothing to check, unreadable). No explanation, on purpose: it is a check of
 * one's own work.
 *
 * Who may call it: the owner's token, or the tester token named "quicksnip" (in the tokens
 * file), which server.mjs lets reach this endpoint and nothing else.
 */

/** Qwen is the TU Wien model that can see images (aqueduct.mjs KNOWN_MODELS). */
export const SNIP_CHECK_MODEL = process.env.INKSIDE_SNIP_CHECK_MODEL || "qwen-3.8-27b";
/** Low thinking: ~1-2 s on 2026-12-08, and it gets a bit more right than none at all. */
const EFFORT = "low";
const MAX_IMAGE_BYTES = 12_000_000;
const TIMEOUT_MS = 60_000;
export const SNIP_CHECK_TESTER = "quicksnip";

const SYSTEM = `Du prüfst einen Bildausschnitt vom Tablet einer Studentin bzw. eines Studenten (meist Mathematik, Physik oder Informatik an der TU Wien, oft handschriftlich).
Entscheide, ob das, was im Bild steht (eine Rechnung, eine Lösung, ein Umformungsschritt, eine Aussage, eine Antwort auf eine Aufgabe), richtig ist.
- "richtig": alles Gezeigte stimmt.
- "falsch": mindestens ein Fehler (Rechenfehler, falscher Schritt, falsche Aussage, falsches Ergebnis).
- "unklar": nichts zum Prüfen im Bild, unlesbar, oder es fehlt zu viel, um zu entscheiden.
Antworte nur mit JSON: {"verdict":"richtig"} oder {"verdict":"falsch"} oder {"verdict":"unklar"}.`;

/** The verdict in a model's answer (JSON, maybe in a code fence, or just the word). */
export function parseVerdict(text) {
  const s = String(text || "").toLowerCase();
  const m = /"verdict"\s*:\s*"(richtig|falsch|unklar)"/.exec(s) || /\b(richtig|falsch|unklar)\b/.exec(s);
  return m ? m[1] : "unklar";
}

/** {mime, base64} from the request body, or an error with a status. */
export function readImage(body) {
  const raw = String(body?.image || "");
  const m = /^data:(image\/(?:png|jpeg|webp));base64,(.*)$/s.exec(raw);
  const mime = m ? m[1] : /^image\/(png|jpeg|webp)$/.test(String(body?.mime || "")) ? body.mime : "image/png";
  const b64 = (m ? m[2] : raw).replace(/\s+/g, "");
  if (!b64 || !/^[A-Za-z0-9+/]+=*$/.test(b64)) throw Object.assign(new Error("no image"), { status: 400 });
  if (b64.length * 0.75 > MAX_IMAGE_BYTES) throw Object.assign(new Error("image too large"), { status: 413 });
  return { mime, b64 };
}

/**
 * @param {{ aqueduct: { hasKey: () => boolean, complete: Function }, log?: (m: string) => void }} opts
 */
export function createSnipCheck({ aqueduct, log = (m) => console.log(m) }) {
  async function check(body) {
    const { mime, b64 } = readImage(body);
    if (!aqueduct.hasKey()) throw Object.assign(new Error("no Aqueduct key on this computer"), { status: 503 });
    const t0 = Date.now();
    const ctl = AbortSignal.timeout(TIMEOUT_MS);
    const data = await aqueduct.complete(
      {
        model: SNIP_CHECK_MODEL,
        messages: [
          { role: "system", content: SYSTEM },
          {
            role: "user",
            content: [
              { type: "image_url", image_url: { url: `data:${mime};base64,${b64}` } },
              { type: "text", text: "Ist das richtig oder falsch?" },
            ],
          },
        ],
        max_tokens: 6000,
        temperature: 0,
        chat_template_kwargs: { reasoning_effort: EFFORT, enable_thinking: true },
      },
      { signal: ctl, label: `snip-check ${SNIP_CHECK_MODEL}` },
    );
    const verdict = parseVerdict(data?.choices?.[0]?.message?.content);
    const ms = Date.now() - t0;
    // No content in the log: only what was decided and how long it took.
    log(`[snip-check] ${verdict} in ${ms} ms (${Math.round((b64.length * 0.75) / 1024)} KB ${mime})`);
    return { verdict, model: SNIP_CHECK_MODEL, ms };
  }

  /** Express handler for POST /snip/check. */
  async function handler(req, res) {
    if (req.tester !== "owner" && req.tester !== SNIP_CHECK_TESTER) {
      return res.status(403).json({ error: "not for this token" });
    }
    try {
      res.json(await check(req.body));
    } catch (e) {
      const status = e?.status || (e?.name === "TimeoutError" || e?.name === "AbortError" ? 504 : 502);
      log(`[snip-check] failed (${status}): ${e?.message || e}`);
      res.status(status).json({ error: e?.message || String(e) });
    }
  }

  return { check, handler };
}
