package me.hapke.inkside;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Extensions' speech (permission {@code speak}): {@code inkside.speak({text, lang})} says a text,
 * also with the app closed and the screen off. The device's own text-to-speech engine makes the
 * speech; when it cannot (Google's claims languages whose voice is not on the device, and then
 * says nothing), the linked computer does, with voice mode's voice. Either way it is a file
 * first: whether there is anything to hear is known before the extension is told so, and the
 * system's player goes on with it when Android freezes the app in the background. A new text
 * takes the place of the one being said.
 */
final class ExtensionSpeak {
    private static final String TAG = "InksideSpeak";
    private static final long INIT_MS = 6_000, MAKE_MS = 10_000;
    /** A WAV header alone is 44 bytes: less than this is silence. */
    private static final int MIN_BYTES = 2_000;
    private static final int MAX_BYTES = 16 << 20;

    private static TextToSpeech tts;
    /** While something is made or said: a frozen app would never let go of the player. */
    private static volatile KeepRunning.Hold hold;
    private static MediaPlayer player;
    private static int count;

    /** The text the engine is working on. */
    private static volatile String making = "";
    private static volatile boolean made;
    private static volatile CountDownLatch over = new CountDownLatch(0);

    private ExtensionSpeak() {}

    /** Not to be called on the main thread: the engine reports there that it is ready. */
    static synchronized JSONObject speak(Context ctx, JSONObject p) throws Exception {
        String text = p.optString("text", "").trim();
        if (text.isEmpty()) throw new Exception("nothing to say (text)");
        int max = TextToSpeech.getMaxSpeechInputLength();
        if (text.length() > max) text = text.substring(0, max);
        String lang = p.optString("lang", "");
        Locale locale = lang.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(lang);
        Context app = ctx.getApplicationContext();
        if (hold == null) hold = KeepRunning.hold(app);
        File f = new File(app.getCacheDir(), "speech-" + (++count) + ".wav");
        try {
            long t0 = SystemClock.elapsedRealtime();
            String by = "device";
            try {
                byDevice(app, text, locale, f);
            } catch (Exception e) {
                Log.i(TAG, "device: " + e.getMessage());
                by = "computer";
                try {
                    byComputer(app, text, locale, f);
                } catch (Exception e2) {
                    throw new Exception(e.getMessage() + "; the computer could not say it either (" + e2.getMessage() + ")");
                }
            }
            int ms = play(f);
            Log.i(TAG, "saying " + ms + " ms, made by the " + by + " in " + (SystemClock.elapsedRealtime() - t0) + " ms");
        } catch (Exception e) {
            f.delete();
            if (player == null) letGo();
            throw e;
        }
        return new JSONObject().put("speaking", true);
    }

    /** Is something being said (or made)? */
    static boolean speaking() {
        return hold != null;
    }

    private static void letGo() {
        if (hold != null) hold.release();
        hold = null;
    }

    // ---- Making the speech ------------------------------------------------------------------------

    private static void byDevice(Context app, String text, Locale locale, File f) throws Exception {
        if (tts == null) tts = start(app);
        if (tts.isLanguageAvailable(locale) < TextToSpeech.LANG_AVAILABLE || tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
            throw new Exception("this device's text-to-speech has no voice for " + locale.getDisplayLanguage(Locale.ENGLISH));
        }
        made = false;
        over = new CountDownLatch(1);
        making = f.getName();
        boolean taken = tts.synthesizeToFile(text, null, f, making) == TextToSpeech.SUCCESS;
        boolean ended = taken && over.await(MAKE_MS, TimeUnit.MILLISECONDS);
        making = "";
        if (ended && made && f.length() >= MIN_BYTES) return;
        // Hanging, or gone (updated, killed): a new one next time.
        if (!ended) {
            tts.shutdown();
            tts = null;
        }
        throw new Exception("this device's text-to-speech said nothing (is its voice for "
                + locale.getDisplayLanguage(Locale.ENGLISH) + " installed?)");
    }

    private static TextToSpeech start(Context app) throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        int[] status = {TextToSpeech.ERROR};
        TextToSpeech t = new TextToSpeech(app, s -> {
            status[0] = s;
            ready.countDown();
        });
        if (!ready.await(INIT_MS, TimeUnit.MILLISECONDS) || status[0] != TextToSpeech.SUCCESS) {
            t.shutdown();
            throw new Exception("this device has no working text-to-speech");
        }
        t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {}

            @Override
            public void onDone(String id) {
                ended(id, true);
            }

            @Override
            public void onError(String id) {
                ended(id, false);
            }
        });
        return t;
    }

    private static void ended(String id, boolean ok) {
        if (!making.equals(id)) return;
        made = ok;
        over.countDown();
    }

    /** Voice mode's speech ({@link BridgeClient#openTts}: 16-bit mono PCM), kept as a WAV file. */
    private static void byComputer(Context app, String text, Locale locale, File f) throws Exception {
        PairedHosts.Host h = PairedHosts.remote(app);
        if (h == null) throw new Exception("none is linked");
        BridgeClient bridge = new BridgeClient(h.url());
        bridge.setToken(h.token);
        HttpURLConnection c = null;
        try {
            String voice = app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(VoiceMode.PREF_VOICE, "");
            String lang = "de".equals(locale.getLanguage()) ? "german" : "en".equals(locale.getLanguage()) ? "english" : null;
            c = bridge.openTts(text, voice, lang);
            c.setReadTimeout(15_000);
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            int rate = c.getHeaderFieldInt("X-Sample-Rate", 24_000);
            try (InputStream in = c.getInputStream(); RandomAccessFile out = new RandomAccessFile(f, "rw")) {
                out.setLength(0);
                out.write(new byte[44]);
                byte[] buf = new byte[16_384];
                int size = 0;
                for (int n; size < MAX_BYTES && (n = in.read(buf)) > 0; size += n) out.write(buf, 0, n);
                if (size < MIN_BYTES) throw new IOException("no speech came");
                out.seek(0);
                out.write(wavHeader(size, rate));
            }
        } finally {
            if (c != null) c.disconnect();
            bridge.shutdown();
        }
    }

    private static byte[] wavHeader(int size, int rate) {
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + size)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(size).array();
    }

    // ---- Playing it -------------------------------------------------------------------------------

    /** Starts {@code f} in place of what is being said; answers how long it is (ms). */
    private static int play(File f) throws IOException {
        MediaPlayer m = new MediaPlayer();
        try {
            m.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            m.setDataSource(f.getPath());
            m.prepare();
        } catch (IOException | RuntimeException e) {
            m.release();
            throw e;
        }
        // The player has it open.
        f.delete();
        if (player != null) player.release();
        player = m;
        m.setOnCompletionListener(x -> said(m, "said"));
        m.setOnErrorListener((x, what, extra) -> {
            said(m, "player error " + what + "/" + extra);
            return true;
        });
        int ms = m.getDuration();
        m.start();
        return ms;
    }

    /** Off the main thread: {@link #speak} may be holding the lock while it makes the next one. */
    private static void said(MediaPlayer m, String how) {
        new Thread(() -> {
            synchronized (ExtensionSpeak.class) {
                Log.i(TAG, how);
                m.release();
                if (player != m) return;
                player = null;
                letGo();
            }
        }, "ext-speak-end").start();
    }
}
