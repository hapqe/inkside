package me.hapke.inkside;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extensions' chat commands ({@code commands} in the manifest): a chat message that is only one
 * of the words an extension names ("noise", "stop") runs its action right there, without
 * arguments, and goes nowhere near the chat; no model reads it, so it is instant. A command with
 * {@code "when": "playing"} counts only while that extension's sound plays (so "stop" is a
 * plain message the rest of the time).
 *
 * <pre>"commands": [ { "say": ["noise", "white noise"], "action": "start" },
 *               { "say": ["stop"], "action": "stop", "when": "playing" } ]</pre>
 *
 * A word may hold a number slot, {@code "meditation {minutes} min"}: it then matches "meditation
 * 20 min", and the action gets {@code {"minutes": 20}} as its argument. A slot {@code "{*name}"} takes
 * text instead (at most four words, 30 characters): {@code "play {*name}"} on "Play L1" gives
 * {@code {"name": "l1"}}.
 */
final class ExtensionCommands {
    /** Only while the extension's sound plays ({@link ExtensionSound}). */
    static final String WHEN_PLAYING = "playing";

    /** A number slot in a command's word: "{minutes}". */
    private static final Pattern SLOT = Pattern.compile("\\{(\\*?[a-z_][a-z0-9_]{0,30})\\}");
    /** A slot as it is kept once normalized (braces would count as punctuation at the ends). */
    private static final char SLOT_OPEN = '\uE000', SLOT_CLOSE = '\uE001'; // private use: trim() would take control characters

    static final class Command {
        final List<String> say;
        final String action, when;

        Command(List<String> say, String action, String when) {
            this.say = say;
            this.action = action;
            this.when = when;
        }

        /** The arguments {@code normalized} gives this command (empty without slots), or null when it does not match. */
        JSONObject args(String normalized) {
            for (String w : say) {
                if (w.indexOf(SLOT_OPEN) < 0) {
                    if (w.equals(normalized)) return new JSONObject();
                    continue;
                }
                List<String> names = new ArrayList<>();
                StringBuilder re = new StringBuilder();
                int i = 0;
                while (i < w.length()) {
                    int a = w.indexOf(SLOT_OPEN, i);
                    int b = a < 0 ? -1 : w.indexOf(SLOT_CLOSE, a);
                    if (a < 0 || b < 0) {
                        re.append(Pattern.quote(w.substring(i)));
                        break;
                    }
                    if (a > i) re.append(Pattern.quote(w.substring(i, a)));
                    names.add(w.substring(a + 1, b));
                    re.append(w.charAt(a + 1) == '*' ? "(\\S+(?: \\S+){0,3})" : "(\\d{1,4})");
                    i = b + 1;
                }
                Matcher m = Pattern.compile(re.toString()).matcher(normalized);
                if (!m.matches()) continue;
                try {
                    JSONObject out = new JSONObject();
                    for (int k = 0; k < names.size(); k++) {
                        String name = names.get(k), value = m.group(k + 1);
                        if (!name.startsWith("*")) out.put(name, Integer.parseInt(value));
                        else if (value.length() <= 30) out.put(name.substring(1), value);
                        else return null;
                    }
                    return out;
                } catch (Exception e) {
                    return null;
                }
            }
            return null;
        }
    }

    /** A message that is a command: whose, what it runs, and with what. */
    static final class Hit {
        final ExtensionStore.Ext ext;
        final Command command;
        final JSONObject args;

        Hit(ExtensionStore.Ext ext, Command command, JSONObject args) {
            this.ext = ext;
            this.command = command;
            this.args = args;
        }
    }

    private ExtensionCommands() {}

