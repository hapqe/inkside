package me.hapke.inkside;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.util.DisplayMetrics;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * PDF page stack for the canvas — Lineage/AOSP style.
 *
 * <p>Each file page is rasterised once at roughly full-screen resolution via
 * {@link PdfRenderer} (PDFium) on a background thread, then blit. No tile atlas,
 * no zoom-chasing re-renders: pan/zoom just transforms the cached bitmaps.
 */
final class DocumentPages {
    static final float PAGE_GAP = 28f;
    /** Cap on a full-page bitmap edge (GPU / memory). */
    private static final int MAX_PAGE_DIM = 4096;
    private static final float SHADOW_DX = 3f;
    private static final float SHADOW_DY = 4f;
    private static final long CACHE_BUDGET_BYTES = 180L * 1024 * 1024;
    private static final int CACHE_MIN_PAGES = 2;
    private static final int EAGER_PAGES = 3;
    /** Full-res pages kept ready on each side of what is on screen. */
    private static final int PREFETCH_PAGES = 1;
    /**
     * Long edge of the low-res stand-in kept for every page.
     *
     * <p>A full-res page costs ~47MB here, so only about three fit in the budget:
     * scrolling evicted them and each page then rasterised as it came into view,
     * in plain sight. A preview is ~1/17th of that, so the whole document stays
     * cached and a page is never blank — it arrives soft and sharpens a frame or
     * two later.
     */
    private static final int PREVIEW_LONG_EDGE = 760;
    /**
     * ~50 A4 previews: most documents are fully covered in low res. Previews are RGB_565
     * (white paper, no alpha, soft anyway): half the memory of ARGB for the same pages.
     */
    private static final long PREVIEW_BUDGET_BYTES = 40L * 1024 * 1024;
    private static final int PREVIEW_MIN_PAGES = 8;
    /** Low-res pages kept ready on each side of the view, ahead of a fast scroll. */
    private static final int PREVIEW_PREFETCH_PAGES = 4;

    String path = "";
    int pageCount;
    float pageWidth = PdfDocumentIo.A4_WIDTH_PT;
    float pageHeight = PdfDocumentIo.A4_HEIGHT_PT;
    boolean blankOwned;
    int filePageCount;
    int blankPrefix;
    /**
     * An app-made document whose file is only empty pages: they are drawn as paper, never
     * from page bitmaps, and the document grows or shrinks without being opened again.
     */
    private volatile boolean paperOnly;

    private static final class PageBmp {
        final Bitmap bmp;

        PageBmp(Bitmap bmp) {
            this.bmp = bmp;
        }
    }

    private PdfRenderer renderer;
    private ParcelFileDescriptor pfd;
    private File cacheFile;
    /** Content hash of the open PDF ({@link CodeCanvasView#hashBytes}); keys every cache below. */
    long contentKey;
    /** Where this document's previews are kept between opens, or null. */
    private File previewDir;

    /**
     * Pages of documents closed recently, so switching back to one shows it at once
     * instead of rasterising it again. Previews are kept whole; full-res pages only
     * for what was on screen — the page you come back to.
     */
    private static final class Parked {
        final LinkedHashMap<Integer, Bitmap> previews;
        final LinkedHashMap<Integer, Bitmap> pages;
        final float displayScale;
        final int viewFirst;
        final int viewLast;

        Parked(LinkedHashMap<Integer, Bitmap> previews, LinkedHashMap<Integer, Bitmap> pages,
               float displayScale, int viewFirst, int viewLast) {
            this.previews = previews;
            this.pages = pages;
            this.displayScale = displayScale;
            this.viewFirst = viewFirst;
            this.viewLast = viewLast;
        }

        long bytes() {
            long b = 0;
            for (Bitmap x : previews.values()) b += x.getByteCount();
            for (Bitmap x : pages.values()) b += x.getByteCount();
            return b;
        }
    }

    /**
     * Was 160 MB over six documents, most of it whole sets of previews that the disk
     * preview cache brings back in a few ms anyway. Now: the pages on screen plus the
     * previews around them, for the last three documents.
     */
    private static final long PARKED_BUDGET_BYTES = 100L * 1024 * 1024;
    private static final int PARKED_MAX_DOCS = 3;
    /** Previews parked on each side of the pages that were on screen. */
    private static final int PARKED_PREVIEW_PAGES = 6;
    /** Most recently closed last. */
    private static final LinkedHashMap<Long, Parked> PARKED = new LinkedHashMap<>();
    /** Documents whose previews stay on disk; older ones are deleted. */
    private static final int DISK_PREVIEW_DOCS = 40;
    /** Copies of PDF bytes handed to PdfRenderer; one per recently open document. */
    private static final int DISK_PDF_COPIES = 6;
    private static final int PREVIEW_JPEG_QUALITY = 88;
    private final Object renderLock = new Object();
    private final Object cacheLock = new Object();
    private final LinkedHashMap<Integer, PageBmp> pageCache =
            new LinkedHashMap<>(16, 0.75f, /*accessOrder*/ true);
    private final Set<Integer> pending = new HashSet<>();
    private final LinkedHashMap<Integer, Bitmap> previewCache =
            new LinkedHashMap<>(16, 0.75f, /*accessOrder*/ true);
    private final Set<Integer> previewPending = new HashSet<>();
    /** Requested previews not yet started; the worker takes the one nearest the view. */
    private final Set<Integer> previewQueue = new HashSet<>();
    /**
     * Previews render through their own PdfRenderer (one open page per renderer), so a
     * soft page never waits behind a ~47MB full-res raster — that wait is what left
     * pages blank while scrolling.
     */
    private PdfRenderer previewRenderer;
    private ParcelFileDescriptor previewPfd;
    private final Object previewRenderLock = new Object();
    /**
     * File pages whose pixels changed since the scene last took them. A scroll-time
     * redraw that only fills the newly exposed strip redraws these areas too.
     */
    private final Set<Integer> landedPages = new HashSet<>();
    /** File-page range last drawn (UI or rebuild thread); steers queues and eviction. */
    private volatile int viewFirst;
    private volatile int viewLast;
    private final Paint pageBmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private ExecutorService pageExecutor;
    /** Previews have their own thread so a slow full-res page never holds them up. */
    private ExecutorService previewExecutor;
    private volatile int docGen;
    private Runnable pageReadyListener;
    /** Fixed raster scale chosen at open from the display size. */
    private float displayScale = 2.5f;

