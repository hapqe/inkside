/**
 * Agent → canvas command queue, and the canvas snapshot the agent reads.
 *
 * Agents must not place visual elements on the user's canvas (notes, images).
 * Remaining ops only open the editor / PDF document. Historical note.* /
 * image.add / view.focus files written into pending/ are rejected.
 *
 * Flow: agent writes pending/x.json → bridge validates → pushes over SSE →
 * tablet applies and acks → file moves to applied/ (or rejected/ on a bad command).
 */

import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import { createFileExclusive, realpathLoose, writeFileAtomic } from "./confine.mjs";

/** A command file is a few hundred bytes; anything big is not one. */
const MAX_COMMAND_BYTES = 64 * 1024;

/** Legacy ops that used to place or edit canvas annotations — permanently disabled (use text.* instead). */
const DISABLED_ELEMENT_OPS = new Set([
  "note.create",
  "note.update",
  "note.delete",
  "image.add",
  "view.focus",
]);

/** Paper colours an agent may name; anything else must be #RRGGBB or #AARRGGBB. */
export const PAPER_NAMES = new Set(["theme", "default", "white", "black"]);
export const PAGE_STYLES = new Set(["blank", "dots", "grid", "lines"]);
const MAX_NEW_PAGES = 200;

/**
 * Command schema. Each entry lists required and optional fields; anything else
 * is rejected so a malformed agent command fails loudly here rather than
 * half-applying on the tablet.
 */
const COMMANDS = {
  "file.open": { required: ["path"], optional: ["x", "y"] },
  // Legacy alias — scripts no longer live on the canvas; opens the editor panel.
  "script.add": { required: ["path"], optional: ["x", "y", "anchor"] },
  "pdf.open": { required: ["path"], optional: [] },
  // A document the way Inkside's own "New PDF" makes it: uniform A4, paper and ruling drawn by the app.
  "pdf.create": { required: [], optional: ["path", "pages", "paper", "style", "ruleScale"] },
  // Page operations through the app's own page rewrite: ink, text boxes and page looks move with their pages.
  // Pages are 1-based. "after" 0 = before the first page.
  "page.insert": { required: [], optional: ["after", "count"] },
  "page.delete": { required: ["pages"], optional: [] },
  "page.move": { required: ["from", "to"], optional: [] },
  // The whole new order: entry j = the old page (1-based) that becomes page j+1, 0 = a new blank page.
  "page.order": { required: ["order"], optional: [] },
  // Text boxes. x, y are the box's top-left in points on the page (A4 = 595 x 842), page is 1-based.
  "text.add": { required: ["page", "text"], optional: ["x", "y", "size", "width"] },
  "text.update": { required: ["id", "text"], optional: [] },
  "text.move": { required: ["id"], optional: ["page", "x", "y"] },
  "text.delete": { required: ["id"], optional: [] },
  // Legacy alias — opens the PDF document (no longer places a card on a canvas).
  "pdf.add": { required: ["path"], optional: ["x", "y", "anchor"] },
};

export const COMMAND_NAMES = Object.keys(COMMANDS);

const ANCHOR_POSITIONS = new Set(["below", "above", "left", "right"]);

