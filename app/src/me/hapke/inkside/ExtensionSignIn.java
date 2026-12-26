package me.hapke.inkside;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.security.SecureRandom;

/**
 * An extension's sign-in page (its manifest's {@code signin}): a full-screen browser on the
 * address the extension names, where the user logs in to the extension's service as on any
 * website. When the service sends the browser to the extension's callback address (say,
 * {@code moodlemobile://token=…}), that address is caught here and handed on with the
 * random {@code state} that was put into the first address, for the extension to check
 * and read; nothing here knows what is in it.
 *
 * <p>Cookies stay in the app's WebView cookie store like in a browser, so signing in again
 * later may need no typing. Pages only load over https; any other address than the
 * callback is not followed.
 */
final class ExtensionSignIn {
    interface Done {
        /** The callback address the service sent the browser to, and the state that was sent out. */
        void caught(String url, String state);
    }

    private ExtensionSignIn() {}

    static void show(MainActivity act, String title, String startUrl, String callback, Autofill login, Done done) {
        show(act, title, startUrl, callback, login, done, null);
    }

    /**
     * {@code closed} (may be null) runs when the page goes away, with whether the callback was
     * reached (false: the user closed it, or the app went away).
     */
    static void show(MainActivity act, String title, String startUrl, String callback, Autofill login, Done done,
                     java.util.function.Consumer<Boolean> closed) {
        show(act, title, startUrl, callback, login, done, closed, false);
    }

