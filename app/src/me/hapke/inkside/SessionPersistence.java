package me.hapke.inkside;

import android.graphics.Typeface;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Saving and restoring the whole app session (documents, chats, panels, pens).
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class SessionPersistence {
    private final MainActivity act;

    private final Runnable sessionCheckpointRunnable;

    /** Re-arms autosave if the bridge never answers the restore reads. */
    private static final long RESTORE_TIMEOUT_MS = 8000L;
    private final Runnable restoreWatchdog;

    private boolean saveErrorReported = false;

    /** True while the pending save was scheduled for a camera move only. */
    private boolean pendingSaveIsCamera;

    SessionPersistence(MainActivity act) {
        this.act = act;
        sessionCheckpointRunnable = act.conversations::onSessionCheckpoint;
        restoreWatchdog = () -> {
            if (!act.restoring) return;
            Log.w(MainActivity.TAG, "restore timed out after " + RESTORE_TIMEOUT_MS + "ms; re-arming autosave");
            finishRestore();
        };
    }

    /**
     * A save for a scroll/zoom only. Serialising the session (thousands of strokes)
     * 400ms after every fling ran into the next fling and set off large GCs; the
     * position can wait until scrolling pauses. Never delays a content save.
     */
    void scheduleCameraSave() {
        if (act.restoring || act.stateStore == null) return;
        act.sessionDirty = true;
        if (act.saveHandler.hasCallbacks(act.saveRunnable) && !pendingSaveIsCamera) return;
        pendingSaveIsCamera = true;
        act.saveHandler.removeCallbacks(act.saveRunnable);
        // With live sync on, ink reaches the other device sooner when it is saved sooner.
        act.saveHandler.postDelayed(act.saveRunnable,
                act.remoteSync != null && PairedHosts.liveSync(act) ? 1_500L : 4_000L);
    }

    void scheduleSave() {
        if (act.restoring || act.stateStore == null) return;
        pendingSaveIsCamera = false;
        act.sessionDirty = true;
        act.saveHandler.removeCallbacks(act.saveRunnable);
        // Short debounce — adb install can kill the process without a clean onPause,
        // so waiting 1.2s was losing work.
        act.saveHandler.postDelayed(act.saveRunnable, 400);
        act.saveHandler.removeCallbacks(sessionCheckpointRunnable);
        act.saveHandler.postDelayed(sessionCheckpointRunnable, 8_000L);
    }

    void saveSessionNow() {
        saveSessionNow(false);
    }

    /**
     * @param waitForDisk when true, block briefly until the write finishes (lifecycle /
     *                    deploy flush). Never use from the streaming hot path — that
     *                    starved WebView updates and truncated agent replies.
     */
    void saveSessionNow(boolean waitForDisk) {
        if (act.restoring || act.stateStore == null || act.canvas == null) return;
        if (!waitForDisk && act.canvas.isInkInProgress()) {
            // Building the state runs on the UI thread: landing mid-stroke, it stalled
            // the pen halfway through the line. Go again once the pen is up.
            act.saveHandler.removeCallbacks(act.saveRunnable);
            act.saveHandler.postDelayed(act.saveRunnable, 250);
            return;
        }
        act.sessionDirty = false;
        pendingSaveIsCamera = false;
        act.saveHandler.removeCallbacks(act.saveRunnable);
        act.saveHandler.removeCallbacks(sessionCheckpointRunnable);
        long perf = Perf.begin("session.save");
        try {
            act.conversations.syncActiveFromUi();
            final JSONObject state = act.canvas.exportCanvasState();
            state.put("chatLog", act.chatPlain.toString());
            state.put("chatDraft", act.chatInput != null ? act.chatInput.getText().toString() : "");
            state.put("activeChatId", act.activeChatId != null ? act.activeChatId : "");
            // The chats go to their own file, and only when one changed (see AppStateStore#saveChats);
            // what is typed but not sent changes all the time and stays with the session.
            final String chatsSig = chatsSignature();
            org.json.JSONArray chatsJson = null;
            if (!chatsSig.equals(chatsWrittenSig)) {
                chatsJson = new org.json.JSONArray();
                for (ChatSession c : act.chats) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.id);
                    o.put("title", c.title);
                    o.put("log", c.log.toString());
                    o.put("updatedAt", c.updatedAt);
                    o.put("projectPath", c.projectPath != null ? c.projectPath : "");
                    if (c.pinned) o.put("pinned", true);
                    if (c.model != null) o.put("model", c.model);
                    if (c.effort != null) o.put("effort", c.effort);
                    chatsJson.put(o);
                }
            }
            final org.json.JSONArray chatsOut = chatsJson;
            JSONObject drafts = new JSONObject();
            for (ChatSession c : act.chats) {
                if (c.draft != null && !c.draft.isEmpty()) drafts.put(c.id, c.draft);
            }
            state.put(CHAT_DRAFTS, drafts);
            state.put(CHATS_IN_FILE, true);
            state.put("selectedColorIndex", act.selectedColorIndex);
            if (act.canvas != null) state.put("palmRejection", act.canvas.isPalmRejection());
            if (act.canvas != null) state.put("fingerMode", act.canvas.isFingerMode());
            if (act.canvas != null) state.put("threeFingerUndo", act.canvas.isThreeFingerUndo());
            if (act.canvas != null) state.put("threeFingerDocs", act.canvas.isThreeFingerDocs());
            if (act.canvas != null) {
                JSONArray four = new JSONArray();
                for (int way = 0; way < FingerSwipes.DIRECTIONS; way++) four.put(act.canvas.getFourFingerAction(way));
                state.put("fourFingerActions", four);
            }
            if (act.canvas != null) state.put("quickFavorites", act.canvas.isQuickFavoritesEnabled());
            if (act.canvas != null) state.put("shapeSnap", act.canvas.isShapeSnapEnabled());
            if (act.canvas != null) state.put("penOutline", act.canvas.isPenOutline());
            state.put("keepUndoHistory", act.keepUndoHistory);
            if (act.handwriting != null) {
                state.put("handwritingEnabled", act.handwriting.isEnabled());
                state.put("handwritingLang", act.handwriting.getLanguage());
            }
            state.put("toolOptionsExpanded", act.toolOptionsExpanded);
            if (act.canvas != null) state.put("stabilization", act.canvas.getStabilization());
            if (act.canvas != null) state.put("pressureSensitivity", act.canvas.getPressureSensitivity());
            state.put("pens", act.penTools.pensToJson());
            JSONArray eraserJson = new JSONArray();
            for (float v : act.eraserSizes) eraserJson.put(v);
            state.put("eraserSizes", eraserJson);
            state.put("eraserSlot", act.eraserSlot);
            JSONArray favJson = new JSONArray();
            for (int c : act.favoriteColors) favJson.put(c);
            state.put("favoriteColors", favJson);
            state.put("brush", CodeCanvasView.BRUSH_KEYS[act.brush]);
            state.put("penBrush", CodeCanvasView.BRUSH_KEYS[act.penBrush]);
            state.put("writingBrush", CodeCanvasView.BRUSH_KEYS[act.writingBrush]);
            JSONObject shapeTool = new JSONObject();
            shapeTool.put("kind", act.shapeKind);
            shapeTool.put("fill", act.shapeFill);
            shapeTool.put("border", act.shapeBorder);
            shapeTool.put("width", act.shapeBorderWidth);
            shapeTool.put("dash", act.shapeDash);
            state.put("lineStyle", act.lineStyle);
            state.put("shapeTool", shapeTool);
            JSONObject textDefaults = new JSONObject();
            textDefaults.put("size", (double) CanvasTextField.newSize);
            textDefaults.put("family", CanvasTextField.newFamily);
            textDefaults.put("style", CanvasTextField.newStyle);
            textDefaults.put("color", CanvasTextField.newColor);
            textDefaults.put("opens", act.textBoxOpens);
            state.put("textDefaults", textDefaults);
            state.put("workspaceDir", act.workspaceDir != null ? act.workspaceDir : ".");
            state.put("activeProjectPath", act.activeProjectPath != null ? act.activeProjectPath : "");
            state.put("lastProjectPath", act.lastProjectPath != null ? act.lastProjectPath : "");
            org.json.JSONArray recentJson = new org.json.JSONArray();
            for (String r : act.recentDocs) recentJson.put(r);
            state.put("recentDocs", recentJson);
            JSONObject lastDocs = new JSONObject();
            for (java.util.Map.Entry<String, String> e : act.lastDocByProject.entrySet()) lastDocs.put(e.getKey(), e.getValue());
            state.put("lastDocByProject", lastDocs);
            org.json.JSONArray createdJson = new org.json.JSONArray();
            for (String c : act.appCreatedDocs) createdJson.put(c);
            state.put("appCreatedDocs", createdJson);
            if (act.folderExplorer != null) act.folderExplorer.persistScroll();
            state.put("folderExplorer", FolderExplorerView.exportUiState());
            state.put("chatCollapsed", act.chatCollapsed);
            state.put("explorerCollapsed", act.explorerCollapsed);
            state.put("editorCollapsed", act.editorCollapsed);
            state.put("editorViewOnly", act.editorViewOnly);
            state.put("editorPath", act.scriptEditorPath != null ? act.scriptEditorPath : "");
            state.put("lastEditorFile", act.lastEditorFile != null ? act.lastEditorFile : "");
            state.put("editorDirty", act.editorDirty);
            if (act.editorDirty && act.scriptEditorInput != null && act.scriptEditorInput.getText() != null) {
                String buffer = act.scriptEditorInput.getText().toString();
                if (buffer.length() <= MainActivity.MAX_EDITOR_BUFFER_CHARS) state.put("editorText", buffer);
            }
            state.put("chatPanelWidthDp", Math.round(act.chatView.chatPanelWidth() / act.getResources().getDisplayMetrics().density));
            state.put("editorPanelWidthDp", Math.round(act.codeEditor.editorPanelWidth() / act.getResources().getDisplayMetrics().density));
            state.put("explorerPanelWidthDp", Math.round(act.explorer.explorerPanelWidth() / act.getResources().getDisplayMetrics().density));
            state.put("appThemeId", act.appThemeId);
            state.put("codeStyleId", act.appThemeId);
            state.put("chatOnLeft", act.chatOnLeft);
            String docPath = state.optString("documentPath", "");
            // The open document's ink, images and text boxes, held out of the session file: they
            // are in the document's own file (docStore). Writing them into both made every save
            // write the ink twice (8 MB more for a long document), and every launch read it twice
            // before the first frame. Put back only when the document's file was not written.
            JSONObject held = null;
            if (!docPath.isEmpty()) {
                JSONObject slice = Documents.documentSliceFromExport(state);
                if (docPath.equals(savedDocPath) && savedDoc != null && act.docStore.isCurrent(docPath)
                        && DocumentStateStore.sameDocument(savedDoc, slice)) {
                    // Only the view or the tool moved since the document was last saved, and its file
                    // still holds that: nothing to write. Writing it out again just to compare (10 MB
                    // for a long document) followed every scroll.
                    act.docStore.noteViewOnly(docPath, slice.optJSONArray("matrix"));
                } else {
                    act.docStore.put(docPath, slice);
                    savedDocPath = docPath;
                    savedDoc = DocumentStateStore.freezeDocument(slice);
                }
                held = new JSONObject();
                for (String k : DOCUMENT_CONTENT) {
                    Object v = state.opt(k);
                    if (v == null) continue;
                    held.put(k, v);
                    state.remove(k);
                }
                state.put(INK_IN_STORE, true);
            }
            final JSONObject heldContent = held;
            // Documents are saved in their own files, and only the ones that changed;
            // the session file keeps the rest of the app's state.
            state.put("documentStatesExternal", true);
            final DocumentStateStore.Snapshot docs = act.docStore.snapshotDirty();
            final DocumentStateStore docWriter = act.docStore;
            // History goes out with the document it belongs to (every half minute, and on every
            // save while leaving), so a restart finds the two in step; it is skipped if they disagree.
            act.documents.saveUndoHistory(waitForDisk);
            final AppStateStore store = act.stateStore;
            // Each chat is also its own file, so another device can take it over (see RemoteSync).
            final java.util.Map<String, String> chatWrites = new java.util.HashMap<>();
            final java.util.List<String> chatDeletes = new java.util.ArrayList<>();
            java.util.Set<String> chatIdsNow = new java.util.HashSet<>();
            for (ChatSession c : act.chats) {
                chatIdsNow.add(c.id);
                String sig = chatSignature(c);
                if (sig.equals(chatSig.get(c.id))) continue;
                JSONObject co = new JSONObject();
                co.put("id", c.id);
                co.put("title", c.title);
                co.put("log", c.log.toString());
                co.put("updatedAt", c.updatedAt);
                co.put("projectPath", c.projectPath != null ? c.projectPath : "");
                if (c.pinned) co.put("pinned", true);
                if (c.model != null) co.put("model", c.model);
                if (c.effort != null) co.put("effort", c.effort);
                chatWrites.put(c.id, co.toString());
                chatSig.put(c.id, sig);
                writtenChatIds.add(c.id);
            }
            for (String id : new java.util.ArrayList<>(writtenChatIds)) {
                if (!chatIdsNow.contains(id)) {
                    chatDeletes.add(id);
                    writtenChatIds.remove(id);
                    chatSig.remove(id);
                }
            }
            // Which chat files hold their chat as it is (see restoreChatFiles).
            JSONObject chatFiles = new JSONObject();
            for (ChatSession c : act.chats) {
                long[] disk = chatOnDisk.get(c.id);
                String sig = chatSig.get(c.id);
                if (disk == null || sig == null || chatWrites.containsKey(c.id)) continue;
                chatFiles.put(c.id, new JSONArray().put(disk[0]).put(disk[1]).put(sig));
            }
            state.put(CHAT_FILES, chatFiles);
            final java.io.File chatsDir = act.chatsDir;
            Perf.end("session.save", perf, docPath);
            perf = 0L;
            if (!waitForDisk) {
                act.saveExecutor.execute(() -> {
                    writeChatFiles(chatsDir, chatWrites, chatDeletes);
                    writeChats(store, state, chatsOut, chatsSig);
                    String failure = writeSession(store, state, heldContent, docWriter, docs, docPath);
                    if (failure == null) return;
                    final String reason = failure;
                    act.saveHandler.post(() -> {
                        if (act.isDead() || saveErrorReported) return;
                        saveErrorReported = true;
                        act.conversations.appendChat("warn", "session could not be saved: " + reason);
                    });
                });
                return;
            }
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            final String[] fail = {null};
            act.saveExecutor.execute(() -> {
                try {
                    writeChatFiles(chatsDir, chatWrites, chatDeletes);
                    writeChats(store, state, chatsOut, chatsSig);
                    fail[0] = writeSession(store, state, heldContent, docWriter, docs, docPath);
                } finally {
                    done.countDown();
                }
            });
            try {
                long perfWait = Perf.begin("session.saveWait");
                done.await(2, java.util.concurrent.TimeUnit.SECONDS);
                Perf.end("session.saveWait", perfWait, null);
                if (act.undoHistory != null) act.undoHistory.flush(1000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (fail[0] != null && !saveErrorReported) {
                saveErrorReported = true;
                act.conversations.appendChat("warn", "session could not be saved: " + fail[0]);
            }
        } catch (Exception e) {
            Log.e(MainActivity.TAG, "building session state failed", e);
        } finally {
            if (perf != 0L) Perf.end("session.save", perf, "failed");
        }
    }

    /** The open document as the last save handed it over ({@link DocumentStateStore#freezeDocument}). */
    private String savedDocPath;
    private JSONObject savedDoc;

    /**
     * The canvas now shows {@code slice}, just read from the document's file: a save that hands
     * the same back has nothing to write (the first save after opening used to write the whole
     * document out to compare it).
     */
    void documentLoaded(String path, JSONObject slice) {
        try {
            savedDoc = DocumentStateStore.freezeDocument(slice);
            savedDocPath = path;
        } catch (Exception e) {
            savedDoc = null;
            savedDocPath = null;
        }
    }

    /** Chat files known to hold their chat as it is: id → [length, modified, chatSignature]. */
    private static final String CHAT_FILES = "chatFiles";

    /**
     * A chat whose file is still as the last run left it, holding the chat as it is now, needs no
     * writing: the first save of every launch used to turn each chat into JSON on the UI thread
     * (a few MB for a few hundred chats) and compare it with its file.
     */
    private void restoreChatFiles(JSONObject known) {
        if (known == null || act.chatsDir == null) return;
        for (ChatSession c : act.chats) {
            JSONArray k = known.optJSONArray(c.id);
            if (k == null || k.length() != 3) continue;
            String sig = chatSignature(c);
            if (!sig.equals(k.optString(2))) continue;
            java.io.File f = new java.io.File(act.chatsDir, c.id + ".json");
            long length = k.optLong(0, -1), modified = k.optLong(1, -1);
            if (!f.isFile() || f.length() != length || f.lastModified() != modified) continue;
            chatSig.put(c.id, sig);
            writtenChatIds.add(c.id);
            chatOnDisk.put(c.id, new long[]{length, modified});
        }
    }

    /** The session's chats are in {@link AppStateStore#CHATS_NAME} (unless it lists them itself). */
    private static final String CHATS_IN_FILE = "chatsInFile";
    /** Each chat's unsent text, by chat id. */
    private static final String CHAT_DRAFTS = "chatDrafts";
    /** What the chats file holds ({@link #chatsSignature}); written by the save thread. */
    private volatile String chatsWrittenSig = "";

    /** Every chat, in order, as {@link #chatSignature} sees it: equal means nothing to write. */
    private String chatsSignature() {
        StringBuilder sb = new StringBuilder(act.chats.size() * 48);
        for (ChatSession c : act.chats) sb.append(c.id).append('=').append(chatSignature(c)).append(';');
        return sb.toString();
    }

    /**
     * Save thread, before the session: the chats file when the chats changed. Should it fail, the
     * session carries the chats itself this time (restore prefers those), so nothing is lost.
     */
    private void writeChats(AppStateStore store, JSONObject state, org.json.JSONArray chats, String sig) {
        if (chats == null) return;
        String failure = store.saveChats(chats);
        if (failure == null) {
            chatsWrittenSig = sig;
            return;
        }
        Log.w(MainActivity.TAG, "chats file not written (" + failure + "); kept in the session");
        try {
            state.put("chats", chats);
        } catch (Exception ignored) {
        }
    }

    /** What of the open document stays in its own file only (see saveSessionNow). */
    private static final String[] DOCUMENT_CONTENT = {"strokes", "images", "textFields", SyncMerge.CONFLICTS_KEY};
    /** The session's document content is in the document's file: read it from there. */
    private static final String INK_IN_STORE = "inkInStore";
    /** The session holds content its document's file did not get: merge the two on launch. */
    private static final String INK_UNSAVED = "inkUnsaved";
    /** What a document's file decides on launch, over what the session says. */
    private static final String[] DOCUMENT_FIELDS = {"strokes", "images", "textFields", SyncMerge.CONFLICTS_KEY,
            "pageCount", "blankOwned", "blankPrefix", "pageBg", "plainPaper", "pageStyle", "pageRuleScale",
            "pageLooks", "webBlocks"};

    private final java.util.Map<String, String> chatSig = new java.util.concurrent.ConcurrentHashMap<>();

    /** The file holds exactly this text. */
    private static boolean sameJson(java.io.File f, String json) {
        try {
            byte[] want = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (f.length() != want.length) return false;
            return java.util.Arrays.equals(LocalWorkspace.readAll(f), want);
        } catch (Exception e) {
            return false;
        }
    }
    private final java.util.HashSet<String> writtenChatIds = new java.util.HashSet<>();

    /** What makes one version of a chat differ from another (cheap: no log copy). */
    static String chatSignature(ChatSession c) {
        return c.updatedAt + ":" + c.log.length() + ":" + (c.title != null ? c.title.hashCode() : 0)
                + ":" + (c.projectPath != null ? c.projectPath.hashCode() : 0)
                + ":" + c.model + ":" + c.effort;
    }

    /** A chat taken over from another device is already on disk as it came: do not write it back. */
    void chatAdopted(ChatSession c) {
        writtenChatIds.add(c.id);
        chatDiskSeen(c.id);
        // After chatDiskSeen, which forgets it: before, every adopted chat was written once more.
        chatSig.put(c.id, chatSignature(c));
    }

    /**
     * Each chat file as this app last wrote or read it ({length, mtime}). A chat file that is
     * different now was brought by sync, and is taken in before this app writes its chat.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> chatOnDisk =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The chat's file as it is now has been looked at: the next save may replace it. */
    void chatDiskSeen(String id) {
        if (act.chatsDir == null || id == null) return;
        java.io.File f = new java.io.File(act.chatsDir, id + ".json");
        if (f.isFile()) chatOnDisk.put(id, new long[]{f.length(), f.lastModified()});
        else chatOnDisk.remove(id);
        // Write this chat again on the next save even if it did not change since.
        chatSig.remove(id);
    }

    /** Save thread: chat files for what changed, and the files of chats that were deleted. */
    private void writeChatFiles(java.io.File dir, java.util.Map<String, String> writes, java.util.List<String> deletes) {
        if (dir == null || (writes.isEmpty() && deletes.isEmpty())) return;
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            final java.util.List<String> broughtMeanwhile = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, String> e : writes.entrySet()) {
                // A chat whose file already says this is left as it is: every launch used to give all
                // of them new timestamps, and sync sent each one again.
                final String json = e.getValue();
                final String id = e.getKey();
                java.io.File f = new java.io.File(dir, id + ".json");
                synchronized (DocumentStateStore.FILES) {
                    long[] seen = chatOnDisk.get(id);
                    boolean known = seen != null && f.isFile() && f.length() == seen[0] && f.lastModified() == seen[1];
                    if (f.isFile() && !known && !sameJson(f, json)) {
                        // Sync brought this chat from another device since this app last wrote or
                        // read it: taken in first (nothing of either is lost), then written.
                        broughtMeanwhile.add(id + ".json");
                        continue;
                    }
                    ChangedOnlyWriter.write(f, w -> w.write(json));
                    if (f.isFile()) chatOnDisk.put(id, new long[]{f.length(), f.lastModified()});
                }
            }
            if (!broughtMeanwhile.isEmpty()) {
                // Taking it in marks the chat to be written again (and saves) when this one has
                // more; a chat still answering takes it in when its turn ends.
                act.saveHandler.post(() -> {
                    if (act.isDead()) return;
                    act.conversations.adoptChatFiles(broughtMeanwhile, java.util.Collections.emptyList());
                });
            }
            for (String id : deletes) {
                //noinspection ResultOfMethodCallIgnored
                new java.io.File(dir, id + ".json").delete();
            }
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "could not write chat files", e);
        }
        if (!writes.isEmpty() || !deletes.isEmpty()) {
            act.saveHandler.post(() -> {
                if (act.remoteSync != null) act.remoteSync.requestSoon();
            });
        }
    }

    /**
     * Save thread: the changed documents, then the session. Nothing here may throw —
     * running out of memory mid-save used to take the whole app down.
     *
     * @param held the open document's content, kept out of {@code state} (null: none open)
     * @return null on success, else a short reason
     */
    private String writeSession(AppStateStore store, JSONObject state, JSONObject held, DocumentStateStore docs,
                                DocumentStateStore.Snapshot snap, String openPath) {
        String failure;
        try {
            failure = docs.flush(snap);
            if (held != null && (failure != null || snap.diverged.contains(openPath))) {
                // The document's file does not hold what the screen shows (it failed, or sync
                // replaced it meanwhile and the two are merged next): the session keeps it, and
                // the next launch merges it with the file (see restoreSession).
                for (java.util.Iterator<String> it = held.keys(); it.hasNext(); ) {
                    String k = it.next();
                    state.put(k, held.get(k));
                }
                state.remove(INK_IN_STORE);
                state.put(INK_UNSAVED, true);
            }
            String main = store.save(state);
            if (failure == null) failure = main;
        } catch (Throwable t) {
            failure = t.getMessage() != null ? t.getMessage() : t.toString();
            Log.e(MainActivity.TAG, "session save threw", t);
        }
        final boolean docsOk = failure == null;
        act.saveHandler.post(() -> {
            if (docsOk && !snap.slices.isEmpty() && act.remoteSync != null) act.remoteSync.requestSoon();
            String open = act.canvas != null ? act.canvas.getDocumentPath() : openPath;
            if (docsOk) docs.release(snap, open);
            else docs.retry(snap);
            if (!snap.diverged.isEmpty()) {
                // Sync brought another device's copy while these waited to be written: merge.
                docs.divergedAfterFlush(snap, open);
                if (open != null && snap.diverged.contains(open)) act.documents.reloadOpenInkFromStore();
            }
        });
        return failure;
    }

    /** @return true if a previous session was restored */
    boolean restoreSession() {
        if (act.stateStore == null || !act.stateStore.hasState()) return false;
        long perf = Perf.begin("session.load");
        JSONObject state = act.stateStore.load(act.docStore::importNow);
        Perf.end("session.load", perf, null);
        act.docStore.saveIndexNow();
        String loadWarning = act.stateStore.consumeLoadWarning();
        if (loadWarning != null) {
            // Never lose a canvas silently — say so, whether or not the fallback worked.
            final String w = loadWarning;
            act.saveHandler.post(() -> {
                if (!act.isDead()) act.conversations.appendChat("warn", w);
            });
        }
        if (state == null) return false;
        org.json.JSONArray sheetsJson = state.optJSONArray("sheets");
        org.json.JSONArray imagesJson = state.optJSONArray("images");
        org.json.JSONArray strokesJson = state.optJSONArray("strokes");
        org.json.JSONArray textFieldsJson = state.optJSONArray("textFields");
        org.json.JSONArray pdfsJson = state.optJSONArray("pdfs");
        org.json.JSONArray scriptsJson = state.optJSONArray("scripts");
        boolean hasSheets = sheetsJson != null && sheetsJson.length() > 0;
        boolean hasImages = imagesJson != null && imagesJson.length() > 0;
        boolean hasStrokes = strokesJson != null && strokesJson.length() > 0;
        boolean hasTextFields = textFieldsJson != null && textFieldsJson.length() > 0;
        boolean hasPdfs = pdfsJson != null && pdfsJson.length() > 0;
        boolean hasScripts = scriptsJson != null && scriptsJson.length() > 0;
        boolean hasChats = (state.optJSONArray("chats") != null
                && state.optJSONArray("chats").length() > 0) || state.optBoolean(CHATS_IN_FILE, false);
        boolean hasLegacyChat = state.optString("chatLog", "").length() > 0;
        boolean hasLayout = state.has("chatCollapsed") || state.has("explorerCollapsed")
                || state.has("editorCollapsed")
                || state.has("appThemeId") || state.has("activeChatId");
        // Legacy: strokes nested under sheets also count
        if (!hasStrokes && hasSheets) {
            for (int i = 0; i < sheetsJson.length(); i++) {
                if (sheetsJson.optJSONObject(i) != null
                        && sheetsJson.optJSONObject(i).optJSONArray("strokes") != null
                        && sheetsJson.optJSONObject(i).optJSONArray("strokes").length() > 0) {
                    hasStrokes = true;
                    break;
                }
            }
        }
        boolean hasDocument = state.optString("documentPath", "").length() > 0;
        // Notes / document / scripts / UI-only sessions must restore too —
        // otherwise the next autosave overwrites a real blob with empty defaults.
        if (!hasSheets && !hasImages && !hasStrokes && !hasChats && !hasLegacyChat
                && !hasTextFields && !hasPdfs && !hasScripts && !hasLayout && !hasDocument) {
            return false;
        }

        act.restoring = true;
        try {
            org.json.JSONObject storedDocs = state.optJSONObject("documentStates");
            if (storedDocs != null) {
                // A session from before documents had their own files: move each one
                // out (the next save writes them) and let go of the inline copy.
                for (java.util.Iterator<String> it = storedDocs.keys(); it.hasNext(); ) {
                    String k = it.next();
                    org.json.JSONObject slice = storedDocs.optJSONObject(k);
                    if (slice != null && !act.docStore.has(k)) act.docStore.put(k, slice);
                }
                state.remove("documentStates");
            } else if (!state.optBoolean("documentStatesExternal", false)) {
                // Older still: flat canvas fields for a single document.
                String migratePath = state.optString("documentPath", "");
                if (!migratePath.isEmpty() && !act.docStore.has(migratePath)) {
                    try {
                        act.docStore.put(migratePath, Documents.documentSliceFromExport(state));
                    } catch (Exception ignored) {}
                }
            }
            String openPath = state.optString("documentPath", "");
            if (!openPath.isEmpty() && state.optBoolean(INK_IN_STORE, false)) {
                // The open document's content is in its own file only: show what that file holds.
                long perfDoc = Perf.begin("session.loadDocument");
                JSONObject slice = act.docStore.get(openPath);
                Perf.end("session.loadDocument", perfDoc, openPath);
                takeDocumentFields(state, slice);
                if (slice != null) documentLoaded(openPath, slice);
                java.io.File kept = slice == null ? act.docStore.keepUnreadable(openPath) : null;
                if (kept != null) {
                    final String w = "The handwriting of " + openPath + " could not be read. A copy of its "
                            + "file is kept as " + kept.getName() + " (Document → Earlier versions).";
                    act.saveHandler.post(() -> {
                        if (!act.isDead()) act.conversations.appendChat("warn", w);
                    });
                }
            } else if (!openPath.isEmpty() && state.optBoolean(INK_UNSAVED, false)) {
                // The last save left the document's file behind what the screen showed (sync had
                // replaced it): bring the two together the way an open document meets a synced
                // copy, so neither the writing here nor the other device's is lost.
                try {
                    DocumentStateStore.Reconciled r = act.docStore.reconcile(openPath,
                            Documents.documentSliceFromExport(state));
                    if (r != null) takeDocumentFields(state, r.slice);
                } catch (Exception e) {
                    Log.w(MainActivity.TAG, "merging the unsaved ink with its file: " + e.getMessage());
                }
            }
            long perfImport = Perf.begin("canvas.import");
            act.canvas.importCanvasState(state);
            Perf.end("canvas.import", perfImport, null);
            final String docPath = state.optString("documentPath", "");
            act.keepUndoHistory = state.optBoolean("keepUndoHistory", true);
            if (!docPath.isEmpty()) act.documents.restoreUndoHistory(docPath);
            act.restoredDocumentPath = docPath.isEmpty() ? null : docPath;
            if (!docPath.isEmpty() && act.bridge != null) {
                org.json.JSONObject docSlice = act.docStore.get(docPath);
                final int pageCount = Math.max(1,
                        docSlice != null ? docSlice.optInt("pageCount", state.optInt("pageCount", 1))
                                : state.optInt("pageCount", 1));
                final boolean blankOwned = docSlice != null
                        ? docSlice.optBoolean("blankOwned", state.optBoolean("blankOwned", false))
                        : state.optBoolean("blankOwned", false);
                final int blankPrefix = Math.max(0,
                        docSlice != null ? docSlice.optInt("blankPrefix", state.optInt("blankPrefix", 0))
                                : state.optInt("blankPrefix", 0));
                // Re-bind PDF substrate after annotation import (async).
                act.documents.readPdfBytesCached(docPath, new BridgeClient.Callback<byte[]>() {
                    @Override
                    public void onSuccess(byte[] data) {
                        if (act.isDead() || act.canvas == null) return;
                        try {
                            act.canvas.openDocument(act, docPath, data, pageCount,
                                    blankOwned, blankPrefix);
                            act.overflowMenu.noteRecentDoc(docPath);
                        } catch (Exception e) {
                            act.conversations.appendChat("warn", "restore PDF: " + e.getMessage());
                        }
                    }

                    @Override
                    public void onError(String message) {
                        if (!act.isDead()) act.conversations.appendChat("warn", "restore PDF: " + message);
                    }
                });
            }
            act.canvas.refreshAllLatexTextFields();
            // Before the pencil is selected below, so the right pen is on show.
            JSONObject textDefaults = state.optJSONObject("textDefaults");
            if (textDefaults != null) {
                CanvasTextField.newSize = (float) Math.max(CanvasTextField.MIN_TEXT_SIZE,
                        textDefaults.optDouble("size", CanvasTextField.newSize));
                CanvasTextField.newFamily = textDefaults.optString("family", "sans");
                CanvasTextField.newStyle = textDefaults.optInt("style", Typeface.NORMAL);
                CanvasTextField.newColor = textDefaults.optInt("color", 0);
                act.textBoxOpens = Math.max(0, Math.min(TextTools.OPENS_LABELS.length - 1,
                        textDefaults.optInt("opens", TextTools.OPENS_KEYBOARD)));
                act.textTools.refreshTextDefaultsRow();
            }
            act.brush = CodeCanvasView.brushFromKey(state.optString("brush", ""));
            if (act.brush == CodeCanvasView.BRUSH_INK && state.optBoolean("glowBrush", false)) {
                act.brush = CodeCanvasView.BRUSH_GLOW;
            }
            act.penBrush = CodeCanvasView.brushFromKey(state.optString("penBrush",
                    act.brush == CodeCanvasView.BRUSH_HIGHLIGHTER ? "ink" : CodeCanvasView.BRUSH_KEYS[act.brush]));
            if (!CodeCanvasView.isPenBrush(act.penBrush)) act.penBrush = CodeCanvasView.BRUSH_INK;
            // Calligraphy is no longer offered: whoever had it gets plain ink.
            if (act.brush == CodeCanvasView.BRUSH_CALLIGRAPHY) act.brush = CodeCanvasView.BRUSH_INK;
            act.writingBrush = CodeCanvasView.brushFromKey(state.optString("writingBrush",
                    CodeCanvasView.BRUSH_KEYS[act.brush == CodeCanvasView.BRUSH_HIGHLIGHTER
                            ? CodeCanvasView.BRUSH_HIGHLIGHTER : act.penBrush]));
            if (act.writingBrush != CodeCanvasView.BRUSH_HIGHLIGHTER) act.writingBrush = act.penBrush;
            JSONObject shapeTool = state.optJSONObject("shapeTool");
            if (shapeTool != null) {
                act.shapeKind = ShapeLibrary.clamp(shapeTool.optInt("kind", act.shapeKind));
                act.shapeFill = shapeTool.optInt("fill", act.shapeFill);
                act.shapeBorder = shapeTool.optInt("border", act.shapeBorder);
                act.shapeBorderWidth = (float) shapeTool.optDouble("width", act.shapeBorderWidth);
                act.shapeDash = Math.max(0, Math.min(CodeCanvasView.LINE_STYLE_COUNT - 1,
                        shapeTool.optInt("dash", 0)));
            }
            act.lineStyle = Math.max(0, Math.min(CodeCanvasView.LINE_STYLE_COUNT - 1,
                    state.optInt("lineStyle", 0)));
            if (act.canvas != null) act.canvas.setLineStyle(act.lineStyle);
            act.penTools.applyShapeStyle();
            JSONArray pensJson = state.optJSONArray("pens");
            if (pensJson != null) {
                act.penTools.pensFromJson(pensJson);
            } else {
                act.penTools.migrateOldPenState(state);
            }
            JSONArray eraserJson = state.optJSONArray("eraserSizes");
            if (eraserJson != null && eraserJson.length() == 3) {
                for (int k = 0; k < 3; k++) {
                    act.eraserSizes[k] = Math.max(8f, Math.min(80f, (float) eraserJson.optDouble(k, act.eraserSizes[k])));
                }
            }
            act.eraserSlot = Math.max(0, Math.min(2, state.optInt("eraserSlot", 1)));
            if (act.canvas != null) act.canvas.setEraseRadiusPx(act.eraserSizes[act.eraserSlot]);
            JSONArray favJson = state.optJSONArray("favoriteColors");
            if (favJson != null && favJson.length() > 0) {
                act.favoriteColors.clear();
                for (int i = 0; i < favJson.length(); i++) {
                    int c = favJson.optInt(i, 0);
                    if (c != 0 && !act.favoriteColors.contains(c)) act.favoriteColors.add(c);
                }
            }
            if (act.canvas != null) act.canvas.setBrush(act.brush);
            if (act.canvas != null) {
                act.canvas.setPalmRejection(state.optBoolean("palmRejection", true));
                act.canvas.setFingerMode(state.optBoolean("fingerMode", false));
                act.syncFingerModeButton();
                act.canvas.setThreeFingerUndo(state.optBoolean("threeFingerUndo", true));
                act.canvas.setThreeFingerDocs(state.optBoolean("threeFingerDocs", true));
                JSONArray four = state.optJSONArray("fourFingerActions");
                // Before these could be chosen, one switch turned copy and paste off.
                boolean clipboardOn = state.optBoolean("fourFingerClipboard", true);
                for (int way = 0; way < FingerSwipes.DIRECTIONS; way++) {
                    String fallback = clipboardOn ? GestureActions.defaultFor(way) : GestureActions.NONE;
                    act.canvas.setFourFingerAction(way, four != null ? four.optString(way, fallback) : fallback);
                }
                act.canvas.setQuickFavoritesEnabled(state.optBoolean("quickFavorites", true));
                act.canvas.setShapeSnapEnabled(state.optBoolean("shapeSnap", true));
                act.canvas.setPenOutline(state.optBoolean("penOutline", state.optBoolean("penShadow", false)));
            }
            if (act.handwriting != null) {
                act.handwriting.setLanguage(state.optString("handwritingLang",
                        HandwritingIndex.defaultLanguage()));
                act.handwriting.setEnabled(state.optBoolean("handwritingEnabled", false));
            }
            if (act.canvas != null && state.has("stabilization")) {
                float amt = (float) state.optDouble("stabilization", 0.65);
                act.canvas.setStabilization(amt);
                if (act.stabilizationSeekBar != null) {
                    act.stabilizationSeekBar.setProgress(Math.round(amt * 100f));
                }
            }
            if (act.canvas != null && state.has("pressureSensitivity")) {
                float amt = (float) state.optDouble("pressureSensitivity", 1.0);
                act.canvas.setPressureSensitivity(amt);
                if (act.pressureSeekBar != null) {
                    act.pressureSeekBar.setProgress(Math.round(amt * 100f));
                }
            }
            act.toolOptionsExpanded = state.optBoolean("toolOptionsExpanded", false);
            act.penTools.styleToolExpandButton();
            // refreshToolOptionRow reads which tool's options are visible, and at this
            // point in restore nothing has decided that yet — it saw none, disabled the
            // expand button, and nothing re-enabled it until a tool was tapped. Let the
            // tool selection settle first; it ends by refreshing the row.
            act.saveHandler.post(act.penTools::refreshToolSelection);
            act.selectedColorIndex = act.penTools.pen().selected;
            if (state.optBoolean("eraseMode", false)) {
                act.penTools.selectEraser();
            } else {
                act.penTools.selectPencil(act.selectedColorIndex);
            }
            act.penTools.applyPenProperties();
            act.workspaceDir = state.optString("workspaceDir", ".");
            FolderExplorerView.ensurePrefsLoaded(act);
            FolderExplorerView.importUiState(state.optJSONObject("folderExplorer"));
            act.chats.clear();
            org.json.JSONArray chatsJson = state.optJSONArray("chats");
            boolean chatsFromFile = false;
            if (chatsJson == null && state.optBoolean(CHATS_IN_FILE, false)) {
                long perfChats = Perf.begin("session.loadChats");
                chatsJson = act.stateStore.loadChats();
                Perf.end("session.loadChats", perfChats, null);
                chatsFromFile = chatsJson != null;
                String w = act.stateStore.consumeLoadWarning();
                if (w != null) act.saveHandler.post(() -> {
                    if (!act.isDead()) act.conversations.appendChat("warn", w);
                });
                // Neither the file nor its backup reads: each chat also has a file of its own
                // (what sync sends), as of the last time it changed.
                if (chatsJson == null) chatsJson = chatsFromChatFiles(act.chatsDir);
            }
            JSONObject drafts = state.optJSONObject(CHAT_DRAFTS);
            if (chatsJson != null && chatsJson.length() > 0) {
                for (int i = 0; i < chatsJson.length(); i++) {
                    JSONObject o = chatsJson.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id", Conversations.newChatId());
                    // The Improve chat of earlier versions is gone from the app.
                    if (o.optBoolean("improve", false) || "app-improve".equals(id)) continue;
                    ChatSession c = new ChatSession(id, o.optString("title", "Chat"));
                    String log = o.optString("log", "");
                    if (log != null && !log.isEmpty()) c.log.append(log);
                    c.draft = drafts != null ? drafts.optString(id, "") : o.optString("draft", "");
                    c.updatedAt = o.optLong("updatedAt", System.currentTimeMillis());
                    c.projectPath = o.optString("projectPath", "");
                    c.pinned = o.optBoolean("pinned", false);
                    c.model = o.has("model") ? o.optString("model", null) : null;
                    c.effort = o.has("effort") ? o.optString("effort", null) : null;
                    act.chats.add(c);
                }
                // The file holds these exactly: no need to write it again until one changes.
                if (chatsFromFile) chatsWrittenSig = chatsSignature();
            } else {
                ChatSession c = new ChatSession(Conversations.newChatId(), "Chat");
                String log = state.optString("chatLog", "");
                if (log != null && !log.isEmpty()) c.log.append(log);
                c.draft = state.optString("chatDraft", "");
                act.chats.add(c);
            }
            act.activeProjectPath = state.optString("activeProjectPath", "");
            if (act.activeProjectPath != null && act.activeProjectPath.isEmpty()) act.activeProjectPath = null;
            act.lastProjectPath = state.optString("lastProjectPath", "");
            act.appCreatedDocs.clear();
            org.json.JSONArray createdJson = state.optJSONArray("appCreatedDocs");
            if (createdJson != null) {
                for (int i = 0; i < createdJson.length(); i++) {
                    String c = createdJson.optString(i, "");
                    if (!c.isEmpty()) act.appCreatedDocs.add(c);
                }
            }
            act.lastDocByProject.clear();
            JSONObject lastDocsJson = state.optJSONObject("lastDocByProject");
            if (lastDocsJson != null) {
                for (java.util.Iterator<String> it = lastDocsJson.keys(); it.hasNext(); ) {
                    String k = it.next();
                    String v = lastDocsJson.optString(k, "");
                    if (!k.isEmpty() && !v.isEmpty()) act.lastDocByProject.put(k, v);
                }
            }
            act.recentDocs.clear();
            org.json.JSONArray recentJson = state.optJSONArray("recentDocs");
            if (recentJson != null) {
                for (int i = 0; i < recentJson.length() && act.recentDocs.size() < MainActivity.RECENT_DOCS_MAX; i++) {
                    String r = recentJson.optString(i, "");
                    if (!r.isEmpty() && !act.recentDocs.contains(r)) act.recentDocs.add(r);
                }
            }
            if (act.lastProjectPath != null && act.lastProjectPath.isEmpty()) act.lastProjectPath = null;
            // Legacy chats without projectPath → attach to last/first project.
            String legacyProject = act.lastProjectPath != null ? act.lastProjectPath : "";
            for (ChatSession c : act.chats) {
                if (c.projectPath == null || c.projectPath.isEmpty()) {
                    c.projectPath = legacyProject;
                }
            }
            restoreChatFiles(state.optJSONObject(CHAT_FILES));
            act.conversations.ensureDefaultChat();
            String want = state.optString("activeChatId", "");
            if (want != null && act.conversations.findChat(want) != null) act.activeChatId = want;
            ChatSession active = act.conversations.activeChat();
            if (active == null || (!act.conversations.chatBelongsToActiveProject(active) && !Conversations.isGlobal(active))) {
                act.conversations.ensureChatsForActiveProject();
                active = act.conversations.activeChat();
            }
            act.chatPlain.setLength(0);
            if (active != null) {
                act.chatPlain.append(active.log);
                if (act.chatInput != null) {
                    act.chatInput.setText(active.draft != null ? active.draft : "");
                    act.chatInput.setHint(act.chatIdleHint());
                }
            }
            act.conversations.refreshChatComposer();
            if (act.chatWebReady) {
                act.conversations.evalChatJs("setAll(" + JSONObject.quote(act.chatPlain.toString()) + ")");
            }
            act.conversations.refreshChatTabs();
            if (state.has("chatPanelWidthDp")) {
                act.chatPanelWidthPx = act.dp(state.optInt("chatPanelWidthDp", MainActivity.CHAT_PANEL_W));
            }
            if (state.has("editorPanelWidthDp")) {
                act.editorPanelWidthPx = act.dp(state.optInt("editorPanelWidthDp", MainActivity.EDITOR_PANEL_W));
            }
            if (state.has("explorerPanelWidthDp")) {
                act.explorerPanelWidthPx = act.dp(state.optInt("explorerPanelWidthDp", MainActivity.EXPLORER_PANEL_W));
            }
            act.appThemeId = state.optString("appThemeId", ThemeConfig.current().id);
            // Code palette follows app theme; ignore legacy separate codeStyleId.
            act.codeStyleId = act.appThemeId;
            // Chat is left-only; ignore any legacy right-side preference.
            act.chatOnLeft = true;
            act.applyAppTheme(ThemeConfig.appThemeById(act.appThemeId));
            act.chatView.applyChatSide(true);
            act.chatView.applyChatCollapsed(state.optBoolean("chatCollapsed", true));
            act.explorer.applyExplorerCollapsed(state.optBoolean("explorerCollapsed", true));
            act.rememberLastEditorFile(state.optString("lastEditorFile", ""));
            String editorPath = state.optString("editorPath", "");
            if (!editorPath.isEmpty()) {
                if (editorPath.toLowerCase(java.util.Locale.US).endsWith(".viz")) {
                    act.codeEditor.openVizFile(editorPath);
                } else {
                    if (state.optBoolean("editorDirty", false) && state.has("editorText")) {
                        act.pendingEditorText = state.optString("editorText", "");
                    }
                    act.codeEditor.loadEditorFile(editorPath);
                }
            }
            act.codeEditor.setEditorViewOnly(state.optBoolean("editorViewOnly", false));
            act.codeEditor.applyEditorCollapsed(state.optBoolean("editorCollapsed", true));
            act.conversations.syncChatRunState();

            // Code no longer lives on the canvas — finish restore once editor/canvas are loaded.
            finishRestore();
            return true;
        } catch (Exception e) {
            Log.e(MainActivity.TAG, "restoreSession failed", e);
            finishRestore();
            return false;
        }
    }

    /** The chats as their own files have them (see writeChatFiles), oldest change first; null if none. */
    private static org.json.JSONArray chatsFromChatFiles(java.io.File dir) {
        java.io.File[] files = dir != null ? dir.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (files == null || files.length == 0) return null;
        java.util.List<JSONObject> list = new java.util.ArrayList<>();
        for (java.io.File f : files) {
            try {
                JSONObject o = new JSONObject(new String(LocalWorkspace.readAll(f), java.nio.charset.StandardCharsets.UTF_8));
                if (!o.optString("id", "").isEmpty()) list.add(o);
            } catch (Exception ignored) {
                // An unreadable chat file is left out.
            }
        }
        if (list.isEmpty()) return null;
        java.util.Collections.sort(list, (a, b) -> Long.compare(a.optLong("updatedAt", 0), b.optLong("updatedAt", 0)));
        org.json.JSONArray out = new org.json.JSONArray();
        for (JSONObject o : list) out.put(o);
        Log.w(MainActivity.TAG, "chats restored from " + list.size() + " chat files");
        return out;
    }

    /** The document's own file decides its content and pages over the session (null: nothing to take). */
    private static void takeDocumentFields(JSONObject state, JSONObject slice) throws Exception {
        if (slice == null) return;
        for (String k : DOCUMENT_FIELDS) {
            Object v = slice.opt(k);
            if (v != null) state.put(k, v);
            else if (k.equals(SyncMerge.CONFLICTS_KEY)) state.remove(k);
        }
    }

    /**
     * Ends the restore window and re-arms autosave. Idempotent — reached by the last
     * bridge callback, the watchdog, or the failure path, whichever comes first.
     */
    private void finishRestore() {
        act.saveHandler.removeCallbacks(restoreWatchdog);
        if (!act.restoring) return;
        act.restoring = false;
        if (act.canvas != null) {
            int removed = act.canvas.removeAgentPlacedContent();
            if (removed > 0) {
                Log.i(MainActivity.TAG, "stripped " + removed + " agent-placed canvas note(s)");
            }
            act.canvasAgent.pushCanvasStateToBridge();
        }
        scheduleSave();
        // Once the first frames are out: chats synced in just before the last run ended.
        act.saveHandler.postDelayed(() -> {
            if (!act.isDead()) act.conversations.adoptOrphanChatFiles();
        }, 3000L);
    }
}
