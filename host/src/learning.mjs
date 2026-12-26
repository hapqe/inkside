/**
 * Learning Mode: an adaptive tutor instead of an answer machine.
 *
 * Two things are kept apart on purpose:
 *
 *   - Conversation context stays per chat (each chat is its own agent session).
 *   - What the student KNOWS is kept per project — one learner model shared by every
 *     chat of that project (documents outside any project share the workspace's).
 *     The agent only ever sees the model of the project the chat runs in; the others
 *     stay out of its prompt and its tools. Stored in workspace/.learning/state.json.
 *
 * The learner model tracks each concept on a ladder:
 *
 *   not_encountered → explained → recalled → applied → transferred → mastered
 *
 * Being shown an explanation only ever reaches "explained". Every step above that
 * must be backed by the student's OWN response (their words, their work) — the
 * store refuses a higher level without such evidence, and "mastered" is only
 * reachable from "transferred".
 *
 * Documents get learning goals (what the student should be able to do) that are
 * separate from tutor policy (what help the AI may give). Help on a self-solve task
 * climbs a hint ladder one rung at a time, and the student has to contribute
 * something between rungs. None of this forbids answering: it shapes the minimum
 * helpful intervention.
 *
 * Practice (see practice.mjs): when the student wants to practise, the tutor poses one
 * problem at a time at the difficulty a learner model of this student picks (easy … very
 * hard), logs every hand-in as a meaningful attempt or not, and the model learns from how
 * many meaningful attempts each problem took. No solution is shown before a real attempt.
 */
import fsp from "node:fs/promises";
import path from "node:path";
import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";
import { realpathLoose, writeFileAtomic } from "./confine.mjs";
import { DIFFICULTIES, initialBelief, meaningfulCount, moduleState } from "./practice.mjs";

export const LEVELS = [
  "not_encountered",
  "explained",
  "recalled",
  "applied",
  "transferred",
  "mastered",
];

/** Hint ladder for self-solve tasks. 5 = full solution. */
export const HINT_LEVELS = [
  null,
  "nudge (point to where to look: the definition, the given, the relevant page)",
  "conceptual hint (name the idea, not the step)",
  "suggest a possible strategy",
  "partial solution (a first step or a worked sub-part)",
  "full solution",
];

export const POLICIES = ["self-solve", "guided", "reference"];

const MAX_EVIDENCE = 20;
const MAX_CONCEPTS_IN_PROMPT = 14;
/** Goals listed in one prompt; the store itself has no limit on goals. */
const PROMPT_GOALS = 80;

function levelIndex(l) {
  const i = LEVELS.indexOf(String(l || ""));
  return i < 0 ? 0 : i;
}

export function conceptKey(name) {
  return String(name || "")
    .toLowerCase()
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 120);
}

function clip(s, n = 300) {
  const t = String(s ?? "").replace(/\s+/g, " ").trim();
  return t.length > n ? `${t.slice(0, n - 1)}…` : t;
}

/** What is learned in one project. */
function emptyScope() {
  return { concepts: {}, goals: {}, pendingDocs: [] };
}

function emptyState() {
  return { version: 2, enabled: false, projects: {} };
}

/** Project folder (workspace-relative) → key; "" is the workspace outside any project. */
export function scopeKey(project) {
  const p = String(project || "").trim().replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
  return p === "." ? "" : p;
}

export class LearningStore {
  /**
   * @param {string} workspace
   * @param {{ projectOf?: (doc: string) => Promise<string> }} [opts] — the project a
   *   workspace path belongs to; only used to sort a pre-project (v1) model.
   */
  constructor(workspace, { projectOf = async () => "" } = {}) {
    this.realWorkspace = realpathLoose(workspace);
    this.root = path.join(workspace, ".learning");
    this.file = path.join(this.root, "state.json");
    this.projectOf = projectOf;
    this.state = null;
    /** A v1 model (one for everything) waiting to be split up by project. */
    this.legacy = null;
    this.chain = Promise.resolve();
  }

  async init() {
    await fsp.mkdir(this.root, { recursive: true });
    await this.load();
    if (this.legacy) await this.migrateLegacy();
  }

  async load() {
    try {
      const o = JSON.parse(await fsp.readFile(this.file, "utf8"));
      const { concepts, goals, pendingDocs, ...rest } = o || {};
      this.state = { ...emptyState(), ...rest };
      this.state.projects = this.state.projects || {};
      if (!o.projects && (concepts || goals || pendingDocs)) {
        this.legacy = { concepts: concepts || {}, goals: goals || {}, pendingDocs: pendingDocs || [] };
      }
    } catch {
      this.state = emptyState();
    }
    return this.state;
  }

  /**
   * A v1 model was one for all projects. Goals and pending documents go to the project
   * their document lives in; a concept goes to every project whose goals name it, and
   * the rest to the workspace outside projects.
   */
  migrateLegacy() {
    const legacy = this.legacy;
    this.legacy = null;
    return this.update(async (s) => {
      const conceptScopes = new Map();
      for (const [doc, g] of Object.entries(legacy.goals)) {
        const key = scopeKey(await this.projectOf(doc).catch(() => ""));
        this.scope(s, key).goals[doc] = g;
        for (const it of g?.items || []) {
          for (const c of it.concepts || []) {
            const ck = conceptKey(c);
            if (!conceptScopes.has(ck)) conceptScopes.set(ck, new Set());
            conceptScopes.get(ck).add(key);
          }
        }
      }
      for (const doc of legacy.pendingDocs) {
        const key = scopeKey(await this.projectOf(doc).catch(() => ""));
        this.scope(s, key).pendingDocs.push(doc);
      }
      for (const [ck, c] of Object.entries(legacy.concepts)) {
        for (const key of conceptScopes.get(ck) || [""]) {
          this.scope(s, key).concepts[ck] = JSON.parse(JSON.stringify(c));
        }
      }
      s.version = 2;
      return true;
    });
  }

