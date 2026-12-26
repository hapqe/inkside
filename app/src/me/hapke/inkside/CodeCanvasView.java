package me.hapke.inkside;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Trace;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Page-based PDF document editor: finger pans/zooms the page stack, stylus draws.
 * Annotations (ink, images, text) live in app data; the PDF file is the page substrate.
 */
public class CodeCanvasView extends View {
    public enum Tool { PENCIL, ERASER, LASSO, TEXT }

    public interface Listener {
        /** Canvas content changed — host should persist. */
        void onContentChanged();

        /** The plus on the empty canvas (no document open) was tapped: make a new document. */
        default void onEmptyCreateRequested() {}

        /** Finger long-press on canvas — host shows Paste / Delete Page menu. */
        void onCanvasLongPress(float worldX, float worldY, float screenX, float screenY);

        /** Selection set changed (lasso finalize / clear / delete / tap). */
        void onSelectionChanged(boolean hasSelection);

        /** Selection or viewport moved — host should reposition floating actions. */
        void onSelectionLayoutChanged();

        /** Pan/zoom began or ended — host should disable floating actions mid-gesture. */
        default void onNavigationChanged(boolean navigating) {}

        /** Lasso region closed (may be empty inside). */
        void onLassoRegionChanged(boolean hasRegion);

        default void onTextFieldEditRequested(String id) {}

        /** A touch landed outside the field being edited — commit and close the editor. */
        default void onTextFieldEditDismissRequested() {}

        /**
         * The selection was shaken while being dragged (it is back where it was picked up).
         * True when the shake set something off: the selection is then let go at the lift.
         */
        default boolean onSelectionShaken() {
            return false;
        }

        /** A text field was dragged open on the canvas (not a degenerate rect). */
        default void onTextFieldRectCreated() {}

        /** Text field content changed and may need LaTeX bitmap re-render. */
        default void onTextFieldNeedsLatexRender(String id) {}

        /**
         * User scrolled past the last page — host should grow the PDF (if blank-owned)
         * and call {@link #appendDocumentPage()}.
         */
        default void onRequestAppendPage() {}

        /**
         * User scrolled past the first page — host should prepend a blank page
         * and call {@link #prependDocumentPage()}.
         */
        default void onRequestPrependPage() {}

        /**
         * Double-tap on a placed element. The host may hand touches to the element so
         * its own controls work; until then the element behaves like any other image.
         */
        default void onLiveArtifactActivated(CanvasImage img) {}

        /**
         * Pen button was pressed, then the stylus moved in hover (no tip contact).
         * Host should supply favorites and call {@link #openFavoritesRadial}.
         */
        default void onFavoritesRadialOpenRequested(float x, float y) {}

        /** Tip pressed on a radial icon (short tap). */
        default void onFavoritesRadialPicked(String favoriteId) {}

        /** Tip long-pressed on a radial icon — host should remove it from favorites. */
        default void onFavoritesRadialRemoveRequested(String favoriteId) {}

        /**
         * Tip slid sideways off the radial's undo or redo icon: the host shows the
         * history scrubber at ({@code x}, {@code y}) in this view's coordinates.
         */
        default void onUndoScrubStart(float x, float y) {}

        /** The tip is {@code dx} px sideways from where the slide started. */
        default void onUndoScrubDrag(float dx) {}

        /** Tip lifted — the scrub ends at whatever step it reached. */
        default void onUndoScrubEnd() {}

        /**
         * A quick three-finger swipe: exactly one undo ({@code dir} < 0) or redo, whatever
         * the scrubber did on the way. Comes before {@link #onUndoScrubEnd} when it was open.
         */
        default void onUndoSwipe(int dir, boolean scrubbing) {}

        /** Whether undo / redo have anything to do changed. */
        default void onHistoryChanged(boolean canUndo, boolean canRedo) {}

        /**
         * Stylus barrel button edge. {@code primary} is {@link MotionEvent#BUTTON_STYLUS_PRIMARY};
         * otherwise secondary. {@code down} is true on press, false on release.
         */
        default void onStylusButton(boolean primary, boolean down) {}

        /** Three fingers started sliding up ({@code up}) or down: show the document switcher at (x, y). */
        default void onDocSwitchStart(float x, float y, boolean up) {}

        /** The fingers are {@code dy} px from where the switcher opened. */
        default void onDocSwitchDrag(float dy) {}

        /** The fingers lifted: open the document the switcher points at. */
        default void onDocSwitchEnd() {}

        /** A quick three-finger swipe up or down: to the other of the last two documents. */
        default void onDocSwipe() {}

        /** A four-finger swipe copied the selection ({@code cut}: cut it). */
        default void onClipboardGesture(boolean done, boolean cut) {}

        /** A four-finger swipe set to paste: at world point (wx, wy). */
        default void onPasteGesture(float wx, float wy) {}

        /** Four fingers swiped a way set to {@code action}, a {@link GestureActions} id. */
        default void onFourFingerAction(String action) {}

        /** Something was copied or cut on the canvas: it is now the newest clipboard content. */
        default void onCanvasCopied() {}

        /** A link chip was tapped: open {@code doc} ("" = this one) at page {@code page}. */
        default void onLinkTapped(String doc, int page) {}
    }

    private static final float ERASE_RADIUS_PX = 28f;
    private static final float MAX_IMAGE_WORLD = 520f;
    /** Longest side of a pasted or dropped image: about half a page wide, room to write beside it. */
    private static final float MAX_PASTED_IMAGE_WORLD = 260f;
    /** Gap left between auto-placed canvas objects. */
    private static final float PLACEMENT_GAP = 96f;

    private final Matrix viewMatrix = new Matrix();
    private final Matrix inverse = new Matrix();
    private final float[] tmp = new float[2];
    private final float[] navTmp = new float[2];
    private final float[] worldTmp = new float[2];
    private final float[] matrixValues = new float[9];
    private final RectF tmpRect = new RectF();
    private final RectF tmpRect2 = new RectF();
    private final RectF visibleWorld = new RectF();
    private DashPathEffect selectionDash;
    private float cachedDashScale = -1f;
    private boolean inverseDirty = true;
    private float cachedViewScale = 1f;
    private boolean contentDirty;

    private final Paint gutterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paperPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int sceneBgColor = 0xFF12141A;
    private static volatile ThemeConfig.CodeStyle currentCodeStyle = ThemeConfig.CODE_STYLES[0];
    /** Selection / lasso chrome — kept in sync with the app theme. */
    private int chromeAccent = 0xFFC4B5FD;
    private boolean chromeLight;
    private final Paint erasePreviewPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Drawn under the preview ring so it stays visible on white paper. */
    private final Paint eraseHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lassoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectionFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** The reserved slot an artifact's live overlay sits in. */
    private final Paint webSlotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Lasso preview, in screen pixels so it reads the same at every zoom. */
    private final Path lassoPath = new Path();
    private float[] lassoScreenPts = new float[64];
    /** The area the lasso will close around. */
    private final Paint lassoFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Under the dashes, so they stay visible on ink and on any paper. */
    private final Paint lassoHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The chord from the pen back to the start: where the lasso will close. */
    private final Paint lassoClosePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lassoDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path strokeDrawPath = new Path();
    /** Smoothed brush width for the in-progress stroke (EMA). */
    private float inkSmoothedWidth = -1f;
    /**
     * Ephemeral tip of the in-progress stroke. Under {@link #MIN_SAMPLE_DIST_PX} the
     * pen still moves; we must not rewrite the last committed sample (that collapsed
     * curves into straight chords) — keep the tip here for live drawing only.
     */
    private boolean inkHasTip;
    private float inkTipX, inkTipY, inkTipW;
    /** Pointer id that owns the current ink/erase/lasso stylus gesture. */
    private int inkPointerId = -1;
    /** Stylus hover tracking for the favorites radial (drawn in-canvas). */
    private boolean hoverInside;
    private float lastHoverX;
    private float lastHoverY;
    private float prevHoverX;
    private float prevHoverY;
    private long prevHoverMs;
    private float hoverVelX;
    private float hoverVelY;
    /** Short hover trail for robust flick direction on a quick button tap. */
    private static final int HOVER_TRAIL = 64;
    private final float[] hoverTrailX = new float[HOVER_TRAIL];
    private final float[] hoverTrailY = new float[HOVER_TRAIL];
    private final long[] hoverTrailT = new long[HOVER_TRAIL];
    private int hoverTrailHead;
    private int hoverTrailCount;
    /** Primary-button gesture timing for direction sampling. */
    private static final long FAVORITES_PRE_PRESS_MS = 200L;
    /** Drop the last N ms before release so the button-up jolt doesn't count. */
    private static final long FAVORITES_END_TRIM_MS = 50L;
    /** Hover + button hold before the radial is shown (quick flicks stay invisible). */
    private static final long FAVORITES_SHOW_DELAY_MS = 300L;
    private long favoritesGesturePressMs;
    private float favoritesGestureCx;
    private float favoritesGestureCy;
    private float favoritesPrePressDirX;
    private float favoritesPrePressDirY;
    private boolean favoritesPrePressDirValid;
    private Runnable favoritesFinalizeRunnable;
    private Runnable favoritesShowRunnable;
    private final RadialFavoritesPainter favoritesRadial;
    /**
     * Tip contacted the screen — do not open the favorites radial until the
     * primary button is released (or tip lifts while the button is up).
     */
    private boolean favoritesTipBlocked;
    /** When the stylus last touched, to tell a stroke whose lift went missing. */
    private long lastStylusAtMs;
    private boolean palmRejection = true;
    /**
     * Every touch goes through this before the canvas sees it, and the hand resting on the glass
     * is taken out of it ({@link PalmRejector} says how it is told apart).
     */
    private final PalmFilter palmFilter;
    private final Runnable palmTimer = new Runnable() {
        @Override
        public void run() {
            palmFilter.onTimer();
        }
    };
    /** The view when each finger of the current touch came down, put back if it was the hand. */
    private final android.util.SparseArray<float[]> cameraAtPointer = new android.util.SparseArray<>();
    private android.content.SharedPreferences palmPrefs;
    private final Runnable savePalmLearned = new Runnable() {
        @Override
        public void run() {
            if (palmPrefs != null) palmPrefs.edit().putString("learned", palmFilter.rejector().saveLearned()).apply();
        }
    };
    /** Camera when the current finger gesture began (the three-finger swipe and the chat swipe put it back). */
    private float palmStartScrollX, palmStartScrollY, palmStartScale = Float.NaN;
    private long palmStartDownMs = -1L;
    /** Hover-flick favorites + radial on primary pen hold. Off → hold is eraser only. */
    private boolean quickFavoritesEnabled = true;

    public boolean isPalmRejection() {
        return palmRejection;
    }

    // ---- Three and four fingers --------------------------------------------------------

    private final FingerSwipes fingerSwipes;
    /** The event {@link #fingerSwipes} is reading, for what three fingers landing has to end. */
    private MotionEvent swipeEvent;
    /** What four fingers swiping each way do, by {@link FingerSwipes}' directions (Settings → Gestures). */
    private final String[] fourFingerActions = GestureActions.defaults();
    /** Within this of a four-finger copy, another one cuts. */
    private static final long FOUR_CUT_WINDOW_MS = 1500L;
    private long fourCopiedAt;

    public String getFourFingerAction(int direction) {
        return fourFingerActions[direction];
    }

    public void setFourFingerAction(int direction, String action) {
        fourFingerActions[direction] = action;
        boolean any = false;
        for (String a : fourFingerActions) any |= !GestureActions.NONE.equals(a);
        fingerSwipes.fourOn = any;
    }

    /** Three fingers up or down: the last document, or the switcher if they stay (Settings → Gestures). */
    public boolean isThreeFingerDocs() {
        return fingerSwipes.docsOn;
    }

    public void setThreeFingerDocs(boolean on) {
        fingerSwipes.docsOn = on;
    }

    /** Three fingers sideways: one undo or redo, or the scrubber if they stay (Settings → Gestures). */
    public boolean isThreeFingerUndo() {
        return fingerSwipes.undoOn;
    }

    public void setThreeFingerUndo(boolean on) {
        fingerSwipes.undoOn = on;
    }

    private float pointerMeanX(MotionEvent e) {
        float sum = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) sum += e.getX(i);
        return sum / Math.max(1, e.getPointerCount());
    }

    private float pointerMeanY(MotionEvent e) {
        float sum = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) sum += e.getY(i);
        return sum / Math.max(1, e.getPointerCount());
    }

    /** Everything from three fingers landing until the last one lifts belongs to {@link FingerSwipes}. */
    private boolean handleFingerSwipes(MotionEvent event, int action) {
        swipeEvent = event;
        return fingerSwipes.onEvent(action, event.getPointerCount(), pointerMeanX(event), pointerMeanY(event),
                event.getEventTime());
    }

    private FingerSwipes.Host fingerSwipesHost() {
        return new FingerSwipes.Host() {
            @Override
            public boolean ready() {
                return document.isOpen();
            }

            @Override
            public void landed() {
                // End what two fingers started, and put the view back where it was.
                if (!Float.isNaN(palmStartScale)) {
                    camScale = palmStartScale;
                    camScrollX = palmStartScrollX;
                    camScrollY = palmStartScrollY;
                    applyCamera();
                }
                MotionEvent cancel = MotionEvent.obtain(swipeEvent);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                try {
                    onTouchEvent(cancel);
                } finally {
                    cancel.recycle();
                }
                invalidate();
            }

            @Override
            public void undoSwipe(int dir, boolean scrubbing) {
                android.util.Log.d("InksideGesture", "three fingers: " + (dir < 0 ? "undo" : "redo"));
                if (listener != null) listener.onUndoSwipe(dir, scrubbing);
            }

            @Override
            public void scrubStart(float x, float y) {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                if (listener != null) listener.onUndoScrubStart(x, y);
            }

            @Override
            public void scrubDrag(float dx) {
                if (listener != null) listener.onUndoScrubDrag(dx);
            }

            @Override
            public void scrubEnd() {
                if (listener != null) listener.onUndoScrubEnd();
            }

            @Override
            public void docSwipe() {
                android.util.Log.d("InksideGesture", "three fingers: last document");
                if (listener != null) listener.onDocSwipe();
            }

            @Override
            public void docsStart(float x, float y, boolean up) {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                if (listener != null) listener.onDocSwitchStart(x, y, up);
            }

            @Override
            public void docsDrag(float dy) {
                if (listener != null) listener.onDocSwitchDrag(dy);
            }

            @Override
            public void docsEnd() {
                if (listener != null) listener.onDocSwitchEnd();
            }

            @Override
            public void fourSwipe(int direction, float x, float y) {
                finishFourFingerSwipe(direction, x, y);
            }
        };
    }

    /** Does what that swipe is set to; (x, y) is around where the fingers started. */
    private void finishFourFingerSwipe(int direction, float x, float y) {
        if (direction == FingerSwipes.NO_SWIPE) {
            android.util.Log.d("InksideGesture", "four fingers: no clear swipe");
            return;
        }
        String action = fourFingerActions[direction];
        android.util.Log.d("InksideGesture", "four fingers: " + direction + " = " + action);
        if (GestureActions.NONE.equals(action)) return;
        performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
        switch (action) {
            case GestureActions.COPY: {
                // Copying what was only just copied means cut.
                long now = android.os.SystemClock.uptimeMillis();
                boolean cut = now - fourCopiedAt < FOUR_CUT_WINDOW_MS && hasSelection();
                boolean done = cut ? cutSelection() : copySelectionToClipboard();
                fourCopiedAt = cut ? 0L : now;
                android.util.Log.d("InksideGesture", (cut ? "cut " : "copy ") + done
                        + " clip=" + clipStrokes.size() + "/" + clipImages.size() + "/" + clipTextFields.size());
                if (listener != null) listener.onClipboardGesture(done, cut);
                break;
            }
            case GestureActions.CUT: {
                boolean done = cutSelection();
                if (listener != null) listener.onClipboardGesture(done, true);
                break;
            }
            case GestureActions.PASTE: {
                ensureInverse();
                worldTmp[0] = x;
                worldTmp[1] = y;
                inverse.mapPoints(worldTmp);
                android.util.Log.d("InksideGesture", "paste at " + worldTmp[0] + "," + worldTmp[1]
                        + " clip=" + clipStrokes.size() + "/" + clipImages.size() + "/" + clipTextFields.size());
                if (listener != null) listener.onPasteGesture(worldTmp[0], worldTmp[1]);
                break;
            }
            default:
                if (listener != null) listener.onFourFingerAction(action);
                break;
        }
    }

    public void setPalmRejection(boolean on) {
        if (palmRejection == on) return;
        palmRejection = on;
        removeCallbacks(palmTimer);
        palmFilter.reset();
    }

    // ---- Finger mode: one finger is the pen ----------------------------------------------

    /** A stroke a second finger joins this soon was the first finger of a pinch landing, not writing. */
    private static final long FINGER_INK_GRACE_MS = 250L;
    private static final int FINGER_IDLE = 0, FINGER_PEN = 1, FINGER_HANDS = 2;
    private boolean fingerMode;
    private int fingerState = FINGER_IDLE;
    private long fingerPenDownMs;

    /**
     * Finger mode, for writing without a pen: one finger does what the pen does with the
     * tool that is out (write, erase, lasso), two fingers still scroll and zoom. A real pen
     * keeps working. The resting hand cannot be told from a writing finger here, so palm
     * rejection is out of the way while this is on.
     */
    public void setFingerMode(boolean on) {
        if (fingerMode == on) return;
        fingerMode = on;
        fingerState = FINGER_IDLE;
        removeCallbacks(palmTimer);
        palmFilter.reset();
    }

    public boolean isFingerMode() {
        return fingerMode;
    }

    /** One finger's touch as the pen's: the same place and time, the pen's tool type, an even pressure. */
    private static MotionEvent asPen(MotionEvent e, int action) {
        MotionEvent.PointerProperties[] props = {new MotionEvent.PointerProperties()};
        e.getPointerProperties(0, props[0]);
        props[0].toolType = MotionEvent.TOOL_TYPE_STYLUS;
        MotionEvent.PointerCoords[] c = {new MotionEvent.PointerCoords()};
        int n = action == MotionEvent.ACTION_MOVE ? e.getHistorySize() : 0;
        if (n > 0) e.getHistoricalPointerCoords(0, 0, c[0]);
        else e.getPointerCoords(0, c[0]);
        c[0].pressure = 0.5f;
        MotionEvent out = MotionEvent.obtain(e.getDownTime(), n > 0 ? e.getHistoricalEventTime(0) : e.getEventTime(),
                action, 1, props, c, e.getMetaState(), 0, e.getXPrecision(), e.getYPrecision(),
                e.getDeviceId(), e.getEdgeFlags(), android.view.InputDevice.SOURCE_STYLUS, e.getFlags());
        for (int h = 1; h <= n; h++) {
            if (h < n) e.getHistoricalPointerCoords(0, h, c[0]);
            else e.getPointerCoords(0, c[0]);
            c[0].pressure = 0.5f;
            out.addBatch(h < n ? e.getHistoricalEventTime(h) : e.getEventTime(), c, e.getMetaState());
        }
        return out;
    }

    private boolean dispatchAsPen(MotionEvent e, int action) {
        MotionEvent pen = asPen(e, action);
        try {
            return super.dispatchTouchEvent(pen);
        } finally {
            pen.recycle();
        }
    }

    /** A touch in finger mode. */
    private boolean dispatchFingerMode(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            int tool = event.getToolType(0);
            boolean pen = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER;
            // A real pen is itself; with no document open there is nothing to write on.
            fingerState = pen || !document.isOpen() ? FINGER_HANDS : FINGER_PEN;
            fingerPenDownMs = event.getEventTime();
            try {
                requestUnbufferedDispatch(event);
            } catch (Throwable ignored) {
            }
        }
        if (fingerState != FINGER_PEN) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) fingerState = FINGER_IDLE;
            return super.dispatchTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            // A second finger: this is scrolling or zooming. What the first one wrote while
            // it was alone goes if it only just landed, and stays if it was well under way.
            fingerState = FINGER_HANDS;
            if (activeStroke != null && event.getEventTime() - fingerPenDownMs <= FINGER_INK_GRACE_MS) {
                cancelShapeHold();
                drawBaseline = null;
                activeStroke = null;
                clearInkPointer();
                flushPendingPdfReady();
                invalidate();
            }
            // The pen's gesture ends here; a stroke well under way is kept by this.
            dispatchAsPen(event, MotionEvent.ACTION_CANCEL);
            // The fingers' own gesture starts here, with the first finger where it is now.
            MotionEvent.PointerProperties[] props = {new MotionEvent.PointerProperties()};
            MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
            int first = event.getActionIndex() == 0 ? 1 : 0;
            event.getPointerProperties(first, props[0]);
            event.getPointerCoords(first, coords[0]);
            MotionEvent down = MotionEvent.obtain(event.getDownTime(), event.getEventTime(), MotionEvent.ACTION_DOWN,
                    1, props, coords, event.getMetaState(), 0, event.getXPrecision(), event.getYPrecision(),
                    event.getDeviceId(), event.getEdgeFlags(), event.getSource(), event.getFlags());
            try {
                super.dispatchTouchEvent(down);
            } finally {
                down.recycle();
            }
            return super.dispatchTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) fingerState = FINGER_IDLE;
        return dispatchAsPen(event, action);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (fingerMode) return dispatchFingerMode(event);
        if (!palmRejection) return super.dispatchTouchEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            // Asked on the real event: a touch held back reaches onTouchEvent outside of it.
            try {
                requestUnbufferedDispatch(event);
            } catch (Throwable ignored) {
            }
        }
        return palmFilter.onTouch(event, panFlinging || !panScroller.isFinished());
    }

    /** What the palm filter lets through, on to the canvas's own handling. */
    private boolean deliverFilteredTouch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) cameraAtPointer.clear();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            int i = e.getActionIndex();
            int tool = e.getToolType(i);
            if (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER) {
                cameraAtPointer.put(e.getPointerId(i), new float[]{camScale, camScrollX, camScrollY});
            }
        }
        return super.dispatchTouchEvent(e);
    }

    /** A contact the canvas had turned out to be the hand: the view goes back to where it was before it. */
    private void undoHandContact(int pointerId) {
        float[] cam = cameraAtPointer.get(pointerId);
        cameraAtPointer.remove(pointerId);
        if (cam == null || !document.isOpen()) return;
        stopPanFling();
        camScale = cam[0];
        camScrollX = cam[1];
        camScrollY = cam[2];
        applyCamera();
        markMatrixDirty();
        invalidate();
    }

    /** A thin outline around pen strokes (and text) that are close to the page colour. */
    private boolean penOutline;

    public boolean isPenOutline() {
        return penOutline;
    }

    public void setPenOutline(boolean on) {
        if (penOutline == on) return;
        penOutline = on;
        PenOutline.enabled = on;
        PenOutline.paper = this::getThemePaperColor;
        markSceneDirty();
        invalidate();
    }

    private boolean needsPenOutline(Stroke s) {
        return penOutline && s.brush == BRUSH_INK && PenOutline.needed(s.color);
    }

    public boolean isShapeSnapEnabled() {
        return shapeSnapEnabled;
    }

    /** Hold the pen still at the end of a stroke to turn it into a clean shape. */
    public void setShapeSnapEnabled(boolean on) {
        shapeSnapEnabled = on;
        if (!on) cancelShapeHold();
    }

    public boolean isQuickFavoritesEnabled() {
        return quickFavoritesEnabled;
    }

    public void setQuickFavoritesEnabled(boolean on) {
        quickFavoritesEnabled = on;
        if (!on) {
            cancelFavoritesRadial();
            releaseFavoritesRadialGesture();
            clearPenEraseArm();
        }
    }

    /** A single touch event never moves a real finger this far; a palm landing does. */
    private static final float JUMP_MM = 30f;

    private float mmToPx(float mm) {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float dpi = dm.xdpi > 1f ? dm.xdpi : dm.densityDpi;
        return mm * dpi / 25.4f;
    }

    /** No pen event for this long with a stroke still open = the stroke is never coming back. */
    private static final long INK_ABANDON_MS = 2_000L;

    // ---- Shape snapping ---------------------------------------------------------------

    private boolean shapeSnapEnabled = true;
    /** Pen still this long, mid-stroke, snaps the stroke to a shape. */
    private static final long SHAPE_HOLD_MS = 500L;
    /** Screen dp the pen may wander and still count as held still. */
    private static final float SHAPE_HOLD_SLOP_DP = 5f;
    /** Smallest stroke (screen dp across) worth snapping. */
    private static final float SHAPE_MIN_DP = 22f;
    private static final long SHAPE_MORPH_MS = 180L;
    private static final int SHAPE_MORPH_POINTS = 128;
    private final Runnable shapeHoldRunnable = this::trySnapShape;
    private Stroke shapeHoldStroke;
    private float shapeHoldX;
    private float shapeHoldY;
    /** The shape as snapped; resizing always starts from it, so nothing drifts. */
    private ShapeRecognizer.Shape snapBase;
    private float snapHandleX;
    private float snapHandleY;
    private float snapWidth;
    /** Raw stroke resampled, morphing into the shape just after it snaps. */
    private float[] morphFromX;
    private float[] morphFromY;
    private long morphStartMs;
    private Stroke morphStroke;

    /** Start (or restart) the still-pen timer at this screen point. */
    private void armShapeHold(Stroke stroke, float sx, float sy) {
        removeCallbacks(shapeHoldRunnable);
        if (!shapeSnapEnabled || snapBase != null) return;
        shapeHoldStroke = stroke;
        shapeHoldX = sx;
        shapeHoldY = sy;
        postDelayed(shapeHoldRunnable, SHAPE_HOLD_MS);
    }

    /** Pen moved: only real movement restarts the timer, not the jitter of holding still. */
    private void trackShapeHold(Stroke stroke, float sx, float sy) {
        if (!shapeSnapEnabled || snapBase != null) return;
        float slop = SHAPE_HOLD_SLOP_DP * getResources().getDisplayMetrics().density;
        float dx = sx - shapeHoldX;
        float dy = sy - shapeHoldY;
        if (stroke != shapeHoldStroke || dx * dx + dy * dy > slop * slop) {
            armShapeHold(stroke, sx, sy);
        }
    }

    private void cancelShapeHold() {
        removeCallbacks(shapeHoldRunnable);
        shapeHoldStroke = null;
        snapBase = null;
        morphFromX = null;
        morphFromY = null;
    }

    private void trySnapShape() {
        Stroke s = activeStroke;
        if (s == null || s != shapeHoldStroke || snapBase != null || !shapeSnapEnabled) return;
        int n = s.samples.size();
        if (n < 4) return;
        float[] xs = new float[n];
        float[] ys = new float[n];
        float[] ws = new float[n];
        for (int i = 0; i < n; i++) {
            Sample p = s.samples.get(i);
            xs[i] = p.x;
            ys[i] = p.y;
            ws[i] = p.width;
        }
        float dens = getResources().getDisplayMetrics().density;
        float minSize = SHAPE_MIN_DP * dens / Math.max(0.01f, viewScale());
        ShapeRecognizer.Shape shape = ShapeRecognizer.recognize(xs, ys, n, minSize);
        if (shape == null) return;
        java.util.Arrays.sort(ws);
        snapWidth = ws[n / 2];
        float[][] from = ShapeRecognizer.resample(xs, ys, n, SHAPE_MORPH_POINTS);
        morphFromX = from != null ? from[0] : null;
        morphFromY = from != null ? from[1] : null;
        morphStartMs = android.os.SystemClock.uptimeMillis();
        snapBase = shape;
        // Resizing is measured from where the pen is now.
        Sample last = s.samples.get(n - 1);
        snapHandleX = inkHasTip ? inkTipX : last.x;
        snapHandleY = inkHasTip ? inkTipY : last.y;
        inkHasTip = false;
        applyShape(s, shape);
        performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
        fireLiveStroke();
        postInvalidateOnAnimation();
    }

    /** Pen moved while a snapped shape is held: reshape it to follow. */
    private void resizeSnappedShape(float worldX, float worldY) {
        if (snapBase == null || activeStroke == null) return;
        applyShape(activeStroke,
                ShapeRecognizer.resized(snapBase, snapHandleX, snapHandleY, worldX, worldY));
        fireLiveStroke();
        postInvalidateOnAnimation();
    }

    /** Replace the stroke's samples with the shape's outline at an even width. */
    private void applyShape(Stroke s, ShapeRecognizer.Shape shape) {
        s.samples.clear();
        float w = snapWidth;
        // Close enough together for the eraser and lasso, which test samples.
        float spacing = Math.max(2f, w * 0.8f);
        int curve = 48;
        if (!shape.hasCorners()) {
            double perim = 2 * Math.PI * Math.sqrt((shape.hu * shape.hu + shape.hv * shape.hv) / 2);
            curve = (int) Math.max(48, Math.min(720, perim / spacing));
        }
        float[] o = ShapeRecognizer.outline(shape, curve);
        int k = o.length / 2;
        if (!shape.hasCorners()) {
            for (int i = 0; i < k; i++) s.samples.add(new Sample(o[2 * i], o[2 * i + 1], w));
            s.recomputeBounds();
            return;
        }
        // Closed outlines start mid-edge, so every real corner is an interior vertex.
        float[] seq;
        if (shape.isClosed()) {
            int m = k - 1;
            seq = new float[2 * (m + 2)];
            float mx = (o[0] + o[2]) / 2;
            float my = (o[1] + o[3]) / 2;
            seq[0] = mx;
            seq[1] = my;
            for (int i = 1; i <= m; i++) {
                seq[2 * i] = o[2 * (i % m)];
                seq[2 * i + 1] = o[2 * (i % m) + 1];
            }
            seq[2 * (m + 1)] = mx;
            seq[2 * (m + 1) + 1] = my;
        } else {
            seq = o;
        }
        // Midpoint smoothing rounds a corner as far as its neighbours sit from it:
        // a sample just either side keeps corners crisp.
        float eps = Math.max(0.2f, w * 0.3f);
        int segs = seq.length / 2 - 1;
        for (int i = 0; i < segs; i++) {
            float px = seq[2 * i], py = seq[2 * i + 1];
            float qx = seq[2 * i + 2], qy = seq[2 * i + 3];
            float len = (float) Math.hypot(qx - px, qy - py);
            if (len < 1e-4f) continue;
            float ex = (qx - px) / len;
            float ey = (qy - py) / len;
            float near = Math.min(eps, len / 3f);
            if (i == 0) s.samples.add(new Sample(px, py, w));
            else s.samples.add(new Sample(px + ex * near, py + ey * near, w));
            for (float d = spacing; d < len - spacing * 0.5f; d += spacing) {
                s.samples.add(new Sample(px + ex * d, py + ey * d, w));
            }
            if (i < segs - 1) s.samples.add(new Sample(qx - ex * near, qy - ey * near, w));
            s.samples.add(new Sample(qx, qy, w));
        }
        s.recomputeBounds();
    }

    /**
     * Draws the stroke part-way between how it was drawn and the shape it snapped to.
     * Returns false once the morph is over (or there is none).
     */
    private boolean drawShapeMorph(Canvas canvas, Stroke s) {
        if (snapBase == null || morphFromX == null) return false;
        long el = android.os.SystemClock.uptimeMillis() - morphStartMs;
        if (el >= SHAPE_MORPH_MS) {
            morphFromX = null;
            morphFromY = null;
            return false;
        }
        int n = s.samples.size();
        if (n < 2) return false;
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = s.samples.get(i).x;
            ys[i] = s.samples.get(i).y;
        }
        if (snapBase.isClosed()) alignLoop(xs, ys, morphFromX, morphFromY);
        float[][] to = ShapeRecognizer.resample(xs, ys, n, SHAPE_MORPH_POINTS);
        if (to == null) return false;
        float t = SHAPE_MORPH_EASE.getInterpolation(el / (float) SHAPE_MORPH_MS);
        if (morphStroke == null) morphStroke = new Stroke(s.color, s.colorName);
        morphStroke.color = s.color;
        morphStroke.brush = s.brush;
        morphStroke.samples.clear();
        for (int i = 0; i < SHAPE_MORPH_POINTS; i++) {
            morphStroke.samples.add(new Sample(
                    morphFromX[i] + (to[0][i] - morphFromX[i]) * t,
                    morphFromY[i] + (to[1][i] - morphFromY[i]) * t, snapWidth));
        }
        if (s.brush != BRUSH_INK) drawEffectStroke(canvas, morphStroke, strokePaint, true);
        else drawStrokeSegments(canvas, morphStroke, strokePaint, strokeDrawPath);
        postInvalidateOnAnimation();
        return true;
    }

    private static final android.view.animation.PathInterpolator SHAPE_MORPH_EASE =
            new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f);

    /**
     * Rotate (and if needed reverse) a closed loop so it starts nearest where the hand
     * drawing began and runs the same way round — otherwise the morph would swirl.
     */
    private static void alignLoop(float[] xs, float[] ys, float[] refX, float[] refY) {
        int n = xs.length - 1; // last point repeats the first
        if (n < 3) return;
        double a1 = 0, a2 = 0;
        for (int i = 0; i < n; i++) a1 += xs[i] * ys[i + 1] - xs[i + 1] * ys[i];
        for (int i = 0; i < refX.length - 1; i++) a2 += refX[i] * refY[i + 1] - refX[i + 1] * refY[i];
        float[] bx = new float[n];
        float[] by = new float[n];
        for (int i = 0; i < n; i++) {
            int j = (a1 >= 0) == (a2 >= 0) ? i : (n - i) % n;
            bx[i] = xs[j];
            by[i] = ys[j];
        }
        int start = 0;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            float dx = bx[i] - refX[0];
            float dy = by[i] - refY[0];
            float d = dx * dx + dy * dy;
            if (d < best) {
                best = d;
                start = i;
            }
        }
        for (int i = 0; i <= n; i++) {
            xs[i] = bx[(start + i) % n];
            ys[i] = by[(start + i) % n];
        }
    }

    /** Drop a stroke the pen never finished, keeping what it had drawn. */
    private void abandonInkStroke() {
        cancelShapeHold();
        if (activeStroke != null && !activeStroke.samples.isEmpty()) {
            Stroke done = activeStroke;
            done.recomputeBounds();
            done.thin();
            recordUndoPoint();
            inkStrokes.add(done);
            commitStrokeToBackdrop(done);
            post(this::notifyContentChanged);
        }
        drawBaseline = null;
        activeStroke = null;
        clearInkPointer();
        flushPendingPdfReady();
        invalidate();
    }
    /** Min spacing between stored samples, in screen pixels. */
    private static final float MIN_SAMPLE_DIST_PX = 0.75f;
    private static final float WIDTH_SMOOTH = 0.4f;
    /**
     * A stroke's first samples take on the width it settles into by its
     * {@code START_SETTLE_SAMPLES}th sample. Pen-down pressure is unreliable (it often
     * spikes), and drawn as it came it left a fat dot at the start of every stroke.
     */
    private static final int START_SETTLE_SAMPLES = 4;
    /**
     * How closely the rendered curve tracks the pen, 0..1.
     *
     * <p>Each segment is a quadratic through the midpoints of neighbouring samples.
     * At 0 the sample is only a control point, so the curve is pulled toward it but
     * never reaches it — that rounding is what reads as stabilisation. At 1 the
     * control point is placed so the curve passes exactly through the sample.
     */
    private float strokeFollow = 0.85f;

    /** 0 = follows the pen exactly, 1 = maximum smoothing. */
    public float getStabilization() {
        return 1f - strokeFollow;
    }

    public void setStabilization(float amount) {
        strokeFollow = 1f - Math.max(0f, Math.min(1f, amount));
        strokeGeomVersion++;
        markSceneDirty();
        invalidate();
    }

    /**
     * How much stylus pressure varies stroke width. 0 = constant width,
     * 1 = full pressure response.
     */
    private float pressureSensitivity = 1f;

    public float getPressureSensitivity() {
        return pressureSensitivity;
    }

    public void setPressureSensitivity(float amount) {
        pressureSensitivity = Math.max(0f, Math.min(1f, amount));
    }

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final int touchSlop;
    private final int minFlingVelocity;
    private final int maxFlingVelocity;
    private final OverScroller panScroller;
    private VelocityTracker panVelocityTracker;
    private boolean panFlinging;
    /**
     * Document camera — ScrollView-style: screen = world * camScale - (camScrollX, camScrollY).
     * Fling drives absolute scroll positions via {@link OverScroller} (same as framework ScrollView).
     */
    private float camScale = 1f;
    private float camScrollX = 0f;
    private float camScrollY = 0f;
    /** Platform friction — native ScrollView feel. */
    private static final float PAN_FLING_FRICTION = 1f;
    private float lastFocusX, lastFocusY;
    private boolean navigating;
    private boolean suppressFingerNav;
    private boolean fingerPanArmed;
    /** True after DOWN interrupted a coast — tap settles; only touch-slop arms a new pan. */
    private boolean interruptedPanFling;
    /** Scale at the start of the current pinch, and whether it has actually changed. */
    private float pinchStartScale = 1f;
    private boolean pinchChangedScale;
    private float fingerDownX, fingerDownY;
    private final Runnable fingerLongPressRunnable = new Runnable() {
        @Override
        public void run() {
            // Only a real pan cancels long-press — beginNavigation() freezes the
            // backdrop without setting fingerPanArmed.
            if (fingerPanArmed || suppressFingerNav) return;
            if (movingSelection || transformingSelection || drawingLasso) return;
            suppressFingerNav = true;
            setNavigating(false);
            endNavigation();
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            float[] w = screenToWorld(fingerDownX, fingerDownY);
            if (listener != null) {
                listener.onCanvasLongPress(w[0], w[1], fingerDownX, fingerDownY);
            }
        }
    };

    private final List<Stroke> inkStrokes = new ArrayList<>();
    private final List<CanvasImage> images = new ArrayList<>();
    private final List<CanvasTextField> textFields = new ArrayList<>();
    /** Placed artifacts are images with a livePath — same selection, same everything. */
    public List<CanvasImage> getLiveImages() {
        List<CanvasImage> out = new ArrayList<>();
        for (CanvasImage img : images) {
            if (img.isLive()) out.add(img);
        }
        return out;
    }

    /** CSS pixels per world unit inside a placed element. */
    public static final float WEB_CSS_PER_WORLD = 2.4f;

    private static final float WEB_BLOCK_PAGE_FRACTION = 0.38f;

    private float defaultLiveWidth() {
        float pageW = document.pageWidth > 1f ? document.pageWidth : 595f;
        return Math.max(180f, pageW * WEB_BLOCK_PAGE_FRACTION);
    }

    /** Place an artifact at the middle of what is on screen. */
    public CanvasImage addLiveArtifact(String path) {
        float[] c = getViewCenterWorld();
        return addLiveArtifact(path, c[0], c[1]);
    }

    /** Place an artifact centred on a world point (a drop). */
    public CanvasImage addLiveArtifact(String path, float worldX, float worldY) {
        float w = defaultLiveWidth();
        CanvasImage img = new CanvasImage(null, worldX, worldY, w, w * 0.66f);
        img.livePath = path;
        recordUndoPoint();
        images.add(img);
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        notifySelectionLayout();
        return img;
    }

    /**
     * Lock a placed element to the shape its content actually wants.
     *
     * <p>Called once the host has measured the artifact. The top edge stays put, so a
     * fit does not appear to jump the element up the page.
     */
    public void setLiveAspect(CanvasImage img, float heightOverWidth) {
        if (img == null || !img.isLive()) return;
        if (!(heightOverWidth > 0.05f) || heightOverWidth > 6f) return;
        img.liveAspect = heightOverWidth;
        float want = img.width * heightOverWidth;
        if (Math.abs(want - img.height) < 0.5f) return;
        img.setCenter(img.cx, img.cy + (want - img.height) * 0.5f);
        img.setSize(img.width, want);
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        notifySelectionLayout();
    }

    /**
     * Put every placed element back on its own aspect ratio.
     *
     * <p>A slot whose proportions drift away from the page inside it just crops or pads
     * the page, so the ratio is not the user's to change — resizing decides how much of
     * the artifact is on screen, nothing else.
     */
    private void enforceLiveAspects() {
        for (CanvasImage img : images) {
            if (img == null || !img.isLive() || img.liveAspect <= 0f) continue;
            float want = img.width * img.liveAspect;
            if (Math.abs(want - img.height) > 0.5f) img.setSize(img.width, want);
        }
    }

    /** The completed tap that a second one could pair with, or null. */
    private CanvasImage lastLiveTapImg;
    private long lastLiveTapMs;
    private float lastLiveTapX;
    private float lastLiveTapY;
    /** The press in flight, held until its release says whether it was a tap. */
    private CanvasImage pendingLiveTapImg;
    private long pendingLiveTapMs;
    private float pendingLiveTapX;
    private float pendingLiveTapY;
    /** True from the entering tap until its UP, so no pan starts underneath. */
    private boolean swallowingLiveEnter;
    private static final float LIVE_TAP_SLOP = 48f;

    private CanvasImage liveArtifactAt(float screenX, float screenY) {
        float[] w = screenToWorld(screenX, screenY);
        for (int i = images.size() - 1; i >= 0; i--) {
            CanvasImage img = images.get(i);
            if (img.isLive() && img.contains(w[0], w[1])) return img;
        }
        return null;
    }

    /**
     * Second finger tap inside the same placed element — hand it to the host.
     *
     * @return true when this press completes a double tap and the host was told
     */
    private boolean liveArtifactDoubleTap(float screenX, float screenY) {
        CanvasImage hit = liveArtifactAt(screenX, screenY);
        pendingLiveTapImg = hit;
        pendingLiveTapMs = System.currentTimeMillis();
        pendingLiveTapX = screenX;
        pendingLiveTapY = screenY;
        if (hit == null) {
            lastLiveTapImg = null;
            return false;
        }
        boolean second = hit == lastLiveTapImg
                && pendingLiveTapMs - lastLiveTapMs
                        <= android.view.ViewConfiguration.getDoubleTapTimeout()
                && Math.abs(screenX - lastLiveTapX) < LIVE_TAP_SLOP
                && Math.abs(screenY - lastLiveTapY) < LIVE_TAP_SLOP;
        if (!second) return false;
        lastLiveTapImg = null;
        pendingLiveTapImg = null;
        if (listener != null) listener.onLiveArtifactActivated(hit);
        return true;
    }

    /**
     * Decide whether the press that just ended counts as the first of a double tap.
     *
     * <p>Only a real tap does. Pairing two presses regardless meant two quick drags
     * that happened to start in the same place — scrolling the page twice, say —
     * dropped the user inside the element.
     */
    private void noteLiveTapRelease(boolean up, float screenX, float screenY) {
        CanvasImage img = pendingLiveTapImg;
        pendingLiveTapImg = null;
        if (img == null) return;
        long now = System.currentTimeMillis();
        boolean tap = up
                && now - pendingLiveTapMs <= android.view.ViewConfiguration.getTapTimeout() * 2L
                && Math.abs(screenX - pendingLiveTapX) < LIVE_TAP_SLOP
                && Math.abs(screenY - pendingLiveTapY) < LIVE_TAP_SLOP;
        if (!tap) {
            lastLiveTapImg = null;
            return;
        }
        lastLiveTapImg = img;
        lastLiveTapMs = now;
        lastLiveTapX = screenX;
        lastLiveTapY = screenY;
    }

    /** Screen rect for a placed element, so the host can sit its WebView on it. */
    public RectF getImageScreenRect(CanvasImage img) {
        if (img == null) return null;
        RectF r = new RectF(img.bounds());
        viewMatrix.mapRect(r);
        return r;
    }
    private Stroke activeStroke;
    /** Field currently open in the in-place editor; its text is drawn by the overlay instead. */
    private CanvasTextField editingTextField;

    /** Open PDF document (null / closed = empty state). */
    private final DocumentPages document = new DocumentPages();
    private boolean appendPageRequested;
    private boolean prependPageRequested;
    /** 0..1 fill for the overscroll “add page” ring. */
    private float overscrollCharge;
    /** True = charge above first page (prepend); false = below last page (append). */
    private boolean overscrollAtTop;
    /** True while animating the page stack back after an incomplete overscroll. */
    private boolean overscrollSnapping;
    private android.animation.ValueAnimator overscrollSnapAnimator;
    /** Visual rubber-band travel after the slack zone (screen px). */
    private static final float OVERSCROLL_MAX_PX = 620f;
    /** Pull past slack needed to fill the ring / commit a page. */
    private static final float OVERSCROLL_CHARGE_PX = 480f;
    /** Ring full: the indicator shows "ready", and releasing now adds a page. */
    private static final float OVERSCROLL_READY = 0.999f;
    /**
     * A finger still this fast when it lifts was flicking, not pulling (dp/s): no page. Quick
     * swipes towards the end of a long document filled the ring on the way and added blank
     * pages nobody asked for; a pull that means it slows down to let go.
     */
    private static final float OVERSCROLL_COMMIT_MAX_SPEED_DP = 1000f;
    /** Ready state already announced with a haptic tick for this pull. */
    private boolean overscrollReadyFelt;
    /** Resting inset above first / below last page (dp). */
    private static final float DOCUMENT_REST_PAD_DP = 52f;
    /** Extra pull past rest before the add-page ring starts charging (dp). */
    private static final float OVERSCROLL_SLACK_DP = 48f;
    private final Paint overscrollRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overscrollFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overscrollPlusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF overscrollArcRect = new RectF();
    private final float[] overscrollEdgePts = new float[2];
    /** Reused by {@link #panCameraBy} to avoid allocations during drag. */
    private final float[] panScrollRangeTmp = new float[4];
    private int pagePaperColor = 0xFFFFFFFF;
    private final Paint emptyHintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int inkColor = 0xFF4C8DFF;
    private String inkName = "blue";
    private float baseThicknessPx = 4.5f;
    private boolean eraseMode = false;
    private Tool currentTool = Tool.PENCIL;
    private float eraseX = Float.NaN, eraseY = Float.NaN;
    private Listener listener;

    private boolean selectInk = true;
    private boolean selectImages = true;
    /** Lasso-only target filters (independent from eraser). */
    private boolean lassoSelectInk = true;
    private boolean lassoSelectImages = true;
    /** Eraser-only target filters (independent from lasso). */
    private boolean lassoSelectHighlighter = true;
    private boolean lassoSelectText = true;
    private boolean eraseSelectInk = true;
    private boolean eraseSelectImages = true;
    /** Highlighter strokes are a target of their own, apart from other ink. */
    private boolean eraseSelectHighlighter = true;
    /** Text boxes are off by default: a sweep through notes should not take typed text. */
    private boolean eraseSelectText = false;
    /** Eraser circle radius on screen, px (zoom-independent). */
    private float eraseRadiusPx = ERASE_RADIUS_PX;
    private boolean imagePasteArmed = false;

    private final List<float[]> lassoPoints = new ArrayList<>();
    private boolean drawingLasso;
    /** Where the pen is now; the preview runs to it even between stored points. */
    private float lassoTipX = Float.NaN;
    private float lassoTipY = Float.NaN;
    private final RectF lassoRegionBounds = new RectF();
    private boolean hasLassoRegion;

    private boolean drawingTextRect;
    private float textRectStartX, textRectStartY, textRectEndX, textRectEndY;

    private final List<Stroke> selectedStrokes = new ArrayList<>();
    private final List<CanvasImage> selectedImages = new ArrayList<>();
    private final List<CanvasTextField> selectedTextFields = new ArrayList<>();

    private boolean movingSelection;
    private boolean transformingSelection;
    private float selLastScreenX, selLastScreenY;

    private enum SelGesture { NONE, MOVE, ROTATE, SCALE, RESIZE, STRETCH }
    /** {@link SelGesture#STRETCH}: which edge is dragged — 0 top, 1 bottom, 2 left, 3 right. */
    private int stretchEdge = -1;
    private SelGesture selGesture = SelGesture.NONE;
    private int resizeHandle = -1;
    private final RectF resizeStartUnion = new RectF();
    private float resizeAnchorX, resizeAnchorY;
    private float gimbalPivotX, gimbalPivotY;
    private float gimbalPrevAngle;
    private float gimbalPrevDist;
    private final Paint gimbalFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gimbalStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** During move/rotate/scale: selected items drawn in overlay, backdrop omits them. */
    private boolean selOverlayActive;
    /** Oriented selection chrome for strokes/images (box + gimbals rotate with content). */
    private boolean selFrameValid;
    private float selFrameRotDeg;
    private float selFramePivotX, selFramePivotY;
    private final RectF selFrameLocalBounds = new RectF();

    private static final int MAX_UNDO = 60;
    private final ArrayDeque<ContentSnap> undoStack = new ArrayDeque<>();
    private final ArrayDeque<ContentSnap> redoStack = new ArrayDeque<>();
    private ContentSnap gestureStartSnap;
    private ContentSnap drawBaseline;
    private ContentSnap eraseBaseline;
    private boolean eraseDidRemove;
    /** World-space dirty region accumulated during a live erase gesture. */
    private final RectF eraseDirtyWorld = new RectF();
    private boolean eraseDirtyValid;
    private final Rect eraseDirtyScreen = new Rect();
    private final float[] eraseMapPts = new float[8];
    /** When set, drawSceneWorld culls to this world rect instead of the full viewport. */
    private RectF sceneCullOverride;

    /** Screen-space cache of the static scene for low-latency stylus drawing. */
    private Bitmap sceneBackdrop;
    /**
     * Back buffer for full scene rebuilds. Erasing {@link #sceneBackdrop} in place while
     * the GPU is still scanning it out (previous frame) flashes the whole canvas —
     * especially visible on stylus hover/touch edges that force a redraw. Rebuild into
     * this buffer, then swap.
     */
    private Bitmap sceneBackdropBack;
    private boolean sceneBackdropDirty = true;
    private boolean sceneBackdropReady = false;
    private final Paint backdropPaint = new Paint();
    private final Canvas sceneBackdropCanvas = new Canvas();

    /** Screen-space snapshot transformed during pan/zoom instead of redrawing the world.
     * Uses {@link #sceneBackdrop} directly (no second bitmap copy) so pan starts without hitch. */
    private boolean navSnapshotActive;
    private final Matrix navStartViewMatrix = new Matrix();
    private final Matrix navSnapshotMatrix = new Matrix();
    private final Matrix navInverseStart = new Matrix();
    /** No FILTER_BITMAP — bilinear on a large overscan bitmap every pinch frame is costly. */
    private final Paint navSnapshotPaint = new Paint();
    /**
     * No overscan: the scene bitmap matches the viewport. Pan/zoom redraws live
     * (Lineage-style simplicity) instead of sliding a huge cached freeze.
     */
    private static final float OVERSCAN_FRAC = 0.45f;
    /**
     * Vertical margin, which is the one that matters: scrolling is what exposes new
     * ground. 0.45 left ~340px of the bitmap cap unused on this screen, so the freeze
     * ran out and had to be rebuilt sooner than it needed to.
     */
    private static final float OVERSCAN_FRAC_Y = 0.64f;
    private static final int MAX_BACKDROP_DIM = 4096;
    /** Screen-space offset of the overscanned bitmap's origin from the viewport's. */
    private int overscanX;
    private int overscanY;
    private float navStartTransX;
    private float navStartTransY;
    private float navStartScale = 1f;
    /**
     * Share of the overscan margin the view may drift before the freeze is redrawn.
     * At 1.0 the redraw only started once the margin was used up, so every fast
     * scroll showed bare background for the ~60ms the redraw took, and pages, ink
     * and images popped in each time it landed.
     */
    private static final float NAV_SLIDE_FRAC = 0.3f;
    /** How far ahead of the scroll a mid-gesture freeze is drawn, in ms of motion. */
    private static final float NAV_LEAD_MS = 120f;
    /** Lead cap as a share of the margin, so the current screen stays covered. */
    private static final float NAV_LEAD_MAX_FRAC = 0.7f;
    /** Smoothed camera velocity during navigation, screen px per ms. */
    private float navVelX;
    private float navVelY;
    private float navLastTransX;
    private float navLastTransY;
    private long navLastMoveMs;
    /** PDF page landed while ink/erase was active — apply after the tip lifts. */
    private boolean pendingPdfReady;
    private static final long PDF_READY_COALESCE_MS = 200L;
    private final Runnable coalescePdfReadyRunnable = this::flushCoalescedPdfReady;
    private boolean pdfReadyCoalescePosted;
    private final java.util.concurrent.ExecutorService navRebuildExecutor =
            Pools.create("cc-nav-rebuild", 1, Thread.NORM_PRIORITY - 1);
    private volatile boolean navRebuildInFlight;
    /**
     * Set when the frozen scene's content (not just its camera) is out of date, so the
     * next redraw must be a full one rather than a shift plus the newly exposed strip.
     */
    private boolean navFreezeFullDirty = true;
    /**
     * GPU copy of {@link #sceneBackdrop}, made on the rebuild thread, blitted while
     * scrolling. Drawing the 47MB software freeze made the render thread upload it
     * first — a janky frame after every mid-scroll redraw. Valid only while
     * {@link #sceneBackdropHwFor} is the current backdrop. Strokes stamped in place
     * after it was made are drawn live over it ({@link #strokesOverHw}) until a fresh
     * copy is made while the pen rests.
     */
    private Bitmap sceneBackdropHw;
    private Bitmap sceneBackdropHwFor;
    /** Backdrop the rebuild thread is copying from; never recycled out from under it. */
    private volatile Bitmap navRebuildSource;
    private final float[] navSrcVals = new float[9];
    private final float[] navDstVals = new float[9];
    /** True from the moment the rebuild task starts until it actually exits. */
    private volatile boolean navRebuildBusy;
    private boolean navRebuildSkipSelected;
    private int navRebuildGen;
    /** Draw state owned exclusively by the rebuild thread — see {@link SceneKit}. */
    private final SceneKit navKit = new SceneKit();
    /**
     * Scroll redraws split into horizontal bands drawn on this many threads. One
     * thread took 60-170ms on a page of dense handwriting — slower than a fling
     * exposes new ground — while the other cores sat idle.
     */
    private static final int NAV_BANDS = 4;
    private final SceneKit[] navBandKits = {navKit, new SceneKit(), new SceneKit(), new SceneKit()};
    private final Canvas[] navBandCanvases = {new Canvas(), new Canvas(), new Canvas(), new Canvas()};
    private final java.util.concurrent.ExecutorService navBandPool =
            Pools.create("cc-nav-band", NAV_BANDS - 1, Thread.NORM_PRIORITY - 1);
    /** Text fields and images share draw state internally; one draws at a time. */
    private final Object sharedItemDrawLock = new Object();
    private Bitmap navBuildBitmap;
    private final Canvas navBuildCanvas = new Canvas();
    private final Matrix navRebuildMatrix = new Matrix();
    private final Matrix navRebuildInverse = new Matrix();
    private final float[] navRebuildPts = new float[4];
    private final RectF navRebuildCull = new RectF();
    /** True between scale begin/end — pinch path owns focus pan. */
    private boolean pinchScaling;

    /** Frozen screen-space blit of the selection during MOVE/RESIZE (avoids redrawing every frame). */
    private Bitmap selDragBitmap;
    private final Canvas selDragCanvas = new Canvas();
    private final Paint selDragPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final float[] selDragMapPts = new float[8];
    private boolean selDragBitmapReady;
    private float selDragScreenDx;
    private float selDragScreenDy;
    /** True when sceneBackdrop was last built with selected items omitted. */
    private boolean sceneBackdropOmitsSelection;

    /**
     * Everything a scene draw mutates while it runs: paints, the scratch path, the
     * cull rect, and the object lists it walks.
     *
     * <p>The UI thread and the background rebuild draw the same scene at the same
     * time. They used to share the view's {@code strokePaint} / {@code strokeDrawPath}
     * / {@code visibleWorld} fields, so one thread's {@code setColor} landed on the
     * other's {@code drawPath} and ink came out in other strokes' colours until the
     * next clean repaint. Each thread now draws through its own kit.
     */
    private static final class SceneKit {
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint paper = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint image = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Path path = new Path();
        final RectF cull = new RectF();
        final RectF itemBounds = new RectF();
        /** Snapshots taken on the UI thread, so the walk cannot trip over an edit. */
        List<Stroke> strokes = new ArrayList<>();
        List<CanvasTextField> texts = new ArrayList<>();
        List<CanvasImage> imgs = new ArrayList<>();
        final Set<Stroke> skipStrokes = new HashSet<>();
        final Set<CanvasTextField> skipTexts = new HashSet<>();
        final Set<CanvasImage> skipImages = new HashSet<>();
        CanvasTextField skipEditing;
        /** Leave out the document's pages (paper + PDF): the export's annotation layer. */
        boolean skipDocument;
        /**
         * Output px per world unit of a render that is not the view (thumbnail, slide,
         * screenshot), or 0: its pages are drawn without touching the view's PDF caches.
         */
        float offscreenPx;
        /** {@link #currentLodFp()} when the snapshot was taken; null = no page images. */
        long[] lodFp;
    }

    /**
     * A finished stroke as a handful of reusable paths, one per run of segments whose
     * widths agree within {@link #GEOM_WIDTH_TOLERANCE}.
     *
     * <p>Drawing segment by segment — reset a scratch path, one drawPath per sample —
     * meant thousands of draw calls for a page of handwriting, none of which the GPU
     * could cache across frames. Every scroll-time redraw paid that in full, which
     * made scrolling handwritten documents sluggish. Built once, read-only after, so
     * the UI and rebuild threads can both draw it.
     */
    private static final class StrokeGeom {
        final Path[] paths;
        final float[] widths;
        /** {@link #strokeGeomVersion} it was built under — smoothing changes the curve. */
        final int version;
        /** Effect brushes: a filled shape (calligraphy ribbon, sparkle stars). */
        Path fill;
        /** Effect brushes: point batches, one per size, drawn with drawPoints. */
        float[][] dots;
        float[] dotSizes;
        int[] dotAlphas;
        /** Rainbow: line segments x0,y0,x1,y1… and a colour per segment. */
        float[] segs;
        int[] segColors;

        /** Thinned geometry ({@link #thinnedGeom}): the full geometry it was made from, and its zoom bucket. */
        StrokeGeom thinBase;
        int thinBucket;

        StrokeGeom(Path[] paths, float[] widths, int version) {
            this.paths = paths;
            this.widths = widths;
            this.version = version;
        }
    }

    /**
     * Zoomed out, a stroke's samples lie far closer together on screen than a pixel: a line
     * of handwriting at 0.15 has 20-30 samples per screen pixel of travel, each a quad and
     * a stroke join the rasteriser works through. Below this zoom the stroke is drawn from
     * a copy with samples closer than {@link #THIN_TOLERANCE_PX} screen pixels dropped.
     */
    private static final float THIN_BELOW_SCALE = 2f;
    private static final float THIN_TOLERANCE_PX = 0.6f;
    /** Widths may differ this much within one path of a thinned stroke (too thin to see). */
    private static final float THIN_WIDTH_TOLERANCE = 0.15f;

    /** Half-octave zoom bucket: the thinned copy is reused across nearby zooms. */
    private static int thinBucket(float scale) {
        return (int) Math.floor(-2.0 * Math.log(Math.max(1e-4f, scale)) / Math.log(2.0));
    }

    /**
     * The thinned geometry of {@code s} for {@code scale}, or null to draw the full one.
     * Built once per zoom bucket and dropped with the full geometry (any edit nulls it).
     */
    private StrokeGeom thinnedGeom(Stroke s, StrokeGeom full, float scale) {
        if (scale >= THIN_BELOW_SCALE || full == null || s.samples.size() < 6) return null;
        int bucket = thinBucket(scale);
        StrokeGeom t = s.thinGeom;
        if (t != null && t.thinBase == full && t.thinBucket == bucket) return t;
        // The largest zoom in the bucket, so the tolerance never exceeds THIN_TOLERANCE_PX.
        float bucketScale = (float) Math.pow(2.0, -bucket / 2.0);
        float tol = THIN_TOLERANCE_PX / bucketScale;
        List<Sample> src = s.samples;
        int n = src.size();
        ArrayList<Sample> kept = new ArrayList<>(Math.min(n, 32));
        Sample last = src.get(0);
        kept.add(last);
        float tol2 = tol * tol;
        for (int i = 1; i < n - 1; i++) {
            Sample p = src.get(i);
            float dx = p.x - last.x, dy = p.y - last.y;
            boolean widthJump = Math.abs(p.width - last.width) > last.width * 0.3f;
            if (dx * dx + dy * dy >= tol2 || widthJump) {
                kept.add(p);
                last = p;
            }
        }
        kept.add(src.get(n - 1));
        StrokeGeom built = null;
        if (kept.size() * 4 <= n * 3 && kept.size() >= 3) {
            built = buildStrokeGeom(kept, full.version, THIN_WIDTH_TOLERANCE);
        }
        // Nothing worth dropping: remember that (thinGeom == full) so it is not tried again.
        StrokeGeom result = built != null ? built : full;
        if (result != full) {
            result.thinBase = full;
            result.thinBucket = bucket;
            s.thinGeom = result;
            return result;
        }
        StrokeGeom marker = new StrokeGeom(full.paths, full.widths, full.version);
        marker.thinBase = full;
        marker.thinBucket = bucket;
        s.thinGeom = marker;
        return marker;
    }

    private static final float GEOM_WIDTH_TOLERANCE = 0.04f;
    /** Bumped when stroke curve settings change so cached geometry is rebuilt. */
    private volatile int strokeGeomVersion;

    private static final class Sample {
        float x, y, width;

        Sample(float x, float y, float width) {
            this.x = x;
            this.y = y;
            this.width = width;
        }
    }

    private static final class Stroke {
        final List<Sample> samples = new ArrayList<>();
        /** Changeable afterwards (recolouring a selection); undo snapshots keep it. */
        int color;
        String colorName;
        final RectF bounds = new RectF();
        /**
         * Serialised form, built once and dropped on any geometry change. Rebuilding
         * every stroke's JSON on the UI thread each autosave (400ms after each stroke)
         * grew with the page and stalled the next stroke. Never mutated once built,
         * so the background writer can serialise it safely.
         */
        org.json.JSONObject json;
        /** Cached draw geometry; see {@link StrokeGeom}. Dropped on any geometry change. */
        volatile StrokeGeom geom;
        /** Zoomed-out copy of {@link #geom}; valid only while its thinBase is the current geom. */
        volatile StrokeGeom thinGeom;
        /**
         * Samples as undo snapshots hold them, shared by every snapshot taken while the
         * stroke is unchanged. Each pen-up snapshots the whole document; copying every
         * stroke's samples each time cost time growing with the page and kept up to
         * {@link #MAX_UNDO} copies of all the ink alive — enough to fill the heap.
         * Never written once built; dropped on any geometry change.
         */
        float[] snapXs, snapYs, snapWs;
        /** Brush it was drawn with: {@link #BRUSH_INK} or one of the effect brushes. */
        int brush = BRUSH_INK;
        /** Left out of the presentation slide; still shown on the tablet. */
        boolean presentHidden;
        /** {@link #BRUSH_SHAPE}: which {@link ShapeLibrary} shape, and its fill (0 = none). */
        int shape;
        int fill;
        /** {@link #BRUSH_TAPE}: lifted, so what lies under it shows. */
        boolean revealed;
        /** Line style ({@link #LINE_SOLID} …): pen strokes and shape borders. */
        int dash;
        /** Samples already thinned ({@link InkThinning}); saved, so a load does not redo it. */
        boolean thinned;
        /**
         * Who drew it when it was not the user: "professor" for Professor mode's pen, else null.
         * Saved, so the professor can take its own ink away later (another session, after a
         * restart) and never the user's. A copy the user makes of it is theirs.
         */
        String guest;

        /** Drops the samples a finished pen stroke does not need. Once per stroke. */
        void thin() {
            if (thinned) return;
            thinned = true;
            // Pen and glow strokes are drawn as a smoothed line through the samples.
            if (brush != BRUSH_INK && brush != BRUSH_GLOW) return;
            int n = samples.size();
            if (n <= 2) return;
            float[] xs = new float[n], ys = new float[n], ws = new float[n];
            for (int i = 0; i < n; i++) {
                Sample p = samples.get(i);
                xs[i] = p.x;
                ys[i] = p.y;
                ws[i] = p.width;
            }
            boolean[] keep = InkThinning.keep(xs, ys, ws, n);
            List<Sample> kept = new ArrayList<>(n);
            for (int i = 0; i < n; i++) if (keep[i]) kept.add(samples.get(i));
            if (kept.size() == n) return;
            samples.clear();
            samples.addAll(kept);
            recomputeBounds();
        }

        Stroke(int color, String colorName) {
            this.color = color;
            this.colorName = colorName;
        }

        boolean hit(float x, float y, float radius) {
            if (!bounds.isEmpty()) {
                float pad = radius + 8f;
                if (x < bounds.left - pad || x > bounds.right + pad
                        || y < bounds.top - pad || y > bounds.bottom + pad) {
                    return false;
                }
            }
            if (brush == BRUSH_TAPE) return tapeContains(this, x, y, radius);
            if (brush == BRUSH_SHAPE) return shapeFrameContains(this, x, y, radius);
            for (Sample p : samples) {
                float dx = p.x - x;
                float dy = p.y - y;
                float hitR = radius + p.width * 0.5f;
                if (dx * dx + dy * dy <= hitR * hitR) return true;
            }
            return false;
        }

        void recomputeBounds() {
            json = null;
            geom = null;
            snapXs = snapYs = snapWs = null;
            if (samples.isEmpty()) {
                bounds.setEmpty();
                return;
            }
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            float half = 0.5f;
            for (Sample p : samples) {
                minX = Math.min(minX, p.x);
                minY = Math.min(minY, p.y);
                maxX = Math.max(maxX, p.x);
                maxY = Math.max(maxY, p.y);
                half = Math.max(half, p.width * 0.5f);
            }
            // A shape's frame is three corners; the fourth closes the parallelogram.
            if (brush == BRUSH_SHAPE && samples.size() >= 3) {
                Sample a = samples.get(0), b = samples.get(1), c = samples.get(2);
                float dx = b.x + c.x - a.x, dy = b.y + c.y - a.y;
                minX = Math.min(minX, dx);
                minY = Math.min(minY, dy);
                maxX = Math.max(maxX, dx);
                maxY = Math.max(maxY, dy);
            }
            // A glow reaches well past the line itself.
            half *= brushReach(brush);
            // Include the brush so the box always has area. Sample-only bounds are
            // zero-area for a dot (and zero-height for a perfectly straight line),
            // which reads as isEmpty() everywhere else: such a stroke was never
            // culled, never shifted by a page insert, and contributed nothing to a
            // selection box or to the erase dirty region.
            bounds.set(minX - half, minY - half, maxX + half, maxY + half);
        }

        void translate(float dx, float dy) {
            json = null;
            geom = null;
            snapXs = snapYs = snapWs = null;
            for (Sample p : samples) {
                p.x += dx;
                p.y += dy;
            }
            if (!bounds.isEmpty()) bounds.offset(dx, dy);
        }

        Stroke duplicate() {
            Stroke n = new Stroke(color, colorName);
            n.brush = brush;
            n.presentHidden = presentHidden;
            n.shape = shape;
            n.fill = fill;
            n.revealed = revealed;
            n.dash = dash;
            n.thinned = thinned;
            for (Sample p : samples) {
                n.samples.add(new Sample(p.x, p.y, p.width));
            }
            n.recomputeBounds();
            return n;
        }

        void rotateScaleAround(float pivotX, float pivotY, float cos, float sin, float scale) {
            for (Sample p : samples) {
                float dx = (p.x - pivotX) * scale;
                float dy = (p.y - pivotY) * scale;
                p.x = pivotX + cos * dx - sin * dy;
                p.y = pivotY + sin * dx + cos * dy;
                p.width *= scale;
            }
            recomputeBounds();
        }
    }

    public CodeCanvasView(Context context) {
        this(context, null);
    }

    public CodeCanvasView(Context context, AttributeSet attrs) {
        super(context, attrs);
        favoritesRadial = new RadialFavoritesPainter(context);
        favoritesRadial.setDensity(getResources().getDisplayMetrics().density);
        favoritesRadial.setRedraw(this::invalidate);
        favoritesRadial.setBrushDrawer((c, b, color, cx, cy, size) -> {
            c.save();
            c.translate(cx - size / 2f, cy - size / 2f);
            drawBrushPreview(c, b, color, size * 0.07f, size, size);
            c.restore();
        });
        radialTipLongPress = this::onRadialTipLongPress;
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        // No default focus ring / theme foreground — hover and tip-down flip those
        // states and were flashing a full-canvas highlight on stylus proximity.
        setBackground(null);
        if (Build.VERSION.SDK_INT >= 23) setForeground(null);
        if (Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false);

        gutterPaint.setColor(0xFF6B7385);
        gutterPaint.setTextSize(22f);
        gutterPaint.setTypeface(Typeface.MONOSPACE);
        gutterPaint.setTextAlign(Paint.Align.RIGHT);

        titlePaint.setColor(0xFF9AA3B5);
        titlePaint.setTextSize(22f);

        paperPaint.setColor(0xFF0E1016);
        paperPaint.setStyle(Paint.Style.FILL);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);

        webSlotPaint.setStyle(Paint.Style.FILL);
        webSlotPaint.setColor(0x14FFFFFF);
        gridPaint.setColor(0x14FFFFFF);
        gridPaint.setStrokeWidth(1f);

        erasePreviewPaint.setStyle(Paint.Style.STROKE);
        eraseHaloPaint.setStyle(Paint.Style.STROKE);

        float dp = getResources().getDisplayMetrics().density;
        lassoPaint.setStyle(Paint.Style.STROKE);
        lassoPaint.setStrokeWidth(1.75f * dp);
        lassoPaint.setStrokeCap(Paint.Cap.ROUND);
        lassoPaint.setStrokeJoin(Paint.Join.ROUND);
        lassoPaint.setPathEffect(new DashPathEffect(new float[]{7f * dp, 5f * dp}, 0f));
        lassoHaloPaint.setStyle(Paint.Style.STROKE);
        lassoHaloPaint.setStrokeWidth(4.5f * dp);
        lassoHaloPaint.setStrokeCap(Paint.Cap.ROUND);
        lassoHaloPaint.setStrokeJoin(Paint.Join.ROUND);
        lassoHaloPaint.setColor(0xCCFFFFFF);
        lassoFillPaint.setStyle(Paint.Style.FILL);
        lassoClosePaint.setStyle(Paint.Style.STROKE);
        lassoClosePaint.setStrokeWidth(1.25f * dp);
        lassoClosePaint.setStrokeCap(Paint.Cap.ROUND);
        lassoClosePaint.setPathEffect(new DashPathEffect(new float[]{3f * dp, 4f * dp}, 0f));

        selectionPaint.setStyle(Paint.Style.STROKE);
        selectionPaint.setStrokeWidth(2f);
        selectionPaint.setPathEffect(new DashPathEffect(new float[]{16f, 12f}, 0f));

        selectionFillPaint.setStyle(Paint.Style.STROKE);
        selectionFillPaint.setStrokeWidth(6f);

        gimbalFillPaint.setStyle(Paint.Style.FILL);
        gimbalStrokePaint.setStyle(Paint.Style.STROKE);
        gimbalStrokePaint.setStrokeWidth(2f);

        applyCodeStyle(ThemeConfig.current().code);
        applyAppTheme(ThemeConfig.current());

        document.setPageReadyListener(() -> post(this::onDocumentPageReady));

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (transformingSelection || movingSelection) return false;
                // Cancel any page-add charge — zoom must not create pages.
                if (overscrollSnapAnimator != null) {
                    overscrollSnapAnimator.cancel();
                    overscrollSnapAnimator = null;
                }
                overscrollSnapping = false;
                overscrollCharge = 0f;
                appendPageRequested = false;
                prependPageRequested = false;
                stopPanFling();
                pinchScaling = true;
                pinchStartScale = camScale;
                beginNavigation();
                lastFocusX = detector.getFocusX();
                lastFocusY = detector.getFocusY();
                if (listener != null) listener.onNavigationChanged(true);
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                if (transformingSelection || movingSelection) return false;
                float factor = detector.getScaleFactor();
                if (factor < 0.7f || factor > 1.45f) return false;
                float fx = detector.getFocusX();
                float fy = detector.getFocusY();
                float scaleFx = documentFitsHorizontally() ? getWidth() * 0.5f : fx;
                // Pan with focus, then zoom about focus (ScrollView-style camera).
                panCameraBy(scaleFx - lastFocusX, fy - lastFocusY);
                float worldX = (scaleFx + camScrollX) / camScale;
                float worldY = (fy + camScrollY) / camScale;
                // Deeper than the old 8x: the page cache now renders past that, so
                // the extra zoom shows more detail rather than more blur.
                camScale = Math.max(0.15f, Math.min(14f, camScale * factor));
                if (pinchStartScale > 0.01f
                        && Math.abs(camScale / pinchStartScale - 1f) > 0.02f) {
                    pinchChangedScale = true;
                }
                camScrollX = worldX * camScale - scaleFx;
                camScrollY = worldY * camScale - fy;
                applyCamera();
                clampDocumentCamera();
                lastFocusX = documentFitsHorizontally() ? getWidth() * 0.5f : fx;
                lastFocusY = fy;
                invalidate();
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                pinchScaling = false;
                if (!navigating && listener != null) listener.onNavigationChanged(false);
                if (!navigating) {
                    removeCallbacks(freezeNavigationRunnable);
                    endNavigation();
                }
            }
        });
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        fingerSwipes = new FingerSwipes(touchSlop, getResources().getDisplayMetrics().density, fingerSwipesHost());
        ViewConfiguration vc = ViewConfiguration.get(context);
        minFlingVelocity = vc.getScaledMinimumFlingVelocity();
        maxFlingVelocity = vc.getScaledMaximumFlingVelocity();
        panScroller = new OverScroller(context);
        panScroller.setFriction(ViewConfiguration.getScrollFriction() * PAN_FLING_FRICTION);
        palmFilter = new PalmFilter(mmToPx(1f), new PalmFilter.Sink() {
            @Override
            public boolean deliver(MotionEvent e) {
                return deliverFilteredTouch(e);
            }

            @Override
            public void handWithdrawn(int pointerId) {
                undoHandContact(pointerId);
            }

            @Override
            public void schedule(long delayMs) {
                removeCallbacks(palmTimer);
                postDelayed(palmTimer, delayMs);
            }
        });
        // What fingertips are like on this screen, and which hand holds the pen, carry over.
        palmPrefs = context.getSharedPreferences("palm", Context.MODE_PRIVATE);
        palmFilter.rejector().restoreLearned(palmPrefs.getString("learned", null));
        palmFilter.rejector().setListener(new PalmRejector.Listener() {
            @Override
            public void contactEnded(String summary) {
                android.util.Log.d("InksidePalm", summary);
            }

            @Override
            public void learnedChanged() {
                removeCallbacks(savePalmLearned);
                postDelayed(savePalmLearned, 3000L);
            }
        });
        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public void onLongPress(MotionEvent e) {
                // Long-press is handled via fingerLongPressRunnable so movement can cancel it.
            }

            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (!document.isOpen()) {
                    if (emptyButtonHit(e.getX(), e.getY()) && listener != null) listener.onEmptyCreateRequested();
                    return true;
                }
                float[] w = screenToWorld(e.getX(), e.getY());
                float wx = w[0], wy = w[1];
                // Content blocks are chat-like rendered cards — tap selects/moves, no EditText.
                CanvasTextField sole = getSoleSelectedTextField();
                if (sole != null && sole.contains(wx, wy)) {
                    if (!sole.contentBlock && listener != null) {
                        listener.onTextFieldEditRequested(sole.id);
                    }
                    return true;
                }
                // Tapping a tape lifts it (or lays it back), whatever tool is in hand.
                if (toggleTapeAt(wx, wy)) return true;
                if (followLinkAt(wx, wy)) return true;
                if (tapSelectAt(wx, wy)) return true;
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                float[] w = screenToWorld(e.getX(), e.getY());
                // Double-tap a text field to edit without selecting first (not content blocks).
                for (int i = textFields.size() - 1; i >= 0; i--) {
                    CanvasTextField tf = textFields.get(i);
                    if (tf.contains(w[0], w[1])) {
                        selectOnlyTextField(tf);
                        if (!tf.contentBlock && listener != null) {
                            listener.onTextFieldEditRequested(tf.id);
                        }
                        return true;
                    }
                }
                return false;
            }
        });
        gestureDetector.setIsLongpressEnabled(false);
        // Double-tap-drag "quick scale" feels like accidental zoom while paging.
        scaleDetector.setQuickScaleEnabled(false);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setTool(Tool tool) {
        if (tool == null) tool = Tool.PENCIL;
        currentTool = tool;
        eraseMode = (tool == Tool.ERASER);
        activeStroke = null;
        eraseX = eraseY = Float.NaN;
        drawingLasso = false;
        drawingTextRect = false;
        lassoPoints.clear();
        if (tool != Tool.LASSO) {
            // keep selection until explicitly cleared / new lasso
        }
        invalidate();
    }

    public Tool getTool() {
        return currentTool;
    }

    public void setSelectInk(boolean v) {
        if (currentTool == Tool.ERASER) eraseSelectInk = v;
        else lassoSelectInk = v;
        selectInk = v;
    }

    public void setSelectImages(boolean v) {
        if (currentTool == Tool.ERASER) eraseSelectImages = v;
        else lassoSelectImages = v;
        selectImages = v;
    }

    /** What the lasso picks up: pen strokes, highlighter strokes, text boxes, images. */
    public boolean isLassoInk() {
        return lassoSelectInk;
    }

    public void setLassoInk(boolean v) {
        lassoSelectInk = v;
    }

    public boolean isLassoHighlighter() {
        return lassoSelectHighlighter;
    }

    public void setLassoHighlighter(boolean v) {
        lassoSelectHighlighter = v;
    }

    public boolean isLassoText() {
        return lassoSelectText;
    }

    public void setLassoText(boolean v) {
        lassoSelectText = v;
    }

    public boolean isLassoImages() {
        return lassoSelectImages;
    }

    public void setLassoImages(boolean v) {
        lassoSelectImages = v;
    }

    /** What the eraser takes: pen strokes, highlighter strokes, text boxes, images. */
    public boolean isEraseInk() {
        return eraseSelectInk;
    }

    public void setEraseInk(boolean v) {
        eraseSelectInk = v;
    }

    public boolean isEraseHighlighter() {
        return eraseSelectHighlighter;
    }

    public void setEraseHighlighter(boolean v) {
        eraseSelectHighlighter = v;
    }

    public boolean isEraseText() {
        return eraseSelectText;
    }

    public void setEraseText(boolean v) {
        eraseSelectText = v;
    }

    public boolean isEraseImages() {
        return eraseSelectImages;
    }

    public void setEraseImages(boolean v) {
        eraseSelectImages = v;
    }

    public float getEraseRadiusPx() {
        return eraseRadiusPx;
    }

    public void setEraseRadiusPx(float px) {
        eraseRadiusPx = Math.max(4f, Math.min(160f, px));
    }

    public boolean isSelectInk() {
        return currentTool == Tool.ERASER ? eraseSelectInk : lassoSelectInk;
    }

    public boolean isSelectImages() {
        return currentTool == Tool.ERASER ? eraseSelectImages : lassoSelectImages;
    }

    public void requestImagePasteArm() {
        imagePasteArmed = true;
    }

    public boolean isImagePasteArmed() {
        return imagePasteArmed;
    }

    public void clearImagePasteArm() {
        imagePasteArmed = false;
    }

    /**
     * Items the backdrop does not show yet, drawn live on top until a redraw that
     * includes them lands: ones just deselected while the backdrop still leaves them
     * out (it omits the selection, which is drawn live), and strokes finished while
     * the backdrop was waiting for a redraw. They are drawn live on top until a redraw that
     * includes them lands, so ending a selection needs no blocking redraw — and the
     * pen can start a stroke at once without the items vanishing under it.
     */
    private final List<Stroke> deselectedStrokes = new ArrayList<>();
    private final List<CanvasImage> deselectedImages = new ArrayList<>();
    private final List<CanvasTextField> deselectedTextFields = new ArrayList<>();
    /** Strokes finished after the background redraw in flight took its snapshot. */
    private final List<Stroke> strokesAfterRebuild = new ArrayList<>();

    private boolean hasDeselectedPending() {
        return !deselectedStrokes.isEmpty() || !deselectedImages.isEmpty()
                || !deselectedTextFields.isEmpty();
    }

    private void clearDeselectedPending() {
        deselectedStrokes.clear();
        deselectedImages.clear();
        deselectedTextFields.clear();
    }

    /** Draws {@link #deselectedStrokes} &c. in screen space over the blitted backdrop. */
    private void drawDeselectedPending(Canvas canvas) {
        boolean overHw = !strokesOverHw.isEmpty() && sceneBackdropHw != null
                && displayBackdrop() == sceneBackdropHw;
        if (!hasDeselectedPending() && !overHw) return;
        canvas.save();
        canvas.concat(viewMatrix);
        if (overHw) {
            for (Stroke st : strokesOverHw) drawStroke(canvas, st);
        }
        // Undo or the eraser may have removed one since; only draw what still exists.
        for (CanvasTextField tf : deselectedTextFields) {
            if (textFields.contains(tf)) tf.draw(canvas, false);
        }
        for (Stroke st : deselectedStrokes) {
            if (inkStrokes.contains(st)) drawStroke(canvas, st);
        }
        for (CanvasImage img : deselectedImages) {
            if (!img.isLive() && images.contains(img)) img.draw(canvas, imagePaint);
        }
        canvas.restore();
    }

    public void clearSelection() {
        boolean hadOverlay = selOverlayActive || hasSelection();
        if (sceneBackdropReady && sceneBackdropOmitsSelection && hasSelection()) {
            deselectedStrokes.addAll(selectedStrokes);
            deselectedImages.addAll(selectedImages);
            deselectedTextFields.addAll(selectedTextFields);
        }
        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        clearLassoRegion();
        movingSelection = false;
        transformingSelection = false;
        selGesture = SelGesture.NONE;
        selOverlayActive = false;
        selFrameValid = false;
        releaseSelDragBitmap();
        if (hadOverlay) markSceneDirty();
        invalidate();
        notifySelectionChanged();
    }

    public void clearLassoRegion() {
        hasLassoRegion = false;
        lassoRegionBounds.setEmpty();
        if (listener != null) listener.onLassoRegionChanged(false);
    }

    public boolean hasLassoRegion() {
        return hasLassoRegion && !lassoRegionBounds.isEmpty();
    }

    /** Bounds for screenshot: selection union, else lasso region. */
    public RectF getCaptureBoundsWorld() {
        RectF r = selectionBoundsWorld();
        if (r != null) return r;
        if (hasLassoRegion()) return new RectF(lassoRegionBounds);
        return null;
    }

    /** Render current view crop of world bounds to PNG bytes. */
    public byte[] captureRegionPng(RectF worldBounds, int maxPx) {
        if (worldBounds == null || worldBounds.isEmpty()) return null;
        ensureInverse();
        float[] tl = {worldBounds.left, worldBounds.top};
        float[] br = {worldBounds.right, worldBounds.bottom};
        viewMatrix.mapPoints(tl);
        viewMatrix.mapPoints(br);
        int x = Math.round(Math.min(tl[0], br[0]));
        int y = Math.round(Math.min(tl[1], br[1]));
        int w = Math.round(Math.abs(br[0] - tl[0]));
        int h = Math.round(Math.abs(br[1] - tl[1]));
        if (w < 2 || h < 2) return null;
        float scale = 1f;
        if (Math.max(w, h) > maxPx) scale = maxPx / (float) Math.max(w, h);
        int bw = Math.max(2, Math.round(w * scale));
        int bh = Math.max(2, Math.round(h * scale));
        Bitmap bmp = null;
        // A bitmap canvas is drawn in software, which cannot draw the GPU-only copies the
        // screen uses (the backdrop's, the scroll bands'): drawing them threw and closed
        // the app on "Add selection to chat". Use the plain pixels for this draw.
        softwareDraw = true;
        try {
            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.scale(scale, scale);
            c.translate(-x, -y);
            draw(c);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 92, bos);
            return bos.toByteArray();
        } catch (RuntimeException | OutOfMemoryError e) {
            android.util.Log.w("CodeCanvasView", "capture failed", e);
            return null;
        } finally {
            softwareDraw = false;
            if (bmp != null) bmp.recycle();
        }
    }

    /** True while drawing into a bitmap (software): GPU-only bitmaps must not be drawn. */
    private boolean softwareDraw;

    public boolean hasDocument() {
        return document.isOpen();
    }

    private long documentBytesHash;

    /** CRC of the PDF bytes currently open — lets callers skip no-op reloads. */
    public long getDocumentBytesHash() {
        return document.isOpen() ? documentBytesHash : 0L;
    }

    static long hashBytes(byte[] bytes) {
        if (bytes == null) return 0L;
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(bytes);
        return (crc.getValue() << 20) ^ bytes.length;
    }

    /** A stroke or erase is under the pen right now. */
    public boolean isInkInProgress() {
        return activeStroke != null || !Float.isNaN(eraseX);
    }

    public String getDocumentPath() {
        return document.path;
    }

    public int getDocumentPageCount() {
        return document.pageCount;
    }

    public boolean isBlankOwnedDocument() {
        return document.blankOwned;
    }

    /**
     * Bind a PDF substrate. Clears prior document renderer; annotation lists are
     * left to the caller (import or clear).
     */
    public void openDocument(android.content.Context ctx, String path, byte[] pdfBytes,
                             int annotationPageCount, boolean blankOwned) throws Exception {
        openDocument(ctx, path, pdfBytes, annotationPageCount, blankOwned, 0);
    }

    public void openDocument(android.content.Context ctx, String path, byte[] pdfBytes,
                             int annotationPageCount, boolean blankOwned, int blankPrefix)
            throws Exception {
        // Keep the camera when this is the document we just restored a camera for, not
        // only when it is already open. Switching documents (and every app start) used
        // to land here with the old path still in `document`, so the matrix restored a
        // moment earlier by importCanvasState was thrown away by fitDocumentInView.
        boolean keepView = path != null
                && (document.isOpen() && path.equals(document.path) || path.equals(restoredViewPath));
        restoredViewPath = "";
        float[] matrixBackup = null;
        if (keepView) {
            matrixBackup = new float[9];
            viewMatrix.getValues(matrixBackup);
        }
        clearLodCache();
        document.open(ctx, path, pdfBytes, annotationPageCount, blankOwned, blankPrefix);
        documentBytesHash = document.contentKey;
        searchHits.clear();
        document.applyTheme(chromeLight);
        appendPageRequested = false;
        prependPageRequested = false;
        overscrollCharge = 0f;
        // Force ARGB_8888 backdrop for PDF text (may still be RGB_565 from empty canvas).
        if (sceneBackdrop != null && !sceneBackdrop.isRecycled()
                && sceneBackdrop.getConfig() != Bitmap.Config.ARGB_8888) {
            recycleBackdropBitmap(sceneBackdrop);
            sceneBackdrop = null;
            releaseBackdropHw();
            sceneBackdropReady = false;
            releaseSceneBackdropBack();
        }
        if (keepView && matrixBackup != null) {
            viewMatrix.setValues(matrixBackup);
            syncCameraFromMatrix();
            // The saved view may come from another canvas width (a side panel open then,
            // the other device): a page that fits is centred in this one.
            settleCameraX();
            markMatrixDirty();
        } else {
            fitDocumentInView();
        }
        primeDocumentView();
        markSceneDirty();
        invalidate();
    }

    /** Low-res pages for whatever the camera shows now, so a just-opened document is not blank. */
    private void primeDocumentView() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            document.primeView(0, 0);
            return;
        }
        Matrix inv = new Matrix();
        if (!viewMatrix.invert(inv)) {
            document.primeView(0, 0);
            return;
        }
        RectF r = new RectF(0, 0, w, h);
        inv.mapRect(r);
        document.primeView(document.pageIndexAt(r.top), document.pageIndexAt(r.bottom));
    }

    /** The PDF's own page behind document page {@code index}, or −1 for an app-only page. */
    public int documentFilePageFor(int index) {
        return document.filePageFor(index);
    }

    /** Page size in PDF points, as the pages are shown: {width, height}. */
    public float[] documentPageSize() {
        return new float[] {document.pageWidth, document.pageHeight};
    }

    /** Brings document page {@code index} to the top of the view. */
    public void revealDocumentPage(int index) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) return;
        RectF page = document.pageBounds(index);
        stopPanFling();
        camScrollY = page.top * camScale - documentRestPadPx();
        applyCamera();
        clampDocumentCamera();
        markMatrixDirty();
        markSceneDirty();
        invalidate();
    }

    /**
     * Centres page {@code index} vertically, so the "current page" (the page under the
     * middle of the view, which the presentation shows) is exactly that page.
     */
    public void centerDocumentPage(int index) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) return;
        RectF page = document.pageBounds(index);
        stopPanFling();
        camScrollY = page.centerY() * camScale - getHeight() / 2f;
        applyCamera();
        clampDocumentCamera();
        markMatrixDirty();
        markSceneDirty();
        invalidate();
    }

    public int getDocumentBlankPrefix() {
        return document.blankPrefix;
    }

    /**
     * Releases rebuildable caches: page bitmaps ({@link DocumentPages#trimMemory}) and
     * the spare scene buffers — the scroll build buffer, the rebuild back buffer and
     * the GPU copy, one overscanned 4096px bitmap (~67MB) each, which otherwise stay
     * allocated for good. {@code dropBackdrop} lets the backdrop itself go too; the
     * next frame redraws it.
     */
    /**
     * A few seconds after the view came to rest, let go of what only scrolling uses: the
     * second scene buffer the background redraw swaps with, the back buffer, and the scroll
     * bands. On the pad that is 4096x4096 (67 MB) each for the buffers plus up to ~100 MB of
     * bands, held for as long as the document stayed open. The next scroll makes them again
     * off the UI thread; the backdrop on screen and its GPU copy stay.
     */
    private static final long IDLE_RELEASE_MS = 4000L;
    private final Runnable idleReleaseRunnable = this::releaseIdleBuffers;

    private void scheduleIdleRelease() {
        removeCallbacks(idleReleaseRunnable);
        postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS);
    }

    private void releaseIdleBuffers() {
        if (isNavigating() || navSnapshotActive || navRebuildBusy || navRebuildInFlight
                || pinchScaling || overscrollSnapping) {
            scheduleIdleRelease();
            return;
        }
        if (navBuildBitmap != null && !navBuildBitmap.isRecycled()) navBuildBitmap.recycle();
        navBuildBitmap = null;
        releaseSceneBackdropBack();
        resetBands();
        synchronized (bandScratch) {
            for (Bitmap b : bandScratch) b.recycle();
            bandScratch.clear();
        }
        document.trimIdle();
        prebuildLodPages();
    }

    public void trimMemory(boolean dropBackdrop) {
        document.trimMemory();
        clearLodCache();
        if (dropBackdrop) dropParked();
        removeCallbacks(hwRefreshRunnable);
        if (!isNavigating() && !navSnapshotActive) {
            resetBands();
            synchronized (bandScratch) {
                for (Bitmap b : bandScratch) b.recycle();
                bandScratch.clear();
            }
        }
        // The rebuild thread draws into these and copies from the backdrop.
        if (navRebuildBusy || navRebuildInFlight) return;
        if (navBuildBitmap != null && !navBuildBitmap.isRecycled()) navBuildBitmap.recycle();
        navBuildBitmap = null;
        releaseSceneBackdropBack();
        releaseBackdropHw();
        if (!dropBackdrop || navSnapshotActive) return;
        recycleBackdropBitmap(sceneBackdrop);
        sceneBackdrop = null;
        sceneBackdropCanvas.setBitmap(null);
        sceneBackdropReady = false;
        sceneBackdropDirty = true;
    }

    public void closeDocument() {
        clearLodCache();
        searchHits.clear();
        clearSyncConflicts();
        document.close();
        document.resetLooks();
        appendPageRequested = false;
        prependPageRequested = false;
        overscrollCharge = 0f;
        inkStrokes.clear();
        images.clear();
        textFields.clear();
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        clearSelection();
        activeStroke = null;
        viewMatrix.reset();
        markMatrixDirty();
        markSceneDirty();
        invalidate();
    }

    /** True when pages can be added and removed in place, the PDF following in the background. */
    public boolean isPaperOnlyDocument() {
        return document.isPaperOnly();
    }

    /**
     * The open paper-only document's PDF was written again with {@code pages} empty pages.
     * Nothing on screen changes. Ignored when the page count moved on meanwhile: the write
     * for that count follows.
     */
    public void blankFileWritten(String path, int pages, long bytesHash) {
        if (!document.isPaperOnly() || !document.path.equals(path) || document.pageCount != pages) return;
        document.blankFileWritten(bytesHash);
        documentBytesHash = bytesHash;
    }

    /** Grow page stack by one (after host rewrote blank PDF or for virtual pages). */
    public void appendDocumentPage() {
        if (!document.isOpen()) return;
        document.appendVirtualPage();
        appendPageRequested = false;
        overscrollCharge = 0f;
        markSceneDirty();
        invalidate();
        notifyContentChanged();
    }

    /**
     * Insert a blank page above the first. Shifts annotations and the camera so
     * existing content stays visually fixed.
     */
    public void prependDocumentPage() {
        if (!document.isOpen() || hasSyncConflicts()) return;
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        shiftDocumentContent(0f, stride);
        // Keep the viewport visually fixed: content moved down by stride.
        camScrollY += stride * camScale;
        applyCamera();
        document.prependVirtualPage();
        prependPageRequested = false;
        overscrollCharge = 0f;
        markSceneDirty();
        invalidate();
        notifyContentChanged();
    }

    /** Page index under a world Y (clamped). */
    public int documentPageIndexAt(float worldY) {
        if (!document.isOpen()) return -1;
        return document.pageIndexAt(worldY);
    }

    public boolean canDeleteDocumentPage(int index) {
        if (!document.isOpen() || document.pageCount <= 1 || hasSyncConflicts()) return false;
        if (index < 0 || index >= document.pageCount) return false;
        if (document.blankOwned) return true;
        // Imported PDFs: only virtual prefix/suffix blanks.
        return index < document.blankPrefix
                || index >= document.blankPrefix + document.filePageCount;
    }

    /**
     * Delete the page at {@code index}: drop annotations on it, shift later content up,
     * and shrink the page stack. Host should rewrite blank-owned PDFs afterward.
     */
    public boolean deleteDocumentPage(int index) {
        if (!canDeleteDocumentPage(index)) return false;
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        float pageTop = index * stride;
        float pageBottom = pageTop + document.pageHeight;
        float gap = DocumentPages.PAGE_GAP;
        removeContentInYRange(pageTop - gap * 0.5f, pageBottom + gap * 0.5f);
        shiftContentBelowY(pageBottom + gap * 0.5f, -stride);
        if (camScrollY > pageTop * camScale) {
            camScrollY = Math.max(0f, camScrollY - stride * camScale);
            applyCamera();
        }
        document.removePageAt(index);
        clearSelection();
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        // The document got shorter: if the view now sits past its end, spring back —
        // left there, the next small scroll read as a pull and added a page.
        float[] range = new float[4];
        scrollRange(range);
        if (camScrollY > range[3] + 0.5f || camScrollY < range[2] - 0.5f) {
            overscrollAtTop = camScrollY < range[2];
            overscrollCharge = 0f;
            post(this::startOverscrollSnapBack);
        }
        return true;
    }

    private void removeContentInYRange(float y0, float y1) {
        float top = Math.min(y0, y1);
        float bottom = Math.max(y0, y1);
        for (int i = inkStrokes.size() - 1; i >= 0; i--) {
            Stroke s = inkStrokes.get(i);
            if (s.bounds.isEmpty()) s.recomputeBounds();
            if (!s.bounds.isEmpty() && s.bounds.bottom >= top && s.bounds.top <= bottom) {
                inkStrokes.remove(i);
            }
        }
        for (int i = images.size() - 1; i >= 0; i--) {
            CanvasImage img = images.get(i);
            if (img.cy >= top && img.cy <= bottom) images.remove(i);
        }
        for (int i = textFields.size() - 1; i >= 0; i--) {
            CanvasTextField tf = textFields.get(i);
            if (tf.cy >= top && tf.cy <= bottom) textFields.remove(i);
        }
        undoStack.clear();
        redoStack.clear();
        historyChanged();
    }

    /**
     * Rearranges the annotations to a new page order. {@code order[j]} is the old
     * page that becomes page j, or −1 for a new blank page; an old page listed twice
     * is duplicated, one left out is deleted with everything on it. Items belong to
     * the page their middle is on. The PDF itself is the host's to rewrite and
     * reopen; this moves only what the app draws. Undo history is cleared, as for
     * any other page change.
     */
    public void applyPageOrder(int[] order) {
        if (!document.isOpen() || order == null || order.length == 0 || hasSyncConflicts()) return;
        final float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        final int oldCount = document.pageCount;
        List<List<Stroke>> strokesBy = new ArrayList<>();
        List<List<CanvasImage>> imagesBy = new ArrayList<>();
        List<List<CanvasTextField>> textsBy = new ArrayList<>();
        for (int i = 0; i < oldCount; i++) {
            strokesBy.add(new ArrayList<>());
            imagesBy.add(new ArrayList<>());
            textsBy.add(new ArrayList<>());
        }
        for (Stroke st : inkStrokes) {
            if (st.bounds.isEmpty()) st.recomputeBounds();
            strokesBy.get(document.pageIndexAt(st.bounds.centerY())).add(st);
        }
        for (CanvasImage img : images) imagesBy.get(document.pageIndexAt(img.cy)).add(img);
        for (CanvasTextField tf : textFields) textsBy.get(document.pageIndexAt(tf.cy)).add(tf);

        // Where each old page lands first; later listings are copies.
        int[] firstAt = new int[oldCount];
        java.util.Arrays.fill(firstAt, -1);
        for (int j = 0; j < order.length; j++) {
            int i = order[j];
            if (i >= 0 && i < oldCount && firstAt[i] < 0) firstAt[i] = j;
        }
        List<Stroke> nextStrokes = new ArrayList<>();
        List<CanvasImage> nextImages = new ArrayList<>();
        List<CanvasTextField> nextTexts = new ArrayList<>();
        // Copies first, from the originals where they still are.
        for (int j = 0; j < order.length; j++) {
            int i = order[j];
            if (i < 0 || i >= oldCount || firstAt[i] == j) continue;
            float dy = (j - i) * stride;
            for (Stroke st : strokesBy.get(i)) {
                Stroke n = st.duplicate();
                n.translate(0f, dy);
                nextStrokes.add(n);
            }
            for (CanvasImage img : imagesBy.get(i)) {
                if (img.bitmap == null || img.bitmap.isRecycled()) continue;
                CanvasImage dup = new CanvasImage(img.bitmap, img.cx, img.cy + dy,
                        img.width, img.height);
                img.copyLookTo(dup);
                nextImages.add(dup);
            }
            for (CanvasTextField tf : textsBy.get(i)) {
                nextTexts.add(tf.duplicate(0f, dy));
            }
        }
        // Then the originals move to their first place; pages left out drop theirs.
        for (int i = 0; i < oldCount; i++) {
            if (firstAt[i] < 0) continue;
            float dy = (firstAt[i] - i) * stride;
            for (Stroke st : strokesBy.get(i)) {
                st.translate(0f, dy);
                nextStrokes.add(st);
            }
            for (CanvasImage img : imagesBy.get(i)) {
                img.setCenter(img.cx, img.cy + dy);
                nextImages.add(img);
            }
            for (CanvasTextField tf : textsBy.get(i)) {
                tf.cy += dy;
                nextTexts.add(tf);
            }
        }
        inkStrokes.clear();
        inkStrokes.addAll(nextStrokes);
        images.clear();
        images.addAll(nextImages);
        textFields.clear();
        textFields.addAll(nextTexts);
        document.remapPageLooks(order);
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        clearSelection();
        markSceneDirty();
        invalidate();
        notifyContentChanged();
    }

    private void shiftContentBelowY(float yThreshold, float dy) {
        if (dy == 0f) return;
        for (Stroke s : inkStrokes) {
            if (s.bounds.isEmpty()) s.recomputeBounds();
            if (!s.bounds.isEmpty() && s.bounds.top >= yThreshold) s.translate(0f, dy);
        }
        for (CanvasImage img : images) {
            if (img.cy >= yThreshold) img.setCenter(img.cx, img.cy + dy);
        }
        for (CanvasTextField tf : textFields) {
            if (tf.cy >= yThreshold) tf.cy += dy;
        }
        undoStack.clear();
        redoStack.clear();
        historyChanged();
    }

    private void shiftDocumentContent(float dx, float dy) {
        if (dx == 0f && dy == 0f) return;
        for (Stroke s : inkStrokes) s.translate(dx, dy);
        for (CanvasImage img : images) img.setCenter(img.cx + dx, img.cy + dy);
        for (CanvasTextField tf : textFields) {
            tf.cx += dx;
            tf.cy += dy;
        }
        undoStack.clear();
        redoStack.clear();
        historyChanged();
    }

    public void setDocumentPageCount(int n) {
        document.setPageCount(n);
        markSceneDirty();
        invalidate();
    }

    private void fitDocumentInView() {
        if (!document.isOpen()) return;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float margin = documentRestPadPx();
        float scale = (w - 2f * margin) / document.pageWidth;
        camScale = Math.max(0.15f, Math.min(3f, scale));
        float contentW = document.pageWidth * camScale;
        camScrollX = -(w - contentW) * 0.5f;
        camScrollY = -margin;
        applyCamera();
    }

    /** Rebuild viewMatrix from ScrollView-style camera (scale + scroll). */
    /** Test hook (adb, performance runs): zoom to {@code s} around the view centre. */
    void debugZoom(float s) {
        if (s <= 0.01f || getWidth() <= 0) return;
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float wx = (cx + camScrollX) / camScale, wy = (cy + camScrollY) / camScale;
        camScale = s;
        camScrollX = Math.round(wx * s - cx);
        camScrollY = Math.round(wy * s - cy);
        applyCamera();
        sceneBackdropDirty = true;
        post(warmBackdropRunnable);
        invalidate();
    }

    private void applyCamera() {
        viewMatrix.reset();
        viewMatrix.postScale(camScale, camScale);
        viewMatrix.postTranslate(-camScrollX, -camScrollY);
        inverseDirty = true;
        viewMatrix.getValues(matrixValues);
        float sx = matrixValues[Matrix.MSCALE_X];
        float shy = matrixValues[Matrix.MSKEW_Y];
        float scale = (float) Math.hypot(sx, shy);
        cachedViewScale = scale < 0.01f ? 0.01f : scale;
        fireSceneChanged(false);
        notePageBadgeCamera();
        if (navSnapshotActive) {
            trackNavVelocity(matrixValues[Matrix.MTRANS_X], matrixValues[Matrix.MTRANS_Y]);
            updateNavSnapshotTransform();
            maybeSlideNavSnapshot();
        }
        // Overlays live in the host's coordinate space, so they have to follow every
        // camera change, not just the end of a gesture.
        notifySelectionLayout();
    }

    /** Pull camScale/camScroll* from the current viewMatrix (after restore/import). */
    private void syncCameraFromMatrix() {
        viewMatrix.getValues(matrixValues);
        float sx = matrixValues[Matrix.MSCALE_X];
        float shy = matrixValues[Matrix.MSKEW_Y];
        camScale = (float) Math.hypot(sx, shy);
        if (camScale < 0.01f) camScale = 0.01f;
        // screen = world * scale + trans  =>  scroll = -trans
        camScrollX = -matrixValues[Matrix.MTRANS_X];
        camScrollY = -matrixValues[Matrix.MTRANS_Y];
        cachedViewScale = camScale;
        inverseDirty = true;
    }

    private void panCameraBy(float dxScreen, float dyScreen) {
        if (documentFitsHorizontally()) dxScreen = 0f;
        camScrollX -= dxScreen;
        if (document.isOpen() && !pinchScaling && !panFlinging && !overscrollSnapping) {
            scrollRange(panScrollRangeTmp);
            float minY = panScrollRangeTmp[2];
            float maxY = panScrollRangeTmp[3];
            camScrollY = resistScrollY(camScrollY, dyScreen, minY, maxY);
        } else {
            camScrollY -= dyScreen;
        }
        applyCamera();
    }

    /**
     * Apply finger dy to scroll Y with progressive resistance past the rest edges.
     * Slack past rest is free; resistance grows only in the charge zone.
     */
    private float resistScrollY(float scrollY, float dyScreen, float minY, float maxY) {
        float delta = -dyScreen;
        float next = scrollY + delta;
        float slack = overscrollSlackPx();
        float maxPast = slack + OVERSCROLL_MAX_PX;
        if (next > maxY || scrollY > maxY) {
            if (delta <= 0f) return scrollY + delta;
            if (scrollY <= maxY) {
                float past = next - maxY;
                return maxY + past; // entering slack at full speed
            }
            float over = scrollY - maxY;
            float resist = over <= slack ? 1f : overscrollPullResistance(over - slack);
            return Math.min(maxY + maxPast, scrollY + delta * resist);
        }
        if (next < minY || scrollY < minY) {
            if (delta >= 0f) return scrollY + delta;
            if (scrollY >= minY) {
                float past = minY - next;
                return minY - past;
            }
            float over = minY - scrollY;
            float resist = over <= slack ? 1f : overscrollPullResistance(over - slack);
            return Math.max(minY - maxPast, scrollY + delta * resist);
        }
        return next;
    }

    /** 1 at the charge-zone start → ~0.25 at the rubber-band cap (quadratic). */
    private static float overscrollPullResistance(float overPxInChargeZone) {
        float t = Math.max(0f, Math.min(1f, overPxInChargeZone / OVERSCROLL_MAX_PX));
        return 1f - 0.75f * t * t;
    }

    private float documentRestPadPx() {
        return dp(DOCUMENT_REST_PAD_DP);
    }

    private float overscrollSlackPx() {
        return dp(OVERSCROLL_SLACK_DP);
    }

    /** Clamp pan and charge the overscroll “add page” ring past the first/last page. */
    private void clampDocumentCamera() {
        if (!document.isOpen() || overscrollSnapping) return;
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0) return;

        float[] range = new float[4];
        scrollRange(range);
        float minX = range[0], maxX = range[1], minY = range[2], maxY = range[3];

        // Pinch / fling: hard clamp to rest range — never rubber-band or add pages.
        if (pinchScaling || panFlinging) {
            boolean hit = false;
            if (camScrollX < minX) { camScrollX = minX; hit = true; }
            if (camScrollX > maxX) { camScrollX = maxX; hit = true; }
            if (camScrollY < minY) { camScrollY = minY; hit = true; }
            if (camScrollY > maxY) { camScrollY = maxY; hit = true; }
            if (hit) {
                applyCamera();
                if (panFlinging) panScroller.forceFinished(true);
            } else if (documentFitsHorizontally() && Math.abs(camScrollX - minX) > 0.5f) {
                camScrollX = minX;
                applyCamera();
            }
            if (overscrollCharge > 0f) {
                overscrollCharge = 0f;
                if (!panFlinging) invalidate();
            }
            return;
        }

        // Horizontal lock / clamp.
        if (camScrollX < minX) camScrollX = minX;
        if (camScrollX > maxX) camScrollX = maxX;

        float rawPastTop = minY - camScrollY;
        float rawPastBottom = camScrollY - maxY;
        float slack = overscrollSlackPx();
        float maxPast = slack + OVERSCROLL_MAX_PX;

        if ((rawPastBottom > 0.5f || rawPastTop > 0.5f) && (navigating || navSnapshotActive)) {
            boolean atTop = rawPastTop > rawPastBottom;
            float rawPast = atTop ? rawPastTop : rawPastBottom;
            if (rawPast > maxPast) {
                rawPast = maxPast;
                camScrollY = atTop ? minY - rawPast : maxY + rawPast;
                applyCamera();
            }
            overscrollAtTop = atTop;
            float chargeable = Math.max(0f, rawPast - slack);
            overscrollCharge = Math.min(1f, chargeable / OVERSCROLL_CHARGE_PX);
            // Only show readiness while dragging; the page is added on release (see
            // finishOverscrollOnRelease). Pulling out and back in one motion adds nothing.
            boolean ready = overscrollCharge >= OVERSCROLL_READY;
            if (ready && !overscrollReadyFelt) performHapticFeedback(
                    android.view.HapticFeedbackConstants.CLOCK_TICK);
            overscrollReadyFelt = ready;
            invalidate();
        } else if (!navigating && !navSnapshotActive && !panFlinging
                && !appendPageRequested && !prependPageRequested
                && (rawPastBottom > 0.5f || rawPastTop > 0.5f)) {
            startOverscrollSnapBack();
        } else {
            // Never hard-jump while a snap should run — only clamp when already at rest.
            if (camScrollY < minY - 0.5f || camScrollY > maxY + 0.5f) {
                if (!appendPageRequested && !prependPageRequested) {
                    startOverscrollSnapBack();
                    return;
                }
            }
            if (camScrollY < minY) camScrollY = minY;
            if (camScrollY > maxY) camScrollY = maxY;
            applyCamera();
            if (overscrollCharge > 0f && rawPastBottom <= 0.5f && rawPastTop <= 0.5f) {
                overscrollCharge = 0f;
                invalidate();
            }
        }
    }

    /** Fire prepend/append once the ring is full during a finger drag. */
    private void maybeCommitOverscrollPage() {
        if (overscrollCharge < 1f) return;
        if (overscrollAtTop) {
            if (prependPageRequested) return;
            overscrollCharge = 0f;
            prependPageRequested = true;
            if (listener != null) listener.onRequestPrependPage();
        } else {
            if (appendPageRequested) return;
            overscrollCharge = 0f;
            appendPageRequested = true;
            if (listener != null) listener.onRequestAppendPage();
        }
    }

    /**
     * On finger-up: commit if the ring was nearly full, otherwise snap back.
     * @param releaseSpeedY the finger's vertical speed as it lifted (px/s)
     * @return true if a page was requested
     */
    private boolean finishOverscrollOnRelease(float releaseSpeedY) {
        if (!document.isOpen()) return false;
        if (appendPageRequested || prependPageRequested) return false;
        overscrollReadyFelt = false;
        // Only when the indicator said "ready" at the moment of release.
        if (overscrollCharge < OVERSCROLL_READY) return false;
        if (Math.abs(releaseSpeedY) > dp(OVERSCROLL_COMMIT_MAX_SPEED_DP)) return false;
        overscrollCharge = 1f;
        maybeCommitOverscrollPage();
        return appendPageRequested || prependPageRequested;
    }

    private float contentWidthPx() {
        return document.isOpen() ? document.contentRight() * camScale : 0f;
    }

    private float contentHeightPx() {
        return document.isOpen() ? document.documentBottom() * camScale : 0f;
    }

    /** Rest scroll range — fling is hard-clamped here (no add-page overscroll). */
    private void scrollRange(float[] outMinMax /* minX,maxX,minY,maxY */) {
        int vw = getWidth();
        int vh = getHeight();
        float contentW = contentWidthPx();
        float contentH = contentHeightPx();
        float restTop = documentRestPadPx();
        float restBottom = vh - documentRestPadPx();
        if (contentW <= vw + 0.5f) {
            float cx = -(vw - contentW) * 0.5f;
            outMinMax[0] = cx;
            outMinMax[1] = cx;
        } else {
            outMinMax[0] = 0f;
            outMinMax[1] = contentW - vw;
        }
        float minY = -restTop;
        float maxY = contentH - restBottom;
        if (maxY < minY) maxY = minY;
        outMinMax[2] = minY;
        outMinMax[3] = maxY;
    }

    /** True when the page is not wider than the viewport (horizontal pan disabled). */
    /** True when the page fits the canvas width, so it is centred rather than scrolled. */
    public boolean documentFitsWidth() {
        return documentFitsHorizontally();
    }

    /**
     * Horizontal position for the canvas width as it is now: a page that fits is centred,
     * one zoomed past the width is only kept inside its range. Used when the width changed
     * or a view saved at another width is restored.
     */
    private void settleCameraX() {
        if (!document.isOpen() || getWidth() <= 0) return;
        float[] range = new float[4];
        scrollRange(range);
        if (documentFitsHorizontally()) {
            camScrollX = range[0];
        } else {
            if (camScrollX < range[0]) camScrollX = range[0];
            if (camScrollX > range[1]) camScrollX = range[1];
        }
        applyCamera();
    }

    private boolean documentFitsHorizontally() {
        if (!document.isOpen()) return true;
        int vw = getWidth();
        if (vw <= 0) return true;
        return contentWidthPx() <= vw + 0.5f;
    }

    /** Animate the document back to its resting edge and clear the ring. */
    private void startOverscrollSnapBack() {
        if (!document.isOpen() || overscrollSnapping || pinchScaling || panFlinging) return;
        float[] range = new float[4];
        scrollRange(range);
        float minY = range[2], maxY = range[3];
        float pastTop = minY - camScrollY;
        float pastBottom = camScrollY - maxY;
        boolean atTop = overscrollAtTop || pastTop > pastBottom;
        float need = atTop ? pastTop : pastBottom;
        if (need <= 0.5f && overscrollCharge <= 0.01f) {
            overscrollCharge = 0f;
            camScrollY = atTop ? minY : maxY;
            applyCamera();
            return;
        }
        if (overscrollSnapAnimator != null) {
            overscrollSnapAnimator.cancel();
            overscrollSnapAnimator = null;
        }
        overscrollSnapping = true;
        overscrollAtTop = atTop;
        // Keep / create freeze — do not full-redraw (that hitches).
        if (!navSnapshotActive) {
            beginNavigation();
        }
        final float startCharge = overscrollCharge;
        final float startScroll = camScrollY;
        final float endScroll = atTop ? minY : maxY;
        float dist = Math.abs(endScroll - startScroll);
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        overscrollSnapAnimator = anim;
        // Longer travel → slightly longer settle; keep it soft, not snappy.
        long duration = (long) Math.max(300, Math.min(520, 260 + dist * 0.65f));
        anim.setDuration(duration);
        anim.setInterpolator(new android.view.animation.PathInterpolator(0.22f, 0.8f, 0.2f, 1f));
        anim.addUpdateListener(a -> {
            float t = (Float) a.getAnimatedValue();
            // Ease charge down a bit faster than position so the ring clears early.
            float chargeT = Math.min(1f, t * 1.25f);
            camScrollY = startScroll + (endScroll - startScroll) * t;
            applyCamera();
            overscrollCharge = startCharge * (1f - chargeT);
            invalidate();
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                overscrollSnapping = false;
                overscrollCharge = 0f;
                overscrollSnapAnimator = null;
                appendPageRequested = false;
                prependPageRequested = false;
                navSnapshotActive = false;
                camScrollY = endScroll;
                applyCamera();
                sceneBackdropDirty = true;
                post(warmBackdropRunnable);
                invalidate();
            }

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                overscrollSnapping = false;
                overscrollSnapAnimator = null;
            }
        });
        anim.start();
    }

    private void cancelOverscrollSnap() {
        if (overscrollSnapAnimator != null) {
            overscrollSnapAnimator.cancel();
            overscrollSnapAnimator = null;
        }
        overscrollSnapping = false;
    }

    /**
     * Screen-space ring that fills while overscrolling past the first/last page.
     * Anchored just above the first page or just below the last page.
     */
    private void drawOverscrollCharge(Canvas canvas, int w, int h) {
        if (overscrollCharge <= 0.01f || !document.isOpen()) return;
        overscrollEdgePts[0] = document.pageWidth * 0.5f;
        overscrollEdgePts[1] = overscrollAtTop ? 0f : document.documentBottom();
        viewMatrix.mapPoints(overscrollEdgePts);
        float cx = overscrollEdgePts[0];
        float gap = dp(40);
        float cy = overscrollAtTop
                ? overscrollEdgePts[1] - gap
                : overscrollEdgePts[1] + gap;
        cy = Math.max(dp(24), Math.min(h - dp(24), cy));
        cx = Math.max(dp(24), Math.min(w - dp(24), cx));
        float r = dp(20);

        boolean ready = overscrollCharge >= OVERSCROLL_READY;
        if (ready) {
            // Ready: a filled disc says "let go now to add a page".
            r *= 1.12f;
            overscrollRingPaint.setStyle(Paint.Style.FILL);
            overscrollRingPaint.setColor(chromeAccent);
            canvas.drawCircle(cx, cy, r, overscrollRingPaint);
            overscrollPlusPaint.setStyle(Paint.Style.FILL);
            overscrollPlusPaint.setColor(0xFFFFFFFF);
            float arm = r * 0.42f;
            float thick = dp(2.8f);
            canvas.drawRoundRect(cx - arm, cy - thick * 0.5f, cx + arm, cy + thick * 0.5f,
                    thick, thick, overscrollPlusPaint);
            canvas.drawRoundRect(cx - thick * 0.5f, cy - arm, cx + thick * 0.5f, cy + arm,
                    thick, thick, overscrollPlusPaint);
            return;
        }
        overscrollRingPaint.setStyle(Paint.Style.STROKE);
        overscrollRingPaint.setStrokeWidth(dp(3));
        overscrollRingPaint.setColor((chromeAccent & 0x00FFFFFF) | 0x55000000);
        canvas.drawCircle(cx, cy, r, overscrollRingPaint);

        overscrollFillPaint.setStyle(Paint.Style.STROKE);
        overscrollFillPaint.setStrokeWidth(dp(3.5f));
        overscrollFillPaint.setStrokeCap(Paint.Cap.ROUND);
        overscrollFillPaint.setColor(chromeAccent);
        overscrollArcRect.set(cx - r, cy - r, cx + r, cy + r);
        float sweep = 360f * Math.min(1f, overscrollCharge);
        canvas.drawArc(overscrollArcRect, -90f, sweep, false, overscrollFillPaint);

        int plusAlpha = Math.round(90f + 165f * Math.min(1f, overscrollCharge));
        overscrollPlusPaint.setStyle(Paint.Style.FILL);
        overscrollPlusPaint.setColor((chromeAccent & 0x00FFFFFF) | (plusAlpha << 24));
        float arm = r * 0.38f;
        float thick = dp(2.4f);
        canvas.drawRoundRect(cx - arm, cy - thick * 0.5f, cx + arm, cy + thick * 0.5f,
                thick, thick, overscrollPlusPaint);
        canvas.drawRoundRect(cx - thick * 0.5f, cy - arm, cx + thick * 0.5f, cy + arm,
                thick, thick, overscrollPlusPaint);
    }

    private float documentPastRestBottom() {
        if (!document.isOpen()) return 0f;
        float[] range = new float[4];
        scrollRange(range);
        return Math.max(0f, camScrollY - range[3]);
    }

    private float documentPastRestTop() {
        if (!document.isOpen()) return 0f;
        float[] range = new float[4];
        scrollRange(range);
        return Math.max(0f, range[2] - camScrollY);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void addTextField(float worldX, float worldY) {
        recordUndoPoint();
        CanvasTextField tf = new CanvasTextField(worldX, worldY);
        textFields.add(tf);
        clearSelection();
        selectedTextFields.add(tf);
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        invalidate();
    }

    public void addTextFieldRect(float left, float top, float width, float height) {
        if (width < 12f || height < 12f) return;
        recordUndoPoint();
        float cx = left + width * 0.5f;
        float cy = top + height * 0.5f;
        CanvasTextField tf = new CanvasTextField(cx, cy);
        tf.width = Math.max(80f, width);
        tf.height = Math.max(56f, height);
        tf.userSized = true;
        tf.invalidateLayout();
        textFields.add(tf);
        clearSelection();
        selectedTextFields.add(tf);
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        invalidate();
    }

    /** Place a text field with initial content (e.g. chat drag-drop). */
    public CanvasTextField addTextFieldWithText(String text, float worldX, float worldY) {
        return addPlainTextField(text, worldX, worldY);
    }

    /** Gap between pages in world units (page stride = page height + this). */
    public float documentPageGap() {
        return DocumentPages.PAGE_GAP;
    }

    /**
     * A text box placed by the agent: page {@code page} (0-based), top-left at page-local
     * ({@code x}, {@code y}) in points. {@code size} 0 keeps the default; {@code width} 0 fits the text.
     * Text with {@code $...$} is typeset as LaTeX like any other box.
     */
    public CanvasTextField addTextOnPage(int page, float x, float y, String text, float size, float width) {
        if (!document.isOpen() || page < 0 || page >= document.pageCount) return null;
        RectF b = document.pageBounds(page);
        CanvasTextField tf = addPlainTextField(text, b.left + x, b.top + y, size);
        if (text != null && text.indexOf('$') >= 0) tf.plainOnly = false;
        if (width > 0f) {
            tf.width = Math.max(60f, width);
            tf.userSized = false;
            tf.invalidateLayout();
        }
        tf.cx = b.left + x + tf.width * 0.5f;
        tf.cy = b.top + y + tf.height * 0.5f;
        clearSelection();
        recomputeSelectionFrame();
        markSceneDirty();
        invalidate();
        maybeRequestLatexRender(tf);
        return tf;
    }

    /** Moves text box {@code id} so its top-left is at page-local ({@code x}, {@code y}) on page {@code page} (0-based). */
    public boolean moveTextToPage(String id, int page, float x, float y) {
        CanvasTextField tf = findTextField(id);
        if (tf == null || !document.isOpen() || page < 0 || page >= document.pageCount) return false;
        recordUndoPoint();
        RectF b = document.pageBounds(page);
        tf.cx = b.left + x + tf.width * 0.5f;
        tf.cy = b.top + y + tf.height * 0.5f;
        recomputeSelectionFrame();
        markSceneDirty();
        invalidate();
        return true;
    }

    /** Page (0-based) a text box is on, or −1. */
    public int pageOfTextField(String id) {
        CanvasTextField tf = findTextField(id);
        return tf == null || !document.isOpen() ? -1 : document.pageIndexAt(tf.cy);
    }

    /** Top-left of a text box on its page, in points: {x, y}, or null. */
    public float[] textFieldPagePosition(String id) {
        CanvasTextField tf = findTextField(id);
        if (tf == null || !document.isOpen()) return null;
        RectF b = document.pageBounds(document.pageIndexAt(tf.cy));
        return new float[] {tf.cx - tf.width * 0.5f - b.left, tf.cy - tf.height * 0.5f - b.top};
    }

    /** Widest a dropped text box starts; longer lines wrap. */
    static final float DROPPED_TEXT_MAX_W = 560f;

    /**
     * Dropped text as an ordinary text box — exactly like text typed on the canvas, no
     * card behind it — with its top-left corner at the drop point and as wide as its
     * longest line allows.
     */
    public CanvasTextField addPlainTextField(String text, float worldX, float worldY) {
        return addPlainTextField(text, worldX, worldY, 0f);
    }

    /** A calculation's result as a text box just right of the ink it came from. */
    public CanvasTextField addResultText(String text, RectF ink) {
        float size = Math.max(16f, Math.min(48f, ink.height() * 0.45f));
        CanvasTextField tf = addPlainTextField(text, ink.right + size * 0.6f, ink.top, size);
        tf.cy = ink.centerY();
        recomputeSelectionFrame();
        markSceneDirty();
        invalidate();
        return tf;
    }

    /**
     * The result of something on paper ({@link NeoPenMagic}) as a text box: just right of its line
     * {@code ink}, or under it where the page ({@code pageWidth} wide, 0 = no matter) ends too soon.
     */
    static CanvasTextField resultField(String text, RectF ink, float pageWidth) {
        float size = Math.max(12f, Math.min(28f, ink.height() * 0.6f));
        CanvasTextField tf = plainField(text, ink.right + size * 0.6f, ink.top, size);
        tf.cy = ink.centerY();
        if (pageWidth > 0f && tf.cx + tf.width * 0.5f > pageWidth) {
            tf.cx = Math.max(tf.width * 0.5f, Math.min(ink.right, pageWidth) - tf.width * 0.5f);
            tf.cy = ink.bottom + size * 0.3f + tf.height * 0.5f;
        }
        return tf;
    }

    /** Puts {@code tf} on the open document as one undo step, leaving the selection alone; false while the user is writing. */
    public boolean addPlacedText(CanvasTextField tf) {
        if (isInkInProgress()) return false;
        recordUndoPoint();
        textFields.add(tf);
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return true;
    }

    /** {@code textSize} 0 keeps the default size. */
    private CanvasTextField addPlainTextField(String text, float worldX, float worldY, float textSize) {
        recordUndoPoint();
        CanvasTextField tf = plainField(text, worldX, worldY, textSize);
        textFields.add(tf);
        clearSelection();
        selectedTextFields.add(tf);
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        invalidate();
        maybeRequestLatexRender(tf);
        return tf;
    }

    private static CanvasTextField plainField(String text, float worldX, float worldY, float textSize) {
        CanvasTextField tf = new CanvasTextField(worldX, worldY);
        if (textSize > 0f) tf.textSize = textSize;
        // Just text: dropped chat text is never rendered as LaTeX/markdown.
        tf.plainOnly = true;
        String t = text == null ? "" : text;
        android.text.TextPaint tp = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextSize(tf.textSize);
        tp.setTypeface(Typeface.SANS_SERIF);
        float widest = 0f;
        for (String line : t.split("\n", -1)) {
            widest = Math.max(widest, android.text.Layout.getDesiredWidth(line, tp));
        }
        tf.width = Math.max(60f, Math.min(DROPPED_TEXT_MAX_W, (float) Math.ceil(widest) + 4f));
        tf.setText(t);
        tf.cx = worldX + tf.width * 0.5f;
        tf.cy = worldY + tf.height * 0.5f;
        return tf;
    }

    /**
     * Chat-like content block: markdown/LaTeX rendered to a bitmap (same pipeline as chat).
     * Not an inline free-flow EditText.
     */
    public CanvasTextField addContentBlock(String text, String id, float worldX, float worldY, float width) {
        recordUndoPoint();
        CanvasTextField tf = new CanvasTextField(worldX, worldY);
        if (id != null && !id.isEmpty()) tf.id = id;
        tf.contentBlock = true;
        tf.width = width > 40f ? width : 480f;
        if (text != null && !text.isEmpty()) {
            tf.setText(text);
        } else {
            tf.setText("");
        }
        textFields.add(tf);
        clearSelection();
        selectedTextFields.add(tf);
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        invalidate();
        maybeRequestLatexRender(tf);
        return tf;
    }

    public boolean removeTextFieldById(String id) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return false;
        recordUndoPoint();
        textFields.remove(tf);
        selectedTextFields.remove(tf);
        if (editingTextField == tf) editingTextField = null;
        tf.clearLatexBitmap();
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        invalidate();
        return true;
    }

    /**
     * Ids assigned when the bridge pushed a canvas batch
     * ({@code cc} + timestamp + {@code -} + seq + {@code .} + index).
     */
    static boolean isAgentPlacedId(String id) {
        if (id == null || id.length() < 6) return false;
        return id.matches("^cc[a-z0-9]+-\\d+\\.\\d+$");
    }

    /** Remove every agent-placed note still on the canvas. @return count removed */
    public int removeAgentPlacedContent() {
        int removed = 0;
        for (int i = textFields.size() - 1; i >= 0; i--) {
            CanvasTextField tf = textFields.get(i);
            if (!isAgentPlacedId(tf.id)) continue;
            textFields.remove(i);
            selectedTextFields.remove(tf);
            if (editingTextField == tf) editingTextField = null;
            tf.clearLatexBitmap();
            removed++;
        }
        if (removed > 0) {
            recomputeSelectionFrame();
            markSceneDirty();
            notifySelectionChanged();
            invalidate();
        }
        return removed;
    }

    /**
     * World centre for an anchor relative to an existing object (note id, or
     * workspace path for an image).
     */
    public float[] resolveAnchorPoint(String relativeTo, String position) {
        RectF b = findAnchorBounds(relativeTo);
        float[] center = getViewCenterWorld();
        if (b == null) return center;
        float gap = 48f;
        String pos = position == null ? "below" : position;
        switch (pos) {
            case "above":
                return new float[]{b.centerX(), b.top - gap};
            case "left":
                return new float[]{b.left - gap, b.centerY()};
            case "right":
                return new float[]{b.right + gap, b.centerY()};
            case "below":
            default:
                return new float[]{b.centerX(), b.bottom + gap};
        }
    }

    private RectF findAnchorBounds(String relativeTo) {
        if (relativeTo == null || relativeTo.isEmpty()) return null;
        CanvasTextField tf = findTextField(relativeTo);
        if (tf != null) return new RectF(tf.bounds());
        return null;
    }

    public void setTextFieldLatexBitmap(String id, Bitmap bmp, float worldPerPx) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return;
        tf.setLatexBitmap(bmp, worldPerPx);
        markSceneDirty();
        invalidate();
    }

    public CanvasTextField findTextField(String id) {
        if (id == null || id.isEmpty()) return null;
        for (CanvasTextField tf : textFields) {
            if (id.equals(tf.id)) return tf;
        }
        return null;
    }

    public void updateTextField(String id, String text) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return;
        recordUndoPoint();
        tf.setText(text);
        markSceneDirty();
        invalidate();
        maybeRequestLatexRender(tf);
    }

    public void updateTextFieldStyle(String id, String fontFamily, int typefaceStyle, float textSize, int color) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return;
        recordUndoPoint();
        tf.setStyle(fontFamily, typefaceStyle, textSize, color);
        markSceneDirty();
        invalidate();
        maybeRequestLatexRender(tf);
    }

    private void maybeRequestLatexRender(CanvasTextField tf) {
        if (tf == null || listener == null) return;
        if (tf.text == null || tf.text.isEmpty()) return;
        // Content blocks always go through the chat markdown+KaTeX bitmap pipeline.
        if (tf.wantsRender()) {
            listener.onTextFieldNeedsLatexRender(tf.id);
        }
    }

    /** Re-render LaTeX/markdown bitmaps for content blocks and math fields. */
    public void refreshAllLatexTextFields() {
        if (listener == null) return;
        for (CanvasTextField tf : textFields) {
            if (tf.text == null || tf.text.isEmpty()) continue;
            if (tf.wantsRender()) {
                listener.onTextFieldNeedsLatexRender(tf.id);
            }
        }
    }

    /**
     * Marks a field as being edited in place. The canvas stops drawing its text so the
     * overlay editor is the only thing rendering it; the box itself keeps drawing.
     */
    public void setEditingTextField(String id) {
        CanvasTextField next = id == null ? null : findTextField(id);
        if (editingTextField == next) return;
        editingTextField = next;
        markSceneDirty();
        invalidate();
    }

    public boolean isEditingTextField() {
        return editingTextField != null;
    }

    public CanvasTextField getEditingTextField() {
        return editingTextField;
    }

    /**
     * Applies text mid-edit: reflows the box but records no undo point, so a single
     * edit session collapses to one undo step taken when editing begins.
     */
    public void setTextFieldTextLive(String id, String text) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return;
        tf.setText(text);
        // The field being edited is omitted from the backdrop, so its text changing
        // cannot affect it. Rebuilding the overscanned scene on every keystroke was
        // the whole source of the typing lag.
        if (tf != editingTextField) markSceneDirty();
        invalidate();
        notifySelectionLayout();
    }

    /** Takes the undo snapshot for an about-to-start edit session. */
    public void recordTextFieldEditUndo() {
        recordUndoPoint();
    }

    /** Screen-space rect of a text field, or null if it is gone. */
    public RectF getTextFieldScreenRect(String id) {
        CanvasTextField tf = findTextField(id);
        if (tf == null) return null;
        RectF out = new RectF();
        RectF world = new RectF(tf.bounds());
        mapWorldRectToScreen(world, out);
        return out;
    }

    /** Current world→screen scale factor, for sizing overlay UI to match canvas content. */
    public float getViewScale() {
        return viewScale();
    }

    /** Id of the sole selected text field, or null. */
    public String getSoleSelectedTextFieldId() {
        if (selectedTextFields.size() != 1) return null;
        return selectedTextFields.get(0).id;
    }

    public CanvasTextField getSoleSelectedTextField() {
        if (selectedTextFields.size() != 1) return null;
        return selectedTextFields.get(0);
    }

    /** Map view/screen coordinates to world space. */
    public float[] worldFromScreen(float screenX, float screenY) {
        return screenToWorld(screenX, screenY);
    }

    /** World-space center of the current viewport. */
    // ---- Presentation mode: the current page as a slide for a second screen --------

    /** Told when what a slide shows may have changed: {@code content} false = camera only. */
    public interface SceneChangedHook {
        void changed(boolean content);
    }

    private SceneChangedHook sceneChangedHook;

    public void setSceneChangedHook(SceneChangedHook hook) {
        sceneChangedHook = hook;
    }

    private void fireSceneChanged(boolean content) {
        if (sceneChangedHook != null) sceneChangedHook.changed(content);
    }

    /** The page at world height {@code y}, or −1 with no document. */
    public int pageIndexAtY(float y) {
        return document.isOpen() ? document.pageIndexAt(y) : -1;
    }

    /** The page under the middle of the view, or −1 with no document. */
    public int currentPageIndex() {
        if (!document.isOpen()) return -1;
        float[] c = getViewCenterWorld();
        return document.pageIndexAt(c[1]);
    }

    /**
     * Renders page {@code index} — paper, PDF, ink, notes, images — as large as fits
     * {@code maxW}×{@code maxH}, off the UI thread, and hands the bitmap to
     * {@code done} on the UI thread (null if it could not be made).
     */
    public void renderPageForPresentation(int index, int maxW, int maxH,
                                          java.util.function.Consumer<Bitmap> done) {
        renderPage(index, maxW, maxH, false, done);
    }

    /**
     * Same render for any caller. {@code includeHidden} keeps elements marked "hidden
     * in presentation" (the agent's screenshots see everything the tablet shows). The
     * stroke being drawn right now is included, so a slide follows the pen live.
     */
    public void renderPage(int index, int maxW, int maxH, boolean includeHidden,
                           java.util.function.Consumer<Bitmap> done) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) {
            done.accept(null);
            return;
        }
        final RectF page = document.pageBounds(index);
        final float scale = Math.min(maxW / page.width(), maxH / page.height());
        final int bw = Math.max(1, Math.round(page.width() * scale));
        final int bh = Math.max(1, Math.round(page.height() * scale));
        final int bg = sceneBgColor;
        final SceneKit snap = new SceneKit();
        snapshotSceneInto(snap, false);
        if (activeStroke != null && !activeStroke.samples.isEmpty()) {
            // A private copy: the live stroke keeps growing on the UI thread.
            snap.strokes.add(activeStroke.duplicate());
        }
        if (!includeHidden) {
            // Elements marked "hidden in presentation" stay on the tablet, not on the slide.
            for (Stroke s : snap.strokes) if (s.presentHidden) snap.skipStrokes.add(s);
            for (CanvasImage img : snap.imgs) if (img.presentHidden) snap.skipImages.add(img);
            // An empty box's placeholder is for the tablet, not the slide.
            for (CanvasTextField tf : snap.texts) if (tf.presentHidden || tf.isEmptyText()) snap.skipTexts.add(tf);
        }
        try {
            bandPool.execute(() -> {
                Bitmap out = null;
                try {
                    out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(out);
                    c.drawColor(bg);
                    Matrix m = new Matrix();
                    m.setScale(scale, scale);
                    m.postTranslate(-page.left * scale, -page.top * scale);
                    SceneKit kit = new SceneKit();
                    shareSceneKit(kit, snap);
                    kit.offscreenPx = scale;
                    drawSceneWorld(c, /*includeOverlays*/ false, /*skipSelected*/ false,
                            m, scale, new RectF(page), kit);
                } catch (Throwable t) {
                    if (out != null) out.recycle();
                    out = null;
                }
                final Bitmap result = out;
                post(() -> done.accept(result));
            });
        } catch (RuntimeException rejected) {
            done.accept(null);
        }
    }

    /**
     * One number per page that changes whenever what the page shows changes: its PDF page
     * and look, and the ink, images and text boxes on it. Thumbnails are kept under it, so
     * a page nobody touched is not drawn again.
     */
    public long[] pageFingerprints() {
        int n = document.isOpen() ? document.pageCount : 0;
        long[] out = new long[n];
        if (n == 0) return out;
        for (int i = 0; i < n; i++) out[i] = document.lookKey(i, pagePaperColor);
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        for (Stroke st : inkStrokes) {
            long h = System.identityHashCode(st);
            h = h * 31 + st.samples.size();
            h = h * 31 + st.color;
            h = h * 31 + st.brush;
            h = h * 31 + (st.presentHidden ? 1 : 0);
            foldIntoPages(out, st.bounds, stride, mixRect(h, st.bounds));
        }
        for (CanvasImage img : images) {
            RectF b = img.bounds();
            long h = System.identityHashCode(img);
            h = h * 31 + System.identityHashCode(img.bitmap);
            h = h * 31 + Float.floatToIntBits(img.rotationDeg);
            h = h * 31 + (img.presentHidden ? 1 : 0);
            foldIntoPages(out, b, stride, mixRect(h, b));
        }
        for (CanvasTextField tf : textFields) {
            RectF b = tf.bounds();
            long h = System.identityHashCode(tf);
            h = h * 31 + (tf.text != null ? tf.text.hashCode() : 0);
            h = h * 31 + (tf.presentHidden ? 1 : 0);
            foldIntoPages(out, b, stride, mixRect(h, b));
        }
        return out;
    }

    private static long mixRect(long h, RectF r) {
        h = h * 31 + Float.floatToIntBits(r.left);
        h = h * 31 + Float.floatToIntBits(r.top);
        h = h * 31 + Float.floatToIntBits(r.right);
        h = h * 31 + Float.floatToIntBits(r.bottom);
        return h;
    }

    private static void foldIntoPages(long[] pages, RectF b, float stride, long h) {
        if (b == null || stride <= 0f) return;
        int first = Math.max(0, (int) Math.floor(b.top / stride));
        int last = Math.min(pages.length - 1, (int) Math.floor(b.bottom / stride));
        // Order-independent, so the same items always give the same page number.
        long mixed = h * 0x9E3779B97F4A7C15L;
        mixed ^= (mixed >>> 31);
        for (int i = first; i <= last; i++) pages[i] += mixed;
    }

    /** The paper a page added now gets (its look, not the theme's plain white). */
    public int newPagePaperColor() {
        return document.isOpen() ? document.newPagePaper(pagePaperColor) : pagePaperColor;
    }

    /** A thumbnail of a page added now: the document's paper and ruling for new pages. */
    public Bitmap renderNewPageThumb(int maxW, int maxH) {
        float pw = document.pageWidth, ph = document.pageHeight;
        float scale = Math.min(maxW / Math.max(1f, pw), maxH / Math.max(1f, ph));
        int bw = Math.max(1, Math.round(pw * scale));
        int bh = Math.max(1, Math.round(ph * scale));
        try {
            Bitmap out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            c.drawColor(newPagePaperColor());
            c.scale(scale, scale);
            document.drawNewPageLook(c, new RectF(0, 0, pw, ph), pagePaperColor);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Search hits on the page, in world units; drawn over the page until cleared. */
    private final List<RectF> searchHits = new ArrayList<>();
    private final Paint searchHitPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * Highlights a search hit and brings it into view. {@code filePage} is the PDF's
     * own page index; {@code rects} are {x, y, w, h} as fractions of that page as
     * shown. The highlight stays until {@link #clearSearchHits()}.
     */
    public void showSearchHit(int filePage, List<float[]> rects) {
        if (!document.isOpen()) return;
        int index = filePage + document.blankPrefix;
        if (index < 0 || index >= document.pageCount) return;
        RectF page = document.pageBounds(index);
        searchHits.clear();
        RectF union = null;
        for (float[] r : rects) {
            if (r == null || r.length < 4) continue;
            RectF w = new RectF(
                    page.left + r[0] * page.width(),
                    page.top + r[1] * page.height(),
                    page.left + (r[0] + r[2]) * page.width(),
                    page.top + (r[1] + r[3]) * page.height());
            searchHits.add(w);
            if (union == null) union = new RectF(w);
            else union.union(w);
        }
        revealWorldRect(union != null ? union : new RectF(page.left, page.top,
                page.right, page.top + page.height() * 0.25f));
        markSceneDirty();
        invalidate();
    }

    public void clearSearchHits() {
        if (searchHits.isEmpty()) return;
        searchHits.clear();
        invalidate();
    }

    /** Moves the camera, zoom unchanged, so {@code r} sits a third of the way down the view. */
    private void revealWorldRect(RectF r) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || r == null) return;
        stopPanFling();
        camScrollY = r.centerY() * camScale - h * 0.33f;
        if (!documentFitsHorizontally()) {
            camScrollX = r.centerX() * camScale - w * 0.5f;
        }
        applyCamera();
        clampDocumentCamera();
        markMatrixDirty();
        markSceneDirty();
        invalidate();
    }

    private void drawSearchHits(Canvas canvas, float scale) {
        if (searchHits.isEmpty()) return;
        searchHitPaint.setStyle(Paint.Style.FILL);
        searchHitPaint.setColor(0x66FFC400);
        float pad = 1.5f / Math.max(0.05f, scale);
        for (RectF r : searchHits) {
            canvas.drawRoundRect(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad,
                    3f, 3f, searchHitPaint);
        }
    }

    /** An export's annotation layer: one PDF page per document page. */
    public static final class ExportLayer {
        /** The PDF; null if it could not be made. */
        public final byte[] pdf;
        /** Per page: the PDF page it lies over, or −1 for a page only the app has. */
        public final int[] filePages;
        public final String error;

        ExportLayer(byte[] pdf, int[] filePages, String error) {
            this.pdf = pdf;
            this.filePages = filePages;
            this.error = error;
        }
    }

    /**
     * Draws every page's ink, text and images — as vectors where they are vectors —
     * into a PDF, one page per document page at the document's page size, off the
     * UI thread. App-only pages get their paper and ruling too; PDF pages leave the
     * paper out so the layer can go over the original. {@code done} runs on the UI
     * thread.
     */
    public void exportAnnotationLayer(java.util.function.Consumer<ExportLayer> done) {
        exportAnnotationLayer(new ExportOptions(), null, done);
    }

    /**
     * Where export results are delivered. Not {@link #post}: a canvas made only to export a
     * document that is not on screen is never attached, and its posts would never run.
     */
    private static final android.os.Handler EXPORT_MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Opens a document for {@link #exportAnnotationLayer} only — its page geometry, nothing
     * rendered. With {@link #importCanvasState} first, as when a document is opened.
     */
    public void openDocumentForExport(String path, int pdfPageCount, float firstPageWidth,
                                      float firstPageHeight, int annotationPageCount,
                                      boolean blankOwned, int blankPrefix) {
        document.openForExport(path, pdfPageCount, firstPageWidth, firstPageHeight,
                annotationPageCount, blankOwned, blankPrefix);
    }

    /** What goes into an export. Defaults: every page, everything on it. */
    public static final class ExportOptions {
        /** Document page indices to export, in order; null = all. */
        public int[] pages;
        public boolean ink = true;
        public boolean text = true;
        public boolean images = true;
        /** Paper colour and ruling on pages only the app has, ruling on the others. */
        public boolean pageLook = true;
        /** Items hidden from presenting still go into the file. */
        public boolean presentHidden = true;
    }

    /**
     * The export's annotation layer with {@code opts} applied. {@code progress} (may
     * be null) hears, on the UI thread, how many pages are drawn so far and of how many.
     */
    public void exportAnnotationLayer(ExportOptions opts,
                                      java.util.function.BiConsumer<Integer, Integer> progress,
                                      java.util.function.Consumer<ExportLayer> done) {
        if (!document.isOpen() || document.pageCount <= 0) {
            done.accept(new ExportLayer(null, new int[0], "no document open"));
            return;
        }
        int[] chosen = opts.pages;
        if (chosen == null) {
            chosen = new int[document.pageCount];
            for (int i = 0; i < chosen.length; i++) chosen[i] = i;
        }
        final int[] order = chosen;
        final int count = order.length;
        if (count == 0) {
            done.accept(new ExportLayer(null, new int[0], "no pages chosen"));
            return;
        }
        final float pageW = document.pageWidth;
        final float pageH = document.pageHeight;
        final int themePaper = pagePaperColor;
        final int[] filePages = new int[count];
        for (int i = 0; i < count; i++) filePages[i] = document.filePageFor(order[i]);
        final RectF[] bounds = new RectF[count];
        for (int i = 0; i < count; i++) bounds[i] = new RectF(document.pageBounds(order[i]));
        final SceneKit kit = new SceneKit();
        snapshotSceneInto(kit, false);
        kit.skipEditing = null;
        kit.skipDocument = true;
        // Live content (web views) is an overlay on the tablet; it has no page form.
        for (CanvasImage img : kit.imgs) {
            if (img.isLive() || !opts.images || (!opts.presentHidden && img.presentHidden)) {
                kit.skipImages.add(img);
            }
        }
        for (Stroke st : kit.strokes) {
            if (!opts.ink || (!opts.presentHidden && st.presentHidden)) kit.skipStrokes.add(st);
        }
        for (CanvasTextField tf : kit.texts) {
            // An empty box draws only its on-screen placeholder: nothing to print.
            if (!opts.text || tf.isEmptyText() || (!opts.presentHidden && tf.presentHidden)) kit.skipTexts.add(tf);
        }
        final boolean pageLook = opts.pageLook;
        Thread t = new Thread(() -> {
            ExportLayer result;
            android.graphics.pdf.PdfDocument pdf = new android.graphics.pdf.PdfDocument();
            try {
                int pw = Math.max(1, Math.round(pageW));
                int ph = Math.max(1, Math.round(pageH));
                for (int i = 0; i < count; i++) {
                    android.graphics.pdf.PdfDocument.Page page = pdf.startPage(
                            new android.graphics.pdf.PdfDocument.PageInfo.Builder(pw, ph, i + 1).create());
                    Canvas c = page.getCanvas();
                    c.scale(pw / pageW, ph / pageH);
                    if (pageLook) {
                        document.drawForExport(c, order[i], themePaper);
                    } else if (filePages[i] < 0) {
                        // A page only the app has still needs paper under the ink.
                        c.drawColor(0xFFFFFFFF);
                    }
                    Matrix m = new Matrix();
                    m.setTranslate(-bounds[i].left, -bounds[i].top);
                    RectF cull = new RectF(bounds[i]);
                    drawSceneWorld(c, /*includeOverlays*/ false, /*skipSelected*/ false,
                            m, 1f, cull, kit);
                    pdf.finishPage(page);
                    if (progress != null) {
                        final int drawn = i + 1;
                        EXPORT_MAIN.post(() -> progress.accept(drawn, count));
                    }
                }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                pdf.writeTo(out);
                result = new ExportLayer(out.toByteArray(), filePages, null);
            } catch (Throwable e) {
                android.util.Log.w("CodeCanvasView", "export layer failed", e);
                result = new ExportLayer(null, filePages,
                        e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                pdf.close();
            }
            final ExportLayer r = result;
            EXPORT_MAIN.post(() -> done.accept(r));
        }, "cc-export-layer");
        t.start();
    }

    public float[] getViewCenterWorld() {
        ensureInverse();
        worldTmp[0] = getWidth() * 0.5f;
        worldTmp[1] = getHeight() * 0.5f;
        inverse.mapPoints(worldTmp);
        return new float[]{worldTmp[0], worldTmp[1]};
    }

    /** True when everything selected is hidden from the presentation. */
    public boolean selectionPresentHidden() {
        if (!hasSelection()) return false;
        for (Stroke s : selectedStrokes) if (!s.presentHidden) return false;
        for (CanvasImage img : selectedImages) if (!img.presentHidden) return false;
        for (CanvasTextField tf : selectedTextFields) if (!tf.presentHidden) return false;
        return true;
    }

    /**
     * Hides the selection from the presentation slide, or — if all of it is hidden
     * already — shows it again. The tablet keeps showing it either way. One undo step.
     */
    public boolean togglePresentHidden() {
        if (!hasSelection()) return false;
        boolean hide = !selectionPresentHidden();
        recordUndoPoint();
        for (Stroke s : selectedStrokes) {
            s.presentHidden = hide;
            s.json = null;
        }
        for (CanvasImage img : selectedImages) img.presentHidden = hide;
        for (CanvasTextField tf : selectedTextFields) tf.presentHidden = hide;
        notifyContentChanged();  // the slide re-renders from this
        return hide;
    }

    /** True when the selection holds handwriting (strokes) or text that can be recoloured. */
    /** True when the selection holds handwriting. */
    public boolean selectionHasInk() {
        return !selectedStrokes.isEmpty();
    }

    public boolean selectionCanRecolor() {
        if (!selectedStrokes.isEmpty()) return true;
        for (CanvasTextField tf : selectedTextFields) {
            if (!tf.contentBlock) return true;
        }
        return false;
    }

    /**
     * Recolours the selected handwriting — and plain text — in place; one undo step.
     * The selection stays, so another colour can be tried straight away.
     */
    public boolean recolorSelection(int color, String colorName) {
        if (!selectionCanRecolor()) return false;
        recordUndoPoint();
        for (Stroke s : selectedStrokes) {
            s.color = color;
            s.colorName = colorName;
            s.json = null;   // saved form carries the colour
        }
        for (CanvasTextField tf : selectedTextFields) {
            if (tf.contentBlock) continue;
            tf.setStyle(tf.fontFamily, tf.typefaceStyle, tf.textSize, color);
            maybeRequestLatexRender(tf);
        }
        releaseSelDragBitmap();
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        return true;
    }

    // ---- Editing selected shapes afterwards: which shape, fill, line style ----------------

    private Stroke firstSelectedShape() {
        for (Stroke st : selectedStrokes) {
            if (st.brush == BRUSH_SHAPE) return st;
        }
        return null;
    }

    /** True when the selection holds shapes from the shape tool. */
    public boolean selectionHasShapes() {
        return firstSelectedShape() != null;
    }

    /** The first selected shape's kind, fill and line style ({@code {kind, fill, dash}}), or null. */
    public int[] selectionShapeLook() {
        Stroke st = firstSelectedShape();
        return st == null ? null : new int[]{st.shape, st.fill, st.dash};
    }

    /** Gives every selected shape this kind (-1 keeps it), fill and line style; one undo step. */
    private boolean restyleSelectedShapes(int kind, Integer fill, int dash) {
        if (!selectionHasShapes()) return false;
        recordUndoPoint();
        for (Stroke st : selectedStrokes) {
            if (st.brush != BRUSH_SHAPE) continue;
            if (kind >= 0) st.shape = ShapeLibrary.clamp(kind);
            if (fill != null) st.fill = fill;
            if (dash >= 0) st.dash = Math.max(0, Math.min(LINE_STYLE_COUNT - 1, dash));
            st.geom = null;
            st.json = null;
        }
        releaseSelDragBitmap();
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        return true;
    }

    public boolean setSelectionShapeKind(int kind) {
        return restyleSelectedShapes(kind, null, -1);
    }

    public boolean setSelectionShapeFill(int fill) {
        return restyleSelectedShapes(-1, fill, -1);
    }

    public boolean setSelectionShapeDash(int dash) {
        return restyleSelectedShapes(-1, null, dash);
    }

    // ---- Thickness of selected strokes and shape borders ---------------------------------

    /** Widths before the thickness slider moved, so every step scales from the original. */
    private java.util.IdentityHashMap<Stroke, float[]> thicknessBase;

    /** Strokes and shapes in the selection the thickness applies to (not tape). */
    private List<Stroke> thicknessTargets() {
        List<Stroke> out = new ArrayList<>();
        for (Stroke st : selectedStrokes) {
            if (st.brush != BRUSH_TAPE && !st.samples.isEmpty()) out.add(st);
        }
        return out;
    }

    /** True when the selection has handwriting or shapes whose thickness can change. */
    public boolean selectionHasThickness() {
        return !thicknessTargets().isEmpty();
    }

    /** The selection's typical line width (world units): the mean of its strokes' widths. */
    public float selectionThickness() {
        List<Stroke> t = thicknessTargets();
        if (t.isEmpty()) return 0f;
        float sum = 0f;
        for (Stroke st : t) sum += averageWidth(st.samples);
        return sum / t.size();
    }

    /** Starts a thickness change: one undo step, however long the slider is dragged. */
    public void beginThicknessEdit() {
        recordUndoPoint();
        thicknessBase = new java.util.IdentityHashMap<>();
        for (Stroke st : thicknessTargets()) {
            float[] w = new float[st.samples.size()];
            for (int i = 0; i < w.length; i++) w[i] = st.samples.get(i).width;
            thicknessBase.put(st, w);
        }
    }

    /**
     * Gives every selected stroke the line width {@code target} on average, keeping each
     * one's own pressure variation; a shape's border becomes exactly {@code target}.
     */
    public void setSelectionThickness(float target) {
        if (thicknessBase == null) beginThicknessEdit();
        float w = Math.max(0.3f, Math.min(48f, target));
        for (java.util.Map.Entry<Stroke, float[]> e : thicknessBase.entrySet()) {
            Stroke st = e.getKey();
            float[] base = e.getValue();
            if (base.length != st.samples.size()) continue;
            float mean = 0f;
            for (float b : base) mean += b;
            mean = base.length > 0 ? mean / base.length : 1f;
            float k = mean > 0.0001f ? w / mean : 1f;
            for (int i = 0; i < base.length; i++) st.samples.get(i).width = base[i] * k;
            st.recomputeBounds();
        }
        selFrameValid = false;
        recomputeSelectionFrame();
        releaseSelDragBitmap();
        invalidate();
    }

    public void endThicknessEdit() {
        if (thicknessBase == null) return;
        thicknessBase = null;
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        notifySelectionLayout();
    }

    /** True when the selection holds handwriting or images: what layers and flips apply to. */
    public boolean selectionHasInkOrImages() {
        return !selectedStrokes.isEmpty() || !selectedImages.isEmpty();
    }

    /**
     * Moves the selection to the top layer ({@code front}) or the bottom one. Images go
     * to the layer over the handwriting or the one under it, so handwriting written
     * later lands on top of an image sent to the back; handwriting and text move
     * within their own layer. One undo step. Ends the selection: while selected, items
     * are drawn over everything, which would hide the change.
     */
    public boolean moveSelectionToLayer(boolean front) {
        if (!hasSelection()) return false;
        recordUndoPoint();
        restackToEnd(inkStrokes, selectedStrokes, front);
        restackToEnd(textFields, selectedTextFields, front);
        for (CanvasImage img : selectedImages) img.behindInk = !front;
        restackToEnd(images, selectedImages, front);
        clearSelection();
        clearDeselectedPending();
        markSceneDirty();
        // Drawn now, not in the background: the deselected items would otherwise show
        // over everything until the redraw lands, in their old layer.
        if (document.isOpen()) rebuildSceneBackdropNow(backdropSkipSelected());
        invalidate();
        notifyContentChanged();
        return true;
    }

    /** Moves {@code moving} (kept in its present order) to the end of {@code all}, or the start. */
    private static <T> void restackToEnd(List<T> all, List<T> moving, boolean end) {
        if (moving.isEmpty()) return;
        Set<T> set = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        set.addAll(moving);
        List<T> picked = new ArrayList<>(moving.size());
        List<T> rest = new ArrayList<>(all.size());
        for (T t : all) (set.contains(t) ? picked : rest).add(t);
        all.clear();
        if (end) {
            all.addAll(rest);
            all.addAll(picked);
        } else {
            all.addAll(picked);
            all.addAll(rest);
        }
    }

    /**
     * Mirrors the selected handwriting and images across the middle of the selection,
     * left-right ({@code horizontal}) or top-bottom. Text boxes swap places with the
     * rest but their text still reads normally. One undo step.
     */
    public boolean flipSelection(boolean horizontal) {
        if (!selectionHasInkOrImages()) return false;
        RectF b = selectionBoundsWorld();
        if (b == null) return false;
        recordUndoPoint();
        float ax2 = b.left + b.right;
        float ay2 = b.top + b.bottom;
        for (Stroke st : selectedStrokes) {
            for (Sample p : st.samples) {
                if (horizontal) p.x = ax2 - p.x;
                else p.y = ay2 - p.y;
            }
            st.recomputeBounds();
        }
        for (CanvasImage img : selectedImages) {
            synchronized (sharedItemDrawLock) {
                if (horizontal) img.cx = ax2 - img.cx;
                else img.cy = ay2 - img.cy;
                // A placed artifact is a live page; it moves but cannot be mirrored.
                if (!img.isLive()) {
                    if (horizontal) img.flipX = !img.flipX;
                    else img.flipY = !img.flipY;
                    // A mirror turns a rotation the other way round.
                    img.rotationDeg = -img.rotationDeg;
                }
                img.markDirty();
            }
        }
        for (CanvasTextField tf : selectedTextFields) {
            if (horizontal) tf.cx = ax2 - tf.cx;
            else tf.cy = ay2 - tf.cy;
        }
        selFrameValid = false;
        recomputeSelectionFrame();
        releaseSelDragBitmap();
        markSceneDirty();
        invalidate();
        notifyContentChanged();
        notifySelectionLayout();
        return true;
    }

    // ---- Links and stickers -----------------------------------------------------------

    /** A link chip under the tap: tell the host where it points. */
    private boolean followLinkAt(float wx, float wy) {
        for (int i = textFields.size() - 1; i >= 0; i--) {
            CanvasTextField tf = textFields.get(i);
            if (!tf.isLink() || !tf.contains(wx, wy)) continue;
            if (listener != null) listener.onLinkTapped(tf.linkDoc != null ? tf.linkDoc : "", tf.linkPage);
            return true;
        }
        return false;
    }

    /**
     * The selection as a sticker: its handwriting, images and text boxes, moved so the
     * selection's top-left corner is the origin. Null without a selection.
     */
    public org.json.JSONObject selectionAsSticker() throws Exception {
        RectF b = selectionBoundsWorld();
        if (b == null || b.isEmpty()) return null;
        org.json.JSONObject o = new org.json.JSONObject();
        org.json.JSONArray strokes = new org.json.JSONArray();
        for (Stroke st : inkStrokes) {
            if (!selectedStrokes.contains(st)) continue;
            Stroke d = st.duplicate();
            d.translate(-b.left, -b.top);
            strokes.put(strokeToJson(d));
        }
        org.json.JSONArray imgs = new org.json.JSONArray();
        for (CanvasImage img : selectedImages) {
            if (img.isLive() || img.bitmap == null) continue;
            org.json.JSONObject j = img.toJson();
            j.put("cx", img.cx - b.left);
            j.put("cy", img.cy - b.top);
            imgs.put(j);
        }
        org.json.JSONArray texts = new org.json.JSONArray();
        for (CanvasTextField tf : selectedTextFields) {
            CanvasTextField d = tf.duplicate(-b.left, -b.top);
            texts.put(d.toJson());
        }
        o.put("strokes", strokes);
        o.put("images", imgs);
        o.put("texts", texts);
        o.put("w", b.width());
        o.put("h", b.height());
        return o;
    }

    /** A picture of the selection alone on a clear background, for the sticker library. */
    public Bitmap renderSelectionThumbnail(int maxPx) {
        RectF b = selectionBoundsWorld();
        if (b == null || b.isEmpty()) return null;
        float pad = Math.max(b.width(), b.height()) * 0.06f;
        RectF r = new RectF(b);
        r.inset(-pad, -pad);
        float scale = maxPx / Math.max(r.width(), r.height());
        int w = Math.max(1, Math.round(r.width() * scale));
        int h = Math.max(1, Math.round(r.height() * scale));
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.scale(scale, scale);
        c.translate(-r.left, -r.top);
        Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path scratch = new Path();
        for (Stroke st : inkStrokes) {
            if (selectedStrokes.contains(st)) drawStroke(c, st, ink, scratch);
        }
        for (CanvasImage img : selectedImages) {
            if (!img.isLive()) img.draw(c, imagePaint);
        }
        for (CanvasTextField tf : selectedTextFields) tf.draw(c, false);
        return bmp;
    }

    /** Places a sticker centred on a world point, selected so it can be moved straight away. */
    public void placeStickerAt(org.json.JSONObject sticker, float cx, float cy) throws Exception {
        if (sticker == null) return;
        float ox = cx - (float) sticker.optDouble("w", 0) * 0.5f;
        float oy = cy - (float) sticker.optDouble("h", 0) * 0.5f;
        recordUndoPoint();
        clearSelection();
        org.json.JSONArray strokes = sticker.optJSONArray("strokes");
        if (strokes != null) {
            for (int i = 0; i < strokes.length(); i++) {
                Stroke st = strokeFromJson(strokes.getJSONObject(i));
                st.translate(ox, oy);
                st.recomputeBounds();
                inkStrokes.add(st);
                selectedStrokes.add(st);
            }
        }
        org.json.JSONArray imgs = sticker.optJSONArray("images");
        if (imgs != null) {
            for (int i = 0; i < imgs.length(); i++) {
                CanvasImage img = CanvasImage.fromJson(imgs.getJSONObject(i));
                if (img == null) continue;
                img.setCenter(img.cx + ox, img.cy + oy);
                images.add(img);
                selectedImages.add(img);
            }
        }
        org.json.JSONArray texts = sticker.optJSONArray("texts");
        if (texts != null) {
            for (int i = 0; i < texts.length(); i++) {
                CanvasTextField tf = CanvasTextField.fromJson(texts.getJSONObject(i));
                tf.id = java.util.UUID.randomUUID().toString();
                tf.cx += ox;
                tf.cy += oy;
                textFields.add(tf);
                selectedTextFields.add(tf);
                maybeRequestLatexRender(tf);
            }
        }
        selFrameValid = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifySelectionChanged();
        notifySelectionLayout();
        notifyContentChanged();
        invalidate();
    }

    public boolean hasActiveSelection() {
        return hasSelection();
    }

    /** True while the user is moving/resizing/rotating the selection. */
    public boolean isSelectionGestureActive() {
        return selGesture != SelGesture.NONE;
    }

    /** Duplicate selected ink + images + text fields (offset). */
    public void copySelection() {
        float scale = viewScale();
        duplicateSelection(48f / scale, 48f / scale);
    }

    /**
     * Copies everything selected, (ox, oy) away from the original, as one undo step; the
     * copies become the selection. False when there was nothing that could be copied.
     */
    private boolean duplicateSelection(float ox, float oy) {
        if (!hasSelection()) return false;
        recordUndoPoint();

        List<Stroke> newStrokes = new ArrayList<>();
        List<CanvasImage> newImages = new ArrayList<>();
        List<CanvasTextField> newTextFields = new ArrayList<>();

        for (Stroke s : new ArrayList<>(selectedStrokes)) {
            Stroke dup = s.duplicate();
            dup.translate(ox, oy);
            inkStrokes.add(dup);
            newStrokes.add(dup);
        }

        for (CanvasImage img : new ArrayList<>(selectedImages)) {
            if (img.bitmap == null || img.bitmap.isRecycled()) continue;
            CanvasImage dup = new CanvasImage(img.bitmap, img.cx + ox, img.cy + oy, img.width, img.height);
            img.copyLookTo(dup);
            images.add(dup);
            newImages.add(dup);
        }

        for (CanvasTextField tf : new ArrayList<>(selectedTextFields)) {
            CanvasTextField dup = tf.duplicate(ox, oy);
            textFields.add(dup);
            newTextFields.add(dup);
        }

        if (newStrokes.isEmpty() && newImages.isEmpty() && newTextFields.isEmpty()) {
            dropNewestStep();
            historyChanged();
            return false;
        }

        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        selectedStrokes.addAll(newStrokes);
        selectedImages.addAll(newImages);
        selectedTextFields.addAll(newTextFields);
        // The copies sit (ox, oy) away from the originals: move the selection box with
        // them, keeping its rotation and size, instead of leaving it on the originals.
        if (selFrameValid) {
            selFramePivotX += ox;
            selFramePivotY += oy;
        } else {
            recomputeSelectionFrame();
        }
        markSceneDirty();
        notifyContentChanged();
        notifySelectionChanged();
        invalidate();
        return true;
    }

    // ---- Canvas clipboard: cut / copy / paste of handwriting (and anything else selected) ----

    private final List<Stroke> clipStrokes = new ArrayList<>();
    private final List<CanvasImage> clipImages = new ArrayList<>();
    private final List<CanvasTextField> clipTextFields = new ArrayList<>();
    private final RectF clipBounds = new RectF();

    public boolean hasCanvasClipboard() {
        return !clipStrokes.isEmpty() || !clipImages.isEmpty() || !clipTextFields.isEmpty();
    }

    /** Snapshot the selection into the canvas clipboard (independent copies). */
    public boolean copySelectionToClipboard() {
        if (!hasSelection()) return false;
        clipStrokes.clear();
        clipImages.clear();
        clipTextFields.clear();
        RectF union = null;
        for (Stroke s : selectedStrokes) {
            Stroke dup = s.duplicate();
            clipStrokes.add(dup);
            if (dup.bounds.isEmpty()) continue;
            if (union == null) union = new RectF(dup.bounds);
            else union.union(dup.bounds);
        }
        for (CanvasImage img : selectedImages) {
            if (img.bitmap == null || img.bitmap.isRecycled()) continue;
            CanvasImage dup = new CanvasImage(img.bitmap, img.cx, img.cy, img.width, img.height);
            img.copyLookTo(dup);
            clipImages.add(dup);
            RectF b = dup.bounds();
            if (union == null) union = new RectF(b);
            else union.union(b);
        }
        for (CanvasTextField tf : selectedTextFields) {
            CanvasTextField dup = tf.duplicate(0f, 0f);
            clipTextFields.add(dup);
            RectF b = dup.bounds();
            if (union == null) union = new RectF(b);
            else union.union(b);
        }
        if (union == null) clipBounds.setEmpty();
        else clipBounds.set(union);
        boolean copied = hasCanvasClipboard();
        if (copied && listener != null) listener.onCanvasCopied();
        return copied;
    }

    /**
     * A picture of what the canvas clipboard holds, on the page colour, so the copy can sit on
     * the system clipboard as an image too (the chat and other apps paste that).
     */
    public Bitmap renderCanvasClipboard(int maxPx) {
        if (!hasCanvasClipboard() || clipBounds.isEmpty()) return null;
        float pad = Math.max(clipBounds.width(), clipBounds.height()) * 0.06f;
        RectF r = new RectF(clipBounds);
        r.inset(-pad, -pad);
        float scale = Math.min(2f, maxPx / Math.max(r.width(), r.height()));
        int w = Math.max(1, Math.round(r.width() * scale));
        int h = Math.max(1, Math.round(r.height() * scale));
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(paperPaint.getColor() | 0xFF000000);
        c.scale(scale, scale);
        c.translate(-r.left, -r.top);
        Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path scratch = new Path();
        for (Stroke st : clipStrokes) drawStroke(c, st, ink, scratch);
        for (CanvasImage img : clipImages) {
            if (!img.isLive()) img.draw(c, imagePaint);
        }
        for (CanvasTextField tf : clipTextFields) tf.draw(c, false);
        return bmp;
    }

    /** Copy the selection to the canvas clipboard, then remove it (one undo step). */
    public boolean cutSelection() {
        if (!copySelectionToClipboard()) return false;
        deleteSelection();
        return true;
    }

    /**
     * Paste the canvas clipboard centered on a world point. The pasted items become the
     * selection so they can be moved straight away; the clipboard stays for repeat pastes.
     */
    public boolean pasteClipboardAt(float wx, float wy) {
        if (!hasCanvasClipboard()) return false;
        recordUndoPoint();
        float dx = clipBounds.isEmpty() ? 0f : wx - clipBounds.centerX();
        float dy = clipBounds.isEmpty() ? 0f : wy - clipBounds.centerY();
        clearSelection();
        for (Stroke s : clipStrokes) {
            Stroke dup = s.duplicate();
            dup.translate(dx, dy);
            inkStrokes.add(dup);
            selectedStrokes.add(dup);
        }
        for (CanvasImage img : clipImages) {
            if (img.bitmap == null || img.bitmap.isRecycled()) continue;
            CanvasImage dup = new CanvasImage(img.bitmap, img.cx + dx, img.cy + dy, img.width, img.height);
            img.copyLookTo(dup);
            images.add(dup);
            selectedImages.add(dup);
        }
        for (CanvasTextField tf : clipTextFields) {
            CanvasTextField dup = tf.duplicate(dx, dy);
            textFields.add(dup);
            selectedTextFields.add(dup);
        }
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        notifyContentChanged();
        notifySelectionChanged();
        invalidate();
        return true;
    }

    /**
     * Handwriting from an extension ({@link InkAppend}) laid out under the lowest ink of the
     * open document, in the pen colour in use, as one step of undo. Returns what was added,
     * {@code {page, strokes, pagesNeeded}} (page 1-based), or null when there was nothing to add.
     * The caller adds a page when {@code pagesNeeded} is more than the document has.
     */
    public org.json.JSONObject appendInk(org.json.JSONArray mm, float scale) throws Exception {
        return appendInk(mm, scale, false);
    }

    /** As above; {@code newPage}: at the top of a page added after the last one. */
    public org.json.JSONObject appendInk(org.json.JSONArray mm, float scale, boolean newPage) throws Exception {
        if (!document.isOpen() || isInkInProgress()) return null;
        float bottom = Float.NaN;
        for (Stroke s : inkStrokes) {
            if (s.bounds.isEmpty()) continue;
            if (Float.isNaN(bottom) || s.bounds.bottom > bottom) bottom = s.bounds.bottom;
        }
        InkAppend.Placed placed = InkAppend.place(mm, scale, document.pageWidth, document.pageHeight,
                document.pageCount, bottom, inkColor, inkName, newPage);
        if (placed == null) return null;
        recordUndoPoint();
        int added = 0;
        for (int i = 0; i < placed.strokes.length(); i++) {
            Stroke s = strokeFromJson(placed.strokes.getJSONObject(i));
            if (s == null) continue;
            inkStrokes.add(s);
            added++;
        }
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return new org.json.JSONObject().put("page", placed.page + 1).put("strokes", added)
                .put("pagesNeeded", placed.pagesNeeded);
    }

    /**
     * Adds stroke records already in page coordinates (as {@link InkAppend} makes them) to the
     * open document as one undo step: a smartpen's writing put where it was written on paper
     * ({@link NeoPen}). Returns how many were added; -1 while the user is writing (try later).
     */
    public int addPlacedInk(org.json.JSONArray strokes) throws Exception {
        if (!document.isOpen()) return 0;
        if (isInkInProgress()) return -1;
        if (strokes == null || strokes.length() == 0) return 0;
        recordUndoPoint();
        int added = 0;
        for (int i = 0; i < strokes.length(); i++) {
            Stroke s = strokeFromJson(strokes.getJSONObject(i));
            if (s == null) continue;
            inkStrokes.add(s);
            added++;
        }
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return added;
    }

    // ---- Professor mode: a guest's pen on the page -----------------------------------------

    /**
     * Drawn over the page on every frame (Professor mode's pen in motion and its pointer), in
     * screen space; {@code worldToScreen} maps page coordinates to the screen. Returns true
     * while it is still moving (another frame follows). Never drawn into captures.
     */
    public interface LiveLayer {
        boolean draw(Canvas canvas, Matrix worldToScreen);
    }

    private LiveLayer liveLayer;

    public void setLiveLayer(LiveLayer layer) {
        liveLayer = layer;
        invalidate();
    }

    private void drawLiveLayer(Canvas canvas) {
        LiveLayer l = liveLayer;
        if (l == null || softwareDraw) return;
        if (l.draw(canvas, viewMatrix)) postInvalidateOnAnimation();
    }

    /** Counts undo steps recorded, so a guest can tell whether someone else recorded one since. */
    private int undoStamp;

    public int undoStamp() {
        return undoStamp;
    }

    /**
     * Adds strokes another pen drew (Professor mode) to the open document: polylines in page
     * coordinates, one width and colour. Nothing that is there already is touched. With
     * {@code newStep} an undo step is recorded first. Returns the added strokes as handles for
     * {@link #removeGuestStrokes}, or null when the document is closed or the user is writing.
     */
    public List<Object> addGuestStrokes(List<float[]> polylines, float width, int color, String colorName,
                                        boolean newStep) {
        return addGuestStrokes(polylines, width, color, colorName, newStep, null);
    }

    /** As above; {@code guest} marks the strokes as that guest's (saved with them, see Stroke#guest). */
    public List<Object> addGuestStrokes(List<float[]> polylines, float width, int color, String colorName,
                                        boolean newStep, String guest) {
        if (!document.isOpen() || isInkInProgress() || polylines == null || polylines.isEmpty()) return null;
        if (newStep) recordUndoPoint();
        List<Object> handles = new ArrayList<>();
        for (float[] pl : polylines) {
            if (pl == null || pl.length < 2) continue;
            Stroke s = new Stroke(color, colorName);
            for (int i = 0; i + 1 < pl.length; i += 2) {
                if (!Float.isFinite(pl[i]) || !Float.isFinite(pl[i + 1])) continue;
                s.samples.add(new Sample(pl[i], pl[i + 1], width));
            }
            if (s.samples.isEmpty()) continue;
            if (s.samples.size() == 1) {
                Sample a = s.samples.get(0);
                s.samples.add(new Sample(a.x + 0.01f, a.y, width));
            }
            s.recomputeBounds();
            s.thin();
            s.guest = guest;
            inkStrokes.add(s);
            handles.add(s);
        }
        if (handles.isEmpty()) return handles;
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return handles;
    }

    /**
     * Takes away strokes {@link #addGuestStrokes} added (those still there; an undo may have
     * replaced them). Only those: no other ink is ever touched. One undo step when any go.
     */
    public int removeGuestStrokes(List<Object> handles) {
        if (handles == null || handles.isEmpty() || !document.isOpen() || isInkInProgress()) return 0;
        java.util.Set<Object> gone = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        gone.addAll(handles);
        boolean any = false;
        for (Stroke s : inkStrokes) {
            if (gone.contains(s)) {
                any = true;
                break;
            }
        }
        if (!any) return 0;
        recordUndoPoint();
        int removed = 0;
        for (int i = inkStrokes.size() - 1; i >= 0; i--) {
            Stroke s = inkStrokes.get(i);
            if (gone.contains(s)) {
                inkStrokes.remove(i);
                selectedStrokes.remove(s);
                removed++;
            }
        }
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return removed;
    }

    /**
     * Strokes of {@code guest} (see Stroke#guest) lying in {@code area} (page coordinates; null:
     * anywhere), of colour {@code colorName} (null: any), as handles for
     * {@link #removeGuestStrokes}. Never one of the user's.
     */
    public List<Object> guestStrokesIn(String guest, RectF area, String colorName) {
        List<Object> out = new ArrayList<>();
        if (guest == null || !document.isOpen()) return out;
        for (Stroke s : inkStrokes) {
            if (!guest.equals(s.guest)) continue;
            if (area != null && !RectF.intersects(area, s.bounds)) continue;
            if (colorName != null && !colorName.equals(s.colorName)) continue;
            out.add(s);
        }
        return out;
    }

    /** How many points of the user's own ink (not a guest's) lie in {@code area} (page coordinates). */
    public int userInkSamplesIn(RectF area) {
        int n = 0;
        if (area == null || !document.isOpen()) return 0;
        for (Stroke s : inkStrokes) {
            if (s.guest != null || !RectF.intersects(area, s.bounds)) continue;
            for (Sample p : s.samples) if (area.contains(p.x, p.y)) n++;
        }
        return n;
    }

    /** A stroke's look, copied: its points (x, y pairs, page coordinates), width and colour. */
    public static final class GuestInk {
        public final float[] points;
        public final float width;
        public final int color;

        GuestInk(float[] points, float width, int color) {
            this.points = points;
            this.width = width;
            this.color = color;
        }
    }

    /** Copies of the strokes behind {@code handles} that are still in the document (for a fade-out). */
    public List<GuestInk> inkCopies(List<Object> handles) {
        List<GuestInk> out = new ArrayList<>();
        if (handles == null || handles.isEmpty()) return out;
        java.util.Set<Object> want = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        want.addAll(handles);
        for (Stroke s : inkStrokes) {
            if (!want.contains(s) || s.samples.isEmpty()) continue;
            float[] pts = new float[s.samples.size() * 2];
            float w = 0;
            for (int i = 0; i < s.samples.size(); i++) {
                Sample p = s.samples.get(i);
                pts[2 * i] = p.x;
                pts[2 * i + 1] = p.y;
                w = Math.max(w, p.width);
            }
            out.add(new GuestInk(pts, w, s.color));
        }
        return out;
    }

    /** The bounds of the strokes behind {@code handles} still in the document, or null. */
    public RectF inkBounds(List<Object> handles) {
        RectF box = null;
        if (handles == null) return null;
        java.util.Set<Object> want = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        want.addAll(handles);
        for (Stroke s : inkStrokes) {
            if (!want.contains(s) || s.bounds.isEmpty()) continue;
            if (box == null) box = new RectF(s.bounds);
            else box.union(s.bounds);
        }
        return box;
    }

    /** The pen hovering over the canvas (view coordinates), or leaving it ({@code inside} false). */
    public interface PenHoverListener {
        void onPenHover(float x, float y, boolean inside);
    }

    private PenHoverListener penHoverListener;

    public void setPenHoverListener(PenHoverListener l) {
        penHoverListener = l;
    }

    /** The part of the page area on screen now, in page coordinates (null when nothing is open). */
    public RectF visiblePageArea() {
        if (!document.isOpen() || getWidth() <= 0 || getHeight() <= 0) return null;
        // screenToWorld hands back one shared array: copy each corner out of it.
        float[] a = screenToWorld(0, 0).clone(), b = screenToWorld(getWidth(), getHeight()).clone();
        RectF r = new RectF(Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1]));
        RectF last = document.pageBounds(document.pageCount - 1);
        RectF first = document.pageBounds(0);
        r.left = Math.max(r.left, first.left);
        r.right = Math.min(r.right, first.right);
        r.top = Math.max(r.top, first.top);
        r.bottom = Math.min(r.bottom, last.bottom);
        return r.width() > 1 && r.height() > 1 ? r : null;
    }

    /**
     * The lowest edge of anything on the page inside {@code area} (ink, pictures, text boxes,
     * in page coordinates), or NaN when the area is empty. The PDF's own content is not
     * counted: see {@link #pageHasFileContent}.
     */
    public float contentBottomIn(RectF area) {
        float bottom = Float.NaN;
        if (area == null) return bottom;
        for (Stroke s : inkStrokes) {
            if (RectF.intersects(area, s.bounds) && !(s.bounds.bottom <= bottom)) bottom = s.bounds.bottom;
        }
        for (CanvasImage img : images) {
            RectF b = img.bounds();
            if (RectF.intersects(area, b) && !(b.bottom <= bottom)) bottom = b.bottom;
        }
        for (CanvasTextField tf : textFields) {
            RectF b = tf.bounds();
            if (RectF.intersects(area, b) && !(b.bottom <= bottom)) bottom = b.bottom;
        }
        return bottom;
    }

    /** The bounds of every stroke, picture and text box that lies (partly) in {@code area}, page coordinates. */
    public List<RectF> contentBoundsIn(RectF area) {
        List<RectF> out = new ArrayList<>();
        if (area == null) return out;
        for (Stroke s : inkStrokes) {
            if (RectF.intersects(area, s.bounds)) out.add(new RectF(s.bounds));
        }
        for (CanvasImage img : images) {
            RectF b = img.bounds();
            if (RectF.intersects(area, b)) out.add(new RectF(b));
        }
        for (CanvasTextField tf : textFields) {
            RectF b = tf.bounds();
            if (RectF.intersects(area, b)) out.add(new RectF(b));
        }
        return out;
    }

    /** Whether document page {@code index} shows a page of the PDF (printed content), not blank paper. */
    public boolean pageHasFileContent(int index) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) return false;
        return document.filePageFor(index) >= 0 && !isBlankOwnedDocument();
    }

    /** Scrolls so page height {@code y} is at the top of the view (as far as the document lets it). */
    public void revealWorldY(float y) {
        if (!document.isOpen()) return;
        stopPanFling();
        camScrollY = y * camScale - documentRestPadPx();
        applyCamera();
        clampDocumentCamera();
        markMatrixDirty();
        markSceneDirty();
        invalidate();
    }

    /** Page {@code index}'s bounds in page coordinates. */
    public RectF documentPageBounds(int index) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) return null;
        return new RectF(document.pageBounds(index));
    }

    /**
     * Whether page {@code index} is blank paper: no ink, picture or text box on it, and no
     * page of the PDF behind it (an added page, or a page of the app's own blank notes).
     */
    public boolean isPageBlank(int index) {
        if (!document.isOpen() || index < 0 || index >= document.pageCount) return false;
        if (document.filePageFor(index) >= 0 && !isBlankOwnedDocument()) return false;
        RectF page = document.pageBounds(index);
        for (Stroke s : inkStrokes) if (RectF.intersects(page, s.bounds)) return false;
        for (CanvasImage img : images) if (RectF.intersects(page, img.bounds())) return false;
        for (CanvasTextField tf : textFields) if (RectF.intersects(page, tf.bounds())) return false;
        return true;
    }

    /** Delete currently selected ink / images / text fields. */
    public void deleteSelection() {
        if (!hasSelection()) return;
        recordUndoPoint();
        for (Stroke s : new ArrayList<>(selectedStrokes)) {
            inkStrokes.remove(s);
        }
        for (CanvasImage img : new ArrayList<>(selectedImages)) {
            images.remove(img);
        }
        for (CanvasTextField tf : new ArrayList<>(selectedTextFields)) {
            textFields.remove(tf);
        }
        clearSelection();
        markSceneDirty();
        notifyContentChanged();
    }

    private void notifySelectionChanged() {
        if (listener != null) listener.onSelectionChanged(hasSelection());
        notifySelectionLayout();
    }

    private void notifySelectionLayout() {
        if (listener != null) listener.onSelectionLayoutChanged();
    }

    /**
     * Screen-space top-center of the current selection / lasso region.
     * Returns null when nothing is selected.
     */
    public float[] getSelectionToolbarAnchorScreen() {
        RectF world = overlayBoundsWorld();
        if (world == null || world.isEmpty()) return null;
        float[] pts = {world.centerX(), world.top};
        viewMatrix.mapPoints(pts);
        return pts;
    }

    /** Finger tap selection for text fields and images (any tool). */
    private boolean tapSelectAt(float wx, float wy) {
        for (int i = textFields.size() - 1; i >= 0; i--) {
            CanvasTextField tf = textFields.get(i);
            if (tf.contains(wx, wy)) {
                selectOnlyTextField(tf);
                return true;
            }
        }
        // Shapes lie over images: the topmost shape under the finger, anywhere on it.
        Stroke shape = shapeAt(wx, wy, 12f / viewScale());
        if (shape != null) {
            selectOnlyStroke(shape);
            return true;
        }
        for (int i = images.size() - 1; i >= 0; i--) {
            CanvasImage img = images.get(i);
            if (img.contains(wx, wy)) {
                selectOnlyImage(img);
                return true;
            }
        }
        if (hasSelection() || hasLassoRegion()) {
            clearSelection();
            return true;
        }
        return false;
    }

    /** The topmost shape (shape tool) at a world point: inside it, or on its border. */
    private Stroke shapeAt(float wx, float wy, float r) {
        for (int i = inkStrokes.size() - 1; i >= 0; i--) {
            Stroke st = inkStrokes.get(i);
            if (st.brush != BRUSH_SHAPE || st.samples.size() < 3) continue;
            if (st.bounds.isEmpty() || !st.bounds.contains(wx, wy)) {
                float pad = r;
                if (wx < st.bounds.left - pad || wx > st.bounds.right + pad
                        || wy < st.bounds.top - pad || wy > st.bounds.bottom + pad) continue;
            }
            if (shapeTouches(st, wx, wy, r)) return st;
        }
        return null;
    }

    /** The shape's outline in world space, as drawn. */
    private static Path shapeWorldPath(Stroke s) {
        Matrix m = new Matrix();
        if (!shapeFrame(s, false, m)) return null;
        Path path = ShapeLibrary.unitPath(s.shape);
        path.transform(m);
        return path;
    }

    /** Points along a shape's outline (world space), about every {@code step} units. */
    private static float[] shapeOutlinePoints(Stroke s, float step) {
        Path path = shapeWorldPath(s);
        if (path == null) return new float[0];
        android.graphics.PathMeasure pm = new android.graphics.PathMeasure(path, false);
        float[] out = new float[128];
        int count = 0;
        float[] pos = new float[2];
        do {
            float len = pm.getLength();
            int n = Math.max(8, Math.min(400, (int) (len / Math.max(1f, step))));
            for (int i = 0; i <= n; i++) {
                if (!pm.getPosTan(len * i / n, pos, null)) continue;
                if (count + 2 > out.length) out = java.util.Arrays.copyOf(out, out.length * 2);
                out[count++] = pos[0];
                out[count++] = pos[1];
            }
        } while (pm.nextContour());
        return java.util.Arrays.copyOf(out, count);
    }

    /**
     * Whether a point is on a shape: inside a closed one (its real outline, not its box),
     * or within {@code r} plus half the border of its line.
     */
    private static boolean shapeTouches(Stroke s, float wx, float wy, float r) {
        float reach = r + (s.samples.isEmpty() ? 0f : s.samples.get(0).width * 0.5f);
        float[] pts = shapeOutlinePoints(s, Math.max(2f, reach * 0.5f));
        for (int i = 0; i + 1 < pts.length; i += 2) {
            float dx = pts[i] - wx, dy = pts[i + 1] - wy;
            if (dx * dx + dy * dy <= reach * reach) return true;
        }
        if (ShapeLibrary.isOpen(s.shape)) return false;
        Path path = shapeWorldPath(s);
        if (path == null) return false;
        RectF b = new RectF();
        path.computeBounds(b, true);
        if (!b.contains(wx, wy)) return false;
        // Region works in whole units: scale small shapes up so thin ones still count.
        float k = Math.max(1f, 256f / Math.max(1f, Math.min(b.width(), b.height())));
        Matrix up = new Matrix();
        up.setScale(k, k);
        path.transform(up);
        android.graphics.Region clip = new android.graphics.Region(
                (int) Math.floor(b.left * k) - 1, (int) Math.floor(b.top * k) - 1,
                (int) Math.ceil(b.right * k) + 1, (int) Math.ceil(b.bottom * k) + 1);
        android.graphics.Region region = new android.graphics.Region();
        region.setPath(path, clip);
        return region.contains(Math.round(wx * k), Math.round(wy * k));
    }

    /** Whether the lasso takes in any part of a shape's outline: touching it is enough. */
    private boolean lassoTouchesShape(Stroke s) {
        float[] pts = shapeOutlinePoints(s, 4f / Math.max(0.01f, viewScale()));
        for (int i = 0; i + 1 < pts.length; i += 2) {
            float x = pts[i], y = pts[i + 1];
            if (x < lassoRegionBounds.left || x > lassoRegionBounds.right
                    || y < lassoRegionBounds.top || y > lassoRegionBounds.bottom) continue;
            if (pointInPolygon(x, y, lassoPoints)) return true;
        }
        return false;
    }

    private void selectOnlyStroke(Stroke st) {
        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        clearLassoRegion();
        selectedStrokes.add(st);
        movingSelection = false;
        transformingSelection = false;
        selGesture = SelGesture.NONE;
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        invalidate();
        notifySelectionChanged();
    }

    private void selectOnlyTextField(CanvasTextField tf) {
        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        clearLassoRegion();
        selectedTextFields.add(tf);
        movingSelection = false;
        transformingSelection = false;
        selGesture = SelGesture.NONE;
        selOverlayActive = false;
        recomputeSelectionFrame();
        markSceneDirty();
        invalidate();
        notifySelectionChanged();
    }

    private void selectOnlyImage(CanvasImage img) {
        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        clearLassoRegion();
        selectedImages.add(img);
        movingSelection = false;
        transformingSelection = false;
        selGesture = SelGesture.NONE;
        selOverlayActive = false;
        selFrameValid = false;
        markSceneDirty();
        invalidate();
        notifySelectionChanged();
    }

    public void addImageBitmap(Bitmap bmp) {
        float[] center = screenToWorld(getWidth() * 0.5f, getHeight() * 0.5f);
        addImageBitmapAt(bmp, center[0], center[1]);
    }

    public void addImageBitmapAt(Bitmap bmp, float worldX, float worldY) {
        addImageBitmapAt(bmp, worldX, worldY, null);
    }

    public void addImageBitmapAt(Bitmap bmp, float worldX, float worldY, String sourcePath) {
        if (bmp == null || bmp.isRecycled()) return;
        CanvasImage existing = sourcePath != null ? findImageByPath(sourcePath) : null;
        if (existing != null) {
            existing.bitmap = bmp;
            existing.markDirty();
            markSceneDirty();
            invalidate();
            if (listener != null) listener.onContentChanged();
            return;
        }
        recordUndoPoint();
        float bw = bmp.getWidth();
        float bh = bmp.getHeight();
        float scale = 1f;
        float maxDim = Math.max(bw, bh);
        if (maxDim > MAX_PASTED_IMAGE_WORLD) scale = MAX_PASTED_IMAGE_WORLD / maxDim;
        float w = bw * scale;
        float h = bh * scale;
        CanvasImage img = new CanvasImage(bmp, worldX, worldY, w, h);
        if (sourcePath != null && !sourcePath.isEmpty()) {
            img.sourcePath = sourcePath;
            img.vizPath = sourcePath;
        }
        images.add(img);
        imagePasteArmed = false;
        clearSelection();
        selectedImages.add(images.get(images.size() - 1));
        markSceneDirty();
        invalidate();
        if (listener != null) listener.onContentChanged();
    }

    static String normalizeImagePath(String path) {
        if (path == null) return "";
        String p = path.trim().replace('\\', '/');
        if (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        if (p.startsWith(".artifacts/")) p = p.substring(".artifacts/".length());
        return p;
    }

    static String imageBasename(String path) {
        String n = normalizeImagePath(path);
        if (n.isEmpty()) return "";
        int slash = n.lastIndexOf('/');
        return slash >= 0 ? n.substring(slash + 1) : n;
    }

    static boolean imagePathsMatch(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        String na = normalizeImagePath(a);
        String nb = normalizeImagePath(b);
        if (na.equals(nb)) return true;
        String ba = imageBasename(a);
        String bb = imageBasename(b);
        return !ba.isEmpty() && ba.equalsIgnoreCase(bb);
    }

    private CanvasImage findImageByPath(String path) {
        if (path == null || path.isEmpty()) return null;
        for (CanvasImage img : images) {
            if (pathsEqualNormalized(path, img.vizPath) || pathsEqualNormalized(path, img.sourcePath)) {
                return img;
            }
        }
        return null;
    }

    private static boolean pathsEqualNormalized(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return a.equals(b) || normalizeImagePath(a).equals(normalizeImagePath(b));
    }

    /** Untracked image nearest to (ax, ay), or sole untracked image on canvas. */
    private CanvasImage findUntrackedImageNear(float ax, float ay) {
        CanvasImage best = null;
        float bestDist = Float.MAX_VALUE;
        int untracked = 0;
        CanvasImage only = null;
        for (CanvasImage img : images) {
            boolean hasPath = (img.vizPath != null && !img.vizPath.isEmpty())
                    || (img.sourcePath != null && !img.sourcePath.isEmpty());
            if (hasPath) continue;
            untracked++;
            only = img;
            if (!Float.isNaN(ax) && !Float.isNaN(ay)) {
                float dx = img.cx - ax;
                float dy = img.cy - ay;
                float d = dx * dx + dy * dy;
                if (d < bestDist) {
                    bestDist = d;
                    best = img;
                }
            }
        }
        if (best != null) return best;
        if (untracked == 1) return only;
        return null;
    }

    private void applyBitmapToImage(CanvasImage existing, Bitmap bmp, String path) {
        Bitmap old = existing.bitmap;
        existing.bitmap = bmp;
        // Keep user's size and rotation; only swap pixels (and path metadata).
        if (path != null && !path.isEmpty()) {
            existing.vizPath = path;
            existing.sourcePath = path;
        }
        existing.markDirty();
        if (old != null && old != bmp && !old.isRecycled()) {
            old.recycle();
        }
        markSceneDirty();
        invalidate();
        if (listener != null) listener.onContentChanged();
    }

    /** Place or refresh a workspace/agent image; keeps position when the file updates. */
    public void addOrUpdateVizImage(String path, Bitmap bmp) {
        addOrUpdateVizImage(path, bmp, Float.NaN, Float.NaN, true);
    }

    public void addOrUpdateVizImage(String path, Bitmap bmp, float anchorX, float anchorY) {
        addOrUpdateVizImage(path, bmp, anchorX, anchorY, true);
    }

    /**
     * @param allowCreate if false, only update an existing matched/untracked image
     * @return true if an image was updated or created
     */
    public boolean addOrUpdateVizImage(
            String path, Bitmap bmp, float anchorX, float anchorY, boolean allowCreate) {
        if (path == null || path.isEmpty() || bmp == null || bmp.isRecycled()) return false;

        CanvasImage byPath = findImageByPath(path);
        if (byPath != null) {
            applyBitmapToImage(byPath, bmp, path);
            return true;
        }
        CanvasImage untracked = findUntrackedImageNear(anchorX, anchorY);
        if (untracked != null) {
            applyBitmapToImage(untracked, bmp, path);
            return true;
        }

        if (!allowCreate) return false;
        recordUndoPoint();
        float bw = bmp.getWidth();
        float bh = bmp.getHeight();
        float scale = 1f;
        float maxDim = Math.max(bw, bh);
        if (maxDim > MAX_IMAGE_WORLD) scale = MAX_IMAGE_WORLD / maxDim;
        float w = bw * scale;
        float h = bh * scale;
        float cx;
        float cy;
        if (!Float.isNaN(anchorX) && !Float.isNaN(anchorY)) {
            cx = anchorX;
            cy = anchorY;
        } else {
            float[] center = nextVizPlacement(w, h);
            cx = center[0];
            cy = center[1];
        }
        CanvasImage img = new CanvasImage(bmp, cx, cy, w, h);
        img.vizPath = path;
        img.sourcePath = path;
        images.add(img);
        markSceneDirty();
        invalidate();
        if (listener != null) listener.onContentChanged();
        return true;
    }

    /** All workspace paths tied to canvas images (for refresh after script runs). */
    public List<String> getTrackedImagePaths() {
        List<String> out = new ArrayList<>();
        for (CanvasImage img : images) {
            if (img.vizPath != null && !img.vizPath.isEmpty()) out.add(img.vizPath);
            if (img.sourcePath != null && !img.sourcePath.isEmpty()
                    && !out.contains(img.sourcePath)) {
                out.add(img.sourcePath);
            }
        }
        return out;
    }

    private float[] nextVizPlacement(float width, float height) {
        float maxRight = -Float.MAX_VALUE;
        float minTop = Float.MAX_VALUE;
        float maxBottom = -Float.MAX_VALUE;
        for (CanvasImage img : images) {
            RectF b = img.bounds();
            maxRight = Math.max(maxRight, b.right);
            minTop = Math.min(minTop, b.top);
            maxBottom = Math.max(maxBottom, b.bottom);
        }
        if (maxRight <= -Float.MAX_VALUE) {
            return screenToWorld(getWidth() * 0.5f, getHeight() * 0.5f);
        }
        float cy = (minTop + maxBottom) * 0.5f;
        return new float[]{maxRight + PLACEMENT_GAP + width * 0.5f, cy};
    }

    public void setInk(int argb, String name) {
        inkColor = argb;
        inkName = name;
        currentTool = Tool.PENCIL;
        eraseMode = false;
        activeStroke = null;
        eraseX = eraseY = Float.NaN;
        invalidate();
    }

    public void setEraseMode(boolean erase) {
        eraseMode = erase;
        currentTool = erase ? Tool.ERASER : Tool.PENCIL;
        activeStroke = null;
        eraseX = eraseY = Float.NaN;
        invalidate();
    }

    public void setBaseThicknessPx(float px) {
        baseThicknessPx = Math.max(1f, Math.min(24f, px));
    }

    /** 0 = follow the app theme. */
    public int getPageBackground() {
        return document.paperOverride;
    }

    public String getPageStyle() {
        return document.pageStyle == null ? DocumentPages.STYLE_BLANK : document.pageStyle;
    }

    /** Page index at the centre of the viewport — what "this page" means. */
    public int getCurrentPageIndex() {
        if (!document.isOpen()) return 0;
        float[] c = getViewCenterWorld();
        return document.pageIndexAt(c[1]);
    }

    public int getPageBackgroundAt(int index) {
        return document.paperForPage(index);
    }

    public String getPageStyleAt(int index) {
        return document.styleForPage(index);
    }

    /** How far a page-look change reaches. */
    public enum PageLookScope { CURRENT, ALL, DEFAULT }

    public void applyPageLook(int argb, String style, PageLookScope scope) {
        applyPageLook(argb, style, getPageRuleScale(), scope);
    }

    /**
     * True when page styling may be offered for the open document: either the app
     * created it, or it already carries a look from before the app tracked that.
     */
    public boolean canStylePages() {
        return document.blankOwned || document.hasLook();
    }

    /** Ruling spacing of the page in view, as a multiple of the base step. */
    public float getPageRuleScale() {
        return document.ruleScaleForPage(getCurrentPageIndex());
    }

    public void applyPageLook(int argb, String style, float ruleScale, PageLookScope scope) {
        switch (scope) {
            case CURRENT:
                document.setPageLook(getCurrentPageIndex(), argb, style, ruleScale);
                break;
            case ALL:
                document.setAllPagesLook(argb, style, ruleScale);
                break;
            default:
                document.setDefaultLook(argb, style, ruleScale);
                break;
        }
        markSceneDirty();
        invalidate();
        notifyContentChanged();
    }

    /** Paper colour + ruling for this document's pages. */
    public void setPageBackground(int argb, String style) {
        applyPageLook(argb, style, PageLookScope.ALL);
    }

    public void applyCanvasBackground(int argb) {
        sceneBgColor = argb;
        markSceneDirty();
        invalidate();
    }

    /** Sync selection chrome, content blocks and canvas with the app theme. */
    public void applyAppTheme(ThemeConfig.AppTheme theme) {
        if (theme == null) theme = ThemeConfig.APP_THEMES[0];
        chromeAccent = theme.primary;
        chromeLight = theme.light;
        lassoPaint.setColor(theme.primary);
        lassoFillPaint.setColor((theme.primary & 0x00FFFFFF) | 0x1F000000);
        lassoClosePaint.setColor((theme.primary & 0x00FFFFFF) | 0xB3000000);
        selectionPaint.setColor(theme.primary);
        selectionFillPaint.setColor((theme.primary & 0x00FFFFFF) | 0x55000000);
        gimbalFillPaint.setColor(theme.primary);
        gimbalStrokePaint.setColor(theme.light ? 0xFFFFFFFF : theme.onSurface);
        // Two-tone ring. A single theme-coloured circle disappeared against a white
        // page on the dark themes, which is exactly where the eraser gets used.
        erasePreviewPaint.setColor(0xE6202024);
        eraseHaloPaint.setColor(0xB3FFFFFF);
        CanvasTextField.applyChromeTheme(theme);
        applyCanvasBackground(theme.canvasBg);
        // Follow the theme's code paper so dark appearances actually darken pages
        // (the old cream fallback left every dark theme looking like dawn paper).
        pagePaperColor = theme.code != null ? theme.code.paper
                : (theme.light ? 0xFFFAFAFA : 0xFF1A1A1E);
        lassoHaloPaint.setColor((pagePaperColor & 0x00FFFFFF) | 0xCC000000);
        applyConflictTheme(theme);
        document.applyTheme(theme.light);
        emptyHintPaint.setColor(theme.onSurfaceVariant);
        emptyHintPaint.setTextAlign(Paint.Align.CENTER);
        emptyHintPaint.setTextSize(16f);
        emptyButtonFill = theme.primaryContainer;
        emptyButtonIcon = theme.onPrimaryContainer;
        markSceneDirty();
        invalidate();
    }

    /**
     * Paper used when a page has no look chosen (0): the theme's for a document the
     * app made, the PDF's own white for an imported one.
     */
    public int getThemePaperColor() {
        return document.isOpen() ? document.defaultPaper(pagePaperColor) : pagePaperColor;
    }

    private void applySelectionStrokeColor() {
        selectionPaint.setColor(chromeAccent);
    }

    public void applyCodeStyle(ThemeConfig.CodeStyle style) {
        if (style == null) style = ThemeConfig.CODE_STYLES[0];
        currentCodeStyle = style;
        paperPaint.setColor(style.paper);
        gutterPaint.setColor(style.gutter);
        titlePaint.setColor(style.title);
        gridPaint.setColor(style.grid);
        markSceneDirty();
        invalidate();
    }

    public String getCodeStyleId() {
        return currentCodeStyle != null ? currentCodeStyle.id : "material";
    }

    private static String normalizePath(String path) {
        if (path == null) return "";
        String p = path.trim();
        while (p.startsWith("./")) p = p.substring(2);
        return p;
    }

    public float getBaseThicknessPx() {
        return baseThicknessPx;
    }

    public int getInkColor() {
        return inkColor;
    }

    public String getInkName() {
        return inkName;
    }

    /** Snapshot annotations + open document for persistence. */
    public org.json.JSONObject exportCanvasState() throws Exception {
        org.json.JSONObject root = new org.json.JSONObject();
        if (document.isOpen()) {
            root.put("documentPath", document.path);
            root.put("pageCount", document.pageCount);
            root.put("blankOwned", document.blankOwned);
            root.put("blankPrefix", document.blankPrefix);
            root.put("pageBg", document.paperOverride);
            root.put("plainPaper", document.plainImport);
            root.put("pageStyle", getPageStyle());
            root.put("pageRuleScale", document.ruleScale);
            root.put("pageLooks", document.looksToJson());
        }
        org.json.JSONArray strokesJson = new org.json.JSONArray();
        for (Stroke s : inkStrokes) {
            strokesJson.put(strokeToJson(s));
        }
        root.put("strokes", strokesJson);

        org.json.JSONArray imagesJson = new org.json.JSONArray();
        for (CanvasImage img : images) {
            if (img == null) continue;
            // A live element has no bitmap — its content is the artifact file. The
            // old bitmap-only guard dropped those on every save.
            boolean hasPixels = img.bitmap != null && !img.bitmap.isRecycled();
            if (hasPixels || img.isLive()) {
                imagesJson.put(img.toJson());
            }
        }
        root.put("images", imagesJson);

        org.json.JSONArray textFieldsJson = new org.json.JSONArray();
        for (CanvasTextField tf : textFields) textFieldsJson.put(tf.toJson());
        root.put("textFields", textFieldsJson);

        float[] m = new float[9];
        viewMatrix.getValues(m);
        org.json.JSONArray matrix = new org.json.JSONArray();
        for (float v : m) matrix.put(v);
        root.put("matrix", matrix);
        root.put("baseThicknessPx", baseThicknessPx);
        root.put("inkColor", inkColor);
        root.put("inkName", inkName);
        root.put("eraseMode", eraseMode);
        root.put("selectInk", selectInk);
        root.put("selectImages", selectImages);
        root.put("lassoSelectInk", lassoSelectInk);
        root.put("lassoSelectImages", lassoSelectImages);
        root.put("eraseSelectInk", eraseSelectInk);
        root.put("eraseSelectImages", eraseSelectImages);
        root.put("eraseSelectHighlighter", eraseSelectHighlighter);
        root.put("lassoSelectHighlighter", lassoSelectHighlighter);
        root.put("lassoSelectText", lassoSelectText);
        root.put("eraseSelectText", eraseSelectText);
        // Last, so a quick look at the end of the file finds it (SyncMerge.hasConflicts).
        writeSyncConflicts(root);
        return root;
    }

    /**
     * Puts an earlier version of the open document's handwriting, images and text boxes in
     * place of what is there now, as one undo step: Undo brings back what was replaced. The
     * view and the page looks stay; pages the version needs are added. Returns how many items
     * it brought.
     */
    public int restoreAnnotationsFrom(org.json.JSONObject slice) throws Exception {
        List<Stroke> strokes = new ArrayList<>();
        org.json.JSONArray sj = slice.optJSONArray("strokes");
        if (sj != null) {
            for (int i = 0; i < sj.length(); i++) {
                Stroke s = strokeFromJson(sj.getJSONObject(i));
                if (s != null) strokes.add(s);
            }
        }
        List<CanvasImage> imgs = new ArrayList<>();
        org.json.JSONArray ij = slice.optJSONArray("images");
        if (ij != null) {
            for (int i = 0; i < ij.length(); i++) {
                CanvasImage img = CanvasImage.fromJson(ij.getJSONObject(i));
                if (img != null) imgs.add(img);
            }
        }
        List<CanvasTextField> texts = new ArrayList<>();
        org.json.JSONArray tj = slice.optJSONArray("textFields");
        if (tj != null) {
            for (int i = 0; i < tj.length(); i++) {
                CanvasTextField tf = CanvasTextField.fromJson(tj.getJSONObject(i));
                if (tf != null && !isAgentPlacedId(tf.id)) texts.add(tf);
            }
        }
        // Everything is read before anything changes: a bad file leaves the page as it is.
        activeStroke = null;
        clearSelection();
        recordUndoPoint();
        inkStrokes.clear();
        inkStrokes.addAll(strokes);
        images.clear();
        images.addAll(imgs);
        textFields.clear();
        textFields.addAll(texts);
        for (CanvasTextField tf : textFields) maybeRequestLatexRender(tf);
        if (document.isOpen()) {
            int want = slice.optInt("pageCount", 0);
            while (want > document.pageCount) document.appendVirtualPage();
        }
        markSceneDirty();
        notifyContentChanged();
        invalidate();
        return strokes.size() + imgs.size() + texts.size();
    }

    /** Restore strokes, images, text fields and viewport. */
    /**
     * Document whose saved camera was just restored by importCanvasState, so the
     * openDocument that follows knows not to re-fit over it.
     */
    private String restoredViewPath = "";
    /** True once a saved camera has been restored, so first layout must not re-fit. */
    private boolean cameraRestored;

    private static boolean hasEntries(org.json.JSONObject root, String key) {
        org.json.JSONArray a = root.optJSONArray(key);
        return a != null && a.length() > 0;
    }

    /**
     * The strokes and images of a saved document, built off the UI thread by
     * {@link #prepareImport} for the {@link #importCanvasState} that reads those same arrays.
     * Building 37k strokes (unpacking their samples, thinning, bounds) took ~0.5 s of the UI
     * thread for lang.pdf, at every open.
     */
    private static final class PreparedImport {
        final org.json.JSONArray strokesJson;
        final org.json.JSONArray imagesJson;
        final List<Stroke> strokes;
        final List<CanvasImage> images;

        PreparedImport(org.json.JSONArray strokesJson, org.json.JSONArray imagesJson,
                       List<Stroke> strokes, List<CanvasImage> images) {
            this.strokesJson = strokesJson;
            this.imagesJson = imagesJson;
            this.strokes = strokes;
            this.images = images;
        }
    }

    private static final Object PREPARED_LOCK = new Object();
    /** At most one, for the document being opened; taken (or dropped) by the next import. */
    private static PreparedImport prepared;

    /**
     * Any thread: builds the strokes and images of {@code root}, a slice nothing else holds yet,
     * so the import that follows only takes them. Exactly what the import would build itself.
     */
    static void prepareImport(org.json.JSONObject root) {
        if (root == null) return;
        try {
            org.json.JSONArray strokesJson = root.optJSONArray("strokes");
            org.json.JSONArray imagesJson = root.optJSONArray("images");
            long perf = Perf.begin("ahead.strokes");
            List<Stroke> strokes = buildStrokesParallel(strokesJson);
            Perf.end("ahead.strokes", perf, strokes.size() + " strokes");
            perf = Perf.begin("ahead.images");
            List<CanvasImage> imgs = buildImagesParallel(imagesJson);
            Perf.end("ahead.images", perf, imgs.size() + " images");
            synchronized (PREPARED_LOCK) {
                prepared = new PreparedImport(strokesJson, imagesJson, strokes, imgs);
            }
        } catch (Throwable t) {
            // The import builds them itself.
        }
    }

    private static final java.util.concurrent.ExecutorService PREPARE_POOL = Pools.create("cc-prepare",
            Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1)));

    /** {@link #strokeFromJson} over the array in a few chunks at once, in the array's order. */
    private static List<Stroke> buildStrokesParallel(final org.json.JSONArray json) throws Exception {
        List<Stroke> out = new ArrayList<>();
        if (json == null) return out;
        final int n = json.length();
        int chunks = n < 2000 ? 1 : Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        if (chunks == 1) {
            for (int i = 0; i < n; i++) {
                Stroke s = strokeFromJson(json.getJSONObject(i));
                if (s != null) out.add(s);
            }
            return out;
        }
        List<java.util.concurrent.Future<List<Stroke>>> parts = new ArrayList<>();
        for (int c = 0; c < chunks; c++) {
            final int from = (int) ((long) n * c / chunks);
            final int to = (int) ((long) n * (c + 1) / chunks);
            parts.add(PREPARE_POOL.submit(() -> {
                List<Stroke> part = new ArrayList<>(to - from);
                for (int i = from; i < to; i++) {
                    Stroke s = strokeFromJson(json.getJSONObject(i));
                    if (s != null) part.add(s);
                }
                return part;
            }));
        }
        for (java.util.concurrent.Future<List<Stroke>> f : parts) out.addAll(f.get());
        return out;
    }

    /** {@link CanvasImage#fromJson} (decoding each picture) a few at once, in the array's order. */
    private static List<CanvasImage> buildImagesParallel(final org.json.JSONArray json) throws Exception {
        List<CanvasImage> out = new ArrayList<>();
        if (json == null) return out;
        List<java.util.concurrent.Future<CanvasImage>> parts = new ArrayList<>();
        for (int i = 0; i < json.length(); i++) {
            final org.json.JSONObject o = json.getJSONObject(i);
            parts.add(PREPARE_POOL.submit(() -> CanvasImage.fromJson(o)));
        }
        for (java.util.concurrent.Future<CanvasImage> f : parts) {
            CanvasImage img = f.get();
            if (img != null) out.add(img);
        }
        return out;
    }

    /**
     * The document switched away from last, kept whole: the slice that went into the store
     * and the canvas's own strokes and images it was written from. Switching back imports
     * that same slice, so these are handed over instead of parsing and building everything
     * again — lang.pdf's 28 MB of ink took ~0.5 s to read and ~0.2 s to rebuild each time.
     */
    private static final class ParkedDoc {
        final String path;
        final org.json.JSONObject slice;
        final PreparedImport objects;

        ParkedDoc(String path, org.json.JSONObject slice, PreparedImport objects) {
            this.path = path;
            this.slice = slice;
            this.objects = objects;
        }
    }

    /** The last documents switched away from, oldest first (two: going back and forth). */
    private final java.util.LinkedHashMap<String, ParkedDoc> parkedDocs = new java.util.LinkedHashMap<>();
    private static final int PARKED_DOCS = 2;

    /** UI thread, right after the open document was stashed into {@code slice}. */
    void parkForReturn(String path, org.json.JSONObject slice) {
        if (path == null || slice == null) return;
        parkedDocs.remove(path);
        org.json.JSONArray sj = slice.optJSONArray("strokes");
        org.json.JSONArray ij = slice.optJSONArray("images");
        List<CanvasImage> imgs = new ArrayList<>();
        for (CanvasImage img : images) {
            if (img == null) continue;
            boolean hasPixels = img.bitmap != null && !img.bitmap.isRecycled();
            if (hasPixels || img.isLive()) imgs.add(img);  // as exportCanvasState wrote them
        }
        // Only when the arrays are exactly these objects, one for one.
        if (sj == null || ij == null || sj.length() != inkStrokes.size() || ij.length() != imgs.size()) return;
        parkedDocs.put(path, new ParkedDoc(path, slice, new PreparedImport(sj, ij, new ArrayList<>(inkStrokes), imgs)));
        while (parkedDocs.size() > PARKED_DOCS) parkedDocs.remove(parkedDocs.keySet().iterator().next());
    }

    /** The paths whose slices are parked (the store keeps those in memory). */
    java.util.Set<String> parkedPaths() {
        return new java.util.HashSet<>(parkedDocs.keySet());
    }

    /** Before importing {@code slice}: when it is a parked one, its objects are used. */
    void adoptParked(String path, org.json.JSONObject slice) {
        ParkedDoc p = path != null ? parkedDocs.remove(path) : null;
        if (p == null || slice == null || p.slice != slice) return;
        synchronized (PREPARED_LOCK) {
            prepared = p.objects;
        }
    }

    boolean isParked(String path) {
        return path != null && parkedDocs.containsKey(path);
    }

    void dropParked() {
        parkedDocs.clear();
    }

    /** What {@link #prepareImport} built from these very arrays, or null; drops anything else. */
    private static PreparedImport takePrepared(org.json.JSONArray strokesJson, org.json.JSONArray imagesJson) {
        synchronized (PREPARED_LOCK) {
            PreparedImport p = prepared;
            prepared = null;
            if (p == null || p.strokesJson != strokesJson || p.imagesJson != imagesJson) return null;
            return p;
        }
    }

    public void importCanvasState(org.json.JSONObject root) throws Exception {
        document.paperOverride = root.optInt("pageBg", 0);
        // Saved before this default existed and already drawn on the theme's paper: keep
        // that look. Otherwise an imported PDF stays as uploaded.
        document.plainImport = root.has("plainPaper")
                ? root.optBoolean("plainPaper", true)
                : !(hasEntries(root, "strokes") || hasEntries(root, "images") || hasEntries(root, "textFields"));
        document.pageStyle = root.optString("pageStyle", DocumentPages.STYLE_BLANK);
        document.ruleScale = DocumentPages.clampRuleScale(
                (float) root.optDouble("pageRuleScale", 1.0));
        document.looksFromJson(root.optJSONObject("pageLooks"));
        // Sessions written before placed artifacts became images. Held aside because
        // the image list is cleared below, then appended once it has been rebuilt.
        List<CanvasImage> legacyLive = new ArrayList<>();
        org.json.JSONArray legacyWeb = root.optJSONArray("webBlocks");
        if (legacyWeb != null) {
            for (int i = 0; i < legacyWeb.length(); i++) {
                org.json.JSONObject o = legacyWeb.optJSONObject(i);
                if (o == null) continue;
                String lp = o.optString("path", "");
                if (lp.isEmpty()) continue;
                CanvasImage img = new CanvasImage(null,
                        (float) o.optDouble("cx", 0), (float) o.optDouble("cy", 0),
                        (float) o.optDouble("width", 226), (float) o.optDouble("height", 149));
                img.livePath = lp;
                legacyLive.add(img);
            }
        }
        inkStrokes.clear();
        images.clear();
        textFields.clear();
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        drawBaseline = null;
        eraseBaseline = null;
        gestureStartSnap = null;
        clearSelection();
        activeStroke = null;
        // Sessions saved when code lived on the canvas still carry "sheets" and
        // "scripts"; only the ink nested under a sheet is worth migrating.
        org.json.JSONArray sheetsJson = root.optJSONArray("sheets");
        if (sheetsJson != null) {
            for (int i = 0; i < sheetsJson.length(); i++) {
                org.json.JSONObject sj = sheetsJson.optJSONObject(i);
                if (sj == null) continue;
                org.json.JSONArray legacy = sj.optJSONArray("strokes");
                if (legacy == null) continue;
                for (int j = 0; j < legacy.length(); j++) {
                    Stroke s = strokeFromJson(legacy.getJSONObject(j));
                    if (s != null) inkStrokes.add(s);
                }
            }
        }
        org.json.JSONArray strokesJson = root.optJSONArray("strokes");
        org.json.JSONArray imagesJson = root.optJSONArray("images");
        PreparedImport ready = takePrepared(strokesJson, imagesJson);
        if (ready != null) {
            inkStrokes.addAll(ready.strokes);
        } else if (strokesJson != null) {
            for (int i = 0; i < strokesJson.length(); i++) {
                Stroke s = strokeFromJson(strokesJson.getJSONObject(i));
                if (s != null) inkStrokes.add(s);
            }
        }
        if (removeDuplicateStartDots()) post(this::notifyContentChanged);
        if (ready != null) {
            images.addAll(ready.images);
        } else if (imagesJson != null) {
            for (int i = 0; i < imagesJson.length(); i++) {
                CanvasImage img = CanvasImage.fromJson(imagesJson.getJSONObject(i));
                if (img != null) images.add(img);
            }
        }
        images.addAll(legacyLive);
        org.json.JSONArray textFieldsJson = root.optJSONArray("textFields");
        if (textFieldsJson != null) {
            for (int i = 0; i < textFieldsJson.length(); i++) {
                CanvasTextField tf = CanvasTextField.fromJson(textFieldsJson.getJSONObject(i));
                if (tf == null) continue;
                // Drop historical agent-placed notes (batch ids like ccmu8x…-1.0).
                if (isAgentPlacedId(tf.id)) continue;
                textFields.add(tf);
            }
        }
        org.json.JSONArray matrix = root.optJSONArray("matrix");
        if (matrix != null && matrix.length() == 9) {
            float[] m = new float[9];
            for (int i = 0; i < 9; i++) m[i] = (float) matrix.getDouble(i);
            viewMatrix.setValues(m);
            syncCameraFromMatrix();
            markMatrixDirty();
            restoredViewPath = root.optString("documentPath", "");
            cameraRestored = true;
        } else if (document.isOpen()) {
            fitDocumentInView();
        } else {
            camScale = 1f;
            camScrollX = -40f;
            camScrollY = -40f;
            applyCamera();
        }
        if (root.has("baseThicknessPx")) {
            baseThicknessPx = (float) root.optDouble("baseThicknessPx", baseThicknessPx);
        }
        if (root.has("inkColor")) inkColor = root.optInt("inkColor", inkColor);
        if (root.has("inkName")) inkName = root.optString("inkName", inkName);
        eraseMode = root.optBoolean("eraseMode", false);
        currentTool = eraseMode ? Tool.ERASER : Tool.PENCIL;
        selectInk = root.optBoolean("selectInk", true);
        selectImages = root.optBoolean("selectImages", true);
        lassoSelectInk = root.optBoolean("lassoSelectInk", selectInk);
        lassoSelectImages = root.optBoolean("lassoSelectImages", selectImages);
        eraseSelectInk = root.optBoolean("eraseSelectInk", selectInk);
        eraseSelectImages = root.optBoolean("eraseSelectImages", selectImages);
        eraseSelectHighlighter = root.optBoolean("eraseSelectHighlighter", eraseSelectInk);
        eraseSelectText = root.optBoolean("eraseSelectText", false);
        lassoSelectHighlighter = root.optBoolean("lassoSelectHighlighter", lassoSelectInk);
        lassoSelectText = root.optBoolean("lassoSelectText", true);
        markSceneDirty();
        readSyncConflicts(root);
        notifyContentChanged();
        invalidate();
        // LaTeX boxes are drawn from a rendered bitmap that is not saved: bring them back.
        post(this::refreshAllLatexTextFields);
    }

    // ---- Sync conflicts: the other device's version of a page beside this one ----------------

    /**
     * A page both devices changed (see SyncMerge). This device's version is on the page; the
     * other's sits {@link #conflictDx} to the right, drawn on a second copy of the page, and both
     * are ordinary content: anything can be moved between them with the usual tools until one of
     * the two pages is chosen. While any are open, page operations that would move pages wait.
     */
    static final class SyncConflict {
        final int page;
        final long mineTime, theirsTime;

        SyncConflict(int page, long mineTime, long theirsTime) {
            this.page = page;
            this.mineTime = mineTime;
            this.theirsTime = theirsTime;
        }
    }

    private final List<SyncConflict> syncConflicts = new ArrayList<>();
    private float conflictDx;
    /** UI thread: pages to settle appeared, or one was settled (or brought back). */
    public Runnable onSyncConflictsChanged;

    /** The last page settled, to bring back with Undo: what it removed and what it moved. */
    private static final class SettledConflict {
        int index;
        SyncConflict conflict;
        final List<Stroke> removedStrokes = new ArrayList<>(), movedStrokes = new ArrayList<>();
        final List<CanvasImage> removedImages = new ArrayList<>(), movedImages = new ArrayList<>();
        final List<CanvasTextField> removedTexts = new ArrayList<>(), movedTexts = new ArrayList<>();
        float moved;
    }

    private SettledConflict lastSettled;

    public boolean hasSyncConflicts() {
        return !syncConflicts.isEmpty();
    }

    public int syncConflictCount() {
        return syncConflicts.size();
    }

    /** The page (0-based) of conflict {@code i}. */
    public int syncConflictPage(int i) {
        return syncConflicts.get(i).page;
    }

    /** When each side last changed conflict {@code i}'s document: {this device, the other}. */
    public long[] syncConflictTimes(int i) {
        SyncConflict c = syncConflicts.get(i);
        return new long[]{c.mineTime, c.theirsTime};
    }

    public boolean canUndoSettledConflict() {
        return lastSettled != null;
    }

    private void readSyncConflicts(org.json.JSONObject root) {
        syncConflicts.clear();
        lastSettled = null;
        org.json.JSONObject c = root.optJSONObject(SyncMerge.CONFLICTS_KEY);
        org.json.JSONArray pages = c != null ? c.optJSONArray("pages") : null;
        conflictDx = c != null ? (float) c.optDouble("dx", 0) : 0f;
        if (pages != null && conflictDx > 0f) {
            for (int i = 0; i < pages.length(); i++) {
                org.json.JSONObject o = pages.optJSONObject(i);
                if (o == null) continue;
                syncConflicts.add(new SyncConflict(o.optInt("page", 0), o.optLong("mineTime", 0), o.optLong("theirsTime", 0)));
            }
        }
        syncConflictsChanged();
    }

    private void writeSyncConflicts(org.json.JSONObject root) throws Exception {
        if (syncConflicts.isEmpty()) return;
        org.json.JSONArray pages = new org.json.JSONArray();
        for (SyncConflict sc : syncConflicts) {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("page", sc.page);
            o.put("mineTime", sc.mineTime);
            o.put("theirsTime", sc.theirsTime);
            pages.put(o);
        }
        org.json.JSONObject c = new org.json.JSONObject();
        c.put("dx", conflictDx);
        c.put("pages", pages);
        root.put(SyncMerge.CONFLICTS_KEY, c);
    }

    private void clearSyncConflicts() {
        if (syncConflicts.isEmpty() && lastSettled == null) return;
        syncConflicts.clear();
        lastSettled = null;
        syncConflictsChanged();
    }

    private void syncConflictsChanged() {
        int[] pages = new int[syncConflicts.size()];
        for (int i = 0; i < pages.length; i++) pages[i] = syncConflicts.get(i).page;
        document.setMirrorPages(pages, conflictDx);
        markSceneDirty();
        invalidate();
        if (onSyncConflictsChanged != null) post(onSyncConflictsChanged);
    }

    /** Shows conflict {@code i}: both versions of the page side by side, filling the width. */
    public void focusSyncConflict(int i) {
        if (i < 0 || i >= syncConflicts.size() || !document.isOpen()) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float margin = documentRestPadPx();
        float width = conflictDx + document.pageWidth;
        float scale = Math.min((w - 2f * margin) / width, (h - 2f * margin) / document.pageHeight);
        camScale = Math.max(0.15f, Math.min(3f, scale));
        float contentW = width * camScale;
        camScrollX = contentW <= w ? -(w - contentW) * 0.5f : 0f;
        RectF page = document.pageBounds(syncConflicts.get(i).page);
        camScrollY = page.top * camScale - Math.max(margin, (h - document.pageHeight * camScale) * 0.5f);
        applyCamera();
        markSceneDirty();
    }

    /**
     * Settles conflict {@code i}: what is in the chosen column now becomes the page (whatever was
     * moved across with it included) and the other column's content goes. Undo history is
     * cleared, as for other page changes; {@link #undoSettledConflict} brings it back once.
     */
    public void settleSyncConflict(int i, boolean keepOther) {
        if (i < 0 || i >= syncConflicts.size()) return;
        clearSelection();
        SyncConflict sc = syncConflicts.get(i);
        RectF page = document.pageBounds(sc.page);
        float top = page.top - DocumentPages.PAGE_GAP * 0.5f;
        float bottom = page.bottom + DocumentPages.PAGE_GAP * 0.5f;
        float split = document.pageWidth + SyncMerge.CONFLICT_GAP * 0.5f;
        SettledConflict undo = new SettledConflict();
        undo.index = i;
        undo.conflict = sc;
        undo.moved = keepOther ? -conflictDx : 0f;
        for (int k = inkStrokes.size() - 1; k >= 0; k--) {
            Stroke st = inkStrokes.get(k);
            if (st.bounds.isEmpty()) st.recomputeBounds();
            if (st.bounds.isEmpty()) continue;
            float cy = st.bounds.centerY();
            if (cy < top || cy >= bottom) continue;
            boolean right = st.bounds.centerX() > split;
            if (right != keepOther) {
                inkStrokes.remove(k);
                undo.removedStrokes.add(st);
            } else if (keepOther) {
                st.translate(-conflictDx, 0f);
                undo.movedStrokes.add(st);
            }
        }
        for (int k = images.size() - 1; k >= 0; k--) {
            CanvasImage img = images.get(k);
            if (img.cy < top || img.cy >= bottom) continue;
            boolean right = img.cx > split;
            if (right != keepOther) {
                images.remove(k);
                undo.removedImages.add(img);
            } else if (keepOther) {
                img.setCenter(img.cx - conflictDx, img.cy);
                undo.movedImages.add(img);
            }
        }
        for (int k = textFields.size() - 1; k >= 0; k--) {
            CanvasTextField tf = textFields.get(k);
            if (tf.cy < top || tf.cy >= bottom) continue;
            boolean right = tf.cx > split;
            if (right != keepOther) {
                textFields.remove(k);
                undo.removedTexts.add(tf);
            } else if (keepOther) {
                tf.cx -= conflictDx;
                undo.movedTexts.add(tf);
            }
        }
        syncConflicts.remove(i);
        lastSettled = undo;
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        syncConflictsChanged();
        notifyContentChanged();
    }

    /** Brings back the page last settled, both versions side by side again. */
    public void undoSettledConflict() {
        SettledConflict u = lastSettled;
        if (u == null) return;
        lastSettled = null;
        clearSelection();
        for (Stroke st : u.movedStrokes) st.translate(-u.moved, 0f);
        for (CanvasImage img : u.movedImages) img.setCenter(img.cx - u.moved, img.cy);
        for (CanvasTextField tf : u.movedTexts) tf.cx -= u.moved;
        inkStrokes.addAll(u.removedStrokes);
        images.addAll(u.removedImages);
        textFields.addAll(u.removedTexts);
        syncConflicts.add(Math.min(u.index, syncConflicts.size()), u.conflict);
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        syncConflictsChanged();
        notifyContentChanged();
    }

    /**
     * Settles conflict {@code i} keeping both versions: this device's stays the page and the
     * other device's becomes a new page right below it, on a copy of the same page; everything
     * further down moves one page down. This moves only what the app draws; the PDF gets its
     * extra page from the caller ({@link PageOrganizerDialog#rewritePages}), with the order
     * {@link #keepBothPageOrder} gives. No Undo: the page added can be deleted like any other.
     */
    public void settleSyncConflictKeepingBoth(int i) {
        if (i < 0 || i >= syncConflicts.size() || !document.isOpen()) return;
        clearSelection();
        SyncConflict sc = syncConflicts.get(i);
        int[] order = keepBothPageOrder(i);
        RectF page = document.pageBounds(sc.page);
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        float top = page.top - DocumentPages.PAGE_GAP * 0.5f;
        float bottom = page.bottom + DocumentPages.PAGE_GAP * 0.5f;
        float split = document.pageWidth + SyncMerge.CONFLICT_GAP * 0.5f;
        // Items belong to the page their middle is on, as when a conflict is settled: below the
        // page, everything moves a page down; the other column of this page moves under it.
        for (Stroke st : inkStrokes) {
            if (st.bounds.isEmpty()) st.recomputeBounds();
            if (st.bounds.isEmpty()) continue;
            float cy = st.bounds.centerY();
            if (cy >= bottom) st.translate(0f, stride);
            else if (cy >= top && st.bounds.centerX() > split) st.translate(-conflictDx, stride);
        }
        for (CanvasImage img : images) {
            if (img.cy >= bottom) img.setCenter(img.cx, img.cy + stride);
            else if (img.cy >= top && img.cx > split) img.setCenter(img.cx - conflictDx, img.cy + stride);
        }
        for (CanvasTextField tf : textFields) {
            if (tf.cy >= bottom) {
                tf.cy += stride;
            } else if (tf.cy >= top && tf.cx > split) {
                tf.cx -= conflictDx;
                tf.cy += stride;
            }
        }
        syncConflicts.remove(i);
        // Conflicts further down are a page further down now.
        for (int k = 0; k < syncConflicts.size(); k++) {
            SyncConflict o = syncConflicts.get(k);
            if (o.page > sc.page) syncConflicts.set(k, new SyncConflict(o.page + 1, o.mineTime, o.theirsTime));
        }
        document.remapPageLooks(order);
        lastSettled = null;
        undoStack.clear();
        redoStack.clear();
        historyChanged();
        syncConflictsChanged();
        notifyContentChanged();
    }

    /** The page order keeping both versions of conflict {@code i} makes: its page twice. */
    public int[] keepBothPageOrder(int i) {
        int p = syncConflicts.get(i).page;
        int n = document.pageCount;
        int[] order = new int[n + 1];
        for (int j = 0, src = 0; j <= n; j++) order[j] = j == p + 1 ? p : src++;
        return order;
    }

    private final Paint conflictFrame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint conflictChip = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint conflictText = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * The two versions' colours, from the app theme (see {@link #applyAppTheme}): this device's in
     * the theme's accent, the other device's in its tonal accent container. The conflict card's
     * buttons use the same pair. {@code On} is the text drawn on each.
     */
    private int conflictMine = 0xFF3B5BDB, conflictMineOn = 0xFFFFFFFF;
    private int conflictTheirs = 0xFFDBE4FF, conflictTheirsOn = 0xFF1A2C80;
    /** The other device's frame: its container colour, or its on-colour where that is too pale to see. */
    private int conflictTheirsFrame = 0xFF1A2C80;

    private void applyConflictTheme(ThemeConfig.AppTheme theme) {
        conflictMine = theme.primary | 0xFF000000;
        conflictMineOn = readableOn(conflictMine);
        conflictTheirs = theme.primaryContainer | 0xFF000000;
        conflictTheirsOn = theme.onPrimaryContainer | 0xFF000000;
        conflictTheirsFrame = contrast(conflictTheirs, pagePaperColor) >= 1.6
                ? conflictTheirs : conflictTheirsOn;
    }

    /** Black-ish or white text for a fill, whichever reads better. */
    static int readableOn(int fill) {
        return contrast(fill, 0xFFFFFFFF) >= contrast(fill, 0xFF121212) ? 0xFFFFFFFF : 0xFF121212;
    }

    /** WCAG contrast ratio of two opaque colours. */
    static double contrast(int a, int b) {
        double la = luminance(a), lb = luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }

    private static double luminance(int c) {
        double r = channel((c >> 16) & 0xFF), g = channel((c >> 8) & 0xFF), b = channel(c & 0xFF);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double channel(int v) {
        double x = v / 255.0;
        return x <= 0.03928 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4);
    }

    // ---- Page number, shown while the page scrolls ----------------------------------------

    /** How long the page number stays after the last camera move, then how long it fades. */
    private static final long PAGE_BADGE_HOLD_MS = 900L;
    private static final long PAGE_BADGE_FADE_MS = 350L;
    /** When the camera last moved (uptime ms); 0 while the badge is hidden. */
    private long pageBadgeMovedAt;
    private float pageBadgeLastY = Float.NaN, pageBadgeLastScale = Float.NaN;
    private String pageBadgeDoc;
    private final Paint pageBadgeText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pageBadgeBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pageBadgeRect = new RectF();
    private final Runnable pageBadgeFade = this::postInvalidateOnAnimation;
    /** On a phone the tools button sits in the bottom right corner: the number goes left. */
    private boolean pageBadgeLeft;

    void setPageBadgeLeft(boolean left) {
        if (pageBadgeLeft == left) return;
        pageBadgeLeft = left;
        if (pageBadgeMovedAt != 0L) postInvalidateOnAnimation();
    }

    /** The camera moved: show the page number, unless this is a document just opening. */
    private void notePageBadgeCamera() {
        if (!document.isOpen() || document.pageCount < 2) return;
        if (camScrollY == pageBadgeLastY && camScale == pageBadgeLastScale) return;
        boolean fresh = !document.path.equals(pageBadgeDoc) || Float.isNaN(pageBadgeLastY);
        pageBadgeDoc = document.path;
        pageBadgeLastY = camScrollY;
        pageBadgeLastScale = camScale;
        if (fresh) return;
        pageBadgeMovedAt = android.os.SystemClock.uptimeMillis();
        removeCallbacks(pageBadgeFade);
        postDelayed(pageBadgeFade, PAGE_BADGE_HOLD_MS);
    }

    /**
     * "3 / 12", small and quiet in the bottom right corner (bottom left on a phone, clear of the
     * tools button); fades once the scrolling stops.
     */
    private void drawPageBadge(Canvas canvas) {
        if (pageBadgeMovedAt == 0L || !document.isOpen() || document.pageCount < 2) return;
        long age = android.os.SystemClock.uptimeMillis() - pageBadgeMovedAt;
        float alpha = 1f;
        if (age > PAGE_BADGE_HOLD_MS) {
            alpha = 1f - (age - PAGE_BADGE_HOLD_MS) / (float) PAGE_BADGE_FADE_MS;
            if (alpha <= 0f) {
                pageBadgeMovedAt = 0L;
                return;
            }
            postInvalidateOnAnimation();
        }
        float d = getResources().getDisplayMetrics().density;
        int page = Math.max(1, Math.min(document.pageCount, currentPageIndex() + 1));
        String label = page + " / " + document.pageCount;
        pageBadgeText.setTextSize(11f * getResources().getDisplayMetrics().scaledDensity);
        pageBadgeText.setTypeface(Typeface.DEFAULT);
        pageBadgeText.setTextAlign(Paint.Align.CENTER);
        pageBadgeText.setColor(0xFFFFFFFF);
        pageBadgeText.setAlpha(Math.round(220 * alpha));
        pageBadgeBg.setColor(0xFF202124);
        pageBadgeBg.setAlpha(Math.round(110 * alpha));
        float tw = pageBadgeText.measureText(label);
        float hw = tw * 0.5f + 7f * d;
        float hh = 10f * d;
        float cx = pageBadgeLeft ? 14f * d + hw : getWidth() - 14f * d - hw;
        float cy = getHeight() - 14f * d - hh;
        pageBadgeRect.set(cx - hw, cy - hh, cx + hw, cy + hh);
        canvas.drawRoundRect(pageBadgeRect, hh, hh, pageBadgeBg);
        Paint.FontMetrics fm = pageBadgeText.getFontMetrics();
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) * 0.5f, pageBadgeText);
    }

    /** A coloured frame and a heading on each version: which device it is from, and when. */
    private void drawSyncConflictOverlay(Canvas canvas) {
        if (syncConflicts.isEmpty() || !document.isOpen()) return;
        float dp = getResources().getDisplayMetrics().density;
        conflictFrame.setStyle(Paint.Style.STROKE);
        conflictFrame.setStrokeWidth(2.5f * dp);
        conflictText.setTextSize(13f * dp);
        conflictText.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        RectF r = new RectF();
        for (SyncConflict sc : syncConflicts) {
            for (int side = 0; side < 2; side++) {
                r.set(document.pageBounds(sc.page));
                if (side == 1) r.offset(conflictDx, 0f);
                viewMatrix.mapRect(r);
                if (r.bottom < 0 || r.top > getHeight() || r.right < 0 || r.left > getWidth()) continue;
                int color = side == 0 ? conflictMine : conflictTheirs;
                conflictFrame.setColor(side == 0 ? conflictMine : conflictTheirsFrame);
                float pad = 3f * dp;
                canvas.drawRoundRect(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad, 6f * dp, 6f * dp, conflictFrame);
                String label = (side == 0 ? "This device" : "Other device") + " · "
                        + conflictTime(side == 0 ? sc.mineTime : sc.theirsTime);
                float tw = conflictText.measureText(label);
                float chipH = 26f * dp;
                float x = r.left + 10f * dp;
                // The heading stays in view while the page scrolls by.
                float y = Math.min(Math.max(r.top + 10f * dp, 10f * dp), r.bottom - chipH - 10f * dp);
                conflictChip.setColor(color);
                canvas.drawRoundRect(x, y, x + tw + 22f * dp, y + chipH, chipH / 2f, chipH / 2f, conflictChip);
                conflictText.setColor(side == 0 ? conflictMineOn : conflictTheirsOn);
                canvas.drawText(label, x + 11f * dp, y + chipH / 2f + conflictText.getTextSize() * 0.35f, conflictText);
            }
        }
    }

    private static String conflictTime(long ms) {
        if (ms <= 0) return "earlier";
        java.util.Calendar then = java.util.Calendar.getInstance();
        then.setTimeInMillis(ms);
        java.util.Calendar now = java.util.Calendar.getInstance();
        java.text.DateFormat time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT);
        boolean today = then.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && then.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        if (today) return time.format(then.getTime());
        return java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(then.getTime())
                + " " + time.format(then.getTime());
    }

    private static org.json.JSONObject strokeToJson(Stroke s) throws Exception {
        if (s.json != null) return s.json;
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("color", s.color);
        o.put("colorName", s.colorName);
        o.put("packed", packSamples(s.samples));
        if (s.brush != BRUSH_INK) o.put("brush", BRUSH_KEYS[s.brush]);
        if (s.presentHidden) o.put("presentHidden", true);
        putStrokeExtras(s, o);
        s.json = o;
        return o;
    }

    /** What tape and shapes carry beyond the samples: the shape, its fill, a lifted tape. */
    private static void putStrokeExtras(Stroke s, org.json.JSONObject o) throws Exception {
        if (s.brush == BRUSH_SHAPE) {
            o.put("shape", s.shape);
            if (s.fill != 0) o.put("fill", s.fill);
        }
        if (s.brush == BRUSH_TAPE && s.revealed) o.put("revealed", true);
        if (s.dash != LINE_SOLID) o.put("dash", s.dash);
        if (s.thinned) o.put("thin", 1);
        if (s.guest != null) o.put("guest", s.guest);
    }

    private static void readStrokeExtras(Stroke s, org.json.JSONObject o) {
        s.shape = ShapeLibrary.clamp(o.optInt("shape", 0));
        s.fill = o.optInt("fill", 0);
        s.revealed = o.optBoolean("revealed", false);
        s.dash = Math.max(0, Math.min(LINE_STYLE_COUNT - 1, o.optInt("dash", LINE_SOLID)));
        s.thinned = o.optInt("thin", 0) == 1;
        String guest = o.optString("guest", "");
        s.guest = guest.isEmpty() ? null : guest;
    }

    /**
     * A stroke's samples as base64 of little-endian float32 x, y, width triples.
     *
     * <p>They used to be saved as {@code [[x,y,w],...]}: a JSONArray and three boxed
     * Doubles per sample, ~130 bytes each on the heap, held for every stroke of every
     * document and parsed back the same way. Heavily inked sessions ran the 512MB heap
     * out on load and on save. Packed, a sample is 16 characters of one string.
     */
    static String packSamples(List<Sample> samples) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(samples.size() * 12)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (Sample p : samples) {
            buf.putFloat(p.x);
            buf.putFloat(p.y);
            buf.putFloat(p.width);
        }
        return android.util.Base64.encodeToString(buf.array(), android.util.Base64.NO_WRAP);
    }

    static void unpackSamples(String packed, List<Sample> out) {
        byte[] raw = android.util.Base64.decode(packed, android.util.Base64.NO_WRAP);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        while (buf.remaining() >= 12) {
            float x = buf.getFloat(), y = buf.getFloat(), w = buf.getFloat();
            if (Float.isNaN(x) || Float.isNaN(y)) continue;
            out.add(new Sample(x, y, Float.isNaN(w) || w <= 0f ? 4f : w));
        }
    }

    /**
     * Drops the stray one-point strokes an earlier build left under the start of real
     * strokes (see the cancelled-touch note in the ink handler): a single sample that is
     * exactly the first sample of the stroke right after it, same colour and brush. Two
     * separate touches never land on identical coordinates, so real dots are safe.
     *
     * @return true when something was removed
     */
    private boolean removeDuplicateStartDots() {
        boolean removed = false;
        for (int i = inkStrokes.size() - 2; i >= 0; i--) {
            Stroke dot = inkStrokes.get(i);
            Stroke next = inkStrokes.get(i + 1);
            if (dot.samples.size() != 1 || next.samples.size() < 2) continue;
            if (dot.color != next.color || dot.brush != next.brush) continue;
            Sample a = dot.samples.get(0);
            Sample b = next.samples.get(0);
            if (Math.abs(a.x - b.x) > 1e-3f || Math.abs(a.y - b.y) > 1e-3f) continue;
            inkStrokes.remove(i);
            removed = true;
        }
        return removed;
    }

    private static Stroke strokeFromJson(org.json.JSONObject o) throws Exception {
        Stroke s = new Stroke(o.optInt("color", 0xFF4C8DFF), o.optString("colorName", "blue"));
        s.brush = brushFromKey(o.optString("brush", ""));
        s.presentHidden = o.optBoolean("presentHidden", false);
        readStrokeExtras(s, o);
        // Glow strokes from before there were several effect brushes.
        if (s.brush == BRUSH_INK && o.optBoolean("glow", false)) s.brush = BRUSH_GLOW;
        String packed = o.optString("packed", "");
        org.json.JSONArray samples = packed.isEmpty() ? o.optJSONArray("samples") : null;
        if (!packed.isEmpty()) {
            unpackSamples(packed, s.samples);
        } else if (samples != null) {
            for (int i = 0; i < samples.length(); i++) {
                org.json.JSONArray pt = samples.getJSONArray(i);
                float x = (float) pt.getDouble(0);
                float y = (float) pt.getDouble(1);
                float w = pt.length() > 2 ? (float) pt.getDouble(2) : 4f;
                s.samples.add(new Sample(x, y, w));
            }
        }
        s.recomputeBounds();
        s.thin();
        if (s.samples.isEmpty()) return null;
        // Kept as read when it says exactly what the stroke now holds (nothing thinned away,
        // no older fields): the first save after opening a document re-packed every stroke of it
        // on the UI thread otherwise. The object is never changed in place (see Stroke#json).
        if (!packed.isEmpty() && s.thinned == (o.optInt("thin", 0) == 1) && !o.has("glow")) s.json = o;
        return s;
    }

    public void undoStroke() {
        undo();
    }

    /** Steps {@link #undo} can still take. */
    public int undoDepth() {
        dropEmptySteps();
        return undoStack.size();
    }

    /** Steps {@link #redo} can still take. */
    public int redoDepth() {
        if (redoStack.isEmpty()) dropEmptySteps();
        return redoStack.size();
    }

    public void undo() {
        activeStroke = null;
        eraseX = eraseY = Float.NaN;
        dropEmptySteps();
        if (undoStack.isEmpty()) return;
        ContentSnap prev = undoStack.removeLast();
        parkedRedo = null;
        parkedRedoFor = null;
        if (prev.full) {
            redoStack.addLast(captureContent());
            restoreContent(prev);
        } else {
            redoStack.addLast(snapshotSelectionFrom(prev));
            restoreGeometry(prev);
            notifyContentChanged();
        }
        historyChanged();
    }

    public void redo() {
        activeStroke = null;
        eraseX = eraseY = Float.NaN;
        // A step that changed nothing may be holding back the redo history (see recordUndoPoint).
        if (redoStack.isEmpty()) dropEmptySteps();
        if (redoStack.isEmpty()) return;
        ContentSnap next = redoStack.removeLast();
        if (next.full) {
            undoStack.addLast(captureContent());
            restoreContent(next);
        } else {
            undoStack.addLast(snapshotSelectionFrom(next));
            restoreGeometry(next);
            notifyContentChanged();
        }
        historyChanged();
    }

    private boolean historyReported;
    private boolean reportedCanUndo;
    private boolean reportedCanRedo;

    /**
     * The redo history a new step cleared, kept while that step ({@link #parkedRedoFor})
     * has not changed anything yet: if it turns out empty and is dropped, redo comes back.
     * Touching a slider or tapping a text box after an undo no longer loses the redo.
     */
    private List<ContentSnap> parkedRedo;
    private ContentSnap parkedRedoFor;

    /**
     * True when undo would change something. Never drops steps itself: it is asked right
     * after a step is recorded, before the edit lands — dropping then threw away the
     * step of the very edit being made (the first stroke on a fresh page could not be
     * undone, and the button stayed grey for the strokes after it).
     */
    public boolean canUndo() {
        for (java.util.Iterator<ContentSnap> it = undoStack.descendingIterator(); it.hasNext(); ) {
            if (!matchesLive(it.next())) return true;
        }
        return false;
    }

    /**
     * Removes steps that would change nothing: a snapshot taken before an edit that then
     * did not happen (a text edit with no change, a slider touched but not moved, a style
     * set to what it was). Undo, the history buttons and the swipe-undo scrubber then only
     * count steps that do something.
     */
    private void dropEmptySteps() {
        // The newest step against what is on the canvas now.
        while (!undoStack.isEmpty() && matchesLive(undoStack.peekLast())) dropNewestStep();
        // Older steps against the state the next step starts from (comparable only between
        // whole-canvas snapshots).
        if (undoStack.size() < 2) return;
        ContentSnap[] steps = undoStack.toArray(new ContentSnap[0]);
        boolean any = false;
        boolean[] drop = new boolean[steps.length];
        for (int i = steps.length - 2; i >= 0; i--) {
            if (steps[i].full && steps[i + 1].full && sameContent(steps[i], steps[i + 1])) {
                drop[i] = true;
                any = true;
            }
        }
        if (!any) return;
        undoStack.clear();
        for (int i = 0; i < steps.length; i++) if (!drop[i]) undoStack.addLast(steps[i]);
    }

    /** True when restoring {@code snap} would leave the canvas as it is. */
    private boolean matchesLive(ContentSnap snap) {
        if (snap.full) {
            if (snap.strokes.size() != inkStrokes.size() || snap.images.size() != images.size()
                    || snap.textFields.size() != textFields.size()) return false;
            for (int i = 0; i < snap.strokes.size(); i++) {
                if (snap.strokes.get(i).stroke != inkStrokes.get(i)) return false;
            }
            for (int i = 0; i < snap.images.size(); i++) {
                if (snap.images.get(i).img != images.get(i)) return false;
            }
            for (int i = 0; i < snap.textFields.size(); i++) {
                if (snap.textFields.get(i).field != textFields.get(i)) return false;
            }
        }
        for (StrokeSnap s : snap.strokes) if (!s.matchesLive()) return false;
        for (ImgSnap s : snap.images) if (!s.matchesLive()) return false;
        for (TextFieldSnap s : snap.textFields) if (!s.matchesLive()) return false;
        return true;
    }

    private static boolean sameContent(ContentSnap a, ContentSnap b) {
        if (a.strokes.size() != b.strokes.size() || a.images.size() != b.images.size()
                || a.textFields.size() != b.textFields.size()) return false;
        for (int i = 0; i < a.strokes.size(); i++) if (!a.strokes.get(i).sameAs(b.strokes.get(i))) return false;
        for (int i = 0; i < a.images.size(); i++) if (!a.images.get(i).sameAs(b.images.get(i))) return false;
        for (int i = 0; i < a.textFields.size(); i++) if (!a.textFields.get(i).sameAs(b.textFields.get(i))) return false;
        return true;
    }

    public boolean canRedo() {
        if (!redoStack.isEmpty()) return true;
        if (parkedRedo == null) return false;
        // Redo comes back once the empty steps on top, down to the parking one, are dropped.
        for (java.util.Iterator<ContentSnap> it = undoStack.descendingIterator(); it.hasNext(); ) {
            ContentSnap s = it.next();
            if (!matchesLive(s)) return false;
            if (s == parkedRedoFor) return true;
        }
        return false;
    }

    /** Removes the newest undo step; if it was the one holding the redo history, redo returns. */
    private void dropNewestStep() {
        ContentSnap s = undoStack.pollLast();
        if (s != null && s == parkedRedoFor) {
            if (redoStack.isEmpty() && parkedRedo != null) redoStack.addAll(parkedRedo);
            parkedRedo = null;
            parkedRedoFor = null;
        }
    }

    /** A real edit: the redo history is gone for good. */
    private void clearRedo() {
        redoStack.clear();
        parkedRedo = null;
        parkedRedoFor = null;
    }

    private final Runnable reportHistory = this::reportHistoryNow;
    private boolean historyReportPosted;

    /**
     * Tell the host when undo or redo becomes (un)available — not on every step. Judged
     * once the current event is done: a step is recorded before its edit lands, and an
     * empty step only counts as nothing to undo once the edit really did not happen.
     */
    private void historyChanged() {
        if (historyReportPosted) return;
        historyReportPosted = true;
        post(reportHistory);
    }

    private void reportHistoryNow() {
        historyReportPosted = false;
        boolean u = canUndo();
        boolean r = canRedo();
        if (historyReported && u == reportedCanUndo && r == reportedCanRedo) return;
        historyReported = true;
        reportedCanUndo = u;
        reportedCanRedo = r;
        if (listener != null) listener.onHistoryChanged(u, r);
    }

    private ContentSnap snapshotSelectionFrom(ContentSnap keys) {
        ContentSnap snap = new ContentSnap();
        snap.full = false;
        for (StrokeSnap st : keys.strokes) snap.strokes.add(new StrokeSnap(st.stroke));
        for (ImgSnap im : keys.images) snap.images.add(new ImgSnap(im.img));
        for (TextFieldSnap tf : keys.textFields) snap.textFields.add(new TextFieldSnap(tf.field));
        return snap;
    }

    private void recordUndoPoint() {
        undoStamp++;
        ContentSnap snap = captureContent();
        ContentSnap prev = undoStack.peekLast();
        if (!redoStack.isEmpty()) {
            parkedRedo = new ArrayList<>(redoStack);
            parkedRedoFor = snap;
        } else if (parkedRedoFor != null && prev == parkedRedoFor && matchesLive(prev)) {
            // Still nothing changed since the redo was parked: the new step holds it now.
            parkedRedoFor = snap;
        } else {
            parkedRedo = null;
            parkedRedoFor = null;
        }
        undoStack.addLast(snap);
        redoStack.clear();
        historyChanged();
        while (undoStack.size() > MAX_UNDO) undoStack.removeFirst();
    }

    private void markSceneDirty() {
        lodContentGen++;
        if (selGesture != SelGesture.NONE) return;
        // Keep sceneBackdropReady so pan/drag can still freeze/blit stale pixels.
        // Clearing ready forced a full-world redraw on the next gesture start (= hitch).
        sceneBackdropDirty = true;
        navFreezeFullDirty = true;
        StackTraceElement[] perfAt = new Throwable().getStackTrace();
        noteFullDirty(perfAt.length > 1 ? perfAt[1].getMethodName() : "?");
        resetBands();
        // Any rebuild already drawing is now of stale content — discard its result.
        navRebuildGen++;
        if (navSnapshotActive) {
            // Content changed mid-nav — drop the snapshot and resume full redraws.
            cancelNavRefreshCallbacks();
            navSnapshotActive = false;
        }
    }

    private void cancelNavRefreshCallbacks() {
        removeCallbacks(freezeNavigationRunnable);
        removeCallbacks(warmBackdropRunnable);
    }

    /** Freeze the current scene backdrop for pan/zoom blitting (no pixel copy). */
    private void captureNavFromBackdrop() {
        if (sceneBackdrop == null || sceneBackdrop.isRecycled()) return;
        navStartViewMatrix.set(backdropMatrix);
        navSnapshotMatrix.reset();
        backdropMatrix.getValues(matrixValues);
        navStartTransX = matrixValues[Matrix.MTRANS_X];
        navStartTransY = matrixValues[Matrix.MTRANS_Y];
        float scale = matrixValues[Matrix.MSCALE_X];
        navStartScale = scale > 0.01f ? scale : 1f;
    }

    /** Rebuild scene backdrop at current viewMatrix and freeze it for navigation. */
    private void refreshNavSnapshot() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        rebuildSceneBackdropNow(backdropSkipSelected());
        if (sceneBackdrop == null) return;
        captureNavFromBackdrop();
        updateNavSnapshotTransform();
    }

    /**
     * When the freeze drifts toward the overscan edge, rebuild on a background thread.
     * The UI keeps blitting the old freeze until the new one is ready (no hitch).
     */
    private void maybeSlideNavSnapshot() {
        if (!navSnapshotActive || sceneBackdrop == null || sceneBackdrop.isRecycled()) return;
        // A plain scroll is carried by the bands; the freeze only follows zooms.
        if (document.isOpen() && !pinchScaling) return;
        if (navRebuildInFlight || navRebuildBusy) return;
        viewMatrix.getValues(matrixValues);
        float dx = matrixValues[Matrix.MTRANS_X] - navStartTransX;
        float dy = matrixValues[Matrix.MTRANS_Y] - navStartTransY;
        float scale = cachedViewScale > 0.01f ? cachedViewScale : 1f;
        float scaleRatio = scale / Math.max(navStartScale, 0.01f);
        boolean zoomOut = scaleRatio > 1.22f || scaleRatio < 0.82f;
        float triggerX = overscanX * NAV_SLIDE_FRAC;
        float triggerY = overscanY * NAV_SLIDE_FRAC;
        if (!zoomOut && Math.abs(dx) < triggerX && Math.abs(dy) < triggerY) return;
        requestNavRebuildAsync();
    }

    private void trackNavVelocity(float tx, float ty) {
        long now = android.os.SystemClock.uptimeMillis();
        long dt = now - navLastMoveMs;
        if (navLastMoveMs > 0 && dt > 0 && dt < 100) {
            float vx = (tx - navLastTransX) / dt;
            float vy = (ty - navLastTransY) / dt;
            navVelX += (vx - navVelX) * 0.4f;
            navVelY += (vy - navVelY) * 0.4f;
        } else if (dt >= 100) {
            navVelX = 0f;
            navVelY = 0f;
        }
        navLastTransX = tx;
        navLastTransY = ty;
        navLastMoveMs = now;
    }

    private void resetNavVelocity() {
        navVelX = 0f;
        navVelY = 0f;
        navLastMoveMs = 0L;
    }

    private void beginNavigation() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureSceneBackdrop(w, h);
        if (sceneBackdrop == null || sceneBackdrop.isRecycled()) return;
        // Already frozen for this gesture — keep the same blit (e.g. pan → fling handoff).
        if (navSnapshotActive) return;
        resetNavVelocity();
        // Prefer freezing the current pixels even when dirty. A sync full rebuild
        // here was the hitch after draw→scroll (pageReady had marked dirty).
        if (sceneBackdropReady && backdropMatches(w, h)) {
            captureNavFromBackdrop();
            updateNavSnapshotTransform();
        } else {
            refreshNavSnapshot();
        }
        navSnapshotActive = true;
    }

    private void endNavigation() {
        removeCallbacks(freezeNavigationRunnable);
        // A background redraw still running is kept: its pixels carry their own camera
        // (backdropMatrix), so they blit correctly, and it stays dirty until the settled
        // redraw lands (applyNavRebuildResult). Throwing it away saved nothing — the next
        // redraw has to wait for that thread anyway — and cost a whole extra redraw of
        // waiting at the end of every pinch.
        boolean moved = !viewMatrix.equals(navStartViewMatrix);
        boolean willSnap = document.isOpen()
                && !appendPageRequested && !prependPageRequested
                && (overscrollCharge > 0.01f
                || documentPastRestBottom() > 0.5f
                || documentPastRestTop() > 0.5f);
        // Keep the freeze alive through overscroll snap so ink is not redrawn every frame.
        if (!willSnap) {
            navSnapshotActive = false;
            // Rest on whole pixels: the settled redraw can then shift the last freeze
            // and fill in a strip instead of redrawing everything (~160ms with a page
            // of handwriting, which held up the next fling).
            if (document.isOpen()) {
                camScrollX = Math.round(camScrollX);
                camScrollY = Math.round(camScrollY);
                applyCamera();
            }
        }
        if (document.isOpen()) {
            if (!willSnap) {
                sceneBackdropDirty = true;
                post(warmBackdropRunnable);
            }
            notifySelectionLayout();
            if (willSnap) {
                startOverscrollSnapBack();
            } else {
                postDelayed(() -> {
                    appendPageRequested = false;
                    prependPageRequested = false;
                }, 500);
            }
            invalidate();
            return;
        }
        navSnapshotActive = false;
        if (!moved) return;
        // Mark dirty but keep ready so the next pan can freeze immediately.
        sceneBackdropDirty = true;
        post(warmBackdropRunnable);
        notifySelectionLayout();
    }

    private void requestNavRebuildAsync() {
        if (navRebuildInFlight || navRebuildBusy) return;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || sceneBackdrop == null || sceneBackdrop.isRecycled()) return;

        navRebuildInFlight = true;
        // Everything finished so far is in this snapshot.
        strokesAfterRebuild.clear();
        final int gen = ++navRebuildGen;
        final Matrix freezeMatrix = new Matrix(viewMatrix);
        if (navSnapshotActive && !pinchScaling) {
            // Draw the freeze where the view is heading, not where it was: by the time
            // the ~60ms redraw lands the camera has moved on, and centering it on the
            // old position spent half the margin behind the scroll.
            // A held finger reports no moves; stale velocity would lead a still camera
            // and re-trigger this rebuild forever.
            boolean moving = android.os.SystemClock.uptimeMillis() - navLastMoveMs < 50L;
            if (moving) {
                float leadX = clampLead(navVelX * NAV_LEAD_MS, overscanX);
                float leadY = clampLead(navVelY * NAV_LEAD_MS, overscanY);
                freezeMatrix.postTranslate(leadX, leadY);
            }
        }
        final boolean skip = backdropSkipSelected();
        navRebuildSkipSelected = skip;
        final int bgColor = sceneBgColor;
        final int ox = overscanX;
        final int oy = overscanY;
        final int bw = sceneBackdrop.getWidth();
        final int bh = sceneBackdrop.getHeight();

        // Mid-scroll the scene only moved: shift the current freeze by whole pixels and
        // draw just the newly exposed strip (plus pages whose pixels landed). Redrawing
        // the whole 4096px overscan took 120-250ms with a page of handwriting, far too
        // slow to keep ahead of a fling.
        Bitmap src = null;
        int shiftX = 0;
        int shiftY = 0;
        // Why the whole overscan is redrawn instead of a strip, for the timing log.
        String fullWhy = pinchScaling ? "pinch"
                : navFreezeFullDirty ? "changed:" + lastFullDirtyBy
                : !sceneBackdropReady ? "no backdrop"
                : sceneBackdropOmitsSelection != skip ? "selection" : null;
        if (fullWhy == null) {
            backdropMatrix.getValues(navSrcVals);
            freezeMatrix.getValues(navDstVals);
            boolean sameScale = navSrcVals[Matrix.MSCALE_X] == navDstVals[Matrix.MSCALE_X]
                    && navSrcVals[Matrix.MSCALE_Y] == navDstVals[Matrix.MSCALE_Y]
                    && navSrcVals[Matrix.MSKEW_X] == navDstVals[Matrix.MSKEW_X]
                    && navSrcVals[Matrix.MSKEW_Y] == navDstVals[Matrix.MSKEW_Y];
            if (sameScale) {
                float fdx = navDstVals[Matrix.MTRANS_X] - navSrcVals[Matrix.MTRANS_X];
                float fdy = navDstVals[Matrix.MTRANS_Y] - navSrcVals[Matrix.MTRANS_Y];
                shiftX = Math.round(fdx);
                shiftY = Math.round(fdy);
                // Settled, the result must sit exactly at the camera (ink is drawn into
                // it in place), so only a whole-pixel move qualifies. Mid-gesture the
                // freeze may land anywhere near the camera.
                boolean exact = Math.abs(fdx - shiftX) < 0.01f && Math.abs(fdy - shiftY) < 0.01f;
                if (!(navSnapshotActive || exact)) fullWhy = "subpixel";
                else if (Math.abs(shiftX) >= bw / 2 || Math.abs(shiftY) >= bh / 2) fullWhy = "far";
                if ((navSnapshotActive || exact)
                        && Math.abs(shiftX) < bw / 2 && Math.abs(shiftY) < bh / 2) {
                    if (navSnapshotActive) {
                        // Land exactly on whole pixels so the copied area lines up.
                        navSrcVals[Matrix.MTRANS_X] += shiftX;
                        navSrcVals[Matrix.MTRANS_Y] += shiftY;
                        freezeMatrix.setValues(navSrcVals);
                    }
                    src = sceneBackdrop;
                }
            } else {
                fullWhy = "zoom";
            }
        }
        if (src == null) navFreezeFullDirty = false;
        // A full redraw covers every page anyway; drain either way.
        final List<RectF> landed = new ArrayList<>(freezeLandedPending);
        freezeLandedPending.clear();
        if (document.isOpen()) {
            List<RectF> fresh = document.drainLandedPages();
            landed.addAll(fresh);
            refreshBandsForPages(fresh);
        }
        final Bitmap source = src;
        final int sx = shiftX;
        final int sy = shiftY;
        navRebuildSource = source;
        final boolean wantHw = true;

        freezeMatrix.getValues(matrixValues);
        final float freezeTransX = matrixValues[Matrix.MTRANS_X];
        final float freezeTransY = matrixValues[Matrix.MTRANS_Y];
        final float freezeScale = cachedViewScale > 0.01f ? cachedViewScale : 1f;
        // Build at the displayed depth. Swapping an RGB_565 buffer into an ARGB_8888
        // backdrop made ensureSceneBackdrop throw the whole thing away on the next
        // settled frame and redraw the world — a visible reload after every gesture.
        final Bitmap.Config cfg = sceneBackdrop.getConfig() != null
                ? sceneBackdrop.getConfig()
                : Bitmap.Config.ARGB_8888;
        perfWhy = src == null ? fullWhy : null;
        snapshotSceneInto(navKit, skip);
        for (int i = 1; i < NAV_BANDS; i++) shareSceneKit(navBandKits[i], navKit);

        navRebuildBusy = true;
        try {
            submitNavRebuild(gen, bw, bh, bgColor, ox, oy, w, h,
                    freezeMatrix, freezeTransX, freezeTransY, freezeScale, cfg,
                    source, sx, sy, landed, wantHw);
        } catch (RuntimeException rejected) {
            navRebuildBusy = false;
            navRebuildInFlight = false;
            navRebuildSource = null;
            navFreezeFullDirty = true;
            noteFullDirty("rejected");
        }
    }

    private static float clampLead(float lead, int margin) {
        float max = margin * NAV_LEAD_MAX_FRAC;
        return Math.max(-max, Math.min(max, lead));
    }

    private void submitNavRebuild(int gen, int bw, int bh, int bgColor, int ox, int oy,
                                  int w, int h, Matrix freezeMatrix,
                                  float freezeTransX, float freezeTransY, float freezeScale,
                                  Bitmap.Config cfg, Bitmap source, int sx, int sy,
                                  List<RectF> landed, boolean wantHw) {
        final String perfSize = perfSceneSize() + (source == null && perfWhy != null ? " · " + perfWhy : "");
        navRebuildExecutor.execute(() -> {
            Bitmap built = null;
            long perf = Perf.begin("canvas.rebuildAsync");
            try {
                built = ensureNavBuildBitmap(bw, bh, cfg);
                navBuildCanvas.setBitmap(built);
                if (source != null && !source.isRecycled()) {
                    navBuildCanvas.drawBitmap(source, sx, sy, null);
                    List<RectF> regions = new ArrayList<>();
                    if (sy > 0) regions.add(new RectF(0, 0, bw, sy));
                    if (sy < 0) regions.add(new RectF(0, bh + sy, bw, bh));
                    if (sx > 0) regions.add(new RectF(0, 0, sx, bh));
                    if (sx < 0) regions.add(new RectF(bw + sx, 0, bw, bh));
                    for (RectF page : landed) {
                        RectF r = new RectF(page);
                        freezeMatrix.mapRect(r);
                        r.offset(ox, oy);
                        r.inset(-2f, -2f);
                        if (r.intersect(0, 0, bw, bh)) regions.add(r);
                    }
                    navBuildCanvas.setBitmap(null);
                    drawRegionsParallel(built, regions, bgColor, freezeMatrix, freezeScale, ox, oy);
                } else {
                    navBuildCanvas.setBitmap(null);
                    List<RectF> all = new ArrayList<>();
                    all.add(new RectF(0, 0, bw, bh));
                    drawRegionsParallel(built, all, bgColor, freezeMatrix, freezeScale, ox, oy);
                }
                final Bitmap result = built;
                built = null;
                Perf.end("canvas.rebuildAsync", perf, (source != null ? "strip · " : "full · ") + perfSize);
                perf = 0L;
                // Upload here, off the render thread.
                Bitmap hwCopy = null;
                if (wantHw) {
                    try {
                        hwCopy = result.copy(Bitmap.Config.HARDWARE, false);
                    } catch (Throwable ignored) {
                    }
                }
                final Bitmap hw = hwCopy;
                post(() -> applyNavRebuildResult(
                        gen, result, hw, freezeMatrix, freezeTransX, freezeTransY, freezeScale));
            } catch (Throwable t) {
                if (built != null && built != navBuildBitmap) {
                    try { built.recycle(); } catch (Exception ignored) {}
                }
                post(() -> {
                    navRebuildInFlight = false;
                    navFreezeFullDirty = true;
                    noteFullDirty("failed");
                });
            } finally {
                if (perf != 0L) Trace.endSection();
                navRebuildSource = null;
                navRebuildBusy = false;
            }
        });
    }

    /** Why the next background redraw is a full one (timing log only). */
    private String perfWhy;
    /** What last marked the whole scene dirty (timing log only). */
    private String lastFullDirtyBy = "start";

    /** Records the caller that forced the next full redraw. */
    private void noteFullDirty(String why) {
        lastFullDirtyBy = why;
    }

    /** Stroke and sample counts, for the timing log. */
    private String perfSceneSizeText;
    private int perfSceneSizeGen = -1;
    private int perfSceneSizeCount = -1;

    /**
     * Label for the timing log. Summing every stroke's samples on the UI thread before each
     * background redraw was ~12% of the UI thread during a document switch (41k strokes);
     * it is now counted once per content change.
     */
    private String perfSceneSize() {
        if (perfSceneSizeText != null && perfSceneSizeGen == lodContentGen
                && perfSceneSizeCount == inkStrokes.size()) {
            return perfSceneSizeText;
        }
        int samples = 0;
        for (Stroke st : inkStrokes) samples += st.samples.size();
        perfSceneSizeGen = lodContentGen;
        perfSceneSizeCount = inkStrokes.size();
        perfSceneSizeText = inkStrokes.size() + " strokes, " + samples + " samples, " + images.size() + " images";
        return perfSceneSizeText;
    }

    /**
     * Copies the theme paints and the current object lists into a kit, on the UI
     * thread, so the rebuild thread never reads live canvas state while it draws.
     */
    private void snapshotSceneInto(SceneKit kit, boolean skipSelected) {
        kit.stroke.set(strokePaint);
        kit.paper.set(paperPaint);
        kit.grid.set(gridPaint);
        kit.title.set(titlePaint);
        kit.image.set(imagePaint);
        kit.strokes = new ArrayList<>(inkStrokes);
        kit.texts = new ArrayList<>(textFields);
        kit.imgs = new ArrayList<>(images);
        kit.skipStrokes.clear();
        kit.skipTexts.clear();
        kit.skipImages.clear();
        if (skipSelected) {
            kit.skipStrokes.addAll(selectedStrokes);
            kit.skipTexts.addAll(selectedTextFields);
            kit.skipImages.addAll(selectedImages);
        }
        kit.skipEditing = editingTextField;
        kit.lodFp = currentLodFp();
    }

    /** Band kits read the same snapshot lists; paints and scratch state are their own. */
    private static void shareSceneKit(SceneKit dst, SceneKit src) {
        dst.stroke.set(src.stroke);
        dst.paper.set(src.paper);
        dst.grid.set(src.grid);
        dst.title.set(src.title);
        dst.image.set(src.image);
        dst.strokes = src.strokes;
        dst.texts = src.texts;
        dst.imgs = src.imgs;
        dst.skipStrokes.clear();
        dst.skipStrokes.addAll(src.skipStrokes);
        dst.skipTexts.clear();
        dst.skipTexts.addAll(src.skipTexts);
        dst.skipImages.clear();
        dst.skipImages.addAll(src.skipImages);
        dst.skipEditing = src.skipEditing;
        dst.lodFp = src.lodFp;
    }

    /**
     * Draws the scene into {@code regions} (bitmap space) of {@code target}, each split
     * into horizontal bands spread over {@link #NAV_BANDS} threads. Bands have whole-
     * pixel edges and never overlap, so the threads write disjoint pixels.
     */
    private void drawRegionsParallel(Bitmap target, List<RectF> regions, int bgColor,
                                     Matrix worldMatrix, float scale, int ox, int oy)
            throws Exception {
        List<android.graphics.Rect> bands = new ArrayList<>();
        for (RectF rf : regions) {
            android.graphics.Rect r = new android.graphics.Rect();
            rf.roundOut(r);
            if (!r.intersect(0, 0, target.getWidth(), target.getHeight())) continue;
            int k = r.height() >= 192 ? NAV_BANDS : 1;
            for (int j = 0; j < k; j++) {
                int top = r.top + Math.round(r.height() * (j / (float) k));
                int bottom = j == k - 1 ? r.bottom : r.top + Math.round(r.height() * ((j + 1) / (float) k));
                if (bottom > top) bands.add(new android.graphics.Rect(r.left, top, r.right, bottom));
            }
        }
        java.util.List<java.util.concurrent.Future<?>> pending = new ArrayList<>();
        for (int w = 1; w < NAV_BANDS; w++) {
            final int worker = w;
            pending.add(navBandPool.submit(() -> {
                drawBands(worker, target, bands, bgColor, worldMatrix, scale, ox, oy);
                return null;
            }));
        }
        Throwable failure = null;
        try {
            drawBands(0, target, bands, bgColor, worldMatrix, scale, ox, oy);
        } catch (Throwable t) {
            failure = t;
        }
        // Always wait: the target must not be handed on while a band still draws.
        for (java.util.concurrent.Future<?> f : pending) {
            try {
                f.get();
            } catch (Throwable t) {
                if (failure == null) failure = t;
            }
        }
        if (failure instanceof Exception) throw (Exception) failure;
        if (failure != null) throw new RuntimeException(failure);
    }

    private void drawBands(int worker, Bitmap target, List<android.graphics.Rect> bands,
                           int bgColor, Matrix worldMatrix, float scale, int ox, int oy) {
        Canvas c = navBandCanvases[worker];
        SceneKit kit = navBandKits[worker];
        c.setBitmap(target);
        try {
            for (int i = worker; i < bands.size(); i += NAV_BANDS) {
                android.graphics.Rect r = bands.get(i);
                c.save();
                c.clipRect(r);
                c.drawColor(bgColor);
                drawSceneRegionAt(c, kit, worldMatrix, scale, ox, oy, new RectF(r));
                c.restore();
            }
        } finally {
            c.setBitmap(null);
        }
    }

    private Bitmap ensureNavBuildBitmap(int bw, int bh, Bitmap.Config cfg) {
        if (navBuildBitmap != null
                && !navBuildBitmap.isRecycled()
                && navBuildBitmap.getWidth() == bw
                && navBuildBitmap.getHeight() == bh
                && navBuildBitmap.getConfig() == cfg) {
            return navBuildBitmap;
        }
        if (navBuildBitmap != null && !navBuildBitmap.isRecycled()) {
            navBuildBitmap.recycle();
        }
        navBuildBitmap = Bitmap.createBitmap(bw, bh, cfg);
        return navBuildBitmap;
    }

    private void applyNavRebuildResult(int gen, Bitmap result, Bitmap hw, Matrix freezeMatrix,
                                       float freezeTransX, float freezeTransY, float freezeScale) {
        if (gen != navRebuildGen || result == null || result.isRecycled()) {
            if (hw != null) hw.recycle();
            navRebuildInFlight = false;
            // Its drained page updates are lost with it.
            navFreezeFullDirty = true;
            noteFullDirty("stale result");
            invalidate();
            return;
        }
        // Swap the build buffer in whether or not a gesture is running: backdropMatrix
        // records which camera these pixels belong to, and every blit goes through it.
        Bitmap old = sceneBackdrop;
        sceneBackdrop = result;
        sceneBackdropCanvas.setBitmap(sceneBackdrop);
        backdropMatrix.set(freezeMatrix);
        if (result == navBuildBitmap) {
            navBuildBitmap = old;
        } else if (old != null && old != result && !old.isRecycled()) {
            if (navBuildBitmap != null && navBuildBitmap != old && !navBuildBitmap.isRecycled()) {
                navBuildBitmap.recycle();
            }
            navBuildBitmap = old;
        }
        // Drawn for a camera the view has since left (a gesture ended meanwhile): show
        // it, but redraw sharp for where the view is now.
        boolean behindCamera = !isNavigating() && !navSnapshotActive && !freezeMatrix.equals(viewMatrix);
        sceneBackdropDirty = behindCamera;
        if (behindCamera) post(warmBackdropRunnable);
        sceneBackdropReady = true;
        sceneBackdropOmitsSelection = navRebuildSkipSelected;
        // Requested after the deselect (it bumps the generation), so it has them.
        clearDeselectedPending();
        releaseBackdropHw();
        if (hw != null) {
            sceneBackdropHw = hw;
            sceneBackdropHwFor = result;
        }
        scheduleIdleRelease();
        if (document.isOpen()) Perf.switchMark("shown");
        if (!strokesAfterRebuild.isEmpty()) {
            // Finished after this redraw started. If it sits exactly at the camera and
            // nothing else changed meanwhile, stamp them in like any finished stroke.
            // Redrawing everything again instead chained full redraws back to back for
            // as long as the pen kept writing — on a page full of handwriting each took
            // long enough that another stroke always finished during it, and the
            // redraw threads fought the pen for the CPU the whole time.
            boolean onlyStrokesMissing = freezeMatrix.equals(viewMatrix)
                    && !navSnapshotActive
                    && !pendingPdfReady
                    && sceneBackdropOmitsSelection == backdropSkipSelected()
                    && !(document.isOpen() && document.hasLandedPages());
            if (onlyStrokesMissing) {
                for (Stroke s : strokesAfterRebuild) {
                    if (inkStrokes.contains(s)) stampStrokeIntoBackdrop(s);
                }
            } else {
                // Still drawn live, and redrawn next.
                deselectedStrokes.addAll(strokesAfterRebuild);
                sceneBackdropDirty = true;
                navFreezeFullDirty = true;
                noteFullDirty("strokes after redraw");
                post(warmBackdropRunnable);
            }
            strokesAfterRebuild.clear();
        }
        if (navSnapshotActive) {
            navStartViewMatrix.set(freezeMatrix);
            navStartTransX = freezeTransX;
            navStartTransY = freezeTransY;
            navStartScale = freezeScale;
            updateNavSnapshotTransform();
        }
        navRebuildInFlight = false;
        // The background path owns the spare buffer now, so the sync rebuild's own
        // spare is dead weight — a third full-screen ARGB bitmap. Let it go; the rare
        // sync rebuild allocates one again if it ever runs.
        releaseSceneBackdropBack();
        // Pages that landed meanwhile, or still past the margin? Go again.
        if (navSnapshotActive && pinchScaling) {
            if (document.isOpen() && document.hasLandedPages()) requestNavRebuildAsync();
            else maybeSlideNavSnapshot();
        }
        invalidate();
    }

    /** A PDF page finished rendering off-thread — fold the pixels into the scene. */
    /** A PDF page finished rendering off-thread — fold the pixels into the scene. */
    private void onDocumentPageReady() {
        if (!document.isOpen()) return;
        Perf.switchMark("pageLanded");
        // Don't kill the ink fast path mid-stroke — defer until the tip lifts.
        if (activeStroke != null || !Float.isNaN(eraseX)) {
            pendingPdfReady = true;
            return;
        }
        // Tile atlas lands many cells in a burst. Each used to mark dirty + invalidate,
        // and onDraw then rebuilt the entire overscan on the UI thread → ~0.5 fps.
        scheduleCoalescedPdfReady();
    }

    private void scheduleCoalescedPdfReady() {
        pendingPdfReady = true;
        if (pdfReadyCoalescePosted) return;
        pdfReadyCoalescePosted = true;
        postDelayed(coalescePdfReadyRunnable, PDF_READY_COALESCE_MS);
    }

    private void flushCoalescedPdfReady() {
        pdfReadyCoalescePosted = false;
        if (!pendingPdfReady) return;
        applyDocumentPageReady();
    }

    private void applyDocumentPageReady() {
        fireSceneChanged(true);
        pendingPdfReady = false;
        sceneBackdropDirty = true;
        if (navSnapshotActive && !pinchScaling) {
            // Mid-scroll: redraw just the bands those pages cover. The freeze gets
            // the same pages when it is next redrawn.
            List<RectF> pages = document.drainLandedPages();
            freezeLandedPending.addAll(pages);
            refreshBandsForPages(pages);
            invalidate();
            return;
        }
        if (navSnapshotActive) {
            // Mid-gesture: refresh the freeze in the background rather than
            // dropping it, so the pan keeps blitting without a hitch.
            requestNavRebuildAsync();
            return;
        }
        if (!isNavigating()) {
            removeCallbacks(warmBackdropRunnable);
            post(warmBackdropRunnable);
        }
        // Do not invalidate here: warm rebuild invalidates when done. A dirty
        // invalidate forced onDraw to sync-rebuild the whole scene every tile.
    }

    private void flushPendingPdfReady() {
        removeCallbacks(coalescePdfReadyRunnable);
        pdfReadyCoalescePosted = false;
        if (pendingPdfReady) applyDocumentPageReady();
    }

    private boolean backdropSkipSelected() {
        // Keep selected items out of the backdrop whenever a selection exists so
        // drag can start without punching a hole (punch caused flicker + erased neighbors).
        return hasSelection();
    }

    /** Unused — kept so removeCallbacks sites compile if a prior freeze was posted. */
    private final Runnable freezeNavigationRunnable = new Runnable() {
        @Override
        public void run() {
            // Intentionally empty: never rebuild the scene mid-gesture (that was the hitch).
        }
    };

    /**
     * Keeps the PDF page cache in step with the zoom. While a gesture runs the cache
     * is told to hold what it has — otherwise a pinch queues a re-rasterisation of
     * every visible page on every frame of the gesture.
     */
    private void syncPageRenderScale() {
        if (!document.isOpen()) return;
        boolean settled = !isNavigating() && selGesture == SelGesture.NONE;
        document.setRenderScale(viewScale(), settled);
        if (settled && getWidth() > 0 && getHeight() > 0) {
            ensureInverse();
            detailPts[0] = 0f;
            detailPts[1] = 0f;
            detailPts[2] = getWidth();
            detailPts[3] = getHeight();
            inverse.mapPoints(detailPts);
            detailVisible.set(
                    Math.min(detailPts[0], detailPts[2]), Math.min(detailPts[1], detailPts[3]),
                    Math.max(detailPts[0], detailPts[2]), Math.max(detailPts[1], detailPts[3]));
            document.updateDetail(detailVisible, viewScale(), true);
        }
    }

    private final float[] detailPts = new float[4];
    private final RectF detailVisible = new RectF();

    // ---- PDF text selection hooks (the overlay lives in MainActivity's canvas pane) ----

    public boolean supportsPdfTextSelection() {
        return document.isOpen() && DocumentPages.supportsTextSelection();
    }

    /** Text between two world points on the page under the first; null if none. */
    public DocumentPages.TextSelection selectPdfText(float wx0, float wy0, float wx1, float wy1) {
        if (!supportsPdfTextSelection()) return null;
        int page = document.pageIndexAt(wy0);
        RectF pb = document.pageBounds(page);
        if (!pb.contains(wx0, wy0)) return null;
        // Keep the far end on the same page — selections do not span pages.
        float cx = Math.max(pb.left, Math.min(pb.right, wx1));
        float cy = Math.max(pb.top, Math.min(pb.bottom, wy1));
        return document.selectText(page, wx0, wy0, cx, cy);
    }

    /** World → this view's coordinates (a fresh array). */
    public float[] screenFromWorld(float wx, float wy) {
        float[] p = {wx, wy};
        viewMatrix.mapPoints(p);
        return p;
    }

    /** Idle rebuild after pan/zoom — runs off the gesture start path. */
    private final Runnable warmBackdropRunnable = this::runWarmBackdrop;

    private void runWarmBackdrop() {
        if (navigating || pinchScaling || panFlinging || overscrollSnapping
                || selGesture != SelGesture.NONE || navSnapshotActive) {
            // Still mid-gesture — try again shortly so a cancelled settle still upgrades.
            if (sceneBackdropDirty && document.isOpen()) {
                postDelayed(warmBackdropRunnable, 120L);
            }
            return;
        }
        if (!sceneBackdropDirty) return;
        // Settled path: this is where a zoom change earns its sharper rasterisation.
        syncPageRenderScale();
        int bw = getWidth();
        int bh = getHeight();
        if (bw <= 0 || bh <= 0) return;
        if (navRebuildInFlight || navRebuildBusy) {
            postDelayed(warmBackdropRunnable, 60L);
            return;
        }
        if (sceneBackdropReady && backdropMatches(bw, bh)
                && sceneBackdrop != null && !sceneBackdrop.isRecycled()) {
            // Something showable is already up. Redrawing the world here held the UI
            // thread for ~230ms at the end of every scroll; off-thread, the existing
            // pixels keep being blitted (through their own camera) until the sharp
            // ones are ready.
            requestNavRebuildAsync();
            invalidate();
            return;
        }
        rebuildSceneBackdropNow(backdropSkipSelected());
        invalidate();
    }

    /** True while a finger pan/pinch is transforming the viewport. */
    public boolean isNavigating() {
        return navigating || pinchScaling || panFlinging || overscrollSnapping;
    }

    private void setNavigating(boolean value) {
        if (navigating == value) return;
        navigating = value;
        if (listener != null) {
            listener.onNavigationChanged(value || pinchScaling || panFlinging || overscrollSnapping);
        }
    }

    /**
     * End any pan/fling still in flight so the pen draws live.
     *
     * <p>Flick to scroll, then start writing before it settles: the canvas was still
     * in navigation, so ink took the frozen-snapshot path, which does not draw the
     * active stroke and blits the freeze through its own matrix. The stroke stayed
     * invisible until it was committed, on a page drawn a moment behind the camera.
     */
    private void settleNavigationForInk() {
        boolean was = navigating || navSnapshotActive || panFlinging
                || !panScroller.isFinished() || overscrollSnapping;
        if (!was) return;
        if (overscrollSnapping) cancelOverscrollSnap();
        stopPanFling();
        setNavigating(false);
        endNavigation();
        invalidate();
    }

    private void stopPanFling() {
        if (panFlinging || !panScroller.isFinished()) {
            // Commit the scroller's current offset before killing it.
            camScrollX = panScroller.getCurrX();
            camScrollY = panScroller.getCurrY();
            applyCamera();
        }
        panFlinging = false;
        panScroller.forceFinished(true);
    }

    /** Stop coasting and settle the scene (no follow-up finger gesture). */
    private void abortPanFling() {
        boolean wasFlinging = panFlinging || !panScroller.isFinished();
        stopPanFling();
        if (wasFlinging && !fingerPanArmed && !pinchScaling) {
            setNavigating(false);
            endNavigation();
        }
    }

    private void startPanFling(float velocityX, float velocityY) {
        if (documentFitsHorizontally()) velocityX = 0f;
        // ScrollView convention: positive fling velocity scrolls content up/left.
        int vx = Math.round(-velocityX);
        int vy = Math.round(-velocityY);
        if (Math.abs(vx) < minFlingVelocity && Math.abs(vy) < minFlingVelocity) {
            setNavigating(false);
            endNavigation();
            return;
        }
        overscrollCharge = 0f;
        beginNavigation();
        setNavigating(true);
        panFlinging = true;

        float[] range = new float[4];
        scrollRange(range);
        // Hard bounds — fling cannot enter add-page overscroll.
        panScroller.fling(
                Math.round(camScrollX), Math.round(camScrollY),
                vx, vy,
                Math.round(range[0]), Math.round(range[1]),
                Math.round(range[2]), Math.round(range[3]));
        postInvalidateOnAnimation();
    }

    @Override
    public void computeScroll() {
        if (!panFlinging) {
            if (!panScroller.isFinished()) panScroller.forceFinished(true);
            return;
        }
        if (!panScroller.computeScrollOffset()) {
            panFlinging = false;
            camScrollX = panScroller.getCurrX();
            camScrollY = panScroller.getCurrY();
            applyCamera();
            setNavigating(false);
            endNavigation();
            invalidate();
            return;
        }
        camScrollX = panScroller.getCurrX();
        camScrollY = panScroller.getCurrY();
        applyCamera();
        invalidate();
        postInvalidateOnAnimation();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w == oldw && h == oldh) return;
        // The in-flight snapshot was captured at the old overscan size; keeping it would
        // draw offset against the new margin. Drop it and redraw from the world.
        cancelNavRefreshCallbacks();
        navSnapshotActive = false;
        updateOverscanMetrics(w, h);
        sceneBackdropDirty = true;
        sceneBackdropReady = false;
        if (document.isOpen()) {
            if (oldw == 0 && w > 0) {
                // First real size. Fitting here would undo a camera restored from the
                // session before the view had been measured.
                if (!cameraRestored) fitDocumentInView();
                else settleCameraX();
            } else if (w > 0 && w != oldw) {
                // Side panels changed the content width. A page that fits re-centres in
                // the new strip; zoomed in past the page width there is nothing to
                // centre, so the scroll is only clamped. It used to be assigned
                // range[0] first and clamped after, which is the same as always
                // slamming to the left edge — that was the jump when a panel opened
                // at high zoom.
                settleCameraX();
                invalidate();
            } else if (h > 0 && h != oldh) {
                invalidate();
            }
        }
    }

    private void updateNavSnapshotTransform() {
        if (!navStartViewMatrix.invert(navInverseStart)) {
            navSnapshotMatrix.reset();
            return;
        }
        // Map pixels captured under startMatrix into current screen space:
        // screen_new = current * inv(start) * screen_old
        // The bitmap's (0,0) is the overscan corner, so shift it back to the screen
        // position it was captured at before applying that transform.
        navSnapshotMatrix.setConcat(viewMatrix, navInverseStart);
        navSnapshotMatrix.preTranslate(-overscanX, -overscanY);
    }

    private void ensureSelDragBitmap(int w, int h) {
        if (selDragBitmap != null
                && selDragBitmap.getWidth() == w
                && selDragBitmap.getHeight() == h
                && !selDragBitmap.isRecycled()) {
            return;
        }
        if (selDragBitmap != null && !selDragBitmap.isRecycled()) {
            selDragBitmap.recycle();
        }
        selDragBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    private void captureSelDragBitmap() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            selDragBitmapReady = false;
            return;
        }
        ensureSelDragBitmap(w, h);
        if (selDragBitmap == null) {
            selDragBitmapReady = false;
            return;
        }
        selDragBitmap.eraseColor(0);
        selDragCanvas.setBitmap(selDragBitmap);
        selDragCanvas.save();
        selDragCanvas.concat(viewMatrix);
        drawSelectedContent(selDragCanvas, viewScale());
        selDragCanvas.restore();
        selDragScreenDx = 0f;
        selDragScreenDy = 0f;
        selDragBitmapReady = true;
    }

    private void mapWorldRectToScreen(RectF world, RectF outScreen) {
        selDragMapPts[0] = world.left;
        selDragMapPts[1] = world.top;
        selDragMapPts[2] = world.right;
        selDragMapPts[3] = world.top;
        selDragMapPts[4] = world.right;
        selDragMapPts[5] = world.bottom;
        selDragMapPts[6] = world.left;
        selDragMapPts[7] = world.bottom;
        viewMatrix.mapPoints(selDragMapPts);
        float minX = selDragMapPts[0], minY = selDragMapPts[1];
        float maxX = selDragMapPts[0], maxY = selDragMapPts[1];
        for (int i = 2; i < 8; i += 2) {
            minX = Math.min(minX, selDragMapPts[i]);
            minY = Math.min(minY, selDragMapPts[i + 1]);
            maxX = Math.max(maxX, selDragMapPts[i]);
            maxY = Math.max(maxY, selDragMapPts[i + 1]);
        }
        outScreen.set(minX, minY, maxX, maxY);
    }

    private void releaseSelDragBitmap() {
        selDragBitmapReady = false;
        selDragScreenDx = 0f;
        selDragScreenDy = 0f;
    }

    private void ensureSelectionBackdrop(boolean force) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureSceneBackdrop(w, h);
        if (sceneBackdrop == null) return;
        if (!force && sceneBackdropReady && !sceneBackdropDirty && sceneBackdropOmitsSelection) {
            return;
        }
        rebuildSceneBackdropNow(/*skipSelected*/ true);
    }

    private void drawSelDragOverlay(Canvas canvas) {
        if (!selDragBitmapReady || selDragBitmap == null) return;
        canvas.drawBitmap(selDragBitmap, selDragScreenDx, selDragScreenDy, selDragPaint);
    }

    private static final class ContentSnap {
        final List<StrokeSnap> strokes = new ArrayList<>();
        final List<ImgSnap> images = new ArrayList<>();
        final List<TextFieldSnap> textFields = new ArrayList<>();
        boolean full = true;
    }


    private static final class StrokeSnap {
        final Stroke stroke;
        final float[] xs, ys, ws;
        final int color;
        final String colorName;
        final boolean presentHidden;
        /** A shape's look: which shape, its fill and line style (edited afterwards too). */
        final int shape, fill, dash;

        StrokeSnap(Stroke s, float[] xs, float[] ys, float[] ws, int color, String colorName,
                   boolean presentHidden) {
            stroke = s;
            this.xs = xs;
            this.ys = ys;
            this.ws = ws;
            this.color = color;
            this.colorName = colorName;
            this.presentHidden = presentHidden;
            shape = s.shape;
            fill = s.fill;
            dash = s.dash;
        }

        StrokeSnap(Stroke s) {
            stroke = s;
            color = s.color;
            colorName = s.colorName;
            presentHidden = s.presentHidden;
            shape = s.shape;
            fill = s.fill;
            dash = s.dash;
            int n = s.samples.size();
            if (s.snapXs != null && s.snapXs.length == n) {
                xs = s.snapXs;
                ys = s.snapYs;
                ws = s.snapWs;
                return;
            }
            xs = new float[n];
            ys = new float[n];
            ws = new float[n];
            for (int i = 0; i < n; i++) {
                Sample p = s.samples.get(i);
                xs[i] = p.x;
                ys[i] = p.y;
                ws[i] = p.width;
            }
            s.snapXs = xs;
            s.snapYs = ys;
            s.snapWs = ws;
        }

        boolean matchesLive() {
            Stroke s = stroke;
            if (s.color != color || s.presentHidden != presentHidden
                    || s.shape != shape || s.fill != fill || s.dash != dash
                    || !java.util.Objects.equals(s.colorName, colorName)) return false;
            if (s.snapXs == xs && s.snapYs == ys && s.snapWs == ws) return true;
            if (s.samples.size() != xs.length) return false;
            for (int i = 0; i < xs.length; i++) {
                Sample p = s.samples.get(i);
                if (p.x != xs[i] || p.y != ys[i] || p.width != ws[i]) return false;
            }
            return true;
        }

        boolean sameAs(StrokeSnap o) {
            return stroke == o.stroke && color == o.color && presentHidden == o.presentHidden
                    && shape == o.shape && fill == o.fill && dash == o.dash
                    && java.util.Objects.equals(colorName, o.colorName)
                    && (xs == o.xs || java.util.Arrays.equals(xs, o.xs))
                    && (ys == o.ys || java.util.Arrays.equals(ys, o.ys))
                    && (ws == o.ws || java.util.Arrays.equals(ws, o.ws));
        }

        void restore() {
            stroke.color = color;
            stroke.colorName = colorName;
            stroke.presentHidden = presentHidden;
            stroke.shape = shape;
            stroke.fill = fill;
            stroke.dash = dash;
            // Grow or shrink sample list to match snapshot length.
            while (stroke.samples.size() > xs.length) {
                stroke.samples.remove(stroke.samples.size() - 1);
            }
            for (int i = 0; i < xs.length; i++) {
                if (i < stroke.samples.size()) {
                    Sample p = stroke.samples.get(i);
                    p.x = xs[i];
                    p.y = ys[i];
                    p.width = ws[i];
                } else {
                    stroke.samples.add(new Sample(xs[i], ys[i], ws[i]));
                }
            }
            stroke.recomputeBounds();
            // The stroke now holds exactly these samples: later snapshots can share them.
            stroke.snapXs = xs;
            stroke.snapYs = ys;
            stroke.snapWs = ws;
        }
    }

    private static final class ImgSnap {
        static final int FLIP_X = 1, FLIP_Y = 2, BEHIND_INK = 4;

        final CanvasImage img;
        final float cx, cy, w, h, rot;
        final boolean presentHidden;
        /** {@link #FLIP_X}, {@link #FLIP_Y}, {@link #BEHIND_INK}. */
        final int flags;

        ImgSnap(CanvasImage i, float cx, float cy, float w, float h, float rot, boolean hidden,
                int flags) {
            img = i;
            this.cx = cx;
            this.cy = cy;
            this.w = w;
            this.h = h;
            this.rot = rot;
            presentHidden = hidden;
            this.flags = flags;
        }

        ImgSnap(CanvasImage i) {
            img = i;
            presentHidden = i.presentHidden;
            cx = i.cx;
            cy = i.cy;
            w = i.width;
            h = i.height;
            rot = i.rotationDeg;
            flags = (i.flipX ? FLIP_X : 0) | (i.flipY ? FLIP_Y : 0)
                    | (i.behindInk ? BEHIND_INK : 0);
        }

        boolean matchesLive() {
            CanvasImage i = img;
            int f = (i.flipX ? FLIP_X : 0) | (i.flipY ? FLIP_Y : 0) | (i.behindInk ? BEHIND_INK : 0);
            return i.cx == cx && i.cy == cy && i.width == w && i.height == h
                    && i.rotationDeg == rot && i.presentHidden == presentHidden && f == flags;
        }

        boolean sameAs(ImgSnap o) {
            return img == o.img && cx == o.cx && cy == o.cy && w == o.w && h == o.h
                    && rot == o.rot && presentHidden == o.presentHidden && flags == o.flags;
        }

        void restore() {
            img.cx = cx;
            img.cy = cy;
            img.width = w;
            img.height = h;
            img.rotationDeg = rot;
            img.presentHidden = presentHidden;
            img.flipX = (flags & FLIP_X) != 0;
            img.flipY = (flags & FLIP_Y) != 0;
            img.behindInk = (flags & BEHIND_INK) != 0;
            img.markDirty();
        }
    }

    private static final class TextFieldSnap {
        final CanvasTextField field;
        final float cx, cy, width, height;
        final boolean userSized;
        final boolean presentHidden;
        /**
         * Text and style, so editing a field is a real undo step (before, its step restored
         * only the box and looked like it did nothing). Null text: a step loaded from a
         * saved history, which never stored it; the text is then left as it is.
         */
        final String text;
        final String fontFamily;
        final int typefaceStyle;
        final float textSize;
        final int color;

        TextFieldSnap(CanvasTextField t, float cx, float cy, float width, float height,
                      boolean userSized, boolean hidden) {
            field = t;
            this.cx = cx;
            this.cy = cy;
            this.width = width;
            this.height = height;
            this.userSized = userSized;
            presentHidden = hidden;
            text = null;
            fontFamily = null;
            typefaceStyle = 0;
            textSize = 0f;
            color = 0;
        }

        TextFieldSnap(CanvasTextField t) {
            field = t;
            presentHidden = t.presentHidden;
            cx = t.cx;
            cy = t.cy;
            width = t.width;
            height = t.height;
            userSized = t.userSized;
            text = t.text;
            fontFamily = t.fontFamily;
            typefaceStyle = t.typefaceStyle;
            textSize = t.textSize;
            color = t.color;
        }

        /** True when the field is still exactly like this. */
        boolean matchesLive() {
            CanvasTextField f = field;
            return f.cx == cx && f.cy == cy && f.width == width && f.height == height
                    && f.userSized == userSized && f.presentHidden == presentHidden
                    && (text == null || (text.equals(f.text)
                            && java.util.Objects.equals(fontFamily, f.fontFamily)
                            && typefaceStyle == f.typefaceStyle && textSize == f.textSize
                            && color == f.color));
        }

        boolean sameAs(TextFieldSnap o) {
            return field == o.field && cx == o.cx && cy == o.cy && width == o.width
                    && height == o.height && userSized == o.userSized
                    && presentHidden == o.presentHidden && text != null && o.text != null
                    && text.equals(o.text) && java.util.Objects.equals(fontFamily, o.fontFamily)
                    && typefaceStyle == o.typefaceStyle && textSize == o.textSize && color == o.color;
        }

        /** Puts the field back; true when its text or style changed (it needs re-rendering). */
        boolean restore() {
            boolean content = false;
            if (text != null) {
                if (!text.equals(field.text)) {
                    field.setText(text);
                    content = true;
                }
                if (!java.util.Objects.equals(fontFamily, field.fontFamily)
                        || typefaceStyle != field.typefaceStyle || textSize != field.textSize
                        || color != field.color) {
                    field.setStyle(fontFamily, typefaceStyle, textSize, color);
                    content = true;
                }
            }
            field.cx = cx;
            field.cy = cy;
            field.width = width;
            field.height = height;
            field.userSized = userSized;
            field.presentHidden = presentHidden;
            field.invalidateLayout();
            return content;
        }
    }

    // ---- Handwriting lines, for recognition ---------------------------------------------

    /** One line (or word group) of handwriting, as plain data for the recogniser. */
    public static final class InkLine {
        /** Identifies exactly these strokes, so unchanged lines are never re-recognised. */
        public final String sig;
        /** Per stroke: its points, world units. */
        public final float[][] xs;
        public final float[][] ys;
        /** Page as the PDF numbers it, and the line's box in that page's unit square. */
        public final int filePage;
        public final float[] rect;
        public final float width;
        public final float height;

        InkLine(String sig, float[][] xs, float[][] ys, int filePage, float[] rect,
                float width, float height) {
            this.sig = sig;
            this.xs = xs;
            this.ys = ys;
            this.filePage = filePage;
            this.rect = rect;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * Groups the ink into lines of writing: strokes of about the same height sitting
     * side by side on the same page. Big drawings and highlighter are left out.
     */
    public List<InkLine> collectInkLines() {
        List<InkLine> out = new ArrayList<>();
        if (!document.isOpen()) return out;
        List<Stroke> cand = new ArrayList<>();
        for (Stroke st : inkStrokes) {
            if (st.brush == BRUSH_HIGHLIGHTER || isDraggedBrush(st.brush)
                    || st.samples.isEmpty() || st.bounds.isEmpty()) continue;
            cand.add(st);
        }
        if (cand.isEmpty()) return out;
        float[] hs = new float[cand.size()];
        int nh = 0;
        for (Stroke st : cand) {
            float h = st.bounds.height();
            if (h > 2f) hs[nh++] = h;
        }
        if (nh == 0) return out;
        java.util.Arrays.sort(hs, 0, nh);
        final float hm = hs[nh / 2];
        // Sketches are not writing.
        cand.removeIf(st -> st.bounds.height() > 4f * hm && st.bounds.width() > 4f * hm);
        int n = cand.size();
        if (n == 0) return out;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        final List<Stroke> cs = cand;
        java.util.Arrays.sort(order, (a, b) -> Float.compare(cs.get(a).bounds.top, cs.get(b).bounds.top));
        int[] page = new int[n];
        for (int i = 0; i < n; i++) {
            RectF b = cand.get(i).bounds;
            page[i] = pageIndexAt(b.centerX(), b.centerY());
        }
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int oi = 0; oi < n; oi++) {
            int i = order[oi];
            RectF a = cand.get(i).bounds;
            for (int oj = oi + 1; oj < n; oj++) {
                int j = order[oj];
                RectF b = cand.get(j).bounds;
                if (b.top > a.bottom + hm) break;
                if (page[i] != page[j]) continue;
                float gap = Math.max(0f, Math.max(a.left, b.left) - Math.min(a.right, b.right));
                if (gap > 1.5f * hm) continue;
                float overlap = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
                boolean sameLine = Math.abs(a.centerY() - b.centerY()) <= 0.9f * hm
                        || overlap >= 0.5f * Math.min(a.height(), b.height());
                if (sameLine) union(parent, i, j);
            }
        }
        java.util.LinkedHashMap<Integer, List<Integer>> groups = new java.util.LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int r = find(parent, i);
            List<Integer> g = groups.get(r);
            if (g == null) {
                g = new ArrayList<>();
                groups.put(r, g);
            }
            g.add(i);
        }
        for (List<Integer> g : groups.values()) {
            RectF box = new RectF(cand.get(g.get(0)).bounds);
            long h = g.size();
            for (int i : g) {
                Stroke st = cand.get(i);
                box.union(st.bounds);
                try {
                    h = h * 1000003L + strokeToJson(st).optString("packed").hashCode();
                } catch (Exception ignored) {
                }
            }
            if (box.height() > 5f * hm) continue;
            int pi = page[g.get(0)];
            if (pi < 0) continue;
            RectF pb = document.pageBounds(pi);
            if (pb == null || pb.width() <= 0 || pb.height() <= 0) continue;
            // Writing order: left to right.
            g.sort((a, b) -> Float.compare(cand.get(a).bounds.left, cand.get(b).bounds.left));
            float[][] xs = new float[g.size()][];
            float[][] ys = new float[g.size()][];
            for (int k = 0; k < g.size(); k++) {
                List<Sample> pts = cand.get(g.get(k)).samples;
                xs[k] = new float[pts.size()];
                ys[k] = new float[pts.size()];
                for (int q = 0; q < pts.size(); q++) {
                    xs[k][q] = pts.get(q).x;
                    ys[k][q] = pts.get(q).y;
                }
            }
            float[] rect = {
                    (box.left - pb.left) / pb.width(), (box.top - pb.top) / pb.height(),
                    box.width() / pb.width(), box.height() / pb.height()};
            out.add(new InkLine(Long.toHexString(h), xs, ys, pi - document.blankPrefix, rect,
                    box.width(), box.height()));
        }
        return out;
    }

    private int pageIndexAt(float x, float y) {
        for (int i = 0; i < document.pageCount; i++) {
            RectF pb = document.pageBounds(i);
            if (pb != null && pb.contains(x, y)) return i;
        }
        return -1;
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) parent[ra] = rb;
    }

    // ---- Undo history kept across closing a document -----------------------------------

    /** Undo steps written to disk per document; redo steps are all kept. */
    private static final int PERSIST_UNDO = 30;

    /**
     * The undo/redo history frozen for saving. Taken on the UI thread; the snapshots
     * it holds are immutable copies, so {@link #encode} can run on any thread.
     */
    public static final class HistoryCapture {
        final String fingerprint;
        final List<ContentSnap> undo = new ArrayList<>();
        final List<ContentSnap> redo = new ArrayList<>();
        final java.util.IdentityHashMap<Stroke, Integer> strokeIds = new java.util.IdentityHashMap<>();
        final List<Integer> strokeBrush = new ArrayList<>();
        /** Tape and shape properties per stroke id (null for other brushes). */
        final List<org.json.JSONObject> strokeExtras = new ArrayList<>();
        final int currentStrokes;
        final java.util.IdentityHashMap<CanvasImage, Integer> imageIds = new java.util.IdentityHashMap<>();
        /** Per image id: its JSON if it is not in the document (deleted, only in history). */
        final List<org.json.JSONObject> imageJson = new ArrayList<>();
        final int currentImages;
        final java.util.IdentityHashMap<CanvasTextField, Integer> textIds = new java.util.IdentityHashMap<>();
        final List<org.json.JSONObject> textJson = new ArrayList<>();
        final int currentTexts;

        private HistoryCapture(CodeCanvasView v) throws Exception {
            fingerprint = v.contentFingerprint();
            for (Stroke st : v.inkStrokes) strokeId(st);
            currentStrokes = strokeIds.size();
            for (CanvasImage img : v.persistedImages()) imageId(img, false);
            currentImages = imageIds.size();
            for (CanvasTextField tf : v.persistedTextFields()) textId(tf, false);
            currentTexts = textIds.size();
            int skip = Math.max(0, v.undoStack.size() - PERSIST_UNDO);
            int i = 0;
            for (ContentSnap snap : v.undoStack) {
                if (i++ >= skip) undo.add(snap);
            }
            redo.addAll(v.redoStack);
            for (List<ContentSnap> list : java.util.Arrays.asList(undo, redo)) {
                for (ContentSnap snap : list) {
                    for (StrokeSnap ss : snap.strokes) strokeId(ss.stroke);
                    for (ImgSnap is : snap.images) imageId(is.img, true);
                    for (TextFieldSnap ts : snap.textFields) textId(ts.field, true);
                }
            }
        }

        public boolean isEmpty() {
            return undo.isEmpty() && redo.isEmpty();
        }

        private void strokeId(Stroke s) {
            if (strokeIds.containsKey(s)) return;
            strokeIds.put(s, strokeIds.size());
            strokeBrush.add(s.brush);
            org.json.JSONObject x = null;
            if (isDraggedBrush(s.brush) || s.dash != LINE_SOLID) {
                x = new org.json.JSONObject();
                try {
                    putStrokeExtras(s, x);
                } catch (Exception ignored) {
                }
            }
            strokeExtras.add(x);
        }

        private void imageId(CanvasImage img, boolean historyOnly) throws Exception {
            if (imageIds.containsKey(img)) return;
            imageIds.put(img, imageIds.size());
            imageJson.add(historyOnly ? img.toJson() : null);
        }

        private void textId(CanvasTextField tf, boolean historyOnly) throws Exception {
            if (textIds.containsKey(tf)) return;
            textIds.put(tf, textIds.size());
            textJson.add(historyOnly ? tf.toJson() : null);
        }

        /** The history as JSON. Stroke shapes shared between steps are stored once. */
        public org.json.JSONObject encode() throws Exception {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("v", 1);
            o.put("fp", fingerprint);
            org.json.JSONArray brushes = new org.json.JSONArray();
            for (int b : strokeBrush) brushes.put(b);
            o.put("strokes", brushes);
            org.json.JSONArray extras = new org.json.JSONArray();
            for (org.json.JSONObject x : strokeExtras) extras.put(x != null ? x : org.json.JSONObject.NULL);
            o.put("strokeExtras", extras);
            o.put("curStrokes", currentStrokes);
            o.put("images", jsonList(imageJson));
            o.put("curImages", currentImages);
            o.put("texts", jsonList(textJson));
            o.put("curTexts", currentTexts);

            // Each distinct (stroke, shape, colour) once; steps list indices into it.
            org.json.JSONArray states = new org.json.JSONArray();
            java.util.HashMap<Long, List<Integer>> byHash = new java.util.HashMap<>();
            java.util.IdentityHashMap<float[], List<Integer>> byArray = new java.util.IdentityHashMap<>();
            List<StrokeSnap> reps = new ArrayList<>();
            org.json.JSONArray undoJson = new org.json.JSONArray();
            org.json.JSONArray redoJson = new org.json.JSONArray();
            for (int pass = 0; pass < 2; pass++) {
                List<ContentSnap> list = pass == 0 ? undo : redo;
                org.json.JSONArray out = pass == 0 ? undoJson : redoJson;
                for (ContentSnap snap : list) {
                    int[] ids = new int[snap.strokes.size()];
                    for (int k = 0; k < ids.length; k++) {
                        ids[k] = stateId(snap.strokes.get(k), states, byHash, byArray, reps);
                    }
                    org.json.JSONObject sj = new org.json.JSONObject();
                    sj.put("full", snap.full);
                    sj.put("s", packInts(ids));
                    org.json.JSONArray im = new org.json.JSONArray();
                    for (ImgSnap is : snap.images) {
                        im.put(new org.json.JSONArray().put(imageIds.get(is.img))
                                .put(is.cx).put(is.cy).put(is.w).put(is.h).put(is.rot)
                                .put(is.presentHidden).put(is.flags));
                    }
                    sj.put("i", im);
                    org.json.JSONArray tx = new org.json.JSONArray();
                    for (TextFieldSnap ts : snap.textFields) {
                        tx.put(new org.json.JSONArray().put(textIds.get(ts.field))
                                .put(ts.cx).put(ts.cy).put(ts.width).put(ts.height)
                                .put(ts.userSized).put(ts.presentHidden));
                    }
                    sj.put("t", tx);
                    out.put(sj);
                }
            }
            o.put("states", states);
            o.put("undo", undoJson);
            o.put("redo", redoJson);
            return o;
        }

        private int stateId(StrokeSnap ss, org.json.JSONArray states,
                            java.util.HashMap<Long, List<Integer>> byHash,
                            java.util.IdentityHashMap<float[], List<Integer>> byArray,
                            List<StrokeSnap> reps) throws Exception {
            int obj = strokeIds.get(ss.stroke);
            // Snapshots of an unchanged stroke share its arrays: match those by identity
            // instead of hashing every sample of every snapshot.
            List<Integer> same = byArray.get(ss.xs);
            if (same != null) {
                for (int id : same) {
                    StrokeSnap r = reps.get(id);
                    if (r.stroke == ss.stroke && r.ys == ss.ys && r.ws == ss.ws
                            && r.color == ss.color && r.presentHidden == ss.presentHidden
                            && java.util.Objects.equals(r.colorName, ss.colorName)) {
                        return id;
                    }
                }
            }
            int id = stateIdByContent(ss, obj, states, byHash, reps);
            if (same == null) {
                same = new ArrayList<>(1);
                byArray.put(ss.xs, same);
            }
            if (!same.contains(id)) same.add(id);
            return id;
        }

        private int stateIdByContent(StrokeSnap ss, int obj, org.json.JSONArray states,
                                     java.util.HashMap<Long, List<Integer>> byHash,
                                     List<StrokeSnap> reps) throws Exception {
            long h = obj;
            h = h * 31 + java.util.Arrays.hashCode(ss.xs);
            h = h * 31 + java.util.Arrays.hashCode(ss.ys);
            h = h * 31 + java.util.Arrays.hashCode(ss.ws);
            h = h * 31 + ss.color;
            h = h * 31 + (ss.presentHidden ? 1 : 0);
            h = h * 31 + (ss.colorName != null ? ss.colorName.hashCode() : 0);
            List<Integer> cands = byHash.get(h);
            if (cands != null) {
                for (int id : cands) {
                    StrokeSnap r = reps.get(id);
                    if (r.stroke == ss.stroke && r.color == ss.color
                            && r.presentHidden == ss.presentHidden
                            && java.util.Objects.equals(r.colorName, ss.colorName)
                            && java.util.Arrays.equals(r.xs, ss.xs)
                            && java.util.Arrays.equals(r.ys, ss.ys)
                            && java.util.Arrays.equals(r.ws, ss.ws)) {
                        return id;
                    }
                }
            } else {
                cands = new ArrayList<>();
                byHash.put(h, cands);
            }
            int id = reps.size();
            reps.add(ss);
            cands.add(id);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(ss.xs.length * 12)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int k = 0; k < ss.xs.length; k++) {
                buf.putFloat(ss.xs[k]);
                buf.putFloat(ss.ys[k]);
                buf.putFloat(ss.ws[k]);
            }
            states.put(new org.json.JSONArray().put(obj)
                    .put(android.util.Base64.encodeToString(buf.array(), android.util.Base64.NO_WRAP))
                    .put(ss.color).put(ss.colorName != null ? ss.colorName : "")
                    .put(ss.presentHidden));
            return id;
        }

        private static org.json.JSONArray jsonList(List<org.json.JSONObject> list) {
            org.json.JSONArray a = new org.json.JSONArray();
            for (org.json.JSONObject j : list) a.put(j != null ? j : org.json.JSONObject.NULL);
            return a;
        }
    }

    private static String packInts(int[] v) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(v.length * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int x : v) buf.putInt(x);
        return android.util.Base64.encodeToString(buf.array(), android.util.Base64.NO_WRAP);
    }

    private static int[] unpackInts(String s) {
        byte[] raw = android.util.Base64.decode(s, android.util.Base64.NO_WRAP);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int[] out = new int[raw.length / 4];
        for (int i = 0; i < out.length; i++) out[i] = buf.getInt();
        return out;
    }

    /** Images as {@link #exportCanvasState} writes them, in the same order. */
    private List<CanvasImage> persistedImages() {
        List<CanvasImage> out = new ArrayList<>();
        for (CanvasImage img : images) {
            if (img == null) continue;
            boolean hasPixels = img.bitmap != null && !img.bitmap.isRecycled();
            if (hasPixels || img.isLive()) out.add(img);
        }
        return out;
    }

    /** Text fields as a reload brings them back, in order. */
    private List<CanvasTextField> persistedTextFields() {
        List<CanvasTextField> out = new ArrayList<>();
        for (CanvasTextField tf : textFields) {
            if (!isAgentPlacedId(tf.id)) out.add(tf);
        }
        return out;
    }

    /**
     * Identifies the document's content, so saved history is only ever put back onto
     * exactly the content it was recorded against (not, say, after an agent edit).
     */
    private String contentFingerprint() throws Exception {
        long h = 17;
        for (Stroke st : inkStrokes) {
            org.json.JSONObject j = strokeToJson(st);
            h = h * 31 + j.optString("packed").hashCode();
            h = h * 31 + st.color;
        }
        List<CanvasImage> imgs = persistedImages();
        for (CanvasImage img : imgs) {
            h = h * 31 + Math.round(img.cx * 10) + 7L * Math.round(img.cy * 10)
                    + 13L * Math.round(img.width * 10) + 29L * Math.round(img.height * 10);
        }
        List<CanvasTextField> tfs = persistedTextFields();
        for (CanvasTextField tf : tfs) h = h * 31 + tf.toJson().toString().hashCode();
        return inkStrokes.size() + "/" + imgs.size() + "/" + tfs.size() + "/" + Long.toHexString(h);
    }

    /**
     * Changes whenever the history (or how much content there is) does: an undo step taken, undone
     * or dropped. Cheap, for telling whether the saved history is still the current one.
     */
    public String historyKey() {
        return undoStack.size() + "/" + redoStack.size() + "/" + System.identityHashCode(undoStack.peekLast())
                + "/" + System.identityHashCode(redoStack.peekLast()) + "/" + inkStrokes.size() + "/"
                + images.size() + "/" + textFields.size();
    }

    /** The current history for saving, or null when there is none. */
    public HistoryCapture captureUndoHistory() {
        if (activeStroke != null) return null;
        try {
            HistoryCapture c = new HistoryCapture(this);
            return c.isEmpty() ? null : c;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Puts saved history back, right after the document's content was loaded. Returns
     * false (and changes nothing) if the content no longer matches what it recorded.
     */
    public boolean restoreUndoHistory(org.json.JSONObject o) {
        if (o == null || o.optInt("v") != 1) return false;
        try {
            if (!o.optString("fp").equals(contentFingerprint())) {
                android.util.Log.i("CodeCanvasView", "undo history skipped: content changed since saved");
                return false;
            }
            org.json.JSONArray brushes = o.getJSONArray("strokes");
            int curS = o.getInt("curStrokes");
            if (curS != inkStrokes.size()) return false;
            Stroke[] strokes = new Stroke[brushes.length()];
            for (int i = 0; i < strokes.length; i++) {
                if (i < curS) {
                    strokes[i] = inkStrokes.get(i);
                } else {
                    strokes[i] = new Stroke(0xFF000000, "");
                    strokes[i].brush = brushes.getInt(i);
                    org.json.JSONArray extras = o.optJSONArray("strokeExtras");
                    org.json.JSONObject x = extras != null ? extras.optJSONObject(i) : null;
                    if (x != null) readStrokeExtras(strokes[i], x);
                }
            }
            CanvasImage[] imgs = restoreObjects(o.getJSONArray("images"), o.getInt("curImages"),
                    persistedImages(), true);
            CanvasTextField[] texts = restoreObjects(o.getJSONArray("texts"), o.getInt("curTexts"),
                    persistedTextFields(), false);
            if (imgs == null || texts == null) return false;

            org.json.JSONArray states = o.getJSONArray("states");
            StrokeSnap[] stateSnaps = new StrokeSnap[states.length()];
            for (int i = 0; i < stateSnaps.length; i++) {
                org.json.JSONArray st = states.getJSONArray(i);
                List<Sample> pts = new ArrayList<>();
                unpackSamples(st.getString(1), pts);
                float[] xs = new float[pts.size()];
                float[] ys = new float[pts.size()];
                float[] ws = new float[pts.size()];
                for (int k = 0; k < xs.length; k++) {
                    xs[k] = pts.get(k).x;
                    ys[k] = pts.get(k).y;
                    ws[k] = pts.get(k).width;
                }
                String name = st.getString(3);
                stateSnaps[i] = new StrokeSnap(strokes[st.getInt(0)], xs, ys, ws, st.getInt(2),
                        name.isEmpty() ? null : name, st.getBoolean(4));
            }
            List<ContentSnap> undo = decodeSnaps(o.getJSONArray("undo"), stateSnaps, imgs, texts);
            List<ContentSnap> redo = decodeSnaps(o.getJSONArray("redo"), stateSnaps, imgs, texts);
            undoStack.clear();
            redoStack.clear();
            historyChanged();
            undoStack.addAll(undo);
            redoStack.addAll(redo);
            historyChanged();
            android.util.Log.i("CodeCanvasView", "undo history restored: " + undo.size()
                    + " undo, " + redo.size() + " redo");
            return true;
        } catch (Exception e) {
            android.util.Log.w("CodeCanvasView", "undo history not restored: " + e.getMessage());
            return false;
        }
    }

    /** Document objects first (by position), then history-only ones rebuilt from JSON. */
    @SuppressWarnings("unchecked")
    private <T> T[] restoreObjects(org.json.JSONArray json, int current, List<T> live,
                                   boolean image) throws Exception {
        if (current != live.size()) return null;
        Object[] out = image ? new CanvasImage[json.length()] : new CanvasTextField[json.length()];
        for (int i = 0; i < out.length; i++) {
            if (i < current) {
                out[i] = live.get(i);
            } else {
                org.json.JSONObject j = json.optJSONObject(i);
                if (j == null) continue;
                out[i] = image ? CanvasImage.fromJson(j) : CanvasTextField.fromJson(j);
            }
        }
        return (T[]) out;
    }

    private static List<ContentSnap> decodeSnaps(org.json.JSONArray arr, StrokeSnap[] states,
                                                 CanvasImage[] imgs, CanvasTextField[] texts)
            throws Exception {
        List<ContentSnap> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject sj = arr.getJSONObject(i);
            ContentSnap snap = new ContentSnap();
            snap.full = sj.getBoolean("full");
            for (int id : unpackInts(sj.getString("s"))) snap.strokes.add(states[id]);
            org.json.JSONArray im = sj.getJSONArray("i");
            for (int k = 0; k < im.length(); k++) {
                org.json.JSONArray e = im.getJSONArray(k);
                CanvasImage img = imgs[e.getInt(0)];
                if (img == null) continue;
                snap.images.add(new ImgSnap(img, (float) e.getDouble(1), (float) e.getDouble(2),
                        (float) e.getDouble(3), (float) e.getDouble(4), (float) e.getDouble(5),
                        e.getBoolean(6), e.optInt(7, 0)));
            }
            org.json.JSONArray tx = sj.getJSONArray("t");
            for (int k = 0; k < tx.length(); k++) {
                org.json.JSONArray e = tx.getJSONArray(k);
                CanvasTextField tf = texts[e.getInt(0)];
                if (tf == null) continue;
                snap.textFields.add(new TextFieldSnap(tf, (float) e.getDouble(1),
                        (float) e.getDouble(2), (float) e.getDouble(3), (float) e.getDouble(4),
                        e.getBoolean(5), e.getBoolean(6)));
            }
            out.add(snap);
        }
        return out;
    }

    private ContentSnap captureContent() {
        ContentSnap snap = new ContentSnap();
        snap.full = true;
        for (Stroke s : inkStrokes) snap.strokes.add(new StrokeSnap(s));
        for (CanvasImage img : images) snap.images.add(new ImgSnap(img));
        for (CanvasTextField tf : textFields) snap.textFields.add(new TextFieldSnap(tf));
        return snap;
    }

    private void restoreContent(ContentSnap snap) {
        if (snap == null) return;
        clearSelection();
        inkStrokes.clear();
        for (StrokeSnap s : snap.strokes) {
            s.restore();
            inkStrokes.add(s.stroke);
        }
        images.clear();
        for (ImgSnap s : snap.images) {
            s.restore();
            images.add(s.img);
        }
        textFields.clear();
        for (TextFieldSnap t : snap.textFields) {
            if (t.restore()) maybeRequestLatexRender(t.field);
            textFields.add(t.field);
        }
        markSceneDirty();
        notifyContentChanged();
        invalidate();
    }

    private ContentSnap snapshotSelectionGeometry() {
        ContentSnap snap = new ContentSnap();
        snap.full = false;
        for (Stroke st : selectedStrokes) snap.strokes.add(new StrokeSnap(st));
        for (CanvasImage img : selectedImages) snap.images.add(new ImgSnap(img));
        for (CanvasTextField tf : selectedTextFields) snap.textFields.add(new TextFieldSnap(tf));
        return snap;
    }

    private void restoreGeometry(ContentSnap snap) {
        if (snap == null) return;
        for (StrokeSnap st : snap.strokes) st.restore();
        for (ImgSnap im : snap.images) im.restore();
        for (TextFieldSnap tf : snap.textFields) {
            if (tf.restore()) maybeRequestLatexRender(tf.field);
        }
        if (hasSelection()) {
            // Undo/redo of a move or transform: the box follows the items back. The
            // frame is only rebuilt on demand, so it stayed where the move left it.
            releaseSelDragBitmap();
            recomputeSelectionFrame();
            notifySelectionLayout();
        }
        markSceneDirty();
        invalidate();
    }

    private float pressureOf(MotionEvent event, int pointerIndex, int historical) {
        float p;
        if (historical >= 0) {
            p = event.getHistoricalPressure(pointerIndex, historical);
        } else {
            p = event.getPressure(pointerIndex);
        }
        if (!(p > 0f) || Float.isNaN(p)) {
            float axis = event.getAxisValue(MotionEvent.AXIS_PRESSURE, pointerIndex);
            if (axis > 0f && !Float.isNaN(axis)) p = axis;
            else p = 0.55f;
        }
        if (p < 0.05f) p = 0.05f;
        if (p > 1.2f) p = 1.2f;
        return Math.min(1f, p);
    }

    private float worldWidthForPressure(float pressure) {
        // Fixed world-space width — zoom changes how large it looks on screen,
        // not the stroke thickness stored on the canvas.
        float varied = baseThicknessPx * (0.4f + 0.8f * pressure);
        if (pressureSensitivity <= 0.001f) return baseThicknessPx;
        return baseThicknessPx + (varied - baseThicknessPx) * pressureSensitivity;
    }

    private void addSample(Stroke stroke, float worldX, float worldY, float pressure) {
        float rawW = worldWidthForPressure(pressure);
        // The pen-down reading only stands for a tap (a single-sample dot). Once the pen
        // moves, smoothing starts from the moving pen's pressure, not from the touch-down.
        if (inkSmoothedWidth < 0f || stroke.samples.size() == 1) inkSmoothedWidth = rawW;
        else inkSmoothedWidth += (rawW - inkSmoothedWidth) * WIDTH_SMOOTH;
        float width = inkSmoothedWidth;

        if (!stroke.samples.isEmpty()) {
            Sample last = stroke.samples.get(stroke.samples.size() - 1);
            float dx = worldX - last.x;
            float dy = worldY - last.y;
            float minDist = MIN_SAMPLE_DIST_PX / Math.max(0.01f, viewScale());
            if (dx * dx + dy * dy < minDist * minDist) {
                // Keep the tip live for drawing, but never move a committed sample —
                // rewriting last.x/y used to erase the path between samples and leave
                // straight chords instead of the curve the pen actually traced.
                inkTipX = worldX;
                inkTipY = worldY;
                inkTipW = width;
                inkHasTip = true;
                return;
            }
        }
        inkHasTip = false;
        stroke.samples.add(new Sample(worldX, worldY, width));
        int count = stroke.samples.size();
        if (count > 1 && count <= START_SETTLE_SAMPLES) {
            // A young stroke starts at the width it is settling into: no blob at the start.
            for (int i = 0; i < count - 1; i++) stroke.samples.get(i).width = width;
        }
        if (stroke == activeStroke) fireLiveStroke();
    }

    private long lastLiveStrokeFire;

    /** While drawing, tell the presentation (at most ~30×/s) so the slide follows the pen. */
    private void fireLiveStroke() {
        if (sceneChangedHook == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastLiveStrokeFire < 33) return;
        lastLiveStrokeFire = now;
        fireSceneChanged(true);
    }

    private void beginInkPointer(MotionEvent event, int index) {
        inkPointerId = event.getPointerId(index);
        inkSmoothedWidth = -1f;
        inkHasTip = false;
        if (Build.VERSION.SDK_INT >= 30) {
            // Higher-rate MOVE delivery while inking — fewer gaps between samples.
            try {
                requestUnbufferedDispatch(event);
            } catch (Exception ignored) {
            }
        }
    }

    private void clearInkPointer() {
        inkPointerId = -1;
        inkSmoothedWidth = -1f;
        inkHasTip = false;
    }

    /** Draw the in-progress stroke including the ephemeral tip. */
    private void drawActiveStroke(Canvas canvas) {
        if (activeStroke == null) return;
        if (drawShapeMorph(canvas, activeStroke)) return;
        int from = activeStroke.brush == BRUSH_INK ? extendLiveGeom(activeStroke) : 0;
        if (inkHasTip) activeStroke.samples.add(new Sample(inkTipX, inkTipY, inkTipW));
        if (activeStroke.brush != BRUSH_INK) {
            // Its samples still change: build the effect fresh, never cache it.
            drawEffectStroke(canvas, activeStroke, strokePaint, true);
        } else if (activeStroke.dash != LINE_SOLID) {
            drawDashedStroke(canvas, activeStroke, strokePaint, true);
        } else {
            Paint ink = strokePaint;
            int core = PASS_PLAIN;
            if (needsPenOutline(activeStroke)) {
                drawLiveGeom(canvas, ink, PenOutline.color(), PASS_OUTLINE);
                drawStrokeSegmentsPass(canvas, activeStroke, ink, strokeDrawPath,
                        PenOutline.color(), PASS_OUTLINE, from);
                core = PASS_CORE;
            }
            drawLiveGeom(canvas, ink, activeStroke.color, core);
            drawStrokeSegmentsPass(canvas, activeStroke, ink, strokeDrawPath,
                    activeStroke.color, core, from);
        }
        if (inkHasTip) activeStroke.samples.remove(activeStroke.samples.size() - 1);
    }

    // The settled part of the stroke under the pen, batched into a few paths the way a
    // finished stroke is. Drawing every segment as its own path each frame made a long
    // stroke slower with every sample — the writing lagged further behind the pen the
    // longer the line got.
    private Stroke liveGeomStroke;
    private int liveGeomVersion;
    /** Pieces [0, liveGeomPieces) are in {@link #liveGeomPaths}. */
    private int liveGeomPieces;
    /** The sample the last cached piece ends on — a different object means a new curve. */
    private Sample liveGeomAnchor;
    private final ArrayList<Path> liveGeomPaths = new ArrayList<>();
    private float[] liveGeomWidths = new float[16];
    private int liveGeomRun;
    /** Pieces left live behind the pen: their samples (and widths) may still change. */
    private static final int LIVE_GEOM_TAIL = 4;
    /** Pieces per cached path, so appending never re-tessellates one huge path. */
    private static final int LIVE_GEOM_RUN = 48;

    /**
     * Brings the cached pieces of {@code s} up to just behind the pen and returns the
     * first piece still to be drawn per segment.
     */
    private int extendLiveGeom(Stroke s) {
        List<Sample> pts = s.samples;
        int n = pts.size();
        boolean valid = liveGeomStroke == s
                && liveGeomVersion == strokeGeomVersion
                && liveGeomPieces < n
                && pts.get(liveGeomPieces) == liveGeomAnchor;
        if (!valid) {
            liveGeomStroke = s;
            liveGeomVersion = strokeGeomVersion;
            liveGeomPieces = 0;
            liveGeomAnchor = null;
            liveGeomPaths.clear();
            liveGeomRun = 0;
        }
        if (n <= START_SETTLE_SAMPLES + LIVE_GEOM_TAIL) return liveGeomPieces;
        int target = n - LIVE_GEOM_TAIL;
        float follow = strokeFollow;
        for (int i = liveGeomPieces; i < target; i++) {
            Path cur = liveGeomPaths.isEmpty() ? null : liveGeomPaths.get(liveGeomPaths.size() - 1);
            float curW = cur == null ? -1f : liveGeomWidths[liveGeomPaths.size() - 1];
            if (i == 0) {
                Sample p0 = pts.get(0);
                Sample p1 = pts.get(1);
                cur = startLiveGeomPath(p0.x, p0.y, (p0.width + p1.width) * 0.5f);
                cur.lineTo((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f);
                liveGeomRun = 1;
                continue;
            }
            Sample a = pts.get(i);
            Sample b = pts.get(i + 1);
            Sample prev = pts.get(i - 1);
            float x0 = (prev.x + a.x) * 0.5f;
            float y0 = (prev.y + a.y) * 0.5f;
            float x1 = (a.x + b.x) * 0.5f;
            float y1 = (a.y + b.y) * 0.5f;
            float ctrlX = a.x + ((2f * a.x - (x0 + x1) * 0.5f) - a.x) * follow;
            float ctrlY = a.y + ((2f * a.y - (y0 + y1) * 0.5f) - a.y) * follow;
            if (cur == null || liveGeomRun >= LIVE_GEOM_RUN
                    || Math.abs(a.width - curW) > curW * GEOM_WIDTH_TOLERANCE) {
                cur = startLiveGeomPath(x0, y0, a.width);
                liveGeomRun = 0;
            }
            cur.quadTo(ctrlX, ctrlY, x1, y1);
            liveGeomRun++;
        }
        if (target > liveGeomPieces) {
            liveGeomPieces = target;
            liveGeomAnchor = pts.get(target);
        }
        return liveGeomPieces;
    }

    private Path startLiveGeomPath(float x, float y, float width) {
        int k = liveGeomPaths.size();
        if (k == liveGeomWidths.length) {
            liveGeomWidths = java.util.Arrays.copyOf(liveGeomWidths, k * 2);
        }
        Path p = new Path();
        p.moveTo(x, y);
        liveGeomPaths.add(p);
        liveGeomWidths[k] = width;
        return p;
    }

    private void drawLiveGeom(Canvas canvas, Paint ink, int color, int pass) {
        if (liveGeomPieces == 0 || liveGeomStroke != activeStroke) return;
        ink.setColor(color);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        for (int i = 0; i < liveGeomPaths.size(); i++) {
            ink.setStrokeWidth(wide(liveGeomWidths[i], pass));
            canvas.drawPath(liveGeomPaths.get(i), ink);
        }
    }

    // ---- Effect brushes ---------------------------------------------------------------

    static final int BRUSH_INK = 0;
    static final int BRUSH_GLOW = 1;
    static final int BRUSH_RAINBOW = 2;
    static final int BRUSH_HIGHLIGHTER = 3;
    static final int BRUSH_CALLIGRAPHY = 4;
    static final int BRUSH_SPRAY = 5;
    static final int BRUSH_SPARKLE = 6;
    /** Masking tape laid over content; a tap lifts it to show what is underneath. */
    static final int BRUSH_TAPE = 7;
    /** A ready-made shape ({@link ShapeLibrary}) with a fill and a border. */
    static final int BRUSH_SHAPE = 8;
    static final int BRUSH_COUNT = 9;
    /** Saved names; the index is the brush. */
    static final String[] BRUSH_KEYS = {
            "ink", "glow", "rainbow", "highlighter", "calligraphy", "spray", "sparkle", "tape", "shape"
    };
    static final String[] BRUSH_LABELS = {
            "Ink", "Glow", "Rainbow", "Highlighter", "Calligraphy", "Spray", "Sparkle", "Tape", "Shape"
    };

    /** Brushes the pen menu offers; the others are tools of their own or retired. */
    static boolean isPenBrush(int b) {
        return b != BRUSH_HIGHLIGHTER && b != BRUSH_CALLIGRAPHY && b != BRUSH_TAPE && b != BRUSH_SHAPE;
    }

    /** Dragged out start to end instead of traced: tape and shapes. */
    static boolean isDraggedBrush(int b) {
        return b == BRUSH_TAPE || b == BRUSH_SHAPE;
    }

    static int brushFromKey(String key) {
        for (int i = 0; i < BRUSH_KEYS.length; i++) {
            if (BRUSH_KEYS[i].equals(key)) return i;
        }
        return BRUSH_INK;
    }

    /** How far past the line an effect reaches, as a multiple of its half-width. */
    private static float brushReach(int brush) {
        switch (brush) {
            case BRUSH_GLOW: return GLOW_REACH;
            case BRUSH_SPARKLE: return 7.5f;
            case BRUSH_SPRAY: return 6.5f;
            case BRUSH_HIGHLIGHTER: return 3.4f;
            case BRUSH_CALLIGRAPHY: return 2.0f;
            case BRUSH_TAPE: return 1.15f;
            default: return 1f;
        }
    }

    /** Brush for new strokes. */
    private int brush = BRUSH_INK;

    public void setBrush(int b) {
        brush = b >= 0 && b < BRUSH_COUNT ? b : BRUSH_INK;
    }

    public int getBrush() {
        return brush;
    }

    /** A stroke's samples, copied so they can be read off the UI thread. */
    static final class InkCopy {
        final int color;
        final float[] xs, ys, ws;

        InkCopy(int color, float[] xs, float[] ys, float[] ws) {
            this.color = color;
            this.xs = xs;
            this.ys = ys;
            this.ws = ws;
        }
    }

    /** The selected handwriting, in world coordinates; {@code bounds} gets its extent. */
    public List<InkCopy> selectedInk(RectF bounds) {
        List<InkCopy> out = new ArrayList<>();
        bounds.setEmpty();
        for (Stroke s : selectedStrokes) {
            if (s.samples.isEmpty() || s.brush == BRUSH_TAPE || s.brush == BRUSH_SHAPE) continue;
            int n = s.samples.size();
            float[] xs = new float[n], ys = new float[n], ws = new float[n];
            for (int i = 0; i < n; i++) {
                Sample p = s.samples.get(i);
                xs[i] = p.x;
                ys[i] = p.y;
                ws[i] = p.width;
            }
            out.add(new InkCopy(s.color, xs, ys, ws));
            if (bounds.isEmpty()) bounds.set(s.bounds);
            else bounds.union(s.bounds);
        }
        return out;
    }

    /**
     * Draws a short wave with {@code b} in {@code color} into a w×h area — the brush
     * picker's previews use the very same drawing code as the canvas.
     */
    public void drawBrushPreview(Canvas c, int b, int color, float width, float w, float h) {
        Stroke st = new Stroke(color, "preview");
        st.brush = b;
        int n = 48;
        float padX = width * 4f;
        for (int i = 0; i < n; i++) {
            float t = i / (float) (n - 1);
            float x = padX + t * (w - 2 * padX);
            float y = h / 2f + (float) Math.sin(t * Math.PI * 2.0) * h * 0.22f;
            st.samples.add(new Sample(x, y, width));
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (b == BRUSH_INK) {
            drawStrokeSegments(c, st, p, new Path());
        } else {
            drawEffectStroke(c, st, p, true);
        }
    }

    private void drawEffectStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        switch (s.brush) {
            case BRUSH_GLOW: drawGlowStroke(canvas, s, ink, live); break;
            case BRUSH_RAINBOW: drawRainbowStroke(canvas, s, ink, live); break;
            case BRUSH_HIGHLIGHTER: drawHighlighterStroke(canvas, s, ink, live); break;
            case BRUSH_CALLIGRAPHY: drawCalligraphyStroke(canvas, s, ink, live); break;
            case BRUSH_SPRAY: drawSprayStroke(canvas, s, ink, live); break;
            case BRUSH_SPARKLE: drawSparkleStroke(canvas, s, ink, live); break;
            case BRUSH_TAPE: drawTapeStroke(canvas, s, ink, live); break;
            case BRUSH_SHAPE: drawShapeStroke(canvas, s, ink, live); break;
            default: drawStrokeSegments(canvas, s, ink, strokeDrawPath); break;
        }
    }

    /** Cached effect geometry for a finished stroke, or null to (re)build it. */
    private StrokeGeom effectGeom(Stroke s, boolean live) {
        if (live) return null;
        StrokeGeom g = s.geom;
        return g != null && g.version == strokeGeomVersion ? g : null;
    }

    private static float averageWidth(List<Sample> pts) {
        float sum = 0f;
        for (Sample p : pts) sum += p.width;
        return pts.isEmpty() ? 1f : sum / pts.size();
    }

    private static int argb(int alpha, int rgb) {
        return (Math.max(0, Math.min(255, alpha)) << 24) | (rgb & 0x00FFFFFF);
    }

    private static int towardWhite(int rgb, float amount) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        r += Math.round((255 - r) * amount);
        g += Math.round((255 - g) * amount);
        b += Math.round((255 - b) * amount);
        return (r << 16) | (g << 8) | b;
    }

    /**
     * Walks the stroke's polyline and reports a point every {@code step} of length:
     * x, y, unit direction and arc length. Positions only depend on the samples so
     * far, so a stroke still being drawn keeps what it already showed.
     */
    private interface ArcVisitor {
        void at(int k, float x, float y, float dx, float dy, float arc);
    }

    private static void walkArc(List<Sample> pts, float step, ArcVisitor v) {
        if (pts.isEmpty() || step <= 0f) return;
        Sample first = pts.get(0);
        // The start always counts: a stroke whose points all coincide (just begun, or a
        // dot) still gets one — callers may rely on at least one point.
        v.at(0, first.x, first.y, 1f, 0f, 0f);
        float next = step;
        float arc = 0f;
        int k = 1;
        if (pts.size() == 1) return;
        for (int i = 1; i < pts.size(); i++) {
            Sample a = pts.get(i - 1);
            Sample b = pts.get(i);
            float sx = b.x - a.x;
            float sy = b.y - a.y;
            float len = (float) Math.hypot(sx, sy);
            if (len < 1e-4f) continue;
            float ux = sx / len;
            float uy = sy / len;
            while (next <= arc + len) {
                float t = next - arc;
                v.at(k++, a.x + ux * t, a.y + uy * t, ux, uy, next);
                next += step;
            }
            arc += len;
        }
    }

    /** Stable per-stroke seed, so scatter looks the same on every redraw. */
    private static long strokeSeed(Stroke s) {
        Sample f = s.samples.get(0);
        return ((long) Float.floatToIntBits(f.x) * 31L) ^ Float.floatToIntBits(f.y) ^ s.color;
    }

    /** Small, fast, well-mixed hash → [0, 1). */
    private static float hash01(long seed, int k, int salt) {
        long z = seed + k * 0x9E3779B97F4A7C15L + salt * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z = z ^ (z >>> 31);
        return (z >>> 40) / (float) (1L << 24);
    }

    private void drawPointBatches(Canvas canvas, Paint ink, StrokeGeom g, int rgb) {
        if (g.dots == null) return;
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < g.dots.length; i++) {
            if (g.dots[i].length == 0) continue;
            ink.setColor(argb(g.dotAlphas[i], rgb));
            ink.setStrokeWidth(g.dotSizes[i]);
            canvas.drawPoints(g.dots[i], ink);
        }
    }

    // Rainbow: the hue cycles along the stroke's length.
    private void drawRainbowStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.segs == null) {
            float width = averageWidth(pts);
            // One full cycle about every 40 line widths.
            float cycle = Math.max(8f, width * 40f);
            float step = Math.max(0.5f, width * 0.6f);
            List<float[]> pos = new ArrayList<>();
            walkArc(pts, step, (k, x, y, dx, dy, arc) -> pos.add(new float[]{x, y, arc}));
            if (pos.size() == 1) pos.add(new float[]{pos.get(0)[0] + 0.01f, pos.get(0)[1], 0f});
            Sample last = pts.get(pts.size() - 1);
            float[] tail = pos.get(pos.size() - 1);
            if (Math.hypot(last.x - tail[0], last.y - tail[1]) > 0.05f) {
                pos.add(new float[]{last.x, last.y, tail[2] + step});
            }
            int n = pos.size() - 1;
            float[] segs = new float[n * 4];
            int[] colors = new int[n];
            float[] hsv = {0f, 0.78f, 1f};
            for (int i = 0; i < n; i++) {
                float[] a = pos.get(i);
                float[] b = pos.get(i + 1);
                segs[i * 4] = a[0];
                segs[i * 4 + 1] = a[1];
                segs[i * 4 + 2] = b[0];
                segs[i * 4 + 3] = b[1];
                hsv[0] = ((a[2] / cycle) * 360f) % 360f;
                colors[i] = android.graphics.Color.HSVToColor(hsv);
            }
            g = new StrokeGeom(new Path[0], new float[]{width}, strokeGeomVersion);
            g.segs = segs;
            g.segColors = colors;
            if (!live) s.geom = g;
        }
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeWidth(g.widths[0]);
        int alpha = (s.color >>> 24) & 0xFF;
        for (int i = 0; i < g.segColors.length; i++) {
            ink.setColor(argb(alpha, g.segColors[i]));
            canvas.drawLine(g.segs[i * 4], g.segs[i * 4 + 1], g.segs[i * 4 + 2], g.segs[i * 4 + 3], ink);
        }
    }

    /** The highlighter's chisel: this much taller than the pen width, and this thick across. */
    private static final float HIGHLIGHT_NIB_H = 3.2f;
    private static final float HIGHLIGHT_NIB_W = 0.28f;

    /**
     * Highlighter: a flat chisel nib held upright, swept along the stroke — flat ends,
     * even width, no round tip. It is one filled shape, so its own overlaps do not
     * darken, and it lies under the handwriting and text, on the page.
     */
    private void drawHighlighterStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.fill == null) {
            float h = averageWidth(pts) * HIGHLIGHT_NIB_H * 0.5f;
            float w = Math.max(0.5f, h * 2f * HIGHLIGHT_NIB_W * 0.5f);
            Path fill = new Path();
            fill.setFillType(Path.FillType.WINDING);
            float[] hull = new float[16];
            Sample prev = null;
            for (Sample b : pts) {
                if (prev == null) {
                    fill.addRect(b.x - w, b.y - h, b.x + w, b.y + h, Path.Direction.CW);
                } else if (prev.x != b.x || prev.y != b.y) {
                    addNibSweep(fill, prev.x, prev.y, b.x, b.y, w, h, hull);
                }
                prev = b;
            }
            g = new StrokeGeom(new Path[0], new float[]{averageWidth(pts)}, strokeGeomVersion);
            g.fill = fill;
            if (!live) s.geom = g;
        }
        // Plain translucent ink. It is drawn under the handwriting and text (see
        // drawSceneWorld), so it only ever colours the page, as a real highlighter does.
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(argb(Math.round(((s.color >>> 24) & 0xFF) * HIGHLIGHT_ALPHA), s.color));
        canvas.drawPath(g.fill, ink);
        ink.setStyle(Paint.Style.STROKE);
    }

    /** How much of the highlighter's colour shows: enough on white paper, never hiding text. */
    private static final float HIGHLIGHT_ALPHA = 0.42f;

    /** The area an upright w×h nib (half sizes) sweeps from (ax,ay) to (bx,by): a hexagon. */
    private static void addNibSweep(Path out, float ax, float ay, float bx, float by,
                                    float w, float h, float[] pts) {
        // The 8 corners of the nib at both ends; their convex hull is the swept area.
        float[] cx = {-w, w, w, -w};
        float[] cy = {-h, -h, h, h};
        for (int i = 0; i < 4; i++) {
            pts[i * 2] = ax + cx[i];
            pts[i * 2 + 1] = ay + cy[i];
            pts[8 + i * 2] = bx + cx[i];
            pts[8 + i * 2 + 1] = by + cy[i];
        }
        convexHullInto(out, pts, 8);
    }

    /** Monotone-chain convex hull of {@code n} points (x,y pairs), added as one closed polygon. */
    private static void convexHullInto(Path out, float[] p, int n) {
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> p[a * 2] != p[b * 2]
                ? Float.compare(p[a * 2], p[b * 2]) : Float.compare(p[a * 2 + 1], p[b * 2 + 1]));
        int[] hull = new int[2 * n];
        int k = 0;
        for (int t = 0; t < n; t++) {
            int i = idx[t];
            while (k >= 2 && cross(p, hull[k - 2], hull[k - 1], i) <= 0) k--;
            hull[k++] = i;
        }
        for (int t = n - 2, lower = k + 1; t >= 0; t--) {
            int i = idx[t];
            while (k >= lower && cross(p, hull[k - 2], hull[k - 1], i) <= 0) k--;
            hull[k++] = i;
        }
        k--;  // last point repeats the first
        if (k < 3) return;
        out.moveTo(p[hull[0] * 2], p[hull[0] * 2 + 1]);
        for (int i = 1; i < k; i++) out.lineTo(p[hull[i] * 2], p[hull[i] * 2 + 1]);
        out.close();
    }

    private static float cross(float[] p, int o, int a, int b) {
        return (p[a * 2] - p[o * 2]) * (p[b * 2 + 1] - p[o * 2 + 1])
                - (p[a * 2 + 1] - p[o * 2 + 1]) * (p[b * 2] - p[o * 2]);
    }

    // ---- Line styles -------------------------------------------------------------------

    static final int LINE_SOLID = 0, LINE_DASHED = 1, LINE_DOTTED = 2, LINE_DASH_DOT = 3,
            LINE_LONG_DASH = 4;
    static final int LINE_STYLE_COUNT = 5;
    static final String[] LINE_STYLE_LABELS = {"Solid", "Dashed", "Dotted", "Dash-dot", "Long dash"};

    /** Line style for new pen strokes. */
    private int lineStyle = LINE_SOLID;

    public void setLineStyle(int style) {
        lineStyle = Math.max(0, Math.min(LINE_STYLE_COUNT - 1, style));
    }

    /**
     * The dash pattern for a style at a line width: dashes and gaps grow with the line, so
     * a thick dashed line looks like a thin one scaled up. Null for solid.
     */
    static android.graphics.DashPathEffect dashEffect(int style, float width) {
        float w = Math.max(0.6f, width);
        switch (style) {
            case LINE_DASHED: return new android.graphics.DashPathEffect(new float[]{w * 3f, w * 2.4f}, 0f);
            // Round caps turn a near-zero dash into a dot one line-width across.
            case LINE_DOTTED: return new android.graphics.DashPathEffect(new float[]{0.01f, w * 2.2f}, 0f);
            case LINE_DASH_DOT:
                return new android.graphics.DashPathEffect(new float[]{w * 3.4f, w * 2.2f, 0.01f, w * 2.2f}, 0f);
            case LINE_LONG_DASH: return new android.graphics.DashPathEffect(new float[]{w * 7f, w * 2.8f}, 0f);
            default: return null;
        }
    }

    /**
     * A styled pen stroke: one smoothed path at the stroke's mean width, with the dash
     * pattern laid along all of it (pieces of different width would each restart it).
     */
    private void drawDashedStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.paths.length != 1) {
            g = new StrokeGeom(new Path[]{buildGlowPath(pts, strokeFollow)},
                    new float[]{averageWidth(pts)}, strokeGeomVersion);
            if (!live) s.geom = g;
        }
        float w = g.widths[0];
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        ink.setStrokeWidth(w);
        ink.setColor(s.color);
        ink.setPathEffect(dashEffect(s.dash, w));
        canvas.drawPath(g.paths[0], ink);
        ink.setPathEffect(null);
    }

    // ---- Tape and shapes -------------------------------------------------------------

    /** Tape height per unit of pen size. */
    private static final float TAPE_HEIGHT_PER_PX = 6f;
    /** A tap with the shape tool places one this big on screen. */
    private static final float DEFAULT_SHAPE_PX = 140f;

    private int shapeKind = ShapeLibrary.RECTANGLE;
    private int shapeDash = LINE_SOLID;

    public void setShapeDash(int style) {
        shapeDash = Math.max(0, Math.min(LINE_STYLE_COUNT - 1, style));
    }
    private int shapeFill = 0;
    private int shapeBorderColor = 0xFF4C8DFF;
    private float shapeBorderWidth = 3f;

    /** What the shape tool draws next: which shape, fill (0 = none), border colour and width. */
    public void setShapeStyle(int kind, int fill, int borderColor, float borderWidth) {
        shapeKind = ShapeLibrary.clamp(kind);
        shapeFill = fill;
        shapeBorderColor = borderColor;
        shapeBorderWidth = Math.max(0f, Math.min(40f, borderWidth));
    }

    /**
     * Tape: a straight strip from where the pen went down to where it lifted, its ends
     * torn. It covers whatever is under it; lifted ({@link Stroke#revealed}) it shrinks to
     * a faint tint and a dashed edge so the content shows and the tape can be found again.
     */
    private void drawTapeStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.fill == null) {
            g = new StrokeGeom(new Path[0], new float[]{pts.get(0).width}, strokeGeomVersion);
            g.fill = tapePath(pts.get(0), pts.get(pts.size() - 1));
            if (!live) s.geom = g;
        }
        float h = pts.get(0).width;
        ink.setStyle(Paint.Style.FILL);
        if (s.revealed) {
            ink.setColor(argb(34, s.color));
            canvas.drawPath(g.fill, ink);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(Math.max(0.6f, h * 0.035f));
            ink.setColor(argb(150, s.color));
            ink.setPathEffect(new android.graphics.DashPathEffect(new float[]{h * 0.14f, h * 0.1f}, 0f));
            canvas.drawPath(g.fill, ink);
            ink.setPathEffect(null);
            return;
        }
        ink.setColor(s.color | 0xFF000000);
        canvas.drawPath(g.fill, ink);
        // A sheen along the middle and darker edges, so it reads as tape, not a box.
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(Math.max(0.6f, h * 0.05f));
        ink.setColor(argb(40, 0x000000));
        canvas.drawPath(g.fill, ink);
        ink.setStyle(Paint.Style.FILL);
    }

    /** The tape's outline between two points, ends torn in a zigzag. */
    private static Path tapePath(Sample a, Sample b) {
        float h = a.width;
        float hh = h * 0.5f;
        float dx = b.x - a.x, dy = b.y - a.y;
        float len = (float) Math.hypot(dx, dy);
        float ux, uy;
        if (len < 1e-3f) {
            ux = 1f;
            uy = 0f;
            len = h;
        } else {
            ux = dx / len;
            uy = dy / len;
        }
        float bx = a.x + ux * len, by = a.y + uy * len;
        float nx = -uy, ny = ux;
        float tooth = h * 0.07f;
        int teeth = 6;
        Path p = new Path();
        p.moveTo(a.x + nx * hh, a.y + ny * hh);
        p.lineTo(bx + nx * hh, by + ny * hh);
        for (int k = 1; k < teeth; k++) {
            float off = hh - k * h / teeth;
            float along = (k % 2 == 1) ? tooth : 0f;
            p.lineTo(bx + nx * off + ux * along, by + ny * off + uy * along);
        }
        p.lineTo(bx - nx * hh, by - ny * hh);
        p.lineTo(a.x - nx * hh, a.y - ny * hh);
        for (int k = 1; k < teeth; k++) {
            float off = -hh + k * h / teeth;
            float along = (k % 2 == 1) ? -tooth : 0f;
            p.lineTo(a.x + nx * off + ux * along, a.y + ny * off + uy * along);
        }
        p.close();
        return p;
    }

    private static boolean tapeContains(Stroke s, float x, float y, float r) {
        if (s.samples.isEmpty()) return false;
        Sample a = s.samples.get(0), b = s.samples.get(s.samples.size() - 1);
        float h = a.width;
        float dx = b.x - a.x, dy = b.y - a.y;
        float len = (float) Math.hypot(dx, dy);
        if (len < 1e-3f) {
            dx = 1f;
            dy = 0f;
            len = h;
        } else {
            dx /= len;
            dy /= len;
        }
        float px = x - a.x, py = y - a.y;
        float along = px * dx + py * dy;
        float across = Math.abs(-px * dy + py * dx);
        return along >= -r - h * 0.07f && along <= len + r + h * 0.07f && across <= h * 0.5f + r;
    }

    /** The unit square → the shape's frame: corners A, B (A + width) and C (A + height). */
    private static boolean shapeFrame(Stroke s, boolean live, Matrix out) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return false;
        float ax, ay, bx, by, cx, cy;
        if (live || pts.size() < 3) {
            Sample a = pts.get(0), e = pts.get(pts.size() - 1);
            ax = a.x;
            ay = a.y;
            bx = e.x;
            by = a.y;
            cx = a.x;
            cy = e.y;
        } else {
            ax = pts.get(0).x;
            ay = pts.get(0).y;
            bx = pts.get(1).x;
            by = pts.get(1).y;
            cx = pts.get(2).x;
            cy = pts.get(2).y;
        }
        float[] src = {0f, 0f, 1f, 0f, 0f, 1f};
        float[] dst = {ax, ay, bx, by, cx, cy};
        return out.setPolyToPoly(src, 0, dst, 0, 3);
    }

    /**
     * A shape: the library's outline mapped onto the stroke's frame (so it turns, scales
     * and mirrors with a selection), filled with {@link Stroke#fill} and outlined in its
     * colour at the samples' width. Open shapes (lines) are only outlined.
     */
    private void drawShapeStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.fill == null) {
            Matrix m = new Matrix();
            if (!shapeFrame(s, live, m)) return;
            Path path = ShapeLibrary.unitPath(s.shape);
            path.transform(m);
            Path detail = ShapeLibrary.detailPath(s.shape);
            if (detail != null) detail.transform(m);
            g = new StrokeGeom(detail != null ? new Path[]{detail} : new Path[0],
                    new float[]{s.samples.get(0).width}, strokeGeomVersion);
            g.fill = path;
            if (!live) s.geom = g;
        }
        boolean open = ShapeLibrary.isOpen(s.shape);
        if (!open && (s.fill >>> 24) != 0) {
            ink.setStyle(Paint.Style.FILL);
            ink.setColor(s.fill);
            canvas.drawPath(g.fill, ink);
        }
        float w = s.samples.get(0).width;
        if (w > 0.01f && (s.color >>> 24) != 0) {
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeJoin(Paint.Join.ROUND);
            ink.setStrokeCap(Paint.Cap.ROUND);
            ink.setStrokeWidth(w);
            ink.setColor(s.color);
            ink.setPathEffect(dashEffect(s.dash, w));
            canvas.drawPath(g.fill, ink);
            for (Path d : g.paths) canvas.drawPath(d, ink);
            ink.setPathEffect(null);
        } else if (open) {
            // A line without a border would be invisible: give it a hairline.
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(1f);
            ink.setColor(s.fill != 0 ? s.fill : s.color | 0xFF000000);
            canvas.drawPath(g.fill, ink);
        }
        ink.setStyle(Paint.Style.STROKE);
    }

    private static boolean shapeFrameContains(Stroke s, float x, float y, float r) {
        Matrix m = new Matrix();
        if (!shapeFrame(s, false, m)) return false;
        Matrix inv = new Matrix();
        if (!m.invert(inv)) return false;
        float[] pt = {x, y};
        inv.mapPoints(pt);
        // The radius as a share of the frame's size, roughly.
        float size = Math.max(1f, Math.max(s.bounds.width(), s.bounds.height()));
        float slack = (r + (s.samples.isEmpty() ? 0f : s.samples.get(0).width * 0.5f)) / size;
        return pt[0] >= -slack && pt[0] <= 1f + slack && pt[1] >= -slack && pt[1] <= 1f + slack;
    }

    /** Lifts (or lays back) the topmost tape under a point. */
    private boolean toggleTapeAt(float wx, float wy) {
        for (int i = inkStrokes.size() - 1; i >= 0; i--) {
            Stroke st = inkStrokes.get(i);
            if (st.brush != BRUSH_TAPE || !st.hit(wx, wy, 0f)) continue;
            st.revealed = !st.revealed;
            st.json = null;
            markSceneDirty();
            invalidate();
            notifyContentChanged();
            return true;
        }
        return false;
    }

    /** True when handwriting or text lies under {@code hl}, a new highlighter stroke. */
    private boolean writingUnder(Stroke hl) {
        for (Stroke st : inkStrokes) {
            if (st != hl && st.brush != BRUSH_HIGHLIGHTER && st.brush != BRUSH_TAPE
                    && RectF.intersects(st.bounds, hl.bounds)) {
                return true;
            }
        }
        for (CanvasTextField tf : textFields) {
            if (RectF.intersects(tf.bounds(), hl.bounds)) return true;
        }
        return false;
    }

    /** True when a tape lies over {@code r}: ink stamped there would land on top of it. */
    private boolean tapeOver(RectF r) {
        for (Stroke st : inkStrokes) {
            if (st.brush == BRUSH_TAPE && RectF.intersects(st.bounds, r)) return true;
        }
        return false;
    }

    /** Where the pen went down for a tape or shape, on screen, to tell a tap from a drag. */
    private float dragDownX, dragDownY;

    /** Starts a tape or shape at the pen: two samples, start and (moving) end. */
    private void beginDraggedStroke(Stroke st, float wx, float wy, float sx, float sy) {
        float width;
        if (st.brush == BRUSH_SHAPE) {
            st.color = shapeBorderColor;
            st.shape = shapeKind;
            st.fill = shapeFill;
            st.dash = shapeDash;
            width = shapeBorderWidth;
        } else {
            width = baseThicknessPx * TAPE_HEIGHT_PER_PX;
        }
        st.samples.add(new Sample(wx, wy, width));
        st.samples.add(new Sample(wx, wy, width));
        inkHasTip = false;
        dragDownX = sx;
        dragDownY = sy;
    }

    /**
     * Finishes a dragged tape or shape. A tap with the tape lifts the tape under it
     * instead (false: nothing to add); a tap with a shape places one of a default size.
     */
    private boolean finishDraggedStroke(Stroke st, float sx, float sy) {
        float moved = (float) Math.hypot(sx - dragDownX, sy - dragDownY);
        Sample a = st.samples.get(0);
        Sample e = st.samples.get(st.samples.size() - 1);
        if (moved < touchSlop) {
            if (st.brush == BRUSH_TAPE) {
                toggleTapeAt(a.x, a.y);
                return false;
            }
            float half = DEFAULT_SHAPE_PX * 0.5f / Math.max(0.01f, viewScale());
            float cx = a.x, cy = a.y;
            a.x = cx - half;
            a.y = cy - half;
            e.x = cx + half;
            e.y = cy + half;
        }
        if (st.brush == BRUSH_SHAPE) {
            // Frame corners: start, start→end across, start→end down.
            float w = a.width;
            List<Sample> frame = new ArrayList<>(3);
            frame.add(new Sample(a.x, a.y, w));
            frame.add(new Sample(e.x, a.y, w));
            frame.add(new Sample(a.x, e.y, w));
            st.samples.clear();
            st.samples.addAll(frame);
        } else {
            Sample end = new Sample(e.x, e.y, a.width);
            st.samples.clear();
            st.samples.add(a);
            st.samples.add(end);
        }
        return true;
    }

    /** Calligraphy nib angle: a flat pen held at 40°. */
    private static final double NIB_ANGLE = Math.toRadians(-40);

    // Calligraphy: the area a flat nib sweeps, filled — thick across the nib, thin along it.
    private void drawCalligraphyStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.fill == null) {
            Path fill = new Path();
            fill.setFillType(Path.FillType.WINDING);
            int n = pts.size();
            float nibCos = (float) Math.cos(NIB_ANGLE);
            float nibSin = (float) Math.sin(NIB_ANGLE);
            for (int i = 0; i < n; i++) {
                Sample a = pts.get(Math.max(0, i - 1));
                Sample b = pts.get(i);
                // Half the nib, scaled with pressure; a sliver stays so thin parts show.
                float half = b.width * 1.25f;
                float nx = nibCos * half;
                float ny = nibSin * half;
                if (i == 0 || n == 1) {
                    fill.addCircle(b.x, b.y, b.width * 0.35f, Path.Direction.CW);
                    if (n == 1) break;
                    continue;
                }
                float ha = a.width * 1.25f;
                float ax = nibCos * ha;
                float ay = nibSin * ha;
                fill.moveTo(a.x + ax, a.y + ay);
                fill.lineTo(b.x + nx, b.y + ny);
                fill.lineTo(b.x - nx, b.y - ny);
                fill.lineTo(a.x - ax, a.y - ay);
                fill.close();
            }
            g = new StrokeGeom(new Path[0], new float[]{averageWidth(pts)}, strokeGeomVersion);
            g.fill = fill;
            if (!live) s.geom = g;
        }
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(s.color);
        canvas.drawPath(g.fill, ink);
        ink.setStyle(Paint.Style.STROKE);
    }

    // Spray: an airbrush of dots, dense at the line and thinning out.
    private void drawSprayStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.dots == null) {
            float width = averageWidth(pts);
            long seed = strokeSeed(s);
            final int buckets = 3;
            final List<List<Float>> out = new ArrayList<>();
            for (int i = 0; i < buckets; i++) out.add(new ArrayList<>());
            float step = Math.max(0.4f, width * 0.55f);
            walkArc(pts, step, (k, x, y, dx, dy, arc) -> {
                for (int d = 0; d < 7; d++) {
                    float ang = hash01(seed, k, d * 3) * (float) (Math.PI * 2);
                    // Squared: most paint near the line, a fine mist further out.
                    float rr = hash01(seed, k, d * 3 + 1);
                    float r = width * 3.1f * rr * rr;
                    int bucket = Math.min(buckets - 1, (int) (hash01(seed, k, d * 3 + 2) * buckets));
                    List<Float> b = out.get(bucket);
                    b.add(x + (float) Math.cos(ang) * r);
                    b.add(y + (float) Math.sin(ang) * r);
                }
            });
            g = new StrokeGeom(new Path[0], new float[]{width}, strokeGeomVersion);
            g.dots = new float[buckets][];
            g.dotSizes = new float[]{width * 0.22f, width * 0.36f, width * 0.55f};
            g.dotAlphas = new int[]{235, 185, 120};
            for (int i = 0; i < buckets; i++) {
                List<Float> b = out.get(i);
                float[] arr = new float[b.size()];
                for (int j = 0; j < arr.length; j++) arr[j] = b.get(j);
                g.dots[i] = arr;
            }
            if (!live) s.geom = g;
        }
        drawPointBatches(canvas, ink, g, s.color);
    }

    // Sparkle: a slim glow scattered with four-point stars.
    private void drawSparkleStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        StrokeGeom g = effectGeom(s, live);
        if (g == null || g.fill == null || g.paths.length != 1) {
            float width = averageWidth(pts);
            long seed = strokeSeed(s);
            Path stars = new Path();
            final List<Float> motes = new ArrayList<>();
            walkArc(pts, Math.max(1f, width * 3.2f), (k, x, y, dx, dy, arc) -> {
                float side = hash01(seed, k, 1) * 2f - 1f;
                float off = side * width * 2.6f;
                float px = x - dy * off;
                float py = y + dx * off;
                if (hash01(seed, k, 2) < 0.42f) {
                    float r = width * (0.9f + 1.6f * hash01(seed, k, 3));
                    float waist = r * 0.18f;
                    float tilt = hash01(seed, k, 4) * 0.6f - 0.3f;
                    float c = (float) Math.cos(tilt);
                    float sn = (float) Math.sin(tilt);
                    // Four-point star: long spikes, pinched waist.
                    float[][] v = {
                            {0, -r}, {waist, -waist}, {r, 0}, {waist, waist},
                            {0, r}, {-waist, waist}, {-r, 0}, {-waist, -waist}};
                    for (int i = 0; i < v.length; i++) {
                        float vx = px + v[i][0] * c - v[i][1] * sn;
                        float vy = py + v[i][0] * sn + v[i][1] * c;
                        if (i == 0) stars.moveTo(vx, vy);
                        else stars.lineTo(vx, vy);
                    }
                    stars.close();
                } else {
                    motes.add(px);
                    motes.add(py);
                }
            });
            g = new StrokeGeom(new Path[]{buildGlowPath(pts, strokeFollow)},
                    new float[]{width}, strokeGeomVersion);
            g.fill = stars;
            float[] m = new float[motes.size()];
            for (int j = 0; j < m.length; j++) m[j] = motes.get(j);
            g.dots = new float[][]{m};
            g.dotSizes = new float[]{width * 0.45f};
            g.dotAlphas = new int[]{200};
            if (!live) s.geom = g;
        }
        int rgb = s.color & 0x00FFFFFF;
        int baseAlpha = (s.color >>> 24) & 0xFF;
        float width = g.widths[0];
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        float[][] layers = {{3.6f, 0.07f}, {2.2f, 0.16f}, {1.2f, 0.45f}};
        for (float[] layer : layers) {
            ink.setColor(argb(Math.round(baseAlpha * layer[1]), rgb));
            ink.setStrokeWidth(width * layer[0]);
            canvas.drawPath(g.paths[0], ink);
        }
        ink.setColor(argb(baseAlpha, towardWhite(rgb, 0.75f)));
        ink.setStrokeWidth(Math.max(0.5f, width * 0.45f));
        canvas.drawPath(g.paths[0], ink);
        drawPointBatches(canvas, ink, g, towardWhite(rgb, 0.5f));
        // Stars: a coloured halo, then the bright star itself.
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(width * 0.9f);
        ink.setColor(argb(Math.round(baseAlpha * 0.35f), rgb));
        canvas.drawPath(g.fill, ink);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(argb(baseAlpha, towardWhite(rgb, 0.85f)));
        canvas.drawPath(g.fill, ink);
        ink.setStyle(Paint.Style.STROKE);
    }

    /**
     * Glow layers, outermost first: {width × line width, alpha}. Wide and faint to
     * narrow and dense, so the colour falls off smoothly away from the line.
     */
    private static final float[][] GLOW_LAYERS = {
            {6.0f, 0.05f},
            {4.3f, 0.08f},
            {3.0f, 0.13f},
            {2.0f, 0.24f},
            {1.3f, 0.50f},
    };
    /** How far the glow reaches, as a multiple of the line's half-width. */
    private static final float GLOW_REACH = 6.2f;
    /** Core: this share of the line width, the colour this far toward white. */
    private static final float GLOW_CORE_WIDTH = 0.6f;
    private static final float GLOW_CORE_WHITE = 0.65f;

    /**
     * One smooth path for the whole stroke at its average width: a glow is layered by
     * alpha, and per-width runs would double the alpha where they meet.
     */
    private static Path buildGlowPath(List<Sample> pts, float follow) {
        Path path = new Path();
        int n = pts.size();
        if (n == 0) return path;
        Sample p0 = pts.get(0);
        path.moveTo(p0.x, p0.y);
        if (n == 1) {
            path.lineTo(p0.x + 0.01f, p0.y);
            return path;
        }
        if (n == 2) {
            Sample p1 = pts.get(1);
            path.lineTo(p1.x, p1.y);
            return path;
        }
        Sample p1 = pts.get(1);
        path.lineTo((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f);
        for (int i = 1; i < n - 1; i++) {
            Sample a = pts.get(i);
            Sample b = pts.get(i + 1);
            Sample prev = pts.get(i - 1);
            float x0 = (prev.x + a.x) * 0.5f;
            float y0 = (prev.y + a.y) * 0.5f;
            float x1 = (a.x + b.x) * 0.5f;
            float y1 = (a.y + b.y) * 0.5f;
            float ctrlX = a.x + ((2f * a.x - (x0 + x1) * 0.5f) - a.x) * follow;
            float ctrlY = a.y + ((2f * a.y - (y0 + y1) * 0.5f) - a.y) * follow;
            path.quadTo(ctrlX, ctrlY, x1, y1);
        }
        Sample last = pts.get(n - 1);
        path.lineTo(last.x, last.y);
        return path;
    }

    private void drawGlowStroke(Canvas canvas, Stroke s, Paint ink, boolean live) {
        List<Sample> pts = s.samples;
        if (pts.isEmpty()) return;
        Path path;
        float width;
        StrokeGeom g = live ? null : s.geom;
        int version = strokeGeomVersion;
        if (g != null && g.version == version && g.paths.length == 1 && g.fill == null) {
            path = g.paths[0];
            width = g.widths[0];
        } else {
            float sum = 0f;
            for (Sample p : pts) sum += p.width;
            width = sum / pts.size();
            path = buildGlowPath(pts, strokeFollow);
            if (!live) s.geom = new StrokeGeom(new Path[]{path}, new float[]{width}, version);
        }
        int rgb = s.color & 0x00FFFFFF;
        int baseAlpha = (s.color >>> 24) & 0xFF;
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        for (float[] layer : GLOW_LAYERS) {
            int a = Math.round(baseAlpha * layer[1]);
            ink.setColor((a << 24) | rgb);
            ink.setStrokeWidth(width * layer[0]);
            canvas.drawPath(path, ink);
        }
        int r = (rgb >> 16) & 0xFF, gg = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        r += Math.round((255 - r) * GLOW_CORE_WHITE);
        gg += Math.round((255 - gg) * GLOW_CORE_WHITE);
        b += Math.round((255 - b) * GLOW_CORE_WHITE);
        ink.setColor((baseAlpha << 24) | (r << 16) | (gg << 8) | b);
        ink.setStrokeWidth(Math.max(0.5f, width * GLOW_CORE_WIDTH));
        canvas.drawPath(path, ink);
    }

    /** Flush the live tip into the stroke so the lift position is not lost. */
    private void commitInkTip(Stroke stroke) {
        if (!inkHasTip || stroke == null) return;
        if (!stroke.samples.isEmpty()) {
            Sample last = stroke.samples.get(stroke.samples.size() - 1);
            float dx = inkTipX - last.x;
            float dy = inkTipY - last.y;
            if (dx * dx + dy * dy < 1e-8f) {
                last.width = inkTipW;
                inkHasTip = false;
                return;
            }
        }
        stroke.samples.add(new Sample(inkTipX, inkTipY, inkTipW));
        inkHasTip = false;
    }

    /** Index of the stylus pointer that owns the current ink gesture, or -1. */
    private int inkPointerIndex(MotionEvent event) {
        if (inkPointerId < 0) return -1;
        return event.findPointerIndex(inkPointerId);
    }

    /**
     * Favorites radial — drawn in-canvas.
     * Pen button arms eraser; hover-move opens the menu only while the button is
     * still held. Releasing the button cancels the arm (does not open the menu).
     */
    private boolean favoritesArmed;
    private boolean favoritesArmAnchored;
    private boolean favoritesButtonHeld;
    /**
     * When the primary pen button releases while the tip is still down, restore the
     * pencil only after the tip lifts — otherwise a PAGE_DOWN UP that races tip-down
     * kills erase mid-stroke (or before it starts).
     */
    private Runnable restorePencilAfterEraseTip;
    /** Primary hold arms erase; ends the moment the button is up and the tip is off. */
    private boolean penEraseArmed;
    private long penEraseArmMs;
    private boolean sawStylusButtonOnHover;
    private float favoritesArmX;
    private float favoritesArmY;

    public boolean isFavoritesRadialOpen() {
        return favoritesRadial.isOpen();
    }

    /** True while a primary-button favorites gesture is in progress (menu may still be hidden). */
    public boolean hasPendingFavoritesGesture() {
        if (!quickFavoritesEnabled) return false;
        return favoritesGesturePressMs > 0
                || favoritesShowRunnable != null
                || favoritesRadial.isOpen();
    }

    /** Host forwards hover here when an overlay would otherwise steal the stylus stream. */
    public void feedHover(MotionEvent event) {
        onHoverEvent(event);
    }

    public void applyFavoritesRadialColors(int surface, int surfaceHigh, int primary,
                                           int onPrimary, int onSurface, int outline) {
        applyFavoritesRadialColors(surface, surfaceHigh, primary, primary,
                onPrimary, onSurface, onSurface, outline);
    }

    public void applyFavoritesRadialColors(int surface, int surfaceHigh, int primary,
                                           int primaryContainer, int onPrimaryContainer,
                                           int onSurface, int onSurfaceVariant, int outline) {
        favoritesRadial.applyColors(surface, surfaceHigh, primary, primaryContainer,
                onPrimaryContainer, onSurface, onSurfaceVariant, outline);
        if (favoritesRadial.isOpen()) invalidate();
    }

    /**
     * Primary pen button down. Eraser is selected by the host immediately.
     * While hovering, start the gesture; the radial only appears after
     * {@link #FAVORITES_SHOW_DELAY_MS} so a quick flick never flashes the menu.
     */
    public void armFavoritesRadialGesture() {
        if (!quickFavoritesEnabled) {
            // Primary hold is eraser-only when quick favorites are off.
            favoritesButtonHeld = false;
            favoritesArmed = false;
            favoritesArmAnchored = false;
            cancelFavoritesShow();
            return;
        }
        favoritesButtonHeld = true;
        sawStylusButtonOnHover = false;
        penEraseArmed = true;
        penEraseArmMs = android.os.SystemClock.uptimeMillis();
        restorePencilAfterEraseTip = null;
        cancelFavoritesFinalize();
        cancelFavoritesShow();
        cancelFavoritesOpen();
        // Stale tip-block from a prior erase must not keep the menu shut.
        if (favoritesTipBlocked && !isStylusTipDown()) {
            favoritesTipBlocked = false;
        }
        // A press while the menu is up closes it; its release must not reopen it.
        favoritesPressClosedMenu = favoritesRadial.isOpen();
        if (favoritesPressClosedMenu) {
            clearRadialTipPress();
            favoritesRadial.cancel();
            invalidate();
        }
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesPrePressDirValid = false;
        // Marks a press in progress; the menu opens on release (see finishFavoritesPress),
        // but where the pen was at the press — not wherever it drifted by the release.
        favoritesGesturePressMs = android.os.SystemClock.uptimeMillis();
        favoritesPressX = lastPenX;
        favoritesPressY = lastPenY;
        // Only a press made while the pen actually hovers over the screen counts.
        favoritesPressHovering = hoverInside
                && favoritesGesturePressMs - lastPenHoverMs < FAVORITES_HOVER_FRESH_MS;
    }

    /** The press happened with the pen hovering — required for the menu to open. */
    private boolean favoritesPressHovering;
    /** A hover sample this recent means the pen is over the screen right now. */
    private static final long FAVORITES_HOVER_FRESH_MS = 250L;

    /** Pen position when the button went down; the menu opens there. */
    private float favoritesPressX = Float.NaN;
    private float favoritesPressY = Float.NaN;

    /**
     * Pen tip contact times. The button arrives as key events that race the touch
     * stream, so a flag set on tip-down could be cleared before the press was even
     * seen — and a brief touch during the press still opened the menu. Times do not.
     */
    private long lastTipDownMs;
    private long lastTipUpMs;
    /** Tip contact this long before the press still counts as part of it. */
    private static final long FAVORITES_TIP_LEAD_MS = 300L;
    /** Wait after release, so a tip-down that races the button release still counts. */
    private static final long FAVORITES_OPEN_DELAY_MS = 120L;
    private Runnable favoritesOpenRunnable;

    private void cancelFavoritesOpen() {
        if (favoritesOpenRunnable != null) {
            removeCallbacks(favoritesOpenRunnable);
            favoritesOpenRunnable = null;
        }
    }

    /** True if the tip touched the screen since {@code sinceMs}, or is down now. */
    private boolean tipContactSince(long sinceMs) {
        return lastTipDownMs >= sinceMs || lastTipDownMs > lastTipUpMs || isStylusTipDown();
    }

    /** The press that just ended closed an open menu (so its release opens nothing). */
    private boolean favoritesPressClosedMenu;
    /** Swallow the rest of a pen contact that only closed the menu. */
    private boolean swallowPenUntilUp;

    /**
     * Pen button released. A single press while hovering — no tip contact during it —
     * opens the menu at the pen, where it stays until an item is tapped, the pen taps
     * elsewhere, or the button is pressed again. Returns true when it opened.
     */
    public void finishFavoritesPress(Runnable onOpening, Runnable onNotOpened) {
        boolean tipBlocked = favoritesTipBlocked;
        boolean closedByPress = favoritesPressClosedMenu;
        boolean pressed = favoritesGesturePressMs > 0;
        long pressMs = favoritesGesturePressMs;
        cancelFavoritesShow();
        cancelFavoritesFinalize();
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
        favoritesTipBlocked = false;
        favoritesPressClosedMenu = false;
        cancelFavoritesOpen();
        long since = pressMs - FAVORITES_TIP_LEAD_MS;
        final float pressX = favoritesPressX;
        final float pressY = favoritesPressY;
        final boolean pressHovering = favoritesPressHovering;
        favoritesPressHovering = false;
        if (!quickFavoritesEnabled || !pressed || tipBlocked || closedByPress
                || tipContactSince(since)) {
            if (onNotOpened != null) onNotOpened.run();
            return;
        }
        // Decide a moment later: a tip-down racing the release means erase, not menu.
        favoritesOpenRunnable = () -> {
            favoritesOpenRunnable = null;
            // The pen must have been hovering at the press itself; a press made with
            // the pen away from the screen opens nothing.
            float ox = pressX;
            float oy = pressY;
            if (!pressHovering || tipContactSince(since) || listener == null
                    || Float.isNaN(ox)) {
                if (onNotOpened != null) onNotOpened.run();
                return;
            }
            if (onOpening != null) onOpening.run();
            listener.onFavoritesRadialOpenRequested(ox, oy);
            if (favoritesRadial.isOpen()) {
                favoritesRadial.hoverAt(lastPenX, lastPenY);
                invalidate();
            }
        };
        postDelayed(favoritesOpenRunnable, FAVORITES_OPEN_DELAY_MS);
    }

    private void beginFavoritesGestureAt(float x, float y) {
        long now = android.os.SystemClock.uptimeMillis();
        favoritesGesturePressMs = now;
        favoritesGestureCx = x;
        favoritesGestureCy = y;
        stashPrePressDirection(now);
        favoritesArmed = false;
        favoritesArmAnchored = false;
        scheduleFavoritesShow();
    }

    private void scheduleFavoritesShow() {
        cancelFavoritesShow();
        if (favoritesTipBlocked || listener == null || favoritesRadial.isOpen()) return;
        favoritesShowRunnable = () -> {
            favoritesShowRunnable = null;
            // Do not require hoverInside: some pens drop HOVER briefly while the
            // side button is held, which used to abort the menu forever.
            if (!favoritesButtonHeld || favoritesTipBlocked
                    || favoritesRadial.isOpen() || listener == null) {
                return;
            }
            listener.onFavoritesRadialOpenRequested(favoritesGestureCx, favoritesGestureCy);
            // Held long enough to see the menu: from here on the pen simply points at
            // an item (position relative to the center), no flick reading.
            pointFavoritesRadialAtPen();
        };
        postDelayed(favoritesShowRunnable, FAVORITES_SHOW_DELAY_MS);
    }

    private void cancelFavoritesShow() {
        if (favoritesShowRunnable != null) {
            removeCallbacks(favoritesShowRunnable);
            favoritesShowRunnable = null;
        }
    }

    private void stashPrePressDirection(long pressMs) {
        float[] d = directionFromTrailWindow(pressMs - FAVORITES_PRE_PRESS_MS, pressMs);
        if (d != null) {
            favoritesPrePressDirX = d[0];
            favoritesPrePressDirY = d[1];
            favoritesPrePressDirValid = true;
        } else {
            favoritesPrePressDirValid = false;
        }
    }

    /** Prefer [press−200ms, release−50ms]; else fall back to stashed pre-press direction. */
    private float[] directionForGesture(long pressMs, long releaseMs) {
        float[] full = directionFromTrailWindow(
                pressMs - FAVORITES_PRE_PRESS_MS, releaseMs - FAVORITES_END_TRIM_MS);
        if (full != null) return full;
        if (favoritesPrePressDirValid) {
            return new float[]{favoritesPrePressDirX, favoritesPrePressDirY};
        }
        return null;
    }

    /**
     * True when hover travel during the favorites window is a deliberate flick,
     * not the jitter of holding still before a tip-down erase.
     */
    private boolean isIntentionalFavoritesFlick(long pressMs, long releaseMs, float dens) {
        float speed = (float) Math.hypot(hoverVelX, hoverVelY);
        if (speed >= 10f * dens) return true;
        float minTravel = 28f * dens;
        float travel = trailTravelPx(
                pressMs - FAVORITES_PRE_PRESS_MS, releaseMs - FAVORITES_END_TRIM_MS);
        if (travel >= minTravel) return true;
        // Pre-press stash alone is not enough — that was hover before the hold.
        return false;
    }

    private float trailTravelPx(long t0, long t1) {
        if (hoverTrailCount < 2) return 0f;
        float oldestX = 0, oldestY = 0, newestX = 0, newestY = 0;
        long oldestT = Long.MAX_VALUE, newestT = Long.MIN_VALUE;
        boolean any = false;
        for (int i = 0; i < hoverTrailCount; i++) {
            int idx = (hoverTrailHead - 1 - i + HOVER_TRAIL * 4) % HOVER_TRAIL;
            long t = hoverTrailT[idx];
            if (t < t0 || t > t1) continue;
            float x = hoverTrailX[idx];
            float y = hoverTrailY[idx];
            any = true;
            if (t < oldestT) {
                oldestT = t;
                oldestX = x;
                oldestY = y;
            }
            if (t >= newestT) {
                newestT = t;
                newestX = x;
                newestY = y;
            }
        }
        if (!any || newestT == oldestT) return 0f;
        return (float) Math.hypot(newestX - oldestX, newestY - oldestY);
    }

    private void pushHoverTrail(float x, float y, long t) {
        hoverTrailX[hoverTrailHead] = x;
        hoverTrailY[hoverTrailHead] = y;
        hoverTrailT[hoverTrailHead] = t;
        hoverTrailHead = (hoverTrailHead + 1) % HOVER_TRAIL;
        if (hoverTrailCount < HOVER_TRAIL) hoverTrailCount++;
    }

    /** Unit vector from oldest→newest sample in {@code [t0, t1]}, or null. */
    private float[] directionFromTrailWindow(long t0, long t1) {
        if (hoverTrailCount < 2) return null;
        float oldestX = 0, oldestY = 0, newestX = 0, newestY = 0;
        long oldestT = Long.MAX_VALUE, newestT = Long.MIN_VALUE;
        boolean any = false;
        for (int i = 0; i < hoverTrailCount; i++) {
            int idx = (hoverTrailHead - 1 - i + HOVER_TRAIL * 4) % HOVER_TRAIL;
            long t = hoverTrailT[idx];
            if (t < t0 || t > t1) continue;
            float x = hoverTrailX[idx];
            float y = hoverTrailY[idx];
            any = true;
            if (t < oldestT) {
                oldestT = t;
                oldestX = x;
                oldestY = y;
            }
            if (t >= newestT) {
                newestT = t;
                newestX = x;
                newestY = y;
            }
        }
        if (!any || newestT == oldestT) return null;
        float dx = newestX - oldestX;
        float dy = newestY - oldestY;
        float len = (float) Math.hypot(dx, dy);
        if (len < 0.25f) return null;
        return new float[]{dx / len, dy / len};
    }

    /** Highlight the favorite in the pen's direction from the open menu's center. */
    private void pointFavoritesRadialAtPen() {
        if (!favoritesRadial.isOpen()) return;
        favoritesRadial.updateTip(lastHoverX, lastHoverY);
        invalidate();
    }

    private void cancelFavoritesFinalize() {
        if (favoritesFinalizeRunnable != null) {
            removeCallbacks(favoritesFinalizeRunnable);
            favoritesFinalizeRunnable = null;
        }
    }

    public interface FavoritesPickCallback {
        void onFavoritesPicked(String favoriteId);
    }

    /** Pen button up: drop the arm so release never opens the menu. */
    public void releaseFavoritesRadialGesture() {
        cancelFavoritesShow();
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        favoritesTipBlocked = false;
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
    }

    public void openFavoritesRadial(List<RadialFavoritesPainter.Item> items, float x, float y) {
        clearRadialTipPress();
        cancelFavoritesShow();
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesRadial.setItems(items);
        favoritesRadial.openAt(x, y);
        favoritesGestureCx = x;
        favoritesGestureCy = y;
        invalidate();
    }

    /** Replace items while keeping the menu open at the same center (e.g. after a remove). */
    public void refreshFavoritesRadial(List<RadialFavoritesPainter.Item> items) {
        if (!favoritesRadial.isOpen()) return;
        if (items == null || items.isEmpty()) {
            cancelFavoritesRadial();
            return;
        }
        favoritesRadial.setItems(items);
        invalidate();
    }

    public void cancelFavoritesRadial() {
        cancelFavoritesFinalize();
        cancelFavoritesShow();
        clearRadialTipPress();
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
        if (!favoritesRadial.isOpen()) return;
        favoritesRadial.cancel();
        invalidate();
    }

    /**
     * After primary release: pick using hover motion in
     * [press−200ms, release−50ms]. Works with or without the radial having been shown.
     *
     * <p>Tip contact during the hold means erase, never a favorite. No clear flick
     * direction also means no pick.
     */
    public void finishFavoritesRadialPickDelayed(
            List<RadialFavoritesPainter.Item> items, FavoritesPickCallback cb) {
        cancelFavoritesShow();
        cancelFavoritesFinalize();
        boolean tipBlocked = favoritesTipBlocked;
        boolean hadGesture = favoritesGesturePressMs > 0 || favoritesRadial.isOpen();
        long pressMs = favoritesGesturePressMs > 0
                ? favoritesGesturePressMs
                : android.os.SystemClock.uptimeMillis();
        long releaseMs = android.os.SystemClock.uptimeMillis();
        float dens = getResources().getDisplayMetrics().density;

        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        clearRadialTipPress();

        if (tipBlocked || !hadGesture) {
            favoritesTipBlocked = false;
            favoritesGesturePressMs = 0;
            favoritesPrePressDirValid = false;
            if (favoritesRadial.isOpen()) {
                favoritesRadial.cancel();
                invalidate();
            }
            if (cb != null) cb.onFavoritesPicked(null);
            return;
        }

        if (favoritesRadial.isOpen()) {
            // Menu visible → pick what the pen points at; resting in the center hub
            // picks nothing (falls back to the pencil like an empty release).
            pointFavoritesRadialAtPen();
            String id = favoritesRadial.highlightedId();
            favoritesRadial.cancel();
            invalidate();
            favoritesTipBlocked = false;
            favoritesGesturePressMs = 0;
            favoritesPrePressDirValid = false;
            if (cb != null) cb.onFavoritesPicked(id);
            return;
        }

        float[] dir = directionForGesture(pressMs, releaseMs);
        // No intentional flick → not a favorite. Forcing a sector (was straight-up)
        // stole every button-hold-then-tip erase when PAGE_DOWN UP raced tip-down.
        // Tiny hover jitter also produced a unit vector — require real travel.
        if (dir == null || !isIntentionalFavoritesFlick(pressMs, releaseMs, dens)) {
            favoritesTipBlocked = false;
            favoritesGesturePressMs = 0;
            favoritesPrePressDirValid = false;
            if (favoritesRadial.isOpen()) {
                favoritesRadial.cancel();
                invalidate();
            }
            if (cb != null) cb.onFavoritesPicked(null);
            return;
        }

        // Quick flick before the menu showed: pick by the flick's direction.
        favoritesTipBlocked = false;
        favoritesRadial.setItems(items);
        String id = favoritesRadial.idForUnitDirection(dir[0], dir[1]);
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
        if (cb != null) cb.onFavoritesPicked(id);
    }

    /** True while the stylus tip is contacting the canvas (ink or erase). */
    public boolean isStylusTipDown() {
        return !Float.isNaN(eraseX) || activeStroke != null || inkPointerId >= 0;
    }

    /** Tip contacted during this primary-button hold (erase, not favorite). */
    public boolean wasTipUsedOnFavoritesHold() {
        return favoritesTipBlocked;
    }

    /** True when tip should erase: button held, or an erase stroke still in progress. */
    public boolean shouldTipErase() {
        if (favoritesButtonHeld || penEraseArmed) return true;
        if (restorePencilAfterEraseTip != null) return true;
        return currentTool == Tool.ERASER || eraseMode;
    }

    /**
     * Primary button released while the tip is (or will be) erasing: keep eraser until tip up.
     */
    public void keepEraserUntilTipUp(Runnable restorePencil) {
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
        cancelFavoritesShow();
        cancelFavoritesFinalize();
        clearRadialTipPress();
        if (favoritesRadial.isOpen()) {
            favoritesRadial.cancel();
            invalidate();
        }
        restorePencilAfterEraseTip = restorePencil;
        if (!isStylusTipDown()) {
            // Tip is off the screen: back to the pencil right away, no linger.
            fireRestorePencilAfterEraseTip();
            return;
        }
        penEraseArmed = true;
        currentTool = Tool.ERASER;
        eraseMode = true;
    }

    /** Favorite was activated — drop erase arm. */
    public void clearPenEraseArm() {
        penEraseArmed = false;
        penEraseArmMs = 0;
        restorePencilAfterEraseTip = null;
        favoritesTipBlocked = false;
    }

    private void fireRestorePencilAfterEraseTip() {
        Runnable r = restorePencilAfterEraseTip;
        restorePencilAfterEraseTip = null;
        penEraseArmed = false;
        penEraseArmMs = 0;
        favoritesTipBlocked = false;
        if (r != null) r.run();
    }

    /** @deprecated use {@link #finishFavoritesRadialPickDelayed} */
    public String finishFavoritesRadialPick() {
        clearRadialTipPress();
        cancelFavoritesShow();
        favoritesArmed = false;
        favoritesArmAnchored = false;
        favoritesButtonHeld = false;
        sawStylusButtonOnHover = false;
        favoritesTipBlocked = false;
        if (!favoritesRadial.isOpen()) return null;
        String id = favoritesRadial.closeAndPick();
        favoritesGesturePressMs = 0;
        favoritesPrePressDirValid = false;
        invalidate();
        return id;
    }

    private String radialTipPendingId;
    private float radialTipDownX;
    private float radialTipDownY;
    private boolean radialTipLongFired;
    private boolean radialTipActive;
    private boolean radialTipFlickPicked;
    private Runnable radialTipLongPress;
    /** Undo/redo icon the tip went down on; sliding sideways from it scrubs history. */
    private String radialScrubCandidate;
    private boolean radialScrubActive;
    private float radialScrubOriginX;

    private static boolean isUndoRedoFavorite(String id) {
        return FavoritesStore.TOOL_UNDO.equals(id) || FavoritesStore.TOOL_REDO.equals(id);
    }

    private void onRadialTipLongPress() {
        if (!favoritesRadial.isOpen() || radialTipPendingId == null) return;
        radialTipLongFired = true;
        String id = radialTipPendingId;
        radialTipPendingId = null;
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        if (listener != null) listener.onFavoritesRadialRemoveRequested(id);
    }

    private void clearRadialTipPress() {
        if (radialTipLongPress != null) removeCallbacks(radialTipLongPress);
        radialTipPendingId = null;
        radialTipLongFired = false;
        radialTipActive = false;
        radialTipFlickPicked = false;
        radialScrubCandidate = null;
    }

    private void commitRadialPick(String id) {
        if (id == null) return;
        clearRadialTipPress();
        favoritesRadial.cancel();
        invalidate();
        if (listener != null) listener.onFavoritesRadialPicked(id);
    }

    /** Where the pen last was over this view (hover or contact), view px; NaN if never. */
    private float lastPenX = Float.NaN;
    private float lastPenY = Float.NaN;
    /** When the pen last hovered here; the menu only opens where the pen really is. */
    private long lastPenHoverMs;

    /** The pen's last position in this view's coordinates, or null if none seen yet. */
    public float[] getLastPenPoint() {
        if (Float.isNaN(lastPenX)) return null;
        return new float[]{lastPenX, lastPenY};
    }

    private static boolean hoverPoint(MotionEvent event, float[] outXy) {
        if (event == null || event.getPointerCount() <= 0) return false;
        outXy[0] = event.getX(0);
        outXy[1] = event.getY(0);
        return true;
    }

    private static boolean stylusButtonDown(MotionEvent event) {
        if (event == null) return false;
        int buttons = event.getButtonState();
        return (buttons & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                || (buttons & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0;
    }

    private int lastStylusButtonState;
    private final float[] hoverTmp = new float[2];

    /** Report primary/secondary barrel edges to the host; keep favorites-arm in sync. */
    private void dispatchStylusButtons(MotionEvent event) {
        if (event == null) return;
        int action = event.getActionMasked();
        // Some stacks deliver button edges as BUTTON_PRESS/RELEASE without a move.
        if (action == MotionEvent.ACTION_BUTTON_PRESS
                || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            int ab = event.getActionButton();
            boolean down = action == MotionEvent.ACTION_BUTTON_PRESS;
            if (ab == MotionEvent.BUTTON_STYLUS_PRIMARY) {
                if (listener != null) listener.onStylusButton(true, down);
                if (down) {
                    lastStylusButtonState |= MotionEvent.BUTTON_STYLUS_PRIMARY;
                    sawStylusButtonOnHover = true;
                } else {
                    lastStylusButtonState &= ~MotionEvent.BUTTON_STYLUS_PRIMARY;
                }
            } else if (ab == MotionEvent.BUTTON_STYLUS_SECONDARY) {
                if (listener != null) listener.onStylusButton(false, down);
                if (down) {
                    lastStylusButtonState |= MotionEvent.BUTTON_STYLUS_SECONDARY;
                    sawStylusButtonOnHover = true;
                } else {
                    lastStylusButtonState &= ~MotionEvent.BUTTON_STYLUS_SECONDARY;
                }
            }
            if (!down && (lastStylusButtonState
                    & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) == 0) {
                favoritesArmed = false;
                favoritesArmAnchored = false;
                // favoritesButtonHeld is owned by the host key arm/release path
                // (PAGE_DOWN). Clearing it here aborted the flick menu whenever the
                // hover stream briefly dropped BUTTON_STYLUS_PRIMARY.
                sawStylusButtonOnHover = false;
            }
            return;
        }

        int buttons = event.getButtonState();
        final int primaryMask = MotionEvent.BUTTON_STYLUS_PRIMARY;
        final int secondaryMask = MotionEvent.BUTTON_STYLUS_SECONDARY;
        boolean wasPrimary = (lastStylusButtonState & primaryMask) != 0;
        boolean wasSecondary = (lastStylusButtonState & secondaryMask) != 0;
        boolean isPrimary = (buttons & primaryMask) != 0;
        boolean isSecondary = (buttons & secondaryMask) != 0;
        if (isPrimary != wasPrimary && listener != null) {
            listener.onStylusButton(true, isPrimary);
        }
        if (isSecondary != wasSecondary && listener != null) {
            listener.onStylusButton(false, isSecondary);
        }
        boolean any = isPrimary || isSecondary;
        if (any) sawStylusButtonOnHover = true;
        // Hover button bits dropped — do not clear favoritesButtonHeld (host-owned).
        if (sawStylusButtonOnHover && !any) {
            favoritesArmed = false;
            favoritesArmAnchored = false;
            sawStylusButtonOnHover = false;
        }
        lastStylusButtonState = buttons;
    }

    @Override
    public boolean onHoverEvent(MotionEvent event) {
        if (event == null) return false;
        // The pen coming near the glass: touches where its hand goes are that hand.
        if (palmRejection) palmFilter.onHover(event);
        int action = event.getActionMasked();
        boolean hasPt = hoverPoint(event, hoverTmp);
        if (hasPt) {
            lastPenX = hoverTmp[0];
            lastPenY = hoverTmp[1];
            lastPenHoverMs = android.os.SystemClock.uptimeMillis();
            long now = android.os.SystemClock.uptimeMillis();
            if (prevHoverMs > 0) {
                float dt = (now - prevHoverMs) / 1000f;
                float ddx = hoverTmp[0] - prevHoverX;
                float ddy = hoverTmp[1] - prevHoverY;
                if (dt > 0.0005f && dt < 0.2f) {
                    hoverVelX = ddx / dt;
                    hoverVelY = ddy / dt;
                }
            }
            prevHoverX = lastHoverX = hoverTmp[0];
            prevHoverY = lastHoverY = hoverTmp[1];
            prevHoverMs = now;
            pushHoverTrail(lastHoverX, lastHoverY, now);
        }
        if (penHoverListener != null) {
            if (action == MotionEvent.ACTION_HOVER_EXIT) penHoverListener.onPenHover(lastHoverX, lastHoverY, false);
            else if (hasPt) penHoverListener.onPenHover(hoverTmp[0], hoverTmp[1], true);
        }

        dispatchStylusButtons(event);
        boolean stylusBtn = stylusButtonDown(event);

        switch (action) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE: {
                if (hasPt) hoverInside = true;
                if (favoritesRadial.isOpen() && hasPt) {
                    // Enlarge whatever item the pen is over; nothing is picked by hovering.
                    favoritesRadial.hoverAt(lastHoverX, lastHoverY);
                    invalidate();
                    return true;
                }
                break;
            }
            case MotionEvent.ACTION_HOVER_EXIT: {
                hoverInside = false;
                // While the primary button is held, keep the pending flick menu.
                // Cancelling here meant a brief HOVER_EXIT (common on tip-near / button
                // hold) permanently killed the radial for that press.
                if (!favoritesButtonHeld) {
                    favoritesArmed = false;
                    favoritesArmAnchored = false;
                    cancelFavoritesShow();
                }
                hoverVelX = 0;
                hoverVelY = 0;
                prevHoverMs = 0;
                // Do NOT cancel an open radial here: tip-down is preceded by HOVER_EXIT.
                break;
            }
            default:
                break;
        }
        // Do not call super: View.setHovered → drawable-state refresh has been flashing
        // the whole canvas on HOVER_ENTER/EXIT on this tablet (OEM + shared backdrop).
        // Hover tracking above is self-contained.
        return true;
    }

    /** Stamp a finished stroke onto the live backdrop so the next stroke stays on the fast path. */
    private void commitStrokeToBackdrop(Stroke s) {
        if (s == null) return;
        if (!sceneBackdropReady || sceneBackdrop == null || sceneBackdrop.isRecycled()
                || sceneBackdropDirty) {
            // Not in the backdrop until its redraw lands; draw it live till then so
            // the finished stroke does not blink out after the pen lifts.
            deselectedStrokes.add(s);
            if (navRebuildInFlight && sceneBackdropReady) {
                // The redraw under way only lacks this stroke: let it land and redraw
                // once more after. Discarding it (as markSceneDirty does) meant steady
                // writing threw away every redraw, and the strokes drawn live piled up
                // until each frame redrew a page of handwriting under the pen.
                strokesAfterRebuild.add(s);
                sceneBackdropDirty = true;
                navFreezeFullDirty = true;
                noteFullDirty("stroke during redraw");
                resetBands();
            } else {
                markSceneDirty();
            }
            return;
        }
        if (s.brush == BRUSH_HIGHLIGHTER && writingUnder(s)) {
            // Stamped in place it would lie on top of the writing it crosses.
            deselectedStrokes.add(s);
            markSceneDirty();
            return;
        }
        if (s.brush != BRUSH_TAPE && tapeOver(s.bounds)) {
            // Tape stays on top: stamped in place, this would land over it.
            deselectedStrokes.add(s);
            markSceneDirty();
            return;
        }
        resetBands();
        stampStrokeIntoBackdrop(s);
    }

    /**
     * Draws a finished stroke into the backdrop in place. The backdrop's GPU copy is
     * kept and the stroke drawn live over it until a fresh copy is made once the pen
     * rests. Dropping the copy instead made the render thread re-upload the whole
     * overscan (~60MB) on the frame after every single stroke.
     */
    private void stampStrokeIntoBackdrop(Stroke s) {
        if (sceneBackdropHw != null && displayBackdrop() == sceneBackdropHw) {
            strokesOverHw.add(s);
        }
        if (hwRefreshInFlight) strokesDuringHwCopy.add(s);
        sceneBackdropCanvas.setBitmap(sceneBackdrop);
        sceneBackdropCanvas.save();
        sceneBackdropCanvas.translate(overscanX, overscanY);
        // The camera these pixels were drawn at, which a pending redraw can leave
        // behind the live one.
        sceneBackdropCanvas.concat(backdropMatrix);
        drawStroke(sceneBackdropCanvas, s);
        sceneBackdropCanvas.restore();
        removeCallbacks(hwRefreshRunnable);
        postDelayed(hwRefreshRunnable, HW_REFRESH_IDLE_MS);
    }

    /** Strokes stamped into the backdrop after its GPU copy was made; drawn live over it. */
    private final List<Stroke> strokesOverHw = new ArrayList<>();
    /** Strokes stamped while the copy below was being made: it may lack them. */
    private final List<Stroke> strokesDuringHwCopy = new ArrayList<>();
    private boolean hwRefreshInFlight;
    /** Bumped whenever the backdrop is edited in a way the GPU copy cannot follow. */
    private int hwReleaseSeq;
    private static final long HW_REFRESH_IDLE_MS = 350L;
    private final Runnable hwRefreshRunnable = this::refreshBackdropHw;

    /** Once the pen rests, upload the backdrop off-thread so the next strokes blit a GPU copy. */
    private void refreshBackdropHw() {
        Bitmap src = sceneBackdrop;
        // A dirty backdrop is about to be redrawn, and the redraw brings its own copy.
        // Out of sight a copy only holds ~67MB of GPU memory nobody looks at.
        if (src == null || src.isRecycled() || !sceneBackdropReady || sceneBackdropDirty
                || hwRefreshInFlight || getWindowVisibility() != VISIBLE) {
            return;
        }
        if (sceneBackdropHw != null && sceneBackdropHwFor == src && strokesOverHw.isEmpty()) return;
        if (activeStroke != null || isNavigating() || selGesture != SelGesture.NONE
                || !Float.isNaN(eraseX) || navRebuildInFlight || navRebuildBusy) {
            postDelayed(hwRefreshRunnable, HW_REFRESH_IDLE_MS);
            return;
        }
        final int seq = hwReleaseSeq;
        hwRefreshInFlight = true;
        strokesDuringHwCopy.clear();
        // Shares the rebuild thread's guards, so the source is neither recycled nor
        // redrawn under the copy.
        navRebuildBusy = true;
        navRebuildSource = src;
        try {
            navRebuildExecutor.execute(() -> {
                Bitmap hw = null;
                try {
                    hw = src.copy(Bitmap.Config.HARDWARE, false);
                } catch (Throwable ignored) {
                } finally {
                    navRebuildSource = null;
                    navRebuildBusy = false;
                }
                final Bitmap made = hw;
                post(() -> applyBackdropHwRefresh(src, made, seq));
            });
        } catch (RuntimeException rejected) {
            navRebuildBusy = false;
            navRebuildSource = null;
            hwRefreshInFlight = false;
        }
    }

    private void applyBackdropHwRefresh(Bitmap src, Bitmap hw, int seq) {
        hwRefreshInFlight = false;
        if (hw == null) return;
        if (src != sceneBackdrop || src.isRecycled() || seq != hwReleaseSeq) {
            hw.recycle();
            return;
        }
        releaseBackdropHw();
        sceneBackdropHw = hw;
        sceneBackdropHwFor = src;
        strokesOverHw.addAll(strokesDuringHwCopy);
        strokesDuringHwCopy.clear();
        if (!strokesOverHw.isEmpty()) postDelayed(hwRefreshRunnable, HW_REFRESH_IDLE_MS);
        // A rebuild asked for while the copy held the thread was turned away.
        if (navSnapshotActive && pinchScaling && document.isOpen() && document.hasLandedPages()) {
            requestNavRebuildAsync();
        } else if (sceneBackdropDirty) {
            removeCallbacks(warmBackdropRunnable);
            post(warmBackdropRunnable);
        }
        invalidate();
    }

    private boolean hasSelection() {
        return !selectedStrokes.isEmpty() || !selectedImages.isEmpty()
                || !selectedTextFields.isEmpty();
    }

    public boolean canAddRegionToChat() {
        return hasSelection() || hasLassoRegion();
    }

    private boolean hitSelection(float screenX, float screenY) {
        if (!hasSelection()) return false;
        float[] w = screenToWorld(screenX, screenY);
        float wx = w[0], wy = w[1];
        float hitR = 48f / viewScale();

        for (CanvasImage img : selectedImages) {
            if (img.contains(wx, wy)) return true;
        }
        for (CanvasTextField tf : selectedTextFields) {
            if (tf.contains(wx, wy)) return true;
        }
        for (Stroke s : selectedStrokes) {
            if (s.hit(wx, wy, hitR)) return true;
        }

        RectF bounds = selectionBoundsWorld();
        if (bounds == null) return false;
        RectF hit = new RectF(bounds);
        float pad = 64f / viewScale();
        hit.inset(-pad, -pad);
        return hit.contains(wx, wy);
    }

    private boolean selectionSupportsBoxResize() {
        if (!selectedTextFields.isEmpty() && selectionIsOnlyContentBlocks()) {
            return false;
        }
        return selectedStrokes.isEmpty() && selectedImages.isEmpty()
                && !selectedTextFields.isEmpty();
    }

    /** True when the selection is one or more content blocks and nothing else. */
    boolean selectionIsOnlyContentBlocks() {
        if (selectedTextFields.isEmpty()) return false;
        if (!selectedStrokes.isEmpty() || !selectedImages.isEmpty()) {
            return false;
        }
        for (CanvasTextField tf : selectedTextFields) {
            if (!tf.contentBlock) return false;
        }
        return true;
    }

    private boolean selectionCanTransform() {
        if (selectionIsOnlyContentBlocks()) return false;
        return !selectedStrokes.isEmpty() || !selectedImages.isEmpty() || selectionSupportsBoxResize();
    }

    /** Handle half-size in world units (~18 screen px). */
    private float gimbalHitRadius() {
        return 20f / viewScale();
    }

    private float rotateHandleOffset() {
        return 72f / viewScale();
    }

    private void fillGimbalCorners(RectF b, float[] out8) {
        out8[0] = b.left;
        out8[1] = b.top;
        out8[2] = b.right;
        out8[3] = b.top;
        out8[4] = b.left;
        out8[5] = b.bottom;
        out8[6] = b.right;
        out8[7] = b.bottom;
    }

    /** Eight resize handles: 4 corners then top / bottom / left / right mid-edges. */
    private void fillBoxResizeHandles(RectF b, float[] out16) {
        fillGimbalCorners(b, out16);
        out16[8] = b.centerX();
        out16[9] = b.top;
        out16[10] = b.centerX();
        out16[11] = b.bottom;
        out16[12] = b.left;
        out16[13] = b.centerY();
        out16[14] = b.right;
        out16[15] = b.centerY();
    }

    private void setBoxResizeAnchor(int handle, RectF box) {
        switch (handle) {
            case 0:
                resizeAnchorX = box.right;
                resizeAnchorY = box.bottom;
                break;
            case 1:
                resizeAnchorX = box.left;
                resizeAnchorY = box.bottom;
                break;
            case 2:
                resizeAnchorX = box.right;
                resizeAnchorY = box.top;
                break;
            case 3:
                resizeAnchorX = box.left;
                resizeAnchorY = box.top;
                break;
            case 4:
                resizeAnchorX = box.centerX();
                resizeAnchorY = box.bottom;
                break;
            case 5:
                resizeAnchorX = box.centerX();
                resizeAnchorY = box.top;
                break;
            case 6:
                resizeAnchorX = box.right;
                resizeAnchorY = box.centerY();
                break;
            default:
                resizeAnchorX = box.left;
                resizeAnchorY = box.centerY();
                break;
        }
    }

    private final float[] gimbalCorners = new float[8];
    private final float[] gimbalHandles = new float[16];

    private void recomputeSelectionFrame() {
        if (!selectionCanTransform()) {
            selFrameValid = false;
            return;
        }
        RectF union = null;
        for (Stroke s : selectedStrokes) {
            if (s.bounds.isEmpty()) continue;
            if (union == null) union = new RectF(s.bounds);
            else union.union(s.bounds);
        }
        for (CanvasImage img : selectedImages) {
            RectF b = img.bounds();
            if (union == null) union = b;
            else union.union(b);
        }
        for (CanvasTextField tf : selectedTextFields) {
            RectF b = tf.bounds();
            if (union == null) union = b;
            else union.union(b);
        }
        if (union == null || union.isEmpty()) {
            selFrameValid = false;
            return;
        }
        selFramePivotX = union.centerX();
        selFramePivotY = union.centerY();
        float hw = union.width() * 0.5f;
        float hh = union.height() * 0.5f;
        selFrameLocalBounds.set(-hw, -hh, hw, hh);
        selFrameRotDeg = 0f;
        if (selectedImages.size() == 1 && selectedStrokes.isEmpty()) {
            selFrameRotDeg = selectedImages.get(0).rotationDeg;
        }
        selFrameValid = true;
    }

    /** Map world point into selection-local coordinates (unrotated frame). */
    private float[] worldToSelLocal(float wx, float wy) {
        float dx = wx - selFramePivotX;
        float dy = wy - selFramePivotY;
        double rad = Math.toRadians(-selFrameRotDeg);
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        return new float[]{c * dx - s * dy, s * dx + c * dy};
    }

    /** @return ROTATE, SCALE, RESIZE, MOVE, or NONE */
    private SelGesture hitGimbal(float screenX, float screenY) {
        RectF bounds = selectionBoundsWorld();
        if (bounds == null) return SelGesture.NONE;
        float[] w = screenToWorld(screenX, screenY);
        float wx = w[0], wy = w[1];
        float r = gimbalHitRadius();
        float r2 = r * r;
        float pad = 8f / viewScale();
        RectF box = tmpRect;

        if (selectionSupportsBoxResize()) {
            box.set(bounds);
            box.inset(-pad, -pad);
            fillBoxResizeHandles(box, gimbalHandles);
            for (int i = 0; i < 8; i++) {
                float hx = gimbalHandles[i * 2];
                float hy = gimbalHandles[i * 2 + 1];
                float dx = wx - hx;
                float dy = wy - hy;
                if (dx * dx + dy * dy <= r2) {
                    resizeHandle = i;
                    resizeStartUnion.set(bounds);
                    setBoxResizeAnchor(i, box);
                    return SelGesture.RESIZE;
                }
            }
            RectF hit = new RectF(box);
            hit.inset(-r, -r);
            if (hit.contains(wx, wy) || hitSelection(screenX, screenY)) {
                return SelGesture.MOVE;
            }
            return SelGesture.NONE;
        }

        if (selectionCanTransform() && selFrameValid) {
            float[] local = worldToSelLocal(wx, wy);
            float lx = local[0];
            float ly = local[1];
            box.set(selFrameLocalBounds);
            box.inset(-pad, -pad);

            float cx = box.centerX();
            float rotY = box.top - rotateHandleOffset();
            float dx = lx - cx;
            float dy = ly - rotY;
            if (dx * dx + dy * dy <= r2) {
                gimbalPivotX = selFramePivotX;
                gimbalPivotY = selFramePivotY;
                gimbalPrevAngle = (float) Math.toDegrees(Math.atan2(wy - gimbalPivotY, wx - gimbalPivotX));
                return SelGesture.ROTATE;
            }
            fillGimbalCorners(box, gimbalCorners);
            for (int i = 0; i < 4; i++) {
                float hx = gimbalCorners[i * 2];
                float hy = gimbalCorners[i * 2 + 1];
                dx = lx - hx;
                dy = ly - hy;
                if (dx * dx + dy * dy <= r2) {
                    gimbalPivotX = selFramePivotX;
                    gimbalPivotY = selFramePivotY;
                    float[] cornerWorld = selLocalToWorld(hx, hy);
                    gimbalPrevDist = (float) Math.hypot(cornerWorld[0] - gimbalPivotX, cornerWorld[1] - gimbalPivotY);
                    if (gimbalPrevDist < 1f) gimbalPrevDist = 1f;
                    return SelGesture.SCALE;
                }
            }
            if (selectionCanStretch()) {
                fillBoxResizeHandles(box, gimbalHandles);
                for (int i = 4; i < 8; i++) {
                    dx = lx - gimbalHandles[i * 2];
                    dy = ly - gimbalHandles[i * 2 + 1];
                    if (dx * dx + dy * dy <= r2) {
                        stretchEdge = i - 4;
                        return SelGesture.STRETCH;
                    }
                }
            }
            RectF hit = new RectF(box);
            hit.inset(-r, -r);
            if (hit.contains(lx, ly) || hitSelection(screenX, screenY)) {
                return SelGesture.MOVE;
            }
            return SelGesture.NONE;
        }

        box.set(bounds);
        box.inset(-pad, -pad);

        if (selectionCanTransform()) {
            float cx = box.centerX();
            float rotY = box.top - rotateHandleOffset();
            float dx = wx - cx;
            float dy = wy - rotY;
            if (dx * dx + dy * dy <= r2) {
                gimbalPivotX = cx;
                gimbalPivotY = box.centerY();
                gimbalPrevAngle = (float) Math.toDegrees(Math.atan2(wy - gimbalPivotY, wx - gimbalPivotX));
                return SelGesture.ROTATE;
            }
            fillGimbalCorners(box, gimbalCorners);
            for (int i = 0; i < 4; i++) {
                float hx = gimbalCorners[i * 2];
                float hy = gimbalCorners[i * 2 + 1];
                dx = wx - hx;
                dy = wy - hy;
                if (dx * dx + dy * dy <= r2) {
                    gimbalPivotX = box.centerX();
                    gimbalPivotY = box.centerY();
                    gimbalPrevDist = (float) Math.hypot(hx - gimbalPivotX, hy - gimbalPivotY);
                    if (gimbalPrevDist < 1f) gimbalPrevDist = 1f;
                    return SelGesture.SCALE;
                }
            }
        }

        RectF hit = new RectF(box);
        hit.inset(-r, -r);
        if (hit.contains(wx, wy) || hitSelection(screenX, screenY)) {
            return SelGesture.MOVE;
        }
        return SelGesture.NONE;
    }

    private float[] selLocalToWorld(float lx, float ly) {
        double rad = Math.toRadians(selFrameRotDeg);
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        return new float[]{
                selFramePivotX + c * lx - s * ly,
                selFramePivotY + s * lx + c * ly
        };
    }

    private boolean beginSelectionGesture(float screenX, float screenY) {
        SelGesture g = hitGimbal(screenX, screenY);
        if (g == SelGesture.NONE) {
            selGesture = SelGesture.NONE;
            movingSelection = false;
            transformingSelection = false;
            gestureStartSnap = null;
            return false;
        }
        selGesture = g;
        movingSelection = (g == SelGesture.MOVE);
        transformingSelection = (g == SelGesture.ROTATE || g == SelGesture.SCALE || g == SelGesture.RESIZE
                || g == SelGesture.STRETCH);
        selLastScreenX = screenX;
        selLastScreenY = screenY;
        selMoveWorldDx = 0f;
        selMoveWorldDy = 0f;
        selShaken = false;
        if (shake == null) {
            // A short back and forth is enough; a selection carried further is being moved.
            shake = new ShakeDetector(dp(10f), dp(100f));
        }
        shake.reset(screenX, screenY, android.os.SystemClock.uptimeMillis());
        // Defer undo snapshot — copying stroke points on DOWN blocked the first MOVE.
        gestureStartSnap = null;
        contentDirty = false;
        selOverlayActive = true;
        releaseSelDragBitmap();
        // Backdrop already omits the selection (see backdropSkipSelected) — no punch.
        return true;
    }

    private boolean continueSelectionGesture(float screenX, float screenY) {
        if (selGesture == SelGesture.NONE) return false;
        if (gestureStartSnap == null) {
            gestureStartSnap = snapshotSelectionGeometry();
            // Hide floating chrome on the first MOVE, not DOWN (avoids a pre-drag flash).
            if (listener != null) listener.onNavigationChanged(true);
        }
        if (selGesture == SelGesture.MOVE) {
            if (selShaken) return true;
            float scale = viewScale();
            long nowMs = android.os.SystemClock.uptimeMillis();
            // Shaking the selection asks for the magic button.
            boolean shaken = shake.onMove(screenX, screenY, nowMs);
            if (shaken && !selectedStrokes.isEmpty()) {
                selShaken = true;
                // It was not a move: everything goes back to where it was picked up.
                translateSelection(-selMoveWorldDx, -selMoveWorldDy);
                selDragScreenDx -= selMoveWorldDx * scale;
                selDragScreenDy -= selMoveWorldDy * scale;
                selMoveWorldDx = 0f;
                selMoveWorldDy = 0f;
                performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
                invalidate();
                notifySelectionLayout();
                selDropAfterShake = listener != null && listener.onSelectionShaken();
                return true;
            }
            float sdx = screenX - selLastScreenX;
            float sdy = screenY - selLastScreenY;
            translateSelection(sdx / scale, sdy / scale);
            selMoveWorldDx += sdx / scale;
            selMoveWorldDy += sdy / scale;
            selDragScreenDx += sdx;
            selDragScreenDy += sdy;
            selLastScreenX = screenX;
            selLastScreenY = screenY;
            invalidate();
            // Overlays live in the host's space, so a dragged element has to be told
            // to follow. Without this the gimbals moved and the content stayed put
            // until some later event happened to reposition it.
            notifySelectionLayout();
            return true;
        }
        float[] w = screenToWorld(screenX, screenY);
        if (selGesture == SelGesture.ROTATE) {
            float angle = (float) Math.toDegrees(Math.atan2(w[1] - gimbalPivotY, w[0] - gimbalPivotX));
            float deltaDeg = angle - gimbalPrevAngle;
            if (deltaDeg > 180f) deltaDeg -= 360f;
            if (deltaDeg < -180f) deltaDeg += 360f;
            rotateScaleSelectionAround(gimbalPivotX, gimbalPivotY, deltaDeg, 1f);
            if (selFrameValid) selFrameRotDeg += deltaDeg;
            gimbalPrevAngle = angle;
            invalidate();
            notifySelectionLayout();
            return true;
        }
        if (selGesture == SelGesture.SCALE) {
            float dist = (float) Math.hypot(w[0] - gimbalPivotX, w[1] - gimbalPivotY);
            if (dist < 1f) dist = 1f;
            float scale = dist / gimbalPrevDist;
            if (scale < 0.05f) scale = 0.05f;
            if (scale > 8f) scale = 8f;
            rotateScaleSelectionAround(gimbalPivotX, gimbalPivotY, 0f, scale);
            if (selFrameValid) {
                selFrameLocalBounds.left *= scale;
                selFrameLocalBounds.top *= scale;
                selFrameLocalBounds.right *= scale;
                selFrameLocalBounds.bottom *= scale;
            }
            gimbalPrevDist = dist;
            notifySelectionLayout();
            invalidate();
            return true;
        }
        if (selGesture == SelGesture.RESIZE) {
            applyBoxResizeFromPointer(w[0], w[1]);
            invalidate();
            if (editingTextField != null) notifySelectionLayout();
            return true;
        }
        if (selGesture == SelGesture.STRETCH) {
            stretchSelectionTo(w[0], w[1]);
            invalidate();
            notifySelectionLayout();
            return true;
        }
        return false;
    }

    /**
     * Handwriting and shapes can be stretched along one side of their (turned) frame: the
     * mid-edge handles. Images and text boxes keep their proportions, so not with those.
     */
    private boolean selectionCanStretch() {
        return selFrameValid && !selectedStrokes.isEmpty()
                && selectedImages.isEmpty() && selectedTextFields.isEmpty();
    }

    /**
     * Drags the {@link #stretchEdge} of the selection frame to the pointer, the opposite
     * edge staying put: everything selected is stretched (or squashed) along that axis of
     * the frame. A shape keeps its border width; it is the shape that changes.
     */
    private void stretchSelectionTo(float wx, float wy) {
        float[] local = worldToSelLocal(wx, wy);
        RectF b = selFrameLocalBounds;
        boolean horiz = stretchEdge >= 2;
        float min = 12f / Math.max(0.01f, viewScale());
        float anchor, edge, target;
        switch (stretchEdge) {
            case 0:
                anchor = b.bottom;
                edge = b.top;
                target = Math.min(local[1], anchor - min);
                break;
            case 1:
                anchor = b.top;
                edge = b.bottom;
                target = Math.max(local[1], anchor + min);
                break;
            case 2:
                anchor = b.right;
                edge = b.left;
                target = Math.min(local[0], anchor - min);
                break;
            case 3:
                anchor = b.left;
                edge = b.right;
                target = Math.max(local[0], anchor + min);
                break;
            default:
                return;
        }
        float span = edge - anchor;
        if (Math.abs(span) < 1e-3f) return;
        float f = (target - anchor) / span;
        if (!(f > 0f) || Math.abs(f - 1f) < 1e-4f) return;
        double rad = Math.toRadians(selFrameRotDeg);
        float cos = (float) Math.cos(rad), sin = (float) Math.sin(rad);
        float px = selFramePivotX, py = selFramePivotY;
        for (Stroke st : selectedStrokes) {
            for (Sample p : st.samples) {
                float dx = p.x - px, dy = p.y - py;
                float lx = cos * dx + sin * dy;
                float ly = -sin * dx + cos * dy;
                if (horiz) lx = anchor + (lx - anchor) * f;
                else ly = anchor + (ly - anchor) * f;
                p.x = px + cos * lx - sin * ly;
                p.y = py + sin * lx + cos * ly;
            }
            st.recomputeBounds();
        }
        switch (stretchEdge) {
            case 0: b.top = target; break;
            case 1: b.bottom = target; break;
            case 2: b.left = target; break;
            default: b.right = target; break;
        }
        // Keep the pivot at the frame's centre, so turning it afterwards turns it in place.
        float[] c = selLocalToWorld(b.centerX(), b.centerY());
        b.offset(-b.centerX(), -b.centerY());
        selFramePivotX = c[0];
        selFramePivotY = c[1];
        contentDirty = true;
    }

    /** How far (world units) the current selection move has carried it so far. */
    private float selMoveWorldDx, selMoveWorldDy;

    private void endSelectionGesture() {
        boolean wasActive = selGesture != SelGesture.NONE;
        // A shake put everything back: nothing moved, so no undo step and nothing to save.
        if (selShaken) contentDirty = false;
        selShaken = false;
        boolean drop = selDropAfterShake;
        selDropAfterShake = false;
        boolean dirty = contentDirty;
        if (wasActive) enforceLiveAspects();
        movingSelection = false;
        transformingSelection = false;
        selGesture = SelGesture.NONE;
        resizeHandle = -1;
        stretchEdge = -1;
        releaseSelDragBitmap();
        if (wasActive && dirty && gestureStartSnap != null) {
            undoStack.addLast(gestureStartSnap);
            clearRedo();
            historyChanged();
            while (undoStack.size() > MAX_UNDO) undoStack.removeFirst();
        }
        gestureStartSnap = null;
        // Selection stays as an overlay on a backdrop that omits it — no bake needed.
        selOverlayActive = hasSelection();
        if (wasActive) {
            invalidate();
            if (listener != null) listener.onNavigationChanged(false);
        }
        if (dirty) flushContentDirty();
        // The shake was the whole point of picking it up: the ink is on its own again.
        if (drop && hasSelection()) clearSelection();
    }

    private void drawSelectionGimbals(Canvas canvas, RectF bounds, float scale) {
        float pad = 8f / scale;
        RectF box = tmpRect;
        box.set(bounds);
        box.inset(-pad, -pad);
        float r = 10f / scale;
        gimbalStrokePaint.setStrokeWidth(2f / scale);

        int handleCount = selectionSupportsBoxResize() ? 8 : 4;
        if (handleCount == 8) fillBoxResizeHandles(box, gimbalHandles);
        else fillGimbalCorners(box, gimbalCorners);
        float[] handles = handleCount == 8 ? gimbalHandles : gimbalCorners;
        for (int i = 0; i < handleCount; i++) {
            float hx = handles[i * 2];
            float hy = handles[i * 2 + 1];
            float hr = (i >= 4) ? r * 0.85f : r;
            canvas.drawCircle(hx, hy, hr, gimbalFillPaint);
            canvas.drawCircle(hx, hy, hr, gimbalStrokePaint);
        }
        if (handleCount == 4 && selectionCanStretch()) {
            // Stretch handles: a short bar along each edge's middle.
            fillBoxResizeHandles(box, gimbalHandles);
            for (int i = 4; i < 8; i++) {
                float hx = gimbalHandles[i * 2];
                float hy = gimbalHandles[i * 2 + 1];
                boolean vertical = i >= 6;
                float hw = vertical ? r * 0.55f : r * 1.3f;
                float hh = vertical ? r * 1.3f : r * 0.55f;
                tmpRect2.set(hx - hw, hy - hh, hx + hw, hy + hh);
                canvas.drawRoundRect(tmpRect2, r * 0.55f, r * 0.55f, gimbalFillPaint);
                canvas.drawRoundRect(tmpRect2, r * 0.55f, r * 0.55f, gimbalStrokePaint);
            }
        }
        if (selectionCanTransform() && !selectionSupportsBoxResize()) {
            float cx = box.centerX();
            float rotY = box.top - rotateHandleOffset();
            canvas.drawLine(cx, box.top, cx, rotY, gimbalStrokePaint);
            canvas.drawCircle(cx, rotY, r * 1.15f, gimbalFillPaint);
            canvas.drawCircle(cx, rotY, r * 1.15f, gimbalStrokePaint);
        }
    }

    private void drawSelectionOverlay(Canvas canvas, float scale) {
        if (drawingLasso || drawingTextRect) return;
        // Content blocks carry their own card chrome — no text-field gimbals/dashes.
        if (selectionIsOnlyContentBlocks()) return;
        RectF selBounds = overlayBoundsWorld();
        if (selBounds == null && !hasSelection()) return;

        if (selFrameValid && selectionCanTransform()) {
            float pad = 8f / scale;
            selectionPaint.setStyle(Paint.Style.STROKE);
            selectionPaint.setStrokeWidth(2.5f / scale);
            selectionPaint.setColor(chromeAccent);
            selectionPaint.setPathEffect(selectionDash);
            canvas.save();
            canvas.translate(selFramePivotX, selFramePivotY);
            canvas.rotate(selFrameRotDeg);
            RectF box = tmpRect;
            box.set(selFrameLocalBounds);
            box.inset(-pad, -pad);
            canvas.drawRect(box, selectionPaint);
            selectionPaint.setPathEffect(null);
            if (hasSelection()) drawSelectionGimbals(canvas, selFrameLocalBounds, scale);
            canvas.restore();
            return;
        }

        if (selBounds == null) return;
        float pad = 8f / scale;
        selectionPaint.setStyle(Paint.Style.STROKE);
        selectionPaint.setStrokeWidth(2.5f / scale);
        selectionPaint.setColor(chromeAccent);
        selectionPaint.setPathEffect(selectionDash);
        canvas.drawRect(
                selBounds.left - pad, selBounds.top - pad,
                selBounds.right + pad, selBounds.bottom + pad,
                selectionPaint);
        selectionPaint.setPathEffect(null);
        if (hasSelection()) drawSelectionGimbals(canvas, selBounds, scale);
    }

    /** Draw only selected canvas objects (used during drag overlay mode). */
    private void drawSelectedContent(Canvas canvas, float scale) {
        for (CanvasTextField tf : selectedTextFields) {
            // Drawn by the overlay editor instead; drawing it here too during a
            // move/resize leaves the pre-gesture text stranded on the canvas.
            if (tf == editingTextField) continue;
            tf.draw(canvas, true);
        }

        for (Stroke s : selectedStrokes) {
            drawStroke(canvas, s);
        }

        for (CanvasImage img : selectedImages) {
            img.draw(canvas, imagePaint);
        }
    }

    private RectF selectionBoundsWorld() {
        RectF r = null;
        for (Stroke s : selectedStrokes) {
            if (s.bounds.isEmpty()) continue;
            if (r == null) r = new RectF(s.bounds);
            else r.union(s.bounds);
        }
        for (CanvasImage img : selectedImages) {
            RectF b = img.bounds();
            if (r == null) r = b;
            else r.union(b);
        }
        for (CanvasTextField tf : selectedTextFields) {
            RectF b = tf.bounds();
            if (r == null) r = b;
            else r.union(b);
        }
        return r;
    }

    private RectF overlayBoundsWorld() {
        RectF r = selectionBoundsWorld();
        if (r != null) return r;
        if (hasLassoRegion()) return lassoRegionBounds;
        return null;
    }

    private float[] selectionCentroid() {
        float sx = 0f, sy = 0f;
        int n = 0;
        for (Stroke s : selectedStrokes) {
            if (s.bounds.isEmpty()) continue;
            sx += s.bounds.centerX();
            sy += s.bounds.centerY();
            n++;
        }
        for (CanvasImage img : selectedImages) {
            sx += img.cx;
            sy += img.cy;
            n++;
        }
        for (CanvasTextField tf : selectedTextFields) {
            sx += tf.cx;
            sy += tf.cy;
            n++;
        }
        if (n == 0) return new float[]{0f, 0f};
        return new float[]{sx / n, sy / n};
    }

    private static boolean pointInPolygon(float x, float y, List<float[]> poly) {
        int n = poly.size();
        if (n < 3) return false;
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            float xi = poly.get(i)[0], yi = poly.get(i)[1];
            float xj = poly.get(j)[0], yj = poly.get(j)[1];
            boolean intersect = ((yi > y) != (yj > y))
                    && (x < (xj - xi) * (y - yi) / (yj - yi + 0f) + xi);
            if (intersect) inside = !inside;
        }
        return inside;
    }

    /** A text box is picked up when the lasso path crosses it or encloses its centre. */
    private boolean lassoTouchesTextField(CanvasTextField tf) {
        if (pointInPolygon(tf.cx, tf.cy, lassoPoints)) return true;
        for (int i = 0; i < lassoPoints.size(); i++) {
            float[] a = lassoPoints.get(i);
            if (tf.contains(a[0], a[1])) return true;
            if (i == 0) continue;
            float[] b = lassoPoints.get(i - 1);
            float len = (float) Math.hypot(a[0] - b[0], a[1] - b[1]);
            int steps = (int) (len / 8f);
            for (int k = 1; k < steps; k++) {
                float t = k / (float) steps;
                if (tf.contains(b[0] + (a[0] - b[0]) * t, b[1] + (a[1] - b[1]) * t)) return true;
            }
        }
        return false;
    }

    private void finalizeLassoSelection() {
        long perf = Perf.begin("canvas.lassoSelect");
        try {
            finalizeLassoSelectionInner();
        } finally {
            Perf.end("canvas.lassoSelect", perf, perfSceneSize());
        }
    }

    /** The lasso hardly moved: a tap, not a loop. */
    private boolean lassoIsTap() {
        float[] a = lassoPoints.get(0);
        float max = 10f / Math.max(0.01f, viewScale());
        for (float[] p : lassoPoints) {
            if (Math.abs(p[0] - a[0]) > max || Math.abs(p[1] - a[1]) > max) return false;
        }
        return true;
    }

    private void finalizeLassoSelectionInner() {
        selectedStrokes.clear();
        selectedImages.clear();
        selectedTextFields.clear();
        hasLassoRegion = false;
        lassoRegionBounds.setEmpty();

        if (lassoPoints.size() < 3 || lassoIsTap()) {
            // A tap with the lasso: pick the text box, shape or image under the tip.
            float[] at = lassoPoints.isEmpty() ? null : lassoPoints.get(0);
            lassoPoints.clear();
            drawingLasso = false;
            if (at != null && tapSelectAt(at[0], at[1]) && hasSelection()) {
                if (listener != null) listener.onLassoRegionChanged(false);
                return;
            }
            invalidate();
            notifySelectionChanged();
            if (listener != null) listener.onLassoRegionChanged(false);
            return;
        }

        // Min/max by hand: a RectF set to one point is still isEmpty(), so an
        // isEmpty()-then-union loop kept restarting and ended on the last point alone.
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] p : lassoPoints) {
            minX = Math.min(minX, p[0]);
            minY = Math.min(minY, p[1]);
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
        }
        lassoRegionBounds.set(minX, minY, maxX, maxY);
        hasLassoRegion = true;

        if (lassoSelectInk || lassoSelectHighlighter) {
            for (Stroke s : inkStrokes) {
                boolean target = s.brush == BRUSH_HIGHLIGHTER ? lassoSelectHighlighter : lassoSelectInk;
                if (!target) continue;
                // Most strokes are nowhere near the lasso; the polygon test is per sample.
                if (!s.bounds.isEmpty() && !RectF.intersects(s.bounds, lassoRegionBounds)) continue;
                if (s.brush == BRUSH_SHAPE) {
                    // A shape's samples are its frame, not its outline: test the outline.
                    if (lassoTouchesShape(s)) selectedStrokes.add(s);
                    continue;
                }
                for (Sample p : s.samples) {
                    if (p.x < lassoRegionBounds.left || p.x > lassoRegionBounds.right
                            || p.y < lassoRegionBounds.top || p.y > lassoRegionBounds.bottom) continue;
                    if (pointInPolygon(p.x, p.y, lassoPoints)) {
                        selectedStrokes.add(s);
                        break;
                    }
                }
            }
        }
        if (lassoSelectImages) {
            for (CanvasImage img : images) {
                if (pointInPolygon(img.cx, img.cy, lassoPoints)) {
                    selectedImages.add(img);
                }
            }
        }
        if (lassoSelectText) {
            for (CanvasTextField tf : textFields) {
                if (lassoTouchesTextField(tf)) {
                    selectedTextFields.add(tf);
                }
            }
        }
        lassoPoints.clear();
        drawingLasso = false;
        recomputeSelectionFrame();
        selOverlayActive = false;
        markSceneDirty();
        invalidate();
        notifySelectionChanged();
        if (listener != null) listener.onLassoRegionChanged(true);
    }

    private void translateSelection(float dx, float dy) {
        if (dx == 0f && dy == 0f) return;
        for (Stroke s : selectedStrokes) {
            s.translate(dx, dy);
        }
        for (CanvasImage img : selectedImages) {
            img.cx += dx;
            img.cy += dy;
            img.markDirty();
        }
        for (CanvasTextField tf : selectedTextFields) {
            tf.cx += dx;
            tf.cy += dy;
        }
        if (selFrameValid) {
            selFramePivotX += dx;
            selFramePivotY += dy;
        }
        contentDirty = true;
    }

    private void rotateScaleSelection(float deltaDeg, float scale) {
        float[] c = selectionCentroid();
        rotateScaleSelectionAround(c[0], c[1], deltaDeg, scale);
    }

    private void applyBoxResizeFromPointer(float wx, float wy) {
        if (gestureStartSnap == null || resizeHandle < 0) return;
        float left;
        float right;
        float top;
        float bottom;
        if (resizeHandle >= 4) {
            switch (resizeHandle) {
                case 4:
                    left = resizeStartUnion.left;
                    right = resizeStartUnion.right;
                    top = wy;
                    bottom = resizeStartUnion.bottom;
                    if (bottom - top < 48f) top = bottom - 48f;
                    break;
                case 5:
                    left = resizeStartUnion.left;
                    right = resizeStartUnion.right;
                    top = resizeStartUnion.top;
                    bottom = wy;
                    if (bottom - top < 48f) bottom = top + 48f;
                    break;
                case 6:
                    left = wx;
                    right = resizeStartUnion.right;
                    top = resizeStartUnion.top;
                    bottom = resizeStartUnion.bottom;
                    if (right - left < 48f) left = right - 48f;
                    break;
                case 7:
                    left = resizeStartUnion.left;
                    right = wx;
                    top = resizeStartUnion.top;
                    bottom = resizeStartUnion.bottom;
                    if (right - left < 48f) right = left + 48f;
                    break;
                default:
                    return;
            }
        } else {
            left = Math.min(resizeAnchorX, wx);
            right = Math.max(resizeAnchorX, wx);
            top = Math.min(resizeAnchorY, wy);
            bottom = Math.max(resizeAnchorY, wy);
            if (right - left < 48f) {
                if (wx >= resizeAnchorX) right = left + 48f;
                else left = right - 48f;
            }
            if (bottom - top < 48f) {
                if (wy >= resizeAnchorY) bottom = top + 48f;
                else top = bottom - 48f;
            }
        }
        float oL = resizeStartUnion.left;
        float oT = resizeStartUnion.top;
        float oR = resizeStartUnion.right;
        float oB = resizeStartUnion.bottom;
        float oW = Math.max(1f, oR - oL);
        float oH = Math.max(1f, oB - oT);
        float nW = right - left;
        float nH = bottom - top;
        // Apply from gesture-start geometry — no full restoreGeometry() every frame.
        for (TextFieldSnap snap : gestureStartSnap.textFields) {
            float sL = snap.cx - snap.width * 0.5f;
            float sT = snap.cy - snap.height * 0.5f;
            float sR = snap.cx + snap.width * 0.5f;
            float sB = snap.cy + snap.height * 0.5f;
            float relL = (sL - oL) / oW;
            float relT = (sT - oT) / oH;
            float relR = (sR - oL) / oW;
            float relB = (sB - oT) / oH;
            snap.field.setBoundsPreview(
                    left + relL * nW,
                    top + relT * nH,
                    left + relR * nW,
                    top + relB * nH);
        }
        recomputeSelectionFrame();
        contentDirty = true;
    }

    private void rotateScaleSelectionAround(float pivotX, float pivotY, float deltaDeg, float scale) {
        if (!hasSelection()) return;
        if (Math.abs(deltaDeg) < 0.01f && Math.abs(scale - 1f) < 0.0001f) return;
        double rad = Math.toRadians(deltaDeg);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        for (Stroke s : selectedStrokes) {
            s.rotateScaleAround(pivotX, pivotY, cos, sin, scale);
        }
        for (CanvasImage img : selectedImages) {
            float dx = (img.cx - pivotX) * scale;
            float dy = (img.cy - pivotY) * scale;
            img.cx = pivotX + cos * dx - sin * dy;
            img.cy = pivotY + sin * dx + cos * dy;
            img.width *= scale;
            img.height *= scale;
            img.rotationDeg += deltaDeg;
            img.markDirty();
        }
        contentDirty = true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int penTool = event.getToolType(index);
        if (penTool == MotionEvent.TOOL_TYPE_STYLUS || penTool == MotionEvent.TOOL_TYPE_ERASER) {
            lastPenX = event.getX(index);
            lastPenY = event.getY(index);
            long now = android.os.SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                lastTipDownMs = now;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_UP) {
                lastTipUpMs = now;
            }
        }

        // Barrel buttons also arrive on the tip stream while contacting the screen.
        dispatchStylusButtons(event);

        // Any tip contact blocks opening a radial for the rest of this button hold.
        // Tip = erase when the primary button is (or was) held for erase — never a
        // favorite pick, no matter what hover gesture was in progress.
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            favoritesTipBlocked = true;
            favoritesArmed = false;
            favoritesArmAnchored = false;
            cancelFavoritesShow();
            if (favoritesButtonHeld || restorePencilAfterEraseTip != null
                    || shouldTipErase()) {
                favoritesGesturePressMs = 0;
                favoritesPrePressDirValid = false;
                clearRadialTipPress();
                        if (favoritesRadial.isOpen()) {
                    favoritesRadial.cancel();
                    invalidate();
                }
                currentTool = Tool.ERASER;
                eraseMode = true;
                penEraseArmed = true;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_UP) {
            if (!favoritesButtonHeld) favoritesTipBlocked = false;
        }

        if (swallowPenUntilUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swallowPenUntilUp = false;
            }
            return true;
        }

        // Sliding off the radial's undo/redo icon scrubs history until the tip lifts.
        if (radialScrubActive) {
            if (action == MotionEvent.ACTION_MOVE) {
                if (listener != null) {
                    listener.onUndoScrubDrag(event.getX(index) - radialScrubOriginX);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                radialScrubActive = false;
                if (listener != null) listener.onUndoScrubEnd();
            }
            return true;
        }

        // Radial tip: long-press removes; short tap on an icon activates;
        // otherwise highlight follows the tip and the pen-button release commits.
        // Skip while erasing — tip contact must punch ink, not steal the gesture.
        if (favoritesRadial.isOpen()
                && currentTool != Tool.ERASER && !eraseMode && !favoritesButtonHeld) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                favoritesArmed = false;
                favoritesArmAnchored = false;
                float sx = event.getX(index);
                float sy = event.getY(index);
                clearRadialTipPress();
                radialTipActive = true;
                radialTipDownX = sx;
                radialTipDownY = sy;
                radialTipLongFired = false;
                radialTipFlickPicked = false;
                String hit = favoritesRadial.pickAt(sx, sy);
                if (hit == null) {
                    // Tapped beside the items: just close the menu, draw nothing.
                    clearRadialTipPress();
                    favoritesRadial.cancel();
                    swallowPenUntilUp = true;
                    invalidate();
                    return true;
                }
                radialTipPendingId = hit;
                radialScrubCandidate = isUndoRedoFavorite(hit) ? hit : null;
                postDelayed(radialTipLongPress, ViewConfiguration.getLongPressTimeout());
                favoritesRadial.hoverAt(sx, sy);
                invalidate();
                return true;
            } else if (radialTipActive
                    && (action == MotionEvent.ACTION_MOVE
                    || action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_UP)) {
                float sx = event.getX(index);
                float sy = event.getY(index);
                if (action == MotionEvent.ACTION_MOVE && radialScrubCandidate != null
                        && !radialTipLongFired) {
                    float dx = sx - radialTipDownX;
                    float dy = sy - radialTipDownY;
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                        // Mostly sideways: hand over to the history scrubber.
                        clearRadialTipPress();
                        favoritesRadial.cancel();
                        invalidate();
                        radialScrubActive = true;
                        radialScrubOriginX = radialTipDownX + Math.signum(dx) * touchSlop;
                        if (listener != null) {
                            listener.onUndoScrubStart(radialTipDownX, radialTipDownY);
                            listener.onUndoScrubDrag(sx - radialScrubOriginX);
                        }
                        return true;
                    }
                    if (Math.abs(dy) > touchSlop) radialScrubCandidate = null;
                }
                if (action == MotionEvent.ACTION_MOVE) {
                    favoritesRadial.hoverAt(sx, sy);
                    invalidate();
                    // Moving off the pressed icon cancels a pending long-press remove,
                    // but keeps the menu open — highlight is the selection.
                    if (radialTipPendingId != null && !radialTipLongFired) {
                        float dx = sx - radialTipDownX;
                        float dy = sy - radialTipDownY;
                        float slop = touchSlop;
                        if (dx * dx + dy * dy > slop * slop) {
                            if (radialTipLongPress != null) removeCallbacks(radialTipLongPress);
                            radialTipPendingId = null;
                        }
                    }
                    return true;
                }
                boolean longFired = radialTipLongFired;
                String id = radialTipPendingId;
                clearRadialTipPress();
                if (longFired) return true;
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                    // Lifted still on the item it went down on: pick it.
                    if (id != null && id.equals(favoritesRadial.pickAt(sx, sy))) {
                        commitRadialPick(id);
                    }
                    return true;
                }
                return true;
            }
        }

        // Any press cancels an in-flight fling immediately (all tools / pointers).
        // Record the interrupt before clearing scroller state — ACTION_DOWN must not
        // treat this as a cold tap (that blits the pre-scroll backdrop while held).
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            if (overscrollSnapping) cancelOverscrollSnap();
            if (panFlinging || !panScroller.isFinished()) {
                interruptedPanFling = true;
                stopPanFling();
            }
        }

        // During an active ink gesture, tool type must come from the stylus pointer —
        // ACTION_MOVE's action index is usually 0 (often a palm/finger).
        int toolIndex = index;
        if ((action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL)
                && inkPointerId >= 0) {
            int pi = inkPointerIndex(event);
            if (pi >= 0) toolIndex = pi;
        }
        int toolType = event.getToolType(toolIndex);
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS
                || toolType == MotionEvent.TOOL_TYPE_ERASER) {
            lastStylusAtMs = System.currentTimeMillis();
        } else if (action == MotionEvent.ACTION_DOWN) {
            // The hand resting on the glass never gets here: dispatchTouchEvent takes it out.
            palmStartDownMs = event.getDownTime();
            palmStartScrollX = camScrollX;
            palmStartScrollY = camScrollY;
            palmStartScale = camScale;
            // A pen stroke whose lift never came is over once a finger comes down well after it.
            // Only on a fresh touch: a pen held still sends nothing, and cutting it off mid-stroke
            // would be worse.
            if ((activeStroke != null || inkPointerId >= 0)
                    && System.currentTimeMillis() - lastStylusAtMs > INK_ABANDON_MS) {
                abandonInkStroke();
            }
        }

        if (action == MotionEvent.ACTION_DOWN) {
            // Skip input buffering so pan/stylus samples arrive with lower latency.
            try {
                requestUnbufferedDispatch(event);
            } catch (Throwable ignored) {
            }
            // The overlay EditText keeps focus when the canvas is touched, so tapping
            // away has to dismiss it explicitly. The move/resize handles sit outside the
            // field, so grabbing one must not count as tapping away.
            if (editingTextField != null && listener != null) {
                float[] w = screenToWorld(event.getX(index), event.getY(index));
                boolean onHandle =
                        hitGimbal(event.getX(index), event.getY(index)) != SelGesture.NONE;
                if (!onHandle && !editingTextField.contains(w[0], w[1])) {
                    listener.onTextFieldEditDismissRequested();
                }
            }
        }

        boolean stylus = toolType == MotionEvent.TOOL_TYPE_STYLUS
                || toolType == MotionEvent.TOOL_TYPE_ERASER
                || (activeStroke != null && inkPointerId >= 0);
        boolean hardwareEraser = toolType == MotionEvent.TOOL_TYPE_ERASER;

        boolean erasing = (currentTool == Tool.ERASER || eraseMode) || hardwareEraser;

        if (!document.isOpen() && stylus) {
            return true;
        }

        // Putting the pen down outside the selection with any tool but the lasso ends
        // the selection, leaving the items where they are; the stroke carries on.
        // The lasso handles its own selection below.
        if (stylus && action == MotionEvent.ACTION_DOWN
                && (currentTool != Tool.LASSO || hardwareEraser)
                && (hasSelection() || hasLassoRegion())) {
            float sx = event.getX(index);
            float sy = event.getY(index);
            if (!hitSelection(sx, sy) && hitGimbal(sx, sy) == SelGesture.NONE) {
                clearSelection();
            }
        }

        // Before the tools: with the text tool out, fingers would only ever draw a box.
        if (!stylus && handleFingerSwipes(event, action)) return true;

        if (currentTool == Tool.TEXT && !hardwareEraser) {
            handleTextFinger(event, action);
            return true;
        }

        if (currentTool == Tool.LASSO && stylus && !hardwareEraser) {
            float sx = event.getX(index);
            float sy = event.getY(index);
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                if (hasSelection() && beginSelectionGesture(sx, sy)) {
                    drawingLasso = false;
                    lassoPoints.clear();
                    return true;
                }
            }
            if (selGesture != SelGesture.NONE) {
                float mx = event.getX(0);
                float my = event.getY(0);
                if (action == MotionEvent.ACTION_MOVE) {
                    continueSelectionGesture(mx, my);
                    return true;
                }
                if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_POINTER_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    endSelectionGesture();
                    return true;
                }
            }
            handleLassoDraw(event, action, index);
            return true;
        }

        if (!stylus) {
            // Stepping into a placed element is checked before anything else: the first
            // tap selects it, and from then on the selection handler eats every touch,
            // so a GestureDetector would never see the second one.
            if (action == MotionEvent.ACTION_DOWN) {
                // Clear first: the scrim the host puts up swallows the rest of the
                // entering gesture, so the UP that would have reset this never arrives
                // and every later finger touch was dropped on the floor.
                swallowingLiveEnter = false;
                if (liveArtifactDoubleTap(event.getX(index), event.getY(index))) {
                    swallowingLiveEnter = true;
                    return true;
                }
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                noteLiveTapRelease(
                        action == MotionEvent.ACTION_UP,
                        event.getX(index),
                        event.getY(index));
            }
            if (swallowingLiveEnter) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    swallowingLiveEnter = false;
                }
                return true;
            }
            if (hasSelection() && handleSelectionTouch(event, action)) {
                return true;
            }
            gestureDetector.onTouchEvent(event);
            scaleDetector.onTouchEvent(event);
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    // interruptedPanFling may already be set by the press-to-stop hook above.
                    boolean wasFlinging = interruptedPanFling
                            || panFlinging
                            || !panScroller.isFinished();
                    stopPanFling();
                    if (panVelocityTracker != null) panVelocityTracker.recycle();
                    panVelocityTracker = VelocityTracker.obtain();
                    panVelocityTracker.addMovement(event);
                    suppressFingerNav = false;
                    fingerPanArmed = false;
                    pinchChangedScale = false;
                    pinchStartScale = camScale;
                    interruptedPanFling = wasFlinging;
                    fingerDownX = event.getX();
                    fingerDownY = event.getY();
                    lastFocusX = fingerDownX;
                    lastFocusY = fingerDownY;
                    removeCallbacks(fingerLongPressRunnable);
                    // Do not cancel warmBackdropRunnable — that aborted sharp PDF
                    // upgrades when the next touch arrived before the idle rebuild.
                    postDelayed(fingerLongPressRunnable,
                            ViewConfiguration.getLongPressTimeout());
                    if (wasFlinging) {
                        // Stay on the live-nav draw path while the finger is held —
                        // dropping navigating here would blit the pre-scroll backdrop.
                        setNavigating(true);
                        beginNavigation();
                        invalidate();
                    } else {
                        setNavigating(false);
                        beginNavigation();
                    }
                    break;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                    stopPanFling();
                    // Fingers spreading is not travel: drop the history so a pinch
                    // cannot be read as a flick when the hand comes off.
                    if (panVelocityTracker != null) panVelocityTracker.clear();
                    interruptedPanFling = false;
                    removeCallbacks(fingerLongPressRunnable);
                    if (!suppressFingerNav) {
                        fingerPanArmed = true;
                        setNavigating(true);
                        beginNavigation();
                        setNavFocus(event, -1);
                    }
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (panVelocityTracker != null) panVelocityTracker.addMovement(event);
                    if (suppressFingerNav) break;
                    boolean armedNow = false;
                    if (!fingerPanArmed && event.getPointerCount() == 1) {
                        float dx = event.getX() - fingerDownX;
                        float dy = event.getY() - fingerDownY;
                        // Use touch-slop so a steady long-press is not cancelled by noise.
                        // After stopping a coast, still require the same slop.
                        float armSlop = touchSlop;
                        if (dx * dx + dy * dy < armSlop * armSlop) break;
                        // Movement cancels long-press; pan starts from the down point
                        // so the first frame includes the motion that armed it.
                        removeCallbacks(fingerLongPressRunnable);
                        interruptedPanFling = false;
                        fingerPanArmed = true;
                        setNavigating(true);
                        if (!navSnapshotActive) beginNavigation();
                        lastFocusX = fingerDownX;
                        lastFocusY = fingerDownY;
                        armedNow = true;
                    }
                    if (navigating && event.getPointerCount() > 0) {
                        float[] focus = navFocus(event, -1);
                        float dx = focus[0] - lastFocusX;
                        float dy = focus[1] - lastFocusY;
                        float jump = mmToPx(JUMP_MM);
                        // The move that arms a one-finger pan carries all the way from where
                        // it landed, which after the palm filter's hold can be far: that is
                        // the finger, not a leap, and dropping it left the page behind it.
                        if (!armedNow && dx * dx + dy * dy > jump * jump) {
                            // The touch point leapt: a palm joining or leaving, not a
                            // finger. Carry on from where it is now instead of jumping.
                            lastFocusX = focus[0];
                            lastFocusY = focus[1];
                            break;
                        }
                        // Pages that fit the width stay centered — ignore horizontal pan.
                        if (documentFitsHorizontally() || pinchScaling) dx = 0f;
                        // During pinch, onScale usually already applied focus pan + scale and
                        // synced lastFocus — residual is ~0. If onScale skipped this event
                        // (pure two-finger pan), apply the leftover translate here.
                        if (dx != 0f || dy != 0f) {
                            panCameraBy(dx, dy);
                            clampDocumentCamera();
                            lastFocusX = focus[0];
                            lastFocusY = focus[1];
                            invalidate();
                        } else {
                            lastFocusX = focus[0];
                            lastFocusY = focus[1];
                        }
                    }
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    if (panVelocityTracker != null) panVelocityTracker.clear();
                    if (!suppressFingerNav) setNavFocus(event, event.getActionIndex());
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(fingerLongPressRunnable);
                    removeCallbacks(freezeNavigationRunnable);
                    boolean wasNav = navigating || navSnapshotActive;
                    float vx = 0f;
                    float vy = 0f;
                    if (panVelocityTracker != null) {
                        panVelocityTracker.addMovement(event);
                        if (action == MotionEvent.ACTION_UP && fingerPanArmed && !suppressFingerNav) {
                            panVelocityTracker.computeCurrentVelocity(1000, maxFlingVelocity);
                            vx = panVelocityTracker.getXVelocity();
                            vy = panVelocityTracker.getYVelocity();
                        }
                        panVelocityTracker.recycle();
                        panVelocityTracker = null;
                    }
                    boolean tapStoppedFling = interruptedPanFling && !fingerPanArmed;
                    boolean committedPage = false;
                    if (action == MotionEvent.ACTION_UP && !tapStoppedFling) {
                        committedPage = finishOverscrollOnRelease(vy);
                    }
                    boolean pastRest = documentPastRestBottom() > 0.5f
                            || documentPastRestTop() > 0.5f
                            || overscrollCharge > 0.01f;
                    fingerPanArmed = false;
                    interruptedPanFling = false;
                    suppressFingerNav = false;
                    pinchScaling = false;
                    // Never fling out of an incomplete overscroll — always ease back.
                    // Nor out of a pinch: the tracked finger travels fast while the
                    // hand spreads, so releasing quickly handed that speed to the
                    // scroller and the page drifted on after the zoom before clamping
                    // back. Releasing slowly left no velocity, which is why holding
                    // still at the end always looked fine.
                    if (action == MotionEvent.ACTION_UP
                            && wasNav
                            && !pinchChangedScale
                            && !tapStoppedFling
                            && !committedPage
                            && !pastRest
                            && (Math.abs(vx) > minFlingVelocity || Math.abs(vy) > minFlingVelocity)) {
                        startPanFling(vx, vy);
                    } else {
                        setNavigating(false);
                        endNavigation();
                        if (wasNav || tapStoppedFling || committedPage || pastRest) invalidate();
                    }
                    break;
                }
            }
            return true;
        }

        if (erasing) {
            if (action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN) {
                settleNavigationForInk();
            }
            handleErase(event, action, index);
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (activeStroke != null) break;
                settleNavigationForInk();
                beginInkPointer(event, index);
                float[] w = screenToWorld(event.getX(index), event.getY(index));
                drawBaseline = null;
                activeStroke = new Stroke(inkColor, inkName);
                activeStroke.brush = brush;
                if (brush == BRUSH_INK) activeStroke.dash = lineStyle;
                cancelShapeHold();
                if (isDraggedBrush(brush)) {
                    beginDraggedStroke(activeStroke, w[0], w[1], event.getX(index), event.getY(index));
                    postInvalidateOnAnimation();
                    break;
                }
                addSample(activeStroke, w[0], w[1], pressureOf(event, index, -1));
                armShapeHold(activeStroke, event.getX(index), event.getY(index));
                postInvalidateOnAnimation();
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (activeStroke == null) break;
                int pi = inkPointerIndex(event);
                if (pi < 0) break;
                if (isDraggedBrush(activeStroke.brush)) {
                    // Tape and shapes follow the pen from where they started.
                    float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                    Sample end = activeStroke.samples.get(activeStroke.samples.size() - 1);
                    end.x = w[0];
                    end.y = w[1];
                    postInvalidateOnAnimation();
                    break;
                }
                if (snapBase != null) {
                    // Snapped and still held: the pen now resizes the shape.
                    float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                    resizeSnappedShape(w[0], w[1]);
                    break;
                }
                for (int i = 0; i < event.getHistorySize(); i++) {
                    float[] w = screenToWorld(event.getHistoricalX(pi, i), event.getHistoricalY(pi, i));
                    addSample(activeStroke, w[0], w[1], pressureOf(event, pi, i));
                }
                float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                addSample(activeStroke, w[0], w[1], pressureOf(event, pi, -1));
                trackShapeHold(activeStroke, event.getX(pi), event.getY(pi));
                postInvalidateOnAnimation();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                // Ignore other fingers lifting while the stylus stroke is active.
                if (action == MotionEvent.ACTION_POINTER_UP
                        && event.getPointerId(index) != inkPointerId) {
                    break;
                }
                // One sample is a legitimate mark — a dot, dotting an i, a decimal
                // point. Requiring two threw every tap away after drawing it.
                cancelShapeHold();
                // A deliberate dot ends with ACTION_UP. A touch the system cancels before it
                // moved is not a mark: when one pen shows up as two input devices, the first
                // is cancelled the instant the second starts, and committing it left a stray
                // one-point stroke (a dot) under the start of every real stroke.
                if (activeStroke != null && isDraggedBrush(activeStroke.brush)) {
                    int ui = inkPointerIndex(event);
                    if (ui < 0) ui = index;
                    if (action == MotionEvent.ACTION_CANCEL
                            || !finishDraggedStroke(activeStroke, event.getX(ui), event.getY(ui))) {
                        activeStroke = null;
                        clearInkPointer();
                        postInvalidateOnAnimation();
                        break;
                    }
                }
                boolean cancelledBeforeMoving = action == MotionEvent.ACTION_CANCEL
                        && activeStroke != null && activeStroke.samples.size() < 2;
                if (activeStroke != null && !activeStroke.samples.isEmpty() && !cancelledBeforeMoving) {
                    commitInkTip(activeStroke);
                    final Stroke done = activeStroke;
                    done.recomputeBounds();
                    done.thin();
                    // Snapshot before add so undo removes this stroke.
                    recordUndoPoint();
                    inkStrokes.add(done);
                    commitStrokeToBackdrop(done);
                    post(this::notifyContentChanged);
                }
                drawBaseline = null;
                activeStroke = null;
                clearInkPointer();
                flushPendingPdfReady();
                postInvalidateOnAnimation();
                break;
            }
        }
        return true;
    }

    private void handleLassoDraw(MotionEvent event, int action, int index) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                drawingLasso = true;
                lassoPoints.clear();
                float[] w = screenToWorld(event.getX(index), event.getY(index));
                lassoPoints.add(new float[]{w[0], w[1]});
                lassoTipX = w[0];
                lassoTipY = w[1];
                if (Build.VERSION.SDK_INT >= 30) {
                    // Every pen move as it comes, like ink — not batched per frame.
                    try {
                        requestUnbufferedDispatch(event);
                    } catch (Exception ignored) {
                    }
                }
                invalidate();
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!drawingLasso) break;
                int pi = event.findPointerIndex(event.getPointerId(index));
                if (pi < 0) pi = 0;
                for (int i = 0; i < event.getHistorySize(); i++) {
                    float[] w = screenToWorld(event.getHistoricalX(pi, i), event.getHistoricalY(pi, i));
                    appendLassoPoint(w[0], w[1]);
                }
                float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                appendLassoPoint(w[0], w[1]);
                postInvalidateOnAnimation();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL:
                if (drawingLasso) finalizeLassoSelection();
                break;
        }
    }

    private void appendLassoPoint(float x, float y) {
        lassoTipX = x;
        lassoTipY = y;
        if (!lassoPoints.isEmpty()) {
            float[] last = lassoPoints.get(lassoPoints.size() - 1);
            float dx = x - last[0];
            float dy = y - last[1];
            // In screen pixels: a fixed world distance meant whole steps between
            // points when zoomed in.
            float min = 1.5f / Math.max(0.01f, viewScale());
            if (dx * dx + dy * dy < min * min) return;
        }
        lassoPoints.add(new float[]{x, y});
    }

    /** Size of the text box a plain tap creates with the text tool (world units). */
    private static final float TAP_TEXT_BOX_W = 320f;
    private static final float TAP_TEXT_BOX_H = 64f;

    /** Selects the topmost plain text box at (wx, wy) and asks for it to be edited. */
    private boolean editTextFieldAt(float wx, float wy) {
        for (int i = textFields.size() - 1; i >= 0; i--) {
            CanvasTextField tf = textFields.get(i);
            if (tf.contentBlock || tf.isLink() || !tf.contains(wx, wy)) continue;
            if (tf != editingTextField) selectOnlyTextField(tf);
            if (listener != null) listener.onTextFieldEditRequested(tf.id);
            return true;
        }
        return false;
    }

    private void handleTextFinger(MotionEvent event, int action) {
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float[] w = screenToWorld(event.getX(), event.getY());
                drawingTextRect = true;
                textRectStartX = textRectEndX = w[0];
                textRectStartY = textRectEndY = w[1];
                invalidate();
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!drawingTextRect) break;
                float[] w = screenToWorld(event.getX(), event.getY());
                textRectEndX = w[0];
                textRectEndY = w[1];
                invalidate();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!drawingTextRect) break;
                drawingTextRect = false;
                float left = Math.min(textRectStartX, textRectEndX);
                float top = Math.min(textRectStartY, textRectEndY);
                float width = Math.abs(textRectEndX - textRectStartX);
                float height = Math.abs(textRectEndY - textRectStartY);
                invalidate();
                // The touch became something else (three fingers landed): no box.
                if (action == MotionEvent.ACTION_CANCEL) break;
                if (width > 12f && height > 12f) {
                    addTextFieldRect(left, top, width, height);
                    if (listener != null) listener.onTextFieldRectCreated();
                } else if (editTextFieldAt(textRectStartX, textRectStartY)) {
                    // A tap on a box that is already there (empty ones too) opens it,
                    // rather than stacking a new box on top of it.
                } else {
                    // A tap: a fixed-size box with its top-left corner at the tap.
                    addTextFieldRect(textRectStartX, textRectStartY, TAP_TEXT_BOX_W, TAP_TEXT_BOX_H);
                    if (listener != null) listener.onTextFieldRectCreated();
                }
                break;
            }
        }
    }

    /** Finger/stylus on selection: move body, or drag gimbals to rotate/scale. */
    private boolean handleSelectionTouch(MotionEvent event, int action) {
        if (!hasSelection()) return false;

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                return beginSelectionGesture(event.getX(), event.getY());
            }
            case MotionEvent.ACTION_MOVE: {
                if (selGesture == SelGesture.NONE) return false;
                return continueSelectionGesture(event.getX(), event.getY());
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean handled = selGesture != SelGesture.NONE;
                endSelectionGesture();
                return handled;
            }
            default:
                return selGesture != SelGesture.NONE;
        }
    }

    private void handleErase(MotionEvent event, int action, int index) {
        float scale = viewScale();
        float radius = eraseRadiusPx / scale;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                eraseBaseline = null;
                eraseDidRemove = false;
                eraseDirtyValid = false;
                beginInkPointer(event, index);
                // Freeze a clean backdrop before punching / region rebuilds.
                if (sceneBackdropDirty || !sceneBackdropReady) {
                    rebuildSceneBackdropNow(/*skipSelected*/ false);
                } else {
                    ensureSceneBackdrop(getWidth(), getHeight());
                }
                int pi = event.findPointerIndex(event.getPointerId(index));
                if (pi < 0) pi = 0;
                float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                eraseX = w[0];
                eraseY = w[1];
                if (eraseAt(w[0], w[1], radius)) {
                    eraseDidRemove = true;
                    contentDirty = true;
                    applyEraseVisualUpdate(radius);
                }
                invalidate();
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                int pi = event.findPointerIndex(event.getPointerId(index));
                if (pi < 0) pi = 0;
                boolean removed = false;
                eraseDirtyValid = false;
                int hist = event.getHistorySize();
                int step = hist > 12 ? 2 : 1;
                for (int i = 0; i < hist; i += step) {
                    float[] w = screenToWorld(event.getHistoricalX(pi, i), event.getHistoricalY(pi, i));
                    eraseX = w[0];
                    eraseY = w[1];
                    removed |= eraseAt(w[0], w[1], radius);
                }
                float[] w = screenToWorld(event.getX(pi), event.getY(pi));
                eraseX = w[0];
                eraseY = w[1];
                removed |= eraseAt(w[0], w[1], radius);
                if (removed) {
                    eraseDidRemove = true;
                    contentDirty = true;
                    applyEraseVisualUpdate(radius);
                }
                invalidate();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL:
                eraseX = eraseY = Float.NaN;
                if (eraseDidRemove && eraseBaseline != null) {
                    undoStack.addLast(eraseBaseline);
                    clearRedo();
                    historyChanged();
                    while (undoStack.size() > MAX_UNDO) undoStack.removeFirst();
                }
                // One clean full rebuild after the gesture — not per-move.
                if (eraseDidRemove) markSceneDirty();
                eraseBaseline = null;
                eraseDidRemove = false;
                eraseDirtyValid = false;
                flushContentDirty();
                notifySelectionChanged();
                clearInkPointer();
                fireRestorePencilAfterEraseTip();
                flushPendingPdfReady();
                invalidate();
                break;
        }
    }

    /** Redraw only the dirty screen region instead of the whole canvas. */
    private void applyEraseVisualUpdate(float worldRadius) {
        if (!eraseDirtyValid) {
            markSceneDirty();
            return;
        }
        // Pad for stroke width / brush.
        float pad = worldRadius + 8f;
        eraseDirtyWorld.inset(-pad, -pad);
        rebuildBackdropRegion(eraseDirtyWorld);
        eraseDirtyValid = false;
    }

    private void rebuildBackdropRegion(RectF worldDirty) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureSceneBackdrop(w, h);
        if (sceneBackdrop == null) {
            markSceneDirty();
            return;
        }
        if (!sceneBackdropReady || sceneBackdropDirty) {
            rebuildSceneBackdropNow(backdropSkipSelected());
            return;
        }

        eraseMapPts[0] = worldDirty.left;
        eraseMapPts[1] = worldDirty.top;
        eraseMapPts[2] = worldDirty.right;
        eraseMapPts[3] = worldDirty.top;
        eraseMapPts[4] = worldDirty.right;
        eraseMapPts[5] = worldDirty.bottom;
        eraseMapPts[6] = worldDirty.left;
        eraseMapPts[7] = worldDirty.bottom;
        viewMatrix.mapPoints(eraseMapPts);
        float minX = eraseMapPts[0], minY = eraseMapPts[1];
        float maxX = eraseMapPts[0], maxY = eraseMapPts[1];
        for (int i = 2; i < 8; i += 2) {
            minX = Math.min(minX, eraseMapPts[i]);
            minY = Math.min(minY, eraseMapPts[i + 1]);
            maxX = Math.max(maxX, eraseMapPts[i]);
            maxY = Math.max(maxY, eraseMapPts[i + 1]);
        }
        int padPx = 4;
        // Screen coords shift by the overscan margin to land in bitmap space.
        eraseDirtyScreen.set(
                (int) Math.floor(minX) - padPx + overscanX,
                (int) Math.floor(minY) - padPx + overscanY,
                (int) Math.ceil(maxX) + padPx + overscanX,
                (int) Math.ceil(maxY) + padPx + overscanY);
        if (!eraseDirtyScreen.intersect(
                0, 0, sceneBackdrop.getWidth(), sceneBackdrop.getHeight())) {
            return;
        }

        releaseBackdropHw();  // repaired in place — the GPU copy no longer matches
        resetBands();
        sceneBackdropCanvas.setBitmap(sceneBackdrop);
        sceneBackdropCanvas.save();
        sceneBackdropCanvas.clipRect(eraseDirtyScreen);
        sceneBackdropCanvas.drawColor(sceneBgColor);
        sceneBackdropCanvas.translate(overscanX, overscanY);
        sceneCullOverride = worldDirty;
        try {
            drawSceneWorld(sceneBackdropCanvas, /*includeOverlays*/ false, /*skipSelected*/ false);
        } finally {
            sceneCullOverride = null;
        }
        sceneBackdropCanvas.restore();
    }

    private void unionEraseDirty(RectF bounds) {
        if (bounds == null || bounds.isEmpty()) return;
        if (!eraseDirtyValid) {
            eraseDirtyWorld.set(bounds);
            eraseDirtyValid = true;
        } else {
            eraseDirtyWorld.union(bounds);
        }
    }

    private boolean eraseAt(float x, float y, float radius) {
        boolean removed = false;

        if (eraseSelectInk || eraseSelectHighlighter) {
            Iterator<Stroke> it = inkStrokes.iterator();
            while (it.hasNext()) {
                Stroke s = it.next();
                boolean target = s.brush == BRUSH_HIGHLIGHTER ? eraseSelectHighlighter : eraseSelectInk;
                if (target && s.hit(x, y, radius)) {
                    if (eraseBaseline == null) eraseBaseline = captureContent();
                    unionEraseDirty(s.bounds);
                    it.remove();
                    selectedStrokes.remove(s);
                    removed = true;
                }
            }
        }

        if (eraseSelectText) {
            Iterator<CanvasTextField> tfIt = textFields.iterator();
            while (tfIt.hasNext()) {
                CanvasTextField tf = tfIt.next();
                if (tf == editingTextField) continue;
                tmpRect.set(tf.bounds());
                tmpRect.inset(-radius, -radius);
                if (tmpRect.contains(x, y)) {
                    if (eraseBaseline == null) eraseBaseline = captureContent();
                    unionEraseDirty(tf.bounds());
                    tfIt.remove();
                    selectedTextFields.remove(tf);
                    removed = true;
                }
            }
        }

        if (eraseSelectImages) {
            Iterator<CanvasImage> imgIt = images.iterator();
            while (imgIt.hasNext()) {
                CanvasImage img = imgIt.next();
                tmpRect.set(img.bounds());
                tmpRect.inset(-radius, -radius);
                if (tmpRect.contains(x, y) || img.contains(x, y)) {
                    if (eraseBaseline == null) eraseBaseline = captureContent();
                    unionEraseDirty(img.bounds());
                    imgIt.remove();
                    selectedImages.remove(img);
                    removed = true;
                }
            }
        }

        return removed;
    }

    private float[] navFocus(MotionEvent e, int skipIndex) {
        float sx = 0f, sy = 0f;
        int n = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            if (i == skipIndex) continue;
            sx += e.getX(i);
            sy += e.getY(i);
            n++;
        }
        if (n == 0) {
            navTmp[0] = lastFocusX;
            navTmp[1] = lastFocusY;
            return navTmp;
        }
        navTmp[0] = sx / n;
        navTmp[1] = sy / n;
        return navTmp;
    }

    private void setNavFocus(MotionEvent e, int skipIndex) {
        float[] f = navFocus(e, skipIndex);
        lastFocusX = f[0];
        lastFocusY = f[1];
    }

    private void markMatrixDirty() {
        inverseDirty = true;
        if (navSnapshotActive) {
            updateNavSnapshotTransform();
        }
        // Live document pan draws each frame — don't dirty the idle backdrop mid-gesture.
        if (!(document.isOpen() && (navigating || pinchScaling || panFlinging || overscrollSnapping))) {
            if (selGesture == SelGesture.NONE) {
                sceneBackdropDirty = true;
            }
        }
        if (document.isOpen() && (navigating || pinchScaling || navSnapshotActive || panFlinging
                || overscrollSnapping)) {
            clampDocumentCamera();
        }
        if (!navSnapshotActive
                && !navigating
                && !pinchScaling
                && !panFlinging
                && !overscrollSnapping
                && (hasSelection() || hasLassoRegion())
                && selGesture == SelGesture.NONE) {
            notifySelectionLayout();
        }
    }

    private void ensureInverse() {
        if (!inverseDirty) return;
        if (!viewMatrix.invert(inverse)) {
            inverse.reset();
        }
        inverseDirty = false;
        viewMatrix.getValues(matrixValues);
        float sx = matrixValues[Matrix.MSCALE_X];
        float shy = matrixValues[Matrix.MSKEW_Y];
        float scale = (float) Math.hypot(sx, shy);
        cachedViewScale = scale < 0.01f ? 0.01f : scale;
    }

    /** Fills {@link #worldTmp}; do not store the returned array. */
    private float[] screenToWorld(float x, float y) {
        ensureInverse();
        worldTmp[0] = x;
        worldTmp[1] = y;
        inverse.mapPoints(worldTmp);
        return worldTmp;
    }

    private void flushContentDirty() {
        if (!contentDirty) return;
        contentDirty = false;
        notifyContentChanged();
    }

    private float viewScale() {
        ensureInverse();
        return cachedViewScale;
    }

    private void notifyContentChanged() {
        fireSceneChanged(true);
        // An edit landing after its step was recorded (a drag, a slider) can make undo
        // possible or a step empty; the buttons follow.
        historyChanged();
        if (listener == null) return;
        listener.onContentChanged();
    }

    private void drawStroke(Canvas canvas, Stroke s) {
        drawStroke(canvas, s, strokePaint, strokeDrawPath);
    }

    /** Draws a finished stroke from its cached geometry, building it on first use. */
    private void drawStroke(Canvas canvas, Stroke s, Paint ink, Path scratch) {
        drawStroke(canvas, s, ink, scratch, Float.MAX_VALUE);
    }

    /** @param scale screen px per world unit; below {@link #THIN_BELOW_SCALE} a thinned copy is drawn. */
    private void drawStroke(Canvas canvas, Stroke s, Paint ink, Path scratch, float scale) {
        if (s.brush != BRUSH_INK) {
            drawEffectStroke(canvas, s, ink, false);
            return;
        }
        if (s.dash != LINE_SOLID) {
            drawDashedStroke(canvas, s, ink, false);
            return;
        }
        if (s.samples.size() <= 2) {
            drawStrokeSegments(canvas, s, ink, scratch);
            return;
        }
        StrokeGeom g = s.geom;
        int version = strokeGeomVersion;
        if (g == null || g.version != version) {
            g = buildStrokeGeom(s, version);
            if (g == null) {
                drawStrokeSegments(canvas, s, ink, scratch);
                return;
            }
            s.geom = g;
        }
        StrokeGeom thin = thinnedGeom(s, g, scale);
        if (thin != null) g = thin;
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        int core = PASS_PLAIN;
        if (needsPenOutline(s)) {
            // All of the outline first, so it never cuts into a later piece of the stroke.
            ink.setColor(PenOutline.color());
            for (int i = 0; i < g.paths.length; i++) {
                ink.setStrokeWidth(wide(g.widths[i], PASS_OUTLINE));
                canvas.drawPath(g.paths[i], ink);
            }
            core = PASS_CORE;
        }
        ink.setColor(s.color);
        for (int i = 0; i < g.paths.length; i++) {
            ink.setStrokeWidth(wide(g.widths[i], core));
            canvas.drawPath(g.paths[i], ink);
        }
    }

    /**
     * Same curve as {@link #drawStrokeSegments}: a line to the first midpoint, a
     * quadratic through each sample between midpoints, a line out to the last sample.
     * Consecutive pieces of similar width share one path.
     */
    private StrokeGeom buildStrokeGeom(Stroke s, int version) {
        return buildStrokeGeom(s.samples, version, GEOM_WIDTH_TOLERANCE);
    }

    private StrokeGeom buildStrokeGeom(List<Sample> pts, int version, float widthTolerance) {
        int n = pts.size();
        if (n < 3) return null;
        float follow = strokeFollow;
        ArrayList<Path> paths = new ArrayList<>();
        ArrayList<Float> widths = new ArrayList<>();
        Path cur = null;
        float curW = -1f;

        // Piece 0: p0 → mid(p0, p1)
        Sample p0 = pts.get(0);
        Sample p1 = pts.get(1);
        float w0 = (p0.width + p1.width) * 0.5f;
        cur = new Path();
        cur.moveTo(p0.x, p0.y);
        cur.lineTo((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f);
        curW = w0;

        for (int i = 1; i < n - 1; i++) {
            Sample a = pts.get(i);
            Sample b = pts.get(i + 1);
            Sample prev = pts.get(i - 1);
            float x0 = (prev.x + a.x) * 0.5f;
            float y0 = (prev.y + a.y) * 0.5f;
            float x1 = (a.x + b.x) * 0.5f;
            float y1 = (a.y + b.y) * 0.5f;
            float ctrlX = a.x + ((2f * a.x - (x0 + x1) * 0.5f) - a.x) * follow;
            float ctrlY = a.y + ((2f * a.y - (y0 + y1) * 0.5f) - a.y) * follow;
            if (Math.abs(a.width - curW) > curW * widthTolerance) {
                paths.add(cur);
                widths.add(curW);
                cur = new Path();
                cur.moveTo(x0, y0);
                curW = a.width;
            }
            cur.quadTo(ctrlX, ctrlY, x1, y1);
        }

        Sample last = pts.get(n - 1);
        Sample prev = pts.get(n - 2);
        float endW = (prev.width + last.width) * 0.5f;
        if (Math.abs(endW - curW) > curW * widthTolerance) {
            paths.add(cur);
            widths.add(curW);
            cur = new Path();
            cur.moveTo((prev.x + last.x) * 0.5f, (prev.y + last.y) * 0.5f);
            curW = endW;
        }
        cur.lineTo(last.x, last.y);
        paths.add(cur);
        widths.add(curW);

        float[] w = new float[widths.size()];
        for (int i = 0; i < w.length; i++) w[i] = widths.get(i);
        return new StrokeGeom(paths.toArray(new Path[0]), w, version);
    }

    /** Per-segment drawing for the stroke still under the pen (its samples change). */
    private void drawStrokeSegments(Canvas canvas, Stroke s, Paint ink, Path scratch) {
        int core = PASS_PLAIN;
        if (needsPenOutline(s)) {
            drawStrokeSegmentsPass(canvas, s, ink, scratch, PenOutline.color(), PASS_OUTLINE, 0);
            core = PASS_CORE;
        }
        drawStrokeSegmentsPass(canvas, s, ink, scratch, s.color, core, 0);
    }

    /** A stroke's passes: plain, or with the outline the outline and then the slimmer core. */
    private static final int PASS_PLAIN = 0, PASS_OUTLINE = 1, PASS_CORE = 2;

    /**
     * The width a pass draws at. With the readability outline the stroke keeps its own
     * width: the outline is drawn at it, and the colour inside it a little narrower.
     */
    private static float wide(float width, int pass) {
        if (pass != PASS_CORE) return width;
        return Math.max(width * 0.4f, width - PenOutline.strokeExtra(width));
    }

    /** Pieces before {@code from} are skipped (already drawn from the live cache). */
    private void drawStrokeSegmentsPass(Canvas canvas, Stroke s, Paint ink, Path scratch,
                                        int color, int pass, int from) {
        ink.setColor(color);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        List<Sample> pts = s.samples;
        int n = pts.size();
        if (n == 0) return;
        if (n == 1) {
            Sample a = pts.get(0);
            ink.setStrokeWidth(wide(a.width, pass));
            canvas.drawPoint(a.x, a.y, ink);
            return;
        }
        if (n == 2) {
            Sample a = pts.get(0);
            Sample b = pts.get(1);
            ink.setStrokeWidth(wide((a.width + b.width) * 0.5f, pass));
            canvas.drawLine(a.x, a.y, b.x, b.y, ink);
            return;
        }

        // Midpoint quadratic segments — sharp polyline corners become smooth curves
        // while still allowing gentle per-segment width from pressure.
        if (from <= 0) {
            Sample p0 = pts.get(0);
            Sample p1 = pts.get(1);
            float midX = (p0.x + p1.x) * 0.5f;
            float midY = (p0.y + p1.y) * 0.5f;
            ink.setStrokeWidth(wide((p0.width + p1.width) * 0.5f, pass));
            canvas.drawLine(p0.x, p0.y, midX, midY, ink);
        }

        for (int i = Math.max(1, from); i < n - 1; i++) {
            Sample a = pts.get(i);
            Sample b = pts.get(i + 1);
            Sample prev = pts.get(i - 1);
            float x0 = (prev.x + a.x) * 0.5f;
            float y0 = (prev.y + a.y) * 0.5f;
            float x1 = (a.x + b.x) * 0.5f;
            float y1 = (a.y + b.y) * 0.5f;
            ink.setStrokeWidth(wide(a.width, pass));
            // Control point that would make the curve pass through the sample at t=0.5:
            // B(0.5) = (P0 + 2*P1 + P2)/4, so P1 = 2a - (P0 + P2)/2.
            float follow = strokeFollow;
            float ctrlX = a.x + ((2f * a.x - (x0 + x1) * 0.5f) - a.x) * follow;
            float ctrlY = a.y + ((2f * a.y - (y0 + y1) * 0.5f) - a.y) * follow;
            scratch.reset();
            scratch.moveTo(x0, y0);
            scratch.quadTo(ctrlX, ctrlY, x1, y1);
            canvas.drawPath(scratch, ink);
        }

        Sample last = pts.get(n - 1);
        Sample prev = pts.get(n - 2);
        float endX = (prev.x + last.x) * 0.5f;
        float endY = (prev.y + last.y) * 0.5f;
        ink.setStrokeWidth(wide((prev.width + last.width) * 0.5f, pass));
        canvas.drawLine(endX, endY, last.x, last.y, ink);
    }

    /**
     * The lasso being drawn, on a canvas in view coordinates. Built in screen pixels,
     * so its dashes and width are the same at every zoom (they used to be scaled
     * from a dash pattern that was only refreshed on some frames). The area it will
     * close around is tinted, and a chord runs from the pen back to the start.
     */
    private void drawLassoPreview(Canvas canvas) {
        if (!drawingLasso) return;
        int stored = lassoPoints.size();
        if (stored == 0) return;
        // The live pen position goes on the end, so the line and the chord follow the
        // pen every frame instead of jumping from stored point to stored point.
        boolean tip = !Float.isNaN(lassoTipX);
        int n = stored + (tip ? 1 : 0);
        if (n < 2) return;
        if (lassoScreenPts.length < n * 2) lassoScreenPts = new float[n * 4];
        float[] pts = lassoScreenPts;
        for (int i = 0; i < stored; i++) {
            float[] p = lassoPoints.get(i);
            pts[i * 2] = p[0];
            pts[i * 2 + 1] = p[1];
        }
        if (tip) {
            pts[stored * 2] = lassoTipX;
            pts[stored * 2 + 1] = lassoTipY;
        }
        viewMatrix.mapPoints(pts, 0, pts, 0, n);
        lassoPath.reset();
        lassoPath.moveTo(pts[0], pts[1]);
        for (int i = 1; i < n; i++) lassoPath.lineTo(pts[i * 2], pts[i * 2 + 1]);
        float sx = pts[0], sy = pts[1];
        float ex = pts[n * 2 - 2], ey = pts[n * 2 - 1];
        // Filling closes the path along the chord — exactly what the selection takes.
        canvas.drawPath(lassoPath, lassoFillPaint);
        canvas.drawLine(ex, ey, sx, sy, lassoClosePaint);
        canvas.drawPath(lassoPath, lassoHaloPaint);
        canvas.drawPath(lassoPath, lassoPaint);
        // The start, so it is clear where the loop wants to end.
        float dp = getResources().getDisplayMetrics().density;
        lassoDotPaint.setColor(lassoHaloPaint.getColor() | 0xFF000000);
        canvas.drawCircle(sx, sy, 4.5f * dp, lassoDotPaint);
        lassoDotPaint.setColor(lassoPaint.getColor());
        canvas.drawCircle(sx, sy, 3f * dp, lassoDotPaint);
    }

    private void updateDashEffects(float scale) {
        if (Math.abs(scale - cachedDashScale) < 0.05f && selectionDash != null) return;
        cachedDashScale = scale;
        selectionDash = new DashPathEffect(new float[]{12f / scale, 8f / scale}, 0f);
    }

    private void computeVisibleWorld(float scale) {
        ensureInverse();
        worldTmp[0] = 0;
        worldTmp[1] = 0;
        inverse.mapPoints(worldTmp);
        float left = worldTmp[0];
        float top = worldTmp[1];
        worldTmp[0] = getWidth();
        worldTmp[1] = getHeight();
        inverse.mapPoints(worldTmp);
        float right = worldTmp[0];
        float bottom = worldTmp[1];
        visibleWorld.set(
                Math.min(left, right), Math.min(top, bottom),
                Math.max(left, right), Math.max(top, bottom));
        float pad = 128f / scale;
        visibleWorld.inset(-pad, -pad);
    }

    private int emptyButtonFill = 0xFF3F51B5;
    private int emptyButtonIcon = 0xFFE8EAF6;
    private final RectF emptyButtonRect = new RectF();

    /** With no document open: one round plus button and a short label, centred. */
    private void drawEmptyState(Canvas canvas, int w, int h) {
        float den = getResources().getDisplayMetrics().density;
        float r = 36f * den;
        float cx = w * 0.5f, cy = h * 0.45f;
        emptyButtonRect.set(cx - r - 12f * den, cy - r - 12f * den, cx + r + 12f * den, cy + r + 52f * den);
        Paint p = emptyHintPaint;
        int keep = p.getColor();
        p.setStyle(Paint.Style.FILL);
        p.setColor(emptyButtonFill);
        if (SketchStyle.on) {
            int fillColor = p.getColor();
            p.setColor(SketchStyle.ink);
            canvas.drawCircle(cx + 3f * den, cy + 3f * den, r, p);
            p.setColor(fillColor);
            canvas.drawCircle(cx, cy, r, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2f * den);
            p.setColor(SketchStyle.ink);
            canvas.drawCircle(cx, cy, r - den, p);
            p.setStyle(Paint.Style.FILL);
        } else {
            p.setShadowLayer(10f * den, 0, 3f * den, 0x33000000);
            canvas.drawCircle(cx, cy, r, p);
            p.clearShadowLayer();
        }
        p.setColor(emptyButtonIcon);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(3.5f * den);
        float arm = 15f * den;
        canvas.drawLine(cx - arm, cy, cx + arm, cy, p);
        canvas.drawLine(cx, cy - arm, cx, cy + arm, p);
        p.setStyle(Paint.Style.FILL);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setColor(keep);
        p.setTextSize(15f * getResources().getDisplayMetrics().scaledDensity);
        canvas.drawText("New document", cx, cy + r + 30f * den, p);
    }

    private boolean emptyButtonHit(float x, float y) {
        return emptyButtonRect.contains(x, y);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        updateOverscanMetrics(w, h);

        if (!document.isOpen()) {
            canvas.drawColor(sceneBgColor);
            drawEmptyState(canvas, w, h);
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }

        syncPageRenderScale();

        boolean drawingInk = activeStroke != null
                && !navigating
                && !navSnapshotActive
                && !panFlinging
                && !pinchScaling
                && selGesture == SelGesture.NONE
                && !drawingLasso
                && Float.isNaN(eraseX);

        // Ink keeps the fast path even when PDF tiles have marked the backdrop dirty —
        // otherwise every tile landing forced a full-scene rebuild under the pen.
        if (drawingInk && sceneBackdropReady && backdropMatches(w, h)) {
            drawBackdropForCamera(canvas);
            canvas.save();
            canvas.concat(viewMatrix);
            drawActiveStroke(canvas);
            canvas.restore();
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }

        // Pan/fling/pinch/snap: blit the frozen overscan bitmap (cheap) instead of
        // re-stroking every ink path each frame.
        if (navSnapshotActive && sceneBackdrop != null && !sceneBackdrop.isRecycled()) {
            canvas.drawColor(sceneBgColor);
            updateNavSnapshotTransform();
            canvas.drawBitmap(displayBackdrop(), navSnapshotMatrix, navSnapshotPaint);
            drawDeselectedPending(canvas);
            if (prepareBands()) drawBandsAndGaps(canvas, navSnapshotMatrix);
            else drawUncoveredLive(canvas, navSnapshotMatrix);
            if (selDragBitmapReady || hasSelection() || hasLassoRegion()) {
                canvas.save();
                canvas.concat(viewMatrix);
                float scale = viewScale();
                updateDashEffects(scale);
                if (hasSelection() && !selDragBitmapReady) {
                    drawSelectedContent(canvas, scale);
                }
                drawSelectionOverlay(canvas, scale);
                canvas.restore();
                if (selDragBitmapReady) drawSelDragOverlay(canvas);
            }
            drawOverscrollCharge(canvas, w, h);
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }

        // Fallback if a gesture started before a freeze was available.
        if (document.isOpen() && (navigating || panFlinging || pinchScaling || overscrollSnapping)) {
            canvas.drawColor(sceneBgColor);
            drawSceneWorld(canvas, /*includeOverlays*/ true, /*skipSelected*/ false);
            drawLassoPreview(canvas);
            drawOverscrollCharge(canvas, w, h);
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }

        ensureSceneBackdrop(w, h);
        boolean selectionDragging = hasSelection() && selGesture != SelGesture.NONE;
        if (selectionDragging && sceneBackdropReady && !sceneBackdropOmitsSelection) {
            rebuildSceneBackdropNow(true);
        }
        if (selectionDragging) {
            // Blit backdrop (already without selection) + live selection — no punch/rebuild.
            if (sceneBackdrop != null && !sceneBackdrop.isRecycled() && backdropMatches(w, h)) {
                drawBackdropForCamera(canvas);
            } else {
                canvas.drawColor(sceneBgColor);
            }
            canvas.save();
            canvas.concat(viewMatrix);
            float scale = viewScale();
            updateDashEffects(scale);
            drawSelectedContent(canvas, scale);
            drawSelectionOverlay(canvas, scale);
            canvas.restore();
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }

        // Only block the UI thread for a rebuild when we have nothing to show, or
        // the selection omit mode changed. A merely-dirty backdrop (new PDF tiles)
        // keeps blitting the previous frame and rebuilds via warmBackdropRunnable.
        boolean sizeOrReady = !sceneBackdropReady || !backdropMatches(w, h);
        boolean selectionOmitChanged = sceneBackdropReady && backdropMatches(w, h)
                && (hasSelection() != sceneBackdropOmitsSelection);
        // A plain deselect is covered by drawing the deselected items live meanwhile.
        boolean coveredByPending = selectionOmitChanged && !hasSelection()
                && sceneBackdropOmitsSelection && hasDeselectedPending();
        // Just selected: the backdrop still shows the items where they are, and the
        // selection is drawn over them, so the redraw that leaves them out can wait for
        // the background. Doing it here held the pen-up of every lasso for a full redraw.
        boolean coveredInPlace = selectionOmitChanged && hasSelection()
                && !sceneBackdropOmitsSelection;
        if (coveredInPlace) {
            coveredByPending = true;
            sceneBackdropDirty = true;
        }
        if (sizeOrReady || (selectionOmitChanged && !coveredByPending)) {
            rebuildSceneBackdropNow(backdropSkipSelected());
        } else if (sceneBackdropDirty || coveredByPending) {
            removeCallbacks(warmBackdropRunnable);
            post(warmBackdropRunnable);
        }

        if (sceneBackdrop == null || sceneBackdrop.isRecycled()) {
            canvas.drawColor(sceneBgColor);
            drawPageBadge(canvas);
            drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
            return;
        }
        drawBackdropForCamera(canvas);
        canvas.save();
        canvas.concat(viewMatrix);
        float scale = viewScale();
        updateDashEffects(scale);
        drawSearchHits(canvas, scale);
        if (activeStroke != null) drawActiveStroke(canvas);
        if (drawingTextRect) {
            selectionPaint.setStyle(Paint.Style.STROKE);
            selectionPaint.setStrokeWidth(2f / scale);
            selectionPaint.setColor(chromeAccent);
            selectionPaint.setPathEffect(selectionDash);
            canvas.drawRect(
                    Math.min(textRectStartX, textRectEndX),
                    Math.min(textRectStartY, textRectEndY),
                    Math.max(textRectStartX, textRectEndX),
                    Math.max(textRectStartY, textRectEndY),
                    selectionPaint);
            selectionPaint.setPathEffect(null);
        }
        if (hasSelection()) drawSelectedContent(canvas, scale);
        drawSelectionOverlay(canvas, scale);
        if (!Float.isNaN(eraseX)) {
            float r = eraseRadiusPx / scale;
            eraseHaloPaint.setStrokeWidth(4.5f / scale);
            canvas.drawCircle(eraseX, eraseY, r, eraseHaloPaint);
            erasePreviewPaint.setStrokeWidth(2f / scale);
            canvas.drawCircle(eraseX, eraseY, r, erasePreviewPaint);
        }
        canvas.restore();
        drawLassoPreview(canvas);
        drawOverscrollCharge(canvas, w, h);
        drawPageBadge(canvas);
        drawSyncConflictOverlay(canvas);
            drawFavoritesRadialOverlay(canvas);
    }

    private void drawFavoritesRadialOverlay(Canvas canvas) {
        drawLiveLayer(canvas);
        drawMagicFx(canvas);
        if (favoritesRadial.isOpen()) favoritesRadial.draw(canvas);
    }

    // ---- Magic: sparkles around the ink being worked out, and the shake that asks for it ----

    private MagicSparkle magicFx;
    private final RectF magicFxWorld = new RectF();
    private final RectF magicFxScreen = new RectF();

    /** Sparkles around {@code world} until {@link #endMagicFx}. */
    public void startMagicFx(RectF world) {
        if (magicFx == null) magicFx = new MagicSparkle(getResources().getDisplayMetrics().density);
        magicFxWorld.set(world);
        magicFx.start(android.os.SystemClock.uptimeMillis());
        invalidate();
    }

    /** {@code found}: there is an answer, and the sparkles leave with a flourish. */
    public void endMagicFx(boolean found) {
        if (magicFx == null || !magicFx.isOn()) return;
        magicFx.finish(found, android.os.SystemClock.uptimeMillis());
        invalidate();
    }

    private void drawMagicFx(Canvas canvas) {
        if (magicFx == null || !magicFx.isOn()) return;
        mapWorldRectToScreen(magicFxWorld, magicFxScreen);
        if (magicFx.draw(canvas, magicFxScreen, android.os.SystemClock.uptimeMillis())) {
            postInvalidateOnAnimation();
        }
    }

    private ShakeDetector shake;
    /** This drag was a shake: the selection is back in place and stays there until the lift. */
    private boolean selShaken;
    /** The shake set the magic off: the selection is dropped when the finger or pen lifts. */
    private boolean selDropAfterShake;

    /** Margin for one axis: the requested fraction, clipped by {@link #MAX_BACKDROP_DIM}. */
    private static int overscanMargin(int size, float frac) {
        int margin = Math.round(size * frac);
        int room = (MAX_BACKDROP_DIM - size) / 2;
        return Math.max(0, Math.min(margin, room));
    }

    private int overscanWidth(int w) {
        return w + 2 * overscanMargin(w, OVERSCAN_FRAC);
    }

    private int overscanHeight(int h) {
        return h + 2 * overscanMargin(h, OVERSCAN_FRAC_Y);
    }

    /** Keeps the margin offsets in step with the viewport, including across a resize. */
    private void updateOverscanMetrics(int w, int h) {
        overscanX = overscanMargin(w, OVERSCAN_FRAC);
        overscanY = overscanMargin(h, OVERSCAN_FRAC_Y);
    }

    /**
     * The camera the backdrop pixels were drawn at.
     *
     * <p>Not always the current one: a rebuild can still be pending when the next
     * gesture starts. Freezing then has to blit through the matrix these pixels
     * actually came from, or the stale image is shown unscaled — which is a frame or
     * two of everything at the previous zoom before the rebuild lands.
     */
    private final Matrix backdropMatrix = new Matrix();

    private final Matrix backdropInverse = new Matrix();
    private final Matrix backdropBlitMatrix = new Matrix();

    /**
     * Blit the backdrop where its pixels actually belong.
     *
     * <p>Drawing it at the plain overscan offset assumes it was rasterised for the
     * camera on screen right now. Straight after a scroll it was not: the freeze
     * ends, the rebuild is still to come, and the raw blit put the page a couple of
     * hundred pixels out for as long as that took — the small jump at the end of
     * every scroll. Going through {@link #backdropMatrix} costs one concat and is
     * exactly what the pan freeze already does.
     */
    private void drawBackdropForCamera(Canvas canvas) {
        if (sceneBackdrop == null || sceneBackdrop.isRecycled()) return;
        if (backdropMatrix.equals(viewMatrix) || !backdropMatrix.invert(backdropInverse)) {
            canvas.drawBitmap(displayBackdrop(), -overscanX, -overscanY, backdropPaint);
            drawDeselectedPending(canvas);
            return;
        }
        backdropBlitMatrix.setConcat(viewMatrix, backdropInverse);
        backdropBlitMatrix.preTranslate(-overscanX, -overscanY);
        canvas.drawColor(sceneBgColor);
        canvas.drawBitmap(displayBackdrop(), backdropBlitMatrix, navSnapshotPaint);
        drawDeselectedPending(canvas);
        if (prepareBands()) drawBandsAndGaps(canvas, backdropBlitMatrix);
        else drawUncoveredLive(canvas, backdropBlitMatrix);
    }


    // ---- Scroll bands ---------------------------------------------------------------
    //
    // While scrolling at a fixed zoom the scene is shown as horizontal bands: slices
    // BAND_H pixels tall, anchored to the document at the current scale, each drawn
    // once off-thread and blitted from its own small GPU copy. A scroll only ever
    // draws the bands it newly needs. The single overscan freeze this replaces had to
    // be copied (~15ms) and re-uploaded (~22ms, 47MB) whole on every step, however
    // thin the new strip — the leftover judder once ink drawing itself was fast.
    // Bands are display-only: they are never drawn while the backdrop sits exactly at
    // the camera, and any content change drops them.

    private static final int BAND_H = 512;
    /** Horizontal slack either side of the view before bands must be redrawn. */
    private static final int BAND_X_MARGIN = 256;
    private static final int BAND_AHEAD = 5;
    private static final int BAND_BEHIND = 2;
    /** Bands kept beyond the visible ones before the farthest are dropped. */
    private static final int BAND_KEEP = 5;
    private static final int BAND_MAX_PENDING = 6;

    private static final class Band {
        final Bitmap bmp;

        Band(Bitmap bmp) {
            this.bmp = bmp;
        }
    }

    /** UI thread only. */
    private final java.util.HashMap<Integer, Band> bands = new java.util.HashMap<>();
    private final Set<Integer> bandPending = new HashSet<>();
    /** Bands to redraw although present (their pages' pixels changed); old one shows meanwhile. */
    private final Set<Integer> bandStale = new HashSet<>();
    private int bandGen;
    private float bandScale = -1f;
    private float bandTx;
    private int bandW;
    private int bandBg;
    private boolean bandOmitsSelection;
    private String bandDocPath = "";
    /** Page updates the overscan freeze has not folded in yet (bands take theirs directly). */
    private final List<RectF> freezeLandedPending = new ArrayList<>();
    private final java.util.concurrent.ExecutorService bandPool =
            Pools.create("cc-scroll-band", 3, Thread.NORM_PRIORITY - 1);
    private final ThreadLocal<SceneKit> bandKitTl = ThreadLocal.withInitial(SceneKit::new);
    private final ThreadLocal<Canvas> bandCanvasTl = ThreadLocal.withInitial(Canvas::new);
    /** Software scratch bitmaps for band rendering, reused across bands. */
    private final ArrayDeque<Bitmap> bandScratch = new ArrayDeque<>();
    private final float[] bandVals = new float[9];

    // ---- Page images for zoomed-out views ------------------------------------------------
    //
    // Zoomed far out every page is on screen, and redrawing the view meant stroking all of
    // the document's ink: 1.2-1.6 s for lang.pdf (26k strokes) on the marble, so panning
    // ran far ahead of the picture. Instead each page is drawn once, in the background, into
    // a small image of itself at one of LOD_LEVELS (long edge in px), and a redraw blits
    // those. A page's image is used while it matches the page's fingerprint (its PDF look,
    // ink, text and images: pageFingerprints plus the theme); any edit there makes the page
    // fall back to plain drawing until its new image lands. Items reaching outside a page
    // are always drawn normally.

    private static final int[] LOD_LEVELS = {256, 512, 1024};
    /** Images of more pages than this are dropped, farthest from the view first. */
    private static final long LOD_BUDGET_BYTES = 48L * 1024 * 1024;

    private static final class LodPage {
        final Bitmap bmp;
        final long fp;
        final int level;

        LodPage(Bitmap bmp, long fp, int level) {
            this.bmp = bmp;
            this.fp = fp;
            this.level = level;
        }
    }

    private final Object lodLock = new Object();
    /** Key: page * LOD_LEVELS.length + level index. Guarded by lodLock. */
    private final java.util.HashMap<Long, LodPage> lodCache = new java.util.HashMap<>();
    private long lodCacheBytes;
    /** Bumped by every content change; the fingerprints are recomputed when it moved. */
    private int lodContentGen;
    private int lodFpGen = -1;
    private volatile long[] lodFp;
    private long lodFpDoc;
    /** Bumped when the cache is dropped (other document), so builds in flight are discarded. */
    private volatile int lodEpoch;
    private final Set<Long> lodWanted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean lodPumpPosted =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile int lodViewPage;
    private final Paint lodPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final java.util.concurrent.ExecutorService lodExec =
            Pools.create("cc-page-lod", 2, Thread.NORM_PRIORITY - 2);
    /** The whole-document pass of {@link #prebuildLodPages}: its own thread, so it never delays the view's. */
    private final java.util.concurrent.ExecutorService lodPrebuildExec =
            Pools.create("cc-page-lod-pre", 1, Thread.MIN_PRIORITY);
    private final Runnable lodPump = this::pumpLod;

    /** Page fingerprints plus the theme, for the current content (UI thread). */
    private long[] currentLodFp() {
        if (!document.isOpen()) return null;
        if (lodFp != null && lodFpGen == lodContentGen && lodFpDoc == document.contentKey
                && lodFp.length == document.pageCount) {
            return lodFp;
        }
        long perf = Perf.begin("canvas.lodFp");
        long[] fp = pageFingerprints();
        long look = sceneBgColor;
        look = look * 31 + strokeGeomVersion;
        look = look * 31 + System.identityHashCode(strokePaint.getColorFilter());
        look = look * 31 + (chromeLight ? 1 : 0);
        look *= 0x9E3779B97F4A7C15L;
        for (int i = 0; i < fp.length; i++) fp[i] ^= look;
        Perf.end("canvas.lodFp", perf, fp.length + " pages");
        lodFp = fp;
        lodFpGen = lodContentGen;
        lodFpDoc = document.contentKey;
        return fp;
    }

    private static int lodLevelFor(float onScreenPx) {
        for (int i = 0; i < LOD_LEVELS.length; i++) if (onScreenPx <= LOD_LEVELS[i]) return i;
        return -1;
    }

    /** True when {@code b} lies inside one page that is drawn from its image. */
    private boolean lodCovers(LodPage[] covered, RectF b) {
        if (b == null || b.isEmpty()) return false;
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        int first = (int) Math.floor(b.top / stride);
        if (first < 0 || first >= covered.length || covered[first] == null) return false;
        float top = first * stride;
        return b.top >= top && b.bottom <= top + document.pageHeight
                && b.left >= 0f && b.right <= document.pageWidth;
    }

    /** Draws the images {@link #lodPagesFor} picked, in place of their pages. */
    private void drawLodImages(Canvas canvas, RectF cull, LodPage[] use) {
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        RectF page = new RectF();
        for (int i = 0; i < use.length; i++) {
            LodPage e = use[i];
            if (e == null) continue;
            float top = i * stride;
            page.set(0, top, document.pageWidth, top + document.pageHeight);
            canvas.drawBitmap(e.bmp, null, page, lodPaint);
        }
    }

    /**
     * Which pages in {@code cull} have an image matching their fingerprint (indexed by
     * page; null entries are drawn normally), or null when the zoom is too close for
     * images. Asks for the images that are missing. Any thread: the rebuild and band
     * threads draw the scene too.
     */
    private LodPage[] lodPagesFor(RectF cull, float scale, long[] fp) {
        float onScreen = Math.max(document.pageWidth, document.pageHeight) * scale;
        int want = lodLevelFor(onScreen);
        if (want < 0 || fp.length != document.pageCount) return null;
        float stride = document.pageHeight + DocumentPages.PAGE_GAP;
        int first = Math.max(0, (int) Math.floor(cull.top / stride));
        int last = Math.min(fp.length - 1, (int) Math.floor(cull.bottom / stride));
        if (last < first) return null;
        LodPage[] covered = null;
        lodViewPage = (first + last) / 2;
        RectF page = new RectF();
        int nLevels = LOD_LEVELS.length;
        for (int i = first; i <= last; i++) {
            float top = i * stride;
            page.set(0, top, document.pageWidth, top + document.pageHeight);
            if (!RectF.intersects(cull, page)) continue;
            LodPage use = null;
            synchronized (lodLock) {
                LodPage exact = lodCache.get((long) i * nLevels + want);
                if (exact != null && exact.fp == fp[i]) {
                    use = exact;
                } else {
                    // Another size of the same content stands in until this one lands:
                    // larger first (sharper), then smaller (soft, but never wrong).
                    for (int d = 1; d < nLevels && use == null; d++) {
                        for (int l : new int[]{want + d, want - d}) {
                            if (l < 0 || l >= nLevels) continue;
                            LodPage e = lodCache.get((long) i * nLevels + l);
                            if (e != null && e.fp == fp[i]) {
                                use = e;
                                break;
                            }
                        }
                    }
                }
            }
            if (use == null || use.level != want) lodWanted.add((long) i * nLevels + want);
            if (use == null || use.bmp.isRecycled()) continue;
            if (covered == null) covered = new LodPage[fp.length];
            covered[i] = use;
        }
        if (!lodWanted.isEmpty() && lodPumpPosted.compareAndSet(false, true)) post(lodPump);
        return covered;
    }

    /** UI thread: hands the wanted page images to the builder with a snapshot of the scene. */
    private void pumpLod() {
        lodPumpPosted.set(false);
        if (lodWanted.isEmpty()) return;
        if (!document.isOpen()) {
            lodWanted.clear();
            return;
        }
        List<Long> keys = new ArrayList<>(lodWanted);
        lodWanted.clear();
        submitLod(keys, false);
    }

    /** The fingerprints the smallest images of every page were last asked for under. */
    private long[] lodPrebuiltFor;

    /**
     * The view is at rest: make the smallest image of every page that lacks a current one,
     * in the background, so zooming out never has to draw a whole document's ink first —
     * the first pan after zooming out used to stall on exactly that. ~0.2 MB a page.
     */
    private void prebuildLodPages() {
        if (!document.isOpen()) return;
        long[] fp = currentLodFp();
        if (fp == null || fp == lodPrebuiltFor) return;
        lodPrebuiltFor = fp;
        int nLevels = LOD_LEVELS.length;
        List<Long> keys = new ArrayList<>();
        synchronized (lodLock) {
            for (int i = 0; i < fp.length; i++) {
                LodPage e = lodCache.get((long) i * nLevels);
                if (e == null || e.fp != fp[i]) keys.add((long) i * nLevels);
            }
        }
        if (!keys.isEmpty()) submitLod(keys, true);
    }

    /** @param allPages build every page asked for, not only those near the view. */
    private void submitLod(List<Long> keys, final boolean allPages) {
        final int nLevels = LOD_LEVELS.length;
        final int center = lodViewPage;
        keys.sort((a, b) -> Integer.compare(Math.abs((int) (a / nLevels) - center),
                Math.abs((int) (b / nLevels) - center)));
        final SceneKit snap = new SceneKit();
        snapshotSceneInto(snap, false);
        final long[] fp = snap.lodFp;
        if (fp == null) return;
        final int epoch = lodEpoch;
        final int bg = sceneBgColor;
        final float pw = document.pageWidth, ph = document.pageHeight;
        final float stride = ph + DocumentPages.PAGE_GAP;
        try {
            (allPages ? lodPrebuildExec : lodExec).execute(() -> {
                SceneKit kit = new SceneKit();
                for (long key : keys) {
                    if (epoch != lodEpoch || fp != lodFp) return;  // content moved on: re-asked on draw
                    int page = (int) (key / nLevels);
                    int level = (int) (key % nLevels);
                    if (page < 0 || page >= fp.length) continue;
                    if (!allPages && Math.abs(page - lodViewPage) > 24) continue;  // scrolled away meanwhile
                    synchronized (lodLock) {
                        LodPage have = lodCache.get(key);
                        if (have != null && have.fp == fp[page]) continue;
                    }
                    long perf = Perf.begin("canvas.lodPage");
                    float sc = LOD_LEVELS[level] / Math.max(pw, ph);
                    int bw = Math.max(1, Math.round(pw * sc));
                    int bh = Math.max(1, Math.round(ph * sc));
                    Bitmap out;
                    try {
                        out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                        Canvas c = new Canvas(out);
                        c.drawColor(bg);
                        RectF pageRect = new RectF(0, page * stride, pw, page * stride + ph);
                        Matrix m = new Matrix();
                        m.setScale(sc, sc);
                        m.postTranslate(-pageRect.left * sc, -pageRect.top * sc);
                        shareSceneKit(kit, snap);
                        kit.offscreenPx = sc;
                        c.clipRect(0, 0, bw, bh);
                        drawSceneWorld(c, false, false, m, sc, pageRect, kit);
                        out.setHasAlpha(false);
                    } catch (Throwable t) {
                        continue;
                    }
                    Perf.end("canvas.lodPage", perf, "p" + page + " " + LOD_LEVELS[level]);
                    synchronized (lodLock) {
                        if (epoch != lodEpoch) return;
                        LodPage old = lodCache.put(key, new LodPage(out, fp[page], level));
                        if (old != null) lodCacheBytes -= old.bmp.getAllocationByteCount();
                        lodCacheBytes += out.getAllocationByteCount();
                        trimLodCacheLocked();
                    }
                    final int landed = page;
                    post(() -> {
                        if (epoch != lodEpoch || !document.isOpen()) return;
                        document.addLandedPage(landed);
                        onDocumentPageReady();
                    });
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    /** Over budget: drop images farthest from the view (never recycled: a draw may hold one). */
    private void trimLodCacheLocked() {
        int nLevels = LOD_LEVELS.length;
        while (lodCacheBytes > LOD_BUDGET_BYTES && lodCache.size() > 1) {
            // Far and big goes first: the small images of the whole document stay longest.
            long far = -1;
            long farD = -1;
            for (java.util.Map.Entry<Long, LodPage> e : lodCache.entrySet()) {
                long d = (Math.abs((int) (e.getKey() / nLevels) - lodViewPage) + 1L)
                        * e.getValue().bmp.getAllocationByteCount();
                if (d > farD) {
                    farD = d;
                    far = e.getKey();
                }
            }
            LodPage gone = lodCache.remove(far);
            if (gone != null) lodCacheBytes -= gone.bmp.getAllocationByteCount();
        }
    }

    /** Another document, or memory is short: forget every page image. */
    private void clearLodCache() {
        synchronized (lodLock) {
            lodEpoch++;
            lodCache.clear();
            lodCacheBytes = 0;
        }
        lodWanted.clear();
        lodFp = null;
    }

    private static long bmpBytes(Bitmap b) {
        if (b == null || b.isRecycled()) return 0;
        try {
            return b.getAllocationByteCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** What the canvas holds in bitmaps, in MB per kind, for the InksidePerf log (UI thread). */
    String memReport() {
        java.util.IdentityHashMap<Bitmap, Boolean> seen = new java.util.IdentityHashMap<>();
        StringBuilder sb = new StringBuilder();
        java.util.function.BiConsumer<String, Bitmap> one = (name, b) -> {
            if (b == null || b.isRecycled() || seen.put(b, Boolean.TRUE) != null) return;
            sb.append(name).append('=').append(b.getWidth()).append('x').append(b.getHeight())
                    .append(b.getConfig() == Bitmap.Config.HARDWARE ? "hw" : "")
                    .append(' ').append(bmpBytes(b) >> 20).append("MB ");
        };
        one.accept("backdrop", sceneBackdrop);
        one.accept("back", sceneBackdropBack);
        one.accept("backdropHw", sceneBackdropHw);
        one.accept("navSource", navRebuildSource);
        one.accept("navBuild", navBuildBitmap);
        one.accept("selDrag", selDragBitmap);
        long bandB = 0;
        int bandN = 0;
        for (Band b : bands.values()) {
            if (b.bmp != null && seen.put(b.bmp, Boolean.TRUE) == null) {
                bandB += bmpBytes(b.bmp);
                bandN++;
            }
        }
        synchronized (bandScratch) {
            for (Bitmap b : bandScratch) {
                if (seen.put(b, Boolean.TRUE) == null) bandB += bmpBytes(b);
            }
        }
        sb.append("bands=").append(bandN).append(' ').append(bandB >> 20).append("MB ");
        long imgB = 0;
        for (CanvasImage im : images) {
            if (im.bitmap != null && seen.put(im.bitmap, Boolean.TRUE) == null) imgB += bmpBytes(im.bitmap);
        }
        sb.append("images=").append(images.size()).append(' ').append(imgB >> 20).append("MB ");
        synchronized (lodLock) {
            sb.append("lod=").append(lodCache.size()).append(' ').append(lodCacheBytes >> 20).append("MB ");
        }
        sb.append(document.memReport());
        return sb.toString();
    }

    private void resetBands() {
        bandGen++;
        for (Band b : bands.values()) {
            if (b.bmp != null && !b.bmp.isRecycled()) b.bmp.recycle();
        }
        bands.clear();
        bandPending.clear();
        bandStale.clear();
        bandScale = -1f;
    }

    /**
     * True when bands can stand in for the scene at the current camera, resetting them
     * first if what they were drawn for (zoom, horizontal position, theme, selection,
     * document, width) no longer holds.
     */
    private boolean prepareBands() {
        // Bands are GPU-only copies; a software draw takes the live path instead.
        if (!document.isOpen() || pinchScaling || softwareDraw) return false;
        int w = getWidth();
        if (w <= 0) return false;
        viewMatrix.getValues(bandVals);
        if (bandVals[Matrix.MSKEW_X] != 0f || bandVals[Matrix.MSKEW_Y] != 0f) return false;
        float s = bandVals[Matrix.MSCALE_X];
        float tx = bandVals[Matrix.MTRANS_X];
        boolean skip = backdropSkipSelected();
        String doc = document.path == null ? "" : document.path;
        if (s != bandScale || Math.abs(tx - bandTx) > BAND_X_MARGIN
                || bandW != w + 2 * BAND_X_MARGIN || bandBg != sceneBgColor
                || bandOmitsSelection != skip || !bandDocPath.equals(doc)) {
            resetBands();
            bandScale = s;
            bandTx = tx;
            bandW = w + 2 * BAND_X_MARGIN;
            bandBg = sceneBgColor;
            bandOmitsSelection = skip;
            bandDocPath = doc;
            synchronized (bandScratch) {
                for (Bitmap b : bandScratch) b.recycle();
                bandScratch.clear();
            }
        }
        return true;
    }

    /** Band index containing screen row {@code y} at the current camera. */
    private int bandAt(float y, float ty) {
        return (int) Math.floor((y - ty) / BAND_H);
    }

    /** Asks for missing (and stale) bands around the view, nearest in scroll direction first. */
    private void requestBands() {
        // Pages that finished rendering while nothing was scrolling: their bands (and
        // the freeze) still show the older pixels.
        if (document.hasLandedPages()) {
            List<RectF> pages = document.drainLandedPages();
            freezeLandedPending.addAll(pages);
            refreshBandsForPages(pages);
        }
        int h = getHeight();
        float ty = bandVals[Matrix.MTRANS_Y];
        int first = bandAt(0, ty);
        int last = bandAt(h - 1, ty);
        boolean moving = android.os.SystemClock.uptimeMillis() - navLastMoveMs < 80L;
        int ahead = moving ? BAND_AHEAD : 2;
        int behind = moving ? BAND_BEHIND : 2;
        int lo, hi;
        if (moving && navVelY > 0f) {  // content moving down: earlier bands come in
            lo = first - ahead;
            hi = last + behind;
        } else if (moving && navVelY < 0f) {
            lo = first - behind;
            hi = last + ahead;
        } else {
            lo = first - ahead;
            hi = last + ahead;
        }
        int docLo = -1;
        int docHi = (int) Math.floor(document.documentBottom() * bandScale / BAND_H) + 1;
        lo = Math.max(lo, docLo);
        hi = Math.min(hi, docHi);

        // Order: visible first (top to bottom), then outward.
        List<Integer> order = new ArrayList<>();
        for (int k = Math.max(first, lo); k <= Math.min(last, hi); k++) order.add(k);
        for (int d = 1; d <= Math.max(ahead, behind); d++) {
            if (navVelY <= 0f) {
                if (last + d <= hi) order.add(last + d);
                if (first - d >= lo) order.add(first - d);
            } else {
                if (first - d >= lo) order.add(first - d);
                if (last + d <= hi) order.add(last + d);
            }
        }
        SceneKit snap = null;
        for (int k : order) {
            if (bandPending.size() >= BAND_MAX_PENDING) break;
            if (bandPending.contains(k)) continue;
            if (bands.containsKey(k) && !bandStale.contains(k)) continue;
            if (snap == null) {
                snap = new SceneKit();
                snapshotSceneInto(snap, bandOmitsSelection);
            }
            submitBand(k, snap);
        }

        // Drop bands far from the view.
        if (bands.size() > (last - first + 1) + 2 * BAND_KEEP) {
            java.util.Iterator<java.util.Map.Entry<Integer, Band>> it = bands.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<Integer, Band> e = it.next();
                int k = e.getKey();
                if (k < first - BAND_KEEP || k > last + BAND_KEEP) {
                    Bitmap b = e.getValue().bmp;
                    if (b != null && !b.isRecycled()) b.recycle();
                    it.remove();
                    bandStale.remove(k);
                }
            }
        }
    }

    private void submitBand(int k, SceneKit snap) {
        final int gen = bandGen;
        final float s = bandScale;
        final float tx0 = bandTx;
        final int bw = bandW;
        final int bg = bandBg;
        bandPending.add(k);
        bandStale.remove(k);
        try {
            bandPool.execute(() -> {
                Bitmap out = renderBand(k, s, tx0, bw, bg, snap);
                post(() -> onBandRendered(k, gen, out));
            });
        } catch (RuntimeException rejected) {
            bandPending.remove(k);
        }
    }

    /** Band thread: draw one band and hand back a GPU copy (software if that fails). */
    private Bitmap renderBand(int k, float s, float tx0, int bw, int bg, SceneKit snap) {
        Bitmap scratch;
        synchronized (bandScratch) {
            scratch = bandScratch.poll();
        }
        if (scratch == null || scratch.isRecycled()
                || scratch.getWidth() != bw || scratch.getHeight() != BAND_H) {
            try {
                scratch = Bitmap.createBitmap(bw, BAND_H, Bitmap.Config.ARGB_8888);
            } catch (OutOfMemoryError oom) {
                return null;
            }
        }
        SceneKit kit = bandKitTl.get();
        shareSceneKit(kit, snap);
        Canvas c = bandCanvasTl.get();
        Matrix m = new Matrix();
        m.setScale(s, s);
        m.postTranslate(tx0 + BAND_X_MARGIN, -(float) k * BAND_H);
        Matrix inv = new Matrix();
        m.invert(inv);
        RectF cull = new RectF(0, 0, bw, BAND_H);
        inv.mapRect(cull);
        float pad = 8f / Math.max(s, 0.0001f);
        cull.inset(-pad, -pad);
        Bitmap result;
        try {
            c.setBitmap(scratch);
            c.drawColor(bg);
            drawSceneWorld(c, /*includeOverlays*/ false, /*skipSelected*/ false, m, s, cull, kit);
            c.setBitmap(null);
            Bitmap hw = null;
            try {
                hw = scratch.copy(Bitmap.Config.HARDWARE, false);
            } catch (Throwable ignored) {
            }
            if (hw != null) {
                result = hw;
                synchronized (bandScratch) {
                    if (bandScratch.size() < 4) bandScratch.push(scratch);
                    else scratch.recycle();
                }
            } else {
                result = scratch;  // no GPU copy: show the software pixels
            }
        } catch (Throwable t) {
            c.setBitmap(null);
            scratch.recycle();
            return null;
        }
        return result;
    }

    private void onBandRendered(int k, int gen, Bitmap bmp) {
        if (gen != bandGen) {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            return;
        }
        bandPending.remove(k);
        if (bmp == null) return;
        Band old = bands.put(k, new Band(bmp));
        if (old != null && old.bmp != null && old.bmp != bmp && !old.bmp.isRecycled()) {
            old.bmp.recycle();
        }
        invalidate();
    }

    /** Marks bands under freshly rendered PDF pages for redraw (the old ones show meanwhile). */
    private void refreshBandsForPages(List<RectF> pages) {
        if (bandScale <= 0f) return;
        for (RectF p : pages) {
            int k0 = (int) Math.floor(p.top * bandScale / BAND_H);
            int k1 = (int) Math.floor(p.bottom * bandScale / BAND_H);
            for (int k = k0; k <= k1; k++) {
                if (bands.containsKey(k)) bandStale.add(k);
            }
        }
    }

    /**
     * Draws the bands over whatever is already on the canvas, then draws live any rows
     * that neither the bands nor {@code freezeBlit} (the overscan freeze's screen
     * mapping, or null) reach. Call after {@link #prepareBands()} returned true.
     */
    private void drawBandsAndGaps(Canvas canvas, Matrix freezeBlit) {
        int w = getWidth();
        int h = getHeight();
        requestBands();
        float tx = bandVals[Matrix.MTRANS_X];
        float ty = bandVals[Matrix.MTRANS_Y];
        int first = bandAt(0, ty);
        int last = bandAt(h - 1, ty);
        float left = -BAND_X_MARGIN + (tx - bandTx);

        // Rows covered by the freeze (only if it spans the full width).
        float fTop = 0f, fBottom = -1f;
        if (freezeBlit != null && sceneBackdrop != null) {
            liveCovered.set(0, 0, sceneBackdrop.getWidth(), sceneBackdrop.getHeight());
            freezeBlit.mapRect(liveCovered);
            if (liveCovered.left <= 0.5f && liveCovered.right >= w - 0.5f) {
                fTop = liveCovered.top;
                fBottom = liveCovered.bottom;
            }
        }

        float gapTop = -1f;
        for (int k = first; k <= last + 1; k++) {
            float top = k * (float) BAND_H + ty;
            float bottom = top + BAND_H;
            boolean inRange = k <= last;
            Band b = inRange ? bands.get(k) : null;
            if (b != null && !b.bmp.isRecycled()) {
                canvas.drawBitmap(b.bmp, left, top, navSnapshotPaint);
            }
            boolean covered = b != null || (fBottom > fTop && top >= fTop - 0.5f && bottom <= fBottom + 0.5f);
            float rowTop = Math.min(h, Math.max(0f, top));
            if (inRange && !covered) {
                if (gapTop < 0f) gapTop = rowTop;
            } else if (gapTop >= 0f) {
                drawLiveRows(canvas, gapTop, Math.max(gapTop, rowTop), fTop, fBottom, w);
                gapTop = -1f;
            }
        }
    }

    /** Live-draws rows [t, b), skipping the part the freeze does cover. */
    private void drawLiveRows(Canvas canvas, float t, float b, float fTop, float fBottom, int w) {
        if (b - t < 0.5f) return;
        liveStripLowRes = true;
        try {
            if (fBottom > fTop && fTop < b && fBottom > t) {
                if (fTop > t) drawLiveStrip(canvas, 0f, t, w, fTop);
                if (fBottom < b) drawLiveStrip(canvas, 0f, fBottom, w, b);
            } else {
                drawLiveStrip(canvas, 0f, t, w, b);
            }
        } finally {
            liveStripLowRes = false;
        }
    }

    private final RectF liveCovered = new RectF();
    /** UI thread only: the stop-gap strip is being drawn, so pages may be low res. */
    private boolean liveStripLowRes;
    /** UI thread only: the stop-gap strip draws pages without ink/notes/images. */
    private boolean liveStripPagesOnly;
    private final RectF liveStripWorld = new RectF();
    private final float[] liveStripPts = new float[4];

    /**
     * Draws live whatever part of the viewport the blitted backdrop does not reach.
     *
     * <p>A fling can outrun the background redraw of the frozen scene (a gesture's
     * first freeze has no lead yet, and a finished redraw still waits its turn on the
     * UI thread). That strip used to show bare background and then pop in — pages,
     * ink and images at once. Pages come from the cached bitmaps, so this costs one
     * strip's worth of ink for the odd frame, not a whole-scene redraw.
     */
    private void drawUncoveredLive(Canvas canvas, Matrix blit) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || sceneBackdrop == null) return;
        liveCovered.set(0, 0, sceneBackdrop.getWidth(), sceneBackdrop.getHeight());
        blit.mapRect(liveCovered);
        boolean top = liveCovered.top > 0.5f;
        boolean bottom = liveCovered.bottom < h - 0.5f;
        boolean left = liveCovered.left > 0.5f;
        boolean right = liveCovered.right < w - 0.5f;
        if (!top && !bottom && !left && !right) return;
        // One strip per uncovered side, each culled to itself. Zooming out uncovers
        // all four sides at once, and a single bounding box of them was the whole
        // screen — every visible stroke redrawn on the UI thread each frame.
        float midTop = Math.max(0f, Math.min(h, liveCovered.top));
        float midBottom = Math.max(0f, Math.min(h, liveCovered.bottom));
        // Mid-pinch the freeze is redrawn at each new zoom anyway; stroking every
        // stroke in the margins meanwhile is what made zooming out crawl.
        liveStripPagesOnly = pinchScaling;
        liveStripLowRes = true;
        try {
            if (top) drawLiveStrip(canvas, 0f, 0f, w, midTop);
            if (bottom) drawLiveStrip(canvas, 0f, midBottom, w, h);
            if (left) drawLiveStrip(canvas, 0f, midTop, Math.min(w, liveCovered.left), midBottom);
            if (right) drawLiveStrip(canvas, Math.max(0f, liveCovered.right), midTop, w, midBottom);
        } finally {
            liveStripLowRes = false;
            liveStripPagesOnly = false;
        }
    }

    private void drawLiveStrip(Canvas canvas, float l, float t, float r, float b) {
        if (r - l < 0.5f || b - t < 0.5f) return;
        ensureInverse();
        liveStripPts[0] = l;
        liveStripPts[1] = t;
        liveStripPts[2] = r;
        liveStripPts[3] = b;
        inverse.mapPoints(liveStripPts);
        liveStripWorld.set(
                Math.min(liveStripPts[0], liveStripPts[2]), Math.min(liveStripPts[1], liveStripPts[3]),
                Math.max(liveStripPts[0], liveStripPts[2]), Math.max(liveStripPts[1], liveStripPts[3]));
        float scale = viewScale();
        liveStripWorld.inset(-16f / Math.max(scale, 0.0001f), -16f / Math.max(scale, 0.0001f));
        canvas.save();
        canvas.clipRect(l, t, r, b);
        drawSceneWorld(canvas, /*includeOverlays*/ false, backdropSkipSelected(),
                viewMatrix, scale, liveStripWorld);
        canvas.restore();
    }

    /** Rebuild scene into a back buffer, then swap — never erase the live displayed bitmap. */
    private void rebuildSceneBackdropNow(boolean skipSelected) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureSceneBackdrop(w, h);
        if (sceneBackdrop == null || sceneBackdrop.isRecycled()) return;
        int bw = sceneBackdrop.getWidth();
        int bh = sceneBackdrop.getHeight();
        Bitmap.Config cfg = sceneBackdrop.getConfig() != null
                ? sceneBackdrop.getConfig()
                : Bitmap.Config.ARGB_8888;
        Bitmap back = ensureSceneBackdropBack(bw, bh, cfg);
        // The front and back buffers trade places, so a GPU copy made of this buffer
        // earlier would match it again after the swap and show its old pixels — a
        // moved selection sat at its old spot after deselecting until a scroll.
        releaseBackdropHw();
        long perf = Perf.begin("canvas.rebuildSync");
        // Spread over the band threads, as the background redraw does, when it is not using them:
        // on one core a page of handwriting took 0.6s, the freeze before a document first showed.
        boolean drawn = false;
        if (!navRebuildBusy && !navRebuildInFlight) {
            try {
                snapshotSceneInto(navKit, skipSelected);
                for (int i = 1; i < NAV_BANDS; i++) shareSceneKit(navBandKits[i], navKit);
                List<RectF> all = new ArrayList<>();
                all.add(new RectF(0, 0, bw, bh));
                drawRegionsParallel(back, all, sceneBgColor, new Matrix(viewMatrix), viewScale(),
                        overscanX, overscanY);
                drawn = true;
            } catch (Exception e) {
                android.util.Log.w("CodeCanvasView", "parallel redraw failed, drawing on this thread", e);
            }
        }
        if (!drawn) {
            back.eraseColor(sceneBgColor);
            sceneBackdropCanvas.setBitmap(back);
            drawSceneOverscan(sceneBackdropCanvas, skipSelected);
        }
        Perf.end("canvas.rebuildSync", perf, perfSceneSize() + (drawn ? " · parallel" : ""));
        Bitmap old = sceneBackdrop;
        sceneBackdrop = back;
        sceneBackdropBack = old;
        sceneBackdropCanvas.setBitmap(sceneBackdrop);
        backdropMatrix.set(viewMatrix);
        sceneBackdropDirty = false;
        sceneBackdropReady = true;
        sceneBackdropOmitsSelection = skipSelected;
        // All of it was just drawn: the next background redraw only has to add what changes from
        // here (pages landing). Left set, a document's first frame was followed by a second whole
        // redraw of the same (0.4s of ink, for nothing).
        navFreezeFullDirty = false;
        clearDeselectedPending();
    }

    private Bitmap ensureSceneBackdropBack(int bw, int bh, Bitmap.Config cfg) {
        if (sceneBackdropBack != null
                && !sceneBackdropBack.isRecycled()
                && sceneBackdropBack != navRebuildSource
                && sceneBackdropBack.getWidth() == bw
                && sceneBackdropBack.getHeight() == bh
                && sceneBackdropBack.getConfig() == cfg) {
            return sceneBackdropBack;
        }
        // Never draw into (or recycle) the buffer a scroll redraw is copying from.
        recycleBackdropBitmap(sceneBackdropBack);
        sceneBackdropBack = Bitmap.createBitmap(bw, bh, cfg);
        return sceneBackdropBack;
    }

    private void releaseSceneBackdropBack() {
        recycleBackdropBitmap(sceneBackdropBack);
        sceneBackdropBack = null;
    }

    private void releaseBackdropHw() {
        if (sceneBackdropHw != null && !sceneBackdropHw.isRecycled()) sceneBackdropHw.recycle();
        sceneBackdropHw = null;
        sceneBackdropHwFor = null;
        strokesOverHw.clear();
        hwReleaseSeq++;
    }

    /** The bitmap to blit for the current backdrop: its GPU copy when that is current. */
    private Bitmap displayBackdrop() {
        if (!softwareDraw && sceneBackdropHw != null && sceneBackdropHwFor == sceneBackdrop
                && !sceneBackdropHw.isRecycled()) {
            return sceneBackdropHw;
        }
        return sceneBackdrop;
    }

    /** Recycle unless the rebuild thread is still copying from it (GC frees it then). */
    private void recycleBackdropBitmap(Bitmap b) {
        if (b == null || b.isRecycled() || b == navRebuildSource) return;
        b.recycle();
    }

    private void ensureSceneBackdrop(int w, int h) {
        int bw = overscanWidth(w);
        int bh = overscanHeight(h);
        updateOverscanMetrics(w, h);
        Bitmap.Config wantCfg = document.isOpen()
                ? Bitmap.Config.ARGB_8888
                : Bitmap.Config.RGB_565;
        if (sceneBackdrop != null
                && sceneBackdrop.getWidth() == bw
                && sceneBackdrop.getHeight() == bh
                && !sceneBackdrop.isRecycled()
                && sceneBackdrop.getConfig() == wantCfg) {
            return;
        }
        recycleBackdropBitmap(sceneBackdrop);
        releaseSceneBackdropBack();
        // Opaque paper + PDF need full colour depth when a document is open —
        // RGB_565 softened fine text into the backdrop.
        releaseBackdropHw();
        sceneBackdrop = Bitmap.createBitmap(bw, bh, wantCfg);
        sceneBackdropDirty = true;
        sceneBackdropReady = false;
        sceneBackdropOmitsSelection = false;
    }

    /** True when the backdrop bitmap matches the current viewport's overscanned size. */
    private boolean backdropMatches(int w, int h) {
        return sceneBackdrop != null
                && !sceneBackdrop.isRecycled()
                && sceneBackdrop.getWidth() == overscanWidth(w)
                && sceneBackdrop.getHeight() == overscanHeight(h);
    }

    /**
     * Draws the world into an overscanned bitmap. The canvas is pre-translated by the
     * margin so world content lands at the same place it would on screen, just shifted
     * into the larger bitmap.
     */
    private void drawSceneOverscan(Canvas target, boolean skipSelected) {
        target.save();
        target.translate(overscanX, overscanY);
        RectF prev = sceneCullOverride;
        sceneCullOverride = overscanCullWorld();
        try {
            drawSceneWorld(target, /*includeOverlays*/ false, skipSelected,
                    viewMatrix, viewScale(), sceneCullOverride);
        } finally {
            sceneCullOverride = prev;
            target.restore();
        }
    }

    /**
     * Background-safe overscan draw using a frozen view matrix (does not touch live camera).
     */
    private void drawSceneOverscanAt(Canvas target, SceneKit kit,
                                     Matrix worldMatrix, float scale,
                                     int ox, int oy, int vw, int vh) {
        if (!worldMatrix.invert(navRebuildInverse)) return;
        navRebuildPts[0] = -ox;
        navRebuildPts[1] = -oy;
        navRebuildPts[2] = vw + ox;
        navRebuildPts[3] = vh + oy;
        navRebuildInverse.mapPoints(navRebuildPts);
        navRebuildCull.set(
                Math.min(navRebuildPts[0], navRebuildPts[2]),
                Math.min(navRebuildPts[1], navRebuildPts[3]),
                Math.max(navRebuildPts[0], navRebuildPts[2]),
                Math.max(navRebuildPts[1], navRebuildPts[3]));
        float pad = 128f / Math.max(scale, 0.0001f);
        navRebuildCull.inset(-pad, -pad);

        target.save();
        target.translate(ox, oy);
        try {
            // Selection skipping already lives in the kit's skip sets.
            drawSceneWorld(target, /*includeOverlays*/ false, /*skipSelected*/ false,
                    worldMatrix, scale, navRebuildCull, kit);
        } finally {
            target.restore();
        }
    }

    /** Background-safe draw of one bitmap-space region of the overscan freeze. */
    private void drawSceneRegionAt(Canvas target, SceneKit kit, Matrix worldMatrix, float scale,
                                   int ox, int oy, RectF bitmapRect) {
        // Locals only: several band threads run this at once.
        Matrix inv = new Matrix();
        if (!worldMatrix.invert(inv)) return;
        float[] pts = {
                bitmapRect.left - ox, bitmapRect.top - oy,
                bitmapRect.right - ox, bitmapRect.bottom - oy,
        };
        inv.mapPoints(pts);
        RectF cull = new RectF(
                Math.min(pts[0], pts[2]), Math.min(pts[1], pts[3]),
                Math.max(pts[0], pts[2]), Math.max(pts[1], pts[3]));
        float pad = 8f / Math.max(scale, 0.0001f);
        cull.inset(-pad, -pad);
        target.save();
        target.translate(ox, oy);
        try {
            drawSceneWorld(target, /*includeOverlays*/ false, /*skipSelected*/ false,
                    worldMatrix, scale, cull, kit);
        } finally {
            target.restore();
        }
    }

    /** World rect covering the overscanned bitmap, so culling keeps the margin populated. */
    private RectF overscanCullWorld() {
        ensureInverse();
        float[] pts = {
                -overscanX, -overscanY,
                getWidth() + overscanX, getHeight() + overscanY,
        };
        inverse.mapPoints(pts);
        RectF r = new RectF(
                Math.min(pts[0], pts[2]), Math.min(pts[1], pts[3]),
                Math.max(pts[0], pts[2]), Math.max(pts[1], pts[3]));
        float pad = 128f / Math.max(viewScale(), 0.0001f);
        r.inset(-pad, -pad);
        return r;
    }

    /** Draw grid + text fields + ink + images (+ selection chrome) in world space. */
    /** The images of one layer: under the text and ink ({@code behind}) or over them. */
    private void drawSceneImages(Canvas canvas, List<CanvasImage> imgs, Set<CanvasImage> skipImages,
                                 RectF cull, RectF itemBounds, Paint imgInk, boolean behind,
                                 LodPage[] lodCovered) {
        for (int i = 0; i < imgs.size(); i++) {
            CanvasImage img = imgs.get(i);
            if (img.behindInk != behind) continue;
            if (skipImages != null && skipImages.contains(img)) continue;
            synchronized (sharedItemDrawLock) {
                itemBounds.set(img.bounds());
                if (!RectF.intersects(cull, itemBounds)) continue;
                if (lodCovered != null && lodCovers(lodCovered, itemBounds)) continue;
                if (img.isLive()) {
                    // Live content is an overlay above this view; the page holds the slot,
                    // so the space is reserved and scrolls with the document.
                    canvas.drawRoundRect(itemBounds, 10f, 10f, webSlotPaint);
                    continue;
                }
                img.draw(canvas, imgInk);
            }
        }
    }

    private void drawSceneWorld(Canvas canvas, boolean includeOverlays) {
        drawSceneWorld(canvas, includeOverlays, backdropSkipSelected(),
                viewMatrix, viewScale(), null);
    }

    private void drawSceneWorld(Canvas canvas, boolean includeOverlays, boolean skipSelected) {
        drawSceneWorld(canvas, includeOverlays, skipSelected, viewMatrix, viewScale(),
                sceneCullOverride);
    }

    private void drawSceneWorld(Canvas canvas, boolean includeOverlays, boolean skipSelected,
                                Matrix matrix, float scale, RectF cullOrNull) {
        drawSceneWorld(canvas, includeOverlays, skipSelected, matrix, scale, cullOrNull, null);
    }

    /**
     * @param kit when non-null, the draw runs entirely off this kit's paints, scratch
     *            path, cull rect and snapshot lists — the contract the background
     *            rebuild needs. Null means the UI thread's own fields and live lists.
     */
    private void drawSceneWorld(Canvas canvas, boolean includeOverlays, boolean skipSelected,
                                Matrix matrix, float scale, RectF cullOrNull, SceneKit kit) {
        canvas.save();
        canvas.concat(matrix);

        RectF cull = kit != null ? kit.cull : visibleWorld;
        if (cullOrNull != null) {
            cull.set(cullOrNull);
        } else if (kit == null) {
            computeVisibleWorld(scale);
        }
        if (includeOverlays) {
            updateDashEffects(scale);
        }

        Paint inkPaint = kit != null ? kit.stroke : strokePaint;
        Path inkPath = kit != null ? kit.path : strokeDrawPath;
        Paint paper = kit != null ? kit.paper : paperPaint;
        Paint gridInk = kit != null ? kit.grid : gridPaint;
        Paint titleInk = kit != null ? kit.title : titlePaint;
        Paint imgInk = kit != null ? kit.image : imagePaint;
        RectF itemBounds = kit != null ? kit.itemBounds : tmpRect;

        boolean pagesOnly = kit == null && liveStripPagesOnly;
        List<CanvasTextField> texts = pagesOnly ? java.util.Collections.emptyList()
                : kit != null ? kit.texts : textFields;
        List<Stroke> strokes = pagesOnly ? java.util.Collections.emptyList()
                : kit != null ? kit.strokes : inkStrokes;
        List<CanvasImage> imgs = pagesOnly ? java.util.Collections.emptyList()
                : kit != null ? kit.imgs : images;
        CanvasTextField editing = kit != null ? kit.skipEditing : editingTextField;

        Set<CanvasTextField> skipTexts;
        Set<Stroke> skipStrokes;
        Set<CanvasImage> skipImages;
        if (kit != null) {
            skipTexts = kit.skipTexts;
            skipStrokes = kit.skipStrokes;
            skipImages = kit.skipImages;
        } else {
            skipTexts = skipSelected && !selectedTextFields.isEmpty()
                    ? new HashSet<>(selectedTextFields) : null;
            skipStrokes = skipSelected && !selectedStrokes.isEmpty()
                    ? new HashSet<>(selectedStrokes) : null;
            skipImages = skipSelected && !selectedImages.isEmpty()
                    ? new HashSet<>(selectedImages) : null;
        }

        // Zoomed out: pages with a ready image of themselves (PDF + everything on them) are
        // drawn from it; their paper, PDF, strokes, text and images are all skipped below.
        LodPage[] lodCovered = null;
        // (Not while a sync conflict shows a second column of pages: those mirror page images.)
        if (document.isOpen() && !pagesOnly && editing == null
                && document.contentRight() <= document.pageWidth
                && (kit == null ? android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                        : !kit.skipDocument && kit.offscreenPx <= 0f)
                && (skipStrokes == null || skipStrokes.isEmpty())
                && (skipTexts == null || skipTexts.isEmpty())
                && (skipImages == null || skipImages.isEmpty())
                && (kit != null || selectedTextFields.isEmpty())) {
            long[] fp = kit != null ? kit.lodFp : currentLodFp();
            if (fp != null) lodCovered = lodPagesFor(cull, scale, fp);
        }

        float grid = scale < 0.35f ? 256f : (scale < 0.7f ? 128f : 64f);
        if (kit != null && kit.skipDocument) {
            // Annotations only; the caller draws (or keeps) the page underneath.
        } else if (document.isOpen() && kit != null && kit.offscreenPx > 0f) {
            document.drawOffscreen(canvas, cull, paper, pagePaperColor, kit.offscreenPx);
        } else if (document.isOpen()) {
            document.draw(canvas, cull, paper, pagePaperColor, kit == null && liveStripLowRes, lodCovered);
            if (lodCovered != null) drawLodImages(canvas, cull, lodCovered);
        } else if (scale >= 0.2f) {
            float x0 = (float) (Math.floor(cull.left / grid) * grid);
            float y0 = (float) (Math.floor(cull.top / grid) * grid);
            for (float x = x0; x <= cull.right; x += grid) {
                canvas.drawLine(x, cull.top, x, cull.bottom, gridInk);
            }
            for (float y = y0; y <= cull.bottom; y += grid) {
                canvas.drawLine(cull.left, y, cull.right, y, gridInk);
            }
        }

        titleInk.setTextSize(22f / Math.max(scale, 0.5f));


        drawSceneImages(canvas, imgs, skipImages, cull, itemBounds, imgInk, true, lodCovered);

        // Highlighter on the page, under everything written on it.
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            if (s.brush != BRUSH_HIGHLIGHTER) continue;
            if (skipStrokes != null && skipStrokes.contains(s)) continue;
            if (!s.bounds.isEmpty() && !RectF.intersects(cull, s.bounds)) continue;
            if (lodCovered != null && lodCovers(lodCovered, s.bounds)) continue;
            drawStroke(canvas, s, inkPaint, inkPath, scale);
        }

        for (int i = 0; i < texts.size(); i++) {
            CanvasTextField tf = texts.get(i);
            if (skipTexts != null && skipTexts.contains(tf)) continue;
            if (tf == editing) {
                // The overlay editor draws the text itself; its outline goes underneath it.
                synchronized (sharedItemDrawLock) {
                    itemBounds.set(tf.bounds());
                    if (RectF.intersects(cull, itemBounds)) tf.drawOutlineOnly(canvas);
                }
                continue;
            }
            // Copy out: bounds() hands back the field's own shared rect.
            synchronized (sharedItemDrawLock) {
                itemBounds.set(tf.bounds());
                if (!RectF.intersects(cull, itemBounds)) continue;
                if (lodCovered != null && lodCovers(lodCovered, itemBounds)) continue;
                tf.draw(canvas, kit == null && selectedTextFields.contains(tf));
            }
        }

        boolean anyTape = false;
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            if (s.brush == BRUSH_TAPE) {
                anyTape = true;
                continue;
            }
            if (s.brush == BRUSH_HIGHLIGHTER) continue;  // drawn above, under the writing
            if (skipStrokes != null && skipStrokes.contains(s)) continue;
            if (!s.bounds.isEmpty() && !RectF.intersects(cull, s.bounds)) continue;
            if (lodCovered != null && lodCovers(lodCovered, s.bounds)) continue;
            drawStroke(canvas, s, inkPaint, inkPath, scale);
        }

        drawSceneImages(canvas, imgs, skipImages, cull, itemBounds, imgInk, false, lodCovered);

        // Tape goes over everything it covers, images included.
        if (anyTape) {
            for (int i = 0; i < strokes.size(); i++) {
                Stroke s = strokes.get(i);
                if (s.brush != BRUSH_TAPE) continue;
                if (skipStrokes != null && skipStrokes.contains(s)) continue;
                if (!s.bounds.isEmpty() && !RectF.intersects(cull, s.bounds)) continue;
                if (lodCovered != null && lodCovers(lodCovered, s.bounds)) continue;
                drawStroke(canvas, s, inkPaint, inkPath, scale);
            }
        }



        if (includeOverlays) {
            if (activeStroke != null) drawActiveStroke(canvas);
            if (drawingTextRect) {
                selectionPaint.setStyle(Paint.Style.STROKE);
                selectionPaint.setStrokeWidth(2f / scale);
                selectionPaint.setColor(chromeAccent);
                selectionPaint.setPathEffect(selectionDash);
                canvas.drawRect(
                        Math.min(textRectStartX, textRectEndX),
                        Math.min(textRectStartY, textRectEndY),
                        Math.max(textRectStartX, textRectEndX),
                        Math.max(textRectStartY, textRectEndY),
                        selectionPaint);
                selectionPaint.setPathEffect(null);
            }
            RectF selBounds = overlayBoundsWorld();
            if (selBounds != null && !drawingLasso && !drawingTextRect) {
                float pad = 8f / scale;
                selectionPaint.setStyle(Paint.Style.STROKE);
                selectionPaint.setStrokeWidth(2.5f / scale);
                selectionPaint.setColor(chromeAccent);
                selectionPaint.setPathEffect(selectionDash);
                canvas.drawRect(
                        selBounds.left - pad, selBounds.top - pad,
                        selBounds.right + pad, selBounds.bottom + pad,
                        selectionPaint);
                selectionPaint.setPathEffect(null);
                drawSelectionGimbals(canvas, selBounds, scale);
            }
            if (!Float.isNaN(eraseX)) {
                float r = eraseRadiusPx / scale;
                eraseHaloPaint.setStrokeWidth(4.5f / scale);
                canvas.drawCircle(eraseX, eraseY, r, eraseHaloPaint);
                erasePreviewPaint.setStrokeWidth(2f / scale);
                canvas.drawCircle(eraseX, eraseY, r, erasePreviewPaint);
            }
        }

        canvas.restore();
    }
}
