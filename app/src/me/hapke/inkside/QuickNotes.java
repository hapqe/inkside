package me.hapke.inkside;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The quick-notes file, {@code Shared/Quick notes.md} in the tablet's workspace: each note
 * from {@link QuickNoteActivity} is appended to it as one block, newest last:
 *
 * <pre>
 * ## First line of the note
 * _2026-11-20 14:03_
 *
 * The rest of the note.
 * </pre>
 *
 * It is a plain workspace file, so {@link RemoteSync} mirrors it like any other. Kept free of
 * Android classes so it can be tested on the computer (tests/QuickNotesTest.java).
 */
final class QuickNotes {
    static final String REL_PATH = "Shared/Quick notes.md";
    static final String HEADER = "# Quick notes\n";
    /** Longest title; a longer first line is cut and the whole line kept in the body. */
    static final int MAX_TITLE = 80;

    /** Saves in one process go one at a time ({@link FileLock} is per process, not per thread). */
    private static final ReentrantLock LOCK = new ReentrantLock();

    private QuickNotes() {}

    /** The block for {@code text}, or null when there is nothing to keep (empty, only spaces). */
    static String block(String text, Date when) {
        if (text == null) return null;
        String t = text.replace("\r\n", "\n").replace('\r', '\n');
        // Leading blank lines are not the title; trailing ones are not content.
        t = t.replaceAll("^\\s*\\n", "").replaceAll("\\s+$", "");
        if (t.trim().isEmpty()) return null;
        int nl = t.indexOf('\n');
        String first = (nl < 0 ? t : t.substring(0, nl)).trim();
        String body = nl < 0 ? "" : t.substring(nl + 1).replaceAll("^\\s*\\n", "");
        // A heading is one line, and a '#' at its start would change its level.
        String title = first.replaceAll("^#+\\s*", "");
        if (title.isEmpty()) title = first;
        if (title.length() > MAX_TITLE) {
            body = first + (body.isEmpty() ? "" : "\n\n" + body);
            int cut = title.lastIndexOf(' ', MAX_TITLE - 1);
            title = title.substring(0, cut > MAX_TITLE / 2 ? cut : MAX_TITLE - 1).trim() + "…";
        }
        StringBuilder b = new StringBuilder();
        b.append("## ").append(title).append('\n');
        b.append('_').append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(when)).append("_\n");
        if (!body.isEmpty()) b.append('\n').append(body).append('\n');
        return b.toString();
    }

    /** {@code existing} (null when the file is new) with {@code block} added at the end. */
    static String appended(String existing, String block) {
        StringBuilder out = new StringBuilder();
        if (existing == null || existing.trim().isEmpty()) {
            out.append(HEADER);
        } else {
            out.append(existing);
            if (!existing.endsWith("\n")) out.append('\n');
        }
        out.append('\n').append(block);
        return out.toString();
    }

    /** One note as read back from the file (for the explorer's Inbox, {@link QuickNotesInbox}). */
    static final class Note {
        final String title;
        /** The timestamp line's text ({@code 2026-11-20 14:03}). */
        final String when;
        /** Everything under the timestamp, trimmed; "" when the note was one line. */
        final String body;
        /** The block exactly as in the file, so it can be found again to remove it. */
        final String raw;

        Note(String title, String when, String body, String raw) {
            this.title = title;
            this.when = when;
            this.body = body;
            this.raw = raw;
        }

        /** The note as it was typed: the title line, then the body. */
        String text() {
            // A long first line was cut for the title and kept whole at the top of the body.
            if (title.endsWith("…") && body.startsWith(title.substring(0, title.length() - 1).trim())) {
                return body;
            }
            return body.isEmpty() ? title : title + "\n" + body;
        }
    }

    private static final java.util.regex.Pattern WHEN_LINE =
            java.util.regex.Pattern.compile("_(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2})_");

    /**
     * The notes in {@code content}, in file order (oldest first). A note starts at a
     * {@code ## } line directly followed by a timestamp line, so a heading the user typed into
     * a note's body stays part of that body. Text above the first note (the file's header) is
     * not a note.
     */
    static List<Note> parse(String content) {
        List<Note> out = new ArrayList<>();
        if (content == null || content.isEmpty()) return out;
        String c = content.replace("\r\n", "\n");
        List<Integer> starts = new ArrayList<>();
        int pos = 0;
        while (pos < c.length()) {
            int nl = c.indexOf('\n', pos);
            int end = nl < 0 ? c.length() : nl;
            if (c.startsWith("## ", pos) && nl >= 0) {
                int nl2 = c.indexOf('\n', nl + 1);
                String next = c.substring(nl + 1, nl2 < 0 ? c.length() : nl2).trim();
                if (WHEN_LINE.matcher(next).matches()) starts.add(pos);
            }
            pos = end + 1;
        }
        for (int i = 0; i < starts.size(); i++) {
            int s = starts.get(i);
            int e = i + 1 < starts.size() ? starts.get(i + 1) : c.length();
            String raw = c.substring(s, e);
            int nl = raw.indexOf('\n');
            int nl2 = raw.indexOf('\n', nl + 1);
            String title = raw.substring(3, nl).trim();
            java.util.regex.Matcher m = WHEN_LINE.matcher(raw.substring(nl + 1, nl2 < 0 ? raw.length() : nl2).trim());
            String when = m.matches() ? m.group(1) : "";
            String body = nl2 < 0 ? "" : raw.substring(nl2 + 1).replaceAll("^\\s*\\n", "").replaceAll("\\s+$", "");
            out.add(new Note(title, when, body, raw));
        }
        return out;
    }

    /** {@code content} without {@code note}'s block, or null when it is not there (any more). */
    static String without(String content, Note note) {
        if (content == null) return null;
        String c = content.replace("\r\n", "\n");
        int at = c.indexOf(note.raw);
        if (at < 0) return null;
        String out = c.substring(0, at) + c.substring(at + note.raw.length());
        // The block before keeps its own text; only a blank line too many goes at the end.
        out = out.replaceAll("\n{2,}$", "\n");
        return out;
    }

    /**
     * Takes {@code note} out of {@code file} under the same locks as {@link #append}.
     * False when the note is no longer in the file (removed or edited elsewhere): nothing changes.
     */
    static boolean remove(File file, Note note, File lockFile) throws IOException {
        LOCK.lock();
        try {
            File ld = lockFile.getParentFile();
            if (ld != null && !ld.isDirectory() && !ld.mkdirs()) throw new IOException("cannot create " + ld);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                // Sync does not bring another copy between the read and the write.
                synchronized (LocalWorkspace.FILES) {
                    if (!file.isFile()) return false;
                    String existing = new String(LocalWorkspace.readAll(file), StandardCharsets.UTF_8);
                    String next = without(existing, note);
                    if (next == null) return false;
                    LocalWorkspace.writeAtomic(file, next.getBytes(StandardCharsets.UTF_8));
                    return true;
                }
            }
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * Adds {@code block} to {@code file}: read, append, write through a temp file
     * ({@link LocalWorkspace#writeAtomic}), all under a lock — in this process by
     * {@link #LOCK}, across processes by a file lock on {@code lockFile} (kept outside the
     * workspace, so it is never synced). Two saves in a row therefore never lose one another.
     */
    static void append(File file, String block, File lockFile) throws IOException {
        update(file, lockFile, existing -> appended(existing, block));
    }

    /**
     * Rewrites {@code file} as {@code change} says ({@code null} in when the file is new; {@code null}
     * out leaves the file as it is),
     * under the same locks as {@link #append}. {@link DumpMode} writes its file this way too.
     */
    static void update(File file, File lockFile, java.util.function.UnaryOperator<String> change)
            throws IOException {
        LOCK.lock();
        try {
            File ld = lockFile.getParentFile();
            if (ld != null && !ld.isDirectory() && !ld.mkdirs()) throw new IOException("cannot create " + ld);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                // Sync does not bring another copy between the read and the write.
                synchronized (LocalWorkspace.FILES) {
                    String existing = file.isFile()
                            ? new String(LocalWorkspace.readAll(file), StandardCharsets.UTF_8) : null;
                    String next = change.apply(existing);
                    if (next != null) LocalWorkspace.writeAtomic(file, next.getBytes(StandardCharsets.UTF_8));
                }
            }
        } finally {
            LOCK.unlock();
        }
    }
}
