/**
 * A microphone lent by one device to the others: dictate on the tablet, record on the phone.
 *
 * The lending device (its "Lend this microphone" foreground service) holds a stream open on
 * GET /mic/listen; while it is open the device is offered in GET /mic/devices. A device that
 * dictates with it asks POST /mic/start, which tells the lender to record and answers once the
 * lender said it is recording (or could not). POST /mic/stop tells it to stop; with
 * `transcribe` it waits for the lender's upload (POST /mic/audio) and answers with the words.
 * Loudness comes back as "mic" events on the push channel (the dictating device's /events), so
 * its voice bars move with what the phone hears.
 *
 * Only the owner's devices: a tester's token is refused (nobody else may record on the owner's
 * phone), and a shared computer, where several people may hold the one token, has them only
 * with INKSIDE_LENT_MIC=1 (and dictation on).
 */
import crypto from "node:crypto";

/** The phone said it is recording, or the start fails: a phone woken from deep sleep needs a few seconds. */
const ACK_MS = 12_000;
/** Upload and transcription after the stop. */
const RESULT_MS = 120_000;
/** A recording nobody stopped (the dictating device went away) ends here. */
const MAX_SESSION_MS = 10 * 60_000;
/** A finished session's words wait this long for a stop that comes late. */
const KEEP_MS = 5 * 60_000;
const HEARTBEAT_MS = 20_000;

const text = (v, max) => String(v ?? "").trim().slice(0, max);

export class LentMics {
  /**
   * @param {object} o
   * @param {(audio: Buffer, mime: string) => Promise<string>} o.transcribe
   * @param {(event: string, data: object) => number} o.broadcast  push channel (/events)
   */
  constructor({ transcribe, broadcast, ackMs = ACK_MS, resultMs = RESULT_MS, maxSessionMs = MAX_SESSION_MS }) {
    this.transcribe = transcribe;
    this.broadcast = broadcast;
    this.ackMs = ackMs;
    this.resultMs = resultMs;
    this.maxSessionMs = maxSessionMs;
    /** device id → { name, send(event, data), session } */
    this.lenders = new Map();
    /** session id → session */
    this.sessions = new Map();
  }

  /** A lender connected; `send` writes an event to its stream. Returns the function to call when it goes. */
  lend(device, name, send) {
    device = text(device, 80);
    const before = this.lenders.get(device);
    if (before) this.#lenderGone(device, before, "the microphone reconnected");
    const lender = { name: text(name, 80) || "phone", send, session: null };
    this.lenders.set(device, lender);
    return () => {
      if (this.lenders.get(device) === lender) {
        this.lenders.delete(device);
        this.#lenderGone(device, lender, `${lender.name} stopped lending its microphone`);
      }
    };
  }

