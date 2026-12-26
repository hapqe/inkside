package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

/**
 * A device's saved ink must never be written over a copy sync just brought in. Replays what
 * happened on 2026-10-17: a phone, its screen still showing a day-old copy of a document, pulled
 * the evening's handwriting, then saved its screen over it and sent that back.
 * See run_document_state_store_test.sh. Optional args (real ink): the copy both started from,
 * the copy on the phone's screen, the copy sync brought; then the PDF's page width, height, count.
 */
public class DocumentStateStoreTest {
    static int failed;
    static final String DOC = "lang/lang.pdf";
    static final float STRIDE = 842f + DocumentPages.PAGE_GAP;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        synthetic();
        unchangedDocument();
        deletedAndBack();
        if (args.length >= 6) realInk(args);
        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** A deleted document's handwriting comes back with it, also one restored under another name. */
    static void deletedAndBack() throws Exception {
        File profile = Files.createTempDirectory("dss-deleted").toFile();
        DocumentStateStore store = new DocumentStateStore(profile);
        JSONObject ink = slice(3);
        withStroke(ink, 0, 50, 50, 0xFF000000);
        store.put(DOC, copy(ink));
        store.put("lang/b.pdf", copy(ink));
        store.put("language/c.pdf", copy(ink));
        flush(store);

        store.discard(DOC);
        flush(store);
        check("a deleted document has no saved ink", !store.has(DOC), "");
        // A new start in between: Recently deleted is used days later.
        store = new DocumentStateStore(profile);
        store.restoreDiscarded(DOC, "lang/lang (2).pdf");
        JSONObject back = store.get("lang/lang (2).pdf");
        check("restored, its ink is back at the new path", back != null && count(back) == count(ink), "" + back);

        store.discard("lang/b.pdf");
        store.discard("language/c.pdf");
        store.restoreDiscarded("lang", "lang");
        check("a restored folder brings back the ink in it", store.has("lang/b.pdf"), "");
        check("but not that of a folder whose name only starts alike", !store.has("language/c.pdf"), "");

        JSONObject newer = copy(ink);
        withStroke(newer, 1, 70, 70, 0xFF00FF00);
        store.put("language/c.pdf", newer);
        store.restoreDiscarded("language/c.pdf", "language/c.pdf");
        check("ink that is there already is not replaced", count(store.get("language/c.pdf")) == count(newer), "");
    }

