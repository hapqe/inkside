package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

/** Run: run_ink_append_test.sh (needs a build first). */
public class InkAppendTest {
    static int failed;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    /** One stroke, a horizontal line, w mm wide, at y mm. */
    static JSONArray line(double x, double y, double w) throws Exception {
        return new JSONArray().put(new JSONArray().put(new JSONArray().put(x).put(y)).put(new JSONArray().put(x + w).put(y)));
    }

    static float[] samples(JSONObject stroke) {
        byte[] raw = android.util.Base64.decode(stroke.optString("packed"), android.util.Base64.NO_WRAP);
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[raw.length / 4];
        for (int i = 0; i < out.length; i++) out[i] = b.getFloat();
        return out;
    }

    public static void main(String[] args) throws Exception {
        final float W = 595f, H = 842f, STRIDE = H + DocumentPages.PAGE_GAP;

        // An empty page: the writing starts at the top left margin, at the size it had on paper.
        InkAppend.Placed p = InkAppend.place(line(100, 50, 40), 1f, W, H, 1, Float.NaN, 0xFF000000, "black");
        float[] s = samples(p.strokes.getJSONObject(0));
        check("one stroke placed", p.count == 1 && p.page == 0 && p.pagesNeeded == 1);
        check("starts at the left margin", Math.abs(s[0] - W * 0.08f) < 0.01f);
        check("starts at the top margin", Math.abs(s[1] - W * 0.08f) < 0.01f);
        check("40 mm stay 40 mm (1 mm = 72/25.4 pt)", Math.abs((s[3] - s[0]) - 40 * InkAppend.PT_PER_MM) < 0.01f);
        check("colour kept", p.strokes.getJSONObject(0).getInt("color") == 0xFF000000);

        // Below existing ink.
        p = InkAppend.place(line(0, 0, 40), 1f, W, H, 1, 300f, 0xFF4C8DFF, "blue");
        s = samples(p.strokes.getJSONObject(0));
        check("under the last ink", s[1] > 300f && s[1] < 300f + H * 0.05f);

        // Ink right down at the page's end: the next page, adding it when the document has one.
        p = InkAppend.place(line(0, 0, 40), 1f, W, H, 1, H - 20f, 0xFF4C8DFF, "blue");
        s = samples(p.strokes.getJSONObject(0));
        check("no room: top of the next page", p.page == 1 && s[1] >= STRIDE && p.pagesNeeded == 2);
        p = InkAppend.place(line(0, 0, 40), 1f, W, H, 3, H - 20f, 0xFF4C8DFF, "blue");
        check("next page exists: no page added", p.page == 1 && p.pagesNeeded == 3);

        // A page of its own: after the last page, at its top, whatever ink there is.
        p = InkAppend.place(line(0, 0, 40), 1f, W, H, 2, 100f, 0xFF4C8DFF, "blue", true);
        s = samples(p.strokes.getJSONObject(0));
        check("new page: after the last one", p.page == 2 && p.pagesNeeded == 3);
        check("new page: at its top margin", Math.abs(s[1] - (2 * STRIDE + W * 0.08f)) < 0.01f);
        p = InkAppend.place(line(0, 0, 40), 1f, W, H, 1, Float.NaN, 0xFF4C8DFF, "blue", true);
        check("new page even when the document has no ink", p.page == 1 && p.pagesNeeded == 2);

        // Too wide for the page: shrunk to fit.
        p = InkAppend.place(line(0, 0, 400), 1f, W, H, 1, Float.NaN, 0xFF4C8DFF, "blue");
        s = samples(p.strokes.getJSONObject(0));
        check("wider than the page: fitted", s[3] <= W - W * 0.08f + 0.01f && s[3] > s[0]);

        // Several strokes keep their distances.
        JSONArray two = new JSONArray().put(line(10, 10, 20).get(0)).put(line(10, 30, 20).get(0));
        p = InkAppend.place(two, 2f, W, H, 1, Float.NaN, 0xFF4C8DFF, "blue");
        float[] a = samples(p.strokes.getJSONObject(0)), b = samples(p.strokes.getJSONObject(1));
        check("two strokes: 20 mm apart at double size", Math.abs((b[1] - a[1]) - 20 * 2 * InkAppend.PT_PER_MM) < 0.01f);

        // Nothing to place.
        check("no strokes: nothing", InkAppend.place(new JSONArray(), 1f, W, H, 1, Float.NaN, 0, "x") == null);
        check("junk points: nothing", InkAppend.place(new JSONArray().put(new JSONArray().put("a")), 1f, W, H, 1, Float.NaN, 0, "x") == null);

        // Lowest ink of a saved slice.
        JSONArray saved = new JSONArray().put(p.strokes.getJSONObject(0)).put(p.strokes.getJSONObject(1));
        float bottom = InkAppend.bottomOf(saved);
        check("bottom of a slice's strokes", Math.abs(bottom - b[1]) < 0.01f);
        check("bottom of none", Float.isNaN(InkAppend.bottomOf(new JSONArray())));

        // Into a slice.
        JSONObject slice = new JSONObject().put("pageCount", 1);
        InkAppend.Placed far = InkAppend.place(line(0, 0, 40), 1f, W, H, 1, H - 20f, 0xFF4C8DFF, "blue");
        InkAppend.appendToSlice(slice, far);
        check("slice gets the strokes and the page", slice.getJSONArray("strokes").length() == 1 && slice.getInt("pageCount") == 2);

        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
