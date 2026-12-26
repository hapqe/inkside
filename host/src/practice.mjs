/**
 * Adaptive practice in Learning Mode: which difficulty the student's next practice problem
 * should have, from a model of how this student learns.
 *
 * Carried over from Chung, Zhang, Kung, H. Bastani, O. Bastani, "Effective Personalized AI
 * Tutors via LLM-Guided Reinforcement Learning" (SSRN 6423358), Appendix B:
 *
 *   - A practice "module" (a chapter-sized topic, named by the tutor) is one POMDP. Its latent
 *     state is θ = (c1, c2, τ): initial performance c1, mastery ceiling c2 (the effort left at
 *     mastery) and learning speed τ. SE_t, the expected number of meaningful attempts a
 *     reference problem needs, starts at c1 + c2 and falls towards c2:
 *         SE_{t+1} = (SE_t − c2)·exp(−τ(η + a_t·δ)) + c2,     η = 1.2, δ = 1
 *     so harder problems (a = 0 easy … 3 very hard) teach more.
 *   - The observation is the number of MEANINGFUL attempts the student needed (an attempt
 *     counts only if it changes the approach, method, logic or result, not a fixed slip or a
 *     neater rewrite; the tutor judges each hand-in), Poisson with rate
 *         λ = max(SE_{t+1}·(1 + a_t)·(1 − slip), ε),   slip = 0.1.
 *     A problem whose solution had to be shown is a censored observation (it needed more
 *     attempts than the student made); a problem left without work teaches nothing either way
 *     and is left out.
 *   - The belief is a particle filter over θ; transitions are deterministic given θ, so the
 *     weights are recomputed from the prior and the history every time.
 *   - The desired difficulty comes from normalised skill NSE = (SE − c2)/c1 against the
 *     thresholds 0.2 / 0.4 / 0.6; the shaped reward is 1 on a match and
 *     max(0, 1 − 0.25·|a − a_exp|) otherwise. The next difficulty is chosen by model predictive
 *     control: 50 Monte-Carlo rollouts per action over 10 steps, the first step fixed, then the
 *     greedy policy of a state drawn from the belief.
 *   - The initial belief mixes "fast" (τ ≥ 0.3) and "slow" particles with the probability a
 *     gradient-boosted model gives from the student's behaviour in earlier modules (difficulty,
 *     time to solve, meaningful attempts, their growth, and the LLM-judged chat quality and
 *     reflective engagement).
 *
 * What differs, and why:
 *   - The paper's θ range (c1, c2 ∈ [1, 7]) fits coding problems run against tests many times.
 *     Handwritten and typed maths/science work is handed in far fewer times, so the grid here
 *     is scaled down (c1 ∈ [0.4, 2.6], c2 ∈ [0.3, 1.6]); τ keeps the paper's [0.1, 0.5].
 *   - There is no pilot study to take particles or train the GBM from. Particles are a grid
 *     over that range plus the MAP fits of the student's own earlier modules; the GBM is
 *     trained on the student's own earlier modules once there are enough of them (6, with both
 *     kinds), and until then a small hand-set logistic prior (clamped near ½) stands in.
 *   - No T_max: a module goes on as long as the student practises it.
 *   - ZPD guard on the MPC choice (see planDifficulty): the paper's reward over a 10-step
 *     lookahead favours racing to "very hard"; here the choice stays within one level of the
 *     expected desired difficulty, and a near tie goes to the level closer to it.
 */

export const DIFFICULTIES = ["easy", "medium", "hard", "very hard"];

export const MODEL = Object.freeze({
  eta: 1.2,
  deltaKnowledge: 1,
  slip: 0.1,
  eps: 1e-6,
  thresholds: [0.2, 0.4, 0.6],
  horizon: 10,
  rollouts: 50,
  /** τ at or above this is a "fast" learner (the paper's τ_high class). */
  tauFast: 0.3,
});

const GRID_C1 = [0.4, 0.8, 1.2, 1.8, 2.6];
const GRID_C2 = [0.3, 0.6, 1.0, 1.6];
const GRID_TAU = [0.1, 0.2, 0.3, 0.4, 0.5];

/** Finer grid for the MAP fit of a finished history. */
const FIT_C1 = range(0.2, 3.0, 0.2);
const FIT_C2 = range(0.2, 2.0, 0.2);
const FIT_TAU = range(0.1, 0.5, 0.05);

