/**
 * Extensions: small add-ons installed in the tablet app (a manifest and a script, see
 * docs/extensions.md). They run on the tablet, where their settings and secrets stay; this
 * computer only knows what each one offers and passes calls on.
 *
 *   app → POST /extensions/register   what is installed on that device
 *   magic button                      the offered actions join the prompt; the app runs the pick
 *   chat agent                        mcp__extensions__list / run → "extension" event → the app
 *                                     runs it and answers on POST /extensions/result
 *
 * ExtensionBroker keeps the registry and pairs calls with their results, as CaptureBroker
 * does for screenshots.
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";

const ID_RE = /^[a-z0-9][a-z0-9._-]{0,63}$/;
/**
 * A device that has not been heard from this long is taken to be gone. Long: what a device
 * has installed is kept across restarts of this computer, and a tablet left closed for a
 * day still has its extensions (a call then waits for it, see ExtensionBroker.run).
 */
const DEVICE_TTL_MS = 30 * 24 * 60 * 60 * 1000;

function text(v, max) {
  return String(v == null ? "" : v).slice(0, max);
}

/** What a device sent, cut down to what is used here (and to sane sizes). */
export function cleanExtensions(list) {
  const out = [];
  for (const e of Array.isArray(list) ? list.slice(0, 40) : []) {
    // Checked whole: cutting a long id first would turn it into another, valid one.
    const id = typeof e?.id === "string" ? e.id : "";
    if (!ID_RE.test(id)) continue;
    const actions = [];
    for (const a of Array.isArray(e.actions) ? e.actions.slice(0, 30) : []) {
      const name = typeof a?.name === "string" ? a.name : "";
      if (!/^[A-Za-z0-9_-]{1,64}$/.test(name)) continue;
      let parameters = a.parameters && typeof a.parameters === "object" ? a.parameters : {};
      if (JSON.stringify(parameters).length > 4000) parameters = {};
      actions.push({ name, description: text(a.description, 600), parameters });
    }
    if (!actions.length) continue;
    out.push({
      id,
      name: text(e.name, 80) || id,
      description: text(e.description, 600),
      magic: text(e.magic, 600),
      // What the extension said there is to choose from right now (its "context" action).
      context: text(e.context, 3000),
      actions,
    });
  }
  return out;
}

/** The extensions as the model reads them: one block each, its actions with their parameters. */
export function describeExtensions(extensions, { magic = false } = {}) {
  return extensions
    .map((e) => {
      const lines = [`- extension "${e.id}" (${e.name})${e.description ? `: ${e.description}` : ""}`];
      if (magic && e.magic) lines.push(`  Meant when: ${e.magic}`);
      if (e.context) lines.push(`  Right now: ${e.context.replace(/\s*\n\s*/g, " ")}`);
      for (const a of e.actions) {
        lines.push(`  - action "${a.name}": ${a.description}`);
        lines.push(`    args (JSON schema): ${JSON.stringify(a.parameters)}`);
      }
      return lines.join("\n");
    })
    .join("\n");
}

/** "Now it is Thursday, 2026-11-12, 14:05." in the computer's own time zone, for working out dates. */
export function todayLine(now = new Date()) {
  const p = (n) => String(n).padStart(2, "0");
  const day = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"][now.getDay()];
  return `Now it is ${day}, ${now.getFullYear()}-${p(now.getMonth() + 1)}-${p(now.getDate())}, ${p(now.getHours())}:${p(now.getMinutes())}.`;
}

/** The part of the magic button's prompt that offers the extensions; "" when there are none. */
export function magicExtensionsPrompt(extensions, now = new Date()) {
  if (!extensions.length) return "";
  return `

- "ext": the writing asks for something one of the installed extensions does. Usually a small drawing (an icon) or a word says which, and words or numbers beside it say what to do. Choose this over "calc" when the drawing matches an extension, even if there is a number. Fill "args" as the action's schema says, working out values yourself (a colour name becomes the numbers the schema asks for; "half" becomes 50; "tomorrow" becomes a date). Leave out what the writing does not say. Text arguments keep the language it was written in.
  ${todayLine(now)}
  Installed extensions:
${describeExtensions(extensions, { magic: true })}

For an extension reply with:
{"kind": "ext", "extension": "<extension id>", "action": "<action name>", "args": {...}, "reading": "<what you read>"}`;
}

/** The "ext" fields of a magic reply, checked against what is installed; null when it names nothing known. */
export function pickExtensionAction(reply, extensions) {
  if (!reply || reply.kind !== "ext") return null;
  const ext = extensions.find((e) => e.id === reply.extension);
  const action = ext?.actions.find((a) => a.name === reply.action);
  if (!action) return null;
  const args = reply.args && typeof reply.args === "object" && !Array.isArray(reply.args) ? reply.args : {};
  return { extension: ext.id, action: action.name, args };
}

