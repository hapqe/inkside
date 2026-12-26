package me.hapke.inkside;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * The "Inbox" section at the top of the explorer ({@link FolderExplorerView}): the quick notes
 * in {@link QuickNotes#REL_PATH}, newest first. A note's menu places it on the page as a text
 * box (at the middle of the view), copies it, opens the whole file, or deletes it. Shown only
 * while there are notes. The file is the tablet's own workspace copy, which sync keeps
 * current, so notes made on the phone show up here on the pad too.
 */
final class QuickNotesInbox {
    interface Host {
        /** Put {@code text} on the open page as a text box. */
        void placeOnPage(String text);

        /** Open a workspace file (workspace-relative path) in the editor. */
        void openFile(String path);

        void message(String text);

        /** Lay the explorer out again (after a delete). */
        void refresh();
    }

    private static final int SPACE_SM = MainActivity.SPACE_SM;
    private static final int SPACE_MD = MainActivity.SPACE_MD;
    private static final int SPACE_LG = MainActivity.SPACE_LG;

    /** How many notes show before "N more". */
    private static final int SHOWN = 5;
    /** "N more" was tapped: all notes show, for the rest of the app's life. */
    private static boolean showAll;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "quick-notes-inbox");
        t.setDaemon(true);
        return t;
    });

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** The file as last read: re-read only when its time or size changes. */
    private long readModified = -1;
    private long readLength = -1;
    private List<QuickNotes.Note> notes = Collections.emptyList();

    QuickNotesInbox(Context ctx, Host host) {
        this.ctx = ctx;
        this.host = host;
    }

    private File file() {
        return new File(Profiles.localWorkspaceRoot(ctx), QuickNotes.REL_PATH);
    }

    private File lockFile() {
        return new File(ctx.getApplicationContext().getNoBackupFilesDir(), "quick-notes.lock");
    }

    /** The file changed since the section was last laid out (a note was added or removed). */
    boolean stale() {
        File f = file();
        return f.lastModified() != readModified || f.length() != readLength;
    }

    /** The notes, oldest first; reads the file again only when it changed (it is small). */
    private List<QuickNotes.Note> notes() {
        File f = file();
        long m = f.lastModified();
        long len = f.length();
        if (m == readModified && len == readLength) return notes;
        readModified = m;
        readLength = len;
        try {
            notes = f.isFile()
                    ? QuickNotes.parse(new String(LocalWorkspace.readAll(f), StandardCharsets.UTF_8))
                    : Collections.emptyList();
        } catch (Exception e) {
            android.util.Log.w("InksideQuickNote", "could not read the quick notes", e);
            notes = Collections.emptyList();
        }
        return notes;
    }

    /**
     * Adds the section to {@code list}: a header (made by {@code addHeader}, the explorer's own
     * section header, which returns whether the section is open) and a row per note when it
     * is. Nothing when there are no notes.
     */
    void addTo(LinearLayout list, Function<String, Boolean> addHeader,
               int onSurface, int onVariant, int primary, int rowPress) {
        List<QuickNotes.Note> all = notes();
        if (all.isEmpty()) return;
        if (!addHeader.apply("Inbox")) return;
        List<QuickNotes.Note> newestFirst = new ArrayList<>(all);
        Collections.reverse(newestFirst);
        int n = showAll ? newestFirst.size() : Math.min(SHOWN, newestFirst.size());
        for (int i = 0; i < n; i++) {
            list.addView(row(newestFirst.get(i), onSurface, onVariant, primary, rowPress), matchWrap());
        }
        if (n < newestFirst.size()) {
            TextView more = new TextView(ctx);
            more.setText((newestFirst.size() - n) + " more");
            more.setTextColor(primary);
            more.setTextSize(FolderExplorerView.ROW_SUB_SP + 1);
            more.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            // Lined up with the row titles: row padding + icon + its margin.
            more.setPadding(dp(FolderExplorerView.ROW_PAD + FolderExplorerView.ROW_ICON + FolderExplorerView.ROW_GAP), dp(SPACE_MD), dp(FolderExplorerView.ROW_PAD), dp(SPACE_MD));
            more.setOnClickListener(v -> {
                showAll = true;
                host.refresh();
            });
            list.addView(more, matchWrap());
        }
    }

    private View row(QuickNotes.Note note, int onSurface, int onVariant, int primary, int rowPress) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // The explorer's row look (FolderExplorerView#addRow), a little taller for two lines.
        row.setPadding(dp(FolderExplorerView.ROW_PAD), dp(SPACE_SM), dp(FolderExplorerView.ROW_PAD), dp(SPACE_SM));
        row.setMinimumHeight(dp(FolderExplorerView.ROW_MIN_H + 8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(FolderExplorerView.rowCornerPx(ctx));
        bg.setColor(0x00000000);
        row.setBackground(bg);

        ImageView icon = new ImageView(ctx);
        Drawable d = ctx.getDrawable(R.drawable.ic_quick_note);
        if (d != null) {
            d = d.mutate();
            d.setTintList(null);
            d.setColorFilter(primary, PorterDuff.Mode.SRC_IN);
            icon.setImageDrawable(d);
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(FolderExplorerView.ROW_ICON), dp(FolderExplorerView.ROW_ICON));
        iconLp.rightMargin = dp(FolderExplorerView.ROW_GAP);
        row.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(ctx);
        title.setText(note.title);
        title.setTextColor(onSurface);
        title.setTextSize(FolderExplorerView.ROW_TEXT_SP);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(title);
        String sub = note.body.isEmpty() ? note.when
                : note.when + "  ·  " + note.body.replace('\n', ' ');
        if (!sub.trim().isEmpty()) {
            TextView detail = new TextView(ctx);
            detail.setText(sub.trim());
            detail.setTextColor(onVariant);
            detail.setTextSize(FolderExplorerView.ROW_SUB_SP);
            detail.setMaxLines(1);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(detail);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> showMenu(v, note));
        row.setOnLongClickListener(v -> {
            showMenu(v, note);
            return true;
        });
        row.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) bg.setColor(rowPress);
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) bg.setColor(0x00000000);
            return false;
        });
        row.setContentDescription("Quick note: " + note.title);
        return row;
    }

    private void showMenu(View anchor, QuickNotes.Note note) {
        M3Menu m = new M3Menu(ctx);
        m.add(R.drawable.ic_text, "Place on page", () -> host.placeOnPage(note.text()));
        m.add(R.drawable.ic_copy, "Copy text", () -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Quick note", note.text()));
        });
        m.add(R.drawable.ic_open, "Open " + new File(QuickNotes.REL_PATH).getName(),
                () -> host.openFile(QuickNotes.REL_PATH));
        m.divider();
        m.addDestructive(R.drawable.ic_delete, "Delete", () -> confirmDelete(note));
        m.showUnder(anchor);
    }

    private void confirmDelete(QuickNotes.Note note) {
        new M3Dialog.Builder(ctx)
                .setMessage("Delete the note “" + note.title + "”?")
                .setPositiveButton("Delete", (d, w) -> delete(note))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void delete(QuickNotes.Note note) {
        File root = Profiles.localWorkspaceRoot(ctx);
        File f = file();
        File lock = lockFile();
        IO.execute(() -> {
            String msg = null;
            try {
                if (QuickNotes.remove(f, note, lock)) {
                    LocalWorkspace.changedOutside(root);
                } else {
                    msg = "That note was changed elsewhere; nothing deleted";
                }
            } catch (Exception e) {
                android.util.Log.w("InksideQuickNote", "could not delete the note", e);
                msg = "Could not delete the note: " + e.getMessage();
            }
            String shown = msg;
            main.post(() -> {
                if (shown != null) host.message(shown);
                host.refresh();
            });
        });
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
