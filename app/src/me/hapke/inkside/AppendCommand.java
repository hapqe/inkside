package me.hapke.inkside;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The spoken (or typed) command "add this to xyz.md": a chat message that is not sent to the
 * chat but appended to a markdown file of the workspace. Both forms work, as dictation produces
 * either:
 *
 * <pre>
 * Add this to ideas.md: try the radial menu in landscape
 * Try the radial menu in landscape, add this to ideas.md.
 * </pre>
 *
 * The name is one word; "ideas.md", "ideas dot md", "ideas MD" and "ideas markdown" all name
 * {@code ideas.md}. The file is looked for in the chat's project folder, then at the top of the
 * workspace, then anywhere below it; when it is nowhere, it is created in the project folder
 * (the top, for a chat across all projects). Only ever appended to, never rewritten.
 * <p>
 * Free of Android classes, so it can be tested on the computer (tests/AppendCommandTest.java).
 */
final class AppendCommand {
    /** What a message asked for: {@code content} goes to {@code <name>.md}. */
    static final class Parsed {
        /** The file's name without ".md", as spoken. */
        final String name;
        /** What to append, trimmed; "" when the command named a file but said nothing to add. */
        final String content;

        Parsed(String name, String content) {
            this.name = name;
            this.content = content;
        }
    }

    /** A file name; never a word of the phrase itself ("the markdown" is not {@code the.md}). */
    private static final String NAME = "(?!(?:the|my|a|an|this|that|it|file|markdown|md)\\b)([\\p{L}\\p{N}_-]+)\\s*(?:\\.|\\s+dot\\s+|\\s+)(?:md|markdown)\\b";
    /** "add this to the file xyz.md" and its everyday variants (without the content). */
    private static final String CMD = "(?:please\\s+)?(?:add|append|put|save|write|note)\\s+"
            + "(?:this|that|it|the\\s+following|the\\s+text|these\\s+words)?\\s*"
            + "(?:down\\s+)?(?:to|into|in|onto|at\\s+the\\s+end\\s+of)\\s+"
            + "(?:the\\s+|my\\s+)?(?:markdown\\s+)?(?:file\\s+)?(?:called\\s+|named\\s+)?" + NAME;

