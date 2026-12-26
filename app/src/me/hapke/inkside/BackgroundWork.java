package me.hapke.inkside;

import android.app.ActivityManager;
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
import android.util.Log;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps Inkside at work while a chat message it sent is still being answered on the computer,
 * so the app can be closed right after asking (in voice mode too). A foreground service with
 * a quiet notification: the process stays awake (not frozen as a cached app), follows each
 * running chat on a link of its own, and runs the extension actions the agent asks for in it
 * ({@link ExtensionCalls}, which also works with no window open). When a reply comes and no
 * Inkside window is in front, it says so in a notification; the chat has it when the app opens.
 *
 * Started from {@link BridgeClient} when a message goes out (the app is in front then, as
 * Android wants for starting a foreground service). Ends once nothing it follows is running.
 */
public final class BackgroundWork extends Service {
    private static final String TAG = "InksideBg";
    private static final String CHANNEL = "background_work";
    private static final String CHANNEL_DONE = "background_replies";
    private static final int NOTIF_ON = 0x1b6;
    private static final String EXTRA_URL = "url";
    private static final String EXTRA_TOKEN = "token";
    private static final String EXTRA_CHAT = "chat";
    /** The computer only knows of the chat a moment after the message went out. */
    private static final long FIRST_FOLLOW_MS = 2_500L;
    private static final long RETRY_MS = 5_000L;
    /** A chat the computer says nothing of this many times in a row is not running there. */
    private static final int MAX_IDLE = 6;
    /** A link down this long in a row: given up (the app catches up when it opens). */
    private static final long GIVE_UP_MS = 10 * 60_000L;
    /** Longest a single request keeps the device awake. */
    private static final long MAX_MS = 60 * 60_000L;
    /** After the last reply: an extension call that came with it still finishes. */
    private static final long LINGER_MS = 20_000L;

    private static Context app;

    /** Main-thread state of the running service. */
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Follow> following = new HashMap<>();
    private final Map<String, BridgeClient> links = new HashMap<>();
    private PowerManager.WakeLock wake;
    private final Runnable stop = this::stopIfIdle;
    private final Runnable cap = () -> {
        Log.w(TAG, "running for an hour: let go");
        following.clear();
        stopIfIdle();
    };

    static void init(Context ctx) {
        if (app != null || ctx == null) return;
        try {
            app = ctx.getApplicationContext();
        } catch (RuntimeException notYet) {
            // Before attach(): a later call sets it.
        }
    }