  /** The model of one project, created on first use. */
  scope(s, project) {
    const key = scopeKey(project);
    const sc = (s.projects[key] = s.projects[key] || emptyScope());
    sc.concepts = sc.concepts || {};
    sc.goals = sc.goals || {};
    sc.pendingDocs = sc.pendingDocs || [];
    return sc;
  }

  /** Serialised read-modify-write; the file is replaced atomically. */
  update(mutate) {
    const run = async () => {
      if (!this.state) await this.load();
      const result = await mutate(this.state);
      this.state.updatedAt = new Date().toISOString();
      await fsp.mkdir(this.root, { recursive: true });
      await writeFileAtomic(this.file, JSON.stringify(this.state, null, 2), this.realWorkspace);
      return result;
    };
    const p = this.chain.then(run, run);
    this.chain = p.catch(() => {});
    return p;
  }

  /** One project's model ({ enabled, concepts, goals, pendingDocs }) — never another's. */
  async snapshot(project = "") {
    await this.chain;
    if (!this.state) await this.load();
    const sc = this.state.projects[scopeKey(project)] || emptyScope();
    return JSON.parse(JSON.stringify({ enabled: !!this.state.enabled, project: scopeKey(project), ...sc }));
  }

  /** Everything, every project — for export, not for the agent. */
  async snapshotAll() {
    await this.chain;
    if (!this.state) await this.load();
    return JSON.parse(JSON.stringify(this.state));
  }

  isEnabled() {
    return !!this.state?.enabled;
  }

  setEnabled(on) {
    return this.update((s) => {
      s.enabled = !!on;
      return s.enabled;
    });
  }

  /** Minutes a week the student means to study this project; 0 clears it. */
  setWeeklyGoal({ project = "", minutes }) {
    const m = Math.round(Number(minutes));
    if (!(m >= 0 && m <= 7 * 24 * 60)) {
      return Promise.resolve({ accepted: false, message: "minutes must be between 0 and a week" });
    }
    return this.update((st) => {
      const s = this.scope(st, project);
      if (m) s.weeklyGoalMinutes = m;
      else delete s.weeklyGoalMinutes;
      return { accepted: true, weeklyGoalMinutes: m };
    });
  }

  /** Forget one project's model; the other projects keep theirs. */
  reset(project = "") {
    return this.update((s) => {
      delete s.projects[scopeKey(project)];
      return true;
    });
  }

  /**
   * Record where the student stands on a concept.
   *
   * source "tutor" may only claim "explained" (you explained it; that says nothing
   * about understanding). Anything higher needs source "student" and evidence — a
   * short summary of what the student said or did. "mastered" requires the concept
   * to be at "transferred" already. Lower levels are allowed (a failed recall).
   */
  recordEvidence({ project = "", concept, level, evidence = "", source = "student", chatId = "", goalId = "" }) {
    return this.update((st) => {
      const s = this.scope(st, project);
      const key = conceptKey(concept);
      if (!key) return { accepted: false, message: "concept is required" };
      if (!LEVELS.includes(level)) {
        return { accepted: false, message: `level must be one of ${LEVELS.join(", ")}` };
      }
      const c = s.concepts[key] || {
        name: clip(concept, 120),
        level: "not_encountered",
        evidence: [],
        createdAt: new Date().toISOString(),
      };
      const prev = c.level;
      const target = levelIndex(level);
      const current = levelIndex(prev);
      const ev = clip(evidence, 400);

      if (target > levelIndex("explained")) {
        if (source !== "student" || !ev) {
          return {
            accepted: false,
            concept: c.name,
            level: prev,
            message:
              `"${level}" must be verified through the student's own response: ` +
              "record it with source \"student\" and evidence summarising what they said or did. " +
              "An explanation alone only reaches \"explained\".",
          };
        }
      }
      if (level === "mastered" && current < levelIndex("transferred")) {
        return {
          accepted: false,
          concept: c.name,
          level: prev,
          message:
            "\"mastered\" needs the concept at \"transferred\" first — record \"transferred\" when the " +
            "student applies the idea in a new situation.",
        };
      }
      // An explanation never lowers a level the student has already shown.
      const next = level === "explained" && current > target ? prev : level;
      c.level = next;
      c.updatedAt = new Date().toISOString();
      c.evidence.push({
        at: c.updatedAt,
        level,
        source,
        note: ev,
        chatId: String(chatId || ""),
        goalId: String(goalId || ""),
      });
      if (c.evidence.length > MAX_EVIDENCE) c.evidence = c.evidence.slice(-MAX_EVIDENCE);
      s.concepts[key] = c;
      return {
        accepted: true,
        concept: c.name,
        previous: prev,
        level: c.level,
        regressed: levelIndex(c.level) < current,
      };
    });
  }

  /**
   * Learning goals for a document: what the student should be able to do, plus the
   * tutor policy for each (how much help is appropriate). There is no cap on how many
   * a document can have, and existing goals are never dropped: a call updates the
   * tasks it names (their hint progress and status stay) and adds the new ones, so
   * goals can be defined in several batches.
   */
  setGoals({ project = "", document, goals }) {
    return this.update((st) => {
      const s = this.scope(st, project);
      const doc = String(document || "").trim();
      if (!doc) return { accepted: false, message: "document is required" };
      if (!Array.isArray(goals) || !goals.length) {
        return { accepted: false, message: "goals must be a non-empty list" };
      }
      const prior = s.goals[doc]?.items || [];
      const items = prior.map((p) => ({ ...p }));
      const byTask = new Map(items.map((it) => [it.task, it]));
      // Ids stay unique and never reuse a number an earlier goal had.
      let next = 1 + items.reduce((m, it) => Math.max(m, parseInt(String(it.id).replace(/\D/g, ""), 10) || 0), 0);
      let added = 0;
      let updated = 0;
      for (const g of goals) {
        const task = clip(g?.task, 200);
        if (!task) continue;
        const policy = POLICIES.includes(g.policy) ? g.policy : null;
        const concepts = (Array.isArray(g.concepts) ? g.concepts : []).map((c) => clip(c, 80)).slice(0, 8);
        const old = byTask.get(task);
        const page = Number.isInteger(g.page) && g.page > 0 ? g.page : null;
        if (old) {
          if (g.objective) old.objective = clip(g.objective, 300);
          if (page) old.page = page;
          if (concepts.length) old.concepts = concepts;
          if (policy) old.policy = policy;
          updated++;
          continue;
        }
        const it = {
          id: `g${next++}`,
          task,
          objective: clip(g.objective || "The student should be able to solve this independently.", 300),
          concepts,
          policy: policy || "self-solve",
          ...(page ? { page } : {}),
          hintLevel: 0,
          awaitingStudent: false,
          status: "open",
          hints: [],
        };
        items.push(it);
        byTask.set(task, it);
        added++;
      }
      s.goals[doc] = { setAt: s.goals[doc]?.setAt || new Date().toISOString(), updatedAt: new Date().toISOString(), items };
      s.pendingDocs = (s.pendingDocs || []).filter((x) => x !== doc);
      return {
        accepted: true,
        document: doc,
        added,
        updated,
        total: items.length,
        goals: items.map(({ hints, ...g }) => g),
      };
    });
  }

