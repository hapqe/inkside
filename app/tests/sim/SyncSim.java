package me.hapke.inkside;

import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Several devices, each running the app's own sync (RemoteSync, BridgeClient, LocalWorkspace,
 * DocumentStateStore, SyncMerge), against a real host over a bad network, on a clock that runs
 * faster. People write notes, draw, chat, delete; apps get killed; the host gets killed; then it
 * goes quiet, and everything must agree, nothing written may be lost, and nothing may go on moving.
 *
 * <p>Simulated: the network, the clock, Android's Handler, stat and PdfRenderer (stubs/). Not
 * covered: the screens, a device's file system, its memory limits. See run_sync_sim.sh.
 */
public class SyncSim {
    static final double SPEED = Double.parseDouble(System.getProperty("speed", "25"));
    static final float STRIDE = 842f + DocumentPages.PAGE_GAP;
    static final String TOKEN = "sync-sim-token-0123456789";
    static int failed;
    static Path root, hostWs;
    static int hostPort;
    static Process host;
    static String hostSrc;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "  ok    " : "  FAIL  ") + name + (ok && detail.isEmpty() ? "" : "  (" + detail + ")"));
        if (!ok) failed++;
    }

    // ---- the computer ---------------------------------------------------------------------

    static void startHost() throws Exception {
        ProcessBuilder b = new ProcessBuilder(System.getProperty("node", "node"), hostSrc + "/server.mjs");
        Map<String, String> e = b.environment();
        for (String[] kv : new String[][]{{"PORT", "" + hostPort}, {"HOST", "127.0.0.1"}, {"WORKSPACE_ROOT", hostWs.toString()},
                {"BRIDGE_LOG_DIR", root + "/hostlogs"}, {"INKSIDE_STATE_DIR", root + "/hoststate"}, {"BRIDGE_TOKEN", TOKEN},
                {"INKSIDE_AUTO_UPDATE", "0"}, {"INKSIDE_SHARED", "0"},
                {"INKSIDE_IMPROVE", "0"}}) e.put(kv[0], kv[1]);
        b.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(new File(root.toFile(), "host.log")));
        host = b.start();
        final Process mine = host;
        Runtime.getRuntime().addShutdownHook(new Thread(mine::destroyForcibly));
        for (int i = 0; i < 300; i++) {
            try (java.io.InputStream in = new java.net.URL("http://127.0.0.1:" + hostPort + "/health").openStream()) {
                return;
            } catch (Exception ex) {
                if (!host.isAlive()) throw new Exception("the host ended, see " + root + "/host.log");
                Thread.sleep(50);
            }
        }
        throw new Exception("the host did not start");
    }

    // ---- a device --------------------------------------------------------------------------

    static final class Device {
        final int n;
        /** Moves at every kill (see kill). */
        volatile File dir;
        final ChaosProxy net;
        final Random rnd;
        Looper looper;
        LocalWorkspace ws;
        BridgeClient bridge;
        DocumentStateStore docs;
        RemoteSync sync;
        final Map<String, ChatSession> chats = new LinkedHashMap<>();
        volatile String status = "";
        volatile boolean busy;
        int kills;
        /** The model a chat has here: changing it is not a change of the chat (updatedAt stays). */

        Device(int n, long seed) throws Exception {
            this.n = n;
            dir = new File(root.toFile(), "dev" + n);
            net = new ChaosProxy(hostPort, seed * 31 + n);
            rnd = new Random(seed * 131 + n);
            skew = n == 0 ? 0 : rnd.nextInt(7_000) - 3_500;
            launch();
        }

        File chatsDir() {
            return new File(dir, "profile/chats");
        }

        void launch() throws Exception {
            final Exception[] err = {null};
            Thread t = new Thread(() -> {
                try {
                    looper = Looper.newMain("dev" + n);
                    File profile = new File(dir, "profile");
                    chatsDir().mkdirs();
                    ws = new LocalWorkspace(new File(dir, "workspace"), null, false);
                    docs = new DocumentStateStore(profile);
                    docs.dir().mkdirs();
                    bridge = new BridgeClient("http://127.0.0.1:" + net.port());
                    bridge.setToken(TOKEN);
                    bridge.deviceId = "dev" + n;
                    sync = new RemoteSync(ws, bridge, profile, docs, chatsDir());
                    sync.setListener(new RemoteSync.Listener() {
                        @Override
                        public void onSyncStatus(String text, boolean b, boolean error) {
                            status = text;
                            busy = b;
                        }

                        @Override
                        public void onStateFilesChanged(List<String> pulled, List<String> deleted) {
                            for (String p : pulled) if (p.startsWith(RemoteSync.CHAT_PREFIX)) adopt(p.substring(RemoteSync.CHAT_PREFIX.length()));
                        }
                    });
                    synchronized (chats) {
                        chats.clear();
                        File[] f = chatsDir().listFiles((d, x) -> x.endsWith(".json"));
                        for (File c : f) read(c);
                    }
                    sync.start();
                    bridge.startEvents(new BridgeClient.EventsListener() {
                        @Override
                        public void onEventsConnected() {
                            sync.requestNow();
                        }

                        @Override
                        public void onFilesChanged(List<String> dirs) {
                            sync.requestNow();
                        }

                        @Override
                        public void onFilesChanged() {}

                        @Override
                        public void onCanvasBatch(String id, JSONArray c) {}

                        @Override
                        public void onEventsError(String m) {}
                    });
                } catch (Exception e) {
                    err[0] = e;
                }
            });
            t.start();
            t.join();
            if (err[0] != null) throw err[0];
        }

        /**
         * Android ends the app, wherever it is: nothing more is saved, the files are as they are.
         * The threads of the old one cannot be ended here, so its folder is moved from under it:
         * whatever it still writes goes nowhere, as after a real kill.
         */
        void kill() throws Exception {
            kills++;
            net.cutAll();
            synchronized (chats) {
                looper.quit();
                File moved = new File(root.toFile(), "dev" + n + "-" + kills);
                Files.move(dir.toPath(), moved.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                dir = moved;
            }
            sync.stop();
            net.cutAll();
            bridge.stopEvents();
            bridge.shutdown();
            ws.shutdown();
            Thread.sleep(30);
            launch();
        }

        /** How far this device's clock is off (up to a minute and a half of its time either way). */
        long skew;
        private long stamped;

        /**
         * The time this device's clock gives a file it saves. Two devices never the same one: sync
         * takes one size and one millisecond for one file, which people do not manage, but threads
         * started together do.
         */
        synchronized void stamp(File f) {
            long t = System.currentTimeMillis() + skew;
            t = Math.max(t - Math.floorMod(t, 10L), stamped + 10);
            stamped = t;
            f.setLastModified(t + n);
        }

        // -- what people do

        String text(String p) throws Exception {
            File f = ws.resolve(p);
            return f.isFile() ? new String(LocalWorkspace.readAll(f), StandardCharsets.UTF_8) : "";
        }

        void write(String p, String text) throws Exception {
            File f = ws.resolve(p);
            f.getParentFile().mkdirs();
            synchronized (LocalWorkspace.FILES) {
                LocalWorkspace.writeAtomic(f, text.getBytes(StandardCharsets.UTF_8));
                stamp(f);
            }
            sync.requestSoon();
        }

        /** Adds a line to what the file says here, as an editor would. */
        void addLine(String p, String line) throws Exception {
            synchronized (LocalWorkspace.FILES) {
                write(p, text(p) + line + "\n");
            }
        }

        void delete(String p) throws Exception {
            synchronized (LocalWorkspace.FILES) {
                ws.resolve(p).delete();
            }
            sync.requestSoon();
        }

        void draw(String doc, int page, int id) throws Exception {
            File f = new File(docs.dir(), docs.sliceNameOf(doc));
            synchronized (DocumentStateStore.FILES) {
                JSONObject o = f.isFile() ? new JSONObject(new String(LocalWorkspace.readAll(f), StandardCharsets.UTF_8)) : slice(doc);
                float y = page * STRIDE + 20 + id % 780;
                o.getJSONArray("strokes").put(new JSONObject().put("color", id).put("w", 3)
                        .put("samples", new JSONArray().put(pt(30 + id % 500, y)).put(pt(40 + id % 500, y + 5))));
                o.remove("documentPath");
                final String s = "{\"documentPath\":" + JSONObject.quote(doc) + "," + o.toString().substring(1);
                if (ChangedOnlyWriter.write(f, w -> w.write(s), true)) stamp(f);
            }
            sync.requestSoon();
        }

        static JSONArray pt(double x, double y) throws Exception {
            return new JSONArray().put(x).put(y).put(3.0);
        }

        static JSONObject slice(String doc) throws Exception {
            return new JSONObject().put("pageCount", 12).put("strokes", new JSONArray()).put("images", new JSONArray()).put("textFields", new JSONArray());
        }

        // -- chats, as Conversations and SessionPersistence keep them

        void read(File f) throws Exception {
            JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(f), StandardCharsets.UTF_8));
            ChatSession c = new ChatSession(o.getString("id"), o.optString("title"));
            take(c, o);
            chats.put(c.id, c);
        }

        static void take(ChatSession c, JSONObject o) {
            c.log.setLength(0);
            c.log.append(o.optString("log"));
            c.updatedAt = o.optLong("updatedAt");
            c.model = o.has("model") ? o.optString("model", null) : null;
        }

        void save(ChatSession c) throws Exception {
            JSONObject o = new JSONObject().put("id", c.id).put("title", c.title).put("log", c.log.toString()).put("updatedAt", c.updatedAt).put("projectPath", "");
            if (c.model != null) o.put("model", c.model);
            synchronized (DocumentStateStore.FILES) {
                File f = new File(chatsDir(), c.id + ".json");
                if (ChangedOnlyWriter.write(f, w -> w.write(o.toString()))) stamp(f);
            }
            sync.requestSoon();
        }

        void adopt(String name) {
            synchronized (chats) {
                try {
                    synchronized (DocumentStateStore.FILES) {
                        File f = new File(chatsDir(), name);
                        if (!f.isFile()) return;
                        JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(f), StandardCharsets.UTF_8));
                        ChatSession c = chats.get(o.getString("id"));
                        if (c == null) {
                            read(f);
                            return;
                        }
                        String mine = c.log.toString(), theirs = o.optString("log");
                        long updated = o.optLong("updatedAt");
                        switch (ChatSync.decide(mine, c.updatedAt, theirs, updated,
                                ChatSync.sameMeta(c, o.optString("title"), o.optString("projectPath", ""), false, o.has("model") ? o.optString("model") : null, null))) {
                            case SAME:
                                return;
                            case TAKE:
                                take(c, o);
                                return;
                            case SPLIT:
                                ChatSession own = new ChatSession(RemoteSync.splitChatId(c.id, mine), c.title + " (this device)");
                                own.log.append(mine);
                                own.updatedAt = c.updatedAt;
                                if (!chats.containsKey(own.id)) {
                                    chats.put(own.id, own);
                                    save(own);
                                }
                                take(c, o);
                                return;
                            default:
                                if (!theirs.equals(mine)) c.updatedAt = Math.max(c.updatedAt, updated) + 1;
                                save(c);
                        }
                    }
                } catch (Exception e) {
                    looper.crashed = e;
                }
            }
        }

        void say(String id, String line) throws Exception {
            synchronized (chats) {
                // A file sync brought meanwhile is taken in before this one is written (writeChatFiles).
                adopt(id + ".json");
                ChatSession c = chats.computeIfAbsent(id, k -> new ChatSession(k, "Chat"));
                c.log.append(line).append('\n');
                c.updatedAt = System.currentTimeMillis() + skew;
                save(c);
            }
        }

        void model(String id, String m) throws Exception {
            synchronized (chats) {
                adopt(id + ".json");
                ChatSession c = chats.get(id);
                if (c == null) return;
                c.model = m;
                save(c);
            }
        }

        TreeMap<String, String> tree() throws Exception {
            TreeMap<String, String> t = new TreeMap<>();
            files(ws.root().toPath(), "", t);
            files(docs.dir().toPath(), RemoteSync.STATE_PREFIX, t);
            files(chatsDir().toPath(), RemoteSync.CHAT_PREFIX, t);
            t.remove(RemoteSync.STATE_PREFIX + "index.json");
            return t;
        }
    }

    static void files(Path dir, String prefix, Map<String, String> out) throws Exception {
        if (!Files.isDirectory(dir)) return;
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p)) continue;
                String rel = prefix + dir.relativize(p);
                String name = p.getFileName().toString();
                if (name.endsWith(".tmp")) continue;
                if (rel.startsWith(".") && !rel.startsWith(".inkside/doc_states/") && !rel.startsWith(".inkside/chats/")) continue;
                out.put(rel, new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            }
        } catch (java.io.UncheckedIOException | java.nio.file.NoSuchFileException e) {
            out.put("(changing)", "" + System.nanoTime());
        }
    }

    static TreeMap<String, String> hostTree() throws Exception {
        TreeMap<String, String> t = new TreeMap<>();
        files(hostWs, "", t);
        return t;
    }

    // ---- the run --------------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        System.setProperty("sun.net.http.retryPost", "false");
        long seed = Long.getLong("seed", 1);
        int seconds = Integer.getInteger("seconds", 25), count = Integer.getInteger("devices", 3);
        String chaos = System.getProperty("chaos", "heavy");
        hostSrc = System.getProperty("host");
        Looper.speed = SPEED;
        root = Files.createTempDirectory("inkside-sim-").toRealPath();
        hostWs = Files.createDirectories(root.resolve("host"));
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            hostPort = s.getLocalPort();
        }
        System.out.printf("sync simulation: %d devices, %s network, %d s at %.0fx, seed %d%n", count, chaos, seconds, SPEED, seed);
        Files.createDirectories(hostWs.resolve("shared"));
        for (int d = 0; d < 2; d++) Files.write(hostWs.resolve("shared/doc" + d + ".pdf"), new byte[]{1, 2, 3});
        for (int i = 0; i < 300; i++) Files.write(Files.createDirectories(hostWs.resolve("lib/" + i % 10)).resolve("f" + i + ".md"), ("file " + i).getBytes());
        System.setProperty("ws", hostWs.toString());
        startHost();
        List<Device> devs = new ArrayList<>();
        for (int i = 0; i < count; i++) devs.add(new Device(i, seed));
        // The documents have to be there before anyone draws in them.
        waitFor("the first sync", 30, () -> same(devs) == null);

        Set<String> lines = Collections.synchronizedSet(new LinkedHashSet<>()), chatLines = Collections.synchronizedSet(new LinkedHashSet<>());
        Set<Integer> strokes = Collections.synchronizedSet(new LinkedHashSet<>());
        Map<String, String> own = Collections.synchronizedMap(new TreeMap<>());
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        List<Thread> people = new ArrayList<>();
        final Throwable[] broke = {null};
        java.util.concurrent.atomic.AtomicInteger ops = new java.util.concurrent.atomic.AtomicInteger();
        for (Device d : devs) people.add(run(broke, () -> {
            for (int i = 0; System.nanoTime() < end; i++) {
                ops.incrementAndGet();
                String tag = "d" + d.n + "-" + i;
                switch (d.rnd.nextInt(12)) {
                    case 0: case 1: case 2: {
                        String p = "own" + d.n + "/n" + d.rnd.nextInt(6) + ".md";
                        String t = tag + " " + "x".repeat(d.rnd.nextInt(3000));
                        d.write(p, t);
                        own.put(p, t);
                        break;
                    }
                    case 3: {
                        String p = "own" + d.n + "/n" + d.rnd.nextInt(6) + ".md";
                        d.delete(p);
                        own.put(p, "");
                        break;
                    }
                    case 4: case 5:
                        lines.add(tag);
                        d.addLine("shared/s" + d.rnd.nextInt(2) + ".md", tag);
                        break;
                    case 6: case 7: case 8: {
                        // Everyone on pages of their own: such copies merge without asking.
                        int id = (d.n + 1) * 1_000_000 + i;
                        strokes.add(id);
                        d.draw("shared/doc" + d.rnd.nextInt(2) + ".pdf", d.n * 3 + d.rnd.nextInt(3), id);
                        break;
                    }
                    case 9: {
                        chatLines.add(tag);
                        d.say("chat" + d.rnd.nextInt(3), tag);
                        break;
                    }
                    case 10:
                        d.model("chat" + d.rnd.nextInt(3), d.rnd.nextBoolean() ? "model-" + d.n : null);
                        break;
                    default:
                        if (!chaos.equals("none") && d.rnd.nextInt(6) == 0) d.kill();
                }
                Thread.sleep(d.rnd.nextInt(8) == 0 ? 400 : 10 + d.rnd.nextInt(60));
            }
        }));
        // The agent on the computer writes files of its own, and into the shared ones' neighbours.
        Random hr = new Random(seed * 7);
        people.add(run(broke, () -> {
            for (int i = 0; System.nanoTime() < end; i++) {
                String t = "agent " + i;
                String p = "agent/a" + hr.nextInt(5) + ".md";
                Files.createDirectories(hostWs.resolve("agent"));
                Path tmp = hostWs.resolve(p + ".tmp");
                Files.write(tmp, t.getBytes());
                Files.move(tmp, hostWs.resolve(p), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                own.put(p, t);
                Thread.sleep(100 + hr.nextInt(300));
            }
        }));
        int hostKills = 0;
        if (!chaos.equals("none")) {
            Random cr = new Random(seed * 17);
            boolean heavy = chaos.equals("heavy");
            long nextKill = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < end) {
                Thread.sleep(150 + cr.nextInt(500));
                ChaosProxy.Net[] all = ChaosProxy.Net.values();
                for (Device d : devs) if (cr.nextInt(2) == 0) d.net.set(heavy || cr.nextInt(3) == 0 ? all[cr.nextInt(all.length)] : ChaosProxy.Net.GOOD);
                if (heavy && System.nanoTime() > nextKill) {
                    host.destroyForcibly().waitFor();
                    hostKills++;
                    Thread.sleep(cr.nextInt(1000));
                    startHost();
                    nextKill = System.nanoTime() + TimeUnit.SECONDS.toNanos(6 + cr.nextInt(6));
                }
            }
        }
        for (Thread t : people) t.join();
        check("everyone could do what they wanted throughout", broke[0] == null, broke[0] + "");
        if (broke[0] != null) broke[0].printStackTrace(System.out);

        // ---- quiet: a good connection, nobody touches anything
        for (Device d : devs) d.net.set(ChaosProxy.Net.GOOD);
        long q0 = System.nanoTime();
        boolean agreed = waitFor("everything agreeing", 60, () -> same(devs) == null);
        double took = (System.nanoTime() - q0) / 1e9 * SPEED;
        long broken = 0, bytes = 0;
        int kills = 0;
        for (Device d : devs) {
            broken += d.net.broken.get();
            bytes += d.net.up.get() + d.net.down.get();
            kills += d.kills;
        }
        System.out.printf("  %d actions, %d connections broken, %d app kills, %d host kills, %.1f MB moved%n", ops.get(), broken, kills, hostKills, bytes / 1e6);
        check("every device and the computer hold the same files", agreed, agreed ? String.format("%.0f s after the network came back, device time", took) : same(devs) + statuses(devs));

        TreeMap<String, String> t = hostTree();
        StringBuilder wrong = new StringBuilder();
        for (Map.Entry<String, String> e : own.entrySet()) {
            String have = t.getOrDefault(e.getKey(), "");
            if (!have.equals(e.getValue())) wrong.append(e.getKey()).append(": has \"").append(cut(have)).append("\" not \"").append(cut(e.getValue())).append("\"; ");
        }
        check("each file only one person writes is as they left it (" + own.size() + ")", wrong.length() == 0, wrong.toString());
        StringBuilder all = new StringBuilder(), chats = new StringBuilder();
        int copies = 0, ownCopies = 0;
        Set<String> contents = new HashSet<>();
        int twice = 0;
        for (Map.Entry<String, String> e : t.entrySet()) {
            String p = e.getKey();
            if (p.startsWith("shared/") && p.endsWith(".md")) all.append(e.getValue());
            if (p.startsWith(RemoteSync.CHAT_PREFIX)) chats.append('\n').append(new JSONObject(e.getValue()).optString("log"));
            if (p.contains("(conflict")) {
                copies++;
                if (!p.startsWith("shared/")) ownCopies++;
                if (!contents.add(p.replaceAll(" \\(conflict.*", "") + e.getValue())) twice++;
            }
        }
        Set<String> haveLines = new HashSet<>(Arrays.asList(all.toString().split("\n"))), haveChat = new HashSet<>(Arrays.asList(chats.toString().split("\n")));
        List<String> lost = new ArrayList<>(lines);
        lost.removeAll(haveLines);
        check("no line written in a shared file is lost (" + lines.size() + ")", lost.isEmpty(), lost + "");
        lost = new ArrayList<>(chatLines);
        lost.removeAll(haveChat);
        check("no chat message is lost (" + chatLines.size() + ")", lost.isEmpty(), lost + "");
        Set<Integer> have = new HashSet<>();
        for (Map.Entry<String, String> e : t.entrySet()) {
            if (!e.getKey().startsWith(RemoteSync.STATE_PREFIX)) continue;
            JSONArray s = new JSONObject(e.getValue()).getJSONArray("strokes");
            for (int i = 0; i < s.length(); i++) have.add(s.getJSONObject(i).getInt("color"));
        }
        List<Integer> gone = new ArrayList<>(strokes);
        gone.removeAll(have);
        check("no stroke is lost (" + strokes.size() + ")", gone.isEmpty(), gone.size() + " lost " + gone.subList(0, Math.min(8, gone.size())));
        check("no conflict copy of a file only one person writes", ownCopies == 0, ownCopies + "");
        check("no conflict is kept twice", twice == 0, twice + " of " + copies + " copies");
        StringBuilder crashed = new StringBuilder();
        for (Device d : devs) if (d.looper.crashed != null) crashed.append(d.looper.crashed).append("; ");
        check("no app crashed", crashed.length() == 0, crashed.toString());

        // ---- still: once agreed, no file travels any more
        Thread.sleep((long) (20_000 / SPEED) + 500);
        long before = 0, after = 0, bytesBefore = 0, bytesAfter = 0;
        for (Device d : devs) {
            before += d.net.transfers.get();
            bytesBefore += d.net.up.get() + d.net.down.get();
        }
        double still = 120;
        Thread.sleep((long) (still * 1000 / SPEED));
        int loops = 0;
        for (Device d : devs) {
            after += d.net.transfers.get();
            bytesAfter += d.net.up.get() + d.net.down.get();
            loops = Math.max(loops, d.net.openNow());
        }
        check("two quiet minutes move no file", after == before, (after - before) + " transfers, " + (bytesAfter - bytesBefore) / 1000 + " KB of asking");

        // ---- pausing and resuming quickly leaves one push connection, and the app still answers
        Device d = devs.get(0);
        BridgeClient.EventsListener nothing = new BridgeClient.EventsListener() {
            @Override public void onEventsConnected() {}
            @Override public void onFilesChanged(List<String> dirs) {}
            @Override public void onFilesChanged() {}
            @Override public void onCanvasBatch(String id, JSONArray c) {}
            @Override public void onEventsError(String m) {}
        };
        for (int i = 0; i < 25; i++) {
            // Desktop Java waits for the reader in disconnect(); Android's closes the socket at once.
            d.net.cutAll();
            d.bridge.stopEvents();
            Thread.sleep(d.rnd.nextInt(20));
            d.bridge.startEvents(nothing);
            Thread.sleep(d.rnd.nextInt(20));
        }
        Thread.sleep(3000);
        int pushes = 0;
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            for (StackTraceElement s : e.getValue()) if (s.getMethodName().equals("eventsLoop")) {
                pushes++;
                break;
            }
        }
        check("25 quick pauses leave one push loop per device", pushes == count, pushes + " loops for " + count + " devices");
        for (Device x : devs) x.sync.stop();
        host.destroyForcibly();
        if (failed == 0) deleteTree(root);
        else System.out.println("  kept for a look: " + root);
        System.out.println(failed == 0 ? "all ok" : failed + " failed (seed " + seed + ")");
        System.exit(failed == 0 ? 0 : 1);
    }

    static String cut(String s) {
        return s.substring(0, Math.min(16, s.length()));
    }

    static String statuses(List<Device> devs) {
        StringBuilder b = new StringBuilder();
        for (Device d : devs) b.append(" | dev").append(d.n).append(": ").append(d.status);
        return b.toString();
    }

    /** The first difference between the computer and a device, or null. */
    static String same(List<Device> devs) throws Exception {
        TreeMap<String, String> h = hostTree();
        for (Device d : devs) {
            TreeMap<String, String> t = d.tree();
            Set<String> all = new TreeSet<>(h.keySet());
            all.addAll(t.keySet());
            for (String p : all) if (!Objects.equals(h.get(p), t.get(p))) return "dev" + d.n + " differs at " + p + (h.get(p) == null ? " (not on the computer)" : t.get(p) == null ? " (not here)" : "");
        }
        return null;
    }

    interface Cond {
        boolean ok() throws Exception;
    }

    static boolean waitFor(String what, int seconds, Cond c) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < end) {
            if (c.ok()) {
                Thread.sleep(200);
                if (c.ok()) return true;
            }
            Thread.sleep(100);
        }
        System.out.println("  gave up waiting for " + what);
        return false;
    }

    static Thread run(Throwable[] broke, ChaosProxy.Job j) {
        Thread t = new Thread(() -> {
            try {
                j.run();
            } catch (Throwable e) {
                broke[0] = e;
            }
        });
        t.start();
        return t;
    }

    static void deleteTree(Path p) throws Exception {
        try (java.util.stream.Stream<Path> s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(x -> x.toFile().delete());
        } catch (java.io.UncheckedIOException ignored) {
        }
    }
}
