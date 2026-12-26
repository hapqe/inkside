package me.hapke.inkside;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A full-screen text entry an extension puts over everything on the device (permission
 * {@code takeover}, {@code inkside.takeover.show}): it cannot be swiped away, closed with back
 * or home, and it comes back after a restart of the device or the app, until something of at
 * least {@code min} characters is written and confirmed. Then the text is copied to the
 * clipboard, shown with a Copy button, and left in a notification that copies it again.
 *
 * <p>Calls always come first: while the phone rings or a call (also an internet call) is on, it
 * steps aside, and its Emergency call / Phone buttons open the dialer and step aside for a
 * minute, longer once a call is made. It does not show over the lock screen (the lock screen's
 * own emergency call stays as it is).
 *
 * <p>A window over other apps ({@code TYPE_APPLICATION_OVERLAY}, "Display over other apps"),
 * kept alive by a foreground service; the entries are in {@code takeovers.json}.
 */
final class Takeover {
    private static final String TAG = "InksideTakeover";
    private static final String CHANNEL_ON = "takeover_on";
    private static final String CHANNEL_TEXT = "takeover_text";
    static final String ACTION_COPY = "me.hapke.inkside.TAKEOVER_COPY";
    static final String ACTION_WATCH = "me.hapke.inkside.TAKEOVER_WATCH";
    /**
     * While one is open, an exact alarm every so often brings it back should the process have
     * gone (and, inside the alarm's grace, starts the service Android refused earlier).
     */
    private static final long WATCH_MS = 10 * 60_000L;
    private static final int NOTIF_ON = 58_999;
    /** Emergency call / Phone: how long it stays aside when no call has started. */
    private static final long DIAL_ASIDE_MS = 60_000L;
    private static final int KEEP_DONE = 30;

    private Takeover() {}

    // ---------------------------------------------------------------- entries

    /**
     * {title, text?, hint?, button?, min?, after?, labels?{emergency, phone, copy, close}} → the
     * entry {id, title, state}. Shown at once, or after the one on screen.
     */
    static JSONObject show(Context ctx, ExtensionStore.Ext ext, JSONObject p) throws Exception {
        Context app = ctx.getApplicationContext();
        if (!Settings.canDrawOverlays(app)) {
            throw new Exception("Inkside may not display over other apps: allow it in the system settings "
                    + "(Apps → Inkside → Display over other apps)");
        }
        String title = p.optString("title", "").trim();
        if (title.isEmpty()) throw new Exception("the takeover needs a title");
        JSONObject o = new JSONObject();
        synchronized (Takeover.class) {
            JSONArray all = load(app);
            long id = System.currentTimeMillis();
            while (find(all, id) != null) id++;
            o.put("id", id);
            o.put("ext", ext.id);
            o.put("extName", ext.name);
            o.put("title", title);
            o.put("text", p.optString("text", ""));
            o.put("hint", p.optString("hint", ""));
            o.put("button", p.optString("button", ""));
            o.put("after", p.optString("after", ""));
            o.put("min", Math.max(1, Math.min(500, p.optInt("min", 1))));
            if (p.optJSONObject("labels") != null) o.put("labels", p.optJSONObject("labels"));
            o.put("state", "waiting");
            o.put("created", id);
            all.put(o);
            save(app, all);
        }
        new Handler(Looper.getMainLooper()).post(() -> Overlay.ensure(app));
        return o;
    }

    /** This extension's entries, newest first (no answer texts of other extensions). */
    static synchronized JSONArray list(Context ctx, String ext) {
        JSONArray all = load(ctx);
        JSONArray mine = new JSONArray();
        for (int i = all.length() - 1; i >= 0; i--) {
            JSONObject o = all.optJSONObject(i);
            if (o == null || !ext.equals(o.optString("ext"))) continue;
            try {
                JSONObject c = new JSONObject(o.toString());
                c.remove("draft");
                mine.put(c);
            } catch (Exception ignored) {
            }
        }
        return mine;
    }

