package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which NeoPen printout page is which document page, and where a pen stroke on it lands
 * ({@link NeoPen}): no Android in here, so tests run it on the computer.
 *
 * <p>{@code slots} has one entry per pattern (A1–A50): null, or the document page printed with it
 * ({@link Place#json}).
 */
final class NeoPenMap {
    private NeoPenMap() {}

    static final int PATTERNS = 50;
    static final float PT_PER_MM = 72f / 25.4f;
    /** As {@link InkAppend#PEN_WIDTH} and {@link DocumentPages#PAGE_GAP}. */
    static final float PEN_WIDTH = 2.2f, PAGE_GAP = 28f;
    /** The thickness the NeoPen extension's settings allow, in page points. */
    static final float MIN_WIDTH = 0.3f, MAX_WIDTH = 12f;
    /** As the stylus on the screen (CodeCanvasView#addSample): how fast the width follows, and how many points a stroke's start settles over. */
    private static final float WIDTH_SMOOTH = 0.4f;
    private static final int START_SETTLE_SAMPLES = 4;
    /** The circle to tap once on the first printed page, in mm from the sheet's top left. */
    static final float TARGET_X_MM = 16f, TARGET_Y_MM = 34f;
    /** A tap: a stroke no larger than this (mm). */
    static final float TAP_MM = 1.6f;
    /** How far a tap may be off the circle and still line things up (mm). */
    static final float TAP_REACH_MM = 15f;

    /** Where a printed page's writing goes: the document, its page and how the page sits on the sheet. */
    static final class Place {
        String doc;
        int page;
        /** Page units per sheet point (content scaled onto the sheet: 1/fit), and the content's top left on the sheet (pt). */
        float fit = 1f, ox, oy;
        /** The document page's size in page units. */
        float pw = 595f, ph = 842f;

        JSONObject json(long at) throws Exception {
            return new JSONObject().put("doc", doc).put("page", page).put("fit", fit).put("ox", ox).put("oy", oy)
                    .put("pw", pw).put("ph", ph).put("at", at);
        }

        static Place of(JSONObject o) {
            if (o == null) return null;
            Place p = new Place();
            p.doc = o.optString("doc", "");
            p.page = o.optInt("page", 0);
            p.fit = (float) o.optDouble("fit", 1);
            p.ox = (float) o.optDouble("ox", 0);
            p.oy = (float) o.optDouble("oy", 0);
            p.pw = (float) o.optDouble("pw", 595f);
            p.ph = (float) o.optDouble("ph", 842f);
            return p.doc.isEmpty() || p.fit <= 0 ? null : p;
        }
    }

    /** What {@link #allocate} did: the pattern of each page, and documents whose earlier printouts no longer work. */
    static final class Binding {
        final int[] slots;
        final List<String> displaced = new java.util.ArrayList<>();

        Binding(int n) {
            slots = new int[n];
        }
    }

    /**
     * Gives each of the document's pages a pattern: the one it had when printed before, else a free
     * one, else the one given out longest ago (whose old printout then stops working). Writes the
     * pages into {@code slots}.
     */
    static Binding allocate(JSONArray slots, String doc, List<Place> pages, long now) throws Exception {
        while (slots.length() < PATTERNS) slots.put(JSONObject.NULL);
        if (pages.size() > PATTERNS) throw new Exception("NeoPen paper has " + PATTERNS + " different pages at most");
        Binding b = new Binding(pages.size());
        Map<Integer, Integer> had = new LinkedHashMap<>();
        for (int k = 0; k < PATTERNS; k++) {
            Place p = Place.of(slots.optJSONObject(k));
            if (p != null && p.doc.equals(doc)) had.put(p.page, k);
        }
        boolean[] taken = new boolean[PATTERNS];
        for (int i = 0; i < pages.size(); i++) {
            Integer k = had.get(i);
            b.slots[i] = k != null ? k : -1;
            if (k != null) taken[k] = true;
        }
        for (int i = 0; i < pages.size(); i++) {
            if (b.slots[i] >= 0) continue;
            int pick = -1;
            for (int k = 0; k < PATTERNS && pick < 0; k++) {
                if (!taken[k] && slots.isNull(k)) pick = k;
            }
            if (pick < 0) {
                // All given out: the one given out longest ago that is not this document's.
                long oldest = Long.MAX_VALUE;
                for (int k = 0; k < PATTERNS; k++) {
                    JSONObject o = slots.optJSONObject(k);
                    if (taken[k] || o == null || doc.equals(o.optString("doc"))) continue;
                    long at = o.optLong("at", 0);
                    if (at < oldest) {
                        oldest = at;
                        pick = k;
                    }
                }
                if (pick < 0) throw new Exception("no NeoPen pattern is free");
                String other = slots.getJSONObject(pick).optString("doc");
                if (!b.displaced.contains(other)) b.displaced.add(other);
            }
            b.slots[i] = pick;
            taken[pick] = true;
        }
        for (int i = 0; i < pages.size(); i++) {
            Place p = pages.get(i);
            p.doc = doc;
            p.page = i;
            slots.put(b.slots[i], p.json(now));
        }
        return b;
    }

    /** How the pen's writing looks: the extension's settings. */
    static final class Look {
        /** Line thickness in page points. */
        final float width;
        /** How much pressing varies it: 0 = not at all, 1 = as with the stylus on the screen. */
        final float sensitivity;

        Look(float width, float sensitivity) {
            this.width = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, width));
            this.sensitivity = Math.max(0f, Math.min(1f, sensitivity));
        }

        /** From the extension's settings ({@code thickness} in pt, {@code pressure} in %); what is missing or no number is the default. */
        static Look of(JSONObject settings) {
            return new Look(number(settings, "thickness", PEN_WIDTH), number(settings, "pressure", 100f) / 100f);
        }

        private static float number(JSONObject o, String key, float otherwise) {
            try {
                float v = Float.parseFloat(o.optString(key, "").trim().replace(',', '.'));
                return Float.isNaN(v) || Float.isInfinite(v) ? otherwise : v;
            } catch (Exception e) {
                return otherwise;
            }
        }

        /** The width at {@code pressure} (0..1), by the stylus's rule (CodeCanvasView#worldWidthForPressure). */
        float at(float pressure) {
            float varied = width * (0.4f + 0.8f * Math.max(0.05f, Math.min(1f, pressure)));
            return width + (varied - width) * sensitivity;
        }
    }

    /**
     * One stroke ([x, y] or [x, y, pressure 0..1] each, mm on the sheet's pattern) as a stroke record in
     * the document's page coordinates. Points without a pressure (NeoPen app before 0.9) get the plain thickness.
     */
    static JSONObject record(Place place, JSONArray pts, float dx, float dy, int color, String colorName, Look look) throws Exception {
        float width = -1f;
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(pts.length() * 12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        float top = place.page * (place.ph + PAGE_GAP);
        int n = 0;
        for (int j = 0; j < pts.length(); j++) {
            JSONArray p = pts.optJSONArray(j);
            if (p == null || p.length() < 2) continue;
            float x = (float) p.optDouble(0, Double.NaN), y = (float) p.optDouble(1, Double.NaN);
            if (Float.isNaN(x) || Float.isNaN(y)) continue;
            float sx = (x - dx) * PT_PER_MM, sy = (y - dy) * PT_PER_MM; // on the sheet, pt
            buf.putFloat((sx - place.ox) * place.fit);
            buf.putFloat(top + (sy - place.oy) * place.fit);
            float pressure = p.length() > 2 ? (float) p.optDouble(2, Double.NaN) : Float.NaN;
            float w = Float.isNaN(pressure) ? look.width : look.at(pressure);
            // The touch-down's reading is unreliable: the width starts from the second point's.
            width = n < 2 ? w : width + (w - width) * WIDTH_SMOOTH;
            buf.putFloat(width);
            n++;
            if (n > 1 && n <= START_SETTLE_SAMPLES) {
                for (int i = 0; i < n - 1; i++) buf.putFloat(i * 12 + 8, width);
            }
        }
        if (n == 0) return null;
        JSONObject o = new JSONObject();
        o.put("color", color);
        o.put("colorName", colorName);
        o.put("packed", android.util.Base64.encodeToString(java.util.Arrays.copyOf(buf.array(), n * 12), android.util.Base64.NO_WRAP));
        return o;
    }

    /**
     * The first tap on a printout's circle: which Ncode page and where it was says how the patterns
     * are numbered and where their dots begin. Under {@link #lock}. True when it was that tap.
     */
    static boolean lineUp(JSONObject cal, JSONArray slots, String note, long ncodePage, JSONArray pts) throws Exception {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int j = 0; j < pts.length(); j++) {
            JSONArray p = pts.optJSONArray(j);
            if (p == null || p.length() < 2) continue;
            float x = (float) p.optDouble(0), y = (float) p.optDouble(1);
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        if (minX > maxX || maxX - minX > TAP_MM || maxY - minY > TAP_MM) return false;
        float cx = (minX + maxX) / 2f, cy = (minY + maxY) / 2f;
        float dx = cx - TARGET_X_MM, dy = cy - TARGET_Y_MM;
        if (Math.hypot(dx, dy) > TAP_REACH_MM) return false;
        // Which printout's first page: the one whose pattern this page is as numbered now, else the newest.
        int asIs = (int) (ncodePage - 1 - cal.optInt("pageOffset", 0));
        int slot = -1;
        JSONObject o = asIs >= 0 && asIs < slots.length() ? slots.optJSONObject(asIs) : null;
        if (o != null && o.optInt("page", -1) == 0) {
            slot = asIs;
        } else if (o != null) {
            return false; // a dot on another page of a printout, numbered as assumed: not the tap
        } else {
            long newest = -1;
            for (int k = 0; k < slots.length(); k++) {
                JSONObject s = slots.optJSONObject(k);
                if (s != null && s.optInt("page", -1) == 0 && s.optLong("at", 0) > newest) {
                    newest = s.optLong("at", 0);
                    slot = k;
                }
            }
        }
        if (slot < 0) return false;
        cal.put("done", true);
        cal.put("note", note);
        cal.put("pageOffset", (int) (ncodePage - 1 - slot));
        cal.put("dx", dx);
        cal.put("dy", dy);
        return true;
    }

}
