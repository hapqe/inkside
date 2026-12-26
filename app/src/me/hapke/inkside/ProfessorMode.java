package me.hapke.inkside;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Professor mode (⋮ → Professor mode): the agent explains at the open page. It speaks, and
 * while it speaks it writes and draws on the page by hand, stroke by stroke, with a pointer that
 * shows what it is talking about. The professor is a small handwritten φ with eyes ({@link ProfessorFigure}),
 * animated in all it does (listening, thinking, writing, pointing, erasing, speaking); its
 * eyes follow the pen hovering over the page and close when it hovers over the professor.
 * <ul>
 * <li>A pill at the bottom (hidden in Zen mode): ask (mic, or the keyboard in keyboard mode;
 * again: send), Pause / Go on (Discard while a question is asked), ⋮ (its menu) and End.</li>
 * <li>Two fingers tapped anywhere on the page ({@link TwoFingerTaps}): once = what Pause does
 * (or, while a question is asked, send it); twice = ask (or throw the question away, or send
 * what is typed). The professor reacts at once to each ({@link ProfessorFigure#react}).</li>
 * <li>The professor can be dragged; let go, it jumps to the nearer side of the screen and
 * stays there. While it is dragged an ✕ shows at the bottom: dropped there, Professor mode
 * ends. Held still: its menu ({@link #showFigureMenu}).</li>
 * <li>The device's assistant gesture is the normal assistant (Quick chat), not the professor's.</li>
 * </ul>
 * <ul>
 * <li>Where the user holds the pen still over the page while asking counts as pointing: those
 * spots go with the question ("this", "here"), marked on the board's picture.</li>
 * <li>The professor's strokes carry a mark in the document, so it can always take away its own
 * ink (all of it on the page, an area, one colour), also of earlier sessions; never the user's.</li>
 * <li>Each question goes to the computer as a turn of its own conversation (not one of the
 * chats), with a picture of the board (what is on screen, with a grid) and what was drawn
 * ({@link #payload}); the model is the one picked for Professor mode in Settings.</li>
 * <li>The reply is read aloud ({@link VoiceMode}); the commands written in it
 * ({@link ProfessorScript}, {@link ProfessorCommand}) come here as the voice reaches them and go
 * to the pen's queue. When the pen is still busy with what came before, the voice waits there
 * (between sentences) until it has caught up: speech and writing stay together, and the writing
 * keeps a calm pace ({@link ProfessorPen}).</li>
 * <li>The pen draws over the page ({@link CodeCanvasView.LiveLayer}); each finished drawing
 * becomes ink of the document in one go ({@link CodeCanvasView#addGuestStrokes}), so it stays,
 * syncs, and can be undone (one step per answer, or more when the user changed something in
 * between). The user's own ink is never touched: the only strokes Professor mode ever takes
 * away are its own, by the handles it got for them.</li>
 * <li>Nothing is lost without a word: when no answer comes, a small card at the bottom shows
 * the question as it was heard and what the computer did with it; when no answer comes (nothing heard,
 * the computer held it back, an error, the link dropped, an empty answer, the voice failed, a
 * long wait) it says why, with Ask again ({@link #fail}).</li>
 * <li>Like speaking, typing holds the voice and the pen until the question goes.</li>
 * </ul>
 */
final class ProfessorMode implements VoiceMode.Sink {
    private final MainActivity act;

    private boolean active;
    private String convId;
    private String docPath;
    private boolean paused;
    /** The user's question is being recorded (two fingers tapped twice, or the pill's mic). */
    private boolean recording;
    private boolean transcribing;
    /** Paused for the question (not by a tap on the professor): going on after an empty recording. */
    private boolean pausedForQuestion;
    /** A turn is being answered (sent, reply not complete). */
    private boolean thinking;
    private boolean firstQuestion;
    private int turn;

    // ---- the board: the part of the page the coordinates of a turn refer to ----------------

    private static final class Board {
        final RectF world;
        /** Page units per board unit. */
        final float k;
        /** The lowest y on it (with {@link #shift}: the paper ends there). */
        final float height;
        /**
         * Board y that lies at the top of {@link #world}: more than 0 when what came next did
         * not fit on the paper and the rest of the answer flowed onto new paper, the same
         * coordinates going on there.
         */
        final float shift;
        /** Free paper from a newboard: what does not fit on it flows onto the next. */
        final boolean flows;

        Board(RectF world) {
            this(world, 0f, false);
        }

        Board(RectF world, float shift, boolean flows) {
            this.world = new RectF(world);
            this.k = world.width() / 1000f;
            this.shift = shift;
            this.height = shift + world.height() / k;
            this.flows = flows;
        }

        float x(float bx) {
            return world.left + bx * k;
        }

        float y(float by) {
            return world.top + (by - shift) * k;
        }
    }

    private Board board;
    private RectF lastSentBoard;
    private boolean movedBoard;

    // ---- what was drawn ----------------------------------------------------------------------

    private static final class Drawn {
        final String id;
        final String what;
        final RectF world;
        final List<Object> handles;

        Drawn(String id, String what, RectF world, List<Object> handles) {
            this.id = id;
            this.what = what;
            this.world = world;
            this.handles = handles;
        }
    }

    /** This session's drawings, in order; by id when they have one (a new one of the same id replaces it). */
    private final List<Drawn> drawn = new ArrayList<>();
    private final Map<String, Drawn> byId = new LinkedHashMap<>();
    private int undoStampAfterUs = Integer.MIN_VALUE;
    private int undoStampAtSend;
    private boolean committedThisTurn;

    private JSONArray events = new JSONArray();
    private JSONArray problems = new JSONArray();
    private final StringBuilder heard = new StringBuilder();

    // ---- the pen -----------------------------------------------------------------------------

    private static final int JOB_DRAW = 0, JOB_POINT = 1, JOB_ERASE = 2, JOB_NEWBOARD = 3;
    /** How long the pointer stays on what it shows, and the pen rests after each drawing (a calm pace). */
    private static final float POINT_DWELL_MS = 850f, REST_AFTER_DRAWING_MS = 260f;

    private final class Job {
        final ProfessorCommand cmd;
        final String source;
        final int kind;
        /** The voice was held for this one: it goes on when this starts. */
        boolean releasesHold;
        // Set when it starts:
        boolean started;
        float elapsed;
        /** Strokes in page coordinates, with when each starts and ends (ms into the job). */
        List<float[]> strokes;
        float[] cum;
        float[] t0, t1;
        float total;
        float width;
        int color;
        String colorName;
        /** Pointer travel: from, to (page coordinates). */
        float fromX, fromY, toX, toY;
        float ringR;
        long waitUntil;
        /** New board: the paper it moves to (null: a page being added, at {@link #newPage}). */
        RectF region;
        /** New board on a page being added: its index once it is there; whether adding it failed. */
        int newPage = -1;
        boolean newPageFailed;
        boolean ringShown;
        /** Erase: the strokes it takes away, where they are, how long the travel and scrub take. */
        List<Object> eraseHandles;
        RectF eraseBox;
        float travelMs, scrubMs;
        boolean removed;
        /** Erase by id: the drawing (else drawings are found by what of them is left). */
        Drawn eraseDrawn;
        /** A newboard of the app's own: the answer flows on, this board y at the new paper's top (else −1). */
        float flowShift = -1f;
        /** Draw: already moved on to new paper once (never again: a drawing taller than paper stays). */
        boolean flowed;

        Job(ProfessorCommand cmd, String source, int kind) {
            this.cmd = cmd;
            this.source = source;
            this.kind = kind;
        }
    }

    private final ArrayDeque<Job> queue = new ArrayDeque<>();

    /** Erased ink fading out while the eraser scrubs over it (drawn over the page). */
    private static final class Fade {
        final List<CodeCanvasView.GuestInk> ink;
        final long start;
        final float ms;

        Fade(List<CodeCanvasView.GuestInk> ink, long start, float ms) {
            this.ink = ink;
            this.start = start;
            this.ms = ms;
        }
    }

    private final List<Fade> fades = new ArrayList<>();
    private boolean inkWasMoving;
    private Job job;
    /** Finished drawings that could not become ink yet (the user was writing): retried. */
    private final List<Job> pendingCommit = new ArrayList<>();
    private long lastFrame;
    private HandFont font;
    private boolean fontLoading;

    // ---- the pointer ---------------------------------------------------------------------------

    private boolean pointerShown;
    private float pointerX, pointerY;
    /** Showing (point): ring around a spot, since when, how big (page units). */
    private float ringX, ringY, ringR;
    private long ringStart = -1;
    private final Paint inkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ProfessorFigure figure = new ProfessorFigure();
    /** Where the professor stands, drawn over the canvas (it moves without the page redrawing). */
    private View avatar;
    /** The pen hovering over the page (canvas view coordinates), and when last. */
    private float hoverX = Float.NaN, hoverY = Float.NaN;
    private long hoverAt;
    /**
     * Where the user held the pen still over the page while asking (page coordinates, in
     * order): "this", "here" in the question point there.
     */
    private final List<float[]> pointed = new ArrayList<>();
    private float dwellX = Float.NaN, dwellY = Float.NaN;
    private long dwellSince;
    private boolean dwellTaken;
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path strokePath = new Path();

    // ---- the control: the pill, two-finger taps, the professor dragged --------------------------

    /** Keyboard mode (pref, per device): asking types the question instead of speaking it. */
    private static final String INPUT_PREF = "professorKeyboard";
    /** Where the professor rests (pref, per device): the left side or the right, and how far down (0…1). */
    private static final String SIDE_PREF = "professorSideLeft", HEIGHT_PREF = "professorRestY";
    private LinearLayout pill;
    private final GradientDrawable pillBg = new GradientDrawable();
    private ImageView talkBtn, discardBtn, pauseBtn, moreBtn, closeBtn;
    /** The pill is on screen (or on its way in). */
    private boolean pillShown;
    /** Dropped here while dragged, the professor ends Professor mode. */
    private ImageView dropTarget;
    private final GradientDrawable dropBg = new GradientDrawable();
    private boolean dropShown, dropHot;
    /** The touch on its way went down on the professor (a drag, or a hold for its menu). */
    private boolean figureTouch;
    private boolean dragging, figureMenuShown;
    private float downX, downY, grabDx, grabDy, dragX, dragY;
    /** Let go after a drag: it jumps from where it was let go to where it rests, from then on. */
    private long snapStart = -1;
    private float snapFromX, snapFromY;
    private static final long SNAP_MS = 420L;
    /** A two-finger tap whose single meaning waits: it may still be the first of two. */
    private boolean singleHeld;
    /** Counts questions started: a discarded one's words, when they still come, are dropped. */
    private int talkGen;
    private float micLevel;
    /** The column at the bottom (card, typing field): lifted above the keyboard. */
    private LinearLayout column;
    private FrameLayout canvasArea;

    // ---- the typing field (keyboard mode): asking opens it, asking again sends -------------------

    private LinearLayout typeBar;
    private final GradientDrawable typeBg = new GradientDrawable();
    private android.widget.EditText typeField;
    private ImageView typeSendBtn, typeCloseBtn;
    /** The typing field is open. */
    private boolean typing;

    // ---- the card at the bottom: the question, what happens to it, why no answer came ----

    private static final int NOTE_HIDDEN = 0, NOTE_WAITING = 1, NOTE_FAILED = 2;
    /** Waiting this long without the answer starting: the card says so and offers Ask again. */
    private static final long SLOW_MS = 45_000L;

    private LinearLayout note;
    private final GradientDrawable noteBg = new GradientDrawable();
    private TextView noteTitle, noteBody, noteQuestion;
    private LinearLayout noteButtons;
    private int noteState = NOTE_HIDDEN;
    private String noteTitleText = "", noteBodyText = "";
    /** The note's action (Ask again), or null: none. */
    private String retryLabel;
    private Runnable retryAction;
    /** The last question sent, and its turn id (sent again after a dropped link: the computer follows that run). */
    private String lastQuestion;
    private String lastTurnId;
    private long askedAt;
    /** What the computer said it is doing with the question ("checking…", a file being read). */
    private String turnStatus;
    /** This turn's answer has been heard or seen: something was said or drawn. */
    private boolean turnHadOutput;
    /** The reading ended without output, but the pen still has commands: checked when it is done. */
    private boolean checkEmptyAfterPen;

    ProfessorMode(MainActivity act) {
        this.act = act;
    }

    boolean isActive() {
        return active;
    }

    /** Professor mode needs a computer (voice, the agent) and an open document. */
    boolean available() {
        return act.aiEnabled && act.bridge != null && act.computers.hasHost()
                && act.canvas != null && act.canvas.hasDocument();
    }

    // ---- the professor, the card and the typing field over the canvas -------------------------

    /** Builds the pill, the professor, the card and the typing field into the canvas area (once, from MainActivity's layout). */
    void attach(FrameLayout frame) {
        buildPill();
        buildNote();
        buildTypeBar();
        canvasArea = frame;
        // The professor, over the page and under the card.
        avatar = new View(act) {
            @Override
            protected void onDraw(Canvas c) {
                drawAvatar(c, this);
            }
        };
        avatar.setWillNotDraw(false);
        // Not clickable: it would take the hovering pen (and every touch) from the page. It
        // takes only touches that go down on the professor (onFigureTouch: drag, hold).
        avatar.setClickable(false);
        avatar.setOnTouchListener((v, ev) -> onFigureTouch(ev));
        avatar.setFocusable(false);
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        avatar.setVisibility(View.GONE);
        frame.addView(avatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // The card sits above the pill, the typing field under it; the column itself takes no
        // touches. Its padding is room for their shadows (they were cut off at its edge).
        column = new LinearLayout(act);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        int shadowRoom = act.dp(MainActivity.SPACE_XL + MainActivity.SPACE_SM);
        column.setPadding(shadowRoom, shadowRoom, shadowRoom, shadowRoom);
        column.setClipToPadding(false);
        column.setClipChildren(false);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.bottomMargin = act.dp(MainActivity.SPACE_XL);
        noteLp.leftMargin = noteLp.rightMargin = act.dp(MainActivity.SPACE_XL);
        column.addView(note, noteLp);
        column.addView(pill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // The typing field goes under the pill: right on top of the keyboard.
        LinearLayout.LayoutParams typeLp = new LinearLayout.LayoutParams(
                act.dp(560), ViewGroup.LayoutParams.WRAP_CONTENT);
        typeLp.topMargin = act.dp(MainActivity.SPACE_MD);
        column.addView(typeBar, typeLp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = Math.max(0, act.dp(24) - shadowRoom);
        frame.addView(column, lp);

        // The ✕ the professor can be dropped on, where the pill is (the pill steps aside).
        dropTarget = new ImageView(act);
        dropTarget.setImageResource(R.drawable.ic_close);
        dropTarget.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int dropPad = act.dp(MainActivity.SPACE_LG);
        dropTarget.setPadding(dropPad, dropPad, dropPad, dropPad);
        dropBg.setShape(GradientDrawable.OVAL);
        dropTarget.setBackground(dropBg);
        dropTarget.setVisibility(View.GONE);
        dropTarget.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(act.dp(64), act.dp(64));
        dlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        dlp.bottomMargin = act.dp(32);
        frame.addView(dropTarget, dlp);

        act.canvas.setPenHoverListener(this::onPenHover);
        ThemeGuard.bind(pill, theme -> paintControl());
        ThemeGuard.bind(dropTarget, theme -> paintDropTarget());
        ThemeGuard.bind(note, theme -> paintNote());
        ThemeGuard.bind(typeBar, theme -> paintTypeBar());
    }

    /** The pill: ask (mic or keyboard; send), Pause / Go on (Discard while asking), ⋮, End. */
    private void buildPill() {
        pill = new LinearLayout(act);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS),
                act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS));
        pill.setVisibility(View.GONE);
        pillBg.setCornerRadius(act.dp(999));
        pill.setBackground(pillBg);
        SketchStyle.elevate(pill, 6);
        pill.setClickable(true);

        talkBtn = act.iconBtn(R.drawable.ic_mic, this::onAskButton);
        pill.addView(talkBtn, act.iconLp());
        // While the question is recorded or transcribed: throw it away (in Pause's place).
        discardBtn = act.iconBtn(R.drawable.ic_delete, this::discardQuestion);
        discardBtn.setContentDescription("Discard my question");
        discardBtn.setVisibility(View.GONE);
        pill.addView(discardBtn, act.iconLp());
        pauseBtn = act.iconBtn(R.drawable.ic_pause, () -> setPaused(!paused));
        pill.addView(pauseBtn, act.iconLp());
        moreBtn = act.iconBtn(R.drawable.ic_more, () -> showFigureMenu(moreBtn));
        moreBtn.setContentDescription("More: mode, voice, professors");
        pill.addView(moreBtn, act.iconLp());
        closeBtn = act.iconBtn(R.drawable.ic_close, this::end);
        closeBtn.setContentDescription("End Professor mode");
        LinearLayout.LayoutParams last = act.iconLp();
        last.setMargins(0, 0, 0, 0);
        pill.addView(closeBtn, last);
    }

    /** The pill's ask button: speaks or types the question, and sends it the second time. */
    private void onAskButton() {
        if (!active) return;
        if (typing) {
            sendTyped();
            return;
        }
        if (!recording && !transcribing && keyboardMode()) openTyping();
        else onTalk();
    }

    /** The pill is shown while Professor mode is on, except in Zen mode and while the professor is dragged. */
    private void updatePill() {
        if (pill == null) return;
        boolean want = active && !act.zenMode && !dragging;
        if (want == pillShown) return;
        pillShown = want;
        pill.animate().cancel();
        if (want) {
            paintControl();
            if (pill.getVisibility() != View.VISIBLE) {
                pill.setVisibility(View.VISIBLE);
                pill.setAlpha(0f);
                pill.setTranslationY(act.dp(16));
            }
            pill.animate().alpha(1f).translationY(0f).setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
        } else {
            pill.animate().alpha(0f).translationY(act.dp(16)).setDuration(Motion.EXIT_MS)
                    .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                    .withEndAction(() -> {
                        if (!pillShown) pill.setVisibility(View.GONE);
                    }).start();
        }
    }

    /** Zen mode came or went (ZenMode): the pill hides in it, and comes back after. */
    void onZenChanged() {
        updatePill();
    }

    /** The typing field: a rounded bar with the question, Send and Close. */
    private void buildTypeBar() {
        typeBar = new LinearLayout(act);
        typeBar.setOrientation(LinearLayout.HORIZONTAL);
        typeBar.setGravity(Gravity.CENTER_VERTICAL);
        typeBar.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_XS),
                act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS));
        typeBar.setVisibility(View.GONE);
        typeBar.setClickable(true);
        typeBg.setCornerRadius(act.dp(28));
        typeBar.setBackground(typeBg);

        typeField = new android.widget.EditText(act);
        typeField.setHint("Ask Professor\u2026");
        typeField.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        typeField.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        // Wraps instead of scrolling sideways, and the keyboard's action key sends.
        typeField.setHorizontallyScrolling(false);
        typeField.setMaxLines(5);
        typeField.setMinHeight(act.dp(40));
        typeField.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        typeField.setBackground(null);
        typeField.setPadding(0, act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        typeField.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendTyped();
                return true;
            }
            return false;
        });
        typeField.setOnClickListener(v -> showKeyboard());
        typeBar.addView(typeField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        typeSendBtn = act.iconBtn(R.drawable.ic_send, this::sendTyped);
        typeSendBtn.setContentDescription("Send my question");
        typeBar.addView(typeSendBtn, act.iconLp());
        typeCloseBtn = act.iconBtn(R.drawable.ic_close, () -> closeTyping(true));
        typeCloseBtn.setContentDescription("Close the typing field");
        LinearLayout.LayoutParams last = act.iconLp();
        last.setMargins(0, 0, 0, 0);
        typeBar.addView(typeCloseBtn, last);
    }

    private void paintTypeBar() {
        if (typeBar == null) return;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        typeBg.setColor(t.surfaceContainerHighest | 0xFF000000);
        SketchStyle.elevate(typeBar, 6);
        typeField.setTextColor(t.onSurface | 0xFF000000);
        typeField.setHintTextColor(t.onSurfaceVariant | 0xFF000000);
        act.applyIconSelected(typeSendBtn, false);
        act.applyIconSelected(typeCloseBtn, false);
    }

    // ---- typing the question -------------------------------------------------------------------

    /** The typing field opens with the keyboard; like speaking, it holds the voice and the pen. */
    private void openTyping() {
        if (!active || typeBar == null || typing) return;
        if (recording) {
            // Typing instead of speaking: the recording is dropped, the pause it made stays.
            if (act.dictation.recordingForExternal()) act.dictation.stopVoiceRecording(false);
            talkGen++;
            recording = false;
        }
        typing = true;
        react(ProfessorFigure.REACT_TYPE);
        startPointing();
        if (!paused) {
            pausedForQuestion = true;
            setPausedInternal(true);
        }
        if (noteState == NOTE_FAILED) hideNote();
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) typeBar.getLayoutParams();
        int room = canvasArea != null && canvasArea.getWidth() > 0
                ? canvasArea.getWidth() - 2 * act.dp(MainActivity.SPACE_LG) - column.getPaddingLeft() - column.getPaddingRight()
                : act.dp(560);
        int w = Math.min(act.dp(560), room);
        if (lp.width != w) {
            lp.width = w;
            typeBar.setLayoutParams(lp);
        }
        paintTypeBar();
        typeBar.animate().cancel();
        typeBar.setVisibility(View.VISIBLE);
        typeBar.setAlpha(0f);
        typeBar.setTranslationY(act.dp(12));
        typeBar.animate().alpha(1f).translationY(0f).setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
        typeField.setSelection(typeField.length());
        showKeyboard();
        paintControl();
    }

    /** Sends what was typed (nothing typed: the field just closes). */
    private void sendTyped() {
        if (!typing || typeField == null) return;
        String q = typeField.getText().toString().trim();
        if (q.isEmpty()) {
            closeTyping(true);
            return;
        }
        typeField.setText("");
        react(ProfessorFigure.REACT_SEND);
        closeTyping(false);
        ask(q);
    }

    /**
     * The typing field closes (what is in it stays for next time); {@code resume}: the voice
     * and the pen go on where they were held for the question.
     */
    private void closeTyping(boolean resume) {
        if (!typing) return;
        typing = false;
        if (typeField != null) {
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(typeField.getWindowToken(), 0);
            typeField.clearFocus();
        }
        if (typeBar != null) {
            typeBar.animate().cancel();
            typeBar.animate().alpha(0f).translationY(act.dp(12)).setDuration(Motion.EXIT_MS)
                    .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                    .withEndAction(() -> {
                        if (!typing) typeBar.setVisibility(View.GONE);
                        typeBar.setAlpha(1f);
                        typeBar.setTranslationY(0f);
                    }).start();
        }
        if (resume && active && pausedForQuestion && !recording && !transcribing) {
            pausedForQuestion = false;
            setPausedInternal(false);
        }
        paintControl();
    }

    /**
     * Asked for explicitly (not SHOW_IMPLICIT, which keyboards may ignore), and again once the
     * field is laid out and focused, as {@link InlineTextEditor} does.
     */
    private void showKeyboard() {
        requestKeyboard();
        typeField.post(this::requestKeyboard);
        typeField.postDelayed(() -> {
            android.view.WindowInsets wi = typeField.getRootWindowInsets();
            if (wi == null || !wi.isVisible(android.view.WindowInsets.Type.ime())) requestKeyboard();
        }, 250L);
    }

    private void requestKeyboard() {
        if (!typing || typeField == null || !typeField.isAttachedToWindow()) return;
        if (!typeField.hasFocus()) typeField.requestFocus();
        android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(typeField, 0);
        android.view.WindowInsetsController wic = typeField.getWindowInsetsController();
        if (wic != null) wic.show(android.view.WindowInsets.Type.ime());
    }

    /**
     * The keyboard covers {@code rootPx} of the app's bottom (MainActivity): the column moves up
     * by what of it lies over the canvas area, so the field sits right on top of the keyboard.
     */
    void onKeyboardOverlap(int rootPx) {
        if (column == null || canvasArea == null) return;
        int lift = 0;
        if (rootPx > 0) {
            int[] f = new int[2];
            int[] r = new int[2];
            canvasArea.getLocationOnScreen(f);
            View root = canvasArea.getRootView();
            root.getLocationOnScreen(r);
            int gap = Math.max(0, (r[1] + root.getHeight()) - (f[1] + canvasArea.getHeight()));
            int over = Math.max(0, rootPx - gap);
            int margin = ((FrameLayout.LayoutParams) column.getLayoutParams()).bottomMargin + column.getPaddingBottom();
            lift = Math.max(0, over - margin + act.dp(MainActivity.SPACE_SM));
        }
        column.setTranslationY(-lift);
    }

    private void buildNote() {
        note = new LinearLayout(act);
        note.setOrientation(LinearLayout.VERTICAL);
        note.setPadding(act.dp(MainActivity.SPACE_XL + 4), act.dp(MainActivity.SPACE_LG + 2),
                act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_LG));
        note.setVisibility(View.GONE);
        note.setClickable(true);
        noteBg.setCornerRadius(act.dp(16));
        note.setBackground(noteBg);
        note.setMinimumWidth(act.dp(260));

        noteTitle = new TextView(act);
        noteTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
        noteTitle.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        noteTitle.setMaxWidth(act.dp(460));
        note.addView(noteTitle);

        noteBody = new TextView(act);
        noteBody.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        noteBody.setMaxLines(7);
        noteBody.setEllipsize(android.text.TextUtils.TruncateAt.END);
        noteBody.setMaxWidth(act.dp(460));
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = act.dp(MainActivity.SPACE_XS);
        note.addView(noteBody, bodyLp);

        noteQuestion = new TextView(act);
        noteQuestion.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        noteQuestion.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.ITALIC));
        noteQuestion.setMaxLines(3);
        noteQuestion.setEllipsize(android.text.TextUtils.TruncateAt.END);
        noteQuestion.setMaxWidth(act.dp(460));
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.topMargin = act.dp(MainActivity.SPACE_SM);
        note.addView(noteQuestion, qLp);

        noteButtons = new LinearLayout(act);
        noteButtons.setOrientation(LinearLayout.HORIZONTAL);
        noteButtons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = act.dp(MainActivity.SPACE_MD);
        note.addView(noteButtons, bLp);
    }

    /** Fills the card from its state (and the theme: the buttons are made anew with its colours). */
    private void paintNote() {
        if (note == null) return;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        noteBg.setColor(t.surfaceContainerHigh | 0xFF000000);
        SketchStyle.elevate(note, 4);
        noteTitle.setTextColor(t.onSurface | 0xFF000000);
        noteBody.setTextColor(t.onSurfaceVariant | 0xFF000000);
        noteQuestion.setTextColor(t.onSurfaceVariant | 0xFF000000);
        noteTitle.setText(noteTitleText);
        noteBody.setText(noteBodyText);
        noteBody.setVisibility(noteBodyText.isEmpty() ? View.GONE : View.VISIBLE);
        String q = lastQuestion != null ? lastQuestion.trim() : "";
        if (q.length() > 300) q = q.substring(0, 300) + "…";
        boolean showQ = !q.isEmpty() && noteState == NOTE_FAILED && retryAction != null && retryIsAsk;
        noteQuestion.setText(showQ ? "You asked: \u201C" + q + "\u201D" : "");
        noteQuestion.setVisibility(showQ ? View.VISIBLE : View.GONE);
        noteButtons.removeAllViews();
        if (noteState == NOTE_FAILED) {
            noteButtons.addView(act.m3Button("Dismiss", MainActivity.M3_BUTTON_TEXT, 0, this::hideNote));
        }
        if (retryAction != null && retryLabel != null) {
            final Runnable r = retryAction;
            noteButtons.addView(act.m3Button(retryLabel, MainActivity.M3_BUTTON_FILLED, 0, () -> {
                hideNote();
                r.run();
            }));
        }
        noteButtons.setVisibility(noteButtons.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        note.setVisibility(noteState == NOTE_HIDDEN || !active ? View.GONE : View.VISIBLE);
    }

    /** The Ask again of the card sends {@link #lastQuestion} again (not: records a new one). */
    private boolean retryIsAsk;

    private void showNote(int state, String title, String body, String actionLabel, Runnable action, boolean actionAsks) {
        if (note != null) {
            // A card on its way out comes back as it is.
            note.animate().cancel();
            note.setAlpha(1f);
            note.setTranslationY(0f);
        }
        boolean wasShown = note != null && note.getVisibility() == View.VISIBLE && noteState != NOTE_HIDDEN;
        noteState = state;
        noteTitleText = title != null ? title : "";
        noteBodyText = body != null ? body.trim() : "";
        retryLabel = actionLabel;
        retryAction = action;
        retryIsAsk = actionAsks;
        paintNote();
        if (note == null || !active) return;
        if (!wasShown) {
            note.setAlpha(0f);
            note.setTranslationY(act.dp(8));
            note.animate().alpha(1f).translationY(0f).setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
        } else if (state == NOTE_FAILED) {
            Motion.pop(note);
        }
    }

    private void hideNote() {
        act.saveHandler.removeCallbacks(slowCheck);
        if (noteState == NOTE_HIDDEN) return;
        noteState = NOTE_HIDDEN;
        retryAction = null;
        retryLabel = null;
        if (note == null) return;
        note.animate().cancel();
        note.animate().alpha(0f).translationY(act.dp(8)).setDuration(Motion.EXIT_MS)
                .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                .withEndAction(() -> {
                    if (noteState == NOTE_HIDDEN) note.setVisibility(View.GONE);
                    note.setAlpha(1f);
                    note.setTranslationY(0f);
                }).start();
    }

    /** Waiting for the answer to {@link #lastQuestion}: what the computer is doing now. */
    private void showWaiting() {
        String q = lastQuestion != null ? lastQuestion.trim() : "";
        if (q.length() > 200) q = q.substring(0, 200) + "…";
        String status = turnStatus != null && !turnStatus.isEmpty() ? turnStatus : "sending…";
        if ("checking…".equals(status)) status = "checking…";
        long waited = (SystemClock.uptimeMillis() - askedAt) / 1000L;
        boolean slow = waited * 1000L >= SLOW_MS;
        String body = slow
                ? "No answer yet after " + waited + " s (" + status + "). You can keep waiting or ask again."
                : status;
        showNote(NOTE_WAITING, "\u201C" + q + "\u201D", body,
                slow ? "Ask again" : null, slow ? () -> retryLast(false) : null, true);
    }

    private final Runnable slowCheck = new Runnable() {
        @Override
        public void run() {
            if (!active || !thinking || turnHadOutput || noteState == NOTE_FAILED) return;
            showWaiting();
            act.saveHandler.postDelayed(this, 15_000L);
        }
    };

    /** The answer has begun (words or drawing): the waiting card goes. */
    private void answerStarted() {
        turnHadOutput = true;
        checkEmptyAfterPen = false;
        hideWaiting();
    }

    private void hideWaiting() {
        if (noteState == NOTE_WAITING) hideNote();
    }

    /**
     * No answer came: the card says why ({@code title}, {@code why}) and offers Ask again, which
     * sends the same question once more ({@code sameTurn}: the same turn, so that the computer
     * hands over the run it still has instead of starting another).
     */
    private void fail(String title, String why, boolean sameTurn) {
        android.util.Log.i("InksideProfessor", "no answer: " + title + (why != null ? " — " + why : ""));
        boolean canAsk = lastQuestion != null && !lastQuestion.trim().isEmpty();
        showNote(NOTE_FAILED, title, why, canAsk ? "Ask again" : null,
                canAsk ? () -> retryLast(sameTurn) : null, true);
    }

    /** Nothing to send (nothing heard, transcription failed): Ask again records anew. */
    private void failRecording(String title, String why) {
        android.util.Log.i("InksideProfessor", "no question: " + title + (why != null ? " — " + why : ""));
        showNote(NOTE_FAILED, title, why, "Ask again", () -> {
            if (!recording && !transcribing) onTalk();
        }, false);
    }

    private void retryLast(boolean sameTurn) {
        if (!active || lastQuestion == null) return;
        ask(lastQuestion, sameTurn ? lastTurnId : null);
    }

    /** The pill as things are (and the professor's next frame, at once). */
    private void paintControl() {
        if (avatar != null) avatar.invalidate();
        if (pill == null) return;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        pillBg.setColor(t.surfaceContainerHighest | 0xFF000000);
        SketchStyle.elevate(pill, 6);
        boolean sends = recording || typing;
        act.applyIconSelected(talkBtn, sends);
        talkBtn.setImageResource(sends ? R.drawable.ic_send
                : keyboardMode() ? R.drawable.ic_keyboard : R.drawable.ic_mic);
        // A discarded question still being transcribed holds the microphone a moment longer.
        boolean busyMic = transcribing || (!recording && !typing && act.voiceTranscribing);
        talkBtn.setAlpha(busyMic ? 0.45f : 1f);
        talkBtn.setEnabled(!busyMic);
        talkBtn.setContentDescription(sends ? "Send my question"
                : keyboardMode() ? "Type a question" : "Ask: tap to speak, tap again to send");
        if (!recording) {
            talkBtn.setScaleX(1f);
            talkBtn.setScaleY(1f);
        }
        // Asking: Discard takes Pause's place.
        boolean asking = recording || transcribing;
        if (asking != (discardBtn.getVisibility() == View.VISIBLE)) {
            discardBtn.setVisibility(asking ? View.VISIBLE : View.GONE);
            pauseBtn.setVisibility(asking ? View.GONE : View.VISIBLE);
            Motion.pop(asking ? discardBtn : pauseBtn);
        }
        act.applyIconSelected(discardBtn, false);
        boolean held = paused && !pausedForQuestion;
        act.applyIconSelected(pauseBtn, held);
        pauseBtn.setImageResource(held ? R.drawable.ic_play : R.drawable.ic_pause);
        pauseBtn.setContentDescription(held ? "Go on" : "Pause");
        act.applyIconSelected(moreBtn, false);
        act.applyIconSelected(closeBtn, false);
    }

    /** The recording's loudness: the professor's sound waves and the send button follow it. */
    void onMicLevel(float level) {
        micLevel = micLevel * 0.6f + Math.max(0f, Math.min(1f, level)) * 0.4f;
        if (talkBtn != null && recording) {
            float sc = 1f + micLevel * 0.18f;
            talkBtn.setScaleX(sc);
            talkBtn.setScaleY(sc);
        }
    }

    /** The professor shows at once what the user just did (a hop, a badge). */
    private void react(int kind) {
        figure.react(kind, SystemClock.uptimeMillis());
        if (avatar != null) avatar.postInvalidateOnAnimation();
    }

    // ---- start and end -----------------------------------------------------------------------

    /** ⋮ → Professor mode: a new professor. */
    void start() {
        start(null);
    }

    /** {@code resume}: a past professor taken up again (its conversation goes on), or null: a new one. */
    private void start(Session resume) {
        if (active) return;
        if (!available()) {
            act.snackbar(act.canvas != null && act.canvas.hasDocument()
                    ? "Professor mode needs a connected computer" : "Open a document first", false);
            return;
        }
        if (avatar == null || pill == null) return;
        active = true;
        convId = resume != null ? resume.id : newConvId();
        resumed = resume;
        docPath = act.canvas.getDocumentPath();
        paused = false;
        recording = transcribing = pausedForQuestion = thinking = false;
        firstQuestion = resume == null;
        turn = 0;
        board = null;
        lastSentBoard = null;
        movedBoard = false;
        drawn.clear();
        byId.clear();
        queue.clear();
        job = null;
        pendingCommit.clear();
        events = new JSONArray();
        problems = new JSONArray();
        heard.setLength(0);
        undoStampAfterUs = Integer.MIN_VALUE;
        pointerShown = false;
        ringStart = -1;
        fades.clear();
        pointed.clear();
        lastQuestion = null;
        lastTurnId = null;
        turnStatus = null;
        noteState = NOTE_HIDDEN;
        retryAction = null;
        retryLabel = null;
        paintNote();
        loadFont();
        VoiceMode.get(act).stop();
        VoiceMode.get(act).setProfessor(convId, this);
        VoiceMode.get(act).setPaused(false);
        VoiceMode.get(act).setHeld(false);
        act.bridge.warmTts();
        act.canvas.setLiveLayer(this::drawLive);
        dragging = false;
        singleHeld = false;
        snapStart = -1;
        paintControl();
        showAvatar();
        updatePill();
        act.syncProfessorButton();
        act.saveHandler.removeCallbacks(tick);
        act.saveHandler.post(tick);
    }

    private static String newConvId() {
        return "professor-" + Long.toHexString(System.currentTimeMillis()) + Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    /** Cancel: the voice and the pen stop; what is drawn stays on the page. */
    void end() {
        if (!active) return;
        active = false;
        act.saveHandler.removeCallbacks(tick);
        act.saveHandler.removeCallbacks(singleTap);
        act.saveHandler.removeCallbacks(figureHold);
        singleHeld = false;
        dragging = false;
        figureTouch = false;
        hideDropTarget(true);
        updatePill();
        act.syncProfessorButton();
        talkGen++;
        if (recording && act.dictation.recordingForExternal()) act.dictation.stopVoiceRecording(false);
        closeTyping(false);
        if (typeBar != null) typeBar.setVisibility(View.GONE);
        recording = transcribing = false;
        if (thinking && act.bridge != null) cancelTurn();
        thinking = false;
        VoiceMode.get(act).setProfessor(null, null);
        VoiceMode.get(act).setPaused(false);
        VoiceMode.get(act).setHeld(false);
        // The drawing under way stops where it is: what is drawn of it stays.
        if (job != null && job.kind == JOB_DRAW && job.started) commitPartial(job);
        if (job != null && job.kind == JOB_ERASE && job.started) finishErase(job);
        job = null;
        queue.clear();
        for (Job p : pendingCommit) commit(p, true);
        pendingCommit.clear();
        fades.clear();
        if (act.canvas != null) act.canvas.setLiveLayer(null);
        hideAvatar();
        act.saveHandler.removeCallbacks(slowCheck);
        noteState = NOTE_HIDDEN;
        if (note != null) note.setVisibility(View.GONE);
        act.persistence.scheduleSave();
    }

    // ---- the app in front or not ---------------------------------------------------------------

    void onAppResumed() {
        // Nothing to do: Professor mode stays paused until the user lets it go on.
    }

    /** The app left the screen: Professor mode pauses (and never records in the background). */
    void onAppPaused() {
        if (!active) return;
        if (recording) {
            talkGen++;
            if (act.dictation.recordingForExternal()) act.dictation.stopVoiceRecording(false);
            recording = false;
            pausedForQuestion = false;
        }
        setPaused(true);
    }

    private void cancelTurn() {
        cancelTurn(null);
    }

    /**
     * Stops the turn under way on the computer; {@code then} runs once the computer has taken
     * the stop (or could not be asked). A question asked in its place waits for that: sent at
     * the same time, the stop could arrive after it and stop the new question instead.
     */
    private void cancelTurn(Runnable then) {
        final String id = convId;
        VoiceMode.get(act).replyAbandoned(id);
        act.bridge.dropChatStream(id);
        act.bridge.cancelChat(id, new BridgeClient.Callback<Boolean>() {
            @Override
            public void onSuccess(Boolean value) {
                if (then != null) then.run();
            }

            @Override
            public void onError(String message) {
                if (then != null) then.run();
            }
        });
    }

    // ---- the buttons -------------------------------------------------------------------------

    private void onTalk() {
        if (!active || transcribing) return;
        if (!recording) {
            // Speaking instead of typing: the field closes (keeping what was typed), the pause stays.
            if (typing) closeTyping(false);
            // Speaking cuts in: the voice and the pen wait while the question is asked.
            if (!paused) {
                pausedForQuestion = true;
                setPausedInternal(true);
            }
            final int gen = ++talkGen;
            BridgeClient.Callback<String> words = new BridgeClient.Callback<String>() {
                @Override
                public void onSuccess(String text) {
                    if (!active) return;
                    if (gen != talkGen) {
                        // Discarded: its words go nowhere.
                        paintControl();
                        return;
                    }
                    recording = false;
                    transcribing = false;
                    String q = text == null ? "" : text.trim();
                    if (q.isEmpty()) {
                        // Nothing heard: it goes on where it was, and says so.
                        if (pausedForQuestion) {
                            pausedForQuestion = false;
                            setPausedInternal(false);
                        }
                        paintControl();
                        failRecording("Didn't catch a question",
                                "The recording came back without words: too short, too quiet, or the microphone heard nothing.");
                        return;
                    }
                    ask(q);
                }

                @Override
                public void onError(String message) {
                    if (!active) return;
                    if (gen != talkGen) {
                        paintControl();
                        return;
                    }
                    recording = false;
                    transcribing = false;
                    failRecording("Your question could not be turned into text",
                            message != null && !message.isEmpty() ? message : "The transcription failed.");
                    if (pausedForQuestion) {
                        pausedForQuestion = false;
                        setPausedInternal(false);
                    }
                    paintControl();
                }
            };
            if (act.dictation.startFor(words)) {
                recording = true;
                react(ProfessorFigure.REACT_LISTEN);
                startPointing();
                if (noteState == NOTE_FAILED) hideNote();
            } else if (pausedForQuestion && act.voiceRecorder == null) {
                // Could not record (busy, or the permission prompt is up): back as it was.
                pausedForQuestion = false;
                setPausedInternal(false);
            }
            paintControl();
            return;
        }
        // Second tap: what was said is transcribed, then sent.
        if (act.dictation.recordingForExternal()) {
            transcribing = true;
            act.dictation.stopVoiceRecording(true);
        }
        recording = false;
        react(ProfessorFigure.REACT_SEND);
        paintControl();
    }

    /**
     * Discard: the question being recorded (or transcribed) is thrown away, nothing is sent,
     * and the voice and the pen go on where they were held for it.
     */
    private void discardQuestion() {
        if (!active || (!recording && !transcribing)) return;
        talkGen++;
        if (recording && act.dictation.recordingForExternal()) act.dictation.stopVoiceRecording(false);
        recording = false;
        transcribing = false;
        if (pausedForQuestion) {
            pausedForQuestion = false;
            setPausedInternal(false);
        }
        react(ProfessorFigure.REACT_DISCARD);
        paintControl();
    }

    private void setPaused(boolean on) {
        if (!active) return;
        if (!on && recording) return; // the question is being asked: a tap sends it
        pausedForQuestion = false;
        if (paused != on) addEvent(new JSONObject(), on ? "paused" : "resumed");
        react(on ? ProfessorFigure.REACT_PAUSE : ProfessorFigure.REACT_RESUME);
        setPausedInternal(on);
    }

    private void setPausedInternal(boolean on) {
        paused = on;
        VoiceMode.get(act).setPaused(on);
        lastFrame = 0;
        if (act.canvas != null) act.canvas.invalidate();
        if (!on) schedule();
        paintControl();
    }

    // ---- asking ------------------------------------------------------------------------------

    /** Sends the user's question: what is still to come of the last answer is dropped. */
    private void ask(String question) {
        ask(question, null);
    }

    /** {@code turnId}: the turn sent again (after a dropped link), or null for a new one. */
    private void ask(String question, String turnId) {
        if (!active || act.bridge == null || act.canvas == null) return;
        lastQuestion = question;
        if (!docPath.equals(act.canvas.getDocumentPath())) {
            end();
            return;
        }
        // Cut in: the rest of the last answer is not said, and not drawn.
        boolean speaking = VoiceMode.get(act).isSpeaking();
        if (speaking || thinking) {
            JSONObject e = new JSONObject();
            try {
                String h = heard.toString().trim();
                if (h.length() > 400) h = "…" + h.substring(h.length() - 400);
                if (!h.isEmpty()) e.put("heard", h);
            } catch (Exception ignored) {
                // never for strings
            }
            addEvent(e, "interrupted");
        }
        VoiceMode.get(act).stop();
        final boolean stopFirst = thinking;
        thinking = false;
        if (job != null && job.kind == JOB_DRAW && job.started) commitPartial(job);
        job = null;
        queue.clear();
        VoiceMode.get(act).setHeld(false);
        pausedForQuestion = false;
        setPausedInternal(false);
        heard.setLength(0);

        finishPointing();
        board = currentBoard();
        if (board == null) {
            if (stopFirst) cancelTurn();
            fail("Nothing of the page is on screen",
                    "Scroll so that the page you are asking about is in view, then ask again.", false);
            return;
        }
        JSONArray images = new JSONArray();
        String picture = boardPicture(board);
        if (picture != null) {
            try {
                images.put(new JSONObject().put("data", picture).put("mimeType", "image/jpeg"));
            } catch (Exception ignored) {
                // never for strings
            }
        }
        JSONObject payload = payload(board);
        pointed.clear();
        if (turnId == null) noteAsked(question);
        lastSentBoard = new RectF(board.world);
        firstQuestion = false;
        resumed = null;
        events = new JSONArray();
        problems = new JSONArray();
        movedBoard = false;
        undoStampAtSend = act.canvas.undoStamp();
        committedThisTurn = false;
        turn++;
        thinking = true;
        turnHadOutput = false;
        checkEmptyAfterPen = false;
        turnStatus = null;
        askedAt = SystemClock.uptimeMillis();
        lastTurnId = turnId != null ? turnId : java.util.UUID.randomUUID().toString();
        schedule();
        paintControl();
        // No card while the answer is on its way (the professor shows it is thinking): the
        // question is shown only when no answer comes (slow, failed).
        hideNote();
        act.saveHandler.removeCallbacks(slowCheck);
        act.saveHandler.postDelayed(slowCheck, SLOW_MS);

        final String id = convId;
        final int myTurn = turn;
        VoiceMode.get(act).replyAbandoned(id);
        // Each question is a new one: its answer is read even when it says what the last did
        // (the computer's word, twice in a row, was swallowed here before).
        VoiceMode.get(act).forgetRead();
        final String sendTurnId = lastTurnId;
        Runnable send = () -> {
            if (!active || !id.equals(convId) || myTurn != turn || act.isDead() || act.bridge == null) return;
            sendTurn(id, myTurn, question, images, payload, sendTurnId);
        };
        if (stopFirst) cancelTurn(send);
        else send.run();
    }

    private void sendTurn(String id, int myTurn, String question, JSONArray images, JSONObject payload, String turnId) {
        act.bridge.setProfessor(payload);
        // Professor mode's own style, not the chat's short answers or voice mode note.
        act.bridge.setReplyStyle(false, false);
        String model = act.modelChoice.professorModel();
        String effort = act.modelChoice.professorEffort();
        act.bridge.chatStream(id, question, docPath, images, new JSONArray(), null,
                act.activeProjectPath, turnId, model, effort,
                new BridgeClient.ChatStreamListener() {
                    private boolean current() {
                        return active && id.equals(convId) && myTurn == turn && !act.isDead();
                    }

                    @Override
                    public void onStatus(String message) {
                        if (!current() || message == null) return;
                        turnStatus = message.trim();
                        if (noteState == NOTE_WAITING) showWaiting();
                    }

                    @Override
                    public void onTool(String name, String detail, String status, String message) {
                        if (!current() || message == null || message.trim().isEmpty()) return;
                        turnStatus = message.trim();
                        if (noteState == NOTE_WAITING) showWaiting();
                    }

                    @Override
                    public void onDelta(String text) {
                        if (!current()) return;
                        VoiceMode.get(act).replyProgress(false, act.bridge, id, text);
                    }

                    @Override
                    public void onDone(BridgeClient.ChatResult result) {
                        if (!current()) return;
                        thinking = false;
                        act.saveHandler.removeCallbacks(slowCheck);
                        String text = result != null && result.text != null ? result.text : "";
                        String status = result != null && result.status != null ? result.status : "";
                        if (result != null && result.gated) {
                            // The computer held the question back: shown, and its first sentence said.
                            VoiceMode.get(act).replyAbandoned(id);
                            fail("Held back by the computer", text.trim().isEmpty()
                                    ? "This question counts as a general one." : text, false);
                            String first = firstSentence(text);
                            if (!first.isEmpty()) VoiceMode.get(act).speak(act.bridge, first);
                        } else if ("error".equals(status) && text.trim().isEmpty()) {
                            VoiceMode.get(act).replyAbandoned(id);
                            fail("No answer: the computer reported an error",
                                    result.error != null && !result.error.isEmpty() ? result.error : "No reason was given.", false);
                        } else if ("cancelled".equals(status) || "interrupted".equals(status)) {
                            VoiceMode.get(act).replyAbandoned(id);
                            fail("The answer was stopped",
                                    "It was stopped on the computer before it was finished"
                                            + ("interrupted".equals(status) ? " (the computer restarted)." : "."), false);
                        } else if (text.trim().isEmpty()) {
                            VoiceMode.get(act).replyAbandoned(id);
                            fail("The answer came back empty",
                                    "The model finished without saying or drawing anything" + modelNote() + ".", false);
                        } else {
                            VoiceMode.get(act).replyDone(false, act.bridge, id, text);
                        }
                        paintControl();
                    }

                    @Override
                    public void onError(String message) {
                        if (!current()) return;
                        thinking = false;
                        act.saveHandler.removeCallbacks(slowCheck);
                        VoiceMode.get(act).replyAbandoned(id);
                        fail("No answer: the computer said no",
                                message != null && !message.isEmpty() ? message : "No reason was given.", false);
                        paintControl();
                    }

                    @Override
                    public void onConnectionLost(String message) {
                        if (!current()) return;
                        thinking = false;
                        act.saveHandler.removeCallbacks(slowCheck);
                        VoiceMode.get(act).replyAbandoned(id);
                        // Ask again sends the same turn: the computer hands over the answer it
                        // may still be working on rather than starting another.
                        fail("Lost the connection to the computer",
                                (message != null && !message.isEmpty() ? message + ". " : "")
                                        + "The computer may still be answering: Ask again picks the answer up.", true);
                        paintControl();
                    }
                });
    }

    /** " (model …)" for the failure card: which model answered, when one was picked. */
    private String modelNote() {
        String m = act.modelChoice.professorModel();
        return m != null && !m.isEmpty() ? " (model " + m + ")" : "";
    }

    /** The first sentence of {@code text} (the computer's word, read aloud). */
    static String firstSentence(String text) {
        if (text == null) return "";
        String t = text.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if ((c == '.' || c == '!' || c == '?') && (i + 1 == t.length() || Character.isWhitespace(t.charAt(i + 1)))) {
                return t.substring(0, i + 1);
            }
        }
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    /** The board for the next turn: the part of the page on screen now. */
    private Board currentBoard() {
        RectF area = act.canvas.visiblePageArea();
        if (area == null) return null;
        // The card and the typing field cover the bottom of the view at times: not part of the board.
        // worldFromScreen hands back one shared array: copy before the next call.
        float[] top = act.canvas.worldFromScreen(0, 0).clone();
        float[] bottom = act.canvas.worldFromScreen(0, Math.max(1, act.canvas.getHeight() - act.dp(72))).clone();
        float cut = bottom[1];
        if (cut > top[1] && cut < area.bottom && cut - area.top > area.height() * 0.5f) area.bottom = cut;
        return new Board(area);
    }

    /** What goes with the question: the board, what was drawn on it, what happened. */
    private JSONObject payload(Board b) {
        JSONObject o = new JSONObject();
        try {
            if (firstQuestion) o.put("start", true);
            o.put("board", new JSONObject().put("width", 1000).put("height", Math.round(b.height)));
            o.put("document", docPath);
            int page = act.canvas.currentPageIndex();
            if (page >= 0) o.put("page", page + 1);
            o.put("pages", act.canvas.getDocumentPageCount());
            JSONArray list = new JSONArray();
            for (Drawn d : drawn) {
                if (!RectF.intersects(d.world, b.world)) continue;
                JSONObject x = new JSONObject();
                if (d.id != null) x.put("id", d.id);
                x.put("what", d.what);
                x.put("box", new JSONArray()
                        .put(Math.round((d.world.left - b.world.left) / b.k))
                        .put(Math.round((d.world.top - b.world.top) / b.k))
                        .put(Math.round((d.world.right - b.world.left) / b.k))
                        .put(Math.round((d.world.bottom - b.world.top) / b.k)));
                list.put(x);
            }
            if (list.length() > 0) o.put("drawn", list);
            JSONArray paper = paperOn(b);
            if (paper.length() > 0) o.put("paper", paper);
            JSONArray ev = events;
            if (lastSentBoard != null && !movedBoard && !sameArea(lastSentBoard, b.world)) {
                ev = new JSONArray(ev.toString());
                ev.put(new JSONObject().put("type", "scrolled"));
            }
            if (!firstQuestion && act.canvas.undoStamp() != undoStampAfterUs && userChangedSince()) {
                ev = new JSONArray(ev.toString());
                ev.put(new JSONObject().put("type", "user_wrote"));
            }
            if (resumed != null) {
                ev = new JSONArray(ev.toString());
                ev.put(new JSONObject().put("type", "continued"));
            }
            if (ev.length() > 0) o.put("events", ev);
            if (problems.length() > 0) o.put("problems", problems);
            JSONArray pts = pointedOn(b);
            if (pts.length() > 0) o.put("pointed", pts);
            JSONObject nb = newboardPreview(b);
            if (nb != null) o.put("newboard", nb);
        } catch (Exception ignored) {
            // never for these values
        }
        return o;
    }

    /**
     * The pages on the board, in board units: where each lies (between them is the gap between
     * pages, where nothing can be written) and, on blank paper, from where down it is free.
     * Printed pages (a PDF's own) get no "free": the picture shows what is printed on them.
     */
    private JSONArray paperOn(Board b) {
        JSONArray out = new JSONArray();
        int n = act.canvas.getDocumentPageCount();
        int first = Math.max(0, act.canvas.pageIndexAtY(b.world.top) - 1);
        int last = Math.min(n - 1, act.canvas.pageIndexAtY(b.world.bottom) + 1);
        try {
            for (int i = first; i <= last; i++) {
                RectF page = act.canvas.documentPageBounds(i);
                if (page == null) continue;
                RectF seg = new RectF(b.world);
                if (!seg.intersect(page) || seg.height() < 2 * b.k) continue;
                JSONObject o = new JSONObject()
                        .put("page", i + 1)
                        .put("top", Math.round((seg.top - b.world.top) / b.k))
                        .put("bottom", Math.round((seg.bottom - b.world.top) / b.k));
                if (act.canvas.pageHasFileContent(i)) {
                    o.put("printed", true);
                } else {
                    float used = act.canvas.contentBottomIn(seg);
                    float free = Float.isNaN(used) ? seg.top : Math.min(seg.bottom, used + 12f * b.k);
                    o.put("free", Math.round((free - b.world.top) / b.k));
                }
                out.put(o);
            }
        } catch (Exception ignored) {
            // never for these values
        }
        return out;
    }

    /** Something else than Professor mode recorded an undo step since the last question. */
    private boolean userChangedSince() {
        int now = act.canvas.undoStamp();
        if (undoStampAfterUs == Integer.MIN_VALUE) return now != undoStampAtSend;
        return now != undoStampAfterUs && now != undoStampAtSend;
    }

    private static boolean sameArea(RectF a, RectF b) {
        float tol = Math.max(a.width(), a.height()) * 0.03f;
        return Math.abs(a.left - b.left) < tol && Math.abs(a.top - b.top) < tol
                && Math.abs(a.right - b.right) < tol && Math.abs(a.bottom - b.bottom) < tol;
    }

    /** The board as the user sees it, with a light grid every 100 units, as base64 JPEG. */
    private String boardPicture(Board b) {
        byte[] png = act.canvas.captureRegionPng(b.world, 1280);
        if (png == null) return null;
        Bitmap src = BitmapFactory.decodeByteArray(png, 0, png.length);
        if (src == null) return null;
        Bitmap bmp = src.copy(Bitmap.Config.ARGB_8888, true);
        src.recycle();
        if (bmp == null) return null;
        try {
            Canvas c = new Canvas(bmp);
            float px = bmp.getWidth() / 1000f;
            Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
            grid.setStrokeWidth(Math.max(1f, px));
            grid.setColor(0x5530A0E0); // theme-ok: the agent's picture, not UI
            Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
            label.setTextSize(Math.max(10f, 14f * px));
            label.setColor(0xCC1060B0); // theme-ok: the agent's picture, not UI
            for (int x = 100; x < 1000; x += 100) {
                c.drawLine(x * px, 0, x * px, bmp.getHeight(), grid);
                c.drawText(String.valueOf(x), x * px + 2, label.getTextSize(), label);
            }
            for (int y = 100; y < b.height; y += 100) {
                c.drawLine(0, y * px, bmp.getWidth(), y * px, grid);
                c.drawText(String.valueOf(y), 2, y * px - 2, label);
            }
            // Where the user pointed with the pen while asking: numbered rings, in order.
            Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
            mark.setStyle(Paint.Style.STROKE);
            mark.setStrokeWidth(Math.max(2f, 3f * px));
            mark.setColor(0xDDE5397A); // theme-ok: the agent's picture, not UI
            Paint markText = new Paint(Paint.ANTI_ALIAS_FLAG);
            markText.setColor(0xFFE5397A); // theme-ok: the agent's picture, not UI
            markText.setTextSize(Math.max(12f, 20f * px));
            markText.setFakeBoldText(true);
            int n = 0;
            for (float[] w : pointed) {
                if (!b.world.contains(w[0], w[1])) continue;
                n++;
                float mx = (w[0] - b.world.left) / b.k * px, my = (w[1] - b.world.top) / b.k * px;
                c.drawCircle(mx, my, 16f * px, mark);
                c.drawLine(mx - 6f * px, my, mx + 6f * px, my, mark);
                c.drawLine(mx, my - 6f * px, mx, my + 6f * px, mark);
                c.drawText(String.valueOf(n), mx + 18f * px, my - 10f * px, markText);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (RuntimeException | OutOfMemoryError e) {
            android.util.Log.w("InksideProfessor", "board picture failed", e);
            return null;
        } finally {
            bmp.recycle();
        }
    }

    private void addEvent(JSONObject e, String type) {
        try {
            e.put("type", type);
        } catch (Exception ignored) {
            // never for strings
        }
        events.put(e);
        while (events.length() > 16) events.remove(0);
    }

    private void problem(String source, String why) {
        JSONObject p = new JSONObject();
        try {
            if (source != null && !source.isEmpty()) p.put("command", source.length() > 160 ? source.substring(0, 160) : source);
            p.put("error", why);
        } catch (Exception ignored) {
            // never for strings
        }
        problems.put(p);
        while (problems.length() > 12) problems.remove(0);
        android.util.Log.i("InksideProfessor", "command failed: " + source + " — " + why);
    }

    // ---- the voice (VoiceMode.Sink) ------------------------------------------------------------

    @Override
    public void commands(List<ProfessorScript.Mark> marks) {
        if (!active) return;
        boolean busy = job != null || !queue.isEmpty();
        boolean first = true;
        for (ProfessorScript.Mark m : marks) {
            ProfessorCommand c;
            try {
                c = ProfessorCommand.parse(m.word, m.args);
            } catch (ProfessorCommand.Bad e) {
                problem(m.source, e.getMessage());
                continue;
            }
            int kind = c.word.equals("point") ? JOB_POINT : c.word.equals("erase") ? JOB_ERASE
                    : c.word.equals("newboard") ? JOB_NEWBOARD : JOB_DRAW;
            Job j = new Job(c, m.source, kind);
            hideWaiting();
            if (busy && first) j.releasesHold = true;
            first = false;
            queue.add(j);
        }
        // The pen is still on what came before: the voice waits here until it gets to these.
        if (busy && !first) VoiceMode.get(act).setHeld(true);
        schedule();
    }

    @Override
    public void said(String piece) {
        if (piece == null) return;
        if (active && !piece.trim().isEmpty()) answerStarted();
        heard.append(piece);
        if (heard.length() > 4000) heard.delete(0, heard.length() - 4000);
    }

    @Override
    public void ended(boolean completed, String error) {
        if (!active) return;
        if (error != null) {
            android.util.Log.w("InksideProfessor", "voice: " + error);
            fail("The answer could not be read aloud",
                    error + (turnHadOutput ? "" : ". What it draws still comes."), false);
            return;
        }
        if (!completed || thinking || turnHadOutput) return;
        // Read to the end without a word said or a stroke drawn.
        if (job != null || !queue.isEmpty()) checkEmptyAfterPen = true;
        else failEmptyAnswer();
    }

    /** The answer had nothing that could be said or drawn (only commands that failed, say). */
    private void failEmptyAnswer() {
        checkEmptyAfterPen = false;
        StringBuilder why = new StringBuilder("The answer had nothing to say or draw");
        if (problems.length() > 0) {
            JSONObject p = problems.optJSONObject(problems.length() - 1);
            if (p != null) why.append(": ").append(p.optString("error", "a drawing failed"));
        }
        why.append('.');
        fail("No answer to hear", why.toString(), false);
    }

    // ---- the pen -----------------------------------------------------------------------------

    private void loadFont() {
        if (font != null || fontLoading) return;
        fontLoading = true;
        new Thread(() -> {
            HandFont f = null;
            try (InputStreamReader r = new InputStreamReader(act.getAssets().open("professor/handfont.txt"), StandardCharsets.UTF_8)) {
                f = HandFont.parse(r);
            } catch (Exception e) {
                android.util.Log.w("InksideProfessor", "font", e);
            }
            final HandFont done = f;
            act.runOnUiThread(() -> {
                font = done;
                fontLoading = false;
            });
        }, "professor-font").start();
    }

    /** Keeps the canvas drawing while anything moves, and checks the document is still the one. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            if (act.canvas == null || !act.canvas.hasDocument() || !docPath.equals(act.canvas.getDocumentPath())) {
                end();
                return;
            }
            if (moving() && !paused) schedule();
            act.saveHandler.postDelayed(this, 250L);
        }
    };

    /** Anything moving: the pen, the pointer's rings, the waiting spinner, ink still to place. */
    private boolean moving() {
        return job != null || !queue.isEmpty() || !pendingCommit.isEmpty() || !fades.isEmpty();
    }

    private boolean frameScheduled;

    /** Runs the pen frame by frame while anything moves (never from inside the canvas's draw). */
    private void schedule() {
        schedule(0);
    }

    private void schedule(long delayMs) {
        if (frameScheduled || !active) return;
        frameScheduled = true;
        if (delayMs > 0) android.view.Choreographer.getInstance().postFrameCallbackDelayed(frame, delayMs);
        else android.view.Choreographer.getInstance().postFrameCallback(frame);
    }

    private final android.view.Choreographer.FrameCallback frame = new android.view.Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameScheduled = false;
            if (!active || act.isDead()) {
                lastFrame = 0;
                return;
            }
            long now = SystemClock.uptimeMillis();
            float dt = lastFrame == 0 ? 16f : Math.min(50f, now - lastFrame);
            lastFrame = now;
            if (!paused) advance(dt, now);
            retryCommits();
            // The page redraws only while ink moves on it (writing, fading); the professor
            // and its rings are drawn on their own layer.
            boolean inkMoving = (job != null && job.started && (job.kind == JOB_DRAW || job.kind == JOB_ERASE))
                    || !pendingCommit.isEmpty() || !fades.isEmpty();
            if (act.canvas != null && (inkMoving || inkWasMoving)) act.canvas.invalidate();
            inkWasMoving = inkMoving;
            if (avatar != null) avatar.invalidate();
            boolean penBusy = job != null || !queue.isEmpty() || !pendingCommit.isEmpty() || !fades.isEmpty();
            if (penBusy && !(paused && pendingCommit.isEmpty() && fades.isEmpty())) {
                schedule();
            } else {
                lastFrame = 0;
            }
        }
    };

    /** Draws the pen's drawing under way and the pointer (from the canvas's draw). */
    private boolean drawLive(Canvas canvas, Matrix toScreen) {
        if (!active) return false;
        long now = SystemClock.uptimeMillis();
        // The drawing under way.
        if (job != null && job.kind == JOB_DRAW && job.started && job.strokes != null) {
            canvas.save();
            canvas.concat(toScreen);
            inkPaint.setStyle(Paint.Style.STROKE);
            inkPaint.setStrokeCap(Paint.Cap.ROUND);
            inkPaint.setStrokeJoin(Paint.Join.ROUND);
            inkPaint.setColor(job.color);
            inkPaint.setStrokeWidth(job.width);
            for (int i = 0; i < job.strokes.size(); i++) {
                if (job.elapsed <= job.t0[i]) break;
                float frac = job.elapsed >= job.t1[i] ? 1f : (job.elapsed - job.t0[i]) / Math.max(1f, job.t1[i] - job.t0[i]);
                drawPartial(canvas, job.strokes.get(i), frac);
            }
            canvas.restore();
        }
        // Finished drawings waiting to become ink.
        if (!pendingCommit.isEmpty()) {
            canvas.save();
            canvas.concat(toScreen);
            for (Job p : pendingCommit) {
                inkPaint.setColor(p.color);
                inkPaint.setStrokeWidth(p.width);
                for (float[] s : p.strokes) drawPartial(canvas, s, 1f);
            }
            canvas.restore();
        }
        // Erased ink, fading out under the eraser.
        if (!fades.isEmpty()) {
            canvas.save();
            canvas.concat(toScreen);
            inkPaint.setStyle(Paint.Style.STROKE);
            inkPaint.setStrokeCap(Paint.Cap.ROUND);
            inkPaint.setStrokeJoin(Paint.Join.ROUND);
            for (int i = fades.size() - 1; i >= 0; i--) {
                Fade f = fades.get(i);
                float a = 1f - (now - f.start) / Math.max(1f, f.ms);
                if (a <= 0f) {
                    fades.remove(i);
                    continue;
                }
                for (CodeCanvasView.GuestInk c : f.ink) {
                    inkPaint.setColor((c.color & 0x00FFFFFF) | (Math.round(((c.color >>> 24) & 0xFF) * a) << 24));
                    inkPaint.setStrokeWidth(c.width);
                    drawPartial(canvas, c.points, 1f);
                }
            }
            canvas.restore();
        }
        // The professor stands on its own layer: the page under it may have moved.
        if (avatar != null) avatar.invalidate();
        // The frame loop asks for the next frame itself.
        return false;
    }

    private void drawPartial(Canvas canvas, float[] s, float frac) {
        int n = s.length / 2;
        if (n == 0) return;
        strokePath.rewind();
        strokePath.moveTo(s[0], s[1]);
        if (n == 1) {
            strokePath.lineTo(s[0] + 0.01f, s[1]);
        } else {
            float len = ProfessorPen.length(s);
            float want = len * frac;
            float acc = 0;
            for (int i = 1; i < n; i++) {
                float dx = s[2 * i] - s[2 * i - 2], dy = s[2 * i + 1] - s[2 * i - 1];
                float seg = (float) Math.sqrt(dx * dx + dy * dy);
                if (acc + seg >= want) {
                    float t = seg > 0 ? (want - acc) / seg : 1f;
                    strokePath.lineTo(s[2 * i - 2] + dx * t, s[2 * i - 1] + dy * t);
                    break;
                }
                strokePath.lineTo(s[2 * i], s[2 * i + 1]);
                acc += seg;
            }
        }
        canvas.drawPath(strokePath, inkPaint);
    }

    /** Moves the pen on by {@code dt} ms: the job under way, then the next. */
    private void advance(float dt, long now) {
        while (true) {
            if (job == null) {
                job = queue.poll();
                if (job == null) {
                    if (checkEmptyAfterPen && !turnHadOutput) failEmptyAnswer();
                    return;
                }
            }
            if (!job.started) {
                int r = begin(job, now);
                if (r == BEGIN_FLOWS) {
                    // It does not fit on this paper: new paper first, then it (both queued).
                    job = null;
                    continue;
                }
                if (r == BEGIN_FAILED) {
                    // Not possible (bad command, nothing to draw): the next one.
                    if (job.releasesHold) VoiceMode.get(act).setHeld(false);
                    job = null;
                    continue;
                }
                // Something is drawn, shown or wiped: the answer is there.
                if (job.kind != JOB_NEWBOARD) answerStarted();
            }
            if (job.waitUntil > 0) {
                // New board: waiting for the page to be there.
                if (!finishNewBoard(job, now >= job.waitUntil)) return;
                job = null;
                continue;
            }
            job.elapsed += dt;
            dt = 0;
            updatePointer(job);
            if (job.elapsed < job.total) return;
            finish(job);
            job = null;
            // A job that ended mid-frame leaves no time over: the next starts next frame.
            return;
        }
    }

    /** Lays a job out when the pen gets to it (the board may have moved since it was queued). */
    private static final int BEGIN_FAILED = 0, BEGIN_OK = 1, BEGIN_FLOWS = 2;

    private int begin(Job j, long now) {
        j.started = true;
        if (j.releasesHold) VoiceMode.get(act).setHeld(false);
        if (board == null) board = currentBoard();
        if (board == null) return BEGIN_FAILED;
        ProfessorCommand c = j.cmd;
        // From where the professor stands now (on screen, when it has not been on the page yet).
        float[] at = figureOnPage();
        float startX = at != null ? at[0] : board.x(500), startY = at != null ? at[1] : board.y(board.height / 2);
        switch (j.kind) {
            case JOB_DRAW: {
                if (font == null) {
                    if (c.word.equals("write") || c.word.equals("math")) {
                        problem(j.source, "the handwriting was not ready");
                        return BEGIN_FAILED;
                    }
                }
                ProfessorPen.Drawing d;
                try {
                    d = ProfessorPen.draw(c, font, (long) j.source.hashCode() * 31 + turn, 1000f);
                } catch (RuntimeException e) {
                    problem(j.source, "could not draw it");
                    return BEGIN_FAILED;
                }
                if (d == null || d.isEmpty()) {
                    problem(j.source, "nothing to draw");
                    return BEGIN_FAILED;
                }
                // Free paper of a newboard ends before this does: it goes on new paper, the
                // same coordinates going on there (this drawing at its top).
                if (board.flows && !j.flowed && d.bounds[3] > board.height + 6
                        && d.bounds[1] >= board.shift - 6 && d.bounds[3] - d.bounds[1] < 1400) {
                    j.started = false;
                    j.flowed = true;
                    Job flow;
                    try {
                        flow = new Job(ProfessorCommand.parse("newboard", ""), "[[newboard]] (flowed on)", JOB_NEWBOARD);
                    } catch (ProfessorCommand.Bad e) {
                        return BEGIN_FAILED; // never: newboard needs nothing
                    }
                    flow.flowShift = Math.max(board.shift, d.bounds[1] - 12f);
                    queue.addFirst(j);
                    queue.addFirst(flow);
                    return BEGIN_FLOWS;
                }
                if (d.bounds[2] < -50 || d.bounds[0] > 1050 || d.bounds[3] < board.shift - 50 || d.bounds[1] > board.height + 50) {
                    problem(j.source, "outside the board (0…1000 × " + Math.round(board.shift) + "…" + Math.round(board.height) + ")");
                }
                j.strokes = new ArrayList<>();
                j.t0 = new float[d.strokes.size()];
                j.t1 = new float[d.strokes.size()];
                float t = 0;
                float px = startX, py = startY;
                for (int i = 0; i < d.strokes.size(); i++) {
                    float[] s = d.strokes.get(i);
                    float[] w = new float[s.length];
                    for (int q = 0; q + 1 < s.length; q += 2) {
                        w[q] = board.x(s[q]);
                        w[q + 1] = board.y(s[q + 1]);
                    }
                    j.strokes.add(w);
                    // The pen lifts and moves to where the stroke starts.
                    float dx = (w[0] - px) / board.k, dy = (w[1] - py) / board.k;
                    float travel = (float) Math.sqrt(dx * dx + dy * dy);
                    t += Math.max(i == 0 ? 120f : 45f, Math.min(380f, travel / 2.6f));
                    j.t0[i] = t;
                    t += Math.max(30f, 1000f * ProfessorPen.length(s) / d.speeds.get(i));
                    j.t1[i] = t;
                    px = w[w.length - 2];
                    py = w[w.length - 1];
                }
                j.total = t + REST_AFTER_DRAWING_MS;
                j.width = d.penWidth * board.k;
                if (c.word.equals("write") || c.word.equals("math")) {
                    RectF box = new RectF(board.x(d.bounds[0]), board.y(d.bounds[1]), board.x(d.bounds[2]), board.y(d.bounds[3]));
                    if (act.canvas.userInkSamplesIn(box) >= 6) {
                        problem(j.source, "written over the user's own writing near " + Math.round(d.bounds[0]) + ","
                                + Math.round(d.bounds[1]) + ": look at the picture and use free space");
                    }
                }
                j.colorName = c.color != null ? c.color : defaultColorName();
                j.color = colorFor(j.colorName);
                j.fromX = startX;
                j.fromY = startY;
                return BEGIN_OK;
            }
            case JOB_POINT: {
                float tx, ty, r;
                if (c.nums.length >= 2) {
                    tx = board.x(c.nums[0]);
                    ty = board.y(c.nums[1]);
                    r = 34f * board.k;
                } else {
                    Drawn d = byId.get(c.text);
                    if (d == null) {
                        problem(j.source, "no drawing with id " + c.text);
                        return BEGIN_FAILED;
                    }
                    tx = d.world.centerX();
                    ty = d.world.centerY();
                    r = Math.max(34f * board.k, Math.min(0.6f * (float) Math.hypot(d.world.width(), d.world.height()), 260f * board.k));
                }
                j.fromX = startX;
                j.fromY = startY;
                j.toX = tx;
                j.toY = ty;
                j.ringR = r;
                float travel = (float) Math.hypot(tx - startX, ty - startY) / board.k;
                j.total = Math.max(260f, Math.min(700f, travel / 1.8f)) + POINT_DWELL_MS;
                return BEGIN_OK;
            }
            case JOB_ERASE: {
                if (!eraseTargets(j)) return BEGIN_FAILED;
                RectF box = j.eraseBox;
                j.fromX = startX;
                j.fromY = startY;
                j.toX = box.left;
                j.toY = box.centerY();
                float travel = (float) Math.hypot(j.toX - startX, j.toY - startY) / board.k;
                j.travelMs = Math.max(320f, Math.min(650f, travel / 1.8f));
                float diag = (float) Math.hypot(box.width(), box.height()) / board.k;
                j.scrubMs = Math.max(650f, Math.min(1700f, 450f + diag * 1.1f));
                j.total = j.travelMs + j.scrubMs + 180f;
                return BEGIN_OK;
            }
            case JOB_NEWBOARD: {
                startNewBoard(j, now);
                return BEGIN_OK;
            }
            default:
                return BEGIN_FAILED;
        }
    }

    private void updatePointer(Job j) {
        pointerShown = true;
        switch (j.kind) {
            case JOB_DRAW: {
                // At the pen's tip; between strokes on its way to the next.
                float px = j.fromX, py = j.fromY;
                for (int i = 0; i < j.strokes.size(); i++) {
                    float[] s = j.strokes.get(i);
                    if (j.elapsed < j.t0[i]) {
                        float prevEnd = i == 0 ? 0f : j.t1[i - 1];
                        float t = (j.elapsed - prevEnd) / Math.max(1f, j.t0[i] - prevEnd);
                        t = ease(Math.max(0f, Math.min(1f, t)));
                        pointerX = px + (s[0] - px) * t;
                        pointerY = py + (s[1] - py) * t;
                        return;
                    }
                    if (j.elapsed <= j.t1[i]) {
                        float frac = (j.elapsed - j.t0[i]) / Math.max(1f, j.t1[i] - j.t0[i]);
                        float[] p = pointAt(s, frac);
                        pointerX = p[0];
                        pointerY = p[1];
                        return;
                    }
                    px = s[s.length - 2];
                    py = s[s.length - 1];
                }
                pointerX = px;
                pointerY = py;
                return;
            }
            case JOB_ERASE: {
                if (j.elapsed < j.travelMs) {
                    float t = ease(Math.max(0f, Math.min(1f, j.elapsed / Math.max(1f, j.travelMs))));
                    pointerX = j.fromX + (j.toX - j.fromX) * t;
                    pointerY = j.fromY + (j.toY - j.fromY) * t;
                    return;
                }
                // Scrubbing: back and forth across what goes, working down it.
                if (!j.removed) removeErased(j);
                float u = Math.max(0f, Math.min(1f, (j.elapsed - j.travelMs) / Math.max(1f, j.scrubMs)));
                RectF b = j.eraseBox;
                float passes = Math.max(2f, Math.min(6f, b.width() / Math.max(1f, 120f * board.k)));
                pointerX = b.left + b.width() * (0.5f - 0.5f * (float) Math.cos(2 * Math.PI * passes * u));
                pointerY = b.top + b.height() * (b.height() < 40f * board.k ? 0.5f : 0.12f + 0.76f * u);
                return;
            }
            case JOB_POINT: {
                float travel = j.total - POINT_DWELL_MS;
                float t = ease(Math.max(0f, Math.min(1f, j.elapsed / Math.max(1f, travel))));
                pointerX = j.fromX + (j.toX - j.fromX) * t;
                pointerY = j.fromY + (j.toY - j.fromY) * t;
                if (j.kind == JOB_POINT && j.elapsed >= travel && !j.ringShown) {
                    j.ringShown = true;
                    ringX = j.toX;
                    ringY = j.toY;
                    ringR = j.ringR;
                    ringStart = SystemClock.uptimeMillis();
                }
                return;
            }
            default:
                break;
        }
    }

    private static float ease(float t) {
        return t < 0.5f ? 2 * t * t : 1 - (float) Math.pow(-2 * t + 2, 2) / 2;
    }

    private static float[] pointAt(float[] s, float frac) {
        int n = s.length / 2;
        if (n == 1 || frac <= 0) return new float[]{s[0], s[1]};
        float want = ProfessorPen.length(s) * Math.min(1f, frac);
        float acc = 0;
        for (int i = 1; i < n; i++) {
            float dx = s[2 * i] - s[2 * i - 2], dy = s[2 * i + 1] - s[2 * i - 1];
            float seg = (float) Math.sqrt(dx * dx + dy * dy);
            if (acc + seg >= want) {
                float t = seg > 0 ? (want - acc) / seg : 1f;
                return new float[]{s[2 * i - 2] + dx * t, s[2 * i - 1] + dy * t};
            }
            acc += seg;
        }
        return new float[]{s[s.length - 2], s[s.length - 1]};
    }

    private void finish(Job j) {
        switch (j.kind) {
            case JOB_DRAW:
                commit(j, false);
                break;
            case JOB_ERASE:
                finishErase(j);
                break;
            default:
                break;
        }
    }

    /** Stopped in the middle (a question, Cancel): the strokes drawn so far become ink. */
    private void commitPartial(Job j) {
        if (j.strokes == null) return;
        List<float[]> done = new ArrayList<>();
        for (int i = 0; i < j.strokes.size(); i++) {
            if (j.elapsed >= j.t1[i]) done.add(j.strokes.get(i));
        }
        if (done.isEmpty()) return;
        j.strokes = done;
        commit(j, true);
    }

    /** The drawing becomes ink of the document (or waits while the user is writing). */
    private void commit(Job j, boolean force) {
        if (act.canvas == null || j.strokes == null || j.strokes.isEmpty()) return;
        // One undo step per answer; another when something else was recorded in between.
        boolean newStep = !committedThisTurn || act.canvas.undoStamp() != undoStampAfterUs;
        List<Object> handles = act.canvas.addGuestStrokes(j.strokes, j.width, j.color, j.colorName, newStep, GUEST);
        if (handles == null) {
            if (!force && !pendingCommit.contains(j)) pendingCommit.add(j);
            return;
        }
        committedThisTurn = true;
        turnHadOutput = true;
        undoStampAfterUs = act.canvas.undoStamp();
        RectF box = null;
        for (float[] s : j.strokes) {
            for (int i = 0; i + 1 < s.length; i += 2) {
                if (box == null) box = new RectF(s[i], s[i + 1], s[i], s[i + 1]);
                else box.union(s[i], s[i + 1]);
            }
        }
        if (box == null) return;
        String id = j.cmd.id;
        Drawn d = new Drawn(id, j.cmd.word, box, handles);
        if (id != null) {
            Drawn old = byId.put(id, d);
            if (old != null) drawn.remove(old);
        }
        drawn.add(d);
        while (drawn.size() > 200) {
            Drawn gone = drawn.remove(0);
            if (gone.id != null && byId.get(gone.id) == gone) byId.remove(gone.id);
        }
        act.persistence.scheduleSave();
    }

    private void retryCommits() {
        if (pendingCommit.isEmpty() || act.canvas == null || act.canvas.isInkInProgress()) return;
        List<Job> list = new ArrayList<>(pendingCommit);
        pendingCommit.clear();
        for (Job p : list) commit(p, false);
    }

    // ---- past professors: each a conversation that can go on, or be deleted --------------------

    /** A professor of before: its conversation on the computer, where and when, what it began with. */
    static final class Session {
        final String id;
        String doc;
        String title;
        long started, last;
        int turns;

        Session(String id) {
            this.id = id;
        }
    }

    private static final String SESSIONS_PREF = "professorSessions";
    private static final int MAX_SESSIONS = 40;
    /** The professor taken up again, until its first question goes (that turn says so). */
    private Session resumed;

    private List<Session> loadSessions() {
        List<Session> out = new ArrayList<>();
        String raw = act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .getString(SESSIONS_PREF, "[]");
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null || o.optString("id", "").isEmpty()) continue;
                Session x = new Session(o.optString("id"));
                x.doc = o.optString("doc", "");
                x.title = o.optString("title", "Professor");
                x.started = o.optLong("started", 0);
                x.last = o.optLong("last", x.started);
                x.turns = o.optInt("turns", 0);
                out.add(x);
            }
        } catch (Exception e) {
            android.util.Log.w("InksideProfessor", "past professors unreadable", e);
        }
        return out;
    }

    private void saveSessions(List<Session> list) {
        JSONArray a = new JSONArray();
        try {
            for (int i = 0; i < list.size() && i < MAX_SESSIONS; i++) {
                Session x = list.get(i);
                a.put(new JSONObject().put("id", x.id).put("doc", x.doc).put("title", x.title)
                        .put("started", x.started).put("last", x.last).put("turns", x.turns));
            }
        } catch (Exception ignored) {
            // never for these values
        }
        act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .edit().putString(SESSIONS_PREF, a.toString()).apply();
    }

    /** A question went: this professor is (or stays) one of the past ones, the latest first. */
    private void noteAsked(String question) {
        List<Session> list = loadSessions();
        Session me = null;
        for (Session x : list) {
            if (x.id.equals(convId)) {
                me = x;
                break;
            }
        }
        long now = System.currentTimeMillis();
        if (me == null) {
            me = new Session(convId);
            me.started = now;
            me.title = titleOf(question);
        } else {
            list.remove(me);
        }
        me.doc = docPath;
        me.last = now;
        me.turns++;
        list.add(0, me);
        saveSessions(list);
    }

    /** A short title from the first question: its first sentence, cut at a word. */
    static String titleOf(String question) {
        String t = firstSentence(question == null ? "" : question.trim()).replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return "Professor";
        if (t.length() > 60) {
            int cut = t.lastIndexOf(' ', 58);
            t = t.substring(0, cut > 30 ? cut : 58).trim() + "\u2026";
        }
        return t;
    }

    /**
     * The professor held, or the pill's ⋮ ({@code from}; null: at the professor): Cancel (what
     * is under way: the question being asked or typed, the answer), Voice or Keyboard mode, its
     * voice, a new professor, the past ones (continue, delete), End.
     */
    private void showFigureMenu(View from) {
        if (!active || avatar == null) return;
        M3Menu m = new M3Menu(act).width(340);
        if (underWay()) m.add(R.drawable.ic_close, "Cancel", this::cancelCurrent);
        boolean kb = keyboardMode();
        m.addChecked(R.drawable.ic_mic, "Voice mode", !kb, () -> setKeyboardMode(false));
        m.addChecked(R.drawable.ic_keyboard, "Keyboard mode", kb, () -> setKeyboardMode(true));
        // Its voice: a second menu at the same spot (picking plays a sample).
        m.add(R.drawable.ic_record_voice, "Voice: " + VoiceMode.voiceLabel(VoiceMode.get(act).professorVoice()),
                this::showVoiceMenu);
        m.divider();
        m.add(R.drawable.ic_add, "New professor", this::newProfessor);
        List<Session> list = loadSessions();
        if (!list.isEmpty()) {
            m.divider();
            m.header("Past professors");
            int shown = 0;
            for (Session x : list) {
                if (shown++ >= 8) break;
                boolean current = x.id.equals(convId);
                m.addRemovable(new ProfessorFigure.Icon(), x.title, sessionLine(x), current,
                        current ? null : () -> resume(x), "Delete", () -> deleteSession(x));
            }
        }
        m.divider();
        m.add(R.drawable.ic_professor, "End Professor mode", this::end);
        int[] loc = new int[2];
        if (from != null) {
            from.getLocationOnScreen(loc);
            // Opens upwards from the button (the pill is at the bottom).
            m.showAt(from, loc[0], loc[1] - act.dp(MainActivity.SPACE_SM));
            return;
        }
        avatar.getLocationOnScreen(loc);
        float[] c = figure.center();
        float x = c != null ? c[0] : avatar.getWidth() / 2f;
        float y = c != null ? c[1] : avatar.getHeight() / 2f;
        m.showAt(avatar, loc[0] + x, loc[1] + y);
    }

    /** The professor's menu → Voice: the voices, at the figure like the menu was. */
    private void showVoiceMenu() {
        if (!active || avatar == null) return;
        int[] loc = new int[2];
        avatar.getLocationOnScreen(loc);
        float[] c = figure.center();
        float x = c != null ? c[0] : avatar.getWidth() / 2f;
        float y = c != null ? c[1] : avatar.getHeight() / 2f;
        VoiceMode.voiceMenu(act, true, null).showAt(avatar, loc[0] + x, loc[1] + y);
    }

    /** Something is going on that Cancel stops: a question being asked or typed, an answer. */
    private boolean underWay() {
        return recording || transcribing || typing || thinking || paused
                || VoiceMode.get(act).isSpeaking() || job != null || !queue.isEmpty();
    }

    /**
     * Cancel: the question being asked is thrown away (the answer it held goes on); else the
     * answer stops (what is drawn stays) and the professor waits for the next question.
     */
    private void cancelCurrent() {
        if (!active) return;
        if (recording || transcribing) {
            discardQuestion();
            return;
        }
        if (typing) {
            closeTyping(true);
            return;
        }
        boolean wasAnswering = thinking || VoiceMode.get(act).isSpeaking() || job != null || !queue.isEmpty();
        if (wasAnswering) {
            JSONObject e = new JSONObject();
            try {
                String h = heard.toString().trim();
                if (h.length() > 400) h = "…" + h.substring(h.length() - 400);
                if (!h.isEmpty()) e.put("heard", h);
            } catch (Exception ignored) {
                // never for strings
            }
            addEvent(e, "interrupted");
        }
        stopEverything();
        pausedForQuestion = false;
        if (paused) setPausedInternal(false);
        paintControl();
        if (wasAnswering) act.snackbar("Answer stopped", false);
    }

    /** Keyboard mode (else voice mode): what asking does (two-finger double tap, the pill). */
    private boolean keyboardMode() {
        return act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .getBoolean(INPUT_PREF, false);
    }

    private void setKeyboardMode(boolean on) {
        act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(INPUT_PREF, on).apply();
        // Speaking now: the field the other mode left open closes (keeping what is in it).
        if (!on && typing) closeTyping(true);
        react(on ? ProfessorFigure.REACT_TYPE : ProfessorFigure.REACT_LISTEN);
        paintControl();
    }

    // ---- two fingers tapped on the page ----------------------------------------------------------

    /**
     * Two fingers tapped once (TwoFingerTaps, from MainActivity): the professor hops at once;
     * what the tap means waits a moment, as it may be the first of two.
     */
    void twoFingerTap() {
        if (!active) return;
        react(ProfessorFigure.REACT_NOTICE);
        singleHeld = false;
        act.saveHandler.removeCallbacks(singleTap);
        act.saveHandler.postDelayed(singleTap, TwoFingerTaps.DOUBLE_MS);
    }

    /** A touch right after a tap ({@code held}), or it turned out to be no second tap. */
    void twoFingerPending(boolean held) {
        if (held) {
            if (act.saveHandler.hasCallbacks(singleTap)) {
                act.saveHandler.removeCallbacks(singleTap);
                singleHeld = true;
            }
        } else if (singleHeld) {
            singleHeld = false;
            singleTap.run();
        }
    }

    /** Two fingers tapped twice: ask (see {@link #onDoubleTapAction}); the single tap is dropped. */
    void twoFingerDoubleTap() {
        act.saveHandler.removeCallbacks(singleTap);
        singleHeld = false;
        onDoubleTapAction();
    }

    private final Runnable singleTap = this::onSingleTapAction;

    /**
     * One two-finger tap: sends the question being recorded; while it speaks or writes (or
     * waits for the answer), stops it there, and the next tap lets it go on.
     */
    private void onSingleTapAction() {
        if (!active || transcribing) return;
        if (recording) {
            onTalk();
            return;
        }
        if (typing) {
            showKeyboard();
            return;
        }
        // Like the pill's Pause: paused by the user, it goes on; else it stops there.
        setPaused(!(paused && !pausedForQuestion));
    }

    /**
     * Two two-finger taps: voice mode starts the question (or, while it is recorded, throws it
     * away); keyboard mode opens the typing field (or sends what is in it).
     */
    private void onDoubleTapAction() {
        if (!active) return;
        if (recording || transcribing) {
            discardQuestion();
            return;
        }
        if (typing) {
            sendTyped();
            return;
        }
        if (keyboardMode()) openTyping();
        else onTalk();
    }

    // ---- the professor dragged (and held for its menu) --------------------------------------------

    /**
     * A touch on the professor's layer: only one that goes down on the professor is taken (one
     * finger or the pen); everywhere else it falls through to the page. Moved: the professor is
     * dragged. Held still: its menu.
     */
    private boolean onFigureTouch(android.view.MotionEvent ev) {
        if (!active) return false;
        int action = ev.getActionMasked();
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            figureTouch = ev.getPointerCount() == 1 && figure.contains(ev.getX(), ev.getY()) && !Float.isNaN(shownX);
            if (figureTouch) {
                downX = ev.getX();
                downY = ev.getY();
                grabDx = shownX - downX;
                grabDy = shownY - downY;
                dragging = false;
                figureMenuShown = false;
                act.saveHandler.removeCallbacks(figureHold);
                act.saveHandler.postDelayed(figureHold, android.view.ViewConfiguration.getLongPressTimeout());
            }
        }
        if (!figureTouch) return false;
        switch (action) {
            case android.view.MotionEvent.ACTION_POINTER_DOWN:
                // A second finger (a palm, a pinch): the drag ends where it is.
                act.saveHandler.removeCallbacks(figureHold);
                if (dragging) endDrag(false);
                figureTouch = false;
                return true;
            case android.view.MotionEvent.ACTION_MOVE: {
                float slop = android.view.ViewConfiguration.get(act).getScaledTouchSlop();
                if (!dragging && !figureMenuShown && Math.hypot(ev.getX() - downX, ev.getY() - downY) > slop) {
                    act.saveHandler.removeCallbacks(figureHold);
                    beginDrag();
                }
                if (dragging) {
                    dragX = ev.getX() + grabDx;
                    dragY = ev.getY() + grabDy;
                    updateDropHot(ev.getX(), ev.getY());
                    avatar.postInvalidateOnAnimation();
                }
                return true;
            }
            case android.view.MotionEvent.ACTION_UP:
                act.saveHandler.removeCallbacks(figureHold);
                if (dragging) endDrag(dropHot);
                else if (!figureMenuShown) react(ProfessorFigure.REACT_NOTICE);
                figureTouch = false;
                return true;
            case android.view.MotionEvent.ACTION_CANCEL:
                act.saveHandler.removeCallbacks(figureHold);
                if (dragging) endDrag(false);
                figureTouch = false;
                return true;
            default:
                return true;
        }
    }

    /** Held still on the professor: its menu. */
    private final Runnable figureHold = () -> {
        if (!active || !figureTouch || dragging) return;
        figureMenuShown = true;
        if (avatar != null) avatar.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        showFigureMenu(null);
    };

    private void beginDrag() {
        dragging = true;
        snapStart = -1;
        dragX = shownX;
        dragY = shownY;
        if (avatar != null) avatar.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        react(ProfessorFigure.REACT_NOTICE);
        updatePill();
        showDropTarget();
    }

    /**
     * Let go: on the ✕ Professor mode ends; anywhere else the professor jumps to the nearer
     * side of the screen at the height it was let go, and rests there from now on.
     */
    private void endDrag(boolean onDrop) {
        dragging = false;
        if (onDrop) {
            if (dropTarget != null) {
                dropTarget.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
                // The professor goes into the ✕: it shrinks there as everything fades.
                shownX = dropTarget.getX() + dropTarget.getWidth() / 2f - (avatar != null ? avatar.getX() : 0f);
                shownY = dropTarget.getY() + dropTarget.getHeight() / 2f - (avatar != null ? avatar.getY() : 0f);
            }
            if (avatar != null) {
                avatar.setPivotX(shownX);
                avatar.setPivotY(shownY);
                avatar.animate().scaleX(0.4f).scaleY(0.4f).setDuration(Motion.EXIT_MS)
                        .setInterpolator(Motion.EMPHASIZED_ACCELERATE).start();
            }
            stopEverything();
            end();
            return;
        }
        hideDropTarget(true);
        View v = avatar;
        if (v != null && v.getWidth() > 0) {
            boolean left = dragX < v.getWidth() / 2f;
            float yFrac = Math.max(0.12f, Math.min(0.86f, dragY / v.getHeight()));
            act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
                    .putBoolean(SIDE_PREF, left).putFloat(HEIGHT_PREF, yFrac).apply();
        }
        // It rests at its side now (while the pen is at work it goes back to the pen).
        if (job == null || !job.started) pointerShown = false;
        snapFromX = dragX;
        snapFromY = dragY;
        shownX = dragX;
        shownY = dragY;
        snapStart = SystemClock.uptimeMillis();
        updatePill();
        if (avatar != null) avatar.postInvalidateOnAnimation();
    }

    /** Whether the finger at layer point ({@code x}, {@code y}) is on the ✕ (it lights up then). */
    private void updateDropHot(float x, float y) {
        if (dropTarget == null || avatar == null) return;
        float cx = dropTarget.getX() + dropTarget.getWidth() / 2f - avatar.getX();
        float cy = dropTarget.getY() + dropTarget.getHeight() / 2f - avatar.getY();
        float reach = dropTarget.getWidth() * 0.5f + act.dp(28);
        boolean hot = Math.hypot(x - cx, y - cy) <= reach || Math.hypot(dragX - cx, dragY - cy) <= reach;
        if (hot == dropHot) return;
        dropHot = hot;
        if (hot) dropTarget.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        paintDropTarget();
        float sc = hot ? 1.22f : 1f;
        dropTarget.animate().scaleX(sc).scaleY(sc).setDuration(Motion.CHANGE_MS).setInterpolator(Motion.LAND).start();
    }

    private void paintDropTarget() {
        if (dropTarget == null) return;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        dropBg.setColor(dropHot ? M3Dialog.ERROR_CONTAINER : t.surfaceContainerHighest | 0xFF000000);
        dropTarget.setColorFilter(new android.graphics.PorterDuffColorFilter(
                dropHot ? M3Dialog.ON_ERROR_CONTAINER : t.onSurface | 0xFF000000, android.graphics.PorterDuff.Mode.SRC_IN));
        SketchStyle.elevate(dropTarget, 6);
    }

    private void showDropTarget() {
        if (dropTarget == null || dropShown) return;
        dropShown = true;
        dropHot = false;
        paintDropTarget();
        dropTarget.animate().cancel();
        dropTarget.setVisibility(View.VISIBLE);
        dropTarget.setAlpha(0f);
        dropTarget.setScaleX(0.6f);
        dropTarget.setScaleY(0.6f);
        dropTarget.setTranslationY(act.dp(16));
        dropTarget.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
    }

    private void hideDropTarget(boolean animate) {
        if (dropTarget == null) return;
        dropShown = false;
        dropHot = false;
        dropTarget.animate().cancel();
        if (!animate || dropTarget.getVisibility() != View.VISIBLE) {
            dropTarget.setVisibility(View.GONE);
            return;
        }
        dropTarget.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).translationY(act.dp(16))
                .setDuration(Motion.EXIT_MS).setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                .withEndAction(() -> {
                    if (!dropShown) dropTarget.setVisibility(View.GONE);
                }).start();
    }

    /** "R.pdf · 14:02 · 3 questions" */
    private String sessionLine(Session x) {
        String doc = x.doc == null ? "" : x.doc;
        int slash = doc.lastIndexOf('/');
        if (slash >= 0) doc = doc.substring(slash + 1);
        StringBuilder b = new StringBuilder();
        if (!doc.isEmpty()) b.append(doc).append(" \u00B7 ");
        java.util.Calendar then = java.util.Calendar.getInstance();
        then.setTimeInMillis(x.last);
        java.util.Calendar now = java.util.Calendar.getInstance();
        boolean today = then.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && then.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        b.append(today ? java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(then.getTime())
                : java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(then.getTime()));
        b.append(" \u00B7 ").append(x.turns).append(x.turns == 1 ? " question" : " questions");
        return b.toString();
    }

    /** The voice, the pen and the computer's turn stop; what is drawn stays. */
    private void stopEverything() {
        VoiceMode.get(act).stop();
        VoiceMode.get(act).setHeld(false);
        if (job != null && job.kind == JOB_DRAW && job.started) commitPartial(job);
        if (job != null && job.kind == JOB_ERASE && job.started) finishErase(job);
        job = null;
        queue.clear();
        if (thinking && act.bridge != null) cancelTurn();
        thinking = false;
        talkGen++;
        if (recording && act.dictation.recordingForExternal()) act.dictation.stopVoiceRecording(false);
        recording = transcribing = false;
        closeTyping(false);
        hideNote();
    }

    /** Menu → New professor: a fresh conversation (the page stays as it is). */
    private void newProfessor() {
        if (!active) return;
        stopEverything();
        end();
        start(null);
    }

    /** Menu → a past professor: its conversation goes on, here. */
    private void resume(Session x) {
        if (x == null) return;
        if (active) {
            if (x.id.equals(convId)) return;
            stopEverything();
            end();
        }
        start(x);
    }

    /** Menu → Delete: gone from the list, and its conversation from the computer. */
    private void deleteSession(Session x) {
        List<Session> list = loadSessions();
        list.removeIf(o -> o.id.equals(x.id));
        saveSessions(list);
        if (act.bridge != null) {
            act.bridge.resetAgent(x.id, new BridgeClient.Callback<Boolean>() {
                @Override
                public void onSuccess(Boolean value) {
                }

                @Override
                public void onError(String message) {
                    android.util.Log.w("InksideProfessor", "could not delete " + x.id + ": " + message);
                }
            });
        }
        if (active && x.id.equals(convId)) {
            // The one running now: the next question starts a new professor.
            stopEverything();
            VoiceMode.get(act).setProfessor(null, null);
            convId = newConvId();
            VoiceMode.get(act).setProfessor(convId, this);
            firstQuestion = true;
            turn++;
            drawn.clear();
            byId.clear();
            events = new JSONArray();
            problems = new JSONArray();
        }
        act.snackbar("Professor deleted", false);
    }

    // ---- erasing: only ever the professor's own ink -------------------------------------------

    /** The mark the professor's strokes carry in the document (see CodeCanvasView#guestStrokesIn). */
    static final String GUEST = "professor";

    /**
     * What an erase takes away: a drawing by id, or the professor's ink (of any session, by its
     * mark) on the board's pages or in a part of the board, of one colour when one is given.
     * False (with the reason for the agent) when there is nothing of its own there.
     */
    private boolean eraseTargets(Job j) {
        ProfessorCommand c = j.cmd;
        List<Object> handles;
        if (c.nums.length == 4) {
            RectF area = new RectF(board.x(c.nums[0]), board.y(c.nums[1]),
                    board.x(c.nums[0] + c.nums[2]), board.y(c.nums[1] + c.nums[3]));
            handles = act.canvas.guestStrokesIn(GUEST, area, c.color);
            if (handles.isEmpty()) {
                problem(j.source, "none of your ink" + (c.color != null ? " in " + c.color : "") + " in that area");
                return false;
            }
        } else if (ProfessorCommand.ERASE_ALL.equals(c.text)) {
            handles = act.canvas.guestStrokesIn(GUEST, boardPages(), c.color);
            if (handles.isEmpty()) {
                problem(j.source, "none of your ink" + (c.color != null ? " in " + c.color : "") + " on this page");
                return false;
            }
        } else {
            Drawn d = byId.get(c.text);
            if (d == null) {
                problem(j.source, "no drawing with id " + c.text
                        + " (ids are only those listed; use erase all, erase X Y W H or color=)");
                return false;
            }
            handles = new ArrayList<>(d.handles);
            if (c.color != null) {
                List<Object> ofColour = act.canvas.guestStrokesIn(GUEST, null, c.color);
                java.util.Set<Object> keep = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                keep.addAll(ofColour);
                handles.removeIf(h -> !keep.contains(h));
            } else {
                j.eraseDrawn = d;
            }
        }
        RectF box = act.canvas.inkBounds(handles);
        if (box == null) {
            problem(j.source, "it is not on the page any more");
            if (j.eraseDrawn != null) forget(j.eraseDrawn);
            return false;
        }
        j.eraseHandles = handles;
        j.eraseBox = box;
        return true;
    }

    /** The pages the board lies on, whole (erase all takes the professor's ink off all of each). */
    private RectF boardPages() {
        RectF out = null;
        int n = act.canvas.getDocumentPageCount();
        int first = Math.max(0, act.canvas.pageIndexAtY(board.world.top));
        int last = Math.min(n - 1, act.canvas.pageIndexAtY(board.world.bottom));
        for (int i = first; i <= last; i++) {
            RectF page = act.canvas.documentPageBounds(i);
            if (page == null || !RectF.intersects(page, board.world)) continue;
            if (out == null) out = new RectF(page);
            else out.union(page);
        }
        return out != null ? out : new RectF(board.world);
    }

    /**
     * Takes the strokes away (one undo step) and lets them fade under the eraser. While the
     * user is writing it waits (tried again next frame).
     */
    private void removeErased(Job j) {
        if (j.removed || j.eraseHandles == null) return;
        if (act.canvas.isInkInProgress()) return;
        List<CodeCanvasView.GuestInk> copies = act.canvas.inkCopies(j.eraseHandles);
        int n = act.canvas.removeGuestStrokes(j.eraseHandles);
        j.removed = true;
        if (n > 0) {
            undoStampAfterUs = act.canvas.undoStamp();
            float left = Math.max(250f, j.scrubMs - Math.max(0f, j.elapsed - j.travelMs));
            fades.add(new Fade(copies, SystemClock.uptimeMillis(), left));
            turnHadOutput = true;
            act.persistence.scheduleSave();
        }
        if (j.eraseDrawn != null) forget(j.eraseDrawn);
        // Drawings of this session with nothing left of them are gone from the list too.
        for (int i = drawn.size() - 1; i >= 0; i--) {
            Drawn d = drawn.get(i);
            if (act.canvas.inkBounds(d.handles) == null) forget(d);
        }
    }

    /** The erase ends (or is cut short): what it was to take away is gone. */
    private void finishErase(Job j) {
        if (j.removed) return;
        if (act.canvas != null && act.canvas.isInkInProgress()) {
            // The user is writing: no fade then, it simply goes a moment after they lift the pen.
            final List<Object> h = j.eraseHandles;
            j.removed = true;
            act.saveHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (act.canvas == null || h == null) return;
                    if (act.canvas.isInkInProgress()) {
                        act.saveHandler.postDelayed(this, 400L);
                        return;
                    }
                    if (act.canvas.removeGuestStrokes(h) > 0) act.persistence.scheduleSave();
                }
            }, 400L);
            return;
        }
        removeErased(j);
    }

    private void forget(Drawn d) {
        drawn.remove(d);
        if (d.id != null && byId.get(d.id) == d) byId.remove(d.id);
    }

    // ---- new board: free paper, on this page if there is room, else the next page ------------

    /** Board units of free paper on a page that are still worth a newboard there (a few lines). */
    private static final float MIN_REST = 150f;

    /**
     * Where the next board goes: as tall as the board now (the agent planned for that) or what
     * there is of it, on the board's own pages first: the first empty band across the page
     * below the board's top (under what is written, or a gap between things), then one above
     * it. Then the very next page when it is blank paper. Null: a blank page is put in right
     * after this one (not at the end of the document).
     */
    private RectF nextFreeRegion() {
        if (board == null) return null;
        RectF now = board.world;
        float want = now.height();
        float margin = 16f * board.k;
        int n = act.canvas.getDocumentPageCount();
        int cur = Math.max(0, act.canvas.pageIndexAtY(now.centerY()));
        int low = Math.max(cur, act.canvas.pageIndexAtY(now.bottom - 1f));
        for (int pass = 0; pass < 2; pass++) {
            for (int i = cur; i <= Math.min(n - 1, low); i++) {
                RectF page = act.canvas.documentPageBounds(i);
                // Blank paper only: what a printed page has on it is not known here.
                if (page == null || act.canvas.pageHasFileContent(i)) continue;
                RectF band = freeBand(page, pass == 0 ? Math.max(page.top, Math.min(now.top, page.bottom)) : page.top,
                        pass == 0 ? page.bottom : Math.min(page.bottom, now.top), want, margin);
                if (band != null) return band;
            }
        }
        return blankPageRegion(low + 1, want);
    }

    /**
     * The first band across page {@code page} between {@code from} and {@code to} with nothing
     * on it (keeping {@code margin} to what is there and to the page's edges), at least
     * {@link #MIN_REST} board units and at most {@code want} high; or null.
     */
    private RectF freeBand(RectF page, float from, float to, float want, float margin) {
        float top = Math.max(from, page.top + margin);
        float end = Math.min(to, page.bottom - margin);
        if (end - top < MIN_REST * board.k) return null;
        List<RectF> things = act.canvas.contentBoundsIn(new RectF(page.left, top - margin, page.right, end + margin));
        things.sort((a, b) -> Float.compare(a.top, b.top));
        float y = top;
        for (RectF r : things) {
            float busyTop = r.top - margin, busyBottom = r.bottom + margin;
            if (busyBottom <= y) continue;
            if (busyTop - y >= MIN_REST * board.k) break;
            y = Math.max(y, busyBottom);
        }
        // From y down to the next thing (or the end).
        float next = end;
        for (RectF r : things) {
            if (r.top - margin >= y) {
                next = Math.min(next, r.top - margin);
                break;
            }
        }
        float h = Math.min(want, Math.min(end, next) - y);
        if (h < MIN_REST * board.k) return null;
        return new RectF(board.world.left, y, board.world.right, y + h);
    }

    /** Page {@code index} when it is there and blank paper: a board at its top; else null. */
    private RectF blankPageRegion(int index, float want) {
        if (index < 0 || index >= act.canvas.getDocumentPageCount() || !act.canvas.isPageBlank(index)) return null;
        RectF page = act.canvas.documentPageBounds(index);
        if (page == null) return null;
        float margin = 16f * board.k;
        float top = page.top + margin;
        return new RectF(board.world.left, top, board.world.right, Math.min(page.bottom - margin, top + want));
    }

    private void startNewBoard(Job j, long now) {
        RectF region = j.flowShift >= 0 ? nextBlankPageRegion() : nextFreeRegion();
        if (region != null) {
            j.region = region;
            j.waitUntil = now + 1;
            return;
        }
        // A blank page right after the board's paper (the pages after it move down with
        // their ink); at the end of the document it is simply added there.
        int after = Math.max(0, act.canvas.pageIndexAtY(board.world.bottom - 1f));
        int n = act.canvas.getDocumentPageCount();
        j.newPage = after + 1;
        if (after + 1 >= n || !act.pageOrganizer.canInsertBlankPage(after)) {
            j.newPage = n;
            act.documents.appendDocumentPageFromOvershoot();
        } else {
            int[] order = new int[n + 1];
            for (int q = 0, src = 0; q <= n; q++) order[q] = q == after + 1 ? -1 : src++;
            act.pageOrganizer.applyPageOrder(order, err -> {
                if (err != null) {
                    android.util.Log.w("InksideProfessor", "could not put in a page: " + err);
                    j.newPageFailed = true;
                }
            });
        }
        j.waitUntil = now + 8000;
    }

    /** Flowing on: the next page when it is blank paper, else null (one is put in after this one). */
    private RectF nextBlankPageRegion() {
        if (board == null) return null;
        RectF now = board.world;
        int low = act.canvas.pageIndexAtY(now.bottom - 1f);
        return blankPageRegion(Math.max(0, low + 1), Math.max(now.height(), 600f * board.k));
    }

    /**
     * What a newboard would give now, for the agent's plan: the page the board ends on goes on
     * below it down to {@code pageBottom} (board units), when it is blank paper.
     */
    private JSONObject newboardPreview(Board b) {
        try {
            int last = act.canvas.pageIndexAtY(b.world.bottom - 1f);
            RectF page = act.canvas.documentPageBounds(last);
            if (page == null || act.canvas.pageHasFileContent(last)) return null;
            float bottom = (page.bottom - b.world.top) / b.k;
            if (bottom <= b.height + 5) return null;
            return new JSONObject().put("page", last + 1).put("pageBottom", Math.round(bottom));
        } catch (Exception e) {
            return null;
        }
    }

    /** Done when the free paper is there (or, {@code giveUp}, whatever there is). */
    private boolean finishNewBoard(Job j, boolean giveUp) {
        RectF region = j.region;
        if (region == null) {
            int at = j.newPage;
            boolean ready = at >= 0 && at < act.canvas.getDocumentPageCount() && act.canvas.isPageBlank(at)
                    && !act.pageOrganizer.isBusy();
            if (!ready && !giveUp && !j.newPageFailed) return false;
            if (!ready) {
                problem(j.source, "could not add a page");
                return true;
            }
            RectF page = act.canvas.documentPageBounds(at);
            float margin = 16f * board.k;
            float top = page.top + margin;
            region = new RectF(board.world.left, top, board.world.right,
                    Math.min(page.bottom - margin, top + board.world.height()));
        }
        // The board is exactly this paper (never the gap between pages), wherever the view
        // ends up: at the end of the document the view may stop a little short of it.
        act.canvas.revealWorldY(region.top);
        board = new Board(region, Math.max(0f, j.flowShift), true);
        movedBoard = true;
        addEvent(new JSONObject(), j.flowShift >= 0 ? "flowed" : "newboard");
        pointerX = board.x(500);
        pointerY = board.y(board.shift + 60);
        return true;
    }

    // ---- colours -----------------------------------------------------------------------------

    /** The professor's own ink: blue, or violet when the user's pen is blue. */
    private String defaultColorName() {
        int pen = act.canvas != null ? act.canvas.getInkColor() : 0;
        return (pen & 0xFFFFFF) == (MainActivity.INK_COLORS[0] & 0xFFFFFF) ? "purple" : "blue";
    }

    private static int colorFor(String name) {
        switch (name == null ? "" : name) {
            case "red": return MainActivity.INK_COLORS[3];
            case "green": return MainActivity.INK_COLORS[1];
            case "orange": return 0xFFF59E0B; // theme-ok: ink colour (page content)
            case "purple": return 0xFF8B5CF6; // theme-ok: ink colour (page content)
            case "black": return 0xFF1F1F24; // theme-ok: ink colour (page content)
            case "gray": return 0xFF8A8A93; // theme-ok: ink colour (page content)
            default: return MainActivity.INK_COLORS[0];
        }
    }

    // ---- the professor: a handwritten φ, on its own layer over the page -----------------------

    /** Where the professor stands on screen (layer coordinates) while it is not on the page. */
    private float shownX = Float.NaN, shownY = Float.NaN;

    /** Professor mode ended and the professor is fading out (it is still drawn). */
    private boolean exiting;

    private void showAvatar() {
        if (avatar == null) return;
        exiting = false;
        shownX = shownY = Float.NaN;
        avatar.animate().cancel();
        avatar.setScaleX(1f);
        avatar.setScaleY(1f);
        avatar.setVisibility(View.VISIBLE);
        avatar.setAlpha(0f);
        avatar.animate().alpha(1f).setDuration(Motion.ENTER_MS).setInterpolator(Motion.LAND).start();
        // It comes in with a hop.
        react(ProfessorFigure.REACT_NOTICE);
    }

    private void hideAvatar() {
        if (avatar == null) return;
        // It stays drawn where it was while it fades (a drop on the ✕ set it shrinking too).
        exiting = true;
        avatar.animate().alpha(0f).setDuration(Motion.EXIT_MS).setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                .withEndAction(() -> {
                    exiting = false;
                    figure.hidden();
                    if (!active) {
                        avatar.setVisibility(View.GONE);
                        avatar.setScaleX(1f);
                        avatar.setScaleY(1f);
                    }
                }).start();
    }

    /** What the professor is doing now, for its animation. */
    private int figureState() {
        if (recording || transcribing) return ProfessorFigure.LISTENING;
        if (!paused && job != null && job.started) {
            switch (job.kind) {
                case JOB_DRAW: return ProfessorFigure.WRITING;
                case JOB_POINT: return ProfessorFigure.POINTING;
                case JOB_ERASE: return ProfessorFigure.ERASING;
                default: break;
            }
        }
        if (paused) return ProfessorFigure.IDLE;
        if (VoiceMode.get(act).isSpeaking()) return ProfessorFigure.SPEAKING;
        if (thinking) return ProfessorFigure.THINKING;
        return ProfessorFigure.IDLE;
    }

    /** Canvas view coordinates → the professor's layer (both lie in the canvas area). */
    private float layerDx() {
        return act.canvas.getX() - (avatar != null ? avatar.getX() : 0f);
    }

    private float layerDy() {
        return act.canvas.getY() - (avatar != null ? avatar.getY() : 0f);
    }

    /**
     * Its resting place while it is not on the page: at the side of the screen it was last
     * dropped at (the right one at first), as far down as it was dropped.
     */
    private float[] home(View v) {
        float d = act.getResources().getDisplayMetrics().density;
        android.content.SharedPreferences prefs = act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE);
        boolean left = prefs.getBoolean(SIDE_PREF, false);
        float yFrac = prefs.getFloat(HEIGHT_PREF, 0.62f);
        float y = Math.max(110f * d, Math.min(v.getHeight() - 120f * d, v.getHeight() * yFrac));
        return new float[]{left ? 34f * d : v.getWidth() - 46f * d, y};
    }

    /** The professor's tip in page coordinates (where its pen starts from), or null. */
    private float[] figureOnPage() {
        if (pointerShown) return new float[]{pointerX, pointerY};
        if (act.canvas == null || Float.isNaN(shownX)) return null;
        return act.canvas.worldFromScreen(shownX - layerDx(), shownY - layerDy()).clone();
    }

    /**
     * Draws the professor (and the rings of what it shows) on its layer: at its pen's tip on
     * the page, or at its resting place; looking where the pen hovers. Asks for its own next
     * frame while Professor mode is on (calmer when it only rests).
     */
    private void drawAvatar(Canvas c, View v) {
        if (act.canvas == null || v.getWidth() == 0) return;
        if (!active && !exiting) return;
        long now = SystemClock.uptimeMillis();
        float d = act.getResources().getDisplayMetrics().density;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        if (!active) {
            // Fading out: where it was, at rest.
            if (!Float.isNaN(shownX)) {
                figure.pausedMark = false;
                figure.drawAt(c, shownX, shownY, d, t, now, ProfessorFigure.IDLE, Float.NaN, Float.NaN, 0f,
                        shownX > v.getWidth() / 2f);
            }
            return;
        }
        float dx = layerDx(), dy = layerDy();
        int state = figureState();
        boolean onJob = job != null && job.started;

        // Dragged: where the finger has it.
        if (dragging) {
            shownX = dragX;
            shownY = dragY;
        } else if (pointerShown) {
            // On the page: off screen (scrolled away) while nothing is under way, it walks back home.
            float[] p = act.canvas.screenFromWorld(pointerX, pointerY);
            float x = p[0] + dx, y = p[1] + dy;
            boolean visible = x > 12f * d && x < v.getWidth() - 12f * d && y > 70f * d && y < v.getHeight() - 12f * d;
            if (visible || onJob) {
                shownX = x;
                shownY = y;
            } else {
                pointerShown = false;
                shownX = x;
                shownY = y;
            }
        }
        if (!pointerShown && !dragging) {
            float[] h = home(v);
            if (Float.isNaN(shownX)) {
                shownX = h[0];
                shownY = h[1];
            } else {
                float k = 0.18f;
                shownX += (h[0] - shownX) * k;
                shownY += (h[1] - shownY) * k;
            }
        }
        // Let go after a drag: it jumps (in an arc) from there to where it rests or writes.
        if (snapStart >= 0 && !dragging) {
            float p = Math.min(1f, (now - snapStart) / (float) SNAP_MS);
            float e = 1f - (float) Math.pow(1f - p, 3);
            float tx = shownX, ty = shownY;
            if (!pointerShown) {
                float[] h = home(v);
                tx = h[0];
                ty = h[1];
            }
            shownX = snapFromX + (tx - snapFromX) * e;
            shownY = snapFromY + (ty - snapFromY) * e - 4f * p * (1f - p) * 26f * d;
            if (p >= 1f) snapStart = -1;
        }

        // Showing something: rings that open around it, twice.
        if (ringStart >= 0) {
            float[] cc = act.canvas.screenFromWorld(ringX, ringY);
            float[] edge = act.canvas.screenFromWorld(ringX + ringR, ringY);
            float r = Math.max(22f * d, Math.abs(edge[0] - cc[0]));
            float age = (now - ringStart) / 1000f;
            if (age > 1.6f) {
                ringStart = -1;
            } else {
                for (int k = 0; k < 2; k++) {
                    float a = age - k * 0.35f;
                    if (a < 0 || a > 1.1f) continue;
                    float grow = 0.75f + 0.35f * a;
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setStrokeWidth(3.5f * d);
                    ringPaint.setColor((t.primary & 0x00FFFFFF) | ((int) (200 * (1f - a / 1.1f)) << 24));
                    c.drawCircle(cc[0] + dx, cc[1] + dy, r * grow, ringPaint);
                }
                ringPaint.setStyle(Paint.Style.FILL);
                ringPaint.setColor((t.primary & 0x00FFFFFF) | ((int) (40 * Math.max(0f, 1f - age / 1.6f)) << 24));
                c.drawCircle(cc[0] + dx, cc[1] + dy, r, ringPaint);
            }
        }

        // Its eyes follow the pen hovering over the page.
        float lookX = Float.NaN, lookY = Float.NaN;
        if (!Float.isNaN(hoverX) && now - hoverAt < 2500L) {
            lookX = hoverX + dx;
            lookY = hoverY + dy;
        }
        if (figure.hovered && now - hoverAt > 600L) figure.hovered = false;
        figure.pausedMark = paused && !pausedForQuestion;
        // It leans away from the edge it is near (on the right half: to the left).
        boolean mirror = dragging || snapStart >= 0 ? shownX > v.getWidth() / 2f : shownX > v.getWidth() - 70f * d;
        figure.drawAt(c, shownX, shownY, d, t, now, state, lookX, lookY, micLevel, mirror);

        // The next frame: every frame while it moves, a calm rate while it rests.
        long wait = ProfessorFigure.frameMs(state);
        if (ringStart >= 0 || dragging || snapStart >= 0 || figure.reacting(now)
                || (!pointerShown && Math.abs(home(v)[0] - shownX) > 0.5f)) wait = 16;
        if (wait <= 16) v.postInvalidateOnAnimation();
        else v.postInvalidateDelayed(wait);
    }

    // ---- the pen hovering: where the professor looks, and what "this" and "here" mean ---------

    /** Pen hover over the canvas (CodeCanvasView): the eyes follow; while asking, still spots count. */
    private void onPenHover(float x, float y, boolean inside) {
        if (!active) return;
        long now = SystemClock.uptimeMillis();
        if (!inside) {
            hoverX = hoverY = Float.NaN;
            dwellX = dwellY = Float.NaN;
            figure.hovered = false;
            return;
        }
        hoverX = x;
        hoverY = y;
        hoverAt = now;
        // Over the professor itself: it closes its eyes (and can be tapped there).
        figure.hovered = avatar != null && figure.contains(x + layerDx(), y + layerDy());
        if (recording || typing) trackDwell(x, y, now);
    }

    /** A new question: the spots pointed at before it no longer count. */
    private void startPointing() {
        pointed.clear();
        dwellX = dwellY = Float.NaN;
        dwellTaken = false;
    }

    /** The pen held still (within a small circle) for a moment: a spot pointed at. */
    private void trackDwell(float x, float y, long now) {
        float r = act.dp(18);
        if (Float.isNaN(dwellX) || Math.hypot(x - dwellX, y - dwellY) > r) {
            dwellX = x;
            dwellY = y;
            dwellSince = now;
            dwellTaken = false;
            return;
        }
        if (!dwellTaken && now - dwellSince >= 350L) {
            dwellTaken = true;
            addPointed(dwellX, dwellY);
        }
    }

    private void addPointed(float viewX, float viewY) {
        if (act.canvas == null) return;
        float[] w = act.canvas.worldFromScreen(viewX, viewY).clone();
        float[] o = act.canvas.worldFromScreen(viewX + act.dp(24), viewY).clone();
        float near = Math.abs(o[0] - w[0]);
        if (!pointed.isEmpty()) {
            float[] last = pointed.get(pointed.size() - 1);
            if (Math.hypot(last[0] - w[0], last[1] - w[1]) < near) return;
        }
        pointed.add(w);
        while (pointed.size() > 6) pointed.remove(0);
    }

    /** The question goes: where the pen is still pointing counts too. */
    private void finishPointing() {
        long now = SystemClock.uptimeMillis();
        if (!Float.isNaN(hoverX) && now - hoverAt < 1000L) {
            if (!Float.isNaN(dwellX) && !dwellTaken && now - dwellSince >= 350L) addPointed(dwellX, dwellY);
            else if (pointed.isEmpty()) addPointed(hoverX, hoverY);
        }
    }

    /** The spots pointed at on board {@code b}, in board units, in order (only those on it). */
    private JSONArray pointedOn(Board b) {
        JSONArray out = new JSONArray();
        for (float[] w : pointed) {
            if (!b.world.contains(w[0], w[1])) continue;
            out.put(new JSONArray().put(Math.round((w[0] - b.world.left) / b.k)).put(Math.round((w[1] - b.world.top) / b.k)));
        }
        return out;
    }
}
