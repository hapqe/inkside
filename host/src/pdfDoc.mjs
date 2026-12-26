/**
 * Documents as PDF: the agent writes markdown with LaTeX maths, the house template turns
 * it into a typeset PDF. The agent supplies only structure and content; fonts, spacing,
 * colours, tables and code blocks are decided here, so every document looks the same
 * and good without anyone re-inventing a style each time.
 *
 * Typesetting is done by tectonic (a self-contained TeX engine; `brew install tectonic`).
 * A compile takes about a second once its packages are cached. Markdown is converted to
 * LaTeX here, with everything outside maths escaped; maths is passed through but
 * filtered for commands that could read files or run code, and tectonic runs in its
 * `--untrusted` mode, so a document cannot reach anything outside what it is given.
 */
import { execFile } from "node:child_process";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { PDFDocument } from "pdf-lib";

const TECTONIC = process.env.TECTONIC_BIN || "tectonic";
const COMPILE_TIMEOUT_MS = 180_000;
const MAX_MARKDOWN_CHARS = 400_000;
const MAX_IMAGES = 40;

// ---- Escaping ---------------------------------------------------------------------

/** Symbols the text font may lack: set in maths mode instead. */
const TEXT_SYMBOLS = new Map(
  Object.entries({
    "≤": "\\leq", "≥": "\\geq", "≠": "\\neq", "≈": "\\approx", "≡": "\\equiv", "±": "\\pm",
    "×": "\\times", "÷": "\\div", "·": "\\cdot", "∞": "\\infty", "∈": "\\in", "∉": "\\notin",
    "⊂": "\\subset", "⊆": "\\subseteq", "∪": "\\cup", "∩": "\\cap", "∅": "\\emptyset",
    "→": "\\rightarrow", "←": "\\leftarrow", "↔": "\\leftrightarrow", "⇒": "\\Rightarrow",
    "⇐": "\\Leftarrow", "⇔": "\\Leftrightarrow", "↦": "\\mapsto", "∀": "\\forall", "∃": "\\exists",
    "¬": "\\neg", "∧": "\\wedge", "∨": "\\vee", "∑": "\\sum", "∏": "\\prod", "∫": "\\int",
    "√": "\\surd", "∂": "\\partial", "∇": "\\nabla", "∝": "\\propto", "⊕": "\\oplus", "⊗": "\\otimes",
    "ℕ": "\\mathbb{N}", "ℤ": "\\mathbb{Z}", "ℚ": "\\mathbb{Q}", "ℝ": "\\mathbb{R}", "ℂ": "\\mathbb{C}",
    "✓": "\\checkmark", "✔": "\\checkmark", "✗": "\\times", "✘": "\\times", "□": "\\square",
    "⟨": "\\langle", "⟩": "\\rangle", "∘": "\\circ", "∼": "\\sim", "≪": "\\ll", "≫": "\\gg",
    "⊢": "\\vdash", "⊨": "\\models", "⊥": "\\perp", "∠": "\\angle", "′": "\\prime",
  })
);

/** Plain text → LaTeX text. Nothing the model writes can become a command. */
export function escapeLatex(text) {
  let out = "";
  for (const ch of String(text)) {
    switch (ch) {
      case "\\": out += "\\textbackslash{}"; break;
      case "{": out += "\\{"; break;
      case "}": out += "\\}"; break;
      case "$": out += "\\$"; break;
      case "&": out += "\\&"; break;
      case "#": out += "\\#"; break;
      case "%": out += "\\%"; break;
      case "_": out += "\\_"; break;
      case "^": out += "\\textasciicircum{}"; break;
      case "~": out += "\\textasciitilde{}"; break;
      case "\u00a0": out += "~"; break;
      case "•": out += "\\textbullet{}"; break;
      default: {
        const sym = TEXT_SYMBOLS.get(ch);
        out += sym ? `\\ensuremath{${sym}}` : ch;
      }
    }
  }
  return out;
}

