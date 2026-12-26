/**
 * Adaptive practice (src/practice.mjs + the practice part of src/learning.mjs): the POMDP,
 * particle filter, MPC with its ZPD guard, the MAP fit, the GBM prior, the judges' parsers,
 * and the store's problem lifecycle with its guardrails. No network, no model calls.
 *
 *   node scripts/test_practice.mjs
 */
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import * as P from "../src/practice.mjs";
import { LearningStore, formatLearningContext, learningProgress } from "../src/learning.mjs";

let passed = 0;
async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log(`ok   ${name}`);
  } catch (e) {
    console.error(`FAIL ${name}\n${e?.stack || e}`);
    process.exitCode = 1;
  }
}

const solved = (a, n) => ({
  difficulty: a,
  status: "solved",
  attempts: Array.from({ length: n }, () => ({ meaningful: true })),
});
const mod = (problems, name = "m") => ({ name, createdAt: new Date().toISOString(), problems });

await test("transition falls monotonically towards the mastery ceiling, faster on harder problems", () => {
  const th = { c1: 1.2, c2: 0.6, tau: 0.3 };
  let se = th.c1 + th.c2;
  for (let i = 0; i < 30; i++) {
    const next = P.transition(se, th, 1);
    assert.ok(next < se && next > th.c2);
    se = next;
  }
  const s0 = th.c1 + th.c2;
  assert.ok(P.transition(s0, th, 3) < P.transition(s0, th, 0));
});

await test("desired difficulty from the 0.2 / 0.4 / 0.6 thresholds, shaped reward", () => {
  assert.equal(P.desiredDifficulty(1), 0);
  assert.equal(P.desiredDifficulty(0.6), 1);
  assert.equal(P.desiredDifficulty(0.5), 1);
  assert.equal(P.desiredDifficulty(0.4), 2);
  assert.equal(P.desiredDifficulty(0.2), 3);
  assert.equal(P.desiredDifficulty(0), 3);
  assert.equal(P.reward(2, 2), 1);
  assert.equal(P.reward(1, 2), 0.75);
  assert.equal(P.reward(0, 3), 0.25);
});

await test("censored likelihood: not solved after k is P(O > k)", () => {
  const lam = 2;
  const pmf = [0, 1, 2].map((k) => Math.exp(P.poissonLogPmf(k, lam)));
  assert.ok(Math.abs(Math.exp(P.poissonLogSurvival(2, lam)) - (1 - pmf[0] - pmf[1] - pmf[2])) < 1e-9);
});

await test("an empty module starts easy, with an even prior", () => {
  const s = P.moduleState(mod([]));
  assert.equal(s.recommended, 0);
  assert.ok(Math.abs(s.pFast - 0.5) < 1e-9);
  assert.ok(s.skill < 1e-9);
});

await test("few meaningful attempts make the student look faster than many", () => {
  const quick = P.moduleState(mod([solved(0, 1), solved(0, 1), solved(1, 1), solved(1, 1)]));
  const slow = P.moduleState(mod([solved(0, 4), solved(0, 4), solved(1, 6), solved(1, 5)]));
  assert.ok(quick.pFast > slow.pFast, `${quick.pFast} vs ${slow.pFast}`);
  assert.ok(quick.recommended >= slow.recommended);
});

await test("ZPD guard: many attempts on easy problems keep the next one easy", () => {
  const s = P.moduleState(mod([solved(0, 4), solved(0, 5)]));
  assert.equal(s.recommended, 0);
});

await test("planning is deterministic and stays within one level of the desired difficulty", () => {
  const m = mod([solved(0, 1), solved(0, 1), solved(2, 2)]);
  const a = P.moduleState(m);
  const b = P.moduleState(m);
  assert.deepEqual(a.q, b.q);
  assert.ok(Math.abs(a.recommended - Math.round(a.expectedDesired)) <= 1);
});

await test("a simulated fast learner climbs to very hard; a slow one more slowly", () => {
  function run(truth, n) {
    const rng = P.mulberry32(7);
    const m = mod([]);
    let se = truth.c1 + truth.c2;
    // The expected count, rounded: a noise-free student.
    for (let t = 0; t < n; t++) {
      const a = P.moduleState(m).recommended;
      se = P.transition(se, truth, a);
      m.problems.push(solved(a, Math.max(1, Math.round(P.rate(se, a) + (rng() - 0.5) * 0.2))));
    }
    return m.problems.map((p) => p.difficulty);
  }
  const fast = run({ c1: 1.2, c2: 0.3, tau: 0.5 }, 8);
  const slow = run({ c1: 2.4, c2: 1.0, tau: 0.1 }, 8);
  const firstVeryHard = (xs) => (xs.indexOf(3) < 0 ? 99 : xs.indexOf(3));
  assert.ok(fast.includes(3), `fast: ${fast}`);
  assert.ok(firstVeryHard(fast) <= firstVeryHard(slow), `fast ${fast} slow ${slow}`);
});

