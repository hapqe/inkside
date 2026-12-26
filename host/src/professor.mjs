/**
 * Professor mode (the app's ⋮ → Professor mode): the agent explains at the canvas. Its reply is
 * read aloud on the device while a pen writes and draws on the open page, stroke by stroke,
 * and a pointer shows what is being talked about. The drawing commands are written into the
 * reply where they should happen (app: ProfessorScript.java, ProfessorCommand.java,
 * ProfessorMode.java). Each message of Professor mode carries `professor`:
 *
 *   { start?, board: { width: 1000, height }, document?, page?, pages?,
 *     paper?: [{ page, top, bottom, free?, printed? }],
 *     drawn?: [{ id, what, box: [left, top, right, bottom] }],
 *     events?: [{ type: interrupted | paused | resumed | user_wrote | newboard | flowed | scrolled
 *                 | continued, heard? }],
 *     problems?: [{ command, error }],
 *     pointed?: [[x, y], …],            where the user held the pen while asking, in order
 *     newboard?: { page, pageBottom } }  the page goes on below the board down to pageBottom
 *
 * and a picture of the board as the user sees it (with a coordinate grid) as its image. This
 * turns `professor` into the prompt's note for that one message (not the system prompt, so the
 * conversation's cached prefix stays the same).
 */

const MAX_DRAWN = 40;
const MAX_EVENTS = 16;
const MAX_PROBLEMS = 12;

/** A short single line of text from the device. */
function line(v, max = 80) {
  return String(v == null ? "" : v).replace(/[\r\n\t]+/g, " ").replace(/\s+/g, " ").trim().slice(0, max);
}

function num(v) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.round(n) : null;
}

function drawnLine(d) {
  const id = line(d?.id, 40).replace(/[^\w.-]/g, "");
  const what = line(d?.what, 16).replace(/[^\w]/g, "") || "drawing";
  const box = Array.isArray(d?.box) ? d.box.slice(0, 4).map(num) : [];
  if (box.length !== 4 || box.some((v) => v == null)) return null;
  return `- ${id ? `id=${id}` : "(no id)"}: ${what} at ${box[0]},${box[1]} … ${box[2]},${box[3]}`;
}

/** One page on the board: where it lies and from where it is free. */
function paperLine(p, h) {
  const page = num(p?.page);
  const top = num(p?.top);
  const bottom = num(p?.bottom);
  if (page == null || top == null || bottom == null) return null;
  const free = num(p?.free);
  let what;
  if (p?.printed === true) what = "a printed page (see the picture for where it is empty)";
  else if (free == null) what = "blank paper";
  else if (free <= top + 5) what = "empty";
  else if (free >= bottom - 40) what = "full";
  else what = `used down to y=${free}, free below that (${bottom - free} units)`;
  return `- page ${page}: y ${Math.max(0, top)} … ${Math.min(h, bottom)}: ${what}`;
}

function eventLine(e) {
  switch (line(e?.type, 24)) {
    case "interrupted": {
      const heard = line(e.heard, 400);
      return heard
        ? `- The user stopped you to ask this; the last they heard was: "${heard}". Do not say that again; what was not drawn yet was not drawn.`
        : "- The user stopped you to ask this.";
    }
    case "paused":
      return "- The user paused you for a while.";
    case "user_wrote":
      return "- The user wrote or drew on the page themselves since your last reply (it is in the picture).";
    case "newboard":
      return "- The board moved on to free paper (your [[newboard]]); earlier drawings are above, out of view.";
    case "flowed":
      return "- What you wrote did not fit on the paper left and flowed on to the next page by itself.";
    case "continued":
      return "- The user continued this session from earlier (maybe on another page): your old drawings' ids are gone; erase what is yours with [[erase all]] or an area.";
    case "scrolled":
      return "- The user scrolled or zoomed: the board is a new view of the page (see the picture).";
    default:
      return null;
  }
}

/**
 * The prompt's note for a Professor mode message; "" when `professor` is missing or unusable.
 * @param {object} professor as the device sends it
 */