/** Straight quotes and dashes the way a typesetter would set them. */
function typography(text) {
  return text
    .replace(/(^|[\s([{—–-])"/g, "$1\u201c")
    .replace(/"/g, "\u201d")
    .replace(/(^|[\s([{—–-])'/g, "$1\u2018")
    .replace(/'/g, "\u2019")
    .replace(/---/g, "\u2014")
    .replace(/(?<=\w) -- (?=\w)/g, " \u2013 ")
    .replace(/(?<=\d)--(?=\d)/g, "\u2013");
}

/** Commands a document must never contain: file access, code, macro programming. */
const FORBIDDEN =
  /\\(?:input|include|includeonly|openin|openout|read|readline|write|immediate|special|catcode|csname|endcsname|expandafter|noexpand|def|edef|gdef|xdef|let|futurelet|afterassignment|aftergroup|everyeof|scantokens|directlua|latelua|luaexec|pdfshellescape|ShellEscape|newread|newwrite|loop|repeat|makeatletter|makeatother|InputIfFileExists|IfFileExists|usepackage|RequirePackage|documentclass|newcommand|renewcommand|providecommand|newenvironment|renewenvironment|DeclareRobustCommand|verbatiminput|lstinputlisting|includegraphics|catcode|uppercase|lowercase|string|meaning|jobname|fontname|pdfliteral|pdfobj|XeTeXinterchartoks)(?![a-zA-Z])/;

const MATH_ENVS = new Set([
  "align", "align*", "alignat", "alignat*", "equation", "equation*", "gather", "gather*",
  "multline", "multline*", "flalign", "flalign*", "eqnarray", "eqnarray*",
]);

function safeMath(src) {
  return !FORBIDDEN.test(src) && src.length < 20_000;
}

// ---- Inline -----------------------------------------------------------------------

/**
 * Inline markdown → LaTeX. Handles code spans, maths, links, emphasis and escapes;
 * everything else is plain text.
 */
export function inline(src) {
  const s = String(src);
  let out = "";
  let i = 0;
  const n = s.length;

  const closing = (marker, from) => {
    // The next unescaped `marker` after `from` whose left side is not a space.
    for (let j = s.indexOf(marker, from); j !== -1; j = s.indexOf(marker, j + 1)) {
      if (s[j - 1] === "\\") continue;
      if (j === from) continue;
      if (/\s/.test(s[j - 1])) continue;
      return j;
    }
    return -1;
  };
  const plain = (text) => escapeLatex(typography(text));

  while (i < n) {
    const c = s[i];

    // Backslash: an escaped punctuation mark, or inline maths \( … \).
    if (c === "\\") {
      const next = s[i + 1];
      if (next === "(") {
        const end = s.indexOf("\\)", i + 2);
        if (end > i) {
          const m = s.slice(i + 2, end);
          out += safeMath(m) ? `$${m}$` : plain(m);
          i = end + 2;
          continue;
        }
      }
      if (next && /[\\`*_{}\[\]()#+\-.!$|<>~"'&%]/.test(next)) {
        out += escapeLatex(next);
        i += 2;
        continue;
      }
      out += "\\textbackslash{}";
      i += 1;
      continue;
    }

    // Code span.
    if (c === "`") {
      let ticks = 1;
      while (s[i + ticks] === "`") ticks++;
      const fence = "`".repeat(ticks);
      const end = s.indexOf(fence, i + ticks);
      if (end > i + ticks - 1 && end !== -1) {
        const code = s.slice(i + ticks, end).replace(/^ (.*) $/, "$1");
        out += `\\texttt{${escapeLatex(code).replace(/(\\[{}_%&#$]|[./,;:=+-])(?=\w)/g, "$1\\allowbreak{}")}}`;
        i = end + ticks;
        continue;
      }
    }

    // Maths: $$…$$ inline → display; $…$ unless it looks like money.
    if (c === "$") {
      if (s[i + 1] === "$") {
        const end = s.indexOf("$$", i + 2);
        if (end > i + 1) {
          const m = s.slice(i + 2, end);
          out += safeMath(m) ? `\\[${m}\\]` : plain(m);
          i = end + 2;
          continue;
        }
      }
      const open = s[i + 1];
      let matched = false;
      if (open && !/\s/.test(open)) {
        for (let j = s.indexOf("$", i + 1); j !== -1; j = s.indexOf("$", j + 1)) {
          if (s[j - 1] === "\\") continue;
          if (/\s/.test(s[j - 1])) break;
          if (/\d/.test(s[j + 1] || "")) continue;
          const m = s.slice(i + 1, j);
          out += safeMath(m) ? `$${m}$` : plain(m);
          i = j + 1;
          matched = true;
          break;
        }
      }
      if (matched) continue;
      out += "\\$";
      i += 1;
      continue;
    }

    // Image inline (rare): drop to its alt text. Link: [text](url).
    if (c === "!" && s[i + 1] === "[") {
      const m = /^!\[([^\]]*)\]\(([^)]*)\)/.exec(s.slice(i));
      if (m) {
        out += plain(m[1]);
        i += m[0].length;
        continue;
      }
    }
    if (c === "[") {
      const m = /^\[((?:[^\[\]]|\[[^\]]*\])*)\]\(\s*<?([^)\s>]+)>?(?:\s+"[^"]*")?\s*\)/.exec(s.slice(i));
      if (m) {
        const url = m[2];
        if (/^(https?:\/\/|mailto:)/i.test(url)) {
          out += `\\href{${url.replace(/([%#\\{}])/g, "\\$1")}}{${inline(m[1])}}`;
        } else {
          out += inline(m[1]);
        }
        i += m[0].length;
        continue;
      }
    }

    // Autolinks and bare URLs.
    if (c === "<" || c === "h") {
      const m = /^<?(https?:\/\/[^\s<>)\]]+[^\s<>)\].,;:!?'"])>?/.exec(s.slice(i));
      if (m && (c === "<" || !/\w/.test(s[i - 1] || ""))) {
        out += `\\url{${m[1].replace(/([%#\\{}])/g, "\\$1")}}`;
        i += m[0].length;
        continue;
      }
    }
    // HTML: a line break stays one, every other tag goes.
    if (c === "<") {
      const m = /^<\/?([a-zA-Z][a-zA-Z0-9]*)[^>]*>/.exec(s.slice(i));
      if (m) {
        if (m[1].toLowerCase() === "br") out += "\\\\ ";
        i += m[0].length;
        continue;
      }
    }

    // Emphasis. ***x***, **x**, __x__, ~~x~~, *x*, _x_ (not inside words for _).
    if (c === "*" || c === "_" || c === "~") {
      let run = 1;
      while (s[i + run] === c) run++;
      const leftOk = c !== "_" || !/[A-Za-z0-9]/.test(s[i - 1] || "");
      const nextCh = s[i + Math.min(run, 3)];
      if (leftOk && nextCh && !/\s/.test(nextCh) && !(c === "~" && run < 2)) {
        const size = c === "~" ? 2 : Math.min(run, 3);
        const marker = c.repeat(size);
        const end = closing(marker, i + size);
        if (end !== -1 && (c !== "_" || !/[A-Za-z0-9]/.test(s[end + size] || ""))) {
          const body = inline(s.slice(i + size, end));
          out += size === 3 ? `\\textbf{\\emph{${body}}}`
            : size === 2 ? (c === "~" ? `\\sout{${body}}` : `\\textbf{${body}}`)
            : `\\emph{${body}}`;
          i = end + size;
          continue;
        }
      }
      out += plain(c.repeat(run));
      i += run;
      continue;
    }

    // Plain text up to the next character that could start something.
    let j = i + 1;
    while (j < n && !"\\`$![<*_~".includes(s[j]) && !(s[j] === "h" && s.startsWith("http", j))) j++;
    out += plain(s.slice(i, j));
    i = j;
  }
  return out;
}

// ---- Blocks -----------------------------------------------------------------------

const RE_FENCE = /^\s{0,3}(```+|~~~+)\s*([\w+#.-]*)\s*$/;
const RE_HEADING = /^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$/;
const RE_HR = /^\s{0,3}([-*_])(\s*\1){2,}\s*$/;
const RE_LIST = /^(\s*)([-*+]|\d{1,3}[.)])\s+(.*)$/;
const RE_QUOTE = /^\s{0,3}>\s?(.*)$/;
const RE_TABLE_SEP = /^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$/;
const RE_IMAGE = /^\s*!\[([^\]]*)\]\(\s*<?([^)\s>]+)>?(?:\s+"([^"]*)")?\s*\)\s*$/;

function splitRow(line) {
  let t = line.trim();
  if (t.startsWith("|")) t = t.slice(1);
  if (t.endsWith("|") && !t.endsWith("\\|")) t = t.slice(0, -1);
  const cells = [];
  let cur = "";
  for (let i = 0; i < t.length; i++) {
    if (t[i] === "\\" && t[i + 1] === "|") {
      cur += "|";
      i++;
    } else if (t[i] === "`") {
      // A pipe inside a code span belongs to it.
      const end = t.indexOf("`", i + 1);
      if (end > i) {
        cur += t.slice(i, end + 1);
        i = end;
      } else cur += t[i];
    } else if (t[i] === "|") {
      cells.push(cur.trim());
      cur = "";
    } else cur += t[i];
  }
  cells.push(cur.trim());
  return cells;
}

function isBlockStart(line) {
  return (
    RE_FENCE.test(line) || RE_HEADING.test(line) || RE_HR.test(line) || RE_QUOTE.test(line) ||
    RE_LIST.test(line) || /^\s*(\$\$|\\\[)/.test(line) || RE_IMAGE.test(line)
  );
}

/**
 * Markdown → { body, images }. `images` lists the picture files the body refers to as
 * `img1.png`…; the caller copies them next to the .tex file.
 */
export function markdownToLatex(markdown, { resolveImage = null } = {}) {
  const lines = String(markdown).replace(/\r\n?/g, "\n").replace(/\t/g, "    ").split("\n");
  const images = [];
  // The shallowest heading outside code fences.
  let topLevel = 7;
  for (let k = 0, fenced = false; k < lines.length; k++) {
    if (RE_FENCE.test(lines[k])) fenced = !fenced;
    const h = !fenced && RE_HEADING.exec(lines[k]);
    if (h) topLevel = Math.min(topLevel, h[1].length);
  }

  function blocks(ls) {
    const out = [];
    let i = 0;
    while (i < ls.length) {
      const line = ls[i];
      if (!line.trim()) {
        i++;
        continue;
      }

      // Fenced code.
      let m = RE_FENCE.exec(line);
      if (m) {
        const fence = m[1];
        const body = [];
        i++;
        while (i < ls.length && !new RegExp(`^\\s{0,3}${fence[0]}{${fence.length},}\\s*$`).test(ls[i])) {
          body.push(ls[i]);
          i++;
        }
        i++;
        const code = body.join("\n").replace(/\\end\{Verbatim\}/g, "\\ end{Verbatim}");
        out.push(`\\begin{shaded}\n\\begin{Verbatim}[fontsize=\\small,breaklines=true,breaksymbolleft={}]\n${code}\n\\end{Verbatim}\n\\end{shaded}`);
        continue;
      }

      // Display maths on its own lines: $$ … $$ or \[ … \].
      m = /^\s*(\$\$|\\\[)(.*)$/.exec(line);
      if (m) {
        const closeTok = m[1] === "$$" ? "$$" : "\\]";
        let rest = m[2];
        const body = [];
        let closed = false;
        for (;;) {
          const at = rest.indexOf(closeTok);
          if (at !== -1) {
            body.push(rest.slice(0, at));
            closed = true;
            break;
          }
          body.push(rest);
          i++;
          if (i >= ls.length) break;
          rest = ls[i];
        }
        i++;
        const src = body.join("\n").trim();
        if (!closed || !safeMath(src)) {
          out.push(inline(src));
        } else if (/^\\begin\{([a-z*]+)\}/.test(src) && MATH_ENVS.has(/^\\begin\{([a-z*]+)\}/.exec(src)[1])) {
          out.push(src);
        } else {
          out.push(`\\[\n${src}\n\\]`);
        }
        continue;
      }

      // Heading.
      m = RE_HEADING.exec(line);
      if (m) {
        // Relative to the top level the document uses, so "##" alone still makes sections.
        const level = Math.min(Math.max(m[1].length - topLevel + 1, 1), 4);
        const cmd = ["section", "subsection", "subsubsection", "paragraph"][level - 1];
        out.push(`${level < 4 ? "\\Needspace{6\\baselineskip}" : ""}\\${cmd}*{${inline(m[2])}}`);
        i++;
        continue;
      }

      if (RE_HR.test(line)) {
        out.push("\\medskip\\noindent{\\color{rulecolor}\\rule{\\linewidth}{0.5pt}}\\medskip");
        i++;
        continue;
      }

      // Picture on its own line.
      m = RE_IMAGE.exec(line);
      if (m) {
        const src = m[2];
        const file = images.length < MAX_IMAGES && resolveImage ? resolveImage(src) : null;
        if (file) {
          const name = `img${images.length + 1}${path.extname(file.path).toLowerCase()}`;
          images.push({ name, path: file.path });
          const caption = m[3] || m[1];
          out.push(
            `\\begin{figure}[htbp]\\centering\n\\includegraphics[width=\\linewidth,height=0.42\\textheight,keepaspectratio]{${name}}` +
              (caption ? `\n\\caption*{${inline(caption)}}` : "") + "\n\\end{figure}"
          );
        } else if (m[1]) {
          out.push(`\\emph{${inline(m[1])}}`);
        }
        i++;
        continue;
      }

      // Quote / callout.
      if (RE_QUOTE.test(line)) {
        const inner = [];
        while (i < ls.length && (RE_QUOTE.test(ls[i]) || (ls[i].trim() && inner.length && !isBlockStart(ls[i])))) {
          const q = RE_QUOTE.exec(ls[i]);
          inner.push(q ? q[1] : ls[i]);
          i++;
        }
        out.push(`\\begin{callout}\n${blocks(inner)}\n\\end{callout}`);
        continue;
      }

      // Table.
      if (line.includes("|") && i + 1 < ls.length && RE_TABLE_SEP.test(ls[i + 1]) && ls[i + 1].includes("-")) {
        const head = splitRow(line);
        const aligns = splitRow(ls[i + 1]).map((c) =>
          c.startsWith(":") && c.endsWith(":") ? "c" : c.endsWith(":") ? "r" : "l"
        );
        const rows = [];
        i += 2;
        while (i < ls.length && ls[i].trim() && ls[i].includes("|")) {
          rows.push(splitRow(ls[i]));
          i++;
        }
        out.push(table(head, aligns, rows));
        continue;
      }

      // List.
      m = RE_LIST.exec(line);
      if (m) {
        const taken = [];
        while (i < ls.length) {
          const l = ls[i];
          if (!l.trim()) {
            // A blank line continues the list only if an indented line or another item follows.
            const next = ls.slice(i + 1).find((x) => x.trim());
            if (next && (RE_LIST.test(next) || /^\s{2,}\S/.test(next)) && !RE_HR.test(next)) {
              taken.push(l);
              i++;
              continue;
            }
            break;
          }
          if (!RE_LIST.test(l) && !/^\s{2,}\S/.test(l) && taken.length && isBlockStart(l)) break;
          if (!RE_LIST.test(l) && !/^\s{2,}\S/.test(l) && !taken.length) break;
          if (RE_HR.test(l)) break;
          taken.push(l);
          i++;
        }
        out.push(list(taken));
        continue;
      }

      // Paragraph: runs until a blank line or the start of another block.
      const para = [line];
      i++;
      while (
        i < ls.length && ls[i].trim() && !isBlockStart(ls[i]) &&
        !(ls[i].includes("|") && i + 1 < ls.length && RE_TABLE_SEP.test(ls[i + 1]))
      ) {
        para.push(ls[i]);
        i++;
      }
      const text = para
        .map((l, k) => (k < para.length - 1 && (/ {2,}$/.test(l) || /\\$/.test(l)) ? l.replace(/(\s{2,}|\\)$/, "") + "<br>" : l.trim()))
        .join(" ");
      out.push(inline(text.trim()));
    }
    return out.join("\n\n");
  }

  function list(taken) {
    // Items by indentation: a deeper marker starts a nested list inside the item above.
    const baseIndent = Math.min(...taken.filter((l) => RE_LIST.test(l)).map((l) => RE_LIST.exec(l)[1].length));
    const items = [];
    let current = null;
    const ordered = /^\d/.test(RE_LIST.exec(taken.find((l) => RE_LIST.test(l)))[2]);
    for (const l of taken) {
      const m = RE_LIST.exec(l);
      if (m && m[1].length <= baseIndent + 1) {
        current = { lines: [m[3]], task: /^\[( |x|X)\]\s+/.exec(m[3]) };
        if (current.task) current.lines[0] = m[3].slice(current.task[0].length);
        items.push(current);
      } else if (current) {
        current.lines.push(l);
      }
    }
    const env = ordered ? "enumerate" : "itemize";
    const rendered = items.map((it) => {
      // The item's first line, then what belongs under it (continuation or nested lists).
      const first = it.lines[0];
      const rest = it.lines.slice(1);
      const nestedAt = rest.findIndex((l) => RE_LIST.test(l));
      const cont = nestedAt === -1 ? rest : rest.slice(0, nestedAt);
      const nested = nestedAt === -1 ? [] : rest.slice(nestedAt);
      const text = [first, ...cont.map((l) => l.trim()).filter(Boolean)].join(" ");
      const mark = it.task ? (/x/i.test(it.task[1]) ? "[$\\boxtimes$] " : "[$\\square$] ") : "";
      const body = nested.length ? `${inline(text)}\n${list(nested)}` : inline(text);
      return `\\item ${mark}${body}`;
    });
    return `\\begin{${env}}\n${rendered.join("\n")}\n\\end{${env}}`;
  }

  function table(head, aligns, rows) {
    const cols = Math.max(head.length, ...rows.map((r) => r.length));
    const cell = (r, c) => inline(r[c] ?? "");
    // Short columns keep their natural width; long text shares the rest of the line.
    const widest = Array.from({ length: cols }, (_, c) =>
      Math.max(String(head[c] ?? "").length, ...rows.map((r) => String(r[c] ?? "").length))
    );
    const flexible = widest.map((w) => w > 22);
    const anyFlex = flexible.some(Boolean);
    const spec = Array.from({ length: cols }, (_, c) => {
      const a = aligns[c] || "l";
      if (!flexible[c]) return a;
      const fmt = a === "c" ? "\\centering" : a === "r" ? "\\raggedleft" : "\\raggedright";
      return `>{${fmt}\\arraybackslash}X`;
    }).join("");
    const fmtRow = (cells) => cells.join(" & ") + " \\\\";
    const headRow = fmtRow(Array.from({ length: cols }, (_, c) => `\\textbf{${cell([...head], c)}}`));
    const bodyRows = rows.map((r) => fmtRow(Array.from({ length: cols }, (_, c) => cell(r, c))));
    const open = anyFlex ? `\\begin{tabularx}{\\linewidth}{${spec}}` : `\\begin{tabular}{${spec}}`;
    const close = anyFlex ? "\\end{tabularx}" : "\\end{tabular}";
    const table =
      `${open}\n\\toprule\n\\rowcolor{tablehead}${headRow}\n\\midrule\n${bodyRows.join("\n")}\n\\bottomrule\n${close}`;
    return `\\begin{center}\\small\\renewcommand{\\arraystretch}{1.25}\n${table}\n\\end{center}`;
  }

  return { body: blocks(lines), images };
}

// ---- Template ---------------------------------------------------------------------

const FONT_OPTS = "Extension=.otf,UprightFont=*-regular,BoldFont=*-bold,ItalicFont=*-italic,BoldItalicFont=*-bolditalic";

function preamble({ title, author }) {
  return String.raw`\documentclass[11pt,a4paper]{article}
\usepackage[a4paper,left=25mm,right=25mm,top=26mm,bottom=28mm]{geometry}
\usepackage{fontspec}
\usepackage{amsmath,amssymb,amsthm}
\usepackage{unicode-math}
\setmainfont{texgyrepagella}[${FONT_OPTS}]
\setsansfont{texgyreheros}[${FONT_OPTS},Scale=0.96]
\setmonofont{texgyrecursor}[${FONT_OPTS},Scale=0.86]
\setmathfont{texgyrepagella-math.otf}
\usepackage{microtype}
\usepackage[dvipsnames,table]{xcolor}
\definecolor{accent}{HTML}{2F4B8F}
\definecolor{muted}{HTML}{5F5E66}
\definecolor{rulecolor}{HTML}{D9D5CC}
\definecolor{tablehead}{HTML}{EEF1F9}
\definecolor{shadecolor}{HTML}{F4F2EC}
\usepackage{booktabs,tabularx,array,colortbl}
\usepackage{enumitem,graphicx,fvextra,framed,caption,titlesec,fancyhdr,ragged2e}
\usepackage[normalem]{ulem}
\usepackage{needspace}
\setlist{itemsep=2pt,topsep=4pt,parsep=0pt,leftmargin=*}
\setlist[itemize,1]{label={\color{accent}\textbullet}}
\setlist[enumerate,1]{label={\color{accent}\arabic*.}}
\setlength{\parindent}{0pt}
\setlength{\parskip}{6.5pt plus 1.5pt minus 1pt}
\linespread{1.07}
\emergencystretch=3em
\clubpenalty=10000 \widowpenalty=10000 \displaywidowpenalty=10000
\captionsetup{font={small,color=muted},labelformat=empty,skip=4pt}
\setcounter{secnumdepth}{0}
\titleformat{\section}{\sffamily\bfseries\Large\color{accent}}{}{0pt}{}[{\color{rulecolor}\titlerule}]
\titleformat{\subsection}{\sffamily\bfseries\large\color{accent}}{}{0pt}{}
\titleformat{\subsubsection}{\sffamily\bfseries\normalsize}{}{0pt}{}
\titleformat{\paragraph}[runin]{\sffamily\bfseries\normalsize}{}{0pt}{}[.\ ]
\titlespacing*{\section}{0pt}{20pt plus 4pt minus 2pt}{8pt}
\titlespacing*{\subsection}{0pt}{14pt plus 3pt minus 2pt}{5pt}
\titlespacing*{\subsubsection}{0pt}{10pt plus 2pt minus 1pt}{3pt}
\renewcommand{\FancyVerbFormatLine}[1]{\hspace{2pt}#1}
\newenvironment{callout}{%
  \def\FrameCommand{{\color{accent}\vrule width 2.5pt}\hspace{11pt}}%
  \MakeFramed{\advance\hsize-\width \FrameRestore}\itshape}{\endMakeFramed}
\pagestyle{fancy}
\fancyhf{}
\renewcommand{\headrulewidth}{0pt}
\fancyfoot[L]{\sffamily\footnotesize\color{muted}${escapeLatex(title || "")}}
\fancyfoot[R]{\sffamily\footnotesize\color{muted}\thepage}
\fancypagestyle{plain}{\fancyhf{}\renewcommand{\headrulewidth}{0pt}\fancyfoot[R]{\sffamily\footnotesize\color{muted}\thepage}}
\usepackage[colorlinks=true,linkcolor=accent,urlcolor=accent,citecolor=accent,pdftitle={${escapeLatex(title || "").replace(/\\/g, "")}},pdfauthor={${escapeLatex(author || "").replace(/\\/g, "")}}]{hyperref}
\urlstyle{same}
`;
}

function titleBlock({ title, subtitle, author, date }) {
  if (!title) return "";
  const meta = [author, date].filter(Boolean).map(escapeLatex).join("\\quad{\\color{rulecolor}|}\\quad ");
  return String.raw`{\raggedright
{\sffamily\bfseries\fontsize{24}{28}\selectfont\color{accent} ${inline(title)}\par}
${subtitle ? `\\vspace{5pt}{\\sffamily\\large\\color{muted} ${inline(subtitle)}\\par}` : ""}
${meta ? `\\vspace{6pt}{\\sffamily\\small\\color{muted} ${meta}\\par}` : ""}
\vspace{8pt}{\color{accent}\rule{\linewidth}{1.2pt}}\par}
\vspace{6pt}
`;
}

/** A whole .tex file for one document. */
export function buildLatex({ title, subtitle, author, date, markdown, resolveImage }) {
  const { body, images } = markdownToLatex(markdown, { resolveImage });
  const tex = `${preamble({ title, author })}\\begin{document}\n${titleBlock({ title, subtitle, author, date })}\n${body}\n\\end{document}\n`;
  return { tex, images };
}

// ---- Compiling --------------------------------------------------------------------

let running = 0;
const waiting = [];
async function slot() {
  if (running >= 2) await new Promise((resolve) => waiting.push(resolve));
  running++;
  return () => {
    running--;
    waiting.shift()?.();
  };
}

function run(cmd, args, opts) {
  return new Promise((resolve) => {
    execFile(cmd, args, { ...opts, maxBuffer: 20_000_000 }, (err, stdout, stderr) => {
      resolve({ err, stdout: String(stdout || ""), stderr: String(stderr || "") });
    });
  });
}

/** The first TeX errors in tectonic's output, short enough to hand back to the agent. */
function compileErrors(output) {
  const lines = output.split("\n");
  const found = [];
  for (let i = 0; i < lines.length && found.length < 4; i++) {
    const l = lines[i];
    if (/^! /.test(l) || /^error: /.test(l)) {
      const context = lines.slice(i + 1, i + 4).filter((x) => /^l\.\d+/.test(x)).join(" ");
      found.push((l + (context ? " — " + context : "")).slice(0, 240));
    }
  }
  return found.length ? found.join("\n") : output.trim().split("\n").slice(-4).join("\n");
}

export async function engineAvailable() {
  const { err } = await run(TECTONIC, ["--version"], { timeout: 15_000 });
  return !err;
}

/**
 * Typesets `markdown` into a PDF at `outAbs` (the caller has confined the path).
 * Resolves with `{ pages, bytes, ms }`; throws an Error whose message says what to fix.
 */
export async function createPdfDocument({ outAbs, title, subtitle, author, markdown, resolveImage = null }) {
  const md = String(markdown ?? "");
  if (!md.trim()) throw new Error("markdown is empty");
  if (md.length > MAX_MARKDOWN_CHARS) throw new Error(`markdown is too long (${md.length} characters; the limit is ${MAX_MARKDOWN_CHARS})`);
  const t0 = Date.now();
  const date = new Date().toLocaleDateString("en-GB", { day: "numeric", month: "long", year: "numeric" });
  const { tex, images } = buildLatex({ title, subtitle, author, date, markdown: md, resolveImage });

  const dir = await fsp.mkdtemp(path.join(os.tmpdir(), "inkside-pdf-"));
  const release = await slot();
  try {
    await fsp.writeFile(path.join(dir, "doc.tex"), tex);
    for (const img of images) await fsp.copyFile(img.path, path.join(dir, img.name));
    const { err, stdout, stderr } = await run(TECTONIC, ["--untrusted", "--chatter", "minimal", "doc.tex"], {
      cwd: dir,
      timeout: COMPILE_TIMEOUT_MS,
      env: { ...process.env, TEXMFOUTPUT: dir },
    });
    const pdf = path.join(dir, "doc.pdf");
    let bytes;
    try {
      bytes = await fsp.readFile(pdf);
    } catch {
      if (err && err.code === "ENOENT") {
        throw new Error("the PDF engine (tectonic) is not installed on the computer — run `brew install tectonic`");
      }
      if (err && err.killed) throw new Error("typesetting took too long and was stopped");
      throw new Error("typesetting failed:\n" + compileErrors(stderr + "\n" + stdout));
    }
    let pages = 0;
    try {
      pages = (await PDFDocument.load(bytes)).getPageCount();
    } catch {
      /* the count is a courtesy */
    }
    await fsp.mkdir(path.dirname(outAbs), { recursive: true });
    return { bytes, pages, ms: Date.now() - t0 };
  } finally {
    release();
    fsp.rm(dir, { recursive: true, force: true }).catch(() => {});
  }
}

/** Compile a small document once so the engine's fonts and packages are cached. */
export async function warmPdfEngine() {
  if (!(await engineAvailable())) return false;
  try {
    const tmp = path.join(os.tmpdir(), "inkside-warm.pdf");
    const sample =
      "# Heading\n\nText with $x^2$, **bold**, *italic*, `code` and a [link](https://example.com).\n\n" +
      "$$\\sum_{k=1}^n k = \\frac{n(n+1)}{2}$$\n\n- a\n- b\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\n> note\n\n```\ncode\n```\n";
    await createPdfDocument({ outAbs: tmp, title: "Warm-up", subtitle: "x", author: "x", markdown: sample });
    return true;
  } catch (e) {
    console.warn("[pdf-doc] warm-up failed:", e?.message || e);
    return false;
  }
}