    /** After a restart of the device or an update of the app: one still open comes back. */
    static void restore(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (next(app) == null) return;
        new Handler(Looper.getMainLooper()).post(() -> Overlay.ensure(app));
    }

    /** The extension was removed: what it has not shown yet goes with it; one on screen stays. */
    static synchronized void removeWaiting(Context ctx, String ext) {
        JSONArray all = load(ctx);
        JSONArray keep = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if (ext.equals(o.optString("ext")) && "waiting".equals(o.optString("state"))) continue;
            keep.put(o);
        }
        try {
            save(ctx, keep);
        } catch (Exception ignored) {
        }
    }

    /** The open entry to show: the one on screen, else the oldest waiting. */
    private static synchronized JSONObject next(Context ctx) {
        JSONArray all = load(ctx);
        JSONObject waiting = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if ("shown".equals(o.optString("state"))) return o;
            if (waiting == null && "waiting".equals(o.optString("state"))) waiting = o;
        }
        return waiting;
    }

    private static synchronized void update(Context ctx, long id, String key, Object value) {
        JSONArray all = load(ctx);
        JSONObject o = find(all, id);
        if (o == null) return;
        try {
            o.put(key, value);
            save(ctx, all);
        } catch (Exception ignored) {
        }
    }

    /** Written and confirmed: done, with the answer; only the last few done ones are kept. */
    private static synchronized JSONObject finish(Context ctx, long id, String answer) {
        JSONArray all = load(ctx);
        JSONObject o = find(all, id);
        if (o == null) return null;
        try {
            o.put("state", "done");
            o.put("answer", answer);
            o.put("done", System.currentTimeMillis());
            o.remove("draft");
            int done = 0;
            for (int i = 0; i < all.length(); i++) {
                JSONObject e = all.optJSONObject(i);
                if (e != null && "done".equals(e.optString("state"))) done++;
            }
            JSONArray keep = new JSONArray();
            for (int i = 0; i < all.length(); i++) {
                JSONObject e = all.optJSONObject(i);
                if (e == null) continue;
                if ("done".equals(e.optString("state")) && done > KEEP_DONE) {
                    done--;
                    continue;
                }
                keep.put(e);
            }
            save(ctx, keep);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject find(JSONArray all, long id) {
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && o.optLong("id") == id) return o;
        }
        return null;
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "takeovers.json");
    }

    private static JSONArray load(Context ctx) {
        try {
            return new JSONArray(ExtensionStore.read(file(ctx)));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void save(Context ctx, JSONArray all) throws Exception {
        File f = file(ctx);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(all.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new Exception("could not save the takeovers");
    }

    // ---------------------------------------------------------------- clipboard, notifications

    static void copy(Context ctx, String label, String text) {
        ClipboardManager cm = ctx.getSystemService(ClipboardManager.class);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
    }

    private static void channels(Context ctx, NotificationManager nm) {
        NotificationChannel on = new NotificationChannel(CHANNEL_ON, "Full-screen prompts", NotificationManager.IMPORTANCE_LOW);
        on.setDescription("Shown while an extension's full-screen prompt is open");
        on.setSound(null, null);
        nm.createNotificationChannel(on);
        NotificationChannel text = new NotificationChannel(CHANNEL_TEXT, "Written texts", NotificationManager.IMPORTANCE_DEFAULT);
        text.setDescription("A text written in a full-screen prompt, to copy again");
        text.setSound(null, null);
        nm.createNotificationChannel(text);
    }

    /** The written text stays in a notification whose button copies it again. */
    private static void notifyText(Context ctx, JSONObject o) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channels(ctx, nm);
        long id = o.optLong("id");
        String answer = o.optString("answer");
        PendingIntent copyPi = PendingIntent.getBroadcast(ctx, (int) (id % 100_000),
                new Intent(ctx, Receiver.class).setAction(ACTION_COPY).putExtra("id", id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String copyLabel = label(o, "copy", "Copy");
        Notification n = new Notification.Builder(ctx, CHANNEL_TEXT)
                .setSmallIcon(R.drawable.ic_extension)
                .setContentTitle(o.optString("title"))
                .setContentText(answer)
                .setStyle(new Notification.BigTextStyle().bigText(answer))
                .addAction(new Notification.Action.Builder(null, copyLabel, copyPi).build())
                .setContentIntent(copyPi)
                .setAutoCancel(false)
                .build();
        try {
            nm.notify((int) (id % 100_000) + 200_000, n);
        } catch (Exception ignored) {
        }
    }

    private static String label(JSONObject o, String key, String fallback) {
        JSONObject l = o.optJSONObject("labels");
        String s = l == null ? "" : l.optString(key, "").trim();
        return s.isEmpty() ? fallback : s;
    }

    // ---------------------------------------------------------------- the window

    /** The one window on screen; main thread only. */
    static final class Overlay {
        private static Overlay current;

        private final Context ctx;
        private final WindowManager wm;
        private final AudioManager audio;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ThemeConfig.AppTheme theme;
        private final JSONObject entry;
        private final FrameLayout root;
        private EditText field;
        private boolean attached;
        private boolean closed;
        /** Emergency call / Phone was pressed: aside until then, or while a call is on. */
        private long asideUntil;
        private boolean callSeen;
        private int ticks;

        static void ensure(Context app) {
            if (current != null) {
                if (!TakeoverService.running) TakeoverService.start(app, current.entry.optString("title"));
                watchdog(app, true);
                return;
            }
            JSONObject o = next(app);
            if (o == null) {
                watchdog(app, false);
                TakeoverService.stop(app);
                return;
            }
            watchdog(app, true);
            if (!Settings.canDrawOverlays(app)) {
                android.util.Log.w(TAG, "may not display over other apps");
                return;
            }
            if ("waiting".equals(o.optString("state"))) update(app, o.optLong("id"), "state", "shown");
            current = new Overlay(app, o);
            current.watchCalls();
            // The visible window first: with it Android lets the service start from the background.
            TakeoverService.start(app, o.optString("title"));
        }

        private Overlay(Context ctx, JSONObject entry) {
            this.ctx = ctx;
            this.entry = entry;
            this.wm = ctx.getSystemService(WindowManager.class);
            this.audio = ctx.getSystemService(AudioManager.class);
            this.theme = ThemeConfig.loadSaved(ctx);
            SketchStyle.setTheme(theme);
            root = new FrameLayout(ctx) {
                @Override
                public boolean dispatchKeyEvent(KeyEvent event) {
                    // Back does not close it (the keyboard still closes first, in the field).
                    if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) return true;
                    return super.dispatchKeyEvent(event);
                }
            };
            ThemeGuard.bind(root, t -> root.setBackground(new ColorDrawable(t.surface | 0xFF000000)));
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return WindowInsets.CONSUMED;
            });
            showWrite();
            ThemeGuard.watch(root);
        }

        private WindowManager.LayoutParams params() {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.OPAQUE);
            lp.setFitInsetsTypes(0);
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.setTitle("Inkside takeover");
            return lp;
        }

        private void attach() {
            if (attached || closed) return;
            try {
                wm.addView(root, params());
                attached = true;
                if (field != null) {
                    field.requestFocus();
                    field.postDelayed(() -> {
                        InputMethodManager imm = ctx.getSystemService(InputMethodManager.class);
                        if (imm != null && field != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                    }, 250);
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "could not show the window", e);
            }
        }

        private void detach() {
            if (!attached) return;
            try {
                wm.removeViewImmediate(root);
            } catch (Exception ignored) {
            }
            attached = false;
        }

        /** Calls first: every second, aside while it rings or a call is on, back when it is over. */
        private void watchCalls() {
            if (closed) return;
            int mode = audio == null ? AudioManager.MODE_NORMAL : audio.getMode();
            boolean call = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL
                    || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING
                    || mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT;
            long now = System.currentTimeMillis();
            if (call) callSeen = true;
            // After a call made from the dialer, a short pause before it comes back.
            if (!call && callSeen) {
                callSeen = false;
                asideUntil = Math.max(asideUntil, now + 5_000L);
            }
            boolean aside = call || now < asideUntil;
            if (aside) detach();
            else attach();
            // Android lets the service start once the window is really on screen: try again then.
            if (attached && !TakeoverService.running && ++ticks % 5 == 0) {
                TakeoverService.start(ctx, entry.optString("title"));
            }
            main.postDelayed(this::watchCalls, 1_000L);
        }

        private void dial(boolean emergency) {
            asideUntil = System.currentTimeMillis() + DIAL_ASIDE_MS;
            detach();
            try {
                Intent i = emergency ? new Intent(Intent.ACTION_DIAL, Uri.parse("tel:112")) : new Intent(Intent.ACTION_DIAL);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Exception e) {
                android.util.Log.w(TAG, "no dialer", e);
                asideUntil = 0;
            }
        }

        // ------------------------------------------------------------ content

        private void showWrite() {
            root.removeAllViews();
            LinearLayout col = column();
            col.addView(label(entry.optString("extName"), 13, true, theme.primary));
            TextView title = label(entry.optString("title"), 28, true, theme.onSurface);
            LinearLayout.LayoutParams tlp = matchWrap();
            tlp.topMargin = dp(MainActivity.SPACE_LG);
            col.addView(title, tlp);
            String text = entry.optString("text");
            if (!text.isEmpty()) {
                TextView t = label(text, 16, false, theme.onSurfaceVariant);
                LinearLayout.LayoutParams lp = matchWrap();
                lp.topMargin = dp(MainActivity.SPACE_LG);
                col.addView(t, lp);
            }

            field = new EditText(ctx);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
            field.setGravity(Gravity.TOP | Gravity.START);
            field.setHint(entry.optString("hint", ""));
            field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            field.setMinLines(6);
            ThemeGuard.bind(field, t -> {
                field.setTextColor(t.onSurface);
                field.setHintTextColor(t.onSurfaceVariant);
                field.setBackground(fieldBox(t));
            });
            field.setPadding(dp(MainActivity.SPACE_XL), dp(MainActivity.SPACE_LG + MainActivity.SPACE_XS),
                    dp(MainActivity.SPACE_XL), dp(MainActivity.SPACE_LG + MainActivity.SPACE_XS));
            String draft = entry.optString("draft", "");
            if (!draft.isEmpty()) {
                field.setText(draft);
                field.setSelection(field.length());
            }
            LinearLayout.LayoutParams flp = matchWrap();
            flp.topMargin = dp(MainActivity.SPACE_XL);
            col.addView(field, flp);

            int min = entry.optInt("min", 1);
            TextView count = label("", 12, false, theme.onSurfaceVariant);
            LinearLayout.LayoutParams clp = matchWrap();
            clp.topMargin = dp(MainActivity.SPACE_SM);
            col.addView(count, clp);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(button(Takeover.label(entry, "emergency", "Emergency call"), false, v -> dial(true)));
            row.addView(button(Takeover.label(entry, "phone", "Phone"), false, v -> dial(false)));
            View gap = new View(ctx);
            row.addView(gap, new LinearLayout.LayoutParams(0, 1, 1f));
            String doneLabel = entry.optString("button", "").trim();
            TextView done = button(doneLabel.isEmpty() ? "Done" : doneLabel, true, v -> confirm());
            row.addView(done);
            LinearLayout.LayoutParams rlp = matchWrap();
            rlp.topMargin = dp(MainActivity.SPACE_XL);
            col.addView(row, rlp);

            Runnable refresh = () -> {
                if (field == null) return;
                int n = field.getText().toString().trim().length();
                boolean ok = n >= min;
                done.setEnabled(ok);
                done.setAlpha(ok ? 1f : 0.4f);
                count.setText(ok ? "" : (min > 1 ? n + " / " + min : ""));
            };
            refresh.run();
            long id = entry.optLong("id");
            Runnable saveDraft = () -> {
                // Up to 0.8 s after the last letter: answered and closed by then, there is no draft
                // to keep (and no field to read it from; that crashed the app).
                if (field != null) update(ctx, id, "draft", field.getText().toString());
            };
            field.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

                @Override
                public void onTextChanged(CharSequence s, int a, int b, int c) {}

                @Override
                public void afterTextChanged(Editable s) {
                    refresh.run();
                    main.removeCallbacks(saveDraft);
                    main.postDelayed(saveDraft, 800);
                }
            });
            root.addView(scroll(col));
        }

        private void confirm() {
            String answer = field == null ? "" : field.getText().toString().trim();
            if (answer.length() < entry.optInt("min", 1)) return;
            JSONObject o = finish(ctx, entry.optLong("id"), answer);
            copy(ctx, entry.optString("title"), answer);
            if (o != null) notifyText(ctx, o);
            InputMethodManager imm = ctx.getSystemService(InputMethodManager.class);
            if (imm != null && field != null) imm.hideSoftInputFromWindow(field.getWindowToken(), 0);
            field = null;
            showCopied(answer);
        }

        private void showCopied(String answer) {
            root.removeAllViews();
            LinearLayout col = column();
            col.addView(label(entry.optString("extName"), 13, true, theme.primary));
            TextView title = label(entry.optString("title"), 28, true, theme.onSurface);
            LinearLayout.LayoutParams tlp = matchWrap();
            tlp.topMargin = dp(MainActivity.SPACE_LG);
            col.addView(title, tlp);
            String after = entry.optString("after", "").trim();
            TextView info = label(after.isEmpty() ? "Copied. Paste it where it goes." : after, 16, false, theme.onSurfaceVariant);
            LinearLayout.LayoutParams ilp = matchWrap();
            ilp.topMargin = dp(MainActivity.SPACE_LG);
            col.addView(info, ilp);
            TextView text = label(answer, 17, false, theme.onSurface);
            text.setTextIsSelectable(true);
            ThemeGuard.bind(text, t -> text.setBackground(fieldBox(t)));
            text.setPadding(dp(MainActivity.SPACE_XL), dp(MainActivity.SPACE_LG + MainActivity.SPACE_XS),
                    dp(MainActivity.SPACE_XL), dp(MainActivity.SPACE_LG + MainActivity.SPACE_XS));
            LinearLayout.LayoutParams xlp = matchWrap();
            xlp.topMargin = dp(MainActivity.SPACE_XL);
            col.addView(text, xlp);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            row.addView(button(Takeover.label(entry, "copy", "Copy"), false, v -> copy(ctx, entry.optString("title"), answer)));
            row.addView(button(Takeover.label(entry, "close", "Close"), true, v -> close()));
            LinearLayout.LayoutParams rlp = matchWrap();
            rlp.topMargin = dp(MainActivity.SPACE_XL);
            col.addView(row, rlp);
            root.addView(scroll(col));
        }

        private void close() {
            closed = true;
            main.removeCallbacksAndMessages(null);
            detach();
            current = null;
            ensure(ctx); // the next waiting one, or the service stops
        }

        // ------------------------------------------------------------ parts (QuickNoteActivity's look)

        private ScrollView scroll(LinearLayout col) {
            ScrollView sv = new ScrollView(ctx);
            sv.setFillViewport(true);
            FrameLayout frame = new FrameLayout(ctx);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Math.min(ctx.getResources().getDisplayMetrics().widthPixels, dp(600)),
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            frame.addView(col, lp);
            sv.addView(frame, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            sv.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return sv;
        }

        private LinearLayout column() {
            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            int side = dp(MainActivity.SPACE_XL * 2);
            col.setPadding(side, dp(MainActivity.SPACE_XL * 2), side, dp(MainActivity.SPACE_XL * 2));
            return col;
        }

        private TextView label(String s, int sp, boolean medium, int color) {
            TextView t = new TextView(ctx);
            t.setText(s);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            t.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            t.setTextColor(color);
            return t;
        }

        private GradientDrawable fieldBox(ThemeConfig.AppTheme t) {
            GradientDrawable box = new GradientDrawable();
            box.setCornerRadius(dp(12));
            box.setColor(t.surfaceContainerHighest | 0xFF000000);
            box.setStroke(Math.max(1, dp(1)), (t.outlineVariant & 0x00FFFFFF) | 0x66000000);
            SketchStyle.border(box, ctx.getResources().getDisplayMetrics().density);
            return box;
        }

        /** M3Dialog's buttons: 40 dp pills, medium 14 sp; filled = primary container. */
        private TextView button(String text, boolean filled, View.OnClickListener onClick) {
            TextView b = new TextView(ctx);
            b.setText(text);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.setGravity(Gravity.CENTER);
            int side = dp(filled ? 24 : 16);
            b.setPadding(side, 0, side, 0);
            b.setMinHeight(dp(40));
            ThemeGuard.bind(b, t -> {
                b.setTextColor(filled ? t.onPrimaryContainer : t.primary);
                GradientDrawable content = new GradientDrawable();
                content.setCornerRadius(dp(999));
                content.setColor(filled ? t.primaryContainer : 0);
                GradientDrawable mask = new GradientDrawable();
                mask.setCornerRadius(dp(999));
                mask.setColor(0xFFFFFFFF);
                b.setBackground(new RippleDrawable(ColorStateList.valueOf(
                        (t.onSurface & 0x00FFFFFF) | 0x29000000), content, mask));
                if (filled) SketchStyle.outline(b, 2);
            });
            b.setOnClickListener(onClick);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
            lp.rightMargin = dp(MainActivity.SPACE_SM);
            b.setLayoutParams(lp);
            return b;
        }

        private static LinearLayout.LayoutParams matchWrap() {
            return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        }

        private int dp(int v) {
            return Math.round(v * ctx.getResources().getDisplayMetrics().density);
        }
    }

    // ---------------------------------------------------------------- service, receiver

    /** Keeps the process (and with it the window) alive while a prompt is open. */
    public static final class TakeoverService extends Service {
        static volatile boolean running;
        private static boolean warned;

        static void start(Context ctx, String title) {
            try {
                ctx.startForegroundService(new Intent(ctx, TakeoverService.class).putExtra("title", title));
            } catch (Exception e) {
                if (!warned) android.util.Log.w(TAG, "could not start the service yet: " + e.getMessage());
                warned = true;
            }
        }

        static void stop(Context ctx) {
            try {
                ctx.stopService(new Intent(ctx, TakeoverService.class));
            } catch (Exception ignored) {
            }
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            channels(this, nm);
            String title = intent == null ? null : intent.getStringExtra("title");
            Notification n = new Notification.Builder(this, CHANNEL_ON)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle(title == null ? "Open prompt" : title)
                    .setOngoing(true)
                    .build();
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIF_ON, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIF_ON, n);
                }
                running = true;
            } catch (Exception e) {
                android.util.Log.w(TAG, "no foreground", e);
            }
            // Restarted after the process died: bring the window back.
            Overlay.ensure(getApplicationContext());
            return START_STICKY;
        }

        @Override
        public void onDestroy() {
            running = false;
            super.onDestroy();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }

    private static void watchdog(Context ctx, boolean on) {
        android.app.AlarmManager am = ctx.getSystemService(android.app.AlarmManager.class);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 58_998,
                new Intent(ctx, Receiver.class).setAction(ACTION_WATCH),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        if (am == null) return;
        am.cancel(pi);
        if (!on) return;
        long at = System.currentTimeMillis() + WATCH_MS;
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Exception ignored) {
        }
    }

    /** The notification's Copy, and bringing an open prompt back after a restart or an update. */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context app = context.getApplicationContext();
            if (ACTION_COPY.equals(intent.getAction())) {
                long id = intent.getLongExtra("id", -1);
                JSONObject o;
                synchronized (Takeover.class) {
                    o = find(load(app), id);
                }
                if (o != null) copy(app, o.optString("title"), o.optString("answer"));
                return;
            }
            restore(app);
        }
    }
}