/** @returns {string|null} an error message, or null when the command is valid */
export function validateCommand(cmd) {
  if (!cmd || typeof cmd !== "object") return "command must be an object";
  const op = cmd.op;
  if (typeof op !== "string") return "command.op must be a string";
  if (DISABLED_ELEMENT_OPS.has(op)) {
    return `op "${op}" is disabled — agents cannot add or edit canvas elements`;
  }
  // Own keys only: "constructor" or "toString" must not find Object.prototype's.
  const spec = Object.hasOwn(COMMANDS, op) ? COMMANDS[op] : null;
  if (!spec) return `unknown op "${op}" (known: ${COMMAND_NAMES.join(", ")})`;

  for (const key of spec.required) {
    if (cmd[key] === undefined || cmd[key] === null || cmd[key] === "") {
      return `op "${op}" requires "${key}"`;
    }
  }
  const allowed = new Set([...spec.required, ...spec.optional, "op", "note"]);
  for (const key of Object.keys(cmd)) {
    if (!allowed.has(key)) return `op "${op}" does not accept "${key}"`;
  }
  for (const key of [
    "x", "y", "width", "height", "textSize", "scale",
    "pages", "after", "count", "from", "to", "page", "size", "ruleScale",
  ]) {
    if (key === "pages" && Array.isArray(cmd.pages)) continue; // page.delete takes a list
    if (cmd[key] !== undefined && !Number.isFinite(Number(cmd[key]))) {
      return `"${key}" must be a number`;
    }
  }
  const whole = (v) => Number.isInteger(Number(v));
  if (op === "pdf.create") {
    if (cmd.pages !== undefined && !(whole(cmd.pages) && cmd.pages >= 1 && cmd.pages <= MAX_NEW_PAGES)) {
      return `"pages" must be a whole number from 1 to ${MAX_NEW_PAGES}`;
    }
    if (cmd.paper !== undefined && !(PAPER_NAMES.has(cmd.paper) || /^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(cmd.paper))) {
      return `"paper" must be one of ${[...PAPER_NAMES].join(", ")} or a #RRGGBB colour`;
    }
    if (cmd.style !== undefined && !PAGE_STYLES.has(cmd.style)) {
      return `"style" must be one of ${[...PAGE_STYLES].join(", ")}`;
    }
  }
  if (op === "page.insert") {
    if (cmd.after !== undefined && !(whole(cmd.after) && cmd.after >= 0)) return '"after" must be a whole number >= 0';
    if (cmd.count !== undefined && !(whole(cmd.count) && cmd.count >= 1 && cmd.count <= MAX_NEW_PAGES)) {
      return `"count" must be a whole number from 1 to ${MAX_NEW_PAGES}`;
    }
  }
  if (op === "page.delete") {
    const list = Array.isArray(cmd.pages) ? cmd.pages : [cmd.pages];
    if (!list.length || !list.every((n) => whole(n) && n >= 1)) return '"pages" must be page numbers >= 1';
  }
  if (op === "page.move") {
    if (!(whole(cmd.from) && cmd.from >= 1 && whole(cmd.to) && cmd.to >= 1)) return '"from" and "to" must be page numbers >= 1';
  }
  if (op === "page.order") {
    if (!Array.isArray(cmd.order) || !cmd.order.length || !cmd.order.every((n) => whole(n) && n >= 0)) {
      return '"order" must be a non-empty list of whole numbers >= 0';
    }
  }
  if (op.startsWith("text.")) {
    if (cmd.page !== undefined && !(whole(cmd.page) && cmd.page >= 1)) return '"page" must be a page number >= 1';
    if (cmd.text !== undefined && typeof cmd.text !== "string") return '"text" must be a string';
    if (cmd.id !== undefined && typeof cmd.id !== "string") return '"id" must be a string';
    if (cmd.size !== undefined && !(Number(cmd.size) >= 4 && Number(cmd.size) <= 200)) return '"size" must be between 4 and 200';
  }
  if (cmd.anchor !== undefined) {
    const a = cmd.anchor;
    if (!a || typeof a !== "object") return "anchor must be an object";
    if (!a.relativeTo) return "anchor.relativeTo is required";
    if (a.position !== undefined && !ANCHOR_POSITIONS.has(a.position)) {
      return `anchor.position must be one of ${[...ANCHOR_POSITIONS].join(", ")}`;
    }
  }
  return null;
}

export class CanvasQueue {
  /**
   * @param {string} workspace absolute workspace root
   * @param {(event: string, data: any) => number} broadcast
   */
  constructor(workspace, broadcast) {
    this.realWorkspace = realpathLoose(workspace);
    this.root = path.join(workspace, ".canvas");
    this.pendingDir = path.join(this.root, "pending");
    this.appliedDir = path.join(this.root, "applied");
    this.rejectedDir = path.join(this.root, "rejected");
    this.statePath = path.join(this.root, "state.json");
    this.broadcast = broadcast;
    /** Commands pushed but not yet acked, by id. */
    this.inFlight = new Map();
    this.seq = 0;
    this.watcher = null;
    this.rescanTimer = null;
    this.draining = false;
  }