  /**
   * Delete one learning goal, or with no goalId every goal of a document. Topics the
   * tutor recorded stay: only the goals go.
   */
  deleteGoals({ project = "", document, goalId = "" }) {
    return this.update((st) => {
      const s = this.scope(st, project);
      const doc = String(document || "");
      const g = s.goals[doc];
      if (!g) return { accepted: false, message: "no goals for that document" };
      if (goalId) {
        const before = g.items.length;
        g.items = g.items.filter((x) => x.id !== goalId);
        if (g.items.length === before) return { accepted: false, message: "unknown goal" };
        if (!g.items.length) delete s.goals[doc];
        else g.updatedAt = new Date().toISOString();
        return { accepted: true, removed: 1 };
      }
      const removed = g.items.length;
      delete s.goals[doc];
      return { accepted: true, removed };
    });
  }

  /**
   * Record that help at `level` (1–5) is being given on a self-solve goal. Rungs
   * cannot be skipped without a reason, and between rungs the student must have
   * contributed something (studentContribution) — consuming hints is not learning.
   */
  hintStep({ project = "", document, goalId, problemId = "", level, studentContribution = "", reason = "", chatId = "" }) {
    return this.update((st) => {
      const s = this.scope(st, project);
      // A practice problem climbs its own ladder (policy self-solve), with the effort rule on top.
      const prob = problemId ? this.findProblem(st, project, problemId)?.problem : null;
      if (problemId && (!prob || prob.status !== "open")) {
        return { accepted: false, message: prob ? `problem ${prob.id} is already ${prob.status}` : "unknown problem" };
      }
      const g = prob
        ? Object.assign(prob, { policy: "self-solve", hintLevel: prob.hintLevel || 0, hints: prob.hints || [] })
        : s.goals[String(document || "")]?.items?.find((x) => x.id === goalId);
      if (!g) return { accepted: false, message: "unknown goal — call set_goals for this document first" };
      const lvl = Number(level);
      if (!(lvl >= 1 && lvl <= 5)) return { accepted: false, message: "level must be 1–5" };
      if (prob && lvl >= 4 && meaningfulCount(prob) === 0) {
        return {
          accepted: false,
          problem: prob.id,
          hintLevel: g.hintLevel,
          message:
            "No partial or full solution before the student has made a real attempt at this problem. Give a nudge or " +
            "a conceptual hint (levels 1–3) and let them try.",
        };
      }
      const contrib = clip(studentContribution, 400);
      if (g.awaitingStudent && lvl > g.hintLevel && !contrib) {
        return {
          accepted: false,
          goal: g.id,
          hintLevel: g.hintLevel,
          message:
            "The student has not come back since the last hint. Give no further hint this turn. When they " +
            "return (with work, or asking for more help), pass that as studentContribution.",
        };
      }
      if (g.policy === "self-solve" && lvl > g.hintLevel + 1 && !clip(reason, 300)) {
        return {
          accepted: false,
          goal: g.id,
          hintLevel: g.hintLevel,
          message:
            `Next rung is ${g.hintLevel + 1} (${HINT_LEVELS[g.hintLevel + 1]}). Skipping ahead needs a reason ` +
            "(e.g. the student has worked on it and is stuck on a prerequisite, or asked explicitly after trying).",
        };
      }
      g.hintLevel = Math.max(g.hintLevel, lvl);
      g.awaitingStudent = lvl < 5;
      if (lvl === 5 && g.status === "open") {
        if (prob) this.endProblem(st, project, prob, "solution_shown", "");
        else g.status = "solution_shown";
      }
      g.hints.push({
        at: new Date().toISOString(),
        level: lvl,
        contribution: contrib,
        reason: clip(reason, 300),
        chatId: String(chatId || ""),
      });
      if (g.hints.length > 30) g.hints = g.hints.slice(-30);
      return {
        accepted: true,
        [prob ? "problem" : "goal"]: g.id,
        hintLevel: g.hintLevel,
        gives: HINT_LEVELS[lvl],
        ...(prob && lvl === 5 ? { finished: { problemId: prob.id, task: prob.task, messages: prob.messages } } : {}),
        next:
          lvl < 5
            ? "Stop after this hint and hand the next step to the student."
            : "Done. Do not follow up with questions.",
      };
    });
  }

  /** A goal was reached — by the student themselves, or with the solution shown. */
  completeGoal({ project = "", document, goalId, by = "student", evidence = "" }) {
    return this.update((st) => {
      const s = this.scope(st, project);
      const g = s.goals[String(document || "")]?.items?.find((x) => x.id === goalId);
      if (!g) return { accepted: false, message: "unknown goal" };
      if (by === "student" && !clip(evidence)) {
        return { accepted: false, message: "say what the student did to solve it (evidence)" };
      }
      g.status = by === "student" ? "solved_by_student" : "solution_shown";
      g.awaitingStudent = false;
      g.completedAt = new Date().toISOString();
      g.evidence = clip(evidence, 400);
      return { accepted: true, goal: g.id, status: g.status };
    });
  }

  // ---- Practice (practice.mjs) ---------------------------------------------------------

