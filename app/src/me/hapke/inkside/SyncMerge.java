package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Brings two devices' copies of a document's ink together, page by page ({@link InkMerge} plans
 * it). Pages only one device changed are taken from it. A page both changed becomes a sync
 * conflict: this device's version stays on the page and the other's is placed beside it, one
 * column to the right ({@link #conflictDx}), listed under {@link #CONFLICTS_KEY}. The canvas shows
 * the two side by side, with the usual tools, until one is chosen.
 */
final class SyncMerge {
    private SyncMerge() {}

    /** Where a slice lists its unsettled pages: {"dx": …, "pages": [{"page", "mineTime", "theirsTime"}]}. */
    static final String CONFLICTS_KEY = "syncConflicts";
    /** Space between a page and the other device's version of it, in world units. */
    static final float CONFLICT_GAP = 80f;

    static float conflictDx(float pageWidth) {
        return pageWidth + CONFLICT_GAP;
    }

    /** What the document's PDF fixes: the page size and how many pages it has. */
    static final class Pdf {
        final float pageWidth, pageHeight;
        final int filePageCount;

        Pdf(float pageWidth, float pageHeight, int filePageCount) {
            this.pageWidth = pageWidth;
            this.pageHeight = pageHeight;
            this.filePageCount = filePageCount;
        }
    }

    static final class Result {
        /** The merged slice. */
        byte[] merged;
        /** Pages left for the person to settle. */
        int conflicts;
        /** The result is this device's copy as it was: nothing to take from the other. */
        boolean sameAsMine;
        /** The result is the other copy as it was: nothing here it lacks. */
        boolean sameAsTheirs;
    }

    /** A slice that still has pages to settle (cheap: the list sits at the end of the file). */
    static boolean hasConflicts(java.io.File f) {
        long len = f.length();
        if (len <= 0) return false;
        int tail = (int) Math.min(len, 64 * 1024);
        byte[] buf = new byte[tail];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(len - tail);
            raf.readFully(buf);
        } catch (Exception e) {
            return false;
        }
        return new String(buf, StandardCharsets.ISO_8859_1).contains("\"" + CONFLICTS_KEY + "\":");
    }

    /**
     * @param base the copy both sides last agreed on, or null when there is none
     * @return null when the copies cannot be merged page by page (a page structure the PDF
     *     cannot show, something unreadable): the caller falls back to keeping one whole copy
     */
    static Result merge(byte[] base, byte[] mine, long mineTime, byte[] theirs, long theirsTime, Pdf pdf)
            throws Exception {
        if (pdf == null || pdf.pageHeight <= 0 || pdf.filePageCount <= 0) return null;
        JSONObject m = parse(mine), t = parse(theirs);
        if (m == null || t == null) return null;
        if (m.has(CONFLICTS_KEY) || t.has(CONFLICTS_KEY)) return null;
        JSONObject b = base != null ? parse(base) : null;
        if (b != null && b.has(CONFLICTS_KEY)) b = null;
        float stride = pdf.pageHeight + DocumentPages.PAGE_GAP;
        Version vm = new Version(m, pdf, stride), vt = new Version(t, pdf, stride);
        Version vb = b != null ? new Version(b, pdf, stride) : null;

        List<InkMerge.Out> plan = InkMerge.plan(vb != null ? vb.sigs : null, vm.sigs, vt.sigs, BLANK_SIG);

        for (int j = 0; j < plan.size(); j++) {
            if (plan.get(j).conflict) plan.set(j, oneHoldsBoth(plan.get(j), vb, vm, vt));
        }

        // The PDF's pages must come out once each, in order, between blank pages.
        List<String> bgs = new ArrayList<>();
        for (InkMerge.Out o : plan) {
            if (o.conflict && !vm.bg[o.mine].equals(vt.bg[o.theirs])) return null;
            bgs.add(o.fromMine() ? vm.bg[o.mine] : vt.bg[o.theirs]);
        }
        int prefix = 0;
        while (prefix < bgs.size() && bgs.get(prefix).equals(BLANK)) prefix++;
        for (int k = 0; k < pdf.filePageCount; k++) {
            if (prefix + k >= bgs.size() || !bgs.get(prefix + k).equals("pdf:" + k)) return null;
        }
        for (int j = prefix + pdf.filePageCount; j < bgs.size(); j++) if (!bgs.get(j).equals(BLANK)) return null;

        float dx = conflictDx(pdf.pageWidth);
        JSONArray strokes = new JSONArray(), images = new JSONArray(), texts = new JSONArray();
        JSONObject looks = new JSONObject();
        JSONArray conflictPages = new JSONArray();
        Set<String> ids = new HashSet<>();
        List<String> outSigs = new ArrayList<>();
        int conflicts = 0;
        for (int j = 0; j < plan.size(); j++) {
            InkMerge.Out o = plan.get(j);
            Version v = o.fromMine() ? vm : vt;
            int p = o.fromMine() ? o.mine : o.theirs;
            v.copyPage(p, 0f, (j - p) * stride, strokes, images, texts, ids, false);
            JSONObject look = v.looks.get(p);
            if (look != null) looks.put(String.valueOf(j), look);
            outSigs.add(v.sigs[p]);
            if (o.conflict) {
                vt.copyPage(o.theirs, dx, (j - o.theirs) * stride, strokes, images, texts, ids, true);
                JSONObject c = new JSONObject();
                c.put("page", j);
                c.put("mineTime", mineTime);
                c.put("theirsTime", theirsTime);
                conflictPages.put(c);
                conflicts++;
            }
        }

        JSONObject out = new JSONObject();
        for (Iterator<String> it = m.keys(); it.hasNext(); ) {
            String k = it.next();
            out.put(k, m.get(k));
        }
        boolean scalarsMine = true, scalarsTheirs = true;
        for (String k : MERGED_FIELDS) {
            Object mv = m.opt(k), tv = t.opt(k), bv = b != null ? b.opt(k) : null;
            Object pick = mv;
            if (b != null && sameJson(mv, bv) && !sameJson(tv, bv)) pick = tv;
            if (pick == null) out.remove(k);
            else out.put(k, pick);
            if (!sameJson(pick, mv)) scalarsMine = false;
            if (!sameJson(pick, tv)) scalarsTheirs = false;
        }
        out.put("pageCount", plan.size());
        out.put("blankPrefix", prefix);
        out.put("strokes", strokes);
        out.put("images", images);
        out.put("textFields", texts);
        out.put("pageLooks", looks);
        if (conflicts > 0) {
            JSONObject c = new JSONObject();
            c.put("dx", dx);
            c.put("pages", conflictPages);
            out.put(CONFLICTS_KEY, c);
        }

        Result r = new Result();
        r.conflicts = conflicts;
        r.sameAsMine = conflicts == 0 && scalarsMine && outSigs.equals(java.util.Arrays.asList(vm.sigs));
        r.sameAsTheirs = conflicts == 0 && scalarsTheirs && outSigs.equals(java.util.Arrays.asList(vt.sigs));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(mine.length, theirs.length) + 1024);
        Writer w = new OutputStreamWriter(bytes, StandardCharsets.UTF_8);
        AppStateStore.writeJson(w, out);
        w.flush();
        r.merged = bytes.toByteArray();
        return r;
    }

    /**
     * A page both sides changed, where one has everything the other has and the other took nothing
     * away since the base: nothing to choose, the fuller one is both. That is a page of one's own
     * whose last upload got through without the answer, with another device's pages added to it
     * there meanwhile: it asked to choose between one's ink and the same ink with less, and the
     * document was not synced until then. Without a base (both began writing in a document before
     * they ever synced it) the fuller page is taken too: nothing written is lost that way, and an
     * empty page is no version to choose.
     */
    private static InkMerge.Out oneHoldsBoth(InkMerge.Out o, Version vb, Version vm, Version vt) {
        String bg = vm.bg[o.mine];
        // Added pages have no name of their own to find them by in the base.
        if (bg.equals(BLANK) || !bg.equals(vt.bg[o.theirs])) return o;
        int b = vb != null ? java.util.Arrays.asList(vb.bg).indexOf(bg) : 0;
        if (b < 0 || !sameLook(vm.looks.get(o.mine), vt.looks.get(o.theirs))) return o;
        List<String> mine = vm.keys.get(o.mine), theirs = vt.keys.get(o.theirs), before = vb != null ? vb.keys.get(b) : new ArrayList<>();
        if (within(theirs, mine) && within(before, theirs)) return new InkMerge.Out(o.mine, -1, false);
        if (within(mine, theirs) && within(before, mine)) return new InkMerge.Out(-1, o.theirs, false);
        return o;
    }

    private static boolean sameLook(JSONObject a, JSONObject b) {
        return (a != null ? canonical(a) : "-").equals(b != null ? canonical(b) : "-");
    }

    /** Every item of {@code part} is in {@code whole}, as often as it is in {@code part}. */
    private static boolean within(List<String> part, List<String> whole) {
        Map<String, Integer> n = new HashMap<>();
        for (String k : whole) n.merge(k, 1, Integer::sum);
        for (String k : part) if (n.merge(k, -1, Integer::sum) < 0) return false;
        return true;
    }

    /** Document-wide fields: the side that changed one since the base wins it. */
    private static final String[] MERGED_FIELDS = {
            "pageBg", "plainPaper", "pageStyle", "pageRuleScale", "webBlocks", "blankOwned"};

    private static final String BLANK = "blank";
    /** The signature of an added page with nothing on it (see {@link Version#signature}). */
    private static final String BLANK_SIG = signature(BLANK, null, new ArrayList<>());

    /** One copy, split into pages. */
    private static final class Version {
        final int count;
        final String[] bg;
        final String[] sigs;
        final List<List<JSONObject>> strokes = new ArrayList<>();
        final List<List<JSONObject>> images = new ArrayList<>();
        final List<List<JSONObject>> texts = new ArrayList<>();
        final Map<Integer, JSONObject> looks = new HashMap<>();
        /** What is on each page, one key per item (see strokeKey, boxKey). */
        final List<List<String>> keys = new ArrayList<>();
        final float stride;

        Version(JSONObject s, Pdf pdf, float stride) throws Exception {
            this.stride = stride;
            // The same page count and blank prefix DocumentPages.open arrives at.
            int ann = Math.max(1, s.optInt("pageCount", 1));
            int virtual = Math.max(0, ann - pdf.filePageCount);
            int prefix = Math.max(0, Math.min(s.optInt("blankPrefix", 0), virtual));
            count = Math.max(pdf.filePageCount + prefix, ann);
            bg = new String[count];
            for (int i = 0; i < count; i++) {
                int f = i - prefix;
                bg[i] = f >= 0 && f < pdf.filePageCount ? "pdf:" + f : BLANK;
                strokes.add(new ArrayList<>());
                images.add(new ArrayList<>());
                texts.add(new ArrayList<>());
            }
            JSONArray a = s.optJSONArray("strokes");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                float[] yr = o != null ? strokeYRange(o) : null;
                if (yr != null) strokes.get(pageAt((yr[0] + yr[1]) * 0.5f)).add(o);
            }
            a = s.optJSONArray("images");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) images.get(pageAt((float) o.optDouble("cy", 0))).add(o);
            }
            a = s.optJSONArray("textFields");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) texts.get(pageAt((float) o.optDouble("cy", 0))).add(o);
            }
            JSONObject l = s.optJSONObject("pageLooks");
            if (l != null) {
                for (Iterator<String> it = l.keys(); it.hasNext(); ) {
                    String k = it.next();
                    try {
                        int i = Integer.parseInt(k);
                        if (i >= 0 && i < count && l.optJSONObject(k) != null) looks.put(i, l.getJSONObject(k));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            sigs = new String[count];
            for (int i = 0; i < count; i++) sigs[i] = signature(i);
        }

        /** Same as DocumentPages.pageIndexAt. */
        int pageAt(float y) {
            int i = (int) Math.floor(y / stride);
            return Math.max(0, Math.min(count - 1, i));
        }

        String signature(int page) throws Exception {
            float top = page * stride;
            List<String> keys = new ArrayList<>();
            for (JSONObject o : strokes.get(page)) keys.add("s" + strokeKey(o, top));
            for (JSONObject o : images.get(page)) keys.add("i" + boxKey(o, top));
            for (JSONObject o : texts.get(page)) keys.add("t" + boxKey(o, top));
            this.keys.add(keys);
            return SyncMerge.signature(bg[page], looks.get(page), keys);
        }

        void copyPage(int page, float dx, float dy, JSONArray strokesOut, JSONArray imagesOut, JSONArray textsOut,
                      Set<String> ids, boolean freshIds) throws Exception {
            for (JSONObject o : strokes.get(page)) strokesOut.put(translateStroke(o, dx, dy));
            for (JSONObject o : images.get(page)) imagesOut.put(translateBox(o, dx, dy));
            for (JSONObject o : texts.get(page)) {
                JSONObject c = translateBox(o, dx, dy);
                String id = c.optString("id", "");
                // Two copies of one text box side by side must not share an id.
                if (id.isEmpty() || (freshIds && ids.contains(id))) {
                    id = UUID.randomUUID().toString();
                    c.put("id", id);
                }
                ids.add(id);
                textsOut.put(c);
            }
        }
    }

    /** What is on a page, as a hash: its background, its look and the keys of its items. */
    private static String signature(String bg, JSONObject look, List<String> keys) {
        Collections.sort(keys);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(bg.getBytes(StandardCharsets.UTF_8));
            md.update((look != null ? canonical(look) : "-").getBytes(StandardCharsets.UTF_8));
            for (String k : keys) {
                md.update((byte) 0);
                md.update(k.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder hex = new StringBuilder();
            for (byte x : md.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", x));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- items ------------------------------------------------------------------------------

    private static float[] samples(JSONObject stroke) {
        String packed = stroke.optString("packed", "");
        if (!packed.isEmpty()) {
            byte[] raw = android.util.Base64.decode(packed, android.util.Base64.NO_WRAP);
            ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            float[] out = new float[raw.length / 12 * 3];
            for (int i = 0; i < out.length; i++) out[i] = buf.getFloat();
            return out;
        }
        JSONArray a = stroke.optJSONArray("samples");
        if (a == null) return new float[0];
        float[] out = new float[a.length() * 3];
        for (int i = 0; i < a.length(); i++) {
            JSONArray pt = a.optJSONArray(i);
            if (pt == null) continue;
            out[i * 3] = (float) pt.optDouble(0, Float.NaN);
            out[i * 3 + 1] = (float) pt.optDouble(1, Float.NaN);
            out[i * 3 + 2] = pt.length() > 2 ? (float) pt.optDouble(2, 4) : 4f;
        }
        return out;
    }

    /** Lowest and highest y of a stroke's samples, or null for a stroke without any. */
    private static float[] strokeYRange(JSONObject stroke) {
        float[] s = samples(stroke);
        float lo = Float.POSITIVE_INFINITY, hi = Float.NEGATIVE_INFINITY;
        for (int i = 1; i < s.length; i += 3) {
            if (Float.isNaN(s[i]) || Float.isNaN(s[i - 1])) continue;
            lo = Math.min(lo, s[i]);
            hi = Math.max(hi, s[i]);
        }
        return lo <= hi ? new float[]{lo, hi} : null;
    }

    /**
     * What identifies a stroke on its page: how it looks and where it starts and ends, relative
     * to the page's top. The ends survive thinning, so a thinned and an unthinned copy match.
     */
    private static String strokeKey(JSONObject o, float top) throws Exception {
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) names.add(it.next());
        Collections.sort(names);
        for (String k : names) {
            if (k.equals("packed") || k.equals("samples") || k.equals("thin")) continue;
            sb.append(k).append('=').append(o.get(k)).append(';');
        }
        float[] s = samples(o);
        int first = -1, last = -1;
        for (int i = 0; i + 2 < s.length; i += 3) {
            if (Float.isNaN(s[i]) || Float.isNaN(s[i + 1])) continue;
            if (first < 0) first = i;
            last = i;
        }
        if (first >= 0) {
            sb.append(round(s[first])).append(',').append(round(s[first + 1] - top)).append(',')
                    .append(round(s[last])).append(',').append(round(s[last + 1] - top));
        }
        return sb.toString();
    }

    /** An image or text box: all its fields, its y relative to the page, its pixels as a hash. */
    private static String boxKey(JSONObject o, float top) throws Exception {
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) names.add(it.next());
        Collections.sort(names);
        for (String k : names) {
            sb.append(k).append('=');
            if (k.equals("cy")) sb.append(round((float) o.optDouble(k, 0) - top));
            else if (k.equals("cx")) sb.append(round((float) o.optDouble(k, 0)));
            else if (k.equals("png")) {
                String png = o.optString(k, "");
                sb.append(png.length()).append('#').append(png.hashCode());
            } else sb.append(o.get(k));
            sb.append(';');
        }
        return sb.toString();
    }

    private static long round(float v) {
        return Math.round(v * 10.0);
    }

    private static JSONObject translateStroke(JSONObject o, float dx, float dy) throws Exception {
        JSONObject c = copy(o);
        if (dx == 0f && dy == 0f) return c;
        String packed = o.optString("packed", "");
        if (!packed.isEmpty()) {
            byte[] raw = android.util.Base64.decode(packed, android.util.Base64.NO_WRAP);
            ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i + 12 <= raw.length; i += 12) {
                buf.putFloat(i, buf.getFloat(i) + dx);
                buf.putFloat(i + 4, buf.getFloat(i + 4) + dy);
            }
            c.put("packed", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP));
        } else {
            JSONArray a = o.optJSONArray("samples");
            if (a != null) {
                JSONArray moved = new JSONArray();
                for (int i = 0; i < a.length(); i++) {
                    JSONArray pt = a.optJSONArray(i);
                    if (pt == null || pt.length() < 2) continue;
                    JSONArray q = new JSONArray();
                    q.put(pt.optDouble(0) + dx);
                    q.put(pt.optDouble(1) + dy);
                    for (int k = 2; k < pt.length(); k++) q.put(pt.get(k));
                    moved.put(q);
                }
                c.put("samples", moved);
            }
        }
        return c;
    }

    private static JSONObject translateBox(JSONObject o, float dx, float dy) throws Exception {
        JSONObject c = copy(o);
        c.put("cx", o.optDouble("cx", 0) + dx);
        c.put("cy", o.optDouble("cy", 0) + dy);
        return c;
    }

    private static JSONObject copy(JSONObject o) throws Exception {
        JSONObject c = new JSONObject();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            c.put(k, o.get(k));
        }
        return c;
    }

    private static JSONObject parse(byte[] data) {
        try {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean sameJson(Object a, Object b) {
        if (a == null || a == JSONObject.NULL) return b == null || b == JSONObject.NULL;
        if (b == null) return false;
        return canonical(a).equals(canonical(b));
    }

    /** JSON text with object keys sorted, so field order does not matter. */
    private static String canonical(Object v) {
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            List<String> names = new ArrayList<>();
            for (Iterator<String> it = o.keys(); it.hasNext(); ) names.add(it.next());
            Collections.sort(names);
            StringBuilder sb = new StringBuilder("{");
            for (String k : names) sb.append(JSONObject.quote(k)).append(':').append(canonical(o.opt(k))).append(',');
            return sb.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < a.length(); i++) sb.append(canonical(a.opt(i))).append(',');
            return sb.append(']').toString();
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
        }
        return String.valueOf(v);
    }
}
