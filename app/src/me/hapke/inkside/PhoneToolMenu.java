package me.hapke.inkside;

import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The tool bar on a phone: a floating button at the bottom right, and behind it every tool and
 * action of the top bar as a grid of tiles.
 *
 * The top bar (the nav pill and the tool pill) was made for a tablet's width: on a phone it ran
 * off the screen, had to be scrolled sideways, and sat under the punch-hole camera. Here it is
 * hidden while a document is on screen; the tiles are the very buttons of the bar (each tile
 * clicks its button), so every tool keeps its one behaviour and its state, and a button added to
 * the bar only needs a line in {@link #sections}. The selected tool's options (colours, sizes,
 * lasso targets, stickers, stopwatch) are the bar's own option row, lent to the card while it is
 * open. An open file keeps the top bar: its tools are few and belong to the file.
 */
final class PhoneToolMenu {
    private static final int FAB_DP = 56;
    private static final int FAB_RADIUS_DP = 16;
    private static final int CARD_RADIUS_DP = 16;
    private static final int TILE_H_DP = 68;
    private static final int COLUMNS = 4;

    private final MainActivity act;
    private ImageView fab;
    private FrameLayout.LayoutParams fabLp;
    /** On a phone with a document on screen: the button stands in for the top bar. */
    private boolean active;

    private FrameLayout overlay;
    private LinearLayout card;
    private LinearLayout tileBox;
    /** Holds the bar's option row while the card is open. */
    private LinearLayout optionsHolder;
    private View optionsSection;
    private boolean fabIconPosted;

    PhoneToolMenu(MainActivity act) {
        this.act = act;
    }