function range(a, b, step) {
  const out = [];
  for (let x = a; x <= b + 1e-9; x += step) out.push(Math.round(x * 1000) / 1000);
  return out;
}

export function gridParticles() {
  const out = [];
  for (const c1 of GRID_C1) for (const c2 of GRID_C2) for (const tau of GRID_TAU) out.push({ c1, c2, tau });
  return out;
}

// ---- POMDP -----------------------------------------------------------------------------

export function transition(se, th, a) {
  const d = th.tau * (MODEL.eta + a * MODEL.deltaKnowledge);
  return (se - th.c2) * Math.exp(-d) + th.c2;
}

export function rate(se, a) {
  return Math.max(se * (1 + a) * (1 - MODEL.slip), MODEL.eps);
}

export function normalizedSkill(se, th) {
  return (se - th.c2) / th.c1;
}

/** The difficulty that fits a normalised skill: 0 easy … 3 very hard. */
export function desiredDifficulty(nse) {
  return MODEL.thresholds.reduce((k, t) => k + (nse <= t ? 1 : 0), 0);
}

export function reward(a, aExp) {
  return a === aExp ? 1 : Math.max(0, 1 - 0.25 * Math.abs(a - aExp));
}

function logFactorial(k) {
  let s = 0;
  for (let i = 2; i <= k; i++) s += Math.log(i);
  return s;
}

export function poissonLogPmf(k, lambda) {
  return k * Math.log(lambda) - lambda - logFactorial(k);
}

/** log P(O > k): the student had not solved it after k meaningful attempts. */
export function poissonLogSurvival(k, lambda) {
  let cdf = 0;
  for (let i = 0; i <= k; i++) cdf += Math.exp(poissonLogPmf(i, lambda));
  return Math.log(Math.max(1 - cdf, 1e-12));
}

function logLik(obs, lambda) {
  const k = Math.max(0, Math.round(obs.count));
  return obs.censored ? poissonLogSurvival(k, lambda) : poissonLogPmf(k, lambda);
}

/**
 * Steps that inform the model, oldest first: { a, obs: { count, censored } }. A problem left
 * without work (abandoned) or still open is not a step.
 */
export function historyOf(module) {
  const out = [];
  for (const p of module?.problems || []) {
    if (p.status === "solved") out.push({ a: p.difficulty, obs: { count: Math.max(1, meaningfulCount(p)), censored: false } });
    else if (p.status === "solution_shown") out.push({ a: p.difficulty, obs: { count: meaningfulCount(p), censored: true } });
  }
  return out;
}

export function meaningfulCount(p) {
  return (p?.attempts || []).filter((x) => x.meaningful).length;
}

// ---- Belief ------------------------------------------------------------------------------

/** Prior weights: p on the fast particles, 1 − p on the slow ones, uniform within each. */
export function priorWeights(particles, pFast) {
  const p = Number.isFinite(pFast) ? Math.min(0.99, Math.max(0.01, pFast)) : 0.5;
  const nFast = particles.filter((t) => t.tau >= MODEL.tauFast).length;
  const nSlow = particles.length - nFast;
  return particles.map((t) =>
    t.tau >= MODEL.tauFast ? (nFast ? p / nFast : 0) : nSlow ? (1 - p) / nSlow : 0
  );
}

/**
 * The belief after a history: particle weights and each particle's current SE. Steps 1–3 of
 * B.1.3 (propagate, Poisson weighting, normalise), replayed from the prior.
 */
export function beliefAfter(history, { particles, prior }) {
  const n = particles.length;
  const logw = prior.map((w) => (w > 0 ? Math.log(w) : -Infinity));
  const se = particles.map((t) => t.c1 + t.c2);
  for (const step of history) {
    for (let j = 0; j < n; j++) {
      se[j] = transition(se[j], particles[j], step.a);
      if (step.obs) logw[j] += logLik(step.obs, rate(se[j], step.a));
    }
  }
  const m = Math.max(...logw);
  let sum = 0;
  const w = logw.map((l) => {
    const v = Number.isFinite(l) ? Math.exp(l - m) : 0;
    sum += v;
    return v;
  });
  return { particles, weights: w.map((v) => v / (sum || 1)), se };
}