  async init() {
    for (const dir of [this.pendingDir, this.appliedDir, this.rejectedDir]) {
      await fsp.mkdir(dir, { recursive: true });
    }
    await this.drain();

    try {
      // fs.watch misses events on some filesystems and network mounts, so a slow
      // rescan backs it up rather than being the primary mechanism.
      this.watcher = fs.watch(this.pendingDir, () => this.scheduleDrain());
    } catch {
      /* fall back to the rescan timer alone */
    }
    this.rescanTimer = setInterval(() => this.drain(), 5000);
    if (typeof this.rescanTimer.unref === "function") this.rescanTimer.unref();
  }

  scheduleDrain() {
    // Coalesce the burst of events a single file write produces.
    clearTimeout(this._debounce);
    this._debounce = setTimeout(() => this.drain(), 80);
  }

  /**
   * The queue folders are inside the workspace, where the agent can write: one swapped
   * for a symlink would have the host read and move files from wherever it points.
   */
  foldersAreReal() {
    const real = (p) => {
      try {
        return realpathLoose(p);
      } catch {
        return null;
      }
    };
    const want = path.join(this.realWorkspace, ".canvas");
    return [this.pendingDir, this.appliedDir, this.rejectedDir].every(
      (d) => real(d) === path.join(want, path.basename(d))
    );
  }

  async drain() {
    if (this.draining) return;
    this.draining = true;
    try {
      if (!this.foldersAreReal()) {
        console.warn("[canvas] queue folders are not plain folders inside the workspace; skipping");
        return;
      }
      let names;
      try {
        names = (await fsp.readdir(this.pendingDir)).filter((n) => n.endsWith(".json"));
      } catch {
        return;
      }
      names.sort();
      for (const name of names) {
        await this.ingestFile(path.join(this.pendingDir, name), name);
      }
    } finally {
      this.draining = false;
    }
  }

  async ingestFile(abs, name) {
    let raw;
    try {
      const st = await fsp.lstat(abs);
      if (!st.isFile()) {
        // A symlink or anything else: never read through it, just drop it.
        await fsp.unlink(abs).catch(() => {});
        return;
      }
      if (st.size > MAX_COMMAND_BYTES) {
        await this.reject(abs, name, "too large for a command file", "");
        return;
      }
      raw = await fsp.readFile(abs, "utf8");
    } catch {
      return;
    }
    if (!raw.trim()) return; // still being written

    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch (e) {
      await this.reject(abs, name, `invalid JSON: ${e.message}`, raw);
      return;
    }

    // Accept either a single command or a batch.
    const list = Array.isArray(parsed) ? parsed : [parsed];
    const errors = [];
    list.forEach((cmd, i) => {
      const err = validateCommand(cmd);
      if (err) errors.push(`[${i}] ${err}`);
    });
    if (errors.length) {
      await this.reject(abs, name, errors.join("; "), raw);
      return;
    }

    const batchId = `cc${Date.now().toString(36)}-${++this.seq}`;
    const commands = list.map((cmd, i) => ({ ...cmd, id: cmd.id || `${batchId}.${i}` }));

    this.inFlight.set(batchId, { name, commands, at: Date.now() });
    const delivered = this.broadcast("canvas", { batchId, commands });

    // Move out of pending either way: an undelivered batch stays in inFlight and
    // is re-pushed when a client connects, so it must not be re-ingested.
    await this.moveTo(this.appliedDir, abs, name, {
      batchId,
      delivered,
      commands,
      at: new Date().toISOString(),
    });
  }

  /** Re-push anything still unacked, for a client that just connected. */
  replayUnacked() {
    let n = 0;
    for (const [batchId, entry] of this.inFlight) {
      this.broadcast("canvas", { batchId, commands: entry.commands, replay: true });
      n++;
    }
    return n;
  }

