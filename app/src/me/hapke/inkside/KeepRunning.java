package me.hapke.inkside;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps Inkside running while it does something the user asked for with no window in front: a
 * double tap with the pen, the magic button pressed just before the screen went off, an extension's
 * action. Without it Android freezes the app about ten seconds after its last window or broadcast,
 * and in Doze takes its network away; a foreground service (with a wake lock) is spared both.
 *
 * <p>{@link #hold} before the work, {@link Hold#release} after it. The service has a notification
 * of the lowest rank, which Android shows only when the work takes longer than ten seconds.
 */
public final class KeepRunning extends Service {
    private static final String TAG = "InksideBg";
    private static final String CHANNEL = "keep_running";
    private static final int NOTIF = 0x1b7;
    /** Longest one piece of work keeps the device awake, should it never report back. */
    private static final long MAX_MS = 10 * 60_000L;
    /** After the last piece of work: what comes right behind it (the next tap, a player starting) finds it running. */
    private static final long LINGER_MS = 3_000L;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static int holds;
    private static KeepRunning running;
    private static PowerManager.WakeLock wake;
    private static final Runnable stop = KeepRunning::stopIfIdle;

    static final class Hold {
        private final AtomicBoolean over = new AtomicBoolean();
        private final Runnable tooLong = () -> {
            if (!over.get()) Log.w(TAG, "work under way for " + MAX_MS / 60_000 + " min: let go");
            release();
        };

        /** Any thread; more than once does no harm. */
        void release() {
            if (!over.compareAndSet(false, true)) return;
            main.removeCallbacks(tooLong);
            main.post(() -> {
                holds--;
                main.removeCallbacks(stop);
                main.postDelayed(stop, LINGER_MS);
            });
        }
    }

    /** Any thread. */
    static Hold hold(Context ctx) {
        Context app = ctx.getApplicationContext();
        Hold h = new Hold();
        synchronized (KeepRunning.class) {
            if (wake == null) {
                wake = app.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:keep-running");
                wake.setReferenceCounted(false);
            }
            // At once: the device may sleep again before the service is there.
            wake.acquire(MAX_MS + LINGER_MS);
        }
        main.post(() -> {
            holds++;
            main.removeCallbacks(stop);
            if (running == null) {
                try {
                    start(app, new Intent(app, KeepRunning.class));
                } catch (Exception e) {
                    // The work goes on as far as Android lets it.
                    Log.w(TAG, "no service to keep running: " + e);
                }
            }
        });
        main.postDelayed(h.tooLong, MAX_MS);
        return h;
    }

    /**
     * Starts one of the app's foreground services from wherever the app is. Android refuses that
     * to an app with no window that it also saves battery on; an exact alarm (which the app may set)
     * lifts it, so the service then starts by one, about five seconds later.
     *
     * @return true: started now; false: it starts in a few seconds
     */
    static boolean start(Context ctx, Intent service) throws Exception {
        Context app = ctx.getApplicationContext();
        try {
            app.startForegroundService(service);
            return true;
        } catch (IllegalStateException refused) {
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am == null || android.os.Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) throw refused;
            PendingIntent pi = PendingIntent.getForegroundService(app, 0, service,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_ONE_SHOT);
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 100, pi);
            Log.i(TAG, "started by an alarm: " + service.getComponent().getShortClassName());
            return false;
        }
    }

    /** Whether Android spares the app its battery saving (network in Doze, services at any time). */
    static boolean unrestricted(Context ctx) {
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        return pm == null || pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    private static void stopIfIdle() {
        if (holds > 0) return;
        synchronized (KeepRunning.class) {
            if (wake != null && wake.isHeld()) wake.release();
        }
        // Not there yet: it stops itself when it comes (onStartCommand).
        if (running == null) return;
        running.stopForeground(STOP_FOREGROUND_REMOVE);
        running.stopSelf();
        running = null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Finishing in the background", NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("Shown while something you asked for (a double tap with the pen, an extension) takes longer with Inkside closed");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            Notification.Builder b = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_extension)
                    .setContentTitle("Working on it")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true);
            if (android.os.Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF, b.build());
            }
        } catch (Exception e) {
            Log.w(TAG, "no foreground: " + e);
        }
        main.removeCallbacks(stop);
        if (holds <= 0) main.postDelayed(stop, LINGER_MS);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