    /**
     * A message went out to the computer at {@code baseUrl} in chat {@code chatId}: follow it
     * until it is answered, whether or not the app stays open. Any thread.
     */
    static void messageSent(String baseUrl, String token, String chatId) {
        final Context ctx = app;
        if (ctx == null || baseUrl == null || baseUrl.isEmpty() || chatId == null || chatId.isEmpty()) return;
        try {
            Intent i = new Intent(ctx, BackgroundWork.class)
                    .putExtra(EXTRA_URL, baseUrl)
                    .putExtra(EXTRA_TOKEN, token == null ? "" : token)
                    .putExtra(EXTRA_CHAT, chatId);
            ctx.startForegroundService(i);
        } catch (Exception e) {
            // Not allowed from where it was asked (the app in the background): the chat still
            // runs on the computer, the app collects it when it opens.
            Log.w(TAG, "could not start: " + e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        init(this);
        ExtensionCalls.init(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Foreground first, whatever comes: a started foreground service must say so in time.
        goForeground();
        if (intent == null) {
            // Restarted after the process died: what it followed is gone with it.
            main.post(this::stopIfIdle);
            return START_NOT_STICKY;
        }
        String url = intent.getStringExtra(EXTRA_URL);
        String token = intent.getStringExtra(EXTRA_TOKEN);
        String chat = intent.getStringExtra(EXTRA_CHAT);
        if (url == null || chat == null) {
            main.post(this::stopIfIdle);
            return START_NOT_STICKY;
        }
        main.removeCallbacks(stop);
        if (wake == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:background-work");
                wake.setReferenceCounted(false);
            }
        }
        if (wake != null) wake.acquire(MAX_MS);
        main.removeCallbacks(cap);
        main.postDelayed(cap, MAX_MS);
        String key = url + "\n" + chat;
        Follow f = following.get(key);
        if (f == null) {
            f = new Follow(link(url, token), chat, key);
            following.put(key, f);
        }
        f.restart();
        return START_NOT_STICKY;
    }

    private void goForeground() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Working in the background",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Shown while a request is still being answered, so Inkside can be closed meanwhile");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_chat)
                    .setContentTitle("Working on your request")
                    .setContentText("Inkside can be closed; it finishes in the background")
                    .setContentIntent(openApp())
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ON, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ON, n);
            }
        } catch (Exception e) {
            Log.w(TAG, "no foreground: " + e);
        }
    }

    /** One link per computer, with this device's name so its extension calls come down it. */
    private BridgeClient link(String url, String token) {
        String key = url + "\n" + token;
        BridgeClient b = links.get(key);
        if (b != null) return b;
        b = new BridgeClient(url);
        b.setToken(token);
        try {
            b.deviceId = new ExtensionStore(getApplicationContext()).deviceId();
        } catch (Exception ignored) {
        }
        links.put(key, b);
        // The push channel too: an action the agent asks for comes down it as well as down the
        // chat (whichever arrives first runs, once).
        final BridgeClient link = b;
        b.startEvents(new BridgeClient.EventsListener() {
            @Override
            public void onCanvasBatch(String batchId, org.json.JSONArray commands) {
                // Drawing on the canvas needs the app's window: the app does it when open.
            }

            @Override
            public void onEventsError(String message) {
            }

            @Override
            public void onExtensionCall(JSONObject call) {
                ExtensionCalls.handle(call, link);
            }
        });
        return b;
    }

    /** A chat followed until the computer has answered it. */
    private final class Follow {
        final BridgeClient bridge;
        final String chatId;
        final String key;
        /** Bumped on each new attempt: an older stream's late word is ignored. */
        int attempt;
        int idle;
        long downSince;
        boolean sawRunning;

        Follow(BridgeClient bridge, String chatId, String key) {
            this.bridge = bridge;
            this.chatId = chatId;
            this.key = key;
        }

        /** A (new) message in this chat: follow from the start again. */
        void restart() {
            idle = 0;
            downSince = 0;
            sawRunning = false;
            schedule(FIRST_FOLLOW_MS);
        }

        void schedule(long delay) {
            final int mine = ++attempt;
            main.postDelayed(() -> {
                if (mine != attempt || following.get(key) != this) return;
                bridge.chatFollow(chatId, listenerFor(mine));
            }, delay);
        }

        /** This attempt's view of the stream. */
        BridgeClient.ChatStreamListener listenerFor(int mine) {
            return new BridgeClient.ChatStreamListener() {
                @Override
                public boolean onSnapshot(JSONObject s) {
                    if (mine != attempt) return true;
                    String status = s.optString("status", "");
                    if ("running".equals(status)) {
                        sawRunning = true;
                        idle = 0;
                        downSince = 0;
                    }
                    return true;
                }

                @Override
                public void onStatus(String message) {
                }

                @Override
                public void onDelta(String text) {
                }

                @Override
                public void onDone(BridgeClient.ChatResult r) {
                    if (mine != attempt) return;
                    Follow.this.onDone(r);
                }

                @Override
                public void onError(String message) {
                    if (mine != attempt) return;
                    Follow.this.onError(message);
                }

                @Override
                public void onConnectionLost(String message) {
                    if (mine != attempt) return;
                    Follow.this.onConnectionLost(message);
                }
            };
        }

        void onDone(BridgeClient.ChatResult r) {
            // The computer had nothing (yet) under this chat: it may not have started it.
            if (!sawRunning && "idle".equals(r.status)) {
                notYet();
                return;
            }
            finish();
            boolean failed = r.error != null && !r.error.isEmpty();
            if ("cancelled".equals(r.status)) return; // the user stopped it
            tell(failed ? "Your request failed" : "Reply ready", failed ? r.error : r.text);
        }

        void onError(String message) {
            // The computer said no (not a dropped link): nothing more will come.
            finish();
            tell("Your request failed", message);
        }

        void onConnectionLost(String message) {
            // A follow of a chat the computer does not have ends without a result too.
            if (!sawRunning) {
                notYet();
                return;
            }
            long now = System.currentTimeMillis();
            if (downSince == 0) downSince = now;
            if (now - downSince > GIVE_UP_MS) {
                Log.w(TAG, chatId + ": link down too long, the app catches up when it opens");
                finish();
                return;
            }
            schedule(RETRY_MS);
        }

        private void notYet() {
            if (++idle >= MAX_IDLE) {
                finish();
                return;
            }
            schedule(RETRY_MS);
        }

        private void finish() {
            attempt++;
            if (following.get(key) == this) following.remove(key);
            main.removeCallbacks(stop);
            main.postDelayed(stop, LINGER_MS);
        }
    }

    /** Ends the service once nothing is followed. */
    private void stopIfIdle() {
        if (!following.isEmpty()) return;
        for (BridgeClient b : links.values()) b.shutdown();
        links.clear();
        main.removeCallbacks(cap);
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    /** The outcome, as a notification, unless an Inkside window is in front (it shows it there). */
    private void tell(String title, String text) {
        if (inFront()) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL_DONE, "Replies finished in the background",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("A reply that came while Inkside was closed");
            nm.createNotificationChannel(ch);
            String body = plain(text);
            Notification n = new Notification.Builder(this, CHANNEL_DONE)
                    .setSmallIcon(R.drawable.ic_chat)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setContentIntent(openApp())
                    .setAutoCancel(true)
                    .build();
            nm.notify(CHANNEL_DONE.hashCode() ^ (int) (System.currentTimeMillis() & 0xffff), n);
        } catch (Exception ignored) {
            // No permission for notifications: the chat has the reply when the app opens.
        }
    }

    /** Whether one of the app's windows is in front (then it shows the reply itself). */
    private static boolean inFront() {
        ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(me);
        return me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    /** A reply for a notification: Markdown marks out, at most a few lines' worth. */
    static String plain(String text) {
        if (text == null) return "";
        String t = text.replaceAll("(?m)^#{1,6}\\s*", "")
                .replaceAll("\\*\\*|__|`", "")
                .replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        return t.length() > 600 ? t.substring(0, 600).trim() + "…" : t;
    }

    private PendingIntent openApp() {
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open == null) open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        for (BridgeClient b : links.values()) b.shutdown();
        links.clear();
        following.clear();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