  practiceScope(st, project) {
    const s = this.scope(st, project);
    s.practice = s.practice || { modules: {}, next: 1 };
    s.practice.modules = s.practice.modules || {};
    return s.practice;
  }

  /** Every module of every project, oldest first — only for the initial belief's numbers. */
  allModules(st) {
    const out = [];
    for (const sc of Object.values(st.projects || {})) {
      for (const m of Object.values(sc?.practice?.modules || {})) out.push(m);
    }
    return out.sort((a, b) => String(a.createdAt || "").localeCompare(String(b.createdAt || "")));
  }

  /** The module, created with its initial belief on first use. */
  practiceModule(st, project, name) {
    const pr = this.practiceScope(st, project);
    const key = conceptKey(name);
    if (!key) return null;
    if (!pr.modules[key]) {
      const prior = initialBelief(this.allModules(st));
      pr.modules[key] = { name: clip(name, 120), createdAt: new Date().toISOString(), prior, problems: [] };
    }
    return pr.modules[key];
  }

  findProblem(st, project, problemId) {
    const pr = this.practiceScope(st, project);
    for (const m of Object.values(pr.modules)) {
      const p = m.problems.find((x) => x.id === problemId);
      if (p) return { module: m, problem: p };
    }
    return null;
  }

  /** What to pose next in a module: the planned difficulty and where the student stands. */
  practicePlan({ project = "", module }) {
    return this.update((st) => {
      const m = this.practiceModule(st, project, module);
      if (!m) return { accepted: false, message: "module is required (a chapter-sized topic, e.g. 'integration by parts')" };
      const open = m.problems.find((p) => p.status === "open");
      return { accepted: true, ...practiceView(m), open: open ? problemView(open) : null };
    });
  }

  /** The tutor poses a problem: registered before the student sees it. */
  practiceStart({ project = "", module, difficulty, task, goalId = "", document = "", chatId = "" }) {
    return this.update((st) => {
      const m = this.practiceModule(st, project, module);
      if (!m) return { accepted: false, message: "module is required" };
      const a = DIFFICULTIES.indexOf(String(difficulty || ""));
      if (a < 0) return { accepted: false, message: `difficulty must be one of ${DIFFICULTIES.join(", ")}` };
      const t = clip(task, 600);
      if (!t) return { accepted: false, message: "task is required (the problem as posed)" };
      const open = m.problems.find((p) => p.status === "open");
      if (open) {
        return {
          accepted: false,
          open: problemView(open),
          message: `Problem ${open.id} is still open in this module. Finish it (practice_attempt with correct, or practice_end) before posing another.`,
        };
      }
      const plan = moduleState(m);
      const pr = this.practiceScope(st, project);
      const p = {
        id: `p${pr.next++}`,
        difficulty: a,
        recommended: plan.recommended,
        task: t,
        ...(goalId ? { goalId: String(goalId), document: String(document || "") } : {}),
        chatId: String(chatId || ""),
        startedAt: new Date().toISOString(),
        attempts: [],
        messages: [],
        hintLevel: 0,
        hints: [],
        chatQuality: null,
        status: "open",
      };
      m.problems.push(p);
      if (m.problems.length > 200) m.problems = m.problems.slice(-200);
      return {
        accepted: true,
        problemId: p.id,
        difficulty: DIFFICULTIES[a],
        ...(a !== plan.recommended
          ? { note: `The model recommended ${DIFFICULTIES[plan.recommended]}; posing ${DIFFICULTIES[a]} is recorded as such.` }
          : {}),
        next: "Show the problem and stop. Log each piece of work the student hands in with practice_attempt.",
      };
    });
  }

  /**
   * One hand-in of work on a problem. `meaningful`: it changes the approach, method, logic or
   * result compared with the previous attempt (the first real attempt always does). `correct`:
   * it solves the problem, which ends it.
   */
  practiceAttempt({ project = "", problemId, change = "", meaningful, correct = false }) {
    return this.update((st) => {
      const f = this.findProblem(st, project, problemId);
      if (!f) return { accepted: false, message: "unknown problem" };
      const p = f.problem;
      if (p.status !== "open") return { accepted: false, message: `problem ${p.id} is already ${p.status}` };
      p.attempts.push({ at: new Date().toISOString(), change: clip(change, 300), meaningful: !!meaningful, correct: !!correct });
      if (p.attempts.length > 40) p.attempts = p.attempts.slice(-40);
      p.awaitingStudent = false;
      if (correct) {
        this.endProblem(st, project, p, "solved", clip(change, 300));
        const after = moduleState(f.module);
        return {
          accepted: true,
          problemId: p.id,
          status: "solved",
          meaningfulAttempts: Math.max(1, meaningfulCount(p)),
          finished: { problemId: p.id, task: p.task, messages: p.messages },
          nextDifficulty: DIFFICULTIES[after.recommended],
          next: "Confirm briefly. Offer the next problem in one line; pose it only if the student wants more.",
        };
      }
      return { accepted: true, problemId: p.id, status: "open", meaningfulAttempts: meaningfulCount(p) };
    });
  }

  /** The solution was shown (only after a real attempt), or the problem was left. */
  practiceEnd({ project = "", problemId, outcome, reason = "" }) {
    return this.update((st) => {
      const f = this.findProblem(st, project, problemId);
      if (!f) return { accepted: false, message: "unknown problem" };
      const p = f.problem;
      if (p.status !== "open") return { accepted: false, message: `problem ${p.id} is already ${p.status}` };
      if (outcome === "solution_shown" && meaningfulCount(p) === 0) {
        return {
          accepted: false,
          problemId: p.id,
          message:
            "No solution before the student has made a real attempt. Give a hint (hint_step with problemId) and let " +
            "them try; if they want to stop, end it as abandoned.",
        };
      }
      if (outcome !== "solution_shown" && outcome !== "abandoned") {
        return { accepted: false, message: "outcome must be solution_shown or abandoned" };
      }
      this.endProblem(st, project, p, outcome, clip(reason, 300));
      return {
        accepted: true,
        problemId: p.id,
        status: outcome,
        ...(outcome === "solution_shown" ? { finished: { problemId: p.id, task: p.task, messages: p.messages } } : {}),
      };
    });
  }

