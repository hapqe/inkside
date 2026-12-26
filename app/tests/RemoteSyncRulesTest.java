package me.hapke.inkside;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * The rules one sync pass applies per path, without a device: what to do with a file given both
 * sides and the record of the last pass (decide), what is mirrored (wanted), which copy of ink or
 * a chat stays (mineWins, hasContent, keepsChat), conflict names. The private ones are reached by
 * reflection so RemoteSync does not have to change for its tests. See run_remote_sync_rules_test.sh.
 */
public class RemoteSyncRulesTest {
    static int failed;
    static Method decide, wanted, conflictName, topFolder;
    static Constructor<?> entryC, baseC;
    static Object sync;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    static Object e(long size, long mtime) throws Exception {
        return entryC.newInstance(size, mtime);
    }

    static Object b(long size, long localMtime, long remoteMtime) throws Exception {
        return baseC.newInstance(size, localMtime, remoteMtime);
    }

    static String d(String p, Object l, Object r, Object base) throws Exception {
        return (String) decide.invoke(sync, p, l, r, base);
    }

    static void dec(String name, String p, Object l, Object r, Object base, String want) throws Exception {
        String got = d(p, l, r, base);
        check(name, want == null ? got == null : want.equals(got), "want " + want + " got " + got);
    }

    static boolean w(String p, boolean dir) throws Exception {
        return (Boolean) wanted.invoke(null, p, dir);
    }

