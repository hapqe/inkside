// A host whose libuv pool is stuck must still exit: process.exit hangs joining the workers
// (2026-11-29 outage), exitSurely / hardExit don't. Each worker is parked on opening a FIFO
// nobody writes to.
import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";

const dir = mkdtempSync(path.join(tmpdir(), "exit-surely-"));
const fifo = path.join(dir, "fifo");
execFileSync("mkfifo", [fifo]);
const mod = new URL("../src/exitSurely.mjs", import.meta.url).href;

function run(how) {
  const code = `
    import fs from "node:fs";
    import { exitSurely, hardExit } from ${JSON.stringify(mod)};
    for (let i = 0; i < 4; i++) fs.open(${JSON.stringify(fifo)}, "r", () => {});
    setTimeout(() => { ${how} }, 300);`;
  return new Promise((resolve) => {
    const t0 = Date.now();
    const child = spawn(process.execPath, ["--input-type=module", "-e", code], { stdio: "ignore", env: { ...process.env, UV_THREADPOOL_SIZE: "4" } });
    const limit = setTimeout(() => { child.kill("SIGKILL"); resolve({ hung: true }); }, 8000);
    child.on("exit", () => { clearTimeout(limit); resolve({ hung: false, ms: Date.now() - t0 }); });
  });
}

let failed = 0;
const check = (name, ok, detail) => { console.log(`${ok ? "ok  " : "FAIL"} ${name} ${detail}`); if (!ok) failed++; };

const plain = await run("process.exit(1)");
console.log(`(process.exit with a stuck pool: ${plain.hung ? "hangs, as on 2026-11-29" : "exited in " + plain.ms + " ms"})`);
const surely = await run("exitSurely(1, 1000)");
check("exitSurely ends a stuck process", !surely.hung, surely.hung ? "hung" : `${surely.ms} ms`);
const hard = await run("hardExit()");
check("hardExit ends a stuck process", !hard.hung && hard.ms < 2000, hard.hung ? "hung" : `${hard.ms} ms`);

rmSync(dir, { recursive: true, force: true });
process.exit(failed ? 1 : 0);
