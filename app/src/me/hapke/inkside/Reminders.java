package me.hapke.inkside;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reminders for extensions whose manifest asks for "reminders" ({@code inkside.reminders} in
 * their script): a notification with one button. Until that button is pressed it comes back
 * every so often, also after it was swiped away, after a restart of the device and while
 * the app is closed, which is why this lives in the app and not in the extension's script.
 */
final class Reminders {
    private static final String CHANNEL = "extension_reminders";
    static final String ACTION_DONE = "me.hapke.inkside.REMINDER_DONE";
    static final String ACTION_REMIND = "me.hapke.inkside.REMINDER_REMIND";
    static final String EXTRA_ID = "id";
    /** Finished ones kept for the extension to list. */
    private static final int KEEP_DONE = 40;

    private Reminders() {}

    /**
     * {title, text?, repeatMinutes?, button?, ref?} → the reminder as {id, title, text, created,
     * repeatMinutes, next, done, ref}. {@code ref}: the extension's own note of where it came from
     * (a file, say), kept and given back as it is. Shown at once, then again every {@code repeatMinutes}
     * (300 unless given) until its button ("Done" unless given) is pressed.
     */
    static synchronized JSONObject add(Context ctx, String ext, JSONObject r) throws Exception {
        String title = r.optString("title", "").trim();
        if (title.isEmpty()) throw new Exception("the reminder needs a title");
        long now = System.currentTimeMillis();
        JSONArray all = load(ctx);
        long id = now;
        while (find(all, id) != null) id++;
        int every = Math.max(1, r.optInt("repeatMinutes", 300));
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("ext", ext);
        o.put("title", title);
        o.put("text", r.optString("text", "").trim());
        o.put("button", r.optString("button", "").trim().isEmpty() ? "Done" : r.optString("button").trim());
        o.put("created", now);
        o.put("repeatMinutes", every);
        o.put("next", now + every * 60_000L);
        o.put("done", false);
        String ref = r.optString("ref", "").trim();
        if (!ref.isEmpty()) o.put("ref", ref.length() > 500 ? ref.substring(0, 500) : ref);
        all.put(o);
        save(ctx, all);
        show(ctx, o);
        schedule(ctx, o);
        return o;
    }