    static byte[] u(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        Class<?> rs = RemoteSync.class;
        Class<?> entry = Class.forName("me.hapke.inkside.RemoteSync$Entry");
        Class<?> base = Class.forName("me.hapke.inkside.RemoteSync$Base");
        entryC = entry.getDeclaredConstructor(long.class, long.class);
        entryC.setAccessible(true);
        baseC = base.getDeclaredConstructor(long.class, long.class, long.class);
        baseC.setAccessible(true);
        decide = rs.getDeclaredMethod("decide", String.class, entry, entry, base);
        decide.setAccessible(true);
        wanted = rs.getDeclaredMethod("wanted", String.class, boolean.class);
        wanted.setAccessible(true);
        conflictName = rs.getDeclaredMethod("conflictName", String.class);
        conflictName.setAccessible(true);
        topFolder = rs.getDeclaredMethod("topFolder", String.class);
        topFolder.setAccessible(true);
        // decide() reads no fields: an instance without its constructor (which needs a device) will do.
        java.lang.reflect.Field uf = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        sync = ((sun.misc.Unsafe) uf.get(null)).allocateInstance(rs);

        String f = "notes/a.pdf", ink = RemoteSync.STATE_PREFIX + "abc.json", chat = RemoteSync.CHAT_PREFIX + "c1.json";

        // ---- decide: one side only ----
        dec("nothing anywhere, never seen: nothing", f, null, null, null, null);
        dec("gone on both since the last pass: forget it", f, null, null, b(1, 1, 1), "forget");
        dec("new here: push", f, e(5, 10), null, null, "push");
        dec("new on the computer: pull", f, null, e(5, 10), null, "pull");
        dec("deleted on the computer, unchanged here: delete here", f, e(5, 10), null, b(5, 10, 20), "deleteLocal");
        dec("deleted here, unchanged there: delete there", f, null, e(5, 20), b(5, 10, 20), "deleteRemote");
        dec("deleted on the computer but edited here: the edit goes back up", f, e(6, 11), null, b(5, 10, 20), "push");
        dec("deleted here but edited there: the edit comes back", f, null, e(6, 21), b(5, 10, 20), "pull");
        dec("deleted here, only touched there (same size, new time): it comes back", f, null, e(5, 99), b(5, 10, 20), "pull");

        // ---- decide: both sides, never seen together ----
        dec("first sync, same size and time: adopt", f, e(5, 10), e(5, 10), null, "adopt");
        dec("first sync, same size, other time: compare (conflict)", f, e(5, 10), e(5, 11), null, "conflict");
        dec("first sync, same time, other size: conflict", f, e(5, 10), e(6, 10), null, "conflict");

        // ---- decide: both sides, with a record ----
        dec("unchanged on both: nothing", f, e(5, 10), e(5, 20), b(5, 10, 20), null);
        dec("changed here: push", f, e(6, 11), e(5, 20), b(5, 10, 20), "push");
        dec("only its time changed here: push", f, e(5, 11), e(5, 20), b(5, 10, 20), "push");
        dec("changed there: pull", f, e(5, 10), e(7, 21), b(5, 10, 20), "pull");
        dec("changed on both: conflict", f, e(6, 11), e(7, 21), b(5, 10, 20), "conflict");
        dec("changed on both to the same size and time: adopt", f, e(6, 30), e(6, 30), b(5, 10, 20), "adopt");
        dec("ink changed on the computer to an older copy than here: conflict (the newer wins there)", ink, e(5, 100), e(9, 50), b(5, 100, 40), "conflict");
        dec("ink changed on the computer to a newer copy: pull", ink, e(5, 100), e(9, 150), b(5, 100, 40), "pull");
        dec("a chat changed on the computer to an older copy: conflict", chat, e(5, 100), e(9, 50), b(5, 100, 40), "conflict");
        dec("a plain file changed there to an older time: pulled all the same", f, e(5, 100), e(9, 50), b(5, 100, 40), "pull");
        dec("ink changed there to exactly this copy's time: pull", ink, e(5, 100), e(9, 100), b(5, 100, 40), "pull");

        // ---- wanted: the same files as the computer's manifest lists ----
        String[][] files = {
                {"a.pdf", "y"}, {"proj/sub/a.py", "y"}, {".projects.json", "y"}, {"proj/.ccproject", "y"},
                {".artifacts/w.html", "y"}, {"visualizations/w.viz", "y"},
                {".DS_Store", "n"}, {"proj/.env", "n"}, {"a.pdf.tmp", "n"}, {".git/HEAD", "n"},
                {"proj/node_modules/x.js", "n"}, {"proj/__pycache__/x.pyc", "n"}, {"build/out.pdf", "n"},
                {"proj/venv/bin/python", "n"}, {"dist/x", "n"}, {"env/x", "n"},
                {".canvas/state.json", "n"}, {".trash/x.pdf", "n"},
                {ink, "y"}, {chat, "y"}, {".inkside/other.json", "n"}, {".inkside/doc_states/sub/x.json", "n"},
                {"build", "y"}, {"notbuild/x", "y"}, {"proj/.artifacts/w.html", "y"},
        };
        for (String[] c : files) {
            check("wanted " + c[0] + " = " + c[1], w(c[0], false) == c[1].equals("y"), "");
        }
        check("folders: .inkside is walked only through its own lists", !w(".inkside", true), "");
        check("folders: a dependency folder is not walked", !w("proj/node_modules", true), "");
        check("folders: .artifacts is", w(".artifacts", true), "");
        // Only what the pass lists here can be weighed against the computer's copy: a file the
        // computer has under the ink or chat folder that the tablet does not list would be pulled,
        // be missing here on the next pass and be deleted on the computer as "deleted here".
        check("the ink folder's own index is not mirrored", !w(RemoteSync.STATE_PREFIX + "index.json", false), "");
        check("nor anything there that is not a document's ink", !w(RemoteSync.STATE_PREFIX + "notes.txt", false), "");
        check("nor anything in the chat folder that is not a chat", !w(RemoteSync.CHAT_PREFIX + "x.tmp.part", false), "");

        // ---- which copy stays ----
        String empty = "{\"documentPath\":\"a.pdf\",\"strokes\":[],\"images\":[],\"textFields\":[]}";
        String written = "{\"documentPath\":\"a.pdf\",\"strokes\":[{\"c\":1}],\"images\":[],\"textFields\":[]}";
        String picture = "{\"documentPath\":\"a.pdf\",\"strokes\":[],\"images\":[{\"id\":\"i\"}],\"textFields\":[]}";
        check("an empty document has no content", !RemoteSync.hasContent(u(empty)), "");
        check("strokes are content", RemoteSync.hasContent(u(written)), "");
        check("an image alone is content", RemoteSync.hasContent(u(picture)), "");
        check("ink beats no ink, even when older", !RemoteSync.mineWins(ink, u(empty), 200, u(written), 100), "");
        check("...from either side", RemoteSync.mineWins(ink, u(written), 100, u(empty), 200), "");
        check("both with ink: the newer", RemoteSync.mineWins(ink, u(written), 200, u(picture), 100)
                && !RemoteSync.mineWins(ink, u(written), 100, u(picture), 200), "");
        check("the same time: this device (both devices then keep their own, and merge later)",
                RemoteSync.mineWins(ink, u(written), 100, u(picture), 100), "");
        check("chats and files: the newer, whatever is in them", !RemoteSync.mineWins(chat, u(written), 100, u(empty), 200)
                && !RemoteSync.mineWins(f, u(written), 100, u(empty), 200), "");
        String spaced = "{\"documentPath\": \"a.pdf\", \"strokes\": [], \"images\": [], \"textFields\": []}";
        check("an empty document written with spaces still has no content", !RemoteSync.hasContent(u(spaced)), "");
        String partial = "{\"documentPath\":\"a.pdf\",\"strokes\":[]}";
        check("an empty document missing its image and text lists has no content", !RemoteSync.hasContent(u(partial)), "");
        String textInside = "{\"strokes\":[],\"images\":[],\"textFields\":[{\"text\":\"x\"}],\"x\":{\"textFields\":[]}}";
        check("an empty list nested elsewhere does not hide the real one's content", RemoteSync.hasContent(u(textInside)), "");

        check("a value that reads like a key is not one", !RemoteSync.hasContent(u(
                "{\"documentPath\":\"strokes\",\"note\":\"\\\"strokes\\\":[1]\",\"strokes\":[],\"images\":[],\"textFields\":[]}")), "");
        check("escaped quotes in text do not confuse it", RemoteSync.hasContent(u(
                "{\"title\":\"a \\\" b\",\"strokes\":[ {\"c\":1} ]}")), "");
        check("strokes: null is no content", !RemoteSync.hasContent(u("{\"strokes\":null,\"images\":[]}")), "");
        check("not JSON at all: no content", !RemoteSync.hasContent(u("")) && !RemoteSync.hasContent(u("garbage")), "");
        check("a file cut off inside its strokes still shows the strokes it has",
                RemoteSync.hasContent(u("{\"strokes\":[{\"c\":1},{\"c\"")), "");
        check("a file cut off right after its empty lists has none", !RemoteSync.hasContent(u("{\"strokes\":[],\"images\":[")), "");
        StringBuilder big = new StringBuilder("{\"documentPath\":\"a.pdf\",\"webBlocks\":[");
        for (int i = 0; i < 300_000; i++) big.append(i == 0 ? "" : ",").append("{\"strokes\":[],\"t\":\"x\\\"y\"}");
        big.append("],\"strokes\":[],\"images\":[],\"textFields\":[{\"id\":\"t\"}]}");
        long t0 = System.nanoTime();
        boolean bigHas = RemoteSync.hasContent(u(big.toString()));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("a " + (big.length() / 1_000_000) + " MB file with text at the very end: content, in " + ms + " ms", bigHas && ms < 2000, "");

        // ---- chats that each went their own way ----
        check("the longer chat is kept", Conversations.keepsChat("abcd", "abc") && !Conversations.keepsChat("abc", "abcd"), "");
        check("same length: the same one on both devices", Conversations.keepsChat("abd", "abc") != Conversations.keepsChat("abc", "abd"), "");
        check("identical: neither replaces the other", !Conversations.keepsChat("abc", "abc"), "");
        check("non-ASCII text decides the same way everywhere",
                Conversations.keepsChat("grüße", "grusse") != Conversations.keepsChat("grusse", "grüße"), "");

        // ---- names ----
        check("conflict name keeps the folder and extension",
                "notes/a (conflict).pdf".equals(conflictName.invoke(null, "notes/a.pdf")), String.valueOf(conflictName.invoke(null, "notes/a.pdf")));
        check("conflict name of a file without extension", "README (conflict)".equals(conflictName.invoke(null, "README")), "");
        check("conflict name of a dot file keeps the dot name whole", ".projects (conflict).json".equals(conflictName.invoke(null, ".projects.json"))
                || ".projects.json (conflict)".equals(conflictName.invoke(null, ".projects.json")), String.valueOf(conflictName.invoke(null, ".projects.json")));
        check("conflict name of a double extension keeps the last", "a.tar (conflict).gz".equals(conflictName.invoke(null, "a.tar.gz")), "");
        check("conflict name: a dot in a folder name is not an extension", "v1.2/notes (conflict)".equals(conflictName.invoke(null, "v1.2/notes")),
                String.valueOf(conflictName.invoke(null, "v1.2/notes")));
        check("top folder", "proj".equals(topFolder.invoke(null, "proj/a/b.pdf")) && "".equals(topFolder.invoke(null, "a.pdf")), "");

        System.out.println(failed == 0 ? "\nall passed" : "\n" + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