export function summarizeBelief(b) {
  let nse = 0;
  let pFast = 0;
  let tau = 0;
  const desired = [0, 0, 0, 0];
  const expectedAttempts = [0, 0, 0, 0];
  b.particles.forEach((t, j) => {
    const w = b.weights[j];
    if (!w) return;
    const x = normalizedSkill(b.se[j], t);
    nse += w * x;
    tau += w * t.tau;
    if (t.tau >= MODEL.tauFast) pFast += w;
    desired[desiredDifficulty(x)] += w;
    for (let a = 0; a < 4; a++) expectedAttempts[a] += w * rate(transition(b.se[j], t, a), a);
  });
  return {
    normalizedSkill: nse,
    /** 0 = where the module started, 1 = at the student's mastery ceiling. */
    skill: Math.min(1, Math.max(0, 1 - nse)),
    pFast,
    tau,
    desired,
    expectedAttempts,
  };
}

// ---- Control -----------------------------------------------------------------------------

export function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function hashSeed(s) {
  let h = 2166136261;
  for (const ch of String(s)) h = Math.imul(h ^ ch.charCodeAt(0), 16777619);
  return h >>> 0;
}

function sampleIndex(weights, u) {
  let acc = 0;
  for (let j = 0; j < weights.length; j++) {
    acc += weights[j];
    if (u < acc) return j;
  }
  return weights.length - 1;
}

/**
 * Model predictive control (B.1.5): Q̂(b, a) from Monte-Carlo rollouts, the first action fixed
 * to a, then the greedy action of a state drawn from the belief; γ = 1. The rollouts share
 * their random draws across the four actions, so the comparison is not noise. Observations
 * are not sampled: neither the reward nor the rollout policy depends on them.
 */
export function planDifficulty(b, { rng = Math.random, horizon = MODEL.horizon, rollouts = MODEL.rollouts } = {}) {
  const draws = [];
  for (let m = 0; m < rollouts; m++) draws.push([sampleIndex(b.weights, rng()), sampleIndex(b.weights, rng())]);
  const q = [0, 0, 0, 0];
  for (let a = 0; a < 4; a++) {
    let total = 0;
    for (const [j, k] of draws) {
      const tj = b.particles[j];
      const tk = b.particles[k];
      let seT = b.se[j];
      let seP = b.se[k];
      let act = a;
      for (let h = 0; h < horizon; h++) {
        total += reward(act, desiredDifficulty(normalizedSkill(seT, tj)));
        seT = transition(seT, tj, act);
        seP = transition(seP, tk, act);
        act = desiredDifficulty(normalizedSkill(seP, tk));
      }
    }
    q[a] = total / rollouts;
  }
  // ZPD guard (Inkside): only levels within one of the expected desired difficulty, and on a
  // near tie (Monte-Carlo noise) the one closer to it. Unguarded, a 10-step lookahead prefers
  // racing to "very hard", even after a student needed many attempts on easy problems.
  let aExp = 0;
  b.particles.forEach((t, j) => (aExp += b.weights[j] * desiredDifficulty(normalizedSkill(b.se[j], t))));
  const allowed = [0, 1, 2, 3].filter((a) => Math.abs(a - Math.round(aExp)) <= 1);
  let best = allowed[0];
  for (const a of allowed) if (q[a] > q[best] + 1e-9) best = a;
  for (const a of allowed) {
    if (Math.abs(a - aExp) < Math.abs(best - aExp) && q[a] >= q[best] - TIE_MARGIN) best = a;
  }
  return { difficulty: best, q, expectedDesired: aExp };
}

/** Q differences below this are rollout noise, not a reason to leave the desired level. */
const TIE_MARGIN = 0.1;

// ---- Fitting earlier modules ----------------------------------------------------------------

/** MAP (flat prior = maximum likelihood) θ for one history, on a fine grid. Null if too short. */
export function fitHistory(history, { minSteps = 3 } = {}) {
  const steps = history.filter((s) => s.obs);
  if (steps.length < minSteps) return null;
  let best = null;
  for (const c1 of FIT_C1) {
    for (const c2 of FIT_C2) {
      for (const tau of FIT_TAU) {
        const th = { c1, c2, tau };
        let se = c1 + c2;
        let ll = 0;
        for (const s of history) {
          se = transition(se, th, s.a);
          if (s.obs) ll += logLik(s.obs, rate(se, s.a));
        }
        if (!best || ll > best.ll) best = { ...th, ll };
      }
    }
  }
  return best;
}

