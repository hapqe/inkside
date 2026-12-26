package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Dump mode for the Quick chat ({@link AssistActivity}): while it is on, what is sent there
 * (typed or dictated) never reaches the chat, gets no answer, and is appended to
 * {@code Shared/Dump.md} instead, next to the quick notes. One switch for this device, in
 * the Quick chat's header beside Voice mode and Short answers. Each day gets a heading, each
 * message its time:
 *
 * <pre>
 * # Dump
 *
 * ## 2026-12-09, Wednesday
 *
 * _14:03_
 * The message as sent.
 *
 * _14:20_
 * The next one.
 * </pre>
 *
 * The file part is free of Android calls so it can be tested on the computer
 * (tests/DumpModeTest.java).
 */
final class DumpMode {
    static final String PREF = "dumpMode";
    static final String REL_PATH = "Shared/Dump.md";
    static final String HEADER = "# Dump\n";
    private static final java.util.regex.Pattern DAY =
            java.util.regex.Pattern.compile("## \\d{4}-\\d{2}-\\d{2}, [A-Za-z]+");
    private static final List<Runnable> listeners = new ArrayList<>();

    private DumpMode() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    static boolean isOn(Context ctx) {
        return prefs(ctx).getBoolean(PREF, false);
    }

    static void setOn(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(PREF, on).apply();
        for (Runnable r : new ArrayList<>(listeners)) r.run();
    }

    static void toggle(Context ctx) {
        setOn(ctx, !isOn(ctx));
    }

    static void addListener(Runnable r) {
        if (!listeners.contains(r)) listeners.add(r);
    }

    static void removeListener(Runnable r) {
        listeners.remove(r);
    }

    /** The heading of {@code when}'s day: {@code ## 2026-12-09, Wednesday}. */
    static String dayHeading(Date when) {
        return "## " + new SimpleDateFormat("yyyy-MM-dd, EEEE", Locale.ENGLISH).format(when);
    }

    /**
     * {@code existing} (null when there is no file yet) with {@code text} added at the end,
     * under today's heading (added first when the last day heading in the file is another
     * day's), or null when {@code text} is empty.
     */
    static String appended(String existing, String text, Date when) {
        if (text == null) return null;
        String t = text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("^\\s+", "").replaceAll("\\s+$", "");
        if (t.trim().isEmpty()) return null;
        StringBuilder out = new StringBuilder();
        String last = null;
        if (existing == null || existing.trim().isEmpty()) {
            out.append(HEADER);
        } else {
            String c = existing.replace("\r\n", "\n");
            out.append(c);
            if (!c.endsWith("\n")) out.append('\n');
            for (String line : c.split("\n")) {
                // Only day headings count: a "## " the user dumped is text.
                if (DAY.matcher(line.trim()).matches()) last = line.trim();
            }
        }
        String day = dayHeading(when);
        if (!day.equals(last)) out.append('\n').append(day).append('\n');
        out.append('\n')
                .append('_').append(new SimpleDateFormat("HH:mm", Locale.ROOT).format(when)).append("_\n")
                .append(t).append('\n');
        return out.toString();
    }

    /** The file as the computer has it: {@code data} null when it has none. */
    static final class Copy {
        final byte[] data;
        /** Size and time as sync compares them (the {@code expect} of a push). */
        final long size;
        final long mtime;

        Copy(byte[] data, long size, long mtime) {
            this.data = data;
            this.size = size;
            this.mtime = mtime;
        }

        String text() {
            return data == null ? null : new String(data, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** The linked computer, as {@link #dump} needs it (BridgeClient on the device, a fake in the test). */
    interface Computer {
        Copy read(String rel) throws Exception;

        /**
         * Puts {@code data} at {@code rel} with {@code mtime}, only if the computer still has
         * {@code expect}. False when it no longer has: nothing was written.
         */
        boolean write(String rel, byte[] data, long mtime, Copy expect) throws Exception;
    }

    /** Where a dumped message landed. */
    enum Landed { NOTHING, HERE, EVERYWHERE }

    /**
     * What a new message is appended to, given this device's copy and the computer's
     * ({@code null}: none): the one that holds the other (Dump.md only grows), or null when
     * both were changed apart (left to sync, which keeps both).
     */
    static String onto(String here, String there) {
        String h = here == null ? "" : here;
        if (there == null) return h;
        if (there.startsWith(h)) return there;
        if (h.startsWith(there)) return h;
        return null;
    }

    /**
     * Dump mode's send: {@code text} goes to the end of {@code file} and, when a computer is
     * linked, straight to the computer's Dump.md too — not on the next sync, which only runs
     * while the app is open (the Quick chat is often used without it). What another device put
     * there meanwhile is appended to, not overwritten: the computer's copy is read first, and
     * written only if it is still that copy. Both copies end up the same bytes with the same
     * time, so sync later finds nothing to do. Offline, or with the two copies changed apart,
     * the message stays here and sync carries it as before.
     */
    static Landed dump(File file, String text, Date when, File lockFile, Computer computer) throws IOException {
        if (appended(null, text, when) == null) return Landed.NOTHING;
        final String[] base = {null};
        final String[] written = {null};
        for (int attempt = 0; attempt < 3; attempt++) {
            Copy there = null;
            if (computer != null) {
                try {
                    there = computer.read(REL_PATH);
                } catch (Exception e) {
                    there = null; // offline: this device only
                }
            }
            final Copy t = there;
            final String thereText = t == null ? null : t.text();
            final boolean[] push = {t != null};
            final boolean[] already = {false};
            QuickNotes.update(file, lockFile, here -> {
                if (written[0] == null) {
                    String on = t == null ? here : onto(here, thereText);
                    if (on == null) {
                        on = here;
                        push[0] = false;
                    }
                    base[0] = on == null ? "" : on;
                    written[0] = appended(base[0], text, when);
                    return written[0];
                }
                // A retry: the computer's copy changed between reading and writing it.
                if (thereText != null && thereText.startsWith(written[0])) {
                    already[0] = true; // sync took it there meanwhile
                    return null;
                }
                if (!written[0].equals(here) || t == null) {
                    push[0] = false; // changed here meanwhile: sync weighs it
                    return null;
                }
                String on = onto(base[0], thereText);
                if (on == null) {
                    push[0] = false;
                    return null;
                }
                if (!on.equals(base[0])) {
                    base[0] = on;
                    written[0] = appended(on, text, when);
                    return written[0];
                }
                return null;
            });
            if (already[0]) return Landed.EVERYWHERE;
            if (!push[0]) return Landed.HERE;
            byte[] data = LocalWorkspace.readAll(file);
            long mtime = file.lastModified();
            if (!written[0].equals(new String(data, java.nio.charset.StandardCharsets.UTF_8))) return Landed.HERE;
            if (written[0].equals(thereText)) return Landed.EVERYWHERE;
            try {
                if (computer.write(REL_PATH, data, mtime, t)) return Landed.EVERYWHERE;
            } catch (Exception e) {
                return Landed.HERE;
            }
        }
        return Landed.HERE;
    }

    /**
     * Appends {@code text} to {@code file} under the quick notes' locks
     * ({@link QuickNotes#update}). False when there was nothing to add.
     */
    static boolean append(File file, String text, Date when, File lockFile) throws IOException {
        if (appended(null, text, when) == null) return false;
        QuickNotes.update(file, lockFile, existing -> appended(existing, text, when));
        return true;
    }
}
