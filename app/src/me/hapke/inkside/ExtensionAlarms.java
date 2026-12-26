package me.hapke.inkside;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;

/**
 * Alarms for extensions whose manifest asks for "alarms" ({@code inkside.alarms} in their
 * script): at a wall-clock time the app runs one of the extension's own actions (say, a light
 * alarm runs {@code set_light}), also while the app is closed and after a restart of the
 * device. One-shot. Exact, like an alarm clock (it shows as the next alarm in the status bar),
 * and the action runs in a short foreground service, because apps in the background get no
 * network on recent Android.
 */
final class ExtensionAlarms {
    private static final String CHANNEL = "extension_alarms";
    /** The short "running" notice while an alarm's action runs: silent, it is not the outcome. */
    private static final String CHANNEL_RUNNING = "extension_alarms_running";
    static final String ACTION_FIRE = "me.hapke.inkside.EXTENSION_ALARM";
    static final String EXTRA_ID = "id";
    /** An alarm whose time passed while the device was off still runs if it is at most this late. */
    private static final long LATE_GRACE_MS = 30 * 60_000L;

    private ExtensionAlarms() {}

    /**
     * {at, action, args?, title?, quiet?} → {id, at, time, action, args, title, quiet}. {@code at}:
     * "07:00" (the next time it is 07:00), "2026-11-25T07:00" (local) or epoch milliseconds.
     * {@code quiet}: no notification when the action succeeds (one step of a chain of alarms,
     * say); a failure is still shown.
     */
    static synchronized JSONObject set(Context ctx, ExtensionStore.Ext ext, JSONObject p) throws Exception {
        String action = p.optString("action", "").trim();
        if (action.isEmpty()) throw new Exception("the alarm needs the action to run");
        boolean known = false;
        for (int i = 0; i < ext.actions.length(); i++) {
            JSONObject a = ext.actions.optJSONObject(i);
            if (a != null && action.equals(a.optString("name"))) known = true;
        }
        if (!known) throw new Exception("this extension has no action " + action);
        long at = parseAt(p.opt("at"));
        long now = System.currentTimeMillis();
        if (at <= now) throw new Exception("that time has passed");
        if (at > now + 366L * 24 * 3600_000L) throw new Exception("that is more than a year away");

        JSONArray all = load(ctx);
        long id = now;
        while (find(all, id) != null) id++;
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("ext", ext.id);
        o.put("at", at);
        o.put("time", describe(at));
        o.put("action", action);
        o.put("args", p.optJSONObject("args") != null ? p.optJSONObject("args") : new JSONObject());
        String title = p.optString("title", "").trim();
        o.put("title", title.isEmpty() ? ext.name : title);
        if (p.optBoolean("quiet", false)) o.put("quiet", true);
        if (p.optBoolean("hidden", false)) o.put("hidden", true);
        all.put(o);
        save(ctx, all);
        schedule(ctx, o);
        return o;
    }

