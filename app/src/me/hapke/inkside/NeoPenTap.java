package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Double taps of the Neo smartpen on paper ({@link NeoPenMagic}): which dots among its strokes
 * are one, and what writing lies under it. No Android in here, so tests run it on the computer.
 *
 * <p>Two dots close together are also an ä, a colon or a "..", so a double tap is two dots (or
 * more: a hasty third) at one spot, after a pause in the writing and with a moment's quiet after
 * them. In 6900 strokes of ordinary lecture notes that leaves four. Times are the pen's own
 * clock at the start of a stroke; when a stroke arrives here says little about when it was made.
 */
final class NeoPenTap {
    private NeoPenTap() {}

    /** A dot: a stroke no larger than this (mm). */
    static final float DOT_MM = 1.6f;
    /** The dots of one double tap lie this close together (mm). */
    static final float SPOT_MM = 2f;
    /** From one dot of a tap to the next (ms, start to start). */
    static final long GAP_MIN_MS = 60, GAP_MAX_MS = 600;
    /** From the last stroke before to the first dot, and from the last dot to the next stroke (ms). */
    static final long PAUSE_MS = 900, QUIET_MS = 800;

    static final class Tap {
        /** Its dots, as handed over by the NeoPen app. */
        final List<JSONObject> dots = new ArrayList<>();
        /** The Ncode page, and where on it (mm). */
        String page;
        float x, y;
        /** When (pen clock, ms). */
        long at;
    }

    static final class Scan {
        final List<Tap> taps = new ArrayList<>();
        /** Everything up to this stroke is decided; what comes after may be half a double tap. */
        long upTo;
        /** Start and page of the last decided stroke: the pause before the next one counts from it. */
        long lastStart;
        String lastPage;
        /** Dots at the end wait for {@link #QUIET_MS} to pass. */
        boolean held;
    }

    /**
     * @param strokes   {@code {seq, pg, s, p}} in the order written
     * @param upTo      the last stroke before them
     * @param lastStart start and page of that stroke (page null: there was none)
     * @param settled   nothing came after the last of them for {@link #QUIET_MS}
     */
    static Scan scan(JSONArray strokes, long upTo, long lastStart, String lastPage, boolean settled) {
        Scan out = new Scan();
        out.upTo = upTo;
        out.lastStart = lastStart;
        out.lastPage = lastPage;
        int n = strokes.length();
        for (int i = 0; i < n; ) {
            JSONObject a = strokes.optJSONObject(i);
            int next = i + 1;
            float[] spot = a == null ? null : dot(a);
            if (spot != null && paused(out, a)) {
                int j = i + 1;
                while (j < n && follows(strokes.optJSONObject(j - 1), strokes.optJSONObject(j), spot)) j++;
                if (j == n && !settled) {
                    out.held = true;
                    return out;
                }
                if (j - i >= 2 && (j == n || quiet(strokes.optJSONObject(j - 1), strokes.optJSONObject(j)))) {
                    Tap t = new Tap();
                    t.page = a.optString("pg", "");
                    t.at = a.optLong("s", 0);
                    t.x = spot[0];
                    t.y = spot[1];
                    for (int k = i; k < j; k++) t.dots.add(strokes.optJSONObject(k));
                    out.taps.add(t);
                    next = j;
                }
            }
            JSONObject last = strokes.optJSONObject(next - 1);
            if (last != null) {
                out.upTo = Math.max(out.upTo, last.optLong("seq", out.upTo));
                out.lastStart = last.optLong("s", 0);
                out.lastPage = last.optString("pg", "");
            }
            i = next;
        }
        return out;
    }

    private static boolean paused(Scan before, JSONObject a) {
        return before.lastPage == null || !before.lastPage.equals(a.optString("pg", ""))
                || a.optLong("s", 0) - before.lastStart >= PAUSE_MS;
    }

    private static boolean quiet(JSONObject dot, JSONObject after) {
        return after == null || dot == null || after.optLong("s", 0) - dot.optLong("s", 0) >= QUIET_MS;
    }

