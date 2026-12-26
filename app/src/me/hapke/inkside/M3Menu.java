package me.hapke.inkside;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The app's long-press and context menus: a rounded surface card of icon rows in the
 * theme's colours ({@link M3Dialog}'s palette), growing out of where it was opened.
 * Replaces the platform PopupMenu, whose stock look matched nothing else in the app.
 */
final class M3Menu {
    private static final int WIDTH_DP = 240;

    private static final class Item {
        final int icon;
        final String label;
        final boolean destructive;
        final Runnable action;
        final boolean divider;
        /** Drawn as it is (no tint), instead of {@link #icon}. */
        android.graphics.drawable.Drawable image;
        /** A second, smaller line under the label, or null. */
        String sub;
        /** A small heading over the rows that follow (not a row to tap). */
        boolean header;
        /** A trailing delete button: its label once tapped (to confirm), and what it does. */
        String removeLabel;
        Runnable onRemove;
        /** Marked as the one in use (a check at its end). */
        boolean current;

        Item(int icon, String label, boolean destructive, Runnable action, boolean divider) {
            this.icon = icon;
            this.label = label;
            this.destructive = destructive;
            this.action = action;
            this.divider = divider;
        }
    }

    private final Context ctx;
    private final float density;
    private int widthDp = WIDTH_DP;
    private final List<Item> items = new ArrayList<>();
    private PopupWindow window;
    private boolean keepKeyboard;
    private boolean chosen;

    M3Menu(Context ctx) {
        this.ctx = ctx;
        this.density = ctx.getResources().getDisplayMetrics().density;
    }

    /**
     * Opens without taking focus, so the keyboard of the field being typed in stays up
     * (a focusable popup takes the focus away from the field, which closes the keyboard).
     */
    M3Menu keepKeyboard() {
        keepKeyboard = true;
        return this;
    }

    /** A row; {@code icon} 0 for none. */
    M3Menu add(int icon, String label, Runnable action) {
        items.add(new Item(icon, label, false, action, false));
        return this;
    }

    /** A row with a picture of its own, drawn in its own colours (no tint). */
    M3Menu add(android.graphics.drawable.Drawable image, String label, Runnable action) {
        Item it = new Item(0, label, false, action, false);
        it.image = image;
        items.add(it);
        return this;
    }

    /** A row marked with a check when it is the {@code current} one (a choice among a few). */
    M3Menu addChecked(int icon, String label, boolean current, Runnable action) {
        Item it = new Item(icon, label, false, action, false);
        it.current = current;
        items.add(it);
        return this;
    }

    /** A row in the error colour, for deleting and the like. */
    M3Menu addDestructive(int icon, String label, Runnable action) {
        items.add(new Item(icon, label, true, action, false));
        return this;
    }

    /** A wider card than the usual (rows with two lines). */
    M3Menu width(int dp) {
        widthDp = dp;
        return this;
    }

    /** A small heading in the primary colour over the rows that follow. */
    M3Menu header(String label) {
        Item it = new Item(0, label, false, null, false);
        it.header = true;
        items.add(it);
        return this;
    }

    /**
     * A row with a picture, a label and a second line under it, marked when it is the
     * {@code current} one, with a delete button at its end. The first tap on that button
     * turns it into {@code removeLabel} in the error colour; the second runs {@code onRemove}
     * and the row folds away (the menu stays open). {@code action} null: the row is not tappable.
     */
    M3Menu addRemovable(android.graphics.drawable.Drawable image, String label, String sub, boolean current,
                        Runnable action, String removeLabel, Runnable onRemove) {
        Item it = new Item(0, label, false, action, false);
        it.image = image;
        it.sub = sub;
        it.current = current;
        it.removeLabel = removeLabel;
        it.onRemove = onRemove;
        items.add(it);
        return this;
    }

    M3Menu divider() {
        if (!items.isEmpty()) items.add(new Item(0, null, false, null, true));
        return this;
    }

    boolean isEmpty() {
        return items.isEmpty();
    }

    void dismiss() {
        if (window != null) window.dismiss();
    }

    /** Opens under {@code anchor}, its right edge aligned with the anchor's when room is short. */
    M3Menu showUnder(View anchor) {
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        return showAt(anchor, loc[0], loc[1] + anchor.getHeight());
    }

