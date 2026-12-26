package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Voice mode: with it on, every reply of the chat (the app's chat panel and the Quick chat
 * popup) is read aloud. The computer makes the speech (a local text-to-speech model on the
 * bridge, {@code POST /tts}) and streams it here as it goes, so a reply starts to play
 * after a fraction of a second; it plays through an {@link AudioTrack}. A reply is read while
 * it is still being written: its first finished sentence goes at once, and the rest follows
 * piece by piece ({@link SpeechChunker}) without a gap ({@link #replyProgress}).
 * <p>
 * While a reply keeps the user waiting (the agent thinks, or a step runs long), a short line
 * says what is going on ("Okay, I'm thinking.", "Now I'm adding the to-do to your
 * list."): {@link #turnStarted}, {@link #stepStarted}, {@link #turnEnded}; when to say what
 * is {@link VoiceCues}. The lines go into the reply's own reading, so the answer follows on.
 * <p>
 * Any message can also be read on demand: a tap on it in the chat opens its menu with Read
 * aloud ({@link #addReadItems}), whether voice mode is on or not.
 * <p>
 * Two switches, kept apart: the app's chat ({@link #PREF_ON}, in the composer's + menu; the
 * instant chat shows the same chat, so it follows this one) and the Quick chat popup
 * ({@link #PREF_ON_QUICK}, the speaker in its header). One voice ({@link #PREF_VOICE}) for
 * both, picked in Settings → AI. Only one reply plays at a time: a new one, sending a
 * message, dictating or switching that chat's voice mode off stops the one playing.
 * <p>
 * Professor mode ({@link ProfessorMode}) has its replies read whatever the switch says, and
 * gets the drawing commands written in them ({@link ProfessorScript}) as the reading reaches
 * each one ({@link Sink}); it can pause a reading and go on with it, and hold the voice back
 * while its pen is still writing ({@link #setHeld}).
 * <p>
 * Call from the main thread; the network and the audio run on their own thread.
 */
final class VoiceMode {
    /**
     * Gets what a reading reaches as it plays (main thread): the commands standing before a
     * piece when that piece starts to sound, the piece's own text, and the end.
     */
    interface Sink {
        void commands(java.util.List<ProfessorScript.Mark> marks);

        /** A piece of the reply started to sound. */
        default void said(String piece) {}

        /** The reading is over: played to its end ({@code completed}) or stopped. */
        default void ended(boolean completed, String error) {}
    }

    /** Professor mode's conversation (its replies are always read, with {@link #professorSink}), or null. */
    private String professorKey;
    private Sink professorSink;

    /** Professor mode on conversation {@code key} (null ends it): its replies are read, commands to {@code sink}. */
    void setProfessor(String key, Sink sink) {
        if (key == null && current != null && current.sink != null) stop();
        professorKey = key;
        professorSink = key != null ? sink : null;
        if (key == null) {
            paused = false;
            held = false;
        }
    }

    /** Whether replies of chat {@code key} are read: that chat's switch, or Professor mode's. */
    private boolean onFor(boolean quick, String key) {
        return isOn(quick) || (key != null && key.equals(professorKey));
    }

    private Sink sinkFor(String key) {
        return key != null && key.equals(professorKey) ? professorSink : null;
    }

    /** Paused (Professor mode's Pause): the reading under way and any that starts hold still. */
    private boolean paused;
    /** Held (Professor mode's pen is still writing what was said): the same, kept apart from Pause. */
    private boolean held;

    void setPaused(boolean on) {
        paused = on;
        applyPause();
    }

    /** The voice waits (between pieces) until the pen catches up. */
    void setHeld(boolean on) {
        if (held == on) return;
        held = on;
        applyPause();
    }

    private void applyPause() {
        Playback p = current;
        if (p != null) p.setPaused(paused || held);
        changed();
    }

    boolean isPaused() {
        return paused;
    }
    static final String PREF_ON = "voiceMode";
    /** Quick chat's own switch; until first set it starts as the chat's was (one switch before). */
    static final String PREF_ON_QUICK = "voiceModeQuick";
    static final String PREF_VOICE = "ttsVoice";
    /** Professor mode's own voice ("" or unset: the chat's); per device. */
    static final String PREF_PROFESSOR_VOICE = "professorVoice";
    static final String DEFAULT_VOICE = "eve";

    static final String GROUP_NARRATORS = "Audiobook narrators";
    static final String GROUP_SUPERTONIC = "Supertonic · more natural, starts later";

    /**
     * The voices the computer offers ({@code GET /tts/voices} lists the same): id, name, and
     * a group after the first ones. Narrators: LibriVox audiobook readers. Supertonic: another
     * model, more natural, but an answer starts a second or two later (host/docs/voice-mode.md).
     */
    static final String[][] VOICES = {
            {"eve", "Eve"}, {"alba", "Alba"}, {"jane", "Jane"}, {"anna", "Anna"},
            {"marius", "Marius"}, {"jean", "Jean"}, {"michael", "Michael"}, {"juergen", "Jürgen"},
            {"vera", "Vera"}, {"george", "George"}, {"mary", "Mary"},
            {"caro_davy", "Caro", GROUP_NARRATORS}, {"peter_yearsley", "Peter", GROUP_NARRATORS},
            {"bill_boerst", "Bill", GROUP_NARRATORS},
            {"st-f1", "Lena", GROUP_SUPERTONIC}, {"st-f3", "Sophie", GROUP_SUPERTONIC},
            {"st-f5", "Clara", GROUP_SUPERTONIC}, {"st-m1", "Felix", GROUP_SUPERTONIC},
            {"st-m2", "Jonas", GROUP_SUPERTONIC}, {"st-m4", "Max", GROUP_SUPERTONIC},
    };

    private static VoiceMode instance;

    static VoiceMode get(Context ctx) {
        if (instance == null) instance = new VoiceMode(ctx.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    /** The playback under way, or null. */
    private Playback current;

    private VoiceMode(Context app) {
        this.app = app;
    }

    private SharedPreferences prefs() {
        return app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Voice mode for the Quick chat popup ({@code quick}) or for the app's chat. */
    boolean isOn(boolean quick) {
        SharedPreferences p = prefs();
        boolean chat = p.getBoolean(PREF_ON, false);
        return quick ? p.getBoolean(PREF_ON_QUICK, chat) : chat;
    }

    /**
     * That chat's voice button flips it; off stops its reply playing, on has the computer
     * ({@code bridge}, may be null) load its speech model straight away.
     */
    void toggle(boolean quick, BridgeClient bridge) {
        setOn(quick, !isOn(quick), bridge);
    }

    void setOn(boolean quick, boolean on, BridgeClient bridge) {
        SharedPreferences p = prefs();
        SharedPreferences.Editor e = p.edit();
        // The first time either is set, the Quick chat keeps what it had (the old one switch).
        if (!quick && !p.contains(PREF_ON_QUICK)) e.putBoolean(PREF_ON_QUICK, p.getBoolean(PREF_ON, false));
        e.putBoolean(quick ? PREF_ON_QUICK : PREF_ON, on).apply();
        if (!on && current != null && current.quick == quick) stop();
        else if (on && bridge != null) bridge.warmTts();
        changed();
    }

    String voice() {
        String v = prefs().getString(PREF_VOICE, DEFAULT_VOICE);
        for (String[] o : VOICES) if (o[0].equals(v)) return v;
        return DEFAULT_VOICE;
    }

    static String voiceLabel(String id) {
        for (String[] o : VOICES) if (o[0].equals(id)) return o[1];
        return id;
    }

    void setVoice(String id) {
        prefs().edit().putString(PREF_VOICE, id).apply();
        changed();
    }

    /** Whether Professor mode has a voice of its own (else it speaks with the chat's). */
    boolean professorOwnVoice() {
        return isVoice(prefs().getString(PREF_PROFESSOR_VOICE, ""));
    }

    /** The voice Professor mode speaks with: its own, else the chat's. */
    String professorVoice() {
        String v = prefs().getString(PREF_PROFESSOR_VOICE, "");
        return isVoice(v) ? v : voice();
    }

    /** {@code id} null or "": the professor speaks with the chat's voice again. */
    void setProfessorVoice(String id) {
        prefs().edit().putString(PREF_PROFESSOR_VOICE, id == null ? "" : id).apply();
        changed();
    }

    private static boolean isVoice(String id) {
        for (String[] o : VOICES) if (o[0].equals(id)) return true;
        return false;
    }

    /** The voice for chat {@code key}: Professor mode's own, else the chat's. */
    private String voiceFor(String key) {
        return key != null && key.equals(professorKey) ? professorVoice() : voice();
    }

    /**
     * The voice picker (Settings, the professor's menu): every voice, the current one ticked,
     * picking one plays a sample. {@code professor}: Professor mode's voice, with "Same as chat"
     * first. {@code after} runs after a pick (a settings card redraws).
     */
    static M3Menu voiceMenu(MainActivity act, boolean professor, Runnable after) {
        VoiceMode vm = get(act);
        M3Menu menu = new M3Menu(act).width(300);
        String current = professor ? (vm.professorOwnVoice() ? vm.professorVoice() : "") : vm.voice();
        if (professor) {
            menu.addChecked(R.drawable.ic_volume_up, "Same as chat (" + voiceLabel(vm.voice()) + ")", current.isEmpty(), () -> {
                vm.setProfessorVoice(null);
                // Not over an answer being read (that would stop it): the next answer has the voice.
                if (!vm.isSpeaking()) vm.speakAs(act.bridge, sample(voiceLabel(vm.voice()), true), vm.voice());
                if (after != null) after.run();
            });
            menu.divider();
        }
        String group = null;
        for (String[] o : VOICES) {
            String g = o.length > 2 ? o[2] : null;
            if (g != null && !g.equals(group)) {
                menu.divider();
                menu.header(g);
            }
            group = g;
            String label = o[1];
            menu.addChecked(R.drawable.ic_volume_up, label, o[0].equals(current), () -> {
                if (professor) vm.setProfessorVoice(o[0]);
                else vm.setVoice(o[0]);
                if (!professor || !vm.isSpeaking()) vm.speakAs(act.bridge, sample(o[1], professor), o[0]);
                if (after != null) after.run();
            });
        }
        return menu;
    }

    /** A sample in both languages, so a pick is heard at once; {@code professor}: as the professor. */
    static String sample(String label, boolean professor) {
        return professor
                ? "Hallo, ich bin " + label + ". Schauen wir uns an, was f von x hier macht.\n\n"
                        + "Hi, I'm " + label + ". Let's look at what f of x does here."
                : "Hallo, ich bin " + label + ". So klingen deine Antworten.\n\n"
                        + "Hi, I'm " + label + ". This is how your replies will sound.";
    }

    boolean isSpeaking() {
        return current != null;
    }

    /** Whether a message of that chat is being read (not the professor's, which has its own controls). */
    boolean isReadingIn(boolean quick) {
        return current != null && current.sink == null && current.quick == quick;
    }

    /** Repaints for the voice buttons: on/off and speaking changed. Main thread. */
    void addListener(Runnable r) {
        if (!listeners.contains(r)) listeners.add(r);
    }

    void removeListener(Runnable r) {
        listeners.remove(r);
    }

    private void changed() {
        for (Runnable r : listeners) r.run();
    }

    /** The last reply read, so a turn finished twice (a reconnect) is not read again. */
    private String lastReply;
    private long lastReplyAt;
    /**
     * The reply (by its key, the chat's id) whose reading was started live, or that the user
     * chose not to hear live (they had another message read, or stopped it): its end must not
     * read it again from the top.
     */
    private String handledKey;

    /** {@code text} is the last reply read, or (long enough to tell) the start of it. */
    private boolean readRecently(String text) {
        if (lastReply == null || System.currentTimeMillis() - lastReplyAt >= 30 * 60_000L) return false;
        String t = text.trim();
        return lastReply.equals(t) || (t.length() >= 40 && lastReply.startsWith(t));
    }

    /**
     * Forgets the last reply read: the next one is read even when it says the same (Professor
     * mode asks anew each turn, and the same answer twice, e.g. the computer's, is still one).
     */
    void forgetRead() {
        lastReply = null;
        lastReplyAt = 0;
    }

    private void markRead(String text) {
        lastReply = text.trim();
        lastReplyAt = System.currentTimeMillis();
    }

    /**
     * The reply of chat {@code key} as written so far (cumulative), while it streams: with that
     * chat's voice mode on, its first finished sentence is read at once and the rest follows
     * on without a gap as it is written. {@link #replyDone} ends it.
     */
    void replyProgress(boolean quick, BridgeClient bridge, String key, String text) {
        if (key == null || text == null || text.trim().isEmpty()) return;
        Playback p = current;
        if (p != null && p.live && key.equals(p.key)) {
            p.update(text);
            return;
        }
        if (!onFor(quick, key) || bridge == null || key.equals(handledKey)) return;
        // The same reply coming in again (the app followed a run it had finished): not twice.
        if (readRecently(text)) return;
        handledKey = key;
        SpeechChunker chunks = new SpeechChunker();
        chunks.update(text);
        start(new Playback(bridge, chunks, voiceFor(key), quick, key, true, sinkFor(key)));
    }

    /**
     * The reply of chat {@code key} is complete: the reading under way gets the rest of it.
     * One that was not read live (voice mode was off while it streamed, or the reply came in
     * whole) is read now, when that chat's voice mode is on.
     */
    void replyDone(boolean quick, BridgeClient bridge, String key, String text) {
        boolean handled = key != null && key.equals(handledKey);
        if (key != null && key.equals(handledKey)) handledKey = null;
        if (text == null || text.trim().isEmpty()) return;
        Playback p = current;
        if (p != null && p.live && key != null && key.equals(p.key)) {
            p.finish(text);
            markRead(text);
            return;
        }
        if (handled) {
            markRead(text);
            return;
        }
        Sink sink = sinkFor(key);
        if (sink != null && bridge != null) {
            // A Professor mode reply that came in whole: read now, its commands as it goes.
            if (readRecently(text)) return;
            markRead(text);
            SpeechChunker chunks = new SpeechChunker();
            chunks.close(text);
            start(new Playback(bridge, chunks, voiceFor(key), quick, key, true, sink));
            return;
        }
        speakReply(quick, bridge, text);
    }

    /** Like {@link #replyDone}, but nothing is read that was not being read live already. */
    void finishLive(String key, String text) {
        if (key == null) return;
        if (key.equals(handledKey)) handledKey = null;
        Playback p = current;
        if (p != null && p.live && key.equals(p.key)) {
            p.finish(text);
            if (text != null) markRead(text);
        }
    }

    /** The reply of chat {@code key} ended without an answer (stopped, failed): its reading stops. */
    void replyAbandoned(String key) {
        if (key == null) return;
        if (key.equals(handledKey)) handledKey = null;
        Playback p = current;
        if (p != null && p.live && key.equals(p.key)) stop();
    }

    /** A reply came in (the Quick chat's: {@code quick}): read it when that chat's voice mode is on. */
    void speakReply(boolean quick, BridgeClient bridge, String text) {
        if (!isOn(quick) || text == null || text.trim().isEmpty()) return;
        if (lastReply != null && lastReply.equals(text.trim())
                && System.currentTimeMillis() - lastReplyAt < 30 * 60_000L) return;
        markRead(text);
        speak(quick, bridge, text);
    }

    /** Reads {@code text} now (the settings' voice preview too), stopping what plays. */
    void speak(BridgeClient bridge, String text) {
        speak(false, bridge, text);
    }

    /**
     * A message's menu (a tap on it in a chat): Read aloud, and Stop reading while anything is
     * read. Nothing is added without a computer to make the speech or text to say.
     */
    void addReadItems(M3Menu menu, boolean quick, BridgeClient bridge, String text) {
        if (bridge != null && text != null && !text.trim().isEmpty()) {
            menu.add(R.drawable.ic_volume_up, "Read aloud", () -> speakMessage(quick, bridge, text));
        }
        if (isSpeaking()) menu.add(R.drawable.ic_stop, "Stop reading", this::stop);
    }

    /**
     * A message the user picked is read aloud now, whatever voice mode says. A reply being
     * read live stops and is not taken up again.
     */
    void speakMessage(boolean quick, BridgeClient bridge, String text) {
        speak(quick, bridge, text);
    }

    private void speak(boolean quick, BridgeClient bridge, String text) {
        speakAs(quick, bridge, text, voice());
    }

    /** Reads {@code text} now in {@code voice} (a voice preview), stopping what plays. */
    void speakAs(BridgeClient bridge, String text, String voice) {
        speakAs(false, bridge, text, voice);
    }

    private void speakAs(boolean quick, BridgeClient bridge, String text, String voice) {
        if (bridge == null || text == null || text.trim().isEmpty()) {
            stop();
            return;
        }
        SpeechChunker chunks = new SpeechChunker();
        chunks.close(text);
        start(new Playback(bridge, chunks, voice, quick, null, false, null));
    }

    private void start(Playback p) {
        stop();
        current = p;
        changed();
        p.start();
    }

    // ---- lines while the reply keeps us waiting ----------------------------------------

    /** The turn being waited for: its chat ({@link #cueKey}) and when to say what. */
    private VoiceCues cues;
    private String cueKey;
    private boolean cueQuick;
    private BridgeClient cueBridge;
    private final Runnable cueTick = this::cueTick;

    /**
     * A message was sent in chat {@code key} (the Quick chat's: {@code quick}): while its reply
     * is on its way, a long wait is put into words. {@link #turnEnded} ends it.
     */
    void turnStarted(boolean quick, BridgeClient bridge, String key, String userText) {
        endCues();
        if (key == null || bridge == null) return;
        cues = new VoiceCues(userText, System.currentTimeMillis());
        cueKey = key;
        cueQuick = quick;
        cueBridge = bridge;
        main.postDelayed(cueTick, 1000L);
    }

    /** The reply of chat {@code key} grew (its text so far): it can be heard now. */
    void turnHeard(String key, String text) {
        if (cues == null || key == null || !key.equals(cueKey)) return;
        if (text == null || text.trim().isEmpty() || text.trim().startsWith("…")) return;
        cues.heard(System.currentTimeMillis());
    }

    /**
     * A step of chat {@code key}'s turn began ({@code status} running) or ended; {@code say}
     * is the computer's line for it ({@code {en, de}}, may be null).
     */
    void turnStep(String key, String step, String status, org.json.JSONObject say) {
        if (cues == null || key == null || !key.equals(cueKey) || step == null) return;
        long now = System.currentTimeMillis();
        if ("running".equals(status)) {
            String en = say != null ? say.optString("en", null) : null;
            String de = say != null ? say.optString("de", null) : null;
            cues.stepStarted(step, en, de, now);
        } else {
            cues.stepEnded(step, now);
        }
    }

    /**
     * Chat {@code key}'s turn is over (answered, failed, stopped): no more lines, and a reading
     * that only said lines and got no answer ends.
     */
    void turnEnded(String key) {
        if (key == null) return;
        if (key.equals(cueKey)) endCues();
        // After whatever ends the turn has given the reading its answer (replyDone, on this
        // same pass): only a reading still waiting, with no answer to come, is let go.
        Playback p = current;
        if (p == null || !p.live || !key.equals(p.key)) return;
        main.post(() -> {
            if (current == p) p.finish(null);
        });
    }

    private void endCues() {
        main.removeCallbacks(cueTick);
        cues = null;
        cueKey = null;
        cueBridge = null;
    }

    private void cueTick() {
        VoiceCues c = cues;
        if (c == null) return;
        main.postDelayed(cueTick, 1000L);
        if (!onFor(cueQuick, cueKey) || paused) return;
        Playback p = current;
        boolean ours = p != null && p.live && cueKey.equals(p.key);
        // Something else is being read (a message picked to hear), or the user stopped this
        // reply's reading: keep quiet.
        if (!ours && (p != null || cueKey.equals(handledKey))) return;
        String line = c.due(System.currentTimeMillis());
        if (line == null) return;
        if (ours) {
            p.cue(line);
            return;
        }
        // The reply's reading starts with the line; its text follows in the same reading.
        handledKey = cueKey;
        SpeechChunker chunks = new SpeechChunker();
        chunks.cue(line);
        start(new Playback(cueBridge, chunks, voiceFor(cueKey), cueQuick, cueKey, true, sinkFor(cueKey)));
    }

    /** Stops the reply being read (here and on the computer). */
    void stop() {
        Playback p = current;
        if (p == null) return;
        current = null;
        p.cancel();
        changed();
    }

    private void finished(Playback p, String error) {
        main.post(() -> {
            if (error != null) android.util.Log.w("InksideVoice", "voice mode: " + error);
            p.endMarks(error);
            if (current != p) return;
            current = null;
            changed();
        });
    }

    /** One piece's speech, or the end ({@link #END}), or what comes as a piece starts to sound. */
    private static final class Pcm {
        final byte[] data;
        final int len;
        final int rate;
        /** Commands to run, and the piece's text, when the speech gets here (else null). */
        final java.util.List<ProfessorScript.Mark> marks;
        final String said;

        Pcm(byte[] data, int len, int rate) {
            this.data = data;
            this.len = len;
            this.rate = rate;
            this.marks = null;
            this.said = null;
        }

        Pcm(java.util.List<ProfessorScript.Mark> marks, String said) {
            this.data = new byte[0];
            this.len = 0;
            this.rate = 0;
            this.marks = marks;
            this.said = said;
        }
    }

    /** Commands (and a piece's text) waiting for the speech to reach {@link #frame}. */
    private static final class Due {
        final long frame;
        final java.util.List<ProfessorScript.Mark> marks;
        final String said;

        Due(long frame, java.util.List<ProfessorScript.Mark> marks, String said) {
            this.frame = frame;
            this.marks = marks;
            this.said = said;
        }
    }

    private static final Pcm END = new Pcm(new byte[0], 0, 0);
    /** Professor mode: silence after each sentence, ms (it speaks a little slower than a chat reply). */
    private static final int PROFESSOR_GAP_MS = 380;

    /**
     * One reading: a fetcher takes the pieces ({@link SpeechChunker}) one after the other to
     * the computer and keeps their speech in hand, so the next piece is ready before the one
     * playing ends; a player writes it all into one {@link AudioTrack}, so the pieces follow
     * each other without a gap.
     */
    private final class Playback {
        private final BridgeClient bridge;
        private final SpeechChunker chunks;
        private final String voice;
        /** Reads a Quick chat reply (its switch going off stops it, the chat's does not). */
        final boolean quick;
        /** The chat whose reply this reads as it streams ({@link #live}), or null. */
        final String key;
        final boolean live;
        /** Professor mode: gets the reply's commands as the speech reaches them (else null). */
        final Sink sink;
        /** Commands queued by the player, run by {@link #markTick} when the speech is there. */
        private final java.util.concurrent.ConcurrentLinkedQueue<Due> due =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        private volatile boolean paused;
        private volatile boolean playing;
        private boolean marksEnded;
        private final Runnable markTick = this::markTick;
        private final Object lock = new Object();
        private final java.util.concurrent.LinkedBlockingQueue<Pcm> pcm =
                new java.util.concurrent.LinkedBlockingQueue<>();
        private volatile boolean cancelled;
        /** The fetcher has handed over all there will be. */
        private volatile boolean fetched;
        private volatile HttpURLConnection conn;
        private volatile AudioTrack track;
        /** The sample rate of the speech so far (0 before any): the pause between sentences uses it. */
        private int lastRate;
        private volatile String error;
        private AudioFocusRequest focus;

        Playback(BridgeClient bridge, SpeechChunker chunks, String voice, boolean quick, String key, boolean live,
                 Sink sink) {
            this.bridge = bridge;
            this.chunks = chunks;
            this.voice = voice;
            this.quick = quick;
            this.key = key;
            this.live = live;
            this.sink = sink;
            this.paused = sink != null && (VoiceMode.this.paused || VoiceMode.this.held);
        }

        /** Paused: the track holds still, so no command comes due; going on picks up there. */
        void setPaused(boolean on) {
            paused = on;
            AudioTrack t = track;
            if (t == null) return;
            try {
                if (on) t.pause();
                else if (playing) t.play();
            } catch (Throwable ignored) {
            }
        }

        /** Runs (main thread) what the speech has reached; again and again while it plays. */
        private void markTick() {
            if (cancelled || sink == null) return;
            if (!paused) {
                AudioTrack t = track;
                long head = -1;
                if (t != null && playing) {
                    try {
                        head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    } catch (Throwable ignored) {
                        head = -1;
                    }
                }
                Due d;
                while ((d = due.peek()) != null && head >= d.frame) {
                    due.poll();
                    deliver(d);
                }
            }
            main.postDelayed(markTick, 30L);
        }

        private void deliver(Due d) {
            try {
                if (d.said != null) sink.said(d.said);
                if (d.marks != null && !d.marks.isEmpty()) sink.commands(d.marks);
            } catch (Throwable e) {
                android.util.Log.w("InksideVoice", "professor: " + e);
            }
        }

        /**
         * The reading is over (main thread): played to the end, what is still due runs now, in
         * order (commands after the last words, or all of them when the speech failed); stopped,
         * none of it does.
         */
        void endMarks(String error) {
            if (sink == null || marksEnded) return;
            marksEnded = true;
            main.removeCallbacks(markTick);
            if (!cancelled) {
                Due d;
                while ((d = due.poll()) != null) deliver(d);
                // The speech gave up early: the rest of the reply's commands still run.
                java.util.List<ProfessorScript.Mark> rest = chunks.marksUpTo(-1);
                if (!rest.isEmpty() && chunks.isClosed()) deliver(new Due(0, rest, null));
            }
            due.clear();
            try {
                sink.ended(!cancelled && error == null, error);
            } catch (Throwable ignored) {
            }
        }

        void start() {
            if (sink != null) main.post(markTick);
            Thread f = new Thread(this::fetchAll, "cc-voice-fetch");
            f.setDaemon(true);
            f.start();
            Thread t = new Thread(this::playAll, "cc-voice-mode");
            t.setDaemon(true);
            t.start();
        }

        void update(String text) {
            chunks.update(text);
            synchronized (lock) {
                lock.notifyAll();
            }
        }

        void finish(String text) {
            chunks.close(text);
            synchronized (lock) {
                lock.notifyAll();
            }
        }

        void cue(String line) {
            chunks.cue(line);
            synchronized (lock) {
                lock.notifyAll();
            }
        }

        void cancel() {
            cancelled = true;
            synchronized (lock) {
                lock.notifyAll();
            }
            pcm.offer(END);
            if (sink != null) {
                main.post(() -> endMarks(null));
            }
            HttpURLConnection c = conn;
            if (c != null) {
                // Off the main thread: disconnect can block on a slow link.
                new Thread(() -> {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }, "cc-voice-stop").start();
            }
            AudioTrack t = track;
            if (t != null) {
                try {
                    t.pause(); // silent at once; the playback thread lets go of it
                } catch (Throwable ignored) {
                }
            }
        }

        /** The next piece to say, waiting for the reply to go on; null at the end. */
        private String nextPiece() {
            synchronized (lock) {
                while (!cancelled) {
                    String p = chunks.next();
                    if (p != null) return p;
                    if (chunks.isClosed()) return null;
                    try {
                        // A reply that stops coming without an end (the app lost it) lets go.
                        lock.wait(120_000L);
                    } catch (InterruptedException e) {
                        return null;
                    }
                }
                return null;
            }
        }

        private void fetchAll() {
            String lang = null;
            try {
                String piece;
                while (!cancelled && (piece = nextPiece()) != null) {
                    if (sink != null) {
                        // What stands before this piece runs as it starts to sound.
                        int at = chunks.lastPieceStart();
                        java.util.List<ProfessorScript.Mark> m = at >= 0
                                ? chunks.marksUpTo(at) : new java.util.ArrayList<>();
                        pcm.offer(new Pcm(m, at >= 0 ? piece : null));
                    }
                    lang = fetch(piece, lang);
                    if (lang == null && error != null) break;
                    // Professor mode speaks calmly: a breath between sentences.
                    if (sink != null && lastRate > 0 && !cancelled) {
                        int len = lastRate * PROFESSOR_GAP_MS / 1000 * 2;
                        pcm.offer(new Pcm(new byte[len], len, lastRate));
                    }
                }
                // The commands after the last words run when those have been said.
                if (sink != null && !cancelled && error == null) {
                    java.util.List<ProfessorScript.Mark> rest = chunks.marksUpTo(-1);
                    if (!rest.isEmpty()) pcm.offer(new Pcm(rest, null));
                }
            } finally {
                fetched = true;
                pcm.offer(END);
            }
        }

        /**
         * Has the computer say {@code piece} and queues its speech. {@code lang} is the language
         * the piece before was in, a hint for a piece too short to tell. Answers the language of
         * this one's end (the hint for the next), or null after an error that ends the reading.
         */
        private String fetch(String piece, String lang) {
            HttpURLConnection c = null;
            try {
                c = bridge.openTts(piece, voice, lang);
                conn = c;
                if (cancelled) return lang;
                int code = c.getResponseCode();
                if (code == 204) return lang; // nothing to say in it (a code block, say)
                if (code != 200) {
                    error = "HTTP " + code;
                    return null;
                }
                int rate = 24000;
                try {
                    rate = Integer.parseInt(c.getHeaderField("X-Sample-Rate"));
                } catch (Exception ignored) {
                    // the model's usual rate
                }
                lastRate = rate;
                String said = c.getHeaderField("X-Speech-Lang");
                InputStream in = c.getInputStream();
                byte[] buf = new byte[8192];
                int carry = -1;
                int n;
                while (!cancelled && (n = in.read(buf, carry >= 0 ? 1 : 0, buf.length - (carry >= 0 ? 1 : 0))) > 0) {
                    int len = n;
                    if (carry >= 0) {
                        buf[0] = (byte) carry;
                        len++;
                        carry = -1;
                    }
                    // Samples are two bytes; an odd read keeps its last byte for the next one.
                    if ((len & 1) == 1) {
                        carry = buf[len - 1] & 0xFF;
                        len--;
                    }
                    if (len > 0) {
                        pcm.offer(new Pcm(buf, len, rate));
                        buf = new byte[8192];
                    }
                }
                return said != null && !said.isEmpty() ? said : lang;
            } catch (Exception e) {
                if (!cancelled) error = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                return null;
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
                if (conn == c) conn = null;
            }
        }

        private void playAll() {
            try {
                play();
            } catch (Exception e) {
                if (!cancelled && error == null) error = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
            } finally {
                release();
                if (!fetched) {
                    // The player gave up (an audio error): the fetcher stops too.
                    cancelled = true;
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                    HttpURLConnection c = conn;
                    if (c != null) {
                        try {
                            c.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                finished(this, error);
            }
        }

        private void play() throws java.io.IOException, InterruptedException {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioTrack t = null;
            int rate = 24000;
            int preroll = 0;
            long written = 0;
            while (!cancelled) {
                // Waiting with speech in hand but not playing yet: start rather than hold it.
                Pcm p = playing || written == 0 ? pcm.take() : pcm.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (cancelled) return;
                if (p == null) {
                    if (t != null) beginPlaying(t);
                    continue;
                }
                if (p == END) break;
                if (p.marks != null || p.said != null) {
                    // Due when the speech written so far has been heard.
                    due.add(new Due(written / 2, p.marks, p.said));
                    continue;
                }
                if (t == null) {
                    rate = p.rate;
                    int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    t = new AudioTrack.Builder()
                            .setAudioAttributes(attrs)
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(rate)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .build())
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(Math.max(min * 4, rate))
                            .build();
                    track = t;
                    if (cancelled) return;
                    requestFocus(attrs);
                    // A little speech in hand before playing, so a slow first second does not stutter.
                    preroll = rate / 4 * 2;
                }
                int off = 0;
                // Non-blocking, so a stop (which pauses the track) never leaves this
                // thread stuck in a write.
                while (off < p.len && !cancelled) {
                    if (!playing && written + off >= preroll) beginPlaying(t);
                    int w = t.write(p.data, off, p.len - off, AudioTrack.WRITE_NON_BLOCKING);
                    if (w < 0) throw new java.io.IOException("audio track error " + w);
                    off += w;
                    if (w == 0) {
                        if (!playing) beginPlaying(t);
                        Thread.sleep(10);
                    }
                }
                written += p.len;
                if (!playing && written >= preroll && !cancelled) beginPlaying(t);
            }
            if (cancelled || t == null) return;
            if (!playing && written > 0) beginPlaying(t);
            // Let the end of the reply play out before letting go of the track (a pause
            // holds the end back).
            long frames = written / 2;
            long deadline = System.currentTimeMillis() + frames * 1000L / rate + 2000L;
            while (!cancelled && System.currentTimeMillis() < deadline) {
                if (paused) {
                    deadline += 50;
                    Thread.sleep(50);
                    continue;
                }
                long head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                if (head >= frames) break;
                Thread.sleep(50);
            }
        }

        /** The track starts (or, paused, will start when going on). */
        private void beginPlaying(AudioTrack t) {
            playing = true;
            if (!paused) t.play();
        }

        private void requestFocus(AudioAttributes attrs) {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .build();
            am.requestAudioFocus(focus);
        }

        private void release() {
            AudioTrack t = track;
            track = null;
            if (t != null) {
                try {
                    if (cancelled) {
                        t.pause();
                        t.flush();
                    } else {
                        t.stop();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    t.release();
                } catch (Throwable ignored) {
                }
            }
            if (focus != null) {
                AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) am.abandonAudioFocusRequest(focus);
                focus = null;
            }
        }
    }
}
