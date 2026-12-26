/**
 * Splitting a document into several, each keeping the handwriting of its pages.
 *
 * A document's ink is not in its PDF: the tablet keeps it per document in
 * `.inkside/doc_states/<sha1(path)>.json` (synced like any other file), in world
 * coordinates where page i spans y ∈ [i·stride, i·stride + pageHeight] and
 * stride = pageHeight + PAGE_GAP. The same rules as the app's SyncMerge decide which
 * page a thing is on (the middle of a stroke's height, the centre of a box), so a split
 * agrees with what the person sees.
 */
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import { PDFDocument } from "pdf-lib";
import { writeFileAtomic } from "./confine.mjs";

/** DocumentPages.PAGE_GAP on the tablet. */
export const PAGE_GAP = 28;
export const STATE_DIR = path.join(".inkside", "doc_states");

/** DocumentStateStore.fileNameFor: the slice file of a workspace-relative document path. */
export function sliceFileName(docPath) {
  return crypto.createHash("sha1").update(docPath, "utf8").digest("hex").slice(0, 24) + ".json";
}

export function slicePath(workspace, docPath) {
  return path.join(workspace, STATE_DIR, sliceFileName(docPath));
}

export async function readSlice(workspace, docPath) {
  try {
    return JSON.parse(await fsp.readFile(slicePath(workspace, docPath), "utf8"));
  } catch {
    return null;
  }
}

/** A stroke's samples (x, y, width triples) from its base64 float32 form or the old array form. */
function samplesOf(stroke) {
  if (typeof stroke.packed === "string" && stroke.packed) {
    const buf = Buffer.from(stroke.packed, "base64");
    const out = new Float32Array(Math.floor(buf.length / 12) * 3);
    for (let i = 0; i < out.length; i++) out[i] = buf.readFloatLE(i * 4);
    return out;
  }
  const a = Array.isArray(stroke.samples) ? stroke.samples : [];
  const out = new Float32Array(a.length * 3);
  a.forEach((p, i) => {
    out[i * 3] = Number(p?.[0]);
    out[i * 3 + 1] = Number(p?.[1]);
    out[i * 3 + 2] = p?.length > 2 ? Number(p[2]) : 4;
  });
  return out;
}

function strokeMidY(stroke) {
  const s = samplesOf(stroke);
  let lo = Infinity;
  let hi = -Infinity;
  for (let i = 1; i < s.length; i += 3) {
    if (Number.isNaN(s[i]) || Number.isNaN(s[i - 1])) continue;
    lo = Math.min(lo, s[i]);
    hi = Math.max(hi, s[i]);
  }
  return lo <= hi ? (lo + hi) / 2 : null;
}

function moveStroke(stroke, dy) {
  const s = samplesOf(stroke);
  for (let i = 1; i < s.length; i += 3) s[i] += dy;
  const buf = Buffer.alloc(s.length * 4);
  for (let i = 0; i < s.length; i++) buf.writeFloatLE(s[i], i * 4);
  const out = { ...stroke, packed: buf.toString("base64") };
  delete out.samples;
  return out;
}

/**
 * The document's pages as the app shows them: the same count and blank prefix
 * DocumentPages.open arrives at. Each entry is the PDF page behind it, or -1 for a page
 * only the app has.
 */
export function documentPages(slice, filePageCount) {
  const ann = Math.max(1, Number(slice?.pageCount) || 1);
  const virtual = Math.max(0, ann - filePageCount);
  const prefix = Math.max(0, Math.min(Number(slice?.blankPrefix) || 0, virtual));
  const count = Math.max(filePageCount + prefix, ann);
  return Array.from({ length: count }, (_, i) => {
    const f = i - prefix;
    return f >= 0 && f < filePageCount ? f : -1;
  });
}

/** The size the tablet gives every page: the first PDF page as shown (crop box, rotation applied). */
export function shownPageSize(pdf) {
  const page = pdf.getPage(0);
  const box = page.getCropBox();
  const turned = (((page.getRotation().angle % 360) + 360) % 360) % 180 === 90;
  return turned ? [box.height, box.width] : [box.width, box.height];
}

/**
 * The ink of `pages` (document page indexes, in their new order) as a slice of its own
 * for the document at `newPath`.
 */
export function splitSlice(slice, pages, pageHeight, newPath, pageCount) {
  const stride = pageHeight + PAGE_GAP;
  // Same as DocumentPages.pageIndexAt: past the last page counts as the last page.
  const pageAt = (y) => Math.max(0, Math.min(pageCount - 1, Math.floor(y / stride)));
  /** old page → new position(s) in this part. */
  const where = new Map();
  pages.forEach((p, j) => where.set(p, [...(where.get(p) || []), j]));

  // documentPath first: the tablet reads it from the head of the file.
  const out = { documentPath: newPath };
  for (const [k, v] of Object.entries(slice || {})) {
    if (["documentPath", "strokes", "images", "textFields", "pageLooks", "matrix", "syncConflicts", "webBlocks"].includes(k)) continue;
    out[k] = v;
  }
  out.pageCount = pages.length;
  // Every page of a part is a page of its PDF (blank ones are written as blank pages).
  out.blankPrefix = 0;
  out.strokes = [];
  out.images = [];
  out.textFields = [];
  const looks = {};
  for (const [k, v] of Object.entries(slice?.pageLooks || {})) {
    for (const j of where.get(Number(k)) || []) looks[String(j)] = v;
  }
  out.pageLooks = looks;

  for (const st of slice?.strokes || []) {
    const mid = strokeMidY(st);
    if (mid == null) continue;
    const page = pageAt(mid);
    for (const j of where.get(page) || []) out.strokes.push(moveStroke(st, (j - page) * stride));
  }
  for (const key of ["images", "textFields"]) {
    for (const box of slice?.[key] || []) {
      const page = pageAt(Number(box.cy) || 0);
      const targets = where.get(page) || [];
      targets.forEach((j, n) => {
        const moved = { ...box, cy: (Number(box.cy) || 0) + (j - page) * stride };
        // A page listed twice gets its own copy of each text box.
        if (key === "textFields" && n > 0) moved.id = crypto.randomUUID();
        out[key].push(moved);
      });
    }
  }
  return out;
}

