package me.hapke.inkside;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.RectF;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.webkit.WebView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chat sessions: tabs, sending, attachments, streaming replies, resuming runs and the chat log.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class Conversations {
    private final MainActivity act;

    /**
     * Per-chat stream generations. Starting/stopping chat A must not silence chat B's
     * callbacks (bridge already supports concurrent agents per chatId).
     */
    private final java.util.HashMap<String, Integer> chatStreamGenById = new java.util.HashMap<>();
    /** Chats with an in-flight agent run. */
    private final java.util.LinkedHashSet<String> streamingChatIds = new java.util.LinkedHashSet<>();
    /** Last activity timestamp per streaming chat — used by the busy watchdog. */
    private final java.util.HashMap<String, Long> chatStreamLastBumpMs = new java.util.HashMap<>();

    private final Runnable chatBusyWatchdog = this::onChatBusyWatchdogTick;

    /** What was sent in a turn that failed, so it can be sent again as it was. */
    private static final class FailedSend {
        final String msg;
        final String openPath;
        final JSONArray images;
        final JSONArray documents;
        /** Sent again because the computer never got it (the link was down). */
        int resends;
        /**
         * Names this turn to the computer, the same on every resend of it: a resend the
         * computer already has is followed instead of run twice, and a turn is told apart
         * from an earlier one with the same words ("continue").
         */
        String turnId = java.util.UUID.randomUUID().toString();

        FailedSend(String msg, String openPath, JSONArray images, JSONArray documents) {
            this.msg = msg;
            this.openPath = openPath;
            this.images = images;
            this.documents = documents;
        }
    }

    /** The last failed send per chat; kept in memory only (attachments can be large). */
    private final java.util.HashMap<String, FailedSend> failedSends = new java.util.HashMap<>();

    /**
     * The message each streaming chat sent, until its turn ends: when the link drops, it tells
     * whether the computer got it (follow its run) or not (send it again once it can).
     */
    private final java.util.HashMap<String, FailedSend> inFlight = new java.util.HashMap<>();

    /** A sent message being edited in the composer; null when none. */
    private static final class EditingMessage {
        final String chatId;
        /** How many of the user's messages come after it. */
        final int after;
        /** Its text as sent (without attachment lines): how the computer finds the turn. */
        final String originalText;

        EditingMessage(String chatId, int after, String originalText) {
            this.chatId = chatId;
            this.after = after;
            this.originalText = originalText;
        }
    }

    private EditingMessage editing;

    /**
     * Per chat, the edit its last send carried ({text, after}) until that turn is answered:
     * a retry or resend of it carries it again, so the agent forgets the old version even
     * when the first attempt never reached the computer. The computer finds the old turn by
     * its text, so asking again once it is gone changes nothing.
     */
    private final java.util.HashMap<String, JSONObject> pendingEdits = new java.util.HashMap<>();

    /** Chats whose turn waits for the computer to be reachable again (see {@link #recheckSession}). */
    private final java.util.HashSet<String> waitingForHost = new java.util.HashSet<>();

    /** How often a message the computer never got is sent again by itself. */
    private static final int MAX_RESENDS = 3;

    Conversations(MainActivity act) {
        this.act = act;
    }

    void onSessionCheckpoint() {
        if (!act.sessionDirty || act.restoring) return;
        act.persistence.saveSessionNow();
    }

    private void onChatBusyWatchdogTick() {
        if (streamingChatIds.isEmpty()) return;
        long now = System.currentTimeMillis();
        java.util.ArrayList<String> timedOut = new java.util.ArrayList<>();
        for (String id : new java.util.ArrayList<>(streamingChatIds)) {
            Long last = chatStreamLastBumpMs.get(id);
            long age = last != null ? now - last : 0L;
            if (age < 180_000L) continue;
            timedOut.add(id);
        }
        for (String id : timedOut) {
            // Silence on the pipe is not a dead agent any more: the run belongs to the
            // bridge. Ask before writing the session off.
            recheckSession(id);
        }
        if (!streamingChatIds.isEmpty()) {
            act.saveHandler.postDelayed(chatBusyWatchdog, 15_000L);
        }
    }

    /** How long a message waits for the sync before it goes (see MainActivity#syncThen). */
    private static final long CHAT_SYNC_WAIT_MS = 6_000L;

    /** Retained transcript per chat; see {@link #trimChatLog}. */
    private static final int MAX_CHAT_LOG_CHARS = 250_000;

    ChatSession activeChat() {
        if (act.activeChatId == null) return null;
        for (ChatSession c : act.chats) {
            if (act.activeChatId.equals(c.id)) return c;
        }
        return null;
    }

    /**
     * Chat files another device wrote (names under chats/, from sync): new chats are added, a
     * known one takes the newer version, a deleted one goes. A chat streaming here is left alone.
     */
    /** Chat files sync brought while their chat was answering: taken in once the turn ends. */
    private final java.util.LinkedHashSet<String> pendingChatAdopt = new java.util.LinkedHashSet<>();

    /**
     * Takes in chat files sync brought (or removed). Nothing either device wrote is lost: a
     * copy that continues the chat here replaces it; one this chat here continues is left
     * for this one to go out over; a copy that went another way (both devices went on with
     * the chat) stays as a chat of its own beside it. A copy that is the beginning of this
     * one but newer was cut back on purpose on the other device (cleared), and is taken.
     */
    void adoptChatFiles(java.util.List<String> pulled, java.util.List<String> deleted) {
        boolean changed = false;
        for (String name : pulled) {
            try {
                java.io.File f = new java.io.File(act.chatsDir, name);
                if (!f.isFile()) continue;
                JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(f), java.nio.charset.StandardCharsets.UTF_8));
                String id = o.optString("id", "");
                if (id.isEmpty()) continue;
                if (streamingChatIds.contains(id)) {
                    pendingChatAdopt.add(name);
                    continue;
                }
                pendingChatAdopt.remove(name);
                ChatSession c = findChat(id);
                long updated = o.optLong("updatedAt", 0);
                String theirs = o.optString("log", "");
                if (c == null) {
                    c = new ChatSession(id, o.optString("title", "Chat"));
                    act.chats.add(c);
                } else {
                    String mine = c.log.toString();
                    boolean take;
                    ChatSync.Outcome what = ChatSync.decide(mine, c.updatedAt, theirs, updated,
                            ChatSync.sameMeta(c, o.optString("title", c.title), o.optString("projectPath", ""),
                                    o.optBoolean("pinned", false), o.has("model") ? o.optString("model", null) : null,
                                    o.has("effort") ? o.optString("effort", null) : null));
                    if (what == ChatSync.Outcome.SAME) {
                        act.persistence.chatAdopted(c);
                        continue;
                    } else if (what == ChatSync.Outcome.TAKE) {
                        take = true;
                    } else if (theirs.equals(mine)) {
                        take = false;
                    } else if (mine.startsWith(theirs)) {
                        // This one went on from where the other stopped: it stays (taking the other
                        // would drop what was added here), with a title the other gave it since.
                        if (updated > c.updatedAt) {
                            c.title = o.optString("title", c.title);
                            c.pinned = o.optBoolean("pinned", c.pinned);
                        }
                        take = false;
                    } else if (what == ChatSync.Outcome.KEEP) {
                        // Both went on, each its own way: one of the two keeps the chat and the other
                        // becomes a chat of its own, on the device it came from. Both devices pick the
                        // same one (see keepsChat), so it settles at once. Each used to keep its own,
                        // as the newer, and copy the other's beside it: the two sent the chat back and
                        // forth without end, with one more copy each time.
                        take = false;
                    } else {
                        // The other one keeps the chat; this device's own goes on as a chat of its own.
                        // Sync has written it to its file already when that is what was on disk
                        // (RemoteSync#splitChat); the name is the same then.
                        ChatSession own = new ChatSession(RemoteSync.splitChatId(c.id, mine), c.title + " (this device)");
                        own.log.append(mine);
                        own.updatedAt = c.updatedAt;
                        own.projectPath = c.projectPath;
                        own.pinned = c.pinned;
                        own.model = c.model;
                        own.effort = c.effort;
                        if (findChat(own.id) == null) act.chats.add(own);
                        take = true;
                    }
                    if (!take) {
                        // What is on disk now is known; this chat's own version goes out next.
                        act.persistence.chatDiskSeen(id);
                        if (!theirs.equals(mine)) c.updatedAt = Math.max(c.updatedAt, updated) + 1;
                        changed = true;
                        continue;
                    }
                }
                c.title = o.optString("title", c.title);
                c.log.setLength(0);
                c.log.append(theirs);
                c.updatedAt = updated > 0 ? updated : c.updatedAt;
                c.projectPath = o.optString("projectPath", "");
                c.pinned = o.optBoolean("pinned", false);
                c.model = o.has("model") ? o.optString("model", null) : null;
                c.effort = o.has("effort") ? o.optString("effort", null) : null;
                act.persistence.chatAdopted(c);
                changed = true;
                if (id.equals(act.activeChatId)) loadChatIntoUi(c);
            } catch (Exception ignored) {
                // An unreadable chat file is skipped; the next sync brings it again.
            }
        }
        for (String name : deleted) {
            String id = name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
            ChatSession c = findChat(id);
            if (c != null && !streamingChatIds.contains(id) && !id.equals(act.activeChatId)) {
                act.chats.remove(c);
                changed = true;
            }
        }
        if (changed) {
            refreshChatTabs();
            act.persistence.scheduleSave();
        }
    }

    /**
     * Chat files no chat here comes from: sync brought them just before the app was closed, and
     * the chats were never saved with them, so they were never shown (sync had them as done). Taken
     * in now, the way a pull takes them. Empty ones are left out: every device keeps an empty chat
     * per project, and taking in the others' only added clutter.
     */
    void adoptOrphanChatFiles() {
        java.io.File[] files = act.chatsDir != null ? act.chatsDir.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (files == null) return;
        java.util.List<String> orphans = new java.util.ArrayList<>();
        for (java.io.File f : files) {
            String id = f.getName().substring(0, f.getName().length() - 5);
            if (findChat(id) != null) continue;
            try {
                JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(f), java.nio.charset.StandardCharsets.UTF_8));
                if (!o.optString("log", "").isEmpty() && id.equals(o.optString("id", ""))) orphans.add(f.getName());
            } catch (Exception ignored) {
                // Unreadable: left for sync to bring again.
            }
        }
        if (orphans.isEmpty()) return;
        android.util.Log.i(MainActivity.TAG, "taking in " + orphans.size() + " chats that were synced but never shown");
        adoptChatFiles(orphans, java.util.Collections.emptyList());
    }

    /**
     * Two versions of one chat that each went on their own way: whether {@code mine} is the one
     * that keeps it. The same answer on both devices whatever their clocks: the longer one, and
     * between two of one length, the one that sorts last.
     */
    static boolean keepsChat(String mine, String theirs) {
        if (mine.length() != theirs.length()) return mine.length() > theirs.length();
        return mine.compareTo(theirs) > 0;
    }

    ChatSession findChat(String id) {
        if (id == null) return null;
        for (ChatSession c : act.chats) {
            if (id.equals(c.id)) return c;
        }
        return null;
    }

    void ensureDefaultChat() {
        String active = act.activeProjectPath != null ? act.activeProjectPath : "";
        // Prefer a normal workspace chat for the active project.
        ChatSession workspace = null;
        for (ChatSession c : act.chats) {
            String p = c.projectPath != null ? c.projectPath : "";
            if (p.equals(active) || (active.isEmpty() && p.isEmpty())) {
                workspace = c;
                break;
            }
        }
        if (workspace == null) {
            workspace = new ChatSession(newChatId(), "Chat");
            workspace.projectPath = active;
            act.chats.add(workspace);
        }
        if (act.activeChatId == null || findChat(act.activeChatId) == null) {
            act.activeChatId = workspace.id;
        }
    }

    static String newChatId() {
        return "c" + Long.toString(System.currentTimeMillis(), 36)
                + Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    void syncActiveFromUi() {
        ChatSession cur = activeChat();
        if (cur == null) return;
        // A save is not an edit: only a changed conversation counts as newer (and is sent again).
        boolean changed = !cur.log.toString().contentEquals(act.chatPlain);
        if (changed) {
            cur.log.setLength(0);
            cur.log.append(act.chatPlain);
        }
        if (act.chatInput != null) cur.draft = act.chatInput.getText().toString();
        if (changed) cur.updatedAt = System.currentTimeMillis();
    }

    private void loadChatIntoUi(ChatSession c) {
        if (c == null) return;
        act.activeChatId = c.id;
        act.chatPlain.setLength(0);
        act.chatPlain.append(c.log);
        if (act.chatInput != null) {
            act.chatInput.setText(c.draft != null ? c.draft : "");
            act.chatInput.setHint(act.chatIdleHint());
        }
        evalChatJs("setAll(" + JSONObject.quote(act.chatPlain.toString()) + ")");
        syncRetryButton();
        if (act.miniChat != null) act.miniChat.setTitle(c.title);
        refreshChatTabs();
        syncAgentActivity();
        syncChatRunState();
        refreshChatComposer();
        resumeRunningSessions();
    }

    void switchChat(String id) {
        if (id == null || id.equals(act.activeChatId)) return;
        ChatSession next = findChat(id);
        if (next == null) return;
        syncActiveFromUi();
        loadChatIntoUi(next);
        act.persistence.scheduleSave();
    }

    /** No message in it yet (and nothing running): what "New chat" would make anyway. */
    private boolean isEmptyChat(ChatSession c) {
        return c != null && c.log.toString().trim().isEmpty() && !isChatStreaming(c.id);
    }

    /**
     * Drops the active project's surplus empty chats (no messages, no draft), keeping one:
     * the open chat if it is empty, else the newest. Earlier builds let them pile up.
     */
    private void pruneExtraEmptyChats() {
        ChatSession keep = null;
        ChatSession active = findChat(act.activeChatId);
        if (chatBelongsToActiveProject(active) && isEmptyChat(active)) keep = active;
        java.util.List<ChatSession> extra = new java.util.ArrayList<>();
        for (ChatSession c : act.chats) {
            if (!chatBelongsToActiveProject(c) || !isEmptyChat(c) || c.pinned) continue;
            if (c.draft != null && !c.draft.trim().isEmpty()) continue;
            if (keep == null) keep = c;
            else if (c != keep) extra.add(c);
        }
        if (extra.isEmpty()) return;
        act.chats.removeAll(extra);
        refreshChatTabs();
        act.persistence.scheduleSave();
    }

    /**
     * A new chat in the active project — unless the project already has an empty one,
     * which is opened instead: one empty chat per project is enough.
     */
    void createNewChat() {
        syncActiveFromUi();
        pruneExtraEmptyChats();
        for (ChatSession existing : act.chats) {
            if (!chatBelongsToActiveProject(existing) || !isEmptyChat(existing)) continue;
            if (!existing.id.equals(act.activeChatId)) {
                loadChatIntoUi(existing);
                act.persistence.scheduleSave();
            }
            if (act.chatInput != null) act.chatInput.requestFocus();
            return;
        }
        ChatSession c = new ChatSession(newChatId(), "New chat");
        c.projectPath = act.activeProjectPath != null ? act.activeProjectPath : "";
        act.chats.add(0, c);
        loadChatIntoUi(c);
        act.persistence.scheduleSave();
    }

    private void deleteChat(String id) {
        if (isChatStreaming(id)) {
            stopChatForId(id);
        }
        // The assistant's chat is no project's: deleting it starts the conversation over
        // (the next call of the assistant makes a fresh one) and leaves the project's chats alone.
        ChatSession global = findChat(id);
        if (isGlobal(global)) {
            boolean wasActive = id.equals(act.activeChatId);
            act.chats.remove(global);
            act.bridge.resetAgent(id, new BridgeClient.Callback<Boolean>() {
                @Override public void onSuccess(Boolean v) { /* ok */ }
                @Override public void onError(String e) { /* ignore */ }
            });
            if (wasActive) {
                act.activeChatId = null;
                ensureDefaultChat();
                loadChatIntoUi(findChat(act.activeChatId));
            } else {
                refreshChatTabs();
            }
            act.persistence.scheduleSave();
            return;
        }
        // Count this project's chats; always keep at least one.
        int workspaceCount = 0;
        String activeProj = act.activeProjectPath != null ? act.activeProjectPath : "";
        for (ChatSession c : act.chats) {
            if (activeProj.equals(c.projectPath != null ? c.projectPath : "")) {
                workspaceCount++;
            }
        }
        if (workspaceCount <= 1) {
            ChatSession only = null;
            for (ChatSession c : act.chats) {
                if (activeProj.equals(c.projectPath != null ? c.projectPath : "")) {
                    only = c;
                    break;
                }
            }
            if (only == null) {
                only = new ChatSession(newChatId(), "Chat");
                only.projectPath = activeProj;
                act.chats.add(only);
            }
            only.log.setLength(0);
            only.draft = "";
            only.title = "Chat";
            only.pinned = false;
            only.updatedAt = System.currentTimeMillis();
            // Drop the agent session so the cleared UI starts a new conversation.
            act.bridge.resetAgent(only.id, new BridgeClient.Callback<Boolean>() {
                @Override public void onSuccess(Boolean v) { /* ok */ }
                @Override public void onError(String e) { /* ignore */ }
            });
            loadChatIntoUi(only);
            act.persistence.scheduleSave();
            return;
        }
        ChatSession victim = findChat(id);
        if (victim == null) return;
        boolean wasActive = id.equals(act.activeChatId);
        act.chats.remove(victim);
        act.bridge.resetAgent(id, new BridgeClient.Callback<Boolean>() {
            @Override public void onSuccess(Boolean v) { /* ok */ }
            @Override public void onError(String e) { /* ignore */ }
        });
        if (wasActive) {
            ChatSession next = null;
            for (ChatSession c : act.chats) {
                if (activeProj.equals(c.projectPath != null ? c.projectPath : "")) {
                    next = c;
                    break;
                }
            }
            loadChatIntoUi(next != null ? next : act.chats.get(0));
        } else {
            refreshChatTabs();
        }
        act.persistence.scheduleSave();
    }

    /** Counts as a change to the chat, so the pin goes to the other devices with it. */
    private void toggleChatPinned(ChatSession c) {
        c.pinned = !c.pinned;
        // Newer than the copies elsewhere, but it keeps its place by time.
        c.updatedAt++;
        refreshChatTabs();
        act.persistence.scheduleSave();
    }

    private void maybeUpdateChatTitle(String userMessage) {
        ChatSession cur = activeChat();
        if (cur == null) return;
        if (!"Chat".equals(cur.title) && !"New chat".equals(cur.title)) return;
        String t = userMessage == null ? "" : userMessage.trim().replace('\n', ' ');
        if (t.isEmpty()) return;
        t = t.replaceAll("\\s+", " ");
        if (t.length() > 28) {
            // Cut between words where one ends near the limit, not through a word.
            String head = t.substring(0, 27);
            int space = head.lastIndexOf(' ');
            t = (space >= 14 ? head.substring(0, space) : head).trim() + "…";
        }
        cur.title = t;
        refreshChatTabs();
    }

    /** What the chats drawer's search field holds; empty lists every chat. */
    private String chatSearchQuery = "";
    private Pattern chatSearchPattern;

    void setChatSearch(String query) {
        String q = query == null ? "" : query.trim().replaceAll("\\s+", " ");
        if (q.equals(chatSearchQuery)) return;
        chatSearchQuery = q;
        chatSearchPattern = q.isEmpty() ? null : Pattern.compile(
                Pattern.quote(q).replace(" ", "\\E\\s+\\Q"),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        refreshChatTabs();
    }

    /**
     * A line of what a chat says around the search's first hit in it, the hit marked, or
     * null when the chat does not mention it. A title match alone gives an empty line.
     */
    private CharSequence chatSearchSnippet(ChatSession c) {
        if (chatSearchPattern == null) return null;
        boolean inTitle = c.title != null && chatSearchPattern.matcher(c.title).find();
        Matcher m = chatSearchPattern.matcher(c.log);
        if (!m.find()) return inTitle ? "" : null;
        int from = Math.max(0, m.start() - 40);
        int to = Math.min(c.log.length(), m.end() + 90);
        // Start and end at whole words, and say so when cut.
        while (from > 0 && from < m.start() && !Character.isWhitespace(c.log.charAt(from - 1))) from++;
        String before = (from > 0 ? "…" : "") + c.log.substring(from, m.start());
        String hit = c.log.substring(m.start(), m.end());
        String after = c.log.substring(m.end(), to) + (to < c.log.length() ? "…" : "");
        // Read as text: markdown and LaTeX markup out, every run of space one space.
        before = before.replaceAll("[*`$#]+", "").replaceAll("\\s+", " ");
        hit = hit.replaceAll("\\s+", " ");
        after = after.replaceAll("[*`$#]+", "").replaceAll("\\s+", " ");
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(before);
        int start = sb.length();
        sb.append(hit);
        sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), start, sb.length(), 0);
        sb.setSpan(new android.text.style.ForegroundColorSpan(act.M3_PRIMARY), start, sb.length(), 0);
        sb.append(after);
        return sb;
    }

    /** What can be done with a chat: a long press on it in the drawer, a tap on its name at the top. */
    void showChatMenu(ChatSession session, View anchor) {
        new M3Menu(act)
                .add(R.drawable.ic_edit, "Rename", () -> beginRename(session))
                .add(R.drawable.ic_pin, session.pinned ? "Unpin" : "Pin", () -> toggleChatPinned(session))
                .addDestructive(R.drawable.ic_delete, "Delete…", () -> new M3Dialog.Builder(act)
                        .setMessage("Delete “" + session.title + "”?")
                        .setPositiveButton("Delete", (d, w) -> deleteChat(session.id))
                        .setNegativeButton("Cancel", null)
                        .show())
                .showUnder(anchor);
    }

    /** The chat whose name is a text field in the drawer at the moment. */
    private String renamingChatId;

    /** The name is edited where it stands: in the chat's row of the drawer. */
    private void beginRename(ChatSession session) {
        renamingChatId = session.id;
        act.chatView.showForRename();
    }

    /** Puts the name back as it was; false when none was being edited. */
    boolean cancelRename() {
        if (renamingChatId == null) return false;
        renamingChatId = null;
        act.hideSoftKeyboard();
        refreshChatTabs();
        return true;
    }

    private void finishRename(ChatSession session, String name) {
        if (!session.id.equals(renamingChatId)) return;
        String t = name.trim().replaceAll("\\s+", " ");
        if (!t.isEmpty() && !t.equals(session.title)) {
            session.title = t;
            // Newer than the copies elsewhere, so the name goes there, but it keeps its place by time.
            session.updatedAt++;
            if (act.miniChat != null && session.id.equals(act.activeChatId)) act.miniChat.setTitle(t);
            act.persistence.scheduleSave();
        }
        cancelRename();
    }

    private View renameField(ChatSession session) {
        android.widget.EditText f = new android.widget.EditText(act);
        f.setText(session.title);
        f.setSingleLine(true);
        f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        f.setTextColor(act.M3_ON_SURFACE);
        f.setBackground(null);
        f.setPadding(0, 0, 0, 0);
        f.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        f.setContentDescription("Chat name");
        f.setOnEditorActionListener((v, id, ev) -> {
            finishRename(session, f.getText().toString());
            return true;
        });
        f.setOnFocusChangeListener((v, has) -> {
            // Tapped elsewhere: what was typed counts, as anywhere a name is edited in place.
            if (!has) f.post(() -> finishRename(session, f.getText().toString()));
        });
        f.post(() -> {
            f.requestFocus();
            f.selectAll();
            act.showSoftKeyboard(f);
        });
        return f;
    }

    /** "Today", "Yesterday", "Previous 7 days", "Previous 30 days", then the month. */
    static String ageGroup(long at, long now) {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        java.time.LocalDate day = java.time.Instant.ofEpochMilli(at).atZone(zone).toLocalDate();
        java.time.LocalDate today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long days = java.time.temporal.ChronoUnit.DAYS.between(day, today);
        if (days <= 0) return "Today";
        if (days == 1) return "Yesterday";
        if (days <= 7) return "Previous 7 days";
        if (days <= 30) return "Previous 30 days";
        return day.format(java.time.format.DateTimeFormatter.ofPattern(
                day.getYear() == today.getYear() ? "MMMM" : "MMMM yyyy", java.util.Locale.ENGLISH));
    }

    private TextView groupLabel(String text) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(act.M3_ON_SURFACE_VARIANT);
        t.setPadding(act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_XL + 4),
                act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_MD));
        return t;
    }

    private android.graphics.drawable.Drawable rowBackground(boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(12));
        bg.setColor(active ? act.M3_SURFACE_CONTAINER_HIGHEST | 0xFF000000 : 0x00000000);
        return act.withHoverRipple(bg, false);
    }

    /** The first row of the drawer, where the other chat apps have it too. */
    private View newChatRow() {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(act.dp(44));
        row.setPadding(act.dp(MainActivity.SPACE_XL), 0, act.dp(MainActivity.SPACE_XL), 0);
        row.setBackground(rowBackground(false));
        ImageView icon = new ImageView(act);
        icon.setImageResource(R.drawable.ic_chat_add);
        icon.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE, PorterDuff.Mode.SRC_IN));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(act.dp(20), act.dp(20));
        ilp.rightMargin = act.dp(MainActivity.SPACE_XL);
        row.addView(icon, ilp);
        TextView t = new TextView(act);
        t.setText("New chat");
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(act.M3_ON_SURFACE);
        row.addView(t);
        row.setOnClickListener(v -> {
            createNewChat();
            act.chatView.hideChatTabsOverlay();
        });
        return row;
    }

    void refreshChatTabs() {
        if (act.chatTabsRow == null) return;
        act.chatTabsRow.removeAllViews();
        act.chatView.updateChatTitle();

        // Pinned chats first, then the rest; within each group the newest is on top. The
        // chats that belong to no project (the assistant's, quick chats) are listed wherever
        // you are, but in their place by time, not above everything. (act.chats itself is
        // in no useful order: new chats go in front, synced ones at the end.)
        java.util.List<ChatSession> listed = new java.util.ArrayList<>();
        for (ChatSession c : act.chats) {
            if (isGlobal(c) || chatBelongsToActiveProject(c)) listed.add(c);
        }
        java.util.Collections.sort(listed, Conversations::listOrder);
        java.util.Map<ChatSession, CharSequence> snippets = new java.util.HashMap<>();
        if (chatSearchPattern != null) {
            for (int i = listed.size() - 1; i >= 0; i--) {
                CharSequence snip = chatSearchSnippet(listed.get(i));
                if (snip == null) listed.remove(i);
                else snippets.put(listed.get(i), snip);
            }
            if (listed.isEmpty()) {
                TextView none = new TextView(act);
                none.setText("No chat here mentions “" + chatSearchQuery + "”");
                none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                none.setTextColor(act.M3_ON_SURFACE_VARIANT);
                none.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_MD),
                        act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_MD));
                act.chatTabsRow.addView(none, MainActivity.matchWrap());
            }
        }
        if (chatSearchPattern == null) act.chatTabsRow.addView(newChatRow(), MainActivity.matchWrap());
        String group = null;
        for (final ChatSession session : listed) {
            if (chatSearchPattern == null) {
                String g = session.pinned ? "Pinned" : ageGroup(session.updatedAt, System.currentTimeMillis());
                if (!g.equals(group)) act.chatTabsRow.addView(groupLabel(g), MainActivity.matchWrap());
                group = g;
            }
            boolean active = session.id.equals(act.activeChatId);
            boolean streaming = isChatStreaming(session.id);

            LinearLayout tab = new LinearLayout(act);
            tab.setOrientation(LinearLayout.HORIZONTAL);
            tab.setGravity(Gravity.CENTER_VERTICAL);
            tab.setPadding(act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_MD));
            tab.setMinimumHeight(act.dp(44));
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setSoundEffectsEnabled(true);
            tab.setBackground(rowBackground(active));

            if (streaming) {
                ProgressBar spin = new ProgressBar(act);
                spin.setIndeterminate(true);
                if (Build.VERSION.SDK_INT >= 21) {
                    spin.getIndeterminateDrawable().setColorFilter(
                            new PorterDuffColorFilter(act.M3_PRIMARY, PorterDuff.Mode.SRC_IN));
                }
                spin.setContentDescription("Answering");
                LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(act.dp(16), act.dp(16));
                spinLp.rightMargin = act.dp(MainActivity.SPACE_LG);
                tab.addView(spin, spinLp);
            }

            if (session.id.equals(renamingChatId)) {
                tab.addView(renameField(session), new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                tab.setClickable(false);
                act.chatTabsRow.addView(tab, MainActivity.matchWrap());
                continue;
            }

            TextView label = new TextView(act);
            label.setText(session.title);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            label.setTypeface(Typeface.create(active ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            label.setTextColor(act.M3_ON_SURFACE);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            CharSequence snippet = snippets.get(session);
            if (snippet != null && snippet.length() > 0) {
                // Searching: what the chat said, under its title.
                LinearLayout texts = new LinearLayout(act);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.addView(label, MainActivity.matchWrap());
                TextView snip = new TextView(act);
                snip.setText(snippet);
                snip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                snip.setTextColor(act.M3_ON_SURFACE_VARIANT);
                snip.setMaxLines(2);
                snip.setEllipsize(android.text.TextUtils.TruncateAt.END);
                snip.setPadding(0, act.dp(2), 0, 0);
                texts.addView(snip, MainActivity.matchWrap());
                tab.addView(texts, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            } else {
                tab.addView(label, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }

            if (session.pinned) {
                ImageView pin = new ImageView(act);
                pin.setImageResource(R.drawable.ic_pin);
                pin.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
                pin.setContentDescription("Pinned");
                LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(act.dp(16), act.dp(16));
                pinLp.leftMargin = act.dp(MainActivity.SPACE_SM);
                tab.addView(pin, pinLp);
            }

            LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tabLp.bottomMargin = act.dp(MainActivity.SPACE_XS);
            tab.setOnClickListener(v -> {
                switchChat(session.id);
                act.chatView.hideChatTabsOverlay();
            });
            tab.setOnLongClickListener(v -> {
                showChatMenu(session, v);
                return true;
            });
            act.chatTabsRow.addView(tab, tabLp);
        }
        act.chatView.refreshChatRunBanner();
    }

    /**
     * Any number of files of any type. Opened straight in the system file picker:
     * wrapped in a chooser, apps like Photos could take over and allow only one.
     */
    void openAttachmentPicker(String role) {
        act.pendingAttachRole = role == null ? "" : role;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            act.startActivityForResult(intent, MainActivity.REQ_PICK_ATTACHMENT);
        } catch (Exception e) {
            act.statusToast("No file picker available");
        }
    }

    /**
     * A file from the workspace, handed to the chat by path (the explorer's "Use as reference" /
     * "Use as learning goal"). Nothing is uploaded: the computer reads its synced copy. It rides
     * along with the next message, which it can also be the whole of.
     */
    void attachWorkspaceFile(String path, String role) {
        attachWorkspaceFile(path, role, false);
    }

    /** A file or a whole folder; a folder goes by path only, for the agent to look into. */
    void attachWorkspaceFile(String path, String role, boolean isDir) {
        if (path == null || path.isEmpty()) return;
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (!act.aiEnabled || !act.computers.hasHost()) {
            act.snackbar("Needs a connected computer", false);
            return;
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        for (int i = act.pendingAttachments.size() - 1; i >= 0; i--) {
            if (path.equals(act.pendingAttachments.get(i).workspacePath)) act.pendingAttachments.remove(i);
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        String mime = isDir ? PendingAttachment.FOLDER_MIME
                : lower.endsWith(".pdf") ? "application/pdf"
                : lower.endsWith(".md") || lower.endsWith(".markdown") ? "text/markdown"
                : lower.endsWith(".txt") || lower.endsWith(".tex") ? "text/plain"
                : "application/octet-stream";
        PendingAttachment a = new PendingAttachment(name, mime, null, false, false, path);
        a.role = role == null ? "" : role;
        act.pendingAttachments.add(a);
        refreshAttachRow();
        if (act.zenMode) act.zen.exitZenMode();
        if (act.chatCollapsed) act.chatView.animateChatToExpanded(act.chatView.chatPanelWidth());
    }

    /** One picked file as an attachment; any type. Null when it is empty. */
    PendingAttachment readAttachment(Uri uri, String mimeType, String name) throws Exception {
        byte[] bytes;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("cannot read it");
            bytes = readAll(in, 20_000_000);
        }
        if (bytes == null || bytes.length == 0) return null;
        boolean image = mimeType != null && mimeType.startsWith("image/");
        if (name == null || name.isEmpty()) name = image ? "image.png" : "attachment.bin";
        return new PendingAttachment(name, mimeType, bytes, image);
    }

    void addSelectionScreenshotToChat() {
        if (act.canvas == null) return;
        android.graphics.RectF bounds = act.canvas.getCaptureBoundsWorld();
        if (bounds == null) return;
        byte[] png = act.canvas.captureRegionPng(bounds, 1600);
        if (png == null || png.length == 0) {
            appendChat("warn", "screenshot failed");
            return;
        }
        act.pendingAttachments.add(new PendingAttachment("selection.png", "image/png", png, true));
        refreshAttachRow();
        if (act.chatCollapsed) act.chatView.toggleChatCollapsed();
    }

    /** Workspace path of a chat that belongs to no project but the whole workspace. */
    static final String GLOBAL = ".";
    /** The assistant's chat: the same id on every device, so sync keeps one conversation. */
    static final String ASSISTANT_ID = "assistant";

    /** A chat across all projects (the assistant's), run by the computer at the top of the workspace. */
    /** The chat list's order: pinned above the others, newest on top in each group. */
    static int listOrder(ChatSession a, ChatSession b) {
        if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
        if (a.updatedAt != b.updatedAt) return Long.compare(b.updatedAt, a.updatedAt);
        return a.id.compareTo(b.id);
    }

    static boolean isGlobal(ChatSession c) {
        return c != null && GLOBAL.equals(c.projectPath);
    }

    /**
     * The assistant's chat (Settings → Default apps → Digital assistant app, the "Quick chat"
     * shortcut): made on first use. The transcript of the separate assistant window this
     * replaced is taken over, so nothing said there is lost.
     */
    ChatSession assistantChat() {
        ChatSession c = findChat(ASSISTANT_ID);
        if (c != null) return c;
        c = new ChatSession(ASSISTANT_ID, "Assistant");
        c.projectPath = GLOBAL;
        try {
            java.io.File old = new java.io.File(Profiles.filesDir(act, Profiles.active(act)), "assistant_chat.txt");
            if (old.isFile()) {
                c.log.append(new String(java.nio.file.Files.readAllBytes(old.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
                        .remove("assistantChatId").remove("assistantPendingTurn").apply();
            }
        } catch (Exception ignored) {
            // Nothing to take over.
        }
        act.chats.add(0, c);
        return c;
    }

    /**
     * Takes over the chats made in the Quick chat popup ({@link AssistActivity}) as chats of
     * the workspace, so they sync and can be continued here; {@code openId} (its "Open in
     * chat") is then opened in the chat panel, with {@code draft} in the input; an empty
     * {@code openId} (the popup had no messages yet) opens the panel on the current chat. A chat whose
     * reply is still on its way is followed on the computer like any running chat.
     */
    void importQuickChats(String openId, String draft) {
        if (act.isDead() || act.chatInput == null) return;
        // The transcript of the earlier single assistant chat, if still there, becomes a chat of its own.
        if (new java.io.File(Profiles.filesDir(act, Profiles.active(act)), "assistant_chat.txt").isFile()) {
            assistantChat();
        }
        boolean added = false;
        boolean running = false;
        for (AssistChat.Saved q : AssistChat.pending(act)) {
            if (q.raw.trim().isEmpty()) {
                AssistChat.taken(act, q);
                continue;
            }
            ChatSession c = findChat(q.id);
            if (c == null) {
                c = new ChatSession(q.id, AssistChat.titleOf(q.raw));
                c.projectPath = GLOBAL;
                c.log.append(q.raw);
                c.updatedAt = q.modified;
                act.chats.add(0, c);
                added = true;
            } else if (!isChatStreaming(q.id) && q.modified > c.updatedAt
                    && !c.log.toString().contentEquals(q.raw)) {
                // Asked again in the popup after it was taken over once.
                c.log.setLength(0);
                c.log.append(q.raw);
                c.updatedAt = q.modified;
                if (q.id.equals(act.activeChatId)) {
                    act.chatPlain.setLength(0);
                    act.chatPlain.append(q.raw);
                    evalChatJs("setAll(" + JSONObject.quote(act.chatPlain.toString()) + ")");
                }
                added = true;
            }
            if (q.busy) running = true;
            AssistChat.taken(act, q);
        }
        // "Open in chat": that chat, or the open one when it was empty (or is gone).
        ChatSession open = null;
        if (openId != null) {
            open = openId.isEmpty() ? null : findChat(openId);
            if (open == null) open = findChat(act.activeChatId);
        }
        if (open != null) {
            if (act.zenMode) act.zen.exitZenMode();
            if (!open.id.equals(act.activeChatId)) {
                syncActiveFromUi();
                loadChatIntoUi(open);
            }
            if (draft != null && !draft.isEmpty() && act.chatInput.getText().length() == 0) {
                act.chatInput.setText(draft);
                act.chatInput.setSelection(draft.length());
            }
            if (act.chatCollapsed) act.chatView.animateChatToExpanded(act.chatView.chatPanelWidth());
        } else if (added) {
            refreshChatTabs();
        }
        if (added || open != null) act.persistence.scheduleSave();
        if (running) resumeRunningSessions();
    }

    boolean chatBelongsToActiveProject(ChatSession c) {
        if (c == null) return false;
        String p = c.projectPath != null ? c.projectPath : "";
        String active = act.activeProjectPath != null ? act.activeProjectPath : "";
        return p.equals(active);
    }

    void ensureChatsForActiveProject() {
        String active = act.activeProjectPath != null ? act.activeProjectPath : "";
        ChatSession workspace = null;
        for (ChatSession c : act.chats) {
            if (active.equals(c.projectPath != null ? c.projectPath : "")) {
                workspace = c;
                break;
            }
        }
        if (workspace == null && !active.isEmpty()) {
            workspace = new ChatSession(newChatId(), "Chat");
            workspace.projectPath = active;
            act.chats.add(workspace);
        }
        if (workspace != null) {
            if (act.activeChatId == null || findChat(act.activeChatId) == null
                    || (!chatBelongsToActiveProject(findChat(act.activeChatId)) && !isGlobal(findChat(act.activeChatId)))) {
                loadChatIntoUi(workspace);
            } else {
                refreshChatTabs();
            }
        } else {
            refreshChatTabs();
        }
        pruneExtraEmptyChats();
    }

    /**
     * Sends {@code msg} through the normal chat without disturbing a draft that sits
     * in its input. If the chat cannot take it now, it is left there as the draft.
     */
    void sendTextViaChat(String msg) {
        if (act.chatInput == null || msg == null || msg.trim().isEmpty()) return;
        // Never lost: when the save fails, the words wait in the composer.
        if (appendInstead(msg, null, this::restoreToInput)) return;
        String keep = act.chatInput.getText() != null ? act.chatInput.getText().toString() : "";
        if (isActiveChatStreaming()) {
            act.chatInput.setText(keep.isEmpty() ? msg : keep + " " + msg);
            act.snackbar("Dictation kept in the chat input", false);
            return;
        }
        act.chatInput.setText(msg.trim());
        sendChat();
        act.chatInput.setText(keep);
    }

    /** Quote selected PDF text into the message box and bring the chat up. */
    void addPdfQuoteToChat(String text) {
        if (act.chatInput == null || text == null || text.trim().isEmpty()) return;
        StringBuilder quote = new StringBuilder();
        for (String line : text.trim().split("\n")) quote.append("> ").append(line).append('\n');
        android.text.Editable ed = act.chatInput.getText();
        String prefix = ed.length() > 0 && ed.charAt(ed.length() - 1) != '\n' ? "\n" : "";
        ed.append(prefix).append(quote).append('\n');
        act.chatInput.setSelection(ed.length());
        if (act.zenMode) act.zen.exitZenMode();
        if (act.chatCollapsed) act.chatView.animateChatToExpanded(act.chatView.chatPanelWidth());
    }

    /** A text field or web view owns the keyboard — leave Ctrl+X/C/V to it. */
    boolean chatInputHasFocus() {
        View f = act.getCurrentFocus();
        return f instanceof android.widget.EditText || f instanceof WebView
                || (f instanceof TextView && ((TextView) f).isTextSelectable());
    }

    void ingestClipboardAttachments() {
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return;
        ClipData clip = cm.getPrimaryClip();
        if (clip != null) ingestClipData(clip);
    }

    private void ingestClipData(ClipData clip) {
        if (clip == null) return;
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            Uri uri = item.getUri();
            if (uri != null) {
                addAttachmentFromUri(uri, guessMime(clip, i, uri));
                continue;
            }
            // Some apps put a content URI only in the Intent.
            if (item.getIntent() != null && item.getIntent().getData() != null) {
                Uri intentUri = item.getIntent().getData();
                addAttachmentFromUri(intentUri, guessMime(clip, i, intentUri));
            }
        }
        refreshAttachRow();
    }

    String guessMime(ClipData clip, int index, Uri uri) {
        String mime = null;
        if (clip.getDescription() != null && index < clip.getDescription().getMimeTypeCount()) {
            mime = clip.getDescription().getMimeType(index);
        }
        if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)
                || "*/*".equals(mime) || mime.startsWith("text/uri")) {
            String resolved = act.getContentResolver().getType(uri);
            if (resolved != null) mime = resolved;
        }
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
        return mime;
    }

    void addAttachmentFromUri(Uri uri, String mimeType) {
        try {
            ContentResolver cr = act.getContentResolver();
            String name = queryDisplayName(uri);
            byte[] data;
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return;
                data = readAll(in, 20_000_000);
            }
            if (data == null || data.length == 0) return;
            boolean image = mimeType != null && mimeType.startsWith("image/");
            if (name == null || name.isEmpty()) {
                name = image ? "image.png" : "document.bin";
            }
            // Avoid duplicates of the exact same bytes+name in one compose.
            for (PendingAttachment existing : act.pendingAttachments) {
                if (existing.name.equals(name) && existing.data.length == data.length) return;
            }
            act.pendingAttachments.add(new PendingAttachment(name, mimeType, data, image));
        } catch (Exception e) {
            appendChat("warn", "paste failed: " + e.getMessage());
        }
    }

    String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = act.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : null;
    }

    static byte[] readAll(InputStream in, int max) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > max) throw new Exception("over " + (max / 1_000_000) + " MB");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** The + button keeps its plain look; the toggles show their state in its menu. */
    void refreshAttachButton() {
        if (act.chatAttachButton == null) return;
        act.applyIconSelected(act.chatAttachButton, false);
    }

    /** Asked of the agent, after the message, while the Visualization toggle is on. */
    static final String VISUALIZE_ASK =
            "\n\n(Answer this with an interactive visualization, embedded in the chat.)";

    boolean attachRowHasContent() {
        return !act.pendingAttachments.isEmpty() || act.offeredClipImage != null;
    }

    /** A square, rounded preview of an image, {@code sizeDp} wide; null if it cannot be read. */
    private android.graphics.drawable.Drawable thumbnailDrawable(byte[] data, int sizeDp) {
        try {
            int px = act.dp(sizeDp);
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (Math.min(o.outWidth, o.outHeight) / (sample * 2) >= px) sample *= 2;
            o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = sample;
            android.graphics.Bitmap full = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (full == null) return null;
            // Centre-cropped onto white, so ink on transparent stays readable.
            android.graphics.Bitmap sq = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(sq);
            c.drawColor(android.graphics.Color.WHITE);
            float k = Math.max(px / (float) full.getWidth(), px / (float) full.getHeight());
            float w = full.getWidth() * k, h = full.getHeight() * k;
            c.drawBitmap(full, null, new android.graphics.RectF((px - w) / 2f, (px - h) / 2f, (px + w) / 2f, (px + h) / 2f),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            full.recycle();
            android.graphics.drawable.BitmapDrawable bd = new android.graphics.drawable.BitmapDrawable(act.getResources(), sq);
            bd.setBounds(0, 0, px, px);
            return bd;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The picture copied last (a screenshot or handwriting), waiting to be added to the message. */
    private void addScreenshotOfferChip() {
        TextView chip = new TextView(act);
        chip.setText("Add from clipboard");
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        chip.setSingleLine(true);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinHeight(act.dp(40));
        chip.setPadding(act.dp(MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_MD), 0);
        chip.setContentDescription("Add what you copied to the message");
        chip.setTextColor(act.M3_ON_PRIMARY_CONTAINER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(8));
        bg.setColor(act.M3_PRIMARY_CONTAINER);
        android.graphics.drawable.Drawable thumb = thumbnailDrawable(act.offeredClipImage, 28);
        if (thumb == null) {
            thumb = act.getDrawable(R.drawable.ic_image).mutate();
            thumb.setTint(act.M3_ON_PRIMARY_CONTAINER);
            thumb.setBounds(0, 0, act.dp(18), act.dp(18));
        }
        chip.setCompoundDrawablesRelative(thumb, null, null, null);
        chip.setCompoundDrawablePadding(act.dp(MainActivity.SPACE_SM));
        chip.setBackground(act.withHoverRipple(bg, false));
        chip.setOnClickListener(v -> {
            byte[] png = act.offeredClipImage;
            act.offeredClipImage = null;
            if (png != null) {
                act.pendingAttachments.add(new PendingAttachment(act.offeredClipName, "image/png", png, true));
            }
            refreshAttachRow();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        act.attachRow.addView(chip, lp);
    }

    void refreshAttachRow() {
        act.chatView.syncSendLook();
        if (act.attachRow == null) return;
        act.attachRow.removeAllViews();
        if (act.attachScroll != null) {
            act.attachScroll.setVisibility(attachRowHasContent() ? View.VISIBLE : View.GONE);
        }
        if (act.offeredClipImage != null) addScreenshotOfferChip();
        for (int i = 0; i < act.pendingAttachments.size(); i++) {
            final int index = i;
            PendingAttachment a = act.pendingAttachments.get(i);
            // Material 3 input chip: kind icon, name, close icon; 8dp corners.
            TextView chip = new TextView(act);
            chip.setText(a.role.equals("reference") ? "Reference · " + a.name
                    : a.role.equals("goal") ? "Goal · " + a.name : a.name);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setSingleLine(true);
            chip.setMaxWidth(act.dp(220));
            chip.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setMinHeight(act.dp(32));
            chip.setPadding(act.dp(MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_SM), 0);
            chip.setContentDescription("Remove " + a.name);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(8));
            int fg;
            if (a.script) {
                bg.setColor(act.M3_PRIMARY_CONTAINER);
                fg = act.M3_ON_PRIMARY_CONTAINER;
            } else if (a.image) {
                bg.setColor(act.M3_SECONDARY_CONTAINER);
                fg = act.M3_ON_SURFACE;
            } else {
                bg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
                fg = act.M3_ON_SURFACE;
            }
            chip.setTextColor(fg);
            android.graphics.drawable.Drawable kind = act.getDrawable(a.script ? R.drawable.ic_script
                    : a.image ? R.drawable.ic_image
                    : a.isFolder() ? R.drawable.ic_folder
                    : a.workspacePath != null ? R.drawable.ic_file : R.drawable.ic_pdf).mutate();
            kind.setTint(fg);
            kind.setBounds(0, 0, act.dp(18), act.dp(18));
            android.graphics.drawable.Drawable x = act.getDrawable(R.drawable.ic_close).mutate();
            x.setTint(fg);
            x.setBounds(0, 0, act.dp(16), act.dp(16));
            if (a.image && a.data != null) {
                android.graphics.drawable.Drawable thumb = thumbnailDrawable(a.data, 28);
                if (thumb != null) {
                    kind = thumb;
                    chip.setMinHeight(act.dp(40));
                }
            }
            chip.setCompoundDrawablesRelative(kind, null, x, null);
            chip.setCompoundDrawablePadding(act.dp(MainActivity.SPACE_SM));
            chip.setBackground(act.withHoverRipple(bg, false));
            chip.setOnClickListener(v -> {
                act.pendingAttachments.remove(index);
                refreshAttachRow();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
            act.attachRow.addView(chip, lp);
        }
    }

    /** A small JPEG of an image attachment, base64, for the preview shown in the chat bubble. */
    static String thumbnailBase64(byte[] data) {
        if (data == null || data.length == 0) return null;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 480) sample *= 2;
            o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = sample;
            android.graphics.Bitmap full = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (full == null) return null;
            float k = Math.min(1f, 240f / Math.max(full.getWidth(), full.getHeight()));
            android.graphics.Bitmap small = k < 1f
                    ? android.graphics.Bitmap.createScaledBitmap(full, Math.max(1, Math.round(full.getWidth() * k)),
                            Math.max(1, Math.round(full.getHeight() * k)), true)
                    : full;
            // JPEG has no alpha: ink on transparent would go black.
            android.graphics.Bitmap flat = android.graphics.Bitmap.createBitmap(small.getWidth(), small.getHeight(),
                    android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(flat);
            c.drawColor(android.graphics.Color.WHITE);
            c.drawBitmap(small, 0, 0, null);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            flat.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos);
            if (small != full) small.recycle();
            full.recycle();
            flat.recycle();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The menu on one of the user's sent messages (tapped in the chat): edit it where it is,
     * send it again, copy it. {@code x}/{@code y} are the tap in the chat view's pixels.
     */
    void showMessageMenu(int after, float x, float y) {
        final String chatId = act.activeChatId;
        final WebView web = act.chatWeb;
        if (chatId == null || web == null || web.getWindowToken() == null) return;
        ChatEdit.Found found = ChatEdit.find(chatLogPlain(chatId), after);
        if (found == null) return;
        final ChatResend.Turn turn = ChatResend.parseMessage(found.body);
        M3Menu menu = new M3Menu(act);
        menu.add(R.drawable.ic_edit, "Edit", () -> beginEditMessage(after));
        menu.add(R.drawable.ic_send, "Resend", () -> resendMessage(after));
        VoiceMode.get(act).addReadItems(menu, false, act.bridge, turn.text);
        if (!turn.text.isEmpty()) {
            menu.add(R.drawable.ic_copy, "Copy", () -> {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Message", turn.text));
            });
        }
        int[] wl = new int[2];
        web.getLocationOnScreen(wl);
        menu.showAt(web, wl[0] + Math.min(Math.max(0f, x), web.getWidth()),
                wl[1] + Math.min(Math.max(0f, y), web.getHeight()));
    }

    /**
     * A message was tapped where it has no edit menu (a reply, or one of yours in the floating
     * chat): its menu reads it aloud or copies it. {@code webId} names the web view ("main",
     * "mini"); both show the chat on screen. {@code who} is "agent" or "you", {@code after}
     * how many of that kind follow it.
     */
    void showReadMenu(String webId, String who, int after, float x, float y) {
        final String chatId = act.activeChatId;
        WebView web = "mini".equals(webId) && act.miniChat != null ? act.miniChat.webView() : act.chatWeb;
        if (chatId == null || web == null || web.getWindowToken() == null) return;
        String plain = chatLogPlain(chatId);
        String text;
        if ("agent".equals(who)) {
            text = replyText(plain, after);
        } else {
            ChatEdit.Found found = ChatEdit.find(plain, after);
            text = found != null ? ChatResend.parseMessage(found.body).text : null;
        }
        if (text == null) return;
        final String said = text.trim();
        M3Menu menu = new M3Menu(act);
        VoiceMode.get(act).addReadItems(menu, false, act.bridge, said);
        if (!said.isEmpty()) {
            menu.add(R.drawable.ic_copy, "Copy", () -> {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Message", said));
            });
        }
        if (menu.isEmpty()) return;
        int[] wl = new int[2];
        web.getLocationOnScreen(wl);
        menu.showAt(web, wl[0] + Math.min(Math.max(0f, x), web.getWidth()),
                wl[1] + Math.min(Math.max(0f, y), web.getHeight()));
    }

    /** The reply with {@code after} replies after it; "" while it is only a placeholder. */
    private static String replyText(String plain, int after) {
        String text = ChatEdit.findReply(plain, after);
        return text != null && isStandIn(text.trim()) ? "" : text;
    }

    /** A button under a reply (see {@link ChatJsBridge.Host#replyAction}). */
    void replyAction(String action, int after) {
        VoiceMode voice = VoiceMode.get(act);
        if ("stop".equals(action)) {
            voice.stop();
            return;
        }
        String chatId = act.activeChatId;
        if (chatId == null) return;
        String plain = chatLogPlain(chatId);
        if ("again".equals(action)) {
            // The newest question asked once more; its answer is replaced.
            ChatEdit.Found found = after == 0 ? ChatEdit.find(plain, 0) : null;
            if (found != null) sendEditedMessage(0, ChatResend.parseMessage(found.body).text);
            return;
        }
        String text = replyText(plain, after);
        if (text == null || text.trim().isEmpty()) return;
        if ("copy".equals(action)) copyText(text.trim());
        else if ("read".equals(action)) {
            if (act.bridge == null) act.snackbar("Reading aloud needs your computer", false);
            else voice.speakMessage(false, act.bridge, text.trim());
        }
    }

    void copyText(String text) {
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Message", text));
    }

    /** Opens one of the user's sent messages for editing in its own bubble. */
    void beginEditMessage(int after) {
        final String chatId = act.activeChatId;
        if (chatId == null) return;
        if (isChatStreaming(chatId)) {
            act.snackbar("Wait for the answer (or stop it) before editing a message", false);
            return;
        }
        ChatEdit.Found found = ChatEdit.find(chatLogPlain(chatId), after);
        if (found == null) return;
        ChatResend.Turn turn = ChatResend.parseMessage(found.body);
        evalChatJs("beginInlineEdit(" + after + "," + JSONObject.quote(turn.text) + ")");
        // The field in the bubble has the focus once the page has run that: bring the keyboard.
        final WebView web = act.chatWeb;
        if (web != null) web.postDelayed(() -> {
            if (!act.isDead()) act.showSoftKeyboard(web);
        }, 150);
    }

    /** Back: closes the edit open in a bubble of the main chat, the message as it was. */
    boolean backFromEditMessage() {
        if (!act.chatMessageEditing) return false;
        act.chatMessageEditing = false;
        evalChatJs("endInlineEdit()");
        act.hideSoftKeyboard();
        return true;
    }

    /**
     * An edit made in the bubble was sent: {@code text} (with the message's images, from their
     * previews) replaces that message and everything after it, in the chat and in what the
     * agent remembers. The composer keeps whatever was being written there.
     */
    void sendEditedMessage(int after, String text) {
        final String chatId = act.activeChatId;
        if (chatId == null || act.chatInput == null) return;
        if (isChatStreaming(chatId)) {
            act.snackbar("Wait for the answer (or stop it) before editing a message", false);
            return;
        }
        if (act.dictation.chatDictating()) {
            act.snackbar("Finish dictating first", false);
            return;
        }
        ChatEdit.Found found = ChatEdit.find(chatLogPlain(chatId), after);
        if (found == null) {
            evalChatJs("endInlineEdit()");
            return;
        }
        ChatResend.Turn turn = ChatResend.parseMessage(found.body);
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() && turn.images.isEmpty()) {
            act.snackbar("Write something to send", false);
            return;
        }
        evalChatJs("endInlineEdit()");
        sendFromMessage(t, imageAttachments(turn), new EditingMessage(chatId, after, turn.text));
        noteWhatDidNotGo(turn);
    }

    /**
     * Sends one of the user's messages again, as a new message at the end of the chat. When
     * it is the last one and its answer failed, the failed turn is retried in place instead.
     */
    void resendMessage(int after) {
        final String chatId = act.activeChatId;
        if (chatId == null || act.chatInput == null) return;
        if (isChatStreaming(chatId)) {
            act.snackbar("Wait for the answer (or stop it) before sending again", false);
            return;
        }
        if (act.dictation.chatDictating()) {
            act.snackbar("Finish dictating first", false);
            return;
        }
        if (after == 0 && ChatResend.failedTurn(chatLogPlain(chatId)) != null) {
            retryFailedSend();
            return;
        }
        ChatEdit.Found found = ChatEdit.find(chatLogPlain(chatId), after);
        if (found == null) return;
        ChatResend.Turn turn = ChatResend.parseMessage(found.body);
        if (turn.isEmpty()) {
            act.snackbar(turn.lost.isEmpty() ? "Nothing to send again"
                    : "Attach " + String.join(", ", turn.lost) + " again and send", false);
            return;
        }
        sendFromMessage(turn.text, imageAttachments(turn), null);
        noteWhatDidNotGo(turn);
    }

    /** A sent message's images, from the previews in its bubble, as attachments. */
    private static java.util.List<PendingAttachment> imageAttachments(ChatResend.Turn turn) {
        java.util.List<PendingAttachment> out = new java.util.ArrayList<>();
        for (String[] img : turn.images) {
            try {
                byte[] data = Base64.decode(img[1], Base64.DEFAULT);
                String name = img[0].toLowerCase(java.util.Locale.ROOT).matches(".*\\.(jpe?g)$")
                        ? img[0] : img[0] + ".jpg";
                out.add(new PendingAttachment(name, "image/jpeg", data, true));
            } catch (Exception ignored) {
                // a preview that does not decode is left out
            }
        }
        return out;
    }

    private void noteWhatDidNotGo(ChatResend.Turn turn) {
        if (!turn.lost.isEmpty()) {
            act.snackbar("Sent without " + String.join(", ", turn.lost)
                    + " \u2014 attach it again if the agent needs it", false);
        } else if (!turn.images.isEmpty()) {
            act.snackbar("Images went again as their previews", false);
        }
    }

    /**
     * Sends {@code text} with {@code attachments} as if typed in the composer (replacing a
     * message when {@code edit} is set), then gives the composer back what it held.
     */
    private void sendFromMessage(String text, java.util.List<PendingAttachment> attachments,
            EditingMessage edit) {
        String draft = act.chatInput.getText().toString();
        java.util.List<PendingAttachment> draftAttachments = new java.util.ArrayList<>(act.pendingAttachments);
        act.pendingAttachments.clear();
        act.pendingAttachments.addAll(attachments);
        act.chatInput.setText(text);
        editing = edit;
        try {
            sendChat();
        } finally {
            editing = null;
            act.chatInput.setText(draft);
            act.chatInput.setSelection(draft.length());
            act.pendingAttachments.clear();
            act.pendingAttachments.addAll(draftAttachments);
            refreshAttachRow();
        }
    }

    /**
     * When {@code msg} is the command "add this to xyz.md" ({@link AppendCommand}), appends
     * what it says to that file (in the active chat's project, else found or made there) and
     * returns true: the message goes nowhere near the chat. {@code clear} (may be null) empties
     * where it was typed once it is on its way; should the save fail, {@code restore} gets the
     * message back. A command with nothing to add stays where it was typed.
     */
    boolean appendInstead(String msg, Runnable clear, java.util.function.Consumer<String> restore) {
        if (extensionCommandInstead(msg, clear)) return true;
        if (countInstead(msg, clear, restore)) return true;
        AppendCommand.Parsed p = AppendCommand.parse(msg);
        if (p == null) return false;
        String fileName = AppendCommand.fileName(p.name);
        if (p.content.isEmpty()) {
            act.snackbar("Nothing to add to " + fileName + " — say what goes in it", false);
            return true;
        }
        ChatSession chat = activeChat();
        String project = chat != null && chat.projectPath != null && !chat.projectPath.isEmpty()
                ? chat.projectPath
                : act.activeProjectPath;
        File root = Profiles.localWorkspaceRoot(act);
        File lock = new File(act.getNoBackupFilesDir(), "append-command.lock");
        if (clear != null) clear.run();
        AppendCommand.saveLater(root, project, p, lock, (file, error) -> {
            if (file != null) LocalWorkspace.changedOutside(root);
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                if (error != null) {
                    android.util.Log.w("InksideAppend", "could not append to " + fileName, error);
                    // Nothing was lost: the text goes back where it was typed.
                    if (restore != null) restore.accept(msg);
                    act.snackbar("Could not add to " + fileName + ": " + error.getMessage(), true);
                } else if (file != null) {
                    act.snackbar("Added to " + AppendCommand.relPath(root, file), false);
                }
            });
        });
        return true;
    }

    /**
     * When {@code msg} is an extension's chat command ({@link ExtensionCommands}: "noise",
     * "stop" while its sound plays), runs its action here and shows what it says; true then,
     * and the message goes nowhere near the chat.
     */
    private boolean extensionCommandInstead(String msg, Runnable clear) {
        ExtensionCommands.Hit hit = ExtensionCommands.find(act, msg);
        if (hit == null) return false;
        if (clear != null) clear.run();
        String name = hit.ext.name;
        ExtensionCalls.runHere(act, hit.ext.id, hit.command.action, hit.args, (ok, message, data) ->
                act.runOnUiThread(() -> {
                    if (act.isDead()) return;
                    String text = message != null && !message.isEmpty() ? message : (ok ? name + ": done" : name + " failed");
                    act.snackbar(ok ? text : name + ": " + text, !ok);
                }));
        return true;
    }

    /**
     * When {@code msg} is a counter command ({@link CountCommand}: "count a", "count a++",
     * "count a += 3", "count a = 5"), carries it out on counters.md at the top of the workspace
     * and shows the count; true then, and the message goes nowhere near the chat.
     */
    private boolean countInstead(String msg, Runnable clear, java.util.function.Consumer<String> restore) {
        CountCommand.Parsed p = CountCommand.parse(msg);
        if (p == null) return false;
        File root = Profiles.localWorkspaceRoot(act);
        File lock = new File(act.getNoBackupFilesDir(), "count-command.lock");
        if (clear != null) clear.run();
        CountCommand.runLater(root, p, lock, (result, error) -> {
            if (error == null && p.op != CountCommand.Op.SHOW && p.op != CountCommand.Op.SHOW_ALL) {
                LocalWorkspace.changedOutside(root);
            }
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                if (error != null) {
                    android.util.Log.w("InksideCount", "counter " + p.letter, error);
                    if (restore != null) restore.accept(msg);
                    act.snackbar("Could not count: " + error.getMessage(), true);
                } else {
                    act.snackbar(CountCommand.message(p, result), p.op == CountCommand.Op.SHOW_ALL);
                }
            });
        });
        return true;
    }

    /** Puts {@code msg} back in the composer, after what is there now. */
    private void restoreToInput(String msg) {
        if (act.chatInput == null) return;
        String now = act.chatInput.getText().toString();
        act.chatInput.setText(now.trim().isEmpty() ? msg : now + " " + msg);
        act.chatInput.setSelection(act.chatInput.getText().length());
    }

    void sendChat() {
        // Send pressed mid-dictation: stop, wait for the transcript, then send it. Only a
        // dictation for the chat; one for a text box goes on and ends up in that box.
        if (act.dictation.chatDictating()) {
            act.sendAfterDictation = true;
            if (act.voiceRecorder != null) act.dictation.stopVoiceRecording(true);
            return;
        }
        String msg = act.chatInput.getText().toString().trim();
        // "Add this to ideas.md": into that file, not to the chat (even while it answers).
        // An edited message is the chat's own, so it goes as one.
        if (editing == null && appendInstead(msg, () -> act.chatInput.setText(""), this::restoreToInput)) return;
        if (isActiveChatStreaming()) return;
        if (msg.isEmpty() && act.pendingAttachments.isEmpty()) return;
        VoiceMode.get(act).stop();
        // A new turn: its reply is read afresh, whatever happened to the last one's reading.
        VoiceMode.get(act).replyAbandoned(act.activeChatId);

        // Sending an edited message: the old one and everything after it go, here and on the
        // computer (the edit goes with the message).
        JSONObject edit = null;
        EditingMessage ed = editing;
        editing = null;
        if (ed != null && ed.chatId.equals(act.activeChatId)) {
            ChatEdit.Found found = ChatEdit.find(act.chatPlain.toString(), ed.after);
            if (found != null) {
                try {
                    edit = new JSONObject().put("text", ed.originalText).put("after", ed.after);
                } catch (Exception ignored) {
                    // JSONObject.put only throws for non-finite numbers
                }
                act.chatPlain.setLength(found.cut);
                syncActiveFromUi();
                evalChatJs("setAll(" + JSONObject.quote(act.chatPlain.toString()) + ")");
                act.persistence.scheduleSave();
            }
        }
        if (act.activeChatId != null) {
            if (edit != null) pendingEdits.put(act.activeChatId, edit);
            else pendingEdits.remove(act.activeChatId);
        }

        // Bridge already runs agents per chatId — do not cancel other workspace chats.

        String label = msg;
        if (!act.pendingAttachments.isEmpty()) {
            // The bubble names what went with the message, and in what role.
            StringBuilder sb = new StringBuilder(msg);
            for (PendingAttachment a : act.pendingAttachments) {
                if (sb.length() > 0) sb.append('\n');
                String thumb = a.image ? thumbnailBase64(a.data) : null;
                if (thumb != null) {
                    sb.append("[[img:").append(a.name.replaceAll("[\\[\\]:\\n]", "_"))
                            .append(':').append(thumb).append("]]");
                    continue;
                }
                sb.append(a.role.equals("reference") ? "Reference: " : a.role.equals("goal") ? "Learning goal: "
                        : a.isFolder() ? "Folder: " : "Attached: ")
                        .append(a.name);
            }
            label = sb.toString();
        }
        if (act.sendButton != null) {
            act.sendButton.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
        }
        appendChat("you", label);
        act.chatInput.setText("");

        JSONArray images = new JSONArray();
        JSONArray documents = new JSONArray();
        try {
            for (PendingAttachment a : act.pendingAttachments) {
                if (a.workspacePath != null && a.data == null) {
                    // In the workspace already: the computer reads its own copy, nothing is uploaded.
                    JSONObject o = new JSONObject();
                    o.put("name", a.name);
                    o.put("mimeType", a.mimeType);
                    o.put("workspacePath", a.workspacePath);
                    if (!a.role.isEmpty()) o.put("role", a.role);
                    documents.put(o);
                    continue;
                }
                if (a.data == null) continue;
                JSONObject o = new JSONObject();
                o.put("name", a.name);
                o.put("mimeType", a.mimeType);
                if (!a.role.isEmpty()) o.put("role", a.role);
                o.put("data", Base64.encodeToString(a.data, Base64.NO_WRAP));
                if (a.image) images.put(o);
                else documents.put(o);
            }
        } catch (Exception e) {
            // The message is in the chat but did not go: the attachments are still pending,
            // so retry (from the bubble) or send again both work.
            appendChat("error", e.getMessage());
            syncRetryButton();
            return;
        }
        // The chat shows the message as typed; the agent also gets the toggle's request.
        final String sendMsg = act.visualizeMode && !msg.isEmpty() ? msg + VISUALIZE_ASK : msg;
        act.pendingAttachments.clear();
        act.offeredClipImage = null;
        refreshAttachRow();

        final String chatId = act.activeChatId;
        clearFailedSend(chatId);
        markChatStreaming(chatId);
        appendChat("agent", "…");

        try {
            // Code lives in the editor panel now — tell the agent which file is open there.
            final String openPath = act.scriptEditorPath != null && !act.scriptEditorPath.isEmpty()
                    ? act.scriptEditorPath
                    : (act.openFile != null ? act.openFile : null);
            maybeUpdateChatTitle(msg);
            // The agent works on the computer's copy: bring it up to date first.
            final String fChatId = chatId;
            final String fOpenPath = openPath;
            // Extensions that asked to look before a message goes (a companion app's new
            // handwriting, say) do so first, so the sync below carries what they wrote to the
            // document and the agent is told about it.
            act.extensions.beforeChat(notes -> act.syncThen(() ->
                    dispatchChatStream(fChatId, notes.isEmpty() ? sendMsg : sendMsg + notes, fOpenPath, images, documents, 0, false),
                    CHAT_SYNC_WAIT_MS));
        } catch (Exception e) {
            clearStreaming(chatId);
            setLastAgentMessageForChat(chatId, "error: " + e.getMessage(), true);
            recordFailedSend(chatId, sendMsg, null, images, documents);
        }
    }

    /**
     * What the app shows in place of a reply it does not have: "… working", or a guess that
     * the turn was lost. The computer's reply, when it turns up after all, replaces it.
     */
    static boolean isStandIn(String shown) {
        String cur = shown == null ? "" : shown.trim();
        return cur.isEmpty() || cur.startsWith("…") || cur.startsWith(INTERRUPTED_PREFIX)
                || cur.startsWith("(not sent —");
    }

    private static final String INTERRUPTED_PREFIX = "(interrupted";

    private boolean shouldRetryChat(BridgeClient.ChatResult value) {
        if (value == null || "cancelled".equals(value.status)) return false;
        if ("error".equals(value.status)) return true;
        String text = value.text;
        return text != null && text.contains("no text returned");
    }

    /** A turn that ended without an answer: an error, a run cut off, or no text at all. */
    private static boolean turnFailed(BridgeClient.ChatResult value) {
        if (value == null) return false;
        if ("error".equals(value.status) || "interrupted".equals(value.status)) return true;
        String text = value.text;
        return text != null && text.contains("no text returned");
    }

    void finishChatResponse(BridgeClient.ChatResult value) {
        // Prefer active chat; callers that know the id use the two-arg overload.
        String id = act.activeChatId;
        for (String s : streamingChatIds) {
            if (s.equals(act.activeChatId)) { id = s; break; }
            id = s;
        }
        finishChatResponse(id, value);
    }

    void finishChatResponse(String chatId, BridgeClient.ChatResult value) {
        hideAgentActivity(chatId);
        // Belt and braces next to the file watcher: the agent may have rebuilt the PDF.
        // What the agent changed on the computer comes back before the open PDF is re-read.
        act.syncThen(act.documents::reloadOpenPdfIfChanged);
        String out = value.text;
        if ((out == null || out.trim().isEmpty()) && value.error != null && !value.error.isEmpty()) {
            out = "Agent error: " + value.error;
        }
        if (out == null || out.trim().isEmpty()) {
            out = "(" + value.status + ")";
        }
        // Never rewrite earlier agent/tool rows with the full cumulative reply.
        // Live streaming already filled each segment; just KaTeX-finalize the tail.
        // The reply is cumulative: when it continues what is shown (the app was away while
        // it was written), it replaces it; otherwise what streamed in stays.
        if (turnHasAgent(chatId)) {
            String current = peekLastAgentText(chatId);
            String cur = current != null ? current.trim() : "";
            boolean placeholder = isStandIn(cur);
            boolean continues = value.text != null && value.text.trim().startsWith(cur);
            setLastAgentMessageForChat(chatId, placeholder || continues ? out : current, true);
        } else {
            setLastAgentMessageForChat(chatId, out, true);
        }
        if (chatId != null && chatId.equals(act.activeChatId)) {
            syncActiveFromUi();
        } else {
            ChatSession c = findChat(chatId);
            if (c != null) c.updatedAt = System.currentTimeMillis();
            act.persistence.scheduleSave();
        }
        // Whatever path ended the turn (its own stream, a followed run, a run found finished
        // on the computer): a failed one can be sent again, with what it carried when known.
        FailedSend sent = chatId != null ? inFlight.get(chatId) : null;
        clearStreaming(chatId);
        // An edited message that was answered is done with: the conversation was cut then.
        if (chatId != null && value != null && !turnFailed(value) && !"cancelled".equals(value.status)) {
            pendingEdits.remove(chatId);
        }
        if (turnFailed(value)) {
            if (sent != null) recordFailedSend(chatId, sent.msg, sent.openPath, sent.images, sent.documents);
            else if (chatId != null && chatId.equals(act.activeChatId)) syncRetryButton();
        } else {
            // It went through after all (sent again when the link came back): an earlier
            // failure of this turn is over, and its Retry row goes.
            if (chatId != null) failedSends.remove(chatId);
            if (chatId != null && chatId.equals(act.activeChatId)) syncRetryButton();
        }
        if (!"cancelled".equals(value.status)) {
            act.codeEditor.refreshOpenFiles();
            act.vizImages.syncVizImagesFromAgentText(out);
        }
        // Voice mode: the reply of the chat on screen read aloud (its last text, the answer).
        // Read live while it streamed, it gets its end; else it is read now.
        if (chatId != null && (turnFailed(value) || "cancelled".equals(value.status))) {
            VoiceMode.get(act).replyAbandoned(chatId);
        } else if (chatId != null && value.text != null && !value.text.trim().isEmpty()) {
            String said = peekLastAgentText(chatId);
            String reply = said != null && !isStandIn(said.trim()) ? said : value.text;
            // A chat no longer on screen only finishes what it was reading.
            if (chatId.equals(act.activeChatId)) VoiceMode.get(act).replyDone(false, act.bridge, chatId, reply);
            else VoiceMode.get(act).finishLive(chatId, reply);
        }
    }

    /**
     * Voice mode: the reply streaming in the chat on screen is read as it is written, from its
     * first finished sentence on (see {@link VoiceMode#replyProgress}).
     */
    private void speakLive(String chatId, String text) {
        if (chatId == null || isStandIn(text)) return;
        VoiceMode.get(act).turnHeard(chatId, text);
        if (!chatId.equals(act.activeChatId)) return;
        VoiceMode.get(act).replyProgress(false, act.bridge, chatId, text);
    }

    void refreshChatArtifacts() {
        evalChatJs("refreshArtifactFrames()");
    }

    private void dispatchChatStream(
            String chatId,
            String msg,
            String openPath,
            JSONArray images,
            JSONArray documents,
            int streamId,
            boolean isRetry) {
        if (chatId == null) chatId = act.activeChatId;
        if (!isRetry) streamId = bumpStreamGen(chatId);
        final int sid = streamId;
        final String runChatId = chatId;
        markChatStreaming(runChatId);
        FailedSend prior = inFlight.get(runChatId);
        FailedSend sending = new FailedSend(msg, openPath, images, documents);
        if (prior != null && prior.msg.equals(msg)) {
            sending.resends = prior.resends;
            // The same turn sent again (the link dropped) keeps its name; a retry after a
            // failed reply is a new attempt the computer must run.
            if (!isRetry) sending.turnId = prior.turnId;
        }
        inFlight.put(runChatId, sending);
        String project = null;
        ChatSession sess = findChat(runChatId);
        if (sess != null) {
            project = sess.projectPath != null && !sess.projectPath.isEmpty()
                    ? sess.projectPath
                    : act.activeProjectPath;
        }
        act.bridge.setReplyStyle(ShortAnswers.isOn(act), VoiceMode.get(act).isOn(false));
        // Voice mode: a long wait for this reply is put into words (the same turn sent again
        // keeps the wait it had).
        if (!isRetry && runChatId.equals(act.activeChatId)) {
            VoiceMode.get(act).turnStarted(false, act.bridge, runChatId, msg);
        }
        act.bridge.chatStream(
                runChatId,
                msg,
                openPath,
                images,
                documents,
                null,
                project,
                sending.turnId,
                act.modelChoice.modelFor(sess),
                act.modelChoice.effortFor(sess),
                pendingEdits.get(runChatId),
                new BridgeClient.ChatStreamListener() {
                    private boolean gotDelta = false;

                    @Override
                    public boolean onSnapshot(JSONObject snapshot) {
                        if (!isStreamCurrent(runChatId, sid)) return true;
                        // The computer already had this turn (sent again after the link
                        // dropped): it replays the run so far, steps included.
                        applyHostTurn(runChatId, snapshot, false);
                        String m = snapshot.optString("statusMessage", "");
                        if (!m.isEmpty()) showAgentActivity(runChatId, m);
                        gotDelta = !snapshot.optString("text", "").isEmpty()
                                || (snapshot.optJSONArray("steps") != null
                                        && snapshot.optJSONArray("steps").length() > 0);
                        bumpChatBusyWatchdog(runChatId);
                        return true;
                    }

                    @Override
                    public void onStatus(String message) {
                        if (!isStreamCurrent(runChatId, sid)) return;
                        if (message == null || message.isEmpty()) return;
                        showAgentActivity(runChatId, message);
                        // Placeholder only until real text or a tool step lands.
                        if (!gotDelta) {
                            setLastAgentMessageForChat(runChatId, "… " + message, false);
                        }
                        bumpChatBusyWatchdog(runChatId);
                    }

                    @Override
                    public void onTool(String name, String detail, String status, String message, JSONObject say) {
                        if (!isStreamCurrent(runChatId, sid)) return;
                        String line = message != null && !message.isEmpty()
                                ? message
                                : (name != null ? name : "tool");
                        VoiceMode.get(act).turnStep(runChatId, line, status, say);
                        showAgentActivity(runChatId,
                                status != null && status.equals("running")
                                        ? "using " + line + "…"
                                        : line);
                        appendToolStepForChat(runChatId, line, status);
                        gotDelta = true; // stop overwriting the placeholder with status
                        bumpChatBusyWatchdog(runChatId);
                    }

                    @Override
                    public void onDelta(String text) {
                        if (!isStreamCurrent(runChatId, sid)) return;
                        if (text == null) return;
                        if (turnHasAgent(runChatId)) {
                            setLastAgentMessageForChat(runChatId, text, false);
                        } else {
                            appendToChat(runChatId, "agent", text);
                        }
                        speakLive(runChatId, text);
                        gotDelta = true;
                        bumpChatBusyWatchdog(runChatId);
                    }

                    @Override
                    public void onDone(BridgeClient.ChatResult value) {
                        if (!isStreamCurrent(runChatId, sid)) return;
                        if (!isRetry && shouldRetryChat(value)) {
                            // Keep the same session — bridge resumes by session id.
                            setLastAgentMessageForChat(runChatId, "… retrying agent", false);
                            dispatchChatStream(
                                    runChatId, msg, openPath, images, documents, sid, true);
                            return;
                        }
                        // A failed reply is kept for the retry button there.
                        finishChatResponse(runChatId, value);
                    }

                    @Override
                    public void onConnectionLost(String message) {
                        if (act.isDead()) return;
                        if (!isStreamCurrent(runChatId, sid)) return;
                        // Only the link: the computer may have the message and be working on
                        // it. Ask it, and follow, finish or send again from what it says.
                        setLastAgentMessageForChat(runChatId, "… reconnecting", false);
                        act.saveHandler.postDelayed(() -> recheckSession(runChatId), 2_000L);
                    }

                    @Override
                    public void onError(String message) {
                        if (act.isDead()) return;
                        if (!isStreamCurrent(runChatId, sid)) return;
                        if (message != null && message.toLowerCase().contains("active run")) {
                            appendToChat(runChatId, "warn", "clearing stuck run…");
                            act.bridge.cancelChat(runChatId, new BridgeClient.Callback<Boolean>() {
                                @Override
                                public void onSuccess(Boolean value) {
                                    if (act.isDead()) return;
                                    if (!isRetry) {
                                        dispatchChatStream(
                                                runChatId, msg, openPath, images, documents, sid, true);
                                    } else {
                                        clearStreaming(runChatId);
                                        appendToChat(runChatId, "warn", "stuck run cleared — send again");
                                        recordFailedSend(runChatId, msg, openPath, images, documents);
                                    }
                                }

                                @Override
                                public void onError(String cancelErr) {
                                    if (act.isDead()) return;
                                    clearStreaming(runChatId);
                                    setLastAgentMessageForChat(runChatId, "error: " + message, true);
                                    recordFailedSend(runChatId, msg, openPath, images, documents);
                                }
                            });
                            return;
                        }
                        clearStreaming(runChatId);
                        setLastAgentMessageForChat(runChatId, "error: " + message, true);
                        recordFailedSend(runChatId, msg, openPath, images, documents);
                    }
                });
    }

    private void recordFailedSend(String chatId, String msg, String openPath,
                                  JSONArray images, JSONArray documents) {
        if (chatId == null) return;
        failedSends.put(chatId, new FailedSend(msg, openPath, images, documents));
        if (chatId.equals(act.activeChatId)) syncRetryButton();
    }

    private void clearFailedSend(String chatId) {
        if (chatId == null || failedSends.remove(chatId) == null) return;
        if (chatId.equals(act.activeChatId)) syncRetryButton();
    }

    /** Shows the retry button in the chat on screen when its last send failed. */
    void syncRetryButton() {
        String id = act.activeChatId;
        boolean show = id != null && !isChatStreaming(id)
                && (failedSends.containsKey(id) || ChatResend.failedTurn(chatLogPlain(id)) != null);
        evalChatJs("showRetry(" + show + ")");
    }

    /**
     * Sends the chat's failed message again, attachments and all. The failed reply's
     * bubble is reused for the new answer, so the thread does not repeat the question.
     * When the app no longer has what was sent (it was restarted, or the failure came
     * before the send was kept), the message is taken from its bubble.
     */
    void retryFailedSend() {
        final String chatId = act.activeChatId;
        if (chatId == null || isChatStreaming(chatId)) return;
        FailedSend f = failedSends.remove(chatId);
        if (f == null) f = failedSendFromLog(chatId);
        syncRetryButton();
        if (f == null) return;
        final FailedSend send = f;
        markChatStreaming(chatId);
        setLastAgentMessageForChat(chatId, "…", false);
        act.syncThen(() -> dispatchChatStream(chatId, send.msg, send.openPath, send.images, send.documents, 0, false),
                CHAT_SYNC_WAIT_MS);
    }

    /**
     * The failed last turn of a chat rebuilt from its transcript: the text and image previews
     * go again; files named in the bubble cannot, which is said. Attachments-only turns
     * whose files are gone go back to the composer to be attached again. Null if none.
     */
    private FailedSend failedSendFromLog(String chatId) {
        ChatResend.Turn turn = ChatResend.failedTurn(chatLogPlain(chatId));
        if (turn == null) return null;
        if (turn.isEmpty()) {
            act.snackbar(turn.lost.isEmpty()
                    ? "Nothing to send again — write the message again"
                    : "Attach " + String.join(", ", turn.lost) + " again and send", true);
            if (act.chatInput != null) act.chatInput.requestFocus();
            return null;
        }
        JSONArray images = new JSONArray();
        for (String[] img : turn.images) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", img[0]);
                o.put("mimeType", "image/jpeg");
                o.put("data", img[1]);
                images.put(o);
            } catch (Exception ignored) {
                // a preview that cannot be put in JSON is left out
            }
        }
        if (!turn.lost.isEmpty()) {
            act.snackbar("Sent again without " + String.join(", ", turn.lost)
                    + " — attach it again if the agent needs it", true);
        } else if (!turn.images.isEmpty()) {
            act.snackbar("Sent again with image previews (the originals were not kept)", false);
        }
        String openPath = act.scriptEditorPath != null && !act.scriptEditorPath.isEmpty()
                ? act.scriptEditorPath
                : act.openFile;
        return new FailedSend(turn.text, openPath, images, new JSONArray());
    }

    boolean isPendingAgentReplyForChat(String chatId) {
        ChatSession c = findChat(chatId);
        String text = c != null
                ? lastAgentMessageTextOf(c.log.toString())
                : null;
        if (text == null && chatId != null && chatId.equals(act.activeChatId)) {
            text = lastAgentMessageText();
        }
        if (text == null) return false;
        text = text.trim();
        if (text.isEmpty()) return false;
        if ("…".equals(text) || text.startsWith("…")) return true;
        if ("running…".equalsIgnoreCase(text) || "running.".equalsIgnoreCase(text)) return true;
        return "running".equalsIgnoreCase(text);
    }

    /** Stops the chat currently on screen, and only that one. */
    void stopChat() {
        String chatId = act.activeChatId;
        if (chatId == null) return;
        if (!isChatStreaming(chatId) && !isPendingAgentReply()) return;
        stopChatForId(chatId);
    }

    private void stopChatForId(String chatId) {
        if (chatId == null) return;
        bumpStreamGen(chatId);
        setLastAgentMessageForChat(chatId, "… stopping", false);
        markChatStreaming(chatId);
        // Stop frees the chat even when the computer cannot be reached (no network): the
        // cancel goes on in the background, and a message can be sent again right away.
        final boolean[] finished = {false};
        final Runnable giveUp = () -> {
            if (finished[0] || act.isDead()) return;
            finished[0] = true;
            finishStopChat(chatId, null);
        };
        act.saveHandler.postDelayed(giveUp, 3_000L);
        act.bridge.cancelChat(chatId, new BridgeClient.Callback<Boolean>() {
            @Override
            public void onSuccess(Boolean value) {
                if (act.isDead() || finished[0]) return;
                finished[0] = true;
                act.saveHandler.removeCallbacks(giveUp);
                // Cancel only — the bridge keeps conversation memory for this chatId.
                finishStopChat(chatId, null);
            }

            @Override
            public void onError(String message) {
                if (act.isDead() || finished[0]) return;
                finished[0] = true;
                act.saveHandler.removeCallbacks(giveUp);
                finishStopChat(chatId, message);
            }
        });
    }

    private void finishStopChat(String chatId, String resetError) {
        act.saveHandler.postDelayed(() -> {
            if (resetError != null && !resetError.isEmpty()) {
                setLastAgentMessageForChat(chatId, "(stopped — " + resetError + ")", true);
            } else {
                setLastAgentMessageForChat(chatId, "(stopped)", true);
            }
            clearStreaming(chatId);
        }, 400);
    }

    int bumpStreamGen(String chatId) {
        if (chatId == null) chatId = "";
        int next = (chatStreamGenById.containsKey(chatId) ? chatStreamGenById.get(chatId) : 0) + 1;
        chatStreamGenById.put(chatId, next);
        return next;
    }

    boolean isStreamCurrent(String chatId, int sid) {
        Integer cur = chatStreamGenById.get(chatId);
        return cur != null && cur == sid;
    }

    boolean anyChatStreaming() {
        return !streamingChatIds.isEmpty();
    }

    boolean isChatStreaming(String chatId) {
        return chatId != null && streamingChatIds.contains(chatId);
    }

    void markChatStreaming(String chatId) {
        if (chatId == null) return;
        streamingChatIds.add(chatId);
        chatStreamLastBumpMs.put(chatId, System.currentTimeMillis());
        if (chatId.equals(act.activeChatId)) syncRetryButton();
        refreshChatComposer();
        refreshChatTabs();
        act.saveHandler.removeCallbacks(chatBusyWatchdog);
        act.saveHandler.postDelayed(chatBusyWatchdog, 15_000L);
    }

    void clearStreaming(String chatId) {
        hideAgentActivity(chatId);
        VoiceMode.get(act).turnEnded(chatId);
        if (chatId != null) {
            streamingChatIds.remove(chatId);
            chatStreamLastBumpMs.remove(chatId);
            inFlight.remove(chatId);
            waitingForHost.remove(chatId);
            sessionRecheckCount.remove(chatId);
            // Copies sync brought while this chat was answering.
            if (!pendingChatAdopt.isEmpty()) {
                final java.util.List<String> later = new java.util.ArrayList<>(pendingChatAdopt);
                act.saveHandler.post(() -> {
                    if (!act.isDead()) adoptChatFiles(later, java.util.Collections.emptyList());
                });
            }
        }
        refreshChatComposer();
        refreshChatTabs();
        if (!streamingChatIds.isEmpty()) {
            act.saveHandler.removeCallbacks(chatBusyWatchdog);
            act.saveHandler.postDelayed(chatBusyWatchdog, 15_000L);
        } else {
            act.saveHandler.removeCallbacks(chatBusyWatchdog);
        }
    }

    boolean isActiveChatStreaming() {
        return isChatStreaming(act.activeChatId);
    }

    private String lastAgentMessageText() {
        return lastAgentMessageTextOf(act.chatPlain.toString());
    }

    String lastAgentMessageTextOf(String plain) {
        if (plain == null) return null;
        int idx = plain.lastIndexOf("\nagent:\n");
        if (idx >= 0) {
            return plain.substring(idx + "\nagent:\n".length());
        }
        if (plain.startsWith("agent:\n")) {
            return plain.substring("agent:\n".length());
        }
        return null;
    }

    /** Agent bubble still showing a live status placeholder (… running, etc.). */
    private boolean isPendingAgentReply() {
        ChatSession cur = activeChat();
        String text = cur != null
                ? lastAgentMessageTextOf(cur.log.toString())
                : lastAgentMessageText();
        if (text == null) return false;
        text = text.trim();
        if (text.isEmpty()) return false;
        if ("…".equals(text)) return true;
        if (text.startsWith("…")) return true;
        if ("running…".equalsIgnoreCase(text) || "running.".equalsIgnoreCase(text)) return true;
        return "running".equalsIgnoreCase(text);
    }

    /** Reconcile UI after restart / lost stream: show stop when agent still running. */
    /**
     * Ask the bridge what it is still running and reattach to all of it.
     *
     * <p>A run belongs to the bridge, not to the request that started it, so the app
     * going away — backgrounded, killed, tailnet dropped — only detaches a listener.
     * On the way back in we replay whatever was produced while nobody was watching
     * and then follow each session to its end. Sessions that finished while we were
     * away are written into their chat so nothing is silently lost.
     */
    void resumeRunningSessions() {
        resumeRunningSessions(false);
    }

    /** Finished sessions already weighed against their chat, by a hash of their state. */
    private final java.util.HashMap<String, Integer> settledSessions = new java.util.HashMap<>();

    /**
     * {@code reattach}: the app is back in front, or the link is back. A stream that looked
     * alive may have died silently meanwhile (a phone radio drops connections without a
     * word), so every running chat is followed afresh; the host replays what it missed.
     */
    void resumeRunningSessions(boolean reattach) {
        if (!act.computers.hasHost() || !act.aiEnabled) return; // needs a computer and AI on
        if (act.bridge == null || act.restoring) return;
        // Turns that waited for the computer: it may be back, ask about each.
        if (reattach && !waitingForHost.isEmpty()) {
            java.util.ArrayList<String> waiting = new java.util.ArrayList<>(waitingForHost);
            waitingForHost.clear();
            for (String id : waiting) {
                sessionRecheckCount.remove(id);
                recheckSession(id);
            }
        }
        act.bridge.listSessions(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                org.json.JSONArray arr = value.optJSONArray("sessions");
                if (arr == null) return;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("chatId", "");
                    if (id.isEmpty()) continue;
                    if (findChat(id) == null) continue;  // chat this app does not know
                    String status = o.optString("status", "");
                    String text = o.optString("text", "");
                    if (waitingForHost.contains(id)) continue;  // recheckSession has it
                    if ("running".equals(status)) {
                        if (isChatStreaming(id) && !reattach) continue;  // already following
                        followSession(id);  // its snapshot brings the turn up to date
                    } else if (isChatStreaming(id)) {
                        // Ended while our stream was stuck: follow it once to collect the
                        // result — unless this chat's own message has not gone out yet.
                        if (reattach && sessionIsThisTurn(id, o)) followSession(id);
                    } else if (!text.isEmpty() || !"finished".equals(status)) {
                        // Finished, cancelled or interrupted while we were away. Checked once
                        // per state of the computer's session: each check copies the chat's
                        // whole log, and every return to the app redid it for every chat.
                        String err = o.isNull("error") ? null : o.optString("error", null);
                        int sig = (status + '\u0000' + text + '\u0000' + err + '\u0000'
                                + o.optString("request", "")).hashCode();
                        Integer seen = settledSessions.get(id);
                        if (seen != null && seen == sig) continue;
                        BridgeClient.ChatResult result = new BridgeClient.ChatResult(
                                status.isEmpty() ? "finished" : status, text, err);
                        if (applyHostTurn(id, o, true)) finishChatResponse(id, result);
                        settledSessions.put(id, sig);
                    }
                }
            }

            @Override
            public void onError(String message) {
                // Bridge unreachable: leave placeholders alone, we try again on reconnect.
            }
        });
    }

    /** Last status line per chat, so switching tabs restores the right one. */
    private final java.util.HashMap<String, String> chatActivity = new java.util.HashMap<>();

    /**
     * Show what the agent is doing right now. Kept separate from the message bubble:
     * the bubble is the reply, and once the reply starts streaming it must not be
     * overwritten by "using grep" — which is why status used to vanish the moment any
     * text arrived, leaving long tool stretches looking idle.
     */
    void showAgentActivity(String chatId, String message) {
        if (chatId == null || message == null || message.isEmpty()) return;
        chatActivity.put(chatId, message);
        if (chatId.equals(act.activeChatId)) {
            evalChatJs("setAgentActivity(" + JSONObject.quote(message) + ")");
        }
    }

    private void hideAgentActivity(String chatId) {
        if (chatId != null) chatActivity.remove(chatId);
        if (chatId == null || chatId.equals(act.activeChatId)) {
            evalChatJs("clearAgentActivity()");
        }
    }

    /** Re-assert the bar for whichever chat just came on screen. */
    private void syncAgentActivity() {
        String msg = act.activeChatId != null ? chatActivity.get(act.activeChatId) : null;
        if (msg != null && isChatStreaming(act.activeChatId)) {
            evalChatJs("setAgentActivity(" + JSONObject.quote(msg) + ")");
        } else {
            evalChatJs("clearAgentActivity()");
        }
    }

    /** A labelled block in a transcript: a newline, then {@code label:} on a line of its own. */
    private static final Pattern TURN_BLOCK =
            Pattern.compile("\\n(?=(?:you|agent|tool|warn|error|system):\\n)");

    /** Start of the last "you" block's body and its end, or null. */
    private static int[] lastYouBody(String plain) {
        if (plain == null) return null;
        int idx = plain.lastIndexOf("\nyou:\n");
        int start;
        if (idx >= 0) start = idx + "\nyou:\n".length();
        else if (plain.startsWith("you:\n")) start = "you:\n".length();
        else return null;
        Matcher m = TURN_BLOCK.matcher(plain);
        int end = m.find(start) ? m.start() : plain.length();
        return new int[]{start, end};
    }

    private static String collapse(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }

    /**
     * Whether the computer's session (its {@code request}: the message, first 400 chars) is the
     * turn this chat shows last. The bubble adds attachment lines and the computer may get a
     * suffix, so the beginnings are compared.
     */
    private boolean sessionIsThisTurn(String chatId, JSONObject session) {
        // A turn still going out has its id: an earlier turn with the same words is not it.
        FailedSend sent = chatId != null ? inFlight.get(chatId) : null;
        if (sent != null && hasTurnId(session) && !sentTurnMatches(sent, session)) return false;
        String plain = chatLogPlain(chatId);
        int[] you = lastYouBody(plain);
        if (you == null || session == null) return false;
        String y = collapse(plain.substring(you[0], you[1]));
        String r = collapse(session.optString("request", ""));
        if (r.isEmpty()) {
            // Attachments only: the bubble lists them and nothing else.
            return y.isEmpty() || y.startsWith("[[img:") || y.startsWith("Attached:")
                    || y.startsWith("Reference:") || y.startsWith("Learning goal:")
                    || y.startsWith("Folder:");
        }
        if (y.isEmpty()) return false;
        int k = Math.min(80, Math.min(y.length(), r.length()));
        return y.regionMatches(0, r, 0, k);
    }

    private static boolean hasTurnId(JSONObject session) {
        return session != null && !session.optString("turnId", "").isEmpty();
    }

    /**
     * Whether the computer's session is the turn this app sent: by the turn's id when the
     * computer keeps one, else by the message as it was sent.
     */
    private static boolean sentTurnMatches(FailedSend sent, JSONObject session) {
        if (sent == null || session == null) return false;
        if (hasTurnId(session)) return session.optString("turnId", "").equals(sent.turnId);
        return sentRequestMatches(sent.msg, session.optString("request", ""));
    }

    /** Whether the computer's session is for exactly this message (as it was sent). */
    private static boolean sentRequestMatches(String msg, String request) {
        if (msg == null || request == null) return false;
        String m = msg.length() > 400 ? msg.substring(0, 400) : msg;
        return m.equals(request);
    }

    /**
     * Rewrites the chat's current turn — the reply and its tool steps after the last message
     * sent — from the computer's record of it ({@code text}, {@code steps}, {@code statusMessage}),
     * when that record is this turn and continues what is shown. That is how a reply written
     * while the app was away (backgrounded, offline, killed) arrives whole, steps included.
     * {@code done}: the run ended, so an empty reply shows its status or error. Returns whether
     * anything changed.
     */
    boolean applyHostTurn(String chatId, JSONObject session, boolean done) {
        if (session == null || !sessionIsThisTurn(chatId, session)) return false;
        String plain = chatLogPlain(chatId);
        int[] you = lastYouBody(plain);
        if (you == null) return false;
        // What the turn shows now.
        String turn = plain.substring(you[1]);
        String shown = null;
        java.util.ArrayList<String> shownSteps = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> starts = new java.util.ArrayList<>();
        Matcher m = TURN_BLOCK.matcher(turn);
        while (m.find()) starts.add(m.start());
        for (int i = 0; i < starts.size(); i++) {
            String block = turn.substring(starts.get(i) + 1, i + 1 < starts.size() ? starts.get(i + 1) : turn.length());
            int colon = block.indexOf(":\n");
            String label = block.substring(0, colon);
            String body = block.substring(colon + 2);
            if ("agent".equals(label)) shown = body;
            else if ("tool".equals(label)) shownSteps.add(body);
        }
        String hostText = session.optString("text", "");
        String cur = shown != null ? shown.trim() : "";
        boolean placeholder = isStandIn(cur);
        if (!placeholder && !hostText.trim().startsWith(cur)) return false;

        String body = hostText;
        if (body.trim().isEmpty()) {
            if (done) {
                String err = session.isNull("error") ? "" : session.optString("error", "");
                body = !err.isEmpty() ? "Agent error: " + err : "(" + session.optString("status", "finished") + ")";
            } else {
                String msg = session.optString("statusMessage", "");
                body = msg.isEmpty() ? "…" : "… " + msg;
            }
        }
        java.util.ArrayList<String> steps = new java.util.ArrayList<>();
        JSONArray hostSteps = session.optJSONArray("steps");
        if (hostSteps != null) {
            for (int i = 0; i < hostSteps.length(); i++) {
                JSONObject st = hostSteps.optJSONObject(i);
                String line = st != null ? stripToolMarks(st.optString("message", "")).trim() : "";
                if (!line.isEmpty()) steps.add(line);
            }
        }
        // The computer keeps only a long run's latest steps: never show fewer than were shown.
        if (steps.size() < shownSteps.size()) steps = shownSteps;
        if (body.equals(shown) && steps.equals(shownSteps)) return false;

        StringBuilder next = new StringBuilder(plain.length() + body.length());
        next.append(plain, 0, you[1]).append("\nagent:\n").append(body);
        for (String line : steps) next.append("\ntool:\n").append(line);
        writeChatLog(chatId, next.toString());
        return true;
    }

    /** Replaces a chat's whole transcript, on screen too when it is the chat shown. */
    private void writeChatLog(String chatId, String plain) {
        boolean visible = chatId == null || chatId.equals(act.activeChatId);
        if (visible) {
            act.chatPlain.setLength(0);
            act.chatPlain.append(plain);
            evalChatJs("setAll(" + JSONObject.quote(plain) + ")");
            syncActiveFromUi();
            act.persistence.scheduleSave();
            refreshChatComposer();
            return;
        }
        ChatSession c = findChat(chatId);
        if (c == null) return;
        c.log.setLength(0);
        c.log.append(plain);
        c.updatedAt = System.currentTimeMillis();
        act.persistence.scheduleSave();
    }

    /** How many times a lost connection is re-probed before the chat is written off. */
    private static final int SESSION_RECHECK_LIMIT = 12;
    private final java.util.HashMap<String, Integer> sessionRecheckCount = new java.util.HashMap<>();

    /**
     * The stream died but the run may not have. Ask the bridge: still running means
     * reattach, anything else means finish the chat with whatever it produced.
     */
    private void recheckSession(String chatId) {
        if (chatId == null || act.bridge == null) return;
        if (!isChatStreaming(chatId)) return;  // the turn ended (stopped, finished) meanwhile
        final int tries = sessionRecheckCount.containsKey(chatId)
                ? sessionRecheckCount.get(chatId) : 0;
        act.bridge.listSessions(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                sessionRecheckCount.remove(chatId);
                if (!isChatStreaming(chatId)) return;
                org.json.JSONArray arr = value.optJSONArray("sessions");
                JSONObject found = null;
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null && chatId.equals(o.optString("chatId", ""))) {
                            found = o;
                            break;
                        }
                    }
                }
                final FailedSend sent = inFlight.get(chatId);
                boolean ours = found != null && (sent != null
                        ? sentTurnMatches(sent, found)
                        : sessionIsThisTurn(chatId, found));
                if (found != null && "running".equals(found.optString("status", ""))
                        && (sent == null || ours || !hasTurnId(found))) {
                    followSession(chatId);
                    return;
                }
                if (ours) {
                    // It ended while we were not listening: show it as the computer has it.
                    bumpStreamGen(chatId);
                    applyHostTurn(chatId, found, true);
                    finishChatResponse(chatId, new BridgeClient.ChatResult(
                            found.optString("status", "finished"),
                            found.optString("text", ""),
                            found.isNull("error") ? null : found.optString("error", null)));
                    return;
                }
                if (sent != null && sent.resends < MAX_RESENDS) {
                    // The computer never got the message: the link was down when it went.
                    sent.resends++;
                    setLastAgentMessageForChat(chatId, "… sending again", false);
                    dispatchChatStream(chatId, sent.msg, sent.openPath, sent.images, sent.documents, 0, false);
                    return;
                }
                bumpStreamGen(chatId);
                clearStreaming(chatId);
                if (sent != null) {
                    setLastAgentMessageForChat(chatId, "(not sent — " + act.computers.workspaceName()
                            + " did not get this message; tap retry)", true);
                    recordFailedSend(chatId, sent.msg, sent.openPath, sent.images, sent.documents);
                } else {
                    // Neither running nor finished on the computer, and nothing of ours to
                    // send again (the app was restarted meanwhile).
                    setLastAgentMessageForChat(chatId, "(interrupted — send again)", true);
                    // Retry takes the message from its bubble.
                    if (chatId.equals(act.activeChatId)) syncRetryButton();
                }
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                // Bridge unreachable — tailnet down, most likely. Keep the session
                // marked live and keep probing; the agent is still working.
                if (tries + 1 >= SESSION_RECHECK_LIMIT) {
                    // Stop probing; the turn goes on when the computer is back (the app
                    // coming to the front, the health check or the push channel reconnecting).
                    sessionRecheckCount.remove(chatId);
                    bumpStreamGen(chatId);
                    waitingForHost.add(chatId);
                    markChatStreaming(chatId);
                    setLastAgentMessageForChat(chatId, "… waiting for " + act.computers.workspaceName()
                            + " — this continues when it is reachable", false);
                    return;
                }
                sessionRecheckCount.put(chatId, tries + 1);
                setLastAgentMessageForChat(chatId, "… reconnecting", false);
                markChatStreaming(chatId);
                act.saveHandler.postDelayed(() -> recheckSession(chatId), 5_000L);
            }
        });
    }

    /** Attach to a session the bridge is already running and drive it to completion. */
    private void followSession(String chatId) {
        if (chatId == null || act.bridge == null) return;
        final int sid = bumpStreamGen(chatId);
        markChatStreaming(chatId);
        act.bridge.chatFollow(chatId, new BridgeClient.ChatStreamListener() {
            private boolean gotDelta = false;

            @Override
            public boolean onSnapshot(JSONObject snapshot) {
                if (!isStreamCurrent(chatId, sid)) return true;
                // Text, tool steps and status as they are now, whatever was missed meanwhile.
                applyHostTurn(chatId, snapshot, false);
                String msg = snapshot.optString("statusMessage", "");
                if (!msg.isEmpty()) showAgentActivity(chatId, msg);
                gotDelta = !snapshot.optString("text", "").isEmpty()
                        || (snapshot.optJSONArray("steps") != null && snapshot.optJSONArray("steps").length() > 0);
                bumpChatBusyWatchdog(chatId);
                return true;
            }

            @Override
            public void onStatus(String message) {
                if (!isStreamCurrent(chatId, sid)) return;
                if (message == null || message.isEmpty()) return;
                showAgentActivity(chatId, message);
                if (!gotDelta) {
                    setLastAgentMessageForChat(chatId, "… " + message, false);
                }
                bumpChatBusyWatchdog(chatId);
            }

            @Override
            public void onTool(String name, String detail, String status, String message, JSONObject say) {
                if (!isStreamCurrent(chatId, sid)) return;
                String line = message != null && !message.isEmpty()
                        ? message : (name != null ? name : "tool");
                VoiceMode.get(act).turnStep(chatId, line, status, say);
                showAgentActivity(chatId,
                        "running".equals(status) ? "using " + line + "…" : line);
                appendToolStepForChat(chatId, line, status);
                gotDelta = true;
                bumpChatBusyWatchdog(chatId);
            }

            @Override
            public void onDelta(String text) {
                if (!isStreamCurrent(chatId, sid)) return;
                if (text == null) return;
                if (turnHasAgent(chatId)) {
                    setLastAgentMessageForChat(chatId, text, false);
                } else {
                    appendToChat(chatId, "agent", text);
                }
                speakLive(chatId, text);
                gotDelta = true;
                bumpChatBusyWatchdog(chatId);
            }

            @Override
            public void onDone(BridgeClient.ChatResult value) {
                if (!isStreamCurrent(chatId, sid)) return;
                finishChatResponse(chatId, value);
            }

            @Override
            public void onError(String message) {
                if (!isStreamCurrent(chatId, sid)) return;
                // The run keeps going on the bridge; we only lost the pipe.
                setLastAgentMessageForChat(chatId, "… reconnecting", false);
                act.saveHandler.postDelayed(() -> recheckSession(chatId), 3_000L);
            }
        });
    }

    void syncChatRunState() {
        if (!act.computers.hasHost() || !act.aiEnabled) return; // needs a computer and AI on
        if (act.bridge == null || act.restoring) return;
        if (!isPendingAgentReply()) {
            if (!isActiveChatStreaming()) {
                refreshChatComposer();
            }
            return;
        }
        if (act.activeChatId != null) markChatStreaming(act.activeChatId);
        act.bridge.health(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject health) {
                if (act.isDead()) return;
                org.json.JSONArray active = health.optJSONArray("activeChats");
                // Mark every bridge-active chat as streaming; clear stale placeholders.
                java.util.HashSet<String> live = new java.util.HashSet<>();
                if (active != null) {
                    for (int i = 0; i < active.length(); i++) {
                        String id = active.optString(i, "");
                        if (!id.isEmpty()) live.add(id);
                    }
                }
                if (act.activeChatId != null && live.contains(act.activeChatId)) {
                    markChatStreaming(act.activeChatId);
                    return;
                }
                // Also adopt any other live runs so tabs show spinners.
                for (String id : live) {
                    markChatStreaming(id);
                }
                if (act.activeChatId != null && !live.contains(act.activeChatId) && isPendingAgentReply()) {
                    // Not running is not lost: it may have finished while the app was away,
                    // or not have gone out yet. The computer's record of the chat decides.
                    markChatStreaming(act.activeChatId);
                    recheckSession(act.activeChatId);
                }
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                if (act.activeChatId != null) markChatStreaming(act.activeChatId);
            }
        });
    }

    void bumpChatBusyWatchdog(String chatId) {
        if (chatId == null || !streamingChatIds.contains(chatId)) return;
        chatStreamLastBumpMs.put(chatId, System.currentTimeMillis());
        act.saveHandler.removeCallbacks(chatBusyWatchdog);
        act.saveHandler.postDelayed(chatBusyWatchdog, 15_000L);
    }

    void refreshChatComposer() {
        boolean thisStreaming = isActiveChatStreaming();
        if (act.chatAttachButton != null) act.chatAttachButton.setVisibility(View.VISIBLE);
        if (act.chatInput != null) act.chatInput.setVisibility(View.VISIBLE);
        if (act.chatComposerShell != null) act.chatComposerShell.setVisibility(View.VISIBLE);
        refreshAttachRow();
        if (act.sendButton != null) {
            // One action at a time: while this chat answers, Stop stands where Send was.
            act.sendButton.setEnabled(!thisStreaming);
            act.sendButton.setAlpha(1f);
            act.sendButton.setVisibility(thisStreaming ? View.GONE : View.VISIBLE);
            act.sendButton.setClickable(!thisStreaming);
        }
        if (act.stopButton != null) {
            act.stopButton.setEnabled(true);
            act.stopButton.setAlpha(1f);
            // Strictly about the chat you are looking at. This used to fall back to
            // "exactly one chat is streaming", which put a stop button in front of an
            // idle session and let it kill a run belonging to a different one.
            boolean showStop = thisStreaming || isPendingAgentReply();
            act.stopButton.setVisibility(showStop ? View.VISIBLE : View.GONE);
        }
        // The floating mini chat mirrors this chat: the same Stop in place of Send.
        if (act.miniChat != null) act.miniChat.setBusy(thisStreaming || isPendingAgentReply());
        act.chatView.refreshChatRunBanner();
    }

    /** Update the trailing agent bubble; finalRender runs KaTeX. */
    private void setLastAgentMessage(String text, boolean finalRender) {
        setLastAgentMessageForChat(act.activeChatId, text, finalRender);
    }

    void setLastAgentMessageForChat(String chatId, String text, boolean finalRender) {
        if (text == null) text = "";
        // adb install kills the app without a clean onPause — flush disk ASAP.
        if (text.contains("deploying") || text.contains("deploy done")
                || text.contains("adb install") || text.contains("flush session")) {
            act.saveHandler.post(() -> act.persistence.saveSessionNow(true));
        }
        if (!turnHasAgent(chatId)) {
            appendToChat(chatId, "agent", text);
            return;
        }
        boolean visible = chatId == null || chatId.equals(act.activeChatId);
        if (visible) {
            String plain = act.chatPlain.toString();
            int[] span = agentBodySpan(plain);
            if (span == null) {
                appendChat("agent", text);
                return;
            }
            act.chatPlain.setLength(0);
            act.chatPlain.append(plain, 0, span[0]).append(text).append(plain, span[1], plain.length());
            if (finalRender) {
                evalChatJs("replaceLastAgent(" + JSONObject.quote(text) + ")");
                syncActiveFromUi();
                act.persistence.scheduleSave();
            } else {
                // Live path only — never scheduleSave here (main-thread save jank
                // made streaming choppy and dropped the tail of replies).
                evalChatJs("updateLastAgentLive(" + JSONObject.quote(text) + ")");
            }
            refreshChatComposer();
            return;
        }
        ChatSession c = findChat(chatId);
        if (c == null) return;
        String plain = c.log.toString();
        int[] span = agentBodySpan(plain);
        if (span == null) {
            appendToChat(chatId, "agent", text);
            return;
        }
        c.log.setLength(0);
        c.log.append(plain, 0, span[0]).append(text).append(plain, span[1], plain.length());
        c.updatedAt = System.currentTimeMillis();
        if (finalRender) act.persistence.scheduleSave();
    }

    /**
     * Start/end of the latest agent body in {@code plain}, excluding any tool/you/…
     * blocks that follow it. Null if no agent entry exists.
     */
    private static int[] agentBodySpan(String plain) {
        if (plain == null || plain.isEmpty()) return null;
        int idx = plain.lastIndexOf("\nagent:\n");
        int start;
        if (idx >= 0) start = idx + "\nagent:\n".length();
        else if (plain.startsWith("agent:\n")) start = "agent:\n".length();
        else return null;
        String rest = plain.substring(start);
        Matcher m = CHAT_MESSAGE_START.matcher("\n" + rest);
        int end = plain.length();
        if (m.find()) {
            // m.start() indexes into ("\n" + rest): the newline found there is the one that
            // separates the body from the next block, at rest[m.start() - 1]. It is not part
            // of the body: counting it in made every rewrite of a reply that has tool steps
            // after it swallow the separator ("…done.tool:").
            end = start + Math.max(0, m.start() - 1);
        }
        return new int[]{start, end};
    }

    /** True when the current user turn already has an agent block (tools may follow). */
    boolean turnHasAgent(String chatId) {
        String plain = chatLogPlain(chatId);
        if (plain == null || plain.isEmpty()) return false;
        int you = plain.lastIndexOf("\nyou:\n");
        if (plain.startsWith("you:\n") && you < 0) you = 0;
        int agent = plain.lastIndexOf("\nagent:\n");
        if (plain.startsWith("agent:\n") && agent < 0) agent = 0;
        return agent >= 0 && agent > you;
    }

    private void replaceLastAgentPlaceholder(String text) {
        setLastAgentMessage(text, true);
    }

    void appendChat(String who, String text) {
        // With no computer the chat is closed: say it where it can be seen.
        if (!act.computers.hasHost() && ("warn".equals(who) || "error".equals(who))) {
            act.snackbar(text, true);
            return;
        }
        appendToChat(act.activeChatId, who, text);
    }

    void appendToChat(String chatId, String who, String text) {
        if (text == null) text = "";
        boolean visible = chatId == null || chatId.equals(act.activeChatId);
        if (visible) {
            if (act.chatPlain.length() > 0) act.chatPlain.append('\n');
            act.chatPlain.append(who).append(":\n").append(text);
            trimChatLog(act.chatPlain);
            evalChatJs("appendMessage(" + JSONObject.quote(who) + "," + JSONObject.quote(text) + ")");
            syncActiveFromUi();
            act.persistence.scheduleSave();
            return;
        }
        ChatSession c = findChat(chatId);
        if (c == null) return;
        if (c.log.length() > 0) c.log.append('\n');
        c.log.append(who).append(":\n").append(text);
        trimChatLog(c.log);
        c.updatedAt = System.currentTimeMillis();
        act.persistence.scheduleSave();
    }

    /** True when the transcript's last labelled block is an agent prose bubble. */
    private boolean lastChatEntryIsAgent(String chatId) {
        String plain = chatLogPlain(chatId);
        if (plain == null || plain.isEmpty()) return false;
        int you = plain.lastIndexOf("\nyou:\n");
        int agent = plain.lastIndexOf("\nagent:\n");
        int tool = plain.lastIndexOf("\ntool:\n");
        int warn = plain.lastIndexOf("\nwarn:\n");
        int err = plain.lastIndexOf("\nerror:\n");
        if (plain.startsWith("agent:\n") && agent < 0) agent = 0;
        if (plain.startsWith("tool:\n") && tool < 0) tool = 0;
        int last = Math.max(Math.max(you, agent), Math.max(tool, Math.max(warn, err)));
        return last >= 0 && last == agent;
    }

    private String chatLogPlain(String chatId) {
        if (chatId == null || chatId.equals(act.activeChatId)) return act.chatPlain.toString();
        ChatSession c = findChat(chatId);
        return c != null ? c.log.toString() : "";
    }

    private String peekLastAgentText(String chatId) {
        String plain = chatLogPlain(chatId);
        if (plain == null) return "";
        int idx = plain.lastIndexOf("\nagent:\n");
        int start;
        if (idx >= 0) start = idx + "\nagent:\n".length();
        else if (plain.startsWith("agent:\n")) start = "agent:\n".length();
        else return "";
        // Stop at the next labelled block if any (should not happen if last is agent).
        String rest = plain.substring(start);
        Matcher m = CHAT_MESSAGE_START.matcher("\n" + rest);
        if (m.find()) {
            return rest.substring(0, Math.max(0, m.start() - 1));
        }
        return rest;
    }

    /** Append a tool step into the agent message (no checkmarks, one bubble). */
    void appendToolStepForChat(String chatId, String line, String status) {
        if (line == null || line.isEmpty()) return;
        final String clean = stripToolMarks(line);
        if (clean.isEmpty()) return;
        final String st = status == null || status.isEmpty() ? "running" : status;
        String plain = chatLogPlain(chatId);
        boolean updateLast = false;
        if ("completed".equals(st) || "error".equals(st)) {
            if (plain != null) {
                int idx = plain.lastIndexOf("\ntool:\n");
                if (idx >= 0 && idx == plain.lastIndexOf("\ntool:\n")) {
                    String after = plain.substring(idx + "\ntool:\n".length());
                    if (!after.contains("\n") && !after.startsWith("✓") && !after.startsWith("✗")) {
                        updateLast = true;
                    }
                }
            }
        }
        if (updateLast) {
            setLastToolMessageForChat(chatId, clean);
        } else {
            persistChatLine(chatId, "tool", clean);
            boolean visible = chatId == null || chatId.equals(act.activeChatId);
            if (visible) {
                evalChatJs("upsertAgentStep(" + JSONObject.quote(clean) + ","
                        + JSONObject.quote(st) + ")");
            }
        }
    }

    /** Write a labelled chat line to the transcript without assuming DOM shape. */
    private void persistChatLine(String chatId, String who, String text) {
        if (text == null) text = "";
        boolean visible = chatId == null || chatId.equals(act.activeChatId);
        if (visible) {
            if (act.chatPlain.length() > 0) act.chatPlain.append('\n');
            act.chatPlain.append(who).append(":\n").append(text);
            trimChatLog(act.chatPlain);
            syncActiveFromUi();
            act.persistence.scheduleSave();
            return;
        }
        ChatSession c = findChat(chatId);
        if (c == null) return;
        if (c.log.length() > 0) c.log.append('\n');
        c.log.append(who).append(":\n").append(text);
        trimChatLog(c.log);
        c.updatedAt = System.currentTimeMillis();
        act.persistence.scheduleSave();
    }

    private static String stripToolMarks(String line) {
        if (line == null) return "";
        String t = line.trim();
        if (t.startsWith("✓ ") || t.startsWith("✗ ")) return t.substring(2).trim();
        if (t.startsWith("✓") || t.startsWith("✗")) return t.substring(1).trim();
        return line;
    }

    private void setLastToolMessageForChat(String chatId, String text) {
        text = stripToolMarks(text);
        boolean visible = chatId == null || chatId.equals(act.activeChatId);
        if (visible) {
            String plain = act.chatPlain.toString();
            int idx = plain.lastIndexOf("\ntool:\n");
            if (idx < 0 && plain.startsWith("tool:\n")) idx = 0;
            if (idx < 0) {
                appendToChat(chatId, "tool", text);
                return;
            }
            int start = idx == 0 && plain.startsWith("tool:\n")
                    ? "tool:\n".length()
                    : idx + "\ntool:\n".length();
            act.chatPlain.setLength(0);
            act.chatPlain.append(plain, 0, start).append(text);
            evalChatJs("replaceLastTool(" + JSONObject.quote(text) + ")");
            syncActiveFromUi();
            return;
        }
        ChatSession c = findChat(chatId);
        if (c == null) return;
        String plain = c.log.toString();
        int idx = plain.lastIndexOf("\ntool:\n");
        if (idx < 0 && plain.startsWith("tool:\n")) idx = 0;
        if (idx < 0) {
            appendToChat(chatId, "tool", text);
            return;
        }
        int start = idx == 0 && plain.startsWith("tool:\n")
                ? "tool:\n".length()
                : idx + "\ntool:\n".length();
        c.log.setLength(0);
        c.log.append(plain, 0, start).append(text);
        c.updatedAt = System.currentTimeMillis();
    }

    /**
     * Caps a chat transcript. The whole log is re-serialized on every autosave and
     * re-injected into the WebView on every switch, so unbounded growth costs on each.
     * Trims at a message boundary so the retained text stays parseable.
     */
    private static final Pattern CHAT_MESSAGE_START =
            Pattern.compile("\\n(?=(?:you|agent|tool|warn|error|system):\\n)");

    private static void trimChatLog(StringBuilder log) {
        if (log.length() <= MAX_CHAT_LOG_CHARS) return;
        int cut = log.length() - MAX_CHAT_LOG_CHARS;
        // A label counts only alone on its line ("agent:" then a newline, as it is written):
        // a reply quoting "error: expected ';'" is not a new message.
        // Must cut at a message start, not just any newline: message bodies contain
        // newlines, and the chat view re-labels an unlabelled leading fragment as an
        // agent turn — so a mid-body cut would show your own words as the agent's.
        Matcher m = CHAT_MESSAGE_START.matcher(log);
        if (m.find(cut)) {
            log.delete(0, m.start() + 1);
        } else {
            log.delete(0, cut);
        }
    }

    void evalChatJs(String script) {
        // The floating instant chat mirrors the main chat view, update for update.
        if (act.miniChat != null) act.miniChat.evalJs(script);
        final WebView web = act.chatWeb;
        if (web == null || !act.chatWebReady) return;
        // Capture the view: the field is nulled in onDestroy while posts are pending.
        web.post(() -> {
            if (act.chatWeb == web) web.evaluateJavascript(script, null);
        });
    }
}
