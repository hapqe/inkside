package me.hapke.inkside;

import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The launcher's long-press menu on Inkside's icon: "Quick chat" (the assistant's global
 * a new chat over the app on screen, {@link AssistActivity}) and the last three documents
 * opened, each opening straight into its document. Kept up to date as documents are opened.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class AppShortcuts {
    /** Intent action of a document shortcut; the workspace path is in {@link #EXTRA_PATH}. */
    static final String ACTION_OPEN_DOCUMENT = "me.hapke.inkside.OPEN_DOCUMENT";
    static final String EXTRA_PATH = "me.hapke.inkside.PATH";
    /** A document shortcut was tapped: the path waits here until MainActivity resumes. */
    static final String PREF_PENDING_OPEN = "shortcutPendingOpen";
    private static final String ID_QUICK_CHAT = "quick_chat";
    private static final int RECENT = 3;

    private final MainActivity act;
    /** What the launcher was last given, so an unchanged list is not sent again. */
    private String published = "";
    private final Runnable update = this::publish;

    AppShortcuts(MainActivity act) {
        this.act = act;
    }

    /** Soon (opening documents in a row sends it once). */
    void scheduleUpdate() {
        if (act.saveHandler == null) return;
        act.saveHandler.removeCallbacks(update);
        act.saveHandler.postDelayed(update, 1500);
    }

    private void publish() {
        if (act.isDead()) return;
        ShortcutManager sm = act.getSystemService(ShortcutManager.class);
        if (sm == null) return;
        List<String> docs = new ArrayList<>();
        for (String p : new ArrayList<>(act.recentDocs)) {
            if (p == null || p.isEmpty() || !p.toLowerCase(Locale.ROOT).endsWith(".pdf")) continue;
            docs.add(p);
            if (docs.size() == RECENT) break;
        }
        String key = String.join("\n", docs);
        if (key.equals(published)) return;
        List<ShortcutInfo> list = new ArrayList<>();
        // The launcher lists them by rank, and puts rank 0 nearest the icon.
        list.add(new ShortcutInfo.Builder(act, ID_QUICK_CHAT)
                .setShortLabel("Quick chat")
                .setLongLabel("Quick chat (all projects)")
                .setIcon(Icon.createWithResource(act, R.drawable.ic_shortcut_chat))
                .setIntent(new Intent(Intent.ACTION_ASSIST).setClass(act, AssistActivity.class)
                        .putExtra(MainActivity.EXTRA_NO_VOICE, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                .setRank(0)
                .build());
        int rank = 1;
        for (String p : docs) {
            String name = leaf(p);
            String shortLabel = name.length() > 24 ? name.substring(0, 23) + "…" : name;
            Intent open = new Intent(ACTION_OPEN_DOCUMENT)
                    .setClass(act, IntentInbox.class)
                    .putExtra(EXTRA_PATH, p);
            list.add(new ShortcutInfo.Builder(act, "doc:" + p)
                    .setShortLabel(shortLabel.isEmpty() ? "Document" : shortLabel)
                    .setLongLabel(name.isEmpty() ? p : name)
                    .setIcon(Icon.createWithResource(act, R.drawable.ic_shortcut_doc))
                    .setIntent(open)
                    .setRank(rank++)
                    .build());
        }
        try {
            // Never more than the launcher takes (usually 4 or 5 in all).
            int max = sm.getMaxShortcutCountPerActivity() - sm.getManifestShortcuts().size();
            while (list.size() > Math.max(1, max)) list.remove(list.size() - 1);
            sm.setDynamicShortcuts(list);
            published = key;
        } catch (Exception e) {
            // Rate-limited (the launcher in the background) or refused: next time.
            android.util.Log.w("InksideShortcuts", "could not update the shortcuts", e);
        }
    }

    /** Shortcut taps report their use, so the launcher learns which ones matter. */
    void reportUsed(String path) {
        ShortcutManager sm = act.getSystemService(ShortcutManager.class);
        if (sm == null) return;
        try {
            sm.reportShortcutUsed(path == null ? ID_QUICK_CHAT : "doc:" + path);
        } catch (Exception ignored) {
        }
    }

    private static String leaf(String path) {
        int slash = path.lastIndexOf('/');
        String n = slash >= 0 ? path.substring(slash + 1) : path;
        return n.toLowerCase(Locale.ROOT).endsWith(".pdf") ? n.substring(0, n.length() - 4) : n;
    }

    /**
     * A document shortcut was tapped ({@link IntentInbox} left its path): open it, inside its
     * project. Only paths inside this workspace are opened. Runs on resume.
     */
    void openPending() {
        android.content.SharedPreferences prefs = act.getSharedPreferences(MainActivity.PREFS_NAME,
                android.content.Context.MODE_PRIVATE);
        String path = prefs.getString(PREF_PENDING_OPEN, null);
        if (path == null) return;
        prefs.edit().remove(PREF_PENDING_OPEN).apply();
        if (path.isEmpty() || path.contains("..") || path.startsWith("/")) return;
        reportUsed(path);
        if (act.canvas != null && path.equals(act.canvas.getDocumentPath())
                && (act.allProjectsView == null || act.allProjectsView.getVisibility() != android.view.View.VISIBLE)) {
            return; // already open
        }
        act.projects.openFromLibrary(path);
    }
}
