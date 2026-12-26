package me.hapke.inkside;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.Inflater;

/**
 * Tells whether a PDF is nothing but empty white pages, as {@link PdfDocumentIo#createBlankA4}
 * and the computer's page tools write them. Such a document is drawn as paper, with no page
 * bitmaps, and grows by a page without being opened again. Anything not recognised counts as
 * content: the answer "blank" must never hide something that is in the file.
 */
final class BlankPdf {
    /** An empty page takes some 400 bytes; a file far beyond that is not worth reading here. */
    private static final int MAX_BYTES = 1 << 20;
    private static final int MAX_STREAM = 1 << 20;
    private static final String[] CONTENT_MARKS = {
            "/XObject", "/Font", "/Annots", "/AcroForm", "/Encrypt", "/Shading", "/Pattern"};

    private BlankPdf() {}

    static boolean isBlank(byte[] pdf) {
        if (pdf == null || pdf.length < 8 || pdf.length > MAX_BYTES) return false;
        // One char per byte, so positions in the text are positions in the file.
        String s = new String(pdf, StandardCharsets.ISO_8859_1);
        if (!s.startsWith("%PDF-")) return false;
        int at = 0;
        while (true) {
            int start = s.indexOf("stream", at);
            if (hasContentMark(s.substring(at, start < 0 ? s.length() : start))) return false;
            if (start < 0) return true;
            int data = start + 6;
            if (data < s.length() && s.charAt(data) == '\r') data++;
            if (data < s.length() && s.charAt(data) == '\n') data++;
            int end = s.indexOf("endstream", data);
            if (end < 0) return false;
            String dict = s.substring(Math.max(at, s.lastIndexOf(" obj", start)), start);
            if (!dict.contains("/XRef")) {
                String body = s.substring(data, end);
                if (dict.contains("/Filter")) {
                    if (!dict.contains("/FlateDecode") || dict.contains("/DecodeParms")) return false;
                    body = inflate(pdf, data, end - data);
                    if (body == null) return false;
                }
                if (dict.contains("/ObjStm") ? hasContentMark(body) : !drawsOnlyWhite(body)) return false;
            }
            at = end + 9;
        }
    }

    private static boolean hasContentMark(String s) {
        for (String m : CONTENT_MARKS) if (s.contains(m)) return true;
        return false;
    }

    /** Only operators that place and fill white rectangles; a fill before white is chosen is black. */
    static boolean drawsOnlyWhite(String content) {
        boolean white = false;
        java.util.ArrayList<String> args = new java.util.ArrayList<>();
        for (String t : content.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            char c = t.charAt(0);
            if (c == '/' || c == '-' || c == '.' || c >= '0' && c <= '9') {
                args.add(t);
                continue;
            }
            switch (t) {
                case "q": case "cm": case "re": case "W": case "W*": case "n": case "gs":
                    break;
                case "Q":
                    white = false;  // the colour from before the matching q, which is not tracked
                    break;
                case "RG": case "G":
                    break;  // stroke colour; nothing here strokes
                case "rg": case "g":
                    white = !args.isEmpty();
                    for (String a : args) white &= a.equals("1") || a.equals("1.0");
                    break;
                case "f": case "F": case "f*":
                    if (!white) return false;
                    break;
                default:
                    return false;
            }
            args.clear();
        }
        return true;
    }

    private static String inflate(byte[] b, int off, int len) {
        Inflater inf = new Inflater();
        try {
            inf.setInput(b, off, len);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) return null;
                out.write(buf, 0, n);
                if (out.size() > MAX_STREAM) return null;
            }
            return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
        } catch (java.util.zip.DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }
}
