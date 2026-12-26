package me.hapke.inkside;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import org.json.JSONObject;
import java.io.File;

/**
 * Extensions' sound (permission {@code sound}): {@code inkside.sound.play} plays a sound file the
 * extension's package brought along (its {@code sounds/} folder), on and on when asked to loop,
 * also with the app closed and the screen off; {@code inkside.sound.stop} ends it. One sound at
 * a time for the whole app: a new one takes the place of the one playing.
 *
 * It plays in a media foreground service with a notification and a Stop button. Another app
 * taking the audio for good (music, a video) ends it; a call or a short sound pauses it, and it
 * goes on afterwards.
 *
 * Instead of a file of the package it can play an https {@code url} on one of the manifest's
 * hosts (a recording that lives online, say a guided meditation): the service first loads it
 * whole into the app's cache (a few recent ones are kept), so a weak network does not break it
 * off halfway. {@code gap: {at, ms}} puts a silence of {@code ms} into it at {@code at} (both
 * milliseconds): a recording stretched to a longer session, the pause where its speaker leaves
 * you alone made longer.
 *
 * {@code before} / {@code after} name sounds of the package played once right before and right
 * after it (a meditation's bell at the start and at the end), and {@code silence: ms} instead of a
 * file or url makes the sound itself that much silence (a timed sit between two bells).
 */
final class ExtensionSound {
    private static final String TAG = "InksideSound";
    private static final String ACTION_PLAY = "me.hapke.inkside.sound.PLAY";
    private static final String ACTION_STOP = "me.hapke.inkside.sound.STOP";
    private static final String[] KINDS = {".mp3", ".ogg", ".opus", ".m4a", ".aac", ".wav", ".flac"};

    /** What plays now; null when nothing does. Only touched on the main thread. */
    static final class Playing {
        final String extId, extName, file, title;
        final boolean loop;
        final float volume;
        final long since;
        /** A silence of gapMs put in at gapAt (ms into the sound); gapMs 0 = none. */
        final long gapAt, gapMs;
        /** Still being loaded (a url), not yet playing. */
        volatile boolean loading;
        /** Package sounds played once before and after it (paths; null = none). */
        String before, after;
        /** The sound is this much silence (no file); 0 = it is a file. */
        long silenceMs;

        Playing(String extId, String extName, String file, String title, boolean loop, float volume) {
            this(extId, extName, file, title, loop, volume, 0, 0);
        }

        Playing(String extId, String extName, String file, String title, boolean loop, float volume, long gapAt, long gapMs) {
            this.extId = extId;
            this.extName = extName;
            this.file = file;
            this.title = title;
            this.loop = loop;
            this.volume = volume;
            this.gapAt = gapAt;
            this.gapMs = gapMs;
            this.since = System.currentTimeMillis();
        }
    }

    /** Longest silence put into a sound: a 3-hour session at most. */
    static final long MAX_GAP_MS = 3 * 60 * 60 * 1000L;
    /** Largest sound loaded from a url. */
    static final long MAX_URL_BYTES = 200L * 1024 * 1024;
    /** How many loaded sounds the cache keeps. */
    static final int CACHE_KEEP = 4;

    private static volatile Playing now;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private ExtensionSound() {}

    /** Is a sound of this extension playing (or paused for a call)? */
    static boolean playing(String extId) {
        Playing p = now;
        return p != null && p.extId.equals(extId);
    }

    /** The extension whose sound plays, or null. */
    static String playing() {
        Playing p = now;
        return p == null ? null : p.extId;
    }

    /** The sound file {@code name} of the extension, or why not. */
    static File soundFile(ExtensionStore.Ext ext, String name) throws Exception {
        if (name == null || name.isEmpty()) throw new Exception("say which sound to play (file)");
        if (name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            throw new Exception("a sound is named by its file name in the package's sounds folder");
        }
        File f = new File(new File(ext.dir, "sounds"), name);
        if (!f.isFile()) throw new Exception("this extension has no sound " + name + " (sounds/ in its package)");
        return f;
    }

