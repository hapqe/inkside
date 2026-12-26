/**
 * Uploads of a document's ink as a patch: what a device changed between the copy both sides
 * agree on (the base) and its new copy, as the bytes kept from the start and the end of the base
 * and the new bytes between them. Handwriting is appended as it is written, so a minute of it is
 * a few KB in the middle of a file of 10-20 MB that used to go up whole every minute.
 *
 * The device sends the base's size and checksum and the result's checksum: a base that is not
 * the copy here, or a result that does not come out as the device's, writes nothing (the device
 * then sends the whole file).
 */
import crypto from "node:crypto";

const sha256 = (buf) => crypto.createHash("sha256").update(buf).digest("hex");

/**
 * @param {Buffer} current the file as it is here
 * @param {{baseSize: number, baseSha256: string, prefix: number, suffix: number, middle: Buffer, sha256: string}} p
 * @returns {{ buf: Buffer } | { status: number, error: string }}
 */
export function applyPatch(current, p) {
  const prefix = Number(p.prefix), suffix = Number(p.suffix), baseSize = Number(p.baseSize);
  if (![prefix, suffix, baseSize].every((n) => Number.isInteger(n) && n >= 0) || !Buffer.isBuffer(p.middle)) {
    return { status: 400, error: "malformed patch" };
  }
  if (!current || current.length !== baseSize || prefix + suffix > baseSize
      || sha256(current) !== String(p.baseSha256 || "").toLowerCase()) {
    return { status: 412, error: "the patch is for another copy of this file; send it whole" };
  }
  const buf = Buffer.concat([current.subarray(0, prefix), p.middle, current.subarray(baseSize - suffix)]);
  if (sha256(buf) !== String(p.sha256 || "").toLowerCase()) {
    return { status: 400, error: "the patched file does not come out as sent; nothing was written", damaged: true };
  }
  return { buf };
}

/** Where two versions differ: the bytes they share at the start and at the end, and `next`'s between. */
export function diff(prev, next) {
  const n = Math.min(prev.length, next.length);
  let prefix = 0;
  while (prefix < n && prev[prefix] === next[prefix]) prefix++;
  let suffix = 0;
  while (suffix < n - prefix && prev[prev.length - 1 - suffix] === next[next.length - 1 - suffix]) suffix++;
  return { prefix, suffix, middle: next.subarray(prefix, next.length - suffix) };
}

/**
 * The copy each recently changed document's ink replaced, so the other devices, which still have
 * it, can be sent what changed instead of the whole file (10-20 MB for a long document, after
 * every minute of writing on another device).
 */
export class PreviousVersions {
  constructor(max = 8, maxBytes = 100_000_000) {
    this.max = max;
    this.maxBytes = maxBytes;
    this.map = new Map();
  }

  /** `rel` is about to be replaced; `buf` is what it holds now. */
  remember(rel, buf) {
    this.map.delete(rel);
    this.map.set(rel, { sha: sha256(buf), buf });
    let bytes = 0;
    for (const e of this.map.values()) bytes += e.buf.length;
    // The oldest go first: the documents written in just now are the ones others are behind on.
    while (this.map.size > this.max || (bytes > this.maxBytes && this.map.size > 1)) {
      const [k, e] = this.map.entries().next().value;
      bytes -= e.buf.length;
      this.map.delete(k);
    }
  }

  /** The replaced copy of `rel`, when it is the one with checksum `sha`; else null. */
  get(rel, sha) {
    const e = this.map.get(rel);
    return e && e.sha === String(sha || "").toLowerCase() ? e.buf : null;
  }
}