  /** Inside update(): end a problem, and its learning goal with it. */
  endProblem(st, project, p, status, evidence) {
    p.status = status;
    p.endedAt = new Date().toISOString();
    p.awaitingStudent = false;
    if (!p.goalId) return;
    const g = this.scope(st, project).goals[p.document]?.items?.find((x) => x.id === p.goalId);
    if (!g || g.status === "solved_by_student") return;
    if (status === "solved") {
      g.status = "solved_by_student";
      g.evidence = evidence || "solved in practice";
    } else if (status === "solution_shown") {
      g.status = "solution_shown";
    } else {
      return;
    }
    g.awaitingStudent = false;
    g.completedAt = p.endedAt;
  }

  /**
   * A student message in a chat with an open practice problem: kept on the problem for the
   * chat-quality judge. Returns where it went (for the reflection label), or null.
   */
  practiceNoteMessage({ project = "", chatId = "", text = "" }) {
    const t = clip(text, 800);
    if (!t) return Promise.resolve(null);
    return this.update((st) => {
      const pr = this.practiceScope(st, project);
      for (const m of Object.values(pr.modules)) {
        const p = m.problems.find((x) => x.status === "open" && x.chatId === String(chatId || ""));
        if (!p) continue;
        p.messages.push({ at: new Date().toISOString(), text: t });
        if (p.messages.length > 60) p.messages = p.messages.slice(-60);
        return { problemId: p.id, index: p.messages.length - 1 };
      }
      return null;
    });
  }

  /** The judges' labels: reflection 0/1 on one message, chat quality 0–10 on a problem. */
  practiceLabel({ project = "", problemId, index = null, reflection = null, chatQuality = null }) {
    return this.update((st) => {
      const f = this.findProblem(st, project, problemId);
      if (!f) return false;
      if (index != null && (reflection === 0 || reflection === 1) && f.problem.messages[index]) {
        f.problem.messages[index].reflection = reflection;
      }
      if (Number.isFinite(chatQuality)) f.problem.chatQuality = Math.max(0, Math.min(10, Math.round(chatQuality)));
      return true;
    });
  }

  /** A PDF arrived (upload or chat attachment): it should get learning goals. */
  notePendingDocument(doc, project = "") {
    const d = String(doc || "").trim();
    if (!d || !/\.pdf$/i.test(d)) return Promise.resolve(false);
    return this.update((st) => {
      const s = this.scope(st, project);
      s.pendingDocs = (s.pendingDocs || []).filter((x) => x !== d);
      if (!s.goals[d]) s.pendingDocs.push(d);
      // Only a runaway queue is trimmed; a document waiting for goals is not forgotten.
      if (s.pendingDocs.length > 500) s.pendingDocs = s.pendingDocs.slice(-500);
      return true;
    });
  }

  /** Counts per level in one project, for the app's settings line. */
  async summary(project = "") {
    const s = await this.snapshot(project);
    const counts = Object.fromEntries(LEVELS.map((l) => [l, 0]));
    for (const c of Object.values(s.concepts)) counts[c.level] = (counts[c.level] || 0) + 1;
    const goals = Object.values(s.goals).reduce((n, d) => n + (d.items?.length || 0), 0);
    return {
      enabled: !!s.enabled,
      project: s.project,
      concepts: Object.keys(s.concepts).length,
      counts,
      documentsWithGoals: Object.keys(s.goals).length,
      goals,
      updatedAt: s.updatedAt || null,
    };
  }
}

/** One practice problem, for the tutor and the app (without the student's messages). */
export function problemView(p) {
  return {
    id: p.id,
    difficulty: DIFFICULTIES[p.difficulty],
    task: p.task,
    status: p.status,
    meaningfulAttempts: meaningfulCount(p),
    attempts: (p.attempts || []).length,
    hintLevel: p.hintLevel || 0,
    ...(p.goalId ? { goalId: p.goalId, document: p.document } : {}),
    ...(Number.isFinite(p.chatQuality) ? { chatQuality: p.chatQuality } : {}),
    startedAt: p.startedAt,
    ...(p.endedAt ? { endedAt: p.endedAt } : {}),
  };
}

/** Where the student stands in one practice module, and what comes next. */
export function practiceView(m) {
  const st = moduleState(m);
  const labels = [];
  const quality = [];
  for (const p of m.problems || []) {
    for (const x of p.messages || []) if (x.reflection === 0 || x.reflection === 1) labels.push(x.reflection);
    if (Number.isFinite(p.chatQuality)) quality.push(p.chatQuality);
  }
  const done = (m.problems || []).filter((p) => p.status === "solved" || p.status === "solution_shown");
  const round = (x, n = 2) => Math.round(x * 10 ** n) / 10 ** n;
  return {
    module: m.name,
    nextDifficulty: DIFFICULTIES[st.recommended],
    skill: round(st.skill),
    fastLearner: round(st.pFast),
    desired: Object.fromEntries(DIFFICULTIES.map((d, i) => [d, round(st.desired[i])])),
    expectedMeaningfulAttempts: Object.fromEntries(DIFFICULTIES.map((d, i) => [d, round(st.expectedAttempts[i], 1)])),
    prior: { fastLearner: round(m.prior?.pFast ?? 0.5), from: m.prior?.source || "none" },
    solved: done.filter((p) => p.status === "solved").length,
    solutionShown: done.filter((p) => p.status === "solution_shown").length,
    meaningfulAttempts: done.map((p) => Math.max(p.status === "solved" ? 1 : 0, meaningfulCount(p))),
    difficulties: done.map((p) => DIFFICULTIES[p.difficulty]),
    outcomes: done.map((p) => p.status),
    chatQuality: quality.length ? round(quality.reduce((a, b) => a + b, 0) / quality.length, 1) : null,
    reflection: labels.length ? round(labels.reduce((a, b) => a + b, 0) / labels.length) : null,
    updatedAt: (m.problems || []).slice(-1)[0]?.endedAt || (m.problems || []).slice(-1)[0]?.startedAt || m.createdAt,
  };
}

