package me.hapke.inkside;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * The Settings card: switches, agent settings, themes, handwriting and bridge rows.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class SettingsPanel {
    private final MainActivity act;

    /** Bridge URL typed but not yet applied, so a card repopulate does not lose it. */

    /** Last /agent/settings answer, so a card repopulate does not blank the AI section. */
    private JSONObject agentSettings = null;
    /** Transient line under the AI pickers ("switching…", errors); null → derived. */
    private String agentSettingsNote = null;
    private boolean agentSettingsBusy = false;
    /** Aqueduct key being typed (kept across a card repopulate), and whether it is open. */
    private String aqueductDraft = "";
    private boolean aqueductEditing = false;
    private boolean aqueductBusy = false;
    /** The computer's Claude Code login (GET /agent/claude-login); null until it answered. */
    private JSONObject claudeLogin = null;
    /** The computer does not let this device sign it in (an older one, or not the owner's token). */
    private boolean claudeLoginHidden = false;
    private boolean claudeLoginBusy = false;

    /** The pages of Settings, as the overview lists them. */
    private static final String APPEARANCE = "Appearance", GESTURES = "Gestures", PEN = "Pen", NOTES = "Notes",
            AI = "AI", VOICE = "Voice and dictation", ASSISTANT = "AI assistant",
            EXTENSIONS = "Extensions", COMPUTERS = "Computers";
    /** The page on screen; null is the overview. Kept while its rows are filled again. */
    private String page;
    private ScrollView optionsScroller;
    /** Where the overview was scrolled to, for the way back. */
    private int overviewScroll;
    /** A page is never lower than the overview it came from: the card keeps its height. */
    private int overviewHeight;

    SettingsPanel(MainActivity act) {
        this.act = act;
    }

    void showOptionsMenu() {
        if (act.optionsOverlay != null) {
            dismissOptionsMenu();
            return;
        }
        if (act.rootLayout == null) return;
        page = null;
        overviewScroll = 0;
        overviewHeight = 0;

        FrameLayout overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissOptionsMenu());
        overlay.setBackgroundColor(0x99000000);

        // Shell: a pinned header over a scrolling list of grouped settings.
        LinearLayout shell = new LinearLayout(act);
        shell.setOrientation(LinearLayout.VERTICAL);
        SketchStyle.elevate(shell, 6);
        shell.setClickable(true);
        // Don't dismiss when tapping inside the card.
        shell.setOnClickListener(v -> {});
        shell.setClipToOutline(true);
        optionsShell = shell;

        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(act.dp(MainActivity.SPACE_XL + 4), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM));
        shell.addView(header, MainActivity.matchWrap());
        optionsHeader = header;

        final int maxScrollH = Math.round(act.getResources().getDisplayMetrics().heightPixels * 0.84f)
                - act.dp(72);
        android.widget.ScrollView scroller = new android.widget.ScrollView(act) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                // Cap tall content so the dialog stays mid-screen on short displays.
                super.onMeasure(widthSpec,
                        MeasureSpec.makeMeasureSpec(maxScrollH, MeasureSpec.AT_MOST));
                if (page == null) {
                    overviewHeight = getMeasuredHeight();
                } else if (getMeasuredHeight() < overviewHeight) {
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(overviewHeight, MeasureSpec.EXACTLY));
                }
            }
        };
        scroller.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroller.setVerticalFadingEdgeEnabled(true);
        scroller.setFadingEdgeLength(act.dp(24));
        scroller.setClipToPadding(false);
        optionsScroller = scroller;

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_XL));
        scroller.addView(card, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        shell.addView(scroller, MainActivity.matchWrap());

        populateOptionsCard(card);
        act.optionsCard = card;
        if (act.computers.hasHost() && act.aiEnabled) {
            refreshAgentSettings(null);
            refreshClaudeLogin();
        }

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                act.cardWidth(440), ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.leftMargin = act.dp(MainActivity.SPACE_XL);
        cardLp.rightMargin = act.dp(MainActivity.SPACE_XL);
        overlay.addView(shell, cardLp);

        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.bringToFront();
        act.optionsOverlay = overlay;
        // Groups settle in one after another behind the landing card.
        Motion.stagger(card, 70L, 14f);
    }

    /**
     * Fills the options card. Picking an option re-runs this on the same card rather
     * than tearing down and reopening the whole menu, so the panel does not flash and
     * the scroll position survives.
     */
    /** Card surface uses theme fields that change under it, so re-apply on every fill. */
    void applyOptionsCardSurface(LinearLayout card) {
        GradientDrawable bg = new GradientDrawable();
        // Surface container — not Highest — so filled fields / chips read as raised.
        bg.setColor(act.M3_SURFACE_CONTAINER);
        bg.setCornerRadius(act.dp(28));
        bg.setStroke(act.dp(1), (act.M3_OUTLINE_VARIANT & 0x00FFFFFF) | 0x33000000);
        card.setBackground(bg);
    }

    void populateOptionsCard(LinearLayout card) {
        // What a page shows can go away under it (AI switched off, the computer unlinked).
        if (page != null && !pageThere(page)) page = null;
        card.removeAllViews();
        refreshOptionsShell();
        if (page == null) {
            fillOverview(card);
            return;
        }
        switch (page) {
            case APPEARANCE: fillAppearance(card); break;
            case GESTURES: fillGestures(card); break;
            case PEN: fillPen(card); break;
            case NOTES: fillNotes(card); break;
            case AI: fillAi(card); break;
            case VOICE: {
                List<View> rows = voiceModeRows();
                card.addView(settingsGroup("Voice mode", rows.toArray(new View[0])));
                card.addView(settingsGroup("Dictation", dictationWordsBlock()));
                break;
            }
            case ASSISTANT:
                card.addView(settingsGroup(null, agentSettingsRows()));
                card.addView(agentSettingsStatus());
                break;
            case EXTENSIONS: card.addView(settingsGroup(null, act.extensions.settingsRows())); break;
            case COMPUTERS: card.addView(settingsGroup(null, act.computers.settingsRows())); break;
            default: break;
        }
    }

    private boolean pageThere(String p) {
        return !(VOICE.equals(p) || ASSISTANT.equals(p)) || (act.aiEnabled && act.computers.hasHost());
    }

    /** What there is to set: a row per page, saying how it stands. */
    private void fillOverview(LinearLayout card) {
        ThemeConfig.AppTheme theme = ThemeConfig.appThemeById(act.appThemeId);
        card.addView(settingsGroup(null,
                pageRow(R.drawable.ic_palette, APPEARANCE, theme.label),
                pageRow(R.drawable.ic_undo, GESTURES, "Undo, documents, four-finger swipes"),
                pageRow(R.drawable.ic_ink, PEN, "Palm rejection, shapes, pen buttons"),
                pageRow(R.drawable.ic_description, NOTES, "Undo history, handwriting")));
        String model = act.modelChoice.fixed ? null : act.modelChoice.label(act.modelChoice.deviceModel());
        card.addView(settingsGroup(null,
                pageRow(R.drawable.ic_smart_toy, AI, !act.aiEnabled ? "Off"
                        : act.learningMode ? "On, with Learning Mode" : "On"),
                pageThere(ASSISTANT) ? pageRow(R.drawable.ic_model, ASSISTANT, model != null ? model : "Model and sign-in") : null,
                pageThere(VOICE) ? pageRow(R.drawable.ic_volume_up, VOICE,
                        VoiceMode.voiceLabel(VoiceMode.get(act).voice())) : null));
        card.addView(settingsGroup(null,
                pageRow(R.drawable.ic_extension, EXTENSIONS, "Add-ons and their logins"),
                pageRow(R.drawable.ic_sync, COMPUTERS,
                        act.computers.hasHost() ? act.computers.workspaceName() : "Link your computer")));
    }

    private View pageRow(int icon, String name, String now) {
        ImageView chevron = new ImageView(act);
        chevron.setImageResource(R.drawable.ic_chevron_right);
        ThemeGuard.bind(chevron, t -> chevron.setColorFilter(t.onSurfaceVariant, PorterDuff.Mode.SRC_IN));
        LinearLayout row = settingsItem(icon, name, now, chevron, v -> openPage(name));
        row.setMinimumHeight(act.dp(64));
        row.setPadding(row.getPaddingLeft(), act.dp(MainActivity.SPACE_SM), row.getPaddingRight(), act.dp(MainActivity.SPACE_SM));
        return row;
    }

    /** Opens a page ({@code null}: back to the overview); its rows come in from that side. */
    private void openPage(String next) {
        LinearLayout card = act.optionsCard;
        if (card == null || java.util.Objects.equals(next, page)) return;
        if (page == null && optionsScroller != null) overviewScroll = optionsScroller.getScrollY();
        page = next;
        act.penMapListening = 0;
        act.hideSoftKeyboard();
        populateOptionsCard(card);
        final int y = next == null ? overviewScroll : 0;
        if (optionsScroller != null) {
            final ScrollView scroller = optionsScroller;
            scroller.scrollTo(0, y);
            scroller.post(() -> scroller.scrollTo(0, y));
        }
        card.animate().cancel();
        card.setAlpha(0f);
        card.setTranslationX(act.dp(next == null ? -24 : 24));
        card.animate().alpha(1f).translationX(0f).setDuration(Motion.CHANGE_MS)
                .setInterpolator(Motion.STANDARD).start();
    }

    /** Android back inside Settings: a page goes back to the overview. */
    boolean backFromPage() {
        if (act.optionsCard == null || page == null) return false;
        openPage(null);
        return true;
    }

    private void fillAppearance(LinearLayout card) {
        // The kind in use comes first, so the theme picked is on screen.
        boolean light = ThemeConfig.appThemeById(act.appThemeId).light;
        card.addView(settingsGroup(light ? "Light themes" : "Dark themes", themeSwatchRow(light)));
        card.addView(settingsGroup(light ? "Dark themes" : "Light themes", themeSwatchRow(!light)));
    }

    private void fillGestures(LinearLayout card) {
        card.addView(settingsGroup("Three fingers",
                settingsSwitchItem(R.drawable.ic_undo, "Three-finger undo",
                        "Swipe three fingers left for one undo, right for one redo. Keep them down and drag to step through your changes",
                        act.canvas == null || act.canvas.isThreeFingerUndo(), on -> {
                            if (act.canvas != null) act.canvas.setThreeFingerUndo(on);
                            act.persistence.scheduleSave();
                        }),
                settingsSwitchItem(R.drawable.ic_description, "Three-finger document switcher",
                        "Swipe three fingers up or down to flip between your last two documents. Keep them down and slide to pick a recent one",
                        act.canvas == null || act.canvas.isThreeFingerDocs(), on -> {
                            if (act.canvas != null) act.canvas.setThreeFingerDocs(on);
                            act.persistence.scheduleSave();
                        })));

        card.addView(settingsGroup("Four fingers", act.gestureActions.settingsRows()));
    }

    private void fillPen(LinearLayout card) {
        card.addView(settingsGroup(null,
                settingsSwitchItem(R.drawable.ic_back_hand, "Palm rejection",
                        "Ignore your hand resting on the screen while the pen is near",
                        act.canvas == null || act.canvas.isPalmRejection(), on -> {
                            if (act.canvas != null) act.canvas.setPalmRejection(on);
                            act.persistence.scheduleSave();
                        }),
                settingsSwitchItem(R.drawable.ic_shapes, "Hold to snap shapes",
                        "Keep the pen still at the end of a line, circle or box to straighten it",
                        act.canvas == null || act.canvas.isShapeSnapEnabled(), on -> {
                            if (act.canvas != null) act.canvas.setShapeSnapEnabled(on);
                            act.persistence.scheduleSave();
                        }),
                settingsSwitchItem(R.drawable.ic_ink, "Pen outline",
                        "A thin outline, in the opposite colour of the page, around ink and text that is close to the page colour",
                        act.canvas != null && act.canvas.isPenOutline(), on -> {
                            if (act.canvas != null) act.canvas.setPenOutline(on);
                            act.persistence.scheduleSave();
                        }),
                act.penTools.penButtonMapRow(card, true),
                act.penTools.penButtonMapRow(card, false)));
    }

    private void fillNotes(LinearLayout card) {
        List<View> notes = new ArrayList<>();
        notes.add(settingsSwitchItem(R.drawable.ic_history, "Keep undo history",
                "Undo still works after you close and reopen a document",
                act.keepUndoHistory, on -> {
                    act.keepUndoHistory = on;
                    // Off: nothing more is written; history already saved stays until
                    // its document is left again.
                    act.persistence.scheduleSave();
                }));
        View handwritingItem = handwritingSettingsItem();
        if (handwritingItem != null) notes.add(handwritingItem);
        card.addView(settingsGroup(null, notes.toArray(new View[0])));
    }

    private void fillAi(LinearLayout card) {
        List<View> ai = new ArrayList<>();
        ai.add(settingsSwitchItem(R.drawable.ic_smart_toy, "AI features",
                act.aiEnabled
                        ? "Chat, instant chat and dictation"
                        : "Off: no chat or dictation — a plain notebook",
                act.aiEnabled, act::setAiEnabled));
        if (act.aiEnabled) {
            ai.add(settingsSwitchItem(act.agentSeesPages ? R.drawable.ic_visibility : R.drawable.ic_visibility_off,
                    "Agent can see my pages",
                    act.agentSeesPages
                            ? "When you ask, the agent may look at your pages and handwriting"
                            : "Off: the agent never sees your pages",
                    act.agentSeesPages, on -> {
                        act.setAgentSeesPages(on);
                        repopulateOptionsCard();
                    }));
            // On in every chat at once; what the tutor knows about you is kept per
            // project, and a chat only sees its own project's.
            ai.add(settingsSwitchItem(R.drawable.ic_bolt, "Learning Mode",
                    act.learningMode
                            ? "Adaptive tutor in every chat: hints before solutions, then it checks "
                                    + "you understood" + (learningProgressLine != null ? "\n" + learningProgressLine : "")
                            : "Off: the tutor answers directly",
                    act.learningMode, on -> {
                        act.setLearningMode(on);
                        repopulateOptionsCard();
                    }));
            if (act.learningMode && act.computers.hasHost()) {
                ai.add(settingsItem(R.drawable.ic_lightbulb, "Learning progress",
                        "Course progress, topics and goals in this project", null,
                        v -> new LearningDialog(act).show()));
                ai.add(settingsItem(R.drawable.ic_restart, "Reset learning progress",
                        "Forget what the tutor has recorded in this project", null,
                        v -> confirmLearningReset()));
                refreshLearningProgress();
            }
        }
        card.addView(settingsGroup(null, ai.toArray(new View[0])));
    }

    // ---- Voice mode ----------------------------------------------------------------------

    /**
     * Voice mode on/off, kept apart for the chat (also in its + menu) and the Quick chat
     * (also its speaker button), and the voice both read with.
     */
    private List<View> voiceModeRows() {
        VoiceMode vm = VoiceMode.get(act);
        List<View> rows = new ArrayList<>();
        rows.add(settingsSwitchItem(R.drawable.ic_volume_up, "Voice mode in the chat",
                vm.isOn(false)
                        ? "The chat's replies are read aloud, spoken by " + act.computers.workspaceName()
                        : "Off: turn it on here or under + in the chat",
                vm.isOn(false), on -> {
                    vm.setOn(false, on, act.bridge);
                    repopulateOptionsCard();
                }));
        rows.add(settingsSwitchItem(R.drawable.ic_volume_up, "Voice mode in Quick chat",
                vm.isOn(true)
                        ? "Quick chat's replies are read aloud, spoken by " + act.computers.workspaceName()
                        : "Off: turn it on here or with the speaker button in Quick chat",
                vm.isOn(true), on -> {
                    vm.setOn(true, on, act.bridge);
                    repopulateOptionsCard();
                }));
        TextView pick = new TextView(act);
        pick.setText(VoiceMode.voiceLabel(vm.voice()) + "  ▾");
        pick.setTextColor(act.M3_ON_SURFACE);
        pick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pick.setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(act.dp(18));
        bg.setStroke(Math.max(1, act.dp(1)), act.M3_OUTLINE_VARIANT);
        pick.setBackground(bg);
        pick.setOnClickListener(v -> VoiceMode.voiceMenu(act, false, this::repopulateOptionsCard).showUnder(v));
        LinearLayout pickRow = new LinearLayout(act);
        pickRow.addView(pick, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rows.add(settingsBlock(R.drawable.ic_record_voice, "Voice",
                "Reads English and German; picking one plays a sample", pickRow));
        return rows;
    }

    // ---- Dictation words -------------------------------------------------------------

    /** The computer's dictation words ({term, heard}); null until it answers. */
    private JSONArray dictationTerms;
    private boolean dictationLoading;
    /** Why the list could not be loaded (shown with a retry), or null. */
    private String dictationError;
    /** What is typed in the field, kept across repopulates; and the word being edited (-1: adding). */
    private String dictationDraft = "";
    private int dictationEditing = -1;

    /**
     * Names and terms dictation should hear right ("Quick Sort", "Inkside"). They live on the
     * computer, which boosts them while transcribing and fixes what it is known to mishear
     * ("Quick Sort = quick sword"). Tap a word to edit or remove it.
     */
    private View dictationWordsBlock() {
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        if (dictationTerms == null) {
            if (dictationError == null) refreshDictationTerms();
            TextView wait = new TextView(act);
            wait.setText(dictationError == null ? "Loading\u2026"
                    : "Couldn't load them from " + act.computers.workspaceName() + ". Tap to try again.");
            if (dictationError != null) {
                wait.setOnClickListener(v -> {
                    dictationError = null;
                    repopulateOptionsCard();
                });
            }
            wait.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            ThemeGuard.bind(wait, t -> wait.setTextColor(t.onSurfaceVariant));
            col.addView(wait);
            return settingsBlock(R.drawable.ic_mic, "Dictation words", null, col);
        }
        for (int i = 0; i < dictationTerms.length(); i++) {
            JSONObject o = dictationTerms.optJSONObject(i);
            if (o == null) continue;
            final int index = i;
            col.addView(dictationWordRow(o, () -> {
                M3Menu menu = new M3Menu(act);
                menu.add(R.drawable.ic_edit, "Edit", () -> {
                    dictationEditing = index;
                    dictationDraft = dictationLine(o);
                    repopulateOptionsCard();
                });
                menu.addDestructive(R.drawable.ic_delete, "Remove", () -> {
                    JSONArray next = new JSONArray();
                    for (int j = 0; j < dictationTerms.length(); j++) {
                        if (j != index) next.put(dictationTerms.opt(j));
                    }
                    if (dictationEditing == index) {
                        dictationEditing = -1;
                        dictationDraft = "";
                    }
                    saveDictationTerms(next);
                });
                return menu;
            }), MainActivity.matchWrap());
        }

        // The field: a new word, or the one being edited, in place.
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_XS), 0);
        box.setMinimumHeight(act.dp(40));
        EditText field = new EditText(act);
        field.setSingleLine(true);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        field.setBackground(null);
        field.setPadding(0, act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD));
        field.setHint(dictationEditing >= 0 ? "Word = misheard as, \u2026" : "Add a word, e.g. Tuwel = to well");
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setText(dictationDraft);
        field.setSelection(field.length());
        field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                dictationDraft = e != null ? e.toString() : "";
            }
        });
        box.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Runnable commit = () -> {
            String line = dictationDraft.trim();
            if (line.isEmpty() || line.startsWith("=")) {
                act.snackbar("Type the word first, then = and what it is misheard as", false);
                return;
            }
            JSONArray next = new JSONArray();
            for (int j = 0; j < dictationTerms.length(); j++) {
                next.put(j == dictationEditing ? line : dictationTerms.opt(j));
            }
            if (dictationEditing < 0 || dictationEditing >= dictationTerms.length()) next.put(line);
            dictationEditing = -1;
            dictationDraft = "";
            saveDictationTerms(next);
        };
        field.setOnEditorActionListener((v, actionId, e) -> {
            commit.run();
            return true;
        });
        if (dictationEditing >= 0) {
            box.addView(act.m3Button("Cancel", MainActivity.M3_BUTTON_TEXT, 0, () -> {
                dictationEditing = -1;
                dictationDraft = "";
                repopulateOptionsCard();
            }));
        }
        box.addView(act.m3Button(dictationEditing >= 0 ? "Save" : "Add", MainActivity.M3_BUTTON_TONAL,
                dictationEditing >= 0 ? 0 : R.drawable.ic_add, commit));
        ThemeGuard.bind(box, t -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(999));
            bg.setColor(t.surfaceContainer);
            bg.setStroke(act.dp(1), t.outlineVariant);
            SketchStyle.border(bg, act.getResources().getDisplayMetrics().density);
            box.setBackground(bg);
            field.setTextColor(t.onSurface);
            field.setHintTextColor(t.onSurfaceVariant);
        });
        LinearLayout.LayoutParams blp = MainActivity.matchWrap();
        blp.topMargin = act.dp(MainActivity.SPACE_SM);
        col.addView(box, blp);
        if (dictationEditing >= 0) {
            field.post(() -> {
                field.requestFocus();
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                        act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(field, 0);
            });
        }
        return settingsBlock(R.drawable.ic_mic, "Dictation words",
                "Names dictation should get right. After =, what it hears instead: "
                        + "Quick Sort = quick sword", col);
    }

    /** One word: the term, and under it what it is heard as. Tapping opens {@code menu}. */
    private View dictationWordRow(JSONObject o, java.util.function.Supplier<M3Menu> menu) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM),
                act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        TextView term = new TextView(act);
        term.setText(o.optString("term", ""));
        term.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        row.addView(term);
        String heard = joinHeard(o.optJSONArray("heard"));
        TextView sub = heard.isEmpty() ? null : new TextView(act);
        if (sub != null) {
            sub.setText("heard as " + heard);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            row.addView(sub);
        }
        ThemeGuard.bind(row, t -> {
            term.setTextColor(t.onSurface);
            if (sub != null) sub.setTextColor(t.onSurfaceVariant);
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(act.dp(12));
            mask.setColor(0xFFFFFFFF); // theme-ok: ripple mask, only its alpha is used
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(act.hoverTint()), null, mask));
        });
        row.setClickable(true);
        row.setOnClickListener(v -> menu.get().showUnder(v));
        return row;
    }

    private static String joinHeard(JSONArray heard) {
        StringBuilder b = new StringBuilder();
        if (heard != null) {
            for (int i = 0; i < heard.length(); i++) {
                String h = heard.optString(i, "").trim();
                if (h.isEmpty()) continue;
                if (b.length() > 0) b.append(", ");
                b.append(h);
            }
        }
        return b.toString();
    }

    /** "Quick Sort = quick sword, quick short", the form the field edits. */
    private static String dictationLine(JSONObject o) {
        String heard = joinHeard(o.optJSONArray("heard"));
        return o.optString("term", "") + (heard.isEmpty() ? "" : " = " + heard);
    }

    private void refreshDictationTerms() {
        if (dictationLoading || act.bridge == null) return;
        dictationLoading = true;
        act.bridge.dictationTerms(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject o) {
                dictationLoading = false;
                if (act.isDead()) return;
                dictationTerms = o.optJSONArray("terms");
                if (dictationTerms == null) dictationTerms = new JSONArray();
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                dictationLoading = false;
                if (act.isDead()) return;
                dictationError = message != null ? message : "";
                repopulateOptionsCard();
            }
        });
    }

    private void saveDictationTerms(JSONArray next) {
        if (act.bridge == null) return;
        act.bridge.saveDictationTerms(next, new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject o) {
                if (act.isDead()) return;
                JSONArray saved = o.optJSONArray("terms");
                dictationTerms = saved != null ? saved : new JSONArray();
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                act.snackbar("Dictation words not saved: " + message, true);
                repopulateOptionsCard();
            }
        });
    }

    // ---- Learning Mode progress ------------------------------------------------------

    /** "12 concepts · 3 mastered · 5 goals", from the host; null until it answers. */
    private String learningProgressLine;
    private boolean learningProgressLoading;

    private void refreshLearningProgress() {
        if (learningProgressLoading || act.bridge == null) return;
        learningProgressLoading = true;
        act.bridge.learningState(act.activeProjectPath, new BridgeClient.Callback<org.json.JSONObject>() {
            @Override
            public void onSuccess(org.json.JSONObject o) {
                learningProgressLoading = false;
                if (act.isDead()) return;
                String line = describeLearning(o);
                if (!line.equals(learningProgressLine)) {
                    learningProgressLine = line;
                    repopulateOptionsCard();
                }
            }

            @Override
            public void onError(String message) {
                learningProgressLoading = false;
            }
        });
    }

    private static String describeLearning(org.json.JSONObject o) {
        int concepts = o.optInt("concepts", 0);
        if (concepts == 0 && o.optInt("goals", 0) == 0) return "Nothing recorded yet in this project";
        org.json.JSONObject c = o.optJSONObject("counts");
        int mastered = c != null ? c.optInt("mastered", 0) : 0;
        int applied = c != null ? c.optInt("applied", 0) + c.optInt("transferred", 0) : 0;
        StringBuilder sb = new StringBuilder();
        sb.append(concepts).append(concepts == 1 ? " concept" : " concepts");
        sb.append(" · ").append(mastered).append(" mastered");
        if (applied > 0) sb.append(" · ").append(applied).append(" applied");
        int goals = o.optInt("goals", 0);
        if (goals > 0) sb.append(" · ").append(goals).append(goals == 1 ? " goal" : " goals");
        return sb.toString();
    }

    private void confirmLearningReset() {
        new M3Dialog.Builder(act)
                .setMessage("Forget everything the tutor has recorded about what you know in this "
                        + "project, and its learning goals? Other projects and your chats stay as they are.")
                .setPositiveButton("Reset", (d, w) -> act.bridge.resetLearning(act.activeProjectPath,
                        new BridgeClient.Callback<org.json.JSONObject>() {
                            @Override
                            public void onSuccess(org.json.JSONObject o) {
                                if (act.isDead()) return;
                                learningProgressLine = describeLearning(o);
                                repopulateOptionsCard();
                            }

                            @Override
                            public void onError(String message) {
                                if (!act.isDead()) act.statusToast("Could not reset: " + message);
                            }
                        }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private LinearLayout optionsShell;
    private LinearLayout optionsHeader;

    /** Shell surface and header follow the theme, which can change while it is open. */
    private void refreshOptionsShell() {
        if (optionsShell != null) {
            applyOptionsCardSurface(optionsShell);
            SketchStyle.elevate(optionsShell, 6);
        }
        LinearLayout header = optionsHeader;
        if (header == null) return;
        header.removeAllViews();
        TextView title = new TextView(act);
        if (page != null) {
            ImageView back = headerButton(R.drawable.ic_arrow_back, "Back to Settings");
            back.setOnClickListener(v -> openPage(null));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(act.dp(48), act.dp(48));
            blp.leftMargin = -act.dp(MainActivity.SPACE_MD);
            header.addView(back, blp);
        }
        title.setText(page != null ? page : "Settings");
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setTextColor(act.M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        HeadlineFont.apply(title);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView close = headerButton(R.drawable.ic_close, "Close settings");
        close.setOnClickListener(v -> dismissOptionsMenu());
        header.addView(close, new LinearLayout.LayoutParams(act.dp(48), act.dp(48)));
    }

    private ImageView headerButton(int icon, String label) {
        ImageView b = new ImageView(act);
        b.setImageResource(icon);
        b.setColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(label);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x00000000);
        b.setBackground(act.withHoverRipple(bg, true));
        b.setClickable(true);
        return b;
    }

    /**
     * A group of settings, titled unless {@code title} is null: Material 3 list items stacked with 2dp gaps on a
     * shared container, the outer corners large and the inner ones small, so the
     * group reads as one block while each row stays its own target.
     */
    LinearLayout settingsGroup(String title, View... items) {
        LinearLayout group = new LinearLayout(act);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, 0);

        if (title != null) {
            TextView label = new TextView(act);
            label.setText(title);
            label.setTextColor(act.M3_PRIMARY);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setPadding(act.dp(MainActivity.SPACE_LG), 0, 0, act.dp(MainActivity.SPACE_SM));
            group.addView(label);
        }

        List<View> shown = new ArrayList<>();
        for (View item : items) if (item != null) shown.add(item);
        for (int i = 0; i < shown.size(); i++) {
            View item = shown.get(i);
            float outer = act.dp(20);
            float inner = act.dp(4);
            float top = i == 0 ? outer : inner;
            float bottom = i == shown.size() - 1 ? outer : inner;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadii(new float[] {top, top, top, top, bottom, bottom, bottom, bottom});
            bg.setColor(act.M3_SURFACE_CONTAINER_HIGH | 0xFF000000);
            if (item.isClickable()) {
                GradientDrawable mask = new GradientDrawable();
                mask.setCornerRadii(bg.getCornerRadii());
                mask.setColor(0xFFFFFFFF);
                item.setBackground(new android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(act.hoverTint()), bg, mask));
                // Whole rows are big targets: a ripple, not the small-control squeeze.
                item.setTag(R.id.motion_no_press, Boolean.TRUE);
            } else {
                item.setBackground(bg);
            }
            // Keeps ripples of rows nested inside an item within its rounded corners.
            item.setClipToOutline(true);
            LinearLayout.LayoutParams lp = MainActivity.matchWrap();
            if (i > 0) lp.topMargin = act.dp(2);
            group.addView(item, lp);
        }
        return group;
    }

    /**
     * Material 3 list item: leading icon, headline, supporting text, optional trailing
     * control. {@code onClick} null leaves the row inert (its trailing control acts).
     */
    LinearLayout settingsItem(int iconRes, String headline, String supporting,
                                      View trailing, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(act.dp(supporting != null ? 72 : 56));
        row.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_MD));

        ImageView icon = new ImageView(act);
        icon.setImageResource(iconRes);
        icon.setColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(act.dp(24), act.dp(24));
        ilp.rightMargin = act.dp(MainActivity.SPACE_LG);
        row.addView(icon, ilp);

        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView head = new TextView(act);
        head.setText(headline);
        head.setTextColor(act.M3_ON_SURFACE);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        texts.addView(head);
        if (supporting != null) {
            TextView sub = new TextView(act);
            sub.setText(supporting);
            sub.setTextColor(act.M3_ON_SURFACE_VARIANT);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            sub.setLineSpacing(0f, 1.1f);
            sub.setPadding(0, act.dp(2), 0, 0);
            texts.addView(sub);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (trailing != null) {
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = act.dp(MainActivity.SPACE_MD);
            row.addView(trailing, tlp);
        }
        if (onClick != null) {
            row.setClickable(true);
            row.setOnClickListener(onClick);
            // Replaced by the group's rounded ripple when the row is a group item itself.
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(act.hoverTint()), null,
                    new android.graphics.drawable.ColorDrawable(0xFFFFFFFF)));
            row.setTag(R.id.motion_no_press, Boolean.TRUE);
        }
        return row;
    }

    /** List item with a trailing switch; tapping anywhere on the row flips it. */
    LinearLayout settingsSwitchItem(int iconRes, String headline, String supporting,
                                            boolean checked,
                                            java.util.function.Consumer<Boolean> onChange) {
        Material3Switch sw = settingsSwitch(headline, checked, onChange);
        return settingsItem(iconRes, headline, supporting, sw, v -> sw.toggle());
    }

    /** The switch of a settings row, in the theme's colours. */
    Material3Switch settingsSwitch(String description, boolean checked, java.util.function.Consumer<Boolean> onChange) {
        Material3Switch sw = new Material3Switch(act);
        // onPrimary ≈ primaryContainer for our themes (dark handle on light primary).
        sw.applyColors(
                act.M3_PRIMARY,
                act.M3_PRIMARY_CONTAINER,
                act.M3_SURFACE_CONTAINER_HIGHEST,
                act.M3_OUTLINE_VARIANT,
                act.M3_ON_SURFACE);
        sw.setChecked(checked);
        sw.setContentDescription(description);
        sw.setOnCheckedChangeListener((v, isChecked) -> onChange.accept(isChecked));
        sw.setMinimumWidth(act.dp(60));
        sw.setMinimumHeight(act.dp(40));
        return sw;
    }

    /** An item with a control underneath it (segmented picker, fields…), indented to the text. */
    LinearLayout settingsBlock(int iconRes, String headline, String supporting,
                                       View below) {
        LinearLayout block = new LinearLayout(act);
        block.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = settingsItem(iconRes, headline, supporting, null, null);
        top.setMinimumHeight(act.dp(supporting != null ? 64 : 48));
        top.setPadding(top.getPaddingLeft(), top.getPaddingTop(), top.getPaddingRight(), act.dp(MainActivity.SPACE_SM));
        block.addView(top, MainActivity.matchWrap());
        LinearLayout.LayoutParams lp = MainActivity.matchWrap();
        lp.leftMargin = act.dp(MainActivity.SPACE_LG + 24 + MainActivity.SPACE_LG);
        lp.rightMargin = act.dp(MainActivity.SPACE_LG);
        lp.bottomMargin = act.dp(MainActivity.SPACE_LG);
        block.addView(below, lp);
        return block;
    }

    /**
     * This device's default model and effort for its chats. The computer lists the models it
     * can run and picks the provider from the model; a chat may still pick its own (the plus
     * menu in the composer). Nothing here changes the computer or other devices.
     */
    private View agentSettingsRows() {
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.VERTICAL);
        View claude = claudeLoginBlock();
        if (claude != null) wrap.addView(claude, MainActivity.matchWrap());
        // A computer run by someone else fixes the model.
        if (act.modelChoice.fixed) {
            return wrap;
        }

        String model = act.modelChoice.deviceModel();
        TextView pick = new TextView(act);
        pick.setText(act.modelChoice.label(model) + "  ▾");
        pick.setTextColor(act.M3_ON_SURFACE);
        pick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pick.setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(act.dp(18));
        bg.setStroke(Math.max(1, act.dp(1)), act.M3_OUTLINE_VARIANT);
        pick.setBackground(bg);
        pick.setOnClickListener(v -> act.modelChoice.showDeviceModelMenu(v, this::repopulateOptionsCard));
        LinearLayout pickRow = new LinearLayout(act);
        pickRow.addView(pick, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.addView(settingsBlock(R.drawable.ic_model, "Model", "For new messages on this device; a chat can pick its own",
                pickRow), MainActivity.matchWrap());

        String[] levels = act.modelChoice.efforts(model);
        if (levels.length > 0) {
            String[] labels = new String[levels.length];
            for (int k = 0; k < levels.length; k++) labels[k] = ModelChoice.effortLabel(levels[k]);
            String effort = act.modelChoice.effortFor(null);
            wrap.addView(settingsBlock(R.drawable.ic_tune, "Effort", null,
                    optionsSegmentRow(labels, indexOf(levels, effort != null ? effort : ""), i -> {
                        act.modelChoice.setDeviceEffort(levels[i]);
                        repopulateOptionsCard();
                    })), MainActivity.matchWrap());
        }
        wrap.addView(professorModelBlock(), MainActivity.matchWrap());
        View aq = aqueductBlock();
        if (aq != null) wrap.addView(aq, MainActivity.matchWrap());
        return wrap;
    }

    /**
     * Professor mode (⋮ → Professor mode) asks a model of its own: the chat's unless one is
     * picked here, and its effort when it has levels. Per device, like the chat's.
     */
    private View professorModelBlock() {
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.VERTICAL);
        String model = act.modelChoice.professorModel();
        boolean own = act.modelChoice.professorOwnModel();
        TextView pick = new TextView(act);
        pick.setText((own ? act.modelChoice.label(model) : "Same as chat") + "  ▾");
        pick.setTextColor(act.M3_ON_SURFACE);
        pick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pick.setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(act.dp(18));
        bg.setStroke(Math.max(1, act.dp(1)), act.M3_OUTLINE_VARIANT);
        pick.setBackground(bg);
        pick.setOnClickListener(v -> act.modelChoice.showProfessorModelMenu(v, this::repopulateOptionsCard));
        LinearLayout pickRow = new LinearLayout(act);
        pickRow.addView(pick, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.addView(settingsBlock(R.drawable.ic_school, "Professor mode",
                own ? "Explains at the page, speaking and writing" : "Explains at the page; now " + act.modelChoice.describeProfessor(),
                pickRow), MainActivity.matchWrap());
        // Its voice: the chat's unless one is picked here (also in the professor's long-press menu).
        VoiceMode vm = VoiceMode.get(act);
        TextView voicePick = new TextView(act);
        voicePick.setText((vm.professorOwnVoice() ? VoiceMode.voiceLabel(vm.professorVoice()) : "Same as chat") + "  ▾");
        voicePick.setTextColor(act.M3_ON_SURFACE);
        voicePick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        voicePick.setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8));
        android.graphics.drawable.GradientDrawable voiceBg = new android.graphics.drawable.GradientDrawable();
        voiceBg.setCornerRadius(act.dp(18));
        voiceBg.setStroke(Math.max(1, act.dp(1)), act.M3_OUTLINE_VARIANT);
        voicePick.setBackground(voiceBg);
        voicePick.setOnClickListener(v -> VoiceMode.voiceMenu(act, true, this::repopulateOptionsCard).showUnder(v));
        LinearLayout voiceRow = new LinearLayout(act);
        voiceRow.addView(voicePick, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.addView(settingsBlock(R.drawable.ic_record_voice, "Professor's voice",
                vm.professorOwnVoice() ? "Its own; picking one plays a sample" : "Now the chat's voice, " + VoiceMode.voiceLabel(vm.voice()),
                voiceRow), MainActivity.matchWrap());
        if (own) {
            String[] levels = act.modelChoice.efforts(model);
            if (levels.length > 0) {
                String[] labels = new String[levels.length];
                for (int k = 0; k < levels.length; k++) labels[k] = ModelChoice.effortLabel(levels[k]);
                String effort = act.modelChoice.professorEffort();
                wrap.addView(settingsBlock(R.drawable.ic_tune, "Professor mode effort", null,
                        optionsSegmentRow(labels, indexOf(levels, effort != null ? effort : ""), i -> {
                            act.modelChoice.setProfessorEffort(levels[i]);
                            repopulateOptionsCard();
                        })), MainActivity.matchWrap());
            }
        }
        return wrap;
    }

    /**
     * The Claude login of the computer's Claude Code. When it has run out,
     * chats on Claude models stop; "Sign in to Claude" opens claude.ai's sign-in in an in-app
     * browser, and the computer takes the login over ({@code host/src/claudeLogin.mjs}). Only
     * the one-time code from claude.ai passes through this device; the tokens stay on the
     * computer. Absent when the computer does not offer it to this device.
     */
    private View claudeLoginBlock() {
        if (claudeLoginHidden) return null;
        String computer = act.computers.workspaceName();
        String supporting;
        boolean signedIn = claudeLogin != null && claudeLogin.optBoolean("loggedIn", false);
        if (claudeLoginBusy) {
            supporting = "Signing in on " + computer + "\u2026";
        } else if (claudeLogin == null) {
            supporting = "Checking " + computer + "'s login\u2026";
        } else if (signedIn) {
            String email = claudeLogin.optString("email", "");
            String plan = claudeLogin.optString("subscriptionType", "");
            if ("null".equals(email)) email = "";
            if ("null".equals(plan)) plan = "";
            supporting = "Signed in" + (email.isEmpty() ? "" : " as " + email)
                    + (plan.isEmpty() ? "" : " \u00b7 " + Character.toUpperCase(plan.charAt(0)) + plan.substring(1));
        } else {
            supporting = "Not signed in: chats on Claude models stop. Sign in here and "
                    + computer + "'s Claude Code takes the login over";
        }
        JSONObject last = claudeLogin != null ? claudeLogin.optJSONObject("last") : null;
        if (!claudeLoginBusy && last != null && !last.optBoolean("ok", true)) {
            supporting += " \u00b7 Last try: " + last.optString("message", "failed");
        }
        LinearLayout row = new LinearLayout(act);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (claudeLoginBusy) {
            TextView b = act.m3Button("Signing in\u2026", MainActivity.M3_BUTTON_TONAL, R.drawable.ic_key, () -> {});
            pulse(b);
            row.addView(b);
        } else if (claudeLogin != null) {
            row.addView(act.m3Button(signedIn ? "Sign in again" : "Sign in to Claude",
                    signedIn ? MainActivity.M3_BUTTON_TEXT : MainActivity.M3_BUTTON_FILLED,
                    signedIn ? 0 : R.drawable.ic_key, this::startClaudeLogin));
        }
        return settingsBlock(R.drawable.ic_key, "Claude on " + computer, supporting, row);
    }

    private void refreshClaudeLogin() {
        if (act.bridge == null) return;
        act.bridge.claudeLoginStatus(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                claudeLogin = value;
                claudeLoginHidden = false;
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                // An older computer (no such address), or one that is not this device's to sign in.
                android.util.Log.i("InksideClaudeLogin", "status: " + message);
                claudeLoginHidden = true;
                repopulateOptionsCard();
            }
        });
    }

    /** claude.ai's sign-in in an in-app browser; where it ends goes back to the computer. */
    private void startClaudeLogin() {
        if (act.bridge == null || claudeLoginBusy) return;
        act.bridge.claudeLoginStart(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                String id = value.optString("id", "");
                String url = value.optString("url", "");
                String callback = value.optString("callbackPrefix", "");
                if (id.isEmpty() || !url.startsWith("https://") || !callback.startsWith("https://")) {
                    act.snackbar("The computer gave no sign-in address", true);
                    return;
                }
                ExtensionSignIn.show(act, "Sign in to Claude", url, callback, null,
                        (caught, state) -> finishClaudeLogin(id, caught), null, true);
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                act.snackbar(message != null ? message : "Could not start the sign-in", true);
            }
        });
    }

    private void finishClaudeLogin(String id, String caught) {
        if (act.bridge == null || act.isDead()) return;
        if (caught.contains("error=") && !caught.contains("code=")) {
            act.snackbar("Claude did not sign you in", true);
            return;
        }
        claudeLoginBusy = true;
        repopulateOptionsCard();
        act.bridge.claudeLoginFinish(id, caught, new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                claudeLoginBusy = false;
                claudeLogin = value;
                String email = value.optString("email", "");
                act.snackbar("Claude Code on " + act.computers.workspaceName() + " is signed in"
                        + (email.isEmpty() || "null".equals(email) ? "" : " as " + email), false);
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                claudeLoginBusy = false;
                act.snackbar(message != null ? message : "The sign-in did not go through", true);
                refreshClaudeLogin();
            }
        });
    }

    /**
     * TU Wien's Aqueduct AI gateway: the API key for it, kept on the computer (which checks
     * it with Aqueduct first and never sends it back). With a key, Aqueduct's models are in
     * the Model list like the others. Absent while the computer has not answered, or when
     * whoever runs it sets the models.
     */
    private View aqueductBlock() {
        JSONObject st = agentSettings != null ? agentSettings.optJSONObject("aqueduct") : null;
        if (st == null) return null;
        boolean keySet = st.optBoolean("keySet", false);
        boolean fromEnv = st.optBoolean("fromEnvironment", false);
        int count = st.optInt("models", 0);
        String error = st.optString("error", "");
        if ("null".equals(error)) error = "";
        String supporting;
        if (fromEnv) {
            supporting = "Key set on " + act.computers.workspaceName() + " itself";
        } else if (keySet) {
            supporting = !error.isEmpty() ? "Key saved · " + error
                    : count > 0 ? "Key saved · " + count + (count == 1 ? " model" : " models") + " in the Model list"
                    : "Key saved · no models yet";
        } else {
            supporting = "TU Wien's AI gateway. Create a key at aqueduct.ai.datalab.tuwien.ac.at → API Keys";
        }

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        if (fromEnv) {
            // Nothing to change from here.
        } else if (keySet && !aqueductEditing) {
            LinearLayout row = new LinearLayout(act);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(act.m3Button("Replace key", MainActivity.M3_BUTTON_TONAL, R.drawable.ic_key, () -> {
                aqueductEditing = true;
                aqueductDraft = "";
                repopulateOptionsCard();
            }));
            View gap = new View(act);
            row.addView(gap, new LinearLayout.LayoutParams(act.dp(MainActivity.SPACE_SM), 1));
            row.addView(act.m3Button("Remove", MainActivity.M3_BUTTON_TEXT, 0, this::confirmAqueductRemove));
            col.addView(row, MainActivity.matchWrap());
        } else {
            col.addView(aqueductKeyField(keySet), MainActivity.matchWrap());
        }
        return settingsBlock(R.drawable.ic_key, "TU Wien Aqueduct", supporting, col);
    }

    /** The key field, a pill like the dictation words' one, with Save (and Cancel when replacing). */
    private View aqueductKeyField(boolean replacing) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_XS), 0);
        box.setMinimumHeight(act.dp(40));
        EditText field = new EditText(act);
        field.setSingleLine(true);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        field.setBackground(null);
        field.setPadding(0, act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD));
        field.setHint("Paste the API key");
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setText(aqueductDraft);
        field.setSelection(field.length());
        field.setEnabled(!aqueductBusy);
        field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                aqueductDraft = e != null ? e.toString() : "";
            }
        });
        box.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Runnable save = () -> {
            if (aqueductBusy) return;
            String key = aqueductDraft.trim();
            if (key.isEmpty()) {
                act.snackbar("Paste the key from Aqueduct first", false);
                return;
            }
            saveAqueductKey(key);
        };
        field.setOnEditorActionListener((v, actionId, e) -> {
            save.run();
            return true;
        });
        if (replacing && !aqueductBusy) {
            box.addView(act.m3Button("Cancel", MainActivity.M3_BUTTON_TEXT, 0, () -> {
                aqueductEditing = false;
                aqueductDraft = "";
                repopulateOptionsCard();
            }));
        }
        TextView saveButton = act.m3Button(aqueductBusy ? "Checking\u2026" : "Save", MainActivity.M3_BUTTON_TONAL, 0, save);
        if (aqueductBusy) pulse(saveButton);
        box.addView(saveButton);
        ThemeGuard.bind(box, t -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(999));
            bg.setColor(t.surfaceContainer);
            bg.setStroke(act.dp(1), t.outlineVariant);
            SketchStyle.border(bg, act.getResources().getDisplayMetrics().density);
            box.setBackground(bg);
            field.setTextColor(t.onSurface);
            field.setHintTextColor(t.onSurfaceVariant);
        });
        return box;
    }

    private void saveAqueductKey(String key) {
        if (act.bridge == null) return;
        aqueductBusy = true;
        repopulateOptionsCard();
        act.bridge.setAqueductKey(key, new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                aqueductBusy = false;
                aqueductEditing = false;
                aqueductDraft = "";
                agentSettings = value;
                act.modelChoice.updateCatalog(value);
                JSONObject st = value.optJSONObject("aqueduct");
                int n = st != null ? st.optInt("models", 0) : 0;
                act.snackbar("Aqueduct key saved: " + n + (n == 1 ? " model" : " models") + " to pick from", false);
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                aqueductBusy = false;
                act.snackbar(message != null ? message : "Could not save the key", true);
                repopulateOptionsCard();
            }
        });
    }

    private void confirmAqueductRemove() {
        new M3Dialog.Builder(act)
                .setMessage("Remove the Aqueduct key from " + act.computers.workspaceName()
                        + "? Its models leave the Model list; chats on them go back to the default.")
                .setPositiveButton("Remove", (d, w) -> act.bridge.setAqueductKey(null,
                        new BridgeClient.Callback<JSONObject>() {
                            @Override
                            public void onSuccess(JSONObject value) {
                                if (act.isDead()) return;
                                agentSettings = value;
                                act.modelChoice.updateCatalog(value);
                                act.snackbar("Aqueduct key removed", false);
                                repopulateOptionsCard();
                            }

                            @Override
                            public void onError(String message) {
                                if (!act.isDead()) act.snackbar("Could not remove: " + message, true);
                            }
                        }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** One line under the AI group: what is happening, or how the choice applies. */
    private View agentSettingsStatus() {
        TextView status = new TextView(act);
        status.setTextColor(act.M3_ON_SURFACE_VARIANT);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_LG), 0);
        if (agentSettingsNote != null) {
            status.setText(agentSettingsNote);
        } else if (act.modelChoice.fixed) {
            status.setText("The model is set by whoever runs this computer");
        } else {
            JSONObject e = act.modelChoice.entry(act.modelChoice.deviceModel());
            String provider = e != null ? e.optString("provider", "") : "";
            status.setText("local".equals(provider)
                    ? "Runs on " + act.computers.workspaceName() + " itself: slower, no internet needed"
                    : "deepseek".equals(provider)
                    ? "Answered by DeepSeek through " + act.computers.workspaceName()
                    : "aqueduct".equals(provider)
                    ? "Answered by TU Wien's Aqueduct through " + act.computers.workspaceName()
                    : "Applies from the next message");
        }
        return status;
    }

    /** Gentle breathing for "waiting on something" labels; stops when the view goes away. */
    android.animation.Animator pulse(View v) {
        android.animation.ObjectAnimator a =
                android.animation.ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.45f);
        a.setDuration(700);
        a.setRepeatMode(ValueAnimator.REVERSE);
        a.setRepeatCount(ValueAnimator.INFINITE);
        a.setInterpolator(Motion.STANDARD);
        v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                if (!a.isStarted()) a.start();
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                a.cancel();
            }
        });
        if (v.isAttachedToWindow()) a.start();
        return a;
    }


    static int indexOf(String[] values, String value) {
        for (int i = 0; i < values.length; i++) if (values[i].equals(value)) return i;
        return -1;
    }

    /** Pull provider + model from the bridge; repaints the open settings card. */
    private void refreshAgentSettings(String note) {
        if (act.bridge == null) return;
        act.bridge.getAgentSettings(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                agentSettings = value;
                agentSettingsNote = note;
                act.modelChoice.updateCatalog(value);
                repopulateOptionsCard();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                agentSettingsNote = act.computers.workspaceName() + ": " + (message != null ? message : "unreachable");
                repopulateOptionsCard();
            }
        });
    }

    void repopulateOptionsCard() {
        if (act.optionsCard != null) populateOptionsCard(act.optionsCard);
    }

    /** Last selected index per segmented row (keyed by its labels), so a rebuilt row slides. */
    private final java.util.HashMap<String, Integer> segmentLastSelected = new java.util.HashMap<>();
    /** Tapped but not yet confirmed by the bridge: shown selected meanwhile. */
    private final java.util.HashMap<String, Integer> segmentPending = new java.util.HashMap<>();

    /**
     * Material 3 segmented picker for N options; `selected` −1 highlights none. The
     * selection is a thumb that slides to the tapped option — landing like the undo
     * scrubber's thumb — even though picking rebuilds the settings card.
     */
    View optionsSegmentRow(String[] labels, int confirmed, MainActivity.IntConsumer onPick) {
        String key = String.join("\u0000", labels);
        Integer pending = segmentPending.get(key);
        if (!agentSettingsBusy || (pending != null && pending == confirmed)) {
            segmentPending.remove(key);
            pending = null;
        }
        final int selected = pending != null ? pending : confirmed;
        Integer prev = segmentLastSelected.put(key, selected);
        final int from = prev != null ? prev : selected;

        FrameLayout frame = new FrameLayout(act);
        GradientDrawable track = new GradientDrawable();
        track.setCornerRadius(act.dp(999));
        track.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
        frame.setBackground(track);
        frame.setPadding(act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS));

        View thumb = new View(act);
        GradientDrawable tb = new GradientDrawable();
        tb.setCornerRadius(act.dp(999));
        tb.setColor(act.M3_PRIMARY_CONTAINER);
        thumb.setBackground(tb);
        thumb.setVisibility(selected >= 0 ? View.VISIBLE : View.INVISIBLE);
        // Sized from the chips on layout: MATCH_PARENT would take all the height a
        // non-scrolling parent offers.
        frame.addView(thumb, new FrameLayout.LayoutParams(0, 0));

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            boolean on = i == selected;
            TextView chip = new TextView(act);
            chip.setText(labels[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setTypeface(Typeface.create(
                    on ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            chip.setTextColor(on ? act.M3_ON_PRIMARY_CONTAINER : act.M3_ON_SURFACE_VARIANT);
            chip.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD));
            if (on) {
                android.graphics.drawable.Drawable check = act.getDrawable(R.drawable.ic_check).mutate();
                check.setTint(act.M3_ON_PRIMARY_CONTAINER);
                check.setBounds(0, 0, act.dp(16), act.dp(16));
                chip.setCompoundDrawablesRelative(check, null, null, null);
                chip.setCompoundDrawablePadding(act.dp(MainActivity.SPACE_XS));
            }
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(act.dp(999));
            mask.setColor(0x00000000);
            chip.setBackground(act.withHoverRipple(mask, false));
            chip.setOnClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.SEGMENT_TICK);
                // Slide now; the bridge confirms (or not) afterwards.
                if (!agentSettingsBusy && index != confirmed) segmentPending.put(key, index);
                onPick.accept(index);
            });
            row.addView(chip, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        frame.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            private boolean placed;

            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (selected < 0 || selected >= row.getChildCount()) return;
                View target = row.getChildAt(selected);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) thumb.getLayoutParams();
                if (lp.width != target.getWidth() || lp.height != target.getHeight()) {
                    lp.width = target.getWidth();
                    lp.height = target.getHeight();
                    thumb.setLayoutParams(lp);
                }
                if (placed) {
                    thumb.setTranslationX(target.getLeft());
                    return;
                }
                placed = true;
                View start = from >= 0 && from < row.getChildCount() ? row.getChildAt(from) : target;
                thumb.setTranslationX(start.getLeft());
                if (start != target) {
                    thumb.animate().translationX(target.getLeft())
                            .setDuration(Motion.ENTER_MS + 40).setInterpolator(Motion.LAND).start();
                    Motion.pop(target);
                } else if (prev == null) {
                    thumb.setTranslationX(target.getLeft());
                }
            }
        });
        return frame;
    }

    private String themeJustPicked;

    /**
     * Theme picker: a 3-column grid of tiles, each a tiny picture of the app in that
     * theme (its surface, a toolbar, text lines and the accent), named underneath. The
     * chosen tile wears a ring and a check badge that lands as it is picked.
     */
    private View themeSwatchRow(boolean light) {
        final int columns = 3;
        LinearLayout grid = new LinearLayout(act);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG));
        LinearLayout row = null;
        List<ThemeConfig.AppTheme> of = new ArrayList<>();
        for (ThemeConfig.AppTheme t : ThemeConfig.APP_THEMES) if (t.light == light) of.add(t);
        ThemeConfig.AppTheme[] themes = of.toArray(new ThemeConfig.AppTheme[0]);
        for (int i = 0; i < themes.length; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = MainActivity.matchWrap();
                if (i > 0) rlp.topMargin = act.dp(MainActivity.SPACE_MD);
                grid.addView(row, rlp);
            }
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % columns > 0) tlp.leftMargin = act.dp(MainActivity.SPACE_MD);
            row.addView(themeTile(themes[i]), tlp);
        }
        // Keep the last row's tiles the same width as the others.
        int rest = themes.length % columns;
        for (int i = 0; rest > 0 && i < columns - rest; i++) {
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, 0, 1f);
            sp.leftMargin = act.dp(MainActivity.SPACE_MD);
            row.addView(new View(act), sp);
        }
        return grid;
    }

    private View themeTile(ThemeConfig.AppTheme theme) {
        final String id = theme.id;
        boolean on = id.equals(act.appThemeId);

        LinearLayout tile = new LinearLayout(act);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_SM));

        // Mini app: surface, a toolbar pill, two lines of text, the accent as a FAB.
        FrameLayout preview = new FrameLayout(act);
        GradientDrawable pb = new GradientDrawable();
        pb.setCornerRadius(act.dp(14));
        pb.setColor(theme.surface | 0xFF000000);
        pb.setStroke(act.dp(on ? 3 : 1), on ? act.M3_PRIMARY : (act.M3_OUTLINE_VARIANT & 0x00FFFFFF) | 0x88000000);
        preview.setBackground(pb);
        preview.addView(themeBar(theme.surfaceContainerHighest | 0xFF000000, act.dp(10)),
                themeBarLp(act.dp(10), act.dp(10), act.dp(44), act.dp(10)));
        preview.addView(themeBar((theme.onSurfaceVariant & 0x00FFFFFF) | 0x80000000, act.dp(3)),
                themeBarLp(act.dp(10), act.dp(30), act.dp(52), act.dp(5)));
        preview.addView(themeBar((theme.onSurfaceVariant & 0x00FFFFFF) | 0x55000000, act.dp(3)),
                themeBarLp(act.dp(10), act.dp(40), act.dp(34), act.dp(5)));
        View fab = new View(act);
        GradientDrawable fb = new GradientDrawable();
        fb.setCornerRadius(act.dp(7));
        fb.setColor(theme.primaryContainer | 0xFF000000);
        fab.setBackground(fb);
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(act.dp(20), act.dp(20));
        flp.gravity = Gravity.BOTTOM | Gravity.END;
        flp.rightMargin = act.dp(9);
        flp.bottomMargin = act.dp(9);
        preview.addView(fab, flp);
        View accent = new View(act);
        GradientDrawable ab = new GradientDrawable();
        ab.setShape(GradientDrawable.OVAL);
        ab.setColor(theme.primary | 0xFF000000);
        accent.setBackground(ab);
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(act.dp(8), act.dp(8));
        alp.gravity = Gravity.BOTTOM | Gravity.END;
        alp.rightMargin = act.dp(15);
        alp.bottomMargin = act.dp(15);
        preview.addView(accent, alp);

        if (on) {
            ImageView badge = new ImageView(act);
            badge.setImageResource(R.drawable.ic_check);
            badge.setColorFilter(act.M3_ON_PRIMARY_CONTAINER, PorterDuff.Mode.SRC_IN);
            badge.setPadding(act.dp(3), act.dp(3), act.dp(3), act.dp(3));
            GradientDrawable bb = new GradientDrawable();
            bb.setShape(GradientDrawable.OVAL);
            bb.setColor(act.M3_PRIMARY_CONTAINER);
            bb.setStroke(act.dp(2), act.M3_PRIMARY);
            badge.setBackground(bb);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(act.dp(22), act.dp(22));
            blp.gravity = Gravity.TOP | Gravity.END;
            blp.topMargin = act.dp(7);
            blp.rightMargin = act.dp(7);
            preview.addView(badge, blp);
            if (id.equals(themeJustPicked)) {
                themeJustPicked = null;
                Motion.pop(preview);
                badge.setScaleX(0f);
                badge.setScaleY(0f);
                badge.animate().scaleX(1f).scaleY(1f).setStartDelay(60)
                        .setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
            }
        }
        tile.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, act.dp(64)));

        TextView label = new TextView(act);
        label.setText(theme.label);
        label.setTextColor(on ? act.M3_ON_SURFACE : act.M3_ON_SURFACE_VARIANT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTypeface(Typeface.create(on ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(2);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setPadding(act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS), 0);
        tile.addView(label, MainActivity.matchWrap());

        tile.setClickable(true);
        tile.setContentDescription(theme.label + " theme");
        GradientDrawable rb = new GradientDrawable();
        rb.setCornerRadius(act.dp(16));
        rb.setColor(0x00000000);
        tile.setBackground(act.withHoverRipple(rb, false));
        tile.setOnClickListener(v -> {
            if (id.equals(act.appThemeId)) return;
            v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
            themeJustPicked = id;
            // Repopulates the settings card with the new colours.
            act.applyAppTheme(ThemeConfig.appThemeById(id));
            act.persistence.scheduleSave();
        });
        return tile;
    }

    private View themeBar(int color, int radius) {
        View v = new View(act);
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(radius);
        d.setColor(color);
        v.setBackground(d);
        return v;
    }

    private static FrameLayout.LayoutParams themeBarLp(int left, int top, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = left;
        lp.topMargin = top;
        return lp;
    }




    /**
     * Handwriting search: a switch item whose language choice and live status fold
     * out beneath it while it is on.
     */
    private View handwritingSettingsItem() {
        if (act.handwriting == null) return null;
        LinearLayout block = new LinearLayout(act);
        block.setOrientation(LinearLayout.VERTICAL);

        final LinearLayout details = new LinearLayout(act);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setPadding(act.dp(MainActivity.SPACE_LG + 24 + MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG));

        LinearLayout langRow = new LinearLayout(act);
        langRow.setOrientation(LinearLayout.HORIZONTAL);
        langRow.setGravity(Gravity.CENTER_VERTICAL);
        final List<TextView> chips = new ArrayList<>();
        final Runnable styleChips = () -> {
            for (int i = 0; i < chips.size(); i++) {
                boolean on = HandwritingIndex.LANGUAGES[i][0].equals(act.handwriting.getLanguage());
                TextView chip = chips.get(i);
                styleFilterChip(chip, on);
            }
        };
        for (String[] lang : HandwritingIndex.LANGUAGES) {
            final String tag = lang[0];
            final TextView[] self = new TextView[1];
            TextView chip = act.panelAction(lang[1], false, () -> {
                if (tag.equals(act.handwriting.getLanguage())) return;
                act.handwriting.setLanguage(tag);
                styleChips.run();
                Motion.pop(self[0]);
                act.documents.scheduleInkIndex();
                act.persistence.scheduleSave();
            });
            self[0] = chip;
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(32));
            clp.rightMargin = act.dp(MainActivity.SPACE_SM);
            chip.setLayoutParams(clp);
            chips.add(chip);
            langRow.addView(chip);
        }
        styleChips.run();
        details.addView(langRow);

        final TextView status = act.panelHint("");
        status.setPadding(0, act.dp(MainActivity.SPACE_MD), 0, 0);
        details.addView(status);
        TextView note = act.panelHint("Recognition runs on this device. Only the language model "
                + "is downloaded, once. Documents are read as you open and write in them.");
        note.setPadding(0, act.dp(MainActivity.SPACE_XS), 0, 0);
        details.addView(note);

        details.setVisibility(act.handwriting.isEnabled() ? View.VISIBLE : View.GONE);
        status.setText(act.handwriting.getStatus());
        act.handwriting.setStatusListener(st -> status.setText(act.handwriting.getStatus()));

        LinearLayout item = settingsSwitchItem(R.drawable.ic_draw, "Handwriting search",
                "Find words you wrote by hand in search", act.handwriting.isEnabled(), on -> {
                    act.handwriting.setEnabled(on);
                    status.setText(act.handwriting.getStatus());
                    if (on) Motion.expand(details);
                    else Motion.collapse(details);
                    act.persistence.scheduleSave();
                });
        block.addView(item, MainActivity.matchWrap());
        block.addView(details, MainActivity.matchWrap());
        return block;
    }

    /** Material 3 filter chip: 8dp corners, a leading check when selected. */
    private void styleFilterChip(TextView t, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(8));
        android.graphics.drawable.Drawable check = null;
        if (on) {
            bg.setColor(act.M3_PRIMARY_CONTAINER);
            t.setTextColor(act.M3_ON_PRIMARY_CONTAINER);
            check = act.getDrawable(R.drawable.ic_check).mutate();
            check.setTint(act.M3_ON_PRIMARY_CONTAINER);
            check.setBounds(0, 0, act.dp(18), act.dp(18));
        } else {
            bg.setColor(0x00000000);
            bg.setStroke(act.dp(1), act.M3_OUTLINE_VARIANT);
            t.setTextColor(act.M3_ON_SURFACE_VARIANT);
        }
        t.setBackground(act.withHoverRipple(bg, false));
        t.setCompoundDrawablesRelative(check, null, null, null);
        t.setCompoundDrawablePadding(act.dp(MainActivity.SPACE_SM));
        t.setPadding(act.dp(on ? MainActivity.SPACE_SM : MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_LG), 0);
    }

    void dismissOptionsMenu() {
        dismissOptionsMenu(true);
    }

    void dismissOptionsMenu(boolean clearCapture) {
        if (clearCapture) act.penMapListening = 0;
        act.optionsCard = null;
        optionsShell = null;
        optionsHeader = null;
        optionsScroller = null;
        page = null;
        if (act.optionsOverlay == null) return;
        ViewGroup parent = (ViewGroup) act.optionsOverlay.getParent();
        if (parent != null) parent.removeView(act.optionsOverlay);
        act.optionsOverlay = null;
    }

    TextView optionsSectionLabel(String text) {
        TextView v = new TextView(act);
        v.setText(text);
        v.setTextColor(act.M3_PRIMARY);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setPadding(0, act.dp(MainActivity.SPACE_LG), 0, act.dp(MainActivity.SPACE_SM));
        return v;
    }

    private LinearLayout optionsBinaryRow(
            String leftLabel, String rightLabel, boolean leftOn, MainActivity.BoolConsumer onPick) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable track = new GradientDrawable();
        track.setCornerRadius(act.dp(999));
        track.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
        row.setBackground(track);
        row.setPadding(act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS));

        row.addView(m3SegmentChip(leftLabel, leftOn, () -> onPick.accept(true)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(m3SegmentChip(rightLabel, !leftOn, () -> onPick.accept(false)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private TextView m3SegmentChip(String label, boolean on, Runnable onTap) {
        TextView chip = new TextView(act);
        chip.setText(label);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        chip.setTypeface(Typeface.create(
                on ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        chip.setTextColor(on ? act.M3_ON_PRIMARY_CONTAINER : act.M3_ON_SURFACE_VARIANT);
        chip.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD + 2), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD + 2));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(999));
        bg.setColor(on ? act.M3_PRIMARY_CONTAINER : 0x00000000);
        chip.setBackground(bg);
        chip.setOnClickListener(v -> onTap.run());
        return chip;
    }
}
