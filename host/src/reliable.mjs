/** Small pieces the host's long life depends on: ordered saves, bounded logs, bounded streams. */
import fspDefault from "node:fs/promises";

/**
 * Saves of one thing, one at a time and always ending on the newest: two atomic writes running
 * side by side can finish in either order, and the older one then stays on disk (a finished chat
 * came back as "interrupted" after a restart). Saves asked for while one runs collapse into one.
 */
export class LatestWriter {
  constructor(write) {
    this.write = write;
    this.busy = new Map();
  }

  /** Resolves once what `key` holds now (or something newer) is written. */
  save(key, ...args) {
    const b = this.busy.get(key);
    if (b) {
      b.args = args;
      b.next ??= b.job.then(() => this.run(key, b.args));
      return b.next;
    }
    return this.run(key, args);
  }

  run(key, args) {
    const entry = { args, next: null, job: null };
    this.busy.set(key, entry);
    entry.job = (async () => {
      try {
        await this.write(key, ...args);
      } catch {
        // The writer reports its own failures; the next save still has to run.
      }
    })().then(() => {
      if (!entry.next && this.busy.get(key) === entry) this.busy.delete(key);
    });
    return entry.job;
  }
}

/** Appends lines to a log that is turned over at `maxBytes` (old copies: `file.1` the newest, to `file.<keep>`). */
export class CappedLog {
  constructor(file, { maxBytes = 10_000_000, keep = 5, fsp = fspDefault } = {}) {
    this.file = file;
    this.maxBytes = maxBytes;
    this.keep = keep;
    this.fsp = fsp;
    this.size = null;
    this.buffer = [];
    this.flushing = null;
  }

  line(text) {
    // A disk that stopped answering must not turn the log into a leak.
    if (this.buffer.length < 10_000) this.buffer.push(text);
    this.flushing ??= this.flush().catch(() => {}).finally(() => (this.flushing = null));
    return this.flushing;
  }

  async flush() {
    while (this.buffer.length) {
      const chunk = this.buffer.join("");
      this.buffer.length = 0;
      if (this.size === null) this.size = (await this.fsp.stat(this.file).catch(() => ({ size: 0 }))).size;
      if (this.size > this.maxBytes) {
        for (let i = this.keep - 1; i >= 0; i--) {
          await this.fsp.rename(i ? `${this.file}.${i}` : this.file, `${this.file}.${i + 1}`).catch(() => {});
        }
        this.size = 0;
      }
      await this.fsp.appendFile(this.file, chunk);
      this.size += Buffer.byteLength(chunk);
    }
  }
}

/**
 * How long to wait between two updates that each carry the whole answer so far: as good as at
 * once while it is short, less often as it grows. At a fixed 30 ms a long answer cost the square
 * of its length (a 20 KB one ~20 MB).
 */
export function deltaGap(length) {
  return Math.min(400, Math.max(30, Math.round(length / 60)));
}

/**
 * Lines to one device over a link that may be slower than the agent, or dead and not yet known
 * to be: once `highWater` bytes wait to go out, updates that carry the whole text are not queued
 * behind each other, only the newest is kept and goes out when there is room (or before the next
 * line of another kind, so the order stays).
 */
export class NewestTextWriter {
  constructor(res, { highWater = 256 * 1024 } = {}) {
    this.res = res;
    this.highWater = highWater;
    this.held = null;
    this.dropped = 0;
    res.on("drain", () => this.release());
  }

  write(obj) {
    if (this.res.writableEnded || this.res.destroyed) return;
    if (obj.type === "delta" && this.res.writableLength > this.highWater) {
      if (this.held) this.dropped++;
      this.held = obj;
      return;
    }
    // "done" carries the final text itself.
    if (obj.type === "delta" || obj.type === "done") this.held = null;
    this.release();
    this.res.write(JSON.stringify(obj) + "\n");
  }

  release() {
    const h = this.held;
    this.held = null;
    if (h && !this.res.writableEnded && !this.res.destroyed) this.res.write(JSON.stringify(h) + "\n");
  }
}

/** Runs `listen` again until the port is free: another host may hold it (a hand-over, a second host). */
export function listenPatiently(server, port, host, { log = () => {}, firstMs = 500, maxMs = 60_000 } = {}) {
  let wait = firstMs;
  let said = false;
  server.on("error", (e) => {
    if (e.code !== "EADDRINUSE") return log(e.message);
    if (!said) log(`${e.message}; trying again until it is free`);
    said = true;
    setTimeout(() => server.listen(port, host), wait).unref();
    wait = Math.min(maxMs, wait * 2);
  });
  server.on("listening", () => {
    wait = firstMs;
    if (said) log("listening now");
    said = false;
  });
  server.listen(port, host);
}
