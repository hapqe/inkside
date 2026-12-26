package me.hapke.inkside;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The pill at the bottom of the canvas while a document has pages both devices changed (sync
 * conflicts, see SyncMerge): which page, the way to the next one, and the choices. Built like
 * {@link SearchResultsBar} (same slot, same pill) with the app's {@link MainActivity#m3Button}s.
 * The two versions are side by side on the canvas, framed in the same colours as the two keep
 * buttons (the theme's accent for this device, its container accent for the other), and anything
 * can be moved between them first; the chosen column becomes the page. Undo brings the page back
 * right after. Keeping both makes the other device's version a new page right below this one.
 * On a narrow screen the choices wrap under the page row and the pill becomes a rounded card.
 */
final class SyncConflictBar {
    private static final long UNDO_SHOWN_MS = 8000L;
    /** Row height inside the pill: the 40dp buttons and the 36dp icons, centred. */
    private static final int ROW_H = 40;

    private final MainActivity act;
    private final LinearLayout bar, nav, choices;
    private final GradientDrawable barBg = new GradientDrawable();
    private final TextView label, keepMine, keepTheirs, keepBoth, undo;
    private final ImageView prev, next;
    private final View divider;
    private final GradientDrawable dividerBg = new GradientDrawable();
    /** The PDF is being rewritten to keep both versions; the buttons wait. */
    private boolean busy;
    private int index;
    private int lastCount;
    private final Runnable hideUndo = this::endUndo;
    private boolean undoShown;
    private boolean stacked;

    SyncConflictBar(MainActivity act) {
        this.act = act;
        bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS),
                act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS));
        bar.setVisibility(View.GONE);
        bar.setBackground(barBg);
        // Taps on the pill are the pill's, never the canvas's below it.
        bar.setClickable(true);

        nav = row();
        prev = act.iconBtn(R.drawable.ic_chevron_left, () -> step(-1));
        prev.setContentDescription("Previous page changed on both devices");
        nav.addView(prev, act.iconLp());
        label = new TextView(act);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setPadding(act.dp(MainActivity.SPACE_MD), 0, act.dp(MainActivity.SPACE_MD), 0);
        nav.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(ROW_H)));
        next = act.iconBtn(R.drawable.ic_chevron_right, () -> step(1));
        next.setContentDescription("Next page changed on both devices");
        nav.addView(next, act.iconLp());
        bar.addView(nav);

        divider = new View(act);
        dividerBg.setCornerRadius(act.dp(1));
        divider.setBackground(dividerBg);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(act.dp(1), act.dp(20));
        divLp.setMargins(act.dp(MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_SM), 0);
        divLp.gravity = Gravity.CENTER_VERTICAL;
        bar.addView(divider, divLp);

        choices = row();
        keepMine = act.m3Button("This device", MainActivity.M3_BUTTON_FILLED, 0, () -> keep(false));
        keepMine.setContentDescription("Keep this device's version of the page");
        keepTheirs = act.m3Button("Other device", MainActivity.M3_BUTTON_FILLED, 0, () -> keep(true));
        keepTheirs.setContentDescription("Keep the other device's version of the page");
        keepBoth = act.m3Button("Both", MainActivity.M3_BUTTON_TEXT, 0, this::keepBoth);
        keepBoth.setContentDescription("Keep both versions: the other device's becomes a new page below");
        undo = act.m3Button("Undo", MainActivity.M3_BUTTON_TEXT, R.drawable.ic_undo, this::undoLast);
        undo.setContentDescription("Undo the last choice");
        for (TextView b : new TextView[]{keepMine, keepTheirs, keepBoth, undo}) {
            b.setSingleLine(true);
            choices.addView(b);
        }
        // The first button sits flush with the divider, like the icons after a tool divider.
        ((LinearLayout.LayoutParams) keepMine.getLayoutParams()).leftMargin = 0;
        bar.addView(choices);
        applyTheme();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(act.dp(ROW_H));
        return r;
    }

    View view() {
        return bar;
    }

    FrameLayout.LayoutParams layoutParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = act.dp(24);
        lp.leftMargin = act.dp(MainActivity.SPACE_XL);
        lp.rightMargin = act.dp(MainActivity.SPACE_XL);
        return lp;
    }

    void applyTheme() {
        barBg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST | 0xFF000000);
        barBg.setCornerRadius(act.dp(stacked ? ROW_H / 2 + MainActivity.SPACE_XS : 999));
        bar.setBackground(barBg);
        SketchStyle.elevate(bar, 6);
        label.setTextColor(act.M3_ON_SURFACE);
        dividerBg.setColor(act.M3_OUTLINE_VARIANT);
        act.applyIconSelected(prev, false);
        act.applyIconSelected(next, false);
        // The same pair the canvas frames the two versions in (CodeCanvasView.applyConflictTheme).
        int mine = act.M3_PRIMARY | 0xFF000000;
        style(keepMine, mine, CodeCanvasView.readableOn(mine), true);
        style(keepTheirs, act.M3_PRIMARY_CONTAINER | 0xFF000000, act.M3_ON_PRIMARY_CONTAINER | 0xFF000000, true);
        style(keepBoth, 0, act.M3_PRIMARY, false);
        style(undo, 0, act.M3_PRIMARY, false);
    }

    /** Recolours one of the m3Buttons (they take the theme's colours only when made). */
    private void style(TextView b, int fill, int fg, boolean filled) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(999));
        bg.setColor(fill);
        b.setBackground(act.withHoverRipple(bg, false));
        b.setTextColor(fg);
        for (android.graphics.drawable.Drawable d : b.getCompoundDrawablesRelative()) {
            if (d != null) d.setTint(fg);
        }
        if (filled) SketchStyle.outline(b, 2);
    }

    /** One row when it fits; the page row above the choices on a narrow screen. */
    private void arrange() {
        int avail = act.getResources().getDisplayMetrics().widthPixels - act.dp(2 * MainActivity.SPACE_XL);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        divider.setVisibility(nav.getVisibility() == View.VISIBLE && choices.getVisibility() == View.VISIBLE
                ? View.VISIBLE : View.GONE);
        int unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        bar.measure(unspecified, unspecified);
        boolean stack = bar.getMeasuredWidth() > avail;
        if (stack) {
            bar.setOrientation(LinearLayout.VERTICAL);
            divider.setVisibility(View.GONE);
        }
        if (stack != stacked) {
            stacked = stack;
            applyTheme();
        }
    }

    /** The canvas's conflicts changed (a document opened, a sync merged, a page was chosen). */
    void update() {
        CodeCanvasView c = act.canvas;
        int count = c != null ? c.syncConflictCount() : 0;
        if (count == 0 && !undoShown) {
            bar.setVisibility(View.GONE);
            lastCount = 0;
            return;
        }
        boolean appeared = lastCount == 0 && count > 0 && !undoShown;
        lastCount = count;
        if (index >= count) index = Math.max(0, count - 1);
        bar.setVisibility(View.VISIBLE);
        boolean open = count > 0;
        boolean many = count > 1;
        keepMine.setVisibility(open ? View.VISIBLE : View.GONE);
        keepTheirs.setVisibility(open ? View.VISIBLE : View.GONE);
        keepBoth.setVisibility(open ? View.VISIBLE : View.GONE);
        undo.setVisibility(undoShown && c != null && c.canUndoSettledConflict() ? View.VISIBLE : View.GONE);
        prev.setVisibility(many ? View.VISIBLE : View.GONE);
        next.setVisibility(many ? View.VISIBLE : View.GONE);
        for (View b : new View[]{keepMine, keepTheirs, keepBoth, prev, next}) {
            b.setEnabled(!busy);
            b.setAlpha(busy ? 0.38f : 1f);
        }
        if (open) {
            label.setText("Page " + (c.syncConflictPage(index) + 1)
                    + (many ? "  ·  " + (index + 1) + " / " + count : ""));
            label.setContentDescription("Page " + (c.syncConflictPage(index) + 1)
                    + " was changed on both devices" + (many ? ", " + (index + 1) + " of " + count : ""));
            // Room for the text beside the icons when there are no arrows.
            label.setPadding(act.dp(many ? MainActivity.SPACE_MD : MainActivity.SPACE_XL), 0,
                    act.dp(many ? MainActivity.SPACE_MD : MainActivity.SPACE_SM), 0);
        } else {
            label.setText("All pages chosen");
            label.setContentDescription(null);
            label.setPadding(act.dp(MainActivity.SPACE_XL), 0, act.dp(MainActivity.SPACE_SM), 0);
        }
        choices.setVisibility(open || undo.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
        arrange();
        if (appeared) {
            index = 0;
            c.post(() -> c.focusSyncConflict(0));
        }
    }

    private void step(int d) {
        CodeCanvasView c = act.canvas;
        if (busy || c == null || c.syncConflictCount() == 0) return;
        int n = c.syncConflictCount();
        index = ((index + d) % n + n) % n;
        c.focusSyncConflict(index);
        update();
    }

    private void keep(boolean theirs) {
        CodeCanvasView c = act.canvas;
        if (busy || c == null || index >= c.syncConflictCount()) return;
        c.settleSyncConflict(index, theirs);
        act.persistence.scheduleSave();
        undoShown = true;
        bar.removeCallbacks(hideUndo);
        bar.postDelayed(hideUndo, UNDO_SHOWN_MS);
        if (index >= c.syncConflictCount()) index = Math.max(0, c.syncConflictCount() - 1);
        if (c.syncConflictCount() > 0) c.focusSyncConflict(index);
        update();
    }

    /**
     * Keeps both versions: the PDF gets a copy of the page right below it (rewritten as the page
     * organizer does), and the other device's column moves onto that copy. No Undo for this one;
     * the new page can be deleted like any other.
     */
    private void keepBoth() {
        CodeCanvasView c = act.canvas;
        if (busy || c == null || index >= c.syncConflictCount() || act.pageOrganizer.isBusy()) return;
        final int page = c.syncConflictPage(index);
        final int[] order = c.keepBothPageOrder(index);
        busy = true;
        endUndoQuietly();
        update();
        act.pageOrganizer.rewritePages(order, () -> {
            // Found again by page: the list cannot change while the document is held, but be sure.
            for (int k = 0; k < c.syncConflictCount(); k++) {
                if (c.syncConflictPage(k) == page) {
                    c.settleSyncConflictKeepingBoth(k);
                    return;
                }
            }
            throw new IllegalStateException("the page was settled meanwhile");
        }, err -> {
            busy = false;
            CodeCanvasView now = act.canvas;
            if (err != null) {
                act.statusToastShort("Could not keep both: " + err);
            } else {
                act.statusToastShort("The other device's version is page " + (page + 2));
                if (now != null && now.syncConflictCount() > 0) {
                    index = Math.min(index, now.syncConflictCount() - 1);
                    now.focusSyncConflict(index);
                } else if (now != null) {
                    now.revealDocumentPage(page + 1);
                }
            }
            update();
        });
    }

    private void endUndoQuietly() {
        bar.removeCallbacks(hideUndo);
        undoShown = false;
    }

    private void undoLast() {
        CodeCanvasView c = act.canvas;
        if (c == null || !c.canUndoSettledConflict()) return;
        c.undoSettledConflict();
        act.persistence.scheduleSave();
        endUndo();
        lastCount = c.syncConflictCount();
        index = Math.min(index, Math.max(0, lastCount - 1));
        if (lastCount > 0) c.focusSyncConflict(index);
    }

    private void endUndo() {
        bar.removeCallbacks(hideUndo);
        undoShown = false;
        update();
    }
}