  #lenderGone(device, lender, why) {
    const s = lender.session && this.sessions.get(lender.session);
    if (s && !s.done) this.#fail(s, why);
  }

  /** Lent microphones, apart from the asking device's own. */
  devices(asking) {
    const out = [];
    for (const [device, l] of this.lenders) {
      if (device === asking) continue;
      out.push({ device, name: l.name, busy: !!l.session });
    }
    return out;
  }

  /** Start recording on `device` for `from`. Resolves { session } once it records; rejects with .status. */
  start(device, fromDevice, fromName) {
    const lender = this.lenders.get(text(device, 80));
    if (!lender) return Promise.reject(err(404, "that microphone is not lent right now"));
    if (lender.session) return Promise.reject(err(409, `${lender.name}'s microphone is busy`));
    const id = crypto.randomUUID();
    const s = {
      id, device: text(device, 80), from: text(fromDevice, 80), lender,
      started: false, done: false, text: null, error: null,
      ackWaiter: null, resultWaiters: [], timers: [],
    };
    this.sessions.set(id, s);
    lender.session = id;
    const p = new Promise((resolve, reject) => {
      s.ackWaiter = { resolve, reject };
    });
    s.timers.push(setTimeout(() => {
      if (!s.started && !s.done) this.#fail(s, `${lender.name} did not answer`, 504);
    }, this.ackMs));
    s.timers.push(setTimeout(() => {
      if (!s.done) {
        this.#fail(s, "the recording ran too long");
      }
    }, this.maxSessionMs));
    for (const t of s.timers) t.unref?.();
    if (!this.#send(s, "start", { from: text(fromName, 80) })) {
      this.#fail(s, `${lender.name} is not reachable`, 503);
    }
    return p;
  }

  /** The lender's answer to "start": it records, or it could not. */
  ack(sessionId, device, ok, message) {
    const s = this.#own(sessionId, device);
    if (!s || s.done) return false;
    if (!ok) {
      this.#fail(s, text(message, 300) || "the microphone could not record");
      return true;
    }
    s.started = true;
    s.ackWaiter?.resolve({ session: s.id, name: s.lender.name });
    s.ackWaiter = null;
    return true;
  }

  /** Loudness 0..1 from the lender, passed to the dictating device. */
  level(sessionId, device, level) {
    const s = this.#own(sessionId, device);
    if (!s || s.done) return false;
    const v = Math.max(0, Math.min(1, Number(level) || 0));
    this.broadcast("mic", { session: s.id, device: s.from, level: v });
    return true;
  }

  /**
   * The dictating device is done. transcribe=false drops the clip. With transcribe, resolves
   * { text } once the lender's recording is transcribed.
   */
  stop(sessionId, fromDevice, transcribe) {
    const s = this.sessions.get(text(sessionId, 80));
    if (!s || (s.from && fromDevice && s.from !== fromDevice)) {
      return Promise.reject(err(404, "no such recording"));
    }
    if (!transcribe) {
      if (!s.done) {
        this.#send(s, "cancel");
        this.#finish(s, null, "dropped");
      }
      return Promise.resolve({ text: "" });
    }
    if (s.done) return s.error ? Promise.reject(err(500, s.error)) : Promise.resolve({ text: s.text || "" });
    const p = new Promise((resolve, reject) => s.resultWaiters.push({ resolve, reject }));
    if (!s.stopSent) {
      s.stopSent = true;
      this.#send(s, "stop");
      const t = setTimeout(() => {
        if (!s.done) this.#fail(s, "the recording did not arrive in time", 504);
      }, this.resultMs);
      t.unref?.();
      s.timers.push(t);
    }
    return p;
  }

  /**
   * The lender's recording, after "stop" (or on its own, when it had to stop). Answers at
   * once (false: no such session); the words follow to whoever waits in stop().
   */
  audio(sessionId, device, body, mime) {
    const s = this.#own(sessionId, device);
    if (!s || s.done) return false;
    // The phone is free again as soon as the clip is here.
    if (s.lender.session === s.id) s.lender.session = null;
    if (!Buffer.isBuffer(body) || body.length === 0) {
      this.#finish(s, "", null);
      return true;
    }
    Promise.resolve()
      .then(() => this.transcribe(body, mime || "audio/mp4"))
      .then((words) => this.#finish(s, words || "", null), (e) => this.#fail(s, `transcription failed: ${e?.message || e}`));
    return true;
  }

  #own(sessionId, device) {
    const s = this.sessions.get(text(sessionId, 80));
    if (!s || s.device !== text(device, 80)) return null;
    return s;
  }

  #send(s, action, extra = {}) {
    try {
      return s.lender.send("mic", { action, session: s.id, ...extra }) !== false;
    } catch {
      return false;
    }
  }

  #fail(s, message, status = 500) {
    if (s.done) return;
    // Whatever it was doing for this session, the lender stops (a late answer, a timeout).
    this.#send(s, "cancel");
    if (s.ackWaiter) {
      s.ackWaiter.reject(err(status, message));
      s.ackWaiter = null;
    }
    this.#finish(s, null, message, status);
  }

  #finish(s, words, error, status = 500) {
    if (s.done) return;
    s.done = true;
    s.text = words;
    s.error = error;
    for (const t of s.timers) clearTimeout(t);
    if (s.lender.session === s.id) s.lender.session = null;
    if (s.ackWaiter) {
      // Finished before it was even acknowledged (dropped at once).
      s.ackWaiter.reject(err(status, error || "dropped"));
      s.ackWaiter = null;
    }
    for (const w of s.resultWaiters) {
      if (error) w.reject(err(status, error));
      else w.resolve({ text: words || "" });
    }
    s.resultWaiters = [];
    if (error && s.started) {
      // The dictating device is waiting on its voice bars: tell it now, not at its stop.
      this.broadcast("mic", { session: s.id, device: s.from, error });
    }
    const t = setTimeout(() => this.sessions.delete(s.id), KEEP_MS);
    t.unref?.();
  }
}

