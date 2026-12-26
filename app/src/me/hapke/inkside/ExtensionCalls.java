package me.hapke.inkside;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.ref.WeakReference;
import java.util.Iterator;

/**
 * The computer's agent asks for an extension action: {id, device, extension, action, args,
 * queued?}. It comes by the app's push channel ({@link CanvasAgent}) and down the chat's own
 * stream ({@link BridgeClient}), so the Quick chat popup gets it too while the app itself is
 * closed; a call that found no device waits on the computer and comes again when one connects.
 *
 * Whichever way it came and however often, a call runs once: its id is remembered (on disk,
 * a call can come again after a restart) and a repeat only sends the answer again. It runs in
 * the app's {@link Extensions} when the app is open (permissions, sign-in renewal), otherwise
 * in a script runtime of its own. A queued call ran later than asked, so its outcome is shown.
 */
final class ExtensionCalls {
    private static final String PREFS = "extension_calls";
    private static final String KEY_SEEN = "seen";
    /** Calls remembered (the newest); a repeat comes within a day, long before these are gone. */
    private static final int MAX_SEEN = 60;
    /** A call marked as running this long ago without an answer died with the process: run it again. */
    private static final long STALE_RUNNING_MS = 2 * 60_000L;
    /** The runtime of its own is let go after this long without a call. */
    private static final long IDLE_MS = 3 * 60_000L;
    private static final String CHANNEL = "extension_calls";
    /** How often a call under way tells the computer so (its patience for an answer is 45 s). */
    private static final long PROGRESS_MS = 25_000L;

    private static Context app;
    private static WeakReference<Extensions> live = new WeakReference<>(null);
    private static ExtensionRuntime runtime;
    private static int inFlight;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable release = () -> {
        if (inFlight > 0 || runtime == null) return;
        runtime.destroy();
        runtime = null;
    };

    private ExtensionCalls() {}

    static void init(Context ctx) {
        if (app != null || ctx == null) return;
        try {
            app = ctx.getApplicationContext();
            BackgroundWork.init(app);
        } catch (RuntimeException notYet) {
            // An activity before attach() has no context yet: a later call sets it.
        }
    }

    /** The open app's extensions: calls run there while it is alive. */
    static void attach(Extensions e) {
        live = new WeakReference<>(e);
    }

    static void detach(Extensions e) {
        if (live.get() == e) live = new WeakReference<>(null);
    }

    /** The open app's extensions, or null. */
    static Extensions live() {
        return live.get();
    }

