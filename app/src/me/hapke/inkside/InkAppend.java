package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Handwriting an extension hands over (say, what a smartpen wrote) laid out as strokes under
 * what a document already has. The extension sends pen strokes in millimetres on the paper
 * ({@code [[x, y], …]}, y down); here they are scaled to the page, put below the lowest ink
 * of the document (on the next page when they do not fit under it) and turned into stroke
 * records, which {@link CodeCanvasView#appendInk} adds to the open document and
 * {@link #appendToSlice} to a saved one that is not open.
 */
final class InkAppend {
    private InkAppend() {}

    /** Page units (PDF points) in a millimetre of paper. */
    static final float PT_PER_MM = 72f / 25.4f;
    /** Pen width of the strokes, in page units. */
    static final float PEN_WIDTH = 2.2f;

    /** Strokes ready for a document, and how many pages it needs for them. */
    static final class Placed {
        final JSONArray strokes;
        /** Pages the document must have at least. */
        final int pagesNeeded;
        /** Page the block starts on (0-based). */
        final int page;
        final int count;

        Placed(JSONArray strokes, int pagesNeeded, int page, int count) {
            this.strokes = strokes;
            this.pagesNeeded = pagesNeeded;
            this.page = page;
            this.count = count;
        }
    }

    /**
     * @param mm         strokes as {@code [[[x, y], …], …]} in millimetres
     * @param scale      1 = the size it had on paper; more is larger
     * @param pageW      page width and height in page units; pages are stacked with
     *                   {@link DocumentPages#PAGE_GAP} between them
     * @param pageCount  pages the document has now
     * @param lastBottom lowest ink in the document ({@code Float.NaN}: none yet)
     * @param color      stroke colour and its name
     * @return the strokes in page coordinates, or null when there was nothing to place
     */
    static Placed place(JSONArray mm, float scale, float pageW, float pageH, int pageCount,
                        float lastBottom, int color, String colorName) throws Exception {
        return place(mm, scale, pageW, pageH, pageCount, lastBottom, color, colorName, false);
    }

    /**
     * As above; with {@code newPage} the block goes at the top of a page added after the
     * document's last one, whatever ink there is (a page of its own, say a solution saved
     * from paper).
     */
    static Placed place(JSONArray mm, float scale, float pageW, float pageH, int pageCount,
                        float lastBottom, int color, String colorName, boolean newPage) throws Exception {
        if (mm == null || pageW <= 0f || pageH <= 0f) return null;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        int points = 0;
        for (int i = 0; i < mm.length(); i++) {
            JSONArray s = mm.optJSONArray(i);
            if (s == null) continue;
            for (int j = 0; j < s.length(); j++) {
                JSONArray p = s.optJSONArray(j);
                if (p == null || p.length() < 2) continue;
                float x = (float) p.optDouble(0, Double.NaN), y = (float) p.optDouble(1, Double.NaN);
                if (Float.isNaN(x) || Float.isNaN(y)) continue;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                points++;
            }
        }
        if (points == 0) return null;

        final float margin = pageW * 0.08f;
        final float gap = pageH * 0.025f;
        final float stride = pageH + DocumentPages.PAGE_GAP;
        float s = PT_PER_MM * (scale > 0f ? scale : 1f);
        float w = (maxX - minX) * s, h = (maxY - minY) * s;
        // Never wider or taller than a page's writing area.
        float fit = Math.min(1f, Math.min((pageW - 2 * margin) / Math.max(w, 1f), (pageH - 2 * margin) / Math.max(h, 1f)));
        s *= fit;
        w *= fit;
        h *= fit;

        float y0 = Float.isNaN(lastBottom) ? margin : lastBottom + gap;
        int page = Math.max(0, (int) Math.floor(y0 / stride));
        float pageTop = page * stride;
        if (newPage) {
            page = Math.max(pageCount, 0);
            y0 = page * stride + margin;
        } else if (y0 + h > pageTop + pageH - margin * 0.5f || y0 > pageTop + pageH) {
            // Under the last ink if it fits on that page, else at the top of the next one.
            page++;
            y0 = page * stride + margin;
        } else if (y0 < pageTop + margin) {
            y0 = pageTop + margin;
        }
        float x0 = margin;
        int pages = Math.max(pageCount, (int) Math.floor((y0 + h) / stride) + 1);

        JSONArray out = new JSONArray();
        int count = 0;
        for (int i = 0; i < mm.length(); i++) {
            JSONArray stroke = mm.optJSONArray(i);
            if (stroke == null) continue;
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(stroke.length() * 12)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int n = 0;
            for (int j = 0; j < stroke.length(); j++) {
                JSONArray p = stroke.optJSONArray(j);
                if (p == null || p.length() < 2) continue;
                float x = (float) p.optDouble(0, Double.NaN), y = (float) p.optDouble(1, Double.NaN);
                if (Float.isNaN(x) || Float.isNaN(y)) continue;
                buf.putFloat(x0 + (x - minX) * s);
                buf.putFloat(y0 + (y - minY) * s);
                buf.putFloat(PEN_WIDTH);
                n++;
            }
            if (n == 0) continue;
            JSONObject o = new JSONObject();
            o.put("color", color);
            o.put("colorName", colorName);
            o.put("packed", android.util.Base64.encodeToString(java.util.Arrays.copyOf(buf.array(), n * 12), android.util.Base64.NO_WRAP));
            out.put(o);
            count++;
        }
        return count == 0 ? null : new Placed(out, pages, page, count);
    }

    /** Lowest point of the ink in a saved slice ({@code Float.NaN}: no ink). */
    static float bottomOf(JSONArray strokes) {
        float bottom = Float.NaN;
        for (int i = 0; strokes != null && i < strokes.length(); i++) {
            JSONObject o = strokes.optJSONObject(i);
            if (o == null) continue;
            try {
                String packed = o.optString("packed", "");
                if (!packed.isEmpty()) {
                    byte[] raw = android.util.Base64.decode(packed, android.util.Base64.NO_WRAP);
                    java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    while (buf.remaining() >= 12) {
                        buf.getFloat();
                        float y = buf.getFloat();
                        buf.getFloat();
                        if (!Float.isNaN(y) && (Float.isNaN(bottom) || y > bottom)) bottom = y;
                    }
                    continue;
                }
                JSONArray samples = o.optJSONArray("samples");
                for (int j = 0; samples != null && j < samples.length(); j++) {
                    float y = (float) samples.getJSONArray(j).getDouble(1);
                    if (Float.isNaN(bottom) || y > bottom) bottom = y;
                }
            } catch (Exception ignored) {
                // A stroke that cannot be read does not count.
            }
        }
        return bottom;
    }

    /**
     * Writes the handwriting into workspace document {@code doc}: on the open page when that
     * document is the one on screen, else into its saved ink (the app saves and syncs it as
     * any other change). Throws when it cannot be written, so the caller keeps the strokes.
     * Main thread.
     *
     * @return {@code {document, page, strokes}}
     */
    static JSONObject appendToDocument(MainActivity act, String doc, JSONArray mm, float scale) throws Exception {
        return appendToDocument(act, doc, mm, scale, false);
    }

    /** As above; {@code newPage}: on a page added after the last one (see {@link #place}). */
    static JSONObject appendToDocument(MainActivity act, String doc, JSONArray mm, float scale, boolean newPage) throws Exception {
        if (act.isDead() || act.canvas == null || act.docStore == null) throw new Exception("Inkside is not ready");
        if (!doc.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            throw new Exception("handwriting goes into a PDF document of the workspace, not " + doc);
        }
        String open = act.canvas.getDocumentPath();
        if (open != null && normalize(open).equals(doc)) {
            JSONObject res = act.canvas.appendInk(mm, scale, newPage);
            if (res == null) throw new Exception("nothing was written (the pen is in use, or there was no ink)");
            if (res.optInt("pagesNeeded", 0) > act.canvas.getDocumentPageCount()) act.documents.appendDocumentPageFromOvershoot();
            act.persistence.scheduleSave();
            res.remove("pagesNeeded");
            return res.put("document", doc);
        }
        java.io.File pdf = act.localWorkspace != null ? new java.io.File(act.localWorkspace.root(), doc) : null;
        if (pdf == null || !pdf.isFile()) throw new Exception(doc + " is not in this device's workspace");
        float w, h;
        int filePages;
        try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
             android.graphics.pdf.PdfRenderer r = new android.graphics.pdf.PdfRenderer(fd)) {
            if (r.getPageCount() <= 0) throw new Exception(doc + " has no pages");
            try (android.graphics.pdf.PdfRenderer.Page page = r.openPage(0)) {
                w = page.getWidth();
                h = page.getHeight();
            }
            filePages = r.getPageCount();
        }
        JSONObject slice = act.docStore.get(doc);
        if (slice == null) {
            slice = new JSONObject();
            slice.put("documentPath", doc);
            slice.put("pageCount", filePages);
        }
        int pages = Math.max(slice.optInt("pageCount", filePages), filePages);
        Placed placed = place(mm, scale, w, h, pages, bottomOf(slice.optJSONArray("strokes")),
                slice.optInt("inkColor", 0xFF4C8DFF), slice.optString("inkName", "blue"), newPage);
        if (placed == null) throw new Exception("there was no ink to write");
        if (placed.pagesNeeded > pages && slice.optBoolean("blankOwned", false)) {
            // A blank note of the app's own: its PDF is only blank A4 pages, made again with one
            // more (as adding a page in the open note does). Small, local: fine here.
            if (act.workspace == null) throw new Exception(doc + " is full: open it once and add a page, then the handwriting follows");
            act.workspace.writeFileBytesSync(doc, PdfDocumentIo.createBlankA4(placed.pagesNeeded));
        }
        appendToSlice(slice, placed);
        act.docStore.put(doc, slice);
        act.persistence.scheduleSave();
        return new JSONObject().put("document", doc).put("page", placed.page + 1).put("strokes", placed.count);
    }

    private static String normalize(String p) {
        String n = p.replace('\\', '/');
        while (n.startsWith("/") || n.startsWith("./")) n = n.substring(n.startsWith("/") ? 1 : 2);
        return n;
    }

    /** Adds the strokes to a document's saved slice, and the pages they need. */
    static void appendToSlice(JSONObject slice, Placed p) throws Exception {
        JSONArray strokes = slice.optJSONArray("strokes");
        if (strokes == null) {
            strokes = new JSONArray();
            slice.put("strokes", strokes);
        }
        for (int i = 0; i < p.strokes.length(); i++) strokes.put(p.strokes.get(i));
        if (p.pagesNeeded > slice.optInt("pageCount", 0)) slice.put("pageCount", p.pagesNeeded);
    }
}
