package me.hapke.inkside;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Voice mode, while a reply is on its way: a short spoken line when the agent takes a while,
 * so a silence does not sound like a dead link. Only for what actually takes long, never for
 * quick steps:
 * <ul>
 *   <li>nothing to hear yet {@link #THINKING_MS} after sending (and no step running): "Okay,
 *       I'm thinking.";</li>
 *   <li>a step still running after {@link #STEP_MS}: its own line from the computer ("Now I'm
 *       adding the to-do.", the tool event's {@code say});</li>
 *   <li>a long silence all the same (many quick steps, a long step already announced):
 *       "I'm still on it.", after {@link #STILL_MS}, then twice as long each time.</li>
 * </ul>
 * Lines are at least {@link #GAP_MS} apart. They are in the language of the user's message.
 * <p>
 * Plain Java (no Android), one per turn, driven with the time passed in: see VoiceCuesTest.
 * {@link VoiceMode} owns it, ticks it and speaks what {@link #due} answers.
 */
final class VoiceCues {
    static final long THINKING_MS = 5_000L;
    static final long STEP_MS = 4_000L;
    static final long STILL_MS = 25_000L;
    static final long GAP_MS = 8_000L;

    private static final class Step {
        final String en;
        final String de;
        final long at;
        boolean said;

        Step(String en, String de, long at) {
            this.en = en;
            this.de = de;
            this.at = at;
        }
    }

    final boolean german;
    private final long startedAt;
    /** Last time something was heard or said: reply text, or a line from here. */
    private long lastHeardAt;
    /** Last time the agent did anything (sent, a step began or ended, text). */
    private long lastActivityAt;
    private long lastCueAt = Long.MIN_VALUE / 2;
    private boolean replyHeard;
    private boolean thinkingSaid;
    private long stillAfter = STILL_MS;
    private final LinkedHashMap<String, Step> running = new LinkedHashMap<>();

    VoiceCues(String userText, long now) {
        german = looksGerman(userText);
        startedAt = now;
        lastHeardAt = now;
        lastActivityAt = now;
    }

    /** The reply's text grew: it is being read, so no "thinking" any more. */
    void heard(long now) {
        replyHeard = true;
        lastHeardAt = now;
        lastActivityAt = now;
    }

    /** A step began; {@code en}/{@code de} its line (both null: none worth saying). */
    void stepStarted(String id, String en, String de, long now) {
        lastActivityAt = now;
        if (id == null) return;
        running.put(id, new Step(en, de, now));
    }

    void stepEnded(String id, long now) {
        lastActivityAt = now;
        if (id != null) running.remove(id);
    }

    /** The line to say now, or null. What it answers counts as said. */
    String due(long now) {
        if (now - lastCueAt < GAP_MS) return null;
        // The oldest step still running past its time, and not announced yet.
        for (Iterator<Map.Entry<String, Step>> it = running.entrySet().iterator(); it.hasNext(); ) {
            Step s = it.next().getValue();
            if (s.said || now - s.at < STEP_MS) continue;
            s.said = true;
            String line = german ? s.de : s.en;
            if (line == null || line.trim().isEmpty()) continue; // a step with nothing to say
            return said(line, now);
        }
        if (!replyHeard && !thinkingSaid && running.isEmpty() && now - lastActivityAt >= THINKING_MS
                && now - startedAt >= THINKING_MS) {
            thinkingSaid = true;
            return said(german ? "Okay, ich denke nach." : "Okay, I'm thinking.", now);
        }
        if (now - lastHeardAt >= stillAfter) {
            stillAfter *= 2;
            return said(german ? "Ich bin noch dran." : "I'm still on it.", now);
        }
        return null;
    }

    private String said(String line, long now) {
        lastCueAt = now;
        lastHeardAt = now;
        return line;
    }

    private static final String[] GERMAN_WORDS = {
            "ich", "du", "der", "die", "das", "und", "ist", "nicht", "ein", "eine", "mir", "mich",
            "bitte", "soll", "sollen", "kannst", "wie", "was", "auf", "mit", "für", "zu", "es",
            "den", "dem", "noch", "auch", "mein", "meine", "wenn", "dass", "bei", "hinzu", "füge",
            "trage", "schreib", "mach", "heute", "morgen",
    };
    private static final String[] ENGLISH_WORDS = {
            "i", "you", "the", "and", "is", "not", "a", "an", "me", "my", "please", "should",
            "can", "how", "what", "on", "with", "for", "to", "it", "of", "this", "that", "add",
            "make", "if", "when", "today", "tomorrow", "do",
    };

    /** The user's message is German rather than English (umlauts, or more German words). */
    static boolean looksGerman(String text) {
        if (text == null) return false;
        String t = text.toLowerCase(Locale.ROOT);
        int de = 0;
        int en = 0;
        for (String w : t.split("[^\\p{L}]+")) {
            if (w.isEmpty()) continue;
            if (w.indexOf('ä') >= 0 || w.indexOf('ö') >= 0 || w.indexOf('ü') >= 0 || w.indexOf('ß') >= 0) de += 2;
            for (String g : GERMAN_WORDS) if (g.equals(w)) de++;
            for (String e : ENGLISH_WORDS) if (e.equals(w)) en++;
        }
        return de > en;
    }
}
