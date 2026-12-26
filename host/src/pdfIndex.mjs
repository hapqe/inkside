import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import crypto from "node:crypto";
import { extractPdfText, searchPdf } from "./pdfTools.mjs";
import { realpathLoose, writeFileAtomic } from "./confine.mjs";

/** Folders search never walks into, besides hidden ones (app data, trash, chat uploads). */
const SKIP_DIRS = new Set(["node_modules"]);
/** Text (as JSON) held in memory at once; all of it was ~115 MB of heap, half the host. */
const MEMORY_BYTES = 24_000_000;

/**
 * Text of the workspace's PDFs for search. Extracting is the slow part, so each
 * file's text is kept on disk under `.canvas/pdf-text/`, keyed by its path and
 * reused while its size and mtime are unchanged.
 */
export class PdfIndex {
  constructor(workspace) {
    this.workspace = workspace;
    this.realWorkspace = realpathLoose(workspace);
    this.cacheDir = path.join(workspace, ".canvas", "pdf-text");
    this.memory = new Map(); // abs -> { stamp, pages, bytes }, least recently used first
    this.memoryBytes = 0;
    this.stamps = new Map(); // abs -> stamp of the text on disk, so warming needn't read it
    this.inflight = new Map(); // abs -> Promise<pages>
  }

  async listPdfs() {
    const out = [];
    const walk = async (dir) => {
      let entries;
      try {
        entries = await fsp.readdir(dir, { withFileTypes: true });
      } catch {
        return;
      }
      for (const e of entries) {
        const full = path.join(dir, e.name);
        if (e.isDirectory()) {
          if (e.name.startsWith(".") || SKIP_DIRS.has(e.name)) continue;
          await walk(full);
        } else if (e.isFile() && e.name.toLowerCase().endsWith(".pdf")) {
          out.push(full);
        }
      }
    };
    await walk(this.workspace);
    return out.sort();
  }

  cacheFile(abs) {
    const rel = path.relative(this.workspace, abs);
    const key = crypto.createHash("sha1").update(rel).digest("hex").slice(0, 20);
    return path.join(this.cacheDir, `${key}.json`);
  }

  /** Page runs for one PDF, from memory, the disk cache, or a fresh extraction. */
  async pages(abs) {
    const st = await fsp.stat(abs);
    const stamp = `${st.size}:${Math.round(st.mtimeMs)}`;
    const mem = this.memory.get(abs);
    if (mem && mem.stamp === stamp) {
      this.memory.delete(abs);
      this.memory.set(abs, mem);
      return mem.pages;
    }
    const busy = this.inflight.get(abs);
    if (busy) return busy;
    const job = (async () => {
      const file = this.cacheFile(abs);
      try {
        const raw = await fsp.readFile(file, "utf8");
        const cached = JSON.parse(raw);
        if (cached.stamp === stamp && Array.isArray(cached.pages)) {
          this.keep(abs, stamp, cached.pages, raw.length);
          this.stamps.set(abs, stamp);
          return cached.pages;
        }
      } catch {
        // No cache yet, or unreadable: extract below.
      }
      let pages;
      try {
        pages = await extractPdfText(await fsp.readFile(abs));
      } catch (e) {
        console.warn(`[pdf-index] ${path.relative(this.workspace, abs)}: ${e?.message || e}`);
        pages = [];
      }
      const text = JSON.stringify({ stamp, pages });
      this.keep(abs, stamp, pages, text.length);
      try {
        await fsp.mkdir(this.cacheDir, { recursive: true });
        await writeFileAtomic(file, text, this.realWorkspace);
        this.stamps.set(abs, stamp);
      } catch (e) {
        console.warn(`[pdf-index] cache write: ${e?.message || e}`);
      }
      return pages;
    })().finally(() => this.inflight.delete(abs));
    this.inflight.set(abs, job);
    return job;
  }

  /** Holds a PDF's text in memory; the ones not used longest go once there is too much of it. */
  keep(abs, stamp, pages, bytes) {
    this.memoryBytes -= this.memory.get(abs)?.bytes || 0;
    this.memory.delete(abs);
    if (bytes > MEMORY_BYTES) return;
    this.memory.set(abs, { stamp, pages, bytes });
    this.memoryBytes += bytes;
    for (const [k, e] of this.memory) {
      if (this.memoryBytes <= MEMORY_BYTES) break;
      this.memory.delete(k);
      this.memoryBytes -= e.bytes;
    }
  }

  /**
   * Matches of `query` in one PDF (`onlyAbs`), the PDFs under a folder (`underAbs`) or all of them, grouped by file:
   * `{ files: [{ path, matches: [...] }], total, truncated }`.
   */
  async search(query, { onlyAbs = null, underAbs = null, limit = 300, perFile = 60 } = {}) {
    let targets = onlyAbs ? [onlyAbs] : await this.listPdfs();
    if (underAbs) targets = targets.filter((abs) => abs.startsWith(underAbs + path.sep));
    const files = [];
    let total = 0;
    let truncated = false;
    for (const abs of targets) {
      if (total >= limit) {
        truncated = true;
        break;
      }
      if (!fs.existsSync(abs)) continue;
      const pages = await this.pages(abs);
      const cap = Math.min(perFile, limit - total);
      const matches = searchPdf(pages, query, cap + 1);
      if (matches.length > cap) {
        truncated = true;
        matches.length = cap;
      }
      if (matches.length === 0) continue;
      total += matches.length;
      files.push({ path: path.relative(this.workspace, abs), pageCount: pages.length, matches });
    }
    return { files, total, truncated };
  }

  /** Fill the cache on disk in the background so the first search does not wait. */
  async warm() {
    const all = await this.listPdfs();
    for (const abs of all) {
      try {
        const st = await fsp.stat(abs);
        if (this.stamps.get(abs) === `${st.size}:${Math.round(st.mtimeMs)}`) continue;
        await this.pages(abs);
      } catch {
        // A file that vanished or cannot be read is skipped.
      }
    }
    if (process.env.INKSIDE_PRUNE_PDF_TEXT === "1") await this.prune(all);
  }

  /**
   * Drops the kept text of PDFs that are gone (moved, deleted, a build's figures): only ever
   * made again from the PDF, never the only copy of anything. 4,900 of them held 2 GB. Text
   * younger than `ageMs` stays, whatever it is of. Once a day, and only with
   * INKSIDE_PRUNE_PDF_TEXT=1: it deletes from the workspace, so its owner says so first.
   */
  async prune(live, { ageMs = 14 * 86_400_000, now = Date.now(), force = false } = {}) {
    // No PDFs at all is a workspace that is not there, not one without any.
    if (!live.length || (!force && now - (this.prunedAt || 0) < 86_400_000)) return 0;
    this.prunedAt = now;
    const keep = new Set(live.map((abs) => path.basename(this.cacheFile(abs))));
    let dropped = 0;
    for (const name of await fsp.readdir(this.cacheDir).catch(() => [])) {
      if (!/^[0-9a-f]{20}\.json$/.test(name) || keep.has(name)) continue;
      const file = path.join(this.cacheDir, name);
      try {
        if (now - (await fsp.stat(file)).mtimeMs < ageMs) continue;
        await fsp.rm(file);
        dropped++;
      } catch {
        // Already gone.
      }
    }
    for (const abs of this.stamps.keys()) if (!keep.has(path.basename(this.cacheFile(abs)))) this.stamps.delete(abs);
    if (dropped) console.log(`[pdf-index] dropped the kept text of ${dropped} PDFs that are gone`);
    return dropped;
  }
}
