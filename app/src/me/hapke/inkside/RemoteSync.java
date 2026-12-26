package me.hapke.inkside;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the tablet's workspace and the connected computer's workspace the same.
 *
 * <p>The tablet is always the working copy (everything the app shows is read from it, so it
 * works offline); the computer is where the agent and scripts run, so it needs the same
 * files. A pass compares three things per file: what the tablet has, what the computer has
 * and what both had after the last pass ({@code sync_state.json}). Only one side changed →
 * copy it over. Deleted on one side and untouched on the other → delete it there too (it
 * goes to that side's trash). Changed on both sides → the newer one wins and the other is
 * kept next to it as "name (conflict).ext". Timestamps are copied with the content, so a
 * copy is never mistaken for an edit.
 *
 * <p>Each document's handwriting, text and pages (a slice file under {@code doc_states/}) travels
 * the same way, as {@code .inkside/doc_states/<name>} on the computer, so another tablet gets the
 * ink with the document. When both copies changed they are merged page by page ({@link SyncMerge},
 * against the copy both last agreed on, kept in {@code sync_base/}): what only one side changed is
 * taken, and a page both changed is a conflict the canvas shows side by side until one version is
 * chosen. A document with such pages is not sent until then. When a merge is not possible the
 * newer copy wins (one with ink always beats an empty one). A copy from the computer that is
 * older than the tablet's is never taken over it. Whichever copy is replaced is kept: the
 * tablet's in {@code sync_backups/}, the computer's in its trash. Undo history stays on the tablet.
 * Empty folders are not mirrored.
 */
final class RemoteSync {
    interface Listener {
        /** Main thread. {@code text} is what Settings shows; {@code busy} while a pass runs. */
        void onSyncStatus(String text, boolean busy, boolean error);

        /** Main thread: how far the running pass is. {@code busy} false when it ended. */
        default void onSyncProgress(int done, int total, boolean busy) {}

        /** Main thread: a pass changed files on the tablet (pulled, deleted), so views should reload. */
        default void onLocalFilesChanged() {}

        /** Main thread: ink or chat files were pulled or removed (full mirrored paths). */
        default void onStateFilesChanged(List<String> pulled, List<String> deleted) {}

        /** Main thread, after the pass: files the computer moved (old path → new), now moved here too. */
        default void onFilesMoved(Map<String, String> moves) {}
    }

    private static final long DEBOUNCE_MS = 1500L;
    /** How often a live tablet asks the computer what changed. */
    private static final long POLL_MS = 8_000L;
    /**
     * Files bigger than this are not synced (the host has the same limit, SYNC_MAX_BYTES). A long
     * document's handwriting passes 25 MB (lang.pdf, 74 pages: 29 MB) and was left out without a
     * word while the status said "Up to date"; such files are now named in the status instead.
     */
    static final long MAX_BYTES = 64_000_000L;
    /**
     * What the current pass left out for being over {@link #MAX_BYTES} on either side: named in
     * the status, and their paths are not synced at all. Leaving such a file out of one side's
     * list made it look deleted there, and the pass deleted it on the other side (2026-11-09:
     * the lang.pdf ink, once past 25 MB on the tablet, was deleted on the computer).
     */
    private final List<String> tooBig = new ArrayList<>();
    private final Set<String> tooBigPaths = new HashSet<>();
    private static final int BACKUPS_PER_FILE = 5;
    /**
     * A big file (a page full of handwriting is ~10MB) is pushed at most this often while
     * it keeps changing. Each upload took 8-16s, and with a save after every stroke and a
     * pass every 8s the tablet was uploading the same document non-stop while writing.
     */
    private static final long BIG_BYTES = 1_000_000L;
    private static final long BIG_PUSH_GAP_MS = 60_000L;
    private static final Set<String> SKIP_DIRS = new HashSet<>(java.util.Arrays.asList(
            "node_modules", "__pycache__", "venv", "env", "dist", "build"));

    /** What both sides looked like after the last pass. */
    private static final class Base {
        final long size;
        final long localMtime;
        final long remoteMtime;

        Base(long size, long localMtime, long remoteMtime) {
            this.size = size;
            this.localMtime = localMtime;
            this.remoteMtime = remoteMtime;
        }
    }

    private static final class Entry {
        final long size;
        final long mtime;

        Entry(long size, long mtime) {
            this.size = size;
            this.mtime = mtime;
        }
    }

    static final String STATE_PREFIX = ".inkside/doc_states/";
    static final String CHAT_PREFIX = ".inkside/chats/";

    private final DocumentStateStore docs;
    private final File chatsDir;
    private final LocalWorkspace local;
    private final BridgeClient bridge;
    private final File stateFile;
    /** Ink and chat files a pull replaced, newest {@link #BACKUPS_PER_FILE} per file. */
    private final File backupDir;
    /** Each document's ink as both sides last agreed on it: the base a merge compares against. */
    private final File syncBaseDir;
    /** Documents (their paths) held back this pass because they have pages to settle. */
    private final List<String> held = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Pools.create("remote-sync", 1);
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean again = new AtomicBoolean();
    private final List<Runnable> waiters = Collections.synchronizedList(new ArrayList<>());
    private Map<String, Base> base = new HashMap<>();
    private final List<String> pulledState = new ArrayList<>();
    private final List<String> deletedState = new ArrayList<>();
    private Listener listener;
    private boolean started;
    private boolean live = true;
    private long lastOk;
    /** Deletes the last pass left out because they looked like a missing folder, not an edit. */
    private int deletesHeld;

    private final Runnable debounced = () -> run();
    /** When each big file was last pushed (elapsed realtime), for the throttle. */
    private final java.util.Map<String, Long> bigPushedAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** The next pass pushes big files whatever the throttle says (Sync now, leaving the app). */
    private final AtomicBoolean pushAllNext = new AtomicBoolean();
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!started || !live) return;
            RemoteSync.this.run();
            main.postDelayed(this, pollGap(failedPasses));
        }
    };

    /** Passes that failed in a row (the computer is off, say). */
    private volatile int failedPasses;

    /** Every 8 s; up to a minute while passes fail. Changes here and events there sync at once anyway. */
    static long pollGap(int failed) {
        return Math.min(60_000L, POLL_MS << Math.min(3, Math.max(0, failed - 1)));
    }

    /** A path that could not be synced, and when to try it again (elapsed realtime). */
    static final class Failure {
        final int times;
        final long retryAt;
        final String message;

        private Failure(int times, long retryAt, String message) {
            this.times = times;
            this.retryAt = retryAt;
            this.message = message;
        }

        /** 15 s, 30 s, 1 min … 15 min. */
        static Failure after(Failure before, String message, long now) {
            int n = before == null ? 1 : before.times + 1;
            return new Failure(n, now + Math.min(900_000L, 15_000L << Math.min(6, n - 1)), message);
        }
    }

    private final Map<String, Failure> failures = new HashMap<>();
    private String lastProblem = "";

    /** The connection failed, not this one file. */
    static boolean linkFailed(Throwable e) {
        return e instanceof java.net.SocketException || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.UnknownHostException || e instanceof javax.net.ssl.SSLException;
    }

    RemoteSync(LocalWorkspace local, BridgeClient bridge, File profileDir, DocumentStateStore docs, File chatsDir) {
        this.docs = docs;
        this.chatsDir = chatsDir;
        this.local = local;
        this.bridge = bridge;
        this.stateFile = new File(profileDir, "sync_state.json");
        this.backupDir = new File(profileDir, "sync_backups");
        this.syncBaseDir = new File(profileDir, "sync_base");
    }

    void setListener(Listener l) {
        listener = l;
    }

    /**
     * Live: a pass shortly after each change and every few seconds for what changed on the
     * computer. Not live: nothing runs by itself, only {@link #syncNow}.
     */
    void setLive(boolean on) {
        live = on;
        main.removeCallbacks(debounced);
        main.removeCallbacks(poll);
        if (!started) return;
        if (on) {
            main.post(poll);
        } else {
            status("Live sync is off — tap Sync now to sync", false, false);
        }
    }

    /** Begin syncing: a pass now, one after each change, and one now and then (when live). */
    void start() {
        if (started) return;
        started = true;
        local.onChanged = this::requestSoon;
        loadState();
        setLive(live);
    }

    void stop() {
        started = false;
        local.onChanged = null;
        main.removeCallbacks(debounced);
        main.removeCallbacks(poll);
        worker.shutdownNow();
    }

    /** Something changed on the tablet: sync shortly (changes in a burst go together). */
    void requestSoon() {
        if (!started || !live) return;
        main.removeCallbacks(debounced);
        main.postDelayed(debounced, DEBOUNCE_MS);
    }

    /** The computer says something changed: sync almost at once (it coalesced the burst). */
    void requestNow() {
        if (!started || !live) return;
        main.removeCallbacks(debounced);
        main.postDelayed(debounced, 150L);
    }

    /**
     * The app is leaving the screen: the next pass (after the save that is under way)
     * pushes everything that changed, big files included.
     */
    void flushSoon() {
        pushAllNext.set(true);
        requestSoon();
    }

    /** Runs a pass now; {@code done} (main thread) follows once the tablet and computer agree, or it failed. */
    void syncNow(Runnable done) {
        pushAllNext.set(true);
        if (done != null) waiters.add(done);
        main.removeCallbacks(debounced);
        run();
    }

    long lastSuccessMs() {
        return lastOk;
    }

    private void run() {
        if (!started) return;
        if (!running.compareAndSet(false, true)) {
            again.set(true);
            return;
        }
        try {
            worker.execute(this::pass);
        } catch (Exception e) {
            running.set(false);
        }
    }

    private void progress(int done, int total, boolean busy) {
        main.post(() -> {
            if (listener != null) listener.onSyncProgress(done, total, busy);
        });
    }

    private void status(String text, boolean busy, boolean error) {
        main.post(() -> {
            if (listener != null) listener.onSyncStatus(text, busy, error);
        });
    }

    // ---- one pass ---------------------------------------------------------------------

    private void pass() {
        boolean failed = false;
        try {
            tooBig.clear();
            tooBigPaths.clear();
            Map<String, Entry> remote = new HashMap<>();
            for (BridgeClient.RemoteFile f : bridge.syncManifestSync()) {
                if (!wanted(f.path, false)) continue;
                if (f.tooLarge || f.size > MAX_BYTES) {
                    tooBigPaths.add(f.path);
                    tooBig.add(f.path + " on the computer (" + megabytes(f.size) + ")");
                    continue;
                }
                remote.put(f.path, new Entry(f.size, f.mtimeMs));
            }
            Map<String, Entry> here = new HashMap<>();
            if (!local.root().isDirectory()) throw new java.io.IOException("the workspace on this device cannot be read");
            walk(local.root(), "", here);
            if (docs != null) {
                File[] slices = listState(docs.dir(), STATE_PREFIX);
                if (slices != null) {
                    for (File f : slices) {
                        String n = f.getName();
                        if (!f.isFile() || !n.endsWith(".json") || n.equals("index.json")) continue;
                        if (f.length() > MAX_BYTES) {
                            String doc = DocumentStateStore.peekDocumentPath(f);
                            tooBig.add("the handwriting in " + (doc != null ? doc : n) + " (" + megabytes(f.length()) + ")");
                            tooBigPaths.add(STATE_PREFIX + n);
                            continue;
                        }
                        here.put(STATE_PREFIX + n, new Entry(f.length(), f.lastModified()));
                    }
                }
            }
            File[] chatFiles = chatsDir != null ? listState(chatsDir, CHAT_PREFIX) : null;
            if (chatFiles != null) {
                for (File f : chatFiles) {
                    String n = f.getName();
                    if (!f.isFile() || !n.endsWith(".json")) continue;
                    if (f.length() > MAX_BYTES) {
                        tooBig.add("a chat (" + megabytes(f.length()) + ")");
                        tooBigPaths.add(CHAT_PREFIX + n);
                        continue;
                    }
                    here.put(CHAT_PREFIX + n, new Entry(f.length(), f.lastModified()));
                }
            }
            pulledState.clear();
            deletedState.clear();

            settleSent(remote);
            Set<String> paths = new HashSet<>(remote.keySet());
            paths.addAll(here.keySet());
            paths.addAll(base.keySet());
            List<String> ordered = new ArrayList<>(paths);
            Collections.sort(ordered);

            int total = 0;
            boolean touchedLocal = false;
            List<String[]> plan = new ArrayList<>();
            held.clear();
            for (String p : ordered) {
                // Too big on one side: neither copy is touched and what was synced is kept.
                if (tooBigPaths.contains(p)) continue;
                String action = decide(p, here.get(p), remote.get(p), base.get(p));
                if (p.startsWith(STATE_PREFIX) && here.get(p) != null) {
                    File f = stateFile(p);
                    // Pages still to settle: nothing goes either way until they are.
                    if (action != null && SyncMerge.hasConflicts(f)) {
                        held.add(documentPathOf(f, p));
                        continue;
                    }
                    // In step since before bases were kept: start one now.
                    if (action == null && base.get(p) != null && !baseFile(p).isFile()) {
                        try {
                            saveBase(p, readLocalAsSeen(p, here.get(p)), base.get(p).remoteMtime);
                        } catch (ChangedHere ignored) {
                            // Written in just now: what is there is not what the computer has.
                        }
                    }
                }
                if (action != null) plan.add(new String[]{p, action});
            }
            // Moved on the computer: gone at one path, the same size and time at a new one. The
            // document's ink follows it (after the pass, once the new file is here) instead of
            // being deleted with the old path.
            final Map<String, String> moves = movesOnComputer(plan, remote);
            if (!moves.isEmpty() && docs != null) {
                final Set<String> oldSlices = new HashSet<>();
                final java.util.concurrent.CountDownLatch named = new java.util.concurrent.CountDownLatch(1);
                main.post(() -> {
                    for (String from : moves.keySet()) oldSlices.add(STATE_PREFIX + docs.sliceNameOf(from));
                    named.countDown();
                });
                boolean ok = named.await(5, java.util.concurrent.TimeUnit.SECONDS);
                for (java.util.Iterator<String[]> it = plan.iterator(); it.hasNext(); ) {
                    String[] step = it.next();
                    // Without the names, no ink is deleted this pass at all.
                    if (step[1].equals("deleteLocal") && step[0].startsWith(STATE_PREFIX)
                            && (!ok || oldSlices.contains(step[0]))) it.remove();
                }
            }
            // A pass that would delete most of what was synced means the other side is not
            // showing its files (wrong folder, a disk that did not mount). Only deletes whose
            // whole top folder is gone over there count: a folder removed inside a project that
            // is still there (a cleaned-up data folder of 2000 files) is a real deletion.
            Set<String> remoteTops = topFolders(remote.keySet());
            Set<String> hereTops = topFolders(here.keySet());
            int deletes = 0, unexplained = 0;
            for (String[] step : plan) {
                if (!step[1].startsWith("delete")) continue;
                deletes++;
                Set<String> survivors = step[1].equals("deleteLocal") ? remoteTops : hereTops;
                if (!survivors.contains(topFolder(step[0]))) unexplained++;
            }
            // An empty computer workspace that had files is the same, however few they were.
            if ((unexplained > 20 && unexplained > base.size() / 2) || (deletes > 0 && remote.isEmpty())) {
                // The deletes wait; everything else (ink, chats, edits) still goes both ways.
                for (java.util.Iterator<String[]> it = plan.iterator(); it.hasNext(); ) {
                    if (it.next()[1].startsWith("delete")) it.remove();
                }
                deletesHeld = deletes;
            } else {
                deletesHeld = 0;
            }
            // Big files pushed a moment ago wait, unless this pass has to send everything.
            boolean pushAll = pushAllNext.getAndSet(false);
            long now = android.os.SystemClock.elapsedRealtime();
            long nextDue = Long.MAX_VALUE;
            for (java.util.Iterator<String[]> it = plan.iterator(); it.hasNext() && !pushAll; ) {
                String[] step = it.next();
                Entry l = here.get(step[0]);
                if (!step[1].equals("push") || l == null || l.size < BIG_BYTES) continue;
                Long at = bigPushedAt.get(step[0]);
                if (at != null && now - at < BIG_PUSH_GAP_MS) {
                    nextDue = Math.min(nextDue, at + BIG_PUSH_GAP_MS - now);
                    it.remove();
                }
            }
            if (nextDue != Long.MAX_VALUE) {
                final long wait = nextDue + 500L;
                main.post(() -> {
                    main.removeCallbacks(debounced);
                    main.postDelayed(debounced, wait);
                });
            }
            // What failed lately waits longer each time (a file the computer will not take was sent
            // again every few seconds, however big), unless the user asks for a sync.
            if (pushAll) failures.clear();
            failures.keySet().retainAll(paths);
            int waiting = 0;
            for (java.util.Iterator<String[]> it = plan.iterator(); it.hasNext(); ) {
                Failure f = failures.get(it.next()[0]);
                if (f == null || now >= f.retryAt) continue;
                it.remove();
                waiting++;
                lastProblem = f.message;
            }
            total = plan.size();
            int done = 0, linkFailures = 0;
            if (total > 0) progress(0, total, true);
            for (String[] step : plan) {
                if (!started) return;
                progress(done, total, true);
                status("Syncing " + describe(step[0], here.get(step[0]), remote.get(step[0]))
                        + (total > 1 ? " (" + (done + 1) + " of " + total + ")" : ""), true, false);
                try {
                    apply(step[0], step[1], here.get(step[0]), remote.get(step[0]));
                    failures.remove(step[0]);
                    linkFailures = 0;
                    if (!step[1].equals("push") && !step[1].equals("deleteRemote")
                            && !step[1].equals("adopt") && !step[1].equals("forget")) touchedLocal = true;
                } catch (ChangedHere | BridgeClient.ChangedOnComputer e) {
                    // Written on one side while this pass ran: the next pass weighs it against
                    // the other copy, with both as they are now.
                    android.util.Log.i("inkside-sync", e.getMessage());
                    again.set(true);
                } catch (Exception | OutOfMemoryError e) {
                    // A big document's ink can run a phone out of memory; that is an error to
                    // show, not one to lose (an Error is not an Exception).
                    failed = true;
                    String why = e instanceof OutOfMemoryError ? "not enough memory"
                            : e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    android.util.Log.w("inkside-sync", "could not sync " + step[0] + " (" + step[1] + "): " + why, e);
                    String shown = "Could not sync " + describe(step[0], here.get(step[0]), remote.get(step[0])) + ": " + why;
                    status(shown, false, true);
                    if (linkFailed(e)) {
                        // The computer is out of reach: the rest would each wait for their timeout
                        // (a thousand files, hours). The next pass goes on from here.
                        if (++linkFailures >= 2) break;
                    } else {
                        failures.put(step[0], Failure.after(failures.get(step[0]), shown, now));
                    }
                }
                done++;
                if (done % 25 == 0) saveState();
            }
            // The record only changes when a step ran (apply() is the only writer). Rewriting
            // and fsyncing it (~340 KB) on every idle 8 s poll was ~3.6 GB of flash a day and
            // a burst of garbage each time.
            if (total > 0) saveState();
            if (!pulledState.isEmpty() || !deletedState.isEmpty()) {
                final List<String> pulled = new ArrayList<>(pulledState);
                final List<String> gone = new ArrayList<>(deletedState);
                main.post(() -> {
                    if (listener != null) listener.onStateFilesChanged(pulled, gone);
                });
            }
            if (touchedLocal) main.post(() -> {
                if (listener != null) listener.onLocalFilesChanged();
            });
            if (!moves.isEmpty()) main.post(() -> {
                if (listener != null) listener.onFilesMoved(moves);
            });
            if (!failed && waiting > 0) {
                status(lastProblem + " (tried again later)", false, true);
                failed = true;
            }
            if (!failed) {
                lastOk = System.currentTimeMillis();
                if (deletesHeld > 0) {
                    status("Not deleting " + deletesHeld + " files: whole folders are missing on one side. "
                            + "Check that the computer's workspace is the right folder.", false, true);
                } else if (!held.isEmpty()) {
                    status("Changed on both devices: open " + String.join(", ", held)
                            + " and choose a version of each page to sync it", false, true);
                } else if (!tooBig.isEmpty()) {
                    status("Too large to sync (over " + megabytes(MAX_BYTES) + "): " + String.join(", ", tooBig),
                            false, true);
                } else {
                    status(total == 0 ? "Up to date" : "Synced " + total + (total == 1 ? " change" : " changes"),
                            false, false);
                }
            }
        } catch (Exception e) {
            failed = true;
            status("Not synced: " + (e.getMessage() != null ? e.getMessage() : "no answer from the computer"),
                    false, true);
        } finally {
            failedPasses = failed ? failedPasses + 1 : 0;
            running.set(false);
            progress(0, 0, false);
            final List<Runnable> toRun;
            synchronized (waiters) {
                toRun = new ArrayList<>(waiters);
                waiters.clear();
            }
            main.post(() -> {
                for (Runnable r : toRun) r.run();
            });
            if (again.getAndSet(false) && started && live) main.post(this::requestSoon);
        }
    }

    /**
     * Files the computer moved: deleted there at one path (unchanged here), new there at another
     * with the old copy's size and time (a move keeps both). Only one-to-one matches count.
     */
    private Map<String, String> movesOnComputer(List<String[]> plan, Map<String, Entry> remote) {
        Map<String, List<String>> gone = new HashMap<>();
        Map<String, List<String>> arrived = new HashMap<>();
        for (String[] step : plan) {
            if (isState(step[0])) continue;
            if (step[1].equals("deleteLocal")) {
                Base b = base.get(step[0]);
                if (b != null) gone.computeIfAbsent(b.size + "@" + b.remoteMtime, k -> new ArrayList<>()).add(step[0]);
            } else if (step[1].equals("pull") && base.get(step[0]) == null) {
                Entry r = remote.get(step[0]);
                if (r != null) arrived.computeIfAbsent(r.size + "@" + r.mtime, k -> new ArrayList<>()).add(step[0]);
            }
        }
        Map<String, String> moves = new HashMap<>();
        for (Map.Entry<String, List<String>> e : gone.entrySet()) {
            List<String> to = arrived.get(e.getKey());
            if (e.getValue().size() == 1 && to != null && to.size() == 1) moves.put(e.getValue().get(0), to.get(0));
        }
        return moves;
    }

    /** A path's first folder ("" for a file at the top). */
    private static String topFolder(String p) {
        int slash = p.indexOf('/');
        return slash < 0 ? "" : p.substring(0, slash);
    }

    private static Set<String> topFolders(Set<String> paths) {
        Set<String> tops = new HashSet<>();
        for (String p : paths) tops.add(topFolder(p));
        return tops;
    }

    /** A path as the person would name it: a file by its name, ink and chats by what they are. */
    private static String describe(String p, Entry l, Entry r) {
        long size = Math.max(l != null ? l.size : 0, r != null ? r.size : 0);
        String mb = size >= 1_000_000L ? String.format(java.util.Locale.ROOT, " (%.1f MB)", size / 1e6) : "";
        if (p.startsWith(STATE_PREFIX)) return "handwriting" + mb;
        if (p.startsWith(CHAT_PREFIX)) return "a chat" + mb;
        return p.substring(p.lastIndexOf('/') + 1) + mb;
    }

    /**
     * What to do about one path, or null for nothing. Actions: push, pull, deleteRemote,
     * deleteLocal, adopt (both already agree: only remember it), conflict, forget.
     */
    private String decide(String p, Entry l, Entry r, Base b) {
        if (l == null && r == null) return b != null ? "forget" : null;
        if (r == null) {
            if (b != null && !localChanged(l, b)) return "deleteLocal";
            return "push";
        }
        if (l == null) {
            if (b != null && !remoteChanged(r, b)) return "deleteRemote";
            return "pull";
        }
        if (b == null) {
            // Never seen together: the same only when size and time agree. Otherwise the
            // contents are compared (conflict), so two different files of one size are not
            // taken for one.
            return l.size == r.size && l.mtime == r.mtime ? "adopt" : "conflict";
        }
        boolean lc = localChanged(l, b), rc = remoteChanged(r, b);
        if (lc && rc) return l.size == r.size && l.mtime == r.mtime ? "adopt" : "conflict";
        if (lc) return "push";
        // The computer's ink changed, but to something older than what is here: another device
        // sent a stale copy. Taking it would throw away the later handwriting here, so the two
        // are weighed as a conflict (where the newer wins) instead.
        if (rc) return isState(p) && r.mtime < l.mtime ? "conflict" : "pull";
        return null;
    }

    private static boolean localChanged(Entry l, Base b) {
        return l.size != b.size || l.mtime != b.localMtime;
    }

    private static boolean remoteChanged(Entry r, Base b) {
        return r.size != b.size || r.mtime != b.remoteMtime;
    }

    private static boolean isState(String p) {
        return p.startsWith(STATE_PREFIX) || p.startsWith(CHAT_PREFIX);
    }

    /** The tablet's file for a mirrored state path (a document's ink or a chat). */
    private File stateFile(String p) {
        if (p.startsWith(CHAT_PREFIX)) return new File(chatsDir, p.substring(CHAT_PREFIX.length()));
        return new File(docs.dir(), p.substring(STATE_PREFIX.length()));
    }

    private byte[] readLocal(String p) throws Exception {
        if (isState(p)) return LocalWorkspace.readAll(stateFile(p));
        return local.readFileBytesSync(p);
    }

    /** A state file changed here after this pass looked at it: it is not replaced. */
    static final class ChangedHere extends Exception {
        ChangedHere(String p) {
            super(p + " changed here during sync; left for the next pass");
        }
    }

    /**
     * Whether state file {@code f} is still as {@code seen} (null: there was none). Ink and chats
     * are only replaced when they are: the app may have saved a stroke since the pass decided.
     */
    private static boolean unchanged(File f, Entry seen) {
        if (seen == null) return !f.exists();
        return f.isFile() && f.length() == seen.size && f.lastModified() == seen.mtime;
    }

    /**
     * @param seen the file here as this pass decided on it; a state file is only replaced while it
     *     is still that (see {@link ChangedHere})
     */
    private void writeLocal(String p, byte[] data, long mtime, Entry seen) throws Exception {
        if (isState(p)) {
            File f = stateFile(p);
            synchronized (DocumentStateStore.FILES) {
                if (!unchanged(f, seen)) throw new ChangedHere(p);
                keepBackup(f, data);
                if (docs != null && p.startsWith(STATE_PREFIX)) docs.keepBase(f);
                if (p.startsWith(CHAT_PREFIX)) splitChat(f, data);
                LocalWorkspace.writeAtomic(f, data, mtime);
            }
            pulledState.add(p);
        } else {
            // A file saved here since the pass looked is not overwritten: the next pass sees
            // both copies changed and keeps both.
            synchronized (LocalWorkspace.FILES) {
                if (!unchanged(local.resolve(p), seen)) throw new ChangedHere(p);
                local.syncWrite(p, data, mtime);
            }
        }
    }

    private void deleteLocal(String p, Entry seen) throws Exception {
        if (isState(p)) {
            File f = stateFile(p);
            synchronized (DocumentStateStore.FILES) {
                if (!unchanged(f, seen)) throw new ChangedHere(p);
                keepBackup(f, new byte[0]);
                if (docs != null && p.startsWith(STATE_PREFIX)) docs.keepBase(f);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            deletedState.add(p);
        } else {
            synchronized (LocalWorkspace.FILES) {
                if (!unchanged(local.resolve(p), seen)) throw new ChangedHere(p);
                local.syncDelete(p);
            }
        }
    }

    /** The tablet's file for a path, ink and chats included. */
    private File localFile(String p) throws Exception {
        return isState(p) ? stateFile(p) : local.resolve(p);
    }

    /** What the computer must still have for sync to replace or delete it: the copy this pass saw. */
    private static long[] expectOf(Entry r) {
        return r == null ? BridgeClient.EXPECT_ABSENT : new long[]{r.size, r.mtime};
    }

    /** Reads the tablet's copy, and only when it is still the one the pass decided on. */
    private byte[] readLocalAsSeen(String p, Entry seen) throws Exception {
        byte[] data = readLocal(p);
        if (!unchanged(localFile(p), seen) || (seen != null && data.length != seen.size)) throw new ChangedHere(p);
        return data;
    }

    /**
     * A copy from the computer that is a document's ink or a chat must be a whole JSON object:
     * one cut short would read as a page without its handwriting. Checked without parsing it
     * (it can be over 10MB): the braces and brackets outside strings must close, and in order.
     */
    static boolean wholeJson(byte[] data) {
        int depth = 0;
        boolean inString = false, escaped = false, started = false, ended = false;
        byte[] stack = new byte[256];
        for (byte b : data) {
            if (inString) {
                if (escaped) escaped = false;
                else if (b == '\\') escaped = true;
                else if (b == '"') inString = false;
                continue;
            }
            if (b == ' ' || b == '\n' || b == '\r' || b == '\t') continue;
            // Anything after the closing brace of the whole: not one JSON value.
            if (ended) return false;
            switch (b) {
                case '{':
                case '[':
                    started = true;
                    if (depth == stack.length) stack = java.util.Arrays.copyOf(stack, depth * 2);
                    stack[depth++] = b;
                    break;
                case '}':
                case ']':
                    if (depth == 0) return false;
                    byte open = stack[--depth];
                    if ((b == '}') != (open == '{')) return false;
                    if (depth == 0) ended = true;
                    break;
                case '"':
                    if (depth == 0) return false;
                    inString = true;
                    break;
                default:
                    if (depth == 0) return false;
                    break;
            }
        }
        return started && ended && !inString;
    }

    /** Pulls the computer's copy, refusing a document's ink or a chat that is not whole. */
    private byte[] readRemote(String p, Entry r) throws Exception {
        byte[] data = bridge.readListedSync(p, r.size, r.mtime);
        if (isState(p) && !wholeJson(data)) {
            throw new java.io.IOException("the computer's copy is incomplete; kept the one here");
        }
        return data;
    }

    /** The tablet's file's timestamp as it really is after a write (a file system may round it). */
    private long localMtimeAfterWrite(String p, long fallback) {
        try {
            File f = localFile(p);
            return f.isFile() ? f.lastModified() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private void apply(String p, String action, Entry l, Entry r) throws Exception {
        switch (action) {
            case "push": {
                byte[] data = readLocalAsSeen(p, l);
                // The first push after a merge replaces the other device's copy: the computer
                // keeps it, in case what is sent is not the merge after all.
                Base before = base.get(p);
                boolean keepPrevious = before != null && before.localMtime == -1L;
                noteSent(p, data, l.mtime);
                if (!pushAsPatch(p, data, l, before, r, keepPrevious)) {
                    bridge.syncPushSync(p, data, l.mtime, keepPrevious, expectOf(r));
                }
                if (data.length >= BIG_BYTES) bigPushedAt.put(p, android.os.SystemClock.elapsedRealtime());
                base.put(p, new Base(l.size, l.mtime, l.mtime));
                sentArrived(p, l.size, l.mtime);
                break;
            }
            case "pull": {
                byte[] data = pullAsPatch(p);
                if (data == null) data = readRemote(p, r);
                if (l != null && p.startsWith(CHAT_PREFIX) && Boolean.TRUE.equals(chatStays(readLocalAsSeen(p, l), data))) {
                    // The computer has less of the chat than this device: ours goes back there.
                    push(p, readLocalAsSeen(p, l), l, r);
                    break;
                }
                noteGot(p, data.length, r.mtime);
                writeLocal(p, data, r.mtime, l);
                base.put(p, new Base(data.length, localMtimeAfterWrite(p, r.mtime), r.mtime));
                saveBase(p, data, r.mtime);
                break;
            }
            case "deleteLocal":
                deleteLocal(p, l);
                base.remove(p);
                dropBase(p);
                break;
            case "deleteRemote":
                bridge.syncDeleteSync(p, expectOf(r));
                base.remove(p);
                dropBase(p);
                break;
            case "adopt":
                // The base is the copy that was compared: a stroke drawn since is not in the
                // computer's, and would read as erased there.
                if (p.startsWith(STATE_PREFIX)) saveBase(p, readLocalAsSeen(p, l), r.mtime);
                base.put(p, new Base(l.size, l.mtime, r.mtime));
                break;
            case "forget":
                base.remove(p);
                dropBase(p);
                break;
            case "conflict": {
                if (isState(p)) {
                    // Ink and chats: one file wins, the other is kept as a backup on its side
                    // (writeLocal here, the computer's trash there).
                    byte[] mine = readLocalAsSeen(p, l);
                    byte[] theirs = readRemote(p, r);
                    if (java.util.Arrays.equals(mine, theirs)) {
                        base.put(p, new Base(l.size, l.mtime, r.mtime));
                        saveBase(p, mine, r.mtime);
                        break;
                    }
                    // Theirs is older than ours by the clock, though ours did not change: a copy sent by
                    // a device that had not seen ours, or one whose clock is behind and that wrote on
                    // in ours. Compared with the base (ours) the first would read as erasing what is
                    // here; taken for stale, the second lost what was written there. Without a base
                    // neither can: the fuller page stays, and only what differs both ways is asked.
                    Base known = base.get(p);
                    boolean stale = known != null && !localChanged(l, known) && r.mtime < l.mtime;
                    SyncMerge.Result merged = tryMerge(p, mine, l.mtime, theirs, r.mtime, !stale);
                    if (merged != null && !merged.sameAsMine && !merged.sameAsTheirs) {
                        // Ours is kept as a backup by writeLocal.
                        long now = System.currentTimeMillis();
                        writeLocal(p, merged.merged, now, l);
                        // Theirs is in the merge now: should the upload fail, or the computer's copy
                        // change meanwhile, the merge is a local change made on top of theirs.
                        base.put(p, new Base(theirs.length, -1L, r.mtime));
                        saveBase(p, theirs, r.mtime);
                        if (merged.conflicts == 0) {
                            noteSent(p, merged.merged, now);
                            bridge.syncPushSync(p, merged.merged, now, true, expectOf(r));
                            base.put(p, new Base(merged.merged.length, now, now));
                            sentArrived(p, merged.merged.length, now);
                        } else {
                            // Held (see pass) until the pages are settled; then sent as a local change.
                            held.add(documentPathOf(stateFile(p), p));
                        }
                        break;
                    }
                    Boolean chat = p.startsWith(CHAT_PREFIX) ? chatStays(mine, theirs) : null;
                    boolean keepMine = chat != null ? chat
                            : merged != null ? merged.sameAsMine && !merged.sameAsTheirs
                            : stale || mineWins(p, mine, l.mtime, theirs, r.mtime);
                    if (keepMine) {
                        push(p, mine, l, r);
                    } else {
                        noteGot(p, theirs.length, r.mtime);
                        writeLocal(p, theirs, r.mtime, l);
                        base.put(p, new Base(theirs.length, localMtimeAfterWrite(p, r.mtime), r.mtime));
                        saveBase(p, theirs, r.mtime);
                    }
                    break;
                }
                // The same content both sides (copied over, or the same edit): nothing to keep apart.
                if (l.size == r.size) {
                    byte[] mine = readLocalAsSeen(p, l);
                    byte[] theirs = readRemote(p, r);
                    if (java.util.Arrays.equals(mine, theirs)) {
                        base.put(p, new Base(l.size, l.mtime, r.mtime));
                        break;
                    }
                }
                // The newer one stays at the name; the other is kept beside it.
                if (l.mtime >= r.mtime) {
                    byte[] theirs = readRemote(p, r);
                    byte[] mine = readLocalAsSeen(p, l);
                    keepConflictCopy(p, theirs, r.mtime);
                    noteSent(p, mine, l.mtime);
                    bridge.syncPushSync(p, mine, l.mtime, false, expectOf(r));
                    base.put(p, new Base(l.size, l.mtime, l.mtime));
                    sentArrived(p, l.size, l.mtime);
                } else {
                    byte[] theirs = readRemote(p, r);
                    byte[] mine = readLocalAsSeen(p, l);
                    keepConflictCopy(p, mine, l.mtime);
                    noteGot(p, theirs.length, r.mtime);
                    writeLocal(p, theirs, r.mtime, l);
                    base.put(p, new Base(theirs.length, localMtimeAfterWrite(p, r.mtime), r.mtime));
                }
                break;
            }
            default:
                break;
        }
    }


    /** The copy here settled a conflict and replaces the computer's, which is kept in its trash. */
    private void push(String p, byte[] mine, Entry l, Entry r) throws Exception {
        noteSent(p, mine, l.mtime);
        bridge.syncPushSync(p, mine, l.mtime, true, expectOf(r));
        base.put(p, new Base(l.size, l.mtime, l.mtime));
        sentArrived(p, l.size, l.mtime);
    }

    /**
     * A document's ink brought down as what changed since the copy both sides last agreed on (see
     * BridgeClient#syncPullPatchSync), or null when the computer has no such patch.
     */
    private byte[] pullAsPatch(String p) {
        if (!p.startsWith(STATE_PREFIX)) return null;
        File bf = baseFile(p);
        if (!bf.isFile() || bf.length() < PATCH_MIN_BYTES) return null;
        try {
            return bridge.syncPullPatchSync(p, LocalWorkspace.readAll(bf));
        } catch (Exception e) {
            android.util.Log.i("inkside-sync", "no patch for " + p + ", reading it whole: " + e.getMessage());
            return null;
        }
    }

    /** Ink this big goes up as a patch when it can (see BridgeClient#syncPatchSync). */
    private static final int PATCH_MIN_BYTES = 256 * 1024;

    /**
     * A document's ink sent as a patch on the copy both sides agree on: the computer's copy is
     * still the one this device last pushed or pulled (same size and time), and that is kept here.
     * @return false when it went (or must go) whole instead
     */
    private boolean pushAsPatch(String p, byte[] data, Entry l, Base before, Entry r, boolean keepPrevious)
            throws Exception {
        if (!p.startsWith(STATE_PREFIX) || data.length < PATCH_MIN_BYTES || before == null || r == null) return false;
        if (r.size != before.size || r.mtime != before.remoteMtime) return false;
        File bf = baseFile(p);
        if (!bf.isFile() || bf.length() != before.size) return false;
        return bridge.syncPatchSync(p, LocalWorkspace.readAll(bf), data, l.mtime, keepPrevious, expectOf(r));
    }

    /**
     * Merges two copies of a document's ink page by page, or null when that cannot be done (not
     * a document, its PDF is not here, the pages do not line up with it, not enough memory).
     */
    private SyncMerge.Result tryMerge(String p, byte[] mine, long mineTime, byte[] theirs, long theirsTime, boolean withBase) {
        if (!p.startsWith(STATE_PREFIX)) return null;
        try {
            String doc = documentPathOf(stateFile(p), null);
            // Not at its head: looked up properly. Without the document there is no merge, and one
            // of the two copies would win whole.
            if (doc == null) doc = new JSONObject(new String(mine, StandardCharsets.UTF_8)).optString("documentPath", "");
            SyncMerge.Pdf pdf = pdfOf(doc);
            if (pdf == null) return null;
            File bf = baseFile(p);
            byte[] b = withBase && bf.isFile() ? LocalWorkspace.readAll(bf) : null;
            return SyncMerge.merge(b, mine, mineTime, theirs, theirsTime, pdf);
        } catch (Exception | OutOfMemoryError e) {
            android.util.Log.w("inkside-sync", "could not merge " + p, e);
            return null;
        }
    }

    /** Page size and count of the document's PDF in the workspace here, or null. */
    SyncMerge.Pdf pdfOf(String documentPath) {
        if (documentPath == null || documentPath.isEmpty()) return null;
        File f = new File(local.root(), documentPath);
        if (!f.isFile()) return null;
        try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(
                f, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
             android.graphics.pdf.PdfRenderer r = new android.graphics.pdf.PdfRenderer(fd)) {
            if (r.getPageCount() <= 0) return null;
            try (android.graphics.pdf.PdfRenderer.Page page = r.openPage(0)) {
                return new SyncMerge.Pdf(page.getWidth(), page.getHeight(), r.getPageCount());
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static final java.util.regex.Pattern DOC_PATH =
            java.util.regex.Pattern.compile("\"documentPath\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** The document a slice file belongs to (read from its head), or {@code fallback}. */
    private static String documentPathOf(File f, String fallback) {
        byte[] head = new byte[(int) Math.min(f.length(), 4096)];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = 0;
            while (n < head.length) {
                int k = in.read(head, n, head.length - n);
                if (k < 0) break;
                n += k;
            }
            java.util.regex.Matcher m = DOC_PATH.matcher(new String(head, 0, n, StandardCharsets.UTF_8));
            if (m.find()) return new JSONObject("{\"p\":\"" + m.group(1) + "\"}").getString("p");
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private File baseFile(String p) {
        return new File(syncBaseDir, p.substring(p.lastIndexOf('/') + 1));
    }

    /** Remembers {@code data} as what both sides now agree on (documents' ink only). */
    private void saveBase(String p, byte[] data, long mtime) {
        if (!p.startsWith(STATE_PREFIX)) return;
        try {
            if (!syncBaseDir.isDirectory() && !syncBaseDir.mkdirs()) return;
            LocalWorkspace.writeAtomic(baseFile(p), data, mtime);
        } catch (Exception e) {
            android.util.Log.w("inkside-sync", "could not keep the sync base of " + p, e);
        }
    }

    // ---- uploads whose answer has not come -------------------------------------------------

    /**
     * What was sent up and not confirmed yet (size and time per path). When the connection goes
     * before the answer comes, the computer may have it all the same: the next list shows it, and
     * it is then what both sides last agreed on. Without this a stroke (or an erasure) made in the
     * meantime looked like both sides having changed: a conflict copy of one's own file, erased
     * ink back. Kept on disk, for when the app is closed in between.
     */
    private final Map<String, List<Entry>> sent = new HashMap<>();
    /** An upload given up on can still arrive while the next one is being sent. */
    private static final int SENT_KEPT = 3;

    private File sentFile() {
        return new File(stateFile.getParentFile(), "sync_sent.json");
    }

    /**
     * What exactly was sent, by its size and time: with one name for all of them, an app closed
     * between keeping the new content and noting it took the new content for what had arrived.
     * Ink only this device had was then in the base, and read as erased by the others.
     */
    private File sentBase(String p, Entry e) {
        return new File(syncBaseDir, baseFile(p).getName() + "." + e.size + "-" + e.mtime + ".sent");
    }

    private void noteSent(String p, byte[] data, long mtime) {
        Entry now = new Entry(data.length, mtime);
        List<Entry> all = sent.computeIfAbsent(p, k -> new ArrayList<>());
        all.removeIf(e -> e.size == now.size && e.mtime == now.mtime);
        all.add(now);
        while (all.size() > SENT_KEPT) dropSent(p, all.remove(0));
        try {
            if (p.startsWith(STATE_PREFIX) && (syncBaseDir.isDirectory() || syncBaseDir.mkdirs())) {
                LocalWorkspace.writeAtomic(sentBase(p, now), data, mtime);
            }
            JSONObject o = new JSONObject();
            for (Map.Entry<String, List<Entry>> e : sent.entrySet()) {
                JSONArray a = new JSONArray();
                for (Entry x : e.getValue()) a.put(new JSONArray(new long[]{x.size, x.mtime}));
                o.put(e.getKey(), a);
            }
            LocalWorkspace.writeAtomic(sentFile(), o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            android.util.Log.w("inkside-sync", "could not note what was sent for " + p, e);
        }
    }

    private void dropSent(String p, Entry e) {
        if (p.startsWith(STATE_PREFIX)) //noinspection ResultOfMethodCallIgnored
            sentBase(p, e).delete();
    }

    /** The computer has this copy of {@code p}, which was sent from here: its ink is the base merges compare against. */
    private void sentArrived(String p, long size, long mtime) {
        Entry it = new Entry(size, mtime);
        if (p.startsWith(STATE_PREFIX)) {
            File bf = baseFile(p);
            boolean there = bf.isFile() && bf.length() == size && bf.lastModified() == mtime;
            // Neither kept nor already the base: better none than one that is something else.
            if (!sentBase(p, it).renameTo(bf) && !there) dropBase(p);
        }
        List<Entry> all = sent.remove(p);
        if (all != null) for (Entry e : all) dropSent(p, e);
    }

    private void settleSent(Map<String, Entry> remote) {
        for (String p : new ArrayList<>(sent.keySet())) {
            Entry r = remote.get(p);
            if (r == null) continue;
            for (Entry s : sent.get(p)) {
                if (r.size != s.size || r.mtime != s.mtime) continue;
                Base b = base.get(p);
                if (b == null || remoteChanged(r, b)) base.put(p, new Base(s.size, s.mtime, s.mtime));
                sentArrived(p, s.size, s.mtime);
                break;
            }
        }
    }

    private void loadSent() {
        sent.clear();
        try {
            if (!sentFile().isFile()) return;
            JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(sentFile()), StandardCharsets.UTF_8));
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String p = it.next();
                JSONArray a = o.optJSONArray(p);
                List<Entry> all = new ArrayList<>();
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONArray e = a.optJSONArray(i);
                    if (e != null && e.length() == 2) all.add(new Entry(e.optLong(0), e.optLong(1)));
                }
                if (!all.isEmpty()) sent.put(p, all);
            }
        } catch (Exception ignored) {
            // Nothing noted: at worst a conflict that was none.
        }
    }

    // ---- downloads not in the record yet ---------------------------------------------------

    /**
     * The record of what both sides agree on ({@link #stateFile}, ~340 KB) is saved at the end of
     * a pass. An app closed before that no longer knew the files it had just taken were the
     * computer's own, and the next change there was a conflict with them. Each is noted in a
     * line here first, and counts when the file here is just that one.
     */
    private File gotFile() {
        return new File(stateFile.getParentFile(), "sync_got.log");
    }

    private void noteGot(String p, long size, long mtime) {
        try (FileOutputStream out = new FileOutputStream(gotFile(), true)) {
            out.write((new JSONArray().put(p).put(size).put(mtime) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            android.util.Log.w("inkside-sync", "could not note what was taken for " + p, e);
        }
    }

    private void loadGot() {
        if (!gotFile().isFile()) return;
        try {
            for (String line : new String(LocalWorkspace.readAll(gotFile()), StandardCharsets.UTF_8).split("\n")) {
                try {
                    JSONArray a = new JSONArray(line);
                    String p = a.getString(0);
                    long size = a.getLong(1), mtime = a.getLong(2);
                    File f = localFile(p);
                    if (!unchanged(f, new Entry(size, mtime))) continue;
                    base.put(p, new Base(size, mtime, mtime));
                    File bf = p.startsWith(STATE_PREFIX) ? baseFile(p) : null;
                    if (bf != null && (bf.length() != size || bf.lastModified() != mtime)) saveBase(p, LocalWorkspace.readAll(f), mtime);
                } catch (Exception ignored) {
                    // The last line, cut short.
                }
            }
        } catch (Exception ignored) {
            // As without it.
        }
    }

    // ---- chats that went two ways ----------------------------------------------------------

    /** The chat this device's version goes on as when the other one keeps the chat: the same wherever it is worked out. */
    static String splitChatId(String id, String log) {
        return java.util.UUID.nameUUIDFromBytes((id + "\n" + log).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static JSONObject chat(byte[] data) {
        try {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Before the computer's version of a chat replaces the one here: what was said here and is not
     * in it goes on as a chat of its own, in its own file at once. Only the app did that, a moment
     * after the pass; closed in between, the messages were gone.
     */
    private void splitChat(File f, byte[] incoming) throws Exception {
        if (!f.isFile()) return;
        JSONObject mine = chat(LocalWorkspace.readAll(f)), theirs = chat(incoming);
        if (mine == null || theirs == null) return;
        String log = mine.optString("log", ""), id = mine.optString("id", "");
        if (id.isEmpty() || theirs.optString("log", "").startsWith(log)) return;
        String own = splitChatId(id, log);
        File to = new File(chatsDir, own + ".json");
        if (to.exists()) return;
        mine.put("id", own);
        mine.put("title", mine.optString("title", "Chat") + " (this device)");
        LocalWorkspace.writeAtomic(to, mine.toString().getBytes(StandardCharsets.UTF_8));
        pulledState.add(CHAT_PREFIX + own + ".json");
    }

    /**
     * Of two versions of a chat, whether the one here stays: when it goes on from the other, or
     * both went on and it is the one that keeps the chat (the same answer on every device, whatever
     * its clock says). Null when what was said is the same.
     */
    static Boolean chatStays(byte[] mine, byte[] theirs) {
        JSONObject m = chat(mine), t = chat(theirs);
        if (m == null || t == null) return null;
        String ml = m.optString("log", ""), tl = t.optString("log", "");
        if (ml.equals(tl)) return null;
        if (ml.startsWith(tl)) return true;
        if (tl.startsWith(ml)) return false;
        return Conversations.keepsChat(ml, tl);
    }

    private void dropBase(String p) {
        if (p.startsWith(STATE_PREFIX)) //noinspection ResultOfMethodCallIgnored
            baseFile(p).delete();
    }

    /**
     * Which of two different copies of a state file stays: a document's copy with ink beats one
     * without (a device that merely opened a document must not replace real ink with an empty
     * page); otherwise the newer. File size says nothing here: thinned ink is half the size of
     * the same strokes unthinned, which once let an older, bigger copy replace an evening's work.
     */
    static boolean mineWins(String p, byte[] mine, long mineMtime, byte[] theirs, long theirsMtime) {
        if (p.startsWith(STATE_PREFIX)) {
            boolean mineInk = hasContent(mine), theirInk = hasContent(theirs);
            if (mineInk != theirInk) return mineInk;
        }
        return mineMtime >= theirsMtime;
    }

    private static final byte[][] CONTENT_KEYS = {
            "strokes".getBytes(StandardCharsets.UTF_8),
            "images".getBytes(StandardCharsets.UTF_8),
            "textFields".getBytes(StandardCharsets.UTF_8),
    };

    /**
     * A document's ink file with any strokes, images or text in it: one of its own (top-level)
     * strokes, images or textFields lists is not empty. Scanned without parsing (it can be over
     * 10MB); spaces anywhere and a missing list are fine, and a list of that name nested in
     * something else does not count.
     */
    static boolean hasContent(byte[] s) {
        int n = s.length, depth = 0;
        for (int i = 0; i < n; i++) {
            byte c = s[i];
            if (c == '"') {
                int start = i + 1;
                i = stringEnd(s, i);
                if (depth != 1 || i >= n) continue;
                int j = skipSpace(s, i + 1);
                if (j >= n || s[j] != ':') continue;
                j = skipSpace(s, j + 1);
                if (j < n && s[j] == '[' && isContentKey(s, start, i)) {
                    int k = skipSpace(s, j + 1);
                    if (k < n && s[k] != ']') return true;
                }
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            }
        }
        return false;
    }

    /** The index of the quote closing the string opened at {@code open}, or the length. */
    private static int stringEnd(byte[] s, int open) {
        for (int j = open + 1; j < s.length; j++) {
            if (s[j] == '\\') j++;
            else if (s[j] == '"') return j;
        }
        return s.length;
    }

    private static int skipSpace(byte[] s, int i) {
        while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++;
        return i;
    }

    private static boolean isContentKey(byte[] s, int from, int to) {
        outer:
        for (byte[] key : CONTENT_KEYS) {
            if (to - from != key.length) continue;
            for (int k = 0; k < key.length; k++) if (s[from + k] != key[k]) continue outer;
            return true;
        }
        return false;
    }

    /**
     * Before a pull replaces a state file: keep what was there, unless it is the same. Only the
     * newest few copies of each file are kept.
     */
    private void keepBackup(File f, byte[] incoming) {
        try {
            if (!f.isFile() || sameContent(f, incoming)) return;
            if (!backupDir.isDirectory() && !backupDir.mkdirs()) return;
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss-SSS'Z'", java.util.Locale.ROOT);
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            String suffix = "-" + f.getName();
            File dest = new File(backupDir, fmt.format(new java.util.Date()) + suffix);
            java.nio.file.Files.copy(f.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            //noinspection ResultOfMethodCallIgnored
            dest.setLastModified(f.lastModified());
            File[] all = backupDir.listFiles((d, n) -> n.endsWith(suffix));
            if (all == null || all.length <= BACKUPS_PER_FILE) return;
            java.util.Arrays.sort(all, (a, b) -> b.getName().compareTo(a.getName()));
            for (int i = BACKUPS_PER_FILE; i < all.length; i++) //noinspection ResultOfMethodCallIgnored
                all[i].delete();
        } catch (Exception e) {
            android.util.Log.w("inkside-sync", "could not back up " + f.getName(), e);
        }
    }

    /** The file holds exactly these bytes (streamed: a document's ink can be over 10MB). */
    private static boolean sameContent(File f, byte[] data) throws java.io.IOException {
        if (f.length() != data.length) return false;
        byte[] buf = new byte[64 * 1024];
        int pos = 0;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (pos + n > data.length) return false;
                for (int i = 0; i < n; i++) if (buf[i] != data[pos + i]) return false;
                pos += n;
            }
        }
        return pos == data.length;
    }

    /**
     * Keeps the losing side of a conflict beside the file, under a name nothing here has yet: an
     * earlier conflict copy is never overwritten. One that already holds exactly this is it: the
     * upload after it failed last time, and each new try used to leave one more copy.
     */
    private void keepConflictCopy(String p, byte[] data, long mtime) throws Exception {
        String name = conflictName(p);
        for (int n = 2; n < 1000; n++) {
            File f = local.resolve(name);
            if (!f.exists()) break;
            if (f.isFile() && sameContent(f, data)) return;
            name = conflictName(p, " " + n);
        }
        writeLocal(name, data, mtime, null);
    }

    private static String conflictName(String p) {
        return conflictName(p, "");
    }

    private static String conflictName(String p, String suffix) {
        int slash = p.lastIndexOf('/');
        String dir = slash >= 0 ? p.substring(0, slash + 1) : "";
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return dir + stem + " (conflict" + suffix + ")" + ext;
    }

    // ---- what is mirrored ------------------------------------------------------------------

    /** Same rules as the host's /sync/manifest. */
    private static boolean wanted(String path, boolean isDir) {
        if (path.startsWith(".inkside")) {
            if (isDir) return false;
            String prefix = path.startsWith(STATE_PREFIX) ? STATE_PREFIX : path.startsWith(CHAT_PREFIX) ? CHAT_PREFIX : null;
            // Exactly what pass() lists here: a document's ink or a chat (the ink folder's own
            // index is not one). Anything else there would be pulled, not be listed here next
            // time, and be deleted on the computer as if deleted here.
            return prefix != null && path.indexOf('/', prefix.length()) < 0 && path.endsWith(".json")
                    && !path.equals(STATE_PREFIX + "index.json");
        }
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            String n = parts[i];
            boolean last = i == parts.length - 1;
            if (last && !isDir) {
                if (n.startsWith(".") && !n.equals(".projects.json") && !n.equals(".ccproject")) return false;
                if (n.endsWith(".tmp")) return false;
            } else {
                if (n.startsWith(".") && !n.equals(".artifacts") && !n.equals(".inkside")) return false;
                if (SKIP_DIRS.contains(n)) return false;
            }
        }
        return true;
    }

    /**
     * Every wanted file under {@code dir} with its size and time. One stat per entry: File's
     * isDirectory/isFile/length/lastModified made four, and with ~5,500 files the walk every 8 s
     * was three quarters of sync's CPU (profiled on the pad, 2026-11-12). The time is computed as
     * File.lastModified does (ms from st_mtim); checked identical on the pad's whole workspace.
     */
    private void walk(File dir, String prefix, Map<String, Entry> out) throws java.io.IOException {
        String[] names = dir.list();
        if (names == null) {
            // Gone since its parent was listed: fine. There but unreadable (too many open files):
            // its files must not count as deleted here, or they would be deleted on the computer.
            if (!dir.exists()) return;
            throw new java.io.IOException("could not read " + (prefix.isEmpty() ? "the workspace" : prefix));
        }
        String base = dir.getPath();
        for (String name : names) {
            String rel = prefix.isEmpty() ? name : prefix + "/" + name;
            boolean asDir = wanted(rel, true);
            boolean asFile = wanted(rel, false);
            if (!asDir && !asFile) continue;
            android.system.StructStat st;
            try {
                st = android.system.Os.stat(base + "/" + name);
            } catch (android.system.ErrnoException e) {
                // Gone meanwhile, or a link to nothing; anything else is a failure, not a deletion.
                if (e.errno == android.system.OsConstants.ENOENT || e.errno == android.system.OsConstants.ELOOP) continue;
                throw new java.io.IOException("could not read " + rel, e);
            }
            if (android.system.OsConstants.S_ISDIR(st.st_mode)) {
                if (asDir) walk(new File(base, name), rel, out);
            } else if (android.system.OsConstants.S_ISREG(st.st_mode) && asFile && st.st_size > MAX_BYTES) {
                tooBig.add(rel + " (" + megabytes(st.st_size) + ")");
                tooBigPaths.add(rel);
            } else if (android.system.OsConstants.S_ISREG(st.st_mode) && asFile) {
                out.put(rel, new Entry(st.st_size, st.st_mtim.tv_sec * 1000L + st.st_mtim.tv_nsec / 1_000_000L));
            }
        }
    }

    /**
     * The ink or chat files here. The folder there but unreadable fails the pass. Not there at all
     * (never made, or lost): what sync remembers of it is forgotten, so the computer's copies come
     * back instead of being deleted after it.
     */
    private File[] listState(File dir, String prefix) throws java.io.IOException {
        File[] files = dir.listFiles();
        if (files != null) return files;
        if (dir.exists()) throw new java.io.IOException("could not read " + prefix);
        base.keySet().removeIf(p -> p.startsWith(prefix));
        return null;
    }

    private static String megabytes(long bytes) {
        return Math.round(bytes / 1_000_000.0) + " MB";
    }

    // ---- remembered state -------------------------------------------------------------------

    private void loadState() {
        loadSent();
        base = new HashMap<>();
        readState();
        loadGot();
    }

    private void readState() {
        try {
            if (!stateFile.isFile()) return;
            JSONObject root = new JSONObject(new String(LocalWorkspace.readAll(stateFile), StandardCharsets.UTF_8));
            JSONObject files = root.optJSONObject("files");
            if (files == null) return;
            java.util.Iterator<String> it = files.keys();
            while (it.hasNext()) {
                String p = it.next();
                JSONArray a = files.optJSONArray(p);
                if (a != null && a.length() == 3) base.put(p, new Base(a.optLong(0), a.optLong(1), a.optLong(2)));
            }
        } catch (Exception ignored) {
            // An unreadable record means a first-time pass: equal files are adopted, nothing is lost.
        }
    }

    private void saveState() {
        try {
            JSONObject files = new JSONObject();
            for (Map.Entry<String, Base> e : base.entrySet()) {
                files.put(e.getKey(), new JSONArray(new long[]{
                        e.getValue().size, e.getValue().localMtime, e.getValue().remoteMtime}));
            }
            JSONObject root = new JSONObject();
            root.put("files", files);
            File tmp = new File(stateFile.getParentFile(), "sync_state.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (tmp.renameTo(stateFile)) //noinspection ResultOfMethodCallIgnored
                gotFile().delete();
        } catch (Exception ignored) {
            // The next pass rebuilds what it can from the files themselves.
        }
    }
}
