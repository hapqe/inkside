package me.hapke.inkside;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Sign-ins that need the user. An action found its extension's sign-in ran out, and the
 * renewal in the background could not get through by itself (the service's session ended,
 * so its login page wants the login, and the saved login needs a fingerprint, which only the
 * app in front can ask for). Instead of failing with "sign in again in the settings", the
 * action waits here and the app shows the extension's sign-in page by itself: the saved login
 * is filled in after the fingerprint (or the user logs in by hand). Once signed in, whatever
 * waited runs on; after {@link #WAIT_MS} with nobody signing in, it fails.
 *
 * <p>The page is shown at once when the app is in front ({@link Extensions#serveSignIns}),
 * brought to the front when Inkside is in use (the Quick chat), and otherwise announced by a
 * notification whose tap opens it. Main thread only.
 */
final class SignInRequests {
    /** MainActivity's intent extra: an extension id whose sign-in waits for the user. */
    static final String EXTRA = "inkside.extension_signin";
    /** How long an action waits for the user to sign in. */
    static final long WAIT_MS = 3 * 60_000L;
    private static final String CHANNEL = "extension_signin";
    private static final String TAG = "InksideExt";

    private static final class Request {
        final String id, name;
        final List<Consumer<String>> waiting = new ArrayList<>();
        Runnable timeout;
        /** Its sign-in page is open in the app right now. */
        boolean shown;

        Request(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Map<String, Request> open = new LinkedHashMap<>();

    private SignInRequests() {}

    /**
     * The extension {@code e} needs the user to sign in ({@code why}: what the renewal ran
     * into, for the log). {@code then} gets null once signed in, else why not.
     */
    static void ask(Context ctx, ExtensionStore.Ext e, String why, Consumer<String> then) {
        Context app = ctx.getApplicationContext();
        Request r = open.get(e.id);
        if (r != null) {
            r.waiting.add(then);
            return;
        }
        if (ExtensionRuntime.onPaper != null && !inUse(app)) {
            // Asked for with the pen, nobody looks at the screen: NeoPenMagic keeps the action until they
            // have signed in, and the next double tap does not wait for it.
            then.accept(why);
            return;
        }
        cancelNotice(app, e.id); // one left by a double tap (leaveNotice)
        android.util.Log.i(TAG, e.id + ": sign-in needs the user (" + why + ")");
        r = new Request(e.id, e.name);
        r.waiting.add(then);
        open.put(e.id, r);
        r.timeout = () -> settle(app, e.id, "nobody signed in within " + (WAIT_MS / 60_000L) + " minutes");
        main.postDelayed(r.timeout, WAIT_MS);
        Extensions live = ExtensionCalls.live();
        if (live != null && live.serveSignIns()) return;
        notifyUser(app, e, WAIT_MS);
        if (inUse(app)) bring(app, e.id);
    }

    /** Is a sign-in for this extension waiting for the user? */
    static boolean waiting(String id) {
        return open.containsKey(id);
    }

    /** The next request whose page is not shown yet, now marked as shown; null if none. */
    static String takeNext() {
        for (Request r : open.values()) {
            if (!r.shown) {
                r.shown = true;
                return r.id;
            }
        }
        return null;
    }

    /** Its page was closed before the sign-in got through: it may be shown again (by the notification). */
    static void unshown(String id) {
        Request r = open.get(id);
        if (r != null) r.shown = false;
    }

    /** The sign-in is over: null when it worked, else why not. Everything that waited goes on. */
    static void settle(Context ctx, String id, String why) {
        Request r = open.remove(id);
        if (r == null) return;
        main.removeCallbacks(r.timeout);
        cancelNotice(ctx.getApplicationContext(), id);
        android.util.Log.i(TAG, id + ": sign-in for the user " + (why == null ? "done" : "not done: " + why));
        for (Consumer<String> c : r.waiting) {
            try {
                c.accept(why);
            } catch (RuntimeException ex) {
                android.util.Log.w(TAG, "after the sign-in: " + ex);
            }
        }
    }

    /** Is one of Inkside's windows (the app, the Quick chat) what the user sees now? */
    private static boolean inUse(Context app) {
        ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
        try {
            ActivityManager.getMyMemoryState(me);
        } catch (RuntimeException e) {
            return false;
        }
        return me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    private static Intent openIntent(Context app, String id) {
        Intent i = new Intent(app, MainActivity.class);
        i.putExtra(EXTRA, id);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return i;
    }

    /** Inkside is in use: the app comes to the front with the sign-in. */
    private static void bring(Context app, String id) {
        try {
            app.startActivity(openIntent(app, id));
        } catch (RuntimeException e) {
            android.util.Log.w(TAG, "sign-in: could not bring the app forward (" + e + "), the notification stays");
        }
    }

    private static int noticeId(String id) {
        return CHANNEL.hashCode() ^ id.hashCode();
    }

    /** Something of the extension waits for a sign-in longer than {@link #WAIT_MS} (a double tap's action): the notification stays. */
    static void leaveNotice(Context app, ExtensionStore.Ext e, long ms) {
        notifyUser(app, e, ms);
    }

    private static void notifyUser(Context app, ExtensionStore.Ext e, long ms) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Extension sign-ins",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("An extension's sign-in ran out while the chat was using it: tap to sign in "
                    + "(your fingerprint fills in a saved login), then it goes on");
            nm.createNotificationChannel(ch);
            PendingIntent pi = PendingIntent.getActivity(app, noticeId(e.id), openIntent(app, e.id),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            String text = "The sign-in ran out. Tap to sign in again"
                    + (SecureLogin.saved(app, e.id) ? " with your fingerprint" : "")
                    + "; what you asked for then goes on.";
            Notification n = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle(e.name + ": sign in to go on")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .setTimeoutAfter(ms)
                    .build();
            nm.notify(noticeId(e.id), n);
        } catch (RuntimeException ex) {
            // No permission for notifications: the request still waits for the app to be opened.
            android.util.Log.w(TAG, "sign-in notification: " + ex);
        }
    }

    private static void cancelNotice(Context app, String id) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(noticeId(id));
    }
}