    private static final Pattern LEADING = Pattern.compile(
            "^\\s*" + CMD + "[\\s:;,.\\-–—]*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TRAILING = Pattern.compile(
            "[\\s,;.\\-–—]*(?:and\\s+|then\\s+)?" + CMD + "[\\s.!]*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** Saves in one process go one at a time ({@link FileLock} is per process, not per thread). */
    private static final ReentrantLock LOCK = new ReentrantLock();
    /** How deep below the workspace an existing file is searched for. */
    private static final int SEARCH_DEPTH = 4;

    private AppendCommand() {}

    /** The command in {@code message}, or null when it is an ordinary message. */
    static Parsed parse(String message) {
        if (message == null) return null;
        String m = message.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (m.isEmpty()) return null;
        Matcher lead = LEADING.matcher(m);
        if (lead.find()) return new Parsed(lead.group(1), m.substring(lead.end()).trim());
        Matcher tail = TRAILING.matcher(m);
        if (tail.find()) return new Parsed(tail.group(1), m.substring(0, tail.start()).trim());
        return null;
    }

    /**
     * What goes at the end of a file whose last bytes are {@code tail} ("" for a new or empty
     * file) so that {@code content} stands as a paragraph of its own.
     */
    static String addition(String tail, String content) {
        String c = content.replace("\r\n", "\n").replace('\r', '\n').trim() + "\n";
        if (tail.isEmpty()) return c;
        if (tail.endsWith("\n\n")) return c;
        if (tail.endsWith("\n")) return "\n" + c;
        return "\n\n" + c;
    }

    /**
     * The file {@code name} names: an existing one (case ignored, so a dictated "Ideas.md" finds
     * {@code ideas.md}) in {@code projectDir}, then {@code root}, then anywhere below
     * {@code root}; otherwise the path it will be created at in {@code projectDir}.
     * {@code projectRel} is the project folder relative to {@code root}, "" or "." for the top.
     */
    static File resolve(File root, String projectRel, String name) {
        String fileName = fileName(name);
        File projectDir = root;
        if (projectRel != null && !projectRel.isEmpty() && !projectRel.equals(".")) {
            File p = new File(root, projectRel);
            if (inside(root, p) && p.isDirectory()) projectDir = p;
        }
        File hit = child(projectDir, fileName);
        if (hit == null && !projectDir.equals(root)) hit = child(root, fileName);
        if (hit == null) hit = findBelow(root, fileName);
        return hit != null ? hit : new File(projectDir, fileName);
    }

    /** "ideas" → "ideas.md"; a name dictation capitalised at the start only ("Ideas") is lowered. */
    static String fileName(String name) {
        String n = name;
        if (n.length() > 1 && Character.isUpperCase(n.charAt(0)) && n.substring(1).equals(n.substring(1).toLowerCase(Locale.ROOT))) {
            n = Character.toLowerCase(n.charAt(0)) + n.substring(1);
        }
        return n + ".md";
    }

    private static boolean inside(File root, File f) {
        try {
            String r = root.getCanonicalPath();
            String c = f.getCanonicalPath();
            return c.equals(r) || c.startsWith(r + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static File child(File dir, String fileName) {
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        // By the names listed, so a case-blind file system still gives the file's own name.
        for (File k : kids) if (k.isFile() && k.getName().equals(fileName)) return k;
        for (File k : kids) if (k.isFile() && k.getName().equalsIgnoreCase(fileName)) return k;
        return null;
    }

    /** Breadth first, so the shallowest match wins; folders the app keeps for itself are skipped. */
    private static File findBelow(File root, String fileName) {
        ArrayDeque<File> dirs = new ArrayDeque<>();
        ArrayDeque<Integer> depth = new ArrayDeque<>();
        dirs.add(root);
        depth.add(0);
        while (!dirs.isEmpty()) {
            File d = dirs.poll();
            int level = depth.poll();
            File[] kids = d.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                if (k.isFile() && k.getName().equalsIgnoreCase(fileName)) return k;
            }
            if (level >= SEARCH_DEPTH) continue;
            for (File k : kids) {
                String n = k.getName();
                if (k.isDirectory() && !n.startsWith(".") && !n.startsWith("_")) {
                    dirs.add(k);
                    depth.add(level + 1);
                }
            }
        }
        return null;
    }

    /**
     * Carries out {@code p}: finds or makes the file ({@link #resolve}) and appends to it.
     * Returns the file written, or null when there was nothing to add (the file is not touched).
     */
    static File save(File root, String projectRel, Parsed p, File lockFile) throws IOException {
        if (p.content.isEmpty()) return null;
        File file = resolve(root, projectRel, p.name);
        append(file, p.content, lockFile);
        return file;
    }

    /** Told on {@link #SAVER}'s thread how {@link #saveLater} went. */
    interface Done {
        /** {@code file} null with {@code error} null: there was nothing to add. */
        void done(File file, Exception error);
    }

    /** Saves happen off the main thread, one after the other. */
    private static final java.util.concurrent.ExecutorService SAVER =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** {@link #save}, on a background thread; {@code done} hears back there. */
    static void saveLater(File root, String projectRel, Parsed p, File lockFile, Done done) {
        SAVER.execute(() -> {
            try {
                done.done(save(root, projectRel, p, lockFile), null);
            } catch (Exception e) {
                done.done(null, e);
            }
        });
    }

    /** {@code file}'s path under {@code root}, for the note that says where it went. */
    static String relPath(File root, File file) {
        String r = root.getAbsolutePath();
        String f = file.getAbsolutePath();
        return f.startsWith(r + File.separator) ? f.substring(r.length() + 1) : file.getName();
    }

    /**
     * Adds {@code content} to the end of {@code file} (made when missing). The file is only ever
     * appended to — opened for appending, its bytes before never rewritten — under a lock in
     * this process and a file lock on {@code lockFile} across processes (the Quick chat popup
     * runs apart from the app), so two appends in a row never lose one another.
     */
    static void append(File file, String content, File lockFile) throws IOException {
        LOCK.lock();
        try {
            File ld = lockFile.getParentFile();
            if (ld != null && !ld.isDirectory() && !ld.mkdirs()) throw new IOException("cannot create " + ld);
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                String tail = "";
                if (file.isFile() && file.length() > 0) {
                    try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
                        int n = (int) Math.min(2, in.length());
                        byte[] last = new byte[n];
                        in.seek(in.length() - n);
                        in.readFully(last);
                        tail = new String(last, StandardCharsets.ISO_8859_1);
                    }
                }
                byte[] add = addition(tail, content).getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(add);
                    out.getFD().sync();
                }
            }
        } finally {
            LOCK.unlock();
        }
    }
}
