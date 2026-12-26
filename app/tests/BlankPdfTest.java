package me.hapke.inkside;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.zip.Deflater;

/** Arguments: "blank=<file>" / "content=<file>" also check real files. */
public final class BlankPdfTest {
    static int failed;

    static void check(String what, boolean want, byte[] pdf) {
        boolean got = BlankPdf.isBlank(pdf);
        if (got != want) failed++;
        System.out.println((got == want ? "  ok   " : "  FAIL ") + what + " -> " + got);
    }

    static byte[] raw(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    static final String WHITE = "1 0 0 -1 0 842 cm\nq\n0 0 595 842 re\nW* n\n1 1 1 RG 1 1 1 rg\n/G3 gs\n0 0 595 842 re\nf\nQ\n";

    static byte[] page(String res, String content) {
        return raw("%PDF-1.4\n1 0 obj\n<</Length 9>> \nstream\n" + content + "\nendstream\nendobj\n"
                + "2 0 obj\n<</Type /Page\n/Resources <</ProcSet [/PDF /Text /ImageB]" + res + ">>/Contents 1 0 R>>\nendobj\n%%EOF");
    }

    static byte[] packed(String type, String body) {
        Deflater d = new Deflater();
        d.setInput(raw(body));
        d.finish();
        byte[] buf = new byte[4096];
        int n = d.deflate(buf);
        return raw("%PDF-1.7\n1 0 obj\n<</Filter /FlateDecode " + type + ">>\nstream\n"
                + new String(buf, 0, n, StandardCharsets.ISO_8859_1) + "\nendstream\nendobj\n%%EOF");
    }

    public static void main(String[] args) throws Exception {
        check("white page as Android writes it", true, page("", WHITE));
        check("compressed white page", true, packed("", WHITE));
        check("empty pages in an object stream", true, packed("/Type /ObjStm", "<</Type /Page /MediaBox [0 0 595 842]>>"));
        check("font in an object stream", false, packed("/Type /ObjStm", "<</Type /Page /Font 3 0 R>>"));
        check("black fill", false, page("", WHITE.replace("1 1 1 rg", "0 0 0 rg")));
        check("fill with no colour chosen", false, page("", "0 0 9 9 re f"));
        check("fill after the white was dropped", false, page("", WHITE + "0 0 9 9 re f"));
        check("text", false, page("", WHITE + "BT (hi) Tj ET"));
        check("line", false, page("", WHITE + "0 0 m 9 9 l S"));
        check("image", false, page("/XObject <</X 4 0 R>>", WHITE + "/X Do"));
        check("annotations", false, page("/Annots [5 0 R]", WHITE));
        check("unknown filter", false, raw("%PDF-1.4\n1 0 obj\n<</Filter /LZWDecode>>\nstream\nx\nendstream\n%%EOF"));
        check("cut off", false, raw("%PDF-1.4\n1 0 obj\n<<>>\nstream\n1 1 1 rg"));
        check("not a PDF", false, raw("hello, world"));
        for (String a : args) {
            int eq = a.indexOf('=');
            check(a.substring(eq + 1), a.startsWith("blank="), Files.readAllBytes(Paths.get(a.substring(eq + 1))));
        }
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }
}