    static boolean isSoundName(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.isEmpty() || n.startsWith(".") || n.contains("/") || n.contains("\\")) return false;
        for (String k : KINDS) if (n.endsWith(k)) return true;
        return false;
    }

    /**
     * The https address {@code url} of a sound for {@code ext}, or why not: only to the
     * manifest's hosts, and its path ends in a sound file name.
     */
    static java.net.URL soundUrl(ExtensionStore.Ext ext, JSONObject settings, String url) throws Exception {
        java.net.URL u;
        try {
            u = new java.net.URL(url);
        } catch (Exception e) {
            throw new Exception("not an address: " + url);
        }
        if (!"https".equals(u.getProtocol())) throw new Exception("a sound is loaded over https only");
        if (!ext.allowsHost(u.getHost(), settings)) {
            throw new Exception(u.getHost() + " is not among this extension's hosts (manifest.json)");
        }
        String path = u.getPath();
        if (!isSoundName(path.substring(path.lastIndexOf('/') + 1))) {
            throw new Exception("the address does not end in a sound file (" + String.join(", ", KINDS) + ")");
        }
        return u;
    }

    /** Where the sound at {@code url} is kept once loaded: the cache, named by the address. */
    static File cached(Context ctx, String url) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] h = md.digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 12; i++) sb.append(String.format(java.util.Locale.ROOT, "%02x", h[i]));
        String path = new java.net.URL(url).getPath();
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        String kind = name.substring(name.lastIndexOf('.'));
        return new File(new File(ctx.getCacheDir(), "extension-sounds"), sb + kind);
    }

    /** Shortest and longest {@code silence} played as a sound. */
    static final long MIN_SILENCE_MS = 1000;

    /**
     * {file | url | silence, loop?, title?, volume? 0–1, gap? {at, ms}, before?, after?}
     * → {playing, file, title, loop, loading?}.
     */
    static JSONObject play(Context ctx, ExtensionStore.Ext ext, JSONObject p, JSONObject settings) throws Exception {
        String url = p.optString("url", "").trim();
        String path, file;
        long silence = 0;
        if (p.has("silence") && !p.isNull("silence")) {
            silence = p.optLong("silence", -1);
            if (silence < MIN_SILENCE_MS || silence > MAX_GAP_MS) {
                throw new Exception("silence: milliseconds, " + MIN_SILENCE_MS + " to " + MAX_GAP_MS);
            }
            if (!url.isEmpty() || !p.optString("file", "").isEmpty()) throw new Exception("silence is instead of file or url");
        }
        String before = p.optString("before", "").trim();
        String after = p.optString("after", "").trim();
        String beforePath = before.isEmpty() ? null : soundFile(ext, before).getAbsolutePath();
        String afterPath = after.isEmpty() ? null : soundFile(ext, after).getAbsolutePath();
        if (silence > 0) {
            path = null;
            file = "silence";
        } else if (!url.isEmpty()) {
            java.net.URL u = soundUrl(ext, settings, url);
            path = null;
            file = u.getPath().substring(u.getPath().lastIndexOf('/') + 1);
        } else {
            File f = soundFile(ext, p.optString("file", ""));
            path = f.getAbsolutePath();
            file = f.getName();
        }
        String title = p.optString("title", "").trim();
        if (title.isEmpty()) title = ext.name;
        double vol = p.optDouble("volume", 1.0);
        if (Double.isNaN(vol)) vol = 1.0;
        boolean loop = silence == 0 && p.optBoolean("loop", false);
        long gapAt = 0, gapMs = 0;
        JSONObject gap = p.optJSONObject("gap");
        if (gap != null && !loop && silence == 0) {
            gapAt = gap.optLong("at", -1);
            gapMs = gap.optLong("ms", 0);
            if (gapAt < 0 || gapMs < 0) throw new Exception("gap: at and ms are milliseconds, 0 or more");
            if (gapMs > MAX_GAP_MS) throw new Exception("gap: at most " + (MAX_GAP_MS / 60000) + " minutes of silence");
        }
        Intent i = new Intent(ctx, Player.class).setAction(ACTION_PLAY)
                .putExtra("ext", ext.id).putExtra("name", ext.name)
                .putExtra("file", file)
                .putExtra("title", title).putExtra("loop", loop)
                .putExtra("gapAt", gapAt).putExtra("gapMs", gapMs)
                .putExtra("volume", (float) Math.max(0, Math.min(1, vol)))
                .putExtra("silence", silence);
        if (beforePath != null) i.putExtra("before", beforePath);
        if (afterPath != null) i.putExtra("after", afterPath);
        if (path != null) i.putExtra("path", path);
        else if (silence == 0) i.putExtra("url", url);
        boolean loading = path == null && silence == 0 && !cached(ctx, url).isFile();
        try {
            // With no window and the screen off too; it may take a few seconds then.
            if (!KeepRunning.start(ctx, i)) loading = true;
        } catch (Exception e) {
            Log.w(TAG, "not started: " + e);
            throw new Exception("Android did not let the sound start with Inkside closed: allow Inkside to run in the "
                    + "background (system settings → Apps → Inkside → Battery → Unrestricted)");
        }
        JSONObject out = new JSONObject();
        out.put("playing", true);
        out.put("file", file);
        out.put("title", title);
        out.put("loop", loop);
        if (loading) out.put("loading", true);
        return out;
    }

    /** Ends this extension's sound; {stopped: whether one was playing}. */
    static JSONObject stop(Context ctx, String extId) throws Exception {
        boolean was = playing(extId);
        if (was) {
            Intent i = new Intent(ctx, Player.class).setAction(ACTION_STOP);
            try {
                ctx.getApplicationContext().startService(i);
            } catch (Exception e) {
                // A service that runs can always be reached; if not, nothing plays.
                Log.w(TAG, "stop: " + e);
            }
            now = null;
        }
        return new JSONObject().put("stopped", was);
    }

    /** {playing, file?, title?, loop?, since?} for this extension's sound. */
    static JSONObject status(String extId) throws Exception {
        Playing p = now;
        JSONObject out = new JSONObject();
        boolean mine = p != null && p.extId.equals(extId);
        out.put("playing", mine);
        if (mine) {
            out.put("file", p.file);
            out.put("title", p.title);
            out.put("loop", p.loop);
            out.put("since", p.since);
            if (p.loading) out.put("loading", true);
        }
        return out;
    }

    /** Another app's music pauses, as by a headset's button. */
    static void pauseOthers(AudioManager audio) {
        for (int a : new int[]{android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
            audio.dispatchMediaKeyEvent(new android.view.KeyEvent(a, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE));
        }
    }

    /** The service that plays: foreground (media), a notification with Stop. */
    public static final class Player extends Service {
        private static final String CHANNEL = "extension_sound";
        private static final int NOTIF = 4730;
        private MediaPlayer player;
        private AudioManager audio;
        private AudioFocusRequest focus;
        private boolean pausedForFocus;

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        /** Counts the sounds asked for; a load that finished after a newer one (or Stop) is dropped. */
        private int generation;
        /** In the silence put into the sound (gap): paused on purpose, not for a call. */
        private boolean inGap;
        /** The gap was had (it comes once). */
        private boolean gapDone;
        /** Another app (a call) has the audio for a while. */
        private boolean focusLost;
        /** Keeps the device awake through a silence and a load (the player's own lock lets go when paused). */
        private PowerManager.WakeLock awake;
        private Playing current;
        /** The main sound plays (not the sound before or after it): the gap belongs to it. */
        private boolean inMain;
        /** When the main sound began (SystemClock.elapsedRealtime). */
        private long mainSince;
        private final Runnable gapCheck = this::checkGap;
        private final Runnable gapEnd = this::endGap;
        /** The end of a sound that is silence (SystemClock.elapsedRealtime, which runs on in deep sleep). */
        private long silenceUntil;
        private final Runnable silenceEnd = this::checkSilence;

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            String action = intent != null ? intent.getAction() : null;
            if (!ACTION_PLAY.equals(action)) {
                // Stop (the extension, the notification's button) or a restart after the process died.
                goForeground(null);
                end();
                return START_NOT_STICKY;
            }
            Playing p = new Playing(intent.getStringExtra("ext"), intent.getStringExtra("name"),
                    intent.getStringExtra("file"), intent.getStringExtra("title"),
                    intent.getBooleanExtra("loop", false), intent.getFloatExtra("volume", 1f),
                    intent.getLongExtra("gapAt", 0), intent.getLongExtra("gapMs", 0));
            p.before = intent.getStringExtra("before");
            p.after = intent.getStringExtra("after");
            p.silenceMs = intent.getLongExtra("silence", 0);
            release();
            int gen = ++generation;
            current = p;
            now = p;
            String path = intent.getStringExtra("path");
            String url = intent.getStringExtra("url");
            if (p.silenceMs > 0) {
                goForeground(p);
                begin(p, null);
                return START_NOT_STICKY;
            }
            if (path == null && url != null) {
                File f;
                try {
                    f = cached(this, url);
                } catch (Exception e) {
                    Log.w(TAG, "no cache file for " + url + ": " + e);
                    goForeground(p);
                    end();
                    return START_NOT_STICKY;
                }
                if (!f.isFile()) {
                    p.loading = true;
                    goForeground(p);
                    hold(10 * 60 * 1000L);
                    new Thread(() -> {
                        boolean ok = load(url, f);
                        main.post(() -> {
                            if (gen != generation) return;
                            p.loading = false;
                            letGo();
                            if (!ok) {
                                end();
                                return;
                            }
                            goForeground(p);
                            begin(p, f.getAbsolutePath());
                        });
                    }, "extension-sound-load").start();
                    return START_NOT_STICKY;
                }
                f.setLastModified(System.currentTimeMillis());
                path = f.getAbsolutePath();
            }
            goForeground(p);
            if (path == null) {
                end();
                return START_NOT_STICKY;
            }
            begin(p, path);
            return START_NOT_STICKY;
        }

        /** The sound before (if any), then the main one ({@code path}; null: silence), then the one after. */
        private void begin(Playing p, String path) {
            if (p.before != null) start(p, p.before, false, () -> startMain(p, path));
            else startMain(p, path);
        }

        private void startMain(Playing p, String path) {
            if (current != p) return;
            inMain = true;
            mainSince = android.os.SystemClock.elapsedRealtime();
            if (p.silenceMs > 0) {
                releasePlayer();
                hold(p.silenceMs + 60_000);
                silenceUntil = android.os.SystemClock.elapsedRealtime() + p.silenceMs;
                checkSilence();
                Log.i(TAG, p.extId + " plays " + p.silenceMs / 1000 + " s of silence");
                return;
            }
            start(p, path, true, () -> afterMain(p));
        }

        /** Looked at every 30 s at most: a handler's delay stands still while the device sleeps after all. */
        private void checkSilence() {
            long left = silenceUntil - android.os.SystemClock.elapsedRealtime();
            if (left > 0) {
                main.postDelayed(silenceEnd, Math.min(left, 30_000));
                return;
            }
            // Awake until the sound after it plays (the player then has a lock of its own): let go
            // before that, a sleeping phone was suspended in between and the bell came 11 s late.
            Playing p = current;
            if (p != null) afterMain(p);
            letGo();
        }

        private void afterMain(Playing p) {
            if (current != p) return;
            inMain = false;
            if (p.after != null) start(p, p.after, false, this::end);
            else end();
        }

        /**
         * Plays {@code path} for {@code p}: the main sound ({@code isMain}, with its gap and loop) or
         * the one before or after it; {@code done} when it has played to its end.
         */
        private void start(Playing p, String path, boolean isMain, Runnable done) {
            releasePlayer();
            try {
                MediaPlayer mp = new MediaPlayer();
                mp.setAudioAttributes(attributes());
                mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
                mp.setDataSource(path);
                boolean loop = isMain && p.loop;
                mp.setLooping(loop);
                mp.setVolume(p.volume, p.volume);
                mp.setOnCompletionListener(m -> {
                    if (!loop && player == m) done.run();
                });
                mp.setOnErrorListener((m, what, extra) -> {
                    Log.w(TAG, "player error " + what + "/" + extra);
                    // A bell before or after that fails is left out; the main sound failing ends it.
                    if (player != m) return true;
                    if (isMain) end();
                    else done.run();
                    return true;
                });
                mp.prepare();
                player = mp;
                if (focus == null ? !takeFocus() : focusLost) {
                    // A call is on: it starts once the call is over.
                    pausedForFocus = true;
                    focusLost = true;
                    return;
                }
                mp.start();
                recount();
                scheduleGap();
                Log.i(TAG, p.extId + " plays " + (isMain ? p.file : new File(path).getName()) + (loop ? " (loop)" : "")
                        + (isMain && p.gapMs > 0 ? " (silence of " + p.gapMs / 1000 + " s at " + p.gapAt / 1000 + " s)" : ""));
            } catch (Exception e) {
                Log.w(TAG, "could not play " + path + ": " + e);
                if (isMain) end();
                else done.run();
            }
        }

        /** Loads {@code url} into {@code f} (whole, or not at all); false when it failed. */
        private static boolean load(String url, File f) {
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
            File part = new File(dir, f.getName() + ".part");
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                // A redirect could lead off the allowed hosts.
                c.setInstanceFollowRedirects(false);
                int status = c.getResponseCode();
                if (status != 200) throw new Exception("HTTP " + status);
                long total = 0;
                try (java.io.InputStream in = c.getInputStream();
                     java.io.OutputStream out = new java.io.FileOutputStream(part)) {
                    byte[] buf = new byte[64 * 1024];
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > MAX_URL_BYTES) throw new Exception("larger than " + (MAX_URL_BYTES >> 20) + " MB");
                        out.write(buf, 0, n);
                    }
                }
                long want = c.getContentLengthLong();
                if (want > 0 && want != total) throw new Exception("cut off at " + total + " of " + want + " bytes");
                if (!part.renameTo(f)) throw new Exception("could not keep it");
                Log.i(TAG, "loaded " + url + " (" + (total >> 10) + " kB)");
                prune(dir, f);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "could not load " + url + ": " + e);
                part.delete();
                return false;
            } finally {
                if (c != null) c.disconnect();
            }
        }

        /** Keeps {@code keep} and the most recently used other sounds in {@code dir}, {@link #CACHE_KEEP} in all. */
        private static void prune(File dir, File keep) {
            File[] all = dir.listFiles((d, name) -> !name.endsWith(".part"));
            if (all == null || all.length <= CACHE_KEEP) return;
            java.util.Arrays.sort(all, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int kept = 1;
            for (File x : all) {
                if (x.equals(keep)) continue;
                if (kept < CACHE_KEEP) {
                    kept++;
                    continue;
                }
                if (!x.delete()) Log.w(TAG, "could not delete " + x);
            }
        }

        /** Arranges the gap (the silence put in) for when the sound reaches it. */
        private void scheduleGap() {
            main.removeCallbacks(gapCheck);
            Playing p = current;
            MediaPlayer mp = player;
            if (p == null || mp == null || !inMain || p.gapMs <= 0 || gapDone || inGap) return;
            long left = p.gapAt - mp.getCurrentPosition();
            main.postDelayed(gapCheck, Math.max(0, Math.min(left, 30_000)));
        }

        private void checkGap() {
            Playing p = current;
            MediaPlayer mp = player;
            if (p == null || mp == null || !inMain || gapDone || inGap) return;
            if (!mp.isPlaying()) {
                // Paused for a call: looked at again once it plays on.
                return;
            }
            if (mp.getCurrentPosition() + 100 < p.gapAt) {
                scheduleGap();
                return;
            }
            mp.pause();
            inGap = true;
            gapDone = true;
            hold(p.gapMs + 60_000);
            main.postDelayed(gapEnd, p.gapMs);
            Log.i(TAG, "silence of " + p.gapMs / 1000 + " s");
        }

        private void endGap() {
            inGap = false;
            MediaPlayer mp = player;
            if (mp != null && focusLost) pausedForFocus = true;
            else if (mp != null) {
                mp.start();
                recount();
            }
            // Only now (see checkSilence): the player has a lock of its own while it plays.
            letGo();
        }

        /** Keeps the CPU awake for at most {@code ms} (a silence, a load). */
        private void hold(long ms) {
            try {
                if (awake == null) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (pm == null) return;
                    awake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:extension-sound");
                    awake.setReferenceCounted(false);
                }
                awake.acquire(ms);
            } catch (Exception e) {
                Log.w(TAG, "no wake lock: " + e);
            }
        }

        private void letGo() {
            try {
                if (awake != null && awake.isHeld()) awake.release();
            } catch (Exception ignored) {
            }
        }

        private static AudioAttributes attributes() {
            return new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
        }

        /** Audio focus: lost for good → it ends; for a while (a call) → it pauses and goes on. */
        private boolean takeFocus() {
            audio = getSystemService(AudioManager.class);
            if (audio == null) return true;
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes())
                    .setWillPauseWhenDucked(false)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(change -> {
                        MediaPlayer mp = player;
                        if (change == AudioManager.AUDIOFOCUS_LOSS) {
                            // A sound that is silence (a timed sit) goes on: nothing of it is heard.
                            if (mp != null) end();
                        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            focusLost = true;
                            if (mp != null && mp.isPlaying()) {
                                mp.pause();
                                pausedForFocus = true;
                            }
                        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                            focusLost = false;
                            // In the silence it stays silent; the silence's end starts it again.
                            if (mp != null && pausedForFocus && !inGap) {
                                pausedForFocus = false;
                                mp.start();
                                scheduleGap();
                            }
                        }
                    }, main)
                    .build();
            int got = audio.requestAudioFocus(focus);
            if (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return true;
            boolean call = audio.getMode() != AudioManager.MODE_NORMAL;
            if (got == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) return false;
            // Refused for good: since Android 15 a service started with no window in use (a double tap with
            // the screen off) gets no audio focus. It may play all the same.
            withoutFocus();
            return !call;
        }

        /** Playing without audio focus, so what the focus would tell is looked at here. */
        private boolean unfocused;
        /** Media players of the device that ran when ours had started; -1: not counted yet. */
        private int others = -1;
        private Object modeListener;
        private final Runnable countOthers = () -> others = mediaPlayers(audio.getActivePlaybackConfigurations());
        private final AudioManager.AudioPlaybackCallback players = new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(java.util.List<android.media.AudioPlaybackConfiguration> configs) {
                MediaPlayer mp = player;
                if (!unfocused || others < 0) return;
                int n = mediaPlayers(configs);
                if (n > others && mp != null && mp.isPlaying() && !ExtensionSpeak.speaking()) {
                    Log.i(TAG, "another app plays: over");
                    end();
                } else if (n < others) {
                    others = n;
                }
            }
        };

        private static int mediaPlayers(java.util.List<android.media.AudioPlaybackConfiguration> configs) {
            int n = 0;
            for (android.media.AudioPlaybackConfiguration c : configs) {
                if (c.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA) n++;
            }
            return n;
        }

        private void withoutFocus() {
            Log.i(TAG, "no audio focus with the app in the background: plays without");
            unfocused = true;
            // What plays now makes room, as it would for the focus.
            if (audio.isMusicActive()) pauseOthers(audio);
            audio.registerAudioPlaybackCallback(players, main);
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                AudioManager.OnModeChangedListener l = mode -> {
                    if (!unfocused) return;
                    focusLost = mode != AudioManager.MODE_NORMAL;
                    MediaPlayer mp = player;
                    if (mp == null) return;
                    if (focusLost && mp.isPlaying()) {
                        mp.pause();
                        pausedForFocus = true;
                    } else if (!focusLost && pausedForFocus && !inGap) {
                        pausedForFocus = false;
                        mp.start();
                        scheduleGap();
                        recount();
                    }
                };
                audio.addOnModeChangedListener(getMainExecutor(), l);
                modeListener = l;
            }
        }

        /** Ours started (again): the others are counted anew once it shows among them. */
        private void recount() {
            others = -1;
            main.removeCallbacks(countOthers);
            if (unfocused) main.postDelayed(countOthers, 1500);
        }

        private void stopWatching() {
            main.removeCallbacks(countOthers);
            others = -1;
            if (!unfocused) return;
            unfocused = false;
            audio.unregisterAudioPlaybackCallback(players);
            if (android.os.Build.VERSION.SDK_INT >= 31 && modeListener != null) {
                audio.removeOnModeChangedListener((AudioManager.OnModeChangedListener) modeListener);
            }
            modeListener = null;
        }

        private void goForeground(Playing p) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(CHANNEL, "Extension sounds",
                            NotificationManager.IMPORTANCE_LOW);
                    ch.setDescription("Shown while an extension plays a sound (white noise, say), with Stop");
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
                PendingIntent stop = PendingIntent.getService(this, 0,
                        new Intent(this, Player.class).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                Notification n = new Notification.Builder(this, CHANNEL)
                        .setSmallIcon(R.drawable.ic_play)
                        .setContentTitle(p != null ? p.title : "Sound")
                        .setContentText(p == null ? "Stopping"
                                : p.loading ? "Loading · " + p.extName + " · tap Stop to cancel"
                                : "Playing · " + p.extName + " · write \"stop\" or tap Stop")
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                        .build();
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIF, n);
                }
            } catch (Exception e) {
                Log.w(TAG, "no foreground: " + e);
            }
        }

        private void release() {
            releasePlayer();
            pausedForFocus = false;
            focusLost = false;
            inGap = false;
            gapDone = false;
            inMain = false;
            main.removeCallbacks(gapCheck);
            main.removeCallbacks(gapEnd);
            main.removeCallbacks(silenceEnd);
            letGo();
            stopWatching();
            if (audio != null && focus != null) audio.abandonAudioFocusRequest(focus);
            focus = null;
        }

        /** Lets go of the player only (between the sound before, the main one and the one after). */
        private void releasePlayer() {
            MediaPlayer mp = player;
            player = null;
            pausedForFocus = false;
            if (mp != null) {
                try {
                    mp.stop();
                } catch (Exception ignored) {
                }
                mp.release();
            }
        }

        private void end() {
            generation++;
            release();
            current = null;
            now = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }

        @Override
        public void onDestroy() {
            generation++;
            release();
            current = null;
            now = null;
            super.onDestroy();
        }
    }
}
