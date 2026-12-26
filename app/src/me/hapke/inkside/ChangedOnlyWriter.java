package me.hapke.inkside;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * Writes a file atomically, but only when what it would hold differs from what it holds.
 *
 * <p>A document's ink is rewritten on every save, whatever caused the save (a chat message, a
 * panel moving). When nothing in it changed, replacing the file anyway gave it a new timestamp,
 * and sync took that for an edit and sent the whole thing (10 MB for a long document) to the
 * other devices, again and again. Here the new content is written to a temporary file, streamed
 * (never held whole in memory), and its checksum and length are compared with the file in place;
 * if they match the temporary file is dropped and the original is left alone, timestamp included.
 */
final class ChangedOnlyWriter {
    private ChangedOnlyWriter() {}

    /** Produces the file's content. */
    interface Body {
        void write(Writer w) throws Exception;
    }

    /** Replaces the file unless it already holds exactly this content. */
    static boolean write(File target, Body body) throws Exception {
        return write(target, body, false);
    }

    /**
     * @param ignoreDeviceFields a document's slice also holds where the view is (pan and zoom)
     *     and the pen it was last written with ({@link #DEVICE_FIELDS}). Those belong to the
     *     device, not to the document: when they are all that differs the file is left as it is.
     *     Otherwise every scroll made it look edited, and so did merely showing a copy pulled from
     *     another device (this device's pen goes into it), which then counted as a local edit and
     *     could win a sync over the other device's newer ink.
     * @return true when the file was replaced, false when it already held this content
     */
    static boolean write(File target, Body body, boolean ignoreDeviceFields) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        CRC32 crc = new CRC32();
        long length;
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            CheckedOutputStream checked = new CheckedOutputStream(out, crc);
            Writer w = new BufferedWriter(new OutputStreamWriter(checked, StandardCharsets.UTF_8), 64 * 1024);
            body.write(w);
            w.flush();
            length = tmp.length();
            if (target.isFile() && target.length() == length && sameChecksum(target, crc.getValue())) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
            if (ignoreDeviceFields && target.isFile() && sameExceptDeviceFields(tmp, target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
            out.getFD().sync();
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw t;
        }
        // Straight over the old one, never deleting it first: killed (or listed by a sync pass) in
        // between, the document's ink was gone here, and sync deleted it on the computer too.
        if (!tmp.renameTo(target)) throw new IOException("could not write " + target.getName());
        return true;
    }

    private static final byte[] MATRIX_KEY = "\"matrix\":[".getBytes(StandardCharsets.UTF_8);

