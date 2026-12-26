package me.hapke.inkside;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.font.PDFont;
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font;
import com.tom_roush.pdfbox.pdmodel.graphics.PDXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * The Neo smartpen, the one way it is used in Inkside: documents printed for it.
 *
 * <p>"New PDF" with NeoPen on (and a number of pages), or ⋮ → Document → Print for NeoPen for a
 * document there is already, gives each page of the document one of the 50 Ncode dot patterns the
 * NeoPen extension brings ({@code paper/ncode.pdf}: NeoLAB's free printable "Plain" paper, A1–A50)
 * and saves a printable A4 PDF to Downloads/Inkside/NeoPen: the pattern in black toner (K) over the
 * page's content in colour toner (C, M, Y; the pen's infrared camera sees only K), the name and
 * path of a new document at the top left of its first page, a footer under the pattern. Printing
 * the same document again gives it the same patterns.
 *
 * <p>The NeoPen app ({@code dev.marble.neopen}, the authority under the extension's {@code apps})
 * keeps every stroke with the Ncode page it was written on and tells Inkside when there are new
 * ones ({@link Receiver}); Inkside also asks when it comes to the front. Each stroke goes onto the
 * page of the document printed with that pattern, where it was written on the sheet, in the
 * document's pen colour, as thick as the extension's settings say and thicker or thinner by how hard
 * the pen was pressed ({@link NeoPenMap.Look}): into the open document as one undo step, else into its saved ink.
 * Strokes on other paper are left alone (the app keeps them). Double-tapping something on a printout
 * does what is written there ({@link NeoPenMagic}).
 *
 * <p>Pattern A(k) is taken to be Ncode page k of NeoLAB's "Plain" note, its dots starting at the
 * top left of the sheet. Tapping the small circle on the first printed page once with the pen
 * (before anything else is written) checks both: the page number and the position of that tap fix
 * any offset, for good ({@code neopen.json}: "cal").
 *
 * <p>State, per device (the pen is on this device): {@code files/neopen.json}.
 */
final class NeoPen {
    static final String EXTENSION = "neopen";
    static final String PAPER = "ncode.pdf";
    static final String DEFAULT_APP = "dev.marble.neopen.ink";
    /** Patterns there are (A1–A50). */
    static final int PATTERNS = NeoPenMap.PATTERNS;
    /** The printed sheet: A4, in points. */
    static final float SHEET_W = 595.28f, SHEET_H = 841.89f;
    static final float PT_PER_MM = 72f / 25.4f;
    /** The circle to tap once on the first printed page, in mm from the sheet's top left. */
    static final float TARGET_X_MM = NeoPenMap.TARGET_X_MM, TARGET_Y_MM = NeoPenMap.TARGET_Y_MM;
    /** The page's content on the printout, pixels per inch. */
    private static final int CONTENT_DPI = 200;
    /** Parts of strokes asked for in one go at most (each up to ~10000 points). */
    private static final int MAX_PARTS = 40;

    private final MainActivity act;
    private final Object lock = new Object();
    private JSONObject state;
    private boolean pulling, pullAgain;

    NeoPen(MainActivity act) {
        this.act = act;
    }

    // ---- Is it there ---------------------------------------------------------------------------

    /** The NeoPen extension, installed and on, with its paper; null otherwise. */
    private ExtensionStore.Ext extension() {
        try {
            ExtensionStore.Ext e = act.extensions.store.get(EXTENSION);
            return e != null && e.paper(PAPER) != null ? e : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Whether NeoPen documents can be made: the NeoPen extension is installed and on. */
    boolean available() {
        return extension() != null;
    }

    private String authority() {
        ExtensionStore.Ext e = extension();
        return e != null && !e.apps.isEmpty() ? e.apps.get(0) : DEFAULT_APP;
    }

    // ---- State -----------------------------------------------------------------------------------

    private File stateFile() {
        return new File(act.getFilesDir(), "neopen.json");
    }

    /** Under {@link #lock}. */
    private JSONObject state() {
        if (state != null) return state;
        try {
            File f = stateFile();
            if (f.isFile()) {
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                state = new JSONObject(new String(b, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            android.util.Log.w(MainActivity.TAG, "neopen: state unreadable, starting afresh", e);
        }
        if (state == null) state = new JSONObject();
        try {
            if (!state.has("cursor")) state.put("cursor", -1L);
            if (state.optJSONArray("slots") == null) state.put("slots", new JSONArray());
            JSONArray slots = state.getJSONArray("slots");
            while (slots.length() < PATTERNS) slots.put(JSONObject.NULL);
            if (state.optJSONObject("cal") == null) {
                state.put("cal", new JSONObject().put("done", false).put("note", "").put("pageOffset", 0)
                        .put("dx", 0.0).put("dy", 0.0));
            }
        } catch (Exception ignored) {
        }
        return state;
    }

    /** Under {@link #lock}. */
    private void save() {
        try {
            File f = stateFile();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(state().toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) throw new java.io.IOException("rename failed");
        } catch (Exception e) {
            android.util.Log.w(MainActivity.TAG, "neopen: state not saved", e);
        }
    }

    /**
     * Gives each of the document's pages a pattern ({@link NeoPenMap#allocate}) and keeps it.
     */
    NeoPenMap.Binding bind(String doc, List<NeoPenMap.Place> pages) throws Exception {
        synchronized (lock) {
            NeoPenMap.Binding b = NeoPenMap.allocate(state().getJSONArray("slots"), doc, pages, System.currentTimeMillis());
            save();
            return b;
        }
    }

    /** The NeoPen documents' pages, for tests and the log: "A3 → Notes/x.pdf p2". */
    String describe() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            JSONArray slots = state().optJSONArray("slots");
            for (int k = 0; slots != null && k < slots.length(); k++) {
                NeoPenMap.Place p = NeoPenMap.Place.of(slots.optJSONObject(k));
                if (p != null) sb.append('A').append(k + 1).append(" → ").append(p.doc).append(" p").append(p.page + 1).append('\n');
            }
            return sb.toString();
        }
    }

    // ---- Making the printout --------------------------------------------------------------------

    /** "New PDF" with NeoPen: the new document (A4 pages, app-made) gets its patterns and its printout. */
    void printNew(String doc, int pages) {
        List<NeoPenMap.Place> places = new ArrayList<>();
        for (int i = 0; i < pages; i++) places.add(new NeoPenMap.Place());
        act.snackbar("Making the NeoPen printout…", false);
        new Thread(() -> {
            try {
                NeoPenMap.Binding b = bind(doc, places);
                byte[] pdf = printout(doc, b.slots, null, places, true);
                finish(doc, pdf, b);
            } catch (Throwable e) {
                failed(e);
            }
        }, "neopen-print").start();
    }

    /** ⋮ → Document → Print for NeoPen: a document there is already, its content (handwriting too) under the patterns. */
    void printExisting(String doc) {
        if (!available()) {
            act.snackbar("Install the NeoPen extension first (Settings → Extensions)", true);
            return;
        }
        if (doc == null || !doc.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            act.snackbar("Only a PDF can be printed for NeoPen", false);
            return;
        }
        act.snackbar("Making the NeoPen printout…", false);
        act.downloads.pdfWithInk(doc, (pdf, inked, error) -> {
            if (pdf == null) {
                act.snackbar("NeoPen: " + (error != null ? error : doc + " could not be read"), true);
                return;
            }
            new Thread(() -> {
                File tmp = new File(act.getCacheDir(), "neopen-src-" + System.nanoTime() + ".pdf");
                try {
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        out.write(pdf);
                    }
                    List<NeoPenMap.Place> places = new ArrayList<>();
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
                         PdfRenderer r = new PdfRenderer(fd)) {
                        if (r.getPageCount() > PATTERNS) {
                            throw new Exception(doc + " has " + r.getPageCount() + " pages; NeoPen paper has " + PATTERNS + " at most");
                        }
                        for (int i = 0; i < r.getPageCount(); i++) {
                            try (PdfRenderer.Page pg = r.openPage(i)) {
                                NeoPenMap.Place p = new NeoPenMap.Place();
                                p.pw = pg.getWidth();
                                p.ph = pg.getHeight();
                                float scale = Math.min(SHEET_W / p.pw, SHEET_H / p.ph);
                                p.fit = 1f / scale;
                                p.ox = (SHEET_W - p.pw * scale) / 2f;
                                p.oy = (SHEET_H - p.ph * scale) / 2f;
                                places.add(p);
                            }
                        }
                    }
                    // The world of the document stacks pages of the first page's size (DocumentPages).
                    for (NeoPenMap.Place p : places) {
                        p.pw = places.get(0).pw;
                        p.ph = places.get(0).ph;
                    }
                    NeoPenMap.Binding b = bind(doc, places);
                    byte[] out = printout(doc, b.slots, tmp, places, false);
                    finish(doc, out, b);
                } catch (Throwable e) {
                    failed(e);
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }, "neopen-print").start();
        });
    }

    private void finish(String doc, byte[] pdf, NeoPenMap.Binding b) throws Exception {
        String base = leaf(doc).replaceAll("(?i)\\.pdf$", "");
        FileTransfers.SavedFile saved = act.transfers.saveToDownloads(base + " (NeoPen).pdf", "application/pdf", pdf, "NeoPen");
        StringBuilder msg = new StringBuilder("NeoPen printout saved: Downloads/Inkside/NeoPen/").append(saved.name)
                .append(". Print at actual size.");
        if (!b.displaced.isEmpty()) {
            msg.append(" Older printouts of ").append(String.join(", ", leaves(b.displaced))).append(" no longer write into Inkside.");
        }
        act.runOnUiThread(() -> {
            if (!act.isDead()) act.snackbar(msg.toString(), true);
            pull();
        });
    }

    private void failed(Throwable e) {
        android.util.Log.w(MainActivity.TAG, "neopen: printout failed", e);
        String why = e.getMessage() != null ? e.getMessage() : e.toString();
        act.runOnUiThread(() -> {
            if (!act.isDead()) act.snackbar("NeoPen printout failed: " + why, true);
        });
    }

    /**
     * The printable PDF: per page the content (from {@code source}, or none for a new document)
     * in C, M and Y, then the Ncode pattern in K over it, the footer, and on the first page of a
     * new document its name and path and the circle to tap.
     */
    byte[] printout(String doc, int[] slots, File source, List<NeoPenMap.Place> places, boolean fresh) throws Exception {
        ExtensionStore.Ext ext = extension();
        File paperFile = ext != null ? ext.paper(PAPER) : null;
        if (paperFile == null) throw new Exception("the NeoPen extension (with its paper) is not installed");
        PDFBoxResourceLoader.init(act.getApplicationContext());
        long started = android.os.SystemClock.elapsedRealtime();
        boolean calibrated;
        synchronized (lock) {
            calibrated = state().getJSONObject("cal").optBoolean("done", false);
        }
        ParcelFileDescriptor fd = null;
        PdfRenderer renderer = null;
        try (PDDocument paper = PDDocument.load(paperFile, MemoryUsageSetting.setupMainMemoryOnly());
             PDDocument out = new PDDocument()) {
            if (source != null) {
                fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
                renderer = new PdfRenderer(fd);
            }
            PDFont regular = PDType1Font.HELVETICA, bold = PDType1Font.HELVETICA_BOLD;
            for (int i = 0; i < slots.length; i++) {
                PDPage page = new PDPage(new PDRectangle(SHEET_W, SHEET_H));
                out.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(out, page)) {
                    if (renderer != null && i < renderer.getPageCount()) {
                        NeoPenMap.Place p = places.get(i);
                        PDImageXObject content = contentImage(out, renderer, i);
                        float w = p.pw / p.fit, h = p.ph / p.fit;
                        try (PdfRenderer.Page pg = renderer.openPage(i)) {
                            w = pg.getWidth() / p.fit;
                            h = pg.getHeight() / p.fit;
                        }
                        cs.drawImage(content, p.ox, SHEET_H - p.oy - h, w, h);
                    }
                    if (i == 0 && fresh) {
                        text(cs, bold, 13f, 12f, 13f, leaf(doc));
                        text(cs, regular, 8.5f, 12f, 18.5f, doc);
                    }
                    if (i == 0 && (fresh || !calibrated)) target(cs, regular);
                    // The dots, in black toner only, over everything.
                    PDImageXObject dots = stencil(paper, slots[i]);
                    float dw = dots.getWidth() * 72f / 600f, dh = dots.getHeight() * 72f / 600f;
                    cs.setNonStrokingColor(0f, 0f, 0f, 1f);
                    cs.drawImage(dots, 0f, SHEET_H - dh, dw, dh);
                    // Below the dots (they end 280 mm down): what this sheet is.
                    String foot = leaf(doc) + "  ·  page " + (i + 1) + " of " + slots.length + "  ·  NeoPen A" + (slots[i] + 1);
                    text(cs, regular, 7.5f, 12f, 288f, foot);
                }
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            out.save(bytes);
            android.util.Log.i(MainActivity.TAG, "neopen: printout of " + doc + ", " + slots.length + " pages, "
                    + (android.os.SystemClock.elapsedRealtime() - started) + " ms");
            return bytes.toByteArray();
        } finally {
            if (renderer != null) renderer.close();
            if (fd != null) fd.close();
        }
    }

    /** Pattern A(k+1): the stencil on page k of the paper. */
    private static PDImageXObject stencil(PDDocument paper, int k) throws Exception {
        PDPage src = paper.getPage(k);
        PDResources res = src.getResources();
        for (COSName name : res.getXObjectNames()) {
            PDXObject x = res.getXObject(name);
            if (x instanceof PDImageXObject && ((PDImageXObject) x).isStencil()) return (PDImageXObject) x;
        }
        throw new Exception("pattern A" + (k + 1) + " is missing from the NeoPen paper");
    }

    /** Page {@code i} of the document as a picture in C, M and Y only (K = 0), so the pen does not see it. */
    private static PDImageXObject contentImage(PDDocument out, PdfRenderer r, int i) throws Exception {
        try (PdfRenderer.Page pg = r.openPage(i)) {
            int w = Math.max(1, Math.round(pg.getWidth() / 72f * CONTENT_DPI));
            int h = Math.max(1, Math.round(pg.getHeight() / 72f * CONTENT_DPI));
            // Very large pages: no more than ~A3 at this resolution.
            float shrink = Math.min(1f, (float) Math.sqrt(12_000_000.0 / ((double) w * h)));
            w = Math.max(1, Math.round(w * shrink));
            h = Math.max(1, Math.round(h * shrink));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                bmp.eraseColor(0xFFFFFFFF); // theme-ok: paper of the printout
                Matrix m = new Matrix();
                m.setScale(w / (float) pg.getWidth(), h / (float) pg.getHeight());
                pg.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                ByteArrayOutputStream packed = new ByteArrayOutputStream();
                try (DeflaterOutputStream z = new DeflaterOutputStream(packed, new Deflater(6))) {
                    int[] row = new int[w];
                    byte[] line = new byte[w * 4];
                    for (int y = 0; y < h; y++) {
                        bmp.getPixels(row, 0, w, 0, y, w, 1);
                        for (int x = 0; x < w; x++) {
                            int c = row[x];
                            int a = (c >>> 24) & 0xFF;
                            int rr = (c >> 16) & 0xFF, gg = (c >> 8) & 0xFF, bb = c & 0xFF;
                            if (a < 255) { // over white
                                rr = 255 - (255 - rr) * a / 255;
                                gg = 255 - (255 - gg) * a / 255;
                                bb = 255 - (255 - bb) * a / 255;
                            }
                            line[4 * x] = (byte) (255 - rr);
                            line[4 * x + 1] = (byte) (255 - gg);
                            line[4 * x + 2] = (byte) (255 - bb);
                            line[4 * x + 3] = 0;
                        }
                        z.write(line);
                    }
                }
                PDImageXObject img = new PDImageXObject(out, new ByteArrayInputStream(packed.toByteArray()), COSName.FLATE_DECODE,
                        w, h, 8, PDDeviceRGB.INSTANCE);
                // PdfBox-Android has no CMYK colour space class; the image is written as one all the same.
                img.getCOSObject().setItem(COSName.COLORSPACE, COSName.DEVICECMYK);
                return img;
            } finally {
                bmp.recycle();
            }
        }
    }

    /** Text at {@code (x, y)} mm from the sheet's top left (baseline), in a dark grey of C, M and Y. */
    private static void text(PDPageContentStream cs, PDFont font, float size, float xMm, float yMm, String s) throws Exception {
        String t = printable(font, s);
        float maxW = SHEET_W - 2 * xMm * PT_PER_MM;
        while (t.length() > 4 && font.getStringWidth(t) / 1000f * size > maxW) t = t.substring(0, t.length() - 2);
        cs.setNonStrokingColor(0.62f, 0.55f, 0.52f, 0f);
        cs.beginText();
        cs.setFont(font, size);
        cs.newLineAtOffset(xMm * PT_PER_MM, SHEET_H - yMm * PT_PER_MM);
        cs.showText(t);
        cs.endText();
    }

    /** What the font can show of {@code s} (Helvetica: Latin-1 and a little more); the rest becomes "?". */
    private static String printable(PDFont font, String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            String ch = new String(Character.toChars(cp));
            try {
                font.getStringWidth(ch);
                sb.append(ch);
            } catch (Exception e) {
                sb.append('?');
            }
        }
        return sb.toString();
    }

    /** The circle to tap once: lines up where the pen's writing lands. */
    private static void target(PDPageContentStream cs, PDFont font) throws Exception {
        float cx = TARGET_X_MM * PT_PER_MM, cy = SHEET_H - TARGET_Y_MM * PT_PER_MM, r = 2.2f * PT_PER_MM;
        float k = 0.5523f * r;
        cs.setStrokingColor(0.62f, 0.55f, 0.52f, 0f);
        cs.setLineWidth(0.6f);
        cs.moveTo(cx + r, cy);
        cs.curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r);
        cs.curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy);
        cs.curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r);
        cs.curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy);
        cs.stroke();
        cs.moveTo(cx - r * 1.6f, cy);
        cs.lineTo(cx + r * 1.6f, cy);
        cs.moveTo(cx, cy - r * 1.6f);
        cs.lineTo(cx, cy + r * 1.6f);
        cs.stroke();
        text(cs, font, 7f, TARGET_X_MM + 4.5f, TARGET_Y_MM + 1f, "Tap the centre once with the pen before writing (lines the writing up)");
    }

    // ---- The pen's writing ------------------------------------------------------------------------

    /** Asks the NeoPen app for new strokes and puts them on their pages. Main thread; cheap when nothing is new. */
    void pull() {
        if (act.isDead()) return;
        synchronized (lock) {
            if (!hasBindings()) return;
            if (pulling) {
                pullAgain = true;
                return;
            }
            pulling = true;
        }
        new Thread(this::fetch, "neopen-pull").start();
    }

    /** Under {@link #lock}. */
    private boolean hasBindings() {
        JSONArray slots = state().optJSONArray("slots");
        for (int k = 0; slots != null && k < slots.length(); k++) if (!slots.isNull(k)) return true;
        return false;
    }

    private JSONObject call(String method, String arg) throws Exception {
        return call(act, authority(), method, arg);
    }

    static JSONObject call(Context ctx, String authority, String method, String arg) throws Exception {
        android.os.Bundle r;
        try {
            r = ctx.getContentResolver().call(authority, method, arg, null);
        } catch (IllegalArgumentException e) {
            throw new Exception("the NeoPen app is not installed");
        }
        String json = r == null ? null : r.getString("json");
        return json == null || json.isEmpty() ? new JSONObject() : new JSONObject(json);
    }

    /** Background: the strokes since the cursor, then {@link #apply} on the main thread. */
    private void fetch() {
        JSONArray got = new JSONArray();
        long cursor;
        synchronized (lock) {
            cursor = state().optLong("cursor", -1);
        }
        long newest = cursor;
        try {
            // Double taps are no writing, and dots at the end may be half of one: those wait.
            NeoPenMagic.Decided decided = magic().scan();
            if (decided.held) act.saveHandler.postDelayed(this::pull, NeoPenTap.QUIET_MS + 50);
            magic().work(null);
            JSONObject first = call("since", String.valueOf(Math.max(0, cursor)));
            long last = first.optLong("last", 0);
            if (cursor < 0) {
                // The first NeoPen document: what the pen wrote before is not for it.
                synchronized (lock) {
                    state().put("cursor", last);
                    save();
                }
                done(null, last);
                return;
            }
            if (last < cursor) {
                // The app's writing was cleared and counts from 1 again.
                cursor = 0;
                newest = 0;
                synchronized (lock) {
                    state().put("cursor", 0L);
                    save();
                }
                first = call("since", "0");
            }
            JSONObject part = first;
            for (int i = 0; i < MAX_PARTS; i++) {
                JSONArray s = part.optJSONArray("strokes");
                for (int j = 0; s != null && j < s.length(); j++) {
                    JSONObject st = s.getJSONObject(j);
                    long seq = st.optLong("seq", newest);
                    if (seq > decided.upTo) continue;
                    if (!decided.taps.contains(seq)) got.put(st);
                    newest = Math.max(newest, seq);
                }
                long next = part.optLong("next", -1);
                if (next < 0) break;
                part = call("since", String.valueOf(next));
            }
            if (newest < cursor) newest = cursor;
        } catch (Throwable e) {
            android.util.Log.i(MainActivity.TAG, "neopen: " + e);
            done(null, -1);
            return;
        }
        done(got.length() > 0 ? got : null, newest);
    }

    private void done(JSONArray strokes, long upTo) {
        act.runOnUiThread(() -> {
            boolean ok = true;
            if (strokes != null && !act.isDead()) {
                try {
                    ok = apply(strokes);
                } catch (Exception e) {
                    android.util.Log.w(MainActivity.TAG, "neopen: writing failed", e);
                    ok = false;
                }
            }
            final boolean written = ok;
            if (ok && !act.isDead()) ok = putOut();
            boolean again;
            synchronized (lock) {
                if (written && upTo >= 0 && upTo != state().optLong("cursor", -1)) {
                    try {
                        state().put("cursor", upTo);
                    } catch (Exception ignored) {
                    }
                    save();
                }
                pulling = false;
                again = pullAgain;
                pullAgain = false;
            }
            if (!ok) {
                // The user is writing on the screen: try again in a moment.
                act.saveHandler.postDelayed(this::pull, 1500);
            } else if (again) {
                pull();
            }
        });
    }

    /**
     * Puts the strokes ({seq, pg "section.owner.note.page", p: [[x, y (mm), pressure 0..1]]}) on their pages. Main
     * thread. False when the open document could not take them now (nothing is written then).
     */
    boolean apply(JSONArray strokes) throws Exception {
        Map<String, List<Object[]>> byDoc = new LinkedHashMap<>();
        boolean lined = false;
        synchronized (lock) {
            JSONObject cal = state().getJSONObject("cal");
            JSONArray slots = state().getJSONArray("slots");
            for (int i = 0; i < strokes.length(); i++) {
                JSONObject st = strokes.getJSONObject(i);
                String pg = st.optString("pg", "");
                JSONArray pts = st.optJSONArray("p");
                if (pg.isEmpty() || pts == null || pts.length() == 0) continue;
                int dot = pg.lastIndexOf('.');
                if (dot <= 0) continue;
                String note = pg.substring(0, dot);
                long ncodePage;
                try {
                    ncodePage = Long.parseLong(pg.substring(dot + 1));
                } catch (NumberFormatException e) {
                    continue;
                }
                if (!cal.optBoolean("done", false) && NeoPenMap.lineUp(cal, slots, note, ncodePage, pts)) {
                    lined = true;
                    continue;
                }
                if (cal.optBoolean("done", false) && !note.equals(cal.optString("note"))) continue; // other paper
                int k = (int) (ncodePage - 1 - cal.optInt("pageOffset", 0));
                if (k < 0 || k >= PATTERNS) continue;
                NeoPenMap.Place place = NeoPenMap.Place.of(slots.optJSONObject(k));
                if (place == null) continue;
                List<Object[]> list = byDoc.get(place.doc);
                if (list == null) {
                    list = new ArrayList<>();
                    byDoc.put(place.doc, list);
                }
                list.add(new Object[]{place, pts});
            }
            if (lined) save();
        }
        if (lined) act.snackbar("NeoPen: the pen is lined up with the printout", false);
        float dx, dy;
        synchronized (lock) {
            JSONObject cal = state().getJSONObject("cal");
            dx = (float) cal.optDouble("dx", 0);
            dy = (float) cal.optDouble("dy", 0);
        }
        NeoPenMap.Look look = NeoPenMap.Look.of(act.extensions.store.settings(EXTENSION));
        String open = act.canvas != null && act.canvas.hasDocument() ? act.canvas.getDocumentPath() : null;
        for (Map.Entry<String, List<Object[]>> e : byDoc.entrySet()) {
            String doc = e.getKey();
            boolean isOpen = doc.equals(open);
            int color;
            String colorName;
            JSONObject slice = null;
            if (isOpen) {
                color = act.canvas.getInkColor();
                colorName = act.canvas.getInkName();
            } else {
                slice = act.docStore != null ? act.docStore.get(doc) : null;
                color = slice != null ? slice.optInt("inkColor", 0xFF4C8DFF) : 0xFF4C8DFF; // theme-ok: ink colour (content), as InkAppend
                colorName = slice != null ? slice.optString("inkName", "blue") : "blue";
            }
            JSONArray records = new JSONArray();
            int pagesNeeded = 0;
            for (Object[] item : e.getValue()) {
                NeoPenMap.Place place = (NeoPenMap.Place) item[0];
                JSONObject rec = NeoPenMap.record(place, (JSONArray) item[1], dx, dy, color, colorName, look);
                if (rec != null) records.put(rec);
                pagesNeeded = Math.max(pagesNeeded, place.page + 1);
            }
            if (records.length() == 0) continue;
            if (isOpen) {
                int added = act.canvas.addPlacedInk(records);
                if (added < 0) return false;
                if (pagesNeeded > act.canvas.getDocumentPageCount()) act.documents.appendDocumentPageFromOvershoot();
            } else {
                if (act.docStore == null) return false;
                if (slice == null) {
                    if (act.localWorkspace == null || !new File(act.localWorkspace.root(), doc).isFile()) continue; // gone
                    slice = new JSONObject();
                    slice.put("documentPath", doc);
                    slice.put("pageCount", pagesNeeded);
                }
                JSONArray ink = slice.optJSONArray("strokes");
                if (ink == null) {
                    ink = new JSONArray();
                    slice.put("strokes", ink);
                }
                for (int i = 0; i < records.length(); i++) ink.put(records.get(i));
                if (pagesNeeded > slice.optInt("pageCount", 0)) slice.put("pageCount", pagesNeeded);
                act.docStore.put(doc, slice);
            }
            act.persistence.scheduleSave();
        }
        return true;
    }

    private NeoPenMagic magic() {
        return NeoPenMagic.get(act);
    }

    /** The app is in front again: what the pen wrote meanwhile, and what its double taps came to. */
    void onResume() {
        magic().shown(act);
        pull();
    }

    /**
     * What double taps left for documents ({@link NeoPenMagic#out}): a result behind the line it
     * belongs to, or dots that were writing after all. False when the open document could not
     * take it now; it stays on the list then.
     */
    private boolean putOut() {
        int done = 0;
        boolean ok = true;
        for (JSONObject o : magic().out()) {
            try {
                JSONArray dots = o.optJSONArray("dots");
                ok = dots != null ? apply(dots) : putText(o);
            } catch (Exception e) {
                android.util.Log.w(MainActivity.TAG, "neopen: result not placed", e);
            }
            if (!ok) break;
            done++;
        }
        magic().outDone(done);
        return ok;
    }

    private boolean putText(JSONObject o) throws Exception {
        String doc = o.getString("doc");
        android.graphics.RectF line = new android.graphics.RectF((float) o.getDouble("l"), (float) o.getDouble("t"),
                (float) o.getDouble("r"), (float) o.getDouble("b"));
        CanvasTextField tf = CodeCanvasView.resultField(o.getString("text"), line, (float) o.optDouble("pageWidth", 0));
        if (act.canvas != null && act.canvas.hasDocument() && doc.equals(act.canvas.getDocumentPath())) {
            if (!act.canvas.addPlacedText(tf)) return false;
        } else {
            if (act.docStore == null) return false;
            JSONObject slice = act.docStore.get(doc);
            if (slice == null) return true; // the document is gone
            JSONArray texts = slice.optJSONArray("textFields");
            if (texts == null) {
                texts = new JSONArray();
                slice.put("textFields", texts);
            }
            texts.put(tf.toJson());
            act.docStore.put(doc, slice);
        }
        act.persistence.scheduleSave();
        return true;
    }

    private static String leaf(String p) {
        return p.substring(p.lastIndexOf('/') + 1);
    }

    private static List<String> leaves(List<String> ps) {
        List<String> out = new ArrayList<>();
        for (String p : ps) out.add(leaf(p));
        return out;
    }

    /**
     * The NeoPen app's nudge that the pen wrote (no data in it): the open app asks for the strokes
     * (with Inkside closed they wait until it opens). A double tap is acted on either way
     * ({@link NeoPenMagic}); unless the app is in front the broadcast is held open meanwhile, or
     * Android would freeze the app before the computer has answered.
     */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Extensions e = ExtensionCalls.live();
            MainActivity a = e != null ? e.app() : null;
            if (a != null) a.neoPen.pull();
            if (a != null && a.hasWindowFocus()) return;
            PendingResult hold = goAsync();
            NeoPenMagic.get(context).nudged(hold::finish);
        }
    }
}
