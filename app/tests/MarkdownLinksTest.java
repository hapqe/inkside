package me.hapke.inkside;

public final class MarkdownLinksTest {
    private static int failed = 0;

    private static void check(String doc, String target, String want) {
        String got = MarkdownLinks.resolve(doc, target);
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) {
            failed++;
            System.out.println("FAIL " + doc + " + " + target + " -> " + got + " (want " + want + ")");
        }
    }

    public static void main(String[] args) {
        check("notes/a.md", "b.md", "notes/b.md");
        check("notes/a.md", "./img/x.png", "notes/img/x.png");
        check("notes/sub/a.md", "../b.md#part", "notes/b.md");
        check("notes/a.md", "/Shared/Quick notes.md", "Shared/Quick notes.md");
        check("notes/a.md", "Quick%20notes.md", "notes/Quick notes.md");
        check("notes/a.md", "a+b.md?x=1", "notes/a+b.md");
        check("notes/a.md", "<my file.md>", "notes/my file.md");
        check("a.md", "b.md", "b.md");
        check("a.md", "../etc/passwd", null);
        check("notes/a.md", "../../x", null);
        check("notes/a.md", "", null);
        check("notes/a.md", "#top", null);
        check("notes/a.md", "..", null);
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("MarkdownLinksTest: ok");
    }
}