    private static boolean follows(JSONObject before, JSONObject b, float[] spot) {
        if (before == null || b == null || !before.optString("pg", "").equals(b.optString("pg", ""))) return false;
        long gap = b.optLong("s", 0) - before.optLong("s", 0);
        if (gap < GAP_MIN_MS || gap > GAP_MAX_MS) return false;
        float[] c = dot(b);
        return c != null && Math.hypot(c[0] - spot[0], c[1] - spot[1]) <= SPOT_MM;
    }

    /** The middle of a stroke that is only a dot, else null. */
    static float[] dot(JSONObject stroke) {
        JSONArray pts = stroke.optJSONArray("p");
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int j = 0; pts != null && j < pts.length(); j++) {
            JSONArray p = pts.optJSONArray(j);
            if (p == null || p.length() < 2) continue;
            float x = (float) p.optDouble(0), y = (float) p.optDouble(1);
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        if (minX > maxX || maxX - minX > DOT_MM || maxY - minY > DOT_MM) return null;
        return new float[]{(minX + maxX) / 2f, (minY + maxY) / 2f};
    }

    // ---- What lies under it ---------------------------------------------------------------------

    private static float gap(float a0, float a1, float b0, float b1) {
        return Math.max(0f, Math.max(b0 - a1, a0 - b1));
    }

    private static void union(float[] r, float[] b) {
        r[0] = Math.min(r[0], b[0]);
        r[1] = Math.min(r[1], b[1]);
        r[2] = Math.max(r[2], b[2]);
        r[3] = Math.max(r[3], b[3]);
    }

    private static boolean near(float[] b, float x, float y, float reach) {
        return Math.hypot(gap(b[0], b[2], x, x), gap(b[1], b[3], y, y)) <= reach;
    }

    /**
     * The writing that hangs together with what was tapped (a paragraph, a list): grown from the
     * strokes within {@code reach} of the tap over gaps up to {@code gapX}, {@code gapY}. Boxes are
     * {left, top, right, bottom}; null when nothing is within reach.
     */
    static float[] block(List<float[]> boxes, float x, float y, float reach, float gapX, float gapY) {
        List<float[]> left = new ArrayList<>(boxes), queue = new ArrayList<>();
        float[] out = null;
        for (int i = left.size() - 1; i >= 0; i--) if (near(left.get(i), x, y, reach)) queue.add(left.remove(i));
        for (int q = 0; q < queue.size(); q++) {
            float[] a = queue.get(q);
            if (out == null) out = a.clone();
            else union(out, a);
            for (int i = left.size() - 1; i >= 0; i--) {
                float[] b = left.get(i);
                if (gap(a[0], a[2], b[0], b[2]) <= gapX && gap(a[1], a[3], b[1], b[3]) <= gapY) queue.add(left.remove(i));
            }
        }
        return out;
    }

    /** The one line of writing tapped on, for putting a result behind it: as {@link #block}, but only along the line. */
    static float[] line(List<float[]> boxes, float x, float y, float reach, float gapX, float minHeight) {
        float[] out = null;
        List<float[]> left = new ArrayList<>(boxes);
        for (int i = left.size() - 1; i >= 0; i--) {
            if (!near(left.get(i), x, y, reach)) continue;
            float[] b = left.remove(i);
            if (out == null) out = b.clone();
            else union(out, b);
        }
        if (out == null) return null;
        float mid = (out[1] + out[3]) / 2f, half = Math.max(out[3] - out[1], minHeight) / 2f;
        float top = mid - half, bottom = mid + half;
        for (boolean grew = true; grew; ) {
            grew = false;
            for (int i = left.size() - 1; i >= 0; i--) {
                float[] b = left.get(i);
                float cy = (b[1] + b[3]) / 2f;
                if (cy < top || cy > bottom || gap(out[0], out[2], b[0], b[2]) > gapX) continue;
                union(out, left.remove(i));
                grew = true;
            }
        }
        return out;
    }
}
