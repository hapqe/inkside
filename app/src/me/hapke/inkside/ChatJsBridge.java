package me.hapke.inkside;

import android.webkit.JavascriptInterface;

/** JS ↔ Android bridge for artifact iframes in chat. */
final class ChatJsBridge {
    interface Host {
        String artifactUrl(String relPath);

        /** Begin a native drag of chat text onto the canvas. */
        void startTextDrag(String text);

        /** Touch began on (or inside) a horizontally scrollable chat element. */
        void reportChatTouchScrollX(boolean canScrollX);

        /** Open this artifact as a visualization in the editor panel (never as source). */
        void openArtifact(String relPath);

        /** Whether this artifact is saved, i.e. has its visualizations/{stem}.viz entry. */
        default boolean artifactSaved(String relPath) { return false; }

        /**
         * Save a visualization shown in the chat: give it its visualizations/{stem}.viz entry
         * (explorer, recent documents). A reply's visualization is not kept otherwise.
         */
        default void saveArtifact(String relPath) {}

        /**
         * Chat text selection changed. {@code source} is the selection as markdown/TeX
         * (empty when cleared); x/y are its end in the web view's pixels.
         */
        default void onChatSelection(String webId, String source, float x, float y) {}

        /** The retry button under a failed reply was tapped. */
        default void retryFailedSend() {}

        /**
         * One of the user's sent messages was tapped: open its menu at (x, y), the web view's
         * pixels. {@code after} is how many of their messages come after it.
         */
        default void showMessageMenu(int after, float x, float y) {}

        /** A message edited in its bubble was sent with {@code text}. */
        default void sendEditedMessage(int after, String text) {}

        /** An edit opened ({@code open}) or closed in a bubble of the main chat (JS thread). */
        default void inlineEditChanged(boolean open) {}

        /**
         * A message was tapped in chat web view {@code webId}: open its menu (Read aloud, Copy)
         * at (x, y), the web view's pixels. {@code who} is "agent" (a reply) or "you";
         * {@code after} is how many of that kind come after it.
         */
        default void showReadMenu(String webId, String who, int after, float x, float y) {}

        /**
         * A dropdown in a visualization in chat web view {@code webId} wants its menu: {@code json}
         * is {id, options: [{value, label}], value}; (x, y) its pill's bottom left in the web
         * view's pixels. False when no menu can be shown (the page then steps to the next choice).
         */
        default boolean showVizMenu(String webId, String json, float x, float y) { return false; }

        /**
         * A button under a reply in chat web view {@code webId}: {@code action} is "copy", "read",
         * "stop" (the reading) or "again" (ask for the answer once more; the newest reply only).
         * {@code after} is how many replies follow it.
         */
        default void replyAction(String webId, String action, int after) {}

        /** Copies text from the chat page (a code block). */
        default void copyText(String text) {}

        /** Puts a way to begin into the main chat's composer, unsent. */
        default void fillComposer(String text) {}
    }

    private final Host host;
    /** Which chat web view this bridge serves ("main" or "mini"). */
    private final String webId;

    ChatJsBridge(Host host) {
        this(host, "main");
    }

    ChatJsBridge(Host host, String webId) {
        this.host = host;
        this.webId = webId;
    }

    @JavascriptInterface
    public void onChatSelection(String source, float x, float y) {
        if (host != null) host.onChatSelection(webId, source, x, y);
    }

    @JavascriptInterface
    public String artifactUrl(String relPath) {
        return host != null ? host.artifactUrl(relPath) : "";
    }

    @JavascriptInterface
    public void startTextDrag(String text) {
        if (host != null) host.startTextDrag(text);
    }

    @JavascriptInterface
    public void reportChatTouchScrollX(boolean canScrollX) {
        if (host != null) host.reportChatTouchScrollX(canScrollX);
    }

    @JavascriptInterface
    public void openArtifact(String relPath) {
        if (host != null) host.openArtifact(relPath);
    }

    @JavascriptInterface
    public boolean artifactSaved(String relPath) {
        return host != null && relPath != null && host.artifactSaved(relPath);
    }

    @JavascriptInterface
    public void saveArtifact(String relPath) {
        if (host != null && relPath != null) host.saveArtifact(relPath);
    }

    /**
     * The explorer entry of an artifact: ".artifacts/a/plot.html", "plot.html" or "plot" →
     * "visualizations/plot.viz"; null for anything that is not a plain name.
     */
    static String vizPathFor(String relPath) {
        if (relPath == null) return null;
        String name = relPath.trim();
        if (name.startsWith(".artifacts/")) name = name.substring(".artifacts/".length());
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        if (name.toLowerCase(java.util.Locale.US).endsWith(".html")) name = name.substring(0, name.length() - 5);
        if (name.isEmpty() || name.startsWith(".") || name.contains("\\")) return null;
        return "visualizations/" + name + ".viz";
    }

    @JavascriptInterface
    public void retryFailedSend() {
        if (host != null) host.retryFailedSend();
    }

    /** Sent messages have their menu (edit, resend) in the main chat only, not the floating one. */
    @JavascriptInterface
    public boolean canEditMessages() {
        return "main".equals(webId);
    }

    @JavascriptInterface
    public void showMessageMenu(int after, float x, float y) {
        if (host != null && canEditMessages()) host.showMessageMenu(after, x, y);
    }

    @JavascriptInterface
    public void sendEditedMessage(int after, String text) {
        if (host != null && canEditMessages()) host.sendEditedMessage(after, text);
    }

    @JavascriptInterface
    public void inlineEditChanged(boolean open) {
        if (host != null && canEditMessages()) host.inlineEditChanged(open);
    }

    @JavascriptInterface
    public boolean showVizMenu(String json, float x, float y) {
        return host != null && json != null && host.showVizMenu(webId, json, x, y);
    }

    @JavascriptInterface
    public void replyAction(String action, int after) {
        if (host != null && action != null) host.replyAction(webId, action, after);
    }

    @JavascriptInterface
    public void copyText(String text) {
        if (host != null && text != null) host.copyText(text);
    }

    @JavascriptInterface
    public void fillComposer(String text) {
        if (host != null && text != null && canEditMessages()) host.fillComposer(text);
    }

    @JavascriptInterface
    public void showReadMenu(String who, int after, float x, float y) {
        if (host != null) host.showReadMenu(webId, who, after, x, y);
    }
}
