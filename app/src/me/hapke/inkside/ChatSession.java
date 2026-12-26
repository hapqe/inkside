package me.hapke.inkside;

final class ChatSession {
    final String id;
    String title;
    final StringBuilder log = new StringBuilder();
    String draft = "";
    long updatedAt;
    /**
     * Workspace-relative project path this chat belongs to.
     * Legacy chats get the first project on restore.
     */
    String projectPath = "";
    /** Listed above the project's other chats. */
    boolean pinned;
    /** This chat's own model and effort ({@link ModelChoice}); null: the device's default. */
    String model;
    String effort;

    ChatSession(String id, String title) {
        this.id = id;
        this.title = title != null && !title.isEmpty() ? title : "Chat";
        this.updatedAt = System.currentTimeMillis();
    }
}
