package me.hapke.inkside;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Thin HTTP client for the host on a connected computer (its files, agent and tools). */
public final class BridgeClient implements Workspace {
    @Override
    public boolean isLocal() {
        return false;
    }

    public interface Callback<T> {
        void onSuccess(T value);

        void onError(String message);
    }

    /** Streaming chat callbacks (all invoked on the main thread). */
    public interface ChatStreamListener {
        void onStatus(String message);

        /** Cumulative assistant text so far. */
        void onDelta(String text);

        /**
         * A tool step in the agent timeline (Read / Shell / …).
         * {@code status} is running|completed|error; {@code message} is the display line.
         */
        default void onTool(String name, String detail, String status, String message) {}

        /**
         * {@link #onTool} with {@code say}: what voice mode says if the step takes a while
         * ({@code {en, de}}, null when there is nothing worth saying or the computer is older).
         */
        default void onTool(String name, String detail, String status, String message, JSONObject say) {
            onTool(name, detail, status, message);
        }

        void onDone(ChatResult result);

        void onError(String message);

        /**
         * The link dropped (timeout, reset, Wi-Fi hand-over) rather than the computer answering
         * with an error: the run may well go on there. Defaults to {@link #onError}.
         */
        default void onConnectionLost(String message) {
            onError(message);
        }

        /**
         * Main thread, first on a reattach: the session as the computer has it — {@code text},
         * {@code statusMessage} and {@code steps} (tool steps, {message,status}). Return true when
         * handled; false gets it as an ordinary delta and status instead.
         */
        default boolean onSnapshot(JSONObject snapshot) {
            return false;
        }
    }

    public static final class FileEntry {
        public final String name;
        public final String path;
        public final String type;
        public final long size;

        FileEntry(String name, String path, String type, long size) {
            this.name = name;
            this.path = path;
            this.type = type;
            this.size = size;
        }
    }

    public static final class DirListing {
        public final String path;
        public final String parent;
        public final List<FileEntry> items;

        DirListing(String path, String parent, List<FileEntry> items) {
            this.path = path;
            this.parent = parent;
            this.items = items;
        }
    }

    /** Library grid entry: folder | project | pdf. */
    public static final class LibraryEntry {
        public final String name;
        public final String path;
        public final String kind;

        LibraryEntry(String name, String path, String kind) {
            this.name = name;
            this.path = path;
            this.kind = kind;
        }
    }

    public static final class LibraryListing {
        public final String path;
        public final String parent;
        public final List<LibraryEntry> entries;

        LibraryListing(String path, String parent, List<LibraryEntry> entries) {
            this.path = path;
            this.parent = parent;
            this.entries = entries;
        }
    }

    public static final class FileContent {
        public final String path;
        public final String text;
        public final int lines;

        FileContent(String path, String text, int lines) {
            this.path = path;
            this.text = text;
            this.lines = lines;
        }
    }

    public static final class ChatResult {
        public final String status;
        public final String text;
        public final String error;
        /** The computer held the message back: {@link #text} is its explanation, not an answer. */
        public final boolean gated;

        ChatResult(String status, String text, String error) {
            this(status, text, error, false);
        }

        ChatResult(String status, String text, String error, boolean gated) {
            this.status = status;
            this.text = text;
            this.error = error;
            this.gated = gated;
        }
    }

    public static final class RunResult {
        public final boolean ok;
        public final String stdout;
        public final String stderr;
        public final int exitCode;

        RunResult(boolean ok, String stdout, String stderr, int exitCode) {
            this.ok = ok;
            this.stdout = stdout;
            this.stderr = stderr;
            this.exitCode = exitCode;
        }
    }

    /** Server→tablet push (canvas commands). Callbacks on the main thread. */
    public interface EventsListener {
        /** The workspace changed on disk; reload whatever is on screen. */
        default void onFilesChanged() {}

        /** Same event with the changed directories (workspace-relative, "" = root). */
        default void onFilesChanged(java.util.List<String> dirs) {
            onFilesChanged();
        }

        void onCanvasBatch(String batchId, JSONArray commands);

        void onEventsError(String message);

        /** The agent wants to see the canvas (kind "info" or "pages"); answer with postCaptureResult. */
        default void onCaptureRequest(JSONObject request) {}

        /** The agent wants an extension's action run here; answer with postExtensionResult. */
        default void onExtensionCall(JSONObject call) {}

        /** The push channel is (re)connected: whatever it carried meanwhile was missed. */
        default void onEventsConnected() {}

        /** A lent microphone's loudness or failure for a dictation here ({@link LentMic}). */
        default void onMicEvent(JSONObject event) {}
    }

    /** What is installed on this device ({@link Extensions}): {device, name, extensions}. */
    public void registerExtensions(JSONObject body) {
        io.execute(() -> {
            try {
                postJson("/extensions/register", body);
            } catch (Exception e) {
                // A computer from before extensions: nothing to tell it.
            }
        });
    }


    /** Answer an extension call: {id, ok, message, data, error}. */
    public void postExtensionResult(JSONObject body) {
        io.execute(() -> {
            try {
                postJson("/extensions/result", body);
            } catch (Exception e) {
                android.util.Log.w("BridgeClient", "extension result not delivered: " + e.getMessage());
            }
        });
    }

