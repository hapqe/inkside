package me.hapke.inkside;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Tells the hand that rests on the glass while the pen writes from fingers that mean something,
 * contact by contact, and decides which of the touches the canvas gets to see.
 *
 * <p>It does what the open systems that solve the same problem do:
 * <ul>
 * <li>Chromium OS's palm filter, which is also what Android's own input pipeline runs where it is
 *     switched on (ui/events/ozone/evdev/touch_filter, Android's UnwantedInteractionBlocker): every
 *     contact is followed on its own from landing to lift, and held back for its first samples until
 *     there is enough to judge it; it is a palm once its contact is far wider than a fingertip, or
 *     when it lands next to a palm; and a palm stays a palm until it lifts. Contacts found out late
 *     are withdrawn with a cancel, the rest of the touch carries on without them.
 * <li>libinput's pen/touch arbitration: while the pen is near the glass, contacts on the side of it
 *     where the writing hand lies are ignored for as long as they stay down, and touches already
 *     down there when the pen arrives are cancelled; the other hand keeps working everywhere else.
 *     Which side that is comes from where the hand has been seen.
 * <li>Android's PreferStylusOverTouchBlocker and Stylus Labs Write: the pen on the glass overrides
 *     touch.
 * </ul>
 * Touchscreens disagree about contact size (some report it in pixels, some in their own units), so
 * how wide fingertips are on this screen is learned from the touches that were plainly fingers, and
 * a palm is a contact well beyond the widest of them.
 *
 * <p>Pure logic without Android types: {@link PalmFilter} feeds it the touch stream and turns its
 * answers back into events. Times are in ms on one clock, positions in px, sizes in mm.
 */
final class PalmRejector {
    // MotionEvent's action values, so frames and ops carry them as they are.
    static final int DOWN = 0, UP = 1, MOVE = 2, CANCEL = 3, POINTER_DOWN = 5, POINTER_UP = 6;
    /** An op that hands the real event on as it came. */
    static final int PASS = -1;

    static final int KIND_FINGER = 0, KIND_PEN = 1, KIND_OTHER = 2;
    static final int UNDECIDED = 0, ACCEPTED = 1, REJECTED = 2;
    static final int MAX_POINTERS = 16;

    /** When the pen was in use lately, a new contact is held back this long before it counts. */
    static final long HOLD_MS = 70L;
    /**
     * A held-back contact that has already slid this far (mm) without spreading is a finger
     * setting off on a pan: it is given at once rather than at the end of its hold. Waiting the
     * full hold left the page standing still under a moving finger and then jumping after it,
     * the slow start of every pan after writing. A hand coming down spreads where it lands.
     */
    static final float HOLD_TRAVEL_MM = 4f;
    /** What "lately" is: the hand often lands before the pen is near enough to be sensed. */
    static final long PEN_SESSION_MS = 30_000L;
    /** The pen counts as near the glass for this long after its last hover sample. */
    static final long PEN_NEAR_MS = 350L;
    /** After the pen lifts, a contact landing where the writing hand rests is that hand. */
    static final long AFTER_PEN_MS = 1_500L;
    /** No pen event for this long with its tip down: its lift went missing. */
    static final long PEN_STUCK_MS = 2_000L;
    /** Before fingertips have been measured here: a contact this wide (mm) is a hand. */
    static final float PALM_MM = 13f;
    /** Once they have: this many times the usual fingertip... */
    static final float PALM_RATIO = 2.2f;
    /** ...and well beyond the widest fingers seen (their 90th percentile, times this). */
    static final float PALM_OVER_WIDEST = 1.3f;
    /** Fingertip widths are trusted once this many touches have been measured; the latest are kept. */
    static final int LEARN_MIN = 12, LEARN_KEEP = 40;
    /** A contact landing this close to a palm (mm) belongs to the same hand. */
    static final float NEIGHBOR_MM = 70f;
    /** ...as does one landing where a palm lifted from this recently. */
    static final long PALM_GONE_MS = 250L;
    /** The writing hand while its side is unknown: this close to the nib, at most this far above it. */
    static final float HAND_REACH_MM = 110f, HAND_ABOVE_MM = 20f;
    /**
     * Once its side is known (libinput's rectangle): everything on that side from this far past the
     * nib, up to this far above it, within this reach.
     */
    static final float SIDE_PAST_MM = 20f, SIDE_ABOVE_MM = 40f, SIDE_REACH_MM = 180f;
    /** Hands seen on one side of the pen, out of the last ones, before that is taken as its side. */
    static final int HAND_VOTES = 4, VOTE_KEEP = 12;

    /** One event of the touch stream, as the filter reads it. */
    static final class Frame {
        int device;
        int action;
        /** The pointer that goes down or up, for those actions. */
        int actionId;
        long time, downTime;
        /** The system marked the lifting pointer as accidental (FLAG_CANCELED). */
        boolean canceled;
        /** The view is coasting: a touch now is to stop it, and is not held back. */
        boolean flinging;
        int count;
        final int[] ids = new int[MAX_POINTERS];
        final int[] kinds = new int[MAX_POINTERS];
        final float[] x = new float[MAX_POINTERS], y = new float[MAX_POINTERS];
        /** Contact width, mm (the widest over the event's samples). */
        final float[] mm = new float[MAX_POINTERS];
        /** The system calls this pointer a palm (TOOL_TYPE_PALM). */
        final boolean[] palmTool = new boolean[MAX_POINTERS];

        int indexOf(int id) {
            for (int i = 0; i < count; i++) if (ids[i] == id) return i;
            return -1;
        }
    }

    /** What the view is told, in order. */
    static final class Op {
        final int device;
        /** A MotionEvent action, or {@link #PASS}. */
        final int action;
        /** The pointer going down or up; -1 for a move or a cancel. */
        final int pointerId;
        /** The pointers the event carries, in order (null for {@link #PASS}). */
        final int[] ids;
        /** This pointer is given where (and when) it landed: it was held back until now. */
        final int landedId;
        /** The pointer (or the whole touch, for a cancel) is withdrawn as the hand, not a finger. */
        final boolean palm;

        Op(int device, int action, int pointerId, int[] ids, int landedId, boolean palm) {
            this.device = device;
            this.action = action;
            this.pointerId = pointerId;
            this.ids = ids;
            this.landedId = landedId;
            this.palm = palm;
        }

        @Override
        public String toString() {
            String name;
            switch (action) {
                case PASS: name = "PASS"; break;
                case DOWN: name = "DOWN"; break;
                case UP: name = "UP"; break;
                case MOVE: name = "MOVE"; break;
                case CANCEL: name = "CANCEL"; break;
                case POINTER_DOWN: name = "POINTER_DOWN"; break;
                case POINTER_UP: name = "POINTER_UP"; break;
                default: name = String.valueOf(action);
            }
            StringBuilder sb = new StringBuilder(name);
            if (pointerId >= 0 && action != PASS) sb.append('(').append(pointerId).append(')');
            if (ids != null) sb.append(Arrays.toString(ids));
            if (landedId >= 0) sb.append(" landed=").append(landedId);
            if (palm) sb.append(" palm");
            return sb.toString();
        }
    }

    /** Told about each contact once it lifts, and whenever what was learned changes. */
    interface Listener {
        void contactEnded(String summary);

        void learnedChanged();
    }

    /** One finger contact, from landing to lift. */
    static final class Contact {
        final int id;
        final long downMs;
        final float downX, downY;
        float x, y, maxMm, firstMm = -1f;
        int state = UNDECIDED;
        String why = "";
        long decideAt;
        boolean fresh = true, heldBack, lifting, system;
        /** Rejected as the hand (not merely cut short by the pen): what it did is undone. */
        boolean hand;
        /** The pen was in use when it landed, or came near while it was down. */
        boolean nearPen;

        Contact(int id, long t, float x, float y) {
            this.id = id;
            this.downMs = t;
            this.downX = this.x = x;
            this.downY = this.y = y;
        }
    }

    private static final class Stream {
        final int device;
        final List<Contact> contacts = new ArrayList<>();
        /** Pens and other pointers that are never filtered, while down. */
        final List<Integer> passers = new ArrayList<>();
        /** What the view has been told is down. */
        final List<Integer> delivered = new ArrayList<>();
        int pensDown;

        Stream(int device) {
            this.device = device;
        }

        Contact contact(int id) {
            for (Contact c : contacts) if (c.id == id) return c;
            return null;
        }
    }

    private static final long NEVER = Long.MIN_VALUE / 4;

    private final float pxPerMm;
    private Listener listener;
    private final List<Stream> streams = new ArrayList<>();
    /** Palms that lifted lately: x, y, time. */
    private final List<float[]> gone = new ArrayList<>();
    private final List<Long> goneAt = new ArrayList<>();

    private float penX = Float.NaN, penY = Float.NaN;
    private long penSeenMs = NEVER, penHoverMs = NEVER, penTipMs = NEVER;

    private final float[] fingerMm = new float[LEARN_KEEP];
    private int fingerCount, fingerNext;
    private float palmLimit = PALM_MM;
    private final int[] votes = new int[VOTE_KEEP];
    private int voteCount, voteNext;

    PalmRejector(float pxPerMm) {
        this.pxPerMm = pxPerMm > 0f ? pxPerMm : 1f;
    }

    void setListener(Listener l) {
        listener = l;
    }

    // ---- The pen ----------------------------------------------------------------------------

    /**
     * The pen hovering at (x, y). When it has just come near, contacts already down on the hand's
     * side of it are that hand: they are withdrawn (the returned ops).
     */
    List<Op> penHover(float x, float y, long now) {
        List<Op> out = new ArrayList<>(2);
        boolean arrived = now - penSeenMs >= PEN_NEAR_MS;
        penX = x;
        penY = y;
        penSeenMs = now;
        penHoverMs = now;
        if (!arrived) return out;
        for (Stream s : streams) {
            for (Contact c : s.contacts) {
                if (c.state == REJECTED) continue;
                c.nearPen = true;
                if (inHandZone(c.x, c.y)) reject(c, "pen came", true, now);
            }
            withdrawRejected(s, null, out);
        }
        return out;
    }

    boolean penNear(long now) {
        return now - penHoverMs < PEN_NEAR_MS;
    }

    private boolean penRecent(long now) {
        return now - penSeenMs < AFTER_PEN_MS;
    }

    private boolean penTipDown(long now) {
        if (now - penTipMs >= PEN_STUCK_MS) return false;
        for (Stream s : streams) if (s.pensDown > 0) return true;
        return false;
    }

    // ---- The touch stream -------------------------------------------------------------------

    /** One event of the stream: what the view gets instead. */
    List<Op> frame(Frame f) {
        List<Op> out = new ArrayList<>(2);
        long now = f.time;
        Stream s = stream(f.device);
        if (f.action == DOWN) {
            // A new touch. Whatever the view was still told is down never ended: end it.
            if (!s.delivered.isEmpty()) out.add(new Op(s.device, CANCEL, -1, ids(s, null, -1), -1, false));
            end(s, now);
        }
        if (f.action == CANCEL) {
            if (!s.delivered.isEmpty()) {
                int[] ids = ids(s, f, -1);
                out.add(sameAsFrame(ids, f) ? new Op(s.device, PASS, -1, null, -1, false)
                        : new Op(s.device, CANCEL, -1, ids, -1, false));
            }
            end(s, now);
            return out;
        }
        int actionIndex = f.indexOf(f.actionId);
        boolean landing = f.action == DOWN || f.action == POINTER_DOWN;
        boolean lifting = f.action == UP || f.action == POINTER_UP;

        // The pen, and anything else that is never filtered (a mouse).
        boolean penLanded = false;
        for (int i = 0; i < f.count; i++) {
            if (f.kinds[i] == KIND_FINGER) continue;
            if (f.kinds[i] == KIND_PEN) {
                penX = f.x[i];
                penY = f.y[i];
                penSeenMs = now;
                penTipMs = now;
            }
            if (!s.passers.contains(f.ids[i])) {
                s.passers.add(f.ids[i]);
                if (f.kinds[i] == KIND_PEN) {
                    s.pensDown++;
                    penLanded = true;
                }
            }
        }
        if (penLanded) {
            // The pen on the glass overrides touch. Where the hand rests, those were the hand
            // (and what they did goes back); anywhere else they are merely over.
            for (Stream o : streams) {
                for (Contact c : o.contacts) {
                    if (c.state == REJECTED) continue;
                    boolean zone = inHandZone(c.x, c.y);
                    reject(c, zone ? "pen down by it" : "pen took over", zone, now);
                }
                if (o != s) withdrawRejected(o, null, out);
            }
        }

        // Fingers: each its own contact.
        for (int i = 0; i < f.count; i++) {
            if (f.kinds[i] != KIND_FINGER) continue;
            Contact c = s.contact(f.ids[i]);
            if (c == null) {
                c = new Contact(f.ids[i], now, f.x[i], f.y[i]);
                c.nearPen = penNear(now) || penRecent(now);
                s.contacts.add(c);
            }
            c.x = f.x[i];
            c.y = f.y[i];
            if (c.firstMm < 0f) c.firstMm = f.mm[i];
            c.maxMm = Math.max(c.maxMm, f.mm[i]);
            if (f.palmTool[i]) c.system = true;
            if (penNear(now)) c.nearPen = true;
        }
        if (lifting && actionIndex >= 0 && f.kinds[actionIndex] == KIND_FINGER) {
            Contact c = s.contact(f.actionId);
            if (c != null) {
                c.lifting = true;
                if (f.canceled) c.system = true;
            }
        }
        for (Contact c : s.contacts) judge(s, c, now, f.flinging);

        // What the view has that it should not: withdrawn.
        withdrawRejected(s, f, out);
        // What it should have and has not yet: given, a contact that was held back where it landed.
        boolean gaveLanded = false;
        for (int i = 0; i < f.count; i++) {
            int id = f.ids[i];
            if (s.delivered.contains(id)) continue;
            if (f.kinds[i] == KIND_FINGER) {
                Contact c = s.contact(id);
                if (c == null || c.state != ACCEPTED) continue;
                give(s, f, id, c.heldBack, out);
                gaveLanded |= c.heldBack;
            } else {
                give(s, f, id, false, out);
            }
        }
        // The event's own news, for what the view has.
        if (lifting) {
            if (s.delivered.contains(f.actionId)) {
                boolean only = s.delivered.size() == 1;
                out.add(new Op(s.device, only ? UP : POINTER_UP, f.actionId, ids(s, f, -1), -1, f.canceled));
                s.delivered.remove((Integer) f.actionId);
            } else if (!s.delivered.isEmpty()) {
                out.add(new Op(s.device, MOVE, -1, ids(s, f, -1), -1, false));
            }
            Contact c = s.contact(f.actionId);
            if (c != null) {
                finish(c, now, true);
                s.contacts.remove(c);
            }
            if (s.passers.remove((Integer) f.actionId) && actionIndex >= 0 && f.kinds[actionIndex] == KIND_PEN) {
                s.pensDown = Math.max(0, s.pensDown - 1);
            }
            if (f.action == UP) {
                if (!s.delivered.isEmpty()) out.add(new Op(s.device, CANCEL, -1, ids(s, null, -1), -1, false));
                end(s, now);
            }
        } else if (f.action == MOVE || (landing && !s.delivered.contains(f.actionId))) {
            // A landing that was held back or rejected still moved the rest (the pen's ink).
            if (!s.delivered.isEmpty()) out.add(new Op(s.device, MOVE, -1, ids(s, f, -1), -1, false));
        } else if (landing && gaveLanded) {
            // Another contact came out of its hold on the way, where it landed: bring it up to date.
            out.add(new Op(s.device, MOVE, -1, ids(s, f, -1), -1, false));
        }
        return passIfSame(out, f);
    }

    /** Contacts whose hold ran out without an event: decided now. Ops as for {@link #frame}. */
    List<Op> timer(long now) {
        List<Op> out = new ArrayList<>(2);
        for (Stream s : streams) {
            boolean gave = false;
            for (Contact c : s.contacts) {
                if (c.state != UNDECIDED || now < c.decideAt) continue;
                judge(s, c, now, false);
                if (c.state == ACCEPTED && !s.delivered.contains(c.id)) {
                    give(s, null, c.id, c.heldBack, out);
                    gave = true;
                }
            }
            if (gave) out.add(new Op(s.device, MOVE, -1, ids(s, null, -1), -1, false));
        }
        return out;
    }

    /** When {@link #timer} should run next, or -1 when nothing is held back. */
    long nextDecision() {
        long next = -1;
        for (Stream s : streams) {
            for (Contact c : s.contacts) {
                if (c.state == UNDECIDED && (next < 0 || c.decideAt < next)) next = c.decideAt;
            }
        }
        return next;
    }

    /**
     * For the pointers {@code ids} of {@code device}'s touch: 2 when one is the hand, 1 when one is
     * still being judged, else 0.
     */
    int state(int device, int[] ids, int n) {
        Stream s = null;
        for (Stream o : streams) if (o.device == device) s = o;
        if (s == null) return 0;
        int worst = 0;
        for (int i = 0; i < n; i++) {
            Contact c = s.contact(ids[i]);
            if (c == null) continue;
            if (c.state == REJECTED) return 2;
            if (c.state == UNDECIDED) worst = 1;
        }
        return worst;
    }

    /** Forgets every touch in progress (the filter was switched off, or the view lost the stream). */
    void reset() {
        streams.clear();
    }

    // ---- Judging ----------------------------------------------------------------------------

    private void judge(Stream s, Contact c, long now, boolean flinging) {
        if (c.state == REJECTED) return;
        String why = handEvidence(s, c, now);
        if (why != null) {
            reject(c, why, true, now);
            return;
        }
        boolean penAround = penNear(now) || penRecent(now);
        if (c.fresh) {
            c.fresh = false;
            if (penAround && inHandZone(c.x, c.y)) {
                reject(c, "where the hand rests", true, now);
            } else if (!flinging && !c.lifting && now - penSeenMs < PEN_SESSION_MS) {
                // Writing lately: give it a moment, a hand coming down starts small.
                c.heldBack = true;
                c.decideAt = now + HOLD_MS;
            } else {
                c.state = ACCEPTED;
            }
            return;
        }
        if (c.state == UNDECIDED && (now >= c.decideAt || c.lifting || setOff(c))) {
            if (penAround && inHandZone(c.x, c.y)) reject(c, "where the hand rests", true, now);
            else c.state = ACCEPTED;
        }
    }

    /** Held back, and already moving away like a fingertip: slid far, and no wider than it landed. */
    private boolean setOff(Contact c) {
        if (!c.heldBack || distMm(c.downX, c.downY, c.x, c.y) < HOLD_TRAVEL_MM) return false;
        return c.firstMm <= 0f || c.maxMm <= c.firstMm * 1.5f;
    }

    /** Why this contact is the hand whatever its age and wherever the pen is, or null. */
    private String handEvidence(Stream s, Contact c, long now) {
        if (c.system) return "system";
        if (c.maxMm >= palmLimit) return "wide";
        if (c.state == ACCEPTED) return null;
        // Not given to the view yet.
        if (penTipDown(now)) return "pen writing";
        for (Contact o : s.contacts) {
            if (o != c && o.state == REJECTED && o.hand && distMm(o.x, o.y, c.x, c.y) <= NEIGHBOR_MM) {
                return "beside a palm";
            }
        }
        for (int i = gone.size() - 1; i >= 0; i--) {
            if (now - goneAt.get(i) > PALM_GONE_MS) {
                gone.remove(i);
                goneAt.remove(i);
            } else if (distMm(gone.get(i)[0], gone.get(i)[1], c.x, c.y) <= NEIGHBOR_MM) {
                return "where a palm was";
            }
        }
        return null;
    }

    private void reject(Contact c, String why, boolean hand, long now) {
        c.state = REJECTED;
        c.why = why;
        c.hand = hand;
        // Where hands found by their size lie relative to the pen tells which hand writes.
        if (("wide".equals(why) || "system".equals(why)) && !Float.isNaN(penX)
                && (penNear(now) || penRecent(now))) {
            float dx = (c.x - penX) / pxPerMm;
            if (Math.abs(dx) > 10f && distMm(c.x, c.y, penX, penY) <= SIDE_REACH_MM) vote(dx > 0 ? 1 : -1);
        }
    }

    /**
     * Where the hand holding the pen lies, around its last position: on the side it has been seen
     * (all of it, as libinput does), or while that is unknown, a disc around and below the nib.
     */
    private boolean inHandZone(float x, float y) {
        if (Float.isNaN(penX)) return false;
        float dx = (x - penX) / pxPerMm, dy = (y - penY) / pxPerMm;
        float d2 = dx * dx + dy * dy;
        int side = hand();
        if (side == 0) return dy >= -HAND_ABOVE_MM && d2 <= HAND_REACH_MM * HAND_REACH_MM;
        if (side < 0) dx = -dx;
        return dx >= -SIDE_PAST_MM && dy >= -SIDE_ABOVE_MM && d2 <= SIDE_REACH_MM * SIDE_REACH_MM;
    }

    private float distMm(float ax, float ay, float bx, float by) {
        return (float) Math.hypot(ax - bx, ay - by) / pxPerMm;
    }

    // ---- What the view is told --------------------------------------------------------------

    private void withdrawRejected(Stream s, Frame f, List<Op> out) {
        for (int k = 0; k < s.delivered.size(); ) {
            int id = s.delivered.get(k);
            Contact c = s.contact(id);
            if (c == null || c.state != REJECTED) {
                k++;
                continue;
            }
            if (s.delivered.size() == 1) {
                out.add(new Op(s.device, CANCEL, -1, ids(s, f, -1), -1, c.hand));
                s.delivered.clear();
            } else {
                out.add(new Op(s.device, POINTER_UP, id, ids(s, f, -1), -1, c.hand));
                s.delivered.remove(k);
            }
        }
    }

    private void give(Stream s, Frame f, int id, boolean landed, List<Op> out) {
        boolean first = s.delivered.isEmpty();
        int[] ids = ids(s, f, id);
        out.add(new Op(s.device, first ? DOWN : POINTER_DOWN, id, ids, landed ? id : -1, false));
        s.delivered.add(id);
    }

    /** The view's pointers (and {@code extra}), in the order the event has them. */
    private static int[] ids(Stream s, Frame f, int extra) {
        int n = s.delivered.size() + (extra >= 0 ? 1 : 0);
        int[] out = new int[n];
        int k = 0;
        for (int id : s.delivered) out[k++] = id;
        if (extra >= 0) out[k] = extra;
        if (f != null) {
            // Insertion sort by position in the event; pointers it lacks keep their place at the end.
            for (int i = 1; i < n; i++) {
                int v = out[i], pv = order(f, v);
                int j = i - 1;
                while (j >= 0 && order(f, out[j]) > pv) {
                    out[j + 1] = out[j];
                    j--;
                }
                out[j + 1] = v;
            }
        }
        return out;
    }

    private static int order(Frame f, int id) {
        int i = f.indexOf(id);
        return i < 0 ? MAX_POINTERS + 1 : i;
    }

    private static boolean sameAsFrame(int[] ids, Frame f) {
        if (ids.length != f.count) return false;
        for (int i = 0; i < ids.length; i++) if (ids[i] != f.ids[i]) return false;
        return true;
    }

    /** A single op that says what the event says, about all of its pointers: the event itself. */
    private static List<Op> passIfSame(List<Op> out, Frame f) {
        if (out.size() != 1) return out;
        Op op = out.get(0);
        if (op.action != f.action || op.landedId >= 0 || op.palm != (f.canceled && op.action != MOVE)) return out;
        boolean pointerOp = f.action != MOVE;
        if (pointerOp && op.pointerId != f.actionId) return out;
        if (!sameAsFrame(op.ids, f)) return out;
        out.set(0, new Op(op.device, PASS, pointerOp ? f.actionId : -1, null, -1, op.palm));
        return out;
    }

    private Stream stream(int device) {
        for (Stream s : streams) if (s.device == device) return s;
        Stream s = new Stream(device);
        streams.add(s);
        return s;
    }

    /** The touch is over (or cut off): its contacts are done with. */
    private void end(Stream s, long now) {
        for (Contact c : s.contacts) finish(c, now, false);
        s.contacts.clear();
        s.passers.clear();
        s.delivered.clear();
        s.pensDown = 0;
    }

    // ---- What is learned --------------------------------------------------------------------

    /** @param lifted it lifted, rather than its touch being cut off */
    private void finish(Contact c, long now, boolean lifted) {
        if (c.state == REJECTED && c.hand) {
            gone.add(new float[]{c.x, c.y});
            goneAt.add(now);
        }
        // A touch that was plainly a finger: nothing about it near the pen, lasted long enough to
        // have its full width. That width is what fingertips are here.
        if (lifted && c.state == ACCEPTED && !c.nearPen && c.maxMm > 0f && now - c.downMs >= 30L) {
            learnFinger(c.maxMm);
        }
        if (listener != null) {
            listener.contactEnded(String.format(java.util.Locale.ROOT,
                    "%s%s %dms first=%.1fmm max=%.1fmm limit=%.1fmm moved=%.0fmm pen=%s hand=%d",
                    c.state == ACCEPTED ? "finger" : c.state == REJECTED ? "palm: " + c.why : "undecided",
                    c.heldBack ? " (held)" : "", now - c.downMs, Math.max(0f, c.firstMm), c.maxMm, palmLimit,
                    distMm(c.downX, c.downY, c.x, c.y),
                    Float.isNaN(penX) ? "-" : String.format(java.util.Locale.ROOT, "%.0f,%.0fmm",
                            (c.x - penX) / pxPerMm, (c.y - penY) / pxPerMm),
                    hand()));
        }
    }

    private void learnFinger(float mm) {
        fingerMm[fingerNext] = mm;
        fingerNext = (fingerNext + 1) % LEARN_KEEP;
        fingerCount = Math.min(LEARN_KEEP, fingerCount + 1);
        updateLimit();
        if (listener != null) listener.learnedChanged();
    }

    private void updateLimit() {
        if (fingerCount < LEARN_MIN) {
            palmLimit = PALM_MM;
            return;
        }
        float[] v = Arrays.copyOf(fingerMm, fingerCount);
        Arrays.sort(v);
        float median = v[v.length / 2];
        float widest = v[Math.min(v.length - 1, (int) (v.length * 0.9f))];
        palmLimit = Math.max(PALM_RATIO * median, PALM_OVER_WIDEST * widest);
    }

    /** How wide (mm) a contact has to be to be the hand, as things stand. */
    float palmLimitMm() {
        return palmLimit;
    }

    private void vote(int side) {
        votes[voteNext] = side;
        voteNext = (voteNext + 1) % VOTE_KEEP;
        voteCount = Math.min(VOTE_KEEP, voteCount + 1);
        if (listener != null) listener.learnedChanged();
    }

    /** The side of the pen the writing hand is on: 1 right, -1 left, 0 not known yet. */
    int hand() {
        if (voteCount < HAND_VOTES) return 0;
        int right = 0;
        for (int i = 0; i < voteCount; i++) if (votes[i] > 0) right++;
        if (right * 4 >= voteCount * 3) return 1;
        if ((voteCount - right) * 4 >= voteCount * 3) return -1;
        return 0;
    }

    /** What was learned, to be kept across launches. */
    String saveLearned() {
        StringBuilder sb = new StringBuilder("f=");
        for (int i = 0; i < fingerCount; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.ROOT, "%.2f", fingerMm[(fingerNext - fingerCount + i + LEARN_KEEP) % LEARN_KEEP]));
        }
        sb.append(";h=");
        for (int i = 0; i < voteCount; i++) {
            if (i > 0) sb.append(',');
            sb.append(votes[(voteNext - voteCount + i + VOTE_KEEP) % VOTE_KEEP]);
        }
        return sb.toString();
    }

    void restoreLearned(String saved) {
        if (saved == null) return;
        try {
            for (String part : saved.split(";")) {
                if (part.startsWith("f=") && part.length() > 2) {
                    for (String v : part.substring(2).split(",")) {
                        float mm = Float.parseFloat(v);
                        if (mm > 0f && mm < 200f) {
                            fingerMm[fingerNext] = mm;
                            fingerNext = (fingerNext + 1) % LEARN_KEEP;
                            fingerCount = Math.min(LEARN_KEEP, fingerCount + 1);
                        }
                    }
                } else if (part.startsWith("h=") && part.length() > 2) {
                    for (String v : part.substring(2).split(",")) {
                        int side = Integer.parseInt(v.trim());
                        if (side == 1 || side == -1) {
                            votes[voteNext] = side;
                            voteNext = (voteNext + 1) % VOTE_KEEP;
                            voteCount = Math.min(VOTE_KEEP, voteCount + 1);
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // A damaged record: whatever was read before the damage stands, the rest is relearned.
        }
        updateLimit();
    }
}