function err(status, message) {
  return Object.assign(new Error(message), { status });
}

/**
 * Routes under /mic. `transcribe(buffer, mime)` is the bridge's dictation; `enabled` false
 * (a shared computer) refuses them all.
 */
export function registerLentMicRoutes(app, express, { mics, enabled }) {
  const deviceOf = (req) => text(req.get("x-inkside-device"), 80);
  app.use("/mic", (req, res, next) => {
    // The owner's token only: a tester's device never hears or starts the owner's microphone.
    if (!enabled || (req.tester && req.tester !== "owner")) {
      return res.status(403).json({ error: "lent microphones are off on this computer (INKSIDE_LENT_MIC=1)" });
    }
    if (!deviceOf(req)) return res.status(400).json({ error: "X-Inkside-Device required" });
    next();
  });

  app.get("/mic/listen", (req, res) => {
    res.status(200);
    res.setHeader("Content-Type", "text/event-stream; charset=utf-8");
    res.setHeader("Cache-Control", "no-cache, no-transform");
    res.setHeader("Connection", "keep-alive");
    res.setHeader("X-Accel-Buffering", "no");
    res.flushHeaders?.();
    const send = (event, data) => {
      if (res.writableEnded) return false;
      res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
      return true;
    };
    const gone = mics.lend(deviceOf(req), req.query.name, send);
    send("hello", { at: Date.now() });
    const timer = setInterval(() => {
      if (!res.writableEnded) res.write(`: ping ${Date.now()}\n\n`);
    }, HEARTBEAT_MS);
    const drop = () => {
      clearInterval(timer);
      gone();
    };
    req.on("close", drop);
    res.on("error", drop);
  });

  app.get("/mic/devices", (req, res) => {
    res.json({ devices: mics.devices(deviceOf(req)) });
  });

  const answer = (res, p) =>
    p.then((v) => res.json(v), (e) => res.status(e?.status || 500).json({ error: e?.message || String(e) }));

  app.post("/mic/start", (req, res) => {
    answer(res, mics.start(req.body?.device, deviceOf(req), req.body?.name));
  });

  app.post("/mic/stop", (req, res) => {
    answer(res, mics.stop(req.body?.session, deviceOf(req), req.body?.transcribe !== false));
  });

  app.post("/mic/ack", (req, res) => {
    const ok = mics.ack(req.body?.session, deviceOf(req), req.body?.ok !== false, req.body?.error);
    res.status(ok ? 200 : 404).json({ ok });
  });

  app.post("/mic/level", (req, res) => {
    const ok = mics.level(req.body?.session, deviceOf(req), req.body?.level);
    res.status(ok ? 200 : 404).json({ ok });
  });

  app.post("/mic/audio", express.raw({ type: () => true, limit: "64mb" }), (req, res) => {
    const ok = mics.audio(req.query.session, deviceOf(req), req.body, req.get("content-type"));
    res.status(ok ? 200 : 404).json(ok ? { ok: true } : { error: "no such recording" });
  });
}