/** "3", "2-4", "1,3,5-6" → 0-based document page indexes in the order given (repeats kept). */
export function parsePageList(spec, count) {
  const s = String(spec ?? "").trim();
  if (!s) throw new Error("pages are required, e.g. \"1-3\"");
  const out = [];
  for (const part of s.split(",")) {
    const p = part.trim();
    const range = /^(\d+)\s*-\s*(\d+)$/.exec(p);
    let nums;
    if (range) {
      const a = Number(range[1]);
      const b = Number(range[2]);
      nums = [];
      for (let n = a; a <= b ? n <= b : n >= b; n += a <= b ? 1 : -1) nums.push(n);
    } else if (/^\d+$/.test(p)) {
      nums = [Number(p)];
    } else {
      throw new Error(`pages must be a number, a range like "2-4" or a list like "1,3" (got "${spec}")`);
    }
    for (const n of nums) {
      if (n < 1 || n > count) throw new Error(`page ${n} does not exist — the document has ${count} page${count === 1 ? "" : "s"}`);
      out.push(n - 1);
    }
  }
  return out;
}

/**
 * Split `docRel` (workspace-relative) into `parts` ([{ pages: "1-3", path: "a.pdf" }]),
 * writing each part's PDF and its ink. The original stays as it is. Refuses to replace
 * anything that exists unless `overwrite`.
 *
 * @returns {Promise<Array<{ path: string, pages: number, strokes: number }>>}
 */
export async function splitDocument({ workspace, realWorkspace, docRel, parts, overwrite = false, resolveWrite }) {
  const srcAbs = path.join(workspace, docRel);
  const original = await PDFDocument.load(await fsp.readFile(srcAbs), { ignoreEncryption: true });
  const slice = await readSlice(workspace, docRel);
  if (slice?.syncConflicts) {
    throw new Error(`${docRel} has pages changed on two devices that are not settled yet: open it on the tablet and choose a version first`);
  }
  const map = documentPages(slice, original.getPageCount());
  const [pageW, pageH] = shownPageSize(original);

  const plan = parts.map((part, n) => {
    let target = String(part?.path || "").trim();
    if (!target) throw new Error(`part ${n + 1} has no path`);
    if (!/\.pdf$/i.test(target)) target += ".pdf";
    const abs = resolveWrite(path.resolve(path.dirname(srcAbs), target));
    const rel = path.relative(workspace, abs).split(path.sep).join("/");
    if (rel === docRel) throw new Error(`part ${n + 1} would replace the original`);
    if (!overwrite && fs.existsSync(abs)) throw new Error(`${rel} already exists — choose another name or pass overwrite=true`);
    return { abs, rel, pages: parsePageList(part?.pages, map.length) };
  });
  if (new Set(plan.map((p) => p.rel)).size !== plan.length) throw new Error("two parts have the same path");

  const made = [];
  for (const p of plan) {
    const out = await PDFDocument.create();
    for (const docPage of p.pages) {
      const f = map[docPage];
      if (f >= 0) {
        const [copy] = await out.copyPages(original, [f]);
        out.addPage(copy);
      } else {
        out.addPage([pageW, pageH]);
      }
    }
    const bytes = Buffer.from(await out.save());
    await fsp.mkdir(path.dirname(p.abs), { recursive: true });
    await writeFileAtomic(p.abs, bytes, realWorkspace);
    let strokes = 0;
    if (slice) {
      const part = splitSlice(slice, p.pages, pageH, p.rel, map.length);
      strokes = part.strokes.length;
      const sAbs = slicePath(workspace, p.rel);
      await fsp.mkdir(path.dirname(sAbs), { recursive: true });
      await writeFileAtomic(sAbs, JSON.stringify(part), realWorkspace);
    }
    made.push({ path: p.rel, pages: p.pages.length, strokes });
  }
  return made;
}
/**
 * What an upload of a document's ink takes away from the copy here: strokes, images and text
 * boxes that are in `old` and not in `incoming`. Null when either is not a document's ink.
 */
export function inkRemoved(old, incoming) {
  let a, b;
  try {
    a = JSON.parse(old.toString("utf8"));
    b = JSON.parse(incoming.toString("utf8"));
  } catch {
    return null;
  }
  if (!a || !b || !Array.isArray(a.strokes) || !Array.isArray(b.strokes)) return null;
  const gone = (key, id) => {
    const have = new Set((Array.isArray(b[key]) ? b[key] : []).map(id));
    return (Array.isArray(a[key]) ? a[key] : []).filter((x) => !have.has(id(x))).length;
  };
  return {
    strokes: gone("strokes", (s) => `${s?.color}:${s?.packed ?? JSON.stringify(s)}`),
    images: gone("images", (i) => i?.id ?? JSON.stringify(i)),
    textFields: gone("textFields", (t) => t?.id ?? JSON.stringify(t)),
    of: a.strokes.length,
  };
}
