package me.hapke.inkside;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs extensions' scripts. Each extension gets a WebView of its own that is never shown and
 * can load nothing from the network: its {@code main.js} sees only the small {@code inkside}
 * object ({@code action}, {@code http}, {@code calendar}, {@code reminders}, {@code files}, {@code sound},
 * {@code log}).
 * Everything it asks for goes through {@link Box#call}: requests only reach the hosts the
 * extension's manifest names, and the device only what its {@code permissions} name.
 */
final class ExtensionRuntime {
    private static final String TAG = "InksideExt";
    private static final long RUN_TIMEOUT_MS = 40_000L;
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    /**
     * Largest file {@code files.pdf}, {@code files.write} and {@code http} with {@code base64}
     * move (they travel as base64 through the WebView).
     */
    private static final int MAX_FILE_BYTES = 25 * 1024 * 1024;
    private static final long FILE_TIMEOUT_MS = 30_000L;

    interface Callback {
        /**
         * {@code message}: what happened, for the user (or why it failed); {@code data}: anything
         * more. A failure has no data, except {@code {"signin": true}} when the extension's
         * sign-in ran out.
         */
        void done(boolean ok, String message, JSONObject data);
    }

    /** What the script gets before its own code: the {@code inkside} object and the two entry points. */
    private static final String BOOT =
            "(function(){var actions={},calls={},seq=0;"
            + "function call(kind,payload){return new Promise(function(res,rej){var id=String(++seq);calls[id]={res:res,rej:rej};"
            + "__host.call(id,kind,JSON.stringify(payload===undefined?null:payload));});}"
            + "window.inkside={"
            + "action:function(name,fn){actions[name]=fn;},"
            + "http:function(req){return call('http',req||{});},"
            + "calendar:{list:function(){return call('calendar.list');},add:function(ev){return call('calendar.add',ev||{});}},"
            + "reminders:{add:function(r){return call('reminders.add',r||{});},list:function(){return call('reminders.list');},"
            + "done:function(id){return call('reminders.done',{id:id});},remove:function(id){return call('reminders.remove',{id:id});}},"
            + "alarms:{set:function(a){return call('alarms.set',a||{});},list:function(){return call('alarms.list');},"
            + "cancel:function(id){return call('alarms.cancel',{id:id});}},"
            + "files:{list:function(p){return call('files.list',{path:p||''});},pdf:function(p){return call('files.pdf',{path:p||''});},"
            + "read:function(p){return call('files.read',{path:p||''});},"
            + "write:function(p,b64,o){return call('files.write',{path:p||'',base64:b64||'',unique:!!(o&&o.unique)});},"
            + "where:function(){return call('files.where');}},"
            + "app:{call:function(a,m,x){return call('app.call',{authority:a,method:m,arg:x===undefined?null:x});}},"
            + "ink:{append:function(o){return call('ink.append',o||{});}},"
            + "takeover:{show:function(o){return call('takeover.show',o||{});},list:function(){return call('takeover.list');}},"
            + "sound:{play:function(o){return call('sound.play',o||{});},stop:function(){return call('sound.stop');},"
            + "status:function(){return call('sound.status');}},"
            + "media:{browse:function(o){return call('media.browse',o||{});},play:function(o){return call('media.play',o||{});}},"
            + "speak:function(o){return call('speak',o||{});},"
            + "store:{get:function(k){return call('store.get',{key:k});},"
            + "set:function(k,v){return call('store.set',{key:k,value:v===undefined?null:v});}},"
            + "log:function(){__host.log(Array.prototype.join.call(arguments,' '));}};"
            + "window.__callDone=function(id,ok,payload){var c=calls[id];delete calls[id];if(!c)return;"
            + "if(ok)c.res(payload);else c.rej(new Error(payload));};"
            + "window.__run=function(callId,name,args,settings){var fn=actions[name];"
            + "if(!fn){__host.done(callId,false,'this extension has no action '+name);return;}"
            + "Promise.resolve().then(function(){return fn(args||{},{settings:settings||{}});})"
            + ".then(function(r){if(typeof r==='string')r={message:r};__host.done(callId,true,JSON.stringify(r||{}));},"
            + "function(e){var m=String(e&&e.message||e);if(e&&e.signin)__host.signinNeeded(callId,m);else __host.done(callId,false,m);});};"
            + "window.onerror=function(m){__host.log('error: '+m);};})();";

    private final Context ctx;
    private final ExtensionStore store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newCachedThreadPool();
    private final Map<String, Box> boxes = new HashMap<>();
    private final Map<String, Callback> waiting = new HashMap<>();
    private int callSeq;
    /**
     * The workspace folder opened here for {@code files.*} while the app's window is not
     * there (an action asked for by the chat after Inkside was closed); see {@link #ownWorkspace}.
     */
    private LocalWorkspace own;
    /** The document whose printout the pen double-tapped, while that tap's action runs ({@link NeoPenMagic}); else null. */
    static volatile String onPaper;

    ExtensionRuntime(Context ctx, ExtensionStore store) {
        this.ctx = ctx;
        this.store = store;
    }

    /** Runs {@code action} of extension {@code id}; the callback comes on the main thread, once. */
    void run(String id, String action, JSONObject args, Callback cb) {
        run(id, action, args, cb, false);
    }

    /** {@code setup}: runs even while settings are missing (the extension's sign-in, which fills them in). */
    void run(String id, String action, JSONObject args, Callback cb, boolean setup) {
        ExtensionStore.Ext ext = store.get(id);
        if (ext == null) {
            ExtensionStore.Ext off = store.find(id);
            cb.done(false, off != null ? off.name + " is turned off: turn it on in Settings → Extensions"
                    : "Extension " + id + " is not installed", null);
            return;
        }
        String missing = setup ? null : store.missingSetting(ext);
        if (missing != null) {
            cb.done(false, ext.name + " is not set up yet: enter \"" + missing + "\" in Settings → Extensions", null);
            return;
        }
        final Box box;
        try {
            box = boxFor(ext);
        } catch (Exception e) {
            cb.done(false, ext.name + " could not be started: " + e.getMessage(), null);
            return;
        }
        final String callId = "r" + (++callSeq);
        waiting.put(callId, cb);
        main.postDelayed(() -> finish(callId, false, ext.name + " did not answer in time", null), RUN_TIMEOUT_MS);
        final String js = "__run(" + JSONObject.quote(callId) + "," + JSONObject.quote(action) + ","
                + (args != null ? args.toString() : "{}") + "," + store.settings(id).toString() + ")";
        box.whenReady(() -> box.web.evaluateJavascript(js, null));
    }

    private void finish(String callId, boolean ok, String message, JSONObject data) {
        Callback cb = waiting.remove(callId);
        if (cb != null) cb.done(ok, message, data);
    }

    /** The extension changed on disk (reinstalled, removed): its script is loaded afresh next time. */
    void forget(String id) {
        Box b = boxes.remove(id);
        if (b != null) b.destroy();
    }

    /**
     * The workspace for {@code files.read/write/list} without the app: the same folder on
     * disk the app shows (the tablet's documents are its own), so a to-do added while Inkside
     * is closed is in the list when it opens. The app's sync takes the change to the
     * computer on its next pass.
     */
    private synchronized LocalWorkspace ownWorkspace() {
        if (own == null) own = new LocalWorkspace(Profiles.localWorkspaceRoot(ctx), new LocalPdf(ctx), false);
        return own;
    }

    void destroy() {
        synchronized (this) {
            if (own != null) own.shutdown();
            own = null;
        }
        for (Box b : boxes.values()) b.destroy();
        boxes.clear();
        waiting.clear();
        net.shutdownNow();
    }

    private Box boxFor(ExtensionStore.Ext ext) throws Exception {
        Box b = boxes.get(ext.id);
        long stamp = ext.script().lastModified();
        if (b != null && b.stamp == stamp) return b;
        if (b != null) b.destroy();
        b = new Box(ext, stamp, ExtensionStore.read(ext.script()));
        boxes.put(ext.id, b);
        return b;
    }

    /** One extension's script, loaded. */
    private final class Box {
        final ExtensionStore.Ext ext;
        final long stamp;
        final WebView web;
        private boolean ready;
        private List<Runnable> queued = new ArrayList<>();

        @SuppressLint("SetJavaScriptEnabled")
        Box(ExtensionStore.Ext ext, long stamp, String script) {
            this.ext = ext;
            this.stamp = stamp;
            web = new WebView(ctx);
            WebSettings ws = web.getSettings();
            ws.setJavaScriptEnabled(true);
            // Nothing loads by itself: the only way out is http() below.
            ws.setBlockNetworkLoads(true);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            web.addJavascriptInterface(this, "__host");
            web.setWebViewClient(new WebViewClient() {
                @Override
                public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                    boxes.remove(Box.this.ext.id);
                    return WebRendererGone.handle(view, detail);
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    ready = true;
                    List<Runnable> run = queued;
                    queued = new ArrayList<>();
                    for (Runnable r : run) r.run();
                }
            });
            String html = "<!doctype html><meta charset=\"utf-8\"><script>" + BOOT + "</script><script>\n"
                    + script.replace("</script", "<\\/script") + "\n</script>";
            web.loadDataWithBaseURL("https://" + ext.id.replace('_', '-') + ".extension.invalid/", html,
                    "text/html", "utf-8", null);
        }

        void whenReady(Runnable r) {
            if (ready) r.run();
            else queued.add(r);
        }

        void destroy() {
            try {
                web.removeJavascriptInterface("__host");
                web.destroy();
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void log(String message) {
            Log.i(TAG, ext.id + ": " + message);
        }

        /**
         * The action failed because its sign-in ran out (the script threw an error with
         * {@code signin: true}): the failure carries {@code {"signin": true}} as its data, so
         * {@link Extensions} can renew the sign-in and run it again.
         */
        @JavascriptInterface
        public void signinNeeded(String callId, String message) {
            main.post(() -> {
                JSONObject d = new JSONObject();
                try {
                    d.put("signin", true);
                } catch (Exception ignored) {
                }
                finish(callId, false, message, d);
            });
        }

        @JavascriptInterface
        public void done(String callId, boolean ok, String payload) {
            main.post(() -> {
                if (!ok) {
                    finish(callId, false, payload, null);
                    return;
                }
                JSONObject o;
                try {
                    o = new JSONObject(payload);
                } catch (Exception e) {
                    o = new JSONObject();
                }
                finish(callId, true, o.optString("message", ""), o.optJSONObject("data"));
            });
        }

        /**
         * Something the script asks of the app; the answer comes back through __callDone.
         * "http": {url, method?, headers?, body? | multipart?, cookies?, base64?} → {status, type,
         * disposition, location, body | base64}, only to
         * the manifest's hosts. "files.*": the open workspace (permission "files"). The rest is the device, each behind a permission the manifest must name.
         */
        @JavascriptInterface
        public void call(String id, String kind, String payloadJson) {
            net.execute(() -> {
                String reply;
                boolean ok = true;
                try {
                    Object payload = new org.json.JSONTokener(payloadJson == null ? "null" : payloadJson).nextValue();
                    Object r = answer(kind, payload instanceof JSONObject ? (JSONObject) payload : new JSONObject());
                    reply = r == null ? "null" : r.toString();
                } catch (SecurityException e) {
                    ok = false;
                    reply = JSONObject.quote("Inkside is not allowed to do that on this device (see the system's app permissions)");
                } catch (Exception e) {
                    ok = false;
                    reply = JSONObject.quote(e.getMessage() != null ? e.getMessage() : String.valueOf(e));
                }
                final String js = "__callDone(" + JSONObject.quote(id) + "," + ok + "," + reply + ")";
                main.post(() -> {
                    if (boxes.get(ext.id) == Box.this) web.evaluateJavascript(js, null);
                });
            });
        }

        private Object answer(String kind, JSONObject p) throws Exception {
            if ("http".equals(kind)) return request(p);
            // The extension's own values: no permission, nothing of the device.
            if ("store.get".equals(kind)) return ExtensionValues.get(ctx, ext.id, p.optString("key", ""));
            if ("store.set".equals(kind)) return ExtensionValues.set(ctx, ext.id, p.optString("key", ""), p.opt("value"));
            String area = kind.contains(".") ? kind.substring(0, kind.indexOf('.')) : kind;
            boolean allowed = "app".equals(area) ? !ext.apps.isEmpty() : ext.permissions.contains(area);
            if (!allowed) {
                throw new Exception("this extension's manifest does not ask for \"" + area + "\" (permissions, apps)");
            }
            switch (kind) {
                case "speak":
                    return ExtensionSpeak.speak(ctx, p);
                case "calendar.list":
                    return ExtensionCalendar.list(ctx);
                case "calendar.add":
                    return ExtensionCalendar.add(ctx, p);
                case "reminders.add":
                    return Reminders.add(ctx, ext.id, p);
                case "reminders.list":
                    return Reminders.list(ctx, ext.id);
                case "reminders.done":
                    return Reminders.done(ctx, ext.id, p.optLong("id", -1));
                case "reminders.remove":
                    return Reminders.remove(ctx, ext.id, p.optLong("id", -1));
                case "alarms.set":
                    return ExtensionAlarms.set(ctx, ext, p);
                case "alarms.list":
                    return ExtensionAlarms.list(ctx, ext.id);
                case "alarms.cancel":
                    return ExtensionAlarms.cancel(ctx, ext.id, p.optLong("id", -1));
                case "files.list":
                    return listFiles(workspacePath(p.optString("path", ""), true));
                case "files.pdf":
                    return pdf(workspacePath(p.optString("path", ""), false));
                case "files.read":
                    return read(workspacePath(p.optString("path", ""), false));
                case "files.write":
                    return write(workspacePath(p.optString("path", ""), false), p.optString("base64", ""), p.optBoolean("unique", false));
                case "files.where":
                    return where();
                case "app.call":
                    return appCall(p);
                case "takeover.show":
                    return Takeover.show(ctx, ext, p);
                case "takeover.list":
                    return Takeover.list(ctx, ext.id);
                case "sound.play":
                    return ExtensionSound.play(ctx, ext, p, store.settings(ext.id));
                case "sound.stop":
                    return ExtensionSound.stop(ctx, ext.id);
                case "sound.status":
                    return ExtensionSound.status(ext.id);
                case "media.browse":
                    return ExtensionMedia.browse(ctx, ext, p);
                case "media.play":
                    return ExtensionMedia.play(ctx, ext, p);
                case "ink.append":
                    return inkAppend(workspacePath(p.optString("document", ""), false), p);
                default:
                    throw new Exception("the app has no " + kind);
            }
        }

        /**
         * A multipart/form-data body: each part {name, value} (text) or {name, filename,
         * type?, base64} (a file), e.g. a PDF from {@code files.pdf}.
         */
        private byte[] multipart(JSONArray parts, String boundary) throws Exception {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) continue;
                String name = part.optString("name", "").replaceAll("[\\r\\n\"]", "_");
                StringBuilder head = new StringBuilder("--").append(boundary).append("\r\n")
                        .append("Content-Disposition: form-data; name=\"").append(name).append('"');
                byte[] content;
                if (part.has("base64")) {
                    String file = part.optString("filename", "file").replaceAll("[\\r\\n\"]", "_");
                    head.append("; filename=\"").append(file).append("\"\r\n")
                            .append("Content-Type: ").append(part.optString("type", "application/octet-stream").replaceAll("[\\r\\n]", ""));
                    content = android.util.Base64.decode(part.optString("base64", ""), android.util.Base64.DEFAULT);
                } else {
                    content = part.optString("value", "").getBytes(StandardCharsets.UTF_8);
                }
                head.append("\r\n\r\n");
                out.write(head.toString().getBytes(StandardCharsets.UTF_8));
                out.write(content);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        }

        /**
         * A path in the open workspace (as the explorer shows it, "lang/Abgabe_Wo-07"), checked:
         * no hidden names (chats, the app's own state), no way out. {@code dir}: may be the root.
         */
        private String workspacePath(String raw, boolean dir) throws Exception {
            String path = raw.trim().replace('\\', '/');
            while (path.startsWith("/") || path.startsWith("./")) path = path.substring(path.startsWith("/") ? 1 : 2);
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            if (path.isEmpty() || ".".equals(path)) {
                if (dir) return ".";
                throw new Exception("which file?");
            }
            for (String seg : path.split("/")) {
                if (seg.isEmpty() || seg.startsWith(".")) throw new Exception("not a path an extension may read: " + raw);
            }
            return path;
        }

        /** {path, items: [{name, path, type: "dir" | "file", size}]}: a folder of the workspace. */
        private JSONObject listFiles(String path) throws Exception {
            final Workspace ws = workspace();
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final Object[] got = new Object[2];
            main.post(() -> {
                ws.listFiles(path, new BridgeClient.Callback<BridgeClient.DirListing>() {
                    @Override
                    public void onSuccess(BridgeClient.DirListing value) {
                        got[0] = value;
                        latch.countDown();
                    }

                    @Override
                    public void onError(String message) {
                        got[1] = message;
                        latch.countDown();
                    }
                });
            });
            if (!latch.await(FILE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw new Exception("the workspace did not answer in time");
            if (got[0] == null) throw new Exception(got[1] != null ? String.valueOf(got[1]) : path + " not found");
            BridgeClient.DirListing listing = (BridgeClient.DirListing) got[0];
            JSONArray items = new JSONArray();
            for (BridgeClient.FileEntry e : listing.items) {
                if (e.name == null || e.name.startsWith(".")) continue;
                JSONObject o = new JSONObject();
                o.put("name", e.name);
                o.put("path", e.path);
                o.put("type", e.type);
                o.put("size", e.size);
                items.put(o);
            }
            JSONObject r = new JSONObject();
            r.put("path", path);
            r.put("items", items);
            return r;
        }

        /**
         * {name, size, inked, base64}: a PDF of the workspace with the handwriting on it drawn
         * onto its pages (as Download with "Include handwriting" does), as it is when it has none.
         */
        private JSONObject pdf(String path) throws Exception {
            if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) throw new Exception("only PDFs: " + path);
            final MainActivity act = openApp();
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final Object[] got = new Object[3];
            final Downloads.InkedPdf taken = (pdf, inked, error) -> {
                got[0] = pdf;
                got[1] = inked;
                got[2] = error;
                latch.countDown();
            };
            if (act != null) main.post(() -> act.downloads.pdfWithInk(path, taken));
            else Downloads.pdfWithSavedInk(ctx, ownWorkspace(), path, taken);
            if (!latch.await(FILE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw new Exception("drawing the handwriting of " + path + " took too long");
            byte[] bytes = (byte[]) got[0];
            if (bytes == null) throw new Exception(got[2] != null ? String.valueOf(got[2]) : path + " could not be read");
            if (bytes.length > MAX_FILE_BYTES) throw new Exception(path + " is over " + (MAX_FILE_BYTES >> 20) + " MB");
            JSONObject r = new JSONObject();
            r.put("name", path.substring(path.lastIndexOf('/') + 1));
            r.put("path", path);
            r.put("size", bytes.length);
            r.put("inked", Boolean.TRUE.equals(got[1]));
            r.put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
            return r;
        }

        /**
         * {name, path, size, exists, text, base64}: a file of the workspace as it is (a Markdown
         * list, say): {@code text} its bytes as UTF-8. A file that is not there (its folder may
         * be missing too) gives {@code exists: false} and empty text, so it can be written next.
         */
        private JSONObject read(String path) throws Exception {
            final Workspace ws = workspace();
            String name = path.substring(path.lastIndexOf('/') + 1);
            boolean there = false;
            String folder = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : ".";
            try {
                JSONArray items = listFiles(folder).optJSONArray("items");
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject e = items.optJSONObject(i);
                    if (e != null && name.equals(e.optString("name")) && !"dir".equals(e.optString("type"))) there = true;
                }
            } catch (Exception e) {
                there = false;
            }
            byte[] bytes = there ? ws.readFileBytesSync(path) : new byte[0];
            if (bytes.length > MAX_FILE_BYTES) throw new Exception(path + " is over " + (MAX_FILE_BYTES >> 20) + " MB");
            JSONObject r = new JSONObject();
            r.put("name", name);
            r.put("path", path);
            r.put("size", bytes.length);
            r.put("exists", there);
            r.put("text", new String(bytes, StandardCharsets.UTF_8));
            r.put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
            return r;
        }

        /**
         * {path, size}: writes a file into the workspace (a download, say), its folders made as
         * needed. {@code unique}: next to a file of that name as "name (2).pdf" instead of over it.
         */
        private JSONObject write(String path, String base64, boolean unique) throws Exception {
            final Workspace ws = workspace();
            byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            if (bytes.length > MAX_FILE_BYTES) throw new Exception(path + " is over " + (MAX_FILE_BYTES >> 20) + " MB");
            String written = path;
            if (unique) written = ws.uploadFileSync(path, bytes);
            else ws.writeFileBytesSync(path, bytes);
            if (written == null || written.isEmpty()) written = path;
            final MainActivity act = openApp();
            if (ws == own) {
                // Written beside the app: an app that is there (behind) hears of it, and syncs it.
                LocalWorkspace.changedOutside(own.root());
            }
            if (act != null) main.post(() -> {
                if (!act.isDead() && act.folderExplorer != null) act.folderExplorer.onShown();
            });
            JSONObject r = new JSONObject();
            r.put("path", written);
            r.put("size", bytes.length);
            return r;
        }

        /**
         * {document, project}: the file open in the app and the project (course folder) it is
         * in, as the explorer shows them; null when there is none.
         */
        private JSONObject where() throws Exception {
            String paper = onPaper;
            if (paper != null) {
                // Asked for with the pen on a printout: the document is the one printed there.
                JSONObject r = new JSONObject();
                int slash = paper.indexOf('/');
                r.put("document", paper);
                r.put("project", slash > 0 ? paper.substring(0, slash) : JSONObject.NULL);
                return r;
            }
            final MainActivity act = openApp();
            if (act == null) {
                // Inkside is closed: nothing is open in it.
                JSONObject r = new JSONObject();
                r.put("document", JSONObject.NULL);
                r.put("project", JSONObject.NULL);
                r.put("appClosed", true);
                return r;
            }
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final String[] got = new String[2];
            main.post(() -> {
                got[0] = act.openFile;
                got[1] = act.activeProjectPath != null && !act.activeProjectPath.isEmpty() ? act.activeProjectPath : act.lastProjectPath;
                latch.countDown();
            });
            if (!latch.await(FILE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw new Exception("the app did not answer in time");
            JSONObject r = new JSONObject();
            r.put("document", got[0] != null && !got[0].isEmpty() ? relative(got[0]) : JSONObject.NULL);
            r.put("project", got[1] != null && !got[1].isEmpty() ? relative(got[1]) : JSONObject.NULL);
            return r;
        }

        /**
         * {@code inkside.app.call(authority, method, arg)}: asks a companion app's content provider
         * ({@code ContentResolver.call}) and gives back the JSON it answers in {@code "json"}. Only
         * the authorities the manifest lists under {@code apps}; the provider decides who may ask.
         */
        private Object appCall(JSONObject p) throws Exception {
            String authority = p.optString("authority", "");
            if (!ext.apps.contains(authority)) throw new Exception(authority + " is not among this extension's apps (manifest.json)");
            String arg = p.isNull("arg") || !p.has("arg") ? null : p.optString("arg", null);
            android.os.Bundle r;
            try {
                r = ctx.getContentResolver().call(authority, p.optString("method", ""), arg, null);
            } catch (IllegalArgumentException e) {
                throw new Exception("the app behind " + authority + " is not installed on this device");
            }
            String json = r == null ? null : r.getString("json");
            if (json == null || json.isEmpty()) return new JSONObject();
            return new org.json.JSONTokener(json).nextValue();
        }

        /**
         * {@code inkside.ink.append({document, strokes, scale?, newPage?})}: handwriting under what the
         * workspace document already has, or on a page of its own after it (permission "ink"), see {@link InkAppend}.
         */
        private Object inkAppend(String document, JSONObject p) throws Exception {
            final MainActivity act = openApp();
            final JSONArray mm = p.optJSONArray("strokes");
            if (mm == null || mm.length() == 0) throw new Exception("no strokes to write");
            final float scale = (float) p.optDouble("scale", 1.0);
            final boolean newPage = p.optBoolean("newPage", false);
            // No window: it goes onto the page when the app is next opened.
            if (act == null) return InkWaiting.add(ctx, document, mm, scale, newPage);
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final Object[] got = new Object[2];
            main.post(() -> {
                try {
                    got[0] = InkAppend.appendToDocument(act, document, mm, scale, newPage);
                } catch (Exception e) {
                    got[1] = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                }
                latch.countDown();
            });
            if (!latch.await(FILE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw new Exception("the app did not answer in time");
            if (got[1] != null) throw new Exception((String) got[1]);
            return got[0];
        }

        private String relative(String path) {
            String p = path.replace('\\', '/');
            while (p.startsWith("/") || p.startsWith("./")) p = p.substring(p.startsWith("/") ? 1 : 2);
            return p;
        }

        /** The app's window: this runtime's own, or the open app's when this one runs beside it; null when there is none. */
        private MainActivity openApp() {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).isDead() ? null : (MainActivity) ctx;
            Extensions e = ExtensionCalls.live();
            return e != null ? e.app() : null;
        }

        /** The open app's workspace, or (Inkside closed) the same folder opened here. */
        private Workspace workspace() throws Exception {
            MainActivity act = openApp();
            if (act != null && act.workspace != null) return act.workspace;
            return ownWorkspace();
        }

        private JSONObject request(JSONObject req) throws Exception {
            URL url = new URL(req.optString("url", ""));
            String scheme = url.getProtocol();
            if (!"https".equals(scheme) && !"http".equals(scheme)) throw new Exception("only http(s) requests");
            if (!ext.allowsHost(url.getHost(), store.settings(ext.id))) {
                throw new Exception(url.getHost() + " is not among this extension's hosts (manifest.json)");
            }
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            try {
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                // A redirect could lead off the allowed hosts.
                c.setInstanceFollowRedirects(false);
                String method = req.optString("method", "GET").toUpperCase(java.util.Locale.ROOT);
                c.setRequestMethod(method);
                JSONObject headers = req.optJSONObject("headers");
                if (headers != null) {
                    for (Iterator<String> it = headers.keys(); it.hasNext(); ) {
                        String k = it.next();
                        c.setRequestProperty(k, headers.optString(k, ""));
                    }
                }
                // cookies: true sends what Inkside's browser keeps for this URL (from the
                // extension's sign-in page), so a page behind the service's login can be read.
                // Like every request, only to the manifest's hosts.
                if (req.optBoolean("cookies", false) && c.getRequestProperty("Cookie") == null) {
                    String cookie = android.webkit.CookieManager.getInstance().getCookie(url.toString());
                    if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
                }
                JSONArray parts = req.optJSONArray("multipart");
                if (parts != null) {
                    String boundary = "----inkside" + Long.toHexString(System.nanoTime()) + Long.toHexString(Double.doubleToLongBits(Math.random()));
                    byte[] bytes = multipart(parts, boundary);
                    c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                    c.setFixedLengthStreamingMode(bytes.length);
                    c.setDoOutput(true);
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(bytes);
                    }
                } else if (req.has("body") && !req.isNull("body")) {
                    Object body = req.get("body");
                    byte[] bytes = (body instanceof String ? (String) body : body.toString()).getBytes(StandardCharsets.UTF_8);
                    if (body instanceof JSONObject && c.getRequestProperty("Content-Type") == null) {
                        c.setRequestProperty("Content-Type", "application/json");
                    }
                    c.setDoOutput(true);
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(bytes);
                    }
                }
                int status = c.getResponseCode();
                // base64: true gives the body as it came (a PDF, say), for files.write.
                boolean binary = req.optBoolean("base64", false);
                int max = binary ? MAX_FILE_BYTES : MAX_BODY_BYTES;
                InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                boolean cut = false;
                if (in != null) {
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) > 0; ) {
                        if (out.size() >= max) { cut = true; break; }
                        out.write(buf, 0, n);
                    }
                    in.close();
                }
                JSONObject r = new JSONObject();
                r.put("status", status);
                r.put("type", c.getContentType() != null ? c.getContentType() : "");
                String disposition = c.getHeaderField("Content-Disposition");
                if (disposition != null) r.put("disposition", disposition);
                String location = c.getHeaderField("Location");
                if (location != null) r.put("location", location);
                if (binary) {
                    if (cut) throw new Exception(url.getPath() + " is over " + (MAX_FILE_BYTES >> 20) + " MB");
                    r.put("size", out.size());
                    r.put("base64", android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP));
                } else {
                    r.put("body", new String(out.toByteArray(), StandardCharsets.UTF_8));
                }
                return r;
            } finally {
                c.disconnect();
            }
        }
    }
}