    private final Paint pageShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Page edges, on light and on dark paper (two paints: pages are drawn from several threads). */
    private final Paint pageBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pageBorderDark = new Paint();
    /**
     * Mutated while drawing (colour, style, xfermode), and pages are drawn from several
     * threads at once — the UI thread plus the parallel scroll redraw — so one each.
     */
    private final ThreadLocal<Paint> pageRuleTl =
            ThreadLocal.withInitial(() -> new Paint(Paint.ANTI_ALIAS_FLAG));
    private final ThreadLocal<Paint> pageTintTl =
            ThreadLocal.withInitial(() -> new Paint(Paint.ANTI_ALIAS_FLAG));
    private static final android.graphics.PorterDuffXfermode MULTIPLY =
            new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.MULTIPLY);
    private static final android.graphics.PorterDuffXfermode DARKEN =
            new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DARKEN);

    private static boolean isDarkPaper(int argb) {
        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 < 140;
    }

    static final String STYLE_BLANK = "blank";
    static final String STYLE_GRID = "grid";
    static final String STYLE_LINES = "lines";
    static final String STYLE_DOTS = "dots";

    int paperOverride;
    String pageStyle = STYLE_BLANK;
    float ruleScale = 1f;
    static final float RULE_SCALE_MIN = 0.5f;
    static final float RULE_SCALE_MAX = 2.5f;
    private final java.util.HashMap<Integer, int[]> paperByPage = new java.util.HashMap<>();
    private final java.util.HashMap<Integer, String> styleByPage = new java.util.HashMap<>();

    boolean hasLook() {
        if (paperOverride != 0) return true;
        if (pageStyle != null && !STYLE_BLANK.equals(pageStyle)) return true;
        if (!paperByPage.isEmpty()) return true;
        for (String st : styleByPage.values()) {
            if (st != null && !STYLE_BLANK.equals(st)) return true;
        }
        return false;
    }

    int paperForPage(int index) {
        int[] v = paperByPage.get(index);
        return v != null ? v[0] : paperOverride;
    }

    float ruleScaleForPage(int index) {
        int[] v = paperByPage.get(index);
        if (v == null) return clampRuleScale(ruleScale);
        if (v.length < 2 || v[1] <= 0) return 1f;
        return clampRuleScale(v[1] / 10f);
    }

    static float clampRuleScale(float v) {
        if (!(v > 0f)) return 1f;
        return Math.max(RULE_SCALE_MIN, Math.min(RULE_SCALE_MAX, v));
    }

    private static int[] paperEntry(int paper, float scale) {
        return new int[] {paper, Math.round(clampRuleScale(scale) * 10f)};
    }

    String styleForPage(int index) {
        String v = styleByPage.get(index);
        return v != null ? v : (pageStyle == null ? STYLE_BLANK : pageStyle);
    }

    /** Page looks follow their pages to a new order (see CodeCanvasView.applyPageOrder). */
    void remapPageLooks(int[] order) {
        java.util.HashMap<Integer, int[]> papers = new java.util.HashMap<>();
        java.util.HashMap<Integer, String> styles = new java.util.HashMap<>();
        for (int j = 0; j < order.length; j++) {
            int i = order[j];
            if (i < 0) continue;
            int[] paper = paperByPage.get(i);
            if (paper != null) papers.put(j, paper.clone());
            String style = styleByPage.get(i);
            if (style != null) styles.put(j, style);
        }
        paperByPage.clear();
        paperByPage.putAll(papers);
        styleByPage.clear();
        styleByPage.putAll(styles);
    }

    void setPageLook(int index, int paper, String style, float scale) {
        paperByPage.put(index, paperEntry(paper, scale));
        styleByPage.put(index, style == null ? STYLE_BLANK : style);
    }

    void setAllPagesLook(int paper, String style, float scale) {
        paperByPage.clear();
        styleByPage.clear();
        paperOverride = paper;
        pageStyle = style == null ? STYLE_BLANK : style;
        ruleScale = clampRuleScale(scale);
    }

    void setDefaultLook(int paper, String style, float scale) {
        for (int i = 0; i < pageCount; i++) {
            if (!paperByPage.containsKey(i)) {
                paperByPage.put(i, paperEntry(paperOverride, ruleScale));
            }
            if (!styleByPage.containsKey(i)) styleByPage.put(i, pageStyle);
        }
        paperOverride = paper;
        pageStyle = style == null ? STYLE_BLANK : style;
        ruleScale = clampRuleScale(scale);
    }

    org.json.JSONObject looksToJson() throws Exception {
        org.json.JSONObject o = new org.json.JSONObject();
        for (java.util.Map.Entry<Integer, int[]> e : paperByPage.entrySet()) {
            org.json.JSONObject row = new org.json.JSONObject();
            row.put("paper", e.getValue()[0]);
            row.put("size", e.getValue().length > 1 ? e.getValue()[1] : 10);
            String st = styleByPage.get(e.getKey());
            row.put("style", st == null ? STYLE_BLANK : st);
            o.put(String.valueOf(e.getKey()), row);
        }
        return o;
    }

    void looksFromJson(org.json.JSONObject o) {
        paperByPage.clear();
        styleByPage.clear();
        if (o == null) return;
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            org.json.JSONObject row = o.optJSONObject(k);
            if (row == null) continue;
            try {
                int idx = Integer.parseInt(k);
                paperByPage.put(idx, new int[] {
                        row.optInt("paper", 0), row.optInt("size", 10)});
                styleByPage.put(idx, row.optString("style", STYLE_BLANK));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    DocumentPages() {
        pageShadow.setColor(0x40000000);
        pageShadow.setStyle(Paint.Style.FILL);
        pageBorder.setStyle(Paint.Style.STROKE);
        pageBorder.setStrokeWidth(1f);
        pageBorder.setColor(0x33000000);
        pageBorderDark.setStyle(Paint.Style.STROKE);
        pageBorderDark.setStrokeWidth(0f);
        pageBorderDark.setColor(0x24FFFFFF);
    }

    /**
     * On dark paper a hairline, one screen pixel at any zoom and barely lighter than the
     * paper: just enough to tell black pages on a black canvas apart. It was 40% white and
     * grew with the zoom, a white frame around every page.
     */
    private void drawPageBorder(Canvas canvas, RectF page, int paper) {
        canvas.drawRect(page, isDarkPaper(paper) ? pageBorderDark : pageBorder);
    }

    void setPageReadyListener(Runnable listener) {
        pageReadyListener = listener;
    }

    /**
     * Kept for call-site compatibility; see {@link #updateDetail} for zoom sharpness.
     */
    void setRenderScale(float viewScale, boolean settled) {
        // no-op
    }

    // ---- Zoom detail: the visible part of each page re-rendered at screen resolution ----

    /**
     * The base bitmaps are about one screen wide, so zooming far into a page upsampled
     * them and text went soft. Once the view settles above that resolution, the part
     * of each visible page that is on screen is rendered again at exactly the view's
     * scale and drawn over the base. Nothing re-renders while a gesture is running.
     */
    private static final class Detail {
        final int fileIdx;
        final RectF world;
        final Bitmap bmp;

        Detail(int fileIdx, RectF world, Bitmap bmp) {
            this.fileIdx = fileIdx;
            this.world = world;
            this.bmp = bmp;
        }
    }

    /** Pixel budget for all detail patches together (~48MB ARGB). */
    private static final long DETAIL_MAX_PIXELS = 12L * 1024 * 1024;
    /** What all patches together may keep, the latest pass and earlier ones at the same zoom. */
    private static final long DETAIL_KEEP_PIXELS = 20L * 1024 * 1024;
    private static final int DETAIL_MAX_DIM = 8192;
    /** Only bother once the base bitmap would be stretched by more than this. */
    private static final float DETAIL_MIN_GAIN = 1.15f;

    private volatile List<Detail> details = new ArrayList<>();
    private final RectF detailCovered = new RectF();
    private volatile float detailScale;
    private final RectF detailWantRect = new RectF();
    private float detailWantScale;
    private volatile int detailReqId;
    private ExecutorService detailExecutor;

    /**
     * @param visibleWorld the part of the world on screen right now
     * @param viewScale    screen px per world unit
     * @param settled      false while panning / pinching / flinging
     */
    void updateDetail(RectF visibleWorld, float viewScale, boolean settled) {
        if (!isOpen() || !settled || visibleWorld == null || visibleWorld.isEmpty()) return;
        if (viewScale <= displayScale * DETAIL_MIN_GAIN) {
            // Base bitmaps are sharp enough here; drop patches so memory goes back.
            if (!details.isEmpty()) {
                details = new ArrayList<>();
                synchronized (cacheLock) {
                    detailCovered.setEmpty();
                }
            }
            detailWantRect.setEmpty();
            return;
        }
        boolean sameScale = Math.abs(viewScale - detailScale) <= detailScale * 0.02f;
        boolean covered;
        synchronized (cacheLock) {
            covered = detailCovered.contains(visibleWorld);
        }
        if (sameScale && covered) return;
        boolean wantSame = Math.abs(viewScale - detailWantScale) <= detailWantScale * 0.02f;
        if (wantSame && detailWantRect.contains(visibleWorld)) return;  // already queued

        // A little margin so small pans after settling stay sharp.
        RectF want = new RectF(visibleWorld);
        want.inset(-visibleWorld.width() * 0.1f, -visibleWorld.height() * 0.1f);
        detailWantRect.set(want);
        detailWantScale = viewScale;
        final int reqId = ++detailReqId;
        final int gen = docGen;
        final float scale = viewScale;
        final RectF area = new RectF(want);
        if (detailExecutor == null) {
            detailExecutor = Pools.create("cc-pdf-detail", 1, Thread.NORM_PRIORITY - 1);
        }
        try {
            detailExecutor.execute(() -> renderDetails(reqId, gen, area, scale));
        } catch (RuntimeException ignored) {
        }
    }

    private void renderDetails(int reqId, int gen, RectF area, float scale) {
        if (reqId != detailReqId || gen != docGen) return;  // superseded
        float stride = pageHeight + PAGE_GAP;
        int first = Math.max(0, (int) Math.floor(area.top / stride));
        int last = Math.min(pageCount - 1, (int) Math.floor(area.bottom / stride));
        List<RectF> rects = new ArrayList<>();
        List<Integer> files = new ArrayList<>();
        double pixels = 0;
        for (int i = first; i <= last; i++) {
            int fileIdx = i - blankPrefix;
            if (!hasPageBitmap(fileIdx)) continue;
            RectF page = pageBounds(i);
            RectF r = new RectF();
            if (!r.setIntersect(page, area)) continue;
            rects.add(r);
            files.add(fileIdx);
            pixels += (double) r.width() * r.height() * scale * scale;
        }
        if (rects.isEmpty()) return;
        // Stay inside the memory budget by lowering the patch scale (still far sharper).
        float s = scale;
        if (pixels > DETAIL_MAX_PIXELS) s *= (float) Math.sqrt(DETAIL_MAX_PIXELS / pixels);
        for (RectF r : rects) {
            float maxEdge = Math.max(r.width(), r.height()) * s;
            if (maxEdge > DETAIL_MAX_DIM) s *= DETAIL_MAX_DIM / maxEdge;
        }
        if (s <= displayScale * 1.05f) return;

        List<Detail> out = new ArrayList<>();
        for (int k = 0; k < rects.size(); k++) {
            if (reqId != detailReqId || gen != docGen) return;
            RectF r = rects.get(k);
            int fileIdx = files.get(k);
            int w = Math.max(1, Math.round(r.width() * s));
            int h = Math.max(1, Math.round(r.height() * s));
            Bitmap bmp;
            try {
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            } catch (OutOfMemoryError oom) {
                return;
            }
            bmp.eraseColor(Color.WHITE);
            synchronized (renderLock) {
                if (renderer == null || gen != docGen) return;
                try (PdfRenderer.Page page = renderer.openPage(fileIdx)) {
                    int pw = Math.max(1, page.getWidth());
                    int ph = Math.max(1, page.getHeight());
                    RectF pb = pageBounds(fileIdx + blankPrefix);
                    // Page points → world (pages are stretched to the first page's size)
                    // → patch pixels.
                    android.graphics.Matrix m = new android.graphics.Matrix();
                    m.setScale(s * pageWidth / pw, s * pageHeight / ph);
                    m.postTranslate((pb.left - r.left) * s, (pb.top - r.top) * s);
                    page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                } catch (Exception e) {
                    return;
                }
            }
            bmp.setHasAlpha(false);
            out.add(new Detail(fileIdx, new RectF(r), bmp));
        }
        if (reqId != detailReqId || gen != docGen) return;
        // Patches made earlier at this zoom stay too, within the budget: panning back to
        // text that was sharp shows it sharp at once instead of soft until the next pass.
        List<Detail> previous = details;
        if (Math.abs(scale - detailScale) <= detailScale * 0.02f && !previous.isEmpty()) {
            long kept = 0;
            for (Detail d : out) kept += (long) d.bmp.getWidth() * d.bmp.getHeight();
            List<Detail> merged = new ArrayList<>();
            for (int k = previous.size() - 1; k >= 0; k--) {
                Detail d = previous.get(k);
                if (d.bmp.isRecycled() || area.contains(d.world)) continue;
                long px = (long) d.bmp.getWidth() * d.bmp.getHeight();
                if (kept + px > DETAIL_KEEP_PIXELS) continue;
                kept += px;
                merged.add(0, d);
            }
            // Older first, so the fresh patches draw over them.
            merged.addAll(out);
            out = merged;
        }
        details = out;
        synchronized (cacheLock) {
            for (Detail d : out) landedPages.add(d.fileIdx);
            detailCovered.set(area);
        }
        detailScale = scale;
        Runnable cb = pageReadyListener;
        if (cb != null) cb.run();
    }

    private void drawDetails(Canvas canvas, int fileIdx, RectF page) {
        List<Detail> snapshot = details;
        if (snapshot.isEmpty()) return;
        for (int k = 0; k < snapshot.size(); k++) {
            Detail d = snapshot.get(k);
            if (d.fileIdx != fileIdx || d.bmp.isRecycled()) continue;
            if (!RectF.intersects(d.world, page)) continue;
            canvas.drawBitmap(d.bmp, null, d.world, pageBmpPaint);
        }
    }

    // ---- Text selection (PdfRenderer text APIs, Android 15+) ----

    /** A run of selected PDF text and where it sits, in world coordinates. */
    static final class TextSelection {
        final int pageIndex;
        final String text;
        final List<RectF> rects;

        TextSelection(int pageIndex, String text, List<RectF> rects) {
            this.pageIndex = pageIndex;
            this.text = text;
            this.rects = rects;
        }
    }

    static boolean supportsTextSelection() {
        return android.os.Build.VERSION.SDK_INT >= 35;
    }

    /**
     * Select the text between two world points on page {@code pageIndex} — both
     * points the same selects the word there. Null when the page has no text there.
     */
    TextSelection selectText(int pageIndex, float wx0, float wy0, float wx1, float wy1) {
        if (!supportsTextSelection() || !isOpen()) return null;
        int fileIdx = pageIndex - blankPrefix;
        if (!hasPageBitmap(fileIdx)) return null;
        RectF pb = pageBounds(pageIndex);
        synchronized (renderLock) {
            if (renderer == null) return null;
            try (PdfRenderer.Page page = renderer.openPage(fileIdx)) {
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                float sx = pw / pageWidth;
                float sy = ph / pageHeight;
                android.graphics.Point p0 = new android.graphics.Point(
                        clampI(Math.round((wx0 - pb.left) * sx), 0, pw),
                        clampI(Math.round((wy0 - pb.top) * sy), 0, ph));
                android.graphics.Point p1 = new android.graphics.Point(
                        clampI(Math.round((wx1 - pb.left) * sx), 0, pw),
                        clampI(Math.round((wy1 - pb.top) * sy), 0, ph));
                android.graphics.pdf.models.selection.PageSelection sel = page.selectContent(
                        new android.graphics.pdf.models.selection.SelectionBoundary(p0),
                        new android.graphics.pdf.models.selection.SelectionBoundary(p1));
                if (sel == null) return null;
                StringBuilder text = new StringBuilder();
                List<RectF> rects = new ArrayList<>();
                List<android.graphics.pdf.content.PdfPageTextContent> parts =
                        sel.getSelectedTextContents();
                if (parts == null) return null;
                for (android.graphics.pdf.content.PdfPageTextContent c : parts) {
                    if (c == null) continue;
                    if (c.getText() != null) text.append(c.getText());
                    List<RectF> bounds = c.getBounds();
                    if (bounds == null) continue;
                    for (RectF b : bounds) {
                        rects.add(new RectF(
                                pb.left + b.left / sx, pb.top + b.top / sy,
                                pb.left + b.right / sx, pb.top + b.bottom / sy));
                    }
                }
                String t = text.toString().trim();
                if (t.isEmpty() || rects.isEmpty()) return null;
                return new TextSelection(pageIndex, t, rects);
            } catch (Throwable e) {
                return null;
            }
        }
    }

    private static int clampI(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    boolean isOpen() {
        return path != null && !path.isEmpty() && pageCount > 0;
    }

    void close() {
        ExecutorService dying;
        ExecutorService dyingPreview;
        synchronized (cacheLock) {
            docGen++;
            parkCurrent();
            contentKey = 0L;
            previewDir = null;
            pageCache.clear();
            pending.clear();
            previewCache.clear();
            previewPending.clear();
            previewQueue.clear();
            landedPages.clear();
            dying = pageExecutor;
            pageExecutor = null;
            dyingPreview = previewExecutor;
            previewExecutor = null;
        }
        if (dying != null) dying.shutdownNow();
        if (dyingPreview != null) dyingPreview.shutdownNow();
        details = new ArrayList<>();
        synchronized (cacheLock) {
            detailCovered.setEmpty();
        }
        detailWantRect.setEmpty();
        detailScale = 0f;
        detailWantScale = 0f;
        detailReqId++;
        synchronized (previewRenderLock) {
            if (previewRenderer != null) {
                try { previewRenderer.close(); } catch (Exception ignored) {}
                previewRenderer = null;
            }
            if (previewPfd != null) {
                try { previewPfd.close(); } catch (Exception ignored) {}
                previewPfd = null;
            }
        }
        synchronized (renderLock) {
            if (renderer != null) {
                try { renderer.close(); } catch (Exception ignored) {}
                renderer = null;
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Exception ignored) {}
                pfd = null;
            }
            cacheFile = null;
            path = "";
            pageCount = 0;
            filePageCount = 0;
            blankPrefix = 0;
            blankOwned = false;
            paperOnly = false;
        }
    }

    /**
     * Only the page geometry, as {@link #open} works it out, for drawing a document's
     * annotations into an export without showing it: nothing is rendered or cached.
     * {@code pageWidth} and {@code pageHeight} are the first PDF page's, as PdfRenderer gives them.
     */
    void openForExport(String workspacePath, int pdfPageCount, float firstPageWidth, float firstPageHeight,
                       int annotationPageCount, boolean blankOwnedFlag, int savedBlankPrefix) {
        close();
        path = workspacePath == null ? "" : workspacePath;
        blankOwned = blankOwnedFlag;
        filePageCount = Math.max(1, pdfPageCount);
        pageWidth = firstPageWidth;
        pageHeight = firstPageHeight;
        int ann = Math.max(1, annotationPageCount);
        int virtual = Math.max(0, ann - filePageCount);
        blankPrefix = Math.max(0, Math.min(Math.max(0, savedBlankPrefix), virtual));
        pageCount = Math.max(filePageCount + blankPrefix, ann);
    }

    void open(Context ctx, String workspacePath, byte[] pdfBytes, int annotationPageCount,
              boolean blankOwnedFlag) throws Exception {
        open(ctx, workspacePath, pdfBytes, annotationPageCount, blankOwnedFlag, 0);
    }

    void open(Context ctx, String workspacePath, byte[] pdfBytes, int annotationPageCount,
              boolean blankOwnedFlag, int savedBlankPrefix) throws Exception {
        close();
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new Exception("empty PDF");
        }
        path = workspacePath == null ? "" : workspacePath;
        blankOwned = blankOwnedFlag;
        paperOnly = blankOwnedFlag && BlankPdf.isBlank(pdfBytes);
        long key = CodeCanvasView.hashBytes(pdfBytes);
        // Named by content: reopening the same PDF reuses the copy already on disk.
        cacheFile = new File(ctx.getCacheDir(), "doc-" + Long.toHexString(key) + ".pdf");
        if (cacheFile.length() != pdfBytes.length) {
            if (!Documents.writeCacheFile(cacheFile, pdfBytes)) throw new Exception("could not write PDF cache");
        } else {
            cacheFile.setLastModified(System.currentTimeMillis());
        }
        pfd = ParcelFileDescriptor.open(cacheFile, ParcelFileDescriptor.MODE_READ_ONLY);
        renderer = new PdfRenderer(pfd);
        filePageCount = renderer.getPageCount();
        if (filePageCount <= 0) throw new Exception("PDF has no pages");
        try (PdfRenderer.Page page0 = renderer.openPage(0)) {
            pageWidth = page0.getWidth();
            pageHeight = page0.getHeight();
        }
        try {
            ParcelFileDescriptor ppfd =
                    ParcelFileDescriptor.open(cacheFile, ParcelFileDescriptor.MODE_READ_ONLY);
            synchronized (previewRenderLock) {
                previewPfd = ppfd;
                previewRenderer = new PdfRenderer(ppfd);
            }
        } catch (Exception e) {
            // Previews fall back to the shared renderer — slower, still correct.
            synchronized (previewRenderLock) {
                if (previewPfd != null) {
                    try { previewPfd.close(); } catch (Exception ignored) {}
                }
                previewPfd = null;
                previewRenderer = null;
            }
        }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        // Full-screen quality: page width maps to the wider screen edge, with a
        // little oversample. Side-panel resize does not change this.
        float screen = Math.max(dm.widthPixels, dm.heightPixels);
        displayScale = Math.min(
                MAX_PAGE_DIM / Math.max(pageWidth, pageHeight),
                Math.max(2f, screen / Math.max(1f, pageWidth)));

        int ann = Math.max(1, annotationPageCount);
        int virtual = Math.max(0, ann - filePageCount);
        blankPrefix = Math.max(0, Math.min(Math.max(0, savedBlankPrefix), virtual));
        pageCount = Math.max(filePageCount + blankPrefix, ann);

        File root = new File(ctx.getCacheDir(), "pdf-previews");
        File dir = new File(root, Long.toHexString(key));
        if (dir.isDirectory() || dir.mkdirs()) {
            dir.setLastModified(System.currentTimeMillis());
        } else {
            dir = null;
        }
        viewFirst = 0;
        viewLast = 0;
        synchronized (cacheLock) {
            contentKey = key;
            previewDir = dir;
            adoptParked(key);
        }
        pruneDiskCaches(ctx.getCacheDir(), root, cacheFile, dir);
        // No full-res raster here: open() runs on the UI thread and that page alone
        // took a good part of a second. primeView() puts a soft page up at once and
        // the sharp one follows from the worker.
        for (int i = 0; i < Math.min(filePageCount, EAGER_PAGES); i++) {
            requestPage(i);
        }
        // Low-res pass over as much of the document as the preview budget holds, so
        // scrolling finds a page already there. The worker goes nearest-first, so a
        // restored mid-document view fills in around itself before anything else.
        for (int i = 0; i < Math.min(filePageCount, previewBudgetPages()); i++) {
            requestPreview(i);
        }
    }

    /**
     * Makes sure document pages {@code first..last} (the view right after open) have
     * at least their low-res page, so the first frame is never blank: from memory,
     * from disk, or rendered small right now.
     */
    void primeView(int first, int last) {
        if (!isOpen()) return;
        first = Math.max(0, first);
        last = Math.min(pageCount - 1, Math.max(first, last));
        viewFirst = first - blankPrefix;
        viewLast = last - blankPrefix;
        int gen = docGen;
        File dir = previewDir;
        float scale = PREVIEW_LONG_EDGE / Math.max(1f, Math.max(pageWidth, pageHeight));
        for (int i = first; i <= last; i++) {
            int f = i - blankPrefix;
            if (!hasPageBitmap(f)) continue;
            requestPage(f);
            if (cachedPage(f) != null || cachedPreview(f) != null) continue;
            Bitmap bmp = loadDiskPreview(dir, f);
            boolean fresh = bmp == null;
            if (fresh) bmp = renderPreviewAt(f, gen, scale);
            if (bmp == null) continue;
            synchronized (cacheLock) {
                if (gen != docGen) return;
                previewCache.put(f, bmp);
            }
            if (fresh) saveDiskPreview(dir, f, bmp);
        }
        // Puts above bypass the worker, which is the only other place the budget is kept.
        trimPreviewCache();
    }

    /** Hands the open document's pages to {@link #PARKED}. Caller holds cacheLock. */
    private void parkCurrent() {
        if (contentKey == 0L || filePageCount <= 0) return;
        if (previewCache.isEmpty() && pageCache.isEmpty()) return;
        LinkedHashMap<Integer, Bitmap> previews = new LinkedHashMap<>();
        for (Map.Entry<Integer, Bitmap> e : previewCache.entrySet()) {
            if (!e.getValue().isRecycled() && distanceFromView(e.getKey()) <= PARKED_PREVIEW_PAGES) {
                previews.put(e.getKey(), e.getValue());
            }
        }
        LinkedHashMap<Integer, Bitmap> pages = new LinkedHashMap<>();
        for (Map.Entry<Integer, PageBmp> e : pageCache.entrySet()) {
            int d = distanceFromView(e.getKey());
            if (d == 0 && !e.getValue().bmp.isRecycled()) pages.put(e.getKey(), e.getValue().bmp);
        }
        Parked p = new Parked(previews, pages, displayScale, viewFirst, viewLast);
        synchronized (PARKED) {
            PARKED.remove(contentKey);
            // Only the document closed last keeps its sharp pages (the one you flip back
            // to); older ones fall back to previews, sharpened again on open.
            for (Parked q : PARKED.values()) q.pages.clear();
            PARKED.put(contentKey, p);
            long total = 0;
            for (Parked q : PARKED.values()) total += q.bytes();
            Iterator<Map.Entry<Long, Parked>> it = PARKED.entrySet().iterator();
            while (it.hasNext() && (total > PARKED_BUDGET_BYTES || PARKED.size() > PARKED_MAX_DOCS)) {
                total -= it.next().getValue().bytes();
                it.remove();
            }
        }
    }

    /** Takes back what an earlier close of the same PDF parked. Caller holds cacheLock. */
    private void adoptParked(long key) {
        Parked p;
        synchronized (PARKED) {
            p = PARKED.remove(key);
        }
        if (p == null) return;
        for (Map.Entry<Integer, Bitmap> e : p.previews.entrySet()) {
            if (e.getKey() < filePageCount) previewCache.put(e.getKey(), e.getValue());
        }
        // Full-res pages only fit if they were made at the scale this open chose.
        if (Math.abs(p.displayScale - displayScale) < 1e-3f) {
            for (Map.Entry<Integer, Bitmap> e : p.pages.entrySet()) {
                if (e.getKey() < filePageCount) pageCache.put(e.getKey(), new PageBmp(e.getValue()));
            }
        }
        viewFirst = p.viewFirst;
        viewLast = p.viewLast;
        // Parked previews are kept whole; only the budget's worth comes back.
        trimPreviewCache();
    }

    /**
     * The app went to the background or the system is short of memory: drop what is
     * rebuilt on demand — other documents' parked pages and full-res pages off screen —
     * and hold the previews to their budget. Without this the caches stayed full
     * (several hundred MB) for as long as the process lived.
     */
    void trimMemory() {
        synchronized (PARKED) {
            PARKED.clear();
        }
        synchronized (cacheLock) {
            pageCache.keySet().removeIf(i -> distanceFromView(i) > 0);
        }
        trimPreviewCache();
    }

    private static File diskPreviewFile(File dir, int fileIndex) {
        return dir == null ? null : new File(dir, fileIndex + ".jpg");
    }

    private static Bitmap loadDiskPreview(File dir, int fileIndex) {
        File f = diskPreviewFile(dir, fileIndex);
        if (f == null || !f.isFile()) return null;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
            if (bmp != null) bmp.setHasAlpha(false);
            return bmp;
        } catch (Throwable e) {
            return null;
        }
    }

    private static void saveDiskPreview(File dir, int fileIndex, Bitmap bmp) {
        File f = diskPreviewFile(dir, fileIndex);
        if (f == null) return;
        // Its own temp file: two threads (the preview worker, an off-screen render) may save
        // the same page at once, and one file for both could leave a garbled preview behind.
        File tmp = new File(f.getPath() + "." + Thread.currentThread().getId() + "-" + System.nanoTime() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            bmp.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out);
        } catch (Throwable e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    /** Keeps the newest few PDF copies and preview folders; the rest go. Off the UI thread. */
    private static void pruneDiskCaches(File cacheDir, File previewRoot, File keepPdf, File keepDir) {
        Thread t = new Thread(() -> {
            try {
                File[] pdfs = cacheDir.listFiles((d, n) -> n.startsWith("doc-") && n.endsWith(".pdf"));
                deleteOldest(pdfs, DISK_PDF_COPIES, keepPdf);
                File[] dirs = previewRoot.listFiles(File::isDirectory);
                deleteOldest(dirs, DISK_PREVIEW_DOCS, keepDir);
            } catch (Throwable ignored) {
            }
        }, "cc-pdf-prune");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void deleteOldest(File[] files, int keep, File never) {
        if (files == null || files.length <= keep) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = keep; i < files.length; i++) {
            if (files[i].equals(never)) continue;
            File[] kids = files[i].listFiles();
            if (kids != null) for (File k : kids) k.delete();
            files[i].delete();
        }
    }

    /** Page caches in MB, for the InksidePerf memory log. */
    String memReport() {
        long pages = 0, previews = 0, parked = 0;
        int np, nv, nk;
        synchronized (cacheLock) {
            for (PageBmp pb : pageCache.values()) pages += pb.bmp.getAllocationByteCount();
            for (Bitmap b : previewCache.values()) previews += b.getAllocationByteCount();
            np = pageCache.size();
            nv = previewCache.size();
        }
        synchronized (PARKED) {
            for (Parked q : PARKED.values()) parked += q.bytes();
            nk = PARKED.size();
        }
        return "pages=" + np + " " + (pages >> 20) + "MB previews=" + nv + " " + (previews >> 20)
                + "MB parked=" + nk + " " + (parked >> 20) + "MB scale=" + displayScale;
    }

    /** World rects of pages whose pixels changed since the last call; clears the set. */
    List<RectF> drainLandedPages() {
        List<RectF> out = new ArrayList<>();
        synchronized (cacheLock) {
            for (int f : landedPages) {
                int index = f + blankPrefix;
                if (index >= 0 && index < pageCount) out.add(pageBounds(index));
            }
            landedPages.clear();
        }
        return out;
    }

    /** A page's pixels changed outside this class (its zoomed-out image landed). */
    void addLandedPage(int pageIndex) {
        synchronized (cacheLock) {
            landedPages.add(pageIndex - blankPrefix);
        }
    }

    boolean hasLandedPages() {
        synchronized (cacheLock) {
            return !landedPages.isEmpty();
        }
    }

    private int previewBudgetPages() {
        float s = PREVIEW_LONG_EDGE / Math.max(1f, Math.max(pageWidth, pageHeight));
        long bytes = Math.max(1L, (long) (pageWidth * s) * (long) (pageHeight * s) * 4L);
        return (int) Math.max(PREVIEW_MIN_PAGES, PREVIEW_BUDGET_BYTES / bytes);
    }

    /** Pages from the view, 0 inside it. */
    private int distanceFromView(int fileIndex) {
        int a = viewFirst, b = viewLast;
        if (fileIndex < a) return a - fileIndex;
        if (fileIndex > b) return fileIndex - b;
        return 0;
    }

    float documentBottom() {
        if (pageCount <= 0) return 0f;
        return pageCount * pageHeight + (pageCount - 1) * PAGE_GAP;
    }

    RectF pageBounds(int index) {
        float top = index * (pageHeight + PAGE_GAP);
        return new RectF(0, top, pageWidth, top + pageHeight);
    }

    int pageIndexAt(float worldY) {
        if (pageCount <= 0) return 0;
        float stride = pageHeight + PAGE_GAP;
        int i = (int) Math.floor(worldY / stride);
        if (i < 0) return 0;
        if (i >= pageCount) return pageCount - 1;
        return i;
    }

    void appendVirtualPage() {
        pageCount++;
    }

    void prependVirtualPage() {
        blankPrefix++;
        pageCount++;
    }

    void setPageCount(int n) {
        pageCount = Math.max(1, n);
        if (blankPrefix > pageCount) blankPrefix = Math.max(0, pageCount - filePageCount);
    }

    boolean removePageAt(int index) {
        if (pageCount <= 1 || index < 0 || index >= pageCount) return false;
        if (index < blankPrefix) {
            blankPrefix--;
            pageCount--;
            return true;
        }
        pageCount--;
        if (blankPrefix > pageCount) blankPrefix = Math.max(0, pageCount - filePageCount);
        return true;
    }

    private PageBmp cachedPage(int fileIndex) {
        synchronized (cacheLock) {
            PageBmp pb = pageCache.get(fileIndex);
            if (pb == null) return null;
            if (pb.bmp.isRecycled()) {
                pageCache.remove(fileIndex);
                return null;
            }
            return pb;
        }
    }

    private Bitmap cachedPreview(int fileIndex) {
        synchronized (cacheLock) {
            Bitmap bmp = previewCache.get(fileIndex);
            if (bmp == null) return null;
            if (bmp.isRecycled()) {
                previewCache.remove(fileIndex);
                return null;
            }
            return bmp;
        }
    }

    private void requestPreview(int fileIndex) {
        if (!hasPageBitmap(fileIndex)) return;
        final int gen;
        ExecutorService exec;
        synchronized (cacheLock) {
            if (previewPending.contains(fileIndex)) return;
            if (previewCache.containsKey(fileIndex)) return;
            if (previewExecutor == null) {
                previewExecutor = Pools.create("cc-pdf-preview", 1, Thread.MIN_PRIORITY);
            }
            exec = previewExecutor;
            previewPending.add(fileIndex);
            previewQueue.add(fileIndex);
            gen = docGen;
        }
        try {
            // One task per request, but each task renders whichever queued page is
            // nearest the view right now — not the one that asked first.
            exec.execute(() -> renderNextPreview(gen));
        } catch (RuntimeException rejected) {
            synchronized (cacheLock) {
                previewPending.remove(fileIndex);
                previewQueue.remove(fileIndex);
            }
        }
    }

    private void renderNextPreview(int gen) {
        int fileIndex = -1;
        File dir;
        synchronized (cacheLock) {
            if (gen != docGen) return;
            dir = previewDir;
            int best = Integer.MAX_VALUE;
            for (int i : previewQueue) {
                int d = distanceFromView(i);
                if (d < best) {
                    best = d;
                    fileIndex = i;
                }
            }
            if (fileIndex < 0) return;
            previewQueue.remove(fileIndex);
        }
        Bitmap bmp = loadDiskPreview(dir, fileIndex);
        boolean fresh = bmp == null;
        if (fresh) {
            float scale = PREVIEW_LONG_EDGE / Math.max(1f, Math.max(pageWidth, pageHeight));
            bmp = renderPreviewAt(fileIndex, gen, scale);
        }
        boolean landed;
        synchronized (cacheLock) {
            previewPending.remove(fileIndex);
            landed = bmp != null && gen == docGen;
            if (landed) {
                previewCache.put(fileIndex, bmp);
                landedPages.add(fileIndex);
            }
        }
        if (landed) trimPreviewCache();
        Runnable cb = pageReadyListener;
        if (landed && cb != null) cb.run();
        if (landed && fresh) saveDiskPreview(dir, fileIndex, bmp);
    }

    private void requestPage(int fileIndex) {
        if (!hasPageBitmap(fileIndex)) return;
        final int gen;
        ExecutorService exec;
        synchronized (cacheLock) {
            if (pending.contains(fileIndex)) return;
            if (pageCache.containsKey(fileIndex)) return;
            if (pageExecutor == null) {
                pageExecutor = Pools.create("cc-pdf-render", 1, Thread.NORM_PRIORITY - 1);
            }
            exec = pageExecutor;
            pending.add(fileIndex);
            gen = docGen;
        }
        try {
            exec.execute(() -> {
                // A fast scroll queues every page it passes. Skip the ones already left
                // behind so the page the view stopped on is not stuck behind them; if it
                // comes back into view, draw() asks for it again.
                if (distanceFromView(fileIndex) > PREFETCH_PAGES + 1) {
                    synchronized (cacheLock) {
                        pending.remove(fileIndex);
                    }
                    return;
                }
                Bitmap bmp = renderPage(fileIndex, gen);
                boolean landed;
                synchronized (cacheLock) {
                    pending.remove(fileIndex);
                    landed = bmp != null && gen == docGen;
                    if (landed) {
                        pageCache.put(fileIndex, new PageBmp(bmp));
                        landedPages.add(fileIndex);
                    }
                }
                if (landed) trimCache();
                Runnable cb = pageReadyListener;
                if (landed && cb != null) cb.run();
            });
        } catch (RuntimeException rejected) {
            synchronized (cacheLock) {
                pending.remove(fileIndex);
            }
        }
    }

    private Bitmap renderPage(int fileIndex, int gen) {
        return renderPageAt(fileIndex, gen, displayScale);
    }

    private Bitmap renderPageAt(int fileIndex, int gen, float scale) {
        synchronized (renderLock) {
            return rasterize(renderer, fileIndex, gen, scale);
        }
    }

    private Bitmap renderPreviewAt(int fileIndex, int gen, float scale) {
        Bitmap argb = null;
        synchronized (previewRenderLock) {
            if (previewRenderer != null) argb = rasterize(previewRenderer, fileIndex, gen, scale);
        }
        if (argb == null) argb = renderPageAt(fileIndex, gen, scale);
        return toPreviewConfig(argb);
    }

    /** PdfRenderer only draws into ARGB_8888; previews are kept as RGB_565. */
    /**
     * The view is at rest: keep only the full-res pages on screen and one on each side.
     * Pages farther away were kept while the budget allowed (up to 180 MB); a scroll back
     * there shows the preview for a moment and sharpens, as any page does.
     */
    void trimIdle() {
        synchronized (cacheLock) {
            pageCache.keySet().removeIf(i -> distanceFromView(i) > PREFETCH_PAGES);
        }
    }

    private static Bitmap toPreviewConfig(Bitmap argb) {
        if (argb == null || argb.getConfig() == Bitmap.Config.RGB_565) return argb;
        try {
            Bitmap small = argb.copy(Bitmap.Config.RGB_565, false);
            if (small == null) return argb;
            argb.recycle();
            return small;
        } catch (Throwable t) {
            return argb;
        }
    }

    /** Caller holds the lock that owns {@code r}. */
    private Bitmap rasterize(PdfRenderer r, int fileIndex, int gen, float scale) {
        if (r == null || gen != docGen) return null;
        if (fileIndex < 0 || fileIndex >= filePageCount) return null;
        try (PdfRenderer.Page page = r.openPage(fileIndex)) {
            int pw = Math.max(1, page.getWidth());
            int ph = Math.max(1, page.getHeight());
            float capped = Math.min(scale,
                    MAX_PAGE_DIM / (float) Math.max(pw, ph));
            int w = Math.max(1, Math.round(pw * capped));
            int h = Math.max(1, Math.round(ph * capped));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            bmp.setHasAlpha(false);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    private void trimCache() {
        List<Bitmap> dropped = null;
        synchronized (cacheLock) {
            long bytes = 0;
            for (PageBmp pb : pageCache.values()) bytes += pb.bmp.getByteCount();
            if (bytes <= CACHE_BUDGET_BYTES) return;
            // The page farthest from the view goes first, not the least recently drawn:
            // that was at times the page on screen, which then went soft until redrawn.
            while (bytes > CACHE_BUDGET_BYTES && pageCache.size() > CACHE_MIN_PAGES) {
                int far = -1;
                int farD = -1;
                for (int i : pageCache.keySet()) {
                    int d = distanceFromView(i);
                    if (d > farD) {
                        farD = d;
                        far = i;
                    }
                }
                if (far < 0) break;
                PageBmp gone = pageCache.remove(far);
                bytes -= gone.bmp.getByteCount();
                if (dropped == null) dropped = new ArrayList<>();
                dropped.add(gone.bmp);
            }
        }
        if (dropped != null) dropped.clear();
    }

    private void trimPreviewCache() {
        synchronized (cacheLock) {
            long bytes = 0;
            for (Bitmap b : previewCache.values()) bytes += b.getByteCount();
            // Evict the page farthest from the view. LRU dropped the first pages the
            // upfront pass rendered — exactly the ones at the top where reading starts.
            while (bytes > PREVIEW_BUDGET_BYTES && previewCache.size() > PREVIEW_MIN_PAGES) {
                int far = -1;
                int farD = -1;
                for (int i : previewCache.keySet()) {
                    int d = distanceFromView(i);
                    if (d > farD) {
                        farD = d;
                        far = i;
                    }
                }
                if (far < 0) break;
                bytes -= previewCache.remove(far).getByteCount();
            }
        }
    }

    /**
     * True for a PDF imported as it is: its pages show untinted, with no app paper or
     * ruling, until a look is chosen. False for documents that already carry ink drawn
     * on the theme's paper (saved before this default existed) — they keep that look.
     */
    boolean plainImport = true;

    /** Back to no look at all: the next document does not inherit this one's paper or ruling. */
    void resetLooks() {
        paperOverride = 0;
        pageStyle = STYLE_BLANK;
        ruleScale = 1f;
        paperByPage.clear();
        styleByPage.clear();
        plainImport = true;
    }

    /**
     * A page's paper: the user's choice if there is one. Otherwise a document the app
     * made follows the theme, while an imported PDF stays as it was uploaded — white,
     * untinted — until the user picks a look for it.
     */
    private int paperColorFor(int override, int themePaper) {
        if (override != 0) return override;
        return blankOwned || !plainImport ? themePaper : 0xFFFFFFFF;
    }

    /** The paper a page shows when no look is chosen (what "Default" means in the menu). */
    int defaultPaper(int themePaper) {
        return paperColorFor(0, themePaper);
    }

    private int ruleColorFor(int paper) {
        return ruleColor(paper);
    }

    /** Ruling colour on {@code paper}: dark rules on light paper, light on dark. */
    static int ruleColor(int paper) {
        int r = (paper >> 16) & 0xFF, g = (paper >> 8) & 0xFF, b = paper & 0xFF;
        boolean lightPaper = (r * 299 + g * 587 + b * 114) / 1000 >= 140;
        return lightPaper ? 0x2A000000 : 0x30FFFFFF;
    }

    /** True when file page {@code fileIndex} exists and is drawn from the PDF rather than as paper. */
    private boolean hasPageBitmap(int fileIndex) {
        return !paperOnly && fileIndex >= 0 && fileIndex < filePageCount;
    }

    /** True when the document can take or lose pages in place (see {@link #paperOnly}). */
    boolean isPaperOnly() {
        return paperOnly && isOpen() && pageWidth == PdfDocumentIo.A4_WIDTH_PT
                && pageHeight == PdfDocumentIo.A4_HEIGHT_PT;
    }

    /** The file behind a paper-only document was written again as exactly its pages. */
    void blankFileWritten(long key) {
        filePageCount = pageCount;
        blankPrefix = 0;
        synchronized (cacheLock) {
            contentKey = key;
        }
    }

    /** PDF page behind document page {@code index}, or −1 for a page only the app has. */
    int filePageFor(int index) {
        int f = index - blankPrefix;
        return f >= 0 && f < filePageCount ? f : -1;
    }

    /**
     * What an exported page carries under the annotations, drawn at the origin in
     * page units: paper for a page only the app has, and the page's ruling. A PDF
     * page keeps its own paper — the display tint is a view setting, not content.
     */
    void drawForExport(Canvas canvas, int index, int themePaper) {
        RectF page = new RectF(0, 0, pageWidth, pageHeight);
        int paper = paperColorFor(paperForPage(index), themePaper);
        if (filePageFor(index) < 0) {
            Paint fill = new Paint();
            fill.setColor(paper);
            canvas.drawRect(page, fill);
        } else {
            paper = 0xFFFFFFFF;
        }
        drawPageStyle(canvas, page, paper, styleForPage(index), ruleScaleForPage(index));
    }

    /** Output px per world unit of what {@code canvas} draws (its matrix's scale). */
    @SuppressWarnings("deprecation")
    private static float canvasPx(Canvas canvas) {
        float[] v = new float[9];
        canvas.getMatrix().getValues(v);
        float s = (float) Math.hypot(v[android.graphics.Matrix.MSCALE_X], v[android.graphics.Matrix.MSKEW_Y]);
        return s > 0f ? s : 1f;
    }

    private void drawPageStyle(Canvas canvas, RectF page, int paper, String style, float scale) {
        drawPageStyle(canvas, page, paper, style, scale, canvasPx(canvas));
    }

    private void drawPageStyle(Canvas canvas, RectF page, int paper, String style, float scale, float px) {
        if (style == null) style = STYLE_BLANK;
        if (STYLE_BLANK.equals(style)) return;
        Paint pageRule = pageRuleTl.get();
        pageRule.setColor(ruleColorFor(paper));
        float step = 24f * scale;
        canvas.save();
        canvas.clipRect(page);
        if (STYLE_DOTS.equals(style)) {
            // ~850 dots a page. As separate anti-aliased circles they were over half of a
            // zoomed-out redraw: under a third of a pixel they are not drawn at all, up to
            // two pixels they go as one batch of tiny squares (indistinguishable there).
            float dotPx = 1.1f * px;
            if (dotPx >= 0.3f) {
                pageRule.setStyle(Paint.Style.FILL);
                if (dotPx < 2f) {
                    int nx = Math.max(0, (int) Math.ceil((page.right - page.left - step) / step));
                    int ny = Math.max(0, (int) Math.ceil((page.bottom - page.top - step) / step));
                    float[] pts = new float[nx * ny * 2];
                    int k = 0;
                    for (float y = page.top + step; y < page.bottom && k + 1 < pts.length; y += step) {
                        for (float x = page.left + step; x < page.right && k + 1 < pts.length; x += step) {
                            pts[k++] = x;
                            pts[k++] = y;
                        }
                    }
                    pageRule.setStrokeCap(Paint.Cap.SQUARE);
                    pageRule.setStrokeWidth(1.95f);
                    canvas.drawPoints(pts, 0, k, pageRule);
                } else {
                    for (float y = page.top + step; y < page.bottom; y += step) {
                        for (float x = page.left + step; x < page.right; x += step) {
                            canvas.drawCircle(x, y, 1.1f, pageRule);
                        }
                    }
                }
            }
        } else {
            pageRule.setStyle(Paint.Style.STROKE);
            pageRule.setStrokeWidth(0.8f);
            float lineStep = STYLE_LINES.equals(style) ? 28f * scale : step;
            for (float y = page.top + lineStep; y < page.bottom; y += lineStep) {
                canvas.drawLine(page.left, y, page.right, y, pageRule);
            }
            if (STYLE_GRID.equals(style)) {
                for (float x = page.left + step; x < page.right; x += step) {
                    canvas.drawLine(x, page.top, x, page.bottom, pageRule);
                }
            }
        }
        canvas.restore();
    }

    /**
     * Draw page papers (+ PDF bitmaps) intersecting visibleWorld. Safe from UI and
     * background rebuild threads — scratch rects are locals.
     */
    void draw(Canvas canvas, RectF visibleWorld, Paint paperPaint, int paperColor) {
        draw(canvas, visibleWorld, paperPaint, paperColor, false);
    }

    /**
     * @param preferPreview draw the low-res page when there is one. For a frame's
     *                      stop-gap strip on the GPU: a full-res page is a ~47MB
     *                      texture upload the first time it is drawn there.
     */
    void draw(Canvas canvas, RectF visibleWorld, Paint paperPaint, int paperColor,
              boolean preferPreview) {
        draw(canvas, visibleWorld, paperPaint, paperColor, preferPreview, null);
    }

    /**
     * @param skip pages not to draw (indexed by page): the caller draws them from their
     *             zoomed-out image instead.
     */
    void draw(Canvas canvas, RectF visibleWorld, Paint paperPaint, int paperColor,
              boolean preferPreview, Object[] skip) {
        if (!isOpen()) return;
        // Pages no larger on screen than a preview are drawn from it and need no full-res
        // render: zoomed far out, asking for those made 32-47 MB renders of every page in
        // view that were never shown sharp.
        boolean small = Math.max(pageWidth, pageHeight) * canvasPx(canvas) <= PREVIEW_LONG_EDGE * 1.1f;
        if (small) preferPreview = true;
        float stride = pageHeight + PAGE_GAP;
        int first = (int) Math.floor(visibleWorld.top / stride);
        int last = (int) Math.floor(visibleWorld.bottom / stride);
        if (first < 0) first = 0;
        if (last > pageCount - 1) last = pageCount - 1;
        if (last < first) return;

        viewFirst = first - blankPrefix;
        viewLast = last - blankPrefix;

        RectF page = new RectF();
        RectF shadow = new RectF();
        Paint pageTint = pageTintTl.get();
        paperPaint.setStyle(Paint.Style.FILL);
        RectF other = new RectF();
        for (int i = first; i <= last; i++) {
            float top = i * stride;
            page.set(0, top, pageWidth, top + pageHeight);
            if (RectF.intersects(visibleWorld, page) && (skip == null || i >= skip.length || skip[i] == null)) {
                drawOne(canvas, i, page, shadow, paperPaint, paperColor, pageTint, preferPreview, small);
            }
            if (isMirrored(i)) {
                other.set(page);
                other.offset(mirrorDx, 0f);
                if (RectF.intersects(visibleWorld, other)) {
                    drawOne(canvas, i, other, shadow, paperPaint, paperColor, pageTint, preferPreview, small);
                }
            }
        }
        prefetchAround(first, last, small);
    }

    /**
     * Draws the pages in {@code visibleWorld} for a render that is not the view — a page
     * thumbnail, a slide, a screenshot — at {@code pxPerWorld} output pixels per world
     * unit. Unlike {@link #draw} it leaves the view's caches alone: it does not move what
     * counts as on screen, queues nothing and evicts nothing, so the page being read keeps
     * its sharp bitmap. A page with nothing cached is rasterised here, on the caller's
     * (background) thread, at the size it is needed.
     */
    void drawOffscreen(Canvas canvas, RectF visibleWorld, Paint paperPaint, int paperColor,
                       float pxPerWorld) {
        if (!isOpen()) return;
        float stride = pageHeight + PAGE_GAP;
        int first = Math.max(0, (int) Math.floor(visibleWorld.top / stride));
        int last = Math.min(pageCount - 1, (int) Math.floor(visibleWorld.bottom / stride));
        RectF page = new RectF();
        RectF shadow = new RectF();
        Paint pageTint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paperPaint.setStyle(Paint.Style.FILL);
        for (int i = first; i <= last; i++) {
            float top = i * stride;
            page.set(0, top, pageWidth, top + pageHeight);
            if (!RectF.intersects(visibleWorld, page)) continue;
            int fileIdx = i - blankPrefix;
            Bitmap own = null;
            Bitmap use = null;
            if (hasPageBitmap(fileIdx)) {
                float need = Math.max(pageWidth, pageHeight) * Math.max(0.01f, pxPerWorld);
                PageBmp pb = cachedPage(fileIdx);
                Bitmap preview = cachedPreview(fileIdx);
                boolean small = need <= PREVIEW_LONG_EDGE * 1.1f;
                if (small && preview != null) {
                    use = preview;
                } else if (pb != null) {
                    use = pb.bmp;
                } else {
                    int gen = docGen;
                    if (small) {
                        File dir;
                        synchronized (cacheLock) {
                            dir = previewDir;
                        }
                        own = loadDiskPreview(dir, fileIdx);
                        if (own == null) {
                            float sc = PREVIEW_LONG_EDGE / Math.max(1f, Math.max(pageWidth, pageHeight));
                            own = renderPreviewAt(fileIdx, gen, sc);
                            // Kept on disk: the next thumbnail or scroll there is quick.
                            if (own != null) saveDiskPreview(dir, fileIdx, own);
                        }
                    } else {
                        own = renderPreviewAt(fileIdx, gen, pxPerWorld);
                    }
                    use = own != null ? own : preview;
                }
            }
            drawOneWith(canvas, i, page, shadow, paperPaint, paperColor, pageTint, use,
                    hasPageBitmap(fileIdx));
            if (own != null) own.recycle();
        }
    }

    /**
     * A page appended now would look like this: the document's paper and ruling for new
     * pages, drawn into {@code page} (world units under the canvas's matrix).
     */
    void drawNewPageLook(Canvas canvas, RectF page, int themePaper) {
        Paint paper = new Paint(Paint.ANTI_ALIAS_FLAG);
        drawOneWith(canvas, Math.max(pageCount, 0) + 1_000_000, page, new RectF(), paper, themePaper,
                new Paint(Paint.ANTI_ALIAS_FLAG), null, false);
    }

    /** The paper colour a page appended now gets. */
    int newPagePaper(int themePaper) {
        return paperColorFor(paperOverride, themePaper);
    }

    /** What decides how page {@code index} looks apart from its content: for caching it. */
    long lookKey(int index, int themePaper) {
        // Paper looks the same whatever file is behind it: a page added keeps the others' images.
        long h = paperOnly ? 1L : contentKey;
        h = h * 31 + (hasPageBitmap(index - blankPrefix) ? index - blankPrefix : -1);
        h = h * 31 + paperColorFor(paperForPage(index), themePaper);
        h = h * 31 + styleForPage(index).hashCode();
        h = h * 31 + Float.floatToIntBits(ruleScaleForPage(index));
        return h;
    }

    /** One page's paper, PDF bitmap (when there is one), tint and ruling. */
    private void drawOneWith(Canvas canvas, int i, RectF page, RectF shadow, Paint paperPaint,
                             int paperColor, Paint pageTint, Bitmap bmp, boolean filePage) {
        shadow.set(page.right, page.top + SHADOW_DY, page.right + SHADOW_DX, page.bottom + SHADOW_DY);
        canvas.drawRect(shadow, pageShadow);
        shadow.set(page.left + SHADOW_DX, page.bottom, page.right, page.bottom + SHADOW_DY);
        canvas.drawRect(shadow, pageShadow);
        final int override = paperForPage(i);
        final int paper = paperColorFor(override, paperColor);
        paperPaint.setColor(paper);
        canvas.drawRect(page, paperPaint);
        if (filePage) {
            if (bmp != null && !bmp.isRecycled()) canvas.drawBitmap(bmp, null, page, pageBmpPaint);
            if (isDarkPaper(paper)) {
                pageTint.setColor(paper);
                pageTint.setAntiAlias(false);  // the same pixels as the page bitmap: no pale rim
                pageTint.setXfermode(DARKEN);
                canvas.drawRect(page, pageTint);
                pageTint.setXfermode(null);
            } else if (override != 0 || paper != 0xFFFFFFFF) {
                pageTint.setColor(paper);
                pageTint.setAntiAlias(false);  // the same pixels as the page bitmap: no pale rim
                pageTint.setXfermode(MULTIPLY);
                canvas.drawRect(page, pageTint);
                pageTint.setXfermode(null);
            }
        }
        drawPageStyle(canvas, page, paper, styleForPage(i), ruleScaleForPage(i));
        drawPageBorder(canvas, page, paper);
    }

    /**
     * Pages drawn a second time, {@link #mirrorDx} to the right: a sync conflict shows the other
     * device's version of the page there (see CodeCanvasView's sync conflicts).
     */
    private int[] mirrorPages = new int[0];
    private float mirrorDx;

    void setMirrorPages(int[] pages, float dx) {
        mirrorPages = pages != null ? pages.clone() : new int[0];
        mirrorDx = dx;
    }

    boolean isMirrored(int page) {
        for (int p : mirrorPages) if (p == page) return true;
        return false;
    }

    /** Right edge of everything drawn: the page column, and the second one while it is shown. */
    float contentRight() {
        return mirrorPages.length > 0 ? mirrorDx + pageWidth : pageWidth;
    }

    private void drawOne(Canvas canvas, int i, RectF page, RectF shadow, Paint paperPaint, int paperColor,
                         Paint pageTint, boolean preferPreview, boolean small) {
        {
            int fileIdx = i - blankPrefix;
            PageBmp pb = hasPageBitmap(fileIdx)
                    ? cachedPage(fileIdx) : null;

            shadow.set(page.right, page.top + SHADOW_DY,
                    page.right + SHADOW_DX, page.bottom + SHADOW_DY);
            canvas.drawRect(shadow, pageShadow);
            shadow.set(page.left + SHADOW_DX, page.bottom,
                    page.right, page.bottom + SHADOW_DY);
            canvas.drawRect(shadow, pageShadow);

            final int override = paperForPage(i);
            final int paper = paperColorFor(override, paperColor);
            paperPaint.setColor(paper);
            canvas.drawRect(page, paperPaint);

            if (hasPageBitmap(fileIdx)) {
                Bitmap low = preferPreview ? cachedPreview(fileIdx) : null;
                if (low != null) {
                    canvas.drawBitmap(low, null, page, pageBmpPaint);
                    if (pb == null && !small) requestPage(fileIdx);
                } else if (pb != null) {
                    canvas.drawBitmap(pb.bmp, null, page, pageBmpPaint);
                } else {
                    Bitmap preview = cachedPreview(fileIdx);
                    if (preview != null) {
                        canvas.drawBitmap(preview, null, page, pageBmpPaint);
                    } else {
                        requestPreview(fileIdx);
                    }
                    if (!small) requestPage(fileIdx);
                }
                if (low == null) drawDetails(canvas, fileIdx, page);
                if (isDarkPaper(paper)) {
                    pageTint.setColor(paper);
                    pageTint.setAntiAlias(false);  // the same pixels as the page bitmap: no pale rim
                    pageTint.setXfermode(DARKEN);
                    canvas.drawRect(page, pageTint);
                    pageTint.setXfermode(null);
                } else if (override != 0 || paper != 0xFFFFFFFF) {
                    pageTint.setColor(paper);
                    pageTint.setAntiAlias(false);  // the same pixels as the page bitmap: no pale rim
                    pageTint.setXfermode(MULTIPLY);
                    canvas.drawRect(page, pageTint);
                    pageTint.setXfermode(null);
                }
            }
            drawPageStyle(canvas, page, paper, styleForPage(i), ruleScaleForPage(i));
            drawPageBorder(canvas, page, paper);
        }
    }

    private void prefetchAround(int first, int last, boolean previewsOnly) {
        // Rasterise just off-screen too, so the next page is ready before it is asked for.
        for (int i = first - PREFETCH_PAGES; i <= last + PREFETCH_PAGES && !previewsOnly; i++) {
            if (i < 0 || i > pageCount - 1) continue;
            int fileIdx = i - blankPrefix;
            if (!hasPageBitmap(fileIdx)) continue;
            if (cachedPage(fileIdx) == null) requestPage(fileIdx);
        }
        // Low res reaches further, so a fling lands on pages that are at least soft.
        for (int i = first - PREVIEW_PREFETCH_PAGES; i <= last + PREVIEW_PREFETCH_PAGES; i++) {
            int fileIdx = i - blankPrefix;
            if (!hasPageBitmap(fileIdx)) continue;
            if (cachedPage(fileIdx) == null && cachedPreview(fileIdx) == null) {
                requestPreview(fileIdx);
            }
        }
    }

    void applyTheme(boolean light) {
        pageShadow.setColor(light ? 0x28000000 : 0x66000000);
    }
}