await test("abandoned problems do not count; a shown solution is censored", () => {
  const m = mod([
    solved(0, 1),
    { difficulty: 1, status: "abandoned", attempts: [] },
    { difficulty: 2, status: "solution_shown", attempts: [{ meaningful: true }, { meaningful: false }] },
  ]);
  assert.deepEqual(P.historyOf(m), [
    { a: 0, obs: { count: 1, censored: false } },
    { a: 2, obs: { count: 1, censored: true } },
  ]);
});

await test("MAP fit tells a fast history from a slow one", () => {
  const hist = (th) => {
    let se = th.c1 + th.c2;
    return [0, 0, 1, 1, 2, 2, 3, 3].map((a) => {
      se = P.transition(se, th, a);
      return { a, obs: { count: Math.round(P.rate(se, a)), censored: false } };
    });
  };
  const fast = P.fitHistory(hist({ c1: 2.6, c2: 0.4, tau: 0.5 }));
  const slow = P.fitHistory(hist({ c1: 2.6, c2: 0.4, tau: 0.1 }));
  assert.ok(fast.tau > slow.tau, `${fast.tau} vs ${slow.tau}`);
  assert.equal(P.fitHistory(hist({ c1: 1, c2: 1, tau: 0.3 }).slice(0, 2)), null);
});

await test("GBM learns a separable rule", () => {
  const X = [];
  const y = [];
  for (let i = 0; i < 20; i++) {
    const a = i / 20;
    X.push([a, (i * 7) % 5]);
    y.push(a > 0.5 ? 1 : 0);
  }
  const m = P.trainGbm(X, y);
  assert.ok(P.predictGbm(m, [0.9, 2]) > 0.8);
  assert.ok(P.predictGbm(m, [0.1, 2]) < 0.2);
});

await test("initial belief: none without history, the gentle prior with a little, the GBM with enough", () => {
  assert.equal(P.initialBelief([]).source, "none");
  const now = Date.now();
  const timed = (a, n, i) => ({
    ...solved(a, n),
    startedAt: new Date(now + i * 600000).toISOString(),
    endedAt: new Date(now + i * 600000 + n * 120000).toISOString(),
  });
  const quickMod = () => mod([0, 0, 1, 2, 3, 3].map((a, i) => timed(a, 1, i)));
  const slowMod = () => mod([0, 0, 0, 1, 1, 1].map((a, i) => timed(a, 5, i)));
  const few = P.initialBelief([quickMod()]);
  assert.equal(few.source, "prior");
  assert.ok(few.pFast >= 0.3 && few.pFast <= 0.7);
  const many = [];
  for (let i = 0; i < 8; i++) many.push(i % 2 ? quickMod() : slowMod());
  const b = P.initialBelief(many);
  assert.ok(b.fitted.length > 0);
  assert.ok(["model", "prior"].includes(b.source));
  assert.ok(b.pFast >= 0.1 && b.pFast <= 0.9);
});

await test("judges' replies are parsed", () => {
  assert.equal(P.parseReflection('{"reflection": 1}'), 1);
  assert.equal(P.parseReflection('```json\n{"reflection":0}\n```'), 0);
  assert.equal(P.parseReflection("maybe"), null);
  assert.equal(P.parseChatQuality("7"), 7);
  assert.equal(P.parseChatQuality("Score: 10"), 10);
  assert.equal(P.parseChatQuality("none"), null);
  assert.match(P.chatQualityPrompt({ task: "∫x e^x dx", messages: [{ text: "why u = x?" }] }), /1\. why u = x\?/);
});

// ---- Store ---------------------------------------------------------------------------------

const dir = await fs.mkdtemp(path.join(os.tmpdir(), "inkside-practice-"));
const store = new LearningStore(dir);
await store.init();
const project = "Analysis";

