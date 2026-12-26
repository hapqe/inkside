package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Merges real ink: two copies of one document (an unthinned and a thinned one work too) with
 * edits made on each side. Needs org.json and android.jar (compile only); see run_sync_merge_test.sh.
 * Args: base slice, a thinned copy of the same content; without them, made-up ink.
 */
public class SyncMergeTest {
    static int failed;
    static final float STRIDE = 842f + DocumentPages.PAGE_GAP;
    static final SyncMerge.Pdf PDF = new SyncMerge.Pdf(595f, 842f, 1);
    static final float DX = SyncMerge.conflictDx(595f);

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        JSONObject base = args.length > 1 ? load(args[0]) : madeUp(1);
        JSONObject thinned = args.length > 1 ? load(args[1]) : madeUp(2);
        int n = base.getJSONArray("strokes").length();
        long t0 = 1_790_000_000_000L;

        SyncMerge.Result r = merge(base, copy(base), copy(thinned));
        check("an unthinned and a thinned copy of the same ink are the same", r.sameAsMine && r.sameAsTheirs && r.conflicts == 0,
                "mine=" + r.sameAsMine + " theirs=" + r.sameAsTheirs + " conflicts=" + r.conflicts);

        JSONObject mine = withStroke(copy(base), 2, 100, 100, 0xFF0000FF);
        JSONObject theirs = withStroke(copy(thinned), 4, 200, 200, 0xFFFF0000);
        r = merge(base, mine, theirs);
        JSONObject out = parse(r.merged);
        check("ink on different pages: both kept, no conflict",
                r.conflicts == 0 && !r.sameAsMine && !r.sameAsTheirs && count(out) == n + 2
                        && has(out, 0xFF0000FF, 100, 2 * STRIDE + 100) && has(out, 0xFFFF0000, 200, 4 * STRIDE + 200),
                "conflicts=" + r.conflicts + " strokes=" + count(out));

        theirs = withStroke(copy(thinned), 2, 300, 300, 0xFFFF0000);
        r = merge(base, mine, theirs);
        out = parse(r.merged);
        JSONObject sc = out.optJSONObject(SyncMerge.CONFLICTS_KEY);
        check("ink on the same page on both: a conflict on that page",
                r.conflicts == 1 && sc != null && sc.getJSONArray("pages").getJSONObject(0).getInt("page") == 2,
                String.valueOf(sc));
        int onPage2 = onPage(base, 2);
        check("...this device's version on the page, the other's beside it",
                has(out, 0xFF0000FF, 100, 2 * STRIDE + 100) && has(out, 0xFFFF0000, 300 + DX, 2 * STRIDE + 300)
                        && count(out) == n + 2 + onPage2,
                "strokes=" + count(out) + " page2=" + onPage2);

        JSONObject prepended = prepend(copy(thinned));
        r = merge(base, mine, prepended);
        out = parse(r.merged);
        check("a page added above on one side, ink on the other: the ink follows its page",
                r.conflicts == 0 && out.getInt("pageCount") == base.getInt("pageCount") + 1
                        && has(out, 0xFF0000FF, 100, 3 * STRIDE + 100) && count(out) == n + 1,
                "conflicts=" + r.conflicts + " pages=" + out.getInt("pageCount"));

        JSONObject erased = erasePage(copy(base), 1);
        int onPage1 = onPage(base, 1);
        r = merge(base, erased, copy(thinned));
        out = parse(r.merged);
        check("erased on one side, untouched on the other: erased (page 1 had " + onPage1 + " strokes)",
                onPage1 > 0 && r.sameAsMine && count(out) == n - onPage1, "strokes=" + count(out));

        JSONObject newPageMine = withStroke(addPage(copy(base)), base.getInt("pageCount"), 50, 50, 0xFF00AA00);
        JSONObject newPageTheirs = withStroke(addPage(copy(thinned)), base.getInt("pageCount"), 60, 60, 0xFFAA00AA);
        r = merge(base, newPageMine, newPageTheirs);
        check("a new page at the end on both: a conflict", r.conflicts == 1, "conflicts=" + r.conflicts);

        r = merge(null, mine, copy(thinned));
        check("without a base, the page that holds all of the other's ink and more is taken",
                r.conflicts == 0 && has(parse(r.merged), 0xFF0000FF, 100, 2 * STRIDE + 100), "conflicts=" + r.conflicts);
        r = merge(null, mine, withStroke(copy(thinned), 2, 300, 300, 0xFFFF0000));
        check("without a base, a page with ink of its own on each side is a conflict", r.conflicts == 1, "conflicts=" + r.conflicts);
        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static SyncMerge.Result merge(JSONObject base, JSONObject mine, JSONObject theirs) throws Exception {
        return SyncMerge.merge(base != null ? bytes(base) : null, bytes(mine), 2, bytes(theirs), 1, PDF);
    }