// ---- Features and the initial belief --------------------------------------------------------

export const FEATURES = [
  "difficultyMean",
  "difficultySd",
  "difficultySlope",
  "minutesMean",
  "minutesSd",
  "minutesSlope",
  "adjMinutesMean",
  "adjMinutesSlope",
  "attemptsMean",
  "attemptsSd",
  "attemptsSlope",
  "attemptsGrowth",
  "chatQualityFirst",
  "reflectionRate",
];

/** Values a missing feature takes (a module without chats, a single problem). */
const NEUTRAL = {
  difficultyMean: 1,
  difficultySd: 0.5,
  difficultySlope: 0,
  minutesMean: 10,
  minutesSd: 5,
  minutesSlope: 0,
  adjMinutesMean: 5,
  adjMinutesSlope: 0,
  attemptsMean: 1.5,
  attemptsSd: 0.7,
  attemptsSlope: 0,
  attemptsGrowth: 0,
  chatQualityFirst: 5,
  reflectionRate: 0.12,
};

function mean(xs) {
  return xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : NaN;
}

function sd(xs) {
  if (xs.length < 2) return NaN;
  const m = mean(xs);
  return Math.sqrt(xs.reduce((a, x) => a + (x - m) ** 2, 0) / (xs.length - 1));
}

/** Least-squares slope over the index (time order). */
function slope(xs) {
  if (xs.length < 2) return NaN;
  const n = xs.length;
  const mx = (n - 1) / 2;
  const my = mean(xs);
  let num = 0;
  let den = 0;
  xs.forEach((y, i) => {
    num += (i - mx) * (y - my);
    den += (i - mx) ** 2;
  });
  return den ? num / den : NaN;
}

function minutesOf(p) {
  const a = Date.parse(p.startedAt || "");
  const b = Date.parse(p.endedAt || "");
  if (!Number.isFinite(a) || !Number.isFinite(b) || b < a) return NaN;
  // A problem left open overnight says nothing about speed: capped at three hours.
  return Math.min(180, (b - a) / 60000);
}

/** Behaviour in one module, as features (B.2 (i)–(vi), plus the reflection rate). */
export function moduleFeatures(module) {
  const done = (module?.problems || []).filter((p) => p.status === "solved" || p.status === "solution_shown");
  if (!done.length) return null;
  const diff = done.map((p) => p.difficulty);
  const mins = done.map(minutesOf).filter(Number.isFinite);
  const adj = done
    .map((p) => {
      const m = minutesOf(p);
      return Number.isFinite(m) ? m / (1 + p.difficulty) : NaN;
    })
    .filter(Number.isFinite);
  const att = done.map((p) => Math.max(p.status === "solved" ? 1 : 0, meaningfulCount(p)));
  const growth = [];
  for (let i = 1; i < att.length; i++) growth.push((att[i] - att[i - 1]) / Math.max(1, att[i - 1]));
  const quality = done.map((p) => p.chatQuality).filter((x) => Number.isFinite(x));
  const labels = [];
  for (const p of module.problems || []) {
    for (const m of p.messages || []) if (m.reflection === 0 || m.reflection === 1) labels.push(m.reflection);
  }
  const raw = {
    difficultyMean: mean(diff),
    difficultySd: sd(diff),
    difficultySlope: slope(diff),
    minutesMean: mean(mins),
    minutesSd: sd(mins),
    minutesSlope: slope(mins),
    adjMinutesMean: mean(adj),
    adjMinutesSlope: slope(adj),
    attemptsMean: mean(att),
    attemptsSd: sd(att),
    attemptsSlope: slope(att),
    attemptsGrowth: mean(growth),
    chatQualityFirst: quality.length ? quality[0] : NaN,
    reflectionRate: labels.length ? mean(labels) : NaN,
  };
  const out = {};
  for (const f of FEATURES) out[f] = Number.isFinite(raw[f]) ? raw[f] : NEUTRAL[f];
  return out;
}

