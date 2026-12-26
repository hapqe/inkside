package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a chat transcript for a last turn that did not go through, and what to send again.
 *
 * <p>The app keeps what a failed send carried (attachments included) only in memory; after a
 * restart, or on a failure path that never recorded it, the transcript is all there is. A turn
 * failed when its reply is an error or a "not sent"/"interrupted" stand-in, or when it has no
 * reply and an error/warning row follows the message. The message is sent again from its
 * bubble: the text, images from their previews; files are only named there and are lost.
 *
 * <p>Plain Java (no Android) so it is unit-tested on its own: see ChatResendTest.
 */
final class ChatResend {
    private ChatResend() {}

    /** What a failed turn's bubble lets the app send again. */
    static final class Turn {
        /** The message text, without the lines naming its attachments. */
        final String text;
        /** Image previews from the bubble: {name, base64 JPEG}. */
        final List<String[]> images;
        /** Attachments only named in the bubble (files, folders); they cannot be sent again. */
        final List<String> lost;

        Turn(String text, List<String[]> images, List<String> lost) {
            this.text = text;
            this.images = images;
            this.lost = lost;
        }

        boolean isEmpty() {
            return text.isEmpty() && images.isEmpty();
        }
    }

    private static final Pattern BLOCK =
            Pattern.compile("(?:^|\\n)(you|agent|tool|warn|error|system):\\n");
    private static final Pattern IMG_LINE =
            Pattern.compile("^\\[\\[img:([^:\\]]*):([A-Za-z0-9+/=]+)\\]\\]$");
    private static final String[] FILE_PREFIXES = {
            "Attached: ", "Reference: ", "Learning goal: ", "Folder: "};

    /** Reply texts that mean the turn did not go through. */
    static boolean isFailureReply(String reply) {
        String r = reply == null ? "" : reply.trim();
        String l = r.toLowerCase(java.util.Locale.ROOT);
        return l.startsWith("error:") || l.startsWith("agent error:")
                || l.equals("(error)") || l.startsWith("(interrupted") || l.startsWith("(not sent")
                || l.startsWith("(failed");
    }

    /**
     * The last turn in {@code plain} when it failed, as it can be sent again; null when the
     * last turn did not fail (or there is none).
     */
    static Turn failedTurn(String plain) {
        if (plain == null || plain.isEmpty()) return null;
        List<String> labels = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        Matcher m = BLOCK.matcher(plain);
        int prevBody = -1;
        String prevLabel = null;
        while (m.find()) {
            if (prevLabel != null) {
                labels.add(prevLabel);
                bodies.add(plain.substring(prevBody, m.start()));
            }
            prevLabel = m.group(1);
            prevBody = m.end();
        }
        if (prevLabel == null) return null;
        labels.add(prevLabel);
        bodies.add(plain.substring(prevBody));

        int you = labels.lastIndexOf("you");
        if (you < 0) return null;
        String reply = null;
        boolean trouble = false;
        for (int i = you + 1; i < labels.size(); i++) {
            String label = labels.get(i);
            if ("agent".equals(label)) reply = bodies.get(i);
            else if ("error".equals(label) || "warn".equals(label)) trouble = true;
        }
        boolean failed = reply != null
                ? isFailureReply(reply)
                : trouble;
        if (!failed) return null;
        return parseMessage(bodies.get(you));
    }

    /** Splits a "you" bubble into its text and the attachment lines at its end. */
    static Turn parseMessage(String body) {
        String[] lines = (body == null ? "" : body).split("\n", -1);
        int end = lines.length;
        List<String[]> images = new ArrayList<>();
        List<String> lost = new ArrayList<>();
        // Attachments are listed after the text, one per line: read them from the end.
        while (end > 0) {
            String line = lines[end - 1];
            Matcher img = IMG_LINE.matcher(line);
            if (img.matches()) {
                images.add(0, new String[]{img.group(1), img.group(2)});
                end--;
                continue;
            }
            String file = null;
            for (String p : FILE_PREFIXES) {
                if (line.startsWith(p)) {
                    file = line.substring(p.length());
                    break;
                }
            }
            if (file == null) break;
            lost.add(0, file);
            end--;
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) text.append('\n');
            text.append(lines[i]);
        }
        return new Turn(text.toString().trim(), images, lost);
    }
}
