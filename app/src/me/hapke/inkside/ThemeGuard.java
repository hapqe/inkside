package me.hapke.inkside;

import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.method.LinkMovementMethod;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.AbsListView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Keeps every window in the app theme, centrally, so a new piece of UI can't slip out of it.
 *
 * Why it exists: colours used to reach a view only if someone remembered to. Views were built
 * with placeholder colours, the saved theme was pushed in later through one long hand-kept list
 * in {@link MainActivity#applyAppTheme}, and whatever the list missed kept the placeholder; the
 * platform's own parts (cursor, selection handles and highlight, spinners, switches, scroll
 * edges and bars) came from the system theme, i.e. the device's wallpaper colours.
 *
 * What it does, for every window {@link #watch}ed (the activities, {@link M3Dialog},
 * {@link M3Menu}, anything else that opens a window):
 * <ul>
 *   <li>the platform parts above get the theme's colours the first time a view is seen and again
 *       after every theme change, unless the view's owner paints them itself ({@link #ownColors});
 *   <li>a view {@link #bind}ed to a styling function is restyled from {@link ThemeConfig#current()}
 *       whenever the theme changes, whether or not it is attached at the time (it catches up when
 *       it is attached). New UI should use this instead of adding to the list in applyAppTheme;
 *   <li>under an Inkside theme, soft shadows are cleared ({@link SketchStyle#shadow}).
 * </ul>
 * {@code tests/theme_lint.py} (run by build.sh) checks the other half: no colour literals,
 * no system colours and no stock widgets in the sources, and no window that is not watched.
 */
final class ThemeGuard {
    private static final int TAG_GEN = R.id.theme_guard_gen;
    private static final int TAG_BINDING = R.id.theme_guard_binding;
    private static final int TAG_OWN = R.id.theme_guard_own;
    private static final int TAG_TINTED = R.id.theme_guard_tinted;

    /** Bumped on every theme change; a view stamped with an older one is restyled. */
    private static int generation = 1;
    private static final List<WeakReference<View>> roots = new ArrayList<>();

    private ThemeGuard() {}

    /** Makes {@code theme} current and restyles every watched window now. */
    static void themeChanged(ThemeConfig.AppTheme theme) {
        ThemeConfig.setCurrent(theme);
        generation++;
        for (int i = roots.size() - 1; i >= 0; i--) {
            View r = roots.get(i).get();
            if (r == null) roots.remove(i);
            else enforce(r);
        }
    }

    /**
     * Keeps {@code root}'s window in the theme, including views added to it later. Call once per
     * window (activity decor view, dialog content, popup content).
     */
    static void watch(View root) {
        if (root == null) return;
        for (int i = roots.size() - 1; i >= 0; i--) {
            View r = roots.get(i).get();
            if (r == root) return;
            if (r == null) roots.remove(i);   // closed menus and dialogs
        }
        roots.add(new WeakReference<>(root));
        root.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        enforce(root);
                    }
                });
        enforce(root);
    }

    /**
     * Styles {@code v} with {@code style} now and after every theme change. The function reads its
     * colours from the theme it is given (or {@link ThemeConfig#current()}), never from literals.
     */
    static <T extends View> T bind(T v, Consumer<ThemeConfig.AppTheme> style) {
        v.setTag(TAG_BINDING, style);
        style.accept(ThemeConfig.current());
        return v;
    }

    /**
     * {@code v} paints its own cursor, handles, tints… (from the theme, like the canvas's inline
     * text editor, whose cursor follows the text colour): the guard leaves its platform parts alone.
     */
    static void ownColors(View v) {
        v.setTag(TAG_OWN, Boolean.TRUE);
    }

    /** Restyles whatever in {@code v}'s tree has not seen the current theme yet. */
    static void enforce(View v) {
        Object gen = v.getTag(TAG_GEN);
        boolean stale = !(gen instanceof Integer) || (Integer) gen != generation;
        if (stale) {
            ThemeConfig.AppTheme t = ThemeConfig.current();
            Object b = v.getTag(TAG_BINDING);
            if (b instanceof Consumer) {
                @SuppressWarnings("unchecked")
                Consumer<ThemeConfig.AppTheme> style = (Consumer<ThemeConfig.AppTheme>) b;
                style.accept(t);
            }
            if (v.getTag(TAG_OWN) == null) styleStock(v, t, !(gen instanceof Integer));
            v.setTag(TAG_GEN, generation);
        }
        // Off again after an Inkside theme: the soft shadows come back once. On: cleared on every
        // pass, as views (re)set their elevation at any time.
        if (stale || SketchStyle.on) SketchStyle.shadow(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) enforce(g.getChildAt(i));
        }
    }

    /** The platform-drawn parts of the stock widgets, in the theme's colours. */
    private static void styleStock(View v, ThemeConfig.AppTheme t, boolean firstSight) {
        int primary = t.primary | 0xFF000000;
        ColorStateList primaryList = ColorStateList.valueOf(primary);

        if (v.isVerticalScrollBarEnabled() || v.isHorizontalScrollBarEnabled()) {
            if (v.isVerticalScrollBarEnabled()) v.setVerticalScrollbarThumbDrawable(scrollThumb(t, v));
            if (v.isHorizontalScrollBarEnabled()) v.setHorizontalScrollbarThumbDrawable(scrollThumb(t, v));
        }
        if (v instanceof ScrollView) ((ScrollView) v).setEdgeEffectColor(primary);
        if (v instanceof HorizontalScrollView) ((HorizontalScrollView) v).setEdgeEffectColor(primary);
        if (v instanceof AbsListView) ((AbsListView) v).setEdgeEffectColor(primary);

        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            boolean editable = tv instanceof EditText || tv.isTextSelectable();
            if (editable) {
                tv.setHighlightColor((t.primary & 0x00FFFFFF) | 0x40000000);
                tintHandles(tv, primaryList);
            }
            if (tv instanceof EditText) {
                GradientDrawable cursor = new GradientDrawable();
                cursor.setColor(primary);
                float den = v.getResources().getDisplayMetrics().density;
                cursor.setSize(Math.max(2, Math.round(2 * den)), Math.round(20 * den));
                tv.setTextCursorDrawable(cursor);
            }
            if (tv.getAutoLinkMask() != 0 || tv.getMovementMethod() instanceof LinkMovementMethod) {
                tv.setLinkTextColor(primary);
            }
        }

        // Tints the owner set itself stay; the guard only fills in (and keeps up) the ones it set.
        boolean tinted = v.getTag(TAG_TINTED) != null;
        if (v instanceof ProgressBar) {
            ProgressBar p = (ProgressBar) v;
            boolean untouched = firstSight && p.getIndeterminateTintList() == null
                    && p.getProgressTintList() == null
                    && (p.getIndeterminateDrawable() == null || p.getIndeterminateDrawable().getColorFilter() == null)
                    && (p.getProgressDrawable() == null || p.getProgressDrawable().getColorFilter() == null);
            if (untouched || tinted) {
                p.setIndeterminateTintList(primaryList);
                p.setProgressTintList(primaryList);
                p.setProgressBackgroundTintList(ColorStateList.valueOf(t.surfaceContainerHighest | 0xFF000000));
                if (p instanceof SeekBar) ((SeekBar) p).setThumbTintList(primaryList);
                v.setTag(TAG_TINTED, Boolean.TRUE);
            }
        } else if (v instanceof CompoundButton) {
            CompoundButton c = (CompoundButton) v;
            boolean untouched = firstSight && c.getButtonTintList() == null
                    && !(c instanceof Switch && (((Switch) c).getThumbTintList() != null
                            || ((Switch) c).getTrackTintList() != null));
            if (untouched || tinted) {
                int[][] states = {{android.R.attr.state_checked}, {}};
                c.setButtonTintList(new ColorStateList(states,
                        new int[] {primary, t.onSurfaceVariant | 0xFF000000}));
                if (c instanceof Switch) {
                    Switch s = (Switch) c;
                    s.setThumbTintList(new ColorStateList(states,
                            new int[] {primary, t.outlineVariant | 0xFF000000}));
                    s.setTrackTintList(new ColorStateList(states,
                            new int[] {t.primaryContainer | 0xFF000000, t.surfaceContainerHighest | 0xFF000000}));
                }
                v.setTag(TAG_TINTED, Boolean.TRUE);
            }
        }
    }

    private static void tintHandles(TextView tv, ColorStateList tint) {
        Drawable[] handles = {tv.getTextSelectHandle(), tv.getTextSelectHandleLeft(), tv.getTextSelectHandleRight()};
        for (int i = 0; i < handles.length; i++) {
            if (handles[i] == null) continue;
            handles[i] = handles[i].mutate();
            handles[i].setTintList(tint);
        }
        if (handles[0] != null) tv.setTextSelectHandle(handles[0]);
        if (handles[1] != null) tv.setTextSelectHandleLeft(handles[1]);
        if (handles[2] != null) tv.setTextSelectHandleRight(handles[2]);
    }

    private static Drawable scrollThumb(ThemeConfig.AppTheme t, View v) {
        GradientDrawable d = new GradientDrawable();
        d.setColor((t.onSurfaceVariant & 0x00FFFFFF) | 0x66000000);
        d.setCornerRadius(4 * v.getResources().getDisplayMetrics().density);
        return d;
    }
}