await test("plan → start → attempts → solved, one open problem per module", async () => {
  const plan = await store.practicePlan({ project, module: "Integration by parts" });
  assert.equal(plan.accepted, true);
  assert.equal(plan.nextDifficulty, "easy");
  assert.equal(plan.open, null);
  const st = await store.practiceStart({ project, module: "integration by parts", difficulty: "easy", task: "∫ x e^x dx", chatId: "c1" });
  assert.equal(st.accepted, true);
  assert.equal(st.problemId, "p1");
  const again = await store.practiceStart({ project, module: "Integration by parts", difficulty: "easy", task: "∫ x sin x dx" });
  assert.equal(again.accepted, false);
  const a1 = await store.practiceAttempt({ project, problemId: "p1", change: "u = e^x, stuck", meaningful: true, correct: false });
  assert.equal(a1.meaningfulAttempts, 1);
  const a2 = await store.practiceAttempt({ project, problemId: "p1", change: "fixed a sign", meaningful: false, correct: false });
  assert.equal(a2.meaningfulAttempts, 1);
  const a3 = await store.practiceAttempt({ project, problemId: "p1", change: "u = x instead: x e^x − e^x", meaningful: true, correct: true });
  assert.equal(a3.status, "solved");
  assert.equal(a3.meaningfulAttempts, 2);
  assert.ok(a3.finished && a3.finished.problemId === "p1");
  assert.ok(P.DIFFICULTIES.includes(a3.nextDifficulty));
});

await test("guardrail: no partial or full solution before a meaningful attempt", async () => {
  await store.practiceStart({ project, module: "Integration by parts", difficulty: "easy", task: "∫ ln x dx", chatId: "c1" });
  const h4 = await store.hintStep({ project, problemId: "p2", level: 4, reason: "asked" });
  assert.equal(h4.accepted, false);
  const shown = await store.practiceEnd({ project, problemId: "p2", outcome: "solution_shown" });
  assert.equal(shown.accepted, false);
  const h1 = await store.hintStep({ project, problemId: "p2", level: 1 });
  assert.equal(h1.accepted, true);
  assert.equal(h1.problem, "p2");
  await store.practiceAttempt({ project, problemId: "p2", change: "tried u = ln x, dv = dx", meaningful: true, correct: false });
  const ok = await store.practiceEnd({ project, problemId: "p2", outcome: "solution_shown" });
  assert.equal(ok.accepted, true);
});

await test("abandoning is always allowed and teaches the model nothing", async () => {
  await store.practiceStart({ project, module: "Integration by parts", difficulty: "medium", task: "∫ x² e^x dx", chatId: "c1" });
  const r = await store.practiceEnd({ project, problemId: "p3", outcome: "abandoned" });
  assert.equal(r.accepted, true);
  assert.equal(r.finished, undefined);
});

await test("a problem from a learning goal closes that goal", async () => {
  await store.setGoals({ project, document: "Blatt 3.pdf", goals: [{ task: "Aufgabe 1" }] });
  await store.practiceStart({
    project,
    module: "Integration by parts",
    difficulty: "easy",
    task: "Aufgabe 1",
    goalId: "g1",
    document: "Blatt 3.pdf",
    chatId: "c2",
  });
  await store.practiceAttempt({ project, problemId: "p4", change: "full working", meaningful: true, correct: true });
  const snap = await store.snapshot(project);
  assert.equal(snap.goals["Blatt 3.pdf"].items[0].status, "solved_by_student");
});

await test("student messages land on the open problem of their chat, with judge labels", async () => {
  await store.practiceStart({ project, module: "Substitution", difficulty: "easy", task: "∫ 2x cos(x²) dx", chatId: "c3" });
  assert.equal(await store.practiceNoteMessage({ project, chatId: "other", text: "hi" }), null);
  const at = await store.practiceNoteMessage({ project, chatId: "c3", text: "I thought u = cos, but the x stays. Why?" });
  assert.deepEqual(at, { problemId: "p5", index: 0 });
  await store.practiceLabel({ project, ...at, reflection: 1 });
  await store.practiceAttempt({ project, problemId: "p5", change: "u = x²", meaningful: true, correct: true });
  await store.practiceLabel({ project, problemId: "p5", chatQuality: 8 });
  const view = learningProgress(await store.snapshot(project));
  const sub = view.practice.find((m) => m.module === "Substitution");
  assert.equal(sub.reflection, 1);
  assert.equal(sub.chatQuality, 8);
  assert.equal(sub.solved, 1);
  const ibp = view.practice.find((m) => m.module === "Integration by parts");
  assert.equal(ibp.solved, 2);
  assert.equal(ibp.solutionShown, 1);
});

await test("the second module starts from the first one's behaviour; the prompt lists modules", async () => {
  const snap = await store.snapshot(project);
  assert.equal(snap.practice.modules["substitution"].prior.source, "prior");
  const text = formatLearningContext(snap, {});
  assert.match(text, /Practice modules/);
  assert.match(text, /Integration by parts: next /);
  assert.match(text, /practice_plan/);
  // Another project sees none of it.
  assert.doesNotMatch(formatLearningContext(await store.snapshot("Other"), {}), /Practice modules/);
});

await fs.rm(dir, { recursive: true, force: true });
console.log(`\n${passed} passed${process.exitCode ? ", some FAILED" : ""}`);
