package me.hapke.inkside;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Each document's saved ink, text, images and pages, one file per document under
 * {@code files/doc_states/}, read only when that document is opened.
 *
 * <p>All of it used to live inside the one session file, as a JSON tree held in
 * memory for the whole run and written out in full on every save. With enough
 * documents inked that no longer fit the heap: the app died loading its session at
 * launch, and later mid-save. Now memory holds the documents in use, and a save
 * writes only the ones that changed.
 *
 * <p>Methods are for the UI thread, except {@link #flush}, which the save thread runs
 * on a {@link #snapshotDirty() snapshot}.
 *
 * <p>Sync replaces these files too, with what another device wrote. A slice here is only ever
 * written over the very file it was read from (or last wrote): when sync replaced that file in
 * the meantime the slice is not written, but {@link #reconcile merged} with the new file, page by
 * page. Writing it anyway once put a day-old copy of a document, still on a phone's screen, over
 * the evening's handwriting that sync had just brought in, and sent it back to every device.
 */
final class DocumentStateStore {
    private static final String TAG = "DocumentStateStore";
    private static final String DIR = "doc_states";
    private static final String INDEX = "index.json";

    private final File dir;
    /** Document path → file name, for every document with saved state. */
    private final Map<String, String> index = new HashMap<>();
    /** Slices in memory: the ones in use, and changed ones not yet on disk. */
    private final Map<String, JSONObject> cache = new HashMap<>();
    private final Set<String> dirty = new HashSet<>();
    private final Set<String> removed = new HashSet<>();
    private boolean indexDirty;

    /**
     * Where each document's view (pan and zoom) was left on this device. It lives beside the
     * synced files, not in them: a view is the device's own, and inside a document's file it made
     * every scroll look like an edit, so the whole of the ink was sent to the other devices again.
     */
    private final Map<String, JSONArray> views = new HashMap<>();
    private boolean viewsDirty;
    private final File viewsFile;
    /**
     * Held while a slice file is checked and replaced, here and by {@link RemoteSync}: the two
     * never write one file at once, and neither replaces a file the other changed unseen.
     */
    static final Object FILES = new Object();
    /**
     * For each slice file (by name), the file as the slice in memory knows it: what it was read
     * from or last written as. When sync replaces that very file, it is first copied to
     * {@link #knownDir} ({@link #keepBase}): the base a merge compares against.
     */
    private final Map<String, Stamp> known = new java.util.concurrent.ConcurrentHashMap<>();
    private final File knownDir;
    /** This device's copies of a slice that could not be merged with the one sync brought. */
    private final File keptDir;
    /** The document's PDF as a merge needs it (page size and count), or null; see {@link #setPdfs}. */
    private java.util.function.Function<String, SyncMerge.Pdf> pdfs = p -> null;

    DocumentStateStore(File base) {
        dir = new File(base, DIR);
        viewsFile = new File(base, "doc_views.json");
        knownDir = new File(base, "doc_states_known");
        keptDir = new File(base, "doc_states_kept");
        // Bases of an earlier run: nothing in memory comes from them any more.
        File[] old = knownDir.listFiles();
        if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
            f.delete();
        loadIndex();
        loadViews();
    }

    void setPdfs(java.util.function.Function<String, SyncMerge.Pdf> pdfs) {
        this.pdfs = pdfs != null ? pdfs : p -> null;
    }

    /** Which version of a file this is: replaced or rewritten, one of these changes. */
    static final class Stamp {
        final long length, modified;
        final Object key;

        private Stamp(long length, long modified, Object key) {
            this.length = length;
            this.modified = modified;
            this.key = key;
        }

        /** The file's stamp, or null when there is no file. */
        static Stamp of(File f) {
            try {
                java.nio.file.attribute.BasicFileAttributes a = java.nio.file.Files.readAttributes(
                        f.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
                if (!a.isRegularFile()) return null;
                return new Stamp(a.size(), a.lastModifiedTime().toMillis(), a.fileKey());
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Stamp)) return false;
            Stamp s = (Stamp) o;
            return length == s.length && modified == s.modified && java.util.Objects.equals(key, s.key);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(length, modified, key);
        }
    }

    private File knownFile(String name) {
        return new File(knownDir, name);
    }

    /** The slice in memory now comes from the file {@code name} as it is. Hold {@link #FILES}. */
    private void remember(String name) {
        Stamp s = Stamp.of(new File(dir, name));
        //noinspection ResultOfMethodCallIgnored
        knownFile(name).delete();
        if (s == null) known.remove(name);
        else known.put(name, s);
    }

    /**
     * Sync is about to replace or delete slice file {@code f} (it holds {@link #FILES}). When the
     * slice in memory comes from that file as it is, keep a copy: the base its merge with the new
     * file needs. Copying here, and not on every save, costs nothing until sync brings a change
     * (and hard links, which would be free, are not allowed to apps).
     */
    void keepBase(File f) {
        String name = f.getName();
        Stamp s = Stamp.of(f);
        File k = knownFile(name);
        if (s == null || !s.equals(known.get(name)) || k.isFile()) return;
        try {
            if (!knownDir.isDirectory() && !knownDir.mkdirs()) throw new java.io.IOException("no directory");
            File tmp = new File(knownDir, name + ".tmp");
            java.nio.file.Files.copy(f.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (!tmp.renameTo(k)) throw new java.io.IOException("could not keep " + name);
        } catch (Exception e) {
            // Without the base a merge still works, it only sees more pages as changed on both sides.
            Log.w(TAG, "could not keep the base of " + name, e);
        }
    }

    private void forget(String name) {
        if (name == null) return;
        synchronized (FILES) {
            known.remove(name);
            //noinspection ResultOfMethodCallIgnored
            knownFile(name).delete();
        }
    }

    private void loadViews() {
        JSONObject o = readJson(viewsFile);
        if (o == null) return;
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            String path = it.next();
            JSONArray m = o.optJSONArray(path);
            if (m != null && m.length() == 9) views.put(path, m);
        }
    }

    private void noteView(String path, JSONArray matrix) {
        JSONArray old = views.get(path);
        if (old != null && old.toString().equals(matrix.toString())) return;
        views.put(path, matrix);
        viewsDirty = true;
    }

    /** A slice read from a file shows this device's view of the document, not the writer's. */
    private void applyView(String path, JSONObject slice) {
        JSONArray v = views.get(path);
        if (v == null) return;
        try {
            slice.put("matrix", v);
        } catch (Exception ignored) {
        }
    }

    private void loadIndex() {
        JSONObject o = readJson(new File(dir, INDEX));
        if (o == null) return;
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            String path = it.next();
            String name = o.optString(path, "");
            if (!name.isEmpty()) index.put(path, name);
        }
    }

    File dir() {
        return dir;
    }

    /** This device's copies that could not be merged with what sync brought (see keepAside). */
    File keptDir() {
        return keptDir;
    }

    /** The profile folder these files live in (sync keeps its backups there too). */
    File profileDir() {
        return dir.getParentFile();
    }

    /** The name of a document's slice file, here and (under .inkside/doc_states/) on the computer. */
    String sliceNameOf(String path) {
        String name = path != null ? index.get(path) : null;
        return name != null ? name : fileNameFor(path != null ? path : "");
    }

    /**
     * Sync changed slice files on disk (pulled from, or deleted because of, another device):
     * bring the index and memory in line. A document with an unsaved edit here keeps it and is
     * merged with the new file at once; the open document ({@code openPath}) is left to the
     * caller, which merges what the screen shows ({@link #reconcile}).
     *
     * @return the documents whose ink changed
     */
    List<String> reloadFromFiles(List<String> pulled, List<String> deleted, String openPath) {
        List<String> changedPaths = new ArrayList<>();
        for (String name : pulled) {
            File file = new File(dir, name);
            // The path is the first field: read it from the head of the file. Parsing a whole
            // document's ink (over 10 MB for a long one) on the main thread just for its name
            // froze the app and could run a phone out of memory.
            String path = peekDocumentPath(file);
            if (path == null) {
                JSONObject slice = readJson(file);
                if (slice == null) continue;
                path = slice.optString("documentPath", "");
            }
            if (path.isEmpty()) continue;
            if (!name.equals(index.get(path))) {
                index.put(path, name);
                indexDirty = true;
            }
            changedPaths.add(path);
            if (path.equals(openPath)) continue;
            if (dirty.contains(path)) {
                reconcile(path, null);
                continue;
            }
            cache.remove(path);
            forget(name);
        }
        for (String name : deleted) {
            String found = null;
            for (Map.Entry<String, String> e : index.entrySet()) {
                if (e.getValue().equals(name)) found = e.getKey();
            }
            if (found != null && !dirty.contains(found)) {
                index.remove(found);
                cache.remove(found);
                indexDirty = true;
            }
        }
        saveIndexNow();
        return changedPaths;
    }

    boolean has(String path) {
        return path != null && (cache.containsKey(path) || index.containsKey(path));
    }

    List<String> paths() {
        Set<String> all = new HashSet<>(index.keySet());
        all.addAll(cache.keySet());
        return new ArrayList<>(all);
    }

    /** The saved slice for {@code path}, from memory or its file; null if none. */
    /** The slice for {@code path} if it is in memory, without reading anything. */
    JSONObject cached(String path) {
        return path == null ? null : cache.get(path);
    }

    JSONObject get(String path) {
        if (path == null) return null;
        JSONObject slice = cache.get(path);
        if (slice != null) {
            String n = index.get(path);
            if (n != null) ReadAhead.drop(new File(dir, n));
            return slice;
        }
        String name = index.get(path);
        if (name == null) return null;
        synchronized (FILES) {
            File f = new File(dir, name);
            Object ahead = ReadAhead.take(f);
            slice = ahead instanceof JSONObject ? (JSONObject) ahead : readJson(f);
            if (slice != null) remember(name);
        }
        if (slice != null) {
            applyView(path, slice);
            cache.put(path, slice);
        }
        return slice;
    }

    /**
     * Startup: begin parsing the ink of the document the session reopens, on another thread
     * while the views are built (see {@link ReadAhead}); {@link #get} takes it.
     */
    void readOpenDocumentAhead(final File sessionFile,
                               final java.util.function.Consumer<JSONObject> prepare) {
        final Map<String, String> names = new HashMap<>(index);
        new Thread(() -> {
            JSONObject session = readJson(sessionFile);
            String path = session != null ? session.optString("documentPath", "") : "";
            String name = names.get(path);
            if (name == null) return;
            final File f = new File(dir, name);
            ReadAhead.runHere(f, () -> readAndPrepare(f, prepare));
        }, "read-ahead-doc").start();
    }

    /**
     * Opening {@code path}: when its ink is not in memory, start reading it (and {@code prepare}
     * on what was read) on another thread. The file to wait for ({@link ReadAhead#whenDone})
     * before {@link #get}, or null when there is nothing to wait for.
     */
    File readAheadForOpen(String path, java.util.function.Consumer<JSONObject> prepare) {
        if (path == null || cache.containsKey(path)) return null;
        String name = index.get(path);
        if (name == null) return null;
        final File f = new File(dir, name);
        ReadAhead.startForOpen(f, () -> readAndPrepare(f, prepare));
        return f;
    }

    private static JSONObject readAndPrepare(File f, java.util.function.Consumer<JSONObject> prepare) {
        long perf = Perf.begin("ahead.read");
        JSONObject o = readJson(f);
        Perf.end("ahead.read", perf, f.getName() + " " + f.length() / 1024 + " KB");
        if (o != null && prepare != null) {
            try {
                perf = Perf.begin("ahead.prepare");
                prepare.accept(o);
                Perf.end("ahead.prepare", perf, null);
            } catch (Throwable ignored) {
                // Preparing is only a head start; the import does it all itself without it.
            }
        }
        return o;
    }

    /**
     * The saved slice for {@code path} like {@link #get}, but not kept in memory when it was
     * not already: for reading many documents once (a folder download).
     */
    JSONObject peek(String path) {
        if (path == null) return null;
        JSONObject slice = cache.get(path);
        if (slice != null) return slice;
        String name = index.get(path);
        return name == null ? null : readJson(new File(dir, name));
    }

    void put(String path, JSONObject slice) {
        if (path == null || path.isEmpty() || slice == null) return;
        JSONArray view = slice.optJSONArray("matrix");
        if (view != null && view.length() == 9) noteView(path, view);
        cache.put(path, slice);
        dirty.add(path);
        removed.remove(path);
        if (!index.containsKey(path)) {
            index.put(path, fileNameFor(path));
            indexDirty = true;
        }
    }

    void remove(String path) {
        if (path == null) return;
        cache.remove(path);
        dirty.remove(path);
        views.remove(path);
        if (index.containsKey(path)) forget(index.get(path));
        if (index.remove(path) != null) {
            removed.add(path);
            indexDirty = true;
        }
    }

    /** What was deleted with its document, by path: the copy's name in {@link #keptDir}. */
    private static final String DISCARDED = "deleted.json";

    /**
     * The document went to the trash: its handwriting is set aside in {@link #keptDir}, for
     * {@link #restoreDiscarded} to bring back with it.
     */
    void discard(String path) {
        JSONObject slice = get(path);
        if (slice != null) {
            try {
                String name = index.containsKey(path) ? index.get(path) : fileNameFor(path);
                File kept = keepAside(name, toBytes(slice));
                if (kept != null) {
                    File list = new File(keptDir, DISCARDED);
                    JSONObject o = list.isFile() ? parse(readAll(list)) : null;
                    if (o == null) o = new JSONObject();
                    writeBytesAtomic(list, o.put(path, kept.getName()).toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception | OutOfMemoryError e) {
                Log.e(TAG, "could not keep the handwriting of the deleted " + path, e);
            }
        }
        remove(path);
    }

    /**
     * {@code from} (a document or a folder) came back from the trash at {@code to}: the
     * handwriting deleted with it does too, except where there is some already.
     */
    void restoreDiscarded(String from, String to) {
        File list = new File(keptDir, DISCARDED);
        if (from == null || to == null || !list.isFile()) return;
        try {
            JSONObject o = parse(readAll(list));
            if (o == null) return;
            boolean changed = false;
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String path = it.next();
                if (!path.equals(from) && !path.startsWith(from + "/")) continue;
                File kept = new File(keptDir, o.optString(path));
                String at = to + path.substring(from.length());
                JSONObject slice = kept.isFile() && !has(at) ? parse(readAll(kept)) : null;
                if (slice != null) put(at, slice.put("documentPath", at));
                it.remove();
                changed = true;
            }
            if (changed) writeBytesAtomic(list, o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception | OutOfMemoryError e) {
            Log.e(TAG, "could not bring back the handwriting of " + from, e);
        }
    }

    /** A rename or move: the saved state follows the document to its new path. */
    void move(String from, String to) {
        JSONObject slice = get(from);
        remove(from);
        if (slice != null && to != null) {
            try {
                slice.put("documentPath", to);
            } catch (Exception ignored) {
            }
            put(to, slice);
        }
    }

    /**
     * A document read out of an older, all-in-one session: written to its own file
     * straight away so it does not stay in memory. A document that already has a
     * file keeps it (that one is newer). Call {@link #saveIndexNow()} after the last.
     */
    void importNow(String path, JSONObject slice) {
        if (path == null || path.isEmpty() || slice == null || has(path)) return;
        String name = fileNameFor(path);
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("no directory");
            writeAtomic(new File(dir, name), slice);
            index.put(path, name);
            indexDirty = true;
        } catch (Throwable t) {
            Log.e(TAG, "could not move " + path + " to its own file", t);
            put(path, slice);  // kept in memory; the next save writes it
        }
    }

    void saveIndexNow() {
        if (!indexDirty) return;
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : index.entrySet()) o.put(e.getKey(), e.getValue());
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            writeAtomic(new File(dir, INDEX), o);
            indexDirty = false;
        } catch (Throwable t) {
            Log.e(TAG, "document index save failed", t);
        }
    }

    /** What a save has to write; taken on the UI thread, written by {@link #flush}. */
    static final class Snapshot {
        final Map<String, JSONObject> slices = new HashMap<>();
        final Map<String, String> names = new HashMap<>();
        final Set<String> deleteNames = new HashSet<>();
        Map<String, String> index;
        /** The per-device views, when they changed. */
        String viewsJson;
        /** For each slice, the file it was based on when taken (null: none read). */
        final Map<String, Stamp> basis = new HashMap<>();
        /** Slices not written because sync replaced their file after they were based on it. */
        final Set<String> diverged = java.util.Collections.synchronizedSet(new HashSet<>());

        boolean isEmpty() {
            return slices.isEmpty() && deleteNames.isEmpty() && index == null && viewsJson == null;
        }
    }

    Snapshot snapshotDirty() {
        Snapshot snap = new Snapshot();
        for (String path : dirty) {
            JSONObject slice = cache.get(path);
            String name = index.get(path);
            if (slice == null || name == null) continue;
            snap.slices.put(path, slice);
            snap.names.put(path, name);
            snap.basis.put(path, known.get(name));
        }
        for (String path : removed) snap.deleteNames.add(fileNameFor(path));
        if (indexDirty) snap.index = new HashMap<>(index);
        if (viewsDirty) {
            JSONObject o = new JSONObject();
            try {
                for (Map.Entry<String, JSONArray> e : views.entrySet()) o.put(e.getKey(), e.getValue());
                snap.viewsJson = o.toString();
                viewsDirty = false;
            } catch (Exception ignored) {
            }
        }
        dirty.clear();
        removed.clear();
        indexDirty = false;
        return snap;
    }

    /**
     * After a flush: drops written slices from memory unless {@code keepPath} (the
     * open document) or changed again since. They read back from disk when needed.
     */
    /** The document switched away from last stays in memory (see CodeCanvasView.parkForReturn). */
    private volatile java.util.Set<String> pinned = java.util.Collections.emptySet();

    void pin(java.util.Set<String> paths) {
        pinned = paths != null ? paths : java.util.Collections.emptySet();
    }

    void release(Snapshot written, String keepPath) {
        for (Map.Entry<String, JSONObject> e : written.slices.entrySet()) {
            String path = e.getKey();
            if (path.equals(keepPath) || pinned.contains(path) || dirty.contains(path)
                    || written.diverged.contains(path)) continue;
            if (cache.get(path) == e.getValue()) {
                cache.remove(path);
                forget(written.names.get(path));
            }
        }
    }

    /**
     * After a flush that left slices unwritten because sync replaced their files: they stay
     * changed (so nothing is lost) and are merged with the new files, except the open document,
     * which the caller merges with what the screen shows.
     */
    void divergedAfterFlush(Snapshot written, String openPath) {
        List<String> paths;
        synchronized (written.diverged) {
            paths = new ArrayList<>(written.diverged);
        }
        for (String path : paths) {
            if (cache.containsKey(path)) dirty.add(path);
            if (!path.equals(openPath)) reconcile(path, null);
        }
    }

    /** A failed flush: mark its slices changed again so the next save retries them. */
    void retry(Snapshot failed) {
        for (String path : failed.slices.keySet()) {
            if (cache.containsKey(path)) dirty.add(path);
        }
        if (failed.index != null) indexDirty = true;
        if (failed.viewsJson != null) viewsDirty = true;
    }

    /** Writes a snapshot (save thread). @return null on success, else why it failed. */
    String flush(Snapshot snap) {
        if (snap == null || snap.isEmpty()) return null;
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return "could not create " + dir;
            if (snap.viewsJson != null) {
                final String json = snap.viewsJson;
                ChangedOnlyWriter.write(viewsFile, w -> w.write(json));
            }
            for (Map.Entry<String, JSONObject> e : snap.slices.entrySet()) {
                final JSONObject slice = e.getValue();
                String name = snap.names.get(e.getKey());
                File target = new File(dir, name);
                synchronized (FILES) {
                    // Sync put another device's copy here since this slice was based on the file:
                    // writing would throw that copy away. It is merged instead (divergedAfterFlush).
                    // A file sync deleted is written again: that loses nothing.
                    Stamp now = Stamp.of(target);
                    if (now != null && !now.equals(snap.basis.get(e.getKey()))) {
                        Log.w(TAG, "not written, changed by sync meanwhile: " + e.getKey());
                        snap.diverged.add(e.getKey());
                        continue;
                    }
                    // Only the view or the pen changed: the file is left alone (see ChangedOnlyWriter).
                    ChangedOnlyWriter.write(target, w -> AppStateStore.writeJson(w, slice), true);
                    remember(name);
                }
            }
            if (snap.index != null) {
                JSONObject o = new JSONObject();
                for (Map.Entry<String, String> e : snap.index.entrySet()) o.put(e.getKey(), e.getValue());
                writeAtomic(new File(dir, INDEX), o);
            }
            for (String name : snap.deleteNames) {
                if (snap.index != null && snap.index.containsValue(name)) continue;
                new File(dir, name).delete();
            }
            return null;
        } catch (Throwable t) {
            Log.e(TAG, "document state save failed", t);
            return t.getMessage() != null ? t.getMessage() : t.toString();
        }
    }

    /** What {@link #reconcile} did. */
    static final class Reconciled {
        /** The slice to show now (also in memory and on disk). */
        final JSONObject slice;
        /** This device's copy could not be merged: it was set aside here (see {@link #keptDir}). */
        final File keptAside;
        /** Pages both devices changed, now shown side by side until one version is chosen. */
        final int conflicts;

        Reconciled(JSONObject slice, File keptAside, int conflicts) {
            this.slice = slice;
            this.keptAside = keptAside;
            this.conflicts = conflicts;
        }
    }

    /**
     * Sync replaced the file of {@code path} with another device's copy, but this device holds a
     * copy based on the file as it was: {@code mine} (what the screen shows), or the unsaved slice
     * in memory when null. Brings the two together page by page against the file both started
     * from ({@link SyncMerge}): what either side added stays. Writes the result, keeps it in
     * memory and returns it for the screen; null when the file is still the one {@code mine} is
     * based on (nothing to do).
     *
     * <p>When the two cannot be merged (the PDF is not here, its pages do not line up), the
     * other device's copy is taken and this one is set aside in {@link #keptDir}, never dropped.
     */
    Reconciled reconcile(String path, JSONObject mine) {
        String name = path != null ? index.get(path) : null;
        if (name == null) return null;
        File f = new File(dir, name);
        synchronized (FILES) {
            Stamp now = Stamp.of(f);
            // Gone (deleted by sync): what is here is written back on the next save.
            if (now == null || now.equals(known.get(name))) return null;
            if (mine == null) mine = dirty.contains(path) ? cache.get(path) : null;
            try {
                byte[] theirs = readAll(f);
                File kf = knownFile(name);
                byte[] base = known.containsKey(name) && kf.isFile() ? readAll(kf) : null;
                JSONObject baseSlice = base != null ? parse(base) : null;
                byte[] out = theirs;
                File kept = null;
                int conflicts = 0;
                // Nothing changed here since the file it is based on: take the new one as it is.
                if (mine != null && (baseSlice == null || !sameContent(mine, baseSlice))) {
                    byte[] mineBytes = toBytes(mine);
                    SyncMerge.Result r = null;
                    try {
                        r = SyncMerge.merge(base, mineBytes, System.currentTimeMillis(), theirs,
                                f.lastModified(), pdfs.apply(path));
                    } catch (Exception | OutOfMemoryError e) {
                        Log.w(TAG, "could not merge " + path, e);
                    }
                    if (r == null) {
                        kept = keepAside(name, mineBytes);
                    } else if (!r.sameAsTheirs) {
                        out = r.merged;
                        conflicts = r.conflicts;
                        writeBytesAtomic(f, out);
                    }
                }
                remember(name);
                JSONObject slice = parse(out);
                if (slice == null) throw new Exception("unreadable");
                JSONArray view = mine != null ? mine.optJSONArray("matrix") : null;
                if (view != null) slice.put("matrix", view);
                else applyView(path, slice);
                cache.put(path, slice);
                dirty.remove(path);
                Log.i(TAG, "merged " + path + " with the copy sync brought"
                        + (kept != null ? " (could not merge: this device's copy kept as " + kept.getName() + ")" : ""));
                return new Reconciled(slice, kept, conflicts);
            } catch (Throwable t) {
                // Left as it is: the slice stays unwritten and changed, the file stays the other's.
                Log.e(TAG, "could not merge " + path + " with the copy sync brought", t);
                return null;
            }
        }
    }

    /**
     * The document's file is the one its slice in memory was read from or last written as, and
     * nothing of it waits to be written: what is in memory is what the file holds.
     */
    boolean isCurrent(String path) {
        String name = path != null ? index.get(path) : null;
        if (name == null || dirty.contains(path) || !cache.containsKey(path)) return false;
        Stamp now = Stamp.of(new File(dir, name));
        return now != null && now.equals(known.get(name));
    }

    /** Where the document is viewed on this device moved, and nothing else (see {@link #views}). */
    void noteViewOnly(String path, JSONArray matrix) {
        if (path != null && matrix != null && matrix.length() == 9) noteView(path, matrix);
    }

    /**
     * A slice's document, apart from what belongs to the device ({@link ChangedOnlyWriter#DEVICE_FIELDS}),
     * as it is now: containers copied, values shared. Strokes stay the very objects (a stroke's JSON is
     * never changed, only replaced; see Stroke#json), so this costs next to nothing.
     */
    static JSONObject freezeDocument(JSONObject slice) throws Exception {
        JSONObject out = new JSONObject();
        for (java.util.Iterator<String> it = slice.keys(); it.hasNext(); ) {
            String k = it.next();
            if (ChangedOnlyWriter.DEVICE_FIELDS.contains(k)) continue;
            Object v = slice.get(k);
            if (k.equals("strokes") && v instanceof JSONArray) {
                JSONArray a = (JSONArray) v, refs = new JSONArray();
                for (int i = 0; i < a.length(); i++) refs.put(a.opt(i));
                out.put(k, refs);
            } else {
                out.put(k, freeze(v));
            }
        }
        return out;
    }

    private static Object freeze(Object v) throws Exception {
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v, c = new JSONObject();
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                c.put(k, freeze(o.get(k)));
            }
            return c;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v, c = new JSONArray();
            for (int i = 0; i < a.length(); i++) c.put(freeze(a.opt(i)));
            return c;
        }
        return v;
    }

    /** {@link #freezeDocument} of {@code slice} says the same as {@code frozen}. */
    static boolean sameDocument(JSONObject frozen, JSONObject slice) throws Exception {
        return sameValue(frozen, freezeDocumentShallow(slice));
    }

    /** The document fields of a slice, without copying anything. */
    private static JSONObject freezeDocumentShallow(JSONObject slice) throws Exception {
        JSONObject out = new JSONObject();
        for (java.util.Iterator<String> it = slice.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!ChangedOnlyWriter.DEVICE_FIELDS.contains(k)) out.put(k, slice.get(k));
        }
        return out;
    }

    private static boolean sameValue(Object x, Object y) {
        if (x == y) return true;
        if (x == null || y == null) return false;
        if (x instanceof JSONObject && y instanceof JSONObject) {
            JSONObject a = (JSONObject) x, b = (JSONObject) y;
            if (a.length() != b.length()) return false;
            for (java.util.Iterator<String> it = a.keys(); it.hasNext(); ) {
                String k = it.next();
                if (!b.has(k) || !sameValue(a.opt(k), b.opt(k))) return false;
            }
            return true;
        }
        if (x instanceof JSONArray && y instanceof JSONArray) {
            JSONArray a = (JSONArray) x, b = (JSONArray) y;
            if (a.length() != b.length()) return false;
            for (int i = 0; i < a.length(); i++) if (!sameValue(a.opt(i), b.opt(i))) return false;
            return true;
        }
        if (x instanceof Number && y instanceof Number) {
            return ((Number) x).doubleValue() == ((Number) y).doubleValue();
        }
        return x.equals(y);
    }

    /** Same ink, text, images and pages (the view and the pen do not count). */
    static boolean sameContent(JSONObject a, JSONObject b) {
        String[] keys = {"strokes", "images", "textFields", "pageLooks", "pageCount", "blankPrefix",
                "pageBg", "plainPaper", "pageStyle", "pageRuleScale", "blankOwned", "webBlocks",
                SyncMerge.CONFLICTS_KEY};
        for (String k : keys) {
            Object x = a.opt(k), y = b.opt(k);
            if (x == null || y == null) {
                if (x != y) return false;
                continue;
            }
            if (!x.toString().equals(y.toString())) return false;
        }
        return true;
    }

    /**
     * A document whose file is there but does not read: a copy goes to {@link #keptDir} (Earlier
     * versions lists it), before anything can be saved over it. @return the copy, or null
     */
    File keepUnreadable(String path) {
        String name = path != null ? index.get(path) : null;
        File f = name != null ? new File(dir, name) : null;
        if (f == null || !f.isFile() || f.length() == 0) return null;
        try {
            return keepAside(name, readAll(f));
        } catch (Exception | OutOfMemoryError e) {
            Log.e(TAG, "could not keep the unreadable " + name, e);
            return null;
        }
    }

    private File keepAside(String name, byte[] data) {
        try {
            if (!keptDir.isDirectory() && !keptDir.mkdirs()) return null;
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss-SSS'Z'", java.util.Locale.ROOT);
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            File dest = new File(keptDir, fmt.format(new java.util.Date()) + "-" + name);
            writeBytesAtomic(dest, data);
            return dest;
        } catch (Exception e) {
            Log.e(TAG, "could not keep this device's copy of " + name, e);
            return null;
        }
    }

    private static byte[] toBytes(JSONObject o) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(64 * 1024);
        java.io.Writer w = new java.io.OutputStreamWriter(bytes, StandardCharsets.UTF_8);
        AppStateStore.writeJson(w, o);
        w.flush();
        return bytes.toByteArray();
    }

    private static JSONObject parse(byte[] data) {
        try {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(File f) throws java.io.IOException {
        return java.nio.file.Files.readAllBytes(f.toPath());
    }

    private static void writeBytesAtomic(File target, byte[] data) throws java.io.IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("could not write " + target.getName());
        }
    }

    /** Replaces the file with this JSON, unless it already holds exactly that (see {@link ChangedOnlyWriter}). */
    private static void writeAtomic(File target, JSONObject o) throws Exception {
        ChangedOnlyWriter.write(target, w -> AppStateStore.writeJson(w, o));
    }

    private static final java.util.regex.Pattern FIRST_FIELD = java.util.regex.Pattern.compile(
            "^\\s*\\{\\s*\"documentPath\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** A slice's document path from the first bytes of its file; null when it is not laid out that way. */
    static String peekDocumentPath(File f) {
        if (!f.isFile() || f.length() == 0) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] head = new byte[4096];
            int n = in.read(head);
            if (n <= 0) return null;
            java.util.regex.Matcher m = FIRST_FIELD.matcher(new String(head, 0, n, StandardCharsets.UTF_8));
            if (!m.find()) return null;
            return new JSONObject("{\"p\":\"" + m.group(1) + "\"}").optString("p", null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The saved state of {@code path} as its file has it, read beside a running store and without
     * one (no window open); null if there is none or it is larger than {@code max} bytes. Any thread.
     */
    static JSONObject readSaved(File base, String path, long max) {
        File dir = new File(base, DIR);
        JSONObject index = readJson(new File(dir, INDEX));
        String name = index != null ? index.optString(path, "") : "";
        File f = new File(dir, name.isEmpty() ? fileNameFor(path) : name);
        if (f.length() > max) return null;
        synchronized (FILES) {
            return readJson(f);
        }
    }

    /** Whether there is a saved state file for {@code path} (whatever is in it). Any thread. */
    static boolean hasSaved(File base, String path) {
        File dir = new File(base, DIR);
        JSONObject index = readJson(new File(dir, INDEX));
        String name = index != null ? index.optString(path, "") : "";
        return new File(dir, name.isEmpty() ? fileNameFor(path) : name).length() > 0;
    }

    private static JSONObject readJson(File f) {
        if (!f.isFile() || f.length() == 0) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            // One unreadable document must not take the app down; it opens without ink.
            Log.e(TAG, "unreadable document state " + f.getName(), t);
            return null;
        }
    }

    private static String fileNameFor(String path) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(path.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format("%02x", d[i]));
            return sb + ".json";
        } catch (Exception e) {
            return Integer.toHexString(path.hashCode()) + ".json";
        }
    }
}
