package me.hapke.inkside;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * This device lends its microphone ({@link LentMic}): it listens on the computer's /mic/listen
 * stream and records when another device dictates with it, then uploads the clip for
 * transcription. A foreground service of type microphone, started while the app is in front,
 * so it may record with the screen off; its notification says it lends, and for whom it is
 * recording right now, with a Stop button.
 */
public final class LentMicService extends Service {
    static final String ACTION_STOP = "me.hapke.inkside.LENT_MIC_STOP";
    private static final String CHANNEL = "lent_mic";
    private static final int NOTIF = 59_731;
    /** Longest recording; the computer ends a session at 10 minutes anyway. */
    private static final long MAX_RECORD_MS = 10 * 60_000L;
    private static final long LEVEL_EVERY_MS = 200L;

    /** Whether the service is up (read by {@link LentMic#resumeIfWanted}). */
    static volatile boolean running;

    private volatile boolean wanted;
    private Thread listener;
    private volatile HttpURLConnection listenConn;
    private BridgeClient bridge;
    /** Recording, upload, levels: one thread, in order. */
    private HandlerThread workThread;
    private Handler work;

    // Touched on the work thread only.
    private MediaRecorder recorder;
    private String session;
    private String forWhom;
    private File clip;
    private long startedAt;
    private boolean levelInFlight;
    private PowerManager.WakeLock wake;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            LentMic.setLending(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF, notification(null));
            }
        } catch (Exception e) {
            // Started from the background, or no microphone access: lend again from the app.
            android.util.Log.w("LentMic", "cannot lend: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        if (bridge == null) bridge = LentMic.bridge(this);
        if (bridge == null) {
            LentMic.setLending(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (workThread == null) {
            workThread = new HandlerThread("cc-lent-mic");
            workThread.start();
            work = new Handler(workThread.getLooper());
        }
        if (!wanted) {
            wanted = true;
            listener = new Thread(this::listenLoop, "cc-lent-mic-listen");
            listener.start();
        }
        // Not sticky: a microphone service restarted from the background may not record.
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        wanted = false;
        HttpURLConnection c = listenConn;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
        if (listener != null) listener.interrupt();
        if (work != null) {
            work.post(() -> dropRecording(false));
            workThread.quitSafely();
        }
        super.onDestroy();
    }

    // ---- the computer's stream ----

    private void listenLoop() {
        long backoff = 2_000L;
        String name = LentMic.deviceName(this);
        while (wanted) {
            HttpURLConnection c = null;
            try {
                c = bridge.openMicListen(name);
                listenConn = c;
                BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                String event = "message";
                StringBuilder data = new StringBuilder();
                String line;
                while (wanted && (line = br.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (data.length() > 0) dispatch(event, data.toString());
                        event = "message";
                        data.setLength(0);
                        continue;
                    }
                    if (line.startsWith(":")) continue;
                    if (line.startsWith("event:")) event = line.substring(6).trim();
                    else if (line.startsWith("data:")) data.append(line.substring(5).trim());
                }
            } catch (Exception e) {
                if (wanted) android.util.Log.i("LentMic", "stream: " + e.getMessage());
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                }
                listenConn = null;
            }
            if (!wanted) break;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ie) {
                break;
            }
            backoff = Math.min(30_000L, backoff * 2);
        }
    }

    private void dispatch(String event, String json) {
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (Exception e) {
            return;
        }
        if ("hello".equals(event)) {
            // A new stream: whatever was recording belonged to the old one (the computer failed it).
            work.post(() -> dropRecording(false));
            return;
        }
        if (!"mic".equals(event)) return;
        String action = o.optString("action", "");
        String id = o.optString("session", "");
        if (id.isEmpty()) return;
        switch (action) {
            case "start":
                String from = o.optString("from", "");
                work.post(() -> startRecording(id, from));
                break;
            case "stop":
                work.post(() -> finishRecording(id));
                break;
            case "cancel":
                work.post(() -> {
                    if (id.equals(session)) dropRecording(true);
                });
                break;
            default:
                break;
        }
    }

    // ---- recording (work thread) ----

    private void startRecording(String id, String from) {
        if (recorder != null) {
            ack(id, false, "the microphone is already recording");
            return;
        }
        // Awake before anything else: a phone asleep in deep sleep took 6 s to get the recorder going.
        if (wake == null) {
            wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:lentmic");
            wake.setReferenceCounted(false);
        }
        wake.acquire(MAX_RECORD_MS + 60_000L);
        try {
            clip = new File(getCacheDir(), "lent-mic.m4a");
            MediaRecorder r = new MediaRecorder(this);
            // Same as the app's own dictation (Dictation): what the speech model gets is the same.
            r.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(16000);
            r.setAudioChannels(1);
            r.setAudioEncodingBitRate(64000);
            r.setOutputFile(clip.getAbsolutePath());
            r.prepare();
            Dictation.playRecordStartTone();
            r.start();
            recorder = r;
        } catch (Exception e) {
            recorder = null;
            if (wake.isHeld()) wake.release();
            ack(id, false, "could not record: " + e.getMessage());
            return;
        }
        session = id;
        forWhom = from;
        startedAt = System.currentTimeMillis();
        notifyState();
        ack(id, true, null);
        work.postDelayed(levelPoll, LEVEL_EVERY_MS);
        work.postDelayed(tooLong, MAX_RECORD_MS);
    }

    private final Runnable levelPoll = new Runnable() {
        @Override
        public void run() {
            MediaRecorder r = recorder;
            String id = session;
            if (r == null || id == null) return;
            float level = 0f;
            try {
                level = (float) Math.min(1.0, Math.sqrt(r.getMaxAmplitude() / 12000.0));
            } catch (RuntimeException ignored) {
            }
            if (!levelInFlight) {
                levelInFlight = true;
                final float v = level;
                // Off the work thread: a slow network never holds up stop.
                new Thread(() -> {
                    try {
                        bridge.micLevelSync(id, v);
                    } catch (Exception ignored) {
                    } finally {
                        work.post(() -> levelInFlight = false);
                    }
                }, "cc-lent-mic-level").start();
            }
            work.postDelayed(this, LEVEL_EVERY_MS);
        }
    };

    private final Runnable tooLong = () -> {
        if (session != null) finishRecording(session);
    };

    /** Stop and send the clip for transcription. */
    private void finishRecording(String id) {
        if (recorder == null || !id.equals(session)) return;
        MediaRecorder r = recorder;
        recorder = null;
        session = null;
        work.removeCallbacks(levelPoll);
        work.removeCallbacks(tooLong);
        boolean ok = true;
        try {
            r.stop();
        } catch (RuntimeException e) {
            ok = false; // stopped right after it started: nothing captured
        } finally {
            r.release();
        }
        byte[] audio = ok && clip != null ? Documents.readCacheFile(clip) : null;
        try {
            bridge.micAudioSync(id, audio == null ? new byte[0] : audio, "audio/mp4");
        } catch (Exception e) {
            android.util.Log.w("LentMic", "upload failed: " + e.getMessage());
        }
        if (clip != null) clip.delete();
        idle();
    }

    /** Stop without sending anything. */
    private void dropRecording(boolean notifyIdle) {
        work.removeCallbacks(levelPoll);
        work.removeCallbacks(tooLong);
        MediaRecorder r = recorder;
        recorder = null;
        session = null;
        if (r != null) {
            try {
                r.stop();
            } catch (RuntimeException ignored) {
            }
            r.release();
        }
        if (clip != null) clip.delete();
        if (notifyIdle && wanted) idle();
        else if (wake != null && wake.isHeld()) wake.release();
    }

    private void idle() {
        forWhom = null;
        if (wake != null && wake.isHeld()) wake.release();
        if (wanted) notifyState();
    }

    private void ack(String id, boolean ok, String error) {
        try {
            bridge.micAckSync(id, ok, error);
        } catch (Exception e) {
            // The computer forgot the session (it timed out): drop what was started for it.
            if (ok && id.equals(session)) dropRecording(true);
        }
    }

    // ---- notification ----

    private void notifyState() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            nm.notify(NOTIF, notification(recorder != null ? forWhom : null));
        } catch (Exception ignored) {
        }
    }

    private Notification notification(String recordingFor) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Lent microphone",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("While your other devices can dictate with this microphone");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent stop = new Intent(this, LentMicService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        boolean rec = recordingFor != null;
        String who = recordingFor == null || recordingFor.isEmpty() ? "another device" : recordingFor;
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(rec ? "Recording for " + who : "Microphone lent")
                .setContentText(rec ? "Speak now; it stops on " + who + "."
                        : "Your other devices can dictate with this microphone.")
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "Stop lending", stopPi).build())
                .build();
    }
}