    /** Main thread. {@code bridge} is the link the call came on; the answer goes back on it. */
    static void handle(JSONObject call, BridgeClient bridge) {
        if (app == null || call == null) return;
        final String id = call.optString("id", "");
        if (id.isEmpty()) return;
        ExtensionStore store = new ExtensionStore(app);
        // Every connected device hears it; only the one it names answers.
        if (!store.deviceId().equals(call.optString("device", ""))) return;

        JSONObject seen = loadSeen();
        JSONObject before = seen.optJSONObject(id);
        if (before != null) {
            JSONObject answer = before.optJSONObject("result");
            if (answer != null) {
                // Ran already; the computer did not get the answer (or asks again): send it once more.
                if (bridge != null) bridge.postExtensionResult(answer);
                return;
            }
            if (System.currentTimeMillis() - before.optLong("at", 0) < STALE_RUNNING_MS) return; // under way
        }
        remember(id, null);

        final String extId = call.optString("extension", "");
        String action = call.optString("action", "");
        JSONObject args = call.optJSONObject("args");
        if (args == null) args = new JSONObject();
        final ExtensionStore.Ext target = store.get(extId);
        final boolean queued = call.optBoolean("queued", false);
        final String actionName = action;

        // While it runs (a sign-in may wait minutes for the user), the computer hears it is
        // under way, so it keeps waiting for the answer instead of giving up on it.
        final boolean[] answered = {false};
        final Runnable[] beat = {null};
        beat[0] = () -> {
            if (answered[0]) return;
            if (bridge != null) bridge.postExtensionProgress(id);
            main.postDelayed(beat[0], PROGRESS_MS);
        };
        main.postDelayed(beat[0], PROGRESS_MS);

        // The device may be asleep, the app without a window: it stays up until this is done.
        final KeepRunning.Hold hold = KeepRunning.hold(app);
        ExtensionRuntime.Callback done = (ok, message, data) -> {
            hold.release();
            answered[0] = true;
            main.removeCallbacks(beat[0]);
            JSONObject body = new JSONObject();
            try {
                body.put("id", id);
                body.put("ok", ok);
                if (ok) {
                    body.put("message", message == null ? "" : message);
                    if (data != null) body.put("data", data);
                } else {
                    body.put("error", message == null ? "failed" : message);
                }
            } catch (Exception ignored) {
            }
            remember(id, withoutImages(body));
            if (bridge != null) bridge.postExtensionResult(body);
            if (queued) {
                String name = target != null ? target.name : extId;
                tell(name, ok, message != null && !message.isEmpty() ? message : (ok ? "Done" : "Failed"));
            }
        };

        // An action that only makes sense right away ("now": true in the manifest: a sound, a
        // meditation) is not started hours later, when the device comes back.
        if (queued && onlyNow(target, actionName)) {
            done.done(false, "not started: it was asked for while this device was away, and it only runs right away", null);
            return;
        }
        Extensions open = live.get();
        if (open != null && open.runForHost(extId, actionName, args, done)) return;
        runAlone(store, extId, actionName, args, done);
    }

    /**
     * Runs an action with no window there, as {@link Extensions#run} does with one: what the user
     * has not allowed yet is said (and asked for by a notification), a sign-in that ran out is
     * renewed in the background, or the user asked for it. Main thread.
     */
    private static void runAlone(ExtensionStore store, String extId, String action, JSONObject args, ExtensionRuntime.Callback done) {
        final ExtensionStore.Ext ext = store.get(extId);
        String denied = ext == null ? null : ExtensionPermissions.denied(app, ext);
        if (denied != null) {
            ExtensionPermissions.notifyUser(app, ext);
            done.done(false, denied, null);
            return;
        }
        if (ext != null && ext.signinUrl != null && action.equals(ext.signinAction)) {
            renewOrAsk(store, ext, why -> {
                if (why == null) done.done(true, "Signed in to " + ext.name + " again", null);
                else done.done(false, ext.name + ": not signed in (" + why + ")", signinData());
            });
            return;
        }
        Runnable again = () -> {
            Extensions now = live.get();
            if (now != null && now.runForHost(extId, action, args, done)) return;
            runOwn(store, extId, action, args, (ok, message, data) -> done.done(ok, message, ok ? data : null), false);
        };
        if (ext != null && ext.signinUrl != null && store.missingSetting(ext) != null) {
            renewOrAsk(store, ext, why -> {
                if (why == null) again.run();
                else done.done(false, ext.name + ": not signed in (" + why + "). Sign in in Settings → Extensions → " + ext.name, signinData());
            });
            return;
        }
        runOwn(store, extId, action, args, (ok, message, data) -> {
            boolean ranOut = !ok && data != null && data.optBoolean("signin", false) && ext != null && ext.signinUrl != null;
            if (!ranOut) {
                done.done(ok, message, ok ? data : null);
                return;
            }
            renewOrAsk(store, ext, why -> {
                if (why == null) again.run();
                else done.done(false, ext.name + ": the sign-in ran out and could not be renewed (" + why
                        + "). Sign in again in Settings → Extensions → " + ext.name, signinData());
            });
        }, false);
    }

    /** The data of a failure that a sign-in would have prevented. */
    static JSONObject signinData() {
        try {
            return new JSONObject().put("signin", true);
        } catch (Exception e) {
            return null;
        }
    }

