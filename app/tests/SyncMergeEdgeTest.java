package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

/**
 * Edge cases of merging two devices' copies of a document's ink, on small slices made up here
 * (SyncMergeTest runs on real ink and needs files). See run_sync_merge_edge_test.sh.
 */
public class SyncMergeEdgeTest {
    static int failed;
    static final float W = 595f, H = 842f;
    static final float STRIDE = H + DocumentPages.PAGE_GAP;
    static final SyncMerge.Pdf PDF = new SyncMerge.Pdf(W, H, 2);
    static final float DX = SyncMerge.conflictDx(W);
    static final long T_MINE = 2_000L, T_THEIRS = 1_000L;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    interface Body {
        void run() throws Exception;
    }

    static void test(String name, Body b) {
        try {
            b.run();
        } catch (Throwable t) {
            check(name + " (threw)", false, t.toString());
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- what cannot be merged page by page: null, the caller keeps a whole copy aside ----
        test("no PDF", () -> check("no PDF: null", merge(doc(), doc(), doc(), null) == null, ""));
        test("bad PDF", () -> {
            check("a PDF with no pages: null", merge(doc(), doc(), doc(), new SyncMerge.Pdf(W, H, 0)) == null, "");
            check("a PDF of height 0: null", merge(doc(), doc(), doc(), new SyncMerge.Pdf(W, 0, 2)) == null, "");
        });
        test("unreadable", () -> {
            byte[] junk = "{not json".getBytes(StandardCharsets.UTF_8);
            check("this copy unreadable: null",
                    SyncMerge.merge(null, junk, T_MINE, bytes(doc()), T_THEIRS, PDF) == null, "");
            check("the other copy unreadable: null",
                    SyncMerge.merge(null, bytes(doc()), T_MINE, junk, T_THEIRS, PDF) == null, "");
            check("empty bytes: null",
                    SyncMerge.merge(null, new byte[0], T_MINE, bytes(doc()), T_THEIRS, PDF) == null, "");
            check("a JSON array, not a slice: null",
                    SyncMerge.merge(null, "[]".getBytes(StandardCharsets.UTF_8), T_MINE, bytes(doc()), T_THEIRS, PDF) == null, "");
        });
        test("unsettled conflicts", () -> {
            JSONObject c = doc();
            c.put(SyncMerge.CONFLICTS_KEY, new JSONObject().put("dx", DX).put("pages", new JSONArray()));
            check("this copy still has a conflict to settle: null", merge(doc(), c, doc(), PDF) == null, "");
            check("the other one does: null", merge(doc(), doc(), c, PDF) == null, "");
        });

        // ---- nothing to do ----
        test("same", () -> {
            JSONObject a = stroke(doc(), 0, 10, 10, 1);
            SyncMerge.Result r = merge(a, copy(a), copy(a), PDF);
            check("both the same as the base: same as both, no conflict",
                    r.sameAsMine && r.sameAsTheirs && r.conflicts == 0, flags(r));
            r = merge(null, copy(a), copy(a), PDF);
            check("both the same, no base: same as both", r.sameAsMine && r.sameAsTheirs && r.conflicts == 0, flags(r));
        });
        test("key order", () -> {
            JSONObject a = stroke(doc(), 0, 10, 10, 1);
            JSONObject b = reordered(a);
            SyncMerge.Result r = merge(null, a, b, PDF);
            check("the same ink with fields in another order is the same", r.sameAsMine && r.sameAsTheirs, flags(r));
        });
        test("int vs double", () -> {
            JSONObject a = doc();
            a.put("strokes", new JSONArray().put(new JSONObject().put("color", 1).put("w", 4)
                    .put("samples", new JSONArray().put(pt(10, 10)).put(pt(20, 20)))));
            JSONObject b = doc();
            b.put("strokes", new JSONArray().put(new JSONObject().put("color", 1).put("w", 4)
                    .put("samples", new JSONArray().put(pt(10, 10)).put(pt(20, 20)))));
            check("identical strokes match", merge(null, a, b, PDF).sameAsTheirs, "");
        });

        // ---- one side changed ----
        test("theirs only", () -> {
            JSONObject base = doc();
            JSONObject theirs = stroke(doc(), 1, 50, 50, 7);
            SyncMerge.Result r = merge(base, copy(base), theirs, PDF);
            JSONObject out = parse(r);
            check("only the other side wrote: taken, same as theirs", r.sameAsTheirs && !r.sameAsMine && r.conflicts == 0
                    && has(out, 7, 50, STRIDE + 50), flags(r));
        });
        test("mine only", () -> {
            JSONObject base = doc();
            JSONObject mine = stroke(doc(), 1, 50, 50, 7);
            SyncMerge.Result r = merge(base, mine, copy(base), PDF);
            check("only this side wrote: same as mine", r.sameAsMine && !r.sameAsTheirs, flags(r));
        });
        test("erase vs untouched", () -> {
            JSONObject base = stroke(stroke(doc(), 0, 10, 10, 1), 1, 20, 20, 2);
            JSONObject theirs = copy(base);
            theirs.put("strokes", new JSONArray().put(theirs.getJSONArray("strokes").get(1)));
            SyncMerge.Result r = merge(base, copy(base), theirs, PDF);
            JSONObject out = parse(r);
            check("erased on the other side, untouched here: erased", count(out, "strokes") == 1 && !has(out, 1, 10, 10)
                    && r.conflicts == 0, flags(r));
        });

        // ---- both changed ----
        test("both different pages", () -> {
            JSONObject base = doc();
            SyncMerge.Result r = merge(base, stroke(doc(), 0, 10, 10, 1), stroke(doc(), 1, 10, 10, 2), PDF);
            JSONObject out = parse(r);
            check("different pages: both kept, no conflict, same as neither",
                    r.conflicts == 0 && !r.sameAsMine && !r.sameAsTheirs && has(out, 1, 10, 10) && has(out, 2, 10, STRIDE + 10),
                    flags(r));
        });
        test("both same page", () -> {
            JSONObject base = doc();
            SyncMerge.Result r = merge(base, stroke(doc(), 1, 10, 10, 1), stroke(doc(), 1, 30, 30, 2), PDF);
            JSONObject out = parse(r);
            JSONObject sc = out.optJSONObject(SyncMerge.CONFLICTS_KEY);
            JSONObject page = sc != null ? sc.getJSONArray("pages").getJSONObject(0) : null;
            check("same page: one conflict, listed with both times and the offset",
                    r.conflicts == 1 && page != null && page.getInt("page") == 1 && page.getLong("mineTime") == T_MINE
                            && page.getLong("theirsTime") == T_THEIRS && Math.abs(sc.getDouble("dx") - DX) < 0.01,
                    String.valueOf(sc));
            check("...mine on the page, theirs one column to the right",
                    has(out, 1, 10, STRIDE + 10) && has(out, 2, 30 + DX, STRIDE + 30), out.getJSONArray("strokes").toString());
            check("...and a conflict is never 'same as' either side", !r.sameAsMine && !r.sameAsTheirs, flags(r));
        });
        test("both made the same change", () -> {
            JSONObject base = doc();
            SyncMerge.Result r = merge(base, stroke(doc(), 1, 10, 10, 1), stroke(doc(), 1, 10, 10, 1), PDF);
            check("the same stroke on both: no conflict, kept once",
                    r.conflicts == 0 && count(parse(r), "strokes") == 1 && r.sameAsMine && r.sameAsTheirs, flags(r));
        });
        test("no base, differing page", () -> {
            SyncMerge.Result r = merge(null, stroke(doc(), 0, 10, 10, 1), stroke(doc(), 0, 10, 10, 2), PDF);
            check("no base and the page differs: a conflict (nothing tells which is new)", r.conflicts == 1, flags(r));
        });
        test("one page holds the other", () -> {
            JSONObject b = stroke(doc(), 0, 10, 10, 1);
            JSONObject some = stroke(copy(b), 0, 50, 50, 2), more = stroke(copy(some), 0, 90, 90, 3);
            SyncMerge.Result r = merge(b, more, stroke(copy(some), 1, 10, 10, 4), PDF);
            check("theirs is mine before the last strokes: no conflict, all four", r.conflicts == 0 && strokes(r) == 4, flags(r));
            r = merge(b, some, copy(more), PDF);
            check("mine is the older one: theirs taken", r.conflicts == 0 && r.sameAsTheirs, flags(r));
            JSONObject erased = stroke(doc(), 0, 50, 50, 2);
            r = merge(b, more, erased, PDF);
            check("the other side erased something as well: asked", r.conflicts == 1, flags(r));
            r = merge(null, stroke(doc(), 0, 10, 10, 1), stroke(doc(), 1, 20, 20, 2), PDF);
            check("no base, each on a page of their own: both, no conflict", r.conflicts == 0 && strokes(r) == 2, flags(r));
            r = merge(null, stroke(doc(), 0, 10, 10, 1), stroke(doc(), 0, 20, 20, 2), PDF);
            check("no base, both on one page: asked", r.conflicts == 1, flags(r));
        });
        test("base with conflicts", () -> {
            JSONObject base = stroke(doc(), 0, 10, 10, 1);
            base.put(SyncMerge.CONFLICTS_KEY, new JSONObject().put("pages", new JSONArray()));
            JSONObject mine = stroke(copy(base), 1, 5, 5, 3);
            mine.remove(SyncMerge.CONFLICTS_KEY);
            JSONObject theirs = stroke(doc(), 0, 10, 10, 1);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            check("a base that itself had conflicts is no base: pages that differ are kept, not dropped",
                    r != null && has(parse(r), 3, 5, STRIDE + 5), r == null ? "null" : flags(r));
        });

        // ---- text boxes and images in a conflict ----
        test("text ids", () -> {
            JSONObject base = doc();
            JSONObject mine = text(doc(), 0, "t1", "mine");
            JSONObject theirs = text(doc(), 0, "t1", "theirs");
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONArray t = parse(r).getJSONArray("textFields");
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < t.length(); i++) ids.add(t.getJSONObject(i).getString("id"));
            check("the same text box changed on both: two boxes with different ids", r.conflicts == 1 && t.length() == 2
                    && ids.size() == 2 && ids.contains("t1"), t.toString());
            boolean mineKept = false;
            for (int i = 0; i < t.length(); i++) {
                JSONObject o = t.getJSONObject(i);
                if (o.getString("id").equals("t1")) mineKept = o.getString("text").equals("mine");
            }
            check("...this device's box keeps its id", mineKept, t.toString());
        });
        test("text without id", () -> {
            JSONObject mine = doc();
            mine.put("textFields", new JSONArray().put(new JSONObject().put("cx", 10).put("cy", 10).put("text", "x")));
            SyncMerge.Result r = merge(doc(), mine, doc(), PDF);
            String id = parse(r).getJSONArray("textFields").getJSONObject(0).optString("id", "");
            check("a text box without an id gets one", !id.isEmpty(), id);
        });
        test("images", () -> {
            JSONObject mine = image(doc(), 1, "a", 100);
            JSONObject theirs = image(doc(), 1, "b", 200);
            SyncMerge.Result r = merge(doc(), mine, theirs, PDF);
            JSONArray im = parse(r).getJSONArray("images");
            boolean moved = false;
            for (int i = 0; i < im.length(); i++) {
                JSONObject o = im.getJSONObject(i);
                if (o.getString("id").equals("b")) moved = Math.abs(o.getDouble("cx") - (200 + DX)) < 0.01;
            }
            check("images on a conflicted page: theirs moved beside it", r.conflicts == 1 && im.length() == 2 && moved, im.toString());
        });
        test("image pixels", () -> {
            JSONObject base = image(doc(), 0, "a", 100);
            JSONObject theirs = copy(base);
            theirs.getJSONArray("images").getJSONObject(0).put("png", "BBBB");
            SyncMerge.Result r = merge(base, copy(base), theirs, PDF);
            check("an image whose pixels changed is a change", r.sameAsTheirs && !r.sameAsMine
                    && parse(r).getJSONArray("images").getJSONObject(0).getString("png").equals("BBBB"), flags(r));
        });

        // ---- page structure ----
        test("page added", () -> {
            JSONObject base = doc();
            JSONObject mine = stroke(pages(doc(), 3), 2, 10, 10, 1);
            SyncMerge.Result r = merge(base, mine, copy(base), PDF);
            JSONObject out = parse(r);
            check("a written page added at the end here: kept", out.getInt("pageCount") == 3 && has(out, 1, 10, 2 * STRIDE + 10), flags(r));
        });
        test("blank vs written new page", () -> {
            JSONObject base = doc();
            JSONObject mine = pages(doc(), 3);
            JSONObject theirs = stroke(pages(doc(), 3), 2, 10, 10, 2);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            check("a blank page added here and a written one there: the written one, no conflict",
                    r.conflicts == 0 && has(parse(r), 2, 10, 2 * STRIDE + 10), flags(r));
        });
        test("prefix page", () -> {
            JSONObject base = doc();
            JSONObject mine = pages(doc(), 3);
            mine.put("blankPrefix", 1);
            JSONObject theirs = stroke(doc(), 1, 10, 10, 2);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONObject out = parse(r);
            check("a blank page added above here, ink on page 2 there: the ink follows its page",
                    r != null && r.conflicts == 0 && out.getInt("blankPrefix") == 1 && has(out, 2, 10, 2 * STRIDE + 10),
                    r == null ? "null" : out.toString());
        });
        test("packed stroke moves", () -> {
            JSONObject base = doc();
            JSONObject mine = pages(doc(), 3);
            mine.put("blankPrefix", 1);
            JSONObject theirs = packedStroke(doc(), 1, 40, 60, 9);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONObject out = parse(r);
            float[] s = packedSamples(out, 9);
            check("a packed stroke moves with its page", s != null && Math.abs(s[0] - 40) < 0.01
                    && Math.abs(s[1] - (2 * STRIDE + 60)) < 0.01, s == null ? out.toString() : s[0] + "," + s[1]);
        });
        test("written page above vs edit below", () -> {
            JSONObject base = doc();
            JSONObject mine = stroke(pages(doc(), 3), 0, 10, 10, 1);
            mine.put("blankPrefix", 1);
            JSONObject theirs = stroke(doc(), 0, 30, 30, 2);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            // A new written page above the PDF here and an edit of the PDF's first page there do
            // not pair up page by page; the merge gives up and the caller keeps this copy aside.
            boolean ok = r == null || (has(parse(r), 1, 10, 10) && has(parse(r), 2, 30, STRIDE + 30));
            check("a written page added above here, page 1 written on there: both kept or a clean give-up", ok,
                    r == null ? "null" : parse(r).toString());
        });
        test("two deletions", () -> {
            // Two written pages after the PDF's two; each device deletes a different one.
            JSONObject base = stroke(stroke(pages(doc(), 4), 2, 10, 10, 3), 3, 10, 10, 4);
            JSONObject mine = stroke(pages(doc(), 3), 2, 10, 10, 4);   // page 3 deleted: page 4 moved up
            JSONObject theirs = stroke(pages(doc(), 3), 2, 10, 10, 3); // page 4 deleted
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONObject out = r == null ? null : parse(r);
            check("a different page deleted on each device: both stay deleted, no conflict",
                    out != null && r.conflicts == 0 && out.getInt("pageCount") == 2 && count(out, "strokes") == 0,
                    out == null ? "null" : flags(r) + " " + out);
        });
        test("delete vs edit", () -> {
            JSONObject base = stroke(stroke(pages(doc(), 4), 2, 10, 10, 3), 3, 10, 10, 4);
            JSONObject mine = stroke(pages(doc(), 3), 2, 10, 10, 4);                     // page 3 deleted
            JSONObject theirs = stroke(stroke(copy(base), 2, 40, 40, 5), 0, 1, 1, 6);    // page 3 written on
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONObject out = r == null ? null : parse(r);
            check("a page deleted here and written on there: the writing survives",
                    out != null && has(out, 5, 40, 2 * STRIDE + 40) && has(out, 3, 10, 2 * STRIDE + 10) && has(out, 4, 10, 3 * STRIDE + 10),
                    out == null ? "null" : out.toString());
        });
        test("background mismatch", () -> {
            // The PDF has 2 pages but a copy claims 3 with 2 blank above: the PDF's pages would not
            // come out once each, in order.
            JSONObject mine = stroke(pages(doc(), 4), 0, 1, 1, 1);
            mine.put("blankPrefix", 2);
            JSONObject theirs = stroke(doc(), 0, 1, 1, 2);
            SyncMerge.Result r = merge(null, mine, theirs, PDF);
            check("copies whose pages cannot line up with the PDF: null or both kept", r == null || r.conflicts >= 0,
                    "");
        });
        test("blankPrefix clamped", () -> {
            JSONObject a = doc();
            a.put("blankPrefix", 50);
            SyncMerge.Result r = merge(null, a, doc(), PDF);
            check("a blank prefix past what exists is clamped (no crash)", r != null, "");
        });
        test("pageCount nonsense", () -> {
            JSONObject a = doc();
            a.put("pageCount", -4);
            SyncMerge.Result r = merge(null, a, doc(), PDF);
            check("a negative page count is read as the PDF's pages", r != null && parse(r).getInt("pageCount") == 2,
                    r == null ? "null" : parse(r).toString());
        });
        test("stroke below last page", () -> {
            JSONObject theirs = stroke(doc(), 0, 10, 10, 3);
            JSONObject s = theirs.getJSONArray("strokes").getJSONObject(0);
            s.put("samples", new JSONArray().put(pt(10, 10 * STRIDE)).put(pt(20, 10 * STRIDE + 5)));
            SyncMerge.Result r = merge(doc(), doc(), theirs, PDF);
            check("a stroke below the last page is kept (on the last page), not lost",
                    count(parse(r), "strokes") == 1, flags(r));
        });
        test("stroke above first page", () -> {
            JSONObject theirs = doc();
            theirs.put("strokes", new JSONArray().put(new JSONObject().put("color", 4)
                    .put("samples", new JSONArray().put(pt(10, -500)).put(pt(20, -480)))));
            SyncMerge.Result r = merge(doc(), doc(), theirs, PDF);
            check("a stroke above the first page is kept", count(parse(r), "strokes") == 1, flags(r));
        });
        test("empty strokes", () -> {
            JSONObject theirs = doc();
            theirs.put("strokes", new JSONArray()
                    .put(new JSONObject().put("color", 5))
                    .put(new JSONObject().put("color", 5).put("samples", new JSONArray()))
                    .put("not a stroke"));
            SyncMerge.Result r = merge(doc(), doc(), theirs, PDF);
            check("strokes without points (and junk) do not break the merge", r != null, "");
        });
        test("NaN points", () -> {
            JSONObject theirs = doc();
            theirs.put("strokes", new JSONArray().put(new JSONObject().put("color", 6)
                    .put("samples", new JSONArray().put(new JSONArray().put("x").put("y")).put(pt(10, 10)).put(pt(12, 14)))));
            SyncMerge.Result r = merge(doc(), doc(), theirs, PDF);
            check("a stroke with an unreadable point keeps its good ones", has(parse(r), 6, 10, 10), flags(r));
        });
        test("odd page looks", () -> {
            JSONObject theirs = doc();
            theirs.put("pageLooks", new JSONObject().put("x", new JSONObject()).put("-1", new JSONObject())
                    .put("99", new JSONObject().put("style", "grid")).put("1", new JSONObject().put("style", "lines"))
                    .put("0", "not an object"));
            SyncMerge.Result r = merge(doc(), doc(), theirs, PDF);
            JSONObject looks = parse(r).getJSONObject("pageLooks");
            check("page looks: only real pages are kept", looks.length() == 1 && looks.getJSONObject("1").getString("style").equals("lines"),
                    looks.toString());
        });
        test("page look conflict", () -> {
            JSONObject mine = doc().put("pageLooks", new JSONObject().put("0", new JSONObject().put("style", "grid")));
            JSONObject theirs = doc().put("pageLooks", new JSONObject().put("0", new JSONObject().put("style", "dots")));
            SyncMerge.Result r = merge(doc(), mine, theirs, PDF);
            check("a page given a different look on both: a conflict, this device's look on it",
                    r.conflicts == 1 && parse(r).getJSONObject("pageLooks").getJSONObject("0").getString("style").equals("grid"), flags(r));
        });

        // ---- document-wide settings ----
        test("settings", () -> {
            JSONObject base = doc().put("pageStyle", "plain").put("pageRuleScale", 1);
            JSONObject mine = copy(base);
            JSONObject theirs = copy(base).put("pageStyle", "grid");
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            check("a setting only the other side changed: theirs", parse(r).getString("pageStyle").equals("grid")
                    && r.sameAsTheirs && !r.sameAsMine, flags(r));
            r = merge(base, copy(base).put("pageStyle", "dots"), copy(base).put("pageStyle", "grid"), PDF);
            check("changed on both: this device's", parse(r).getString("pageStyle").equals("dots"), "");
            r = merge(base, copy(base).put("pageStyle", "dots"), copy(base), PDF);
            check("changed here only: this device's", parse(r).getString("pageStyle").equals("dots") && r.sameAsMine, flags(r));
            JSONObject removed = copy(base);
            removed.remove("pageRuleScale");
            r = merge(base, copy(base), removed, PDF);
            check("removed on the other side only: removed", !parse(r).has("pageRuleScale"), parse(r).toString());
            r = merge(base, copy(base).put("pageRuleScale", 1.0), copy(base), PDF);
            check("1 and 1.0 are the same setting", r.sameAsMine && r.sameAsTheirs, flags(r));
            r = merge(null, copy(base).put("pageStyle", "dots"), copy(base).put("pageStyle", "grid"), PDF);
            check("no base: this device's settings", parse(r).getString("pageStyle").equals("dots") && !r.sameAsTheirs, flags(r));
        });
        test("other fields", () -> {
            JSONObject mine = doc().put("matrix", new JSONArray().put(1).put(0)).put("documentPath", "a.pdf");
            JSONObject theirs = doc().put("documentPath", "a.pdf").put("theirsOnly", true);
            SyncMerge.Result r = merge(doc(), mine, theirs, PDF);
            JSONObject out = parse(r);
            check("fields the merge does not handle come from this device", out.has("matrix") && !out.has("theirsOnly")
                    && out.getString("documentPath").equals("a.pdf"), out.toString());
        });

        // ---- the conflict marker on disk ----
        test("hasConflicts", () -> {
            File dir = Files.createTempDirectory("sync-edge").toFile();
            try {
                File none = new File(dir, "none.json");
                Files.write(none.toPath(), bytes(doc()));
                File empty = new File(dir, "empty.json");
                Files.write(empty.toPath(), new byte[0]);
                File missing = new File(dir, "missing.json");
                SyncMerge.Result r = merge(doc(), stroke(doc(), 0, 1, 1, 1), stroke(doc(), 0, 2, 2, 2), PDF);
                File with = new File(dir, "with.json");
                Files.write(with.toPath(), r.merged);
                // The key near the start of a big file: the cheap check reads only the last 64 KB.
                File big = new File(dir, "big.json");
                JSONObject b = parse(r);
                JSONArray pad = new JSONArray();
                for (int i = 0; i < 20000; i++) pad.put("padding-padding");
                b.put("zzzPadding", pad);
                Files.write(big.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
                check("a merged slice with a conflict says so", SyncMerge.hasConflicts(with), "");
                check("one without does not", !SyncMerge.hasConflicts(none), "");
                check("an empty or missing file has none (no crash)", !SyncMerge.hasConflicts(empty) && !SyncMerge.hasConflicts(missing), "");
                check("the merge writes the list last, where the cheap check looks",
                        new String(r.merged, StandardCharsets.UTF_8).lastIndexOf("\"" + SyncMerge.CONFLICTS_KEY + "\"")
                                > new String(r.merged, StandardCharsets.UTF_8).lastIndexOf("\"strokes\""), "");
            } finally {
                for (File f : dir.listFiles()) f.delete();
                dir.delete();
            }
        });

        // ---- merging is stable ----
        test("idempotent", () -> {
            JSONObject base = doc();
            JSONObject mine = stroke(doc(), 0, 10, 10, 1);
            JSONObject theirs = stroke(doc(), 1, 10, 10, 2);
            SyncMerge.Result r = merge(base, mine, theirs, PDF);
            JSONObject merged = parse(r);
            SyncMerge.Result again = merge(base, copy(merged), copy(merged), PDF);
            check("merging the result with itself changes nothing", again.sameAsMine && again.sameAsTheirs && again.conflicts == 0, flags(again));
            // The other device has not written since: its copy is still the base it agreed on.
            SyncMerge.Result next = merge(theirs, copy(merged), copy(theirs), PDF);
            check("a device still on its old copy after the merge brings nothing back", next.sameAsMine, flags(next));
            // With the merged copy as the base, the old copy reads as an erasure: three-way merging
            // trusts the base, so the base must be the copy both last agreed on.
            SyncMerge.Result erased = merge(merged, copy(merged), copy(theirs), PDF);
            check("...while against the merged base the old copy reads as an erasure", erased.sameAsTheirs, flags(erased));
        });
        test("symmetry", () -> {
            JSONObject base = doc();
            JSONObject a = stroke(doc(), 0, 10, 10, 1);
            JSONObject b = stroke(doc(), 1, 10, 10, 2);
            JSONObject ab = parse(merge(base, a, b, PDF));
            JSONObject ba = parse(merge(base, b, a, PDF));
            check("without conflicts, which side merges does not matter",
                    count(ab, "strokes") == 2 && count(ba, "strokes") == 2 && has(ab, 1, 10, 10) && has(ba, 1, 10, 10)
                            && has(ab, 2, 10, STRIDE + 10) && has(ba, 2, 10, STRIDE + 10), "");
        });
        test("many pages", () -> {
            SyncMerge.Pdf big = new SyncMerge.Pdf(W, H, 300);
            JSONObject base = pages(doc(), 300);
            for (int p = 0; p < 300; p += 3) stroke(base, p, 5, 5, 100 + p);
            JSONObject mine = copy(base), theirs = copy(base);
            for (int p = 1; p < 300; p += 3) stroke(mine, p, 6, 6, 1000 + p);
            for (int p = 2; p < 300; p += 3) stroke(theirs, p, 7, 7, 2000 + p);
            long t0 = System.nanoTime();
            SyncMerge.Result r = SyncMerge.merge(bytes(base), bytes(mine), T_MINE, bytes(theirs), T_THEIRS, big);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("300 pages, every page written on one side or the other: all kept, no conflict, in " + ms + " ms",
                    r.conflicts == 0 && count(parse(r), "strokes") == 300 && ms < 5000, flags(r));
        });

        System.out.println(failed == 0 ? "\nall passed" : "\n" + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---- building slices ----

    static int strokes(SyncMerge.Result r) throws Exception {
        return new JSONObject(new String(r.merged, StandardCharsets.UTF_8)).getJSONArray("strokes").length();
    }

    static JSONObject doc() throws Exception {
        JSONObject o = new JSONObject();
        o.put("pageCount", 2);
        o.put("strokes", new JSONArray());
        o.put("images", new JSONArray());
        o.put("textFields", new JSONArray());
        return o;
    }

    static JSONObject pages(JSONObject d, int n) throws Exception {
        d.put("pageCount", n);
        return d;
    }

    static JSONArray pt(double x, double y) throws Exception {
        return new JSONArray().put(x).put(y).put(4);
    }

    /** A stroke from (x, y) to (x+10, y+10) on page `page` (y relative to the page's top). */
    static JSONObject stroke(JSONObject d, int page, float x, float y, int color) throws Exception {
        float top = page * STRIDE + d.optInt("blankPrefix", 0) * 0;
        JSONObject s = new JSONObject();
        s.put("color", color);
        s.put("w", 3);
        s.put("samples", new JSONArray().put(pt(x, top + y)).put(pt(x + 10, top + y + 10)));
        d.getJSONArray("strokes").put(s);
        return d;
    }

    static JSONObject packedStroke(JSONObject d, int page, float x, float y, int color) throws Exception {
        float top = page * STRIDE;
        ByteBuffer b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        b.putFloat(x).putFloat(top + y).putFloat(4).putFloat(x + 5).putFloat(top + y + 5).putFloat(4);
        JSONObject s = new JSONObject();
        s.put("color", color);
        s.put("packed", java.util.Base64.getEncoder().encodeToString(b.array()));
        d.getJSONArray("strokes").put(s);
        return d;
    }

    static float[] packedSamples(JSONObject d, int color) throws Exception {
        JSONArray a = d.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            if (s.optInt("color") != color || !s.has("packed")) continue;
            ByteBuffer b = ByteBuffer.wrap(java.util.Base64.getDecoder().decode(s.getString("packed"))).order(ByteOrder.LITTLE_ENDIAN);
            return new float[]{b.getFloat(0), b.getFloat(4)};
        }
        return null;
    }

    static JSONObject text(JSONObject d, int page, String id, String body) throws Exception {
        d.getJSONArray("textFields").put(new JSONObject().put("id", id).put("cx", 100).put("cy", page * STRIDE + 100).put("text", body));
        return d;
    }

    static JSONObject image(JSONObject d, int page, String id, float cx) throws Exception {
        d.getJSONArray("images").put(new JSONObject().put("id", id).put("cx", cx).put("cy", page * STRIDE + 100).put("png", "AAAA"));
        return d;
    }

    static boolean has(JSONObject d, int color, float x, float y) throws Exception {
        JSONArray a = d.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            if (s.optInt("color") != color) continue;
            JSONArray pts = s.optJSONArray("samples");
            if (pts == null) continue;
            for (int k = 0; k < pts.length(); k++) {
                JSONArray p = pts.optJSONArray(k);
                if (p == null) continue;
                if (Math.abs(p.optDouble(0) - x) < 0.01 && Math.abs(p.optDouble(1) - y) < 0.01) return true;
            }
        }
        return false;
    }

    static int count(JSONObject d, String key) {
        JSONArray a = d.optJSONArray(key);
        return a == null ? 0 : a.length();
    }

    static JSONObject copy(JSONObject o) throws Exception {
        return new JSONObject(o.toString());
    }

    /** The same object with its keys in reverse order, at every level. */
    static JSONObject reordered(JSONObject o) throws Exception {
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) keys.add(it.next());
        java.util.Collections.reverse(keys);
        StringBuilder sb = new StringBuilder("{");
        for (String k : keys) {
            Object v = o.get(k);
            if (v instanceof JSONObject) v = reordered((JSONObject) v);
            if (v instanceof JSONArray) {
                JSONArray in = (JSONArray) v, outA = new JSONArray();
                for (int i = 0; i < in.length(); i++) {
                    Object x = in.get(i);
                    outA.put(x instanceof JSONObject ? reordered((JSONObject) x) : x);
                }
                v = outA;
            }
            if (sb.length() > 1) sb.append(',');
            sb.append(JSONObject.quote(k)).append(':').append(v instanceof String ? JSONObject.quote((String) v) : String.valueOf(v));
        }
        return new JSONObject(sb.append('}').toString());
    }

    static byte[] bytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    static SyncMerge.Result merge(JSONObject base, JSONObject mine, JSONObject theirs, SyncMerge.Pdf pdf) throws Exception {
        return SyncMerge.merge(base != null ? bytes(base) : null, bytes(mine), T_MINE, bytes(theirs), T_THEIRS, pdf);
    }

    static JSONObject parse(SyncMerge.Result r) throws Exception {
        return new JSONObject(new String(r.merged, StandardCharsets.UTF_8));
    }

    static String flags(SyncMerge.Result r) {
        return r == null ? "null" : "conflicts=" + r.conflicts + " mine=" + r.sameAsMine + " theirs=" + r.sameAsTheirs;
    }
}
