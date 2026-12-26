package me.hapke.inkside;

import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Extensions in the app: installing them, their settings (Settings → Extensions), running
 * their actions for the magic button and for the agent on the computer. The packages are
 * kept by {@link ExtensionStore} and run by {@link ExtensionRuntime}.
 */
final class Extensions {
    static final int REQ_PICK_EXTENSION = 1003;
    static final int REQ_EXTENSION_PERMISSIONS = 4108;
    /** How long what an extension said about itself ({@code context}) is taken as current. */
    private static final long CONTEXT_FRESH_MS = 5 * 60_000L;

    private final MainActivity act;
    final ExtensionStore store;
    private ExtensionRuntime runtime;
    /** A run waiting for the user to allow what the extension needs (calendar, notifications). */
    private Runnable afterPermissions;
    private ExtensionRuntime.Callback permissionsAsker;
    private long contextsAt;

    Extensions(MainActivity act) {
        this.act = act;
        this.store = new ExtensionStore(act);
        // Not ExtensionCalls.init(act) here: this runs in MainActivity's field initialisers,
        // before the activity has a context (getApplicationContext() threw, the app crashed on
        // start). register() and the first call do it.
        ExtensionCalls.attach(this);
    }

    /** The app's window while it is there (not closing), for what only it can do. */
    MainActivity app() {
        return act.isDead() ? null : act;
    }

    private ExtensionRuntime runtime() {
        if (runtime == null) runtime = new ExtensionRuntime(act, store);
        return runtime;
    }

    /** App start: take in packages that were dropped into the app's folder. */
    void start() {
        ExtensionCalls.init(act);
        List<String> fresh = store.installFromInbox();
        if (!fresh.isEmpty()) act.snackbar("Extension installed: " + android.text.TextUtils.join(", ", fresh), false);
        Reminders.reschedule(act.getApplicationContext());
        // Not during the start itself: each one loads a script.
        act.getWindow().getDecorView().postDelayed(() -> {
            refreshContexts();
            if (!act.isDead()) InkWaiting.place(act); // else once it is in front (whileInFront)
        }, 4000);
    }

    /** What the extensions offer, for the computer and the magic button: no settings, no code. */
    org.json.JSONArray offer() {
        return ExtensionCalls.offer(act, store);
    }

    /**
     * Whether an installed extension has an action that reads the page the magic button was
     * pressed on ({@code "page": true} in its manifest), say a list ticked by hand; the magic
     * button then sends a picture of the whole page along.
     */
    boolean wantsPage() {
        for (ExtensionStore.Ext e : store.list()) {
            for (int i = 0; e.actions != null && i < e.actions.length(); i++) {
                JSONObject a = e.actions.optJSONObject(i);
                if (a != null && a.optBoolean("page", false)) return true;
            }
        }
        return false;
    }

    private android.content.SharedPreferences contextPrefs() {
        return act.getSharedPreferences("extension_contexts", android.content.Context.MODE_PRIVATE);
    }

