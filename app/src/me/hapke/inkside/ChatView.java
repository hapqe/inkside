package me.hapke.inkside;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

/**
 * The chat side panel's views: building it, sliding, resizing, the tabs drawer, pulse dots and the chat-selection chip.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class ChatView {
    /** The chat button's hard shadow under an Inkside theme: a smaller offset than other
     *  floating surfaces, so the round button does not look pushed off its shadow (dp). */
    static final int CHAT_FAB_SHADOW_DP = 2;

    private final MainActivity act;

    private View chatExpandedBody;

    private FrameLayout.LayoutParams chatCanvasFabLp;

    private FrameLayout chatTabsOverlay;
    private View chatTabsScrim;

    private View chatTabsEdgeAffordance;
    private View chatOuterEdgeDrag;
    private FrameLayout.LayoutParams chatOuterEdgeDragLp;
    private FrameLayout.LayoutParams chatTabsEdgeAffordanceLp;

    private int chatResizeStartWidth;
    private int chatResizePendingWidth;
    private float chatResizeStartRawX;
    private float chatResizeLastRawX;
    private boolean chatTabsOpen = false;
    private ValueAnimator chatTabsAnim;
    private float tabsEdgeStartX;
    private float tabsEdgeStartY;
    private boolean tabsEdgeTracking;
    private boolean tabsEdgeIntercepting;
    /** The drag of that gesture is bringing the chats drawer in. */
    private boolean tabsEdgeDrawer;
    private boolean chatPanelDragging = false;

    private float chatPanelDragStartRawX;
    private float chatPanelDragStartRawY;

    private static final int CHAT_TOGGLE_SIZE = 44;

    /** The message box's round buttons (dp). */
    private static final int COMPOSER_BUTTON = 36;

    private static final int CHAT_FAB_INSET = 12;
    private static final int CHAT_EDGE_DRAG_W = 16;
    private static final int CHAT_TABS_DRAWER_W = 320;

    private static final float CHAT_PANEL_MAX_FRAC = 0.72f;

    private FrameLayout.LayoutParams chatResizeHandleLp;
    private View chatResizeGrip;
    /** Solid chat panel fill (canvas-facing corners rounded). */
    private View chatScrim;
    /** Full-panel chat-icon placeholder shown while resizing (content hidden). */
    private FrameLayout chatResizePlaceholder;
    private ImageView chatResizePlaceholderIcon;

    private float chatSlideStartTx;
    private float chatSlideStartRawX;

    ChatView(MainActivity act) {
        this.act = act;
    }

    FrameLayout buildChat() {
        // Sideways swipes anywhere in the chat panel: toward the panel's outer edge slides
        // it away; rightward from its inner part opens the chats switcher. The message
        // list handles its own close swipes (attachChatWebHorizontalDrag), so this
        // takes them over the composer, the header and the tabs.
        FrameLayout root = new FrameLayout(act) {
            @Override
            public void setTranslationX(float x) {
                // Hidden while out of view (MainActivity.settleOffscreenPanels): moving back in
                // has to show it, or the slide would never draw.
                act.revealPanel(this, x);
                super.setTranslationX(x);
            }

            private boolean closeDragging;
            private boolean downOnWeb;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (act.chatCollapsed || act.chatResizing || chatTabsOpen || chatPanelDragging) {
                    return false;
                }
                final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        tabsEdgeStartX = ev.getRawX();
                        tabsEdgeStartY = ev.getRawY();
                        tabsEdgeTracking = true;
                        tabsEdgeIntercepting = false;
                        closeDragging = false;
                        downOnWeb = isOnChatWeb(ev.getRawX(), ev.getRawY());
                        // From the first touch on: a quick flick is over in a few events.
                        trackDrawer(ev, true);
                        return false;
                    case MotionEvent.ACTION_MOVE: {
                        if (!tabsEdgeTracking || tabsEdgeIntercepting) {
                            return tabsEdgeIntercepting;
                        }
                        trackDrawer(ev, false);
                        float dx = ev.getRawX() - tabsEdgeStartX;
                        float dy = ev.getRawY() - tabsEdgeStartY;
                        boolean sideways = Math.abs(dx) > Math.abs(dy) * MainActivity.PANEL_SWIPE_RATIO;
                        boolean towardClose = act.chatOnLeft ? dx < 0f : dx > 0f;
                        boolean selecting = act.chatInput != null && act.chatInput.hasSelection();
                        if (sideways && towardClose && Math.abs(dx) > slop && !selecting
                                && !downOnWeb && inChatCloseZone(tabsEdgeStartX)) {
                            beginCloseDrag(ev);
                            return true;
                        }
                        if (dx > slop * 2 && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                            // Chat on the right: a rightward swipe outside the inner
                            // third closes the panel — don't steal that for the switcher.
                            if (!act.chatOnLeft && inChatCloseZone(tabsEdgeStartX)) {
                                tabsEdgeTracking = false;
                                return false;
                            }
                            // Let horizontally scrollable chat content keep the gesture.
                            if (act.chatWeb != null && (act.chatWebTouchScrollXState == 2
                                    || act.chatWeb.canScrollHorizontally(-1))) {
                                tabsEdgeTracking = false;
                                return false;
                            }
                            if (act.chatWebTouchScrollXState == 0 && dx < slop * 3) {
                                return false;
                            }
                            tabsEdgeIntercepting = true;
                            // The drawer catches up with the finger, less the slop.
                            tabsEdgeStartX += slop * 2;
                            tabsEdgeDrawer = prepareDrawer();
                            if (tabsEdgeDrawer) setDrawerX(-chatTabsDrawerWidth() + ev.getRawX() - tabsEdgeStartX);
                            return true;
                        }
                        if (Math.abs(dy) > slop && Math.abs(dy) >= Math.abs(dx)) {
                            tabsEdgeTracking = false;
                        }
                        return false;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        tabsEdgeTracking = false;
                        return tabsEdgeIntercepting;
                    default:
                        return tabsEdgeIntercepting;
                }
            }

            private void beginCloseDrag(MotionEvent ev) {
                closeDragging = true;
                chatPanelDragging = true;
                tabsEdgeTracking = false;
                chatSlideStartRawX = ev.getRawX();
                chatSlideStartTx = act.chatPanel != null ? act.chatPanel.getTranslationX() : 0f;
                setChatResizeHandleVisible(false);
                if (act.chatSlideAnim != null) act.chatSlideAnim.cancel();
                if (act.chatVelocityTracker != null) act.chatVelocityTracker.recycle();
                act.chatVelocityTracker = VelocityTracker.obtain();
                act.chatVelocityTracker.addMovement(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (closeDragging) {
                    if (act.chatVelocityTracker != null) act.chatVelocityTracker.addMovement(ev);
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_MOVE:
                            setChatTranslation(chatSlideStartTx + (ev.getRawX() - chatSlideStartRawX));
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL: {
                            float vx = 0f;
                            if (act.chatVelocityTracker != null) {
                                act.chatVelocityTracker.computeCurrentVelocity(1000);
                                vx = act.chatVelocityTracker.getXVelocity();
                                act.chatVelocityTracker.recycle();
                                act.chatVelocityTracker = null;
                            }
                            closeDragging = false;
                            chatPanelDragging = false;
                            snapChatFromGesture(vx);
                            syncChatResizeHandleVisibility();
                            return true;
                        }
                        default:
                            return true;
                    }
                }
                if (!tabsEdgeIntercepting) return super.onTouchEvent(ev);
                // The chats drawer comes in under the finger.
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_MOVE:
                        if (tabsEdgeDrawer) {
                            trackDrawer(ev, false);
                            setDrawerX(-chatTabsDrawerWidth() + ev.getRawX() - tabsEdgeStartX);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        tabsEdgeIntercepting = false;
                        tabsEdgeTracking = false;
                        if (tabsEdgeDrawer) releaseDrawer(ev);
                        tabsEdgeDrawer = false;
                        return true;
                    default:
                        return true;
                }
            }
        };
        root.setBackgroundColor(0x00000000);
        // Clipping to rounded outline is applied in applyChatPanelClip().

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(0x00000000);
        // Equal inset on sides + bottom so the composer/send control sits evenly in the shell.
        col.setPadding(act.dp(MainActivity.CHAT_CONTENT_INSET), 0, act.dp(MainActivity.CHAT_CONTENT_INSET), act.dp(MainActivity.CHAT_CONTENT_INSET));

        act.chatTabsRow = new LinearLayout(act);
        act.chatTabsRow.setOrientation(LinearLayout.VERTICAL);
        act.chatTabsRow.setGravity(Gravity.TOP);

        act.chatRunBanner = new LinearLayout(act);
        act.chatRunBanner.setOrientation(LinearLayout.HORIZONTAL);
        act.chatRunBanner.setGravity(Gravity.CENTER_VERTICAL);
        act.chatRunBanner.setVisibility(View.GONE);
        act.chatRunBanner.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        GradientDrawable bannerBg = new GradientDrawable();
        bannerBg.setCornerRadius(act.dp(10));
        bannerBg.setColor(act.M3_PRIMARY_CONTAINER);
        act.chatRunBanner.setBackground(bannerBg);
        act.chatRunBanner.setClickable(true);
        act.chatRunBanner.setFocusable(true);

        act.chatRunBannerSpinner = new ProgressBar(act);
        act.chatRunBannerSpinner.setIndeterminate(true);
        if (Build.VERSION.SDK_INT >= 21) {
            act.chatRunBannerSpinner.getIndeterminateDrawable().setColorFilter(
                    new PorterDuffColorFilter(act.M3_ON_PRIMARY_CONTAINER, PorterDuff.Mode.SRC_IN));
        }
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(act.dp(18), act.dp(18));
        spinLp.rightMargin = act.dp(MainActivity.SPACE_SM);
        act.chatRunBanner.addView(act.chatRunBannerSpinner, spinLp);

        act.chatRunBannerLabel = new TextView(act);
        act.chatRunBannerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        act.chatRunBannerLabel.setTextColor(act.M3_ON_PRIMARY_CONTAINER);
        act.chatRunBannerLabel.setMaxLines(1);
        act.chatRunBannerLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        act.chatRunBanner.addView(act.chatRunBannerLabel, labelLp);

        ImageView bannerStop = act.iconBtn(R.drawable.ic_stop, act.conversations::stopChat);
        act.applyIconSelected(bannerStop, true);
        LinearLayout.LayoutParams bannerStopLp = new LinearLayout.LayoutParams(act.dp(32), act.dp(32));
        bannerStopLp.leftMargin = act.dp(MainActivity.SPACE_SM);
        act.chatRunBanner.addView(bannerStop, bannerStopLp);

        LinearLayout.LayoutParams bannerLp = MainActivity.matchWrap();
        bannerLp.bottomMargin = act.dp(MainActivity.SPACE_SM);
        col.addView(act.chatRunBanner, bannerLp);

        act.conversations.ensureDefaultChat();
        act.conversations.refreshChatTabs();

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        chatExpandedBody = body;

        act.chatWeb = new WebView(act);
        act.chatWeb.setBackgroundColor(0x00000000);
        act.chatWeb.setVerticalScrollBarEnabled(false);
        act.chatWeb.setOverScrollMode(View.OVER_SCROLL_NEVER);
        act.chatWeb.setHorizontalScrollBarEnabled(false);
        if (Build.VERSION.SDK_INT >= 21) {
            act.chatWeb.setBackground(null);
        }
        WebSettings ws = act.chatWeb.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        // Needed so KaTeX can load fonts from file:///android_asset/chat/fonts/
        try {
            ws.getClass()
                    .getMethod("setAllowFileAccessFromFileURLs", boolean.class)
                    .invoke(ws, true);
            ws.getClass()
                    .getMethod("setAllowUniversalAccessFromFileURLs", boolean.class)
                    .invoke(ws, true);
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        act.chatWeb.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                return WebRendererGone.handle(view, detail);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                return leaveChatPage(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                act.chatWebReady = true;
                act.chatMessageEditing = false;
                view.setBackgroundColor(0x00000000);
                applyChatWebTheme(ThemeConfig.appThemeById(act.appThemeId));
                act.conversations.evalChatJs("setAll(" + JSONObject.quote(act.chatPlain.toString()) + ")");
                act.conversations.syncRetryButton();
                act.conversations.syncChatRunState();
                act.conversations.resumeRunningSessions();
                VoiceMode.get(act).addListener(voiceChanged);
                voiceChanged.run();
            }
        });
        act.chatWeb.addJavascriptInterface(new ChatJsBridge(act), "AndroidBridge");
        act.chatWeb.loadUrl("file:///android_asset/chat/index.html");
        attachChatWebHorizontalDrag(act.chatWeb);
        // The conversation and, over it, the icon shown while the panel is resized: in one
        // frame, so the page can lay itself out at the new width behind the icon.
        FrameLayout webHolder = new FrameLayout(act);
        webHolder.addView(act.chatWeb, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        chatResizePlaceholder = buildChatResizePlaceholder();
        webHolder.addView(chatResizePlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(webHolder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        act.attachScroll = new HorizontalScrollView(act);
        act.attachScroll.setHorizontalScrollBarEnabled(false);
        act.attachScroll.setVisibility(View.GONE);
        act.attachRow = new LinearLayout(act);
        act.attachRow.setOrientation(LinearLayout.HORIZONTAL);
        act.attachRow.setGravity(Gravity.CENTER_VERTICAL);
        act.attachScroll.addView(act.attachRow);
        LinearLayout.LayoutParams attachLp = MainActivity.matchWrap();
        attachLp.topMargin = act.dp(MainActivity.SPACE_SM);
        body.addView(act.attachScroll, attachLp);

        act.chatInput = new EditText(act) {
            @Override
            public boolean onTextContextMenuItem(int id) {
                if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                    act.conversations.ingestClipboardAttachments();
                }
                return super.onTextContextMenuItem(id);
            }

            // A long message scrolls inside the box instead of growing it until the
            // buttons below are pushed off the screen: at most ~a third of the part of
            // the window that is left visible (above the keyboard, if it is up).
            private final android.graphics.Rect visible = new android.graphics.Rect();
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                getWindowVisibleDisplayFrame(visible);
                int avail = visible.height() > 0 ? visible.height() : getRootView().getHeight();
                if (avail > 0) {
                    int cap = Math.max(act.dp(72), avail / 3);
                    int mode = MeasureSpec.getMode(heightSpec);
                    int size = MeasureSpec.getSize(heightSpec);
                    if (mode == MeasureSpec.UNSPECIFIED || size > cap) {
                        heightSpec = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST);
                    }
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        act.chatInput.setHint(act.chatIdleHint());
        act.refreshLearningBadge();
        act.chatInput.setHintTextColor(act.M3_ON_SURFACE_VARIANT);
        act.chatInput.setTextColor(act.M3_ON_SURFACE);
        act.chatInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        act.chatInput.setMinLines(1);
        // setSingleLine(false) resets maxLines to unlimited, so it has to come first.
        act.chatInput.setSingleLine(false);
        act.chatInput.setMaxLines(5);
        act.chatInput.setMinHeight(act.dp(36));
        act.chatInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        act.chatInput.setBackground(null);
        act.chatInput.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD));
        act.chatInput.setShowSoftInputOnFocus(true);
        act.chatInput.setOnClickListener(v -> act.showSoftKeyboard(act.chatInput));
        act.chatInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) act.showSoftKeyboard(act.chatInput);
        });
        act.chatInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                act.conversations.sendChat();
                return true;
            }
            return false;
        });
        act.chatInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                ChatSession cur = act.conversations.activeChat();
                if (cur != null && act.chatInput != null) {
                    cur.draft = act.chatInput.getText().toString();
                }
                syncSendLook();
                act.persistence.scheduleSave();
            }
        });
        if (Build.VERSION.SDK_INT >= 31) {
            act.chatInput.setOnReceiveContentListener(
                    new String[]{"image/*", "application/*", "text/*", "audio/*", "video/*"},
                    (view, payload) -> {
                        ClipData clip = payload.getClip();
                        if (clip == null) return payload;
                        StringBuilder textBuf = new StringBuilder();
                        boolean hasUri = false;
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            ClipData.Item item = clip.getItemAt(i);
                            if (item.getUri() != null) {
                                hasUri = true;
                                act.conversations.addAttachmentFromUri(item.getUri(), act.conversations.guessMime(clip, i, item.getUri()));
                            }
                            CharSequence text = item.getText();
                            if (text != null && text.length() > 0) {
                                if (textBuf.length() > 0) textBuf.append('\n');
                                textBuf.append(text);
                            }
                        }
                        if (hasUri) act.conversations.refreshAttachRow();
                        if (textBuf.length() > 0) {
                            int start = Math.max(act.chatInput.getSelectionStart(), 0);
                            int end = Math.max(act.chatInput.getSelectionEnd(), 0);
                            act.chatInput.getText().replace(
                                    Math.min(start, end), Math.max(start, end), textBuf);
                        }
                        return null;
                    });
        }
        // The buttons right of the text.
        LinearLayout buttonRow = new LinearLayout(act);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER_VERTICAL);
        // The bubble: its background lives on a frame around the composer, so the voice
        // wave can lie in it, behind the text, between the buttons (setSpan below).
        FrameLayout composerBubble = new FrameLayout(act);
        GradientDrawable composerBg = new GradientDrawable();
        composerBg.setCornerRadius(act.dp(MainActivity.CHAT_COMPOSER_RADIUS));
        composerBg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
        composerBubble.setBackground(composerBg);
        composerBubble.setClipToOutline(true);
        SketchStyle.outline(composerBubble, 4);
        act.chatVoiceWave = new VoiceWaveView(act);
        act.chatVoiceWave.setColor(act.M3_PRIMARY);
        act.chatVoiceWave.setVisibility(View.GONE);
        composerBubble.addView(act.chatVoiceWave, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        act.chatComposerShell = composerBubble;

        act.chatAttachButton = act.iconBtn(R.drawable.ic_add, () -> act.overflowMenu.showAttachMenu(act.chatAttachButton));
        act.chatAttachButton.setContentDescription("Add to message");
        act.conversations.refreshAttachButton();
        act.chatAttachButton.setLayoutParams(new ViewGroup.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON)));

        act.chatMicDiscardButton = act.iconBtn(R.drawable.ic_delete, () -> {
            act.sendAfterDictation = false;
            act.miniSendAfterDictation = false;
            act.dictation.stopVoiceRecording(false);
        });
        act.applyIconSelected(act.chatMicDiscardButton, false);
        act.chatMicDiscardButton.setContentDescription("Discard dictation");
        act.chatMicDiscardButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams micDiscardLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        micDiscardLp.gravity = Gravity.CENTER_VERTICAL;
        micDiscardLp.rightMargin = act.dp(MainActivity.SPACE_XS);
        buttonRow.addView(act.chatMicDiscardButton, micDiscardLp);

        // Stands in for the mic while the Mac transcribes the recording.
        act.chatMicSpinner = new android.widget.ProgressBar(act);
        act.chatMicSpinner.setIndeterminate(true);
        MainActivity.tintSpinner(act.chatMicSpinner, act.M3_PRIMARY);
        act.chatMicSpinner.setVisibility(View.GONE);
        act.chatMicSpinner.setContentDescription("Transcribing");
        act.chatMicSpinner.setPadding(act.dp(8), act.dp(8), act.dp(8), act.dp(8));
        LinearLayout.LayoutParams micSpinLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        micSpinLp.gravity = Gravity.CENTER_VERTICAL;
        micSpinLp.rightMargin = act.dp(MainActivity.SPACE_XS);
        buttonRow.addView(act.chatMicSpinner, micSpinLp);

        // An aborted dictation (discarded, app left, screen off, failed): transcribe it after all.
        act.chatMicRetryButton = act.iconBtn(R.drawable.ic_replay, act.dictation::retryKept);
        act.chatMicRetryButton.setContentDescription("Transcribe the stopped dictation");
        act.chatMicRetryButton.setOnLongClickListener(v -> {
            act.dictation.showKeptMenu(v);
            return true;
        });
        act.chatMicRetryButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams micRetryLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        micRetryLp.gravity = Gravity.CENTER_VERTICAL;
        micRetryLp.rightMargin = act.dp(MainActivity.SPACE_XS);
        buttonRow.addView(act.chatMicRetryButton, micRetryLp);

        act.chatMicButton = act.iconBtn(R.drawable.ic_mic, act.dictation::toggleVoiceInput);
        act.applyIconSelected(act.chatMicButton, false);
        act.chatMicButton.setContentDescription("Dictate");
        // Long press: which microphone records (this device's, or one the phone lends).
        act.chatMicButton.setOnLongClickListener(v -> {
            act.dictation.showMicMenu(v);
            return true;
        });
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        micLp.gravity = Gravity.CENTER_VERTICAL;
        micLp.rightMargin = act.dp(MainActivity.SPACE_XS);
        buttonRow.addView(act.chatMicButton, micLp);

        act.sendButton = act.iconBtn(R.drawable.ic_send, act.conversations::sendChat);
        act.sendButton.setContentDescription("Send");
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        sendLp.gravity = Gravity.CENTER_VERTICAL;
        buttonRow.addView(act.sendButton, sendLp);

        act.stopButton = act.iconBtn(R.drawable.ic_stop, act.conversations::stopChat);
        act.applyIconSelected(act.stopButton, true);
        act.stopButton.setContentDescription("Stop");
        SketchStyle.outline(act.stopButton, 2);
        act.stopButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(act.dp(COMPOSER_BUTTON), act.dp(COMPOSER_BUTTON));
        stopLp.gravity = Gravity.CENTER_VERTICAL;
        stopLp.leftMargin = act.dp(MainActivity.SPACE_XS);
        buttonRow.addView(act.stopButton, stopLp);

        // A text of several lines goes above the buttons; the field itself never moves house.
        ComposerLayout composer = new ComposerLayout(act, act.chatAttachButton, act.chatInput,
                buttonRow, act.dp(MainActivity.SPACE_XS));
        int composerPad = act.dp(MainActivity.SPACE_LG);
        composer.setPadding(composerPad, composerPad, composerPad, composerPad);
        composer.setMinimumHeight(act.dp(MainActivity.CHAT_COMPOSER_MIN_H));
        composerBubble.addView(composer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        act.chatVoiceWave.setSpan(composer.gap);
        syncSendLook();

        LinearLayout.LayoutParams composerLp = MainActivity.matchWrap();
        composerLp.topMargin = act.dp(2);
        // No extra margins — CHAT_CONTENT_INSET on the column is the sole bottom/side inset.
        body.addView(composerBubble, composerLp);

        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        col.addView(body, bodyLp);

        act.chatContentCol = col;
        act.chatShell = new LinearLayout(act);
        act.chatShell.setOrientation(LinearLayout.HORIZONTAL);
        act.chatShell.setBackgroundColor(0x00000000);
        act.chatResizeHandle = buildChatResizeHandle();
        layoutChatShellChildren();
        root.addView(act.chatShell, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ensureChatScrimOnPanel(root);

        act.chatNewFab = act.iconBtn(R.drawable.ic_chat_add, act.conversations::createNewChat);
        act.chatNewFab.setContentDescription("New chat");
        styleChatHeaderButton(act.chatNewFab);
        FrameLayout.LayoutParams newFabLp = new FrameLayout.LayoutParams(act.dp(44), act.dp(44));
        newFabLp.gravity = Gravity.TOP | Gravity.END;
        newFabLp.topMargin = act.statusBarHeight() + act.dp(MainActivity.SPACE_MD);
        newFabLp.rightMargin = act.dp(CHAT_FAB_INSET + 44 + MainActivity.SPACE_SM);
        root.addView(act.chatNewFab, newFabLp);

        // Opened with a button, closed with one: the swipe and the edge drag alone showed nowhere.
        act.chatCloseFab = act.iconBtn(R.drawable.ic_close, this::animateChatToCollapsed);
        act.chatCloseFab.setContentDescription("Close chat");
        styleChatHeaderButton(act.chatCloseFab);
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(act.dp(44), act.dp(44));
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.topMargin = newFabLp.topMargin;
        closeLp.rightMargin = act.dp(CHAT_FAB_INSET);
        root.addView(act.chatCloseFab, closeLp);

        act.chatMoreFab = act.iconBtn(R.drawable.ic_menu, this::showChatTabsOverlay);
        act.chatMoreFab.setContentDescription("More chats");
        styleChatHeaderButton(act.chatMoreFab);
        FrameLayout.LayoutParams moreFabLp = new FrameLayout.LayoutParams(act.dp(44), act.dp(44));
        moreFabLp.gravity = Gravity.TOP | Gravity.START;
        moreFabLp.topMargin = act.statusBarHeight() + act.dp(MainActivity.SPACE_MD);
        moreFabLp.leftMargin = act.dp(CHAT_FAB_INSET);
        root.addView(act.chatMoreFab, moreFabLp);

        // Which chat this is, between the two buttons; a tap opens what can be done with it.
        act.chatTitle = new TextView(act);
        act.chatTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        act.chatTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        act.chatTitle.setGravity(Gravity.CENTER);
        act.chatTitle.setSingleLine(true);
        act.chatTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        act.chatTitle.setPadding(act.dp(MainActivity.SPACE_XL), 0, act.dp(MainActivity.SPACE_XL), 0);
        act.chatTitle.setOnClickListener(v -> {
            ChatSession c = act.conversations.activeChat();
            if (c != null) act.conversations.showChatMenu(c, v);
        });
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(36));
        titleLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        titleLp.topMargin = act.statusBarHeight() + act.dp(MainActivity.SPACE_MD + 4);
        titleLp.leftMargin = act.dp(CHAT_FAB_INSET + 44 + MainActivity.SPACE_SM);
        titleLp.rightMargin = act.dp(CHAT_FAB_INSET + 2 * (44 + MainActivity.SPACE_SM));
        root.addView(act.chatTitle, titleLp);
        styleChatTitle();
        updateChatTitle();

        buildChatTabsOverlay(root);

        chatOuterEdgeDrag = new View(act);
        chatOuterEdgeDragLp = new FrameLayout.LayoutParams(
                act.dp(CHAT_EDGE_DRAG_W), ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(chatOuterEdgeDrag, chatOuterEdgeDragLp);
        attachChatSlideDrag(chatOuterEdgeDrag);

        // Tabs switcher opens via rightward swipe anywhere in the chat panel
        // (see buildChat onIntercept). Keep a no-op reference for layout helpers.
        chatTabsEdgeAffordance = null;
        chatTabsEdgeAffordanceLp = null;

        layoutChatOverlayViews();
        setupExplorerDrop(root);

        return root;
    }

    /**
     * Explorer rows dropped onto the chat (anywhere on the panel: the conversation, the
     * composer) join the next message as references to those files and folders. While a row
     * is being dragged, the open chat shows a faint frame to say it takes it.
     */
    private void setupExplorerDrop(FrameLayout root) {
        View.OnDragListener drop = (v, e) -> {
            Object local = e.getLocalState();
            if (!(local instanceof FolderExplorerView.ExplorerDrag)) return false;
            switch (e.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_STARTED:
                    if (!act.chatCollapsed && root.getForeground() == null) {
                        GradientDrawable frame = new GradientDrawable();
                        frame.setCornerRadius(act.dp(16));
                        frame.setColor((act.M3_PRIMARY & 0x00FFFFFF) | 0x14000000);
                        frame.setStroke(act.dp(2), act.M3_PRIMARY);
                        root.setForeground(frame);
                    }
                    return true;
                case android.view.DragEvent.ACTION_DROP: {
                    FolderExplorerView.ExplorerDrag d = (FolderExplorerView.ExplorerDrag) local;
                    act.conversations.attachWorkspaceFile(d.path, "", d.isDir);
                    return true;
                }
                case android.view.DragEvent.ACTION_DRAG_ENDED:
                    root.setForeground(null);
                    return true;
                default:
                    return true;
            }
        };
        // The conversation and the input take drops of their own (text); these go to the chat.
        root.setOnDragListener(drop);
        if (act.chatWeb != null) act.chatWeb.setOnDragListener(drop);
        if (act.chatInput != null) act.chatInput.setOnDragListener(drop);
    }

    private void buildChatTabsOverlay(FrameLayout root) {
        chatTabsOverlay = new FrameLayout(act) {
            private float dismissStartX;
            private float dismissStartY;
            private float dismissFromX;
            private boolean dismissIntercepting;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (!chatTabsOpen) return false;
                final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dismissStartX = ev.getRawX();
                        dismissStartY = ev.getRawY();
                        // Caught while it still slides: it stops under the finger.
                        if (chatTabsAnim != null) chatTabsAnim.cancel();
                        dismissFromX = act.chatTabsDrawer != null ? act.chatTabsDrawer.getTranslationX() : 0f;
                        dismissIntercepting = false;
                        trackDrawer(ev, true);
                        return false;
                    case MotionEvent.ACTION_MOVE: {
                        trackDrawer(ev, false);
                        float dx = ev.getRawX() - dismissStartX;
                        float dy = ev.getRawY() - dismissStartY;
                        if (dx < -slop && Math.abs(dx) > Math.abs(dy)) {
                            dismissIntercepting = true;
                            dismissStartX -= slop;
                            setDrawerX(dismissFromX + ev.getRawX() - dismissStartX);
                            return true;
                        }
                        return false;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        // Caught and let go without a drag: it goes on to where it was going.
                        if (!dismissIntercepting && dismissFromX < -0.5f) settleDrawer(true, 0f);
                        return dismissIntercepting;
                    default:
                        return dismissIntercepting;
                }
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (!chatTabsOpen || act.chatTabsDrawer == null) return super.onTouchEvent(ev);
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_MOVE:
                        trackDrawer(ev, false);
                        setDrawerX(dismissFromX + ev.getRawX() - dismissStartX);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dismissIntercepting = false;
                        releaseDrawer(ev);
                        return true;
                    default:
                        return true;
                }
            }
        };
        chatTabsOverlay.setVisibility(View.GONE);
        chatTabsOverlay.setClickable(true);
        // Above the All/New chat FABs (those use elevation for drop shadow).
        SketchStyle.elevate(chatTabsOverlay, 16);
        chatTabsOverlay.setTranslationZ(act.dp(8));

        chatTabsScrim = new View(act);
        chatTabsScrim.setBackgroundColor(0x80000000);
        chatTabsScrim.setOnClickListener(v -> hideChatTabsOverlay());
        chatTabsOverlay.addView(chatTabsScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        act.chatTabsDrawer = new LinearLayout(act);
        act.chatTabsDrawer.setOrientation(LinearLayout.VERTICAL);
        act.chatTabsDrawer.setBackgroundColor(act.M3_SURFACE_CONTAINER | 0xFF000000);
        act.chatTabsDrawer.setPadding(act.dp(MainActivity.SPACE_XL), act.statusBarHeight() + act.dp(MainActivity.SPACE_XL),
                act.dp(MainActivity.SPACE_XL), 0);
        act.chatTabsDrawer.setClickable(true);

        act.chatTabsDrawerTitle = new TextView(act);
        act.chatTabsDrawerTitle.setText("Chats");
        act.chatTabsDrawerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        HeadlineFont.apply(act.chatTabsDrawerTitle);
        act.chatTabsDrawerTitle.setTextColor(act.M3_ON_SURFACE);
        act.chatTabsDrawerTitle.setPadding(act.dp(MainActivity.SPACE_SM), 0, 0, act.dp(MainActivity.SPACE_LG));
        act.chatTabsDrawer.addView(act.chatTabsDrawerTitle, MainActivity.matchWrap());

        // Search: filters the chats below by title and by anything said in them.
        chatSearchInput = new EditText(act);
        chatSearchInput.setHint("Search chats");
        chatSearchInput.setSingleLine(true);
        chatSearchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        chatSearchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        chatSearchInput.setPadding(act.dp(14), act.dp(10), act.dp(14), act.dp(10));
        chatSearchInput.setCompoundDrawablePadding(act.dp(8));
        styleChatSearch();
        chatSearchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence q, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence q, int a, int b, int c) {}
            @Override
            public void afterTextChanged(android.text.Editable q) {
                // Long chats make every keystroke a full-text scan: wait for a pause.
                chatSearchInput.removeCallbacks(applyChatSearch);
                chatSearchInput.postDelayed(applyChatSearch, 120);
            }
        });
        chatSearchInput.setOnEditorActionListener((v, actionId, ev) -> {
            chatSearchInput.removeCallbacks(applyChatSearch);
            applyChatSearch.run();
            act.hideSoftKeyboard();
            return true;
        });
        LinearLayout.LayoutParams searchLp = MainActivity.matchWrap();
        searchLp.bottomMargin = act.dp(MainActivity.SPACE_MD);
        act.chatTabsDrawer.addView(chatSearchInput, searchLp);

        ScrollView tabsScroll = new ScrollView(act);
        tabsScroll.setVerticalScrollBarEnabled(false);
        tabsScroll.setVerticalFadingEdgeEnabled(true);
        tabsScroll.setFadingEdgeLength(act.dp(16));
        // The last chat scrolls clear of the screen's rounded edge.
        act.chatTabsRow.setPadding(0, 0, 0, act.dp(24));
        tabsScroll.addView(act.chatTabsRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        act.chatTabsDrawer.addView(tabsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                chatTabsDrawerWidth(), ViewGroup.LayoutParams.MATCH_PARENT);
        drawerLp.gravity = Gravity.START;
        chatTabsOverlay.addView(act.chatTabsDrawer, drawerLp);

        root.addView(chatTabsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** The search field in the chats drawer. */
    private EditText chatSearchInput;

    private final Runnable applyChatSearch = this::applyChatSearchNow;

    private void applyChatSearchNow() {
        if (chatSearchInput == null) return;
        act.conversations.setChatSearch(chatSearchInput.getText().toString());
    }

    /** Search field colours follow the theme, which can change while the drawer exists. */
    void styleChatSearch() {
        if (chatSearchInput == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(22));
        bg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
        chatSearchInput.setBackground(bg);
        chatSearchInput.setTextColor(act.M3_ON_SURFACE);
        chatSearchInput.setHintTextColor(act.M3_ON_SURFACE_VARIANT);
        Drawable icon = act.getDrawable(R.drawable.ic_search);
        if (icon != null) {
            icon = icon.mutate();
            icon.setBounds(0, 0, act.dp(18), act.dp(18));
            icon.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
        }
        chatSearchInput.setCompoundDrawables(icon, null, null, null);
    }

    /** Closing the drawer forgets the search, so it opens on every chat next time. */
    private void clearChatSearch() {
        if (chatSearchInput == null) return;
        chatSearchInput.removeCallbacks(applyChatSearch);
        if (chatSearchInput.hasFocus()) {
            act.hideSoftKeyboard();
            chatSearchInput.clearFocus();
        }
        if (chatSearchInput.length() > 0) chatSearchInput.setText("");
        act.conversations.setChatSearch("");
    }

    void layoutChatOverlayViews() {
        if (chatOuterEdgeDragLp != null && chatOuterEdgeDrag != null) {
            chatOuterEdgeDragLp.gravity = act.chatOnLeft ? Gravity.START : Gravity.END;
            chatOuterEdgeDrag.setLayoutParams(chatOuterEdgeDragLp);
        }
        if (chatTabsEdgeAffordanceLp != null && chatTabsEdgeAffordance != null) {
            chatTabsEdgeAffordanceLp.gravity = Gravity.START;
            chatTabsEdgeAffordance.setLayoutParams(chatTabsEdgeAffordanceLp);
        }
        if (act.explorerEdgeDragLp != null && act.explorerEdgeDrag != null) {
            act.explorerEdgeDragLp.gravity = act.explorerOnLeft ? Gravity.START : Gravity.END;
            act.explorerEdgeDrag.setLayoutParams(act.explorerEdgeDragLp);
        }
        // Bottom → top: shell, edge drags, FABs, then chats drawer above the FABs.
        // The editor is not here: an open file sits under the top bar, below every panel.
        if (act.explorerPanel != null) act.explorerPanel.bringToFront();
        if (act.explorerEdgeDrag != null) act.explorerEdgeDrag.bringToFront();
        if (act.chatShell != null) act.chatShell.bringToFront();
        if (chatOuterEdgeDrag != null) chatOuterEdgeDrag.bringToFront();
        if (chatTabsEdgeAffordance != null) chatTabsEdgeAffordance.bringToFront();
        if (act.chatMoreFab != null) act.chatMoreFab.bringToFront();
        if (act.chatNewFab != null) act.chatNewFab.bringToFront();
        if (act.chatCloseFab != null) act.chatCloseFab.bringToFront();
        if (act.chatTitle != null) act.chatTitle.bringToFront();
        // Drawer/scrim must cover the All Chats button (elevation alone is not enough
        // if something else later brings the FAB forward).
        if (chatTabsOverlay != null) chatTabsOverlay.bringToFront();
        if (act.chatResizeHandle != null) act.chatResizeHandle.bringToFront();
        if (act.optionsOverlay != null) act.optionsOverlay.bringToFront();
    }

    private void ensureChatCanvasFab() {
        if (act.rootLayout == null) return;
        if (act.chatCanvasFab == null) {
            act.chatCanvasFab = act.iconBtn(R.drawable.ic_chat, () -> {
                if (act.chatCollapsed) animateChatToExpanded(chatPanelWidth());
            });
            act.applyIconSelected(act.chatCanvasFab, true);
            act.chatCanvasFab.setContentDescription("Open chat");
            SketchStyle.elevate(act.chatCanvasFab, 12, CHAT_FAB_SHADOW_DP);
            chatCanvasFabLp = new FrameLayout.LayoutParams(act.dp(CHAT_TOGGLE_SIZE), act.dp(CHAT_TOGGLE_SIZE));
        }
        positionChatCanvasFab();
        if (act.chatCanvasFab.getParent() == null) {
            act.rootLayout.addView(act.chatCanvasFab, chatCanvasFabLp);
        } else {
            act.chatCanvasFab.setLayoutParams(chatCanvasFabLp);
        }
        updateChatCanvasFabVisibility();
        refreshChatRunBanner();
    }

    private void positionChatCanvasFab() {
        if (chatCanvasFabLp == null) return;
        chatCanvasFabLp.gravity = Gravity.CENTER_VERTICAL
                | (act.chatOnLeft ? Gravity.START : Gravity.END);
        chatCanvasFabLp.leftMargin = act.chatOnLeft ? act.dp(MainActivity.SPACE_LG) : 0;
        chatCanvasFabLp.rightMargin = act.chatOnLeft ? 0 : act.dp(MainActivity.SPACE_LG);
        chatCanvasFabLp.topMargin = 0;
        chatCanvasFabLp.bottomMargin = 0;
    }

    private void updateChatCanvasFabVisibility() {
        if (act.chatCanvasFab != null) {
            // On a phone it lies behind the library: gone, so nothing finds a button no one sees.
            boolean show = act.chatCollapsed && act.aiEnabled
                    && !(act.compactScreen() && act.projects != null && act.projects.libraryOpen());
            act.chatCanvasFab.setVisibility(show ? View.VISIBLE : View.GONE);
            // A swipe faded it out while the chat followed the fingers: fade it back.
            if (show && act.chatCanvasFab.getAlpha() < 1f) {
                act.chatCanvasFab.animate().cancel();
                act.chatCanvasFab.animate().alpha(1f).setDuration(Motion.ENTER_MS).start();
            }
        }
    }

    /** The open chat's name at the top; nothing for a chat that has none yet. */
    void updateChatTitle() {
        if (act.chatTitle == null) return;
        ChatSession c = act.conversations.activeChat();
        String t = c == null || c.title == null ? "" : c.title.trim();
        boolean named = !t.isEmpty() && !"Chat".equals(t) && !"New chat".equals(t);
        act.chatTitle.setText(named ? t : "");
        act.chatTitle.setVisibility(named ? View.VISIBLE : View.GONE);
    }

    void styleChatTitle() {
        if (act.chatTitle == null) return;
        act.chatTitle.setTextColor(act.M3_ON_SURFACE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(999));
        bg.setColor(0x00000000);
        act.chatTitle.setBackground(act.withHoverRipple(bg, false));
    }

    /**
     * Send stands out only when there is something to send, as a sign of whether a tap does
     * anything; during a dictation it always does (it sends what was said).
     */
    void syncSendLook() {
        if (act.sendButton == null || act.chatInput == null) return;
        boolean ready = act.chatInput.getText().toString().trim().length() > 0
                || !act.pendingAttachments.isEmpty() || act.dictation.chatDictating();
        if (Boolean.valueOf(ready).equals(sendLook)) return;
        boolean first = sendLook == null;
        sendLook = ready;
        SketchStyle.flatten(act.sendButton);
        act.applyIconSelected(act.sendButton, ready);
        if (ready) SketchStyle.outline(act.sendButton, 2);
        if (!first && ready) Motion.pop(act.sendButton);
    }

    /** What the send button shows now; null: to be painted again (a new theme). */
    private Boolean sendLook;

    void repaintSend() {
        sendLook = null;
        syncSendLook();
    }

    private void setChatResizeHandleVisible(boolean visible) {
        if (act.chatResizeHandle == null) return;
        act.chatResizeHandle.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        if (chatResizeGrip != null) {
            chatResizeGrip.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        }
    }

    /** True only when the panel is fully open (not mid-slide / collapsing). */
    private boolean isChatFullyExpanded() {
        if (act.chatCollapsed || act.chatPanel == null || chatPanelDragging) return false;
        return Math.abs(act.chatPanel.getTranslationX()) < 0.5f;
    }

    /**
     * Resize pill: visible only while fully expanded (or actively resizing).
     * Never revealed by WebView scroll / casual chat touches.
     */
    void syncChatResizeHandleVisibility() {
        boolean show = !act.compactScreen() && (act.chatResizing || isChatFullyExpanded());
        setChatResizeHandleVisible(show);
        if (show) positionChatResizeHandle();
    }

    /**
     * The All chats drawer never outgrows the chat it sits in: at most its usual
     * width, and at most most of the panel so a strip of scrim stays tappable.
     */
    private int chatTabsDrawerWidth() {
        int w = act.dp(CHAT_TABS_DRAWER_W);
        int panel = act.chatPanelLp != null && act.chatPanelLp.width > 0 ? chatPanelWidth() : w;
        return Math.max(act.dp(160), Math.min(w, Math.round(panel * 0.85f)));
    }

    private void showChatTabsOverlay() {
        if (!prepareDrawer()) return;
        settleDrawer(true, 0f);
    }

    /** The drawer with one chat's name open for editing (Conversations#beginRename). */
    void showForRename() {
        if (chatTabsOpen) act.conversations.refreshChatTabs();
        else showChatTabsOverlay();
    }

    /** Builds the chats drawer's list and puts the drawer just outside the panel, ready to come in. */
    private boolean prepareDrawer() {
        if (chatTabsOverlay == null || act.chatTabsDrawer == null || act.chatCollapsed) return false;
        if (chatTabsAnim != null) chatTabsAnim.cancel();
        boolean showing = chatTabsOverlay.getVisibility() == View.VISIBLE;
        ViewGroup.LayoutParams dlp = act.chatTabsDrawer.getLayoutParams();
        if (dlp != null && dlp.width != chatTabsDrawerWidth()) {
            dlp.width = chatTabsDrawerWidth();
            act.chatTabsDrawer.setLayoutParams(dlp);
        }
        act.hideSoftKeyboard();
        act.conversations.refreshChatTabs();
        chatTabsOverlay.setVisibility(View.VISIBLE);
        SketchStyle.elevate(chatTabsOverlay, 16);
        chatTabsOverlay.setTranslationZ(act.dp(8));
        chatTabsOverlay.bringToFront();
        if (act.chatResizeHandle != null) act.chatResizeHandle.bringToFront();
        if (!showing) setDrawerX(-chatTabsDrawerWidth());
        return true;
    }

    /** Where the drawer is: {@code -width} is out, 0 fully in; the chat darkens as it comes. */
    private void setDrawerX(float x) {
        float out = -chatTabsDrawerWidth();
        x = Math.max(out, Math.min(0f, x));
        act.chatTabsDrawer.setTranslationX(x);
        chatTabsScrim.setAlpha(1f - x / out);
    }

    /** The drawer goes all the way in or out, from where it is, at the finger's speed (px/s). */
    private void settleDrawer(boolean open, float velocity) {
        chatTabsOpen = open;
        if (!open) clearChatSearch();
        if (chatTabsAnim != null) chatTabsAnim.cancel();
        chatTabsAnim = Motion.settle(act.chatTabsDrawer.getTranslationX(),
                open ? 0f : -chatTabsDrawerWidth(), velocity, this::setDrawerX);
        chatTabsAnim.addListener(new AnimatorListenerAdapter() {
            private boolean caught;

            @Override
            public void onAnimationCancel(Animator animation) {
                caught = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (caught) return;
                setDrawerX(open ? 0f : -chatTabsDrawerWidth());
                if (!open) chatTabsOverlay.setVisibility(View.GONE);
            }
        });
        chatTabsAnim.start();
    }

    private VelocityTracker drawerVelocity;
    private float drawerDownX;

    /** Notes a drag's movement; screen positions, as the drawer moves under the finger. */
    private void trackDrawer(MotionEvent ev, boolean start) {
        if (start || drawerVelocity == null) {
            if (drawerVelocity != null) drawerVelocity.recycle();
            drawerVelocity = VelocityTracker.obtain();
            drawerDownX = ev.getRawX();
        }
        drawerVelocity.addMovement(ev);
    }

    /** The finger is off the drawer: a flick decides, else which half it is in. */
    private void releaseDrawer(MotionEvent ev) {
        float vx = 0f;
        if (drawerVelocity != null) {
            drawerVelocity.addMovement(ev);
            drawerVelocity.computeCurrentVelocity(1000);
            vx = drawerVelocity.getXVelocity();
            drawerVelocity.recycle();
            drawerVelocity = null;
        }
        // A quick swipe counts by its whole way too: the tracker says 0 when the finger's last
        // movement is a moment old, as it is while the list is still being built.
        float way = ev.getRawX() - drawerDownX;
        long took = Math.max(1, ev.getEventTime() - ev.getDownTime());
        if (vx == 0f && took < 400 && Math.abs(way) > act.dp(48)) vx = way * 1000f / took;
        boolean flick = Math.abs(vx) > 250f * act.getResources().getDisplayMetrics().density;
        boolean open = flick ? vx > 0f : act.chatTabsDrawer.getTranslationX() > -chatTabsDrawerWidth() / 2f;
        settleDrawer(open, flick ? vx : 0f);
    }

    /** Back: closes the chats drawer when it is open. */
    boolean backFromChatTabs() {
        if (!chatTabsOpen) return false;
        if (act.conversations.cancelRename()) return true;
        hideChatTabsOverlay();
        return true;
    }

    void hideChatTabsOverlay() {
        if (chatTabsOverlay == null || act.chatTabsDrawer == null) return;
        act.conversations.cancelRename();
        if (chatTabsOverlay.getVisibility() != View.VISIBLE) {
            chatTabsOpen = false;
            return;
        }
        settleDrawer(false, 0f);
    }

    /**
     * A link tapped in a conversation never loads inside the chat (that turned the chat into
     * a browser with no way back): it goes to the browser, or whichever app takes it. Only
     * the chat's own page loads here.
     */
    static boolean leaveChatPage(WebView view, android.webkit.WebResourceRequest request) {
        android.net.Uri uri = request != null ? request.getUrl() : null;
        if (uri == null) return true;
        String url = uri.toString();
        if (url.startsWith("file:///android_asset/chat/")) return false;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (request.isForMainFrame() && (scheme.equals("http") || scheme.equals("https")
                || scheme.equals("mailto") || scheme.equals("tel"))) {
            try {
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW, uri);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                view.getContext().startActivity(i);
            } catch (Exception e) {
                android.content.Context ctx = view.getContext();
                if (ctx instanceof MainActivity) {
                    ((MainActivity) ctx).snackbar("No app to open this link", false);
                } else {
                    // The assistant's popup over another app has no snackbar of its own.
                    android.widget.Toast.makeText(ctx, "No app to open this link", // theme-ok: popup over another app
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        }
        return true;
    }

    private void attachChatSlideDrag(View dragRegion) {
        final int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        dragRegion.setOnTouchListener((v, event) -> {
            if (act.chatPanel == null || act.chatResizing) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (act.chatSlideAnim != null) act.chatSlideAnim.cancel();
                    if (act.chatVelocityTracker != null) act.chatVelocityTracker.recycle();
                    act.chatVelocityTracker = VelocityTracker.obtain();
                    act.chatVelocityTracker.addMovement(event);
                    chatPanelDragStartRawX = event.getRawX();
                    chatPanelDragStartRawY = event.getRawY();
                    chatSlideStartRawX = event.getRawX();
                    chatSlideStartTx = act.chatPanel.getTranslationX();
                    chatPanelDragging = false;
                    if (chatTabsOpen) hideChatTabsOverlay();
                    try {
                        v.requestUnbufferedDispatch(event);
                    } catch (Throwable ignored) {
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (act.chatVelocityTracker != null) act.chatVelocityTracker.addMovement(event);
                    float dx = event.getRawX() - chatPanelDragStartRawX;
                    float dy = event.getRawY() - chatPanelDragStartRawY;
                    if (!chatPanelDragging) {
                        if (Math.abs(dx) < slop && Math.abs(dy) < slop) return true;
                        if (Math.abs(dx) <= Math.abs(dy) * MainActivity.PANEL_SWIPE_RATIO) return true;
                        chatPanelDragging = true;
                        setChatResizeHandleVisible(false);
                    }
                    float next = chatSlideStartTx + (event.getRawX() - chatSlideStartRawX);
                    setChatTranslation(next);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    float vx = 0f;
                    if (act.chatVelocityTracker != null) {
                        act.chatVelocityTracker.addMovement(event);
                        act.chatVelocityTracker.computeCurrentVelocity(1000);
                        vx = act.chatVelocityTracker.getXVelocity();
                        act.chatVelocityTracker.recycle();
                        act.chatVelocityTracker = null;
                    }
                    // Also when a finger only caught the panel on its way and let go again.
                    float rest = act.chatCollapsed ? chatClosedTranslation() : 0f;
                    if (chatPanelDragging || Math.abs(act.chatPanel.getTranslationX() - rest) > 0.5f) {
                        snapChatFromGesture(vx);
                    }
                    chatPanelDragging = false;
                    syncChatResizeHandleVisibility();
                    return true;
                }
                default:
                    return false;
            }
        });
    }

    private void attachChatWebHorizontalDrag(WebView web) {
        final int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        web.setOnTouchListener((v, event) -> {
            if (act.chatPanel == null || act.chatCollapsed || act.chatResizing) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    chatPanelDragStartRawX = event.getRawX();
                    chatPanelDragStartRawY = event.getRawY();
                    chatSlideStartRawX = event.getRawX();
                    chatSlideStartTx = act.chatPanel.getTranslationX();
                    chatPanelDragging = false;
                    act.chatWebTouchScrollXState = 0;
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - chatPanelDragStartRawX;
                    float dy = event.getRawY() - chatPanelDragStartRawY;
                    if (!chatPanelDragging) {
                        if (Math.abs(dx) < slop && Math.abs(dy) < slop) return false;
                        // Vertical scroll / text selection — leave to WebView.
                        if (Math.abs(dx) <= Math.abs(dy) * MainActivity.PANEL_SWIPE_RATIO) return false;
                        // Rightward from the main chat area opens the switcher (panel
                        // intercept). Only steal for panel-close when:
                        //  - chat on left + leftward, or
                        //  - chat on right + rightward outside the inner third.
                        boolean towardClose = act.chatOnLeft ? dx < 0f : dx > 0f;
                        if (!towardClose) return false;
                        if (!inChatCloseZone(chatPanelDragStartRawX)) {
                            return false; // let switcher intercept handle it
                        }
                        int hDir = dx > 0f ? -1 : 1;
                        int scrollState = act.chatWebTouchScrollXState;
                        // Wide content — never steal; let the page scroll horizontally.
                        if (scrollState == 2 || web.canScrollHorizontally(hDir)) {
                            return false;
                        }
                        // Brief wait so the JS touchstart bridge can report scrollability.
                        if (scrollState == 0 && Math.abs(dx) < slop * 3) {
                            return false;
                        }
                        beginChatWebPanelCloseDrag(web, event);
                    } else if (act.chatVelocityTracker != null) {
                        act.chatVelocityTracker.addMovement(event);
                    }
                    setChatTranslation(chatSlideStartTx + (event.getRawX() - chatSlideStartRawX));
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (!chatPanelDragging) return false;
                    float vx = 0f;
                    if (act.chatVelocityTracker != null) {
                        act.chatVelocityTracker.addMovement(event);
                        act.chatVelocityTracker.computeCurrentVelocity(1000);
                        vx = act.chatVelocityTracker.getXVelocity();
                        act.chatVelocityTracker.recycle();
                        act.chatVelocityTracker = null;
                    }
                    snapChatFromGesture(vx);
                    endChatWebPanelCloseDrag();
                    syncChatResizeHandleVisibility();
                    return true;
                }
                default:
                    return false;
            }
        });
    }

    /** Take over the gesture for panel close: cancel WebView selection/scroll, block further selects. */
    private void beginChatWebPanelCloseDrag(WebView web, MotionEvent event) {
        chatPanelDragging = true;
        setChatResizeHandleVisible(false);
        if (act.chatSlideAnim != null) act.chatSlideAnim.cancel();
        if (act.chatVelocityTracker != null) act.chatVelocityTracker.recycle();
        act.chatVelocityTracker = VelocityTracker.obtain();
        act.chatVelocityTracker.addMovement(event);

        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        try {
            web.onTouchEvent(cancel);
        } catch (Throwable ignored) {
        } finally {
            cancel.recycle();
        }
        act.conversations.evalChatJs(
                "try{"
                        + "if(window.getSelection)window.getSelection().removeAllRanges();"
                        + "document.documentElement.style.webkitUserSelect='none';"
                        + "document.body.style.webkitUserSelect='none';"
                        + "document.documentElement.style.userSelect='none';"
                        + "document.body.style.userSelect='none';"
                        + "}catch(e){}");
    }

    private void endChatWebPanelCloseDrag() {
        chatPanelDragging = false;
        act.chatWebTouchScrollXState = 0;
        act.conversations.evalChatJs(
                "try{"
                        + "document.documentElement.style.webkitUserSelect='';"
                        + "document.body.style.webkitUserSelect='';"
                        + "document.documentElement.style.userSelect='';"
                        + "document.body.style.userSelect='';"
                        + "}catch(e){}");
    }

    private void applyChatPanelWidth(int w) {
        act.chatPanelWidthPx = clampChatWidth(w);
        if (act.chatPanelLp != null && act.chatPanel != null) {
            act.chatPanel.setScaleX(1f);
            act.chatPanelLp.width = act.chatPanelWidthPx;
            act.chatPanel.setLayoutParams(act.chatPanelLp);
        }
        if (act.chatCollapsed && act.chatPanel != null) {
            act.chatPanel.setTranslationX(chatClosedTranslation());
        }
        positionChatResizeHandle();
        syncChatResizeHandleVisibility();
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    private void layoutChatShellChildren() {
        if (act.chatShell == null || act.chatContentCol == null) return;
        act.chatShell.removeAllViews();
        act.chatShell.addView(act.chatContentCol, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (act.chatPanel != null) {
            ensureChatScrimOnPanel(act.chatPanel);
        }
        positionChatResizeHandle();
        layoutChatOverlayViews();
    }

    private void ensureChatScrimOnPanel(FrameLayout panel) {
        if (panel == null) return;
        if (chatScrim == null) {
            chatScrim = new View(act);
            chatScrim.setClickable(false);
            chatScrim.setFocusable(false);
        }
        if (chatScrim.getParent() instanceof ViewGroup) {
            ((ViewGroup) chatScrim.getParent()).removeView(chatScrim);
        }
        panel.addView(chatScrim, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        refreshChatScrim();
    }

    private void refreshChatScrim() {
        refreshChatPanelBackground();
    }

    /** Solid chat chrome with canvas-facing corners rounded to match bubble radius. */
    void refreshChatPanelBackground() {
        float r = act.compactScreen() ? 0f : act.dp(MainActivity.CHAT_BG_CORNER);
        float[] radii = chatCornerRadii(r);
        GradientDrawable g = new GradientDrawable();
        g.setColor(act.M3_SURFACE_CONTAINER);
        g.setCornerRadii(radii);
        if (!act.compactScreen()) SketchStyle.border(g, act.getResources().getDisplayMetrics().density);
        if (chatScrim != null) {
            chatScrim.setBackground(g);
        }
        if (act.chatPanel != null) {
            act.chatPanel.setElevation(0f);
            // Keep panel itself transparent; scrim paints the rounded fill.
            act.chatPanel.setBackgroundColor(0x00000000);
            applyChatPanelClip(act.chatPanel);
        }
    }

    private float[] chatCornerRadii(float r) {
        return act.chatOnLeft
                ? new float[]{0, 0, r, r, r, r, 0, 0}
                : new float[]{r, r, 0, 0, 0, 0, r, r};
    }

    /** Clip message content to the rounded shell; keep panel itself unclipped so overlays stay hittable. */
    private void applyChatPanelClip(FrameLayout panel) {
        if (panel != null) {
            panel.setClipToOutline(false);
            panel.setClipChildren(false);
            panel.setClipToPadding(false);
        }
        View clipTarget = act.chatContentCol != null ? act.chatContentCol : act.chatShell;
        if (clipTarget == null) return;
        clipTarget.setClipToOutline(true);
        if (clipTarget instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) clipTarget;
            vg.setClipChildren(true);
            vg.setClipToPadding(true);
        }
        clipTarget.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) return;
                float r = act.compactScreen() ? 0f : act.dp(MainActivity.CHAT_BG_CORNER);
                Path path = new Path();
                path.addRoundRect(0, 0, w, h, chatCornerRadii(r), Path.Direction.CW);
                outline.setPath(path);
            }
        });
        clipTarget.invalidateOutline();
    }

    /**
     * Handle lives on {@link MainActivity#rootLayout} (not inside the chat panel) so the part that
     * sticks out onto the canvas still receives touches — children outside a parent
     * are not hittable.
     */
    void positionChatResizeHandle() {
        if (act.rootLayout == null || act.chatResizeHandle == null) return;
        if (act.chatCollapsed || act.chatPanel == null) {
            setChatResizeHandleVisible(false);
            return;
        }
        int hw = act.dp(MainActivity.CHAT_RESIZE_HANDLE_W);
        int hh = act.dp(MainActivity.CHAT_RESIZE_HANDLE_H);
        int rootW = act.rootLayout.getWidth();
        int rootH = act.rootLayout.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            act.rootLayout.post(this::positionChatResizeHandle);
            return;
        }
        int chatW = chatPanelWidth();
        float tx = act.chatPanel.getTranslationX();
        // Canvas-facing edge of the chat in root coordinates.
        int edgeX = act.chatOnLeft
                ? Math.round(chatW + tx)
                : Math.round(rootW - chatW + tx);
        int left = edgeX - hw / 2;
        left = Math.max(0, Math.min(left, rootW - hw));
        int top = Math.max(0, (rootH - hh) / 2);

        if (chatResizeHandleLp == null) {
            chatResizeHandleLp = new FrameLayout.LayoutParams(hw, hh);
        }
        chatResizeHandleLp.width = hw;
        chatResizeHandleLp.height = hh;
        chatResizeHandleLp.gravity = Gravity.TOP | Gravity.START;
        chatResizeHandleLp.leftMargin = left;
        chatResizeHandleLp.topMargin = top;
        chatResizeHandleLp.rightMargin = 0;
        chatResizeHandleLp.bottomMargin = 0;

        if (act.chatResizeHandle.getParent() != act.rootLayout) {
            if (act.chatResizeHandle.getParent() instanceof ViewGroup) {
                ((ViewGroup) act.chatResizeHandle.getParent()).removeView(act.chatResizeHandle);
            }
            act.rootLayout.addView(act.chatResizeHandle, chatResizeHandleLp);
        } else {
            act.chatResizeHandle.setLayoutParams(chatResizeHandleLp);
        }
        if (chatResizeGrip != null) {
            FrameLayout.LayoutParams gripLp = (FrameLayout.LayoutParams) chatResizeGrip.getLayoutParams();
            if (gripLp == null) {
                gripLp = new FrameLayout.LayoutParams(act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            }
            gripLp.width = act.dp(MainActivity.CHAT_RESIZE_PILL_W);
            gripLp.height = act.dp(MainActivity.CHAT_RESIZE_PILL_H);
            gripLp.gravity = Gravity.CENTER;
            gripLp.leftMargin = 0;
            gripLp.rightMargin = 0;
            chatResizeGrip.setLayoutParams(gripLp);
        }
        refreshChatHandleLook();
        if (act.chatResizeHandle.getVisibility() == View.VISIBLE) {
            act.chatResizeHandle.bringToFront();
        }
    }

    private void layoutChatResizeHandleOnPanel(FrameLayout panel) {
        // Legacy entry point — handle is positioned on rootLayout now.
        positionChatResizeHandle();
    }

    void refreshChatHandleLook() {
        if (act.chatResizeHandle != null) {
            // Transparent hit target — only the thin pill is painted.
            act.chatResizeHandle.setBackgroundColor(0x00000000);
        }
        if (chatResizeGrip != null) {
            GradientDrawable pill = new GradientDrawable();
            pill.setCornerRadius(act.dp(999));
            pill.setColor(act.M3_ON_SURFACE_VARIANT);
            chatResizeGrip.setBackground(pill);
            FrameLayout.LayoutParams gripLp = (FrameLayout.LayoutParams) chatResizeGrip.getLayoutParams();
            if (gripLp == null) {
                gripLp = new FrameLayout.LayoutParams(act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            }
            gripLp.width = act.dp(MainActivity.CHAT_RESIZE_PILL_W);
            gripLp.height = act.dp(MainActivity.CHAT_RESIZE_PILL_H);
            gripLp.gravity = Gravity.CENTER;
            chatResizeGrip.setLayoutParams(gripLp);
        }
        if (chatScrim != null) {
            refreshChatScrim();
        }
        if (chatResizePlaceholderIcon != null) {
            chatResizePlaceholderIcon.setColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN);
        }
    }

    private FrameLayout buildChatResizePlaceholder() {
        FrameLayout wrap = new FrameLayout(act);
        wrap.setVisibility(View.GONE);
        wrap.setClickable(false);
        wrap.setFocusable(false);
        wrap.setBackgroundColor(0x00000000);

        ImageView icon = new ImageView(act);
        chatResizePlaceholderIcon = icon;
        icon.setImageResource(R.drawable.ic_chat);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN);
        // Icon only — no filled bubble behind it while resizing.
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(act.dp(56), act.dp(56));
        iconLp.gravity = Gravity.CENTER;
        wrap.addView(icon, iconLp);
        return wrap;
    }

    private View buildChatResizeHandle() {
        FrameLayout handle = new FrameLayout(act);
        handle.setClickable(true);
        handle.setFocusable(true);
        handle.setContentDescription("Drag to resize chat");
        handle.setVisibility(View.INVISIBLE);
        handle.setElevation(0f);

        View pill = new View(act);
        chatResizeGrip = pill;
        FrameLayout.LayoutParams gripLp = new FrameLayout.LayoutParams(
                act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
        gripLp.gravity = Gravity.CENTER;
        handle.addView(pill, gripLp);
        refreshChatHandleLook();

        handle.setOnTouchListener((v, event) -> {
            if (act.chatPanel == null || act.chatCollapsed) return false;
            chatResizeLastRawX = event.getRawX();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    chatPanelDragging = false;
                    beginChatResize();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!act.chatResizing) return true;
                    float dx = event.getRawX() - chatResizeStartRawX;
                    int delta = act.chatOnLeft ? Math.round(dx) : Math.round(-dx);
                    updateChatResizePreview(chatResizeStartWidth + delta);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    if (act.chatResizing) {
                        endChatResize();
                    }
                    return true;
                }
                default:
                    return false;
            }
        });
        return handle;
    }

    private void beginChatResize() {
        act.chatResizing = true;
        chatPanelDragging = false;
        chatResizeStartWidth = chatPanelWidth();
        chatResizePendingWidth = chatResizeStartWidth;
        chatResizeStartRawX = chatResizeLastRawX;
        chatRevealSeq++;
        // Keep composer (bottom); swap messages for a centered chat icon.
        if (act.chatWeb != null) act.chatWeb.setVisibility(View.GONE);
        if (act.attachScroll != null) act.attachScroll.setVisibility(View.GONE);
        if (chatResizePlaceholder != null) chatResizePlaceholder.setVisibility(View.VISIBLE);
        setChatResizeHandleVisible(true);
        positionChatResizeHandle();
        if (act.chatResizeHandle != null) act.chatResizeHandle.bringToFront();
    }

    private void endChatResize() {
        act.chatResizing = false;
        applyChatPanelWidth(chatResizePendingWidth);
        if (act.attachScroll != null && act.conversations.attachRowHasContent()) {
            act.attachScroll.setVisibility(View.VISIBLE);
        }
        revealChatWebWhenDrawn();
        if (act.chatPanel != null) act.chatPanel.setScaleX(1f);
        positionChatResizeHandle();
        act.persistence.scheduleSave();
        syncChatResizeHandleVisibility();
        act.updateToolPillPosition();
    }

    /** Counts reveals, so one that was overtaken (another resize began) does nothing. */
    private int chatRevealSeq;

    /**
     * After a resize the conversation was shown at once and, for a moment, still as it was laid
     * out for the old width before it jumped to the new one. Now it comes back unseen behind
     * the resize icon, and the icon only goes once the page has drawn at the new width.
     */
    private void revealChatWebWhenDrawn() {
        final WebView web = act.chatWeb;
        final int seq = ++chatRevealSeq;
        if (web == null) {
            if (chatResizePlaceholder != null) chatResizePlaceholder.setVisibility(View.GONE);
            return;
        }
        // Not quite 0: a fully transparent view may be skipped when drawing.
        web.setAlpha(0.01f);
        web.setVisibility(View.VISIBLE);
        final Runnable show = () -> {
            if (seq != chatRevealSeq) return;
            chatRevealSeq++;
            if (chatResizePlaceholder != null) chatResizePlaceholder.setVisibility(View.GONE);
            web.animate().cancel();
            web.animate().alpha(1f).setDuration(90).start();
        };
        // Posted: the layout pass that gives the page its new width comes first.
        web.post(() -> {
            if (seq != chatRevealSeq) return;
            try {
                web.postVisualStateCallback(seq, new WebView.VisualStateCallback() {
                    @Override
                    public void onComplete(long requestId) {
                        web.postOnAnimation(() -> web.postOnAnimation(show));
                    }
                });
            } catch (Throwable t) {
                show.run();
            }
        });
        // Whatever happens to the callback, the conversation comes back.
        web.postDelayed(show, 600L);
    }

    private void updateChatResizePreview(int pendingWidth) {
        // Wider than fits pushes the explorer/editor; the chat stops only once they
        // are at their minimum.
        act.chatPanelWidthPx = clampChatWidth(pendingWidth);
        act.rebudgetPanelWidths(act.chatPanel);
        chatResizePendingWidth = chatPanelWidth();
        applyChatPanelWidth(chatResizePendingWidth);
        positionChatResizeHandle();
        if (act.chatResizeHandle != null) act.chatResizeHandle.bringToFront();
    }

    private void resetChatResizePreview() {
        chatRevealSeq++;
        if (chatResizePlaceholder != null) chatResizePlaceholder.setVisibility(View.GONE);
        if (act.chatWeb != null) {
            act.chatWeb.animate().cancel();
            act.chatWeb.setAlpha(1f);
            act.chatWeb.setVisibility(View.VISIBLE);
        }
        if (act.attachScroll != null && act.conversations.attachRowHasContent()) {
            act.attachScroll.setVisibility(View.VISIBLE);
        }
        if (act.chatPanel != null) act.chatPanel.setScaleX(1f);
        act.chatResizing = false;
    }

    /** Closed translation hides the panel fully off-screen. */
    float chatClosedTranslation() {
        return act.chatOnLeft ? -chatPanelWidth() : chatPanelWidth();
    }

    private void setChatTranslation(float tx) {
        if (act.chatPanel == null) return;
        float closed = chatClosedTranslation();
        if (act.chatOnLeft) {
            if (tx > 0f) tx = 0f;
            if (tx < closed) tx = closed;
        } else {
            if (tx < 0f) tx = 0f;
            if (tx > closed) tx = closed;
        }
        act.chatPanel.setTranslationX(tx);
        if (Math.abs(tx) > 0.5f) {
            setChatResizeHandleVisible(false);
        }
        positionChatResizeHandle();
        act.updateToolPillPosition();
    }

    /** Whether the screen point lies on the chat's message list. */
    private boolean isOnChatWeb(float rawX, float rawY) {
        WebView web = act.chatWeb;
        if (web == null || web.getWidth() == 0) return false;
        int[] loc = new int[2];
        web.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX < loc[0] + web.getWidth()
                && rawY >= loc[1] && rawY < loc[1] + web.getHeight();
    }

    /**
     * Where a swipe toward the outer edge may slide the chat away. Chat on the left:
     * anywhere (rightward swipes open the switcher instead). Chat on the right, where
     * both go the same way: all but the inner third, which keeps the switcher.
     */
    private boolean inChatCloseZone(float rawX) {
        if (act.chatOnLeft || act.chatPanel == null) return true;
        int[] loc = new int[2];
        act.chatPanel.getLocationOnScreen(loc);
        return rawX - loc[0] >= act.chatPanel.getWidth() / 3f;
    }


    /**
     * While the library (the folder view) is up, the chat rides just above it instead of
     * staying underneath: it opens there as it does over a document.
     */
    void syncChatAboveLibrary() {
        if (act.chatPanel == null) return;
        boolean library = act.allProjectsView != null && act.allProjectsView.getVisibility() == View.VISIBLE;
        float z = library ? act.allProjectsView.getTranslationZ() + act.dp(1) : 0f;
        act.chatPanel.setTranslationZ(z);
        if (act.chatResizeHandle != null) act.chatResizeHandle.setTranslationZ(z);
        updateChatCanvasFabVisibility();
    }

    private void snapChatFromGesture(float velocityX) {
        float closed = chatClosedTranslation();
        float tx = act.chatPanel != null ? act.chatPanel.getTranslationX() : closed;
        float progress; // 0 = open, 1 = closed
        if (Math.abs(closed) < 1f) {
            progress = act.chatCollapsed ? 1f : 0f;
        } else if (act.chatOnLeft) {
            progress = tx / closed; // closed negative
        } else {
            progress = tx / closed;
        }
        float fling = act.chatOnLeft ? -velocityX : velocityX; // positive = toward close
        if (act.panelSnapsClosed(progress, fling, act.chatCollapsed) || !animateChatToExpanded(chatPanelWidth())) {
            // Also when it may not open after all (no computer): back in, button back.
            animateChatToCollapsed();
        }
    }

    void animateChatToCollapsed() {
        animateChatSlide(true);
    }

    /** False when the chat may not open (AI off, no computer); it is left as it was. */
    boolean animateChatToExpanded(int ignoredWidth) {
        if (!act.aiEnabled || !act.computers.requireHost("Chat")) return false;
        act.closeOtherPanelsIfCompact("chat");
        if (ignoredWidth > 0) act.chatPanelWidthPx = clampChatWidth(ignoredWidth);
        animateChatSlide(false);
        return true;
    }

    private void animateChatSlide(boolean collapsedEnd) {
        if (act.chatPanel == null || act.chatPanelLp == null) return;
        if (act.chatSlideAnim != null) act.chatSlideAnim.cancel();
        int oldLeft = act.centerPane != null ? act.centerPane.getPaddingLeft() : 0;
        int oldRight = act.centerPane != null ? act.centerPane.getPaddingRight() : 0;
        ensureChatOverlayLayout();
        if (act.chatContentCol != null) act.chatContentCol.setVisibility(View.VISIBLE);
        if (chatExpandedBody != null) chatExpandedBody.setVisibility(View.VISIBLE);
        act.chatCollapsed = collapsedEnd;
        // Budgets depend on which panels are open.
        act.rebudgetPanelWidths(act.chatPanel);
        act.chatSlideAnim = act.slidePanelTo(
                act.chatPanel, collapsedEnd ? chatClosedTranslation() : 0f,
                this::syncChatResizeHandleVisibility);
        updateChatCanvasFabVisibility();
        if (collapsedEnd) {
            dismissChatTabsOverlayImmediate();
            setChatResizeHandleVisible(false);
        } else {
            syncChatResizeHandleVisibility();
        }
        positionChatResizeHandle();
        act.updateCenterPaneInsets();
        act.persistence.scheduleSave();
    }

    private void ensureChatOverlayLayout() {
        if (act.chatPanel == null || act.chatPanelLp == null) return;
        int w = chatPanelWidth();
        if (act.chatPanelLp.width != w) {
            act.chatPanelLp.width = w;
            act.chatPanel.setLayoutParams(act.chatPanelLp);
        }
        act.chatPanel.setVisibility(View.VISIBLE);
    }

    int chatPanelWidth() {
        if (act.chatPanelWidthPx <= 0) act.chatPanelWidthPx = act.dp(MainActivity.CHAT_PANEL_W);
        return clampChatWidth(act.chatPanelWidthPx);
    }

    private int clampChatWidth(int w) {
        if (act.compactScreen()) return act.screenWidthPx();
        int min = act.dp(MainActivity.CHAT_PANEL_MIN_W);
        int screen = act.getResources().getDisplayMetrics().widthPixels;
        int max = Math.max(min + act.dp(48), Math.round(screen * CHAT_PANEL_MAX_FRAC));
        if (w < min) return min;
        if (w > max) return max;
        return w;
    }

    /**
     * A working agent is marked by a small pulsing dot on the All chats button and on
     * the collapsed-chat button rather than a banner across the top of the chat.
     */
    void refreshChatRunBanner() {
        if (act.chatRunBanner != null) {
            act.chatRunBanner.setVisibility(View.GONE);
            act.chatRunBanner.setOnClickListener(null);
        }
        boolean busy = act.conversations.anyChatStreaming();
        setPulseDot(act.chatMoreFab, busy);
        setPulseDot(act.chatCanvasFab, busy);
    }

    private final java.util.HashMap<View, PulseDotDrawable> pulseDots = new java.util.HashMap<>();
    private final java.util.HashSet<View> pulseDotLayoutHooked = new java.util.HashSet<>();

    private void setPulseDot(View host, boolean on) {
        if (host == null) return;
        PulseDotDrawable d = pulseDots.get(host);
        if (on) {
            if (d == null) {
                d = new PulseDotDrawable();
                pulseDots.put(host, d);
                host.getOverlay().add(d);
            }
            if (pulseDotLayoutHooked.add(host)) {
                host.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> positionPulseDot(v));
            }
            positionPulseDot(host);
            d.invalidateSelf();
        } else if (d != null) {
            d.attached = false;
            d.unscheduleSelf(d.tick);
            host.getOverlay().remove(d);
            pulseDots.remove(host);
        }
    }

    /** Bottom-right, but inside the round button (header buttons clip to their circle). */
    private void positionPulseDot(View host) {
        PulseDotDrawable d = pulseDots.get(host);
        if (d == null || host.getWidth() <= 0 || host.getHeight() <= 0) return;
        int size = act.dp(10);
        int cx = Math.round(host.getWidth() * 0.76f);
        int cy = Math.round(host.getHeight() * 0.76f);
        d.setBounds(cx - size / 2, cy - size / 2, cx - size / 2 + size, cy - size / 2 + size);
    }

    /** Self-animating dot (same breathing rhythm as the chat's activity pulse). */
    private final class PulseDotDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final Runnable tick = this::invalidateSelf;
        boolean attached = true;

        @Override
        public void draw(android.graphics.Canvas c) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            long now = android.os.SystemClock.uptimeMillis();
            float t = (now % 1300L) / 1300f;
            float k = 0.5f - 0.5f * (float) Math.cos(2 * Math.PI * t);
            float r = Math.min(b.width(), b.height()) / 2f;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            // Halo in the surface color keeps the dot legible on the tinted button.
            paint.setColor(act.M3_SURFACE);
            paint.setAlpha(230);
            c.drawCircle(cx, cy, r, paint);
            paint.setColor(act.M3_PRIMARY);
            paint.setAlpha(Math.round(255 * (0.4f + 0.6f * k)));
            c.drawCircle(cx, cy, r * (0.5f + 0.25f * k), paint);
            // ~30 fps is plenty for a breathing dot and keeps the cost negligible.
            if (attached) scheduleSelf(tick, now + 33);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }


    void applyChatSide(boolean left) {
        act.chatOnLeft = left;
        act.explorerOnLeft = !left;
        layoutChatShellChildren();
        if (act.rootLayout == null || act.centerPane == null || act.chatPanel == null) return;
        // removeAllViews drops the settings dialog — keep a handle and put it back on top.
        View opts = act.optionsOverlay;
        if (opts != null && opts.getParent() == act.rootLayout) {
            // Moved, not closed: no exit animation.
            act.openedWindows.remove(opts);
            act.rootLayout.removeView(opts);
        }
        act.rootLayout.removeAllViews();
        act.rootLayout.addView(act.centerPane, act.centerPaneLp);
        if (act.chatPanelLp == null) {
            act.chatPanelLp = new FrameLayout.LayoutParams(
                    chatPanelWidth(), ViewGroup.LayoutParams.MATCH_PARENT);
        }
        act.chatPanelLp.width = chatPanelWidth();
        act.chatPanelLp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        act.chatPanelLp.gravity = left ? Gravity.START : Gravity.END;
        act.chatPanel.setLayoutParams(act.chatPanelLp);
        act.chatPanel.setElevation(0f);
        act.chatPanel.setBackgroundColor(0x00000000);
        act.rootLayout.addView(act.chatPanel, act.chatPanelLp);
        act.explorer.ensureExplorerPanel();
        act.codeEditor.ensureEditorPanel();
        ensureChatCanvasFab();
        layoutChatOverlayViews();
        applyChatCollapsed(act.chatCollapsed);
        act.explorer.applyExplorerCollapsed(act.explorerCollapsed);
        act.codeEditor.applyEditorCollapsed(act.editorCollapsed);
        act.updateCenterPaneInsets();
        refreshChatPanelBackground();
        act.explorer.refreshExplorerPanelBackground();
        act.codeEditor.refreshEditorPanelBackground();
        positionChatResizeHandle();
        syncChatResizeHandleVisibility();
        act.codeEditor.syncEditorResizeHandleVisibility();
        act.explorer.syncExplorerResizeHandleVisibility();
        act.updateToolPillPosition();
        // removeAllViews() detaches All Projects — put it back on top.
        act.projects.reattachAllProjectsView();
        if (opts != null) {
            if (opts.getParent() instanceof ViewGroup) {
                ((ViewGroup) opts.getParent()).removeView(opts);
            }
            act.rootLayout.addView(opts, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            act.optionsOverlay = opts;
            opts.bringToFront();
        }
    }

    /** The page marks the reply being read aloud (its button is Stop then). */
    private final Runnable voiceChanged = new Runnable() {
        @Override
        public void run() {
            act.conversations.evalChatJs("inkSpeaking(" + VoiceMode.get(act).isReadingIn(false) + ")");
        }
    };

    void stopWatchingVoice() {
        VoiceMode.get(act).removeListener(voiceChanged);
    }

    /** A way to begin was picked in the empty chat: its words go to the composer, unsent. */
    void fillComposer(String text) {
        if (act.chatInput == null || act.chatInput.length() > 0) return;
        act.chatInput.setText(text);
        act.chatInput.setSelection(act.chatInput.length());
        act.chatInput.requestFocus();
        act.showSoftKeyboard(act.chatInput);
    }

    void applyChatWebTheme(ThemeConfig.AppTheme theme) {
        if (act.chatWeb == null || !act.chatWebReady) return;
        act.conversations.evalChatJs(chatThemeJs(theme));
        applyChatTopInset();
    }

    /** The chat page's colours for {@code theme}, as a script (also the assistant's chat). */
    static String chatThemeJs(ThemeConfig.AppTheme theme) {
        String bg = "transparent";
        String fg = MainActivity.toCssColor(theme.onSurface);
        String muted = MainActivity.toCssColor(theme.onSurfaceVariant);
        String primary = MainActivity.toCssColor(theme.primary);
        String primaryContainer = MainActivity.toCssColor(theme.primaryContainer);
        String onPrimaryContainer = MainActivity.toCssColor(theme.onPrimaryContainer);
        String highest = MainActivity.toCssColor(theme.surfaceContainerHighest);
        String outline = MainActivity.toCssColor(theme.outlineVariant);
        String surface = MainActivity.toCssColor(theme.surface);
        String codeBg = MainActivity.toCssColor(theme.surfaceContainer);
        String youBg = MainActivity.toCssColor(theme.chatYouBg);
        String agentBg = MainActivity.toCssColor(theme.chatAgentBg);
        String warnBg = MainActivity.toCssColor(theme.chatWarnBg);
        String errorBg = MainActivity.toCssColor(theme.chatErrorBg);
        String warnFg = MainActivity.toCssColor(theme.light ? 0xFFB45309 : 0xFFFBBF24);
        String errorFg = MainActivity.toCssColor(theme.light ? 0xFFB91C1C : 0xFFFCA5A5);
        String js = "(function(){var r=document.documentElement.style;"
                + "r.setProperty('--bg'," + JSONObject.quote(bg) + ");"
                + "r.setProperty('--fg'," + JSONObject.quote(fg) + ");"
                + "r.setProperty('--muted'," + JSONObject.quote(muted) + ");"
                + "r.setProperty('--primary'," + JSONObject.quote(primary) + ");"
                + "r.setProperty('--primary-container'," + JSONObject.quote(primaryContainer) + ");"
                + "r.setProperty('--on-primary-container'," + JSONObject.quote(onPrimaryContainer) + ");"
                + "r.setProperty('--highest'," + JSONObject.quote(highest) + ");"
                + "r.setProperty('--outline'," + JSONObject.quote(outline) + ");"
                + "r.setProperty('--surface'," + JSONObject.quote(surface) + ");"
                + "r.setProperty('--surface-container'," + JSONObject.quote(codeBg) + ");"
                + "r.setProperty('--code-bg'," + JSONObject.quote(codeBg) + ");"
                + "r.setProperty('--you-bg'," + JSONObject.quote(youBg) + ");"
                + "r.setProperty('--agent-bg'," + JSONObject.quote(agentBg) + ");"
                + "r.setProperty('--warn-bg'," + JSONObject.quote(warnBg) + ");"
                + "r.setProperty('--error-bg'," + JSONObject.quote(errorBg) + ");"
                + "r.setProperty('--warn-fg'," + JSONObject.quote(warnFg) + ");"
                + "r.setProperty('--error-fg'," + JSONObject.quote(errorFg) + ");"
                + "r.setProperty('--selection'," + JSONObject.quote(MainActivity.toCssColor(
                        (theme.primary & 0x00FFFFFF) | 0x59000000)) + ");"
                + "r.setProperty('--hover'," + JSONObject.quote(MainActivity.toCssColor(
                        (theme.onSurface & 0x00FFFFFF) | 0x24000000)) + ");"
                + "r.setProperty('--code-keyword'," + JSONObject.quote(MainActivity.toCssColor(theme.code.keyword)) + ");"
                + "r.setProperty('--code-string'," + JSONObject.quote(MainActivity.toCssColor(theme.code.string)) + ");"
                + "r.setProperty('--code-number'," + JSONObject.quote(MainActivity.toCssColor(theme.code.number)) + ");"
                + "r.setProperty('--code-comment'," + JSONObject.quote(MainActivity.toCssColor(theme.code.comment)) + ");"
                + "document.documentElement.classList.toggle('sketch'," + theme.id.startsWith("inkside-") + ");"
                + "document.documentElement.style.background='transparent';"
                + "document.body.style.background='transparent';"
                + "document.body.style.color=getComputedStyle(document.documentElement).getPropertyValue('--fg');"
                + "})()";
        return js;
    }

    /**
     * Tells the side panel's chat page how much of its top the two round buttons cover
     * (CSS px, which are dp here), so the thread starts below them and fades out under
     * them. Not for the floating instant chat, which has no such buttons.
     */
    private void applyChatTopInset() {
        final WebView web = act.chatWeb;
        if (web == null || !act.chatWebReady) return;
        float density = act.getResources().getDisplayMetrics().density;
        int inset = Math.round(act.statusBarHeight() / density) + MainActivity.SPACE_MD + 44 + MainActivity.SPACE_MD;
        final String js = "(function(){var e=document.documentElement;"
                + "e.style.setProperty('--top-inset','" + inset + "px');"
                + "e.classList.add('top-inset');})()";
        web.post(() -> {
            if (act.chatWeb == web) web.evaluateJavascript(js, null);
        });
    }

    void toggleChatCollapsed() {
        if (act.chatCollapsed) animateChatToExpanded(chatPanelWidth());
        else animateChatToCollapsed();
    }

    void applyChatCollapsed(boolean collapsed) {
        // The chat talks to a computer's agent: closed on the tablet's own workspace.
        if (!collapsed && (!act.computers.hasHost() || !act.aiEnabled)) collapsed = true;
        act.chatCollapsed = collapsed;
        // Budgets depend on which panels are open.
        act.rebudgetPanelWidths(act.chatPanel);
        if (act.chatSlideAnim != null) act.chatSlideAnim.cancel();
        ensureChatOverlayLayout();
        if (act.chatPanel != null) {
            act.chatPanel.setTranslationX(collapsed ? chatClosedTranslation() : 0f);
        }
        // Keep content attached — sliding uses translation only (no layout thrash).
        if (act.chatContentCol != null) act.chatContentCol.setVisibility(View.VISIBLE);
        if (chatExpandedBody != null) chatExpandedBody.setVisibility(View.VISIBLE);
        updateChatCanvasFabVisibility();
        if (collapsed) {
            dismissChatTabsOverlayImmediate();
            setChatResizeHandleVisible(false);
        } else {
            syncChatResizeHandleVisibility();
        }
        if (act.centerPane != null) act.centerPane.setTranslationX(0f);
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    private void dismissChatTabsOverlayImmediate() {
        if (chatTabsAnim != null) chatTabsAnim.cancel();
        chatTabsOpen = false;
        if (chatTabsOverlay != null) chatTabsOverlay.setVisibility(View.GONE);
        if (act.chatTabsDrawer != null) act.chatTabsDrawer.setTranslationX(-chatTabsDrawerWidth());
    }

    // ---- Chat selection → canvas: a "Drag to canvas" chip beside the selection ------

    private TextView chatSelectionChip;
    private String chatSelectionText = "";

    void showChatSelectionChip(String webId, String source, float x, float y) {
        if (act.isDead() || act.rootLayout == null) return;
        WebView web = "mini".equals(webId) && act.miniChat != null ? act.miniChat.webView() : act.chatWeb;
        boolean visible = source != null && !source.trim().isEmpty() && web != null
                && web.isShown() && (web != act.chatWeb || !act.chatCollapsed);
        if (!visible) {
            chatSelectionText = "";
            if (chatSelectionChip != null) chatSelectionChip.setVisibility(View.GONE);
            return;
        }
        chatSelectionText = source.trim();
        if (chatSelectionChip == null) {
            chatSelectionChip = buildChatSelectionChip();
        }
        styleChatSelectionChip();
        if (chatSelectionChip.getParent() == null) {
            act.rootLayout.addView(chatSelectionChip, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START));
        }
        int[] wl = new int[2];
        web.getLocationInWindow(wl);
        int[] rl = new int[2];
        act.rootLayout.getLocationInWindow(rl);
        chatSelectionChip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int cw = chatSelectionChip.getMeasuredWidth();
        int ch = chatSelectionChip.getMeasuredHeight();
        // Just below the end of the selection, kept inside the chat view.
        int left = Math.round(wl[0] - rl[0] + Math.min(x, web.getWidth()) - cw);
        int top = Math.round(wl[1] - rl[1] + Math.min(y, web.getHeight()) + act.dp(32));
        left = Math.max(wl[0] - rl[0] + act.dp(MainActivity.SPACE_SM),
                Math.min(left, wl[0] - rl[0] + web.getWidth() - cw - act.dp(MainActivity.SPACE_SM)));
        top = Math.max(wl[1] - rl[1], Math.min(top, wl[1] - rl[1] + web.getHeight() - ch));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) chatSelectionChip.getLayoutParams();
        lp.leftMargin = left;
        lp.topMargin = top;
        chatSelectionChip.setLayoutParams(lp);
        chatSelectionChip.setVisibility(View.VISIBLE);
        chatSelectionChip.bringToFront();
        chatSelectionChip.setTranslationZ(act.dp(act.zenMode ? MainActivity.ZEN_LIFT_DP + 60 : 60));
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private TextView buildChatSelectionChip() {
        TextView chip = new TextView(act);
        // On a phone the chat covers the page: there is nowhere to drag to, a tap places it.
        chip.setText(act.compactScreen() ? "Place on page" : "Drag to canvas");
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8));
        SketchStyle.elevate(chip, 6);
        chip.setClickable(true);
        chip.setContentDescription("Drag the selected text onto the canvas, or tap to place it");
        final float[] down = new float[2];
        final boolean[] dragged = new boolean[1];
        final int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        chip.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = e.getRawX();
                    down[1] = e.getRawY();
                    dragged[0] = false;
                    return false; // keep the ripple / click
                case MotionEvent.ACTION_MOVE:
                    if (!dragged[0] && Math.hypot(e.getRawX() - down[0], e.getRawY() - down[1]) > slop) {
                        dragged[0] = true;
                        ClipData data = ClipData.newPlainText(MainActivity.DROP_TEXT_LABEL, chatSelectionText);
                        v.startDragAndDrop(data, new View.DragShadowBuilder(v), null, 0);
                        v.setPressed(false);
                        return true;
                    }
                    return dragged[0];
                default:
                    return dragged[0];
            }
        });
        // Tap: place it in the middle of the view.
        chip.setOnClickListener(v -> {
            if (!chatSelectionText.isEmpty()) act.startTextDrag(chatSelectionText);
        });
        return chip;
    }

    private void styleChatSelectionChip() {
        if (chatSelectionChip == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(999));
        bg.setColor(act.M3_PRIMARY_CONTAINER);
        chatSelectionChip.setBackground(act.withHoverRipple(bg, false));
        chatSelectionChip.setTextColor(act.M3_ON_PRIMARY_CONTAINER);
    }

    /** The chat's round buttons at the top: quiet, so the conversation is what stands out. */
    void styleChatHeaderButton(ImageView b) {
        if (b == null) return;
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(act.M3_SURFACE_CONTAINER_HIGHEST | 0xFF000000);
        b.setBackground(act.withHoverRipple(d, true));
        b.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE, PorterDuff.Mode.SRC_IN));
        b.setForeground(null);
        b.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        b.setClipToOutline(true);
        SketchStyle.elevate(b, 0);
    }
}
