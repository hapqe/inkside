package me.hapke.inkside;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * The top bar changing over (a file opened or closed, a file of another kind opened): both
 * pills move and resize to where they now belong, the buttons that stay slide to their new
 * places, new ones fade in and the ones that go fade out where they were.
 *
 * <p>This replaced a {@code TransitionManager} ChangeBounds over the whole canvas frame. That
 * one froze the frame's layout while it ran, animated the pills' bounds but not their
 * translation (which is how they are placed, so they jumped sideways and then resized), and
 * ended on bounds it had captured a frame too early. On a phone, where the keyboard and the
 * placement's second pass lay the frame out again meanwhile, the bar could stay off-centre or
 * too wide until something else laid it out. Here every frame sets the widths through layout
 * params and the places through translation, so a layout in between changes nothing.
 */
final class TopBarMorph {
    interface Host {
        /** Puts the bar where it belongs now, at once (nothing posted). */
        void placeTopBarNow();
    }

    private final View frame;
    private final HorizontalScrollView scroll;
    private final LinearLayout row;
    private final LinearLayout toolPill;
    private final LinearLayout navPill;
    /** Containers inside a pill whose children move on their own (the tool row, the file's tools). */
    private final List<ViewGroup> expand = new ArrayList<>();
    private final Host host;

    private static final class Leaf {
        View v;
        ViewGroup pill;
        boolean was;
        float fromX;
        float fromY;
        float fromAlpha;
        boolean active;
        float dx;
        float alpha0;
        float alpha1;
        boolean appears;
        BitmapDrawable ghost;
        float ghostAlpha;
    }

    private final IdentityHashMap<View, Leaf> leaves = new IdentityHashMap<>();
    private boolean pending;
    private long pendingAt;
    private int settleTries;
    private ValueAnimator anim;

    private float fromPillX, fromPillW, fromPillH, fromNavX, fromNavW;
    private boolean fromNavShown;
    private float toPillX, toPillW, toPillH, toNavX, toNavW;
    private boolean navShown;

    TopBarMorph(View frame, HorizontalScrollView scroll, LinearLayout row, LinearLayout toolPill,
                LinearLayout navPill, Host host) {
        this.frame = frame;
        this.scroll = scroll;
        this.row = row;
        this.toolPill = toolPill;
        this.navPill = navPill;
        this.host = host;
    }

    /** {@code g}'s children are moved one by one rather than as one block. */
    void expandChildrenOf(ViewGroup g) {
        if (g == null || expand.contains(g)) return;
        expand.add(g);
        // A button sliding to its new place may be outside its row for a moment; the pill
        // itself still clips what is outside it.
        g.setClipChildren(false);
    }

    boolean running() {
        return anim != null;
    }

    /**
     * The bar is about to change: remembers where everything is on screen now. Called before
     * the buttons are shown or hidden; the change is played from the next frame on.
     */
    void begin() {
        View f = frame;
        if (pending && SystemClock.uptimeMillis() - pendingAt < 500) return;
        if (!f.isLaidOut() || !toolPill.isLaidOut() || toolPill.getWidth() <= 0
                || scroll.getVisibility() != View.VISIBLE || !f.isShown()) {
            return;
        }
        fromPillX = xIn(toolPill, f);
        fromPillW = toolPill.getWidth();
        fromPillH = toolPill.getHeight();
        fromNavShown = navPill.getVisibility() == View.VISIBLE && navPill.getWidth() > 0
                && !Float.isNaN(xIn(navPill, f));
        fromNavX = fromNavShown ? xIn(navPill, f) : 0f;
        fromNavW = navPill.getWidth();
        if (Float.isNaN(fromPillX)) return;

        IdentityHashMap<View, Leaf> from = new IdentityHashMap<>();
        for (Leaf old : collect()) {
            Leaf l = new Leaf();
            l.v = old.v;
            l.pill = old.pill;
            l.was = shown(l.v, l.pill);
            if (l.was) {
                l.fromX = xIn(l.v, l.pill);
                l.fromY = yIn(l.v, l.pill);
                l.fromAlpha = l.v.getAlpha();
            }
            from.put(l.v, l);
        }
        // A change in the middle of one: it goes on from where things are now.
        stop(false);
        leaves.clear();
        leaves.putAll(from);
        pending = true;
        pendingAt = SystemClock.uptimeMillis();
        settleTries = 0;
        ViewTreeObserver vto = f.getViewTreeObserver();
        vto.removeOnPreDrawListener(settle);
        vto.addOnPreDrawListener(settle);
    }