    /** Opens with its corner at screen point (x, y), flipped to stay on screen. */
    M3Menu showAt(View parent, float x, float y) {
        if (items.isEmpty() || parent == null || parent.getWindowToken() == null) return this;
        LinearLayout card = build();
        SketchStyle.outline(card, 8);
        int w = dp(widthDp);
        View root0 = parent.getRootView();
        if (root0.getWidth() > 0) w = Math.min(w, root0.getWidth() - dp(16));
        card.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int h = card.getMeasuredHeight();
        View root = parent.getRootView();
        int screenW = root.getWidth(), screenH = root.getHeight();
        int margin = dp(8);
        int left = Math.round(x);
        int top = Math.round(y);
        boolean flipX = left + w > screenW - margin;
        boolean flipY = top + h > screenH - margin;
        if (flipX) left = Math.max(margin, left - w);
        if (flipY) top = Math.max(margin, top - h);

        window = new PopupWindow(card, w, ViewGroup.LayoutParams.WRAP_CONTENT, !keepKeyboard);
        ThemeGuard.watch(card);
        if (keepKeyboard) window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        if (!keepKeyboard) {
            // Closing a focusable popup hands the focus back to the window, and the input
            // method then pops up for whatever editor holds focus. If no keyboard was up
            // when the menu opened, none must be up after it closes.
            WindowInsets wi = root.getRootWindowInsets();
            final boolean keyboardWasUp = wi != null && wi.isVisible(WindowInsets.Type.ime());
            if (!keyboardWasUp) {
                window.setOnDismissListener(() -> {
                    if (chosen) return;  // an action may be bringing the keyboard on purpose
                    InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm == null || root.getWindowToken() == null) return;
                    imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
                    // The focus change lands a moment after the dismissal: hide again then.
                    root.postDelayed(() -> {
                        if (root.getWindowToken() != null) imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
                    }, 150L);
                });
            }
        }
        window.setBackgroundDrawable(new ColorDrawable(0));
        window.setOutsideTouchable(true);
        window.setElevation(SketchStyle.on ? 0 : dp(8));
        window.setClippingEnabled(true);
        card.setPivotX(flipX ? w : 0);
        card.setPivotY(flipY ? h : 0);
        card.setAlpha(0f);
        card.setScaleX(0.92f);
        card.setScaleY(0.92f);
        window.showAtLocation(parent, Gravity.TOP | Gravity.START, left, top);
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Motion.ENTER_MS)
                .setInterpolator(Motion.LAND).start();
        return this;
    }

    private LinearLayout build() {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(6), dp(6), dp(6), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(M3Dialog.surfaceHighest | 0xFF000000);
        bg.setStroke(Math.max(1, dp(1) / 2), (M3Dialog.outlineVariant & 0x00FFFFFF) | 0x66000000);
        card.setBackground(bg);
        card.setClipToOutline(true);
        for (Item it : items) {
            if (it.divider) {
                View line = new View(ctx);
                line.setBackgroundColor((M3Dialog.outlineVariant & 0x00FFFFFF) | 0x99000000);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
                lp.setMargins(dp(12), dp(4), dp(12), dp(4));
                card.addView(line, lp);
                continue;
            }
            if (it.header) {
                TextView h = new TextView(ctx);
                h.setText(it.label);
                h.setTextColor(M3Dialog.primary);
                h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                h.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                h.setLetterSpacing(0.04f);
                h.setPadding(dp(14), dp(8), dp(14), dp(4));
                card.addView(h, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                continue;
            }
            card.addView(row(it), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return card;
    }

    private View row(Item it) {
        int fg = it.destructive ? M3Dialog.ERROR : M3Dialog.onSurface;
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(46));
        r.setPadding(dp(12), 0, dp(14), 0);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(12));
        r.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((M3Dialog.primary & 0x00FFFFFF) | 0x33000000),
                null, mask));
        r.setClickable(it.action != null);
        if (it.action != null) {
            r.setOnClickListener(v -> {
                chosen = true;
                dismiss();
                it.action.run();
            });
        }
        if (it.icon != 0 || it.image != null) {
            ImageView iv = new ImageView(ctx);
            if (it.image != null) {
                iv.setImageDrawable(it.image);
            } else {
                iv.setImageResource(it.icon);
                iv.setColorFilter(it.destructive ? M3Dialog.ERROR : M3Dialog.onSurfaceVariant);
            }
            int size = it.image != null ? 28 : 20;
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(size), dp(size));
            ilp.rightMargin = dp(14);
            r.addView(iv, ilp);
        }
        TextView t = new TextView(ctx);
        t.setText(it.label);
        t.setTextColor(fg);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        t.setSingleLine(true);
        t.setEllipsize(it.sub != null ? android.text.TextUtils.TruncateAt.END : android.text.TextUtils.TruncateAt.MIDDLE);
        if (it.sub == null) {
            r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            LinearLayout lines = new LinearLayout(ctx);
            lines.setOrientation(LinearLayout.VERTICAL);
            lines.setPadding(0, dp(8), 0, dp(8));
            lines.addView(t);
            TextView sub = new TextView(ctx);
            sub.setText(it.sub);
            sub.setTextColor(M3Dialog.onSurfaceVariant);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sub.setSingleLine(true);
            sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
            lines.addView(sub);
            r.addView(lines, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        if (it.current) {
            ImageView check = new ImageView(ctx);
            check.setImageResource(R.drawable.ic_check);
            check.setColorFilter(M3Dialog.primary);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(18), dp(18));
            clp.leftMargin = dp(8);
            r.addView(check, clp);
        }
        if (it.onRemove != null) r.addView(removeButton(it, r));
        return r;
    }

    /**
     * The delete button at a row's end: a round icon; tapped once it widens into a pill with
     * {@link Item#removeLabel} in the error colour, tapped again it deletes and the row folds.
     */
    private View removeButton(Item it, View row) {
        TextView b = new TextView(ctx);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(dp(36));
        b.setMinWidth(dp(36));
        b.setContentDescription(it.removeLabel);
        android.graphics.drawable.Drawable icon = ctx.getDrawable(R.drawable.ic_delete);
        if (icon != null) {
            icon = icon.mutate();
            icon.setTint(M3Dialog.onSurfaceVariant);
            icon.setBounds(0, 0, dp(20), dp(20));
        }
        final android.graphics.drawable.Drawable trash = icon;
        b.setCompoundDrawables(trash, null, null, null);
        b.setPadding(dp(8), 0, dp(8), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(0); // theme-ok: transparent until armed
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF); // theme-ok: ripple mask, never seen
        mask.setCornerRadius(dp(999));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((M3Dialog.ERROR & 0x00FFFFFF) | 0x33000000), bg, mask));
        final boolean[] armed = {false};
        b.setOnClickListener(v -> {
            if (!armed[0]) {
                armed[0] = true;
                bg.setColor((M3Dialog.ERROR & 0x00FFFFFF) | 0x22000000);
                b.setText(it.removeLabel);
                b.setTextColor(M3Dialog.ERROR);
                if (trash != null) trash.setTint(M3Dialog.ERROR);
                b.setCompoundDrawablePadding(dp(4));
                b.setPadding(dp(10), 0, dp(12), 0);
                Motion.pop(b);
                return;
            }
            b.setEnabled(false);
            it.onRemove.run();
            foldAway(row);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    /** A deleted row fades and folds its height away; the card shrinks with it. */
    private void foldAway(View row) {
        final int h = row.getHeight();
        row.animate().alpha(0f).setDuration(Motion.EXIT_MS).start();
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofInt(h, 0);
        a.setDuration(Motion.CHANGE_MS);
        a.setInterpolator(Motion.STANDARD);
        a.addUpdateListener(an -> {
            ViewGroup.LayoutParams lp = row.getLayoutParams();
            lp.height = (int) an.getAnimatedValue();
            row.setLayoutParams(lp);
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                row.setVisibility(View.GONE);
                if (window != null && window.isShowing() && window.getContentView() != null
                        && window.getContentView().getHeight() <= dp(20)) {
                    dismiss();
                }
            }
        });
        a.start();
    }

    private int dp(int v) {
        return Math.round(v * density);
    }
}