    /** With the cookies of the last sign-in first (no window needed), else the user is asked. {@code then}: null = signed in. */
    private static void renewOrAsk(ExtensionStore store, ExtensionStore.Ext ext, java.util.function.Consumer<String> then) {
        java.util.function.Consumer<String> ask = why -> SignInRequests.ask(app, ext, why, then);
        try {
            ExtensionSignIn.silent(app, ext.signinUrl, ext.signinCallback, null, (url, state) -> {
                JSONObject args = new JSONObject();
                try {
                    args.put("url", url).put("state", state);
                } catch (Exception ignored) {
                }
                runOwn(store, ext.id, ext.signinAction, args, (ok, message, data) -> {
                    String why = ok ? null : message;
                    try {
                        if (ok) store.keepSignIn(ext, data);
                    } catch (Exception e) {
                        why = e.getMessage();
                    }
                    if (why == null) then.accept(null);
                    else ask.accept(why);
                }, true);
            }, ask);
        } catch (RuntimeException e) {
            ask.accept(String.valueOf(e.getMessage()));
        }
    }

    /**
     * Runs an action the user asked for on this device (a chat command, {@link ExtensionCommands}):
     * in the open app when there is one, else in the runtime of its own. Main thread.
     */
    static void runHere(Context ctx, String extId, String action, JSONObject args, ExtensionRuntime.Callback cb) {
        init(ctx);
        final KeepRunning.Hold hold = KeepRunning.hold(app);
        ExtensionRuntime.Callback done = (ok, message, data) -> {
            hold.release();
            cb.done(ok, message, data);
        };
        Extensions open = live.get();
        if (open != null && open.runForHost(extId, action, args, done)) return;
        runAlone(new ExtensionStore(app), extId, action, args, done);
    }

    /**
     * As {@link #runHere}, for what the magic button or the pen's double tap was read as. A "stop" ends
     * what plays, whichever extension it was read for; when that is another app's music, it is paused.
     */
    static void runMagic(Context ctx, String extId, String action, JSONObject args, ExtensionRuntime.Callback cb) {
        ExtensionStore store = new ExtensionStore(ctx.getApplicationContext());
        ExtensionStore.Ext ext = store.get(extId);
        String playing = ExtensionSound.playing();
        if (ext != null && !extId.equals(playing) && ExtensionCommands.ends(ext.commands, action)) {
            ExtensionStore.Ext other = playing == null ? null : store.get(playing);
            String same = other == null ? null : ExtensionCommands.sameEnding(ext.commands, action, other.commands);
            if (same != null) {
                runHere(ctx, playing, same, new JSONObject(), cb);
                return;
            }
            android.media.AudioManager audio = ctx.getSystemService(android.media.AudioManager.class);
            if (playing == null && audio != null && audio.isMusicActive()) {
                ExtensionSound.pauseOthers(audio);
                cb.done(true, "Music paused", null);
                return;
            }
        }
        runHere(ctx, extId, action, args, cb);
    }

    /** Runs in the runtime of its own (the app is not open), keeping its count of calls under way. */
    private static void runOwn(ExtensionStore store, String extId, String action, JSONObject args, ExtensionRuntime.Callback cb,
                               boolean setup) {
        ownRuntime(store).run(extId, action, args, (ok, message, data) -> {
            inFlight--;
            main.removeCallbacks(release);
            main.postDelayed(release, IDLE_MS);
            cb.done(ok, message, data);
        }, setup);
    }

    private static ExtensionRuntime ownRuntime(ExtensionStore store) {
        main.removeCallbacks(release);
        if (runtime == null) runtime = new ExtensionRuntime(app, store);
        inFlight++;
        return runtime;
    }