    /** What a save may leave unwritten: only a document whose content is the same as last saved. */
    static void unchangedDocument() throws Exception {
        JSONObject saved = slice(3);
        withStroke(saved, 0, 50, 50, 0xFF000000);
        saved.put("matrix", new JSONArray("[1,0,0,0,1,0,0,0,1]"));
        saved.put("eraseMode", false);
        JSONObject frozen = DocumentStateStore.freezeDocument(saved);

        JSONObject scrolled = copy(saved);
        scrolled.put("matrix", new JSONArray("[2,0,5,0,2,9,0,0,1]"));
        scrolled.put("eraseMode", true);
        check("a scroll or a tool is no change to the document", DocumentStateStore.sameDocument(frozen, scrolled), "");

        JSONObject drawn = copy(saved);
        withStroke(drawn, 1, 70, 70, 0xFF00FF00);
        check("a new stroke is", !DocumentStateStore.sameDocument(frozen, drawn), "");

        // The saved slice's arrays changed in place afterwards: the frozen copy still knows what was saved.
        withStroke(saved, 2, 90, 90, 0xFF0000FF);
        check("a slice changed after its save is still seen as changed", !DocumentStateStore.sameDocument(frozen, saved), "");

        JSONObject paged = copy(frozen);
        paged.put("pageCount", 4);
        check("another page count is", !DocumentStateStore.sameDocument(frozen, paged), "");

        // isCurrent: only while the file is the one the store read or wrote, with nothing pending.
        File profile = Files.createTempDirectory("dss-current").toFile();
        DocumentStateStore store = new DocumentStateStore(profile);
        store.put(DOC, copy(frozen));
        check("a document waiting to be written is not current", !store.isCurrent(DOC), "");
        flush(store);
        check("written, it is", store.isCurrent(DOC), "");
        File file = sliceFile(profile);
        Thread.sleep(20);
        java.nio.file.Files.write(file.toPath(), (read(file).toString() + " ").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        file.setLastModified(file.lastModified() + 5000);
        check("replaced by sync, it is not", !store.isCurrent(DOC), "");
    }

    static void synthetic() throws Exception {
        SyncMerge.Pdf pdf = new SyncMerge.Pdf(595f, 842f, 3);
        JSONObject base = slice(3);
        withStroke(base, 0, 50, 50, 0xFF000000);

        // The phone opens the document: the store reads the file.
        File profile = Files.createTempDirectory("dss").toFile();
        DocumentStateStore store = new DocumentStateStore(profile);
        store.setPdfs(p -> pdf);
        store.put(DOC, copy(base));
        flush(store);
        File file = sliceFile(profile);
        DocumentStateStore reopened = new DocumentStateStore(profile);
        reopened.setPdfs(p -> pdf);
        store = reopened;
        JSONObject screen = copy(store.get(DOC));

        // Another device wrote on page 1; sync brings it in.
        JSONObject theirs = withStroke(copy(base), 1, 100, 100, 0xFFFF0000);
        syncWrites(store, file, theirs, 1_790_000_000_000L);

        // The phone saves its screen (older ink, nothing new on it).
        store.put(DOC, copy(screen));
        DocumentStateStore.Snapshot snap = flush(store);
        check("a save does not write over the copy sync just brought", has(read(file), 0xFFFF0000, 100, STRIDE + 100),
                "strokes=" + count(read(file)));
        check("...it reports the document as changed by sync", snap.diverged.contains(DOC), String.valueOf(snap.diverged));
        store.divergedAfterFlush(snap, DOC);

        // The screen is merged with the new file: nothing new here, so it simply takes it.
        DocumentStateStore.Reconciled r = store.reconcile(DOC, copy(screen));
        check("the screen takes the other device's ink", r != null && has(r.slice, 0xFFFF0000, 100, STRIDE + 100)
                && count(r.slice) == 2 && r.keptAside == null, r == null ? "null" : "strokes=" + count(r.slice));
        check("...and the file is left as sync brought it", count(read(file)) == 2, "strokes=" + count(read(file)));

        // Next: a stroke drawn here (page 2) while another device wrote on page 0.
        JSONObject shown = copy(r.slice);
        withStroke(shown, 2, 200, 200, 0xFF0000FF);
        JSONObject theirs2 = withStroke(copy(read(file)), 0, 300, 300, 0xFF00FF00);
        syncWrites(store, file, theirs2, 1_790_000_100_000L);
        store.put(DOC, copy(shown));
        snap = flush(store);
        check("a save with a new stroke does not write over sync's copy either",
                snap.diverged.contains(DOC) && has(read(file), 0xFF00FF00, 300, 300), String.valueOf(snap.diverged));
        r = store.reconcile(DOC, shown);
        JSONObject f = read(file);
        check("both new strokes are kept, on the file and on screen",
                r != null && count(r.slice) == 4 && has(r.slice, 0xFF0000FF, 200, 2 * STRIDE + 200)
                        && has(r.slice, 0xFF00FF00, 300, 300) && count(f) == 4 && has(f, 0xFF0000FF, 200, 2 * STRIDE + 200),
                r == null ? "null" : "screen=" + count(r.slice) + " file=" + count(f));
        check("...with no conflict", r != null && r.conflicts == 0, r == null ? "" : String.valueOf(r.conflicts));

        // After the merge, saving works as usual again.
        withStroke(r.slice, 1, 400, 400, 0xFF123456);
        store.put(DOC, copy(r.slice));
        snap = flush(store);
        check("after the merge a save writes again", snap.diverged.isEmpty() && count(read(file)) == 5,
                "file=" + count(read(file)));
        String[] bases = new File(profile, "doc_states_known").list();
        check("...and an ordinary save copies nothing aside", bases == null || bases.length == 0,
                java.util.Arrays.toString(bases));

        // A document not open, with an unsaved change, is merged when sync brings a new copy.
        JSONObject pending = withStroke(copy(read(file)), 2, 500, 500, 0xFFABCDEF);
        store.put(DOC, pending);
        JSONObject theirs3 = withStroke(copy(read(file)), 0, 600, 600, 0xFF654321);
        syncWrites(store, file, theirs3, 1_790_000_200_000L);
        store.reloadFromFiles(java.util.Collections.singletonList(file.getName()),
                java.util.Collections.emptyList(), "other.pdf");
        f = read(file);
        check("an unsaved change of a closed document is merged with what sync brought",
                count(f) == 7 && has(f, 0xFFABCDEF, 500, 2 * STRIDE + 500) && has(f, 0xFF654321, 600, 600),
                "file=" + count(f));

        // When the two cannot be merged, the other device's copy stays and this one is set aside.
        store.setPdfs(p -> null);
        JSONObject screenNow = copy(store.get(DOC));
        JSONObject mineEdit = withStroke(copy(screenNow), 1, 700, 700, 0xFF777777);
        JSONObject theirs4 = withStroke(copy(screenNow), 1, 800, 800, 0xFF888888);
        syncWrites(store, file, theirs4, 1_790_000_300_000L);
        r = store.reconcile(DOC, mineEdit);
        check("no merge possible: the other's copy is kept on file", has(read(file), 0xFF888888, 800, STRIDE + 800),
                "file=" + count(read(file)));
        check("...and this device's copy is set aside, not lost", r != null && r.keptAside != null
                && has(new JSONObject(new String(Files.readAllBytes(r.keptAside.toPath()), StandardCharsets.UTF_8)),
                0xFF777777, 700, STRIDE + 700), r == null ? "null" : String.valueOf(r.keptAside));
    }

    /** The real document: the phone's copy and screen against the evening's ink. */
    static void realInk(String[] a) throws Exception {
        JSONObject base = load(a[0]), screen = load(a[1]), pulled = load(a[2]);
        SyncMerge.Pdf pdf = new SyncMerge.Pdf(Float.parseFloat(a[3]), Float.parseFloat(a[4]), Integer.parseInt(a[5]));
        File profile = Files.createTempDirectory("dss-real").toFile();
        DocumentStateStore store = new DocumentStateStore(profile);
        store.setPdfs(p -> pdf);
        store.importNow(DOC, base);
        store.saveIndexNow();
        store.get(DOC);
        File file = sliceFile(profile);
        syncWrites(store, file, pulled, System.currentTimeMillis() - 5000);
        store.put(DOC, copy(screen));
        DocumentStateStore.Snapshot snap = flush(store);
        check("real ink: the phone's save leaves the evening's ink alone", count(read(file)) == count(pulled),
                "file=" + count(read(file)) + " pulled=" + count(pulled));
        check("...and reports it", snap.diverged.contains(DOC), String.valueOf(snap.diverged));
        DocumentStateStore.Reconciled r = store.reconcile(DOC, copy(screen));
        Set<String> got = packed(read(file)), want = packed(pulled);
        Set<String> lost = new HashSet<>(want);
        lost.removeAll(got);
        check("real ink: after the merge every stroke of the evening is there (" + want.size() + ")",
                r != null && lost.isEmpty(), "lost=" + lost.size() + " kept=" + (r != null ? r.keptAside : null));
        check("...on screen too", r != null && packed(r.slice).containsAll(want), "");
        check("...and the images", r != null && r.slice.getJSONArray("images").length() >= pulled.getJSONArray("images").length(),
                r == null ? "" : r.slice.getJSONArray("images").length() + " < " + pulled.getJSONArray("images").length());
    }

    /** What RemoteSync does when it pulls a file. */
    static void syncWrites(DocumentStateStore store, File f, JSONObject o, long mtime) throws Exception {
        synchronized (DocumentStateStore.FILES) {
            store.keepBase(f);
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            Files.write(tmp.toPath(), bytes(o));
            if (!tmp.renameTo(f)) throw new Exception("rename");
            f.setLastModified(mtime);
        }
    }

    static DocumentStateStore.Snapshot flush(DocumentStateStore store) {
        DocumentStateStore.Snapshot snap = store.snapshotDirty();
        String failure = store.flush(snap);
        if (failure != null) throw new IllegalStateException(failure);
        return snap;
    }

    static File sliceFile(File profile) {
        File[] fs = new File(profile, "doc_states").listFiles((d, n) -> n.endsWith(".json") && !n.equals("index.json"));
        return fs[0];
    }

    static JSONObject slice(int pages) throws Exception {
        JSONObject s = new JSONObject();
        s.put("documentPath", DOC);
        s.put("pageCount", pages);
        s.put("blankOwned", false);
        s.put("blankPrefix", 0);
        s.put("strokes", new JSONArray());
        s.put("images", new JSONArray());
        s.put("textFields", new JSONArray());
        JSONArray m = new JSONArray();
        for (float v : new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}) m.put(v);
        s.put("matrix", m);
        return s;
    }

