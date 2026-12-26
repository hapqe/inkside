package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * One Quick chat ({@link AssistActivity}): a chat across all projects, the same on every call
 * of the popup until its "New chat" is pressed, run by the computer at the top of the workspace. It is not tied to the
 * app's window, so a reply keeps arriving (and is saved) after the popup is closed.
 * <p>
 * Each chat is kept as {@code quick-chats/<id>.txt} in the profile folder, in the chat
 * page's own format ("you:\n…\nagent:\n…"), with {@code <id>.busy} next to it while a reply
 * is on its way. The app takes these over as ordinary chats of the workspace
 * ({@link #importInto}), so they sync and can be continued there.
 * <p>
 * Main thread only.
 */
final class AssistChat {
    /** The Quick chat's replies in {@link VoiceMode} (one chat at a time). */
    static final String VOICE_KEY = "quick-chat";
    interface Listener {
        /** The transcript changed; {@code raw} is the whole of it. */
        void onChatChanged(String raw);

        /** Busy (a reply on its way) or idle again. */
        void onBusyChanged(boolean busy);
    }

    private static AssistChat current;
    /** The popup's chat: it opens again on every call until "New chat" is pressed. */
    private static final String PREF_CURRENT = "quickChatId";

    /**
     * The chat the popup shows: the last one, read back from its file after a process
     * death (and its reply followed, if one was on its way), or a new one.
     */
    static AssistChat current(Context ctx) {
        if (current != null) return current;
        Context app = ctx.getApplicationContext();
        SharedPreferences p = app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
        String id = p.getString(PREF_CURRENT, "");
        if (id.isEmpty()) {
            id = Conversations.newChatId();
            p.edit().putString(PREF_CURRENT, id).apply();
        }
        current = new AssistChat(app, id);
        current.load();
        return current;
    }

    /** "New chat": a fresh chat, unless the open one has nothing asked yet. */
    static AssistChat startNew(Context ctx) {
        AssistChat cur = current(ctx);
        if (!cur.asked() && !cur.busy) {
            cur.entries.clear();
            return cur;
        }
        cur.listener = null;
        Context app = ctx.getApplicationContext();
        String id = Conversations.newChatId();
        app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(PREF_CURRENT, id).apply();
        current = new AssistChat(app, id);
        return current;
    }

    /** Kept transcript; older messages fall off the front. */
    private static final int MAX_LOG_CHARS = 200_000;
    /** A reply still marked as on its way after this long was cut off with the process. */
    private static final long STALE_BUSY_MS = 10 * 60_000L;

    private static final java.util.concurrent.ExecutorService SAVER = Pools.create("cc-assist-save", 1);

    private final Context app;
    private final String id;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String[]> entries = new ArrayList<>();
    private BridgeClient bridge;
    private String bridgeUrl;
    private Listener listener;
    private boolean busy;
    /** Bumped on every send: answers to an older one are dropped. */
    private int generation;

    private AssistChat(Context app, String id) {
        this.app = app;
        this.id = id;
    }

    private SharedPreferences prefs() {
        return app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    String chatId() {
        return id;
    }

    void setListener(Listener l) {
        listener = l;
    }

    boolean busy() {
        return busy;
    }

    /** Nothing asked yet (a warning alone does not count): not kept, not taken over. */
    boolean isEmpty() {
        return !asked();
    }

    private boolean asked() {
        for (String[] e : entries) if ("you".equals(e[0])) return true;
        return false;
    }

    /** Whether a computer is linked (the assistant needs one: it is the computer's agent). */
    boolean hasComputer() {
        PairedHosts.Host h = PairedHosts.remote(app);
        return h != null && h.url() != null && !h.url().isEmpty();
    }

    boolean aiEnabled() {
        return prefs().getBoolean(MainActivity.PREF_AI_FEATURES, true);
    }

    /** A client for the linked computer, made again when the link changed. */
    BridgeClient bridge() {
        PairedHosts.Host h = PairedHosts.remote(app);
        if (h == null) return null;
        String url = h.url();
        if (bridge == null || !url.equals(bridgeUrl)) {
            bridge = new BridgeClient(url);
            bridgeUrl = url;
        }
        bridge.setToken(h.token);
        bridge.setLearningMode(prefs().getBoolean(MainActivity.PREF_LEARNING_MODE, false));
        bridge.setAllowPageView(false);
        // Extension actions the agent asks for run on this device, also with the app closed.
        ExtensionCalls.init(app);
        if (bridge.deviceId == null) bridge.deviceId = new ExtensionStore(app).deviceId();
        return bridge;
    }

    String raw() {
        StringBuilder sb = new StringBuilder();
        for (String[] e : entries) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e[0]).append(":\n").append(e[1]);
        }
        return sb.toString();
    }

    /** The transcript as last saved; a reply that was still coming is followed on the computer. */
    private void load() {
        entries.clear();
        File f = file();
        if (!f.isFile()) return;
        try {
            String raw = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            for (String part : raw.split("\n(?=(?:you|agent|tool|warn|error|system):\n)")) {
                int nl = part.indexOf(":\n");
                if (nl <= 0) continue;
                entries.add(new String[]{part.substring(0, nl), part.substring(nl + 2)});
            }
        } catch (Exception e) {
            android.util.Log.w("InksideAssist", "could not read the quick chat", e);
            return;
        }
        File marker = busyMarker();
        if (marker.isFile() && System.currentTimeMillis() - marker.lastModified() < STALE_BUSY_MS && hasComputer()) {
            BridgeClient b = bridge();
            if (b == null) return;
            busy = true;
            b.chatFollow(id, streamListener(++generation));
        }
    }

    static File dir(Context ctx) {
        return new File(Profiles.filesDir(ctx, Profiles.active(ctx)), "quick-chats");
    }

    private File file() {
        return new File(dir(app), id + ".txt");
    }

    private File busyMarker() {
        return new File(dir(app), id + ".busy");
    }

    /**
     * Written on the saver thread. Waits for it, so the app finds the latest transcript when
     * it is opened right after (the popup's "Open in chat").
     */
    void saveNow() {
        try {
            save().get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Written a moment later; the app takes it over on its next resume.
        }
    }

    private java.util.concurrent.Future<?> save() {
        String raw = raw();
        while (raw.length() > MAX_LOG_CHARS && entries.size() > 2) {
            entries.remove(0);
            raw = raw();
        }
        final String out = raw;
        final boolean isBusy = busy;
        final File f = file();
        final File marker = busyMarker();
        return SAVER.submit(() -> {
            try {
                File d = f.getParentFile();
                if (d != null && !d.isDirectory()) //noinspection ResultOfMethodCallIgnored
                    d.mkdirs();
                if (isBusy) java.nio.file.Files.write(marker.toPath(), new byte[0]);
                File tmp = new File(f.getPath() + ".tmp");
                java.nio.file.Files.write(tmp.toPath(), out.getBytes(StandardCharsets.UTF_8));
                if (!tmp.renameTo(f)) java.nio.file.Files.write(f.toPath(), out.getBytes(StandardCharsets.UTF_8));
                //noinspection ResultOfMethodCallIgnored
                if (!isBusy) marker.delete();
            } catch (Exception e) {
                android.util.Log.w("InksideAssist", "could not save the quick chat", e);
            }
        });
    }

    private void changed() {
        if (asked()) save();
        if (listener != null) listener.onChatChanged(raw());
    }

    private void setBusy(boolean b) {
        busy = b;
        if (listener != null) listener.onBusyChanged(b);
    }

    private void add(String who, String text) {
        entries.add(new String[]{who, text});
    }

    /** The agent entry of the turn under way, made when missing. */
    private String[] lastAgent() {
        for (int i = entries.size() - 1; i >= 0; i--) {
            String who = entries.get(i)[0];
            if ("agent".equals(who)) return entries.get(i);
            if ("you".equals(who)) break;
        }
        String[] e = {"agent", ""};
        entries.add(e);
        return e;
    }

    /** A note in the popup only: an empty chat with nothing but a warning is not kept. */
    void warn(String text) {
        add("warn", text);
        changed();
    }

    /** Sends {@code text} to the computer's agent. False when it cannot be sent now. */
    boolean send(String text) {
        if (text == null || text.trim().isEmpty() || busy) return false;
        String msg = text.trim();
        if (!aiEnabled()) {
            warn("AI features are switched off (Inkside → Settings → AI features).");
            return false;
        }
        BridgeClient b = hasComputer() ? bridge() : null;
        if (b == null) {
            warn("The assistant runs on your computer: link one in Inkside → Settings → Computers first.");
            return false;
        }
        VoiceMode.get(app).stop();
        VoiceMode.get(app).replyAbandoned(VOICE_KEY);
        add("you", msg);
        add("agent", "… thinking");
        final String turnId = UUID.randomUUID().toString();
        setBusy(true);
        changed();
        final int gen = ++generation;
        // "." = the workspace itself: this chat belongs to no single project. The model and
        // effort are the device's, as for a new chat in the app.
        String model = prefs().getString(ModelChoice.PREF_MODEL, null);
        String effort = null;
        if (model == null || "haiku".equals(model) || "sonnet".equals(model) || "opus".equals(model)) {
            effort = prefs().getString(ModelChoice.PREF_EFFORT, ModelChoice.DEFAULT_EFFORT);
        }
        // The computer may not have heard from the app since it restarted: tell it what is
        // installed here before the agent looks (a to-do from the Quick chat, say).
        ExtensionCalls.register(app, b);
        b.setReplyStyle(ShortAnswers.isOn(app), VoiceMode.get(app).isOn(true));
        // Voice mode: a long wait for the reply is put into words.
        VoiceMode.get(app).turnStarted(true, b, VOICE_KEY, msg);
        b.chatStream(id, msg, null, null, null, null, Conversations.GLOBAL, turnId, model, effort,
                streamListener(gen));
        return true;
    }

    /**
     * Stops the reply under way, on the computer too. What came of it so far stays; the
     * chat (and the agent's memory of it) goes on with the next message.
     */
    void stop() {
        if (!busy) return;
        // Whatever the old stream still delivers is dropped from here on.
        final int gen = ++generation;
        VoiceMode.get(app).turnEnded(VOICE_KEY);
        String[] a = lastAgent();
        final boolean nothingYet = a[1].isEmpty() || a[1].startsWith("…");
        if (nothingYet) a[1] = "… stopping";
        changed();
        BridgeClient b = hasComputer() ? bridge() : null;
        if (b == null) {
            finishStop(gen, nothingYet, null);
            return;
        }
        b.cancelChat(id, new BridgeClient.Callback<Boolean>() {
            @Override
            public void onSuccess(Boolean value) {
                finishStop(gen, nothingYet, null);
            }

            @Override
            public void onError(String message) {
                finishStop(gen, nothingYet, message);
            }
        });
    }

    private void finishStop(int gen, boolean nothingYet, String error) {
        if (gen != generation) return;
        String[] a = lastAgent();
        if (nothingYet || a[1].isEmpty() || a[1].startsWith("…")) a[1] = "(stopped)";
        if (error != null && !error.isEmpty()) add("error", "could not reach the computer to stop: " + error);
        busy = false;
        changed();
        setBusy(false);
    }

    private BridgeClient.ChatStreamListener streamListener(int gen) {
        return new BridgeClient.ChatStreamListener() {
            private String lastTool = "";

            private boolean current() {
                return gen == generation;
            }

            @Override
            public void onStatus(String message) {
                if (!current() || message == null || message.isEmpty()) return;
                String[] a = lastAgent();
                if (a[1].isEmpty() || a[1].startsWith("…")) {
                    a[1] = "… " + message;
                    changed();
                }
            }

            @Override
            public void onDelta(String text) {
                if (!current() || text == null) return;
                lastAgent()[1] = text;
                changed();
                VoiceMode.get(app).turnHeard(VOICE_KEY, text);
                // Voice mode: read from the first finished sentence on, as it is written.
                if (!text.trim().startsWith("…")) VoiceMode.get(app).replyProgress(true, bridge(), VOICE_KEY, text);
            }

            @Override
            public void onTool(String name, String detail, String status, String message,
                               org.json.JSONObject say) {
                if (!current()) return;
                String line = message != null && !message.isEmpty() ? message : name != null ? name : "tool";
                VoiceMode.get(app).turnStep(VOICE_KEY, line, status, say);
                if (line.equals(lastTool)) return;
                lastTool = line;
                // Steps go before the answer of this turn.
                int at = entries.size();
                for (int i = entries.size() - 1; i >= 0; i--) {
                    if ("agent".equals(entries.get(i)[0])) {
                        at = i;
                        break;
                    }
                    if ("you".equals(entries.get(i)[0])) break;
                }
                entries.add(at, new String[]{"tool", line});
                changed();
            }

            @Override
            public boolean onSnapshot(org.json.JSONObject snapshot) {
                if (!current()) return true;
                String t = snapshot.optString("text", "");
                if (!t.isEmpty()) lastAgent()[1] = t;
                else {
                    String m = snapshot.optString("statusMessage", "");
                    if (!m.isEmpty()) lastAgent()[1] = "… " + m;
                }
                changed();
                return true;
            }

            @Override
            public void onDone(BridgeClient.ChatResult result) {
                if (!current()) return;
                String[] a = lastAgent();
                if (result != null && result.text != null && !result.text.isEmpty()) a[1] = result.text;
                boolean failed = result != null && ("error".equals(result.status)
                        || "interrupted".equals(result.status));
                if (failed || "cancelled".equals(result != null ? result.status : null)) {
                    VoiceMode.get(app).replyAbandoned(VOICE_KEY);
                }
                if (failed) {
                    if (a[1].isEmpty() || a[1].startsWith("…")) entries.remove(a);
                    add("error", result.error != null && !result.error.isEmpty() ? result.error : "the reply stopped");
                } else if (a[1].startsWith("…")) {
                    a[1] = "(no answer)";
                } else if (!"cancelled".equals(result != null ? result.status : null)) {
                    // Voice mode: the answer read aloud, even after the popup was closed.
                    VoiceMode.get(app).replyDone(true, bridge(), VOICE_KEY, a[1]);
                }
                finishTurn();
            }

            @Override
            public void onError(String message) {
                if (!current()) return;
                String[] a = lastAgent();
                if (a[1].isEmpty() || a[1].startsWith("…")) entries.remove(a);
                VoiceMode.get(app).replyAbandoned(VOICE_KEY);
                add("error", message != null && !message.isEmpty() ? message : "the computer did not answer");
                finishTurn();
            }

            private void finishTurn() {
                VoiceMode.get(app).turnEnded(VOICE_KEY);
                busy = false;
                changed();
                setBusy(false);
            }
        };
    }

    // ---- into the app ------------------------------------------------------------------

    /** One quick chat on disk, as the app takes it over. */
    static final class Saved {
        final String id;
        final String raw;
        final long modified;
        /** A reply was still on its way: the app follows it on the computer. */
        final boolean busy;

        Saved(String id, String raw, long modified, boolean busy) {
            this.id = id;
            this.raw = raw;
            this.modified = modified;
            this.busy = busy;
        }
    }

    /**
     * The quick chats waiting for the app (any thread). A chat the popup is still answering
     * is listed too, marked busy: its file stays until the reply is in.
     */
    static List<Saved> pending(Context ctx) {
        List<Saved> out = new ArrayList<>();
        File[] files = dir(ctx).listFiles((d, n) -> n.endsWith(".txt"));
        if (files == null) return out;
        long now = System.currentTimeMillis();
        for (File f : files) {
            String id = f.getName().substring(0, f.getName().length() - 4);
            File marker = new File(f.getParentFile(), id + ".busy");
            boolean busy = marker.isFile() && now - marker.lastModified() < STALE_BUSY_MS;
            try {
                String raw = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                out.add(new Saved(id, raw, f.lastModified(), busy));
            } catch (Exception e) {
                android.util.Log.w("InksideAssist", "could not read quick chat " + id, e);
            }
        }
        return out;
    }

    /**
     * Taken over by the app: the file goes, unless the reply is still being written to it or
     * it is the popup's open chat (read back from it when the popup opens again).
     */
    static void taken(Context ctx, Saved s) {
        if (s.busy) return;
        if (current != null && current.id.equals(s.id) && current.busy) return;
        String open = ctx.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_CURRENT, "");
        if (s.id.equals(open)) return;
        //noinspection ResultOfMethodCallIgnored
        new File(dir(ctx), s.id + ".txt").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(dir(ctx), s.id + ".busy").delete();
    }

    /** The first thing asked, as the app titles a new chat. */
    static String titleOf(String raw) {
        if (raw == null) return "Quick chat";
        int at = raw.startsWith("you:\n") ? 0 : raw.indexOf("\nyou:\n");
        if (at < 0) return "Quick chat";
        int start = raw.indexOf('\n', at + (at == 0 ? 0 : 1)) + 1;
        int end = raw.indexOf("\n", start);
        String t = (end < 0 ? raw.substring(start) : raw.substring(start, end)).trim().replaceAll("\\s+", " ");
        if (t.isEmpty()) return "Quick chat";
        if (t.length() > 28) {
            String head = t.substring(0, 27);
            int space = head.lastIndexOf(' ');
            t = (space >= 14 ? head.substring(0, space) : head).trim() + "…";
        }
        return t;
    }
}