    /** This extension's reminders, the open ones first, each newest first. */
    static synchronized JSONArray list(Context ctx, String ext) throws Exception {
        JSONArray all = load(ctx);
        JSONArray out = new JSONArray();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = all.length() - 1; i >= 0; i--) {
                JSONObject o = all.getJSONObject(i);
                if (ext.equals(o.optString("ext")) && o.optBoolean("done") == (pass == 1)) out.put(o);
            }
        }
        return out;
    }

    /** Ticks one off: its notification goes and it stops coming back. */
    static synchronized JSONObject done(Context ctx, String ext, long id) throws Exception {
        JSONArray all = load(ctx);
        JSONObject o = find(all, id);
        if (o == null || (ext != null && !ext.equals(o.optString("ext")))) throw new Exception("there is no such reminder");
        o.put("done", true);
        o.put("doneAt", System.currentTimeMillis());
        save(ctx, prune(all));
        silence(ctx, id);
        return o;
    }

    static synchronized JSONObject remove(Context ctx, String ext, long id) throws Exception {
        JSONArray all = load(ctx);
        JSONArray keep = new JSONArray();
        JSONObject gone = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i);
            if (o.optLong("id") == id && ext.equals(o.optString("ext"))) gone = o;
            else keep.put(o);
        }
        if (gone == null) throw new Exception("there is no such reminder");
        save(ctx, keep);
        silence(ctx, id);
        return gone;
    }

    /** The extension was removed: what it left open goes with it. */
    static synchronized void removeAll(Context ctx, String ext) {
        try {
            JSONArray all = load(ctx);
            JSONArray keep = new JSONArray();
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.getJSONObject(i);
                if (ext.equals(o.optString("ext"))) silence(ctx, o.optLong("id"));
                else keep.put(o);
            }
            save(ctx, keep);
        } catch (Exception ignored) {
        }
    }

    /**
     * Alarms do not outlive a restart of the device or an update of the app: set them
     * again. What became due meanwhile is shown right away.
     */
    static synchronized void reschedule(Context ctx) {
        try {
            JSONArray all = load(ctx);
            long now = System.currentTimeMillis();
            boolean changed = false;
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.getJSONObject(i);
                if (o.optBoolean("done")) continue;
                if (o.optLong("next") <= now) {
                    o.put("next", now + o.optInt("repeatMinutes", 300) * 60_000L);
                    show(ctx, o);
                    changed = true;
                }
                schedule(ctx, o);
            }
            if (changed) save(ctx, all);
        } catch (Exception ignored) {
        }
    }

    /** The time is up: show it again, and again after the same time. */
    private static synchronized void remind(Context ctx, long id) {
        try {
            JSONArray all = load(ctx);
            JSONObject o = find(all, id);
            if (o == null || o.optBoolean("done")) return;
            o.put("next", System.currentTimeMillis() + o.optInt("repeatMinutes", 300) * 60_000L);
            save(ctx, all);
            show(ctx, o);
            schedule(ctx, o);
        } catch (Exception ignored) {
        }
    }

    private static void schedule(Context ctx, JSONObject o) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        if (am != null) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, o.optLong("next"), remindIntent(ctx, o.optLong("id")));
    }

    private static void silence(Context ctx, long id) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(notificationId(id));
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        if (am != null) am.cancel(remindIntent(ctx, id));
    }

    private static PendingIntent remindIntent(Context ctx, long id) {
        return PendingIntent.getBroadcast(ctx, notificationId(id),
                new Intent(ctx, RemindersReceiver.class).setAction(ACTION_REMIND).putExtra(EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void show(Context ctx, JSONObject o) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Reminders from extensions (to-dos and the like); they come back until done");
        nm.createNotificationChannel(ch);
        long id = o.optLong("id");
        PendingIntent done = PendingIntent.getBroadcast(ctx, notificationId(id) + 1,
                new Intent(ctx, RemindersReceiver.class).setAction(ACTION_DONE).putExtra(EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(ctx, notificationId(id),
                new Intent(ctx, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String title = o.optString("title", "");
        String text = o.optString("text", "");
        Notification.Builder b = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_check)
                .setContentTitle(title)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, o.optString("button", "Done"), done).build())
                .setCategory(Notification.CATEGORY_REMINDER)
                .setWhen(o.optLong("created"))
                .setShowWhen(true);
        if (!text.isEmpty()) b.setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        try {
            nm.notify(notificationId(id), b.build());
        } catch (Exception ignored) {
            // Notifications switched off for the app: the reminder stays in the list.
        }
    }

    /** Two ids apart, so the Done intent (id + 1) never meets another reminder's. */
    private static int notificationId(long id) {
        return 20_000 + (int) ((id / 500) % 500_000) * 2;
    }

    private static JSONObject find(JSONArray all, long id) {
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && o.optLong("id") == id) return o;
        }
        return null;
    }

    /** Drops the oldest finished ones beyond {@link #KEEP_DONE}. */
    private static JSONArray prune(JSONArray all) throws Exception {
        int done = 0;
        for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).optBoolean("done")) done++;
        if (done <= KEEP_DONE) return all;
        JSONArray keep = new JSONArray();
        int drop = done - KEEP_DONE;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i);
            if (o.optBoolean("done") && drop > 0) drop--;
            else keep.put(o);
        }
        return keep;
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "extension_reminders.json");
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
        if (!tmp.renameTo(f)) throw new Exception("could not save the reminders");
    }

    /** The reminder's button, its alarm, and the events after which alarms must be set again. */
    public static final class RemindersReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Context ctx = context.getApplicationContext();
            String action = intent.getAction();
            long id = intent.getLongExtra(EXTRA_ID, -1);
            if (ACTION_DONE.equals(action)) {
                try {
                    done(ctx, null, id);
                } catch (Exception ignored) {
                    silence(ctx, id);
                }
            } else if (ACTION_REMIND.equals(action)) {
                remind(ctx, id);
            } else {
                reschedule(ctx);
            }
        }
    }
}
