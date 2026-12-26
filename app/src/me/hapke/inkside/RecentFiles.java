package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * The files opened last (PDFs, editor files, visualizations), newest first, for the explorer's
 * "Recent" section: the file you just closed is one tap away instead of a walk through the tree.
 * Kept in the explorer's own preferences; one list for the whole workspace, filtered per project
 * when shown.
 */
final class RecentFiles {
    private static final String PREFS = "folder_ui";
    private static final String KEY = "recent";
    /** Kept overall; the explorer shows a few of them per project. */
    static final int KEPT = 30;

    private static final List<String> paths = new ArrayList<>();
    private static boolean loaded;
    /** Told after every change (the explorer rebuilds its Recent section). */
    static Runnable onChanged;

    private RecentFiles() {}

    private static void load(Context ctx) {
        if (loaded || ctx == null) return;
        loaded = true;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String joined = sp.getString(KEY, "");
            if (joined != null && !joined.isEmpty()) {
                for (String p : joined.split("\n")) {
                    if (!p.isEmpty() && !paths.contains(p)) paths.add(p);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void save(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY, String.join("\n", paths)).apply();
        } catch (Exception ignored) {
        }
        if (onChanged != null) onChanged.run();
    }

    private static String norm(String path) {
        if (path == null) return "";
        String p = path.trim().replace('\\', '/');
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    /** {@code path} was just opened: it goes to the top. */
    static void note(Context ctx, String path) {
        load(ctx);
        String p = norm(path);
        if (p.isEmpty() || ".".equals(p)) return;
        if (!paths.isEmpty() && paths.get(0).equals(p)) return;
        paths.remove(p);
        paths.add(0, p);
        while (paths.size() > KEPT) paths.remove(paths.size() - 1);
        save(ctx);
    }

    /**
     * A file or folder moved ({@code to} set) or was deleted ({@code to} null): the entries
     * under it follow, or go.
     */
    static void pathChanged(Context ctx, String from, String to) {
        load(ctx);
        String f = norm(from);
        if (f.isEmpty()) return;
        String t = to == null ? null : norm(to);
        boolean changed = false;
        for (int i = paths.size() - 1; i >= 0; i--) {
            String p = paths.get(i);
            if (!p.equals(f) && !p.startsWith(f + "/")) continue;
            changed = true;
            if (t == null || t.isEmpty()) {
                paths.remove(i);
            } else {
                String moved = t + p.substring(f.length());
                paths.set(i, moved);
            }
        }
        if (!changed) return;
        // A move can land on a path that was already listed further down: keep the newer one.
        List<String> unique = new ArrayList<>();
        for (String p : paths) if (!unique.contains(p)) unique.add(p);
        paths.clear();
        paths.addAll(unique);
        save(ctx);
    }

    static void remove(Context ctx, String path) {
        load(ctx);
        if (paths.remove(norm(path))) save(ctx);
    }

    /** Every recent file, newest first (the explorer picks the ones of its project). */
    static List<String> snapshot(Context ctx) {
        load(ctx);
        return new ArrayList<>(paths);
    }
}