/** The features a new module starts from: the mean over the last (up to) three earlier modules. */
export function priorFeatures(earlierModules) {
  const fs = earlierModules.map(moduleFeatures).filter(Boolean).slice(-3);
  if (!fs.length) return null;
  const out = {};
  for (const f of FEATURES) out[f] = mean(fs.map((x) => x[f]));
  return out;
}

export function featureVector(f) {
  return FEATURES.map((k) => f[k]);
}

const sigmoid = (z) => 1 / (1 + Math.exp(-z));

/**
 * A small gradient-boosted classifier (depth-1 trees, logistic loss, Newton leaves): is the
 * student a fast learner in the next module? Trained on the student's own earlier modules.
 */
export function trainGbm(X, y, { rounds = 40, lr = 0.3, minLeaf = 2 } = {}) {
  const n = X.length;
  const pos = y.reduce((a, b) => a + b, 0);
  const base = Math.log((pos + 0.5) / (n - pos + 0.5));
  const F = new Array(n).fill(base);
  const trees = [];
  for (let r = 0; r < rounds; r++) {
    const g = y.map((yi, i) => yi - sigmoid(F[i]));
    const h = F.map((fi) => Math.max(1e-6, sigmoid(fi) * (1 - sigmoid(fi))));
    let best = null;
    for (let f = 0; f < X[0].length; f++) {
      const order = [...Array(n).keys()].sort((a, b) => X[a][f] - X[b][f]);
      let gL = 0;
      let hL = 0;
      const gT = g.reduce((a, b) => a + b, 0);
      const hT = h.reduce((a, b) => a + b, 0);
      for (let i = 0; i < n - 1; i++) {
        const idx = order[i];
        gL += g[idx];
        hL += h[idx];
        if (i + 1 < minLeaf || n - i - 1 < minLeaf) continue;
        const a = X[idx][f];
        const b = X[order[i + 1]][f];
        if (a === b) continue;
        const gR = gT - gL;
        const hR = hT - hL;
        const gain = (gL * gL) / (hL + 1) + (gR * gR) / (hR + 1) - (gT * gT) / (hT + 1);
        if (!best || gain > best.gain) {
          const clampLeaf = (v) => Math.max(-4, Math.min(4, v));
          best = { gain, f, t: (a + b) / 2, left: clampLeaf(gL / (hL + 1)), right: clampLeaf(gR / (hR + 1)) };
        }
      }
    }
    if (!best || best.gain <= 1e-9) break;
    trees.push({ f: best.f, t: best.t, left: best.left, right: best.right });
    for (let i = 0; i < n; i++) F[i] += lr * (X[i][best.f] <= best.t ? best.left : best.right);
  }
  return { base, lr, trees };
}

export function predictGbm(model, x) {
  let z = model.base;
  for (const t of model.trees) z += model.lr * (x[t.f] <= t.t ? t.left : t.right);
  return sigmoid(z);
}

/**
 * Until there is data to learn from: the directions the paper's features point in, kept
 * gentle (0.3–0.7). Fewer and falling meaningful attempts, more productive help-seeking and
 * more reflection mean a faster learner.
 */
export function heuristicPFast(f) {
  const z =
    -0.8 * (f.attemptsMean - 1.5) -
    1.0 * f.attemptsSlope -
    0.5 * f.attemptsGrowth +
    0.12 * (f.chatQualityFirst - 5) +
    2.0 * (f.reflectionRate - 0.12) +
    0.3 * (f.difficultyMean - 1);
  return Math.min(0.7, Math.max(0.3, sigmoid(z)));
}

/**
 * The initial belief of a new module. `earlier` are the student's earlier modules (every
 * project, oldest first; only numbers about behaviour are used, never their content).
 */
export function initialBelief(earlier) {
  const fits = [];
  const examples = [];
  earlier.forEach((m, i) => {
    const fit = fitHistory(historyOf(m));
    if (!fit) return;
    fits.push({ c1: fit.c1, c2: fit.c2, tau: fit.tau });
    const x = priorFeatures(earlier.slice(0, i));
    if (x) examples.push({ x: featureVector(x), y: fit.tau >= MODEL.tauFast ? 1 : 0 });
  });
  const f = priorFeatures(earlier);
  let pFast = 0.5;
  let source = "none";
  if (f) {
    const classes = new Set(examples.map((e) => e.y));
    if (examples.length >= 6 && classes.size === 2) {
      const model = trainGbm(examples.map((e) => e.x), examples.map((e) => e.y));
      pFast = Math.min(0.9, Math.max(0.1, predictGbm(model, featureVector(f))));
      source = "model";
    } else {
      pFast = heuristicPFast(f);
      source = "prior";
    }
  }
  return {
    pFast,
    source,
    // The student's own earlier fits join the grid (the paper's particles from history).
    fitted: fits.slice(-12),
    features: f,
  };
}