    /**
     * Where the view matrix's numbers sit in a slice file, [start, end) as byte offsets of the
     * "[...]" — it is written near the end of the file, after the ink — or null when not found.
     */
    static long[] matrixSpan(File f) throws IOException {
        long len = f.length();
        int tail = (int) Math.min(len, 16 * 1024);
        byte[] buf = new byte[tail];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(len - tail);
            raf.readFully(buf);
        }
        int at = -1;
        for (int i = tail - MATRIX_KEY.length; i >= 0; i--) {
            boolean hit = true;
            for (int k = 0; k < MATRIX_KEY.length; k++) {
                if (buf[i + k] != MATRIX_KEY[k]) { hit = false; break; }
            }
            if (hit) { at = i; break; }
        }
        if (at < 0) return null;
        int open = at + MATRIX_KEY.length - 1; // the '['
        int close = -1;
        for (int i = open + 1; i < tail; i++) {
            byte b = buf[i];
            if (b == ']') { close = i; break; }
            // A matrix is plain numbers: anything else means this is not it.
            if (!((b >= '0' && b <= '9') || b == '.' || b == '-' || b == '+' || b == 'e' || b == 'E' || b == ',' || b == ' ')) return null;
        }
        if (close < 0) return null;
        return new long[]{len - tail + open, len - tail + close + 1};
    }

    /**
     * The fields written from the view matrix on that belong to the device: the view, the pen and
     * the tool (opening a document puts this device's back anyway). Everything else after the
     * matrix, and everything before it, still counts.
     */
    static final java.util.Set<String> DEVICE_FIELDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "matrix", "baseThicknessPx", "inkColor", "inkName",
            // The tool in hand and what it picks up: switching to the eraser rewrote the whole
            // document, and sync sent all of it (10 MB for a long one) to every other device.
            "eraseMode", "selectInk", "selectImages", "lassoSelectInk", "lassoSelectImages",
            "eraseSelectInk", "eraseSelectImages", "eraseSelectHighlighter", "eraseSelectText",
            "lassoSelectHighlighter", "lassoSelectText"));

    /**
     * Same bytes up to the view matrix (the ink), and the same fields after it once the device's
     * own ({@link #DEVICE_FIELDS}) are left out.
     */
    private static boolean sameExceptDeviceFields(File a, File b) throws IOException {
        long[] sa = matrixSpan(a);
        long[] sb = matrixSpan(b);
        if (sa == null || sb == null) return false;
        long headA = sa[0] - (MATRIX_KEY.length - 1), headB = sb[0] - (MATRIX_KEY.length - 1);
        if (headA != headB) return false;
        java.util.Map<String, String> ta = tailFields(a, headA), tb = tailFields(b, headB);
        if (ta == null || tb == null) return false;
        ta.keySet().removeAll(DEVICE_FIELDS);
        tb.keySet().removeAll(DEVICE_FIELDS);
        if (!ta.equals(tb)) return false;
        return maskedChecksum(a, new long[]{headA, a.length()}) == maskedChecksum(b, new long[]{headB, b.length()});
    }

    /**
     * The top-level fields from {@code from} (where {@code "matrix":} starts) to the end of the
     * file, as name → the value's JSON text; null when it does not read as such.
     */
    static java.util.Map<String, String> tailFields(File f, long from) throws IOException {
        long n = f.length() - from;
        if (n <= 0 || n > 16 * 1024) return null;
        byte[] buf = new byte[(int) n];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(from);
            raf.readFully(buf);
        }
        String s = new String(buf, StandardCharsets.UTF_8);
        java.util.Map<String, String> out = new java.util.HashMap<>();
        int i = 0, len = s.length();
        while (true) {
            while (i < len && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ',')) i++;
            if (i >= len) return null;
            if (s.charAt(i) == '}') break;
            if (s.charAt(i) != '"') return null;
            int keyEnd = stringEnd(s, i);
            if (keyEnd < 0) return null;
            String key = s.substring(i + 1, keyEnd);
            i = keyEnd + 1;
            while (i < len && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= len || s.charAt(i) != ':') return null;
            i++;
            int start = i, depth = 0;
            while (i < len) {
                char c = s.charAt(i);
                if (c == '"') {
                    i = stringEnd(s, i);
                    if (i < 0) return null;
                } else if (c == '[' || c == '{') {
                    depth++;
                } else if (c == ']' || c == '}') {
                    if (depth == 0) break;
                    depth--;
                } else if (c == ',' && depth == 0) {
                    break;
                }
                i++;
            }
            if (i >= len) return null;
            out.put(key, s.substring(start, i).trim());
        }
        // Only whitespace may follow the closing brace.
        for (int k = i + 1; k < len; k++) if (!Character.isWhitespace(s.charAt(k))) return null;
        return out;
    }

    /** Index of the quote closing the string that opens at {@code open}, or -1. */
    private static int stringEnd(String s, int open) {
        for (int i = open + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') i++;
            else if (c == '"') return i;
        }
        return -1;
    }

    private static long maskedChecksum(File f, long[] span) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[64 * 1024];
        long pos = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                long end = pos + n;
                if (end <= span[0] || pos >= span[1]) {
                    crc.update(buf, 0, n);
                } else {
                    if (span[0] > pos) crc.update(buf, 0, (int) (span[0] - pos));
                    if (span[1] < end) crc.update(buf, (int) (span[1] - pos), (int) (end - span[1]));
                }
                pos = end;
            }
        }
        return crc.getValue();
    }

    private static boolean sameChecksum(File f, long expected) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) >= 0) crc.update(buf, 0, n);
        }
        return crc.getValue() == expected;
    }
}