    /**
     * An extension call is still under way (say, waiting for the user to sign in): the
     * computer keeps waiting for its answer. A computer from before this ignores it.
     */
    public void postExtensionProgress(String id) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("id", id);
                postJson("/extensions/progress", body);
            } catch (Exception e) {
                // Older computer (404) or not reachable: it queues the call as before.
            }
        });
    }

    /** Answer a capture request (screenshots for the agent). */
    public void postCaptureResult(JSONObject body) {
        io.execute(() -> {
            try {
                postJson("/canvas/capture-result", body);
            } catch (Exception e) {
                android.util.Log.w("BridgeClient", "capture result not delivered: " + e.getMessage());
            }
        });
    }

    // Concurrent chat streams each occupy a worker for the whole NDJSON lifetime.
    private final ExecutorService io = Pools.create("cc-bridge-io", 8);
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Written from the UI thread (settings), read on the io worker threads. */
    private volatile String baseUrl;
    private volatile boolean eventsWanted;
    private volatile HttpURLConnection eventsConn;
    private volatile EventsListener eventsListener;

    public BridgeClient(String baseUrl) {
        this.baseUrl = trimSlash(baseUrl);
    }

    /** Stops accepting work and interrupts in-flight requests; call from onDestroy. */
    public void shutdown() {
        stopEvents();
        io.shutdownNow();
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = trimSlash(baseUrl);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** Shared secret for a bridge started with BRIDGE_TOKEN; empty = none. */
    private volatile String token = "";

    public void setToken(String t) {
        token = t == null ? "" : t.trim();
    }

    public String getToken() {
        return token;
    }

    /**
     * This installation's name for itself ({@link ExtensionStore#deviceId}), sent with every
     * request: a computer with several devices then runs an extension where the chat is.
     */
    volatile String deviceId;

    /** Every request goes through here so the token is never forgotten. */
    private HttpURLConnection open(String url) throws java.io.IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        String t = token;
        if (t != null && !t.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + t);
        String d = deviceId;
        if (d != null && !d.isEmpty()) c.setRequestProperty("X-Inkside-Device", d);
        return c;
    }

    /**
     * For URLs handed to a web view (artifact pages), which cannot send headers:
     * the token rides in the query and the bridge answers with a cookie for the
     * page's own sub-resources.
     */
    public String withToken(String url) {
        String t = token;
        if (url == null || t == null || t.isEmpty()) return url;
        int hash = url.indexOf('#');
        String frag = hash >= 0 ? url.substring(hash) : "";
        String base = hash >= 0 ? url.substring(0, hash) : url;
        String enc;
        try {
            enc = urlEncode(t);
        } catch (Exception e) {
            return url;
        }
        return base + (base.indexOf('?') >= 0 ? '&' : '?') + "token=" + enc + frag;
    }

    /** One entry in the workspace trash. */
    public static final class TrashItem {
        public final String name;
        public final String original;
        public final long deletedAt;
        public final boolean dir;

        TrashItem(String name, String original, long deletedAt, boolean dir) {
            this.name = name;
            this.original = original;
            this.deletedAt = deletedAt;
            this.dir = dir;
        }
    }

    public void listTrash(Callback<java.util.List<TrashItem>> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/fs/trash");
                JSONArray arr = o.optJSONArray("items");
                java.util.List<TrashItem> out = new java.util.ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject it = arr.optJSONObject(i);
                        if (it == null) continue;
                        out.add(new TrashItem(it.optString("name"), it.optString("original"),
                                it.optLong("deletedAt"), it.optBoolean("dir")));
                    }
                }
                main.post(() -> cb.onSuccess(out));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Upload a crash recorded on the device (blocking; call off the UI thread). */
    public void uploadCrashSync(JSONObject body) throws Exception {
        postJson("/client/crash", body);
    }

    /** Long-lived SSE to /events. Safe to call repeatedly; restarts the stream. */
    public void startEvents(EventsListener listener) {
        eventsListener = listener;
        if (eventsWanted) return;
        eventsWanted = true;
        final int run = eventsRun.incrementAndGet();
        io.execute(() -> eventsLoop(run));
    }

    public void stopEvents() {
        eventsWanted = false;
        // The loop that runs now ends for good, also when the next one starts before it noticed:
        // it used to go on beside the new one, each keeping a connection and one of the io threads.
        eventsRun.incrementAndGet();
        HttpURLConnection c = eventsConn;
        eventsConn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger eventsRun = new java.util.concurrent.atomic.AtomicInteger();

    /** 2 s, then longer (to 30 s) while the computer stays away, give or take a fifth. */
    static long reconnectGap(int failed) {
        long gap = Math.min(30_000L, 2_000L << Math.min(4, Math.max(0, failed)));
        return gap * 4 / 5 + (long) (Math.random() * gap * 2 / 5);
    }

    private boolean eventsLive(int run) {
        return eventsWanted && eventsRun.get() == run;
    }

    private void eventsLoop(int run) {
        int failed = 0;
        while (eventsLive(run)) {
            HttpURLConnection c = null;
            try {
                c = open(baseUrl + "/events");
                c.setConnectTimeout(12000);
                // Long-lived, but the host pings every 20s: a longer silence is a dead link
                // (it would otherwise hang until the OS gives up, missing every event).
                c.setReadTimeout(EVENTS_READ_TIMEOUT_MS);
                c.setRequestMethod("GET");
                c.setRequestProperty("Accept", "text/event-stream");
                eventsConn = c;
                // Stopped while this was being set up: nobody would close it.
                if (!eventsLive(run)) return;
                int code = c.getResponseCode();
                if (code >= 400) {
                    throw new Exception("HTTP " + code);
                }
                InputStream stream = c.getInputStream();
                failed = 0;
                BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
                String event = "message";
                StringBuilder data = new StringBuilder();
                String line;
                while (eventsLive(run) && (line = br.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (data.length() > 0) {
                            dispatchSseEvent(event, data.toString());
                        }
                        event = "message";
                        data.setLength(0);
                        continue;
                    }
                    if (line.startsWith(":")) continue; // heartbeat comment
                    if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        if (data.length() > 0) data.append('\n');
                        data.append(line.substring(5).trim());
                    }
                }
            } catch (Exception e) {
                EventsListener l = eventsListener;
                if (eventsLive(run) && l != null) {
                    String msg = e.getMessage() == null ? "events disconnected" : e.getMessage();
                    main.post(() -> l.onEventsError(msg));
                }
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                }
                if (eventsConn == c) eventsConn = null;
            }
            if (!eventsLive(run)) break;
            try {
                Thread.sleep(reconnectGap(failed++));
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    private void dispatchSseEvent(String event, String dataJson) {
        EventsListener l = eventsListener;
        if (l == null) return;
        if ("hello".equals(event)) {
            main.post(l::onEventsConnected);
            return;
        }
        if ("files".equals(event)) {
            java.util.List<String> dirs = new java.util.ArrayList<>();
            try {
                JSONArray arr = new JSONObject(dataJson).optJSONArray("dirs");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) dirs.add(arr.optString(i, ""));
                }
            } catch (Exception ignored) {
            }
            main.post(() -> l.onFilesChanged(dirs));
            return;
        }
        if ("extension".equals(event)) {
            try {
                JSONObject o = new JSONObject(dataJson);
                main.post(() -> l.onExtensionCall(o));
            } catch (Exception ignored) {
            }
            return;
        }
        if ("mic".equals(event)) {
            try {
                JSONObject o = new JSONObject(dataJson);
                main.post(() -> l.onMicEvent(o));
            } catch (Exception ignored) {
            }
            return;
        }
        if ("capture".equals(event)) {
            try {
                JSONObject o = new JSONObject(dataJson);
                main.post(() -> l.onCaptureRequest(o));
            } catch (Exception ignored) {
            }
            return;
        }
        if (!"canvas".equals(event)) return;
        try {
            JSONObject o = new JSONObject(dataJson);
            String batchId = o.optString("batchId", "");
            JSONArray commands = o.optJSONArray("commands");
            if (batchId.isEmpty() || commands == null) return;
            main.post(() -> l.onCanvasBatch(batchId, commands));
        } catch (Exception e) {
            main.post(() -> l.onEventsError("bad canvas event: " + e.getMessage()));
        }
    }

    public void ackCanvasBatch(String batchId, boolean ok, String message) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("batchId", batchId);
                body.put("ok", ok);
                body.put("message", message == null ? "" : message);
                postJson("/canvas/ack", body);
            } catch (Exception ignored) {
            }
        });
    }

    public void putCanvasState(JSONObject state, Callback<Boolean> cb) {
        io.execute(() -> {
            try {
                postJson("/canvas/state", state != null ? state : new JSONObject());
                if (cb != null) main.post(() -> cb.onSuccess(true));
            } catch (Exception e) {
                if (cb != null) main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void health(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/health");
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void listFiles(String path, Callback<DirListing> cb) {
        io.execute(() -> {
            try {
                String q = path == null ? "." : path;
                JSONObject o = getJson("/files?path=" + urlEncode(q));
                JSONArray items = o.optJSONArray("items");
                List<FileEntry> list = new ArrayList<>();
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        list.add(new FileEntry(
                                it.optString("name"),
                                it.optString("path"),
                                it.optString("type"),
                                it.optLong("size")));
                    }
                }
                String parent = o.isNull("parent") ? null : o.optString("parent", null);
                DirListing dir = new DirListing(o.optString("path", "."), parent, list);
                main.post(() -> cb.onSuccess(dir));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void listLibrary(String path, Callback<LibraryListing> cb) {
        io.execute(() -> {
            try {
                String q = path == null ? "." : path;
                JSONObject o = getJson("/library?path=" + urlEncode(q));
                JSONArray entries = o.optJSONArray("entries");
                List<LibraryEntry> list = new ArrayList<>();
                if (entries != null) {
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject it = entries.getJSONObject(i);
                        list.add(new LibraryEntry(
                                it.optString("name"),
                                it.optString("path"),
                                it.optString("kind")));
                    }
                }
                String parent = o.isNull("parent") ? null : o.optString("parent", null);
                LibraryListing listing = new LibraryListing(
                        o.optString("path", "."), parent, list);
                main.post(() -> cb.onSuccess(listing));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void listSharedPdfs(Callback<List<LibraryEntry>> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/library/shared");
                JSONArray items = o.optJSONArray("items");
                List<LibraryEntry> list = new ArrayList<>();
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        list.add(new LibraryEntry(
                                it.optString("name"),
                                it.optString("path"),
                                it.optString("kind", "pdf")));
                    }
                }
                main.post(() -> cb.onSuccess(list));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void libraryMkdir(String parent, String name, Callback<LibraryEntry> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("parent", parent != null ? parent : ".");
                body.put("name", name);
                JSONObject o = postJson("/library/mkdir", body);
                LibraryEntry e = new LibraryEntry(
                        name, o.optString("path"), o.optString("kind", "folder"));
                main.post(() -> cb.onSuccess(e));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void libraryCreateProject(String parent, String name, Callback<LibraryEntry> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("parent", parent != null ? parent : ".");
                body.put("name", name);
                JSONObject o = postJson("/library/create-project", body);
                LibraryEntry e = new LibraryEntry(
                        name, o.optString("path"), o.optString("kind", "project"));
                main.post(() -> cb.onSuccess(e));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void libraryMove(String from, String toDir, Callback<String> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("from", from);
                body.put("toDir", toDir != null ? toDir : ".");
                JSONObject o = postJson("/library/move", body);
                main.post(() -> cb.onSuccess(o.optString("path", from)));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * Explorer file operation: route is one of /fs/mkdir, /fs/rename, /fs/move,
     * /fs/copy, /fs/delete. Succeeds with the resulting workspace path (or "").
     */
    public void fsOp(String route, JSONObject body, Callback<String> cb) {
        io.execute(() -> {
            try {
                JSONObject o = postJson(route, body);
                String p = o.optString("path", o.optString("trashed", ""));
                main.post(() -> cb.onSuccess(p));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** {project path, display name} of the project holding {@code path}, or {null, null}. */
    public void projectOf(String path, Callback<String[]> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/project-of?path=" + urlEncode(path));
                String project = o.isNull("project") ? null : o.optString("project", null);
                String name = o.optString("name", null);
                main.post(() -> cb.onSuccess(new String[]{project, name}));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void readFile(String path, Callback<FileContent> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/file?path=" + urlEncode(path));
                FileContent fc = new FileContent(
                        o.optString("path"),
                        o.optString("text"),
                        o.optInt("lines"));
                main.post(() -> cb.onSuccess(fc));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void writeFile(String path, String text, Callback<FileContent> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("path", path);
                body.put("text", text != null ? text : "");
                JSONObject o = postJson("/file/write", body);
                FileContent fc = new FileContent(
                        o.optString("path", path),
                        text != null ? text : "",
                        o.optInt("lines"));
                main.post(() -> cb.onSuccess(fc));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Write raw bytes (PDF etc.) via base64 JSON. */
    public void writeFileBytes(String path, byte[] data, Callback<Boolean> cb) {
        io.execute(() -> {
            try {
                writeFileBytesSync(path, data);
                main.post(() -> cb.onSuccess(true));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Upload that never overwrites; returns the workspace path the file really got. */
    /** One file the computer holds that tablets mirror. */
    static final class RemoteFile {
        final String path;
        final long size;
        final long mtimeMs;
        /** Over the computer's sync limit: listed so it is not taken for deleted, never moved. */
        final boolean tooLarge;

        RemoteFile(String path, long size, long mtimeMs, boolean tooLarge) {
            this.path = path;
            this.size = size;
            this.mtimeMs = mtimeMs;
            this.tooLarge = tooLarge;
        }
    }

    /** Blocking: every document on the computer (see the host's /sync/manifest). */
    /**
     * The last manifest and its ETag, for the computer it came from. Sync asks every 8 s and the
     * answer (~350 KB of JSON for a few thousand files) is nearly always the same: with the ETag
     * the bridge answers 304 and nothing is downloaded or parsed.
     */
    private final Object manifestLock = new Object();
    private String manifestFrom;
    private String manifestEtag;
    private List<RemoteFile> manifestFiles;

    /** The list takes the computer well under a second; a dead link must not hold sync for long. */
    private static final int MANIFEST_READ_MS = 45_000;

    private static List<RemoteFile> remoteFiles(JSONArray arr) {
        List<RemoteFile> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(new RemoteFile(o.optString("path"), o.optLong("size"), o.optLong("mtimeMs"),
                    o.optBoolean("tooLarge", false)));
        }
        return out;
    }

    /** {@code before} with what the computer says changed since; null when the result is not as long as its list. */
    static List<RemoteFile> applyManifestDelta(List<RemoteFile> before, JSONObject delta) {
        JSONArray changed = delta.optJSONArray("changed"), removed = delta.optJSONArray("removed");
        if (changed == null || removed == null) return null;
        java.util.Map<String, RemoteFile> fresh = new java.util.HashMap<>();
        for (RemoteFile f : remoteFiles(changed)) fresh.put(f.path, f);
        java.util.Set<String> gone = new java.util.HashSet<>();
        for (int i = 0; i < removed.length(); i++) gone.add(removed.optString(i));
        List<RemoteFile> out = new ArrayList<>(before.size() + fresh.size());
        for (RemoteFile f : before) {
            if (gone.contains(f.path)) continue;
            RemoteFile now = fresh.remove(f.path);
            out.add(now != null ? now : f);
        }
        out.addAll(fresh.values());
        return out.size() == delta.optInt("count", -1) ? out : null;
    }

    public List<RemoteFile> syncManifestSync() throws Exception {
        String from = baseUrl + "\n" + token;
        String etag = null;
        List<RemoteFile> cached = null;
        synchronized (manifestLock) {
            if (from.equals(manifestFrom)) {
                etag = manifestEtag;
                cached = manifestFiles;
            }
        }
        HttpURLConnection c = open(baseUrl + "/sync/manifest");
        c.setConnectTimeout(8000);
        c.setReadTimeout(MANIFEST_READ_MS);
        c.setRequestMethod("GET");
        if (etag != null && cached != null) {
            c.setRequestProperty("If-None-Match", etag);
            // Another list than that one: only what changed since, please (~100 bytes, not 395 KB).
            c.setRequestProperty("X-Inkside-Manifest-Base", etag);
        }
        if (c.getResponseCode() == HttpURLConnection.HTTP_NOT_MODIFIED) {
            c.disconnect();
            if (cached != null) return cached;
            // Nothing to fall back on (cannot happen without the header): ask again in full.
            c = open(baseUrl + "/sync/manifest");
            c.setConnectTimeout(8000);
            c.setReadTimeout(MANIFEST_READ_MS);
        }
        String newEtag = c.getHeaderField("ETag");
        JSONObject answer = readResponse(c);
        List<RemoteFile> out;
        if (answer.optBoolean("delta", false)) {
            out = cached != null && etag.equals(answer.optString("base")) ? applyManifestDelta(cached, answer) : null;
            if (out == null) {
                // Does not fit what is here: the whole list next, and nothing decided on this one.
                synchronized (manifestLock) {
                    manifestFrom = null;
                    manifestEtag = null;
                    manifestFiles = null;
                }
                throw new java.io.IOException("the computer's file list did not add up; asking again");
            }
        } else {
            // No list is not an empty list: taking it for one would read as everything deleted.
            JSONArray arr = answer.optJSONArray("files");
            if (arr == null) throw new java.io.IOException("the computer sent no file list");
            out = remoteFiles(arr);
        }
        out = java.util.Collections.unmodifiableList(out);
        synchronized (manifestLock) {
            manifestFrom = newEtag != null ? from : null;
            manifestEtag = newEtag;
            manifestFiles = newEtag != null ? out : null;
        }
        return out;
    }

    /** Blocking: stores {@code data} at {@code path} with the given timestamp, replacing what is there. */
    public void syncPushSync(String path, byte[] data, long mtimeMs) throws Exception {
        syncPushSync(path, data, mtimeMs, false);
    }

    /**
     * The computer's copy is not the one sync decided on (the agent or another device changed
     * it meanwhile), so it was left as it is.
     */
    static final class ChangedOnComputer extends Exception {
        ChangedOnComputer(String path) {
            super(path + " changed on the computer during sync; left for the next pass");
        }
    }

    /** What sync expects the computer to have: nothing there. */
    static final long[] EXPECT_ABSENT = {-1L};

    public void syncPushSync(String path, byte[] data, long mtimeMs, boolean keepPrevious) throws Exception {
        syncPushSync(path, data, mtimeMs, keepPrevious, null);
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static String expectJson(long[] expect) {
        if (expect == null) return "";
        if (expect.length == 1) return ",\"expect\":{\"absent\":true}";
        return ",\"expect\":{\"size\":" + expect[0] + ",\"mtimeMs\":" + expect[1] + "}";
    }

    /**
     * @param keepPrevious the computer keeps the copy this replaces in its trash: it is the other
     *     side of a conflict, so it may hold ink this one does not.
     */
    /**
     * @param expect what the computer must still have for this to replace it: {size, mtime}
     *     of its copy, {@link #EXPECT_ABSENT}, or null for no check. Otherwise
     *     {@link ChangedOnComputer} and nothing is written. The content goes with its checksum:
     *     the computer writes nothing that arrived damaged.
     */
    public void syncPushSync(String path, byte[] data, long mtimeMs, boolean keepPrevious, long[] expect)
            throws Exception {
        String sha = sha256Hex(data);
        // Gzipped: ink is JSON and shrinks to a fraction on the way (the host inflates it).
        // The body is streamed: building it as base64 string, JSON string and bytes made
        // three more copies of a document's ink (each over 10MB) and ran the heap out.
        HttpURLConnection c = open(baseUrl + "/file/write-binary");
        c.setConnectTimeout(8000);
        c.setReadTimeout(150000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Content-Encoding", "gzip");
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(c.getOutputStream())) {
            String head = "{\"path\":" + JSONObject.quote(path)
                    + ",\"mtimeMs\":" + mtimeMs + (keepPrevious ? ",\"keepPrevious\":true" : "")
                    + (sha != null ? ",\"sha256\":\"" + sha + "\"" : "")
                    + expectJson(expect)
                    + ",\"base64\":\"";
            gz.write(head.getBytes(StandardCharsets.UTF_8));
            try (android.util.Base64OutputStream b64 = new android.util.Base64OutputStream(gz,
                    android.util.Base64.NO_WRAP | android.util.Base64.NO_CLOSE)) {
                b64.write(data);
            }
            gz.write("\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (c.getResponseCode() == 409) {
            drainQuietly(c);
            throw new ChangedOnComputer(path);
        }
        readResponse(c);
    }

    /**
     * Sends {@code data} as a patch on {@code base}, the copy both sides last agreed on: only the
     * bytes between what the two share at the start and at the end travel (the host checks the
     * base and the result against their checksums). Handwriting is added at the end of the
     * strokes, so a minute of writing is a few KB; a long document used to go up whole, 10-20 MB,
     * about once a minute while it was written in.
     *
     * @return false when it is not worth it, or the computer cannot take it as a patch (another
     *     copy there, a host from before patches): send the file whole then
     * @throws ChangedOnComputer as {@link #syncPushSync} does
     */
    public boolean syncPatchSync(String path, byte[] base, byte[] data, long mtimeMs, boolean keepPrevious,
                                 long[] expect) throws Exception {
        int n = Math.min(base.length, data.length);
        int prefix = 0;
        while (prefix < n && base[prefix] == data[prefix]) prefix++;
        int suffix = 0;
        while (suffix < n - prefix && base[base.length - 1 - suffix] == data[data.length - 1 - suffix]) suffix++;
        int middle = data.length - prefix - suffix;
        if (middle > data.length / 4) return false;
        String sha = sha256Hex(data), baseSha = sha256Hex(base);
        if (sha == null || baseSha == null) return false;
        HttpURLConnection c = open(baseUrl + "/file/patch-binary");
        c.setConnectTimeout(8000);
        c.setReadTimeout(150000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Content-Encoding", "gzip");
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(c.getOutputStream())) {
            String head = "{\"path\":" + JSONObject.quote(path)
                    + ",\"mtimeMs\":" + mtimeMs + (keepPrevious ? ",\"keepPrevious\":true" : "")
                    + ",\"sha256\":\"" + sha + "\",\"baseSha256\":\"" + baseSha + "\""
                    + ",\"baseSize\":" + base.length + ",\"prefix\":" + prefix + ",\"suffix\":" + suffix
                    + expectJson(expect)
                    + ",\"middle\":\"";
            gz.write(head.getBytes(StandardCharsets.UTF_8));
            try (android.util.Base64OutputStream b64 = new android.util.Base64OutputStream(gz,
                    android.util.Base64.NO_WRAP | android.util.Base64.NO_CLOSE)) {
                b64.write(data, prefix, middle);
            }
            gz.write("\"}".getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code == 409) {
            drainQuietly(c);
            throw new ChangedOnComputer(path);
        }
        // 412: not the base there; 400: did not come out as sent; 404: a host without patches.
        if (code == 412 || code == 400 || code == 404) {
            drainQuietly(c);
            return false;
        }
        readResponse(c);
        return true;
    }

    private static void drainQuietly(HttpURLConnection c) {
        try (InputStream in = c.getErrorStream()) {
            if (in != null) while (in.read(new byte[4096]) >= 0) { /* drain */ }
        } catch (Exception ignored) {
        }
        c.disconnect();
    }

    /** Blocking: the computer moves {@code path} to its trash. A file already gone is fine. */
    public void syncDeleteSync(String path) throws Exception {
        syncDeleteSync(path, null);
    }

    /** As above, only while the computer's copy is still {expect = size, mtime}. */
    public void syncDeleteSync(String path, long[] expect) throws Exception {
        JSONObject body = new JSONObject();
        body.put("path", path);
        if (expect != null && expect.length == 2) {
            JSONObject e = new JSONObject();
            e.put("size", expect[0]);
            e.put("mtimeMs", expect[1]);
            body.put("expect", e);
        }
        try {
            postJson("/fs/delete", body);
        } catch (Exception e) {
            String m0 = String.valueOf(e.getMessage());
            if (m0.contains("changed on this computer")) throw new ChangedOnComputer(path);
            String m = String.valueOf(e.getMessage());
            if (!m.contains("not found") && !m.contains("404")) throw e;
        }
    }

    public String uploadFileSync(String path, byte[] data) throws Exception {
        JSONObject body = new JSONObject();
        body.put("path", path);
        body.put("unique", true);
        body.put("base64", android.util.Base64.encodeToString(
                data != null ? data : new byte[0], android.util.Base64.NO_WRAP));
        return postJson("/file/write-binary", body).optString("path", path);
    }

    public void writeFileBytesSync(String path, byte[] data) throws Exception {
        JSONObject body = new JSONObject();
        body.put("path", path);
        body.put("base64", android.util.Base64.encodeToString(
                data != null ? data : new byte[0], android.util.Base64.NO_WRAP));
        postJson("/file/write-binary", body);
    }

    public void resetAgent(Callback<Boolean> cb) {
        resetAgent(null, cb);
    }

    public void resetAgent(String chatId, Callback<Boolean> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                if (chatId != null && !chatId.isEmpty()) body.put("chatId", chatId);
                postJson("/agent/reset", body);
                main.post(() -> cb.onSuccess(true));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void cancelChat(Callback<Boolean> cb) {
        cancelChat(null, cb);
    }

    public void cancelChat(String chatId, Callback<Boolean> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                if (chatId != null && !chatId.isEmpty()) body.put("chatId", chatId);
                postJson("/chat/cancel", body);
                main.post(() -> cb.onSuccess(true));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Provider, chosen model, and the models the bridge offers for chat runs. */
    public void getAgentSettings(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/agent/settings");
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Sessions the bridge is holding, running or recently finished. */
    public void listSessions(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/chat/sessions");
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /**
     * Reattach to a chat session the bridge is already running. The first event
     * replays everything produced while this client was away.
     */
    public void chatFollow(String chatId, ChatStreamListener listener) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("chatId", chatId == null ? "default" : chatId);
                streamNdjson("/chat/follow", body, listener, CHAT_READ_TIMEOUT_MS);
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> listener.onError(msg));
            }
        });
    }

    public void chat(
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            Callback<ChatResult> cb) {
        chatStream(null, message, openFile, images, documents, new ChatStreamListener() {
            @Override
            public void onStatus(String message) {}

            @Override
            public void onDelta(String text) {}

            @Override
            public void onDone(ChatResult result) {
                cb.onSuccess(result);
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    /** NDJSON streaming chat — status/delta arrive while the agent works. */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            String history,
            String project,
            ChatStreamListener listener) {
        chatStream(chatId, message, openFile, images, documents, history, project, null, listener);
    }

    /**
     * {@code turnId} names the turn: sent again with the same id (the link dropped), the
     * computer follows the run it already has instead of starting another.
     */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            String history,
            String project,
            String turnId,
            ChatStreamListener listener) {
        chatStream(chatId, message, openFile, images, documents, history, project, turnId, null, null, listener);
    }

    /** {@code model}/{@code effort}: who answers this chat (the computer picks the provider). */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            String history,
            String project,
            String turnId,
            String model,
            String effort,
            ChatStreamListener listener) {
        chatStream(chatId, message, openFile, images, documents, history, project, turnId, model, effort, null, listener);
    }

    /**
     * {@code edit}: this message replaces one sent earlier — {@code {text, after}}, the old
     * message's text and how many messages came after it. The computer takes the agent's
     * conversation back to just before it.
     */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            String history,
            String project,
            String turnId,
            String model,
            String effort,
            JSONObject edit,
            ChatStreamListener listener) {
        // Taken now: the next message may be sent with another style before this one is built.
        final boolean shortReply = shortAnswers;
        final boolean spokenReply = spoken;
        final JSONObject professorNow = professor;
        professor = null;
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("message", message != null ? message : "");
                if (chatId != null && !chatId.isEmpty()) body.put("chatId", chatId);
                if (turnId != null && !turnId.isEmpty()) body.put("turnId", turnId);
                if (openFile != null) body.put("openFile", openFile);
                body.put("images", images != null ? images : new JSONArray());
                body.put("documents", documents != null ? documents : new JSONArray());
                if (history != null && !history.isEmpty()) body.put("history", history);
                if (project != null && !project.isEmpty()) body.put("project", project);
                if (model != null && !model.isEmpty()) body.put("model", model);
                if (effort != null && !effort.isEmpty()) body.put("effort", effort);
                if (edit != null) body.put("edit", edit);
                // Learning Mode is global: every message says whether it is on.
                body.put("learningMode", learningMode);
                body.put("allowPageView", allowPageView);
                // Short answers (ShortAnswers); "spoken": voice mode will read the reply aloud.
                if (shortReply) body.put("short", true);
                if (spokenReply) body.put("spoken", true);
                // Professor mode: the board, what was drawn, what the user did (ProfessorMode).
                if (professorNow != null) body.put("professor", professorNow);
                StudyLog log = studyLog;
                if (log != null) body.put("studyWeek", log.weekReport(project));
                streamNdjson("/chat/stream", body, listener);
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> listener.onError(msg));
            }
        });
    }

    /** Learning Mode (Settings): sent with every chat message. */
    private volatile boolean learningMode;
    /** This week's study time goes with every chat message, for the tutor's study plan. */
    private volatile StudyLog studyLog;

    public void setStudyLog(StudyLog log) {
        studyLog = log;
    }
    /** Settings → AI: whether the agent may look at the user's pages; sent with every message. */
    private volatile boolean allowPageView = true;

    /** Short answers and voice mode for the next {@link #chatStream} (set just before it). */
    private volatile boolean shortAnswers;
    private volatile boolean spoken;

    public void setReplyStyle(boolean shortAnswers, boolean spoken) {
        this.shortAnswers = shortAnswers;
        this.spoken = spoken;
    }

    /** Professor mode: what goes with the next {@link #chatStream} (set just before it), or null. */
    private volatile JSONObject professor;

    public void setProfessor(JSONObject payload) {
        this.professor = payload;
    }

    public void setAllowPageView(boolean on) {
        allowPageView = on;
    }

    public void setLearningMode(boolean on) {
        learningMode = on;
    }

    /** Tell the host too, so its stored setting (and other tablets' fallback) match. */
    public void postLearningMode(boolean on, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("enabled", on);
                JSONObject o = postJson("/learning/mode", body);
                if (cb != null) main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                if (cb != null) main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** The computer's dictation words: {terms: [{term, heard: [...]}], max}. */
    public void dictationTerms(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/dictation/terms");
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * Replaces the dictation words. Each entry is {term, heard} or a line the computer parses,
     * "Quick Sort = quick sword, quick short". Answers the list as saved.
     */
    public void saveDictationTerms(org.json.JSONArray terms, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("terms", terms);
                JSONObject o = postJson("/dictation/terms", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Counts per level in one project: {enabled, concepts, counts:{level:n}, goals, …}. */
    public void learningState(String project, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/learning/state?project="
                        + java.net.URLEncoder.encode(project != null ? project : "", "UTF-8"));
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** One project's progress, topics and goals, for the Learning view. */
    public void learningProgress(String project, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/learning/progress?project="
                        + java.net.URLEncoder.encode(project != null ? project : "", "UTF-8"));
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * What to study next in a project ({@code GET /learning/plan}), given this week's
     * study time there so the plan can be sized to the weekly goal.
     */
    public void learningPlan(String project, long studiedMinutes, int daysLeft, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/learning/plan?project="
                        + java.net.URLEncoder.encode(project != null ? project : "", "UTF-8")
                        + "&studiedMin=" + studiedMinutes + "&daysLeft=" + daysLeft);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * The one thing to study next across every project ({@code POST /learning/next}),
     * from this week's study time per document.
     */
    public void learningNext(java.util.Map<String, Long> docMinutes, int daysLeft, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject minutes = new JSONObject();
                for (java.util.Map.Entry<String, Long> e : docMinutes.entrySet()) {
                    minutes.put(e.getKey(), e.getValue());
                }
                JSONObject body = new JSONObject();
                body.put("docMinutes", minutes);
                body.put("daysLeft", daysLeft);
                JSONObject o = postJson("/learning/next", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Minutes a week to study this project; 0 clears the goal. */
    public void setWeeklyGoal(String project, int minutes, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("project", project != null ? project : "");
                body.put("minutes", minutes);
                JSONObject o = postJson("/learning/weekly-goal", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Delete one learning goal, or (empty goalId) all goals of a document. */
    public void deleteLearningGoals(String project, String document, String goalId, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("project", project != null ? project : "");
                body.put("document", document);
                body.put("goalId", goalId != null ? goalId : "");
                JSONObject o = postJson("/learning/goals/delete", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * Give the computer an Aqueduct (TU Wien AI gateway) API key; it checks the key with
     * Aqueduct before keeping it. {@code key == null} removes the saved key. Answers with
     * the new /agent/settings.
     */
    public void setAqueductKey(String key, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                if (key != null) body.put("key", key);
                JSONObject o = postJson(key != null ? "/agent/aqueduct-key" : "/agent/aqueduct-key/remove", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * Claude login of the computer's Claude Code ({@code host/src/claudeLogin.mjs}):
     * {@code status} answers {loggedIn, email, subscriptionType, …} (403: not this device's to
     * change), {@code start} the address to sign in at and its id.
     */
    public void claudeLoginStatus(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/agent/claude-login");
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void claudeLoginStart(Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = postJson("/agent/claude-login/start", new JSONObject());
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Hands the address claude.ai sent the in-app browser to back to the computer, which signs in with it. */
    public void claudeLoginFinish(String id, String callbackUrl, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("id", id);
                body.put("callback", callbackUrl);
                JSONObject o = postJson("/agent/claude-login/finish", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Forget what the tutor recorded in one project; the others keep theirs. */
    public void resetLearning(String project, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("project", project != null ? project : "");
                JSONObject o = postJson("/learning/reset", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** @deprecated use overload with project */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            String history,
            ChatStreamListener listener) {
        chatStream(chatId, message, openFile, images, documents, history, null, listener);
    }

    /** @deprecated use overload with history */
    public void chatStream(
            String chatId,
            String message,
            String openFile,
            JSONArray images,
            JSONArray documents,
            ChatStreamListener listener) {
        chatStream(chatId, message, openFile, images, documents, null, null, listener);
    }

    private void streamNdjson(String path, JSONObject body, ChatStreamListener listener)
            throws Exception {
        streamNdjson(path, body, listener, CHAT_READ_TIMEOUT_MS);
    }

    /** The host pings a chat stream every 15s; four missed in a row is a dead link. */
    private static final int CHAT_READ_TIMEOUT_MS = 60_000;
    /** The host's /events heartbeat is 20s. */
    private static final int EVENTS_READ_TIMEOUT_MS = 65_000;

    /** The one stream following each chat; a new one closes the one before. */
    private final java.util.concurrent.ConcurrentHashMap<String, HttpURLConnection> chatConns =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Closes the chat's stream, if any (its listener gets onConnectionLost). */
    public void dropChatStream(String chatId) {
        HttpURLConnection old = chatId != null ? chatConns.remove(chatId) : null;
        if (old != null) {
            try {
                old.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    private void streamNdjson(
            String path, JSONObject body, ChatStreamListener listener, int readTimeoutMs)
            throws Exception {
        HttpURLConnection c = null;
        boolean finished = false;
        final String chatKey = body.optString("chatId", "default");
        try {
            c = open(baseUrl + path);
            HttpURLConnection prev = chatConns.put(chatKey, c);
            if (prev != null && prev != c) {
                try {
                    prev.disconnect();
                } catch (Exception ignored) {
                }
            }
            c.setConnectTimeout(10000);
            // Gap *between* NDJSON events, not total run length — the bridge emits status
            // events throughout, so a longer silence means the link is dead.
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setDoInput(true);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/x-ndjson");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }

            int code = c.getResponseCode();
            InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (stream == null) {
                throw new Exception("HTTP " + code + " empty body");
            }

            // A proxy in front of the computer (nginx over a tunnel) answers 502/503/504 when
            // the computer is out of reach: that is the link, not a refusal. Whether the
            // computer got the message is asked afterwards.
            if (code == 502 || code == 503 || code == 504) {
                String ct = c.getContentType() != null ? c.getContentType() : "";
                if (!ct.contains("json")) throw new java.io.IOException("HTTP " + code + " from the way to the computer");
            }

            // Non-NDJSON error bodies (e.g. plain JSON errors).
            String contentType = c.getContentType() != null ? c.getContentType() : "";
            if (code >= 400 && !contentType.contains("ndjson")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = stream.read(buf)) >= 0) bos.write(buf, 0, n);
                String raw = bos.toString(StandardCharsets.UTF_8.name());
                String err = raw;
                try {
                    err = new JSONObject(raw).optString("error", raw);
                } catch (Exception ignored) {
                }
                throw new Exception(err);
            }

            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8), 16 * 1024)) {
                String line;
                String lastText = "";
                String lastStatus = "";
                boolean announced = false;
                // Coalesce deltas: only the latest text is posted to the main thread
                // so a busy UI never drops the tail by processing a stale queue.
                final String[] pendingDelta = {null};
                final boolean[] deltaScheduled = {false};
                final Runnable flushDelta = () -> {
                    deltaScheduled[0] = false;
                    String t = pendingDelta[0];
                    pendingDelta[0] = null;
                    if (t != null) listener.onDelta(t);
                };
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    JSONObject o;
                    try {
                        o = new JSONObject(line);
                    } catch (Exception parseErr) {
                        if (code >= 400) throw new Exception(line);
                        continue;
                    }
                    String type = o.optString("type", "");
                    if (!announced && code < 400 && "/chat/stream".equals(path)) {
                        // The computer took the message: it is answered even if the app closes now.
                        announced = true;
                        if (!"done".equals(type) && !"error".equals(type)) BackgroundWork.messageSent(baseUrl, token, chatKey);
                    }
                    if ("snapshot".equals(type)) {
                        // Sent first on a reattach: the session's state so far.
                        final String text = o.optString("text", "");
                        if (!text.isEmpty()) lastText = text;
                        final String msg = o.optString("statusMessage", "");
                        if (!msg.isEmpty()) lastStatus = msg;
                        final JSONObject snap = o;
                        main.post(() -> {
                            if (listener.onSnapshot(snap)) return;
                            if (!text.isEmpty()) listener.onDelta(text);
                            if (!msg.isEmpty()) listener.onStatus(msg);
                        });
                    } else if ("status".equals(type)) {
                        String msg = o.optString("message", "");
                        if (!msg.isEmpty() && !msg.equals(lastStatus)) {
                            lastStatus = msg;
                            main.post(() -> listener.onStatus(msg));
                        }
                    } else if ("tool".equals(type)) {
                        final String name = o.optString("name", "tool");
                        final String detail = o.optString("detail", "");
                        final String status = o.optString("status", "running");
                        final String message = o.optString("message", name);
                        String statusMsg = o.optString("message", "");
                        if (!statusMsg.isEmpty()) lastStatus = statusMsg;
                        final JSONObject say = o.optJSONObject("say");
                        main.post(() -> listener.onTool(name, detail, status, message, say));
                    } else if ("delta".equals(type)) {
                        String text = o.optString("text", "");
                        lastText = text;
                        pendingDelta[0] = text;
                        if (!deltaScheduled[0]) {
                            deltaScheduled[0] = true;
                            main.post(flushDelta);
                        }
                    } else if ("done".equals(type)) {
                        // Ensure the latest delta is applied before done.
                        if (pendingDelta[0] != null) {
                            final String t = pendingDelta[0];
                            pendingDelta[0] = null;
                            deltaScheduled[0] = false;
                            main.post(() -> listener.onDelta(t));
                        }
                        String text = o.optString("text", lastText);
                        String status = o.optString("status", "finished");
                        String err = o.has("error") && !o.isNull("error")
                                ? o.optString("error", null)
                                : null;
                        ChatResult r = new ChatResult(status, text, err, o.optBoolean("gated", false));
                        finished = true;
                        main.post(() -> listener.onDone(r));
                    } else if ("error".equals(type)) {
                        String err = o.optString("error", "chat error");
                        finished = true;
                        main.post(() -> listener.onError(err));
                    } else if ("extension".equals(type)) {
                        // The agent runs an extension action here: it comes down the chat too,
                        // for when the push channel is closed (the Quick chat). Runs once.
                        final JSONObject call = o;
                        main.post(() -> ExtensionCalls.handle(call, BridgeClient.this));
                    }
                }
            }

            if (!finished) {
                if (code >= 400) {
                    throw new Exception("HTTP " + code);
                }
                main.post(() -> listener.onConnectionLost("chat stream ended without a result"));
            }
        } catch (Exception e) {
            if (!finished) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                // An IOException is the link; anything else is the computer saying no.
                if (e instanceof java.io.IOException) main.post(() -> listener.onConnectionLost(msg));
                else main.post(() -> listener.onError(msg));
            }
        } finally {
            if (c != null) {
                chatConns.remove(chatKey, c);
                c.disconnect();
            }
        }
    }

    /** Result of a conditional read: {@code bytes} is null when the copy on disk is current. */
    public interface BinaryCallback {
        void onSuccess(byte[] bytesOrNullIfUnchanged, String etag);

        void onError(String message);
    }

    /**
     * Binary read that skips the transfer when the caller already holds the current
     * bytes. Pass the ETag from the last successful read; a 304 comes back as a null
     * byte array, leaving the caller to use its cached file.
     */
    public void readFileBytesConditional(String relPath, String knownEtag, BinaryCallback cb) {
        io.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = open(baseUrl + "/file/binary?path=" + urlEncode(relPath));
                c.setConnectTimeout(12000);
                c.setReadTimeout(120000);
                c.setRequestMethod("GET");
                if (knownEtag != null && !knownEtag.isEmpty()) {
                    c.setRequestProperty("If-None-Match", knownEtag);
                }
                int code = c.getResponseCode();
                final String etag = c.getHeaderField("ETag");
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    main.post(() -> cb.onSuccess(null, etag != null ? etag : knownEtag));
                    return;
                }
                InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (stream == null) throw new Exception("HTTP " + code);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = stream.read(buf)) >= 0) bos.write(buf, 0, n);
                stream.close();
                if (code >= 400) throw new Exception("HTTP " + code);
                final byte[] data = bos.toByteArray();
                main.post(() -> cb.onSuccess(data, etag));
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                main.post(() -> cb.onError(msg));
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    public void readFileBytes(String relPath, Callback<byte[]> cb) {
        io.execute(() -> {
            try {
                byte[] data = readFileBytesSync(relPath);
                main.post(() -> cb.onSuccess(data));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /** Blocking read for PDF editor thread. */
    public byte[] readFileBytesSync(String relPath) throws Exception {
        return readVerifiedSync("/file/binary?path=" + urlEncode(relPath), relPath);
    }

    /**
     * Blocking: the computer's copy of {@code relPath} with the size and time sync compares
     * ({@code expect} of {@link #syncPushSync}), read from the ETag; {@code data} is null when
     * the computer has no such file.
     */
    /**
     * The file as sync saw it listed ({@code size}, {@code mtimeMs}); {@link ChangedOnComputer} when
     * it was replaced since. Taken anyway, new content got the old time, and with one size by
     * chance the two copies differed for good while both sides said "Up to date".
     */
    byte[] readListedSync(String relPath, long size, long mtimeMs) throws Exception {
        String[] etag = new String[1];
        byte[] data = readVerifiedSync("/file/binary?path=" + urlEncode(relPath), relPath, etag);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:W/)?\"?(\\d+)-(\\d+)\"?")
                .matcher(etag[0] != null ? etag[0].trim() : "");
        // Without a tag (a proxy took it off) only the size can tell.
        if (data.length != size || (m.matches() && Long.parseLong(m.group(2)) != mtimeMs)) throw new ChangedOnComputer(relPath);
        return data;
    }

    public DumpMode.Copy readStampedSync(String relPath) throws Exception {
        String[] etag = new String[1];
        byte[] data;
        try {
            data = readVerifiedSync("/file/binary?path=" + urlEncode(relPath), relPath, etag);
        } catch (Exception e) {
            if ("HTTP 404".equals(e.getMessage())) return new DumpMode.Copy(null, -1L, -1L);
            throw e;
        }
        java.util.regex.Matcher m = etag[0] != null
                ? java.util.regex.Pattern.compile("(?:W/)?\"?(\\d+)-(\\d+)\"?").matcher(etag[0].trim()) : null;
        if (m == null || !m.matches() || Long.parseLong(m.group(1)) != data.length) {
            throw new java.io.IOException("no usable ETag for " + relPath);
        }
        return new DumpMode.Copy(data, data.length, Long.parseLong(m.group(2)));
    }

    /** GET of a file's bytes, checked against the size and checksum the computer sends. */
    private byte[] readVerifiedSync(String route, String relPath) throws Exception {
        return readVerifiedSync(route, relPath, null);
    }

    /** As above; {@code etagOut[0]} gets the answer's ETag. */
    private byte[] readVerifiedSync(String route, String relPath, String[] etagOut) throws Exception {
        HttpURLConnection c = open(baseUrl + route);
        c.setConnectTimeout(12000);
        c.setReadTimeout(120000);
        c.setRequestMethod("GET");
        int code = c.getResponseCode();
        InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (stream == null) throw new Exception("HTTP " + code);
        String wantSize = code < 400 ? c.getHeaderField("X-Inkside-Size") : null;
        String wantSha = code < 400 ? c.getHeaderField("X-Inkside-Sha256") : null;
        if (etagOut != null) etagOut[0] = code < 400 ? c.getHeaderField("ETag") : null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        try {
            while ((n = stream.read(buf)) >= 0) bos.write(buf, 0, n);
        } finally {
            stream.close();
            c.disconnect();
        }
        if (code >= 400) throw new Exception("HTTP " + code);
        byte[] out = bos.toByteArray();
        // A copy cut short or garbled on the way is never handed on: sync would write it.
        if (wantSize != null && !wantSize.trim().equals(String.valueOf(out.length))) {
            throw new java.io.IOException(relPath + " arrived incomplete (" + out.length + " of " + wantSize.trim() + " bytes)");
        }
        if (wantSha != null && !wantSha.isEmpty()) {
            String got = sha256Hex(out);
            if (got != null && !got.equalsIgnoreCase(wantSha.trim())) {
                throw new java.io.IOException(relPath + " arrived damaged");
            }
        }
        return out;
    }

    /**
     * What changed in a document's ink since {@code base}, the copy this device has: the computer
     * sends that when {@code base} is the copy its last upload replaced (another device wrote in
     * the document; see the host's /file/patch). A long document came down whole, 10-20 MB, after
     * every minute of writing on the other device.
     *
     * @return the new copy, checked against its size and checksum; null when there is no such
     *     patch (read the file whole then)
     */
    public byte[] syncPullPatchSync(String path, byte[] base) throws Exception {
        String baseSha = sha256Hex(base);
        if (baseSha == null) return null;
        HttpURLConnection c = open(baseUrl + "/file/patch?path=" + urlEncode(path) + "&baseSha256=" + baseSha);
        c.setConnectTimeout(12000);
        c.setReadTimeout(120000);
        c.setRequestMethod("GET");
        if (c.getResponseCode() != 200) {
            drainQuietly(c);
            return null;
        }
        JSONObject o;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            o = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
        int prefix = o.optInt("prefix", -1), suffix = o.optInt("suffix", -1);
        long size = o.optLong("size", -1);
        byte[] middle = android.util.Base64.decode(o.optString("middle", ""), android.util.Base64.NO_WRAP);
        if (prefix < 0 || suffix < 0 || prefix + suffix > base.length
                || (long) prefix + middle.length + suffix != size) return null;
        byte[] out = new byte[(int) size];
        System.arraycopy(base, 0, out, 0, prefix);
        System.arraycopy(middle, 0, out, prefix, middle.length);
        System.arraycopy(base, base.length - suffix, out, prefix + middle.length, suffix);
        String got = sha256Hex(out);
        return got != null && got.equalsIgnoreCase(o.optString("sha256", "")) ? out : null;
    }

    /** Blocking: a kept copy of a document's ink from the computer's trash (Earlier versions). */
    public byte[] readTrashInkSync(String trashName) throws Exception {
        return readVerifiedSync("/fs/trash/ink?name=" + urlEncode(trashName), trashName);
    }

    public void scriptMeta(String path, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = getJson("/script/meta?path=" + urlEncode(path));
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    public void runScript(String path, JSONObject args, Callback<RunResult> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("path", path);
                body.put("args", args != null ? args : new JSONObject());
                JSONObject o = postJson("/run", body);
                RunResult r = new RunResult(
                        o.optBoolean("ok", false),
                        o.optString("stdout", ""),
                        o.optString("stderr", ""),
                        o.optInt("exitCode", 1));
                main.post(() -> cb.onSuccess(r));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    /**
     * Pictures of handwriting read as Julia and run, in order ({@link InkMagic}).
     * Body {blocks: [{id, image}], mode: "auto", extensions}; reply {blocks: [{id, kind, code,
     * lead, note, reading, value, inline, error, extension, action, args}]}.
     */
    public void evaluateInk(JSONObject body, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject o = postJson("/magic/julia", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                main.post(() -> cb.onError(e.getMessage()));
            }
        });
    }

    private JSONObject getJson(String path) throws Exception {
        HttpURLConnection c = open(baseUrl + path);
        c.setConnectTimeout(8000);
        c.setReadTimeout(120000);
        c.setRequestMethod("GET");
        return readResponse(c);
    }

    private JSONObject postJson(String path, JSONObject body) throws Exception {
        HttpURLConnection c = open(baseUrl + path);
        c.setConnectTimeout(8000);
        // Longest server-side op on this path is /run, capped at 120s by the bridge.
        c.setReadTimeout(150000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = c.getOutputStream()) {
            os.write(bytes);
        }
        return readResponse(c);
    }

    /** Voice mode was switched on: the computer loads its speech model ahead of the first reply. */
    public void warmTts() {
        io.execute(() -> {
            try {
                HttpURLConnection c = open(baseUrl + "/tts/voices?warm=1");
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) {
                // only a head start; the first reply loads the model otherwise
            }
        });
    }

    /**
     * Voice mode: asks the computer to read {@code text} aloud and answers the open
     * connection, its body the speech as it is made (16-bit mono PCM, rate in the
     * {@code X-Sample-Rate} header; 204 when there is nothing to say). Blocking: call it
     * off the main thread; disconnecting stops the speech on the computer too.
     * <p>
     * {@code lang} (may be null) is the language of what was read before ("german",
     * "english"; the {@code X-Speech-Lang} header of the piece before), for a piece of a reply
     * too short to tell on its own.
     */
    public HttpURLConnection openTts(String text, String voice, String lang) throws java.io.IOException {
        HttpURLConnection c = open(baseUrl + "/tts");
        c.setConnectTimeout(8000);
        // The first reply after a bridge restart also loads the model.
        c.setReadTimeout(90000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        byte[] body;
        try {
            JSONObject o = new JSONObject();
            o.put("text", text);
            if (voice != null && !voice.isEmpty()) o.put("voice", voice);
            if (lang != null && !lang.isEmpty()) o.put("lang", lang);
            body = o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (org.json.JSONException e) {
            throw new java.io.IOException(e);
        }
        c.setFixedLengthStreamingMode(body.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body);
        }
        return c;
    }

    // ---- lent microphones (LentMic, LentMicService; host src/lentMic.mjs) ----

    /** Microphones the owner's other devices lend right now: [{device, name, busy}]. */
    public void micDevices(Callback<JSONArray> cb) {
        io.execute(() -> {
            try {
                HttpURLConnection c = open(baseUrl + "/mic/devices");
                c.setConnectTimeout(6000);
                c.setReadTimeout(8000);
                JSONArray arr = readResponse(c).optJSONArray("devices");
                JSONArray out = arr == null ? new JSONArray() : arr;
                main.post(() -> cb.onSuccess(out));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /** Record on {@code device}'s microphone; answers {session, name} once it records. */
    public void micStart(String device, String myName, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("device", device);
                body.put("name", myName);
                JSONObject o = postJson("/mic/start", body);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /** End a lent-microphone recording; with {@code transcribe} answers its words. */
    public void micStop(String session, boolean transcribe, Callback<String> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("session", session);
                body.put("transcribe", transcribe);
                String text = postJson("/mic/stop", body).optString("text", "");
                if (cb != null) main.post(() -> cb.onSuccess(text));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                if (cb != null) main.post(() -> cb.onError(msg));
            }
        });
    }

    /**
     * The lending side's stream of "mic" events (start / stop / cancel). Blocking: the
     * caller reads it on its own thread and reconnects.
     */
    HttpURLConnection openMicListen(String name) throws Exception {
        HttpURLConnection c = open(baseUrl + "/mic/listen?name=" + urlEncode(name == null ? "" : name));
        c.setConnectTimeout(12000);
        c.setReadTimeout(EVENTS_READ_TIMEOUT_MS);
        c.setRequestMethod("GET");
        c.setRequestProperty("Accept", "text/event-stream");
        int code = c.getResponseCode();
        if (code >= 400) {
            c.disconnect();
            throw new Exception("HTTP " + code);
        }
        return c;
    }

    /** Lending side (blocking): it records for {@code session}, or could not. */
    void micAckSync(String session, boolean ok, String error) throws Exception {
        JSONObject body = new JSONObject();
        body.put("session", session);
        body.put("ok", ok);
        if (error != null) body.put("error", error);
        postJson("/mic/ack", body);
    }

    /** Lending side (blocking): loudness 0..1. */
    void micLevelSync(String session, float level) throws Exception {
        HttpURLConnection c = open(baseUrl + "/mic/level");
        c.setConnectTimeout(4000);
        c.setReadTimeout(4000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        JSONObject body = new JSONObject();
        body.put("session", session);
        body.put("level", Math.round(level * 100) / 100.0);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = c.getOutputStream()) {
            os.write(bytes);
        }
        c.getResponseCode();
        c.disconnect();
    }

    /** Lending side (blocking): the recording, after "stop". */
    void micAudioSync(String session, byte[] audio, String mimeType) throws Exception {
        HttpURLConnection c = open(baseUrl + "/mic/audio?session=" + urlEncode(session));
        c.setConnectTimeout(8000);
        c.setReadTimeout(150000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", mimeType);
        c.setFixedLengthStreamingMode(audio.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(audio);
        }
        readResponse(c);
    }

    /** Send a recording to the Mac's local speech model; answers the transcript. */
    public void transcribe(byte[] audio, String mimeType, Callback<String> cb) {
        io.execute(() -> {
            try {
                HttpURLConnection c = open(baseUrl + "/transcribe");
                c.setConnectTimeout(8000);
                // First clip after a bridge restart also loads the model.
                c.setReadTimeout(120000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", mimeType);
                c.setFixedLengthStreamingMode(audio.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(audio);
                }
                String text = readResponse(c).optString("text", "");
                main.post(() -> cb.onSuccess(text));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /**
     * Export: the Mac stamps {@code overlay} (one PDF page per document page — ink,
     * text, images) onto the workspace PDF at {@code relPath} and answers the merged
     * file. {@code pages} maps each overlay page to its PDF page index, or −1 for a
     * page that exists only in the app.
     */
    public void flattenPdf(String relPath, int[] pages, byte[] overlay, Callback<byte[]> cb) {
        flattenPdf(relPath, pages, overlay, null, cb);
    }

    /**
     * @param onProgress (may be null) hears on the main thread how far the transfer is,
     *                   0..1: the first half is sending the layer, the second half is
     *                   receiving the merged PDF.
     */
    public void flattenPdf(String relPath, int[] pages, byte[] overlay,
                           java.util.function.DoubleConsumer onProgress, Callback<byte[]> cb) {
        final long[] lastPost = {0L};
        final java.util.function.DoubleConsumer report = f -> {
            if (onProgress == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (f < 1.0 && now - lastPost[0] < 50) return;
            lastPost[0] = now;
            main.post(() -> onProgress.accept(f));
        };
        io.execute(() -> {
            try {
                StringBuilder map = new StringBuilder();
                for (int i = 0; i < pages.length; i++) {
                    if (i > 0) map.append(',');
                    map.append(pages[i]);
                }
                HttpURLConnection c = open(baseUrl + "/pdf/flatten?path=" + urlEncode(relPath)
                        + "&pages=" + urlEncode(map.toString()));
                c.setConnectTimeout(12000);
                c.setReadTimeout(180000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/pdf");
                c.setFixedLengthStreamingMode(overlay.length);
                try (OutputStream os = c.getOutputStream()) {
                    int chunk = 64 * 1024;
                    for (int off = 0; off < overlay.length; off += chunk) {
                        int n = Math.min(chunk, overlay.length - off);
                        os.write(overlay, off, n);
                        report.accept(0.5 * (off + n) / overlay.length);
                    }
                }
                int code = c.getResponseCode();
                if (code >= 400) {
                    readResponse(c);  // throws with the bridge's error message
                    throw new Exception("HTTP " + code);
                }
                long total = c.getContentLengthLong();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    long got = 0;
                    while ((n = in.read(buf)) >= 0) {
                        bos.write(buf, 0, n);
                        got += n;
                        if (total > 0) report.accept(0.5 + 0.5 * got / total);
                    }
                }
                report.accept(1.0);
                c.disconnect();
                final byte[] data = bos.toByteArray();
                main.post(() -> cb.onSuccess(data));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /**
     * Rewrites the workspace PDF at {@code relPath} to a new page order ({@code order[j]}:
     * the PDF page that becomes page j, or −1 for a blank page of {@code width}×{@code height}
     * points). The Mac keeps the old file in the trash; answers the new PDF.
     */
    public void reorderPdf(String relPath, int[] order, float width, float height,
                           Callback<byte[]> cb) {
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("path", relPath);
                JSONArray arr = new JSONArray();
                for (int i : order) arr.put(i);
                body.put("order", arr);
                body.put("width", width);
                body.put("height", height);
                HttpURLConnection c = open(baseUrl + "/pdf/reorder");
                c.setConnectTimeout(12000);
                c.setReadTimeout(180000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(bytes);
                }
                int code = c.getResponseCode();
                if (code >= 400) {
                    readResponse(c);  // throws with the bridge's error message
                    throw new Exception("HTTP " + code);
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
                }
                c.disconnect();
                final byte[] data = bos.toByteArray();
                main.post(() -> cb.onSuccess(data));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    /**
     * Text search in the workspace PDFs, or only {@code relPathOrNull}. Answers
     * {@code {files:[{path, pageCount, matches:[{page, snippet, start, length, rects}]}],
     * total, truncated}}; rects are fractions of the page as shown.
     */
    public void searchPdfs(String query, String relPathOrNull, String folderOrNull, Callback<JSONObject> cb) {
        io.execute(() -> {
            try {
                String q = "/pdf/search?q=" + urlEncode(query);
                if (relPathOrNull != null && !relPathOrNull.isEmpty()) {
                    q += "&path=" + urlEncode(relPathOrNull);
                }
                if (folderOrNull != null && !folderOrNull.isEmpty()) {
                    q += "&under=" + urlEncode(folderOrNull);
                }
                JSONObject o = getJson(q);
                main.post(() -> cb.onSuccess(o));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                main.post(() -> cb.onError(msg));
            }
        });
    }

    private JSONObject readResponse(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (stream == null) throw new Exception("HTTP " + code + " empty body");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        String raw = sb.toString();
        if (code >= 400) {
            String msg = raw;
            try {
                msg = new JSONObject(raw).optString("error", raw);
            } catch (Exception ignored) {
            }
            throw new Exception(msg);
        }
        return new JSONObject(raw);
    }

    private static String trimSlash(String u) {
        if (u == null) return "";
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u.trim();
    }

    private static String urlEncode(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }
}
