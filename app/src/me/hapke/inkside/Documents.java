package me.hapke.inkside;

import android.content.Context;
import android.util.Log;
import android.widget.EditText;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;

/**
 * The open PDF document: loading (with cache), reloading, creating, adding pages, undo history and ink index.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class Documents {
    private final MainActivity act;

    private final Runnable inkIndexRunnable = this::runInkIndex;
    /** Pause after the last ink change before the open document is re-read. */
    private static final long INK_INDEX_DELAY_MS = 2500L;

    Documents(MainActivity act) {
        this.act = act;
    }

    private java.io.File pdfCacheFile(String relPath) {
        return new java.io.File(act.getCacheDir(),
                "pdfcache-" + Profiles.cacheTag(act.profile) + Integer.toHexString(relPath.hashCode()) + ".pdf");
    }

    private String pdfCacheEtag(String relPath) {
        try {
            return act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString("pdfEtag:" + Profiles.cacheTag(act.profile) + relPath, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void storePdfCacheEtag(String relPath, String etag) {
        try {
            act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString("pdfEtag:" + Profiles.cacheTag(act.profile) + relPath, etag == null ? "" : etag).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * Fetch a PDF's bytes, reusing the local copy when the bridge says it is current.
     *
     * <p>Opening a document re-downloaded the whole file every time: 751ms of an 834ms
     * open for a 2.3MB PDF, against a copy already sitting in the cache directory. The
     * request is now conditional, so an unchanged file costs one round trip and the
     * bytes come off disk. The bridge stays the source of truth — a changed file still
     * transfers, because the ETag is its size and mtime.
     */
    void readPdfBytesCached(String path, BridgeClient.Callback<byte[]> cb) {
        if (act.bridge == null) {
            cb.onError("workspace unavailable");
            return;
        }
        final java.io.File cache = pdfCacheFile(path);
        String etag0 = cache.isFile() ? pdfCacheEtag(path) : null;
        // A copy whose length differs from the size the ETag promises was cut off mid-write
        // (the app killed, storage full): never offer it as current, fetch the file again.
        if (etag0 != null && !cacheMatchesEtag(cache, etag0)) {
            Log.w("InksideDocs", "pdf cache for " + path + " is " + cache.length()
                    + " bytes, ETag " + etag0 + "; fetching again");
            dropPdfCache(path);
            etag0 = null;
        }
        final String known = etag0;
        act.workspace.readFileBytesConditional(path, known, new BridgeClient.BinaryCallback() {
            @Override
            public void onSuccess(byte[] bytes, String etag) {
                if (bytes == null) {
                    byte[] cached = cacheMatchesEtag(cache, known) ? readCacheFile(cache) : null;
                    if (cached != null) {
                        //noinspection ResultOfMethodCallIgnored
                        cache.setLastModified(System.currentTimeMillis());
                        cb.onSuccess(cached);
                        return;
                    }
                    // Cache vanished under us — ask again without a validator.
                    storePdfCacheEtag(path, null);
                    act.workspace.readFileBytes(path, cb);
                    return;
                }
                if (writeCacheFile(cache, bytes)) storePdfCacheEtag(path, etag);
                else storePdfCacheEtag(path, null);
                prunePdfCache(cache);
                cb.onSuccess(bytes);
            }

            @Override
            public void onError(String message) {
                // Offline or the bridge is down: a cached copy still opens the document.
                byte[] cached = readCacheFile(cache);
                if (cached != null) cb.onSuccess(cached);
                else cb.onError(message);
            }
        });
    }

    static byte[] readCacheFile(java.io.File f) {
        if (f == null || !f.isFile() || f.length() <= 0) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] out = new byte[(int) f.length()];
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) return null;
                off += n;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Writes a cache file whole or not at all: into a temporary file first, then renamed over
     * the old one. A write cut off halfway used to leave a truncated PDF that, with its ETag
     * stored, opened as "current" forever and showed nothing.
     */
    static boolean writeCacheFile(java.io.File f, byte[] bytes) {
        java.io.File tmp = new java.io.File(f.getPath() + ".part");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (Exception e) {
            tmp.delete();
            f.delete();
            return false;
        }
        if (tmp.length() != bytes.length || !tmp.renameTo(f)) {
            tmp.delete();
            f.delete();
            return false;
        }
        return true;
    }

    /** The bridge's ETag is {@code "size-mtime"}; true when the file has that size (or the tag has none). */
    static boolean cacheMatchesEtag(java.io.File f, String etag) {
        if (f == null || !f.isFile()) return false;
        if (etag == null || etag.isEmpty()) return true;
        String t = etag.replace("\"", "").replace("W/", "");
        int dash = t.indexOf('-');
        if (dash <= 0) return true;
        try {
            return f.length() == Long.parseLong(t.substring(0, dash));
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /** Local PDF copies kept for fast reopening; older ones are deleted (they grew without limit). */
    private static final int PDF_CACHE_KEEP = 16;

    private void prunePdfCache(java.io.File keep) {
        final java.io.File dir = act.getCacheDir();
        Thread t = new Thread(() -> {
            try {
                java.io.File[] all = dir.listFiles((d, n) -> n.startsWith("pdfcache-")
                        && (n.endsWith(".pdf") || n.endsWith(".part")));
                if (all == null || all.length <= PDF_CACHE_KEEP) return;
                java.util.Arrays.sort(all, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (int i = PDF_CACHE_KEEP; i < all.length; i++) {
                    if (!all[i].equals(keep)) //noinspection ResultOfMethodCallIgnored
                        all[i].delete();
                }
            } catch (Throwable ignored) {
            }
        }, "cc-pdfcache-prune");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Forget the local copy of a PDF so the next open downloads it again. */
    void dropPdfCache(String path) {
        if (path == null || path.isEmpty()) return;
        pdfCacheFile(path).delete();
        storePdfCacheEtag(path, null);
    }

    void openPdfDocument(String path) {
        openPdfDocument(path, null);
    }

    /** @param afterOpen runs once the document is on the canvas (not on failure). */
    void openPdfDocument(String path, Runnable afterOpen) {
        if (act.pdfTextSelection != null) act.pdfTextSelection.clear();
        if (path == null || path.isEmpty() || act.bridge == null || act.canvas == null) return;
        // A file open in place is a document too: switching to a PDF puts it away (saved first).
        if (!act.editorCollapsed && act.editorPanel != null) act.codeEditor.closeEditorPanel();
        RecentFiles.note(act, path);
        Perf.switchStart(path);
        // Its ink is read and built meanwhile, off the main thread (a long document froze the
        // screen for most of a second here); the open below waits for that without blocking.
        final java.io.File inkAhead = act.docStore.readAheadForOpen(path, CodeCanvasView::prepareImport);
        // Its slice already in memory (switched away from a moment ago) but not parked: build
        // its strokes and images off the UI thread too, instead of in the import (0.5 s there
        // for lang.pdf).
        final org.json.JSONObject inMemory = inkAhead == null && !act.canvas.isParked(path)
                ? act.docStore.cached(path) : null;
        final java.util.concurrent.CompletableFuture<Void> prep = inMemory == null ? null
                : java.util.concurrent.CompletableFuture.runAsync(() -> CodeCanvasView.prepareImport(inMemory));
        readPdfBytesCached(path, new BridgeClient.Callback<byte[]>() {
            @Override
            public void onSuccess(byte[] data) {
                if (act.isDead() || act.canvas == null) return;
                Perf.switchMark("pdfBytes");
                if (prep != null && !prep.isDone()) {
                    prep.whenComplete((r, e) -> act.runOnUiThread(() -> onSuccess(data)));
                    return;
                }
                ReadAhead.whenDone(inkAhead, () -> {
                    Perf.switchMark("inkReady");
                    if (act.isDead() || act.canvas == null) return;
                    applyOpenedPdf(path, data);
                    Perf.switchMark("applied");
                    if (afterOpen != null && path.equals(act.canvas.getDocumentPath())) afterOpen.run();
                });
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                // A file that cannot be read is not worth keeping on the recents list:
                // it was renamed, moved or deleted since it was last open.
                if (act.recentDocs.remove(path)) act.overflowMenu.syncQuickSwitchButton();
                act.conversations.appendChat("warn", "PDF read: " + message);
            }
        });
    }

    /** Bind fetched PDF bytes to the canvas, carrying over that document's ink and pages. */
    private void applyOpenedPdf(String path, byte[] data) {
        applyOpenedPdf(path, data, true);
    }

    /** @param stash keep the outgoing document's ink first (false when re-showing the same document). */
    private void applyOpenedPdf(String path, byte[] data, boolean stash) {
                try {
                    // Keep the outgoing document’s pages/ink before we replace the canvas.
                    long perf = Perf.begin("doc.stash");
                    if (stash) {
                        String leaving = act.canvas.getDocumentPath();
                        stashCurrentDocumentState(leaving != null);
                    }
                    Perf.end("doc.stash", perf, act.canvas.getDocumentPath());
                    perf = Perf.begin("doc.read");
                    org.json.JSONObject docState = act.docStore.get(path);
                    Perf.end("doc.read", perf, path);
                    act.canvas.adoptParked(path, docState);
                    stripAgentPlacedTextFields(docState);
                    int annPages = 1;
                    boolean owned = act.appCreatedDocs.contains(path);
                    int blankPrefix = 0;
                    if (docState != null) {
                        annPages = Math.max(1, docState.optInt("pageCount", 1));
                        owned = owned || docState.optBoolean("blankOwned", false);
                        blankPrefix = Math.max(0, docState.optInt("blankPrefix", 0));
                    }
                    String current = act.canvas.getDocumentPath();
                    if (docState != null) {
                        try {
                            perf = Perf.begin("doc.import");
                            act.canvas.importCanvasState(docState);
                            Perf.end("doc.import", perf, path);
                            act.persistence.documentLoaded(path, docState);
                            restoreUndoHistory(path);
                            // Colour and thickness belong to the pen, not the document.
                            act.penTools.applyPenProperties();
                            if (act.canvas != null) {
                                act.canvas.setInk(act.penTools.palette()[act.selectedColorIndex],
                                        act.penTools.inkNameFor(act.selectedColorIndex));
                            }
                        } catch (Exception ignored) {}
                    } else if (current == null || !path.equals(current)) {
                        act.canvas.closeDocument();
                    }
                    perf = Perf.begin("doc.open");
                    act.canvas.openDocument(act, path, data, annPages, owned, blankPrefix);
                    Perf.end("doc.open", perf, path);
                    if (act.folderExplorer != null) act.folderExplorer.syncCurrent();
                    act.overflowMenu.noteRecentDoc(path);
                    act.projects.ensureProjectForDocument(path);
                    act.persistence.scheduleSave();
                    act.canvasAgent.pushCanvasStateToBridge();
                } catch (Exception e) {
                    // A broken local copy must not stick: the next open fetches the file again.
                    dropPdfCache(path);
                    Log.w("InksideDocs", "PDF open failed: " + path, e);
                    act.conversations.appendChat("warn", "PDF open failed: " + e.getMessage());
                    final String failed = path;
                    act.runOnUiThread(() -> act.snackbar("Couldn't open " + failed + " — try again", true));
                }
    }

    /**
     * Another device changed the ink of the document that is open here (sync pulled its file):
     * show it, merged with what the screen shows ({@link DocumentStateStore#reconcile}), so a
     * stroke drawn here and not saved yet stays, and so does everything the other device added.
     * The merge and the screen taking its result happen in one go: in between, a save would
     * write the screen's older ink. Waits while a stroke is under the pen; the camera stays.
     */
    void reloadOpenInkFromStore() {
        if (act.canvas == null || act.bridge == null || act.isDead()) return;
        final String path = act.canvas.getDocumentPath();
        if (path == null || path.isEmpty()) return;
        if (act.canvas.isInkInProgress()) {
            act.saveHandler.postDelayed(this::reloadOpenInkFromStore, 1000L);
            return;
        }
        readPdfBytesCached(path, new BridgeClient.Callback<byte[]>() {
            @Override
            public void onSuccess(byte[] data) {
                if (act.isDead() || act.canvas == null || !path.equals(act.canvas.getDocumentPath())) return;
                if (act.canvas.isInkInProgress()) {
                    act.saveHandler.postDelayed(Documents.this::reloadOpenInkFromStore, 1000L);
                    return;
                }
                DocumentStateStore.Reconciled r;
                try {
                    saveUndoHistory(true);
                    r = act.docStore.reconcile(path, documentSliceFromExport(act.canvas.exportCanvasState()));
                } catch (Exception e) {
                    Log.w(MainActivity.TAG, "merge with the synced ink: " + e.getMessage());
                    return;
                }
                inkReloadRetries = 0;
                if (r == null) return;
                applyOpenedPdf(path, data, false);
                if (r.keptAside != null) {
                    act.conversations.appendChat("warn", "The handwriting in " + path + " changed on another "
                            + "device while you were writing here, and the two could not be merged. The other "
                            + "device's version is shown; yours is kept on this device as " + r.keptAside.getName() + ".");
                }
            }

            @Override
            public void onError(String message) {
                // Not readable just now: the slice stays unwritten (nothing is lost); try again
                // for a while, then on the next save (it finds the file changed and comes back here).
                if (!act.isDead() && ++inkReloadRetries <= 12) {
                    act.saveHandler.postDelayed(Documents.this::reloadOpenInkFromStore, 5000L);
                }
            }
        });
    }

    private int inkReloadRetries;

    private boolean pdfReloadInFlight;
    private boolean pdfReloadAgain;

    /**
     * The open PDF changed on the Mac (an agent rebuilt it, a script wrote it): fetch it
     * again — a conditional request, so an unchanged file costs a 304 — and reopen it in
     * place. Ink, page looks and the camera ride along through the same stash/restore
     * path as switching documents. Deferred while a stroke is under the pen.
     */
    void reloadOpenPdfIfChanged() {
        if (act.canvas == null || act.bridge == null || act.isDead()) return;
        final String path = act.canvas.getDocumentPath();
        if (path == null || path.isEmpty()) return;
        if (pdfReloadInFlight) {
            pdfReloadAgain = true;
            return;
        }
        pdfReloadInFlight = true;
        final java.io.File cache = pdfCacheFile(path);
        String etag0 = cache.isFile() ? pdfCacheEtag(path) : null;
        if (etag0 != null && !cacheMatchesEtag(cache, etag0)) etag0 = null;
        final String known = etag0;
        act.workspace.readFileBytesConditional(path, known, new BridgeClient.BinaryCallback() {
            @Override
            public void onSuccess(byte[] bytes, String etag) {
                pdfReloadInFlight = false;
                if (act.isDead() || act.canvas == null) return;
                if (bytes != null) {
                    if (writeCacheFile(cache, bytes)) storePdfCacheEtag(path, etag);
                    else storePdfCacheEtag(path, null);
                    if (path.equals(act.canvas.getDocumentPath())
                            && CodeCanvasView.hashBytes(bytes) != act.canvas.getDocumentBytesHash()) {
                        applyReloadedPdf(path, bytes, 0);
                    }
                }
                if (pdfReloadAgain) {
                    pdfReloadAgain = false;
                    reloadOpenPdfIfChanged();
                }
            }

            @Override
            public void onError(String message) {
                pdfReloadInFlight = false;
                pdfReloadAgain = false;
                // Deleted or unreachable: keep showing what we have.
            }
        });
    }

    private void applyReloadedPdf(String path, byte[] bytes, int attempt) {
        if (act.isDead() || act.canvas == null || !path.equals(act.canvas.getDocumentPath())) return;
        if ((act.canvas.isInkInProgress() || act.canvas.isNavigating()) && attempt < 40) {
            act.saveHandler.postDelayed(() -> applyReloadedPdf(path, bytes, attempt + 1), 250L);
            return;
        }
        if (act.pdfTextSelection != null) act.pdfTextSelection.clear();
        applyOpenedPdf(path, bytes);
    }

    /** True when a workspace change in {@code dirs} may have touched the open PDF. */
    boolean filesEventTouchesOpenPdf(java.util.List<String> dirs) {
        if (act.canvas == null) return false;
        String doc = act.canvas.getDocumentPath();
        if (doc == null || doc.isEmpty()) return false;
        if (dirs == null || dirs.isEmpty()) return true;  // old bridge: no detail, just check
        String d = normalizeRel(doc);
        int slash = d.lastIndexOf('/');
        String parent = slash >= 0 ? d.substring(0, slash) : "";
        for (String dir : dirs) {
            if (parent.equals(normalizeRel(dir))) return true;
        }
        return false;
    }

    private static String normalizeRel(String p) {
        if (p == null) return "";
        String s = p.replace('\\', '/').trim();
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return ".".equals(s) ? "" : s;
    }

    void createPdfDocumentAt(String relPath) {
        createPdfDocumentAt(relPath, 1, 0, null, 1f, null);
    }

    /**
     * A new app-made PDF of {@code pages} A4 pages, opened, with paper ({@code paper} ARGB, 0 = the
     * theme's) and ruling ({@code style}: blank/dots/grid/lines, null = blank) on every page.
     * {@code done} gets null on success, else a short reason.
     */
    void createPdfDocumentAt(String relPath, int pages, int paper, String style, float ruleScale,
            java.util.function.Consumer<String> done) {
        if (act.bridge == null) {
            if (done != null) done.accept("not connected to the workspace");
            return;
        }
        final String path = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        final int count = Math.max(1, pages);
        new Thread(() -> {
            try {
                byte[] bytes = PdfDocumentIo.createBlankA4(count);
                act.workspace.writeFileBytesSync(path, bytes);
                act.runOnUiThread(() -> {
                    if (act.isDead()) return;
                    act.appCreatedDocs.add(path);
                    if (act.folderExplorer != null) act.folderExplorer.onShown();
                    openPdfDocumentFresh(path, bytes, true, count);
                    if (act.canvas != null && (paper != 0 || (style != null && !"blank".equals(style)))) {
                        act.canvas.applyPageLook(paper, style, ruleScale, CodeCanvasView.PageLookScope.ALL);
                        act.persistence.scheduleSave();
                    }
                    if (done != null) done.accept(null);
                });
            } catch (Exception e) {
                act.runOnUiThread(() -> {
                    if (act.isDead()) return;
                    if (done != null) done.accept("create PDF: " + e.getMessage());
                    else act.conversations.appendChat("warn", "create PDF: " + e.getMessage());
                });
            }
        }).start();
    }

    private void openPdfDocumentFresh(String path, byte[] data, boolean blankOwned, int pageCount) {
        if (act.canvas == null || data == null) return;
        try {
            stashCurrentDocumentState();
            act.canvas.closeDocument();
            act.canvas.openDocument(act, path, data, pageCount, blankOwned, 0);
            if (act.folderExplorer != null) act.folderExplorer.syncCurrent();
            act.overflowMenu.noteRecentDoc(path);
            act.persistence.scheduleSave();
            act.canvasAgent.pushCanvasStateToBridge();
        } catch (Exception e) {
            act.conversations.appendChat("warn", "PDF open failed: " + e.getMessage());
        }
    }

    /** Re-read the open document's handwriting once the ink has settled. */
    void scheduleInkIndex() {
        if (act.handwriting == null || !act.handwriting.isEnabled() || act.canvas == null) return;
        act.saveHandler.removeCallbacks(inkIndexRunnable);
        act.saveHandler.postDelayed(inkIndexRunnable, INK_INDEX_DELAY_MS);
    }

    private void runInkIndex() {
        if (act.handwriting == null || !act.handwriting.isEnabled() || act.canvas == null
                || !act.canvas.hasDocument() || act.canvas.isInkInProgress()) {
            return;
        }
        act.handwriting.update(act.canvas.getDocumentPath(), act.canvas.collectInkLines());
    }

    /** Write the open document's undo history, if keeping it is on. */
    void saveUndoHistory() {
        if (!act.keepUndoHistory || act.undoHistory == null || act.canvas == null || !act.canvas.hasDocument()) {
            return;
        }
        String path = act.canvas.getDocumentPath();
        // Its saved history is still being read: what is here now (nothing yet) must not replace it.
        if (path.equals(historyLoading)) return;
        act.undoHistory.save(path, act.canvas.captureUndoHistory());
        historySavedAt = android.os.SystemClock.uptimeMillis();
        historySavedKey = path + "#" + act.canvas.historyKey();
    }

    /**
     * The history goes out with an autosave at most every {@link #HISTORY_SAVE_GAP_MS}, and always
     * when leaving the app or the document ({@code now}). It is the whole history, of a document of
     * any length (15 MB for a long one), and went out after every stroke; what an app that dies
     * meanwhile loses is the undo of its last half minute.
     */
    void saveUndoHistory(boolean now) {
        if (act.canvas == null || !act.canvas.hasDocument()) return;
        // Nothing happened to it since it was saved (or read): the file holds it already.
        if ((act.canvas.getDocumentPath() + "#" + act.canvas.historyKey()).equals(historySavedKey)) return;
        if (!now && android.os.SystemClock.uptimeMillis() - historySavedAt < HISTORY_SAVE_GAP_MS) return;
        saveUndoHistory();
    }

    private static final long HISTORY_SAVE_GAP_MS = 30_000L;
    private long historySavedAt;
    /** The document and {@link CodeCanvasView#historyKey} the saved history was written (or read) for. */
    private String historySavedKey;
    /** The document whose saved history is being read (see {@link #restoreUndoHistory}), or null. */
    private String historyLoading;
    private int historyLoad;
    private final java.util.concurrent.ExecutorService historyReader = Pools.create("undo-history-read", 1);

    /**
     * Puts back the history saved for {@code path}; call right after its content loads. The file is
     * read off the UI thread (a long document's history held it for over a second at every open)
     * and taken in when it arrives, if the content is still what it was saved with.
     */
    void restoreUndoHistory(String path) {
        if (!act.keepUndoHistory || act.undoHistory == null || act.canvas == null || path == null) return;
        final int load = ++historyLoad;
        historyLoading = path;
        historyReader.execute(() -> {
            org.json.JSONObject h = act.undoHistory.load(path);
            act.runOnUiThread(() -> {
                if (load != historyLoad) return;
                historyLoading = null;
                if (h == null || act.isDead() || act.canvas == null || !path.equals(act.canvas.getDocumentPath())) return;
                long perf = Perf.begin("doc.undoHistory");
                // Just as it is on disk: the next autosave has nothing new to write.
                if (act.canvas.restoreUndoHistory(h)) {
                    historySavedAt = android.os.SystemClock.uptimeMillis();
                    historySavedKey = path + "#" + act.canvas.historyKey();
                }
                Perf.end("doc.undoHistory", perf, path);
            });
        });
    }

    /** Persist the open document’s ink/pages into {@link MainActivity#docStore} (keyed by path). */
    void stashCurrentDocumentState() {
        stashCurrentDocumentState(false);
    }

    /** @param leaving the document is being switched away from: keep it ready to come back to. */
    void stashCurrentDocumentState(boolean leaving) {
        if (act.canvas == null || !act.canvas.hasDocument()) return;
        saveUndoHistory(true);
        try {
            org.json.JSONObject export = act.canvas.exportCanvasState();
            String path = export.optString("documentPath", "");
            if (path.isEmpty()) return;
            org.json.JSONObject slice = documentSliceFromExport(export);
            act.docStore.put(path, slice);
            if (leaving) {
                act.canvas.parkForReturn(path, slice);
                act.docStore.pin(act.canvas.parkedPaths());
            }
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "stash document state: " + e.getMessage());
        }
    }

    static org.json.JSONObject documentSliceFromExport(org.json.JSONObject export)
            throws Exception {
        org.json.JSONObject slice = new org.json.JSONObject();
        String[] keys = {
                "documentPath", "pageCount", "blankOwned", "blankPrefix",
                "pageBg", "plainPaper", "pageStyle", "pageRuleScale", "pageLooks", "webBlocks",
                "strokes", "images", "textFields", "matrix",
                "baseThicknessPx", "inkColor", "inkName", "eraseMode",
                "selectInk", "selectImages", "lassoSelectInk", "lassoSelectImages",
                "eraseSelectInk", "eraseSelectImages", "eraseSelectHighlighter", "eraseSelectText",
                "lassoSelectHighlighter", "lassoSelectText", SyncMerge.CONFLICTS_KEY
        };
        for (String k : keys) {
            if (export.has(k)) slice.put(k, export.get(k));
        }
        stripAgentPlacedTextFields(slice);
        return slice;
    }

    /** Drop agent-batched note ids from a document slice (mutates in place). */
    private static void stripAgentPlacedTextFields(org.json.JSONObject slice) {
        if (slice == null) return;
        org.json.JSONArray tfs = slice.optJSONArray("textFields");
        if (tfs == null) return;
        org.json.JSONArray kept = new org.json.JSONArray();
        for (int i = 0; i < tfs.length(); i++) {
            org.json.JSONObject tf = tfs.optJSONObject(i);
            if (tf == null) continue;
            if (CodeCanvasView.isAgentPlacedId(tf.optString("id", ""))) continue;
            kept.put(tf);
        }
        try {
            slice.put("textFields", kept);
        } catch (Exception ignored) {
        }
    }

    void promptCreatePdfDocument() {
        final android.widget.EditText input = new android.widget.EditText(act);
        input.setHint("Document name");
        input.setText("Untitled");
        input.setSingleLine(true);
        input.selectAll();
        int pad = act.dp(16);
        input.setPadding(pad, pad, pad, pad);
        // NeoPen (with the NeoPen extension installed): the document is also printed for the Neo
        // smartpen, which then writes into it (NeoPen); it needs to know how many pages.
        final boolean neoPenThere = act.neoPen.available();
        final boolean[] neo = {false};
        final android.widget.EditText pages = new android.widget.EditText(act);
        android.view.View body = input;
        if (neoPenThere) {
            android.widget.LinearLayout col = new android.widget.LinearLayout(act);
            col.setOrientation(android.widget.LinearLayout.VERTICAL);
            col.addView(input, MainActivity.matchWrap());
            pages.setHint("Pages (1–" + NeoPen.PATTERNS + ")");
            pages.setText("4");
            pages.setSingleLine(true);
            pages.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            pages.setPadding(pad, pad, pad, pad);
            pages.setVisibility(android.view.View.GONE);
            col.addView(act.settingsPanel.settingsSwitchItem(R.drawable.ic_ink, "NeoPen",
                    "Also save a printout for the Neo smartpen to Downloads; what you write on it lands here", false, on -> {
                        neo[0] = on;
                        pages.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
                        if (on) pages.requestFocus();
                    }), MainActivity.matchWrap());
            col.addView(pages, MainActivity.matchWrap());
            body = col;
        }
        new M3Dialog.Builder(act)
                .setTitle("New PDF")
                .setView(body)
                .requireText(input)
                .setPositiveButton("Create", (d, w) -> {
                    String name = input.getText() != null ? input.getText().toString().trim() : "";
                    if (name.isEmpty()) name = "untitled.pdf";
                    if (!name.toLowerCase().endsWith(".pdf")) name = name + ".pdf";
                    if (name.contains("/")) name = name.substring(name.lastIndexOf('/') + 1);
                    String rel = name;
                    if (act.activeProjectPath != null && !act.activeProjectPath.isEmpty()) {
                        rel = act.activeProjectPath + "/" + name;
                    }
                    // Never over a document that has the name already.
                    if (act.localWorkspace != null) rel = act.localWorkspace.freePath(rel);
                    if (!neo[0]) {
                        createPdfDocumentAt(rel);
                        return;
                    }
                    int n;
                    try {
                        n = Integer.parseInt(pages.getText() != null ? pages.getText().toString().trim() : "");
                    } catch (NumberFormatException e) {
                        n = 0;
                    }
                    if (n < 1 || n > NeoPen.PATTERNS) {
                        act.snackbar("NeoPen: say how many pages, 1 to " + NeoPen.PATTERNS, true);
                        return;
                    }
                    final String path = rel;
                    final int count = n;
                    createPdfDocumentAt(path, count, 0, null, 1f, err -> {
                        if (err != null) act.snackbar(err, true);
                        else act.neoPen.printNew(path, count);
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Writes blank PDFs one after another, so the last page count is the one that stays. */
    private final java.util.concurrent.ExecutorService blankWriter =
            Pools.create("cc-blank-pdf", 1, Thread.NORM_PRIORITY);

    /**
     * Pages of an app-made blank document were added or removed on the canvas already; its PDF
     * catches up here. It used to be the other way round — write, then open the whole document
     * again — so a page came late and every page was drawn anew.
     */
    private void writeBlankPagesBehind() {
        act.persistence.scheduleSave();
        final String path = act.canvas.getDocumentPath();
        final int pages = act.canvas.getDocumentPageCount();
        blankWriter.execute(() -> {
            try {
                byte[] bytes = PdfDocumentIo.createBlankA4(pages);
                act.workspace.writeFileBytesSync(path, bytes);
                final long hash = CodeCanvasView.hashBytes(bytes);
                act.runOnUiThread(() -> {
                    if (act.isDead() || act.canvas == null) return;
                    act.canvas.blankFileWritten(path, pages, hash);
                    act.persistence.scheduleSave();
                });
            } catch (Exception e) {
                // The page count is saved with the ink: the page stays, only the file lacks it.
                Log.w("InksideDocs", "could not write the pages of " + path, e);
            }
        });
    }

    void appendDocumentPageFromOvershoot() {
        if (act.canvas == null || !act.canvas.hasDocument()) return;
        if (act.canvas.isPaperOnlyDocument() && act.bridge != null) {
            act.canvas.appendDocumentPage();
            writeBlankPagesBehind();
            return;
        }
        final String path = act.canvas.getDocumentPath();
        final int nextCount = act.canvas.getDocumentPageCount() + 1;
        if (act.canvas.isBlankOwnedDocument() && act.bridge != null) {
            new Thread(() -> {
                try {
                    byte[] bytes = PdfDocumentIo.createBlankA4(nextCount);
                    act.workspace.writeFileBytesSync(path, bytes);
                    act.runOnUiThread(() -> {
                        if (act.isDead() || act.canvas == null) return;
                        try {
                            // Preserve annotations: openDocument only swaps the substrate.
                            act.canvas.openDocument(act, path, bytes, nextCount, true);
                            act.persistence.scheduleSave();
                        } catch (Exception e) {
                            act.canvas.appendDocumentPage();
                            act.persistence.scheduleSave();
                        }
                    });
                } catch (Exception e) {
                    act.runOnUiThread(() -> {
                        if (act.canvas != null) {
                            act.canvas.appendDocumentPage();
                            act.persistence.scheduleSave();
                        }
                    });
                }
            }).start();
        } else {
            act.canvas.appendDocumentPage();
            act.persistence.scheduleSave();
        }
    }

    void prependDocumentPageFromOvershoot() {
        if (act.canvas == null || !act.canvas.hasDocument()) return;
        final String path = act.canvas.getDocumentPath();
        final int nextCount = act.canvas.getDocumentPageCount() + 1;
        // Shift annotations + camera first so content stays put; blankPrefix marks the
        // new page above the file so restore doesn't shove it under as a suffix blank.
        final int before = act.canvas.getDocumentPageCount();
        act.canvas.prependDocumentPage();
        act.persistence.scheduleSave();
        if (act.canvas.isPaperOnlyDocument() && act.bridge != null) {
            if (act.canvas.getDocumentPageCount() != before) writeBlankPagesBehind();
            return;
        }
        if (act.canvas.isBlankOwnedDocument() && act.bridge != null) {
            new Thread(() -> {
                try {
                    byte[] bytes = PdfDocumentIo.createBlankA4(nextCount);
                    act.workspace.writeFileBytesSync(path, bytes);
                    act.runOnUiThread(() -> {
                        if (act.isDead() || act.canvas == null) return;
                        try {
                            // Full rewrite: blank pages are real file pages → prefix 0.
                            act.canvas.openDocument(act, path, bytes, nextCount,
                                    true, 0);
                            act.persistence.scheduleSave();
                        } catch (Exception e) {
                            act.persistence.scheduleSave();
                        }
                    });
                } catch (Exception e) {
                    act.runOnUiThread(act.persistence::scheduleSave);
                }
            }).start();
        }
    }

    private void openPdfEditor(String path) {
        openPdfDocument(path);
    }

    void deleteDocumentPageAt(int pageIndex) {
        if (act.canvas == null || !act.canvas.canDeleteDocumentPage(pageIndex)) return;
        final String path = act.canvas.getDocumentPath();
        final boolean blankOwned = act.canvas.isBlankOwnedDocument();
        if (!act.canvas.deleteDocumentPage(pageIndex)) return;
        act.persistence.scheduleSave();
        if (act.canvas.isPaperOnlyDocument() && act.bridge != null) {
            writeBlankPagesBehind();
            return;
        }
        if (blankOwned && act.bridge != null && path != null && !path.isEmpty()) {
            final int nextCount = Math.max(1, act.canvas.getDocumentPageCount());
            new Thread(() -> {
                try {
                    byte[] bytes = PdfDocumentIo.createBlankA4(nextCount);
                    act.workspace.writeFileBytesSync(path, bytes);
                    act.runOnUiThread(() -> {
                        if (act.isDead() || act.canvas == null) return;
                        try {
                            act.canvas.openDocument(act, path, bytes, nextCount,
                                    true, 0);
                            act.persistence.scheduleSave();
                        } catch (Exception e) {
                            act.persistence.scheduleSave();
                        }
                    });
                } catch (Exception e) {
                    act.runOnUiThread(act.persistence::scheduleSave);
                }
            }).start();
        }
    }
}
