/**
 * What a device mirrors: every wanted file of the workspace with its size and time.
 *
 * Sync reads a file missing from this list as deleted here and deletes its own copy, so the list
 * is whole or there is none: a folder that cannot be read (too many open files, a permission, a
 * disk that went away) fails the request instead of coming out empty. Only what is really gone
 * (ENOENT, ENOTDIR: deleted while the walk ran) is left out.
 *
 * With ~23,000 files the list is 2.9 MB of JSON (395 KB gzipped) and one changed chat used to
 * send all of it to every device again (~500 MB a day). A device that says which list it has
 * (X-Inkside-Manifest-Base: its ETag) gets what changed since instead:
 * {delta: true, base, changed: [...], removed: [paths], count}. A device that says nothing gets
 * the whole list, as before.
 */
import crypto from "node:crypto";
import fspDefault from "node:fs/promises";
import path from "node:path";

const SKIP_DIRS = new Set(["node_modules", "__pycache__", "venv", "env", "dist", "build"]);
const PARALLEL = 16;
/** Lists kept to answer "what changed since": two devices, each a little behind. */
const KEEP = 4;

const gone = (e) => e?.code === "ENOENT" || e?.code === "ENOTDIR";

async function eachParallel(items, limit, fn) {
  let i = 0;
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, async () => {
    while (i < items.length) await fn(items[i++]);
  }));
}

/** Walks the workspace; throws when any part of it could not be read. Sorted by path. */
export async function walkWorkspace(root, { maxBytes, projectMarker, fsp = fspDefault }) {
  // Paths are put together from their parts, not worked out with path.relative/join: with 23,000
  // files that was a third of the walk's time on the main thread.
  const base = path.resolve(root) + path.sep;
  const files = [];
  let dirs = [""];
  while (dirs.length) {
    const next = [];
    await eachParallel(dirs, PARALLEL, async (rel) => {
      let entries;
      try {
        entries = await fsp.readdir(rel ? base + rel : root, { withFileTypes: true });
      } catch (e) {
        // The workspace itself missing is a disk that did not mount, never "all deleted".
        if (gone(e) && rel) return;
        throw Object.assign(new Error(`could not read ${rel || "the workspace"} (${e?.code || e?.message})`), { status: 503 });
      }
      for (const e of entries) {
        const name = e.name;
        const full = rel ? rel + path.sep + name : name;
        if (e.isDirectory()) {
          if (name.startsWith(".") && name !== ".artifacts" && name !== ".inkside") continue;
          if (!SKIP_DIRS.has(name)) next.push(full);
        } else if (e.isFile()) {
          if (name.startsWith(".") && name !== ".projects.json" && name !== projectMarker) continue;
          if (!name.endsWith(".tmp")) files.push(full);
        }
      }
    });
    dirs = next;
  }
  // The same files always make the same list (and ETag), whatever order they were found in.
  files.sort();
  const out = new Array(files.length);
  let i = 0;
  await Promise.all(Array.from({ length: Math.min(PARALLEL, files.length) }, async () => {
    while (i < files.length) {
      const at = i++;
      const rel = files[at];
      let st;
      try {
        st = await fsp.stat(base + rel);
      } catch (e) {
        if (gone(e)) continue;
        throw Object.assign(new Error(`could not read ${rel} (${e?.code || e?.message})`), { status: 503 });
      }
      const entry = { path: rel, size: st.size, mtimeMs: Math.floor(st.mtimeMs) };
      // Listed but marked, not left out: a device would take a missing file for deleted.
      if (st.size > maxBytes) entry.tooLarge = true;
      out[at] = entry;
    }
  }));
  return out.filter((f) => f !== undefined);
}

/** What turns the list `before` into `files`; both sorted by path. */
export function manifestDelta(before, files) {
  const changed = [];
  const removed = [];
  let b = 0;
  for (const f of files) {
    while (b < before.length && before[b].path < f.path) removed.push(before[b++].path);
    const had = b < before.length && before[b].path === f.path ? before[b++] : null;
    if (!had || had.size !== f.size || had.mtimeMs !== f.mtimeMs || had.tooLarge !== f.tooLarge) changed.push(f);
  }
  while (b < before.length) removed.push(before[b++].path);
  return { changed, removed };
}

export class SyncManifest {
  constructor(root, opts) {
    this.root = root;
    this.opts = opts;
    /** etag → the list, oldest first. */
    this.lists = new Map();
    this.running = null;
    this.queued = null;
    this.walks = 0;
  }

  /**
   * The list as of now. Requests that come while a walk runs share the one after it: the running
   * one may have passed a file before the change its asker just made.
   */
  async current() {
    if (this.running) {
      this.queued ??= this.running.catch(() => {}).then(() => {
        this.queued = null;
        return this.start();
      });
      return this.queued;
    }
    return this.start();
  }

  start() {
    const job = (async () => {
      this.walks++;
      const files = await walkWorkspace(this.root, this.opts);
      const json = JSON.stringify({ files });
      const etag = `"m-${crypto.createHash("sha1").update(json).digest("base64url")}"`;
      this.lists.delete(etag);
      this.lists.set(etag, files);
      while (this.lists.size > KEEP) this.lists.delete(this.lists.keys().next().value);
      return { files, json, etag };
    })();
    this.running = job;
    const done = () => {
      if (this.running === job) this.running = null;
    };
    job.then(done, done);
    return job;
  }

  /** @returns {Promise<{etag: string, notModified?: boolean, body?: string}>} */
  async answer({ ifNoneMatch = "", base = "" } = {}) {
    const { files, json, etag } = await this.current();
    if (ifNoneMatch && ifNoneMatch.replace(/^W\//, "") === etag) return { etag, notModified: true };
    const before = base ? this.lists.get(base.replace(/^W\//, "")) : null;
    if (before) {
      const d = manifestDelta(before, files);
      if (d.changed.length + d.removed.length < files.length / 4) {
        return { etag, body: JSON.stringify({ delta: true, base, ...d, count: files.length }) };
      }
    }
    return { etag, body: json };
  }
}
