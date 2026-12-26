package me.hapke.inkside;

import android.graphics.Bitmap;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The agent's side of the canvas: bridge events, page captures and canvas commands.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class CanvasAgent {
    private final MainActivity act;

    CanvasAgent(MainActivity act) {
        this.act = act;
    }

    void startCanvasEvents() {
        if (!act.computers.hasHost()) return; // needs a connected computer
        if (act.bridge == null) return;
        act.bridge.startEvents(new BridgeClient.EventsListener() {
            @Override
            public void onMicEvent(org.json.JSONObject event) {
                if (act.isDead()) return;
                act.dictation.onLentMicEvent(event);
            }

            @Override
            public void onCanvasBatch(String batchId, org.json.JSONArray commands) {
                if (act.isDead()) return;
                applyCanvasBatch(batchId, commands);
            }

            @Override
            public void onFilesChanged(java.util.List<String> dirs) {
                if (act.isDead()) return;
                // Something changed on the computer: bring it over (the views reload once it has).
                if (act.remoteSync != null) {
                    act.remoteSync.requestNow();
                    return;
                }
                onFilesChanged();
                // An agent (or a script) rewriting the open PDF shows up on the page.
                if (act.documents.filesEventTouchesOpenPdf(dirs)) act.documents.reloadOpenPdfIfChanged();
            }

            @Override
            public void onFilesChanged() {
                if (act.isDead()) return;
                if (act.folderExplorer != null) {
                    act.folderExplorer.reloadOpenFolders();
                    act.folderExplorer.reloadShared();
                }
                if (act.allProjectsView != null && act.allProjectsView.getVisibility() == View.VISIBLE) {
                    act.allProjectsView.reload();
                }
                // An agent editing an artifact's HTML should show up on the page.
                act.artifacts.reloadArtifactOverlays();
                act.codeEditor.reloadEditorViz();
            }

            @Override
            public void onEventsError(String message) {
                // Quiet reconnect — BridgeClient retries on its own.
            }

            @Override
            public void onEventsConnected() {
                if (act.isDead()) return;
                // Back on the push channel: what it carried while it was down never came, so
                // catch up — files changed meanwhile and chats that went on without us.
                if (act.remoteSync != null) act.remoteSync.requestNow();
                else onFilesChanged();
                act.conversations.resumeRunningSessions(true);
                // A computer that restarted has forgotten what is installed here.
                act.extensions.register();
            }

            @Override
            public void onExtensionCall(JSONObject call) {
                if (act.isDead()) return;
                act.extensions.onHostCall(call);
            }

            @Override
            public void onCaptureRequest(JSONObject request) {
                if (act.isDead()) return;
                answerCaptureRequest(request);
            }
        });
    }

    // ---- Canvas awareness: screenshots of pages for the chat agent's tools -------------

    /** Long edge of a page screenshot sent to the agent (px). */
    private static final int CAPTURE_LONG_EDGE = 1600;

    private void answerCaptureRequest(JSONObject request) {
        final String id = request.optString("id", "");
        if (id.isEmpty() || act.bridge == null) return;
        final JSONObject reply = new JSONObject();
        try {
            reply.put("id", id);
            reply.put("ok", true);
            if (act.canvas == null || !act.canvas.hasDocument()) {
                reply.put("document", "");
                reply.put("images", new JSONArray());
                act.bridge.postCaptureResult(reply);
                return;
            }
            final int count = act.canvas.getDocumentPageCount();
            final int current = Math.max(0, act.canvas.currentPageIndex());
            reply.put("document", act.canvas.getDocumentPath());
            reply.put("currentPage", current + 1);
            reply.put("pageCount", count);
            if (!"pages".equals(request.optString("kind"))) {
                act.bridge.postCaptureResult(reply);
                return;
            }
            // Settings → AI: page viewing off means no screenshots, whoever asks.
            if (!act.agentSeesPages) {
                JSONObject refused = new JSONObject();
                refused.put("id", id);
                refused.put("ok", false);
                refused.put("error", "The user has turned off page viewing for the agent (Settings → AI).");
                act.bridge.postCaptureResult(refused);
                return;
            }
            JSONObject spec = request.optJSONObject("pages");
            String mode = spec != null ? spec.optString("mode", "current") : "current";
            int max = Math.max(1, request.optInt("maxPages", 20));
            final List<Integer> pages = new ArrayList<>();
            if ("all".equals(mode)) {
                for (int i = 0; i < count; i++) pages.add(i);
            } else if ("list".equals(mode) && spec.optJSONArray("list") != null) {
                JSONArray arr = spec.optJSONArray("list");
                for (int i = 0; i < arr.length(); i++) {
                    int p = arr.optInt(i, 0) - 1;
                    if (p >= 0 && p < count && !pages.contains(p)) pages.add(p);
                }
            } else {
                pages.add(current);
            }
            if (pages.size() > max) {
                reply.put("truncated", true);
                while (pages.size() > max) pages.remove(pages.size() - 1);
            }
            final JSONArray images = new JSONArray();
            reply.put("images", images);
            if (!pages.isEmpty()) {
                StringBuilder which = new StringBuilder();
                for (int i = 0; i < pages.size(); i++) {
                    if (i > 0) which.append(", ");
                    which.append(pages.get(i) + 1);
                }
                act.snackbar("Agent is looking at page"
                        + (pages.size() > 1 ? "s " : " ") + which, false);
            }
            captureNextPage(pages, 0, images, reply);
        } catch (Exception e) {
            try {
                reply.put("ok", false);
                reply.put("error", "capture failed: " + e.getMessage());
            } catch (Exception ignored) {
            }
            act.bridge.postCaptureResult(reply);
        }
    }

    private void captureNextPage(List<Integer> pages, int i, JSONArray images, JSONObject reply) {
        if (i >= pages.size() || act.canvas == null || act.isDead()) {
            if (act.bridge != null) act.bridge.postCaptureResult(reply);
            return;
        }
        final int page = pages.get(i);
        act.canvas.renderPage(page, CAPTURE_LONG_EDGE, CAPTURE_LONG_EDGE, true, bmp -> {
            if (bmp == null) {
                captureNextPage(pages, i + 1, images, reply);
                return;
            }
            final Runnable encode = () -> {
                try {
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
                    JSONObject img = new JSONObject();
                    img.put("page", page + 1);
                    img.put("mimeType", "image/jpeg");
                    img.put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
                    synchronized (images) {
                        images.put(img);
                    }
                } catch (Throwable t) {
                    Log.w(MainActivity.TAG, "page capture failed", t);
                } finally {
                    bmp.recycle();
                }
                act.runOnUiThread(() -> captureNextPage(pages, i + 1, images, reply));
            };
            // A shut-down pool drops work silently (Pools), so check here to free the page.
            if (act.saveExecutor.isShutdown()) {
                bmp.recycle();
                return;
            }
            act.saveExecutor.execute(encode);
        });
    }

    private void applyCanvasBatch(String batchId, org.json.JSONArray commands) {
        if (act.canvas == null || commands == null) {
            if (act.bridge != null) act.bridge.ackCanvasBatch(batchId, false, "no canvas");
            return;
        }
        runCanvasBatch(batchId, commands, 0);
    }

    /** Commands run in order; a page rewrite finishes asynchronously, so the next one waits for it. */
    private void runCanvasBatch(String batchId, org.json.JSONArray commands, int i) {
        if (i >= commands.length()) {
            finishCanvasBatch(batchId, null);
            return;
        }
        try {
            applyCanvasCommand(commands.getJSONObject(i), err -> {
                if (err != null) finishCanvasBatch(batchId, err);
                else runCanvasBatch(batchId, commands, i + 1);
            });
        } catch (Exception e) {
            finishCanvasBatch(batchId, e.getMessage() != null ? e.getMessage() : "apply failed");
        }
    }

    private void finishCanvasBatch(String batchId, String err) {
        if (act.bridge != null) {
            act.bridge.ackCanvasBatch(batchId, err == null, err == null ? "" : err);
        }
        if (err == null) {
            act.persistence.scheduleSave();
            pushCanvasStateToBridge();
        }
    }

    private static int paperColor(String paper) {
        if (paper == null || paper.isEmpty() || "theme".equals(paper) || "default".equals(paper)) return 0;
        if ("white".equals(paper)) return 0xFFFFFFFF;
        if ("black".equals(paper)) return 0xFF000000;
        String h = paper.startsWith("#") ? paper.substring(1) : paper;
        long v = Long.parseLong(h, 16);
        return h.length() == 6 ? (int) (0xFF000000L | v) : (int) v;
    }

    /** The order for a page rewrite from 1-based entries (0 = a new blank page), or an error string in [0]. */
    private String applyPageOrderOp(int[] oneBased, java.util.function.Consumer<String> done) {
        final int n = act.canvas.getDocumentPageCount();
        if (oneBased.length == 0) return "the document would have no pages";
        int[] order = new int[oneBased.length];
        for (int j = 0; j < oneBased.length; j++) {
            if (oneBased[j] < 0 || oneBased[j] > n) return "page " + oneBased[j] + " does not exist (document has " + n + ")";
            order[j] = oneBased[j] - 1;
        }
        if (!act.pageOrganizer.canInsertBlankPage(0)) return "pages cannot be changed right now";
        act.pageOrganizer.applyPageOrder(order, done::accept);
        return null;
    }

    /** Runs one command; {@code done} gets null on success, else a short error for the ack. */
    private void applyCanvasCommand(org.json.JSONObject cmd, java.util.function.Consumer<String> done) {
        if (cmd == null || act.canvas == null) {
            done.accept("null command");
            return;
        }
        String op = cmd.optString("op", "");
        try {
            switch (op) {
                case "note.create":
                case "note.update":
                case "note.delete":
                case "image.add":
                case "view.focus":
                    done.accept("op " + op + " disabled — use text.add / text.update / text.move / text.delete");
                    return;
                case "file.open": {
                    String path = cmd.optString("path", "");
                    if (path.isEmpty()) { done.accept("file.open needs path"); return; }
                    act.codeEditor.openScriptEditor(path);
                    done.accept(null);
                    return;
                }
                case "script.add": {
                    // Legacy op: scripts no longer live on the canvas — open in the editor.
                    String path = cmd.optString("path", "");
                    if (path.isEmpty()) { done.accept("script.add needs path"); return; }
                    act.codeEditor.openScriptEditor(path);
                    done.accept(null);
                    return;
                }
                case "pdf.open":
                case "pdf.add": {
                    String path = cmd.optString("path", "");
                    if (path.isEmpty()) { done.accept(op + " needs path"); return; }
                    act.documents.openPdfDocument(path);
                    done.accept(null);
                    return;
                }
                case "pdf.create": {
                    String path = cmd.optString("path", "");
                    if (path.isEmpty()) path = "untitled.pdf";
                    if (!path.toLowerCase().endsWith(".pdf")) path = path + ".pdf";
                    int pages = Math.max(1, Math.min(200, cmd.optInt("pages", 1)));
                    String style = cmd.optString("style", "blank");
                    float rule = (float) cmd.optDouble("ruleScale", 1.0);
                    act.documents.createPdfDocumentAt(path, pages, paperColor(cmd.optString("paper", "")),
                            style, rule, done);
                    return;
                }
                case "page.insert": {
                    if (!act.canvas.hasDocument()) { done.accept("no document open"); return; }
                    int n = act.canvas.getDocumentPageCount();
                    int after = cmd.optInt("after", n);
                    int count = Math.max(1, Math.min(200, cmd.optInt("count", 1)));
                    if (after < 0 || after > n) { done.accept("\"after\" must be 0.." + n); return; }
                    int[] order = new int[n + count];
                    for (int j = 0, src = 1; j < order.length; j++) {
                        order[j] = j >= after && j < after + count ? 0 : src++;
                    }
                    String err = applyPageOrderOp(order, done);
                    if (err != null) done.accept(err);
                    return;
                }
                case "page.delete": {
                    if (!act.canvas.hasDocument()) { done.accept("no document open"); return; }
                    int n = act.canvas.getDocumentPageCount();
                    boolean[] gone = new boolean[n + 1];
                    org.json.JSONArray list = cmd.optJSONArray("pages");
                    if (list == null) list = new org.json.JSONArray().put(cmd.optInt("pages", 0));
                    for (int i = 0; i < list.length(); i++) {
                        int p = list.optInt(i, 0);
                        if (p < 1 || p > n) { done.accept("page " + p + " does not exist (document has " + n + ")"); return; }
                        gone[p] = true;
                    }
                    java.util.ArrayList<Integer> keep = new java.util.ArrayList<>();
                    for (int p = 1; p <= n; p++) if (!gone[p]) keep.add(p);
                    if (keep.isEmpty()) { done.accept("a document needs at least one page"); return; }
                    int[] order = new int[keep.size()];
                    for (int j = 0; j < order.length; j++) order[j] = keep.get(j);
                    String err = applyPageOrderOp(order, done);
                    if (err != null) done.accept(err);
                    return;
                }
                case "page.move": {
                    if (!act.canvas.hasDocument()) { done.accept("no document open"); return; }
                    int n = act.canvas.getDocumentPageCount();
                    int from = cmd.optInt("from", 0), to = cmd.optInt("to", 0);
                    if (from < 1 || from > n || to < 1 || to > n) {
                        done.accept("pages must be within 1.." + n);
                        return;
                    }
                    java.util.ArrayList<Integer> list = new java.util.ArrayList<>();
                    for (int p = 1; p <= n; p++) list.add(p);
                    list.remove(Integer.valueOf(from));
                    list.add(to - 1, from);
                    int[] order = new int[n];
                    for (int j = 0; j < n; j++) order[j] = list.get(j);
                    String err = applyPageOrderOp(order, done);
                    if (err != null) done.accept(err);
                    return;
                }
                case "page.order": {
                    if (!act.canvas.hasDocument()) { done.accept("no document open"); return; }
                    org.json.JSONArray arr = cmd.optJSONArray("order");
                    if (arr == null) { done.accept("page.order needs order"); return; }
                    int[] order = new int[arr.length()];
                    for (int j = 0; j < order.length; j++) order[j] = arr.optInt(j, -1);
                    String err = applyPageOrderOp(order, done);
                    if (err != null) done.accept(err);
                    return;
                }
                case "text.add": {
                    if (!act.canvas.hasDocument()) { done.accept("no document open"); return; }
                    int page = cmd.optInt("page", 0) - 1;
                    if (page < 0 || page >= act.canvas.getDocumentPageCount()) {
                        done.accept("page " + (page + 1) + " does not exist");
                        return;
                    }
                    CanvasTextField tf = act.canvas.addTextOnPage(page, (float) cmd.optDouble("x", 40),
                            (float) cmd.optDouble("y", 40), cmd.optString("text", ""),
                            (float) cmd.optDouble("size", 0), (float) cmd.optDouble("width", 0));
                    done.accept(tf == null ? "could not place the text" : null);
                    return;
                }
                case "text.update": {
                    String id = cmd.optString("id", "");
                    if (act.canvas.findTextField(id) == null) { done.accept("no text box " + id); return; }
                    act.canvas.updateTextField(id, cmd.optString("text", ""));
                    done.accept(null);
                    return;
                }
                case "text.move": {
                    String id = cmd.optString("id", "");
                    float[] at = act.canvas.textFieldPagePosition(id);
                    if (at == null) { done.accept("no text box " + id); return; }
                    int page = cmd.has("page") ? cmd.optInt("page", 1) - 1 : act.canvas.pageOfTextField(id);
                    boolean ok = act.canvas.moveTextToPage(id, page,
                            (float) cmd.optDouble("x", at[0]), (float) cmd.optDouble("y", at[1]));
                    done.accept(ok ? null : "page " + (page + 1) + " does not exist");
                    return;
                }
                case "text.delete": {
                    String id = cmd.optString("id", "");
                    done.accept(act.canvas.removeTextFieldById(id) ? null : "no text box " + id);
                    return;
                }
                default:
                    done.accept("unsupported op " + op);
            }
        } catch (Exception e) {
            done.accept(e.getMessage() != null ? e.getMessage() : op + " failed");
        }
    }

    void pushCanvasStateToBridge() {
        if (!act.computers.hasHost()) return; // needs a connected computer
        if (act.bridge == null || act.canvas == null) return;
        try {
            org.json.JSONObject state = slimForAgent(act.canvas.exportCanvasState());
            float[] vc = act.canvas.getViewCenterWorld();
            org.json.JSONArray viewCenter = new org.json.JSONArray();
            viewCenter.put(vc[0]);
            viewCenter.put(vc[1]);
            state.put("viewCenter", viewCenter);
            if (act.canvas.hasDocument()) {
                float[] ps = act.canvas.documentPageSize();
                state.put("pageWidth", ps[0]);
                state.put("pageHeight", ps[1]);
                state.put("pageGap", act.canvas.documentPageGap());
            }
            if (act.scriptEditorPath != null && !act.scriptEditorPath.isEmpty()) {
                state.put("editorPath", act.scriptEditorPath);
            }
            act.bridge.putCanvasState(state, null);
        } catch (Exception ignored) {
        }
    }

    /**
     * What the agent's prompt is made from (see the host's formatCanvasState): the document, its
     * text boxes and where images are. The ink and the images' pixels stay here; the host threw
     * them away on arrival, after every document open had sent all of it (10 MB for a long one).
     */
    static org.json.JSONObject slimForAgent(org.json.JSONObject state) throws Exception {
        org.json.JSONObject out = new org.json.JSONObject();
        for (java.util.Iterator<String> it = state.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!k.equals("strokes") && !k.equals("images")) out.put(k, state.get(k));
        }
        org.json.JSONArray strokes = state.optJSONArray("strokes");
        out.put("strokeCount", strokes != null ? strokes.length() : 0);
        org.json.JSONArray images = state.optJSONArray("images");
        org.json.JSONArray slimImages = new org.json.JSONArray();
        for (int i = 0; images != null && i < images.length(); i++) {
            org.json.JSONObject img = images.optJSONObject(i);
            if (img == null) continue;
            org.json.JSONObject c = new org.json.JSONObject();
            for (java.util.Iterator<String> it = img.keys(); it.hasNext(); ) {
                String k = it.next();
                if (!k.equals("png")) c.put(k, img.get(k));
            }
            slimImages.put(c);
        }
        out.put("images", slimImages);
        return out;
    }

    /**
     * The explorer moved/renamed ({@code to} set) or deleted ({@code to} null) a file or
     * folder. Carry saved ink, recents and the open document over to the new path.
     */
    void onWorkspacePathChanged(String from, String to) {
        if (from == null) return;
        String f = FavoritesStore.normalizePath(from);
        String t = to != null ? FavoritesStore.normalizePath(to) : null;
        try {
            act.documents.stashCurrentDocumentState();
            for (String k : act.docStore.paths()) {
                String nk = FavoritesStore.normalizePath(k);
                if (!nk.equals(f) && !nk.startsWith(f + "/")) continue;
                if (t != null) act.docStore.move(k, t + nk.substring(f.length()));
                else act.docStore.discard(k);
            }
        } catch (Exception ignored) {
        }
        for (int i = act.recentDocs.size() - 1; i >= 0; i--) {
            String nk = FavoritesStore.normalizePath(act.recentDocs.get(i));
            if (!nk.equals(f) && !nk.startsWith(f + "/")) continue;
            if (t != null) act.recentDocs.set(i, t + nk.substring(f.length()));
            else act.recentDocs.remove(i);
        }
        act.overflowMenu.syncQuickSwitchButton();
        String open = act.canvas != null ? act.canvas.getDocumentPath() : null;
        if (open != null && t != null) {
            String no = FavoritesStore.normalizePath(open);
            if (no.equals(f) || no.startsWith(f + "/")) {
                String moved = t + no.substring(f.length());
                // Reopen from the new place; ink rides along via docStore.
                act.canvas.closeDocument();
                act.documents.openPdfDocument(moved);
            }
        }
        act.persistence.scheduleSave();
    }
}