  ack(batchId, ok, message) {
    const entry = this.inFlight.get(batchId);
    if (!entry) return false;
    this.inFlight.delete(batchId);
    if (!ok) {
      console.warn(`[canvas] batch ${batchId} failed on device: ${message || "unknown"}`);
    }
    return true;
  }

  pendingCount() {
    return this.inFlight.size;
  }

  async reject(abs, name, reason, raw) {
    console.warn(`[canvas] rejected ${name}: ${reason}`);
    await this.moveTo(this.rejectedDir, abs, name, { reason, raw, at: new Date().toISOString() });
    this.broadcast("canvas_rejected", { name, reason });
  }

  async moveTo(dir, abs, name, meta) {
    const stamped = `${Date.now().toString(36)}-${name}`;
    try {
      await fsp.rename(abs, path.join(dir, stamped));
    } catch {
      try {
        await fsp.unlink(abs);
      } catch {
        /* ignore */
      }
    }
    if (meta) {
      try {
        await createFileExclusive(
          path.join(dir, `${stamped}.meta.json`),
          JSON.stringify(meta, null, 2)
        );
      } catch {
        /* ignore */
      }
    }
  }

  // ---- canvas snapshot (what the agent can see) ----

  /**
   * Stores the tablet's view of the canvas so the agent can address real objects
   * by id instead of guessing. Kept as a plain file so the agent can also read it
   * directly with its own tools.
   */
  async putState(state) {
    const payload = {
      at: new Date().toISOString(),
      ...(state && typeof state === "object" ? state : {}),
    };
    // exportCanvasState embeds a base64 PNG per image and full sample arrays per
    // stroke. Neither is useful to the agent and both dwarf everything else, so
    // drop them here rather than trusting every caller to pre-strip.
    if (Array.isArray(payload.images)) {
      payload.images = payload.images.map(({ png, ...rest }) => rest);
    }
    if (Array.isArray(payload.strokes)) {
      payload.strokeCount = payload.strokes.length;
      payload.strokes = payload.strokes.map(({ samples, packed, ...rest }) => rest);
    }
    await fsp.mkdir(this.root, { recursive: true });
    await writeFileAtomic(this.statePath, JSON.stringify(payload, null, 2), this.realWorkspace);
    return payload;
  }

  async getState() {
    try {
      return JSON.parse(await fsp.readFile(this.statePath, "utf8"));
    } catch {
      return null;
    }
  }
}

/**
 * Compact, token-cheap rendering of the canvas for the prompt. Geometry is
 * rounded and long text is clipped — the agent needs enough to identify and
 * place things, not a faithful dump.
 */
