package me.hapke.inkside;

/** Run: run_voice_cues_test.sh */
public class VoiceCuesTest {
    static int failed;

    static void check(String what, Object got, Object want) {
        boolean same = got == null ? want == null : got.equals(want);
        if (!same) {
            failed++;
            System.out.println("FAIL " + what + ": got " + got + ", want " + want);
        } else {
            System.out.println("ok   " + what);
        }
    }

    static final String TODO_EN = "Now I'm adding the to-do.";
    static final String TODO_DE = "Jetzt trage ich das To-do ein.";

    public static void main(String[] args) {
        // Language of the user's message.
        check("english message", VoiceCues.looksGerman("Add a wish to make the chat faster"), false);
        check("german message", VoiceCues.looksGerman("Füge bitte einen Wunsch hinzu, dass der Chat schneller wird"), true);
        check("no message", VoiceCues.looksGerman(null), false);

        // A quick answer: nothing is said.
        VoiceCues c = new VoiceCues("What is 2+2?", 0);
        check("quiet at first", c.due(1_000), null);
        c.heard(2_000);
        check("a reply on its way: no thinking", c.due(9_000), null);

        // Thinking for long: one line, once.
        c = new VoiceCues("Explain the proof", 0);
        check("not yet thinking at 4 s", c.due(4_000), null);
        check("thinking at 5 s", c.due(5_000), "Okay, I'm thinking.");
        check("thinking only once", c.due(14_000), null);

        // A quick step: nothing.
        c = new VoiceCues("Add a wish", 0);
        c.stepStarted("Todo: add todo", TODO_EN, TODO_DE, 1_000);
        check("quick step quiet", c.due(3_000), null);
        c.stepEnded("Todo: add todo", 3_500);
        check("after a quick step still quiet", c.due(4_500), null);

        // A slow step: its own line, once.
        c = new VoiceCues("Add a wish", 0);
        c.stepStarted("Todo: add todo", TODO_EN, TODO_DE, 1_000);
        check("slow step not before 4 s", c.due(4_500), null);
        check("slow step announced", c.due(5_000), TODO_EN);
        check("announced once", c.due(14_000), null);

        // German message, German line.
        c = new VoiceCues("Füge bitte einen Wunsch hinzu", 0);
        c.stepStarted("w", TODO_EN, TODO_DE, 0);
        check("german step line", c.due(4_000), TODO_DE);

        // A step with nothing to say stays quiet (and does not count as thinking).
        c = new VoiceCues("Do it", 0);
        c.stepStarted("todo", null, null, 0);
        check("silent step", c.due(6_000), null);

        // Lines keep their distance: thinking, then a slow step right after.
        c = new VoiceCues("Add a wish", 0);
        check("thinking", c.due(5_000), "Okay, I'm thinking.");
        c.stepStarted("w", TODO_EN, TODO_DE, 6_000);
        check("gap after the last line", c.due(10_000), null);
        check("step after the gap", c.due(13_000), TODO_EN);

        // A long silence after all is said: "still on it", then twice as long.
        c = new VoiceCues("Add a wish", 0);
        c.stepStarted("w", TODO_EN, TODO_DE, 0);
        check("step", c.due(4_000), TODO_EN);
        check("not still yet", c.due(28_000), null);
        check("still on it", c.due(29_000), "I'm still on it.");
        check("not again soon", c.due(60_000), null);
        check("still on it again, later", c.due(79_000), "I'm still on it.");

        // Many quick steps with no text: still on it eventually.
        c = new VoiceCues("Refactor", 0);
        for (int t = 0; t < 30_000; t += 2_000) {
            c.stepStarted("s" + t, "Now I'm reading a file.", "Jetzt lese ich eine Datei.", t);
            c.stepEnded("s" + t, t + 1_000);
            String d = c.due(t + 1_500);
            if (d != null && !d.equals("I'm still on it.")) check("quick steps never announced", d, null);
        }

        // The chunker: a cue goes while the reply has nothing ready, a ready reply drops it.
        SpeechChunker k = new SpeechChunker();
        k.cue("Okay, I'm thinking.");
        check("cue first", k.next(), "Okay, I'm thinking.");
        check("then nothing", k.next(), null);
        k.cue("Now I'm reading a file.");
        k.update("Here is the answer. And more");
        check("reply wins over a stale cue", k.next(), "Here is the answer. ");
        check("stale cue dropped", k.next(), null);
        k.cue("I'm still on it.");
        k.close("Here is the answer. And more.");
        check("closing drops cues", k.next(), "And more.");
        check("all done", k.next(), null);
        k.cue("late");
        check("no cue after close", k.next(), null);

        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
