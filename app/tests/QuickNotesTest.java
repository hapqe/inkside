package me.hapke.inkside;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** QuickNotes: the block a note becomes, and appends that never lose one another. */
public class QuickNotesTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        Date when = new Date(1_700_000_000_000L);

        check(QuickNotes.block("", when) == null, "empty is dropped");
        check(QuickNotes.block("  \n \n\t", when) == null, "blank is dropped");
        check(QuickNotes.block(null, when) == null, "null is dropped");

        String one = QuickNotes.block("Buy milk", when);
        check(one.startsWith("## Buy milk\n_") && one.endsWith("_\n"), "title only: " + one);

        String two = QuickNotes.block("\n\n Call Anna \nabout Friday\n\nand the keys\n\n\n", when);
        check(two.startsWith("## Call Anna\n_"), "title trimmed: " + two);
        check(two.endsWith("\n\nabout Friday\n\nand the keys\n"), "body kept: " + two);

        String hashed = QuickNotes.block("# heading?\nx", when);
        check(hashed.startsWith("## heading?\n"), "leading # removed: " + hashed);

        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 30; i++) longLine.append("word").append(i).append(' ');
        String lng = QuickNotes.block(longLine.toString().trim(), when);
        String title = lng.substring(3, lng.indexOf('\n'));
        check(title.length() <= QuickNotes.MAX_TITLE && title.endsWith("…"), "long title cut: " + title);
        check(lng.contains(longLine.toString().trim()), "long first line kept in body");

        check(QuickNotes.appended(null, "B\n").equals("# Quick notes\n\nB\n"), "new file has header");
        check(QuickNotes.appended("x", "B\n").equals("x\n\nB\n"), "missing newline added");

        // Many saves at once: every note is in the file afterwards.
        File dir = Files.createTempDirectory("quicknotes").toFile();
        File file = new File(dir, "workspace/" + QuickNotes.REL_PATH);
        File lock = new File(dir, "nobackup/quick-notes.lock");
        int n = 40;
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int k = i;
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    QuickNotes.append(file, QuickNotes.block("note " + k + "\nbody " + k, when), lock);
                } catch (Exception e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                }
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        for (Thread t : threads) t.join();
        check(errors.isEmpty(), "no errors: " + errors);
        String all = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        check(all.startsWith(QuickNotes.HEADER), "header once at the top");
        check(all.indexOf(QuickNotes.HEADER, 1) < 0, "header not repeated");
        for (int i = 0; i < n; i++) check(all.contains("## note " + i + "\n"), "note " + i + " kept");
        check(!new File(file.getPath() + ".tmp").exists(), "no temp file left");

        // Reading the file back (the explorer's Inbox) and taking a note out of it.
        List<QuickNotes.Note> notes = QuickNotes.parse(all);
        check(notes.size() == n, "parsed " + notes.size() + " of " + n);
        String doc = QuickNotes.appended(null, QuickNotes.block("Shopping\nmilk\n## not a note\neggs", when));
        doc = QuickNotes.appended(doc, QuickNotes.block("Only a title", when));
        doc = QuickNotes.appended(doc, lng);
        List<QuickNotes.Note> three = QuickNotes.parse(doc);
        check(three.size() == 3, "typed heading stays in the body: " + three.size());
        check(three.get(0).title.equals("Shopping"), "title: " + three.get(0).title);
        check(three.get(0).body.equals("milk\n## not a note\neggs"), "body: " + three.get(0).body);
        check(three.get(0).text().equals("Shopping\nmilk\n## not a note\neggs"), "text: " + three.get(0).text());
        check(three.get(0).when.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}"), "when: " + three.get(0).when);
        check(three.get(1).text().equals("Only a title") && three.get(1).body.isEmpty(), "title-only text");
        check(three.get(2).text().equals(longLine.toString().trim()), "long first line not doubled: " + three.get(2).text());
        String less = QuickNotes.without(doc, three.get(1));
        List<QuickNotes.Note> two2 = QuickNotes.parse(less);
        check(two2.size() == 2 && two2.get(0).title.equals("Shopping") && two2.get(1).title.equals(three.get(2).title),
                "middle note removed");
        check(less.startsWith(QuickNotes.HEADER) && !less.contains("\n\n\n"), "no blank lines piled up: " + less);
        String noLast = QuickNotes.without(less, two2.get(1));
        check(noLast.endsWith("eggs\n"), "last removed, ends cleanly: [" + noLast + "]");
        check(QuickNotes.without(noLast, two2.get(1)) == null, "gone note is not found");
        Files.write(file.toPath(), doc.getBytes(StandardCharsets.UTF_8));
        check(QuickNotes.remove(file, three.get(0), lock), "remove from file");
        check(!QuickNotes.remove(file, three.get(0), lock), "second remove finds nothing");
        check(QuickNotes.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).size() == 2,
                "file has two left");
        check(QuickNotes.parse("# Quick notes\n").isEmpty() && QuickNotes.parse(null).isEmpty(), "no notes");

        System.out.println(failures == 0 ? "QuickNotesTest: all passed" : "QuickNotesTest: " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