    /** The floating button, at the bottom right of the canvas frame (under panels and the library). */
    void attach(FrameLayout frame) {
        fab = new ImageView(act);
        fab.setScaleType(ImageView.ScaleType.CENTER);
        fab.setClickable(true);
        fab.setFocusable(true);
        fab.setContentDescription("Tools");
        fab.setOnClickListener(v -> {
            if (isOpen()) close(true);
            else open();
        });
        ThemeGuard.bind(fab, t -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(FAB_RADIUS_DP));
            bg.setColor(t.primaryContainer | 0xFF000000);
            fab.setBackground(act.withHoverRipple(bg, false));
            fab.setColorFilter(new PorterDuffColorFilter(t.onPrimaryContainer, PorterDuff.Mode.SRC_IN));
            SketchStyle.elevate(fab, 6);
        });
        Motion.addPressScale(fab, 0.94f);
        fabLp = new FrameLayout.LayoutParams(act.dp(FAB_DP), act.dp(FAB_DP));
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fab.setVisibility(View.GONE);
        frame.addView(fab, fabLp);
        syncFabIcon();
    }

    View fab() {
        return fab;
    }

    /**
     * Where a menu of a top-bar button opens: the button itself, or the floating button while
     * it stands in for the bar (the bar's buttons are hidden then, and a menu under one opened
     * at the screen's corner).
     */
    View anchorFor(View button) {
        if (active && fab != null && (button == null || !button.isShown())) return fab;
        return button;
    }

    /** The button stands in for the top bar right now. */
    boolean active() {
        return active;
    }

    boolean isOpen() {
        return overlay != null;
    }

    /**
     * Shows the button or the top bar, whichever fits: run from {@link MainActivity#updateToolPillPosition},
     * which every change of size, panel, file or library goes through.
     */
    void sync() {
        if (fab == null || act.toolScroll == null) return;
        boolean want = act.compactScreen() && !act.fileToolbarOn();
        boolean libraryOpen = act.allProjectsView != null && act.allProjectsView.getVisibility() == View.VISIBLE;
        if (want != active) {
            active = want;
            if (!active) close(false);
        }
        boolean changed = setVis(act.toolScroll, active ? View.GONE : View.VISIBLE);
        if (act.navPill != null) {
            if (active) changed |= setVis(act.navPill, View.GONE);
            else if (!libraryOpen) changed |= setVis(act.navPill, View.VISIBLE);
        }
        changed |= setVis(fab, active ? View.VISIBLE : View.GONE);
        if (act.canvas != null) act.canvas.setPageBadgeLeft(active);
        // Clear of a cutout in the corner (landscape) and of the screen's rounded corner.
        int[] cut = act.cutoutInsets();
        int right = act.dp(16) + cut[2];
        int bottom = act.dp(16) + cut[3];
        if (fabLp.rightMargin != right || fabLp.bottomMargin != bottom) {
            fabLp.rightMargin = right;
            fabLp.bottomMargin = bottom;
            changed = true;
        }
        if (changed) {
            final View f = fab;
            if (f.isInLayout() || (act.toolFrame != null && act.toolFrame.isInLayout())) {
                f.post(() -> f.setLayoutParams(fabLp));
            } else {
                f.setLayoutParams(fabLp);
            }
        }
    }

    /** Changed a visibility; true if it did. Posted when a layout pass is running. */
    private boolean setVis(View v, int vis) {
        if (v == null || v.getVisibility() == vis) return false;
        if (v.isInLayout() || (act.toolFrame != null && act.toolFrame.isInLayout())) {
            v.post(() -> v.setVisibility(vis));
        } else {
            v.setVisibility(vis);
        }
        return true;
    }

    /** A button's selected state changed: the floating button shows the tool in use. */
    void onIconStateChanged() {
        if (fab == null || fabIconPosted) return;
        fabIconPosted = true;
        fab.post(() -> {
            fabIconPosted = false;
            syncFabIcon();
        });
    }

    /** The tool in use on the button (so it says what the pen does now); a cross while open. */
    private void syncFabIcon() {
        if (fab == null) return;
        if (isOpen()) {
            fab.setImageResource(R.drawable.ic_close);
            return;
        }
        ImageView[] tools = {act.pencilButton, act.eraserButton, act.lassoButton, act.textToolButton,
                act.highlighterButton, act.tapeButton, act.shapesButton};
        for (ImageView t : tools) {
            if (t != null && act.iconSelected(t) && t.getDrawable() != null) {
                fab.setImageDrawable(copy(t.getDrawable()));
                return;
            }
        }
        fab.setImageResource(R.drawable.ic_pencil);
    }

    // ---- The card of tiles ------------------------------------------------------------------

    void open() {
        if (!active || isOpen() || act.rootLayout == null) return;
        act.hideSoftKeyboard();
        overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> close(true));

        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        int pad = act.dp(MainActivity.SPACE_XL);
        card.setPadding(pad, pad, pad, pad);
        ThemeGuard.bind(card, t -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(CARD_RADIUS_DP));
            // Opaque like the dropdown menus: ink must not show through the tiles' labels.
            bg.setColor(t.surfaceContainerHigh | 0xFF000000);
            bg.setStroke(act.dp(1), (t.outlineVariant & 0x00FFFFFF) | 0x55000000);
            card.setBackground(bg);
            SketchStyle.elevate(card, 8);
        });

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        // The selected tool's options, scrolling sideways if they are wider than the card.
        HorizontalScrollView optScroll = new HorizontalScrollView(act);
        optScroll.setHorizontalScrollBarEnabled(false);
        optScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        optionsHolder = new LinearLayout(act);
        optionsHolder.setOrientation(LinearLayout.VERTICAL);
        optScroll.addView(optionsHolder, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        optionsSection = optScroll;
        LinearLayout.LayoutParams optLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        optLp.bottomMargin = act.dp(MainActivity.SPACE_LG);
        content.addView(optScroll, optLp);

        tileBox = new LinearLayout(act);
        tileBox.setOrientation(LinearLayout.VERTICAL);
        content.addView(tileBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(content);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int[] cut = act.cutoutInsets();
        int top = act.statusBarHeight() + act.dp(MainActivity.SPACE_LG);
        int bottom = fabLp.bottomMargin + act.dp(FAB_DP) + act.dp(MainActivity.SPACE_LG);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                act.cardWidth(360), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.rightMargin = Math.max(fabLp.rightMargin, act.dp(16) + cut[2]);
        lp.bottomMargin = bottom;
        lp.topMargin = top;
        overlay.addView(card, lp);

        lendOptionRow();
        buildTiles();

        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // The button shows through the clear scrim as a cross; a tap there lands on the scrim,
        // which closes the card all the same.
        syncFabIcon();
        popInWhenLaidOut(card);
    }

    /**
     * Lands the card out of the button once it has its size. Started from a posted runnable it
     * could run before the first layout (size 0: it grew out of its top left corner) and the card
     * showed whole for a frame before the animation hid it again; and a card of some forty views
     * redrawn at every frame of the scale stuttered on a phone. Hidden until its first draw,
     * scaled as one hardware layer.
     */
    private void popInWhenLaidOut(View c) {
        c.setAlpha(0f);
        c.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (c.getViewTreeObserver().isAlive()) c.getViewTreeObserver().removeOnPreDrawListener(this);
                if (c != card) return true;
                c.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                Motion.popIn(c, c.getWidth(), c.getHeight(), 8f);
                c.postDelayed(() -> {
                    if (c == card) c.setLayerType(View.LAYER_TYPE_NONE, null);
                }, Motion.ENTER_MS + 40);
                return true;
            }
        });
    }

    /**
     * How high a menu opened from inside the card has to float: the tools' own menus (pen,
     * eraser, lasso, text) and colour pickers ride lower than panels, so over the open card they
     * landed under it.
     */
    float liftOver(float z) {
        if (overlay == null) return z;
        return Math.max(z, overlay.getTranslationZ() + act.dp(4));
    }

    void close(boolean animate) {
        if (overlay == null) return;
        final FrameLayout o = overlay;
        final View c = card;
        overlay = null;
        card = null;
        tileBox = null;
        returnOptionRow();
        optionsHolder = null;
        optionsSection = null;
        o.setClickable(false);
        o.setOnClickListener(null);
        syncFabIcon();
        Runnable remove = () -> {
            if (o.getParent() instanceof ViewGroup) ((ViewGroup) o.getParent()).removeView(o);
        };
        if (c != null) c.setLayerType(View.LAYER_TYPE_NONE, null);
        if (animate && c != null) Motion.popOut(c, 8f, null, remove);
        else remove.run();
    }

    /** Something the tiles show changed (a toggle, the theme): the open card follows. */
    void refreshIfOpen() {
        if (!isOpen()) return;
        buildTiles();
        syncOptionsSection();
    }

    /** The bar's option row into the card: the pen's colours and sizes are a tap away. */
    private void lendOptionRow() {
        LinearLayout row = act.toolRowOptions;
        if (row == null || optionsHolder == null) return;
        act.penTools.settleToolOptionsRow();
        if (row.getParent() instanceof ViewGroup) ((ViewGroup) row.getParent()).removeView(row);
        optionsHolder.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Open whatever the expand chevron says: the card is where the options are on a phone.
        act.penTools.refreshToolOptionRow();
        act.penTools.settleToolOptionsRow();
        syncOptionsSection();
    }

    /** The option row back under the tools in the top bar's pill, as it was. */
    private void returnOptionRow() {
        LinearLayout row = act.toolRowOptions;
        if (row == null || act.toolPill == null || row.getParent() == act.toolPill) return;
        act.penTools.settleToolOptionsRow();
        if (row.getParent() instanceof ViewGroup) ((ViewGroup) row.getParent()).removeView(row);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = act.dp(MainActivity.SPACE_XS);
        act.toolPill.addView(row, Math.min(1, act.toolPill.getChildCount()), lp);
        act.penTools.refreshToolOptionRow();
        act.penTools.settleToolOptionsRow();
    }

    private void syncOptionsSection() {
        if (optionsSection == null) return;
        boolean any = act.penTools.toolHasOptions();
        optionsSection.setVisibility(any ? View.VISIBLE : View.GONE);
    }

    /** Every tool and action of the top bar, by section, as tiles. */
    private Object[][] sections() {
        return new Object[][]{
                {"Tools",
                        act.pencilButton, "Pen",
                        act.eraserButton, "Eraser",
                        act.lassoButton, "Lasso",
                        act.textToolButton, "Text",
                        act.highlighterButton, "Highlighter",
                        act.tapeButton, "Tape",
                        act.shapesButton, "Shapes",
                        act.stickersButton, "Stickers",
                        act.stopwatchButton, "Stopwatch",
                        act.professorButton, "Professor"},
                {"Document",
                        act.undoButton, "Undo",
                        act.redoButton, "Redo",
                        act.fingerModeButton, "Finger mode",
                        act.pagesButton, "Pages",
                        act.pdfSearchButton, "Search",
                        act.quickSwitchButton, "Recent",
                        act.openFileButton, "Files",
                        act.projectsBackButton, "Library",
                        act.settingsButton, "More"},
        };
    }

    private void buildTiles() {
        if (tileBox == null) return;
        tileBox.removeAllViews();
        boolean first = true;
        for (Object[] section : sections()) {
            java.util.List<View> tiles = new java.util.ArrayList<>();
            for (int i = 1; i + 1 < section.length; i += 2) {
                ImageView button = (ImageView) section[i];
                if (button == null || button.getVisibility() == View.GONE) continue;
                tiles.add(tile(button, (String) section[i + 1]));
            }
            if (tiles.isEmpty()) continue;
            TextView head = new TextView(act);
            head.setText((String) section[0]);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            head.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
            head.setTextColor(act.M3_ON_SURFACE_VARIANT);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.leftMargin = act.dp(MainActivity.SPACE_SM);
            hlp.topMargin = first ? 0 : act.dp(MainActivity.SPACE_LG);
            hlp.bottomMargin = act.dp(MainActivity.SPACE_SM);
            tileBox.addView(head, hlp);
            first = false;
            LinearLayout row = null;
            for (int i = 0; i < tiles.size(); i++) {
                if (i % COLUMNS == 0) {
                    row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    tileBox.addView(row, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                row.addView(tiles.get(i), tileLp());
            }
            // The last row's tiles keep the width of the others.
            int rest = (COLUMNS - tiles.size() % COLUMNS) % COLUMNS;
            for (int i = 0; i < rest && row != null; i++) row.addView(new View(act), tileLp());
        }
    }

    private LinearLayout.LayoutParams tileLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, act.dp(TILE_H_DP), 1f);
        int m = act.dp(MainActivity.SPACE_XS);
        lp.setMargins(m, m, m, m);
        return lp;
    }

    /** One tile: the button's icon and a name, selected like the button. */
    private View tile(ImageView button, String name) {
        boolean selected = button == act.fingerModeButton
                ? act.canvas != null && act.canvas.isFingerMode()
                : act.iconSelected(button);
        LinearLayout t = new LinearLayout(act);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        int p = act.dp(MainActivity.SPACE_SM);
        t.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(CARD_RADIUS_DP));
        bg.setColor(selected ? act.M3_PRIMARY_CONTAINER : act.M3_SURFACE_CONTAINER_HIGHEST);
        t.setBackground(act.withHoverRipple(bg, false));

        ImageView icon = new ImageView(act);
        Drawable d = button.getDrawable();
        if (d != null) icon.setImageDrawable(copy(d));
        icon.setColorFilter(new PorterDuffColorFilter(
                selected ? act.M3_ON_PRIMARY_CONTAINER : act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
        t.addView(icon, new LinearLayout.LayoutParams(act.dp(24), act.dp(24)));

        TextView label = new TextView(act);
        label.setText(name);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setTextColor(selected ? act.M3_ON_PRIMARY_CONTAINER : act.M3_ON_SURFACE);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = act.dp(MainActivity.SPACE_SM);
        t.addView(label, llp);

        CharSequence desc = button.getContentDescription();
        t.setContentDescription(desc != null ? desc : name);
        boolean enabled = button.isEnabled();
        t.setEnabled(enabled);
        // Dimmed like the button (nothing to undo, no other recent document).
        t.setAlpha(enabled ? button.getAlpha() : 0.38f);
        t.setClickable(true);
        t.setOnClickListener(v -> onTile(button));
        return t;
    }

    private void onTile(ImageView button) {
        // Toggles and steps stay in the card, to be tapped again or to show what changed.
        boolean stay = button == act.undoButton || button == act.redoButton
                || button == act.fingerModeButton || button == act.stickersButton
                || button == act.stopwatchButton;
        if (stay) {
            button.performClick();
            refreshIfOpen();
            return;
        }
        // A tool is picked to write with, an action opens its own menu or panel: the card goes.
        close(true);
        button.performClick();
    }

    private Drawable copy(Drawable d) {
        Drawable.ConstantState cs = d.getConstantState();
        return cs != null ? cs.newDrawable(act.getResources()).mutate() : d;
    }
}