/** Every module of one project's model, most recently practised first. */
export function practiceList(state) {
  return Object.values(state?.practice?.modules || {})
    .map((m) => ({ ...practiceView(m), open: (m.problems || []).filter((p) => p.status === "open").map(problemView) }))
    .sort((a, b) => String(b.updatedAt || "").localeCompare(String(a.updatedAt || "")));
}

/** How much a goal counts toward course progress. */
function goalScore(g) {
  if (g.status === "solved_by_student") return 1;
  if (g.status === "solution_shown") return 0.5;
  return g.hintLevel > 0 ? 0.1 : 0;
}

/**
 * One project's model as the app's Learning view shows it: course progress, topics on
 * the ladder (concepts the tutor recorded plus those its goals name), and goals per
 * document.
 *
 * Course progress blends two things: how far each topic is up the ladder (mastered =
 * 100%, not encountered = 0%) and how many goals are done (solved alone = full,
 * solution shown = half, started = a little). Topics weigh 60%, goals 40%; with only
 * one of the two, it alone decides.
 */
export function learningProgress(state) {
  const top = LEVELS.length - 1;
  const topics = new Map();
  for (const [key, c] of Object.entries(state.concepts || {})) {
    const last = (c.evidence || []).filter((e) => e.note).slice(-1)[0];
    topics.set(key, {
      name: c.name,
      level: c.level,
      updatedAt: c.updatedAt || null,
      lastEvidence: last ? { note: last.note, source: last.source, at: last.at } : null,
      evidenceCount: (c.evidence || []).length,
      inGoals: 0,
    });
  }
  const documents = [];
  let goalsTotal = 0;
  let goalSum = 0;
  const statusCounts = { open: 0, solved_by_student: 0, solution_shown: 0 };
  for (const [doc, g] of Object.entries(state.goals || {})) {
    const items = g?.items || [];
    let docSum = 0;
    for (const it of items) {
      for (const name of it.concepts || []) {
        const key = conceptKey(name);
        if (!key) continue;
        if (!topics.has(key)) {
          topics.set(key, { name, level: "not_encountered", updatedAt: null, lastEvidence: null, evidenceCount: 0, inGoals: 0 });
        }
        topics.get(key).inGoals++;
      }
      const sc = goalScore(it);
      docSum += sc;
      statusCounts[it.status] = (statusCounts[it.status] || 0) + 1;
    }
    goalsTotal += items.length;
    goalSum += docSum;
    documents.push({
      document: doc,
      updatedAt: g?.updatedAt || g?.setAt || null,
      progress: items.length ? docSum / items.length : 0,
      done: items.filter((it) => it.status !== "open").length,
      total: items.length,
      goals: items.map((it) => ({
        id: it.id,
        task: it.task,
        objective: it.objective || "",
        policy: it.policy,
        status: it.status,
        hintLevel: it.hintLevel || 0,
        awaitingStudent: !!it.awaitingStudent,
        concepts: it.concepts || [],
      })),
    });
  }
  documents.sort((a, b) => String(b.updatedAt || "").localeCompare(String(a.updatedAt || "")));

  const list = [...topics.values()].sort(
    (a, b) => levelIndex(b.level) - levelIndex(a.level) || String(b.updatedAt || "").localeCompare(String(a.updatedAt || ""))
  );
  const levels = Object.fromEntries(LEVELS.map((l) => [l, 0]));
  let topicSum = 0;
  for (const t of list) {
    levels[t.level] = (levels[t.level] || 0) + 1;
    topicSum += levelIndex(t.level) / top;
  }
  const topicProgress = list.length ? topicSum / list.length : null;
  const goalProgress = goalsTotal ? goalSum / goalsTotal : null;
  const overall =
    topicProgress != null && goalProgress != null
      ? 0.6 * topicProgress + 0.4 * goalProgress
      : topicProgress ?? goalProgress ?? 0;
  return {
    project: state.project || "",
    enabled: !!state.enabled,
    progress: overall,
    topicProgress,
    goalProgress,
    topics: {
      total: list.length,
      encountered: list.filter((t) => t.level !== "not_encountered").length,
      mastered: levels.mastered,
      levels,
      items: list,
    },
    goals: { total: goalsTotal, ...statusCounts },
    documents,
    pendingDocs: (state.pendingDocs || []).filter((d) => !state.goals?.[d]),
    weeklyGoalMinutes: state.weeklyGoalMinutes || 0,
    practice: practiceList(state),
    updatedAt: state.updatedAt || null,
    levelOrder: LEVELS,
  };
}

/**
 * Per-turn prompt block while Learning Mode is on: the tutor policy plus a compact
 * view of the chat's project's learner model (`state` is one project's snapshot)
 * and the open document's goals. Per turn (not in
 * the session preamble) so switching the mode takes effect in every chat at once.
 */
