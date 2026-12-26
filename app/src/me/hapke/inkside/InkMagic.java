package me.hapke.inkside;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The selection's magic button (and shaking the selection): the circled handwriting goes to
 * the computer as a picture, which works out what is meant by it and answers with an action.
 * {@code calc}: the writing is read as maths, run as Julia, and its value lands on the canvas
 * as text just right of it. {@code ext}: it asks for something an installed extension does
 * ({@link Extensions}), which is then run here. More kinds get a case in
 * {@link #act(JSONObject, RectF)}; the host names them in magic.mjs.
 */
final class InkMagic {
    /** Red: a host from before the magic button takes red ink as "show this value". */
    private static final int PICTURE_INK = 0xFFDC2626;

    private final MainActivity act;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean busy;
    private KeepRunning.Hold hold;
    private android.content.Context app;

    InkMagic(MainActivity act) {
        this.act = act;
    }

    /** Whether there is something here the magic could work on right now. */
    boolean available() {
        return act.aiEnabled && act.computers.hasHost() && act.canvas != null && act.canvas.selectionHasInk();
    }

    void run() {
        if (busy || act.canvas == null || act.bridge == null) return;
        if (!act.computers.requireHost("Magic")) return;
        final RectF bounds = new RectF();
        final List<CodeCanvasView.InkCopy> ink = act.canvas.selectedInk(bounds);
        if (ink.isEmpty() || bounds.isEmpty()) {
            act.snackbar("Circle some handwriting first", false);
            return;
        }
        busy = true;
        // The screen may go off (or the app be left) before the answer is here.
        app = act.getApplicationContext();
        hold = KeepRunning.hold(app);
        act.canvas.startMagicFx(bounds);
        worker.execute(() -> {
            String image = render(ink, bounds);
            main.post(() -> withPage(bounds, page -> send(image, page, bounds)));
        });
    }

    /** Longest edge of the page picture: table rows and small handwriting stay legible. */
    private static final int PAGE_LONG_EDGE = 1800;

    /**
     * The whole page the circled ink is on, as base64 JPEG, when an extension reads the page
     * ({@link Extensions#wantsPage()}) and the user lets the computer see pages; else null.
     */
    private void withPage(RectF bounds, java.util.function.Consumer<String> then) {
        int index = act.agentSeesPages && act.extensions.wantsPage() && act.canvas != null
                ? act.canvas.pageIndexAtY(bounds.centerY()) : -1;
        if (index < 0) {
            then.accept(null);
            return;
        }
        act.canvas.renderPage(index, PAGE_LONG_EDGE, PAGE_LONG_EDGE, true, bmp -> {
            if (bmp == null) {
                then.accept(null);
                return;
            }
            worker.execute(() -> {
                String data = null;
                try {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
                    data = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                } catch (Throwable ignored) {
                } finally {
                    bmp.recycle();
                }
                final String page = data;
                main.post(() -> then.accept(page));
            });
        });
    }

    private void done(boolean found) {
        busy = false;
        if (hold != null) hold.release();
        hold = null;
        if (!act.isDead() && act.canvas != null) act.canvas.endMagicFx(found);
    }

    private void send(String image, String page, RectF bounds) {
        JSONObject body = new JSONObject();
        try {
            JSONObject block = new JSONObject();
            block.put("id", "magic");
            block.put("image", image);
            if (page != null) block.put("page", page);
            body.put("blocks", new JSONArray().put(block));
            // The host decides what is meant; one from before this only knows maths.
            body.put("mode", "auto");
            body.put("extensions", act.extensions.offer());
            act.extensions.refreshContexts();
        } catch (Exception e) {
            done(false);
            return;
        }
        act.bridge.evaluateInk(body, new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject reply) {
                JSONArray blocks = reply.optJSONArray("blocks");
                JSONObject r = blocks != null ? blocks.optJSONObject(0) : null;
                if (act.isDead() || act.canvas == null) {
                    // The window went meanwhile: an extension's action needs none.
                    if (r != null && "ext".equals(r.optString("kind", ""))) {
                        ExtensionCalls.runMagic(app, r.optString("extension", ""), r.optString("action", ""),
                                r.optJSONObject("args"), (ok, message, data) -> done(ok));
                    } else {
                        done(false);
                    }
                    return;
                }
                // An extension answers later: the sparkles stay until it has.
                if (r != null && "ext".equals(r.optString("kind", ""))) runExtension(r, bounds);
                else done(r != null && act(r, bounds));
            }

            @Override
            public void onError(String message) {
                done(false);
                if (act.isDead()) return;
                act.snackbar("Magic failed: " + (message == null ? "no reply" : message), true);
            }
        });
    }

    /** Does what the host made of the ink; false when nothing came of it. */
    private boolean act(JSONObject r, RectF bounds) {
        String kind = r.optString("kind", r.optString("code", "").isEmpty() ? "none" : "calc");
        switch (kind) {
            case "calc":
                return showValue(r, bounds);
            default: {
                String why = r.optString("note", "").trim();
                if (why.isEmpty()) why = r.optString("error", "").trim();
                act.snackbar(why.isEmpty() ? "Nothing to work out here yet" : firstLine(why), false);
                return false;
            }
        }
    }

    /**
     * The ink asked for something an extension does (say, the light): run it, say what it did.
     * An answer with {@code data.write} also lands on the page as text right of the ink.
     */
    private void runExtension(JSONObject r, RectF bounds) {
        ExtensionCalls.runMagic(app, r.optString("extension", ""), r.optString("action", ""), r.optJSONObject("args"),
                (ok, message, data) -> {
                    done(ok);
                    if (act.isDead()) return;
                    String write = ok && data != null ? data.optString("write", "").trim() : "";
                    if (!write.isEmpty() && act.canvas != null) {
                        act.canvas.addResultText(write, bounds);
                        act.persistence.scheduleSave();
                    }
                    String say = message == null || message.trim().isEmpty() ? (ok ? "Done" : "That did not work") : message;
                    act.snackbar(firstLine(say), !ok);
                });
    }

    /** A calculation: its value as text right of the ink. */
    private boolean showValue(JSONObject r, RectF bounds) {
        String error = r.optString("error", "");
        if (r.optString("code", "").isEmpty()) {
            act.snackbar(error.isEmpty() ? "Couldn't read that as maths" : firstLine(error), true);
            return false;
        }
        if (!error.isEmpty()) {
            act.snackbar(firstLine(error), true);
            return false;
        }
        String inline = r.optString("inline", "").trim();
        String value = inline.isEmpty() ? r.optString("value", "").trim() : inline;
        if (value.isEmpty()) {
            act.snackbar("No value to show", false);
            return false;
        }
        String lead = r.optString("lead", "");
        if (lead.trim().isEmpty()) lead = "= ";
        act.canvas.addResultText(lead + value, bounds);
        act.persistence.scheduleSave();
        return true;
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    /** The strokes on white, scaled to a size the reader sees well, as base64 PNG. */
    private static String render(List<CodeCanvasView.InkCopy> ink, RectF bounds) {
        float w = Math.max(1f, bounds.width()), h = Math.max(1f, bounds.height());
        float scale = Math.min(900f / Math.max(w, h), 3f);
        scale = Math.max(scale, Math.min(96f / h, 900f / Math.max(w, h)));
        int pad = 24;
        int bw = Math.max(1, Math.round(w * scale) + pad * 2);
        int bh = Math.max(1, Math.round(h * scale) + pad * 2);
        Bitmap bm = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        c.drawColor(Color.WHITE);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(PICTURE_INK);
        Path path = new Path();
        for (CodeCanvasView.InkCopy s : ink) {
            int n = s.xs.length;
            if (n == 0) continue;
            float avg = 0;
            for (float v : s.ws) avg += v;
            avg /= n;
            p.setStrokeWidth(Math.max(2.5f, Math.min(8f, avg * scale)));
            path.reset();
            float x0 = (s.xs[0] - bounds.left) * scale + pad, y0 = (s.ys[0] - bounds.top) * scale + pad;
            path.moveTo(x0, y0);
            if (n == 1) path.lineTo(x0 + 0.1f, y0);
            for (int i = 1; i < n; i++) {
                path.lineTo((s.xs[i] - bounds.left) * scale + pad, (s.ys[i] - bounds.top) * scale + pad);
            }
            c.drawPath(path, p);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bm.compress(Bitmap.CompressFormat.PNG, 100, out);
        bm.recycle();
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }
}
