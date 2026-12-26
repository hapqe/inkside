// Every host test that needs neither a real account, a device nor the live bridge, three at a
// time, each in a process of its own (they start their own hosts). Run: npm run test:all
import { spawn } from "node:child_process";
import { readdirSync, mkdtempSync, createWriteStream } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const dir = path.dirname(fileURLToPath(import.meta.url));
// Left out: *_live (real models, a real account) and test_tts (needs the voice installed).
const skip = /_live\.mjs$|^test_(tts|all)\.mjs$/;
const names = readdirSync(dir).filter((n) => /^test_.*\.mjs$/.test(n) && !skip.test(n)).sort();
const logs = mkdtempSync(path.join(tmpdir(), "inkside-tests-"));
const LIMIT_MS = 5 * 60_000;
let failed = 0;

function run(name) {
  return new Promise((done) => {
    const t0 = Date.now();
    const log = path.join(logs, `${name}.log`);
    const out = createWriteStream(log);
    const child = spawn(process.execPath, [path.join(dir, name)], { cwd: path.dirname(dir), stdio: ["ignore", "pipe", "pipe"] });
    child.stdout.pipe(out, { end: false });
    child.stderr.pipe(out, { end: false });
    const timer = setTimeout(() => child.kill("SIGKILL"), LIMIT_MS);
    child.on("close", (code) => {
      clearTimeout(timer);
      out.end();
      if (code !== 0) failed++;
      console.log(`${code === 0 ? "ok   " : "FAIL "} ${name}  ${Math.round((Date.now() - t0) / 1000)} s${code === 0 ? "" : `  exit ${code}, ${log}`}`);
      done();
    });
  });
}

const queue = [...names];
await Promise.all(Array.from({ length: 3 }, async () => {
  while (queue.length) await run(queue.shift());
}));
console.log(failed ? `${failed} of ${names.length} failed` : `all ${names.length} passed`);
process.exit(failed ? 1 : 0);
