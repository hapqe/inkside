package me.hapke.inkside;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * What the system must allow for extensions to work. An action may run with the screen off (a
 * double tap with the pen), when nobody can answer a question: so it is all asked for ahead,
 * while the app is in front ({@link #askAhead}). If something is missing after all, the action
 * fails at once saying what, and a notification leads to it.
 */
final class ExtensionPermissions {
    /** MainActivity's intent extra: the notification was tapped, ask again whatever was answered before. */
    static final String EXTRA = "inkside.extension_permissions";
    private static final String CHANNEL = "extension_permissions";
    private static final String ASKED = "extension_permissions_asked";

    private ExtensionPermissions() {}

    /** The runtime permissions the extension's manifest calls for and the app does not have. */
    static String[] missing(Context ctx, ExtensionStore.Ext e) {
        List<String> need = new ArrayList<>();
        if (e.permissions.contains("calendar")) {
            need.add(Manifest.permission.READ_CALENDAR);
            need.add(Manifest.permission.WRITE_CALENDAR);
        }
        if ((e.permissions.contains("reminders") || e.permissions.contains("alarms")) && Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        List<String> missing = new ArrayList<>();
        for (String p : need) if (ctx.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        return missing.toArray(new String[0]);
    }

    static String inWords(ExtensionStore.Ext e) {
        List<String> words = new ArrayList<>();
        if (e.permissions.contains("calendar")) words.add("the calendar");
        if (e.permissions.contains("reminders") || e.permissions.contains("alarms")) words.add("notifications");
        if (e.permissions.contains("speak")) words.add("speech");
        return android.text.TextUtils.join(" and ", words);
    }

    private static boolean overlayMissing(Context ctx, ExtensionStore.Ext e) {
        return e.permissions.contains("takeover") && !Settings.canDrawOverlays(ctx);
    }

    /** Why the extension cannot run now, or null when everything it needs is allowed. */
    static String denied(Context ctx, ExtensionStore.Ext e) {
        if (overlayMissing(ctx, e)) return e.name + " needs \"Display over other apps\": open Inkside to allow it";
        return missing(ctx, e).length > 0 ? e.name + " needs " + inWords(e) + ": open Inkside to allow it" : null;
    }

    /** An action failed for want of a permission with nobody looking: a tap on this opens the app, which asks. */
    static void notifyUser(Context ctx, ExtensionStore.Ext e) {
        Context app = ctx.getApplicationContext();
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Extensions: something to allow", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("An extension could not do what you asked because the system does not allow it yet");
            nm.createNotificationChannel(ch);
            Intent open = new Intent(app, MainActivity.class).putExtra(EXTRA, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            nm.notify(CHANNEL.hashCode(), new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle(e.name + ": something to allow")
                    .setContentText(denied(app, e))
                    .setContentIntent(PendingIntent.getActivity(app, CHANNEL.hashCode(), open,
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true)
                    .build());
        } catch (RuntimeException ex) {
            Log.w("InksideExt", "permission notification: " + ex);
        }
    }

    /**
     * The app is in front: asks for the next thing the extensions that are on need and do not have.
     * Each thing once; {@code again}: also what was turned down before. After the system's page the
     * app comes to the front again, and with it the next one.
     */
    static void askAhead(MainActivity act, ExtensionStore store, boolean again) {
        TreeSet<String> runtime = new TreeSet<>();
        boolean overlay = false;
        List<ExtensionStore.Ext> on = store.list();
        for (ExtensionStore.Ext e : on) {
            for (String p : missing(act, e)) runtime.add(p);
            overlay |= overlayMissing(act, e);
        }
        SharedPreferences prefs = act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
        java.util.Set<String> asked = again ? new TreeSet<>() : new TreeSet<>(prefs.getStringSet(ASKED, new TreeSet<>()));
        if (!asked.containsAll(runtime)) {
            asked.addAll(runtime);
            prefs.edit().putStringSet(ASKED, asked).apply();
            act.requestPermissions(runtime.toArray(new String[0]), Extensions.REQ_EXTENSION_PERMISSIONS);
            return;
        }
        Uri me = Uri.parse("package:" + act.getPackageName());
        if (overlay && asked.add("overlay")) {
            prefs.edit().putStringSet(ASKED, asked).apply();
            offer(act, "Full-screen prompts", "An extension shows prompts over other apps, also when Inkside is closed. "
                    + "Android wants you to allow that once: \"Display over other apps\".",
                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, me));
            return;
        }
        if (!on.isEmpty() && !KeepRunning.unrestricted(act) && asked.add("battery")) {
            prefs.edit().putStringSet(ASKED, asked).apply();
            offer(act, "Extensions with the screen off", "What you ask for with the pen or the magic button should also work while "
                    + "the screen is off and Inkside is closed. For that, let Inkside run in the background.",
                    new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, me));
        }
    }

    private static void offer(MainActivity act, String title, String text, Intent page) {
        new M3Dialog.Builder(act).setTitle(title).setMessage(text)
                .setPositiveButton("Allow", (d, w) -> {
                    try {
                        act.startActivity(page);
                    } catch (RuntimeException e) {
                        act.snackbar("Allow it in the system settings: Apps → Inkside", true);
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }
}