export function formatLearningContext(state, { openFile = "", planText = null } = {}) {
  const lines = [
    "[Learning Mode is ON — adaptive tutoring]",
    "Goal: give enough help for learning without replacing the student's own thinking.",
    "Never refuse; choose the minimum helpful intervention:",
    "- Decide what the student is expected to learn, what they already demonstrably know,",
    "  which prerequisite is missing, and the smallest step that unblocks them.",
    "- Learning goals (what the student should be able to do) are separate from tutor",
    "  policy (how much help to give). You may teach a missing prerequisite fully",
    "  without revealing the solution to the original task.",
    "- Self-solve tasks climb a hint ladder, one rung per turn: 1 nudge (where to look) →",
    "  2 conceptual hint → 3 possible strategy → 4 partial solution → 5 full solution (only",
    "  when appropriate). Give the hint and stop; the student comes back when they want",
    "  more. Record each rung with mcp__learning__hint_step.",
    "- Do not ask the student questions (no \"what have you tried?\", no check or transfer",
    "  questions) unless they ask to be quizzed or tested.",
    "- Exposure is not understanding. Record levels with mcp__learning__record_evidence:",
    "  you may claim \"explained\"; recalled/applied/transferred/mastered only from the",
    "  student's own responses (source \"student\", with evidence).",
    "- Exercises found in a document are its goals already (set for you). Only if the open",
    "  document has no goals and contains tasks, set them with mcp__learning__set_goals.",
    "- Practice (when the student asks to practise, for practice problems or exercises on a",
    "  topic): call mcp__learning__practice_plan with a module (a chapter-sized topic; reuse a",
    "  name below). It gives the difficulty that keeps this student in their zone of proximal",
    "  development. Pose ONE problem at exactly that difficulty: an open goal of the document",
    "  that fits it, else a fresh one from the course material. Register it with",
    "  practice_start before showing it, then stop. Every time the student hands in work on it",
    "  (on the page, typed, a photo), call practice_attempt: what changed since their previous",
    "  attempt, and whether that is meaningful (a different approach, method, logic or result;",
    "  NOT the same work again, a fixed slip or typo, notation, a neater rewrite, empty or",
    "  nonsense), with correct when it now solves the problem. Hints on it go through",
    "  hint_step with problemId; no partial or full solution before a meaningful attempt. If",
    "  they give up after trying: practice_end solution_shown; if they leave it: abandoned.",
    "  After a solve, offer the next problem in one line; pose it only if they want it.",
  ];

  const concepts = Object.values(state.concepts || {});
  if (concepts.length) {
    const active = concepts
      .filter((c) => c.level !== "mastered")
      .sort((a, b) => String(b.updatedAt || "").localeCompare(String(a.updatedAt || "")))
      .slice(0, MAX_CONCEPTS_IN_PROMPT);
    const mastered = concepts.filter((c) => c.level === "mastered").length;
    lines.push("", `Learner model (this project, shared by its chats; ${concepts.length} concepts, ${mastered} mastered):`);
    for (const c of active) lines.push(`- ${c.name}: ${c.level}`);
    if (concepts.length > active.length + mastered) {
      lines.push("- … more in mcp__learning__learner_state");
    }
  } else {
    lines.push("", "Learner model: nothing recorded yet in this project.");
  }

  const modules = practiceList(state);
  if (modules.length) {
    lines.push("", "Practice modules (this project):");
    for (const m of modules.slice(0, 6)) {
      lines.push(
        `- ${m.module}: next ${m.nextDifficulty}, skill ${Math.round(m.skill * 100)}%, ${m.solved} solved` +
          (m.solutionShown ? `, ${m.solutionShown} with the solution shown` : "")
      );
      for (const p of m.open) {
        lines.push(
          `  open problem ${p.id} [${p.difficulty}, ${p.meaningfulAttempts} meaningful attempt(s), hint ${p.hintLevel}/5]: ${p.task}`
        );
      }
    }
  }

  const doc = String(openFile || "").split(",")[0].trim();
  if (doc) {
    const g = state.goals?.[doc];
    if (g?.items?.length) {
      const open = g.items.filter((it) => it.status === "open");
      const rest = g.items.filter((it) => it.status !== "open");
      lines.push("", `Learning goals for ${doc} (${g.items.length}, ${open.length} open):`);
      // Open goals first; a long list is cut only in this prompt, never in the store.
      const shown = [...open, ...rest].slice(0, PROMPT_GOALS);
      for (const it of shown) {
        lines.push(
          `- ${it.id} [${it.policy}, hint ${it.hintLevel}/5, ${it.status}${it.awaitingStudent ? ", waiting for the student" : ""}]: ${it.task}${it.page ? ` (p. ${it.page})` : ""}`
        );
      }
      if (g.items.length > shown.length) {
        lines.push(`- … ${g.items.length - shown.length} more in mcp__learning__learner_state`);
      }
    } else if (/\.pdf$/i.test(doc)) {
      lines.push("", `No learning goals yet for ${doc}.`);
    }
  }
  const pending = (state.pendingDocs || []).filter((d) => d !== doc && !state.goals?.[d]).slice(-5);
  if (pending.length) {
    lines.push("", "New documents without learning goals (identify their tasks when they come up):");
    for (const d of pending) lines.push(`- ${d}`);
  }
  if (planText) lines.push(planText);
  return lines.join("\n");
}

