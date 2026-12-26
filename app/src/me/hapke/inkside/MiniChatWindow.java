package me.hapke.inkside;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Small floating chat for the "Instant chat" quick action: a header (title, open in the
 * full chat, close), a mirror of the active chat, and its own input with mic and send.
 * It never talks to the agent itself — the host sends through the normal chat and
 * pushes every chat view update here as well, so both views always show the same chat.
 * Drag it by the header.
 */
final class MiniChatWindow extends LinearLayout {
    interface Host {
        void onMiniSend(String text);

        void onMiniMic();

        void onMiniExpand();

        void onMiniClose();

        /** The chat page loaded: push theme and transcript. */
        void onMiniWebReady();

        Object miniJsBridge();

        /** Throw the running dictation away. */
        default void onMiniDiscard() {}

        /** Transcribe the last dictation that was stopped early (the button next to the mic). */
        default void onMiniRetry() {}

        /** Long press on that button: its menu (throw the kept recording away). */
        default void onMiniRetryMenu(View anchor) {}

        /** "New chat" in the header; only shown when {@link #showNewChat} is on. */
        default void onMiniNewChat() {}

        /** Stop the reply under way; the button stands where Send was (see {@link #setBusy}). */
        default void onMiniStop() {}

        /** The computer this chat talks to (voice mode warms its speech model), or null. */
        default BridgeClient miniBridge() {
            return null;
        }

        /**
         * True for the Quick chat popup: its voice button is the Quick chat's own voice mode;
         * otherwise (the instant chat, a mirror of the app's chat) the chat's.
         */
        default boolean miniQuickVoice() {
            return false;
        }

        /** True for the Quick chat popup: it has the Dump mode switch ({@link DumpMode}). */
        default boolean miniDump() {
            return false;
        }
    }

    private final Host host;
    private final TextView title;
    private final LinearLayout header;
    private final ImageView newChatBtn;
    private final ImageView voiceBtn;
    /** Short answers (ShortAnswers), next to voice mode and lit the same way while on. */
    private final ImageView shortBtn;
    /** Dump mode (DumpMode, Quick chat only): sent messages go to Dump.md, not the chat. */
    private final ImageView dumpBtn;
    private final ImageView expandBtn;
    private final ImageView closeBtn;
    private final WebView web;
    private final EditText input;
    private final ImageView mic;
    private final android.widget.ProgressBar micSpinner;
    private final ImageView discard;
    /** Next to the mic while a stopped dictation can still be transcribed. */
    private final ImageView retry;
    private final VoiceWaveView wave;
    private final ImageView send;
    private final ImageView stop;
    private final LinearLayout inputRow;
    /** The input pill: its background, with the voice wave across it behind the row. */
    private final android.widget.FrameLayout inputShell;
    private final GradientDrawable cardBg = new GradientDrawable();
    private boolean webReady;
    private boolean listening;
    private boolean transcribing;
    private boolean busy;
    private String idleHint = "Speak or type…";

    // The current theme until setColors says otherwise.
    private int surface = ThemeConfig.current().surfaceContainerHigh | 0xFF000000;
    private int surfaceHighest = ThemeConfig.current().surfaceContainerHighest | 0xFF000000;
    private int onSurface = ThemeConfig.current().onSurface;
    private int onSurfaceVariant = ThemeConfig.current().onSurfaceVariant;
    private int primary = ThemeConfig.current().primary;
    private int primaryContainer = ThemeConfig.current().primaryContainer;
    private int onPrimaryContainer = ThemeConfig.current().onPrimaryContainer;
    private int outlineVariant = ThemeConfig.current().outlineVariant;

