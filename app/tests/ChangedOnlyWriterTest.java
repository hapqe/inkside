package me.hapke.inkside;

import java.io.File;
import java.nio.file.Files;

/** Run: javac -d /tmp/cow ../src/me/hapke/inkside/ChangedOnlyWriter.java ChangedOnlyWriterTest.java && java -cp /tmp/cow me.hapke.inkside.ChangedOnlyWriterTest */
public class ChangedOnlyWriterTest {
    static int failed;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("cow").toFile();
        File f = new File(dir, "slice.json");
        String big = "{\"strokes\":[" + "1,".repeat(200_000) + "2],\"matrix\":[1,0,0]}";

        check("first write creates the file", ChangedOnlyWriter.write(f, w -> w.write(big)) && f.isFile());
        long stamp = 1_700_000_000_000L;
        f.setLastModified(stamp);
        long before = f.lastModified();

        check("identical content is not written", !ChangedOnlyWriter.write(f, w -> w.write(big)));
        check("...and the timestamp is untouched", f.lastModified() == before);
        check("...and no temporary file is left", !new File(dir, "slice.json.tmp").exists());

        String moved = big.replace("[1,0,0]", "[2,0,0]");
        check("a change of one character is written", ChangedOnlyWriter.write(f, w -> w.write(moved)));
        check("...and the file holds it", new String(Files.readAllBytes(f.toPath()), "UTF-8").equals(moved));
        check("...with a new timestamp", f.lastModified() != before);

        String sameLength = moved.replace("[2,0,0]", "[3,0,0]");
        check("same length, different content is written", ChangedOnlyWriter.write(f, w -> w.write(sameLength)));

        File missing = new File(dir, "other.json");
        check("a file that does not exist yet is written", ChangedOnlyWriter.write(missing, w -> w.write("{}")));

        try {
            ChangedOnlyWriter.write(f, w -> { w.write("partial"); throw new IllegalStateException("boom"); });
            check("a failing writer throws", false);
        } catch (IllegalStateException e) {
            check("a failing writer throws", true);
        }
        check("...and leaves the old file intact", new String(Files.readAllBytes(f.toPath()), "UTF-8").equals(sameLength));
        check("...and no temporary file", !new File(dir, "slice.json.tmp").exists());

        // The view position is the device's, not the document's.
        File doc = new File(dir, "doc.json");
        String ink = "{\"documentPath\":\"r.pdf\",\"strokes\":[" + "[1,2,3],".repeat(50_000) + "[4]],\"textFields\":[],";
        String tailKeys = ",\"baseThicknessPx\":6.6,\"inkColor\":-14494738,\"inkName\":\"cyan\",\"eraseMode\":false}";
        String m1 = "\"matrix\":[1.0962146520614624,0,214,0,1.0962146520614624,-9455,0,0,1]";
        String m2 = "\"matrix\":[1.5,0,87,0,1.5,-14927.5,0,0,1]";
        check("a slice is written first", ChangedOnlyWriter.write(doc, w -> w.write(ink + m1 + tailKeys), true));
        doc.setLastModified(stamp);
        check("only the view moved: left alone", !ChangedOnlyWriter.write(doc, w -> w.write(ink + m2 + tailKeys), true));
        check("...timestamp and old view kept", doc.lastModified() == stamp
                && new String(Files.readAllBytes(doc.toPath()), "UTF-8").contains("-9455"));
        check("without the flag a view change is a change", ChangedOnlyWriter.write(doc, w -> w.write(ink + m2 + tailKeys)));
        doc.setLastModified(stamp);
        String moreInk = ink.replace("[4]]", "[4],[5]]");
        check("ink changed (view too): written", ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m1 + tailKeys), true));
        check("...with the new view", new String(Files.readAllBytes(doc.toPath()), "UTF-8").contains("-9455"));
        doc.setLastModified(stamp);
        // Showing a copy pulled from another device puts this device's pen into it: not an edit.
        String otherPen = tailKeys.replace("cyan", "red").replace("6.6", "12").replace("-14494738", "-8044022");
        check("only the pen changed: left alone", !ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m2 + otherPen), true));
        check("...timestamp kept", doc.lastModified() == stamp);
        // The tool in hand is the device's too: the eraser did not change the document.
        String otherTool = tailKeys.replace("\"eraseMode\":false", "\"eraseMode\":true");
        check("only the tool changed: left alone", !ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m1 + otherTool), true));
        check("...timestamp kept", doc.lastModified() == stamp);
        String otherSetting = tailKeys.replace("}", ",\"syncConflicts\":{\"dx\":675}}");
        check("a document field after the matrix changed: written",
                ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m1 + otherSetting), true));
        doc.setLastModified(stamp);
        String extraField = otherSetting.replace("}", ",\"zz\":\"a, \\\"b}\"}");
        check("a new field after the matrix: written", ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m1 + extraField), true));
        doc.setLastModified(stamp);
        check("...same again with another pen: left alone",
                !ChangedOnlyWriter.write(doc, w -> w.write(moreInk + m2 + extraField.replace("cyan", "red")), true));
        String lessInk = moreInk.replace("[4],[5]]", "[4],[6]]");
        check("ink changed, pen too: written", ChangedOnlyWriter.write(doc, w -> w.write(lessInk + m1 + otherPen), true));
        File noMatrix = new File(dir, "plain.json");
        ChangedOnlyWriter.write(noMatrix, w -> w.write("{\"a\":1}"), true);
        check("a file without a matrix compares as a whole", ChangedOnlyWriter.write(noMatrix, w -> w.write("{\"a\":2}"), true));
        String tricky = "{\"textFields\":[{\"text\":\"say \\\"matrix\\\":[1,2] ok\"}],\"zz\":1}";
        ChangedOnlyWriter.write(noMatrix, w -> w.write(tricky), true);
        check("text containing the key is not mistaken for the matrix",
                ChangedOnlyWriter.write(noMatrix, w -> w.write(tricky.replace("zz\":1", "zz\":2")), true));


        // Deleted first and renamed after, the file was gone for a moment: sync took that for a deletion.
        File watched = new File(dir, "watched.json");
        ChangedOnlyWriter.write(watched, w -> w.write("0"));
        java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger gone = new java.util.concurrent.atomic.AtomicInteger();
        Thread looker = new Thread(() -> {
            while (on.get()) if (!watched.exists()) gone.incrementAndGet();
        });
        looker.start();
        for (int i = 1; i <= 1500; i++) {
            String v = String.valueOf(i);
            ChangedOnlyWriter.write(watched, w -> w.write(v));
        }
        on.set(false);
        looker.join();
        check("a file being replaced is never missing (missing " + gone.get() + " times)", gone.get() == 0);

        System.exit(failed == 0 ? 0 : 1);
    }
}
