package me.hapke.inkside;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * Inkside as the device's assistant (Settings → Apps → Default apps → Digital assistant app):
 * the assist gesture (holding the home button or power key, swiping up from a corner) opens
 * this small chat over whatever is on screen, without the app behind it. It reopens the same
 * chat ({@link AssistChat}) until its "New chat" button starts another; a chat across all projects, run by the computer at the top of the
 * workspace. It starts listening at once when the microphone is allowed; typing works as
 * well. The home-screen "Quick chat" shortcut opens it too, keyboard first. The app takes
 * the chats over afterwards, as chats of the workspace.
 */
public final class AssistActivity extends Activity implements ChatJsBridge.Host, AssistChat.Listener {
    private static final int REQ_MIC = 7101;
    /** Extra: open without starting to listen (the shortcut, or a keyboard-first start). */
    static final String EXTRA_NO_VOICE = MainActivity.EXTRA_NO_VOICE;

    private FrameLayout root;
    private MiniChatWindow chat;
    private AssistChat model;
    private ThemeConfig.AppTheme theme;
    private final Handler main = new Handler(Looper.getMainLooper());

    private android.media.MediaRecorder recorder;
    private java.io.File voiceFile;
    private boolean transcribing;
    private boolean sendAfterTranscript;
    private boolean pendingRender;
    /** On screen since onResume, until onStop (a pause alone, as on the assist gesture, keeps it). */
    private boolean shown;
    private long shownAt;
    private String renderRaw = "";

