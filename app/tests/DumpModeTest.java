package me.hapke.inkside;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Calendar;
import java.util.Date;

/** DumpMode: a day heading per day, a time per message, appends into Shared/Dump.md. */
public class DumpModeTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** The computer: one file, written only when it is still the expected copy. */
    static final class Fake implements DumpMode.Computer {
        byte[] data;
        long mtime = 1000;
        boolean offline;
        String raceOnce;

        String text() {
            return data == null ? null : new String(data, StandardCharsets.UTF_8);
        }

        void put(String t) {
            data = t.getBytes(StandardCharsets.UTF_8);
            mtime += 7;
        }

        @Override
        public DumpMode.Copy read(String rel) throws Exception {
            if (offline) throw new java.io.IOException("offline");
            return new DumpMode.Copy(data == null ? null : data.clone(), data == null ? -1 : data.length, mtime);
        }

        @Override
        public boolean write(String rel, byte[] d, long m, DumpMode.Copy expect) throws Exception {
            if (offline) throw new java.io.IOException("offline");
            if (raceOnce != null) {
                put(raceOnce);
                raceOnce = null;
            }
            boolean same = expect.data == null ? data == null
                    : data != null && data.length == expect.size && mtime == expect.mtime;
            if (!same) return false;
            data = d.clone();
            mtime = m;
            return true;
        }
    }

    private static Date at(int day, int h, int m) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(2026, Calendar.DECEMBER, day, h, m);
        return c.getTime();
    }

    public static void main(String[] args) throws Exception {
        check(DumpMode.appended(null, "  \n ", at(9, 14, 3)) == null, "blank is dropped");
        check(DumpMode.appended("x", null, at(9, 14, 3)) == null, "null is dropped");

        String a = DumpMode.appended(null, "\n first thought \n", at(9, 14, 3));
        check(a.equals("# Dump\n\n## 2026-12-09, Wednesday\n\n_14:03_\nfirst thought\n"), "new file: [" + a + "]");

        String b = DumpMode.appended(a, "second\n\n## not a day\nmore", at(9, 14, 20));
        check(b.equals(a + "\n_14:20_\nsecond\n\n## not a day\nmore\n"), "same day, no new heading: [" + b + "]");

        String c = DumpMode.appended(b, "next day", at(10, 8, 0));
        check(c.equals(b + "\n## 2026-12-10, Thursday\n\n_08:00_\nnext day\n"), "new day heading: [" + c + "]");

        String d = DumpMode.appended("my own notes", "x", at(10, 8, 0));
        check(d.startsWith("my own notes\n\n## 2026-12-10"), "hand-written file kept: [" + d + "]");

        File dir = Files.createTempDirectory("dump").toFile();
        File file = new File(dir, DumpMode.REL_PATH);
        File lock = new File(dir, "lock/dump.lock");
        check(DumpMode.append(file, "one", at(9, 9, 0), lock), "append one");
        check(!DumpMode.append(file, " ", at(9, 9, 0), lock), "blank not appended");
        check(DumpMode.append(file, "two", at(9, 9, 1), lock), "append two");
        String got = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        check(got.equals("# Dump\n\n## 2026-12-09, Wednesday\n\n_09:00_\none\n\n_09:01_\ntwo\n"), "file: [" + got + "]");

        // onto: the copy that holds the other, null when both changed apart.
        check("".equals(DumpMode.onto(null, null)), "onto: nothing anywhere");
        check("ab".equals(DumpMode.onto("a", "ab")), "onto: computer has more");
        check("ab".equals(DumpMode.onto("ab", "a")), "onto: here has more");
        check("x".equals(DumpMode.onto(null, "x")), "onto: only on the computer");
        check(DumpMode.onto("ab", "ac") == null, "onto: changed apart");

        // dump: straight to the computer too, appending to what another device put there.
        Fake pc = new Fake();
        File file2 = new File(dir, "two/" + DumpMode.REL_PATH);
        check(DumpMode.dump(file2, "first", at(9, 10, 0), lock, pc) == DumpMode.Landed.EVERYWHERE, "dump to computer");
        String here2 = read(file2);
        check(here2.equals(pc.text()), "computer has the same: [" + pc.text() + "]");
        check(pc.mtime == file2.lastModified(), "same time both sides (sync adopts it)");
        pc.put(pc.text() + "\n_10:05_\nfrom the pad\n");
        check(DumpMode.dump(file2, "second", at(9, 10, 6), lock, pc) == DumpMode.Landed.EVERYWHERE, "dump after pad");
        String want = "# Dump\n\n## 2026-12-09, Wednesday\n\n_10:00_\nfirst\n\n_10:05_\nfrom the pad\n\n_10:06_\nsecond\n";
        check(read(file2).equals(want), "pad's entry kept here: [" + read(file2) + "]");
        check(pc.text().equals(want), "and on the computer: [" + pc.text() + "]");

        // Someone writes on the computer between our read and our write: read again, keep both.
        pc.raceOnce = pc.text() + "\n_10:07_\nrace\n";
        check(DumpMode.dump(file2, "third", at(9, 10, 8), lock, pc) == DumpMode.Landed.EVERYWHERE, "dump after race");
        check(pc.text().equals(want + "\n_10:07_\nrace\n\n_10:08_\nthird\n"), "race kept: [" + pc.text() + "]");
        check(read(file2).equals(pc.text()), "here = computer after race");

        // Offline: here only.
        pc.offline = true;
        check(DumpMode.dump(file2, "offline", at(9, 11, 0), lock, pc) == DumpMode.Landed.HERE, "offline: here");
        check(read(file2).endsWith("_11:00_\noffline\n") && !pc.text().contains("offline"), "offline not on computer");
        pc.offline = false;
        // Back online: the computer is behind, here holds it all, so it goes up whole.
        check(DumpMode.dump(file2, "online", at(9, 11, 5), lock, pc) == DumpMode.Landed.EVERYWHERE, "online again");
        check(pc.text().contains("offline") && pc.text().equals(read(file2)), "catches up");

        // Edited apart on both sides: here only, the computer's copy untouched (sync keeps both).
        String theirs = "# Dump\nedited on the Mac\n";
        pc.put(theirs);
        check(DumpMode.dump(file2, "apart", at(9, 12, 0), lock, pc) == DumpMode.Landed.HERE, "apart: here");
        check(pc.text().equals(theirs), "computer copy left alone");

        // No computer linked.
        check(DumpMode.dump(file2, "alone", at(9, 12, 1), lock, null) == DumpMode.Landed.HERE, "no computer");
        check(DumpMode.dump(file2, "  ", at(9, 12, 1), lock, pc) == DumpMode.Landed.NOTHING, "blank: nothing");

        if (failures == 0) System.out.println("DumpModeTest: all passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
