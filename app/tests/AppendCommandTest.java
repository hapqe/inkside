package me.hapke.inkside;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;

/** AppendCommand: which messages are "add this to xyz.md", and appends that only append. */
public class AppendCommandTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    private static void parses(String msg, String name, String content) {
        AppendCommand.Parsed p = AppendCommand.parse(msg);
        check(p != null && p.name.equalsIgnoreCase(name) && p.content.equals(content),
                "\"" + msg + "\" → " + (p == null ? "null" : p.name + " / \"" + p.content + "\""));
    }

    private static void ordinary(String msg) {
        check(AppendCommand.parse(msg) == null, "ordinary: \"" + msg + "\"");
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        parses("Add this to ideas.md: try the radial menu", "ideas", "try the radial menu");
        parses("add this to ideas.md try the radial menu", "ideas", "try the radial menu");
        parses("Add to xyz.md: milk", "xyz", "milk");
        parses("Try the radial menu, add this to ideas.md.", "ideas", "Try the radial menu");
        parses("Try the radial menu. Add this to ideas dot md", "ideas", "Try the radial menu");
        parses("Buy milk, put it in shopping MD.", "shopping", "Buy milk");
        parses("Append to the file called todo.md: call Anna", "todo", "call Anna");
        parses("Add this to my notes markdown - line one\nline two", "notes", "line one\nline two");
        parses("Add this to ideas.md", "ideas", "");
        parses("Please add this to Ideas.md: x", "Ideas", "x");

        ordinary("Can you add this to ideas.md?");
        ordinary("Add a section to README.md about installing");
        ordinary("What is in ideas.md");
        ordinary("Add this to the markdown");
        ordinary("add it to my md");
        ordinary("");
        ordinary(null);

        check(AppendCommand.fileName("Ideas").equals("ideas.md"), "dictated capital lowered");
        check(AppendCommand.fileName("README").equals("README.md"), "all caps kept");

        check(AppendCommand.addition("", "a").equals("a\n"), "new file");
        check(AppendCommand.addition("x", "a").equals("\n\na\n"), "after text");
        check(AppendCommand.addition("x\n", "a").equals("\na\n"), "after a line");
        check(AppendCommand.addition("\n\n", "a").equals("a\n"), "after a blank line");

        File root = Files.createTempDirectory("append-cmd").toFile();
        File lock = new File(root.getParentFile(), root.getName() + ".lock");
        File proj = new File(root, "Uni/Math");
        check(proj.mkdirs(), "project dir");

        // Missing everywhere: made in the project folder.
        File made = AppendCommand.resolve(root, "Uni/Math", "ideas");
        check(made.equals(new File(proj, "ideas.md")), "new in project: " + made);
        // In the top folder: found there, case ignored.
        File top = new File(root, "Todo.md");
        Files.write(top.toPath(), "# Todo\n- one".getBytes(StandardCharsets.UTF_8));
        check(AppendCommand.resolve(root, "Uni/Math", "todo").equals(top), "found at the top");
        // Deeper elsewhere: found.
        File deep = new File(root, "Other/Sub/log.md");
        check(deep.getParentFile().mkdirs(), "deep dir");
        Files.write(deep.toPath(), "x\n".getBytes(StandardCharsets.UTF_8));
        check(AppendCommand.resolve(root, ".", "log").equals(deep), "found below");
        // Outside the workspace is never the project.
        check(AppendCommand.resolve(root, "../..", "zz").equals(new File(root, "zz.md")), "no escape");

        // Appends keep what was there, byte for byte.
        AppendCommand.append(top, "two", lock);
        check(read(top).equals("# Todo\n- one\n\ntwo\n"), "appended: " + read(top));
        File saved = AppendCommand.save(root, "Uni/Math", AppendCommand.parse("add this to ideas.md: first"), lock);
        check(saved != null && read(saved).equals("first\n"), "created");
        check(AppendCommand.relPath(root, saved).equals("Uni/Math/ideas.md"), "rel path");
        check(AppendCommand.save(root, ".", AppendCommand.parse("add this to ideas.md"), lock) == null,
                "nothing to add: nothing written");

        // Many at once never lose one another.
        File many = new File(root, "many.md");
        int n = 40;
        CountDownLatch go = new CountDownLatch(1);
        Thread[] ts = new Thread[n];
        for (int i = 0; i < n; i++) {
            final int k = i;
            ts[i] = new Thread(() -> {
                try {
                    go.await();
                    AppendCommand.append(many, "line " + k, lock);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            ts[i].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        String all = read(many);
        for (int i = 0; i < n; i++) check(all.contains("line " + i + "\n"), "kept line " + i);

        if (failures == 0) System.out.println("AppendCommandTest: all passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
