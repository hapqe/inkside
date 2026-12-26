package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds a sent message in a chat transcript, for editing it: the chat names it by how many
 * of the user's messages come after it, and editing cuts the transcript just before it (the
 * edited message is sent again in its place, and what followed is gone).
 *
 * <p>Plain Java (no Android) so it is unit-tested on its own: see ChatEditTest.
 */
final class ChatEdit {
    private ChatEdit() {}

    private static final Pattern BLOCK =
            Pattern.compile("(?:^|\\n)(you|agent|tool|warn|error|system):\\n");

    /** One of the user's messages in a transcript. */
    static final class Found {
        /** Where the transcript is cut to drop it and all after (before its line break). */
        final int cut;
        /** Its body: the text and its attachment lines. */
        final String body;

        Found(int cut, String body) {
            this.cut = cut;
            this.body = body;
        }
    }

    /** The user's message with {@code after} of theirs after it, or null when there is none. */
    static Found find(String plain, int after) {
        if (plain == null || plain.isEmpty() || after < 0) return null;
        List<int[]> blocks = new ArrayList<>(); // {matchStart, bodyStart, isYou}
        Matcher m = BLOCK.matcher(plain);
        while (m.find()) blocks.add(new int[]{m.start(), m.end(), "you".equals(m.group(1)) ? 1 : 0});
        int seen = 0;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            int[] b = blocks.get(i);
            if (b[2] != 1) continue;
            if (seen++ < after) continue;
            int end = i + 1 < blocks.size() ? blocks.get(i + 1)[0] : plain.length();
            return new Found(b[0], plain.substring(b[1], end));
        }
        return null;
    }

    /**
     * The reply with {@code after} replies after it, as the chat shows it: the agent and tool
     * blocks between two other messages are one reply, its text the latest agent text that
     * is not an activity placeholder ("… working"). Null when there is no such reply, "" when
     * it has no text.
     */
    static String findReply(String plain, int after) {
        if (plain == null || plain.isEmpty() || after < 0) return null;
        List<String> replies = new ArrayList<>();
        Matcher m = BLOCK.matcher(plain);
        List<int[]> blocks = new ArrayList<>(); // {matchStart, bodyStart}
        List<String> who = new ArrayList<>();
        while (m.find()) {
            blocks.add(new int[]{m.start(), m.end()});
            who.add(m.group(1));
        }
        boolean open = false;
        String answer = null;
        for (int i = 0; i < blocks.size(); i++) {
            String w = who.get(i);
            int end = i + 1 < blocks.size() ? blocks.get(i + 1)[0] : plain.length();
            String body = plain.substring(blocks.get(i)[1], Math.max(blocks.get(i)[1], end));
            if ("agent".equals(w) || "tool".equals(w)) {
                open = true;
                if ("agent".equals(w)) {
                    String t = body.trim();
                    boolean placeholder = t.startsWith("\u2026");
                    if (!placeholder && !t.isEmpty()) answer = body;
                    else if (answer == null && !placeholder) answer = body;
                }
                continue;
            }
            if (open) replies.add(answer == null ? "" : answer);
            open = false;
            answer = null;
        }
        if (open) replies.add(answer == null ? "" : answer);
        int i = replies.size() - 1 - after;
        return i >= 0 ? replies.get(i) : null;
    }
}
