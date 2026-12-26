/**
 * Documents as tools for the chat agent, served to each run through an in-process MCP
 * server:
 *
 *   read_pdf    — the text of a PDF in the workspace, from the host's cache: instant, by
 *                 page range, no converting or shell work on the agent's side
 *   search_pdf  — where a phrase occurs, in one PDF or all of them
 *   list_pdfs   — the PDFs in the workspace, with page counts
 *   exercise    — one exercise of a worksheet, verbatim, by its label (see exercises.mjs)
 *   create_pdf  — a typeset PDF from markdown (see pdfDoc.mjs): the way to make any
 *                 document the user asks for
 *   split_pdf   — several documents from one, each with the handwriting of its pages
 *                 (see inkSplit.mjs)
 */
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";
import { pageText } from "./pdfTools.mjs";
import { exercisesOf, mentionedNumbers, pickExercises, formatExercises } from "./exercises.mjs";
import { createPdfDocument, engineAvailable } from "./pdfDoc.mjs";
import { writeFileAtomic } from "./confine.mjs";
import { splitDocument } from "./inkSplit.mjs";

const DEFAULT_CHARS = 40_000;
const MAX_CHARS = 120_000;

/** "3", "2-4", "1,3,5-6", "all" → sorted 0-based indexes, clipped to the page count. */
export function parsePages(spec, count) {
  const s = String(spec ?? "").trim().toLowerCase();
  if (!s || s === "all") return null;
  const out = new Set();
  for (const part of s.split(",")) {
    const p = part.trim();
    const range = /^(\d+)\s*-\s*(\d+)$/.exec(p);
    if (range) {
      let a = Number(range[1]);
      let b = Number(range[2]);
      if (a > b) [a, b] = [b, a];
      for (let n = a; n <= Math.min(b, count); n++) if (n >= 1) out.add(n - 1);
    } else if (/^\d+$/.test(p)) {
      const n = Number(p);
      if (n >= 1 && n <= count) out.add(n - 1);
    } else {
      throw new Error(`pages must be "all", a number, a range like "2-4" or a list like "1,3" (got "${spec}")`);
    }
  }
  if (!out.size) throw new Error(`no pages in "${spec}" — the document has ${count} page${count === 1 ? "" : "s"}`);
  return [...out].sort((a, b) => a - b);
}

const text = (t, isError = false) => ({ content: [{ type: "text", text: t }], ...(isError ? { isError: true } : {}) });
const squash = (s) => String(s).toLowerCase().replace(/\.pdf$/, "").replace(/[^a-z0-9]+/g, "");

/**
 * @param {{
 *   pdfIndex: import("./pdfIndex.mjs").PdfIndex,
 *   workspace: string,
 *   cwd: string,
 *   resolvePath: (p: string) => string,   // for reading
 *   resolveWrite?: (p: string) => string, // for new files; defaults to resolvePath
 *   realWorkspace: string,
 *   onCreated?: (abs: string) => void,
 *   openFile?: string,                    // the tablet's open document: exercise's default
 * }} opts
 */