    /** The manifest's {@code commands}; ones naming an action it does not have are left out. */
    static List<Command> parse(JSONArray list, JSONArray actions) {
        List<String> names = new ArrayList<>();
        for (int i = 0; actions != null && i < actions.length(); i++) {
            JSONObject a = actions.optJSONObject(i);
            if (a != null) names.add(a.optString("name", ""));
        }
        List<Command> out = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if (c == null) continue;
            String action = c.optString("action", "");
            if (!names.contains(action)) continue;
            List<String> say = new ArrayList<>();
            JSONArray words = c.optJSONArray("say");
            if (words == null && c.has("say")) words = new JSONArray().put(c.optString("say", ""));
            for (int j = 0; words != null && j < words.length(); j++) {
                String raw = SLOT.matcher(words.optString(j, "").toLowerCase(Locale.ROOT))
                        .replaceAll(SLOT_OPEN + "$1" + SLOT_CLOSE);
                String w = normalize(raw);
                if (!w.isEmpty()) say.add(w);
            }
            if (say.isEmpty()) continue;
            String when = c.optString("when", "").trim().toLowerCase(Locale.ROOT);
            out.add(new Command(Collections.unmodifiableList(say), action, when));
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * The message as compared: lower case, spaces collapsed, without the punctuation and quotes
     * around it (dictation writes "Noise.").
     */
    static String normalize(String text) {
        if (text == null) return "";
        // U+FE0F: keyboards write the play sign as an emoji ("▶️"), the manifest says "▶".
        String t = text.replace("\uFE0F", "").trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        t = t.replaceAll("^[\\p{Punct}\\s„“”‚‘’«»…¡¿]+", "");
        t = t.replaceAll("[\\p{Punct}\\s„“”‚‘’«»…¡¿]+$", "");
        return t;
    }

    /** The command {@code text} is, among {@code commands}; {@code active} says whether its "when" holds. */
    static Command match(List<Command> commands, String text, Predicate<Command> active) {
        Hit h = hit(null, commands, text, active);
        return h != null ? h.command : null;
    }

    /** Like {@link #match}, with the arguments its number slots give. */
    static Hit hit(ExtensionStore.Ext ext, List<Command> commands, String text, Predicate<Command> active) {
        String t = normalize(text);
        if (t.isEmpty() || commands == null) return null;
        for (Command c : commands) {
            JSONObject args = c.args(t);
            if (args == null) continue;
            if (!c.when.isEmpty() && (active == null || !active.test(c))) continue;
            return new Hit(ext, c, args);
        }
        return null;
    }

    /** The command {@code text} is among the installed extensions that are on, or null. */
    static Hit find(Context ctx, String text) {
        if (text == null || text.length() > 60) return null;
        if (normalize(text).isEmpty()) return null;
        for (ExtensionStore.Ext e : new ExtensionStore(ctx.getApplicationContext()).list()) {
            Hit h = hit(e, e.commands, text, cmd -> holds(e, cmd));
            if (h != null) return h;
        }
        return null;
    }

    /** The word {@code action} ends what is playing by ("stop"): a command of {@code e} that only counts while it plays; or null. */
    private static Command ending(List<Command> commands, String action) {
        for (Command c : commands) if (WHEN_PLAYING.equals(c.when) && c.action.equals(action)) return c;
        return null;
    }

    static boolean ends(List<Command> commands, String action) {
        return ending(commands, action) != null;
    }

    /**
     * Several extensions have a "stop", and whoever reads the handwriting cannot know which of them
     * plays: when {@code action} of {@code mine} is one, the action of {@code playing} (the commands of the
     * extension that does play) that the same word stands for; null when there is none.
     */
    static String sameEnding(List<Command> mine, String action, List<Command> playing) {
        Command c = ending(mine, action);
        if (c == null) return null;
        for (Command p : playing) {
            if (WHEN_PLAYING.equals(p.when) && !Collections.disjoint(p.say, c.say)) return p.action;
        }
        return null;
    }

    private static boolean holds(ExtensionStore.Ext e, Command c) {
        if (WHEN_PLAYING.equals(c.when)) return ExtensionSound.playing(e.id);
        return false; // a condition this app does not know: never
    }
}