/** Per-run MCP server exposing the learner model to the agent. */
export function createLearningMcpServer(
  store,
  { chatId = "", openFile = "", project = "", planFor = null, onPracticeFinished = null } = {}
) {
  const docDefault = String(openFile || "").split(",")[0].trim();
  const ok = (o) => ({ content: [{ type: "text", text: JSON.stringify(o, null, 2) }] });
  const fail = (o) => ({ content: [{ type: "text", text: JSON.stringify(o, null, 2) }], isError: true });
  /** A finished practice problem goes to the chat-quality judge; the tutor never sees its messages. */
  const practiceResult = (r) => {
    if (!r.accepted) return fail(r);
    const { finished, ...rest } = r;
    if (finished && onPracticeFinished) {
      Promise.resolve()
        .then(() => onPracticeFinished({ project, ...finished }))
        .catch(() => {});
    }
    return ok(rest);
  };
  return createSdkMcpServer({
    name: "learning",
    version: "1.0.0",
    tools: [
      tool(
        "learner_state",
        "The student's learner model for this project (shared by its chats): concept levels with " +
          "evidence, and the learning goals of a document. Filter concepts with `query`.",
        {
          query: z.string().optional().describe("substring to filter concept names"),
          document: z.string().optional().describe("document whose goals to include (default: the open one)"),
        },
        async (args) => {
          const s = await store.snapshot(project);
          const q = conceptKey(args?.query || "");
          const concepts = Object.entries(s.concepts)
            .filter(([k]) => !q || k.includes(q))
            .slice(0, 80)
            .map(([, c]) => ({ name: c.name, level: c.level, evidence: c.evidence.slice(-3) }));
          const doc = args?.document || docDefault;
          return ok({ levels: LEVELS, concepts, document: doc || null, goals: doc ? s.goals[doc]?.items || [] : [] });
        }
      ),
      ...(planFor
        ? [
            tool(
              "study_plan",
              "What the student should study next in this project: due spaced reviews (each asks for the " +
                "next rung on the ladder), open goals whose topics are in place, and missing prerequisites " +
                "to learn first, sized to the weekly time goal. Use it when the student asks what to do next " +
                "or starts a study session without a task.",
              {
                minutes: z.number().int().min(5).max(240).optional().describe("plan a session this long"),
              },
              async (args) => ok(await planFor(project, { sessionMinutes: args?.minutes || null }))
            ),
          ]
        : []),
      tool(
        "record_evidence",
        "Record where the student stands on a concept. You may claim 'explained' (source tutor). " +
          "'recalled', 'applied', 'transferred', 'mastered' need source 'student' and evidence: what the " +
          "student themselves said or did. 'mastered' only after 'transferred'. Lower levels are fine when " +
          "the student could not recall or apply it.",
        {
          concept: z.string().describe("concept name, e.g. 'chain rule'"),
          level: z.enum(LEVELS),
          source: z.enum(["student", "tutor"]),
          evidence: z.string().optional().describe("the student's own response, summarised"),
          goalId: z.string().optional(),
        },
        async (args) => {
          const r = await store.recordEvidence({ ...args, project, chatId });
          return r.accepted ? ok(r) : fail(r);
        }
      ),
      tool(
        "set_goals",
        "Define learning goals for a document (worksheet, exercise sheet, exam): one per task, stating what " +
          "the student should be able to do, the concepts involved, and the tutor policy — 'self-solve' " +
          "(exercises: hint ladder), 'guided' (worked examples: explain alongside), 'reference' (lecture " +
          "notes: explain freely). Goals, not prohibitions. There is no limit on how many goals a document has; " +
          "calling this again adds new goals and updates the ones you name, it never removes existing goals.",
        {
          document: z.string().optional().describe("workspace path (default: the open document)"),
          goals: z
            .array(
              z.object({
                task: z.string().describe("short task label, e.g. 'Exercise 2b'"),
                page: z.number().int().optional().describe("page the task starts on"),
                objective: z.string().optional(),
                concepts: z.array(z.string()).optional(),
                policy: z.enum(POLICIES).optional(),
              })
            )
            .min(1),
        },
        async (args) => {
          const r = await store.setGoals({ project, document: args?.document || docDefault, goals: args?.goals });
          return r.accepted ? ok(r) : fail(r);
        }
      ),
      tool(
        "hint_step",
        "Record the help you are about to give on a goal (goalId) or a practice problem (problemId): 1 nudge, " +
          "2 conceptual hint, 3 strategy, 4 partial solution, 5 full solution. One rung at a time; skipping " +
          "needs a reason. Between rungs pass what the student contributed (studentContribution). On a practice " +
          "problem, 4 and 5 need a meaningful attempt first.",
        {
          goalId: z.string().optional(),
          problemId: z.string().optional(),
          level: z.number().int().min(1).max(5),
          document: z.string().optional(),
          studentContribution: z.string().optional(),
          reason: z.string().optional(),
        },
        async (args) => {
          if (!args?.goalId && !args?.problemId) return fail({ accepted: false, message: "goalId or problemId is required" });
          const r = await store.hintStep({ ...args, project, document: args?.document || docDefault, chatId });
          return practiceResult(r);
        }
      ),
      tool(
        "practice_plan",
        "Adaptive practice: the difficulty (easy, medium, hard, very hard) the student's next problem in a " +
          "module should have, chosen by a learner model of this student (how fast they learn, where they " +
          "stand), plus the open problem if there is one. Call it before posing a practice problem.",
        {
          module: z.string().describe("chapter-sized topic, e.g. 'integration by parts'; reuse existing names"),
        },
        async (args) => {
          const r = await store.practicePlan({ project, module: args?.module });
          return r.accepted ? ok(r) : fail(r);
        }
      ),
      tool(
        "practice_start",
        "Register the practice problem you are about to pose (before the student sees it). Use the difficulty " +
          "practice_plan gave. One open problem per module.",
        {
          module: z.string(),
          difficulty: z.enum(DIFFICULTIES),
          task: z.string().describe("the problem as posed to the student"),
          goalId: z.string().optional().describe("when the problem is an open learning goal of a document"),
          document: z.string().optional().describe("that goal's document (default: the open one)"),
        },
        async (args) => {
          const r = await store.practiceStart({
            project,
            module: args?.module,
            difficulty: args?.difficulty,
            task: args?.task,
            goalId: args?.goalId || "",
            document: args?.goalId ? args?.document || docDefault : "",
            chatId,
          });
          return r.accepted ? ok(r) : fail(r);
        }
      ),
      tool(
        "practice_attempt",
        "Log one piece of work the student handed in on a practice problem. meaningful = it changes the approach, " +
          "method, logic or result compared with their previous attempt (their first real attempt always does); " +
          "the same work again, a fixed slip or typo, notation, a neater rewrite, empty or nonsense work are not " +
          "meaningful. correct = it now solves the problem (ends it).",
        {
          problemId: z.string(),
          change: z.string().describe("what changed since the previous attempt, a few words"),
          meaningful: z.boolean(),
          correct: z.boolean(),
        },
        async (args) => practiceResult(await store.practiceAttempt({ ...args, project }))
      ),
      tool(
        "practice_end",
        "End a practice problem without a solve: 'solution_shown' (the student tried and gave up; needs a " +
          "meaningful attempt first) or 'abandoned' (they left it).",
        {
          problemId: z.string(),
          outcome: z.enum(["solution_shown", "abandoned"]),
          reason: z.string().optional(),
        },
        async (args) => practiceResult(await store.practiceEnd({ ...args, project }))
      ),
      tool(
        "complete_goal",
        "Mark a goal done: by 'student' (with evidence of their own solution) or 'tutor' (solution shown).",
        {
          goalId: z.string(),
          by: z.enum(["student", "tutor"]),
          evidence: z.string().optional(),
          document: z.string().optional(),
        },
        async (args) => {
          const r = await store.completeGoal({ ...args, project, document: args?.document || docDefault });
          return r.accepted ? ok(r) : fail(r);
        }
      ),
    ],
  });
}
