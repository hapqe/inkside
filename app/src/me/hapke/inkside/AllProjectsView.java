package me.hapke.inkside;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen home library (Notes-style grid): folders, projects, shared PDFs.
 * No side panel — the whole screen is the library until a project is opened.
 */
final class AllProjectsView extends FrameLayout {
    interface Listener {
        void onOpenProject(String path, String name);

        void onOpenSharedPdf(String path);

        default void onLibraryMessage(String msg) {}

        /** The ⋮ in the title row: the app's menu (settings, learning, …). */
        default void onShowMenu(View anchor) {}

        /** {@code path} went to the trash; drop what the app kept about it. */
        default void onDeleted(String path) {}

        /** It is gone: say so and offer to undo it. {@code trashed}: where the trash has it. */
        default void onDeletedNotice(String path, String trashed) {}

        /** Why the library may still be empty ("Fetching…"), or null when it just is. */
        default String emptyBecause() {
            return null;
        }

        /** {@code from} was renamed or moved to {@code to}; what the app kept about it follows. */
        default void onMoved(String from, String to) {}
    }

    /**
     * Tiles still need to be told apart at a glance, but they are not allowed their own
     * palette: each is the app's accent rotated round the hue wheel, so the library
     * reads as the same product as the canvas in every theme.
     */
    private static final int TILE_HUES = 8;

    private final Workspace workspace;
    private final Listener listener;
    private final LinearLayout rootCol;
    private final ImageView upButton;
    private final ImageView menuButton;
    private final TextView titleView;
    private final EditText searchInput;
    private final TextView filterAll;
    private final TextView filterFav;
    private final TextView statusView;
    private final GridLayout grid;
    private final ScrollView scroll;
    private final ImageView searchClear;
    private final View fabScrim;
    private final LinearLayout fabCol;

    private String browsePath = ".";
    private String parentPath;
    private final List<BridgeClient.LibraryEntry> entries = new ArrayList<>();
    private final List<BridgeClient.LibraryEntry> folderTargets = new ArrayList<>();
    /** Projects a shared document can be moved into (top level and this folder). */
    private final List<BridgeClient.LibraryEntry> projectTargets = new ArrayList<>();
    private String searchQuery = "";
    private boolean favoritesOnly;

    // The current theme until applyTheme says otherwise (same roles as Projects passes).
    private int colorSurface = ThemeConfig.current().surface | 0xFF000000;
    private int colorOnSurface = ThemeConfig.current().onSurface | 0xFF000000;
    private int colorOnVariant = ThemeConfig.current().onSurfaceVariant | 0xFF000000;
    private int colorPrimary = ThemeConfig.current().primary | 0xFF000000;
    private int colorPrimaryContainer = ThemeConfig.current().primaryContainer | 0xFF000000;
    private int colorOnPrimaryContainer = ThemeConfig.current().onPrimaryContainer | 0xFF000000;
    private int colorSurfaceHigh = ThemeConfig.current().surfaceContainerHigh | 0xFF000000;
    private int colorOutline = ThemeConfig.current().outlineVariant | 0xFF000000;
    /** True when the theme is a light one — decides shadow strength and tile text. */
    private boolean lightTheme = ThemeConfig.current().light;

    /** Three fingers sliding up or down: the document switcher, as on the canvas. */
    interface DocSwitchGesture {
        /** Whether the gesture is on (Settings → Gestures). */
        boolean enabled();

        /** (x, y) in window coordinates; {@code up}: the fingers went up. */
        void start(float x, float y, boolean up);

        void drag(float dy);

        void end();

        /** A quick swipe: straight to the other of the last two documents. */
        void swipe();
    }

    DocSwitchGesture docSwitchGesture;
    /** Reads the fingers as the canvas does; here only documents mean anything. */
    private final FingerSwipes fingerSwipes;
    private android.view.MotionEvent swipeEvent;

