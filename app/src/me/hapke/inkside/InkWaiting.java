package me.hapke.inkside;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Handwriting an extension wrote ({@code inkside.ink.append}) while the app had no window: only
 * the window keeps documents' ink, so it waits here ({@code files/ink_waiting.json}) and goes into
 * its document when the app is next opened, as a NeoPen's writing does.
 */
final class InkWaiting {
    private static final String TAG = "InksideExt";
    private static final int MAX = 100;

    private InkWaiting() {}

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "ink_waiting.json");
    }

    private static JSONArray load(Context ctx) {
        try {
            return new JSONArray(ExtensionStore.read(file(ctx)));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void save(Context ctx, JSONArray all) throws Exception {
        File f = file(ctx), tmp = new File(f.getPath() + ".tmp");
        if (all.length() == 0) {
            f.delete();
            return;
        }
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(all.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new Exception("the handwriting could not be kept");
    }

    /** → {@code {document, strokes, waiting: true}}. Throws when the document cannot take it. */
    static synchronized JSONObject add(Context ctx, String document, JSONArray mm, float scale, boolean newPage) throws Exception {
        if (!document.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            throw new Exception("handwriting goes into a PDF document of the workspace, not " + document);
        }
        if (!new File(Profiles.localWorkspaceRoot(ctx), document).isFile()) {
            throw new Exception(document + " is not in this device's workspace");
        }
        JSONArray all = load(ctx);
        if (all.length() >= MAX) throw new Exception("too much handwriting waits already: open Inkside once");
        all.put(new JSONObject().put("document", document).put("strokes", mm).put("scale", scale).put("newPage", newPage));
        save(ctx, all);
        return new JSONObject().put("document", document).put("strokes", mm.length()).put("waiting", true);
    }

    /** The app is in front: what waits goes into its documents. False when some of it has to wait on. Main thread. */
    static synchronized boolean place(MainActivity act) {
        if (!file(act).isFile()) return true;
        JSONArray all = load(act), left = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            String doc = o.optString("document");
            if (!new File(Profiles.localWorkspaceRoot(act), doc).isFile()) continue; // the document is gone
            try {
                InkAppend.appendToDocument(act, doc, o.getJSONArray("strokes"), (float) o.optDouble("scale", 1), o.optBoolean("newPage", false));
            } catch (Exception e) {
                Log.i(TAG, "handwriting for " + doc + " waits on: " + e.getMessage());
                left.put(o);
            }
        }
        try {
            save(act, left);
        } catch (Exception e) {
            Log.w(TAG, "ink_waiting: " + e);
        }
        return left.length() == 0;
    }
}