export function particlesFor(module) {
  const out = gridParticles();
  const seen = new Set(out.map((t) => `${t.c1}|${t.c2}|${t.tau}`));
  for (const t of module?.prior?.fitted || []) {
    const k = `${t.c1}|${t.c2}|${t.tau}`;
    if (!seen.has(k)) {
      seen.add(k);
      out.push({ c1: t.c1, c2: t.c2, tau: t.tau });
    }
  }
  return out;
}

/** Belief, summary and the planned next difficulty of one module. */
export function moduleState(module, { seed = 0 } = {}) {
  const particles = particlesFor(module);
  const prior = priorWeights(particles, module?.prior?.pFast);
  const history = historyOf(module);
  const b = beliefAfter(history, { particles, prior });
  const summary = summarizeBelief(b);
  const plan = planDifficulty(b, { rng: mulberry32(hashSeed(`${module?.name || ""}|${history.length}|${seed}`)) });
  return { ...summary, steps: history.length, recommended: plan.difficulty, q: plan.q, expectedDesired: plan.expectedDesired };
}

// ---- LLM judges ------------------------------------------------------------------------------

/** Reflective engagement (student agency), one student message at a time (paper, Fig. 30). */
export const REFLECTION_SYSTEM_PROMPT = `You label student turns from a study app (maths, sciences or any subject; the student writes by hand or types). Return only compact JSON with integer fields. Use 1 for present and 0 for absent: {"reflection": 0 or 1}.

Agency/Reflection means the student actively evaluates their own understanding, solution, working, error, feedback, or strategy. Label reflection=1 only when the student does at least one of the following:
(a) contrasts what they think or tried with what happened or what was expected;
(b) identifies a specific gap in their understanding and asks about it;
(c) inspects a particular error, result, or step of their working and asks why it occurs;
(d) questions the rationale, efficiency, or appropriateness of a suggested strategy; or
(e) revises or explains their reasoning in light of feedback.

Do not label reflection=1 for a generic request for help, a request for an answer or a solution, an acknowledgement, or a restatement of the task without evidence of active evaluation.`;

export function reflectionPrompt({ message, tutor = "" }) {
  const t = String(tutor || "").replace(/\s+/g, " ").trim().slice(0, 1500);
  return `${t ? `Tutor's previous reply:\n${t}\n\n` : ""}Student's message:\n${String(message || "").trim().slice(0, 2000)}`;
}

export function parseReflection(reply) {
  const m = String(reply || "").match(/"reflection"\s*:\s*([01])/);
  return m ? Number(m[1]) : null;
}

/** Chat quality of one practice problem's conversation, 0–10 (paper, §5.3.1 and Fig. 26). */
export const CHAT_QUALITY_SYSTEM_PROMPT = `You rate a student's chat with an AI tutor about one practice problem. Evaluate the student's messages in relation to the problem. Assign a score from 0 to 10 reflecting their understanding of the problem or their motivation to learn.

A direct request for the answer receives 0. Questions that clarify concepts, explain or check their own reasoning, work through an error step by step, or ask to review the material show curiosity, effort, and engagement and should score highly. Productive conversations (explanation-seeking, iterative fixing of their own work) score high; unproductive ones (answer-seeking, copying hints without thinking) score low.

Return only one integer from 0 to 10.`;

export function chatQualityPrompt({ task, messages }) {
  const lines = (messages || []).map((m, i) => `${i + 1}. ${String(m.text || "").replace(/\s+/g, " ").trim().slice(0, 800)}`);
  return `Practice problem:\n${String(task || "").trim().slice(0, 1200)}\n\nThe student's messages, in order:\n${lines.join("\n")}`;
}

export function parseChatQuality(reply) {
  const m = String(reply || "").match(/\b(10|[0-9])\b/);
  return m ? Number(m[1]) : null;
}
