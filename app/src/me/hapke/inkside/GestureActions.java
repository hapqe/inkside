package me.hapke.inkside;

import android.graphics.PorterDuff;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * What a four-finger swipe can do (Settings → Gestures): the clipboard, focus mode, Professor mode and everything
 * that can be a quick favorite. Split out of {@link MainActivity}; reaches shared state through
 * {@code act}.
 */
final class GestureActions {
    static final String NONE = "none";
    static final String COPY = "gesture:copy";
    static final String CUT = "gesture:cut";
    static final String PASTE = "gesture:paste";
    static final String FOCUS_MODE = "gesture:focus_mode";
    /** Starts Professor mode at the open page, or ends it when it runs. */
    static final String PROFESSOR = "gesture:professor";

    /** The swipes, in the order Settings lists them. */
    private static final int[] LISTED = {FingerSwipes.UP, FingerSwipes.DOWN, FingerSwipes.LEFT, FingerSwipes.RIGHT};

    private final MainActivity act;

    GestureActions(MainActivity act) {
        this.act = act;
    }

    /** Down copies and up pastes; sideways does nothing until something is picked. */
    static String defaultFor(int direction) {
        if (direction == FingerSwipes.DOWN) return COPY;
        if (direction == FingerSwipes.UP) return PASTE;
        return NONE;
    }

    /** By {@link FingerSwipes}' directions. */
    static String[] defaults() {
        String[] out = new String[FingerSwipes.DIRECTIONS];
        for (int d = 0; d < out.length; d++) out[d] = defaultFor(d);
        return out;
    }

    /** Everything but the clipboard, which the canvas does itself. */
    void run(String id) {
        if (FOCUS_MODE.equals(id)) {
            if (act.zenMode) act.zen.exitZenMode();
            else act.zen.enterZenMode();
        } else if (PROFESSOR.equals(id)) {
            if (act.professor.isActive()) act.professor.end();
            else act.professor.start(); // says itself why not, when it can't
        } else if (label(id) != null) {
            act.favorites.activateFavorite(id);
        }
    }

    /** Null when it cannot be offered right now (instant chat with AI off). */
    private String label(String id) {
        switch (id) {
            case NONE: return "Nothing";
            case COPY: return "Copy";
            case CUT: return "Cut";
            case PASTE: return "Paste";
            case FOCUS_MODE: return "Focus mode (Zen)";
            case PROFESSOR: return act.aiEnabled ? "Professor mode" : null;
            default:
                RadialFavoritesPainter.Item item = act.favorites.radialItemFor(id);
                return item != null ? item.label : null;
        }
    }

    private int icon(String id) {
        switch (id) {
            case COPY: return R.drawable.ic_copy;
            case CUT: return R.drawable.ic_cut;
            case PASTE: return R.drawable.ic_paste;
            case FOCUS_MODE: return R.drawable.ic_fullscreen;
            case PROFESSOR: return R.drawable.ic_professor;
            case NONE: return R.drawable.ic_close;
            default:
                RadialFavoritesPainter.Item item = act.favorites.radialItemFor(id);
                return item != null ? item.iconRes : R.drawable.ic_close;
        }
    }

    private static final String COPY_NOTE = "Done twice in a row, it cuts instead";

    private static String wayName(int direction) {
        switch (direction) {
            case FingerSwipes.UP: return "up";
            case FingerSwipes.DOWN: return "down";
            case FingerSwipes.LEFT: return "left";
            default: return "right";
        }
    }

    /** One row per swipe, showing what it does; tapping one offers the rest. */
    View[] settingsRows() {
        View[] rows = new View[LISTED.length];
        for (int i = 0; i < rows.length; i++) {
            final int way = LISTED[i];
            String id = act.canvas != null ? act.canvas.getFourFingerAction(way) : defaultFor(way);
            String name = label(id);
            rows[i] = act.settingsPanel.settingsItem(icon(id), "Swipe " + wayName(way),
                    COPY.equals(id) ? "Copy. " + COPY_NOTE : name != null ? name : label(NONE),
                    null, v -> showPicker(way));
        }
        return rows;
    }

    private void showPicker(int way) {
        if (act.canvas == null) return;
        final M3Dialog[] dialog = new M3Dialog[1];
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        addGroup(list, "Actions", way, dialog, NONE, FOCUS_MODE, PROFESSOR, FavoritesStore.ACTION_LAST_DOCUMENT,
                FavoritesStore.TOOL_UNDO, FavoritesStore.TOOL_REDO, FavoritesStore.ACTION_INSTANT_CHAT,
                FavoritesStore.ACTION_NEW_PDF, FavoritesStore.TOOL_FOLDER);
        addGroup(list, "Clipboard", way, dialog, COPY, PASTE, CUT);
        addGroup(list, "Tools", way, dialog, FavoritesStore.TOOL_PENCIL, FavoritesStore.TOOL_ERASER,
                FavoritesStore.TOOL_LASSO, FavoritesStore.TOOL_TEXT);
        addGroup(list, "Brushes", way, dialog, Favorites.brushFavorites());
        dialog[0] = new M3Dialog.Builder(act)
                .setTitle("Four fingers " + wayName(way))
                .setView(list)
                .setNegativeButton("Close", null)
                .show();
    }

    private void addGroup(LinearLayout list, String title, int way, M3Dialog[] dialog, String... ids) {
        String current = act.canvas.getFourFingerAction(way);
        List<View> rows = new ArrayList<>();
        for (String id : ids) {
            String name = label(id);
            if (name == null) continue;
            rows.add(act.settingsPanel.settingsItem(icon(id), name, COPY.equals(id) ? COPY_NOTE : null,
                    id.equals(current) ? checkMark() : null, v -> {
                        if (act.canvas != null) act.canvas.setFourFingerAction(way, id);
                        act.persistence.scheduleSave();
                        act.settingsPanel.repopulateOptionsCard();
                        if (dialog[0] != null) dialog[0].dismiss();
                    }));
        }
        list.addView(act.settingsPanel.settingsGroup(title, rows.toArray(new View[0])), MainActivity.matchWrap());
    }

    private View checkMark() {
        ImageView check = new ImageView(act);
        check.setImageResource(R.drawable.ic_check);
        check.setColorFilter(act.M3_PRIMARY, PorterDuff.Mode.SRC_IN);
        return check;
    }
}