export function createDocsMcpServer({ pdfIndex, workspace, cwd, resolvePath, resolveWrite = resolvePath, realWorkspace, onCreated, openFile = "" }) {
  const rel = (abs) => path.relative(workspace, abs);

  /** The PDF an agent means: an exact path (from its folder or the workspace), else a unique name match. */
  async function findPdf(input) {
    const raw = String(input || "").trim();
    if (!raw) return { error: "give a path" };
    for (const base of [cwd, workspace]) {
      try {
        const abs = resolvePath(path.resolve(base, raw));
        if (fs.statSync(abs).isFile()) return { abs };
      } catch {
        /* try the next base */
      }
    }
    const want = squash(path.basename(raw));
    const all = await pdfIndex.listPdfs();
    const hits = want ? all.filter((f) => squash(path.basename(f)).includes(want) || squash(rel(f)).includes(want)) : [];
    if (hits.length === 1) return { abs: hits[0] };
    if (hits.length > 1) {
      const exact = hits.filter((f) => squash(path.basename(f)) === want);
      if (exact.length === 1) return { abs: exact[0] };
      return { error: `"${raw}" matches ${hits.length} PDFs — use one of these paths:\n${hits.slice(0, 12).map((f) => "- " + rel(f)).join("\n")}` };
    }
    return {
      error:
        `no PDF called "${raw}". PDFs in the workspace:\n` +
        all.slice(0, 15).map((f) => "- " + rel(f)).join("\n") + (all.length > 15 ? `\n… and ${all.length - 15} more (list_pdfs)` : ""),
    };
  }

  const tools = [
    tool(
      "read_pdf",
      "Read the text of a PDF in the workspace. Fast (cached) — always use this instead of converting a PDF " +
        "with python, pdftotext or any shell command. `path` may be the workspace path or just the file name " +
        "(a unique part of it is enough). Without `pages` you get the start of the document up to a size limit and " +
        "are told which pages to ask for next. Page numbers are 1-based and printed as [Page N] so you can cite them. " +
        "If a PDF has no text layer (a scan), the Read tool can open it as images instead.",
      {
        path: z.string().describe("Workspace path or file name of the PDF"),
        pages: z.string().optional().describe('"all", "3", "2-4" or "1,3,5-6" (1-based). Default: from page 1.'),
        max_chars: z.number().optional().describe(`Size limit for this answer (default ${DEFAULT_CHARS}, at most ${MAX_CHARS})`),
      },
      async (args) => {
        try {
          const found = await findPdf(args?.path);
          if (found.error) return text(found.error, true);
          const pages = await pdfIndex.pages(found.abs);
          const name = rel(found.abs);
          if (!pages.length) return text(`${name}: could not be read as a PDF.`, true);
          const texts = pages.map(pageText);
          const total = texts.reduce((n, t) => n + t.length, 0);
          if (total < 20 * pages.length && total < 200) {
            return text(
              `${name} has ${pages.length} page${pages.length === 1 ? "" : "s"} but almost no text (a scan or images). ` +
                "Open it with the Read tool to see the pages.",
              true
            );
          }
          const wanted = parsePages(args?.pages, pages.length) ?? pages.map((_, i) => i);
          const budget = Math.min(Math.max(Number(args?.max_chars) || DEFAULT_CHARS, 2000), MAX_CHARS);
          let used = 0;
          const parts = [];
          let stoppedAt = -1;
          for (const idx of wanted) {
            const block = `[Page ${idx + 1}]\n${texts[idx] || "(no text on this page)"}`;
            if (parts.length && used + block.length > budget) {
              stoppedAt = idx;
              break;
            }
            parts.push(block.length > budget ? block.slice(0, budget) + "\n… (page cut)" : block);
            used += block.length;
          }
          const shown = wanted.slice(0, parts.length);
          const head =
            `${name} — ${pages.length} page${pages.length === 1 ? "" : "s"}, ${total.toLocaleString("en")} characters. ` +
            `Showing ${shown.length === 1 ? "page " + (shown[0] + 1) : `pages ${shown[0] + 1}–${shown[shown.length - 1] + 1}`}.`;
          const tail =
            stoppedAt >= 0
              ? `\n\n(Stopped at the size limit. Continue with pages="${stoppedAt + 1}-${Math.min(pages.length, stoppedAt + 10)}".)`
              : "";
          return text(`${head}\n\n${parts.join("\n\n")}${tail}`);
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
    tool(
      "search_pdf",
      "Find a word or phrase in a PDF (or in every PDF in the workspace when `path` is left out). " +
        "Returns the page number and a snippet for each match. Use it to locate where a topic is " +
        "covered, then read_pdf those pages.",
      {
        query: z.string().describe("Text to find (case-insensitive; a phrase may span lines)"),
        path: z.string().optional().describe("Limit to one PDF (workspace path or file name)"),
      },
      async (args) => {
        try {
          const query = String(args?.query || "").trim();
          if (!query) return text("give a query", true);
          let onlyAbs = null;
          if (args?.path) {
            const found = await findPdf(args.path);
            if (found.error) return text(found.error, true);
            onlyAbs = found.abs;
          }
          const result = await pdfIndex.search(query, { onlyAbs, limit: 40, perFile: 12 });
          if (!result.total) return text(`No matches for "${query}".`);
          const lines = [];
          for (const f of result.files) {
            lines.push(`${f.path} (${f.pageCount} pages)`);
            for (const m of f.matches) lines.push(`  p.${m.page + 1}: ${m.snippet}`);
          }
          return text(`${result.total} match${result.total === 1 ? "" : "es"}${result.truncated ? " (more not shown)" : ""}:\n${lines.join("\n")}`);
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
    tool(
      "exercise",
      "The text of exercises in a worksheet PDF, verbatim, cut out by their headings (\"Aufgabe 3\", " +
        "\"Exercise 2.1\"). Instant. Use it instead of reading or searching the PDF for a task. Without `label` " +
        "you get the list of exercises.",
      {
        label: z.string().optional().describe('e.g. "3", "2.1b", "Aufgabe 4" — several: "1, 3"'),
        path: z.string().optional().describe("the PDF (default: the open document)"),
      },
      async (args) => {
        try {
          const want = String(args?.path || openFile.split(",")[0] || "").trim();
          if (!want) return text("No document is open: give a path.", true);
          const found = await findPdf(want);
          if (found.error) return text(found.error, true);
          const name = rel(found.abs);
          const list = await exercisesOf(pdfIndex, found.abs);
          if (!list.length) return text(`${name}: no exercise headings found — read it with read_pdf.`, true);
          const raw = String(args?.label || "").trim();
          if (!raw) return text(`${name}:\n` + list.map((e) => `- ${e.label} (p. ${e.page})`).join("\n"));
          const nums = raw.split(/[,;]+/).flatMap((p) => mentionedNumbers(/\d/.test(p) && !/[a-z]{3}/i.test(p) ? `Nr. ${p.trim()}` : p));
          const hit = pickExercises(list, nums);
          if (!hit.length) return text(`${name} has no exercise "${raw}". It has: ${list.map((e) => e.label).join(", ")}.`, true);
          return text(formatExercises(name, hit));
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
    tool(
      "list_pdfs",
      "The PDFs in the workspace, with their page counts.",
      {},
      async () => {
        try {
          const all = await pdfIndex.listPdfs();
          if (!all.length) return text("No PDFs in the workspace.");
          const rows = [];
          for (const abs of all.slice(0, 80)) {
            let n = "?";
            try {
              n = String((await pdfIndex.pages(abs)).length);
            } catch {
              /* unreadable: shown with ? */
            }
            rows.push(`- ${rel(abs)} (${n} pages)`);
          }
          return text(rows.join("\n") + (all.length > 80 ? `\n… and ${all.length - 80} more` : ""));
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
    tool(
      "create_pdf",
      "Create a typeset PDF document in the workspace — the way to make ANY document the user asks for " +
        "(a summary, handout, cheat sheet, report, notes, exercise sheet, solution write-up, letter). " +
        "Write only the content as markdown; the layout (fonts, spacing, colours, title block, tables, " +
        "code blocks, page numbers) is applied for you, so do not describe or style it. " +
        "Supported: # headings (the shallowest level used becomes the top section), paragraphs, **bold**, *italic*, " +
        "`code`, links, bullet/numbered/nested/task lists, tables, > callouts, ``` code blocks, --- rules, " +
        "![caption](workspace/image.png) pictures, and maths in LaTeX: $inline$, $$display$$ or " +
        "$$\\begin{aligned}…\\end{aligned}$$. Do not repeat the title as a heading. Not supported: raw LaTeX " +
        "commands outside maths, HTML. One call makes the whole document (about a second or two); no need to preview it. " +
        "Never produce a .md, .txt or .docx file for a document unless the user names that format.",
      {
        path: z.string().describe('Where to save it, e.g. "Notes/Graph algorithms.pdf" (the .pdf is added if missing). Relative to your working folder.'),
        title: z.string().describe("Document title, shown at the top and in the footer"),
        markdown: z.string().describe("The document body in markdown, with LaTeX maths"),
        subtitle: z.string().optional().describe("One line under the title"),
        author: z.string().optional().describe("Leave out unless the user wants a name on it"),
        overwrite: z.boolean().optional().describe("Replace the file if it exists (default: refuse, so nothing of the user's is lost)"),
      },
      async (args) => {
        try {
          let target = String(args?.path || "").trim();
          if (!target) return text("give a path", true);
          if (!/\.pdf$/i.test(target)) target += ".pdf";
          const abs = resolveWrite(path.resolve(cwd, target));
          if (fs.existsSync(abs) && !args?.overwrite) {
            return text(`${rel(abs)} already exists. Choose another name, or pass overwrite=true to replace it.`, true);
          }
          if (!(await engineAvailable())) {
            return text("The PDF engine (tectonic) is not installed on the computer. Tell the user to run `brew install tectonic` on it.", true);
          }
          const resolveImage = (src) => {
            if (!/\.(png|jpe?g|pdf)$/i.test(src) || /^[a-z]+:/i.test(src)) return null;
            for (const base of [cwd, workspace]) {
              try {
                const p = resolvePath(path.resolve(base, decodeURI(src)));
                if (fs.statSync(p).isFile()) return { path: p };
              } catch {
                /* next */
              }
            }
            return null;
          };
          const made = await createPdfDocument({
            outAbs: abs,
            title: args?.title,
            subtitle: args?.subtitle,
            author: args?.author,
            markdown: args?.markdown,
            resolveImage,
          });
          await fsp.mkdir(path.dirname(abs), { recursive: true });
          await writeFileAtomic(abs, made.bytes, realWorkspace);
          pdfIndex.pages(abs).catch(() => {});
          onCreated?.(abs);
          return text(
            `Created ${rel(abs)} — ${made.pages || "?"} page${made.pages === 1 ? "" : "s"}, ` +
              `${Math.max(1, Math.round(made.bytes.length / 1024))} KB, typeset in ${(made.ms / 1000).toFixed(1)} s. ` +
              "It is in the user's explorer. Say its name and what is in it in a sentence; do not paste its content."
          );
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
    tool(
      "split_pdf",
      "Split one document into several new ones, by pages. Each new PDF keeps the user's handwriting, text " +
        "boxes and images of its pages, exactly where they were — the only way to split while keeping the " +
        "handwriting (cutting the PDF with a script loses it, because the ink is not inside the PDF). " +
        "Pages are the document's pages as the user sees them in the app, 1-based, including pages added in " +
        "the app. A page may go into more than one part; pages left out go nowhere. The original is not " +
        "changed. To find where to cut, read_pdf the text first, or look at the pages with the canvas tools.",
      {
        path: z.string().describe("The document to split (workspace path or file name)"),
        parts: z
          .array(
            z.object({
              pages: z.string().describe('Pages of the original for this part: "1-3", "4", "5-7,9"'),
              path: z.string().describe('Where to save it, e.g. "Lecture 2.pdf" — relative to the original\'s folder'),
            })
          )
          .min(1)
          .describe("The new documents, in order"),
        overwrite: z.boolean().optional().describe("Replace files that exist (default: refuse, so nothing is lost)"),
      },
      async (args) => {
        try {
          const found = await findPdf(args?.path);
          if (found.error) return text(found.error, true);
          // Only the user's own documents: the copy kept from a chat attachment has no ink to keep.
          const src = resolveWrite(found.abs);
          const made = await splitDocument({
            workspace,
            realWorkspace,
            docRel: rel(src).split(path.sep).join("/"),
            parts: Array.isArray(args?.parts) ? args.parts : [],
            overwrite: !!args?.overwrite,
            resolveWrite,
          });
          for (const m of made) {
            const abs = path.join(workspace, m.path);
            pdfIndex.pages(abs).catch(() => {});
            onCreated?.(abs);
          }
          return text(
            `Split ${rel(src)} into ${made.length} document${made.length === 1 ? "" : "s"}:\n` +
              made.map((m) => `- ${m.path} (${m.pages} page${m.pages === 1 ? "" : "s"}, ${m.strokes} handwriting strokes)`).join("\n") +
              "\nThey are in the user's explorer and reach the tablet with the next sync. The original is unchanged."
          );
        } catch (e) {
          return text(String(e?.message || e), true);
        }
      }
    ),
  ];
  return createSdkMcpServer({ name: "docs", version: "1.0.0", tools });
}
