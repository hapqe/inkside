package me.hapke.inkside;

import android.os.SystemClock;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.util.SparseLongArray;
import android.view.MotionEvent;

import java.util.List;

/**
 * Puts {@link PalmRejector} between the touchscreen and the canvas. Every touch event goes through
 * here, and the canvas gets the same stream with the hand taken out, the way Android's own
 * UnwantedInteractionBlocker hands it on where it runs: a contact found to be the hand after the
 * canvas already had it leaves with a pointer-up (or, when it was alone, a cancel) flagged
 * FLAG_CANCELED, and from then on the events do not have it. A pinch, a pan or a three-finger
 * swipe so only ever counts fingers, and a palm next to a finger leaves that finger alone.
 */
final class PalmFilter {
    interface Sink {
        /** Hands an event to the view's own handling. */
        boolean deliver(MotionEvent e);

        /** {@code pointerId} is about to be withdrawn as the hand: what it did goes back. */
        void handWithdrawn(int pointerId);

        /** {@link #onTimer} should run in this many ms (replacing an earlier request). */
        void schedule(long delayMs);
    }

    private static final int FLAG_CANCELED = 0x20; // MotionEvent.FLAG_CANCELED, API 33
    private static final int FLAG_TARGET_ACCESSIBILITY_FOCUS = 0x40000000;
    private static final int TOOL_TYPE_PALM = 5; // MotionEvent.TOOL_TYPE_PALM, API 33

    private final PalmRejector rejector;
    private final Sink sink;
    private final float pxPerMm;
    private final PalmRejector.Frame frame = new PalmRejector.Frame();
    private final SparseArray<Track> tracks = new SparseArray<>();
    private final MotionEvent.PointerProperties[] props =
            new MotionEvent.PointerProperties[PalmRejector.MAX_POINTERS];
    private final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[PalmRejector.MAX_POINTERS];
    private final int[] realIndex = new int[PalmRejector.MAX_POINTERS];
    /** Something in here failed during this touch: the rest of it is dropped, the next starts over. */
    private boolean faulted;

    /** What it takes to write one device's touch events when the real event lacks something. */
    private static final class Track {
        long downTime;
        int metaState, buttonState, edgeFlags, source, flags;
        float xPrecision = 1f, yPrecision = 1f;
        final SparseArray<MotionEvent.PointerCoords> last = new SparseArray<>();
        final SparseArray<MotionEvent.PointerCoords> landed = new SparseArray<>();
        final SparseLongArray landedAt = new SparseLongArray();
        final SparseIntArray tool = new SparseIntArray();

        void clear() {
            last.clear();
            landed.clear();
            landedAt.clear();
            tool.clear();
        }

        void drop(int id) {
            last.remove(id);
            landed.remove(id);
            landedAt.delete(id);
            tool.delete(id);
        }
    }

    PalmFilter(float pxPerMm, Sink sink) {
        this.pxPerMm = pxPerMm > 0f ? pxPerMm : 1f;
        this.rejector = new PalmRejector(this.pxPerMm);
        this.sink = sink;
        for (int i = 0; i < props.length; i++) {
            props[i] = new MotionEvent.PointerProperties();
            coords[i] = new MotionEvent.PointerCoords();
        }
    }

    PalmRejector rejector() {
        return rejector;
    }