/**
 * How long the agent waits at most for a call the device says is still under way (a sign-in
 * waiting for the user's fingerprint), see `progress`.
 */
const MAX_WAIT_MS = 5 * 60 * 1000;

/** How long a call nobody could take waits on this computer for the device to come back. */
const QUEUE_TTL_MS = 24 * 60 * 60 * 1000;

export class ExtensionBroker {
  /**
   * @param {{ broadcast: (event: string, data: object) => number, clientCount: () => number,
   *   timeoutMs?: number, waitMs?: number, file?: string, queueTtlMs?: number }} opts
   *   {@code timeoutMs}: how long a device that got a call has to answer; {@code waitMs}: how
   *   long a call that reached no device waits for one to connect before it is queued;
   *   {@code file}: where the devices and the queue are kept across restarts ("" = memory only).
   *   {@code maxMs}: how long a call the device keeps saying is under way may take at most.
   */
  constructor({ broadcast, clientCount, timeoutMs = 45_000, waitMs = 20_000, file = "", queueTtlMs = QUEUE_TTL_MS, maxMs = MAX_WAIT_MS }) {
    this.broadcast = broadcast;
    this.clientCount = clientCount;
    this.timeoutMs = timeoutMs;
    this.maxMs = maxMs;
    this.waitMs = waitMs;
    this.file = file;
    this.queueTtlMs = queueTtlMs;
    /** @type {Map<string, { name: string, extensions: object[], at: number, usedAt: number }>} */
    this.devices = new Map();
    /** Calls under way, waiting for their answer. @type {Map<string, object>} */
    this.pending = new Map();
    /**
     * Calls no device took in time: sent again whenever a device connects, until one
     * answers or they are a day old. @type {{ call: object, chatId: string, at: number }[]}
     */
    this.queue = [];
    this.load();
  }

  load() {
    if (!this.file) return;
    try {
      const raw = JSON.parse(fs.readFileSync(this.file, "utf8"));
      for (const [id, d] of Object.entries(raw?.devices || {})) {
        if (!d || typeof d !== "object") continue;
        this.devices.set(id, {
          name: text(d.name, 80) || "tablet",
          extensions: cleanExtensions(d.extensions),
          at: Number(d.at) || 0,
          usedAt: Number(d.usedAt) || 0,
        });
      }
      this.queue = (Array.isArray(raw?.queue) ? raw.queue : []).filter((q) => q?.call?.id);
      this.pruneQueue();
    } catch {
      /* none yet, or unreadable: start empty */
    }
  }