    /**
     * {@code asBrowser}: the page is told it is in a plain mobile browser (the WebView mark
     * {@code ; wv} left out of the user agent), for services whose "Sign in with Google" turns
     * embedded browsers away (the Claude login).
     */
    @SuppressLint("SetJavaScriptEnabled")
    static void show(MainActivity act, String title, String startUrl, String callback, Autofill login, Done done,
                     java.util.function.Consumer<Boolean> closed, boolean asBrowser) {
        String state = randomState();
        String url = startUrl.replace("{state}", state);
        Dialog d = new Dialog(act, R.style.AppTheme);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(M3Dialog.surface);

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = act.dp(MainActivity.SPACE_LG);
        bar.setPadding(pad, act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        TextView name = new TextView(act);
        name.setText(title);
        name.setTextColor(M3Dialog.onSurface);
        name.setTextSize(18);
        bar.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView where = new TextView(act);
        where.setTextColor(M3Dialog.onSurfaceVariant);
        where.setTextSize(12);
        where.setSingleLine(true);
        where.setPadding(pad, 0, pad, 0);
        bar.addView(where);
        TextView retry = new TextView(act);
        retry.setText("Try again");
        retry.setTextColor(M3Dialog.primary);
        retry.setTextSize(16);
        retry.setPadding(pad, pad / 2, pad / 2, pad / 2);
        bar.addView(retry);
        TextView cancel = new TextView(act);
        cancel.setText("Cancel");
        cancel.setTextColor(M3Dialog.primary);
        cancel.setTextSize(16);
        cancel.setPadding(pad, pad / 2, pad, pad / 2);
        cancel.setOnClickListener(v -> d.dismiss());
        bar.addView(cancel);
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ProgressBar loading = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        loading.setIndeterminate(true);
        col.addView(loading, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, act.dp(4)));

        WebView web = new WebView(act);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setSupportMultipleWindows(false);
        if (asBrowser) {
            String ua = ws.getUserAgentString();
            if (ua != null) ws.setUserAgentString(ua.replace("; wv)", ")").replaceAll(" Version/[0-9.]+", ""));
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(true);
        final boolean[] finished = {false};
        // A login that ends on some other page of the service: its start again, which then
        // finds the user logged in.
        retry.setOnClickListener(v -> web.loadUrl(url));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String to = request.getUrl().toString();
                if (to.startsWith(callback)) {
                    android.util.Log.i(TAG, "sign-in: callback reached");
                    if (!finished[0]) {
                        finished[0] = true;
                        d.dismiss();
                        done.caught(to, state);
                    }
                    return true;
                }
                // Only web pages: no intent:, market:, other apps' links.
                return !"https".equals(request.getUrl().getScheme());
            }

            @Override
            public void onPageStarted(WebView view, String page, android.graphics.Bitmap favicon) {
                // A redirect that did not pass shouldOverrideUrlLoading (some do not).
                if (page != null && page.startsWith(callback)) {
                    view.stopLoading();
                    if (!finished[0]) {
                        android.util.Log.i(TAG, "sign-in: callback reached (page)");
                        finished[0] = true;
                        d.dismiss();
                        done.caught(page, state);
                    }
                    return;
                }
                android.util.Log.i(TAG, "sign-in page: " + where(page));
                loading.setVisibility(android.view.View.VISIBLE);
                Uri u = Uri.parse(page);
                where.setText(u.getHost() == null ? "" : u.getHost());
            }

            @Override
            public void onPageFinished(WebView view, String page) {
                loading.setVisibility(android.view.View.INVISIBLE);
                if (login != null && !finished[0] && login.wants(page)) {
                    login.fill(view, page, (why, declined) -> {
                        if (why != null && !declined && !act.isDead()) act.snackbar("Saved login: " + why, true);
                    });
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                d.dismiss();
                return WebRendererGone.handle(view, detail);
            }
        });
        col.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        d.setContentView(col);
        ThemeGuard.watch(col);
        d.setOnDismissListener(x -> {
            if (login != null) login.wipe();
            if (closed != null) closed.accept(finished[0]);
            try {
                web.stopLoading();
                web.destroy();
            } catch (Throwable ignored) {
            }
        });
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(M3Dialog.surface));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        }
        web.loadUrl(url);
    }

    /** How long a sign-in in the background may take, and how long it may sit on one page. */
    private static final long SILENT_MAX_MS = 20_000L, SILENT_IDLE_MS = 5_000L;

    /**
     * The same sign-in without a window, for when it ran out: it only gets through when the
     * service (or its login page) still knows the user from the cookies of an earlier
     * sign-in. A page that stays put (a login form, an error) means it needs the user:
     * {@code failed} gets why.
     */
    @SuppressLint("SetJavaScriptEnabled")
    static void silent(android.content.Context act, String startUrl, String callback, Autofill login, Done done,
                       java.util.function.Consumer<String> failed) {
        String state = randomState();
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        WebView web = new WebView(act);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setSupportMultipleWindows(false);
        final boolean[] over = {false};
        final Runnable[] idle = {null};
        final Runnable[] tooLong = {null};
        java.util.function.Consumer<Runnable> end = then -> {
            if (over[0]) return;
            over[0] = true;
            h.removeCallbacksAndMessages(null);
            if (login != null) login.wipe();
            // Not from inside the WebView's own callback.
            h.post(() -> {
                try {
                    web.stopLoading();
                    web.destroy();
                } catch (Throwable ignored) {
                }
            });
            then.run();
        };
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String to = request.getUrl().toString();
                if (to.startsWith(callback)) {
                    android.util.Log.i(TAG, "renewing sign-in: callback reached");
                    end.accept(() -> done.caught(to, state));
                    return true;
                }
                if (!"https".equals(request.getUrl().getScheme())) {
                    end.accept(() -> failed.accept("the sign-in went somewhere unexpected"));
                    return true;
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String page, android.graphics.Bitmap favicon) {
                android.util.Log.i(TAG, "renewing sign-in, page: " + where(page));
                if (idle[0] != null) h.removeCallbacks(idle[0]);
            }

            @Override
            public void onPageFinished(WebView view, String page) {
                if (over[0]) return;
                if (idle[0] != null) h.removeCallbacks(idle[0]);
                if (login != null && login.wants(page)) {
                    // The login page: the saved login, after the fingerprint. No clock while
                    // the user is asked; a fresh one once the page is sent on.
                    h.removeCallbacks(tooLong[0]);
                    android.util.Log.i(TAG, "renewing sign-in: filling in the saved login");
                    login.fill(view, page, (why, declined) -> {
                        if (over[0]) return;
                        if (why != null) end.accept(() -> failed.accept(why));
                        else h.postDelayed(tooLong[0], SILENT_MAX_MS);
                    });
                    return;
                }
                idle[0] = () -> {
                    android.util.Log.i(TAG, "renewing sign-in stopped at " + where(page));
                    end.accept(() -> failed.accept("the login page wants you to log in"));
                };
                h.postDelayed(idle[0], SILENT_IDLE_MS);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                if (request.isForMainFrame()) {
                    end.accept(() -> failed.accept("the sign-in page could not be reached (" + error.getDescription() + ")"));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                end.accept(() -> failed.accept("the browser stopped"));
                return WebRendererGone.handle(view, detail);
            }
        });
        tooLong[0] = () -> end.accept(() -> failed.accept("it took too long"));
        h.postDelayed(tooLong[0], SILENT_MAX_MS);
        web.loadUrl(startUrl.replace("{state}", state));
    }

    /**
     * Fills a login saved for the extension ({@link SecureLogin}) into the pages its manifest
     * names, in this one sign-in: on such a page it asks for the fingerprint (once per
     * sign-in), fills in the fields (a two-factor field gets the current code) and presses
     * the page's button. A page that comes back after that (wrong password, code not taken)
     * is filled once more with a fresh code, then left to the user.
     */
    static final class Autofill {
        private static final int MAX_TRIES = 2;
        private final MainActivity act;
        private final String id, name;
        private final SecureLogin.Spec spec;
        private JSONObject values;
        private boolean busy, declined;
        /** Fills per page of the manifest, in this sign-in. */
        private final java.util.Map<String, Integer> tries = new java.util.HashMap<>();
        private long lastCounter = -1;
        private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());

        /** Null when the extension has no login in its manifest or none is saved on this device. */
        static Autofill of(MainActivity act, String id, String name, SecureLogin.Spec spec) {
            if (spec == null || !SecureLogin.saved(act, id)) return null;
            return new Autofill(act, id, name, spec);
        }

        private Autofill(MainActivity act, String id, String name, SecureLogin.Spec spec) {
            this.act = act;
            this.id = id;
            this.name = name;
            this.spec = spec;
        }

        interface Outcome {
            /** {@code why} null: the page was sent on; else why it was not (and whether the user said no). */
            void done(String why, boolean declined);
        }

        /**
         * Is this page one to fill in (and not given up on)? Also while it is being filled in
         * (the fingerprint asked for): {@link #fill} then does nothing more.
         */
        boolean wants(String page) {
            return !declined && spec.pageFor(page) != null;
        }

        /**
         * Fills the page in (asking for the fingerprint first if not yet); {@code out} gets how
         * it went. Nothing (and no answer) while the page is already being filled in.
         */
        void fill(WebView web, String page, Outcome out) {
            SecureLogin.Page p = spec.pageFor(page);
            if (p == null || busy) return;
            int n = tries.containsKey(p.url) ? tries.get(p.url) : 0;
            if (n >= MAX_TRIES) {
                out.done(p.fill.isEmpty() ? "the login page did not go on"
                        : "the saved login was not accepted (wrong password, or the 2FA code?)", false);
                return;
            }
            busy = true;
            if (values != null || p.fill.isEmpty()) {
                fillNow(web, p, out);
                return;
            }
            String host = android.net.Uri.parse(p.url).getHost();
            SecureLogin.unlock(act, id, name + ": sign in",
                    "Fills your saved login in at " + host, (v, why, cancelled) -> {
                        if (v == null) {
                            busy = false;
                            if (cancelled) declined = true;
                            out.done(why, cancelled);
                            return;
                        }
                        values = v;
                        fillNow(web, p, out);
                    });
        }

        private void fillNow(WebView web, SecureLogin.Page p, Outcome out) {
            JSONObject v = values != null ? values : new JSONObject();
            int wait = p.fill.isEmpty() ? 0 : SecureLogin.waitForCode(spec, v, System.currentTimeMillis(), lastCounter);
            if (wait > 0) {
                android.util.Log.i(TAG, "sign-in: waiting " + wait + " s for a fresh 2FA code");
                h.postDelayed(() -> fillNow(web, p, out), wait * 1000L);
                return;
            }
            long now = System.currentTimeMillis();
            String js;
            try {
                js = SecureLogin.fillScript(spec, p, v, now);
            } catch (Exception e) {
                busy = false;
                declined = true;
                out.done(e.getMessage(), false);
                return;
            }
            tries.put(p.url, (tries.containsKey(p.url) ? tries.get(p.url) : 0) + 1);
            if (!p.fill.isEmpty()) lastCounter = SecureLogin.counter(spec, v, now);
            try {
                web.evaluateJavascript(js, r -> {
                    busy = false;
                    String res = r == null ? "" : r.replace("\"", "");
                    android.util.Log.i(TAG, "sign-in: saved login " + res);
                    if (res.equals("submitted") || res.equals("filled")) out.done(null, false);
                    else out.done("the login page has changed (" + res + ")", false);
                });
            } catch (Throwable t) {
                busy = false;
                out.done("the page went away", false);
            }
        }

        /** The sign-in is over: the values leave memory. */
        void wipe() {
            h.removeCallbacksAndMessages(null);
            values = null;
        }
    }

    private static final String TAG = "InksideExt";

    /** Host and path of a page, for the log: never its query, which may carry a token. */
    private static String where(String page) {
        Uri u = Uri.parse(page == null ? "" : page);
        return (u.getScheme() == null ? "" : u.getScheme() + "://") + (u.getHost() == null ? "" : u.getHost())
                + (u.getPath() == null ? "" : u.getPath());
    }

    private static String randomState() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }
}
