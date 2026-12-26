package me.hapke.inkside;

import java.util.List;
import org.json.JSONArray;

/** ExtensionCommands' parsing and matching (the device part, find(), needs the app). */
public final class ExtensionCommandsTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        JSONArray actions = new JSONArray("[{\"name\":\"start\"},{\"name\":\"stop\"},{\"name\":\"status\"}]");
        List<ExtensionCommands.Command> cmds = ExtensionCommands.parse(new JSONArray(
                "[{\"say\":[\"noise\",\"White  Noise\"],\"action\":\"start\"},"
                        + "{\"say\":[\"stop\"],\"action\":\"stop\",\"when\":\"playing\"},"
                        + "{\"say\":\"status?\",\"action\":\"status\"},"
                        + "{\"say\":[\"gone\"],\"action\":\"missing\"},"
                        + "{\"say\":[],\"action\":\"start\"}]"), actions);
        check(cmds.size() == 3, "unknown action and empty words left out: " + cmds.size());

        check(ExtensionCommands.match(cmds, "noise", c -> false) != null, "noise");
        // "Stop" on paper, read for the extension that does not play.
        List<ExtensionCommands.Command> other = ExtensionCommands.parse(new JSONArray(
                "[{\"say\":[\"meditation\"],\"action\":\"go\"},{\"say\":[\"ende\",\"Stop\"],\"action\":\"end\",\"when\":\"playing\"}]"),
                new JSONArray("[{\"name\":\"go\"},{\"name\":\"end\"}]"));
        check(ExtensionCommands.ends(cmds, "stop") && !ExtensionCommands.ends(cmds, "start"), "ends");
        check("end".equals(ExtensionCommands.sameEnding(cmds, "stop", other)), "stop of the other");
        check(ExtensionCommands.sameEnding(cmds, "start", other) == null, "start is no stop");
        check(ExtensionCommands.sameEnding(cmds, "stop", cmds.subList(0, 1)) == null, "the other has no stop");
        check(ExtensionCommands.match(cmds, "  Noise. ", c -> false) != null, "dictated Noise.");
        check(ExtensionCommands.match(cmds, "„noise!“", c -> false) != null, "quoted");
        check(ExtensionCommands.match(cmds, "white noise", c -> false) != null, "two words");
        check(ExtensionCommands.match(cmds, "white\nnoise", c -> false) != null, "line break");
        check(ExtensionCommands.match(cmds, "noise please", c -> false) == null, "longer message is no command");
        check(ExtensionCommands.match(cmds, "what is noise", c -> false) == null, "question is no command");
        check(ExtensionCommands.match(cmds, "status", c -> false) != null, "single string say");

        ExtensionCommands.Command stop = ExtensionCommands.match(cmds, "Stop", c -> true);
        check(stop != null && stop.action.equals("stop"), "stop while playing");
        check(ExtensionCommands.match(cmds, "stop", c -> false) == null, "stop while silent goes to the chat");
        check(ExtensionCommands.match(cmds, "stop", null) == null, "stop without condition check");
        check(ExtensionCommands.match(cmds, "", c -> true) == null, "empty");
        check(ExtensionCommands.match(cmds, "...", c -> true) == null, "only punctuation");

        // Number slots: "meditation {minutes} min" → {minutes: 20}.
        List<ExtensionCommands.Command> med = ExtensionCommands.parse(new JSONArray(
                "[{\"say\":[\"meditation\",\"Meditation {minutes} min\",\"{minutes} Minuten Meditation\",\"meditation {minutes}\"],\"action\":\"start\"}]"),
                actions);
        check(med.size() == 1, "slot command parsed");
        ExtensionCommands.Hit h = ExtensionCommands.hit(null, med, "Meditation 20 min.", c -> false);
        check(h != null && h.args.optInt("minutes") == 20, "slot in the middle: " + (h != null ? h.args : null));
        h = ExtensionCommands.hit(null, med, "30 Minuten Meditation", c -> false);
        check(h != null && h.args.optInt("minutes") == 30, "slot at the start");
        h = ExtensionCommands.hit(null, med, "Meditation 45", c -> false);
        check(h != null && h.args.optInt("minutes") == 45, "slot at the end (trailing brace kept)");
        h = ExtensionCommands.hit(null, med, "Meditation.", c -> false);
        check(h != null && h.args.length() == 0, "plain word: no arguments");
        check(ExtensionCommands.hit(null, med, "meditation zwanzig min", c -> false) == null, "slot only takes digits");
        check(ExtensionCommands.hit(null, med, "meditation 20 min bitte", c -> false) == null, "slot word must be whole");
        check(ExtensionCommands.hit(null, med, "meditation 99999", c -> false) == null, "at most four digits");
        check(ExtensionCommands.hit(null, cmds, "noise", c -> false).args.length() == 0, "plain command has empty args");

        // Text slots: "play {*name}" → {name: "l1"}.
        List<ExtensionCommands.Command> play = ExtensionCommands.parse(new JSONArray(
                "[{\"say\":[\"play {*name}\",\"▶ {*name}\",\"▶{*name}\"],\"action\":\"start\"}]"), actions);
        for (String said : new String[] {"Play L1", "▶ L1", "▶️ L1.", "▶L1"}) {
            h = ExtensionCommands.hit(null, play, said, c -> false);
            check(h != null && "l1".equals(h.args.optString("name")), "text slot: " + said);
        }
        check(ExtensionCommands.hit(null, play, "play", c -> false) == null, "text slot needs a name");
        check(ExtensionCommands.hit(null, play, "play me the first movement of it", c -> false) == null,
                "a sentence is no command");

        if (failures > 0) {
            System.out.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("ExtensionCommandsTest: all passed");
    }
}
