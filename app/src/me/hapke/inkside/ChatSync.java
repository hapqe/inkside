package me.hapke.inkside;

import java.util.Objects;

/** What becomes of a chat here when sync brings the file of the same chat (pure, for the tests). */
final class ChatSync {
    private ChatSync() {}

    enum Outcome {
        /** The file says what this device has: nothing to do, nothing to send. */
        SAME,
        /** The file's version is taken over. */
        TAKE,
        /** This device's version stays and goes out. */
        KEEP,
        /** Both went on their own way: the file's keeps the chat, this device's becomes one of its own. */
        SPLIT
    }

    /**
     * @param sameMeta title, project, pin, model and effort agree too
     */
    static Outcome decide(String mine, long mineAt, String theirs, long theirsAt, boolean sameMeta) {
        if (theirs.equals(mine)) {
            if (theirsAt < mineAt) return Outcome.KEEP;
            // Of one age but not the same (a model chosen for the chat does not count as a change to
            // it): the file is what sync settled on, so it is taken. Keeping one's own made both
            // devices send the chat back and forth without end, each putting its own model back
            // (five chats, thousands of times each, every one with the whole file list again).
            return theirsAt == mineAt && sameMeta ? Outcome.SAME : Outcome.TAKE;
        }
        if (theirs.startsWith(mine)) return Outcome.TAKE;
        if (mine.startsWith(theirs)) return Outcome.KEEP;
        return Conversations.keepsChat(mine, theirs) ? Outcome.KEEP : Outcome.SPLIT;
    }

    static boolean sameMeta(ChatSession c, String title, String project, boolean pinned, String model, String effort) {
        return Objects.equals(c.title, title) && Objects.equals(c.projectPath != null ? c.projectPath : "", project)
                && c.pinned == pinned && Objects.equals(c.model, model) && Objects.equals(c.effort, effort);
    }
}
