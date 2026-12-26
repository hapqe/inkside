package me.hapke.inkside;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

/**
 * Dictating with another device's microphone: the phone lends its (much better) microphone and
 * the tablet's mic buttons record there. The phone runs {@link LentMicService} while it lends;
 * the computer passes start / stop between them and transcribes the phone's recording (host
 * src/lentMic.mjs). Which microphone a device dictates with is chosen from the mic's menu
 * (long press, or Microphone in the chat's ⋮ menu), once per device.
 */
final class LentMic {
    private static final String PREFS = "lent_mic";
    /** This device lends its microphone (the service is started again when the app opens). */
    private static final String KEY_LEND = "lend";
    /** Device id of the microphone dictation uses here; "" = this device's own. */
    private static final String KEY_USE = "use";
    private static final String KEY_USE_NAME = "useName";

    private LentMic() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The device the user knows this one by ("POCO F5"), not its model number. */
    static String deviceName(Context ctx) {
        String n = null;
        try {
            n = android.provider.Settings.Global.getString(ctx.getContentResolver(),
                    android.provider.Settings.Global.DEVICE_NAME);
        } catch (Exception ignored) {
        }
        if (n == null || n.trim().isEmpty()) n = android.os.Build.MODEL;
        return n.trim();
    }

    /** Device id of the lent microphone dictation records with, or "" for this device's own. */
    static String chosen(Context ctx) {
        return prefs(ctx).getString(KEY_USE, "");
    }

    static String chosenName(Context ctx) {
        String n = prefs(ctx).getString(KEY_USE_NAME, "");
        return n.isEmpty() ? "the other device" : n;
    }

    static void choose(Context ctx, String device, String name) {
        prefs(ctx).edit().putString(KEY_USE, device == null ? "" : device)
                .putString(KEY_USE_NAME, name == null ? "" : name).apply();
    }

    static boolean lending(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LEND, false);
    }

    /**
     * Lend this microphone or stop. Starting needs the app in front (a microphone service
     * cannot be started from the background) and microphone access.
     */
    static void setLending(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_LEND, on).apply();
        Intent i = new Intent(ctx, LentMicService.class);
        if (on) {
            try {
                ctx.startForegroundService(i);
            } catch (Exception e) {
                android.util.Log.w("LentMic", "could not start lending: " + e.getMessage());
            }
        } else {
            ctx.stopService(i);
        }
    }

    /** App in front: a device that lends starts lending again (after a restart, an update). */
    static void resumeIfWanted(Activity a) {
        if (!lending(a) || LentMicService.running) return;
        if (a.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        if (PairedHosts.remote(a) == null || !PairedHosts.enabled(a)) return;
        setLending(a, true);
    }

    /** A client for the linked computer with this device's id (the /mic routes need it). */
    static BridgeClient bridge(Context ctx) {
        PairedHosts.Host h = PairedHosts.remote(ctx);
        if (h == null || h.url() == null || h.url().isEmpty()) return null;
        BridgeClient b = new BridgeClient(h.url());
        b.setToken(h.token);
        b.deviceId = new ExtensionStore(ctx.getApplicationContext()).deviceId();
        return b;
    }

    /** An error from the computer in words for a person. */
    static String plain(String message) {
        if (message == null || message.isEmpty()) return "no answer";
        // A bridge from before lent microphones answers its HTML "Cannot POST".
        if (message.contains("<!DOCTYPE") || message.contains("Cannot POST") || message.contains("Cannot GET")) {
            return "the computer does not know lent microphones yet (its bridge needs a restart)";
        }
        return message;
    }
}
