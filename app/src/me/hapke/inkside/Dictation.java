package me.hapke.inkside;

import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.EditText;

/**
 * Voice input: recording, transcription and inserting dictated text.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class Dictation {
    private final MainActivity act;

    /** Text box the running dictation belongs to (null = the chat). */
    private String dictationTextFieldId;

    /** The text box the words go to. */
    private void setDictationField(String id) {
        dictationTextFieldId = id;
    }

    /**
     * Text box a dictation was asked for while the microphone permission prompt is up
     * (null = the chat): once access is granted, recording starts for that box.
     */
    private String permissionFieldId;

    /** Chat that was open when the recording began: the words belong in its message box. */
    private String dictationChatId;

    /** The running or transcribing dictation is for a text box, not the chat. */
    private boolean forTextBox() {
        return dictationTextFieldId != null;
    }

    /**
     * Words go here instead of the chat or a text box (Professor mode: a double tap on the professor),
     * while that dictation records or is transcribed; null otherwise.
     */
    private BridgeClient.Callback<String> external;
    /** Asked for while the microphone permission prompt was up. */
    private BridgeClient.Callback<String> permissionExternal;

    private boolean forExternal() {
        return external != null;
    }

    /**
     * Starts a dictation whose words go to {@code cb} (main thread, later; "" when nothing was
     * heard), touching neither the chat nor a text box. False when it could not start now (busy,
     * no computer, or the microphone permission is being asked for: then it starts once granted).
     */
    boolean startFor(BridgeClient.Callback<String> cb) {
        if (cb == null || act.voiceRecorder != null || act.voiceTranscribing) return false;
        if (!act.aiEnabled || !act.computers.requireHost("Dictation")) return false;
        if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permissionFieldId = null;
            permissionExternal = cb;
            act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},
                    MainActivity.REQ_RECORD_AUDIO);
            return false;
        }
        setDictationField(null);
        external = cb;
        startVoiceRecording();
        if (act.voiceRecorder == null) {
            external = null;
            return false;
        }
        return true;
    }

    /** The dictation running now is one of {@link #startFor} (recording, not yet transcribing). */
    boolean recordingForExternal() {
        return act.voiceRecorder != null && forExternal();
    }

    /**
     * A dictation for the chat is recording or transcribing. Chat sends wait for it;
     * a text box's dictation is none of the chat's business.
     */
    boolean chatDictating() {
        return (act.voiceRecorder != null || act.voiceTranscribing) && !forTextBox();
    }

    private long voiceStartedAt = 0;
    /** Input hint from before dictation took the field over. */
    private String voiceSavedHint = null;

    private final Runnable voiceLevelPoll = new Runnable() {
        @Override
        public void run() {
            Recording r = act.voiceRecorder;
            if (r == null) return;
            float level = r.level();
            if (forExternal()) {
                act.professor.onMicLevel(level);
            } else if (!forTextBox()) {
                if (act.chatVoiceWave != null) act.chatVoiceWave.setLevel(level);
                if (act.miniChat != null) act.miniChat.setVoiceLevel(level);
            }
            act.saveHandler.postDelayed(this, 70);
        }
    };

    Dictation(MainActivity act) {
        this.act = act;
    }

    /** Chat mic (composer and instant chat): dictate into the chat's message box. */
    void toggleVoiceInput() {
        toggle(null);
    }

    /**
     * Starts a dictation whose words go to text box {@code fieldId} (null = the chat), or
     * finishes the running one — that one keeps the target it was started for.
     */
    private void toggle(String fieldId) {
        if (act.voiceRecorder != null) {
            stopVoiceRecording(true);
            return;
        }
        if (!act.aiEnabled || !act.computers.requireHost("Dictation")) return;
        if (act.voiceTranscribing) return;
        if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permissionFieldId = fieldId;
            act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},
                    MainActivity.REQ_RECORD_AUDIO);
            return;
        }
        setDictationField(fieldId);
        startVoiceRecording();
        if (act.voiceRecorder == null) setDictationField(null);  // could not record
    }

    /** Answer to the microphone prompt: start the dictation it was asked for, for the same target. */
    void onMicPermissionResult(boolean granted) {
        String fieldId = permissionFieldId;
        permissionFieldId = null;
        BridgeClient.Callback<String> ext = permissionExternal;
        permissionExternal = null;
        if (ext != null) {
            if (!granted) {
                act.snackbar("Transcribing needs microphone access", false);
                ext.onError("no microphone access");
            } else if (!startFor(ext)) {
                ext.onError("could not start recording");
            }
            return;
        }
        if (!granted) {
            if (fieldId != null) act.snackbar("Dictation needs microphone access", false);
            else act.conversations.appendChat("warn", "dictation needs microphone access");
            return;
        }
        if (act.voiceRecorder != null || act.voiceTranscribing) return;
        if (fieldId != null && (act.canvas == null || act.canvas.findTextField(fieldId) == null)) {
            // The box went away while the prompt was up: never record into the chat instead.
            act.snackbar("That text box is gone — nothing recorded", false);
            return;
        }
        setDictationField(fieldId);
        startVoiceRecording();
        if (act.voiceRecorder == null) setDictationField(null);
    }

    private void startVoiceRecording() {
        // Voice mode must not read into the microphone. (Professor mode pauses its own voice.)
        if (!forExternal()) VoiceMode.get(act).stop();
        String lent = LentMic.chosen(act);
        if (!lent.isEmpty() && act.bridge != null) {
            startLentRecording(lent);
            return;
        }
        startLocalRecording();
    }

    private void startLocalRecording() {
        try {
            act.voiceRecorder = new LocalRecording(new java.io.File(act.getCacheDir(), "dictation.m4a"));
        } catch (Exception e) {
            act.voiceRecorder = null;
            if (forTextBox() || forExternal()) act.snackbar("Could not start recording: " + e.getMessage(), false);
            else act.conversations.appendChat("warn", "could not start recording: " + e.getMessage());
            return;
        }
        beganRecording();
    }

    /** The app's link to the computer, carrying this device's id (the /mic routes need it). */
    private BridgeClient micBridge() {
        BridgeClient b = act.bridge;
        if (b != null && b.deviceId == null) b.deviceId = new ExtensionStore(act.getApplicationContext()).deviceId();
        return b;
    }

    /** The other device records ({@link LentMic}); the bars and buttons here look as always. */
    private void startLentRecording(String device) {
        LentRecording r = new LentRecording(device, LentMic.chosenName(act));
        act.voiceRecorder = r;
        beganRecording();
        r.begin();
    }

    private void beganRecording() {
        voiceStartedAt = System.currentTimeMillis();
        dictationChatId = act.activeChatId;
        // Only the chat's dictations are kept when stopped early: the retry button sits by its mic.
        if (act.voiceRecorder != null) act.voiceRecorder.forChat = !forTextBox() && !forExternal();
        showVoiceListening(true);
        refreshRetry();
        haptic(android.view.HapticFeedbackConstants.GESTURE_START);
    }

    /**
     * The lent microphone could not start (not lent, no answer, busy): this device's own
     * records instead, so the dictation still happens.
     */
    private void lentStartFailed(LentRecording r, String message) {
        if (act.isDead() || act.voiceRecorder != r) return;
        act.voiceRecorder = null;
        act.snackbar(r.name + "'s microphone: " + LentMic.plain(message) + ". Recording here instead.", true);
        startLocalRecording();
        if (act.voiceRecorder == null) {
            showVoiceListening(false);
            setDictationField(null);
        }
    }

    /** "mic" event from the computer: the lent microphone's loudness, or that it failed. */
    void onLentMicEvent(org.json.JSONObject o) {
        if (!(act.voiceRecorder instanceof LentRecording)) return;
        LentRecording r = (LentRecording) act.voiceRecorder;
        if (r.session == null || !r.session.equals(o.optString("session", ""))) return;
        String error = o.optString("error", "");
        if (error.isEmpty()) {
            r.heard((float) o.optDouble("level", 0));
            return;
        }
        // The phone stopped lending, or its recording failed: nothing will come of this one.
        boolean box = forTextBox() || forExternal();
        stopVoiceRecording(false);
        String line = r.name + "'s microphone: " + LentMic.plain(error);
        if (box) act.snackbar(line, true);
        else act.conversations.appendChat("warn", line);
    }

    /** @param transcribe false drops the clip (discard button, or the app going to background). */
    void stopVoiceRecording(boolean transcribe) {
        final BridgeClient.Callback<String> ext = external;
        if (!transcribe) {
            // A dropped clip never sends anything that was waiting on it.
            act.sendAfterDictation = false;
            act.miniSendAfterDictation = false;
            setDictationField(null);
        }
        Recording r = act.voiceRecorder;
        act.voiceRecorder = null;
        if (r == null) {
            external = null;
            return;
        }
        showVoiceListening(false);
        external = null;
        haptic(transcribe ? android.view.HapticFeedbackConstants.GESTURE_END
                : android.view.HapticFeedbackConstants.REJECT);
        if (!transcribe || act.bridge == null) {
            // Stopped before its words came (discard, app left, screen off, no computer): a chat
            // dictation is kept, and the button next to the mic transcribes it after all.
            if (r.forChat) r.keep();
            else r.drop();
            refreshRetry();
            if (ext != null) ext.onSuccess("");
            return;
        }
        if (ext != null) {
            // Professor mode's words: to it alone, the chat and text boxes stay as they are.
            boolean started = r.finish(new BridgeClient.Callback<String>() {
                @Override
                public void onSuccess(String text) {
                    if (act.isDead()) return;
                    act.voiceTranscribing = false;
                    haptic(android.view.HapticFeedbackConstants.CONFIRM);
                    ext.onSuccess(text == null ? "" : text);
                }

                @Override
                public void onError(String message) {
                    if (act.isDead()) return;
                    act.voiceTranscribing = false;
                    haptic(android.view.HapticFeedbackConstants.REJECT);
                    ext.onError(message);
                }
            });
            if (started) act.voiceTranscribing = true;
            else ext.onSuccess("");
            return;
        }
        final boolean toBox = forTextBox();
        // showVoiceListening(false) above already put the original hint back.
        final String hint = act.chatInput != null && act.chatInput.getHint() != null
                ? act.chatInput.getHint().toString() : "";
        // The words come back on the main thread, always after this method returns.
        if (!r.finish(new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String text) {
                if (act.isDead()) return;
                if (r.forChat) clearKept();
                if (toBox) {
                    // Words spoken for a text box go to that box and nowhere else.
                    finishTranscribing(null);
                    haptic(android.view.HapticFeedbackConstants.CONFIRM);
                    insertDictation(text);
                    return;
                }
                boolean movedChat = dictationChatId != null && !dictationChatId.equals(act.activeChatId);
                finishTranscribing(movedChat ? act.chatIdleHint() : hint);
                haptic(android.view.HapticFeedbackConstants.CONFIRM);
                if (act.miniSendAfterDictation && act.miniChat == null && act.miniClosedDraft != null) {
                    // The instant chat closed while this was transcribing: send anyway.
                    String draft = act.miniClosedDraft.trim();
                    String spoken = text == null ? "" : text.trim();
                    act.miniClosedDraft = null;
                    act.miniSendAfterDictation = false;
                    act.conversations.sendTextViaChat(draft.isEmpty() ? spoken
                            : spoken.isEmpty() ? draft : draft + " " + spoken);
                    return;
                }
                if (movedChat && act.miniChat == null) {
                    // Another chat was opened meanwhile: the words go to the chat they
                    // were spoken in, as its draft, and are not sent from here.
                    act.sendAfterDictation = false;
                    appendToChatDraft(dictationChatId, text);
                    return;
                }
                insertDictation(text);
                if (act.miniSendAfterDictation && act.miniChat != null) {
                    act.miniSendAfterDictation = false;
                    act.sendAfterDictation = false;
                    act.instantChat.sendFromMiniChat(act.miniChat.text());
                } else if (act.sendAfterDictation) {
                    act.sendAfterDictation = false;
                    act.conversations.sendChat();
                }
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                haptic(android.view.HapticFeedbackConstants.REJECT);
                if (toBox) {
                    finishTranscribing(null);
                    setDictationField(null);
                    act.snackbar("Dictation failed: " + message, false);
                    return;
                }
                finishTranscribing(dictationChatId != null && !dictationChatId.equals(act.activeChatId)
                        ? act.chatIdleHint() : hint);
                act.miniSendAfterDictation = false;
                act.sendAfterDictation = false;
                act.miniClosedDraft = null;
                act.conversations.appendChat("warn", "dictation: " + message
                        + (hasKept() ? " (the recording is kept: ↻ next to the mic tries again)" : ""));
            }
        })) {
            refreshRetry();
            return;  // nothing was captured
        }
        act.voiceTranscribing = true;
        if (act.miniChat != null && !toBox) act.miniChat.setTranscribing(true);
        setTranscribingUi(true);
        if (act.chatInput != null && !toBox) act.chatInput.setHint("Transcribing…");
    }

    // ---- what records: this device's microphone, or one lent by another device ----

    /** A running recording; {@link MainActivity#voiceRecorder} while dictating. */
    abstract static class Recording {
        /** Loudness 0..1 for the voice bars. */
        abstract float level();

        /**
         * Stop and transcribe: the words go to {@code cb} on the main thread, later. False
         * when nothing was captured (then {@code cb} is never called).
         */
        abstract boolean finish(BridgeClient.Callback<String> cb);

        /** Stop and throw the clip away. */
        abstract void drop();

        /** A dictation for the chat (not a text box, not Professor mode): kept when stopped early. */
        boolean forChat;

        /** Stop and keep the clip for {@link #retryKept} (default: nothing to keep). */
        void keep() {
            drop();
        }
    }

    /** This device's own microphone; the computer transcribes the clip. */
    private final class LocalRecording extends Recording {
        private final android.media.MediaRecorder rec;
        private final java.io.File file;

        LocalRecording(java.io.File file) throws Exception {
            this.file = file;
            android.media.MediaRecorder r = new android.media.MediaRecorder(act);
            try {
                r.setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION);
                r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
                r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
                // The model works at 16 kHz mono; recording at that rate keeps uploads small.
                r.setAudioSamplingRate(16000);
                r.setAudioChannels(1);
                r.setAudioEncodingBitRate(64000);
                r.setOutputFile(file.getAbsolutePath());
                r.prepare();
                playRecordStartTone();
                r.start();
            } catch (Exception e) {
                r.release();
                throw e;
            }
            rec = r;
        }

        @Override
        float level() {
            try {
                // getMaxAmplitude: peak since the last call, 0..32767. Log-ish curve so
                // normal speech fills the bars without shouting.
                return (float) Math.min(1.0, Math.sqrt(rec.getMaxAmplitude() / 12000.0));
            } catch (RuntimeException e) {
                return 0f;
            }
        }

        private boolean stop() {
            try {
                rec.stop();
                return true;
            } catch (RuntimeException e) {
                return false; // stop right after start: no audio was captured
            } finally {
                rec.release();
            }
        }

        @Override
        boolean finish(BridgeClient.Callback<String> cb) {
            if (!stop()) return false;
            byte[] audio = Documents.readCacheFile(file);
            if (audio == null || act.bridge == null) return false;
            // Kept until the words are in, so a failed transcription can be tried again.
            if (forChat) keepFile(file);
            act.bridge.transcribe(audio, "audio/mp4", cb);
            return true;
        }

        @Override
        void drop() {
            stop();
        }

        @Override
        void keep() {
            if (stop()) keepFile(file);
        }
    }

    /**
     * Another device's microphone ({@link LentMic}): it records once the computer says it
     * does; until then a stop waits for that, and a failed start falls back to this device.
     */
    private final class LentRecording extends Recording {
        final String device;
        final String name;
        /** Set once the other device records. */
        String session;
        private boolean dropped;
        /** Stopped early but kept: once recording, the computer transcribes it for the retry button. */
        private boolean kept;
        private BridgeClient.Callback<String> waiting;
        private float lastLevel;
        private long lastLevelAt;

        LentRecording(String device, String name) {
            this.device = device;
            this.name = name;
        }

        void begin() {
            micBridge().micStart(device, LentMic.deviceName(act), new BridgeClient.Callback<org.json.JSONObject>() {
                @Override
                public void onSuccess(org.json.JSONObject o) {
                    session = o.optString("session", "");
                    // "Speak now" here too: the phone's own tone is muted while it is in a pocket.
                    if (!dropped && waiting == null) playRecordStartTone();
                    if (kept) {
                        act.bridge.micStop(session, true, keptWords());
                    } else if (dropped) {
                        act.bridge.micStop(session, false, null);
                    } else if (waiting != null) {
                        act.bridge.micStop(session, true, waiting);
                        waiting = null;
                    }
                }

                @Override
                public void onError(String message) {
                    if (dropped) return;
                    if (waiting != null) {
                        // Stopped before it ever recorded.
                        BridgeClient.Callback<String> cb = waiting;
                        waiting = null;
                        cb.onError(name + "'s microphone: " + LentMic.plain(message));
                        return;
                    }
                    lentStartFailed(LentRecording.this, message);
                }
            });
        }

        void heard(float level) {
            lastLevel = level;
            lastLevelAt = System.currentTimeMillis();
        }

        @Override
        float level() {
            // Levels come about five times a second; none for a while is silence (or a slow link).
            return System.currentTimeMillis() - lastLevelAt > 700 ? 0f : lastLevel;
        }

        @Override
        boolean finish(BridgeClient.Callback<String> cb) {
            if (session != null) act.bridge.micStop(session, true, cb);
            else waiting = cb;
            return true;
        }

        @Override
        void drop() {
            dropped = true;
            if (session != null) act.bridge.micStop(session, false, null);
        }

        /**
         * The clip lives on the other device's side: the computer transcribes it now and the
         * words wait here for the retry button (nothing goes into the chat by itself).
         */
        @Override
        void keep() {
            dropped = true;
            kept = true;
            if (session != null) act.bridge.micStop(session, true, keptWords());
        }
    }

    // ---- a dictation stopped early: kept, and transcribed on request ----

    /** Kept clips older than this are no longer offered. */
    private static final long KEPT_MAX_AGE_MS = 24L * 60 * 60 * 1000;

    /** Audio of the last chat dictation that was stopped before its words came (or failed). */
    private java.io.File keptAudio() {
        return new java.io.File(act.getCacheDir(), "dictation-kept.m4a");
    }

    /** Words of a stopped lent-microphone dictation (its audio never came to this device). */
    private java.io.File keptText() {
        return new java.io.File(act.getCacheDir(), "dictation-kept.txt");
    }

    /** A retry is transcribing right now. */
    private boolean retrying;

    /** The newest stopped clip replaces any older one. */
    private void keepFile(java.io.File recorded) {
        keptText().delete();
        java.io.File dest = keptAudio();
        dest.delete();
        if (!recorded.renameTo(dest)) dest.delete();
    }

    private BridgeClient.Callback<String> keptWords() {
        return new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String text) {
                if (act.isDead() || text == null || text.trim().isEmpty()) return;
                keptAudio().delete();
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(keptText())) {
                    out.write(text.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (java.io.IOException e) {
                    return;
                }
                refreshRetry();
            }

            @Override
            public void onError(String message) {
                // Nothing to keep: the other device's recording is gone.
            }
        };
    }

    boolean hasKept() {
        long now = System.currentTimeMillis();
        for (java.io.File f : new java.io.File[]{keptAudio(), keptText()}) {
            if (!f.isFile()) continue;
            if (now - f.lastModified() > KEPT_MAX_AGE_MS) {
                f.delete();
                continue;
            }
            return true;
        }
        return false;
    }

    private void clearKept() {
        keptAudio().delete();
        keptText().delete();
        refreshRetry();
    }

    /**
     * The retry button next to the chat's mic (and the instant chat's): shown while a stopped
     * dictation is kept and the microphone is idle.
     */
    void refreshRetry() {
        boolean on = act.aiEnabled && !retrying && act.voiceRecorder == null && !act.voiceTranscribing
                && hasKept();
        if (act.chatMicRetryButton != null) {
            act.applyIconSelected(act.chatMicRetryButton, false);
            act.chatMicRetryButton.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        if (act.miniChat != null) act.miniChat.setRetry(on);
    }

    /** Retry button: the kept dictation's words go into the message box, as a dictation's would. */
    void retryKept() {
        if (act.voiceRecorder != null || act.voiceTranscribing || retrying) return;
        java.io.File txt = keptText();
        if (txt.isFile()) {
            byte[] b = Documents.readCacheFile(txt);
            String words = b == null ? "" : new String(b, java.nio.charset.StandardCharsets.UTF_8);
            clearKept();
            setDictationField(null);
            haptic(android.view.HapticFeedbackConstants.CONFIRM);
            insertDictationIntoChat(words);
            return;
        }
        java.io.File audioFile = keptAudio();
        byte[] audio = audioFile.isFile() ? Documents.readCacheFile(audioFile) : null;
        if (audio == null) {
            clearKept();
            return;
        }
        if (!act.aiEnabled || !act.computers.requireHost("Dictation") || act.bridge == null) return;
        setDictationField(null);
        dictationChatId = act.activeChatId;
        final String hint = act.chatInput != null && act.chatInput.getHint() != null
                ? act.chatInput.getHint().toString() : "";
        retrying = true;
        act.voiceTranscribing = true;
        refreshRetry();
        if (act.miniChat != null) act.miniChat.setTranscribing(true);
        setTranscribingUi(true);
        if (act.chatInput != null) act.chatInput.setHint("Transcribing…");
        act.bridge.transcribe(audio, "audio/mp4", new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String text) {
                if (act.isDead()) return;
                retrying = false;
                finishTranscribing(hint);
                clearKept();
                haptic(android.view.HapticFeedbackConstants.CONFIRM);
                boolean empty = text == null || text.trim().isEmpty();
                if (empty) act.snackbar("Nothing heard in that recording", false);
                else insertDictationIntoChat(text);
                // Send was pressed while it transcribed: send now, as after any dictation.
                if (act.miniSendAfterDictation && act.miniChat != null) {
                    act.miniSendAfterDictation = false;
                    act.sendAfterDictation = false;
                    act.instantChat.sendFromMiniChat(act.miniChat.text());
                } else if (act.sendAfterDictation) {
                    act.sendAfterDictation = false;
                    act.conversations.sendChat();
                }
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                retrying = false;
                act.sendAfterDictation = false;
                act.miniSendAfterDictation = false;
                finishTranscribing(hint);
                haptic(android.view.HapticFeedbackConstants.REJECT);
                act.snackbar("Dictation failed again: " + message, false);
            }
        });
    }

    /** Long press on the retry button: throw the kept recording away. */
    void showKeptMenu(View anchor) {
        M3Menu m = new M3Menu(act);
        m.add(R.drawable.ic_replay, "Transcribe it", this::retryKept);
        m.addDestructive(R.drawable.ic_delete, "Throw the recording away", () -> {
            clearKept();
            act.snackbar("Recording thrown away", false);
        });
        m.showUnder(anchor);
    }

    // ---- choosing the microphone ----

    /**
     * The mic's menu (long press, or Microphone in the chat's ⋮ menu): this device's
     * microphone or one another device lends, and lending this one.
     */
    void showMicMenu(View anchor) {
        if (anchor == null) return;
        if (act.bridge == null || !act.computers.hasHost()) {
            buildMicMenu(anchor, null);
            return;
        }
        micBridge().micDevices(new BridgeClient.Callback<org.json.JSONArray>() {
            @Override
            public void onSuccess(org.json.JSONArray devices) {
                if (!act.isDead()) buildMicMenu(anchor, devices);
            }

            @Override
            public void onError(String message) {
                if (!act.isDead()) buildMicMenu(anchor, null);
            }
        });
    }

    /** What the Microphone row of the ⋮ menu says. */
    String micLabel() {
        return LentMic.chosen(act).isEmpty() ? "This device" : LentMic.chosenName(act);
    }

    private void buildMicMenu(View anchor, org.json.JSONArray devices) {
        if (anchor.getWindowToken() == null) return;
        String chosen = LentMic.chosen(act);
        M3Menu m = new M3Menu(act).keepKeyboard();
        m.add(chosen.isEmpty() ? R.drawable.ic_check : R.drawable.ic_mic, "This device's microphone", () -> {
            LentMic.choose(act, "", "");
            act.snackbar("Dictation uses this device's microphone", false);
        });
        boolean chosenListed = false;
        if (devices != null) {
            for (int i = 0; i < devices.length(); i++) {
                org.json.JSONObject d = devices.optJSONObject(i);
                if (d == null) continue;
                final String id = d.optString("device", "");
                final String name = d.optString("name", "phone");
                if (id.isEmpty()) continue;
                boolean on = id.equals(chosen);
                chosenListed |= on;
                m.add(on ? R.drawable.ic_check : R.drawable.ic_smartphone,
                        name + "'s microphone" + (d.optBoolean("busy") ? " (busy)" : ""), () -> {
                    LentMic.choose(act, id, name);
                    act.snackbar("Dictation records on " + name, false);
                });
            }
        }
        if (!chosen.isEmpty() && !chosenListed) {
            // Chosen before, not lent right now: dictation falls back to this device until it is.
            m.add(R.drawable.ic_check, LentMic.chosenName(act) + "'s microphone (not lent now)", () -> {});
        }
        m.divider();
        if (LentMic.lending(act)) {
            m.add(R.drawable.ic_smartphone, "Stop lending this microphone", () -> {
                LentMic.setLending(act, false);
                act.snackbar("This microphone is no longer lent", false);
            });
        } else {
            m.add(R.drawable.ic_smartphone, "Lend this microphone", this::startLending);
        }
        m.showUnder(anchor);
    }

    /** Lend this device's microphone to the others (asks for microphone access first). */
    private void startLending() {
        if (!act.computers.requireHost("Lending the microphone")) return;
        if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // The notification that says it is lent (and when it records) needs its permission too.
            act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO,
                    android.Manifest.permission.POST_NOTIFICATIONS}, MainActivity.REQ_LEND_MIC);
            return;
        }
        LentMic.setLending(act, true);
        act.snackbar("Microphone lent: your other devices can dictate with it", true);
    }

    /** Answer to the microphone prompt asked for lending. */
    void onLendPermissionResult(boolean granted) {
        if (granted) startLending();
        else act.snackbar("Lending needs microphone access", false);
    }

    /** A short buzz for what dictation just did; follows the system's touch feedback setting. */
    private void haptic(int kind) {
        try {
            act.getWindow().getDecorView().performHapticFeedback(kind);
        } catch (Exception ignored) {
            // No vibrator or feedback disabled: nothing to do.
        }
    }

    /** Mic buttons, wave and spinner take the current theme (called when the theme changes). */
    void restyleForTheme() {
        boolean live = act.voiceRecorder != null;
        if (act.chatVoiceWave != null) act.chatVoiceWave.setColor(act.M3_PRIMARY);
        MainActivity.tintSpinner(act.chatMicSpinner, act.M3_PRIMARY);
        MainActivity.tintSpinner(act.inlineMicSpinner, act.M3_PRIMARY);
        styleInlineMic(live && forTextBox());
        styleChatMic(live && !forTextBox());
        if (act.chatMicDiscardButton != null) act.applyIconSelected(act.chatMicDiscardButton, false);
        refreshRetry();
    }

    private void styleInlineMic(boolean live) {
        if (act.inlineMicButton == null) return;
        if (live) {
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(act.M3_PRIMARY);
            act.inlineMicButton.setBackground(act.withHoverRipple(d, true));
            act.inlineMicButton.setColorFilter(new PorterDuffColorFilter(act.M3_PRIMARY_CONTAINER, PorterDuff.Mode.SRC_IN));
            act.inlineMicButton.setContentDescription("Stop dictation");
        } else {
            act.applyIconSelected(act.inlineMicButton, false);
            act.inlineMicButton.setContentDescription("Dictate into this text box");
        }
    }

    private void styleChatMic(boolean live) {
        if (act.chatMicButton == null) return;
        if (!live) {
            act.applyIconSelected(act.chatMicButton, false);
            act.chatMicButton.setContentDescription("Dictate");
            return;
        }
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        // Solid primary (not the Send button's primary container) marks the live mic.
        d.setColor(act.M3_PRIMARY);
        act.chatMicButton.setBackground(act.withHoverRipple(d, true));
        act.chatMicButton.setColorFilter(new PorterDuffColorFilter(act.M3_PRIMARY_CONTAINER, PorterDuff.Mode.SRC_IN));
        act.chatMicButton.setContentDescription("Stop dictation");
    }

    /**
     * Listening look, shared with the instant chat: solid primary mic (no pulse), an
     * empty field (no hint text; the voice bars say it is listening), live voice bars,
     * and a discard button tinted like the attach clip.
     */
    private void showVoiceListening(boolean on) {
        act.saveHandler.removeCallbacks(voiceLevelPoll);
        if (on) voiceLevelPoll.run();
        // Professor mode shows its own listening look on its own button.
        if (forExternal()) return;
        styleInlineMic(on && forTextBox());
        // Once the recording is noted as running (or over): Send can be used meanwhile.
        act.saveHandler.post(act.chatView::syncSendLook);
        // A text box's dictation shows on the box's mic only; the chat looks idle.
        if (on && forTextBox()) return;
        if (act.miniChat != null) act.miniChat.setListening(on);
        if (act.chatVoiceWave != null) {
            act.chatVoiceWave.setColor(act.M3_PRIMARY);
            act.chatVoiceWave.setRunning(on);
        }
        if (act.chatMicButton == null) return;
        if (act.chatMicDiscardButton != null) {
            act.applyIconSelected(act.chatMicDiscardButton, false);
            act.chatMicDiscardButton.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        // No blinking caret while the mic is live: the field is not taking typing.
        if (act.chatInput != null) act.chatInput.setCursorVisible(!on && !act.voiceTranscribing);
        styleChatMic(on);
        if (!on) {
            // Dropped clips restore the hint here; transcribed ones after the answer.
            if (!act.voiceTranscribing && voiceSavedHint != null && act.chatInput != null) {
                act.chatInput.setHint(voiceSavedHint);
                voiceSavedHint = null;
            }
            return;
        }
        if (act.chatInput != null) {
            if (voiceSavedHint == null) {
                voiceSavedHint = act.chatInput.getHint() != null ? act.chatInput.getHint().toString() : "";
            }
            act.chatInput.setHint("");
        }
    }

    /** Short, low "we're listening" blip — a soft ~0.12s tone around 220 Hz. */
    static void playRecordStartTone() {
        new Thread(() -> {
            try {
                final int rate = 44100;
                final int n = rate * 120 / 1000;
                short[] pcm = new short[n];
                for (int i = 0; i < n; i++) {
                    double t = i / (double) rate;
                    // Slight downward glide reads as "start" without sounding like an alarm.
                    double f = 247.0 - 40.0 * (i / (double) n);
                    double env = Math.min(1.0, i / (rate * 0.008))
                            * Math.pow(1.0 - i / (double) n, 1.6);
                    double v = Math.sin(2 * Math.PI * f * t) + 0.25 * Math.sin(4 * Math.PI * f * t);
                    pcm[i] = (short) (v * env * 0.45 * Short.MAX_VALUE / 1.25);
                }
                android.media.AudioTrack track = new android.media.AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(new android.media.AudioFormat.Builder()
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(n * 2)
                        .build();
                track.write(pcm, 0, n);
                track.play();
                Thread.sleep(200);
                track.release();
            } catch (Throwable ignored) {
            }
        }, "cc-rec-tone").start();
    }

    /** Spinning indicator in place of the mic while the transcript is on its way. */
    private void setTranscribingUi(boolean on) {
        // Turning on: only the mic that started it spins. Turning off resets both.
        boolean chat = !on || !forTextBox();
        boolean box = !on || forTextBox();
        act.saveHandler.post(act.chatView::syncSendLook);
        if (act.chatMicButton != null && chat) {
            act.chatMicButton.setAlpha(1f);
            act.chatMicButton.setVisibility(on ? View.GONE : View.VISIBLE);
        }
        if (act.chatMicSpinner != null && chat) {
            MainActivity.tintSpinner(act.chatMicSpinner, act.M3_PRIMARY);
            act.chatMicSpinner.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        if (act.inlineMicSpinner != null && box) {
            MainActivity.tintSpinner(act.inlineMicSpinner, act.M3_PRIMARY);
            act.inlineMicSpinner.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        if (act.inlineMicButton != null && box) act.inlineMicButton.setVisibility(on ? View.GONE : View.VISIBLE);
    }

    /** @param hint chat input hint to put back; null leaves the chat input as it is. */
    private void finishTranscribing(String hint) {
        act.voiceTranscribing = false;
        if (act.miniChat != null) act.miniChat.setTranscribing(false);
        setTranscribingUi(false);
        if (act.chatInput != null) act.chatInput.setCursorVisible(true);
        if (act.chatInput != null && hint != null) act.chatInput.setHint(hint);
        refreshRetry();
    }

    /**
     * Mic in the text style bar: dictate into the selected / edited text box. Opens the
     * box for editing first, so the words land at its cursor.
     */
    void toggleTextBoxDictation() {
        if (act.voiceRecorder != null) {
            stopVoiceRecording(true);
            return;
        }
        if (!act.aiEnabled || !act.computers.requireHost("Dictation")) return;
        if (act.voiceTranscribing || act.canvas == null) return;
        CanvasTextField tf = act.textTools.textFieldForStyleUi();
        if (tf == null) return;
        if (act.inlineEditor == null || !act.inlineEditor.isActive() || !tf.id.equals(act.inlineEditor.fieldId())) {
            act.textTools.openTextFieldEditor(tf.id);
        }
        toggle(tf.id);
    }

    /** Put the transcript at the cursor, with a space against any neighbouring text. */
    private void insertDictation(String text) {
        // Dictation started from a text box goes back into that text box.
        String fieldId = dictationTextFieldId;
        setDictationField(null);
        if (fieldId != null && act.canvas != null && text != null && !text.trim().isEmpty()) {
            if (act.inlineEditor != null && act.inlineEditor.isActive() && fieldId.equals(act.inlineEditor.fieldId())
                    && act.inlineEditor.input() != null) {
                insertAtCursor(act.inlineEditor.input(), text);
                return;
            }
            CanvasTextField tf = act.canvas.findTextField(fieldId);
            if (tf != null) {
                String cur = tf.text == null ? "" : tf.text;
                String sep = cur.isEmpty() || Character.isWhitespace(cur.charAt(cur.length() - 1)) ? "" : " ";
                act.canvas.setTextFieldTextLive(fieldId, cur + sep + text.trim());
                act.persistence.scheduleSave();
                return;
            }
        }
        if (fieldId != null) {
            // The box is gone (deleted while the words were on their way). They never go
            // to the chat instead: keep them on the clipboard.
            if (text == null || text.trim().isEmpty()) return;
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Dictation", text.trim()));
            act.snackbar("The text box is gone — dictation copied", false);
            return;
        }
        insertDictationIntoChat(text);
    }

    private void appendToChatDraft(String chatId, String text) {
        ChatSession c = act.conversations.findChat(chatId);
        if (c == null || text == null || text.trim().isEmpty()) return;
        String cur = c.draft == null ? "" : c.draft;
        String sep = cur.isEmpty() || Character.isWhitespace(cur.charAt(cur.length() - 1)) ? "" : " ";
        c.draft = cur + sep + text.trim();
        act.persistence.scheduleSave();
    }

    private static void insertAtCursor(EditText target, String text) {
        android.text.Editable ed = target.getText();
        int start = Math.max(0, target.getSelectionStart());
        int end = Math.max(start, target.getSelectionEnd());
        String piece = text.trim();
        if (start > 0 && !Character.isWhitespace(ed.charAt(start - 1))) piece = " " + piece;
        if (end < ed.length() && !Character.isWhitespace(ed.charAt(end))) piece = piece + " ";
        ed.replace(start, end, piece);
        target.setSelection(start + piece.length());
    }

    private void insertDictationIntoChat(String text) {
        // While the instant chat is up, dictation belongs to it.
        EditText target = act.miniChat != null ? act.miniChat.input() : act.chatInput;
        if (target == null || text == null || text.trim().isEmpty()) return;
        android.text.Editable ed = target.getText();
        int start = Math.max(0, target.getSelectionStart());
        int end = Math.max(start, target.getSelectionEnd());
        String piece = text.trim();
        if (start > 0 && !Character.isWhitespace(ed.charAt(start - 1))) piece = " " + piece;
        if (end < ed.length() && !Character.isWhitespace(ed.charAt(end))) piece = piece + " ";
        ed.replace(start, end, piece);
        target.setSelection(start + piece.length());
    }
}