    static JSONObject withStroke(JSONObject slice, int page, float x, float y, int color) throws Exception {
        float top = page * STRIDE;
        JSONObject s = new JSONObject();
        s.put("color", color);
        s.put("colorName", "test");
        s.put("packed", pack(new float[]{x, top + y, 3, x + 20, top + y + 5, 3, x + 40, top + y, 3}));
        slice.getJSONArray("strokes").put(s);
        return slice;
    }

    static String pack(float[] xyw) {
        ByteBuffer b = ByteBuffer.allocate(xyw.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : xyw) b.putFloat(v);
        return java.util.Base64.getEncoder().encodeToString(b.array());
    }

    static float[] unpack(String s) {
        ByteBuffer b = ByteBuffer.wrap(java.util.Base64.getDecoder().decode(s)).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[b.remaining() / 4];
        for (int i = 0; i < out.length; i++) out[i] = b.getFloat();
        return out;
    }

    static boolean has(JSONObject slice, int color, float x, float y) throws Exception {
        JSONArray a = slice.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            if (s.optInt("color") != color) continue;
            float[] p = unpack(s.getString("packed"));
            if (Math.abs(p[0] - x) < 0.01 && Math.abs(p[1] - y) < 0.05) return true;
        }
        return false;
    }

    static int count(JSONObject slice) throws Exception {
        return slice.getJSONArray("strokes").length();
    }

    /** Strokes by where they are and how they look (a merge may move none of them). */
    static Set<String> packed(JSONObject slice) throws Exception {
        Set<String> out = new HashSet<>();
        JSONArray a = slice.getJSONArray("strokes");
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            out.add(s.optInt("color") + ":" + s.optString("packed"));
        }
        return out;
    }

    static JSONObject read(File f) throws Exception {
        return load(f.getPath());
    }

    static JSONObject load(String path) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8));
    }

    static byte[] bytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    static JSONObject copy(JSONObject o) throws Exception {
        return new JSONObject(o.toString());
    }
}