    /**
     * Extensions whose manifest names a {@code context} action say what there is to choose
     * from right now (say, the projects a wish can be for). It is asked for here, kept, and
     * sent along with the offer; at most every few minutes.
     */
    void refreshContexts() {
        if (act.isDead()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (contextsAt != 0 && now - contextsAt < CONTEXT_FRESH_MS) return;
        contextsAt = now;
        for (ExtensionStore.Ext e : store.list()) {
            if (e.context.isEmpty() || store.missingSetting(e) != null) continue;
            runSigned(e, e.context, new JSONObject(), (ok, message, data) -> {
                if (!ok || message == null || act.isDead()) return;
                String text = message.length() > 3000 ? message.substring(0, 3000) : message;
                if (text.equals(contextPrefs().getString(e.id, ""))) return;
                contextPrefs().edit().putString(e.id, text).apply();
                register();
            });
        }
    }

    /**
     * A message is about to go to the agent. Extensions whose manifest names a {@code chat}
     * action (say, a companion app that may have something new to hand over) get to look
     * first, one after the other, each for a few seconds at most; nothing runs in between
     * messages. What they say goes to the agent after the message as a note, and {@code then}
     * gets that text ("" when there is none). With no such extension it runs at once.
     */
    void beforeChat(java.util.function.Consumer<String> then) {
        List<ExtensionStore.Ext> hooks = new ArrayList<>();
        for (ExtensionStore.Ext e : store.list()) {
            if (!e.chat.isEmpty() && store.missingSetting(e) == null) hooks.add(e);
        }
        if (hooks.isEmpty() || act.isDead()) {
            then.accept("");
            return;
        }
        runChatHooks(hooks, 0, new StringBuilder(), then);
    }

    private void runChatHooks(List<ExtensionStore.Ext> hooks, int i, StringBuilder notes,
                              java.util.function.Consumer<String> then) {
        if (i >= hooks.size() || act.isDead()) {
            then.accept(notes.length() == 0 ? "" : "\n\n[Notes from Inkside's extensions]\n" + notes.toString().trim());
            return;
        }
        final ExtensionStore.Ext e = hooks.get(i);
        final boolean[] over = {false};
        final Runnable next = () -> {
            if (over[0]) return;
            over[0] = true;
            runChatHooks(hooks, i + 1, notes, then);
        };
        act.getWindow().getDecorView().postDelayed(next, 6000);
        runSigned(e, e.chat, new JSONObject(), (ok, message, data) -> {
            if (over[0]) return;
            if (ok && message != null && !message.trim().isEmpty()) {
                notes.append(e.name).append(": ").append(message.trim()).append('\n');
            } else if (!ok) {
                android.util.Log.w("InksideExt", e.id + " " + e.chat + " (before a chat message): " + message);
            }
            next.run();
        });
    }

    void destroy() {
        ExtensionCalls.detach(this);
        main.removeCallbacksAndMessages(null);
        if (runtime != null) runtime.destroy();
        runtime = null;
    }

    boolean any() {
        return !store.list().isEmpty();
    }

    /** Tells the computer what is installed here, so its agent can use it. */
    void register() {
        if (act.bridge == null || !act.computers.hasHost()) return;
        ExtensionCalls.register(act, act.bridge);
    }

    void run(String id, String action, JSONObject args, ExtensionRuntime.Callback cb) {
        ExtensionStore.Ext ext = store.get(id);
        if (ext != null && ext.signinAction != null && action.equals(ext.signinAction)) {
            // Asked for by the agent or the magic button: sign in again (the user is asked if need be).
            signInNow(ext, cb);
            return;
        }
        String[] ask = ext == null ? new String[0] : ExtensionPermissions.missing(act, ext);
        if (ext != null && !resumed) {
            // The screen is off, or another app in front: Android shows nobody a question now.
            String denied = ExtensionPermissions.denied(act, ext);
            if (denied != null) {
                ExtensionPermissions.notifyUser(act, ext);
                cb.done(false, denied, null);
                return;
            }
        }
        if (ext != null && ext.permissions.contains("takeover") && !android.provider.Settings.canDrawOverlays(act)) {
            // Not a runtime permission: the system's page for it, then the action fails with where it was.
            try {
                act.startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + act.getPackageName())));
            } catch (Exception ignored) {
            }
            cb.done(false, ext.name + " needs \"Display over other apps\": allow it for Inkside, then try again", null);
            return;
        }
        if (ask.length == 0) {
            runSigned(ext, id, action, args, cb, true);
            return;
        }
        // The system asks; the action runs once the user has answered.
        if (permissionsAsker != null) permissionsAsker.done(false, "Another extension is waiting for a permission", null);
        permissionsAsker = cb;
        afterPermissions = () -> {
            if (ExtensionPermissions.missing(act, ext).length == 0) runSigned(ext, id, action, args, cb, true);
            else cb.done(false, ext.name + " needs " + ExtensionPermissions.inWords(ext) + ": allow it for Inkside in the system settings", null);
        };
        try {
            act.requestPermissions(ask, REQ_EXTENSION_PERMISSIONS);
        } catch (Exception e) {
            onPermissionsResult();
        }
    }

    /** Runs the app does by itself (contexts, before a chat message): the user is never asked to sign in. */
    private void runSigned(ExtensionStore.Ext ext, String action, JSONObject args, ExtensionRuntime.Callback cb) {
        runSigned(ext, ext.id, action, args, cb, false);
    }

    /**
     * Runs an action; when it fails because the extension's sign-in ran out (some services
     * hand out sign-ins that last minutes), the sign-in is renewed in the background and the
     * action runs once more. When that needs the user and {@code askUser} (the user or the
     * agent asked for the action), the user is asked to sign in ({@link SignInRequests}: the
     * sign-in page, the saved login after the fingerprint) and the action runs on afterwards;
     * otherwise the failure says where to sign in.
     */
    private void runSigned(ExtensionStore.Ext ext, String id, String action, JSONObject args, ExtensionRuntime.Callback cb,
                           boolean askUser) {
        Runnable again = () -> runtime().run(id, action, args, (ok2, message2, data2) -> cb.done(ok2, message2, ok2 ? data2 : null));
        if (askUser && ext != null && ext.signinUrl != null && store.missingSetting(ext) != null) {
            // Never signed in (or signed out): the sign-in first, then the action.
            renewOrAsk(ext, true, why -> {
                if (why == null) again.run();
                else cb.done(false, ext.name + ": not signed in (" + why + "). Sign in in Settings → Extensions → " + ext.name, ExtensionCalls.signinData());
            });
            return;
        }
        runtime().run(id, action, args, (ok, message, data) -> {
            boolean signin = !ok && data != null && data.optBoolean("signin", false);
            if (!signin || ext == null || ext.signinUrl == null || act.isDead()) {
                cb.done(ok, message, ok ? data : null);
                return;
            }
            renewOrAsk(ext, askUser, why -> {
                if (why == null) again.run();
                else cb.done(false, ext.name + ": the sign-in ran out and could not be renewed (" + why
                        + "). Sign in again in Settings → Extensions → " + ext.name, ExtensionCalls.signinData());
            });
        });
    }

    /**
     * Renews the sign-in in the background; when that needs the user and {@code askUser}, asks
     * them ({@link SignInRequests}). {@code then} gets null once signed in, else why not.
     * Asking the user, the background try uses only the cookies: the saved login is filled in
     * on the sign-in page the user then sees, so the fingerprint is asked for once, with the
     * page it is for in view.
     */
    private void renewOrAsk(ExtensionStore.Ext ext, boolean askUser, java.util.function.Consumer<String> then) {
        refreshSignIn(ext, !askUser, why -> {
            if (why == null || !askUser || act.isDead()) then.accept(why);
            else SignInRequests.ask(act, ext, why, then);
        });
    }

    /**
     * The sign-in action, asked for by the agent ("sign in to TUWEL") or the magic button: the
     * sign-in renewed, with the user asked if need be. Its answer never holds the settings it
     * keeps (a token is like a password).
     */
    private void signInNow(ExtensionStore.Ext ext, ExtensionRuntime.Callback cb) {
        if (ext.signinUrl == null) {
            cb.done(false, ext.name + " has no sign-in", null);
            return;
        }
        renewOrAsk(ext, true, why -> {
            if (why == null) cb.done(true, "Signed in to " + ext.name + " again", null);
            else cb.done(false, ext.name + ": not signed in (" + why + "). Sign in in Settings → Extensions → " + ext.name, ExtensionCalls.signinData());
        });
    }

    // ---- Sign-ins that wait for the user (SignInRequests) ------------------------------------

    /** The app is in front (between onResume and onPause). */
    private boolean resumed;
    /** A sign-in page for a waiting request is open. */
    private boolean signInShown;

    /** MainActivity's onResume: a sign-in that waits (its notification was tapped, say) is shown now. */
    void onResume() {
        resumed = true;
        serveSignIns();
        main.removeCallbacks(ahead);
        main.postDelayed(ahead, 1500);
    }

    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable ahead = this::whileInFront;

    /** A moment after the app came to the front: what waited for its window, and what the system has yet to allow. */
    private void whileInFront() {
        if (act.isDead() || !resumed || signInShown) return;
        if (!InkWaiting.place(act)) main.postDelayed(this::placeInk, 5000);
        // The notification of a sign-in or a permission that was missing with the screen off was tapped.
        Intent from = act.getIntent();
        String signin = from == null ? null : from.getStringExtra(SignInRequests.EXTRA);
        boolean allow = from != null && from.getBooleanExtra(ExtensionPermissions.EXTRA, false);
        if (signin != null) from.removeExtra(SignInRequests.EXTRA);
        if (allow) from.removeExtra(ExtensionPermissions.EXTRA);
        ExtensionStore.Ext e = signin == null || !NeoPenMagic.get(act).waitsForSignIn(signin) ? null : store.get(signin);
        if (e != null && e.signinUrl != null) {
            renewOrAsk(e, true, why -> {});
            return;
        }
        ExtensionPermissions.askAhead(act, store, allow);
    }

    private void placeInk() {
        if (!act.isDead() && resumed && !InkWaiting.place(act)) main.postDelayed(this::placeInk, 5000);
    }

    void onPause() {
        resumed = false;
        main.removeCallbacksAndMessages(null);
    }

    /**
     * Shows the sign-in page of the next sign-in that waits for the user, when the app is in
     * front. True when one is shown (now or already).
     */
    boolean serveSignIns() {
        if (act.isDead() || !resumed) return false;
        if (signInShown) return true;
        String id = SignInRequests.takeNext();
        if (id == null) return false;
        ExtensionStore.Ext e = store.get(id);
        if (e == null || e.signinUrl == null) {
            SignInRequests.settle(act, id, store.find(id) != null && e == null
                    ? "the extension is turned off" : "the extension is not installed any more");
            return serveSignIns();
        }
        signInShown = true;
        ExtensionSignIn.show(act, e.name + ": sign in to go on", e.signinUrl, e.signinCallback,
                ExtensionSignIn.Autofill.of(act, e.id, e.name, e.login), (url, state) -> {
                    act.snackbar("Signing in…", false);
                    completeSignIn(e, url, state, true, (ok, message) -> {
                        if (!act.isDead()) {
                            if (ok) act.snackbar(message == null || message.isEmpty() ? "Signed in" : message, false);
                            else act.snackbar("Not signed in: " + message, true);
                        }
                        SignInRequests.settle(act, e.id, ok ? null : message);
                    });
                }, reached -> {
                    signInShown = false;
                    if (!reached && SignInRequests.waiting(id)) {
                        if (act.isDead()) SignInRequests.unshown(id); // the notification can bring it back
                        else SignInRequests.settle(act, id, "the sign-in was closed");
                    }
                    if (!act.isDead()) act.getWindow().getDecorView().post(this::serveSignIns);
                });
        return true;
    }

    /** Extensions renewing their sign-in right now, and who waits for it: null when it worked, else why not. */
    private final java.util.Map<String, List<java.util.function.Consumer<String>>> renewing = new java.util.HashMap<>();

    /**
     * {@code withLogin}: the saved login may be filled in (after the fingerprint) if the page
     * wants it; only while the app is in front, where the fingerprint can be asked for.
     */
    private void refreshSignIn(ExtensionStore.Ext e, boolean withLogin, java.util.function.Consumer<String> then) {
        List<java.util.function.Consumer<String>> waiting = renewing.get(e.id);
        if (waiting != null) {
            waiting.add(then);
            return;
        }
        waiting = new ArrayList<>();
        waiting.add(then);
        renewing.put(e.id, waiting);
        java.util.function.Consumer<String> finish = why -> {
            List<java.util.function.Consumer<String>> all = renewing.remove(e.id);
            if (all != null) for (java.util.function.Consumer<String> c : all) c.accept(why);
        };
        ExtensionSignIn.Autofill login = withLogin && resumed ? ExtensionSignIn.Autofill.of(act, e.id, e.name, e.login) : null;
        ExtensionSignIn.silent(act, e.signinUrl, e.signinCallback, login,
                (url, state) -> completeSignIn(e, url, state, false, (ok, message) -> finish.accept(ok ? null : message)),
                finish);
    }

    void onPermissionsResult() {
        Runnable r = afterPermissions;
        afterPermissions = null;
        permissionsAsker = null;
        if (r != null) r.run();
    }

    /** The agent on the computer asks for an action (by the push channel): see {@link ExtensionCalls}. */
    void onHostCall(JSONObject call) {
        ExtensionCalls.init(act);
        ExtensionCalls.handle(call, act.bridge);
    }

    /**
     * Runs an action the agent asked for, here in the open app (it may ask for a permission
     * and renew a sign-in). False when the app is going away: the caller runs it itself.
     */
    boolean runForHost(String id, String action, JSONObject args, ExtensionRuntime.Callback cb) {
        if (act.isDead()) return false;
        run(id, action, args, cb);
        return true;
    }

    /** A line for the user, when the app is the one in front; false when it is not. */
    boolean showIfInFront(String text) {
        if (act.isDead() || !act.hasWindowFocus()) return false;
        act.snackbar(text, true);
        return true;
    }

    // ---- Settings → Extensions -----------------------------------------------------------

    View[] settingsRows() {
        List<View> rows = new ArrayList<>();
        for (ExtensionStore.Ext e : store.all()) {
            String missing = store.missingSetting(e);
            String sub = (e.description.isEmpty() ? "" : e.description + "\n")
                    + (missing != null ? "Needs setting up: " + missing : e.version.isEmpty() ? "Ready" : "Version " + e.version);
            // The switch turns it on and off; the rest of the row opens its settings.
            View sw = act.settingsPanel.settingsSwitch(e.name + " on", !store.isOff(e.id), on -> setOn(e, on));
            rows.add(act.settingsPanel.settingsItem(R.drawable.ic_extension, e.name, sub, sw, v -> showExtension(e)));
        }
        rows.add(act.settingsPanel.settingsItem(R.drawable.ic_add, "Install an extension",
                "Pick an extension package (.inkext). Extensions add things the magic button and the agent can do",
                null, v -> pickPackage()));
        return rows.toArray(new View[0]);
    }

    private void pickPackage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            act.startActivityForResult(intent, REQ_PICK_EXTENSION);
        } catch (Exception e) {
            act.snackbar("No file picker on this device", true);
        }
    }

    void onPackagePicked(Uri uri) {
        if (uri == null) return;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("could not open the file");
            ExtensionStore.Ext e = store.install(in);
            runtime().forget(e.id);
            changed();
            act.snackbar("Extension installed: " + e.name, false);
            if (store.missingSetting(e) != null) showExtension(e);
        } catch (Exception e) {
            act.snackbar("Not installed: " + e.getMessage(), true);
        }
    }

    /**
     * Turns an extension on or off. Off, it stays installed with its settings and saved login,
     * but the agent and the magic button no longer see it, its chat hook and alarms do not run,
     * and full-screen prompts of it still waiting are dropped. Its reminders stay: they are
     * the user's own to-dos.
     */
    private void setOn(ExtensionStore.Ext e, boolean on) {
        if (store.isOff(e.id) == !on) return;
        try {
            store.setOn(e.id, on);
        } catch (Exception ex) {
            act.snackbar("Not changed: " + ex.getMessage(), true);
            return;
        }
        if (!on) {
            runtime().forget(e.id);
            Takeover.removeWaiting(act.getApplicationContext(), e.id);
            contextPrefs().edit().remove(e.id).apply();
        }
        // Not the whole settings card again: the switch shows it already.
        contextsAt = 0;
        refreshContexts();
        register();
        act.snackbar(e.name + (on ? " turned on" : " turned off"), false);
    }

    /** What is installed or how it is set up changed: the settings list and the computer follow. */
    private void changed() {
        contextsAt = 0;
        refreshContexts();
        register();
        if (act.optionsCard != null) act.settingsPanel.repopulateOptionsCard();
    }

    /** One extension: what it is, its settings as fields, and Remove. */
    private void showExtension(ExtensionStore.Ext e) {
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = act.dp(MainActivity.SPACE_XL);
        col.setPadding(pad, act.dp(MainActivity.SPACE_SM), pad, 0);
        if (!e.hosts.isEmpty()) {
            TextView hosts = new TextView(act);
            hosts.setText("Talks to: " + android.text.TextUtils.join(", ", e.hosts));
            hosts.setTextColor(M3Dialog.onSurfaceVariant);
            hosts.setTextSize(13);
            col.addView(hosts);
        }
        if (!e.permissions.isEmpty()) {
            TextView uses = new TextView(act);
            uses.setText("Uses on this device: " + ExtensionPermissions.inWords(e));
            uses.setTextColor(M3Dialog.onSurfaceVariant);
            uses.setTextSize(13);
            col.addView(uses);
        }
        final M3Dialog[] shown = new M3Dialog[1];
        boolean off = store.isOff(e.id);
        if (off) {
            TextView state = new TextView(act);
            state.setText("Turned off: the agent and the magic button don't see it and nothing of it runs. "
                    + "Its switch in the list turns it on again.");
            state.setTextColor(M3Dialog.onSurfaceVariant);
            state.setTextSize(13);
            state.setPadding(0, act.dp(MainActivity.SPACE_SM), 0, 0);
            col.addView(state);
        }
        if (e.signinUrl != null && !off) {
            TextView signin = act.m3Button(e.signinLabel, MainActivity.M3_BUTTON_FILLED, 0, () -> {
                if (shown[0] != null) shown[0].dismiss();
                signIn(e);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = act.dp(MainActivity.SPACE_LG);
            col.addView(signin, lp);
            if (e.login != null) addLoginRow(e, col, shown);
        }
        final JSONObject have = store.settings(e.id);
        final List<java.util.function.Supplier<String>> fields = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        for (int i = 0; i < e.settings.length(); i++) {
            JSONObject f = e.settings.optJSONObject(i);
            String key = f != null ? f.optString("key", "") : "";
            if (key.isEmpty()) continue;
            if (f.optJSONObject("slider") != null) {
                fields.add(addSlider(col, f, have.optString(key, "")));
                keys.add(key);
                continue;
            }
            TextView label = new TextView(act);
            label.setText(f.optString("label", key));
            label.setTextColor(M3Dialog.onSurfaceVariant);
            label.setTextSize(13);
            label.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_XS));
            col.addView(label);
            EditText field = new EditText(act);
            field.setSingleLine(true);
            field.setHint(f.optString("hint", ""));
            field.setInputType(f.optBoolean("secret", false)
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setText(have.optString(key, ""));
            col.addView(field, MainActivity.matchWrap());
            fields.add(() -> field.getText().toString().trim());
            keys.add(key);
        }
        M3Dialog.Builder b = new M3Dialog.Builder(act)
                .setTitle(e.name)
                .setMessage(e.description.isEmpty() ? null : e.description)
                .setView(col)
                .setNeutralButton("Remove", (d, w) -> {
                    store.remove(e.id);
                    SecureLogin.forget(act, e.id);
                    runtime().forget(e.id);
                    Reminders.removeAll(act.getApplicationContext(), e.id);
                    ExtensionAlarms.removeAll(act.getApplicationContext(), e.id);
                    Takeover.removeWaiting(act.getApplicationContext(), e.id);
                    contextPrefs().edit().remove(e.id).apply();
                    changed();
                    act.snackbar(e.name + " removed", false);
                })
                .setNegativeButton("Close", null);
        if (!fields.isEmpty()) {
            b.setPositiveButton("Save", (d, w) -> {
                try {
                    for (int i = 0; i < fields.size(); i++) have.put(keys.get(i), fields.get(i).get());
                    store.saveSettings(e.id, have);
                    changed();
                } catch (Exception ex) {
                    act.snackbar("Not saved: " + ex.getMessage(), true);
                }
            });
        }
        shown[0] = b.show();
    }

    /**
     * A setting that is a number between two others ({@code slider: {min, max, step, default, unit}}):
     * its label with the value, the slider, the hint under it. Gives what to save; what was
     * saved before (empty: the default) as long as it is not moved.
     */
    private java.util.function.Supplier<String> addSlider(LinearLayout col, JSONObject f, String saved) {
        JSONObject s = f.optJSONObject("slider");
        final double min = s.optDouble("min", 0), max = Math.max(min + 1e-6, s.optDouble("max", 100));
        final double step = s.optDouble("step", 1) > 0 ? s.optDouble("step", 1) : 1;
        final String unit = s.optString("unit", "");
        final String name = f.optString("label", f.optString("key", ""));
        double now;
        try {
            now = Double.parseDouble(saved.trim());
        } catch (NumberFormatException e) {
            now = s.optDouble("default", min);
        }
        final String[] value = {saved};
        final TextView[] title = new TextView[1];
        LinearLayout row = act.penTools.penSettingsSliderRow(name, (int) Math.round((now - min) / (max - min) * 100), p -> {
            double v = Math.min(max, min + Math.round(p / 100.0 * (max - min) / step) * step);
            value[0] = plain(v);
            if (title[0] != null) title[0].setText(sliderLabel(name, value[0], unit));
        }, null);
        title[0] = (TextView) row.getChildAt(0);
        title[0].setTextSize(13);
        title[0].setTextColor(M3Dialog.onSurfaceVariant);
        title[0].setText(sliderLabel(name, plain(now), unit));
        row.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, 0);
        col.addView(row, MainActivity.matchWrap());
        String hint = f.optString("hint", "");
        if (!hint.isEmpty()) {
            TextView under = new TextView(act);
            under.setText(hint);
            under.setTextColor(M3Dialog.onSurfaceVariant);
            under.setTextSize(13);
            col.addView(under);
        }
        return () -> value[0];
    }

    private static String sliderLabel(String name, String value, String unit) {
        return name + ": " + value + (unit.isEmpty() ? "" : " " + unit);
    }

    /** 2.2 as "2.2", 40.0 as "40": at most two decimals. */
    private static String plain(double v) {
        return new java.math.BigDecimal(v).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /**
     * Under the sign-in button: whether a login is saved for the sign-in page (locked by the
     * fingerprint, see {@link SecureLogin}), and buttons to save, change or forget it.
     */
    private void addLoginRow(ExtensionStore.Ext e, LinearLayout col, M3Dialog[] shown) {
        boolean saved = SecureLogin.saved(act, e.id);
        TextView state = new TextView(act);
        String hosts = e.login.hosts();
        if (saved) {
            long at = SecureLogin.savedAt(act, e.id);
            state.setText(e.login.label + ": saved on this device"
                    + (at > 0 ? " (" + android.text.format.DateFormat.getMediumDateFormat(act).format(new java.util.Date(at)) + ")" : "")
                    + ", locked by your fingerprint. Filled in at " + hosts
                    + " when signing in, also when the sign-in runs out in the background.");
        } else {
            state.setText(e.login.label + ": not saved. Save it once and your fingerprint signs you in at " + hosts
                    + ", with the 2FA code made here.");
        }
        state.setTextColor(M3Dialog.onSurfaceVariant);
        state.setTextSize(13);
        state.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, 0);
        col.addView(state);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.addView(act.m3Button(saved ? "Change login" : "Save login", MainActivity.M3_BUTTON_TONAL, 0, () -> {
            if (shown[0] != null) shown[0].dismiss();
            editLogin(e, null);
        }));
        if (saved) {
            TextView forget = act.m3Button("Forget login", MainActivity.M3_BUTTON_TEXT, 0, () -> {
                SecureLogin.forget(act, e.id);
                if (shown[0] != null) shown[0].dismiss();
                act.snackbar(e.name + ": saved login removed from this device", false);
            });
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            flp.leftMargin = act.dp(MainActivity.SPACE_LG);
            row.addView(forget, flp);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = act.dp(MainActivity.SPACE_MD);
        col.addView(row, lp);
    }

    /**
     * Enter the login for an extension's sign-in page: its fields (a two-factor field takes
     * the secret from an authenticator app, and shows the code it makes now to compare), then
     * the fingerprint locks it on the device. {@code typed}: what was entered before, when
     * the dialog comes back because something was missing.
     */
    private void editLogin(ExtensionStore.Ext e, JSONObject typed) {
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = act.dp(MainActivity.SPACE_XL);
        col.setPadding(pad, act.dp(MainActivity.SPACE_SM), pad, 0);
        TextView where = new TextView(act);
        where.setText("Kept only on this device, encrypted with a key your fingerprint unlocks. Filled in only at "
                + e.login.hosts() + "; " + e.name + " itself never sees it.");
        where.setTextColor(M3Dialog.onSurfaceVariant);
        where.setTextSize(13);
        col.addView(where);
        final List<EditText> fields = new ArrayList<>();
        final android.os.Handler tick = new android.os.Handler(android.os.Looper.getMainLooper());
        final List<Runnable> previews = new ArrayList<>();
        for (SecureLogin.Field f : e.login.fields) {
            TextView label = new TextView(act);
            label.setText(f.label + (f.optional ? " (optional)" : ""));
            label.setTextColor(M3Dialog.onSurfaceVariant);
            label.setTextSize(13);
            label.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_XS));
            col.addView(label);
            EditText field = new EditText(act);
            field.setSingleLine(true);
            field.setHint(f.hint);
            field.setInputType(f.secret || f.totp
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setText(typed != null ? typed.optString(f.key, "") : "");
            col.addView(field, MainActivity.matchWrap());
            fields.add(field);
            if (f.totp) {
                TextView code = new TextView(act);
                code.setTextColor(M3Dialog.onSurfaceVariant);
                code.setTextSize(13);
                col.addView(code);
                Runnable show = () -> {
                    String v = field.getText().toString().trim();
                    if (v.isEmpty()) {
                        code.setText("The secret from your authenticator app (Aegis: the entry → Edit → Secret, or its otpauth:// address).");
                        return;
                    }
                    try {
                        Totp t = Totp.parse(v);
                        long now = System.currentTimeMillis();
                        String c = t.code(now);
                        code.setText("Code now: " + c.substring(0, c.length() / 2) + " " + c.substring(c.length() / 2)
                                + " (" + t.secondsLeft(now) + " s). The same as in Aegis?");
                    } catch (Exception ex) {
                        code.setText("Not a 2FA secret: " + ex.getMessage());
                    }
                };
                previews.add(show);
                show.run();
                field.addTextChangedListener(new android.text.TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
                    @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
                    @Override public void afterTextChanged(android.text.Editable x) { show.run(); }
                });
            }
        }
        Runnable ticker = new Runnable() {
            @Override
            public void run() {
                for (Runnable r : previews) r.run();
                tick.postDelayed(this, 1000);
            }
        };
        if (!previews.isEmpty()) tick.postDelayed(ticker, 1000);
        new M3Dialog.Builder(act)
                .setTitle(e.name + ": " + e.login.label)
                .setView(col)
                .setOnDismissListener(d -> tick.removeCallbacksAndMessages(null))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save with fingerprint", (d, w) -> {
                    JSONObject values = new JSONObject();
                    String problem = null;
                    try {
                        for (int i = 0; i < fields.size(); i++) {
                            SecureLogin.Field f = e.login.fields.get(i);
                            String v = fields.get(i).getText().toString();
                            if (!f.secret) v = v.trim();
                            values.put(f.key, v);
                            if (v.isEmpty() && !f.optional && problem == null) problem = f.label + " is empty";
                            if (f.totp && !v.trim().isEmpty() && problem == null) {
                                try {
                                    Totp.parse(v);
                                } catch (Exception ex) {
                                    problem = f.label + ": " + ex.getMessage();
                                }
                            }
                        }
                    } catch (Exception ex) {
                        problem = ex.getMessage();
                    }
                    if (problem != null) {
                        act.snackbar("Not saved: " + problem, true);
                        editLogin(e, values);
                        return;
                    }
                    SecureLogin.save(act, e.id, e.name + ": save login", values, why -> {
                        if (act.isDead()) return;
                        if (why == null) act.snackbar(e.name + ": login saved, your fingerprint unlocks it at sign-in", false);
                        else act.snackbar("Login not saved: " + why, true);
                    });
                })
                .show();
    }

    /**
     * The extension's sign-in ({@code signin} in its manifest): its page in a browser window;
     * the address the service sends back goes to the extension's sign-in action, which checks
     * it and answers with settings ({@code data.settings}). Only keys the manifest declares
     * as settings are kept.
     */
    private void signIn(ExtensionStore.Ext e) {
        ExtensionSignIn.show(act, e.signinLabel, e.signinUrl, e.signinCallback,
                ExtensionSignIn.Autofill.of(act, e.id, e.name, e.login), (url, state) -> {
            act.snackbar("Signing in…", false);
            completeSignIn(e, url, state, true, (ok, message) -> {
                if (act.isDead()) return;
                if (ok) act.snackbar(message == null || message.isEmpty() ? "Signed in" : message, false);
                else act.snackbar("Not signed in: " + message, true);
            });
        });
    }

    /**
     * The sign-in page was sent to the callback: the extension's sign-in action reads and
     * checks what came back and answers with the settings to keep ({@code data.settings});
     * only keys the manifest declares are kept. {@code result} gets whether it worked and the
     * extension's message or why not. {@code announce}: a sign-in the user did (settings and
     * the computer are told), not a renewal in the background.
     */
    private void completeSignIn(ExtensionStore.Ext e, String url, String state, boolean announce,
                                java.util.function.BiConsumer<Boolean, String> result) {
        JSONObject args = new JSONObject();
        try {
            args.put("url", url);
            args.put("state", state);
        } catch (Exception ignored) {
        }
        runtime().run(e.id, e.signinAction, args, (ok, message, data) -> {
            if (!ok) {
                result.accept(false, message);
                return;
            }
            try {
                store.keepSignIn(e, data);
                if (announce && !act.isDead()) changed();
                result.accept(true, message);
                NeoPenMagic.get(act).signedIn(e.id);
            } catch (Exception ex) {
                result.accept(false, ex.getMessage());
            }
        }, true);
    }
}