export function formatCanvasState(state, limit = 60) {
  if (!state || typeof state !== "object") return "";
  const lines = [];
  const push = (s) => lines.push(s);

  const notes = Array.isArray(state.textFields) ? state.textFields : [];
  const images = Array.isArray(state.images) ? state.images : [];
  const documentPath = typeof state.documentPath === "string" ? state.documentPath : "";
  const pageCount = Number.isFinite(Number(state.pageCount)) ? Number(state.pageCount) : 0;
  // Legacy sessions may still carry sheets/scripts; ignore for the prompt — code
  // now lives in the editor panel, not on the canvas.
  const editorPath = typeof state.editorPath === "string" ? state.editorPath : "";
  // Placed artifacts are images carrying a livePath.
  const webBlocks = (Array.isArray(state.images) ? state.images : []).filter(
    (i) => i && typeof i.livePath === "string" && i.livePath
  );

  if (!notes.length && !images.length && !editorPath && !documentPath && !webBlocks.length) {
    return "";
  }

  const n = (v) => (Number.isFinite(Number(v)) ? Math.round(Number(v)) : "?");
  const clip = (s, max = 80) => {
    const t = String(s ?? "").replace(/\s+/g, " ").trim();
    return t.length > max ? `${t.slice(0, max - 1)}…` : t;
  };

  push("");
  push("[Document]");
  push("The tablet edits one PDF document at a time (page stack).");
  push("The user's ink and images are theirs: never place or edit them. Text boxes and pages you may change when asked.");
  push(
    "Ops (JSON in .canvas/pending/, one object or an array run in order): pdf.open, pdf.create," +
      " page.insert, page.delete, page.move, page.order, text.add, text.update, text.move, text.delete, file.open."
  );
  push(
    "Make documents with pdf.create (paper: theme|white|black|#RRGGBB, style: blank|dots|grid|lines, pages) —" +
      " never with a PDF library: only app-made documents can be styled, and their pages move with their ink."
  );
  if (webBlocks.length) {
    push("");
    push("[Legacy interactive overlays still on the document]");
    push(
      "Older sessions may still have artifact HTML live on the page. Prefer" +
        " visualizations/*.viz in the explorer for new visualizations; edit the" +
        " matching .artifacts HTML to update one — the tablet reloads it."
    );
    for (const b of webBlocks.slice(0, limit)) {
      const p = clip(b && b.livePath, 90);
      if (!p) continue;
      push(`- .artifacts/${p} (viewport ${n(b.width)}x${n(b.height)})`);
    }
  }

  if (documentPath) {
    push(`- open PDF: ${documentPath} (${pageCount || "?"} pages)`);
  }
  if (editorPath) {
    push(`- editor open: ${editorPath}`);
  }
  // Text boxes: page and page-local top-left (points), so text.move / text.add can be written directly.
  const pageH = Number(state.pageHeight);
  const stride = pageH + (Number(state.pageGap) || 0);
  const pageW = Number(state.pageWidth);
  for (const t of notes.slice(0, limit)) {
    if (Number.isFinite(stride) && stride > 0 && Number.isFinite(pageW)) {
      const page = Math.min(Math.max(1, pageCount || 1), Math.max(1, Math.floor(Number(t.cy) / stride) + 1));
      const left = Number(t.cx) - (Number(t.width) || 0) / 2;
      const top = Number(t.cy) - (Number(t.height) || 0) / 2 - (page - 1) * stride;
      push(`- text id=${t.id} page ${page} at (${n(left)},${n(top)}) of ${n(pageW)}x${n(pageH)}: "${clip(t.text)}"`);
    } else {
      push(`- text id=${t.id} at (${n(t.cx)},${n(t.cy)}): "${clip(t.text)}"`);
    }
  }
  for (const img of images.slice(0, limit)) {
    const label = img.vizPath || img.sourcePath;
    if (label) push(`- image ${label} at (${n(img.cx)},${n(img.cy)})`);
  }
  const unlabelled = images.filter((i) => !i.vizPath && !i.sourcePath).length;
  if (unlabelled) push(`- ${unlabelled} unlabelled image(s)`);

  if (state.viewCenter) {
    push(`Viewport centre: (${n(state.viewCenter[0])},${n(state.viewCenter[1])})`);
  }
  return lines.join("\n");
}

/** Prompt text: agents must not author canvas annotations. */
export function canvasInstructions(workspaceRelDir = ".canvas/pending") {
  return [
    "",
    "Canvas (the user's ink and images are theirs):",
    "- Do NOT draw ink or place images; note.create / image.add / view.focus are rejected.",
    `- Write command files into ${workspaceRelDir}/ (one JSON object or an array, applied in order):`,
    `  {"op":"pdf.create","path":"dir/doc.pdf","pages":3,"paper":"black","style":"dots"}`,
    `  {"op":"page.insert","after":2,"count":1}  {"op":"page.delete","pages":[4]}  {"op":"page.move","from":5,"to":2}`,
    `  {"op":"text.add","page":1,"x":60,"y":40,"text":"…","size":18}  {"op":"text.move","id":"…","page":1,"x":60,"y":40}`,
    "- Use these instead of a PDF library: the app makes the pages, so styles and ink stay consistent.",
  ].join("\n");
}