    private static float meanX(android.view.MotionEvent e) {
        float sum = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) sum += e.getX(i);
        return sum / Math.max(1, e.getPointerCount());
    }

    private static float meanY(android.view.MotionEvent e) {
        float sum = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) sum += e.getY(i);
        return sum / Math.max(1, e.getPointerCount());
    }

    private FingerSwipes.Host fingerSwipesHost() {
        return new FingerSwipes.Host() {
            @Override
            public boolean ready() {
                return true;
            }

            @Override
            public void landed() {
                // Three fingers take the touch from the grid: its scroll is cancelled.
                android.view.MotionEvent cancel = android.view.MotionEvent.obtain(swipeEvent);
                cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                try {
                    AllProjectsView.super.dispatchTouchEvent(cancel);
                } finally {
                    cancel.recycle();
                }
            }

            @Override
            public void docSwipe() {
                docSwitchGesture.swipe();
            }

            @Override
            public void docsStart(float x, float y, boolean up) {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                int[] at = new int[2];
                getLocationInWindow(at);
                docSwitchGesture.start(x + at[0], y + at[1], up);
            }

            @Override
            public void docsDrag(float dy) {
                docSwitchGesture.drag(dy);
            }

            @Override
            public void docsEnd() {
                docSwitchGesture.end();
            }
        };
    }

    private boolean swallowTouch;

    private boolean onFab(android.view.MotionEvent ev) {
        return ev.getX() >= fabCol.getLeft() && ev.getX() < fabCol.getRight()
                && ev.getY() >= fabCol.getTop() && ev.getY() < fabCol.getBottom();
    }

    /** Everything from three fingers landing until the last one lifts belongs to the gesture. */
    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (fabOpen && ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && !onFab(ev)) {
            // A touch beside the open New options closes them and does nothing else.
            setFabOpen(false);
            swallowTouch = true;
        }
        if (swallowTouch) {
            int a = ev.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) swallowTouch = false;
            return true;
        }
        fingerSwipes.docsOn = docSwitchGesture != null && docSwitchGesture.enabled();
        swipeEvent = ev;
        if (fingerSwipes.onEvent(ev.getActionMasked(), ev.getPointerCount(), meanX(ev), meanY(ev),
                ev.getEventTime())) {
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    AllProjectsView(Context ctx, Workspace workspace, Listener listener) {
        super(ctx);
        fingerSwipes = new FingerSwipes(android.view.ViewConfiguration.get(ctx).getScaledTouchSlop(),
                ctx.getResources().getDisplayMetrics().density, fingerSwipesHost());
        fingerSwipes.undoOn = false;
        fingerSwipes.fourOn = false;
        this.workspace = workspace;
        this.listener = listener;
        setClickable(true);
        setBackgroundColor(colorSurface);

        rootCol = new LinearLayout(ctx);
        rootCol.setOrientation(LinearLayout.VERTICAL);
        rootCol.setPadding(sidePad(), dp(24), sidePad(), dp(24));

        // —— Top: back (when nested) + title ——
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        upButton = new ImageView(ctx);
        upButton.setImageResource(R.drawable.ic_chevron_left);
        upButton.setPadding(dp(6), dp(6), dp(6), dp(6));
        upButton.setContentDescription("Back");
        upButton.setOnClickListener(v -> navigateUp());
        // Gone, not just hidden, at the top: the title starts at the margin, like everything under it.
        upButton.setVisibility(GONE);
        top.addView(upButton, new LinearLayout.LayoutParams(dp(40), dp(40)));

        titleView = new TextView(ctx);
        titleView.setText("All Projects");
        titleView.setTextSize(28);
        HeadlineFont.apply(titleView);
        titleView.setTextColor(colorOnSurface);
        titleView.setPadding(dp(4), 0, 0, 0);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        menuButton = new ImageView(ctx);
        menuButton.setImageResource(R.drawable.ic_more);
        menuButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        menuButton.setContentDescription("More");
        menuButton.setOnClickListener(v -> {
            if (listener != null) listener.onShowMenu(v);
        });
        top.addView(menuButton, new LinearLayout.LayoutParams(dp(40), dp(40)));
        rootCol.addView(top, matchWrap());

        // —— Search ——
        searchInput = new EditText(ctx);
        searchInput.setHint("Search projects and documents");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(15);
        searchInput.setBackground(pill(colorSurfaceHigh, colorOutline));
        searchInput.setPadding(dp(16), dp(13), dp(48), dp(13));
        searchInput.setCompoundDrawablePadding(dp(10));
        styleSearchIcon();
        searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchInput.setTextColor(colorOnSurface);
        searchInput.setHintTextColor(colorOnVariant);
        LinearLayout.LayoutParams searchLp = matchWrap();
        searchLp.topMargin = dp(16);
        FrameLayout searchBox = new FrameLayout(ctx);
        searchBox.addView(searchInput, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        searchClear = new ImageView(ctx);
        searchClear.setImageResource(R.drawable.ic_close);
        searchClear.setPadding(dp(12), dp(12), dp(12), dp(12));
        searchClear.setContentDescription("Clear search");
        searchClear.setVisibility(GONE);
        searchClear.setOnClickListener(v -> searchInput.setText(""));
        FrameLayout.LayoutParams clearLp = new FrameLayout.LayoutParams(dp(44), dp(44));
        clearLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        clearLp.rightMargin = dp(4);
        searchBox.addView(searchClear, clearLp);
        rootCol.addView(searchBox, searchLp);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override
            public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                searchClear.setVisibility(searchQuery.isEmpty() ? GONE : VISIBLE);
                // What was found stays (narrowed to the new text) until the new results are in.
                foundGen++;
                finding = wide();
                if (!finding) found = null;
                rebuildGrid();
                removeCallbacks(findSoon);
                if (finding) postDelayed(findSoon, 120L);
            }
        });

        // —— Filters ——
        LinearLayout filters = new LinearLayout(ctx);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams filtersLp = matchWrap();
        filtersLp.topMargin = dp(14);
        filtersLp.bottomMargin = dp(8);

        filterAll = filterChip(ctx, "All", true);
        filterAll.setOnClickListener(v -> {
            pickFavorites(false);
        });
        filters.addView(filterAll, chipLp());

        filterFav = filterChip(ctx, "Favorites", false);
        filterFav.setOnClickListener(v -> {
            pickFavorites(true);
        });
        filters.addView(filterFav, chipLp());
        rootCol.addView(filters, filtersLp);

        statusView = new TextView(ctx);
        statusView.setTextSize(13);
        statusView.setTextColor(colorOnVariant);
        statusView.setVisibility(GONE);
        rootCol.addView(statusView, matchWrap());

        scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        grid = new GridLayout(ctx);
        grid.setColumnCount(4);
        grid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        grid.setUseDefaultMargins(false);
        scroll.addView(grid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootCol.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        addView(rootCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Behind the open New options the page steps back, so what can be tapped stands out.
        fabScrim = new View(ctx);
        fabScrim.setBackgroundColor(0x66000000); // theme-ok: a scrim
        fabScrim.setAlpha(0f);
        fabScrim.setVisibility(GONE);
        addView(fabScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // —— "New" button (bottom-right) with its speed dial ——
        fabCol = new LinearLayout(ctx);
        fabCol.setOrientation(LinearLayout.VERTICAL);
        fabCol.setGravity(Gravity.END);
        buildFab();
        FrameLayout.LayoutParams fabFrame = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fabFrame.gravity = Gravity.BOTTOM | Gravity.END;
        fabFrame.setMargins(0, 0, dp(24), dp(24));
        addView(fabCol, fabFrame);

        // Drag a card onto a folder (or the back arrow) to move it there.
        setOnDragListener((v, ev) -> onLibraryDrag(ev));
        makeDropTarget(upButton, () -> parentPath);
    }

    void applyTheme(int surface, int surfaceHigh, int onSurface, int onVariant,
                    int primary, int primaryContainer, int onPrimaryContainer, int outline) {
        // The library is part of the app, not a guest in it: every colour here comes
        // from the same theme the canvas uses. It used to throw these arguments away
        // and paint itself light whatever the rest of the app was set to.
        colorSurface = opaque(surface, colorSurface);
        colorSurfaceHigh = opaque(surfaceHigh, colorSurfaceHigh);
        colorOnSurface = opaque(onSurface, colorOnSurface);
        colorOnVariant = opaque(onVariant, colorOnVariant);
        colorPrimary = opaque(primary, colorPrimary);
        colorPrimaryContainer = opaque(primaryContainer, colorPrimaryContainer);
        colorOnPrimaryContainer = opaque(onPrimaryContainer, colorOnPrimaryContainer);
        colorOutline = opaque(outline, colorOutline);
        lightTheme = luma(colorSurface) > 140;

        setBackgroundColor(colorSurface);
        titleView.setTextColor(colorOnSurface);
        statusView.setTextColor(colorOnVariant);
        searchInput.setBackground(pill(colorSurfaceHigh, colorOutline));
        searchInput.setTextColor(colorOnSurface);
        searchInput.setHintTextColor(colorOnVariant);
        styleSearchIcon();
        tint(upButton, colorOnSurface);
        tint(menuButton, colorOnSurface);
        tint(searchClear, colorOnVariant);
        styleFilters();
        if (!entries.isEmpty()) rebuildGrid();
        // Rebuild the New button in the new colours.
        buildFab();
        rebuildGrid();
    }

    // ---- New button: extended FAB with a speed dial ------------------------------------

    private static final String FAB_LABEL = "New project, folder or PDF in Shared";
    private boolean fabOpen;
    private LinearLayout fabMain;
    private ImageView fabIcon;
    private final List<View> fabOptions = new ArrayList<>();

    private void buildFab() {
        fabCol.removeAllViews();
        fabOptions.clear();
        fabOpen = false;
        fabScrim.setAlpha(0f);
        fabScrim.setVisibility(GONE);
        addFabOption(R.drawable.ic_folder_open, "Project", this::promptNewProject);
        addFabOption(R.drawable.ic_folder, "Folder", this::promptNewFolder);
        addFabOption(R.drawable.ic_pdf_add, "PDF in Shared", this::promptNewSharedPdf);

        fabMain = new LinearLayout(getContext());
        fabMain.setOrientation(LinearLayout.HORIZONTAL);
        fabMain.setGravity(Gravity.CENTER_VERTICAL);
        fabMain.setPadding(dp(18), dp(14), dp(22), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorPrimaryContainer);
        bg.setCornerRadius(dp(18));
        fabMain.setBackground(ripple(bg, colorOnPrimaryContainer));
        elevate(fabMain, 6);
        fabIcon = new ImageView(getContext());
        fabIcon.setImageResource(R.drawable.ic_add);
        tint(fabIcon, colorOnPrimaryContainer);
        fabMain.addView(fabIcon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView label = new TextView(getContext());
        label.setText("New");
        label.setTextSize(15);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setTextColor(colorOnPrimaryContainer);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.leftMargin = dp(10);
        fabMain.addView(label, llp);
        fabMain.setClickable(true);
        fabMain.setContentDescription(FAB_LABEL);
        fabMain.setOnClickListener(v -> setFabOpen(!fabOpen));
        LinearLayout.LayoutParams mlp = fabLp();
        mlp.topMargin = dp(12);
        fabCol.addView(fabMain, mlp);
    }

    private void addFabOption(int icon, String label, Runnable action) {
        LinearLayout opt = new LinearLayout(getContext());
        opt.setOrientation(LinearLayout.HORIZONTAL);
        opt.setGravity(Gravity.CENTER_VERTICAL);
        opt.setPadding(dp(14), dp(10), dp(18), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorSurfaceHigh);
        bg.setStroke(dp(1), colorOutline);
        bg.setCornerRadius(dp(999));
        opt.setBackground(ripple(bg, colorOnSurface));
        elevate(opt, 4);
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(icon);
        tint(iv, colorPrimary);
        opt.addView(iv, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView t = new TextView(getContext());
        t.setText(label);
        t.setTextSize(14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(colorOnSurface);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(10);
        opt.addView(t, tlp);
        opt.setClickable(true);
        opt.setOnClickListener(v -> {
            setFabOpen(false);
            action.run();
        });
        opt.setVisibility(GONE);
        LinearLayout.LayoutParams lp = fabLp();
        lp.topMargin = dp(10);
        fabCol.addView(opt, lp);
        fabOptions.add(opt);
    }

    /** Fan the options out above the button (and turn its + into ×), or fold them away. */
    private void setFabOpen(boolean open) {
        fabOpen = open;
        fabMain.setContentDescription(open ? "Close" : FAB_LABEL);
        fabScrim.animate().cancel();
        if (open) fabScrim.setVisibility(VISIBLE);
        fabScrim.animate().alpha(open ? 1f : 0f).setDuration(open ? Motion.ENTER_MS : Motion.EXIT_MS)
                .withEndAction(() -> fabScrim.setVisibility(fabOpen ? VISIBLE : GONE)).start();
        if (fabIcon != null) {
            fabIcon.animate().rotation(open ? 45f : 0f).setDuration(Motion.CHANGE_MS)
                    .setInterpolator(Motion.LAND).start();
        }
        for (int i = 0; i < fabOptions.size(); i++) {
            View o = fabOptions.get(i);
            // Nearest the button moves first.
            long delay = (fabOptions.size() - 1 - i) * 30L;
            o.animate().cancel();
            if (open) {
                o.setVisibility(VISIBLE);
                o.setAlpha(0f);
                o.setTranslationY(dp(12));
                o.setScaleX(0.86f);
                o.setScaleY(0.86f);
                o.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setStartDelay(delay).setDuration(Motion.ENTER_MS)
                        .setInterpolator(Motion.LAND).start();
            } else {
                o.animate().alpha(0f).translationY(dp(8)).setStartDelay(0)
                        .setDuration(Motion.EXIT_MS - 40).setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                        .withEndAction(() -> o.setVisibility(GONE)).start();
            }
        }
    }

    private android.graphics.drawable.RippleDrawable ripple(android.graphics.drawable.Drawable content, int on) {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((on & 0x00FFFFFF) | 0x29000000), content, null);
    }

    // ---- Drag and drop between cards --------------------------------------------------

    /** What is being dragged: the entry, and whether the finger has really moved. */
    private static final class LibDrag {
        final BridgeClient.LibraryEntry entry;
        /** The card that was pressed: the menu opens at it. */
        View card;
        float startX = Float.NaN, startY = Float.NaN;
        boolean moved;

        LibDrag(BridgeClient.LibraryEntry entry) {
            this.entry = entry;
        }
    }

    private void startCardDrag(View card, BridgeClient.LibraryEntry e) {
        card.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        android.content.ClipData data = android.content.ClipData.newPlainText("library", e.path);
        LibDrag drag = new LibDrag(e);
        drag.card = card;
        card.startDragAndDrop(data, new View.DragShadowBuilder(card), drag, 0);
    }

    /**
     * Root listener: notices whether the finger moved, and when a drag ends without a
     * drop and without moving, treats it as a plain long-press (the item menu).
     */
    private boolean onLibraryDrag(android.view.DragEvent ev) {
        if (!(ev.getLocalState() instanceof LibDrag)) return false;
        LibDrag d = (LibDrag) ev.getLocalState();
        switch (ev.getAction()) {
            case android.view.DragEvent.ACTION_DRAG_STARTED:
                return true;
            case android.view.DragEvent.ACTION_DRAG_LOCATION:
                if (Float.isNaN(d.startX)) {
                    d.startX = ev.getX();
                    d.startY = ev.getY();
                } else if (Math.hypot(ev.getX() - d.startX, ev.getY() - d.startY) > dp(12)) {
                    d.moved = true;
                }
                return true;
            case android.view.DragEvent.ACTION_DROP:
                // Not a target: a drop here is "no drop", so a press released in place
                // ends unhandled and opens the menu below.
                return false;
            case android.view.DragEvent.ACTION_DRAG_ENDED:
                if (!ev.getResult() && !d.moved) post(() -> showItemMenu(d.entry, d.card));
                return true;
            default:
                return true;
        }
    }

    private interface PathSupplier { String get(); }

    /** A card (or the back arrow) that accepts dropped cards: they move into it. */
    private void makeDropTarget(View target, PathSupplier dest) {
        makeDropTarget(target, dest, false);
    }

    /** {@code docsOnly}: a project tile, which takes shared documents but not folders. */
    private void makeDropTarget(View target, PathSupplier dest, boolean docsOnly) {
        target.setOnDragListener((v, ev) -> {
            if (!(ev.getLocalState() instanceof LibDrag)) return false;
            LibDrag d = (LibDrag) ev.getLocalState();
            String to = dest.get();
            // Documents only go into projects (never loose into a folder or the top);
            // folders and projects never into a project.
            boolean ok = to != null && (docsOnly == "pdf".equals(d.entry.kind)) && !to.equals(d.entry.path)
                    && !to.startsWith(d.entry.path + "/")
                    && !to.equals(parentOfPath(d.entry.path));
            switch (ev.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_STARTED:
                    return ok;
                case android.view.DragEvent.ACTION_DRAG_ENTERED:
                    v.animate().scaleX(1.06f).scaleY(1.06f).setDuration(120).start();
                    return true;
                case android.view.DragEvent.ACTION_DRAG_LOCATION:
                    d.moved = true;
                    return true;
                case android.view.DragEvent.ACTION_DRAG_EXITED:
                case android.view.DragEvent.ACTION_DRAG_ENDED:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    return true;
                case android.view.DragEvent.ACTION_DROP:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    moveEntry(d.entry, to);
                    return true;
                default:
                    return true;
            }
        });
    }

    private void moveEntry(BridgeClient.LibraryEntry e, String dest) {
        workspace.libraryMove(e.path, dest, new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String value) {
                followMove(e.path, value);
                if (listener != null) listener.onLibraryMessage("Moved “" + stripPdf(e.name) + "”");
                reload();
            }

            @Override
            public void onError(String message) {
                status(message != null ? message : "Move failed");
            }
        });
    }

    // ---- Custom tile colours (per project / folder, on this tablet) -------------------

    private static final int[] TILE_CHOICES = {
            0xFF2563EB, 0xFF7C3AED, 0xFFDB2777, 0xFFDC2626, 0xFFEA580C,
            0xFFCA8A04, 0xFF16A34A, 0xFF0D9488, 0xFF0891B2, 0xFF475569,
    };

    private android.content.SharedPreferences colorPrefs() {
        return getContext().getSharedPreferences("library_colors", Context.MODE_PRIVATE);
    }

    /** Pick a colour for a project or folder tile; "Automatic" goes back to the theme's. */
    private void promptTileColor(BridgeClient.LibraryEntry e) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        GridLayout swatches = new GridLayout(getContext());
        swatches.setColumnCount(5);
        final M3Dialog[] dlg = new M3Dialog[1];
        for (int c : TILE_CHOICES) {
            View sw = new View(getContext());
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(c);
            sw.setBackground(ripple(d, 0xFFFFFFFF));
            sw.setClickable(true);
            sw.setOnClickListener(v -> {
                colorPrefs().edit().putString(e.path, String.format("#%08X", c)).apply();
                rebuildGrid();
                if (dlg[0] != null) dlg[0].dismiss();
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = dp(40);
            lp.height = dp(40);
            lp.setMargins(dp(8), dp(8), dp(8), dp(8));
            swatches.addView(sw, lp);
        }
        box.addView(swatches);
        dlg[0] = new M3Dialog.Builder(getContext())
                .setTitle("Colour for “" + e.name + "”")
                .setView(box)
                .setNeutralButton("Automatic", (di, w) -> {
                    colorPrefs().edit().remove(e.path).apply();
                    rebuildGrid();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Mix {@code a} into {@code b} by {@code f}, for hairlines that follow the theme. */
    private static int blend(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 0xFF) * f + ((b >> 16) & 0xFF) * (1 - f));
        int g = Math.round(((a >> 8) & 0xFF) * f + ((b >> 8) & 0xFF) * (1 - f));
        int bl = Math.round((a & 0xFF) * f + (b & 0xFF) * (1 - f));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int luma(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    void setTopInset(int px) {
        rootCol.setPadding(sidePad(), Math.max(dp(12), px) + dp(8), sidePad(), 0);
    }

    void showAndReload() {
        setVisibility(VISIBLE);
        bringToFront();
        reload();
    }

    /** Bumped per reload: an older listing that arrives late must not replace a newer one. */
    private int reloadGen;

    /** The folder the grid shows (browsePath is already the next one while it loads). */
    private String shownPath;

    void reload() {
        // No "Loading…" line: it pushed the grid down and back up on every refresh. The
        // grid keeps what it shows until the new listing replaces it in one go.
        final int gen = ++reloadGen;
        workspace.listLibrary(browsePath, new BridgeClient.Callback<BridgeClient.LibraryListing>() {
            @Override
            public void onSuccess(BridgeClient.LibraryListing value) {
                if (gen != reloadGen) return;
                String newPath = value.path != null ? value.path : ".";
                // A background refresh that finds nothing new leaves the grid alone.
                boolean same = newPath.equals(browsePath) && !entries.isEmpty()
                        && sameEntries(entries, value.entries) && grid.getChildCount() > 0;
                // Coming from or going into another folder, not a refresh of this one.
                boolean moved = shownPath != null && !shownPath.equals(newPath);
                boolean deeper = moved && newPath.length() > shownPath.length();
                shownPath = newPath;
                browsePath = newPath;
                parentPath = value.parent;
                if (same) {
                    clearStatus();
                    return;
                }
                entries.clear();
                entries.addAll(value.entries);
                boolean nested = parentPath != null && !parentPath.isEmpty();
                upButton.setVisibility(nested ? VISIBLE : GONE);
                titleView.setText(nested ? displayPath(browsePath) : "All Projects");
                searchInput.setHint(nested ? "Search in " + displayPath(browsePath) : "Search projects and documents");
                clearStatus();
                if (moved) found = null;
                rebuildGrid();
                if (wide()) find();
                if (moved) {
                    scroll.scrollTo(0, 0);
                    arriveGrid(deeper);
                }
                prefetchFolderTargets();
            }

            @Override
            public void onError(String message) {
                if (gen != reloadGen) return;
                status(message != null ? message : "Failed to load library");
            }
        });
    }

    private static boolean sameEntries(List<BridgeClient.LibraryEntry> a, List<BridgeClient.LibraryEntry> b) {
        if (b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            BridgeClient.LibraryEntry x = a.get(i), y = b.get(i);
            if (!java.util.Objects.equals(x.path, y.path) || !java.util.Objects.equals(x.name, y.name)
                    || !java.util.Objects.equals(x.kind, y.kind)) return false;
        }
        return true;
    }

    private void prefetchFolderTargets() {
        folderTargets.clear();
        projectTargets.clear();
        workspace.listLibrary(".", new BridgeClient.Callback<BridgeClient.LibraryListing>() {
            @Override
            public void onSuccess(BridgeClient.LibraryListing value) {
                for (BridgeClient.LibraryEntry e : value.entries) {
                    if ("folder".equals(e.kind)) folderTargets.add(e);
                    else if ("project".equals(e.kind)) projectTargets.add(e);
                }
                for (BridgeClient.LibraryEntry e : entries) {
                    List<BridgeClient.LibraryEntry> into = "folder".equals(e.kind) ? folderTargets
                            : "project".equals(e.kind) ? projectTargets : null;
                    if (into == null) continue;
                    boolean seen = false;
                    for (BridgeClient.LibraryEntry t : into) {
                        if (t.path.equals(e.path)) { seen = true; break; }
                    }
                    if (!seen) into.add(e);
                }
            }

            @Override
            public void onError(String message) { /* ignore */ }
        });
    }

    /** Android back: up one folder; false at the top, where back leaves the app. */
    boolean handleBack() {
        // The New button's options: they close before anything else (back used to leave the app).
        if (fabOpen) {
            setFabOpen(false);
            return true;
        }
        // A search first: back clears it before it leaves the folder.
        if (searchInput.getText().length() > 0) {
            searchInput.setText("");
            searchInput.clearFocus();
            return true;
        }
        if (parentPath == null) return false;
        navigateUp();
        return true;
    }

    private void navigateUp() {
        if (parentPath == null) return;
        browsePath = parentPath;
        reload();
    }

    /** The margin left and right: a phone has no room to give away. */
    private int sidePad() {
        return dp(getResources().getConfiguration().smallestScreenWidthDp < 600 ? 20 : 32);
    }

    /** The magnifier every search field of the app has. */
    private void styleSearchIcon() {
        android.graphics.drawable.Drawable icon = getContext().getDrawable(R.drawable.ic_search);
        if (icon == null) return;
        icon = icon.mutate();
        icon.setTint(colorOnVariant);
        icon.setBounds(0, 0, dp(20), dp(20));
        searchInput.setCompoundDrawables(icon, null, null, null);
    }

    /** The grid of another folder comes in softly instead of replacing the last one in a blink. */
    private void arriveGrid(boolean deeper) {
        grid.animate().cancel();
        grid.setAlpha(0f);
        grid.setTranslationX(dp(deeper ? 24 : -24));
        grid.animate().alpha(1f).translationX(0f).setDuration(Motion.ENTER_MS)
                .setInterpolator(Motion.EMPHASIZED_DECELERATE).start();
    }

    /** What a search or the Favorites filter found, here and in every folder below; null until it is in. */
    private List<BridgeClient.LibraryEntry> found;
    private int foundGen;
    private boolean finding;
    private final Runnable findSoon = this::find;
    /** More would only slow the page down: the search is narrowed instead. */
    private static final int FOUND_MAX = 120;

    /** Looking through the whole library rather than at one folder of it. */
    private boolean wide() {
        return favoritesOnly || !searchQuery.isEmpty();
    }

    private void pickFavorites(boolean on) {
        if (favoritesOnly == on) return;
        favoritesOnly = on;
        found = null;
        foundGen++;
        finding = wide();
        styleFilters();
        rebuildGrid();
        if (wide()) find();
    }

    private void find() {
        removeCallbacks(findSoon);
        if (!wide()) return;
        final int gen = ++foundGen;
        finding = true;
        workspace.findInLibrary(browsePath, searchQuery, new BridgeClient.Callback<List<BridgeClient.LibraryEntry>>() {
            @Override
            public void onSuccess(List<BridgeClient.LibraryEntry> value) {
                if (gen != foundGen || !wide()) return;
                finding = false;
                found = value;
                rebuildGrid();
            }

            @Override
            public void onError(String message) {
                if (gen != foundGen) return;
                finding = false;
                status(message != null ? message : "Search failed");
            }
        });
    }

    /** The library is empty, and why may have changed (a first sync ended): say it anew. */
    void refreshEmpty() {
        if (entries.isEmpty()) rebuildGrid();
    }

    private void rebuildGrid() {
        grid.removeAllViews();
        // The last row scrolls clear of the New button.
        grid.setPadding(0, 0, 0, dp(96));
        int w = getWidth() > 0 ? getWidth() : dp(900);
        int cols = Math.max(2, Math.min(6, (w - 2 * sidePad()) / dp(168)));
        grid.setColumnCount(cols);

        FavoritesStore fav = FavoritesStore.get(getContext());
        List<BridgeClient.LibraryEntry> shown = new ArrayList<>();
        for (BridgeClient.LibraryEntry e : found != null && wide() ? found : entries) {
            if (shown.size() >= FOUND_MAX) break;
            if (searchQuery.length() > 0
                    && !e.name.toLowerCase(Locale.US).contains(searchQuery)) {
                continue;
            }
            if (favoritesOnly && !fav.isFavorite(FavoritesStore.fileId(e.path))) {
                continue;
            }
            shown.add(e);
        }

        int i = 0;
        for (BridgeClient.LibraryEntry e : shown) {
            View card = buildCard(e);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.columnSpec = GridLayout.spec(i % cols, 1f);
            lp.rowSpec = GridLayout.spec(i / cols);
            lp.setMargins(dp(12), dp(12), dp(12), dp(24));
            grid.addView(card, lp);
            i++;
        }
        // A short first row keeps its cards at the left, at the width they have in a full one.
        for (; i > 0 && i < cols; i++) {
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = 0;
            lp.columnSpec = GridLayout.spec(i, 1f);
            lp.rowSpec = GridLayout.spec(0);
            lp.setMargins(dp(12), 0, dp(12), 0);
            grid.addView(new View(getContext()), lp);
        }
        if (shown.isEmpty()) {
            // The search is still looking: nothing found yet is not nothing there.
            if (wide() && finding) return;
            grid.setColumnCount(1);
            grid.addView(emptyState(), new GridLayout.LayoutParams(GridLayout.spec(0), GridLayout.spec(0, 1f)));
        }
    }

    /** Nothing to show: what this place is for, and what to do about it. */
    private View emptyState() {
        String title, hint;
        int icon;
        String why = listener != null ? listener.emptyBecause() : null;
        if (!searchQuery.isEmpty()) {
            icon = R.drawable.ic_search;
            title = "No results for “" + searchInput.getText().toString().trim() + "”";
            hint = favoritesOnly ? "Only favorites are searched. Pick All to search everything."
                    : "Names of projects, folders and PDFs are searched"
                    + (parentPath != null ? " in this folder." : ".");
        } else if (favoritesOnly) {
            icon = R.drawable.ic_star;
            title = "No favorites yet";
            hint = "Hold a project or document and pick Add to favorites to find it here.";
        } else if (why != null) {
            icon = R.drawable.ic_sync;
            title = why;
            hint = "Your projects appear here as they arrive.";
        } else if (parentPath != null) {
            icon = R.drawable.ic_folder_open;
            title = "This folder is empty";
            hint = "Tap New to add a project or folder, or drag one onto this folder.";
        } else {
            icon = R.drawable.ic_folder_open;
            title = "Create your first project";
            hint = "A project keeps the documents, files and chats of one subject together. Tap New to start.";
        }
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(72), dp(24), dp(24));
        FrameLayout disc = new FrameLayout(getContext());
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(colorPrimaryContainer);
        disc.setBackground(bg);
        ImageView glyph = new ImageView(getContext());
        glyph.setImageResource(icon);
        tint(glyph, colorOnPrimaryContainer);
        disc.addView(glyph, new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER));
        box.addView(disc, new LinearLayout.LayoutParams(dp(72), dp(72)));
        TextView t = new TextView(getContext());
        t.setText(title);
        t.setTextColor(colorOnSurface);
        t.setTextSize(20);
        t.setGravity(Gravity.CENTER);
        HeadlineFont.apply(t);
        t.setPadding(0, dp(16), 0, dp(8));
        box.addView(t);
        TextView h = new TextView(getContext());
        h.setText(hint);
        h.setTextColor(colorOnVariant);
        h.setTextSize(14);
        h.setGravity(Gravity.CENTER);
        h.setMaxWidth(dp(360));
        box.addView(h);
        return box;
    }

    /** Dark or light, whichever reads on a tile of {@code color}. */
    private static int onTile(int color, int alpha) {
        return (alpha << 24) | (luma(color) > 135 ? 0x16181D : 0xFFFFFF);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != oldw && !entries.isEmpty()) rebuildGrid();
    }

    private View buildCard(BridgeClient.LibraryEntry e) {
        Context ctx = getContext();
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout tile = new FrameLayout(ctx);
        int tileSize = dp(132);
        boolean isPdf = "pdf".equals(e.kind);

        if (isPdf) {
            // Note thumbnail: white page with subtle lines
            GradientDrawable page = new GradientDrawable();
            page.setCornerRadius(dp(16));
            page.setColor(colorSurfaceHigh);
            page.setStroke(dp(1), colorOutline);
            // On the tile itself, not a backing child: in a FrameLayout elevation also
            // decides draw order, so an elevated backdrop covered the page preview.
            tile.setBackground(page);
            elevate(tile, 2);

            LinearLayout preview = new LinearLayout(ctx);
            preview.setOrientation(LinearLayout.VERTICAL);
            preview.setPadding(dp(14), dp(16), dp(14), dp(14));
            for (int i = 0; i < 4; i++) {
                View line = new View(ctx);
                GradientDrawable ld = new GradientDrawable();
                ld.setCornerRadius(dp(2));
                ld.setColor(blend(colorOnSurface, colorSurfaceHigh, 0.32f));
                line.setBackground(ld);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                        i == 3 ? dp(48) : ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
                llp.bottomMargin = dp(8);
                preview.addView(line, llp);
            }
            tile.addView(preview, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            ImageView pdfIcon = new ImageView(ctx);
            pdfIcon.setImageResource(R.drawable.ic_pdf);
            tint(pdfIcon, colorPrimary);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(28), dp(28));
            ilp.gravity = Gravity.BOTTOM | Gravity.START;
            ilp.setMargins(dp(12), 0, 0, dp(12));
            tile.addView(pdfIcon, ilp);
        } else {
            // Folder / project: solid color tile with initial
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(20));
            bg.setColor(colorForPath(e.path));
            tile.setBackground(bg);
            elevate(tile, 3);

            if ("folder".equals(e.kind)) {
                // Folders look like folders; projects keep their initial and badge.
                ImageView folder = new ImageView(ctx);
                folder.setImageResource(R.drawable.ic_folder);
                tint(folder, onTile(colorForPath(e.path), 0xE6));
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(dp(60), dp(60));
                flp.gravity = Gravity.CENTER;
                tile.addView(folder, flp);
            } else {
                TextView letter = new TextView(ctx);
                letter.setText(initialOf(e.name));
                letter.setTextColor(onTile(colorForPath(e.path), 0xFF));
                letter.setTextSize(42);
                letter.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                letter.setGravity(Gravity.CENTER);
                tile.addView(letter, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }

            if ("project".equals(e.kind)) {
                TextView badge = new TextView(ctx);
                badge.setText("Project");
                badge.setTextSize(11);
                badge.setTextColor(onTile(colorForPath(e.path), 0xE6));
                badge.setPadding(dp(9), dp(4), dp(9), dp(4));
                GradientDrawable bbg = new GradientDrawable();
                bbg.setCornerRadius(dp(9));
                bbg.setColor(lightTheme ? 0x22000000 : 0x38000000);
                badge.setBackground(bbg);
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                blp.bottomMargin = dp(10);
                tile.addView(badge, blp);
            }
        }

        FavoritesStore fav = FavoritesStore.get(ctx);
        if (fav.isFavorite(FavoritesStore.fileId(e.path))) {
            ImageView star = new ImageView(ctx);
            star.setImageResource(R.drawable.ic_star);
            star.setColorFilter(0xFFFFC107, android.graphics.PorterDuff.Mode.SRC_IN);
            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(18), dp(18));
            slp.gravity = Gravity.BOTTOM | Gravity.END;
            slp.setMargins(0, 0, dp(10), dp(8));
            tile.addView(star, slp);
        }

        wrap.addView(tile, new LinearLayout.LayoutParams(tileSize, tileSize));

        TextView name = new TextView(ctx);
        name.setText(stripPdf(e.name));
        name.setTextColor(colorOnSurface);
        name.setTextSize(14);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(dp(2), dp(12), dp(2), 0);
        wrap.addView(name, matchWrap());
        // Found further down: where it is tells two of the same name apart.
        if (wide() && !parentOfPath(e.path).equals(browsePath)) {
            TextView where = new TextView(ctx);
            where.setText(parentOfPath(e.path).replace("/", " / "));
            where.setTextColor(colorOnVariant);
            where.setTextSize(12);
            where.setGravity(Gravity.CENTER_HORIZONTAL);
            where.setSingleLine(true);
            where.setEllipsize(android.text.TextUtils.TruncateAt.START);
            wrap.addView(where, matchWrap());
        }
        wrap.setContentDescription(stripPdf(e.name) + ", "
                + ("project".equals(e.kind) ? "project" : "folder".equals(e.kind) ? "folder" : "document"));

        wrap.setClickable(true);
        wrap.setFocusable(true);
        wrap.setOnClickListener(v -> onEntryClick(e));
        // Long-press lifts the card: drop it on a folder (a document also on a project)
        // to move it there; let go without moving and the item menu opens instead.
        wrap.setOnLongClickListener(v -> {
            startCardDrag(tile, e);
            return true;
        });
        if ("folder".equals(e.kind)) makeDropTarget(tile, () -> e.path);
        // Shared documents can be dropped into a project.
        if ("project".equals(e.kind)) makeDropTarget(tile, () -> e.path, true);
        return wrap;
    }

    private void onEntryClick(BridgeClient.LibraryEntry e) {
        if ("folder".equals(e.kind)) {
            // Out of the search and into the folder it found.
            browsePath = e.path;
            if (favoritesOnly) pickFavorites(false);
            if (!searchQuery.isEmpty()) searchInput.setText("");
            reload();
        } else if ("project".equals(e.kind)) {
            if (listener != null) listener.onOpenProject(e.path, e.name);
        } else if ("pdf".equals(e.kind)) {
            if (listener != null) listener.onOpenSharedPdf(e.path);
        }
    }

    private void showItemMenu(BridgeClient.LibraryEntry e, View card) {
        FavoritesStore fav = FavoritesStore.get(getContext());
        String id = FavoritesStore.fileId(e.path);
        boolean on = fav.isFavorite(id);
        M3Menu menu = new M3Menu(getContext());
        menu.add(R.drawable.ic_star, on ? "Remove from favorites" : "Add to favorites", () -> {
            fav.toggle(id);
            rebuildGrid();
        });
        if (!"pdf".equals(e.kind)) menu.add(R.drawable.ic_edit, "Rename\u2026", () -> promptRename(e));
        menu.add(R.drawable.ic_folder_open, "Move to\u2026", () -> promptMove(e));
        if (!"pdf".equals(e.kind)) menu.add(R.drawable.ic_palette, "Change colour\u2026", () -> promptTileColor(e));
        menu.addDestructive(R.drawable.ic_delete, "Delete\u2026", () -> confirmDelete(e));
        if (card != null && card.isAttachedToWindow()) {
            int[] loc = new int[2];
            card.getLocationOnScreen(loc);
            menu.showAt(card, loc[0] + card.getWidth() * 0.5f, loc[1] + card.getHeight() * 0.5f);
        } else {
            menu.showAt(this, getWidth() * 0.5f, getHeight() * 0.4f);
        }
    }

    private void confirmDelete(BridgeClient.LibraryEntry e) {
        String what = "project".equals(e.kind) ? "project" : "folder".equals(e.kind) ? "folder" : "PDF";
        String msg = "pdf".equals(e.kind)
                ? "It goes to Recently deleted with its handwriting, and you can put it back."
                : "Everything in it goes to Recently deleted, documents and handwriting included. You can put it back.";
        new M3Dialog.Builder(getContext())
                .setTitle("Delete " + what + " \u201c" + stripPdf(e.name) + "\u201d?")
                .setMessage(msg)
                .setPositiveButton("Delete", (d, w) -> {
                    JSONObject body = new JSONObject();
                    try {
                        body.put("path", e.path);
                    } catch (Exception ignored) {
                        return;
                    }
                    workspace.fsOp("/fs/delete", body, new BridgeClient.Callback<String>() {
                        @Override
                        public void onSuccess(String value) {
                            FavoritesStore.get(getContext()).setFavorite(FavoritesStore.fileId(e.path), false);
                            if (listener != null) {
                                listener.onDeleted(e.path);
                                listener.onDeletedNotice(e.path, value);
                            }
                            reload();
                        }

                        @Override
                        public void onError(String message) {
                            status(message != null ? message : "Delete failed");
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptRename(BridgeClient.LibraryEntry e) {
        String what = "project".equals(e.kind) ? "project" : "folder";
        promptName("Rename " + what, "Name", "Rename", e.name, name -> {
            if (name.equals(e.name)) return;
            JSONObject body = new JSONObject();
            try {
                body.put("path", e.path);
                body.put("name", name);
            } catch (Exception ignored) {
                return;
            }
            workspace.fsOp("/fs/rename", body, new BridgeClient.Callback<String>() {
                @Override
                public void onSuccess(String value) {
                    followMove(e.path, value);
                    if (listener != null) listener.onLibraryMessage("Renamed to “" + name + "”");
                    reload();
                }

                @Override
                public void onError(String message) {
                    status(message != null ? message : "Rename failed");
                }
            });
        });
    }

    /**
     * An item and everything in it now live at {@code to}: tile colours and favorites follow,
     * and the app moves the rest (handwriting, chats, the open project).
     */
    private void followMove(String from, String to) {
        if (to == null || to.isEmpty()) return;
        String f = FavoritesStore.normalizePath(from);
        String t = FavoritesStore.normalizePath(to);
        if (f.equals(t)) return;
        android.content.SharedPreferences prefs = colorPrefs();
        android.content.SharedPreferences.Editor ed = prefs.edit();
        for (java.util.Map.Entry<String, ?> c : prefs.getAll().entrySet()) {
            String k = FavoritesStore.normalizePath(c.getKey());
            if (!(c.getValue() instanceof String) || !(k.equals(f) || k.startsWith(f + "/"))) continue;
            ed.remove(c.getKey()).putString(t + k.substring(f.length()), (String) c.getValue());
        }
        ed.apply();
        FavoritesStore fav = FavoritesStore.get(getContext());
        for (String id : fav.fileIdsUnder(f)) {
            fav.replaceId(id, FavoritesStore.fileId(t + FavoritesStore.pathFromFileId(id).substring(f.length())));
        }
        if (listener != null) listener.onMoved(from, to);
    }

    private void promptNewFolder() {
        promptName("New folder", "Folder name", name ->
                workspace.libraryMkdir(browsePath, name, reloadCb("Folder created")));
    }

    private void promptNewProject() {
        promptName("New project", "Project name", name ->
                workspace.libraryCreateProject(browsePath, name,
                        new BridgeClient.Callback<BridgeClient.LibraryEntry>() {
                            @Override
                            public void onSuccess(BridgeClient.LibraryEntry value) {
                                reload();
                                if (listener != null) {
                                    listener.onOpenProject(value.path, value.name);
                                }
                            }

                            @Override
                            public void onError(String message) {
                                status(message != null ? message : "Could not create project");
                            }
                        }));
    }

    private void promptNewSharedPdf() {
        promptName("New PDF in Shared", "Document name", name -> {
            String n = name.trim();
            if (!n.toLowerCase(Locale.US).endsWith(".pdf")) n = n + ".pdf";
            if (n.contains("/")) n = n.substring(n.lastIndexOf('/') + 1);
            // A document without a project lives in the Shared project, never loose in the
            // library (whatever folder is open).
            String rel = Projects.SHARED + "/" + n;
            if (listener instanceof CreatePdfListener) {
                ((CreatePdfListener) listener).onCreateSharedPdf(rel);
            } else if (listener != null) {
                listener.onLibraryMessage("create-pdf:" + rel);
            }
        });
    }

    /** Optional host hook for creating a real blank PDF in the library. */
    interface CreatePdfListener extends Listener {
        void onCreateSharedPdf(String relativePath);
    }

    /** One place the picker offers: where it goes, how it is shown. */
    private static final class MoveTarget {
        final String path;
        final String title;
        final String subtitle;
        /** "root", "folder" or "project": decides the leading tile. */
        final String kind;

        MoveTarget(String path, String title, String subtitle, String kind) {
            this.path = path;
            this.title = title;
            this.subtitle = subtitle;
            this.kind = kind;
        }
    }

    /**
     * Move to…: the library's places as rows, each led by a small copy of its grid tile
     * (same colour, folder glyph or initial), its name above the folder it sits in.
     * Folders and projects come in their own groups; where the item already is shows,
     * marked and not tappable, so the list reads as a map of the library.
     */
    private void promptMove(BridgeClient.LibraryEntry e) {
        String here = parentOfPath(e.path);
        boolean doc = "pdf".equals(e.kind);
        List<MoveTarget> folders = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        // A document only goes into a project: none lie loose in the library.
        if (!doc) {
            folders.add(new MoveTarget(".", "All Projects", "Top of the library", "root"));
            seen.add(".");
        }
        for (BridgeClient.LibraryEntry f : doc ? new ArrayList<BridgeClient.LibraryEntry>() : folderTargets) {
            if (f.path.equals(e.path)) continue;
            if (e.path.startsWith(f.path + "/")) continue;
            if (seen.contains(f.path)) continue;
            seen.add(f.path);
            folders.add(new MoveTarget(f.path, displayPath(f.path), locationOf(f.path), "folder"));
        }
        if (!doc && !seen.contains(browsePath)) {
            folders.add(new MoveTarget(browsePath, displayPath(browsePath),
                    locationOf(browsePath), "folder"));
        }
        // A document goes into a project; Shared keeps it shared with every project.
        List<MoveTarget> projects = new ArrayList<>();
        if (doc) {
            for (BridgeClient.LibraryEntry p : projectTargets) {
                if (p.path.equals(here)) continue;
                projects.add(new MoveTarget(p.path, displayPath(p.path),
                        Projects.SHARED.equals(p.path) ? "Shared, seen in every project"
                                : "In the project, no longer shared", "project"));
            }
        }

        Context ctx = getContext();
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        M3Dialog[] shown = new M3Dialog[1];
        MoveCb pick = dest -> {
            if (shown[0] != null) shown[0].dismiss();
            if (dest.equals(here)) return;
            workspace.libraryMove(e.path, dest, new BridgeClient.Callback<String>() {
                @Override
                public void onSuccess(String value) {
                    followMove(e.path, value);
                    reload();
                }

                @Override
                public void onError(String message) {
                    status(message != null ? message : "Move failed");
                }
            });
        };
        if (!projects.isEmpty() && !folders.isEmpty()) list.addView(moveSection(ctx, "Folders", true));
        for (MoveTarget t : folders) list.addView(moveRow(ctx, t, t.path.equals(here), pick));
        if (!projects.isEmpty()) {
            list.addView(moveSection(ctx, "Projects", folders.isEmpty()));
            for (MoveTarget t : projects) list.addView(moveRow(ctx, t, false, pick));
        }

        shown[0] = new M3Dialog.Builder(ctx)
                .setTitle("Move “" + stripPdf(e.name) + "”")
                .setView(list)
                .setNegativeButton("Cancel", null)
                .show();
    }

    private interface MoveCb { void accept(String dest); }

    /** Group label in the picker: Material's title-small in the accent. */
    private TextView moveSection(Context ctx, String label, boolean first) {
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextSize(14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(M3Dialog.primary);
        t.setPadding(dp(MainActivity.SPACE_LG), dp(first ? 0 : MainActivity.SPACE_XL + MainActivity.SPACE_SM),
                dp(MainActivity.SPACE_LG), dp(MainActivity.SPACE_MD));
        return t;
    }

    private View moveRow(Context ctx, MoveTarget t, boolean current, MoveCb pick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(60));
        row.setPadding(dp(MainActivity.SPACE_LG), dp(MainActivity.SPACE_MD),
                dp(MainActivity.SPACE_XL), dp(MainActivity.SPACE_MD));

        // The leading tile: the grid tile in small.
        FrameLayout tile = new FrameLayout(ctx);
        GradientDrawable tbg = new GradientDrawable();
        tbg.setCornerRadius(dp(12));
        boolean root = "root".equals(t.kind);
        tbg.setColor(root ? M3Dialog.primaryContainer : colorForPath(t.path));
        SketchStyle.border(tbg, getResources().getDisplayMetrics().density);
        tile.setBackground(tbg);
        int glyphColor = root ? M3Dialog.onPrimaryContainer
                : onTile(colorForPath(t.path), 0xE6);
        if ("project".equals(t.kind)) {
            TextView letter = new TextView(ctx);
            letter.setText(initialOf(t.title));
            letter.setTextColor(glyphColor);
            letter.setTextSize(18);
            letter.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            letter.setGravity(Gravity.CENTER);
            tile.addView(letter, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            ImageView glyph = new ImageView(ctx);
            glyph.setImageResource(root ? R.drawable.ic_folder_open : R.drawable.ic_folder);
            tint(glyph, glyphColor);
            FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(dp(22), dp(22));
            glp.gravity = Gravity.CENTER;
            tile.addView(glyph, glp);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(40), dp(40));
        tlp.rightMargin = dp(MainActivity.SPACE_XL + MainActivity.SPACE_SM);
        row.addView(tile, tlp);

        LinearLayout text = new LinearLayout(ctx);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(ctx);
        title.setText(t.title);
        title.setTextSize(16);
        title.setTextColor(M3Dialog.onSurface);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(title);
        TextView sub = new TextView(ctx);
        sub.setText(current ? "Here now" : t.subtitle);
        sub.setTextSize(13);
        sub.setTextColor(M3Dialog.onSurfaceVariant);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.START);
        LinearLayout.LayoutParams slp = matchWrap();
        slp.topMargin = dp(MainActivity.SPACE_XS);
        text.addView(sub, slp);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (current) {
            ImageView check = new ImageView(ctx);
            check.setImageResource(R.drawable.ic_check);
            tint(check, M3Dialog.primary);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(20), dp(20));
            clp.leftMargin = dp(MainActivity.SPACE_LG);
            row.addView(check, clp);
            // Where it already is: shown for orientation, not a choice.
            tile.setAlpha(0.6f);
            title.setAlpha(0.6f);
        } else {
            GradientDrawable content = new GradientDrawable();
            content.setCornerRadius(dp(16));
            content.setColor(0x00000000);
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(dp(16));
            mask.setColor(0xFFFFFFFF);
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(
                            (M3Dialog.onSurface & 0x00FFFFFF) | 0x29000000), content, mask));
            row.setOnClickListener(v -> pick.accept(t.path));
        }
        row.setLayoutParams(matchWrap());
        return row;
    }

    /** "In Uni / Maths" for a nested place, "In All Projects" at the top. */
    private static String locationOf(String path) {
        String parent = parentOfPath(path);
        if (".".equals(parent)) return "In All Projects";
        return "In " + parent.replace("/", " / ");
    }

    private interface NameCb { void accept(String name); }

    private void promptName(String title, String hint, NameCb cb) {
        promptName(title, hint, "Create", null, cb);
    }

    private void promptName(String title, String hint, String okLabel, String initial, NameCb cb) {
        EditText input = new EditText(getContext());
        input.setHint(hint);
        if (initial != null) {
            input.setText(initial);
            input.setSelection(0, initial.length());
        }
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setSingleLine(true);
        int pad = dp(20);
        input.setPadding(pad, dp(12), pad, dp(12));
        new M3Dialog.Builder(getContext())
                .setTitle(title)
                .setView(input)
                .setPositiveButton(okLabel, (d, w) -> {
                    String name = input.getText() != null
                            ? input.getText().toString().trim() : "";
                    if (!name.isEmpty()) cb.accept(name);
                })
                .setNegativeButton("Cancel", null)
                .requireText(input)
                .show();
    }

    private BridgeClient.Callback<BridgeClient.LibraryEntry> reloadCb(String okMsg) {
        return new BridgeClient.Callback<BridgeClient.LibraryEntry>() {
            @Override
            public void onSuccess(BridgeClient.LibraryEntry value) {
                if (listener != null && okMsg != null) listener.onLibraryMessage(okMsg);
                reload();
            }

            @Override
            public void onError(String message) {
                status(message != null ? message : "Failed");
            }
        };
    }

    private void status(String msg) {
        statusView.setVisibility(VISIBLE);
        statusView.setText(msg);
    }

    private void clearStatus() {
        statusView.setVisibility(GONE);
        statusView.setText("");
    }

    private void styleFilters() {
        styleChip(filterAll, !favoritesOnly);
        styleChip(filterFav, favoritesOnly);
    }

    private TextView filterChip(Context ctx, String label, boolean selected) {
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextSize(14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(32));
        styleChip(t, selected);
        return t;
    }

    /** Material 3 filter chip: 8dp corners, a leading check when selected. */
    private void styleChip(TextView t, boolean selected) {
        if (t == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        if (selected) {
            bg.setColor(colorPrimaryContainer);
            t.setTextColor(colorOnPrimaryContainer);
        } else {
            bg.setColor(colorSurfaceHigh);
            bg.setStroke(dp(1), colorOutline);
            t.setTextColor(colorOnSurface);
        }
        t.setBackground(bg);
        android.graphics.drawable.Drawable check = null;
        if (selected) {
            check = t.getContext().getDrawable(R.drawable.ic_check).mutate();
            check.setTint(colorOnPrimaryContainer);
            check.setBounds(0, 0, dp(18), dp(18));
        }
        t.setCompoundDrawablesRelative(check, null, null, null);
        t.setCompoundDrawablePadding(dp(8));
        t.setPadding(dp(selected ? 8 : 16), dp(6), dp(16), dp(6));
    }

    private LinearLayout.LayoutParams fabLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        return lp;
    }

    private GradientDrawable pill(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(24));
        g.setColor(fill);
        g.setStroke(dp(1), stroke);
        SketchStyle.border(g, getResources().getDisplayMetrics().density);
        return g;
    }

    private static int opaque(int argb, int fallback) {
        return argb == 0 ? fallback : (argb | 0xFF000000);
    }

    /** The accent, rotated to one of a few hues and pushed to tile saturation. */
    private int colorForPath(String path) {
        String custom = path != null ? colorPrefs().getString(path, null) : null;
        if (custom != null) {
            try {
                return android.graphics.Color.parseColor(custom);
            } catch (IllegalArgumentException ignored) {
            }
        }
        int h = path != null ? path.hashCode() : 0;
        int slot = Math.floorMod(h, TILE_HUES);
        float[] hsv = new float[3];
        android.graphics.Color.colorToHSV(colorPrimary, hsv);
        hsv[0] = (hsv[0] + slot * (360f / TILE_HUES)) % 360f;
        hsv[1] = Math.max(0.35f, Math.min(0.72f, hsv[1] + 0.25f));
        hsv[2] = lightTheme ? 0.82f : 0.52f;
        return android.graphics.Color.HSVToColor(hsv);
    }

    /** Rounded shadow that follows the tile instead of boxing it. */
    private void elevate(View v, int dpElevation) {
        v.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        v.setClipToOutline(true);
        SketchStyle.elevate(v, dpElevation);
    }

    private static String initialOf(String name) {
        if (name == null || name.isEmpty()) return "?";
        return name.substring(0, 1).toLowerCase(Locale.US);
    }

    private static String stripPdf(String name) {
        if (name == null) return "";
        if (name.toLowerCase(Locale.US).endsWith(".pdf") && name.length() > 4) {
            return name.substring(0, name.length() - 4);
        }
        return name;
    }

    private static String displayPath(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return "All Projects";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String parentOfPath(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return ".";
        int slash = path.lastIndexOf('/');
        if (slash <= 0) return ".";
        return path.substring(0, slash);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static void tint(ImageView iv, int color) {
        if (iv != null) iv.setColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN);
    }
}