    /**
     * Before the first frame after the change: the bar is placed for real (no posting, so
     * nothing lags), laid out, and only then is what moved measured and played.
     */
    private final ViewTreeObserver.OnPreDrawListener settle = new ViewTreeObserver.OnPreDrawListener() {
        @Override
        public boolean onPreDraw() {
            View f = frame;
            host.placeTopBarNow();
            boolean unsettled = toolPill.isLayoutRequested() || navPill.isLayoutRequested()
                    || scroll.isLayoutRequested();
            if (unsettled && ++settleTries < 4) return false;
            f.getViewTreeObserver().removeOnPreDrawListener(this);
            pending = false;
            start();
            // Drawn from the next frame, which already shows where the change starts from.
            return false;
        }
    };

    private void start() {
        View f = frame;
        // While it plays the bar does not scroll: its place is the animation's.
        scroll.scrollTo(0, 0);
        if (!toolPill.isLaidOut() || toolPill.getWidth() <= 0) {
            leaves.clear();
            return;
        }
        toPillX = xIn(toolPill, f);
        toPillW = toolPill.getWidth();
        toPillH = toolPill.getHeight();
        navShown = navPill.getVisibility() == View.VISIBLE && navPill.getWidth() > 0
                && !Float.isNaN(xIn(navPill, f));
        toNavX = navShown ? xIn(navPill, f) : 0f;
        toNavW = navPill.getWidth();
        if (Float.isNaN(toPillX)) {
            leaves.clear();
            return;
        }
        if (!fromNavShown || !navShown) {
            fromNavX = toNavX;
            fromNavW = toNavW;
        }
        for (Leaf now : collect()) {
            Leaf l = leaves.get(now.v);
            if (l == null) {
                l = now;
                leaves.put(l.v, l);
            }
            l.pill = now.pill;
            boolean shown = shown(l.v, l.pill);
            if (shown) {
                l.active = true;
                l.alpha1 = l.v.getAlpha();
                l.appears = !l.was;
                l.alpha0 = l.was ? l.fromAlpha : 0f;
                l.dx = l.was ? l.fromX - xIn(l.v, l.pill) : 0f;
                if (Float.isNaN(l.dx)) l.dx = 0f;
            } else if (l.was) {
                l.ghost = ghostOf(l);
                if (l.ghost != null) l.pill.getOverlay().add(l.ghost);
            }
        }
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(Motion.CHANGE_MS);
        a.setInterpolator(Motion.STANDARD);
        a.addUpdateListener(x -> apply((Float) x.getAnimatedValue()));
        a.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled || anim != animation) return;
                stop(true);
            }
        });
        anim = a;
        apply(0f);
        a.start();
    }

    /** The placement changed while it plays (a button shown, the name's width): head there instead. */
    void retarget(float pillX, float pillW, float pillH, float navX, float navW) {
        if (anim == null) return;
        toPillX = pillX;
        toPillW = pillW;
        toPillH = pillH;
        if (navShown) {
            toNavX = navX;
            toNavW = navW;
        }
    }

    /** Ends it at once, with everything where the bar now puts it; {@code place}: and places the bar. */
    void stop(boolean place) {
        ValueAnimator a = anim;
        anim = null;
        if (a != null) {
            a.removeAllUpdateListeners();
            a.cancel();
        }
        boolean had = a != null;
        for (Leaf l : leaves.values()) {
            if (l.active) {
                l.v.setTranslationX(0f);
                l.v.setAlpha(l.alpha1);
            }
            if (l.ghost != null) {
                l.pill.getOverlay().remove(l.ghost);
                l.ghost = null;
            }
        }
        if (had) {
            leaves.clear();
            wrap(toolPill, true);
            wrap(navPill, false);
            if (navPill.getParent() == row) navPill.setTranslationX(0f);
            if (place) host.placeTopBarNow();
        }
    }

    private void apply(float e) {
        float pillX = lerp(fromPillX, toPillX, e);
        float pillW = lerp(fromPillW, toPillW, e);
        float pillH = lerp(fromPillH, toPillH, e);
        float navX = lerp(fromNavX, toNavX, e);
        float navW = lerp(fromNavW, toNavW, e);
        size(toolPill, Math.round(pillW), Math.round(pillH));
        boolean navInRow = navPill.getParent() == row;
        int navWi = Math.round(navW);
        if (navShown) size(navPill, navWi, ViewGroup.LayoutParams.WRAP_CONTENT);
        float rowOffset = 0f;
        if (navInRow && navShown) {
            ViewGroup.LayoutParams lp = navPill.getLayoutParams();
            int margin = lp instanceof ViewGroup.MarginLayoutParams
                    ? ((ViewGroup.MarginLayoutParams) lp).leftMargin + ((ViewGroup.MarginLayoutParams) lp).rightMargin : 0;
            rowOffset = navWi + margin;
        }
        int padL = scroll.getPaddingLeft();
        scroll.setTranslationX(pillX - rowOffset - padL - scroll.getLeft());
        size(scroll, Math.round(rowOffset + pillW) + padL + scroll.getPaddingRight(), Integer.MIN_VALUE);
        if (navShown) {
            if (navInRow) navPill.setTranslationX(navX - (pillX - rowOffset));
            else navPill.setTranslationX(navX - navPill.getLeft());
        }
        // The new buttons come in once the pill has made a little room for them.
        float in = clamp((e - 0.2f) / 0.8f);
        float out = clamp(e / 0.45f);
        for (Leaf l : leaves.values()) {
            if (l.active) {
                l.v.setTranslationX(l.dx * (1f - e));
                l.v.setAlpha(l.appears ? l.alpha1 * in : lerp(l.alpha0, l.alpha1, e));
            }
            if (l.ghost != null) l.ghost.setAlpha(Math.round(l.ghostAlpha * (1f - out)));
        }
    }

    // ---- helpers ----

    private List<Leaf> collect() {
        List<Leaf> out = new ArrayList<>();
        collect(navPill, navPill, out);
        collect(toolPill, toolPill, out);
        return out;
    }

    private void collect(ViewGroup g, ViewGroup pill, List<Leaf> out) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c instanceof ViewGroup && expand.contains(c)) {
                collect((ViewGroup) c, pill, out);
                continue;
            }
            Leaf l = new Leaf();
            l.v = c;
            l.pill = pill;
            out.add(l);
        }
    }

    /** Shown as part of its pill: it and everything between it and the pill visible. */
    private static boolean shown(View v, ViewGroup pill) {
        View c = v;
        while (c != null && c != pill) {
            if (c.getVisibility() != View.VISIBLE) return false;
            ViewParent p = c.getParent();
            c = p instanceof View ? (View) p : null;
        }
        return c == pill && pill.getVisibility() == View.VISIBLE;
    }

    /** Where {@code v}'s left edge is drawn in {@code ancestor}'s coordinates; NaN when it is not inside. */
    private static float xIn(View v, View ancestor) {
        float x = 0f;
        View c = v;
        while (c != ancestor) {
            if (c == null) return Float.NaN;
            x += c.getLeft() + c.getTranslationX();
            ViewParent p = c.getParent();
            if (!(p instanceof View)) return Float.NaN;
            View pv = (View) p;
            x -= pv.getScrollX();
            c = pv;
        }
        return x;
    }

    private static float yIn(View v, View ancestor) {
        float y = 0f;
        View c = v;
        while (c != ancestor) {
            if (c == null) return 0f;
            y += c.getTop() + c.getTranslationY();
            ViewParent p = c.getParent();
            if (!(p instanceof View)) return 0f;
            c = (View) p;
        }
        return y;
    }

    /** What a button that just went looked like, to fade out where it was. */
    private BitmapDrawable ghostOf(Leaf l) {
        View v = l.v;
        int w = v.getWidth();
        int h = v.getHeight();
        if (w <= 0 || h <= 0 || (long) w * h > 4_000_000L) return null;
        try {
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            float a = v.getAlpha();
            v.draw(c);
            BitmapDrawable d = new BitmapDrawable(v.getResources(), b);
            int x = Math.round(l.fromX);
            int y = Math.round(l.fromY);
            d.setBounds(x, y, x + w, y + h);
            l.ghostAlpha = 255 * clamp(a);
            d.setAlpha(Math.round(l.ghostAlpha));
            return d;
        } catch (OutOfMemoryError e) {
            return null;
        }
    }

    private static void size(View v, int w, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) return;
        boolean changed = false;
        if (lp.width != w) {
            lp.width = w;
            changed = true;
        }
        if (h != Integer.MIN_VALUE && lp.height != h) {
            lp.height = h;
            changed = true;
        }
        if (changed) v.setLayoutParams(lp);
    }

    private static void wrap(View v, boolean height) {
        size(v, ViewGroup.LayoutParams.WRAP_CONTENT,
                height ? ViewGroup.LayoutParams.WRAP_CONTENT : Integer.MIN_VALUE);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
