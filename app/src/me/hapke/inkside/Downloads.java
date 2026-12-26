package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Download to tablet: a file, or a whole folder with its subfolders, into Downloads/Inkside.
 * A PDF goes either as it is or with the handwriting drawn onto its pages — asked each time
 * ("Include handwriting", the last answer preselected).
 *
 * <p>The handwriting is drawn the way Export PDF draws it: the open document straight from
 * the screen (strokes not saved yet included); any other from its saved ink, on a canvas of
 * its own that is never shown and renders no pages, then stamped onto the PDF. Files go one
 * at a time, so a big folder does not hold every document in memory at once.
 */
final class Downloads {
    private static final String PREF_INK = "download_ink";

    private final MainActivity act;
    private boolean running;
    /** {workspace path, folder under Downloads/Inkside or null}. */
    private final ArrayDeque<String[]> queue = new ArrayDeque<>();
    private boolean ink;
    private boolean folder;
    private String rootName;
    private int total;
    private int saved;
    private int failed;
    private int inked;
    /** PDFs whose handwriting could not be drawn: saved as they are. */
    private int inkFailed;
    private String lastError;
    private String lastSavedName;
    private int listing;

    Downloads(MainActivity act) {
        this.act = act;
    }

    /** Asks whether to include handwriting (for a folder or a PDF), then downloads. */
    void start(String path, boolean isDir) {
        if (act.workspace == null || path == null || path.isEmpty()) return;
        if (running) {
            act.statusToast("A download is already running");
            return;
        }
        final String leaf = leafOf(path);
        if (!isDir && !isPdf(path)) {
            run(path, false, false);
            return;
        }
        final SharedPreferences prefs = act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
        final boolean[] withInk = {prefs.getBoolean(PREF_INK, true)};
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(act.settingsPanel.settingsSwitchItem(R.drawable.ic_ink, "Include handwriting",
                isDir ? "Your ink, text boxes and images, drawn onto every PDF in the folder"
                        : "Your ink, text boxes and images, drawn onto the pages",
                withInk[0], on -> withInk[0] = on));
        new M3Dialog.Builder(act)
                .setTitle("Download “" + leaf + "”")
                .setMessage(isDir ? "Every file in the folder goes to Downloads/Inkside/" + leaf + "."
                        : "Saved to Downloads/Inkside on this device.")
                .setView(box)
                .setPositiveButton("Download", (d, w) -> {
                    prefs.edit().putBoolean(PREF_INK, withInk[0]).apply();
                    run(path, isDir, withInk[0]);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void run(String path, boolean isDir, boolean includeInk) {
        running = true;
        ink = includeInk;
        folder = isDir;
        rootName = leafOf(path);
        queue.clear();
        total = saved = failed = inked = inkFailed = 0;
        lastError = null;
        lastSavedName = null;
        if (!isDir) {
            queue.add(new String[]{path, null});
            total = 1;
            act.statusToastShort(includeInk && isPdf(path) ? "Downloading with handwriting…" : "Downloading…");
            next();
            return;
        }
        act.statusToastShort("Collecting the files in " + rootName + "…");
        listing = 0;
        collect(path, rootName);
    }

    /** Every file under {@code dir}, kept with the folder it goes to; then the downloads start. */
    private void collect(String dir, String into) {
        listing++;
        act.workspace.listFiles(dir, new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                if (value != null) {
                    for (BridgeClient.FileEntry e : value.items) {
                        if (e.name == null || e.name.startsWith(".")) continue;
                        if ("dir".equals(e.type)) collect(e.path, into + "/" + e.name);
                        else queue.add(new String[]{e.path, into});
                    }
                }
                listed();
            }

            @Override
            public void onError(String message) {
                lastError = message;
                listed();
            }
        });
    }

    private void listed() {
        if (--listing > 0 || act.isDead()) return;
        total = queue.size();
        if (total == 0) {
            running = false;
            act.statusToast(lastError != null ? "Download failed: " + lastError : rootName + " has no files to download");
            return;
        }
        next();
    }

    private void next() {
        if (act.isDead()) {
            running = false;
            return;
        }
        final String[] item = queue.poll();
        if (item == null) {
            finish();
            return;
        }
        if (folder) act.statusToastShort("Downloading " + (saved + failed + 1) + " of " + total + "…");
        final String path = item[0];
        act.workspace.readFileBytes(path, new BridgeClient.Callback<byte[]>() {
            @Override
            public void onSuccess(byte[] data) {
                if (act.isDead()) return;
                if (ink && isPdf(path)) {
                    drawInk(path, data, () -> inkFailed++, out -> save(path, item[1], out != null ? out : data, out != null));
                } else {
                    save(path, item[1], data, false);
                }
            }

            @Override
            public void onError(String message) {
                failed++;
                lastError = message;
                next();
            }
        });
    }

    private void save(String path, String into, byte[] data, boolean withInk) {
        new Thread(() -> {
            String name = null;
            String error = null;
            try {
                name = act.transfers.saveToDownloads(leafOf(path), mimeOf(path), data, into).name;
            } catch (Exception e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            final String n = name;
            final String err = error;
            act.runOnUiThread(() -> {
                if (n != null) {
                    saved++;
                    lastSavedName = n;
                    if (withInk) inked++;
                } else {
                    failed++;
                    lastError = err;
                }
                next();
            });
        }, "cc-download").start();
    }

    private void finish() {
        running = false;
        if (act.isDead()) return;
        StringBuilder msg = new StringBuilder();
        if (!folder) {
            if (saved == 1) {
                msg.append("Saved to Downloads/Inkside/").append(lastSavedName);
                if (inked == 1) msg.append(" with handwriting");
            } else {
                msg.append("Download failed: ").append(lastError);
            }
        } else {
            msg.append("Saved ").append(saved).append(saved == 1 ? " file" : " files")
                    .append(" to Downloads/Inkside/").append(rootName);
            if (inked > 0) msg.append(", ").append(inked).append(" with handwriting");
            if (failed > 0) msg.append(" · ").append(failed).append(" could not be saved")
                    .append(lastError != null ? " (" + lastError + ")" : "");
        }
        if (ink && inkFailed > 0) {
            msg.append(" · handwriting could not be drawn on ").append(inkFailed)
                    .append(inkFailed == 1 ? " PDF (saved without it)" : " PDFs (saved without it)");
        }
        act.statusToast(msg.toString());
    }

    // ---- handwriting ------------------------------------------------------------------

    /** What {@link #pdfWithInk} hands back: the PDF, whether handwriting went onto it, or why it failed. */
    interface InkedPdf {
        void done(byte[] pdf, boolean inked, String error);
    }

    /**
     * For extensions (permission {@code files}): the workspace PDF at {@code path} with its
     * handwriting drawn on, as Download with "Include handwriting" makes it; as it is when it
     * has none. Call and answer on the main thread. Does not touch a running download.
     */
    void pdfWithInk(String path, InkedPdf cb) {
        if (act.workspace == null) {
            cb.done(null, false, "no workspace is open");
            return;
        }
        act.workspace.readFileBytes(path, new BridgeClient.Callback<byte[]>() {
            @Override
            public void onSuccess(byte[] data) {
                if (act.isDead()) {
                    cb.done(null, false, "the app is closing");
                    return;
                }
                final boolean[] broken = {false};
                drawInk(path, data, () -> broken[0] = true, out -> {
                    if (broken[0]) cb.done(null, false, "the handwriting of " + leafOf(path) + " could not be drawn");
                    else cb.done(out != null ? out : data, out != null, null);
                });
            }

            @Override
            public void onError(String message) {
                cb.done(null, false, message);
            }
        });
    }

    /**
     * As {@link #pdfWithInk} with no window there: the handwriting as the document's saved state
     * has it, drawn by a canvas of its own. Not on the main thread; answers on any.
     */
    static void pdfWithSavedInk(android.content.Context ctx, LocalWorkspace ws, String path, InkedPdf cb) {
        try {
            byte[] pdf = ws.readFileBytesSync(path);
            JSONObject slice = DocumentStateStore.readSaved(Profiles.filesDir(ctx, Profiles.LOCAL), path, MAX_SAVED_INK);
            if (slice == null && DocumentStateStore.hasSaved(Profiles.filesDir(ctx, Profiles.LOCAL), path)) {
                cb.done(null, false, "the handwriting of " + leafOf(path) + " could not be read; open Inkside and ask again");
                return;
            }
            if (!hasContent(slice)) {
                cb.done(pdf, false, null);
                return;
            }
            float[] g = pdfGeometry(ctx, pdf);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                String failed = "the handwriting of " + leafOf(path) + " could not be drawn";
                try {
                    ThemeConfig.AppTheme theme = ThemeConfig.loadSaved(ctx);
                    CodeCanvasView off = new CodeCanvasView(new android.view.ContextThemeWrapper(ctx, R.style.AppTheme));
                    off.applyAppTheme(theme);
                    off.importCanvasState(slice);
                    off.openDocumentForExport(path, (int) g[0], g[1], g[2], Math.max(1, slice.optInt("pageCount", 1)),
                            slice.optBoolean("blankOwned", false), Math.max(0, slice.optInt("blankPrefix", 0)));
                    off.exportAnnotationLayer(new CodeCanvasView.ExportOptions(), null, layer -> {
                        if (layer.pdf == null) {
                            cb.done(null, false, failed);
                            return;
                        }
                        ws.flattenPdf(path, layer.filePages, layer.pdf, new BridgeClient.Callback<byte[]>() {
                            @Override
                            public void onSuccess(byte[] value) {
                                cb.done(value, true, null);
                            }

                            @Override
                            public void onError(String message) {
                                cb.done(null, false, failed);
                            }
                        });
                    });
                } catch (Throwable e) {
                    android.util.Log.w(MainActivity.TAG, "handwriting of " + path + " without a window", e);
                    cb.done(null, false, failed);
                }
            });
        } catch (Exception e) {
            cb.done(null, false, e.getMessage() != null ? e.getMessage() : String.valueOf(e));
        }
    }