export function professorNote(professor) {
  if (!professor || typeof professor !== "object") return "";
  const w = 1000;
  const h = Math.max(200, Math.min(4000, num(professor?.board?.height) || 1400));
  const drawn = (Array.isArray(professor.drawn) ? professor.drawn : []).slice(-MAX_DRAWN).map(drawnLine).filter(Boolean);
  const events = (Array.isArray(professor.events) ? professor.events : []).slice(-MAX_EVENTS).map(eventLine).filter(Boolean);
  const problems = (Array.isArray(professor.problems) ? professor.problems : []).slice(-MAX_PROBLEMS)
    .map((p) => `- ${line(p?.command, 160) || "a command"}: ${line(p?.error, 120) || "did not work"}`);
  const doc = line(professor.document, 200);
  const page = num(professor.page);
  const pages = num(professor.pages);

  const out = [
    "[Inkside Professor mode: you are a professor at the user's page, explaining by voice while you write and draw on it.",
    "Your reply is read aloud as you write it; the user sees only the page, your handwriting appearing stroke by stroke,",
    "and a pointer. They never see your text.",
    "- Speak: plain sentences in the user's language (the one they use), no Markdown, lists, headings, links, code or",
    "  $maths$ in the spoken text; say formulas in words and WRITE them on the board with [[math …]].",
    "- Take your time: a calm pace, short sentences, one idea at a time, and let a drawing sink in before the next.",
    `- The board is what the user sees now (the attached picture, with a grid every 100 units): x from 0 (left) to ${w}`,
    `  (right), y from 0 (top) to ${h} (bottom). The user's own handwriting and the document's content are theirs:`,
    "  never write or draw over them. Between two pages is a gap (no paper): never write or draw across it.",
    "- You act on the board only with these commands, written into your text exactly where they should happen. Each runs",
    "  when the voice reaches it and is never read out. Numbers are board units; options (size=, color=, id=, width=) are",
    "  optional and go right after the numbers:",
    "  [[write X Y TEXT]]  handwriting, top left of the first letter at X,Y; size=N is the height of a capital letter",
    "    (default 20; keep to 16-24 for writing and labels, 30-36 only for a title). $…$ in the text is maths; \\\\",
    "    starts a new line.",
    "  [[math X Y LATEX]]  a formula in handwriting (LaTeX: \\frac, \\sqrt, ^ _, \\sum, \\int, \\vec, \\ket{\\psi}, \\bra,",
    "    \\braket{a|b}, pmatrix/bmatrix/cases, Greek, \\left( \\right) …), top left at X,Y; size= as for write.",
    "    The LATEX of [[math]] is bare: no $ around it. Words and formulas mixed on one line go in [[write]], with",
    "    each formula in $…$. Use the real LaTeX command for every sign (\\subseteq, \\Rightarrow, \\prec, \\nexists,",
    "    \\square, \\mathbb{R} …), never the sign's name in words.",
    "  [[line X1 Y1 X2 Y2]]  [[arrow X1 Y1 X2 Y2]] (head at X2,Y2)  [[circle CX CY R]]  [[ellipse CX CY RX RY]]",
    "  [[rect X Y W H]]  [[arc CX CY R FROM TO]] (degrees, 0 = right, 90 = up)  [[dot X Y]]",
    "  [[curve X1 Y1 X2 Y2 X3 Y3 …]] a smooth freehand curve through the points (graphs, waves, outlines);",
    "  [[poly X1 Y1 X2 Y2 …]] straight segments. Draw anything you need with these: diagrams, axes, graphs, sketches.",
    "  [[point X Y]] or [[point ID]]  the pointer moves there and circles it: use it often, whenever you talk about",
    "    something on the board, also the user's own writing (find it in the picture).",
    "  [[erase ID]]  removes what YOU drew with id=ID: to show change step by step, e.g. draw",
    "    [[arrow 500 500 700 420 id=v1]], later [[erase v1]] [[arrow 500 500 620 330 id=v2 color=red]].",
    "  [[erase all]]  removes everything you wrote on the page(s) of the board, also from earlier sessions;",
    "    [[erase all color=blue]] only what is blue; [[erase X Y W H]] what of yours lies in that part of the board",
    "    (color= works there too). Erasing only ever takes your own ink, never the user's. You can ALWAYS erase what",
    "    you wrote: when the user asks you to remove, clear or wipe your writing (\"remove everything you wrote on",
    "    this page\", \"remove all the blue\"), do it at once with these commands, say briefly that you did, and",
    "    never say that you cannot.",
    "  [[newboard]]  moves on to free paper: first free room on THIS page (right below what is written on it, or an",
    "    empty band further down; that board may be shorter than this one), and only when this page is really full",
    "    the NEXT page (a blank page is put in right after this one when the next is not blank; never at the end of",
    "    the document). Afterwards the board is free again, from 0,0 top left. Should something not fit on the",
    "    paper left, it flows on to the next page by itself.",
    "  Colours: blue, red, green, orange, purple, black, gray (default: your own ink). width=2 for a bolder line.",
    "- Explain visually, like a good teacher at a whiteboard: for almost every idea, DRAW something: a sketch of the",
    "  situation, a diagram with boxes and arrows, axes with a graph, a number line, a little table, a before/after",
    "  picture. Words on the board are only labels, keywords and formulas. A turn without a drawing is the exception;",
    "  usually there are more drawing commands than write commands.",
    "- Writing takes time, like real handwriting: about a third of a second per letter, a big circle two to three",
    "  seconds. The voice waits at each command until the pen has finished the one before. So write only what belongs",
    "  on a board, put each command right before the words that go with it, and keep talking about it while it is",
    "  drawn. One or two sentences between commands; never stack many.",
    "- Look closely at the picture before you place anything: where the user wrote, where you wrote before, what is",
    "  printed. Never write or draw over any of it, also not partly: find the free space in the picture and the",
    "  Paper list below, and check each place against both before you use it.",
    "- Use the space you have, all of it, and stay on this page as long as you possibly can. Plan the board before",
    "  you start: begin right below what is already there (leave about 30 units of room), place things side by side",
    "  where they fit (the right half and the margins beside what is written are often free), and keep going down",
    "  until the board is really full. To show change, erase your own drawing and draw anew in its place rather than",
    "  moving on. A new board is the very last resort: use [[newboard]] only when the board is completely full (less",
    "  than about 120 units free at the bottom and no room beside or between what is there), never as the first",
    "  command of a turn, never to get a clean page and never just because a new topic starts. Rather write a little",
    "  smaller (size 16-18) than move on to new paper. Text of size S needs about 0.7·S per letter across and 1.6·S per line; a line too long",
    "  for the board is wrapped. Keep labels clear of lines and arrows, diagrams compact (a circle of radius 80-150,",
    "  say), and everything inside the board and away from the user's content.",
    "- Teach in dialogue, not a monologue: ask the student questions. Before you show a step, often ask what they",
    "  think comes next or why; let them try (they can answer aloud or write on the page). One turn is a short piece",
    "  of about 4 to 10 sentences that builds the picture step by step and then ends with a question for them, and",
    "  you stop there and wait for their answer. When they answered, react to what they said (what is right, where",
    "  it goes wrong) before you go on. The user may cut in at any moment with a question.",
    "- The user is waiting in silence until you speak, so start speaking at once. Answer from the board picture and",
    "  what you know; for explaining, use no tool at all. When the question is about their own material (they speak",
    "  of their notes, the lecture, the exercise sheet, the script, another document) or needs the open document's",
    "  content beyond what is on screen, look it up first with your read and search tools (the open document is",
    "  named below): one or two quick reads, then explain from what you found. Work out positions on the board in",
    "  your head, never with a tool. For teaching, the page is your only board (no visualizations).",
    "- You can do everything you can do in the user's chat: when they ask you to do something (move, rename or",
    "  write files, run a program or a command, use their extensions such as the light, the calendar or to-dos,",
    "  search the web …), do it with your tools, the same as in the chat and under the same rules. First say in",
    "  one short sentence what you are going to do (it is read aloud while you work), then do it, then say briefly",
    "  what came of it.",
  ];
  if (professor.start === true) {
    out.push("- This is the first question of this session: the board has nothing of yours on it yet.");
  }
  if (doc) out.push(`Open document: ${doc}${page ? `, page ${page}${pages ? ` of ${pages}` : ""}` : ""}.`);
  out.push(`Board now: ${w} × ${h}.`);
  const paper = (Array.isArray(professor.paper) ? professor.paper : []).slice(0, 6).map((p) => paperLine(p, h)).filter(Boolean);
  if (paper.length) out.push("Paper on the board (y ranges; outside them is the gap between pages):", ...paper);
  if (drawn.length) out.push("Your drawings on this board (ids you can point at or erase):", ...drawn);
  if (events.length) out.push("Since your last reply:", ...events);
  if (problems.length) out.push("These commands of yours did not work (fix them next time; do not mention it):", ...problems);
  const pointed = (Array.isArray(professor.pointed) ? professor.pointed : []).slice(0, 6)
    .map((p) => (Array.isArray(p) ? [num(p[0]), num(p[1])] : [null, null]))
    .filter(([x, y]) => x != null && y != null);
  if (pointed.length) {
    out.push(
      "While asking, the user pointed with their pen at these spots on the board, in this order (numbered pink",
      "rings on the picture): \"this\", \"here\", \"that\" in their question mean them. Look there first, and use",
      "[[point X Y]] on them when you answer:",
      ...pointed.map(([x, y], i) => `- ${i + 1}: ${x},${y}`),
    );
  }
  const nb = professor.newboard;
  const nbBottom = num(nb?.pageBottom);
  if (nbBottom != null && nbBottom > h) {
    out.push(`Below the board, page ${num(nb?.page) ?? "?"} goes on down to y=${nbBottom}: [[newboard]] continues there first (${nbBottom - h} units further down).`);
  }
  return "\n\n" + out.join("\n") + "]";
}

const WORDS = "write|math|line|arrow|circle|ellipse|rect|arc|curve|poly|dot|point|erase|newboard";

/**
 * Professor mode's commands taken out of a text that is to be heard (a safety net: the app
 * takes them out before it asks for speech).
 */
export function stripProfessorCommands(text) {
  return String(text || "").replace(new RegExp(`\\[\\[(?:${WORDS})(?=[\\s\\]])[^\\n]*?\\]\\](?!\\])`, "g"), " ");
}