    private final Runnable voiceLevel = new Runnable() {
        @Override
        public void run() {
            android.media.MediaRecorder r = recorder;
            if (r == null || chat == null) return;
            try {
                chat.setVoiceLevel((float) Math.min(1.0, Math.sqrt(r.getMaxAmplitude() / 12000.0)));
            } catch (RuntimeException ignored) {
            }
            main.postDelayed(this, 70);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        model = AssistChat.current(this);
        theme = ThemeConfig.loadSaved(this);
        SketchStyle.setTheme(theme);

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        root = new FrameLayout(this);
        root.setClipChildren(false);
        // A tap beside the chat closes it, like any assistant sheet.
        root.setOnClickListener(v -> finish());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            layoutChat();
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        ThemeGuard.watch(root);

        chat = new MiniChatWindow(this, miniHost);
        chat.setColors(theme.surfaceContainerHigh, theme.surfaceContainerHighest, theme.onSurface,
                theme.onSurfaceVariant, theme.primary, theme.primaryContainer, theme.onPrimaryContainer,
                theme.outlineVariant);
        chat.clearTitle();
        chat.showNewChat(true);
        chat.setTranslationZ(dp(8));
        root.addView(chat, new FrameLayout.LayoutParams(dp(400), dp(480), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) layoutChat();
        });
        chat.input().setOnEditorActionListener((v, actionId, e) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                miniHost.onMiniSend(chat.text());
                return true;
            }
            return false;
        });
        model.setListener(this);
        chat.setBusy(model.busy());
        startFromIntent(getIntent(), savedInstanceState == null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // The gesture again while the popup is on screen (holding the power key once more):
        // send what was said or typed. It used to do this by way of onPause, which stopped the
        // recording and sent it; that moved to onStop (561b460) and a second press, which only
        // pauses the popup, then did nothing.
        if (shown && sendFromGesture()) return;
        // Brought back after it was closed: listen again.
        startFromIntent(intent, true);
    }

    /** The assist gesture as "send": true when something was (or will be) sent. */
    private boolean sendFromGesture() {
        // A second delivery of the gesture that opened the popup is not a "send".
        if (android.os.SystemClock.uptimeMillis() - shownAt < 600) return true;
        if (recorder != null) {
            sendAfterTranscript = true;
            stopVoice(true);
            return true;
        }
        if (transcribing) {
            sendAfterTranscript = true;
            return true;
        }
        if (chat != null && !chat.text().trim().isEmpty()) {
            send(chat.text());
            return true;
        }
        return false;
    }

    private void startFromIntent(Intent intent, boolean fresh) {
        if (!fresh) return;
        if (!model.aiEnabled() || !model.hasComputer()) {
            focusInput();
            return;
        }
        boolean voice = intent == null || !intent.getBooleanExtra(EXTRA_NO_VOICE, false);
        if (voice && recorder == null && !transcribing) toggleVoice();
        else if (!voice) focusInput();
    }

    /** Shows {@code next} (a new chat): the one before keeps answering on its own, and goes to the app. */
    private void useChat(AssistChat next) {
        if (next != model) {
            model.setListener(null);
            model = next;
            model.setListener(this);
        }
        if (chat != null) {
            chat.clearInput();
            chat.setBusy(model.busy());
            if (chat.isWebReady()) miniHost.onMiniWebReady();
        }
    }

    /** Sized for the screen: a sheet at the bottom on a phone, a card on a tablet. */
    private void layoutChat() {
        if (chat == null || root.getWidth() == 0) return;
        int w = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
        int h = root.getHeight() - root.getPaddingTop() - root.getPaddingBottom();
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) chat.getLayoutParams();
        int cw = Math.min(w - dp(16), dp(480));
        int ch = Math.min(h - dp(16), Math.max(dp(300), Math.round(h * 0.62f)));
        ch = Math.min(ch, dp(640));
        if (lp.width != cw || lp.height != ch) {
            lp.width = cw;
            lp.height = ch;
            lp.bottomMargin = dp(8);
            chat.setLayoutParams(lp);
        }
    }

    private void focusInput() {
        if (chat == null) return;
        chat.input().requestFocus();
        chat.input().post(() -> {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(chat.input(), InputMethodManager.SHOW_IMPLICIT);
        });
    }

    int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---- the chat ----------------------------------------------------------------------

    @Override
    public void onChatChanged(String raw) {
        renderRaw = raw;
        // Deltas come fast: draw at most a few times a second.
        if (pendingRender) return;
        pendingRender = true;
        main.postDelayed(() -> {
            pendingRender = false;
            render();
        }, 120);
    }

    private void render() {
        if (chat == null || !chat.isWebReady()) return;
        chat.evalJs("setAll(" + JSONObject.quote(renderRaw) + ")");
    }

    @Override
    public void onBusyChanged(boolean busy) {
        // Stop stands where Send was while it answers; a send then is refused with a note.
        if (chat != null) chat.setBusy(busy);
    }

    private void send(String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (DumpMode.isOn(this)) {
            dump(text);
            return;
        }
        if (appendInstead(text.trim())) return;
        if (model.busy()) {
            Toast.makeText(this, "Still answering — send when it is done", Toast.LENGTH_SHORT).show();
            return;
        }
        if (model.send(text)) chat.clearInput();
    }

    /**
     * "Add this to ideas.md" ({@link AppendCommand}): the words go to the end of that file in
     * the workspace (found anywhere in it, else made at its top, as this chat spans all
     * projects) and not to the chat. True when {@code text} was such a command.
     */
    private boolean appendInstead(String text) {
        if (extensionCommandInstead(text)) return true;
        if (countInstead(text)) return true;
        AppendCommand.Parsed p = AppendCommand.parse(text);
        if (p == null) return false;
        String fileName = AppendCommand.fileName(p.name);
        if (p.content.isEmpty()) {
            Toast.makeText(this, "Nothing to add to " + fileName + " — say what goes in it", Toast.LENGTH_SHORT).show();
            return true;
        }
        android.content.Context app = getApplicationContext();
        java.io.File root = Profiles.localWorkspaceRoot(app);
        java.io.File lock = new java.io.File(app.getNoBackupFilesDir(), "append-command.lock");
        chat.clearInput();
        AppendCommand.saveLater(root, "." /* the top: all projects */, p, lock, (file, error) -> {
            if (file != null) LocalWorkspace.changedOutside(root);
            main.post(() -> {
                if (error != null) {
                    android.util.Log.w("InksideAppend", "could not append to " + fileName, error);
                    if (chat != null && chat.text().isEmpty()) chat.input().setText(text);
                    Toast.makeText(app, "Could not add to " + fileName + ": " + error.getMessage(),
                            Toast.LENGTH_LONG).show();
                } else if (file != null) {
                    Toast.makeText(app, "Added to " + AppendCommand.relPath(root, file), Toast.LENGTH_SHORT).show();
                }
            });
        });
        return true;
    }

    /** An extension's chat command ({@link ExtensionCommands}: "noise", "stop"): its action, not the chat. */
    private boolean extensionCommandInstead(String text) {
        ExtensionCommands.Hit hit = ExtensionCommands.find(this, text);
        if (hit == null) return false;
        chat.clearInput();
        String name = hit.ext.name;
        ExtensionCalls.runHere(this, hit.ext.id, hit.command.action, hit.args, (ok, message, data) ->
                main.post(() -> {
                    String said = message != null && !message.isEmpty() ? message : (ok ? "done" : "failed");
                    showInHeader(ok ? said : name + ": " + said);
                }));
        return true;
    }

    /** "count a++" and the like ({@link CountCommand}): the counter, not the chat. */
    private boolean countInstead(String text) {
        CountCommand.Parsed p = CountCommand.parse(text);
        if (p == null) return false;
        android.content.Context app = getApplicationContext();
        java.io.File root = Profiles.localWorkspaceRoot(app);
        java.io.File lock = new java.io.File(app.getNoBackupFilesDir(), "count-command.lock");
        chat.clearInput();
        CountCommand.runLater(root, p, lock, (result, error) -> {
            if (error == null && p.op != CountCommand.Op.SHOW && p.op != CountCommand.Op.SHOW_ALL) {
                LocalWorkspace.changedOutside(root);
            }
            main.post(() -> {
                if (error != null) {
                    android.util.Log.w("InksideCount", "counter " + p.letter, error);
                    if (chat != null && chat.text().isEmpty()) chat.input().setText(text);
                    showInHeader("Could not count: " + error.getMessage());
                } else {
                    showInHeader(CountCommand.message(p, result));
                }
            });
        });
        return true;
    }

    private static final java.util.concurrent.ExecutorService DUMPER =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * Dump mode ({@link DumpMode}): {@code text} goes to the end of Shared/Dump.md with the
     * time under today's heading, and nowhere else: not the chat, no answer, no command. With
     * a computer linked it goes into the computer's Dump.md at once as well
     * ({@link DumpMode#dump}): sync only runs while the app is open, and the Quick chat is
     * mostly used without it.
     */
    private void dump(String text) {
        android.content.Context app = getApplicationContext();
        java.io.File root = Profiles.localWorkspaceRoot(app);
        java.io.File file = new java.io.File(root, DumpMode.REL_PATH);
        java.io.File lock = new java.io.File(app.getNoBackupFilesDir(), "quick-notes.lock");
        java.util.Date when = new java.util.Date();
        DumpMode.Computer computer = dumpComputer(app, model);
        chat.clearInput();
        DUMPER.execute(() -> {
            Exception error = null;
            DumpMode.Landed landed = DumpMode.Landed.NOTHING;
            try {
                landed = DumpMode.dump(file, text, when, lock, computer);
                if (landed != DumpMode.Landed.NOTHING) LocalWorkspace.changedOutside(root);
            } catch (Exception e) {
                error = e;
            }
            Exception failed = error;
            boolean onlyHere = computer != null && landed == DumpMode.Landed.HERE;
            main.post(() -> {
                if (failed != null) {
                    android.util.Log.w("InksideDump", "could not add to Dump.md", failed);
                    if (chat != null && chat.text().isEmpty()) chat.input().setText(text);
                    showInHeader("Could not add to Dump.md: " + failed.getMessage());
                } else if (onlyHere) {
                    android.util.Log.i("InksideDump", "added here only; sync takes it to the computer");
                    showInHeader("Added to Dump.md here — the computer gets it with the next sync");
                } else {
                    showInHeader("Added to Dump.md");
                }
            });
        });
    }

    /**
     * The linked computer as Dump mode writes to it, or null with none linked or live sync off
     * (then only "Sync now" moves files, and so it is for Dump.md too).
     */
    private static DumpMode.Computer dumpComputer(android.content.Context app, AssistChat model) {
        if (model == null || !model.hasComputer() || !PairedHosts.enabled(app) || !PairedHosts.liveSync(app)) return null;
        BridgeClient b = model.bridge();
        if (b == null) return null;
        return new DumpMode.Computer() {
            @Override
            public DumpMode.Copy read(String rel) throws Exception {
                return b.readStampedSync(rel);
            }

            @Override
            public boolean write(String rel, byte[] data, long mtime, DumpMode.Copy expect) throws Exception {
                try {
                    b.syncPushSync(rel, data, mtime, false,
                            expect.data == null ? BridgeClient.EXPECT_ABSENT : new long[]{expect.size, expect.mtime});
                    return true;
                } catch (BridgeClient.ChangedOnComputer e) {
                    return false;
                }
            }
        };
    }

    private int headerNote;

    /** {@code note} in the popup's header (empty otherwise) for a few seconds. */
    private void showInHeader(String note) {
        if (chat == null) return;
        int mine = ++headerNote;
        chat.setTitle(note);
        main.postDelayed(() -> {
            if (chat != null && mine == headerNote) chat.clearTitle();
        }, 5000);
    }

    private final MiniChatWindow.Host miniHost = new MiniChatWindow.Host() {
        @Override
        public void onMiniSend(String text) {
            if (recorder != null) {
                // Send while still talking: finish the clip, send once it is text.
                sendAfterTranscript = true;
                stopVoice(true);
                return;
            }
            if (transcribing) {
                sendAfterTranscript = true;
                return;
            }
            send(text);
        }

        @Override
        public void onMiniMic() {
            toggleVoice();
        }

        @Override
        public void onMiniExpand() {
            // Into the full app with its chat panel open, on this chat (taken over there).
            // An empty one is not taken over: the panel opens on the app's chat, with the draft.
            Intent i = new Intent(AssistActivity.this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.setAction(MainActivity.ACTION_OPEN_QUICK_CHAT);
            if (!model.isEmpty()) {
                model.saveNow();
                i.putExtra(MainActivity.EXTRA_CHAT_ID, model.chatId());
            }
            String draft = chat.text();
            if (!draft.isEmpty()) i.putExtra(MainActivity.EXTRA_DRAFT, draft);
            startActivity(i);
            finish();
        }

        @Override
        public void onMiniNewChat() {
            if (recorder != null) {
                sendAfterTranscript = false;
                stopVoice(false);
            }
            useChat(AssistChat.startNew(AssistActivity.this));
            focusInput();
        }

        @Override
        public void onMiniStop() {
            model.stop();
        }

        @Override
        public void onMiniClose() {
            finish();
        }

        @Override
        public void onMiniDiscard() {
            sendAfterTranscript = false;
            stopVoice(false);
        }

        @Override
        public void onMiniWebReady() {
            chat.evalJs(ChatView.chatThemeJs(theme));
            // An empty chat stays empty: no hint text in the popup.
            chat.evalJs("(function(){var h=document.getElementById('emptyHint');if(h)h.remove();})()");
            renderRaw = model.raw();
            render();
            VoiceMode.get(AssistActivity.this).addListener(voiceChanged);
            voiceChanged.run();
        }

        @Override
        public Object miniJsBridge() {
            return new ChatJsBridge(AssistActivity.this, "assist");
        }

        @Override
        public BridgeClient miniBridge() {
            return model != null && model.hasComputer() ? model.bridge() : null;
        }

        @Override
        public boolean miniDump() {
            return true;
        }

        @Override
        public boolean miniQuickVoice() {
            return true;
        }
    };

    // ---- voice -------------------------------------------------------------------------

    private void toggleVoice() {
        if (recorder != null) {
            stopVoice(true);
            return;
        }
        if (transcribing) return;
        if (!model.hasComputer()) {
            model.warn("Dictation runs on your computer: link one in Inkside → Settings → Computers first.");
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startVoice();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_MIC) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startVoice();
        else focusInput();
    }

    private void startVoice() {
        try {
            voiceFile = new java.io.File(getCacheDir(), "assist-dictation.m4a");
            VoiceMode.get(this).stop(); // voice mode must not read into the microphone
            android.media.MediaRecorder r = new android.media.MediaRecorder(this);
            r.setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION);
            r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(16000);
            r.setAudioChannels(1);
            r.setAudioEncodingBitRate(64000);
            r.setOutputFile(voiceFile.getAbsolutePath());
            r.prepare();
            r.start();
            recorder = r;
            chat.setListening(true);
            chat.performHapticFeedback(android.view.HapticFeedbackConstants.GESTURE_START);
            main.post(voiceLevel);
        } catch (Exception e) {
            recorder = null;
            model.warn("could not start recording: " + e.getMessage());
        }
    }

    private void stopVoice(boolean transcribe) {
        android.media.MediaRecorder r = recorder;
        recorder = null;
        main.removeCallbacks(voiceLevel);
        if (r == null) return;
        if (chat != null) chat.setListening(false);
        boolean ok = true;
        try {
            r.stop();
        } catch (RuntimeException e) {
            ok = false; // stopped right after it started: nothing recorded
        } finally {
            r.release();
        }
        if (!ok || !transcribe) {
            sendAfterTranscript = false;
            return;
        }
        final byte[] audio = Documents.readCacheFile(voiceFile);
        BridgeClient b = model.bridge();
        if (audio == null || b == null) return;
        transcribing = true;
        if (chat != null) chat.setTranscribing(true);
        b.transcribe(audio, "audio/mp4", new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String text) {
                transcribing = false;
                if (isDestroyed()) {
                    // Closed while transcribing with a send waiting: send it anyway.
                    if (sendAfterTranscript && text != null && !text.trim().isEmpty()) model.send(text);
                    return;
                }
                chat.setTranscribing(false);
                String t = text != null ? text.trim() : "";
                String draft = chat.text();
                String full = draft.isEmpty() ? t : (t.isEmpty() ? draft : draft + " " + t);
                if (sendAfterTranscript) {
                    sendAfterTranscript = false;
                    send(full);
                    return;
                }
                chat.input().setText(full);
                chat.input().setSelection(full.length());
            }

            @Override
            public void onError(String message) {
                transcribing = false;
                sendAfterTranscript = false;
                if (isDestroyed()) return;
                chat.setTranscribing(false);
                model.warn("dictation: " + message);
                focusInput();
            }
        });
    }

    // ---- lifecycle ---------------------------------------------------------------------

    @Override
    protected void onResume() {
        super.onResume();
        if (!shown) shownAt = android.os.SystemClock.uptimeMillis();
        shown = true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        shown = false;
        // Never keep the microphone open behind another app; what was said so far still goes.
        // onStop, not onPause: the system pauses and resumes the popup while it opens (seen on
        // the marble, 170 ms), which stopped the recording before a word was said.
        if (recorder != null) {
            sendAfterTranscript = true;
            stopVoice(true);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (model != null) model.setListener(null);
        VoiceMode.get(this).removeListener(voiceChanged);
        if (chat != null) {
            chat.destroy();
            chat = null;
        }
        super.onDestroy();
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, android.R.anim.fade_out);
    }

    // ---- ChatJsBridge.Host: the chat page's calls back --------------------------------

    @Override
    public String artifactUrl(String relPath) {
        BridgeClient b = model.bridge();
        if (b == null || relPath == null) return "";
        if (relPath.startsWith("http")) return relPath;
        String name = relPath.startsWith(".artifacts/") ? relPath.substring(".artifacts/".length()) : relPath;
        return b.withToken(b.getBaseUrl() + "/artifacts/" + name);
    }

    @Override
    public void startTextDrag(String text) {}

    @Override
    public void reportChatTouchScrollX(boolean canScrollX) {}

    @Override
    public void openArtifact(String relPath) {}

    /** Saved = its visualizations/{stem}.viz is in this device's copy of the workspace. */
    @Override
    public boolean artifactSaved(String relPath) {
        String viz = ChatJsBridge.vizPathFor(relPath);
        if (viz == null) return false;
        return new java.io.File(Profiles.localWorkspaceRoot(this), viz).isFile();
    }

    /** Save: the .viz entry is written on the computer; sync brings it to the devices. */
    @Override
    public void saveArtifact(String relPath) {
        runOnUiThread(() -> {
            String viz = ChatJsBridge.vizPathFor(relPath);
            BridgeClient b = model.bridge();
            if (viz == null || b == null) {
                unsaveInChat(relPath);
                return;
            }
            b.writeFile(viz, "", new BridgeClient.Callback<BridgeClient.FileContent>() {
                @Override
                public void onSuccess(BridgeClient.FileContent file) {}

                @Override
                public void onError(String message) {
                    unsaveInChat(relPath);
                }
            });
        });
    }

    private void unsaveInChat(String relPath) {
        if (isFinishing() || chat == null) return;
        android.webkit.WebView web = chat.webView();
        if (web != null) web.evaluateJavascript("inkArtifactSaved(" + JSONObject.quote(relPath) + ",false)", null);
    }

    /** A dropdown in a visualization in the Quick chat: the app's menu, as in the main chat. */
    @Override
    public boolean showVizMenu(String webId, String json, float x, float y) {
        runOnUiThread(() -> {
            if (isFinishing() || chat == null) return;
            VizControls.showChatMenu(this, chat.webView(), json, x, y);
        });
        return true;
    }

    /** A button under a reply in the Quick chat (asking again is the main chat's). */
    @Override
    public void replyAction(String webId, String action, int after) {
        runOnUiThread(() -> {
            if (isFinishing() || chat == null) return;
            if ("stop".equals(action)) {
                VoiceMode.get(this).stop();
                return;
            }
            String text = ChatEdit.findReply(model.raw(), after);
            if (text == null || text.trim().isEmpty() || text.trim().startsWith("\u2026")) return;
            if ("copy".equals(action)) copyText(text.trim());
            else if ("read".equals(action) && model.bridge() != null) {
                VoiceMode.get(this).speakMessage(true, model.bridge(), text.trim());
            }
        });
    }

    @Override
    public void copyText(String text) {
        runOnUiThread(() -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Message", text));
        });
    }

    /** The page marks the reply being read aloud (its button is Stop then). */
    private final Runnable voiceChanged = () -> {
        if (chat != null) chat.evalJs("inkSpeaking(" + VoiceMode.get(this).isReadingIn(true) + ")");
    };

    /** A message tapped in the Quick chat: Read aloud (whatever its voice switch says), Copy. */
    @Override
    public void showReadMenu(String webId, String who, int after, float x, float y) {
        runOnUiThread(() -> {
            if (isFinishing() || chat == null) return;
            android.webkit.WebView web = chat.webView();
            if (web == null || web.getWindowToken() == null) return;
            String raw = model.raw();
            String text;
            if ("agent".equals(who)) {
                text = ChatEdit.findReply(raw, after);
                if (text != null && text.trim().startsWith("\u2026")) text = "";
            } else {
                ChatEdit.Found found = ChatEdit.find(raw, after);
                text = found != null ? ChatResend.parseMessage(found.body).text : null;
            }
            if (text == null) return;
            final String said = text.trim();
            M3Menu menu = new M3Menu(this);
            VoiceMode.get(this).addReadItems(menu, true, model.bridge(), said);
            if (!said.isEmpty()) {
                menu.add(R.drawable.ic_copy, "Copy", () -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Message", said));
                });
            }
            if (menu.isEmpty()) return;
            int[] wl = new int[2];
            web.getLocationOnScreen(wl);
            menu.showAt(web, wl[0] + Math.min(Math.max(0f, x), web.getWidth()),
                    wl[1] + Math.min(Math.max(0f, y), web.getHeight()));
        });
    }
}