    /** Six pages of straight lines; every {@code step}th of their points (the ends always stay). */
    static JSONObject madeUp(int step) throws Exception {
        JSONObject o = new JSONObject();
        o.put("documentPath", "r.pdf").put("pageCount", 6).put("strokes", new JSONArray());
        for (int page = 0; page < 6; page++) {
            for (int line = 0; line < 20; line++) {
                java.util.ArrayList<Float> pts = new java.util.ArrayList<>();
                for (int i = 0; i <= 40; i++) {
                    if (i % step != 0 && i != 40) continue;
                    pts.add(60f + i * 5);
                    pts.add(page * STRIDE + 60 + line * 35);
                    pts.add(3f);
                }
                float[] a = new float[pts.size()];
                for (int i = 0; i < a.length; i++) a[i] = pts.get(i);
                o.getJSONArray("strokes").put(new JSONObject().put("color", 0xFF112233)
                        .put("colorName", "ink").put("packed", pack(a)));
            }
        }
        return o;
    }

    static JSONObject load(String path) throws Exception {
        return parse(Files.readAllBytes(Paths.get(path)));
    }

    static JSONObject parse(byte[] b) throws Exception {
        return new JSONObject(new String(b, StandardCharsets.UTF_8));
    }

    static byte[] bytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    static JSONObject copy(JSONObject o) throws Exception {
        return new JSONObject(o.toString());
    }

    static String pack(float[] xyw) {
        ByteBuffer b = ByteBuffer.allocate(xyw.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : xyw) b.putFloat(v);
        return java.util.Base64.getEncoder().encodeToString(b.array());
    }

    static float[] unpack(String s) {
        ByteBuffer b = ByteBuffer.wrap(java.util.Base64.getDecoder().decode(s)).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[b.remaining() / 4];
        for (int i = 0; i < out.length; i++) out[i] = b.getFloat();
        return out;
    }

    static JSONObject withStroke(JSONObject slice, int page, float x, float y, int color) throws Exception {
        float top = page * STRIDE;
        JSONObject s = new JSONObject();
        s.put("color", color);
        s.put("colorName", "test");
        s.put("packed", pack(new float[]{x, top + y, 3, x + 20, top + y + 5, 3, x + 40, top + y, 3}));
        slice.getJSONArray("strokes").put(s);
        return slice;
    }

    static int count(JSONObject slice) throws Exception {
        return slice.getJSONArray("strokes").length();
    }

    static boolean has(JSONObject slice, int color, float x, float y) throws Exception {
        JSONArray a = slice.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            if (s.optInt("color") != color) continue;
            float[] p = unpack(s.getString("packed"));
            if (Math.abs(p[0] - x) < 0.01 && Math.abs(p[1] - y) < 0.05) return true;
        }
        return false;
    }

    static int pageOf(JSONObject s) {
        float[] p = unpack(s.optString("packed"));
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (int i = 1; i < p.length; i += 3) {
            lo = Math.min(lo, p[i]);
            hi = Math.max(hi, p[i]);
        }
        return (int) Math.floor((lo + hi) / 2 / STRIDE);
    }

    static int onPage(JSONObject slice, int page) throws Exception {
        JSONArray a = slice.getJSONArray("strokes");
        int c = 0;
        for (int i = 0; i < a.length(); i++) if (pageOf(a.getJSONObject(i)) == page) c++;
        return c;
    }

    static JSONObject erasePage(JSONObject slice, int page) throws Exception {
        JSONArray a = slice.getJSONArray("strokes"), keep = new JSONArray();
        for (int i = 0; i < a.length(); i++) if (pageOf(a.getJSONObject(i)) != page) keep.put(a.get(i));
        slice.put("strokes", keep);
        return slice;
    }

    static JSONObject addPage(JSONObject slice) throws Exception {
        slice.put("pageCount", slice.getInt("pageCount") + 1);
        return slice;
    }

    /** A blank page added above the first, as prependDocumentPage does: everything moves down. */
    static JSONObject prepend(JSONObject slice) throws Exception {
        JSONArray a = slice.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            float[] p = unpack(s.getString("packed"));
            for (int k = 1; k < p.length; k += 3) p[k] += STRIDE;
            s.put("packed", pack(p));
        }
        for (String key : new String[]{"images", "textFields"}) {
            JSONArray b = slice.optJSONArray(key);
            for (int i = 0; b != null && i < b.length(); i++) {
                JSONObject o = b.getJSONObject(i);
                o.put("cy", o.getDouble("cy") + STRIDE);
            }
        }
        slice.put("pageCount", slice.getInt("pageCount") + 1);
        slice.put("blankPrefix", slice.optInt("blankPrefix", 0) + 1);
        JSONObject looks = slice.optJSONObject("pageLooks");
        if (looks != null) {
            JSONObject moved = new JSONObject();
            for (java.util.Iterator<String> it = looks.keys(); it.hasNext(); ) {
                String k = it.next();
                moved.put(String.valueOf(Integer.parseInt(k) + 1), looks.get(k));
            }
            slice.put("pageLooks", moved);
        }
        return slice;
    }
}