    /** A touch event meant for the view: delivers what of it the view should see. */
    boolean onTouch(MotionEvent ev, boolean flinging) {
        int action = ev.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_UP
                && action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_CANCEL
                && action != MotionEvent.ACTION_POINTER_DOWN && action != MotionEvent.ACTION_POINTER_UP) {
            return sink.deliver(ev);
        }
        if (action == MotionEvent.ACTION_DOWN) faulted = false;
        if (faulted) return true;
        Track t;
        List<PalmRejector.Op> ops;
        try {
            t = tracks.get(ev.getDeviceId());
            if (t == null) {
                t = new Track();
                tracks.put(ev.getDeviceId(), t);
            }
            remember(t, ev);
            read(ev, flinging);
            ops = rejector.frame(frame);
        } catch (RuntimeException x) {
            return fault(ev, x);
        }
        boolean handled = true;
        for (PalmRejector.Op op : ops) {
            if (op.palm) sink.handWithdrawn(withdrawnId(op));
            if (op.action == PalmRejector.PASS) {
                handled = sink.deliver(ev);
                continue;
            }
            MotionEvent e;
            try {
                e = build(op, ev, t, ev.getEventTime());
            } catch (RuntimeException x) {
                return fault(ev, x);
            }
            if (e == null) continue;
            try {
                sink.deliver(e);
            } finally {
                e.recycle();
            }
        }
        try {
            forget(t, ev);
            reschedule(ev.getEventTime());
        } catch (RuntimeException x) {
            return fault(ev, x);
        }
        return handled;
    }

    /**
     * A fault in the filter itself must never cost more than the touch it happened in: the view
     * is told that touch is over, and the rest of it goes nowhere.
     */
    private boolean fault(MotionEvent ev, RuntimeException x) {
        android.util.Log.e("InksidePalm", "palm filter failed; the rest of this touch is dropped", x);
        faulted = true;
        reset();
        MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        try {
            sink.deliver(cancel);
        } finally {
            cancel.recycle();
        }
        return true;
    }

    private static int withdrawnId(PalmRejector.Op op) {
        if (op.pointerId >= 0 || op.ids == null || op.ids.length == 0) return op.pointerId;
        return op.ids[0];
    }

    /** A hover event: the pen's position, and what its coming near means for the touches down. */
    void onHover(MotionEvent ev) {
        if (ev.getPointerCount() < 1) return;
        int tool = ev.getToolType(0);
        if (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER) return;
        long now = SystemClock.uptimeMillis();
        List<PalmRejector.Op> ops;
        try {
            ops = rejector.penHover(ev.getX(0), ev.getY(0), ev.getEventTime());
        } catch (RuntimeException x) {
            android.util.Log.e("InksidePalm", "palm filter failed on hover", x);
            reset();
            return;
        }
        deliverKept(ops, now);
    }

    /** A contact's hold ran out with no event to decide it on: decided now. */
    void onTimer() {
        long now = SystemClock.uptimeMillis();
        List<PalmRejector.Op> ops;
        try {
            ops = rejector.timer(now);
        } catch (RuntimeException x) {
            android.util.Log.e("InksidePalm", "palm filter failed on its timer", x);
            reset();
            return;
        }
        deliverKept(ops, now);
    }

    /** For the pointers of this event: 2 when one is the hand, 1 while one is being judged, else 0. */
    int state(MotionEvent ev) {
        int n = Math.min(ev.getPointerCount(), PalmRejector.MAX_POINTERS);
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) ids[i] = ev.getPointerId(i);
        return rejector.state(ev.getDeviceId(), ids, n);
    }

    /** Forgets the touches in progress. */
    void reset() {
        rejector.reset();
        tracks.clear();
    }

    private void reschedule(long now) {
        long next = rejector.nextDecision();
        if (next >= 0) sink.schedule(Math.max(1L, next - now));
    }

    /** Ops with no real event behind them: written from what was kept of each pointer. */
    private void deliverKept(List<PalmRejector.Op> ops, long now) {
        for (PalmRejector.Op op : ops) {
            Track t = tracks.get(op.device);
            if (t == null || op.action == PalmRejector.PASS) continue;
            if (op.palm) sink.handWithdrawn(withdrawnId(op));
            MotionEvent e;
            try {
                e = build(op, null, t, now);
            } catch (RuntimeException x) {
                android.util.Log.e("InksidePalm", "palm filter failed writing an event", x);
                reset();
                return;
            }
            if (e == null) continue;
            try {
                sink.deliver(e);
            } finally {
                e.recycle();
            }
        }
        reschedule(now);
    }

    private MotionEvent build(PalmRejector.Op op, MotionEvent real, Track t, long time) {
        int n = op.ids.length;
        if (n == 0 || n > PalmRejector.MAX_POINTERS) return null;
        int actionIndex = 0;
        boolean allReal = real != null;
        for (int k = 0; k < n; k++) {
            int id = op.ids[k];
            props[k].clear();
            props[k].id = id;
            props[k].toolType = t.tool.get(id, MotionEvent.TOOL_TYPE_FINGER);
            realIndex[k] = real != null ? real.findPointerIndex(id) : -1;
            if (realIndex[k] < 0 || id == op.landedId) allReal = false;
            if (id == op.pointerId) actionIndex = k;
        }
        int action = op.action;
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            action |= actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        }
        int flags = (t.flags & ~(FLAG_CANCELED | FLAG_TARGET_ACCESSIBILITY_FOCUS)) | (op.palm ? FLAG_CANCELED : 0);
        long eventTime = real != null ? real.getEventTime() : time;
        // A held-back contact starting a touch of its own starts when it landed: taps keep their timing.
        if (op.action == MotionEvent.ACTION_DOWN && op.landedId >= 0) {
            eventTime = Math.min(eventTime, t.landedAt.get(op.landedId, eventTime));
        }
        // A move made of a real one keeps all its samples: the pen's ink is drawn from them.
        int history = op.action == MotionEvent.ACTION_MOVE && allReal ? real.getHistorySize() : 0;
        fillCoords(op, real, t, n, history > 0 ? 0 : -1);
        MotionEvent e = MotionEvent.obtain(t.downTime, history > 0 ? real.getHistoricalEventTime(0) : eventTime,
                action, n, props, coords, t.metaState, t.buttonState, t.xPrecision, t.yPrecision,
                op.device, t.edgeFlags, t.source, flags);
        for (int h = 1; h <= history; h++) {
            fillCoords(op, real, t, n, h < history ? h : -1);
            e.addBatch(h < history ? real.getHistoricalEventTime(h) : eventTime, coords, t.metaState);
        }
        return e;
    }

    /** The op's pointers: from the real event (its sample h, or the current one for -1), else as kept. */
    private void fillCoords(PalmRejector.Op op, MotionEvent real, Track t, int n, int h) {
        for (int k = 0; k < n; k++) {
            int id = op.ids[k];
            MotionEvent.PointerCoords kept = id == op.landedId ? t.landed.get(id) : null;
            if (kept != null) {
                coords[k].copyFrom(kept);
            } else if (realIndex[k] >= 0) {
                if (h >= 0) real.getHistoricalPointerCoords(realIndex[k], h, coords[k]);
                else real.getPointerCoords(realIndex[k], coords[k]);
            } else {
                kept = t.last.get(id);
                if (kept != null) coords[k].copyFrom(kept);
                else coords[k].clear();
            }
        }
    }

    private void remember(Track t, MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || t.downTime == 0L) t.downTime = ev.getDownTime();
        t.metaState = ev.getMetaState();
        t.buttonState = ev.getButtonState();
        t.edgeFlags = ev.getEdgeFlags();
        t.source = ev.getSource();
        t.flags = ev.getFlags();
        t.xPrecision = ev.getXPrecision();
        t.yPrecision = ev.getYPrecision();
        for (int i = 0; i < ev.getPointerCount(); i++) {
            int id = ev.getPointerId(i);
            MotionEvent.PointerCoords c = t.last.get(id);
            if (c == null) {
                c = new MotionEvent.PointerCoords();
                t.last.put(id, c);
            }
            ev.getPointerCoords(i, c);
            t.tool.put(id, ev.getToolType(i));
        }
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            int i = ev.getActionIndex();
            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            ev.getPointerCoords(i, c);
            t.landed.put(ev.getPointerId(i), c);
            t.landedAt.put(ev.getPointerId(i), ev.getEventTime());
        }
    }

    /** After an event: pointers that went with it are forgotten. */
    private void forget(Track t, MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            t.clear();
        } else if (action == MotionEvent.ACTION_POINTER_UP) {
            t.drop(ev.getPointerId(ev.getActionIndex()));
        } else if (action == MotionEvent.ACTION_DOWN) {
            // Left over from a touch whose end never came.
            for (int k = t.last.size() - 1; k >= 0; k--) {
                int id = t.last.keyAt(k);
                if (ev.findPointerIndex(id) < 0) t.drop(id);
            }
        }
    }

    private void read(MotionEvent ev, boolean flinging) {
        PalmRejector.Frame f = frame;
        f.device = ev.getDeviceId();
        f.action = ev.getActionMasked();
        f.actionId = ev.getPointerId(ev.getActionIndex());
        f.time = ev.getEventTime();
        f.downTime = ev.getDownTime();
        f.canceled = (ev.getFlags() & FLAG_CANCELED) != 0;
        f.flinging = flinging;
        f.count = Math.min(ev.getPointerCount(), PalmRejector.MAX_POINTERS);
        int history = ev.getHistorySize();
        for (int i = 0; i < f.count; i++) {
            f.ids[i] = ev.getPointerId(i);
            int tool = ev.getToolType(i);
            f.kinds[i] = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
                    ? PalmRejector.KIND_PEN
                    : tool == MotionEvent.TOOL_TYPE_MOUSE ? PalmRejector.KIND_OTHER : PalmRejector.KIND_FINGER;
            f.palmTool[i] = tool == TOOL_TYPE_PALM;
            f.x[i] = ev.getX(i);
            f.y[i] = ev.getY(i);
            // The widest moment, batched samples included: a hand landing spreads within a few.
            float w = Math.max(ev.getTouchMajor(i), ev.getToolMajor(i));
            for (int h = 0; h < history; h++) {
                w = Math.max(w, Math.max(ev.getHistoricalTouchMajor(i, h), ev.getHistoricalToolMajor(i, h)));
            }
            f.mm[i] = w / pxPerMm;
        }
    }
}
