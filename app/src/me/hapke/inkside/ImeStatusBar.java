package me.hapke.inkside;

import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowInsetsController;

import java.util.List;

/**
 * Keeps the top of the screen in the app's colours while the soft keyboard is up.
 *
 * The app hides the status bar. On Android 15 (the phone, with Gboard) the keyboard's own
 * window then paints a status-bar background where the hidden bar would be: a light strip
 * across the top of the app for as long as the keyboard is open, whatever the app's theme.
 * It is the keyboard's window, not ours, so a window background or hiding the bars again does
 * nothing against it; it is only left out while the status bar is showing. So while the
 * keyboard is up the status bar is shown, transparent over the app's own surface and with icons
 * that suit the theme, and it hides again with the keyboard. Android 16 doesn't paint the strip
 * (the tablet, same keyboard), so there the bars stay hidden as before.
 */
final class ImeStatusBar {
    interface Listener {
        /** The status bar was shown for the keyboard ({@code topPx} high) or hidden again (0). */
        void onChanged(boolean shown, int topPx);
    }

    /** Whether this Android lets the keyboard's window paint over a hidden status bar. */
    static boolean needed() {
        return Build.VERSION.SDK_INT < 36;
    }

    /**
     * The window's background in the theme's surface colour (nothing white behind the app's
     * views), and system-bar icons that read on it: dark icons on a light theme.
     */
    static void applyTheme(Window window, int surface, boolean light) {
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(surface | 0xFF000000));
        applyIcons(window, light);
    }

    /** System-bar icons that read on the theme's surface: dark icons on a light theme. */
    static void applyIcons(Window window, boolean light) {
        if (window == null) return;
        WindowInsetsController c = window.getInsetsController();
        if (c == null) return;
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        c.setSystemBarsAppearance(light ? mask : 0, mask);
    }

    private final Window window;
    private final Listener listener;
    private boolean shown;
    private boolean animating;

    private ImeStatusBar(Window window, Listener listener) {
        this.window = window;
        this.listener = listener;
    }

    /**
     * Shows the status bar while the keyboard is up in {@code window} and hides it again after
     * (only where {@link #needed}). Returns null where nothing is done.
     */
    static ImeStatusBar follow(Window window, Listener listener) {
        if (!needed() || window == null) return null;
        ImeStatusBar bar = new ImeStatusBar(window, listener);
        View decor = window.getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (!bar.animating) bar.update(insets);
            return v.onApplyWindowInsets(insets);
        });
        decor.setWindowInsetsAnimationCallback(
                new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    @Override
                    public void onPrepare(WindowInsetsAnimation animation) {
                        if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0) bar.animating = true;
                    }

                    @Override
                    public WindowInsetsAnimation.Bounds onStart(WindowInsetsAnimation animation,
                            WindowInsetsAnimation.Bounds bounds) {
                        // The hierarchy has the end state now: show or hide the bar together
                        // with the keyboard instead of after it has settled.
                        if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0) {
                            bar.update(decor.getRootWindowInsets());
                        }
                        return bounds;
                    }

                    @Override
                    public WindowInsets onProgress(WindowInsets insets, List<WindowInsetsAnimation> running) {
                        return insets;
                    }

                    @Override
                    public void onEnd(WindowInsetsAnimation animation) {
                        if ((animation.getTypeMask() & WindowInsets.Type.ime()) == 0) return;
                        bar.animating = false;
                        bar.update(decor.getRootWindowInsets());
                    }
                });
        return bar;
    }

    /** True while the status bar is out for the keyboard: hiding the bars must leave it alone. */
    boolean isShown() {
        return shown;
    }

    private void update(WindowInsets insets) {
        if (insets == null) return;
        boolean ime = insets.isVisible(WindowInsets.Type.ime());
        if (ime == shown) return;
        shown = ime;
        WindowInsetsController c = window.getInsetsController();
        if (c != null) {
            if (ime) c.show(WindowInsets.Type.statusBars());
            else c.hide(WindowInsets.Type.statusBars());
        }
        int top = ime ? insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top : 0;
        if (listener != null) listener.onChanged(ime, top);
    }
}