    /** Saved ink larger than this is not read beside the app's own copy. */
    private static final long MAX_SAVED_INK = 64L << 20;

    /**
     * {@code pdf} with the document's handwriting stamped on, to {@code done} on the main
     * thread; null when it has none (or it could not be drawn: counted, the PDF goes as it is).
     */
    private void drawInk(String path, byte[] pdf, Runnable inkFail, java.util.function.Consumer<byte[]> done) {
        CodeCanvasView open = act.canvas;
        if (open != null && open.hasDocument() && path.equals(open.getDocumentPath())) {
            // On screen: what it shows, strokes not saved yet included.
            exportFrom(open, path, inkFail, done);
            return;
        }
        final JSONObject slice = act.docStore != null ? act.docStore.peek(path) : null;
        if (!hasContent(slice)) {
            done.accept(null);
            return;
        }
        new Thread(() -> {
            float[] geo = null;
            try {
                geo = pdfGeometry(act, pdf);
            } catch (Exception e) {
                android.util.Log.w(MainActivity.TAG, "download: cannot read " + path, e);
            }
            final float[] g = geo;
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                if (g == null) {
                    inkFail.run();
                    done.accept(null);
                    return;
                }
                try {
                    // Its own canvas, never shown, drawn like the screen would draw it.
                    CodeCanvasView off = new CodeCanvasView(act);
                    off.applyAppTheme(ThemeConfig.appThemeById(act.appThemeId));
                    off.importCanvasState(slice);
                    boolean owned = act.appCreatedDocs.contains(path) || slice.optBoolean("blankOwned", false);
                    off.openDocumentForExport(path, (int) g[0], g[1], g[2],
                            Math.max(1, slice.optInt("pageCount", 1)), owned,
                            Math.max(0, slice.optInt("blankPrefix", 0)));
                    exportFrom(off, path, inkFail, done);
                } catch (Throwable e) {
                    android.util.Log.w(MainActivity.TAG, "download: handwriting of " + path, e);
                    inkFail.run();
                    done.accept(null);
                }
            });
        }, "cc-download-geometry").start();
    }

    /** Every page with everything on it, stamped onto the PDF where the workspace keeps it. */
    private void exportFrom(CodeCanvasView canvas, String path, Runnable inkFail, java.util.function.Consumer<byte[]> done) {
        canvas.exportAnnotationLayer(new CodeCanvasView.ExportOptions(), null, layer -> {
            if (act.isDead()) return;
            if (layer.pdf == null) {
                inkFail.run();
                done.accept(null);
                return;
            }
            act.workspace.flattenPdf(path, layer.filePages, layer.pdf, new BridgeClient.Callback<byte[]>() {
                @Override
                public void onSuccess(byte[] value) {
                    done.accept(value);
                }

                @Override
                public void onError(String message) {
                    android.util.Log.w(MainActivity.TAG, "download: stamping " + path + ": " + message);
                    inkFail.run();
                    done.accept(null);
                }
            });
        });
    }

    private static boolean hasContent(JSONObject slice) {
        if (slice == null) return false;
        for (String k : new String[]{"strokes", "images", "textFields"}) {
            JSONArray a = slice.optJSONArray(k);
            if (a != null && a.length() > 0) return true;
        }
        return false;
    }

    /** {pages, first page width, first page height}, as DocumentPages.open reads them. */
    private static float[] pdfGeometry(android.content.Context ctx, byte[] pdf) throws Exception {
        java.io.File tmp = java.io.File.createTempFile("download-", ".pdf", ctx.getCacheDir());
        try {
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(pdf);
            }
            try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(
                    tmp, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                 android.graphics.pdf.PdfRenderer r = new android.graphics.pdf.PdfRenderer(fd)) {
                if (r.getPageCount() <= 0) throw new Exception("PDF has no pages");
                try (android.graphics.pdf.PdfRenderer.Page p = r.openPage(0)) {
                    return new float[]{r.getPageCount(), p.getWidth(), p.getHeight()};
                }
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    // ---- names -------------------------------------------------------------------------

    private static boolean isPdf(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    private static String leafOf(String path) {
        String p = path;
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        int slash = p.lastIndexOf('/');
        String leaf = slash >= 0 ? p.substring(slash + 1) : p;
        return leaf.isEmpty() || ".".equals(leaf) ? "Workspace" : leaf;
    }

    private static String mimeOf(String path) {
        String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(leafOf(path));
        if (ext == null || ext.isEmpty()) {
            int dot = path.lastIndexOf('.');
            ext = dot >= 0 ? path.substring(dot + 1) : "";
        }
        return ext.isEmpty() ? null
                : android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
    }
}