    private float downRawX, downRawY, startTx, startTy;
    /** Where the user dragged it (translation), and how far the keyboard reaches up. */
    private float userTy;
    private int keyboardPx;
    private boolean dragging;
    private final int touchSlop;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface", "ClickableViewAccessibility"})
    MiniChatWindow(Context ctx, Host host) {
        super(ctx);
        this.host = host;
        touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        setOrientation(VERTICAL);
        setClickable(true);
        setElevation(dp(12));
        setClipToOutline(true);
        setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(24));
            }
        });

        // Header: title + expand + close. Dragging it moves the window.
        header = new LinearLayout(ctx);
        header.setOrientation(HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(6), dp(6), dp(2));
        title = new TextView(ctx);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // "New chat" (Quick chat only) leads the header. It is the main chat's New chat
        // button (ChatView's chatNewFab): a 44dp selected icon button with its shadow.
        newChatBtn = headerIcon(ctx, R.drawable.ic_chat_add, "New chat", host::onMiniNewChat);
        newChatBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int iconPad = dp(MainActivity.ICON_PAD);
        newChatBtn.setPadding(iconPad, iconPad, iconPad, iconPad);
        newChatBtn.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        newChatBtn.setClipToOutline(true);
        newChatBtn.setTranslationZ(dp(2));
        newChatBtn.setVisibility(GONE);
        header.setClipChildren(false);
        header.setClipToPadding(false);
        LayoutParams nlp = new LayoutParams(dp(44), dp(44));
        nlp.rightMargin = dp(8);
        header.addView(newChatBtn, nlp);
        header.addView(title, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // Voice mode (VoiceMode), lit while on: the Quick chat's own switch, or the chat's.
        voiceBtn = headerIcon(ctx, R.drawable.ic_volume_up, "Voice mode",
                () -> VoiceMode.get(ctx).toggle(host.miniQuickVoice(), host.miniBridge()));
        voiceBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int vPad = dp(9);
        voiceBtn.setPadding(vPad, vPad, vPad, vPad);
        header.addView(voiceBtn, new LayoutParams(dp(40), dp(40)));
        shortBtn = headerIcon(ctx, R.drawable.ic_short_text, "Short answers",
                () -> ShortAnswers.toggle(ctx));
        shortBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        shortBtn.setPadding(vPad, vPad, vPad, vPad);
        header.addView(shortBtn, new LayoutParams(dp(40), dp(40)));
        dumpBtn = headerIcon(ctx, R.drawable.ic_dump, "Dump mode", () -> DumpMode.toggle(ctx));
        dumpBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        dumpBtn.setPadding(vPad, vPad, vPad, vPad);
        dumpBtn.setVisibility(host.miniDump() ? VISIBLE : GONE);
        header.addView(dumpBtn, new LayoutParams(dp(40), dp(40)));
        expandBtn = headerIcon(ctx, R.drawable.ic_open, "Open in chat", host::onMiniExpand);
        header.addView(expandBtn, new LayoutParams(dp(40), dp(40)));
        closeBtn = headerIcon(ctx, R.drawable.ic_close, "Close", host::onMiniClose);
        header.addView(closeBtn, new LayoutParams(dp(40), dp(40)));
        header.setOnTouchListener(this::onHeaderTouch);
        addView(header, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        web = new WebView(ctx);
        web.setBackgroundColor(0x00000000);
        web.setVerticalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        try {
            ws.getClass().getMethod("setAllowFileAccessFromFileURLs", boolean.class)
                    .invoke(ws, true);
            ws.getClass().getMethod("setAllowUniversalAccessFromFileURLs", boolean.class)
                    .invoke(ws, true);
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                return WebRendererGone.handle(view, detail);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                return ChatView.leaveChatPage(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                webReady = true;
                view.setBackgroundColor(0x00000000);
                host.onMiniWebReady();
            }
        });
        Object bridge = host.miniJsBridge();
        if (bridge != null) web.addJavascriptInterface(bridge, "AndroidBridge");
        web.loadUrl("file:///android_asset/chat/index.html");
        LayoutParams wlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        wlp.leftMargin = dp(8);
        wlp.rightMargin = dp(8);
        addView(web, wlp);

        // Input pill: text, mic, send.
        inputRow = new LinearLayout(ctx);
        inputRow.setOrientation(HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setPadding(dp(16), dp(4), dp(4), dp(4));
        input = new EditText(ctx);
        input.setBackground(null);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setPadding(0, dp(8), 0, dp(8));
        input.setMaxLines(4);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setHint(idleHint);
        inputRow.addView(input, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // Listening: the voice wave between the pill's buttons + discard, as in the main chat composer.
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                if (sendReady != null) syncSendLook();
            }
        });
        wave = new VoiceWaveView(ctx);
        wave.setSpan(input);
        wave.setVisibility(GONE);
        discard = roundIcon(ctx, R.drawable.ic_delete, "Discard dictation", host::onMiniDiscard);
        discard.setVisibility(GONE);
        inputRow.addView(discard, new LayoutParams(dp(40), dp(40)));
        retry = roundIcon(ctx, R.drawable.ic_replay, "Transcribe the stopped dictation", host::onMiniRetry);
        retry.setOnLongClickListener(v -> {
            host.onMiniRetryMenu(v);
            return true;
        });
        retry.setVisibility(GONE);
        inputRow.addView(retry, new LayoutParams(dp(40), dp(40)));
        mic = roundIcon(ctx, R.drawable.ic_mic, "Dictate", host::onMiniMic);
        inputRow.addView(mic, new LayoutParams(dp(40), dp(40)));
        micSpinner = new android.widget.ProgressBar(ctx);
        micSpinner.setIndeterminate(true);
        micSpinner.setPadding(dp(9), dp(9), dp(9), dp(9));
        micSpinner.setVisibility(GONE);
        micSpinner.setContentDescription("Transcribing");
        inputRow.addView(micSpinner, new LayoutParams(dp(40), dp(40)));
        send = roundIcon(ctx, R.drawable.ic_send, "Send", () -> host.onMiniSend(text()));
        LayoutParams slp = new LayoutParams(dp(40), dp(40));
        slp.leftMargin = dp(4);
        inputRow.addView(send, slp);
        // While the chat answers, Stop stands where Send was, as in the main chat.
        stop = roundIcon(ctx, R.drawable.ic_stop, "Stop", host::onMiniStop);
        stop.setVisibility(GONE);
        LayoutParams stlp = new LayoutParams(dp(40), dp(40));
        stlp.leftMargin = dp(4);
        inputRow.addView(stop, stlp);
        LayoutParams ilp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(dp(10), dp(6), dp(10), dp(10));
        inputShell = new android.widget.FrameLayout(ctx);
        inputShell.setClipToOutline(true);
        inputShell.addView(wave, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        inputShell.addView(inputRow, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(inputShell, ilp);

        applyColors();
    }

    String text() {
        return input.getText() != null ? input.getText().toString().trim() : "";
    }

    EditText input() {
        return input;
    }

    WebView webView() {
        return web;
    }

    void clearInput() {
        input.setText("");
    }

    void setTitle(String t) {
        title.setText(t == null || t.isEmpty() ? "Chat" : t);
    }

    void showNewChat(boolean on) {
        newChatBtn.setVisibility(on ? VISIBLE : GONE);
        // The button sits near the corner, like the close button on the other side.
        header.setPadding(on ? dp(10) : dp(16), dp(6), dp(6), dp(2));
    }

    /** No title: the header keeps only its buttons (and is still the handle to drag). */
    void clearTitle() {
        title.setText("");
    }

    /** Runs a chat-view update here too (mirrors the main chat view). */
    void evalJs(String script) {
        if (!webReady || destroyed) return;
        // A post can outlive the view: the main chat crashed on exactly this.
        web.post(() -> {
            if (destroyed) return;
            try {
                web.evaluateJavascript(script, null);
            } catch (Throwable ignored) {
            }
        });
    }

    private boolean destroyed;

    boolean isWebReady() {
        return webReady;
    }

    void setListening(boolean on) {
        listening = on;
        input.setHint(on ? "" : transcribing ? "Transcribing…" : idleHint);
        input.setCursorVisible(!on);
        wave.setRunning(on);
        discard.setVisibility(on ? VISIBLE : GONE);
        styleMic();
        syncSendLook();
    }

    /** Shows the button that transcribes a dictation stopped before its words came. */
    void setRetry(boolean on) {
        retry.setVisibility(on ? VISIBLE : GONE);
    }

    /** A reply is under way: Stop instead of Send. */
    void setBusy(boolean on) {
        if (busy == on) return;
        busy = on;
        send.setVisibility(on ? GONE : VISIBLE);
        stop.setVisibility(on ? VISIBLE : GONE);
    }

    void setVoiceLevel(float level) {
        wave.setLevel(level);
    }

    void setTranscribing(boolean on) {
        transcribing = on;
        input.setHint(on ? "Transcribing…" : listening ? "" : idleHint);
        mic.setAlpha(1f);
        mic.setVisibility(on ? GONE : VISIBLE);
        MainActivity.tintSpinner(micSpinner, primary);
        micSpinner.setVisibility(on ? VISIBLE : GONE);
    }

    void destroy() {
        destroyed = true;
        try {
            web.stopLoading();
            web.destroy();
        } catch (Throwable ignored) {
        }
    }

    void setColors(int surface, int surfaceHighest, int onSurface, int onSurfaceVariant,
                   int primary, int primaryContainer, int onPrimaryContainer, int outlineVariant) {
        this.surface = surface | 0xFF000000;
        this.surfaceHighest = surfaceHighest | 0xFF000000;
        this.onSurface = onSurface;
        this.onSurfaceVariant = onSurfaceVariant;
        this.primary = primary;
        this.primaryContainer = primaryContainer;
        this.onPrimaryContainer = onPrimaryContainer;
        this.outlineVariant = outlineVariant;
        applyColors();
    }

    /** Whether Send is lit; null: to be painted again (new colours). */
    private Boolean sendReady;

    /** As in the main chat: Send lights up once there is something to send. */
    private void syncSendLook() {
        boolean ready = listening || input.getText().toString().trim().length() > 0;
        if (Boolean.valueOf(ready).equals(sendReady)) return;
        boolean first = sendReady == null;
        sendReady = ready;
        SketchStyle.flatten(send);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(ready ? primaryContainer : 0x00000000);
        send.setBackground(new RippleDrawable(ColorStateList.valueOf(
                ((ready ? onPrimaryContainer : onSurfaceVariant) & 0x00FFFFFF) | 0x29000000), bg, ready ? null : bg));
        if (ready) SketchStyle.outline(send, 2);
        tint(send, ready ? onPrimaryContainer : onSurfaceVariant);
        if (!first && ready) Motion.pop(send);
    }

    private void applyColors() {
        cardBg.setCornerRadius(dp(24));
        cardBg.setColor(surface);
        cardBg.setStroke(dp(1), (outlineVariant & 0x00FFFFFF) | 0x55000000);
        setBackground(cardBg);
        SketchStyle.elevate(this, 12);
        title.setTextColor(onSurface);
        // As the main chat's header buttons (ChatView#styleChatHeaderButton).
        GradientDrawable newBg = new GradientDrawable();
        newBg.setShape(GradientDrawable.OVAL);
        newBg.setColor(surfaceHighest);
        GradientDrawable newMask = new GradientDrawable();
        newMask.setShape(GradientDrawable.OVAL);
        newMask.setColor(0xFFFFFFFF);
        newChatBtn.setBackground(new RippleDrawable(
                ColorStateList.valueOf((onSurface & 0x00FFFFFF) | 0x29000000), newBg, newMask));
        tint(newChatBtn, onSurface);
        SketchStyle.outline(newChatBtn, 4);
        styleVoice();
        tint(expandBtn, onSurfaceVariant);
        tint(closeBtn, onSurfaceVariant);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(dp(24));
        pill.setColor(surfaceHighest);
        inputShell.setBackground(pill);
        SketchStyle.outline(inputShell, 4);
        input.setTextColor(onSurface);
        input.setHintTextColor(onSurfaceVariant);
        sendReady = null;
        syncSendLook();
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setShape(GradientDrawable.OVAL);
        stopBg.setColor(primaryContainer);
        stop.setBackground(new RippleDrawable(
                ColorStateList.valueOf((onPrimaryContainer & 0x00FFFFFF) | 0x29000000), stopBg, null));
        SketchStyle.outline(stop, 2);
        tint(stop, onPrimaryContainer);
        wave.setColor(primary);
        MainActivity.tintSpinner(micSpinner, primary);
        discard.setBackground(hoverRipple(true));
        tint(discard, onSurfaceVariant);
        retry.setBackground(hoverRipple(true));
        tint(retry, onSurfaceVariant);
        styleMic();
    }

    private final Runnable voiceChanged = this::styleVoice;

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        VoiceMode.get(getContext()).addListener(voiceChanged);
        ShortAnswers.addListener(voiceChanged);
        DumpMode.addListener(voiceChanged);
        styleVoice();
    }

    @Override
    protected void onDetachedFromWindow() {
        VoiceMode.get(getContext()).removeListener(voiceChanged);
        ShortAnswers.removeListener(voiceChanged);
        DumpMode.removeListener(voiceChanged);
        super.onDetachedFromWindow();
    }

    /** Voice mode and short answers: lit (primary container) while on, as in the main chat. */
    private void styleVoice() {
        boolean on = VoiceMode.get(getContext()).isOn(host.miniQuickVoice());
        styleToggle(voiceBtn, on);
        voiceBtn.setContentDescription(on ? "Voice mode on: replies are read aloud" : "Voice mode off");
        boolean brief = ShortAnswers.isOn(getContext());
        styleToggle(shortBtn, brief);
        shortBtn.setContentDescription(brief ? "Short answers on" : "Short answers off");
        if (host.miniDump()) {
            boolean dump = DumpMode.isOn(getContext());
            styleToggle(dumpBtn, dump);
            dumpBtn.setContentDescription(dump ? "Dump mode on: messages go to Dump.md, not the chat"
                    : "Dump mode off");
            // The field says where the words go; voice and short answers mean nothing then.
            String hint = dump ? "Dump to Dump.md…" : "Speak or type…";
            if (!hint.equals(idleHint)) {
                idleHint = hint;
                if (!listening && !transcribing) input.setHint(idleHint);
            }
            voiceBtn.setAlpha(dump ? 0.38f : 1f);
            shortBtn.setAlpha(dump ? 0.38f : 1f);
        }
    }

    /** A header toggle: the selected icon button (primary container) while on. */
    private void styleToggle(ImageView btn, boolean on) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(on ? primaryContainer : 0x00000000);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        btn.setBackground(new RippleDrawable(
                ColorStateList.valueOf((onSurface & 0x00FFFFFF) | 0x29000000), d, mask));
        tint(btn, on ? onPrimaryContainer : onSurfaceVariant);
    }

    /** Solid primary while listening, like the main chat's mic. */
    private void styleMic() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(listening ? primary : 0x00000000);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        mic.setBackground(new RippleDrawable(
                ColorStateList.valueOf((onSurface & 0x00FFFFFF) | 0x29000000), d, mask));
        tint(mic, listening ? primaryContainer : onSurfaceVariant);
        mic.setContentDescription(listening ? "Stop dictation" : "Dictate");
    }

    private RippleDrawable hoverRipple(boolean oval) {
        GradientDrawable mask = new GradientDrawable();
        if (oval) mask.setShape(GradientDrawable.OVAL);
        else mask.setCornerRadius(dp(12));
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(
                ColorStateList.valueOf((onSurface & 0x00FFFFFF) | 0x29000000), null, mask);
    }

    private static void tint(ImageView v, int color) {
        v.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
    }

    private ImageView headerIcon(Context ctx, int res, String desc, Runnable onTap) {
        ImageView v = new ImageView(ctx);
        v.setImageResource(res);
        v.setScaleType(ImageView.ScaleType.CENTER);
        v.setContentDescription(desc);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, mask));
        v.setOnClickListener(x -> onTap.run());
        return v;
    }

    private ImageView roundIcon(Context ctx, int res, String desc, Runnable onTap) {
        ImageView v = new ImageView(ctx);
        v.setImageResource(res);
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(9);
        v.setPadding(pad, pad, pad, pad);
        v.setContentDescription(desc);
        v.setClickable(true);
        v.setOnClickListener(x -> onTap.run());
        return v;
    }

    // ── Drag by the header ──────────────────────────────────────────────

    private boolean onHeaderTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                startTx = getTranslationX();
                startTy = userTy;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging && dx * dx + dy * dy > touchSlop * touchSlop) dragging = true;
                if (dragging) moveTo(startTx + dx, startTy + dy);
                return true;
            }
            default:
                dragging = false;
                return true;
        }
    }

    /** Keep the whole window on screen. */
    private void moveTo(float tx, float ty) {
        View parent = (View) getParent();
        if (parent != null) {
            tx = Math.max(-getLeft(), Math.min(parent.getWidth() - getRight(), tx));
            ty = Math.max(-getTop(), Math.min(parent.getHeight() - getBottom(), ty));
        }
        setTranslationX(tx);
        userTy = ty;
        applyY();
    }

    /** Back where its layout puts it (shown again elsewhere). */
    void resetPosition() {
        setTranslationX(0f);
        userTy = 0f;
        applyY();
    }

    /** The keyboard covers {@code px} of the screen's bottom: stay just above it. */
    void setKeyboardOverlap(int px) {
        keyboardPx = px;
        applyY();
    }

    private void applyY() {
        float ty = userTy;
        View parent = (View) getParent();
        if (keyboardPx > 0 && parent != null) {
            float limit = parent.getHeight() - keyboardPx - dp(12);
            float bottom = getTop() + ty + getHeight();
            if (bottom > limit) ty = Math.max(-getTop(), ty - (bottom - limit));
        }
        setTranslationY(ty);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