    /** What the extensions offer, for the computer: no settings, no code; with what each said is current. */
    static JSONArray offer(Context ctx, ExtensionStore store) {
        JSONArray out = store.offer();
        SharedPreferences p = ctx.getSharedPreferences("extension_contexts", Context.MODE_PRIVATE);
        for (int i = 0; i < out.length(); i++) {
            JSONObject o = out.optJSONObject(i);
            String context = o == null ? "" : p.getString(o.optString("id", ""), "");
            try {
                if (!context.isEmpty()) o.put("context", context);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * Tells the computer what is installed here, from anywhere in the app (the Quick chat
     * too): a computer that restarted, or never heard from the app, knows it before the
     * agent looks.
     */
    static void register(Context ctx, BridgeClient bridge) {
        if (ctx == null || bridge == null) return;
        init(ctx);
        try {
            ExtensionStore store = new ExtensionStore(ctx.getApplicationContext());
            bridge.deviceId = store.deviceId();
            JSONObject body = new JSONObject();
            body.put("device", store.deviceId());
            body.put("name", android.os.Build.MODEL);
            body.put("extensions", offer(ctx, store));
            bridge.registerExtensions(body);
        } catch (Exception ignored) {
        }
    }

    /** The outcome of a call that waited for this device: in the app, or as a notification. */
    private static void tell(String name, boolean ok, String message) {
        Extensions open = live.get();
        String line = name + (ok ? ": " : " failed: ") + message;
        if (open != null && open.showIfInFront(line)) return;
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Extension actions from the chat",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("What came of an action the chat asked for while Inkside was not connected");
            nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle(ok ? name : name + " failed")
                    .setContentText(message)
                    .setStyle(new Notification.BigTextStyle().bigText(message))
                    .setAutoCancel(true)
                    .build();
            nm.notify(CHANNEL.hashCode() ^ (int) (System.currentTimeMillis() & 0xffff), n);
        } catch (Exception ignored) {
            // No permission for notifications: the computer has the outcome in its log.
        }
    }

    private static SharedPreferences prefs() {
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONObject loadSeen() {
        try {
            return new JSONObject(prefs().getString(KEY_SEEN, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * The answer as kept for sending again: without the pictures in {@code data.images} (a page
     * as a PNG is a few hundred kB, too much to keep in the preferences), with a word that they were there.
     */
    static JSONObject withoutImages(JSONObject body) {
        JSONObject data = body.optJSONObject("data");
        if (data == null || !data.has("images")) return body;
        try {
            JSONObject copy = new JSONObject(body.toString());
            JSONObject d = copy.getJSONObject("data");
            d.remove("images");
            d.put("imagesDropped", true);
            return copy;
        } catch (Exception e) {
            return body;
        }
    }

    /** {@code result} null: under way. Keeps the newest {@link #MAX_SEEN}. */
    private static void remember(String id, JSONObject result) {
        JSONObject seen = loadSeen();
        try {
            JSONObject entry = new JSONObject();
            entry.put("at", System.currentTimeMillis());
            if (result != null) entry.put("result", result);
            seen.put(id, entry);
            while (seen.length() > MAX_SEEN) {
                String oldest = null;
                long at = Long.MAX_VALUE;
                for (Iterator<String> it = seen.keys(); it.hasNext(); ) {
                    String k = it.next();
                    long t = seen.optJSONObject(k) != null ? seen.optJSONObject(k).optLong("at", 0) : 0;
                    if (t < at) {
                        at = t;
                        oldest = k;
                    }
                }
                if (oldest == null) break;
                seen.remove(oldest);
            }
        } catch (Exception ignored) {
        }
        // commit, not apply: a call that comes again right after a crash must find it.
        prefs().edit().putString(KEY_SEEN, seen.toString()).commit();
    }

    /** Does the manifest mark {@code action} of {@code ext} {@code "now": true} (never run late, from the queue)? */
    static boolean onlyNow(ExtensionStore.Ext ext, String action) {
        if (ext == null || ext.actions == null) return false;
        for (int i = 0; i < ext.actions.length(); i++) {
            JSONObject a = ext.actions.optJSONObject(i);
            if (a != null && action.equals(a.optString("name", ""))) return a.optBoolean("now", false);
        }
        return false;
    }
}