  save() {
    if (!this.file) return;
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true });
      const tmp = `${this.file}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify({ devices: Object.fromEntries(this.devices), queue: this.queue }, null, 1));
      fs.renameSync(tmp, this.file);
    } catch (e) {
      console.warn(`[extensions] could not save ${this.file}: ${e?.message || e}`);
    }
  }

  /** A device says what it has installed (all of it, each time). */
  register(device, name, extensions) {
    const id = text(device, 80);
    if (!id) throw new Error("device required");
    const list = cleanExtensions(extensions);
    this.devices.set(id, { name: text(name, 80) || "tablet", extensions: list, at: Date.now(), usedAt: this.devices.get(id)?.usedAt || 0 });
    this.save();
    return list.length;
  }

  /** The user just did something on this device (sent a chat message): it is the one in their hands. */
  usedNow(device) {
    const d = this.devices.get(text(device, 80));
    if (!d) return;
    d.usedAt = Date.now();
    this.save();
  }

  /** Devices heard from lately; the one last used first, then by when they last registered. */
  liveDevices() {
    const cut = Date.now() - DEVICE_TTL_MS;
    let gone = false;
    for (const [id, d] of this.devices) {
      if (Math.max(d.at, d.usedAt || 0) < cut) {
        this.devices.delete(id);
        gone = true;
      }
    }
    if (gone) this.save();
    return [...this.devices.entries()]
      .map(([id, d]) => ({ id, ...d }))
      .sort((a, b) => (b.usedAt || 0) - (a.usedAt || 0) || b.at - a.at);
  }

  /**
   * Every installed extension once, with the device that runs it: the one the user last
   * used, or with `device` (an id or a name) that one.
   */
  list(device = "") {
    const seen = new Map();
    const want = text(device, 80).toLowerCase();
    for (const d of this.liveDevices()) {
      if (want && d.id.toLowerCase() !== want && d.name.toLowerCase() !== want) continue;
      for (const e of d.extensions) if (!seen.has(e.id)) seen.set(e.id, { ...e, device: d.id, deviceName: d.name });
    }
    return [...seen.values()];
  }

  /**
   * Runs an action on the device that has the extension; resolves with {message, data}, or
   * with {queued: true, message} when no device took it in time (it then runs as soon as
   * one connects). `via` also hands the call to the chat the request came from (the app's
   * chat stream, which the Quick chat has even when the app's push channel is closed); it
   * returns how many listeners got it.
   *
   * @param {{ via?: (call: object) => number, chatId?: string }} [opts]
   */
  run(extension, action, args = {}, device = "", { via = null, chatId = "" } = {}) {
    const ext = this.list(device).find((e) => e.id === extension);
    if (!ext) return Promise.reject(new Error(`No extension "${extension}" is installed on the tablet${device ? ` "${device}"` : ""}.`));
    if (!ext.actions.some((a) => a.name === action)) {
      return Promise.reject(
        new Error(`Extension "${extension}" has no action "${action}" (it has: ${ext.actions.map((a) => a.name).join(", ")}).`)
      );
    }
    const call = { id: crypto.randomUUID(), device: ext.device, extension, action, args: args || {} };
    return new Promise((resolve, reject) => {
      const p = { call, chatId: text(chatId, 200), via, resolve, reject, timer: null, delivered: false, extName: ext.name, deviceName: ext.deviceName, startedAt: Date.now() };
      this.pending.set(call.id, p);
      this.deliver(p);
      this.arm(p);
    });
  }

  /** Hands a waiting call to whoever listens now; true when anyone got it. */
  deliver(p) {
    let n = 0;
    try {
      n += Number(this.broadcast("extension", p.call)) || 0;
    } catch {
      /* no push channel */
    }
    if (p.via) {
      try {
        n += Number(p.via(p.call)) || 0;
      } catch {
        /* the chat is gone */
      }
    }
    if (n > 0 && !p.delivered) {
      p.delivered = true;
      // It reached a device now: it gets the full time to answer from here.
      if (p.timer) this.arm(p);
    }
    return n > 0;
  }

  /**
   * The clock on a waiting call: a device that got it has `timeoutMs` to answer, a call that
   * reached nobody waits `waitMs` for a device to connect. Then it is queued, not failed: a
   * device that is back runs it (and one that was only slow answers it later), once.
   */
  arm(p) {
    if (p.timer) clearTimeout(p.timer);
    p.timer = setTimeout(() => {
      if (this.pending.get(p.call.id) !== p) return;
      this.pending.delete(p.call.id);
      this.queue.push({ call: p.call, chatId: p.chatId, at: Date.now() });
      this.save();
      console.log(`[extensions] ${p.call.extension}.${p.call.action} queued (${p.delivered ? "no answer" : "no device connected"})`);
      const where = p.deviceName ? `"${p.deviceName}"` : "the tablet";
      p.resolve({
        queued: true,
        message: p.delivered
          ? `Not confirmed yet: Inkside on ${where} got the call but has not answered. It is kept on this computer and runs ` +
            `(once, never twice) as soon as the app answers or connects again, within a day. Tell the user it is on its way, not that it is done.`
          : `Queued: Inkside on ${where} is not connected right now, so ${p.extName} "${p.call.action}" waits on this computer ` +
            `and runs as soon as the app connects again (within a day). Tell the user it is queued and will be done then, not that it is done; ` +
            `do not ask them to send it again.`,
        data: { queued: true, id: p.call.id },
      });
    }, p.delivered ? this.timeoutMs : this.waitMs);
    if (typeof p.timer.unref === "function") p.timer.unref();
  }

  pruneQueue() {
    const cut = Date.now() - this.queueTtlMs;
    const before = this.queue.length;
    this.queue = this.queue.filter((q) => q.at >= cut);
    return before !== this.queue.length;
  }

  /**
   * A device connected: everything still waiting goes out again. With `write` (one chat
   * stream of the device `device`), only that device's calls go, there; without it, to
   * every push channel. Queued calls are marked as such, so the app says what came of them.
   * @returns {number} how many calls were sent
   */
  redeliver({ write = null, device = "" } = {}) {
    if (this.pruneQueue()) this.save();
    const dev = text(device, 80);
    if (write && !dev) return 0;
    let sent = 0;
    for (const p of [...this.pending.values()]) {
      if (p.delivered && !write) continue;
      if (write && p.call.device !== dev) continue;
      if (write) {
        try {
          write(p.call);
          sent++;
          if (!p.delivered) {
            p.delivered = true;
            this.arm(p);
          }
        } catch {
          /* gone again */
        }
      } else if (this.deliver(p)) sent++;
    }
    for (const q of this.queue) {
      if (write && q.call.device !== dev) continue;
      const call = { ...q.call, queued: true };
      try {
        if (write) write(call);
        else this.broadcast("extension", call);
        sent++;
      } catch {
        /* next time */
      }
    }
    return sent;
  }

  /**
   * The device says a call is still under way (say, an extension's sign-in waits for the user
   * to touch the fingerprint sensor): it gets the full time to answer again from now, as long
   * as it is not older than `maxMs`. False when nobody is waiting for this id.
   */
  progress(id) {
    const p = this.pending.get(String(id || ""));
    if (!p) return false;
    if (Date.now() - p.startedAt < this.maxMs) {
      p.delivered = true;
      this.arm(p);
    }
    return true;
  }

  /** The app's answer. False when nobody is waiting for this id. */
  settle(id, payload) {
    const key = String(id || "");
    const p = this.pending.get(key);
    if (!p) {
      // A queued call the device has now run (or a slow one answered late).
      const i = this.queue.findIndex((q) => q.call.id === key);
      if (i < 0) return false;
      const [q] = this.queue.splice(i, 1);
      this.save();
      const ok = payload && payload.ok !== false;
      console.log(
        `[extensions] queued ${q.call.extension}.${q.call.action} ${ok ? "ran" : "failed"}: ` +
          text(ok ? payload?.message : payload?.error, 200)
      );
      return true;
    }
    clearTimeout(p.timer);
    this.pending.delete(key);
    if (!payload || payload.ok === false) p.reject(new Error(text(payload?.error, 800) || "the extension failed"));
    else p.resolve({ message: text(payload.message, 2000), data: payload.data ?? null });
    return true;
  }

  /** A line for the agent's turn context; "" when nothing is installed. */
  promptNote() {
    const list = this.list();
    if (!list.length) return "";
    return (
      "Extensions installed on the user's tablet (they act in the user's world: smart home, calendar, reminders and the like): " +
      list.map((e) => `${e.id} (${e.name}${e.description ? `: ${e.description}` : ""})`).join("; ") +
      ". When the user asks for something one of them does, call mcp__extensions__run " +
      "(mcp__extensions__list shows their actions and arguments). Only on request, never on your own initiative."
    );
  }
}

/** Most pictures one action may show the agent, and the largest (base64 characters). */
const MAX_IMAGES = 4;
const MAX_IMAGE_CHARS = 8 * 1024 * 1024;
const IMAGE_TYPES = new Set(["image/png", "image/jpeg", "image/webp", "image/gif"]);

/**
 * An action's answer as the tool's content: its message and data as text, and the pictures it
 * sent in `data.images` ([{ base64, type }], e.g. a page of handwriting) as images the agent sees.
 */
export function resultContent(r) {
  const data = r && r.data && typeof r.data === "object" && !Array.isArray(r.data) ? { ...r.data } : r?.data ?? null;
  const images = [];
  if (data && typeof data === "object" && Array.isArray(data.images)) {
    for (const im of data.images.slice(0, MAX_IMAGES)) {
      const b64 = typeof im?.base64 === "string" ? im.base64.replace(/^data:[^,]*,/, "") : "";
      const type = IMAGE_TYPES.has(im?.type) ? im.type : "image/png";
      if (b64 && b64.length <= MAX_IMAGE_CHARS) images.push({ type: "image", data: b64, mimeType: type });
    }
    delete data.images;
    if (images.length) data.pictures = images.length;
  }
  const extra = data == null ? "" : `\n${JSON.stringify(data)}`;
  return { content: [{ type: "text", text: ((r && r.message) || "Done.") + extra }, ...images] };
}

/**
 * Per-run MCP server: the installed extensions as two tools. `via` and `chatId` (see
 * ExtensionBroker.run) also send calls down the chat's own stream.
 */
export function createExtensionsMcpServer(broker, { via = null, chatId = "" } = {}) {
  const fail = (e) => ({ content: [{ type: "text", text: String(e.message || e) }], isError: true });
  return createSdkMcpServer({
    name: "extensions",
    version: "1.0.0",
    tools: [
      tool(
        "list",
        "The extensions installed on the user's tablet and what each can do: their actions and the arguments each takes.",
        {},
        async () => {
          const list = broker.list();
          return {
            content: [
              {
                type: "text",
                text: list.length ? `${todayLine()}\n${describeExtensions(list)}` : "No extensions are installed on the tablet.",
              },
            ],
          };
        }
      ),
      tool(
        "run",
        "Run one action of an extension installed on the user's tablet (for example, set their smart light). " +
          "It really happens, at once. Use it when the user asks for it; call list first if you do not know the arguments. " +
          "When the tablet app is not connected the call is queued and runs once the app connects: say so, and never " +
          "ask the user to repeat the request for that reason.",
        {
          extension: z.string().describe("the extension's id, as list shows it"),
          action: z.string().describe("the action's name"),
          args: z.record(z.string(), z.any()).optional().describe("the action's arguments, as its schema says"),
        },
        async (a) => {
          try {
            const r = await broker.run(String(a.extension || ""), String(a.action || ""), a.args || {}, "", { via, chatId });
            return resultContent(r);
          } catch (e) {
            return fail(e);
          }
        }
      ),
    ],
  });
}