    /** This extension's pending alarms, soonest first. */
    static synchronized JSONArray list(Context ctx, String ext) {
        JSONArray all = load(ctx);
        java.util.List<JSONObject> mine = new java.util.ArrayList<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && ext.equals(o.optString("ext"))) {
                try {
                    o.put("time", describe(o.optLong("at")));
                } catch (Exception ignored) {
                }
                mine.add(o);
            }
        }
        java.util.Collections.sort(mine, (a, b) -> Long.compare(a.optLong("at"), b.optLong("at")));
        return new JSONArray(mine);
    }

    static synchronized JSONObject cancel(Context ctx, String ext, long id) throws Exception {
        JSONArray all = load(ctx);
        JSONArray keep = new JSONArray();
        JSONObject gone = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i);
            if (o.optLong("id") == id && (ext == null || ext.equals(o.optString("ext")))) gone = o;
            else keep.put(o);
        }
        if (gone == null) throw new Exception("there is no such alarm");
        save(ctx, keep);
        alarms(ctx).cancel(fireIntent(ctx, id));
        return gone;
    }

    /** The extension was removed: its alarms go with it. */
    static synchronized void removeAll(Context ctx, String ext) {
        JSONArray all = load(ctx);
        JSONArray keep = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if (ext.equals(o.optString("ext"))) alarms(ctx).cancel(fireIntent(ctx, o.optLong("id")));
            else keep.put(o);
        }
        try {
            save(ctx, keep);
        } catch (Exception ignored) {
        }
    }

    /**
     * Alarms do not outlive a restart of the device or an update of the app: set them again.
     * One that came due meanwhile runs now if it is only a little late, else it is dropped
     * with a note.
     */
    static synchronized void reschedule(Context ctx) {
        JSONArray all = load(ctx);
        long now = System.currentTimeMillis();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            long at = o.optLong("at");
            if (at > now) schedule(ctx, o);
            else if (now - at <= LATE_GRACE_MS) fire(ctx, o.optLong("id"));
            else {
                take(ctx, o.optLong("id"));
                notifyResult(ctx, o, false, "Missed at " + describe(at) + ": the device was off");
            }
        }
    }

    /** "07:00", "2026-11-25T07:00", "2026-11-25 07:00" or epoch ms → epoch ms. */
    static long parseAt(Object at) throws Exception {
        if (at instanceof Number) return ((Number) at).longValue();
        String s = at == null ? "" : String.valueOf(at).trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(?:(\\d{4})-(\\d{1,2})-(\\d{1,2})[T ])?(\\d{1,2})[:.](\\d{2})(?::\\d{2}(?:\\.\\d+)?)?$")
                .matcher(s);
        if (!m.matches()) {
            if (s.matches("^\\d{10,}$")) return Long.parseLong(s);
            throw new Exception("give the time as \"07:00\" or \"2026-11-25T07:00\", not " + JSONObject.quote(s));
        }
        int hour = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        if (hour > 23 || minute > 59) throw new Exception("there is no time " + s);
        Calendar c = Calendar.getInstance();
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        if (m.group(1) != null) {
            c.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)));
        } else if (c.getTimeInMillis() <= System.currentTimeMillis() + 5_000L) {
            c.add(Calendar.DAY_OF_YEAR, 1);
        }
        return c.getTimeInMillis();
    }

    /** "07:00 today", "07:00 tomorrow", "07:00 on 2026-11-27". */
    static String describe(long at) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(at);
        String time = String.format(java.util.Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        Calendar today = Calendar.getInstance();
        Calendar tomorrow = Calendar.getInstance();
        tomorrow.add(Calendar.DAY_OF_YEAR, 1);
        if (sameDay(c, today)) return time + " today";
        if (sameDay(c, tomorrow)) return time + " tomorrow";
        return time + String.format(java.util.Locale.US, " on %04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private static void schedule(Context ctx, JSONObject o) {
        AlarmManager am = alarms(ctx);
        long at = o.optLong("at");
        PendingIntent pi = fireIntent(ctx, o.optLong("id"));
        boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
        if (exact && o.optBoolean("hidden", false)) {
            // Not shown as the next alarm in the status bar (a surprise stays one).
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else if (exact) {
            PendingIntent show = PendingIntent.getActivity(ctx, 0, new Intent(ctx, MainActivity.class),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, show), pi);
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    private static AlarmManager alarms(Context ctx) {
        return ctx.getSystemService(AlarmManager.class);
    }

    private static PendingIntent fireIntent(Context ctx, long id) {
        return PendingIntent.getBroadcast(ctx, requestCode(id),
                new Intent(ctx, AlarmReceiver.class).setAction(ACTION_FIRE).putExtra(EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static int requestCode(long id) {
        return 60_000 + (int) (id % 500_000);
    }

    /** Due: hand it to the service, which may use the network. */
    private static void fire(Context ctx, long id) {
        try {
            ctx.startForegroundService(new Intent(ctx, AlarmService.class).putExtra(EXTRA_ID, id));
        } catch (Exception e) {
            // Android did not let it start (only an exact alarm's broadcast may): say so.
            JSONObject o = take(ctx, id);
            if (o != null) notifyResult(ctx, o, false, "Android did not let the alarm run");
        }
    }

    /** Removes an alarm and returns it (null when it is gone already). */
    private static synchronized JSONObject take(Context ctx, long id) {
        JSONArray all = load(ctx);
        JSONArray keep = new JSONArray();
        JSONObject found = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if (o.optLong("id") == id) found = o;
            else keep.put(o);
        }
        if (found != null) {
            try {
                save(ctx, keep);
            } catch (Exception ignored) {
            }
        }
        return found;
    }

    private static void channel(Context ctx, NotificationManager nm) {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Extension alarms", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Alarms set by extensions (a light coming on at a time, say)");
        nm.createNotificationChannel(ch);
        NotificationChannel running = new NotificationChannel(CHANNEL_RUNNING, "Extension alarms running", NotificationManager.IMPORTANCE_LOW);
        running.setDescription("Shown while an extension's alarm runs");
        running.setSound(null, null);
        nm.createNotificationChannel(running);
    }

    private static void notifyResult(Context ctx, JSONObject o, boolean ok, String message) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channel(ctx, nm);
        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_extension)
                .setContentTitle(ok ? o.optString("title") : o.optString("title") + " failed")
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(requestCode(o.optLong("id")), n);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject find(JSONArray all, long id) {
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && o.optLong("id") == id) return o;
        }
        return null;
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "extension_alarms.json");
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
        if (!tmp.renameTo(f)) throw new Exception("could not save the alarms");
    }

    /** The alarm's broadcast, and the events after which alarms must be set again. */
    public static final class AlarmReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context ctx = context.getApplicationContext();
            if (ACTION_FIRE.equals(intent.getAction())) fire(ctx, intent.getLongExtra(EXTRA_ID, -1));
            else reschedule(ctx);
        }
    }

    /**
     * Runs a due alarm's action with the extension's script, then leaves the outcome as a
     * notification and stops. A short service: an action has 40 seconds at most.
     */
    public static final class AlarmService extends Service {
        private static final int NOTIF_RUNNING = 59_999;
        private final Handler main = new Handler(Looper.getMainLooper());
        private ExtensionRuntime runtime;
        private int running;
        private PowerManager.WakeLock wake;

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            channel(this, nm);
            Notification busy = new Notification.Builder(this, CHANNEL_RUNNING)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle("Alarm")
                    .setContentText("Running…")
                    .setOngoing(true)
                    .build();
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIF_RUNNING, busy, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE);
                } else {
                    startForeground(NOTIF_RUNNING, busy);
                }
            } catch (Exception e) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (wake == null) {
                wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:extalarm");
                wake.acquire(90_000L);
            }
            long id = intent == null ? -1 : intent.getLongExtra(EXTRA_ID, -1);
            JSONObject o = take(this, id);
            if (o == null) {
                finishOne();
                return START_NOT_STICKY;
            }
            running++;
            // The network block for a service started from the background lifts a moment after it starts.
            main.postDelayed(() -> runAlarm(o), 1_500L);
            return START_NOT_STICKY;
        }

        @Override
        public void onTimeout(int startId, int fgsType) {
            // A short service ran out of time: stop rather than be stopped.
            stopSelf();
        }

        private void runAlarm(JSONObject o) {
            ExtensionStore store = new ExtensionStore(getApplicationContext());
            if (runtime == null) runtime = new ExtensionRuntime(getApplicationContext(), store);
            String ext = o.optString("ext");
            if (store.get(ext) == null && store.find(ext) != null) {
                // Turned off by the user: its alarm does nothing (and says nothing).
                android.util.Log.i("InksideExt", ext + " is off: alarm " + o.optLong("id") + " skipped");
                running--;
                finishOne();
                return;
            }
            runtime.run(ext, o.optString("action"), o.optJSONObject("args"), (ok, message, data) -> {
                if (!ok || !o.optBoolean("quiet", false)) {
                    notifyResult(this, o, ok, message != null && !message.isEmpty() ? message : (ok ? "Done" : "Failed"));
                }
                running--;
                finishOne();
            });
        }

        private void finishOne() {
            if (running > 0) return;
            if (runtime != null) runtime.destroy();
            runtime = null;
            if (wake != null && wake.isHeld()) wake.release();
            wake = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }

        @Override
        public void onDestroy() {
            if (runtime != null) runtime.destroy();
            runtime = null;
            if (wake != null && wake.isHeld()) wake.release();
            super.onDestroy();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }
}
