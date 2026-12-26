package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Double-tapping something on a NeoPen printout with the smartpen does what the magic button
 * ({@link InkMagic}) does with circled ink: a sum gets its value on the page, anything an
 * extension is for ("WW …" is a wish, a drawn bulb the light) is run.
 *
 * <p>The user is writing on paper, the phone somewhere beside them, so none of this needs the
 * app's window: the NeoPen app's nudge ({@link NeoPen.Receiver}) is enough. The computer gets a
 * picture of the paper around the tap (what the pen wrote, what the document has there, the
 * printed page) with a ring where the tap was, and the whole page; extension actions run by
 * {@link ExtensionCalls#runHere}. What goes onto the document waits for the window ({@link #out}),
 * as the pen's writing does. The answer is felt: one buzz when it was done, two short ones when
 * not (no notifications: the pen is not to show any), and the pen's LED lights up as soon as the
 * tap is noticed ({@link #light}); what came of it is said in the app, now
 * or when it is opened next.
 *
 * <p>The dots of a double tap ({@link NeoPenTap}) are not writing and stay off the document,
 * unless nothing came of them: then they may have been an ä after all, and go where they were
 * written. {@link NeoPen} therefore only places strokes {@link #scan} has decided on.
 *
 * <p>State, per device: {@code files/neopen_taps.json}. A tap that could not reach the computer is
 * tried again for a day; an action is started once at most.
 */
final class NeoPenMagic {
    private static final String TAG = "InksidePen";
    /** How far from writing or print a tap still means it (mm). */
    private static final float REACH_MM = 5f;
    private static final float PT = NeoPenMap.PT_PER_MM;
    private static final int PAGE_LONG_EDGE = 1800, CROP_LONG_EDGE = 1400;
    /** Longest the nudge's broadcast is kept open for the work it started (Android allows 60 s). */
    private static final long HOLD_BROADCAST_MS = 45_000L;
    private static final long KEEP_TRYING_MS = 24 * 60 * 60_000L;
    /** An action that only makes sense right away is not run for a tap older than this. */
    private static final long NOW_MS = 2 * 60_000L;
    private static final int KEEP_TAPS = 300;
    /** Tries in a row while the phone's network comes up again (it slept), before {@link #later}. */
    private static final int QUICK_TRIES = 3;
    private static final long QUICK_MS = 3_000L;
    /** Longest an action may take, a sign-in the user is asked for included ({@link SignInRequests#WAIT_MS}). */
    private static final long ACTION_MS = SignInRequests.WAIT_MS + 60_000L;
    /** Ink files larger than this are not parsed beside the app's own copy. */
    private static final long MAX_SLICE = 24L << 20;

    private static NeoPenMagic one;

    static synchronized NeoPenMagic get(Context ctx) {
        if (one == null) one = new NeoPenMagic(ctx.getApplicationContext());
        return one;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "neopen-magic"));
    /** One after the other, so that the answer never comes before "seen". */
    private final ExecutorService lights = Executors.newSingleThreadExecutor(r -> new Thread(r, "neopen-light"));
    /** Held for a moment only (the UI thread takes it too); {@link #scanning} while the NeoPen app is asked. */
    private final Object lock = new Object(), scanning = new Object();
    private JSONObject state;
    /** The newest stroke seen, and since when it is the newest (this device's clock). */
    private long tailSeq = -1, tailSince;

    private NeoPenMagic(Context app) {
        this.app = app;
        ExtensionCalls.init(app);
    }

    // ---- State ------------------------------------------------------------------------------------

    private static JSONObject read(File f) {
        try {
            if (f.isFile()) return new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "unreadable: " + f.getName(), e);
        }
        return new JSONObject();
    }

    private File file() {
        return new File(app.getFilesDir(), "neopen_taps.json");
    }

    /** Under {@link #lock}. */
    private JSONObject state() throws Exception {
        if (state == null) {
            state = read(file());
            for (String k : new String[]{"taps", "jobs", "out", "signin"}) if (state.optJSONArray(k) == null) state.put(k, new JSONArray());
        }
        return state;
    }

    /** Under {@link #lock}. */
    private void save() {
        try {
            File tmp = new File(file().getPath() + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(state().toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file())) throw new java.io.IOException("rename failed");
        } catch (Exception e) {
            Log.w(TAG, "taps not saved", e);
        }
    }

    private SharedPreferences prefs() {
        return app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Whether a double tap can do anything: the extension is on, a computer is linked, AI is not switched off. */
    private boolean on() {
        if (!prefs().getBoolean(MainActivity.PREF_AI_FEATURES, true)) return false;
        PairedHosts.Host h = PairedHosts.remote(app);
        return h != null && !h.url().isEmpty() && new ExtensionStore(app).get(NeoPen.EXTENSION) != null;
    }

    private JSONObject call(String method, String arg) throws Exception {
        ExtensionStore.Ext e = new ExtensionStore(app).get(NeoPen.EXTENSION);
        return NeoPen.call(app, e != null && !e.apps.isEmpty() ? e.apps.get(0) : NeoPen.DEFAULT_APP, method, arg);
    }

    // ---- Which strokes are taps -------------------------------------------------------------------

    static final class Decided {
        /** Strokes up to here can be put on their pages, but for {@link #taps}. */
        long upTo;
        final Set<Long> taps = new HashSet<>();
        /** There are dots at the end that may become a double tap: ask again in a moment. */
        boolean held;
    }

    /** Looks at what the pen wrote since last time. Background; the taps found wait for {@link #work}. */
    Decided scan() throws Exception {
        synchronized (scanning) {
            long before;
            synchronized (lock) {
                before = state().optLong("cursor", -1);
            }
            JSONObject pen = read(new File(app.getFilesDir(), "neopen.json"));
            JSONObject cal = pen.optJSONObject("cal");
            JSONArray slots = pen.optJSONArray("slots");
            // From before there were taps: from where the writing on the pages ends.
            long cursor = before >= 0 ? before : pen.optLong("cursor", -1);
            JSONObject part = call("since", String.valueOf(Math.max(0, cursor)));
            long last = part.optLong("last", 0);
            JSONArray fresh = new JSONArray();
            // The first time, or the app's writing was cleared and counts from 1 again.
            boolean anew = cursor < 0 || last < cursor;
            if (anew) {
                cursor = last;
            } else {
                for (int i = 0; i < 40; i++) {
                    JSONArray a = part.optJSONArray("strokes");
                    for (int j = 0; a != null && j < a.length(); j++) fresh.put(a.getJSONObject(j));
                    long next = part.optLong("next", -1);
                    if (next < 0) break;
                    part = call("since", String.valueOf(next));
                }
            }
            boolean on = on();
            synchronized (lock) {
                return decide(state(), fresh, before, cursor, anew, cal, slots, on);
            }
        }
    }

    /** Under {@link #lock}: {@code fresh} are the strokes after {@code cursor}. */
    private Decided decide(JSONObject s, JSONArray fresh, long before, long cursor, boolean anew, JSONObject cal, JSONArray slots,
                           boolean on) throws Exception {
        if (anew) {
            s.put("taps", new JSONArray());
            s.remove("page");
        }
        Decided d = new Decided();
        long tail = fresh.length() > 0 ? fresh.getJSONObject(fresh.length() - 1).optLong("seq", 0) : cursor;
        long now = SystemClock.elapsedRealtime();
        if (tail != tailSeq) {
            tailSeq = tail;
            tailSince = now;
        }
        if (cal == null || !cal.optBoolean("done", false) || slots == null || !on) {
            // Not lined up yet (the first tap does that), or nobody to ask: all of it is writing.
            cursor = tail;
            if (fresh.length() > 0) {
                s.put("start", fresh.getJSONObject(fresh.length() - 1).optLong("s", 0));
                s.put("page", fresh.getJSONObject(fresh.length() - 1).optString("pg", ""));
            }
        } else {
            NeoPenTap.Scan r = NeoPenTap.scan(fresh, cursor, s.optLong("start", 0),
                    s.has("page") ? s.optString("page") : null, now - tailSince >= NeoPenTap.QUIET_MS);
            cursor = r.upTo;
            d.held = r.held;
            s.put("start", r.lastStart);
            if (r.lastPage != null) s.put("page", r.lastPage);
            for (NeoPenTap.Tap t : r.taps) take(s, t, cal, slots);
        }
        if (cursor != before) {
            s.put("cursor", cursor);
            save();
        }
        d.upTo = cursor;
        JSONArray taps = s.getJSONArray("taps");
        for (int i = 0; i < taps.length(); i++) d.taps.add(taps.getJSONObject(i).optLong("seq"));
        return d;
    }

    /** A double tap: on a page of a NeoPen document it becomes a job, on other paper it is nothing. */
    private void take(JSONObject s, NeoPenTap.Tap t, JSONObject cal, JSONArray slots) throws Exception {
        int dot = t.page.lastIndexOf('.');
        if (dot <= 0 || !t.page.substring(0, dot).equals(cal.optString("note"))) return;
        int k;
        try {
            k = (int) (Long.parseLong(t.page.substring(dot + 1)) - 1 - cal.optInt("pageOffset", 0));
        } catch (NumberFormatException e) {
            return;
        }
        if (k < 0 || k >= NeoPenMap.PATTERNS || NeoPenMap.Place.of(slots.optJSONObject(k)) == null) return;
        JSONArray taps = s.getJSONArray("taps"), dots = new JSONArray();
        for (JSONObject d : t.dots) {
            taps.put(new JSONObject().put("seq", d.optLong("seq")).put("pg", t.page).put("p", d.optJSONArray("p").toString()));
            dots.put(d);
        }
        while (taps.length() > KEEP_TAPS) taps.remove(0);
        s.getJSONArray("jobs").put(new JSONObject().put("id", dots.getJSONObject(0).optLong("seq")).put("pg", t.page)
                .put("place", slots.getJSONObject(k)).put("x", t.x - cal.optDouble("dx", 0)).put("y", t.y - cal.optDouble("dy", 0))
                .put("at", System.currentTimeMillis()).put("penAt", t.at).put("dots", dots));
        Log.i(TAG, "double tap on " + t.page);
        light("seen");
    }

    // ---- Doing it -----------------------------------------------------------------------------------

    /** Works off the taps found, one after the other; {@code done} runs (any thread) when none is left. */
    void work(Runnable done) {
        worker.execute(() -> {
            KeepRunning.Hold hold = null;
            try {
                for (JSONObject job; (job = next()) != null; ) {
                    // Reading it, an answer and the action can take minutes, the screen may be off.
                    if (hold == null) hold = KeepRunning.hold(app);
                    try {
                        run(job);
                    } catch (Throwable e) {
                        Log.w(TAG, "double tap failed", e);
                        finish(job, false, "Pen: " + (e.getMessage() != null ? e.getMessage() : e.toString()), false);
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "double taps", e);
            } finally {
                if (hold != null) hold.release();
                if (done != null) done.run();
            }
        });
    }

    private JSONObject next() throws Exception {
        synchronized (lock) {
            JSONArray jobs = state().getJSONArray("jobs");
            long soonest = Long.MAX_VALUE;
            for (int i = 0; i < jobs.length(); i++) {
                JSONObject j = jobs.getJSONObject(i);
                if (System.currentTimeMillis() >= j.optLong("next", 0)) return j;
                soonest = Math.min(soonest, j.optLong("next", 0));
            }
            if (jobs.length() > 0) later(Math.max(0, soonest - System.currentTimeMillis()) + 500);
            return null;
        }
    }

    /** The job is over: {@code dots} puts its dots on the page as writing after all. */
    private void finish(JSONObject job, boolean ok, String say, boolean dots) {
        synchronized (lock) {
            try {
                drop(job);
                if (dots) state().getJSONArray("out").put(new JSONObject().put("dots", job.getJSONArray("dots")));
            } catch (Exception ignored) {
            }
            save();
        }
        Log.i(TAG, (ok ? "over: " : "over, not done: ") + say);
        feel(ok);
        tell(say, !ok);
    }

    /** Under {@link #lock}. */
    private void drop(JSONObject job) throws Exception {
        JSONArray jobs = state().getJSONArray("jobs");
        for (int i = jobs.length() - 1; i >= 0; i--) if (jobs.getJSONObject(i).optLong("id") == job.optLong("id")) jobs.remove(i);
    }

    private void run(JSONObject job) throws Exception {
        NeoPenMap.Place place = NeoPenMap.Place.of(job.getJSONObject("place"));
        if (place == null) throw new Exception("the document is gone");
        // On the document's page, in page units.
        float x = (float) (job.getDouble("x") * PT - place.ox) * place.fit, y = (float) (job.getDouble("y") * PT - place.oy) * place.fit;
        Picture pic = picture(app, place, penStrokes(job.getString("pg"), place), x, y,
                prefs().getBoolean(MainActivity.PREF_AGENT_SEES_PAGES, true));
        if (pic == null) {
            finish(job, false, "Pen: there is nothing where you double-tapped", true);
            return;
        }
        fx(place, pic.line, true, false);
        boolean found = false;
        try {
            JSONObject r = job.optJSONObject("pick"); // a test says what was read
            for (int i = 1; r == null; i++) {
                r = ask(job, pic, i >= QUICK_TRIES);
                if (r == null) {
                    if (i >= QUICK_TRIES) return; // tried again later
                    Thread.sleep(QUICK_MS);
                }
            }
            found = act(job, place, pic, r);
        } finally {
            fx(place, pic.line, false, found);
        }
    }

    /** What the computer makes of the picture; null when it could not be reached (the job stays, {@code last}: for {@link #later}). */
    private JSONObject ask(JSONObject job, Picture pic, boolean last) throws Exception {
        PairedHosts.Host h = PairedHosts.remote(app);
        if (h == null) throw new Exception("no computer is linked");
        ExtensionStore store = new ExtensionStore(app);
        JSONObject block = new JSONObject().put("id", "tap").put("image", pic.around).put("tap", true);
        if (pic.page != null) block.put("page", pic.page);
        JSONObject body = new JSONObject().put("blocks", new JSONArray().put(block)).put("mode", "auto")
                .put("extensions", ExtensionCalls.offer(app, store));
        BridgeClient bridge = new BridgeClient(h.url());
        bridge.setToken(h.token);
        bridge.deviceId = store.deviceId();
        JSONObject[] reply = {null};
        String[] error = {null};
        CountDownLatch wait = new CountDownLatch(1);
        try {
            bridge.evaluateInk(body, new BridgeClient.Callback<JSONObject>() {
                @Override
                public void onSuccess(JSONObject o) {
                    reply[0] = o;
                    wait.countDown();
                }

                @Override
                public void onError(String message) {
                    error[0] = message == null ? "no reply" : message;
                    wait.countDown();
                }
            });
            if (!wait.await(150, TimeUnit.SECONDS)) error[0] = "no reply";
        } finally {
            bridge.shutdown();
        }
        JSONArray blocks = reply[0] != null ? reply[0].optJSONArray("blocks") : null;
        JSONObject r = blocks != null ? blocks.optJSONObject(0) : null;
        String unread = r != null ? r.optString("translateError", "") : "";
        if (r != null && unread.isEmpty()) return r;
        String why = error[0] != null ? error[0] : unread.isEmpty() ? "no reply" : unread;
        Log.i(TAG, "computer: " + why);
        if (!last) return null;
        if (front() != null || System.currentTimeMillis() - job.optLong("at") > KEEP_TRYING_MS) {
            throw new Exception("the computer did not answer (" + firstLine(why) + ")");
        }
        // The phone lay there with its screen off and had no network, say: again in a while.
        synchronized (lock) {
            int tries = job.optInt("tries", 0) + 1;
            long pause = Math.min(tries, 10) * 30_000L;
            job.put("tries", tries).put("next", System.currentTimeMillis() + pause);
            save();
        }
        return null;
    }

    /** Wakes the phone (and the app, frozen by then) to try the jobs that wait. */
    private void later(long ms) {
        try {
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(app, 0,
                    new android.content.Intent(app, Wake.class), android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            app.getSystemService(android.app.AlarmManager.class).setExactAndAllowWhileIdle(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms, pi);
        } catch (RuntimeException e) {
            Log.i(TAG, "no alarm: " + e);
            main.postDelayed(() -> work(null), ms);
        }
    }

    /**
     * The alarm of {@link #later}; also after a restart of the phone. Not exported, so only the app
     * and root reach it: for tests (docs/testing.md) root can have an action run, or a place of a
     * printout tapped, just as a double tap does.
     */
    public static final class Wake extends android.content.BroadcastReceiver {
        @Override
        public void onReceive(Context context, android.content.Intent intent) {
            PendingResult hold = goAsync();
            String ext = intent.getStringExtra("ext"), page = intent.getStringExtra("pg");
            if (ext != null || page != null) {
                get(context).test(ext, intent, page);
            }
            get(context).nudged(hold::finish);
        }
    }

    private boolean act(JSONObject job, NeoPenMap.Place place, Picture pic, JSONObject r) throws Exception {
        String kind = r.optString("kind", "none");
        if ("ext".equals(kind)) return runExtension(job, place, pic, r);
        if ("calc".equals(kind)) {
            String error = r.optString("error", "").trim();
            String value = r.optString("inline", "").trim();
            if (value.isEmpty()) value = r.optString("value", "").trim();
            if (!error.isEmpty() || value.isEmpty()) {
                finish(job, false, "Pen: " + (error.isEmpty() ? "no value to show" : firstLine(error)), false);
                return false;
            }
            String lead = r.optString("lead", "");
            if (lead.trim().isEmpty()) lead = "= ";
            write(place, pic.line, lead + value);
            finish(job, true, (r.optString("reading", "").trim().replaceAll("\\s*=\\s*$", "") + " " + lead + value).trim(), false);
            return true;
        }
        String why = r.optString("note", "").trim();
        finish(job, false, why.isEmpty() ? "Pen: nothing to do there" : firstLine(why), true);
        return false;
    }

    private boolean runExtension(JSONObject job, NeoPenMap.Place place, Picture pic, JSONObject r) throws Exception {
        String ext = r.optString("extension", ""), action = r.optString("action", "");
        if (System.currentTimeMillis() - job.optLong("penAt") > NOW_MS
                && ExtensionCalls.onlyNow(new ExtensionStore(app).get(ext), action)) {
            finish(job, false, "Pen: too late for what you double-tapped (" + r.optString("reading", action) + ")", false);
            return false;
        }
        // A yes/no question's answer (the host's ask.mjs), before it is spoken.
        JSONObject given = r.optJSONObject("args");
        String verdict = given != null ? given.optString("verdict", "") : "";
        if ("yes".equals(verdict) || "no".equals(verdict)) light(verdict);
        // Off the list before it starts: whatever happens to the app now, a wish is not made twice.
        synchronized (lock) {
            drop(job);
            save();
        }
        JSONObject args = r.optJSONObject("args") != null ? r.optJSONObject("args") : new JSONObject();
        boolean[] ok = {false}, signin = {false};
        String[] say = {"no answer"};
        String[] text = {""};
        CountDownLatch wait = new CountDownLatch(1);
        ExtensionRuntime.onPaper = place.doc;
        main.post(() -> ExtensionCalls.runMagic(app, ext, action, args,
                (good, message, data) -> {
                    ok[0] = good;
                    signin[0] = !good && data != null && data.optBoolean("signin", false);
                    say[0] = message == null || message.trim().isEmpty() ? (good ? "Done" : "That did not work") : message;
                    text[0] = good && data != null ? data.optString("write", "").trim() : "";
                    wait.countDown();
                }));
        boolean answered;
        try {
            answered = wait.await(ACTION_MS, TimeUnit.MILLISECONDS);
        } finally {
            ExtensionRuntime.onPaper = null;
        }
        Log.i(TAG, ext + "." + action + ": " + (answered ? (ok[0] ? "done" : "failed") + ": " + firstLine(say[0]) : "no answer"));
        if (answered && signin[0]) keepForSignIn(ext, action, args, place, pic.line);
        if (answered && !text[0].isEmpty()) write(place, pic.line, text[0]);
        finish(job, answered && ok[0], firstLine(say[0]), false);
        return answered && ok[0];
    }

    // ---- Actions that wait for a sign-in ----------------------------------------------------------

    /**
     * Only the user can sign in (a fingerprint, a login page), and they are not at the phone: the
     * action is kept for a day and runs once they have; a notification leads there.
     */
    private void keepForSignIn(String ext, String action, JSONObject args, NeoPenMap.Place place, RectF line) {
        ExtensionStore.Ext e = new ExtensionStore(app).get(ext);
        if (e == null || e.signinUrl == null || action.equals(e.signinAction) || ExtensionCalls.onlyNow(e, action)) return;
        synchronized (lock) {
            try {
                RectF w = world(place, line);
                state().getJSONArray("signin").put(new JSONObject().put("ext", ext).put("action", action).put("args", args)
                        .put("at", System.currentTimeMillis()).put("doc", place.doc).put("pageWidth", place.pw)
                        .put("l", w.left).put("t", w.top).put("r", w.right).put("b", w.bottom));
            } catch (Exception ex) {
                return;
            }
            save();
        }
        main.post(() -> SignInRequests.leaveNotice(app, e, KEEP_TRYING_MS));
    }

    /** Whether an action of {@code ext} waits for its sign-in. */
    boolean waitsForSignIn(String ext) {
        synchronized (lock) {
            try {
                JSONArray a = state().getJSONArray("signin");
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (ext.equals(o.optString("ext")) && System.currentTimeMillis() - o.optLong("at") < KEEP_TRYING_MS) return true;
                }
            } catch (Exception ignored) {
            }
            return false;
        }
    }

    /** The user signed in to {@code ext}: what waited for it runs, each once. Main thread. */
    void signedIn(String ext) {
        List<JSONObject> run = new ArrayList<>();
        synchronized (lock) {
            try {
                JSONArray a = state().getJSONArray("signin");
                for (int i = a.length() - 1; i >= 0; i--) {
                    JSONObject o = a.getJSONObject(i);
                    boolean old = System.currentTimeMillis() - o.optLong("at") >= KEEP_TRYING_MS;
                    if (!old && !ext.equals(o.optString("ext"))) continue;
                    a.remove(i);
                    if (!old) run.add(0, o);
                }
            } catch (Exception e) {
                return;
            }
            if (run.isEmpty()) return;
            save();
        }
        for (JSONObject o : run) {
            ExtensionCalls.runHere(app, ext, o.optString("action"), o.optJSONObject("args"), (ok, message, data) -> {
                String text = ok && data != null ? data.optString("write", "").trim() : "";
                if (!text.isEmpty()) {
                    synchronized (lock) {
                        try {
                            JSONObject w = new JSONObject(o.toString());
                            for (String k : new String[]{"ext", "action", "args", "at"}) w.remove(k);
                            state().getJSONArray("out").put(w.put("text", text));
                        } catch (Exception ignored) {
                        }
                        save();
                    }
                }
                feel(ok);
                tell(firstLine(message == null || message.trim().isEmpty() ? (ok ? "Done" : "That did not work") : message), !ok);
            });
        }
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    // ---- The user's side ----------------------------------------------------------------------------

    /** The app's window, or null. */
    private static MainActivity window() {
        Extensions e = ExtensionCalls.live();
        return e != null ? e.app() : null;
    }

    /** The app's window when it is the one in front. */
    private static MainActivity front() {
        MainActivity a = window();
        return a != null && a.hasWindowFocus() ? a : null;
    }

    /** One buzz: done. Two short ones: not. */
    private void feel(boolean ok) {
        try {
            Vibrator v = app.getSystemService(Vibrator.class);
            if (v == null || !v.hasVibrator()) return;
            VibrationEffect e = ok ? VibrationEffect.createOneShot(90, VibrationEffect.DEFAULT_AMPLITUDE)
                    : VibrationEffect.createWaveform(new long[]{0, 45, 110, 45}, -1);
            // As a notification's: any other kind Android keeps still while the app is not in front.
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION));
            } else {
                v.vibrate(e, new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION).build());
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * The pen's LED ({@code light} of the NeoPen app): {@code seen} for every double tap as soon as it
     * is noticed, {@code yes} (green) or {@code no} (red) for the answer to such a question. Never holds anything
     * up: a NeoPen app without it, or no pen in reach, is nothing to speak of.
     */
    private void light(String signal) {
        lights.execute(() -> {
            try {
                Log.i(TAG, "light " + signal + ": " + (call("light", signal).optBoolean("light", false) ? "on" : "no pen"));
            } catch (Throwable e) {
                Log.i(TAG, "light " + signal + ": " + e);
            }
        });
    }

    /** Says it in the app when it is in front, else when it next is ({@link #shown}). */
    private void tell(String say, boolean failed) {
        main.post(() -> {
            MainActivity a = front();
            if (a != null) a.snackbar(say, failed);
            else {
                synchronized (lock) {
                    try {
                        state().put("say", say);
                    } catch (Exception ignored) {
                    }
                    save();
                }
            }
            MainActivity w = window();
            if (w != null) w.neoPen.pull(); // what is to go on the page
        });
    }

    /** The app came to the front: what the last tap came to while it was not; taps that wait are tried now. Main thread. */
    void shown(MainActivity a) {
        String say;
        synchronized (lock) {
            try {
                JSONArray jobs = state().getJSONArray("jobs");
                for (int i = 0; i < jobs.length(); i++) jobs.getJSONObject(i).remove("next");
                say = state().optString("say", "");
                if (say.isEmpty()) return;
                state().remove("say");
            } catch (Exception e) {
                return;
            }
            save();
        }
        a.snackbar(say, true);
    }

    private void fx(NeoPenMap.Place place, RectF line, boolean start, boolean found) {
        main.post(() -> {
            MainActivity a = window();
            if (a == null || a.canvas == null || !place.doc.equals(a.canvas.getDocumentPath())) return;
            if (start) a.canvas.startMagicFx(world(place, line));
            else a.canvas.endMagicFx(found);
        });
    }

    private static RectF world(NeoPenMap.Place place, RectF onPage) {
        RectF r = new RectF(onPage);
        r.offset(0, place.page * (place.ph + NeoPenMap.PAGE_GAP));
        return r;
    }

    // ---- What goes on the document ------------------------------------------------------------------

    private void write(NeoPenMap.Place place, RectF line, String text) throws Exception {
        RectF w = world(place, line);
        synchronized (lock) {
            state().getJSONArray("out").put(new JSONObject().put("doc", place.doc).put("text", text).put("pageWidth", place.pw)
                    .put("l", w.left).put("t", w.top).put("r", w.right).put("b", w.bottom));
            save();
        }
    }

    /** What waits to go on documents: {@code {dots: […]}} or {@code {doc, text, l, t, r, b, pageWidth}}. */
    List<JSONObject> out() {
        List<JSONObject> list = new ArrayList<>();
        synchronized (lock) {
            try {
                JSONArray a = state().getJSONArray("out");
                for (int i = 0; i < a.length(); i++) list.add(a.getJSONObject(i));
            } catch (Exception ignored) {
            }
        }
        return list;
    }

    /** The first {@code n} of {@link #out} are on their pages. */
    void outDone(int n) {
        if (n <= 0) return;
        synchronized (lock) {
            try {
                JSONArray a = state().getJSONArray("out");
                for (int i = 0; i < n && a.length() > 0; i++) a.remove(0);
            } catch (Exception ignored) {
            }
            save();
        }
    }

    /** See {@link Wake}. The action's outcome is in the log only: it belongs to no document. */
    private void test(String ext, android.content.Intent i, String page) {
        try {
            if (page != null) {
                JSONObject pen = read(new File(app.getFilesDir(), "neopen.json"));
                JSONObject job = new JSONObject().put("id", -System.currentTimeMillis()).put("pg", page)
                        .put("x", Double.parseDouble(i.getStringExtra("x"))).put("y", Double.parseDouble(i.getStringExtra("y")))
                        .put("at", System.currentTimeMillis()).put("penAt", System.currentTimeMillis()).put("dots", new JSONArray());
                int k = (int) (Long.parseLong(page.substring(page.lastIndexOf('.') + 1)) - 1 - pen.getJSONObject("cal").optInt("pageOffset", 0));
                if (ext != null) {
                    String a = i.getStringExtra("args");
                    job.put("pick", new JSONObject().put("kind", "ext").put("extension", ext).put("action", i.getStringExtra("action"))
                            .put("args", a == null ? new JSONObject() : new JSONObject(a)));
                }
                job.put("place", pen.getJSONArray("slots").getJSONObject(k));
                synchronized (lock) {
                    state().getJSONArray("jobs").put(job);
                    light("seen");
                    save();
                }
                return;
            }
            String action = i.getStringExtra("action"), args = i.getStringExtra("args");
            long t0 = SystemClock.elapsedRealtime();
            ExtensionCalls.runHere(app, ext, action, args == null ? new JSONObject() : new JSONObject(args), (ok, message, data) ->
                    Log.i(TAG, "test " + ext + "." + action + " " + (ok ? "done" : "FAILED") + " in " + (SystemClock.elapsedRealtime() - t0)
                            + " ms: " + message + (data != null ? " " + data.toString().substring(0, Math.min(300, data.toString().length())) : "")));
        } catch (Exception e) {
            Log.w(TAG, "test", e);
        }
    }

    // ---- The picture --------------------------------------------------------------------------------

    static final class Picture {
        /** The paper around the tap (PNG) and the whole page (JPEG; null when the computer may not see pages), base64. */
        String around, page;
        /** The line of writing tapped on, on the page. */
        RectF line;
    }

    /** All the pen wrote on that sheet of paper but the dots of taps, on the document's page. */
    private List<float[]> penStrokes(String page, NeoPenMap.Place place) throws Exception {
        Set<String> taps = new HashSet<>();
        double dx, dy;
        synchronized (lock) {
            JSONArray a = state().getJSONArray("taps");
            for (int i = 0; i < a.length(); i++) taps.add(a.getJSONObject(i).optString("p"));
            JSONObject cal = read(new File(app.getFilesDir(), "neopen.json")).optJSONObject("cal");
            dx = cal != null ? cal.optDouble("dx", 0) : 0;
            dy = cal != null ? cal.optDouble("dy", 0) : 0;
        }
        List<float[]> out = new ArrayList<>();
        JSONArray pages = call("pages", null).optJSONArray("pages");
        int index = -1;
        for (int i = 0; pages != null && i < pages.length(); i++) {
            if (page.equals(pages.getJSONObject(i).optString("page"))) index = pages.getJSONObject(i).optInt("index", i);
        }
        for (int from = 0, i = 0; index >= 0 && from >= 0 && i < 40; i++) {
            JSONObject part = call("page", index + ":" + from);
            // The pen went to another page meanwhile: they are numbered anew.
            if (!page.equals(part.optString("page"))) break;
            JSONArray strokes = part.optJSONArray("strokes");
            for (int j = 0; strokes != null && j < strokes.length(); j++) {
                JSONArray pts = strokes.getJSONArray(j);
                if (taps.contains(pts.toString())) continue;
                float[] xy = new float[pts.length() * 2];
                for (int k = 0; k < pts.length(); k++) {
                    JSONArray p = pts.getJSONArray(k);
                    xy[2 * k] = (float) ((p.getDouble(0) - dx) * PT - place.ox) * place.fit;
                    xy[2 * k + 1] = (float) ((p.getDouble(1) - dy) * PT - place.oy) * place.fit;
                }
                if (xy.length > 0) out.add(xy);
            }
            from = part.optInt("next", -1);
        }
        return out;
    }

    /** The ink the document has on that page (it was on the printout, or came from the pen), from its saved file. */
    private static List<float[]> savedInk(JSONObject slice, NeoPenMap.Place place) {
        List<float[]> out = new ArrayList<>();
        JSONArray strokes = slice != null ? slice.optJSONArray("strokes") : null;
        float top = place.page * (place.ph + NeoPenMap.PAGE_GAP);
        for (int i = 0; strokes != null && i < strokes.length(); i++) {
            JSONObject o = strokes.optJSONObject(i);
            if (o == null) continue;
            String brush = o.optString("brush", "");
            if ("highlighter".equals(brush) || "tape".equals(brush)) continue;
            float[] xy;
            String packed = o.optString("packed", "");
            JSONArray samples = packed.isEmpty() ? o.optJSONArray("samples") : null;
            if (!packed.isEmpty()) {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(Base64.decode(packed, Base64.NO_WRAP)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                xy = new float[b.remaining() / 12 * 2];
                for (int k = 0; k + 1 < xy.length; k += 2) {
                    xy[k] = b.getFloat();
                    xy[k + 1] = b.getFloat() - top;
                    b.getFloat();
                }
            } else {
                xy = new float[samples == null ? 0 : samples.length() * 2];
                for (int k = 0; k + 1 < xy.length; k += 2) {
                    JSONArray p = samples.optJSONArray(k / 2);
                    xy[k] = p == null ? 0 : (float) p.optDouble(0);
                    xy[k + 1] = p == null ? 0 : (float) p.optDouble(1) - top;
                }
            }
            if (xy.length > 0 && xy[1] > -NeoPenMap.PAGE_GAP / 2 && xy[1] < place.ph + NeoPenMap.PAGE_GAP / 2) out.add(xy);
        }
        return out;
    }

    /** The document's own page (print) as large as {@code pw × ph} by {@code scale}; null when there is none. */
    private static Bitmap print(File pdf, int page, float pw, float ph, float scale) {
        if (!pdf.isFile() || page < 0) return null;
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer r = new PdfRenderer(fd)) {
            if (page >= r.getPageCount()) return null;
            try (PdfRenderer.Page pg = r.openPage(page)) {
                Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(pw * scale)), Math.max(1, Math.round(ph * scale)), Bitmap.Config.ARGB_8888);
                b.eraseColor(0xFFFFFFFF); // theme-ok: paper of the picture for the computer
                Matrix m = new Matrix();
                m.setScale(b.getWidth() / (float) pg.getWidth(), b.getHeight() / (float) pg.getHeight());
                pg.render(b, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return b;
            }
        } catch (Exception e) {
            Log.i(TAG, "no print: " + e);
            return null;
        }
    }

    /**
     * The extent of the printed line at {@code (x, y)}, all in pixels of {@code b}: grown to both
     * sides while there is print within {@code gap}, {@code half} up and down.
     */
    private static RectF printedLine(Bitmap b, float x, float y, float half, float gap) {
        float left = x, right = x;
        for (float px = x; px >= 0 && left - px <= gap; px--) if (marked(b, px, y, 0.5f, half)) left = px;
        for (float px = x; px < b.getWidth() && px - right <= gap; px++) if (marked(b, px, y, 0.5f, half)) right = px;
        return new RectF(left, y - half, right, y + half);
    }

    private static boolean marked(Bitmap b, float x, float y, float reach) {
        return marked(b, x, y, reach, reach);
    }

    private static boolean marked(Bitmap b, float x, float y, float reachX, float reachY) {
        for (int py = Math.max(0, (int) (y - reachY)); py < Math.min(b.getHeight(), y + reachY); py++) {
            for (int px = Math.max(0, (int) (x - reachX)); px < Math.min(b.getWidth(), x + reachX); px++) {
                int c = b.getPixel(px, py);
                if (((c >> 16) & 0xFF) + ((c >> 8) & 0xFF) + (c & 0xFF) < 560) return true;
            }
        }
        return false;
    }

    /**
     * What is on the paper around {@code (x, y)} of the page: {@code pen} (what the smartpen wrote
     * there), the document's saved ink and, where the computer may see pages, its print.
     * Null when there is nothing at the tap.
     */
    static Picture picture(Context ctx, NeoPenMap.Place place, List<float[]> pen, float x, float y, boolean seesPages) {
        File profile = Profiles.filesDir(ctx, Profiles.LOCAL);
        JSONObject slice = DocumentStateStore.readSaved(profile, place.doc, MAX_SLICE);
        List<float[]> ink = new ArrayList<>(pen);
        ink.addAll(savedInk(slice, place));
        float full = PAGE_LONG_EDGE / Math.max(place.pw, place.ph);
        Bitmap print = seesPages ? print(new File(Profiles.localWorkspaceRoot(ctx), place.doc),
                place.page - (slice != null ? slice.optInt("blankPrefix", 0) : 0), place.pw, place.ph, full) : null;
        List<float[]> boxes = new ArrayList<>();
        for (float[] s : ink) {
            float[] b = {s[0], s[1], s[0], s[1]};
            for (int i = 2; i + 1 < s.length; i += 2) {
                b[0] = Math.min(b[0], s[i]);
                b[1] = Math.min(b[1], s[i + 1]);
                b[2] = Math.max(b[2], s[i]);
                b[3] = Math.max(b[3], s[i + 1]);
            }
            boxes.add(b);
        }
        float reach = REACH_MM * PT * place.fit;
        float[] block = NeoPenTap.block(boxes, x, y, reach, 10 * PT, 5 * PT);
        float[] line = NeoPenTap.line(boxes, x, y, reach, 12 * PT, 7 * PT);
        if (block == null && (print == null || !marked(print, x * full, y * full, reach * full))) {
            if (print != null) print.recycle();
            return null;
        }
        Picture out = new Picture();
        if (line != null) {
            out.line = new RectF(line[0], line[1], line[2], line[3]);
        } else {
            RectF l = printedLine(print, x * full, y * full, 2.5f * PT * full, 6 * PT * full);
            out.line = new RectF(l.left / full, l.top / full, l.right / full, l.bottom / full);
        }
        // Around the tap: all that hangs together with it, and enough beside it to see what it is.
        RectF around = new RectF(x - 45 * PT, y - 14 * PT, x + 45 * PT, y + 14 * PT);
        if (block != null) around.union(new RectF(block[0] - 5 * PT, block[1] - 5 * PT, block[2] + 5 * PT, block[3] + 5 * PT));
        if (!around.intersect(0, 0, place.pw, place.ph)) {
            if (print != null) print.recycle();
            return null;
        }
        float scale = Math.min(4f, CROP_LONG_EDGE / Math.max(around.width(), around.height()));
        out.around = draw(around, scale, print, full, ink, x, y, Bitmap.CompressFormat.PNG);
        if (seesPages) out.page = draw(new RectF(0, 0, place.pw, place.ph), full, print, full, ink, x, y, Bitmap.CompressFormat.JPEG);
        if (print != null) print.recycle();
        return out;
    }

    private static String draw(RectF part, float scale, Bitmap print, float printScale, List<float[]> ink, float x, float y,
                               Bitmap.CompressFormat as) {
        Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(part.width() * scale)), Math.max(1, Math.round(part.height() * scale)),
                Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(0xFFFFFFFF); // theme-ok: paper of the picture for the computer
        c.scale(scale, scale);
        c.translate(-part.left, -part.top);
        if (print != null) {
            c.save();
            c.scale(1 / printScale, 1 / printScale);
            c.drawBitmap(print, 0, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
            c.restore();
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(0xFF1E3A8A); // theme-ok: ink of the picture for the computer
        p.setStrokeWidth(1.5f);
        Path path = new Path();
        for (float[] s : ink) {
            path.reset();
            path.moveTo(s[0], s[1]);
            if (s.length < 4) path.lineTo(s[0] + 0.1f, s[1]);
            for (int i = 2; i + 1 < s.length; i += 2) path.lineTo(s[i], s[i + 1]);
            c.drawPath(path, p);
        }
        p.setColor(0xB3F97316); // theme-ok: the ring in the picture for the computer
        p.setStrokeWidth(1.6f);
        c.drawCircle(x, y, 5.5f * PT, p);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(as, 85, out);
        b.recycle();
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    // ---- The nudge ----------------------------------------------------------------------------------

    /**
     * The pen wrote and the app is not in front: looks for taps and works them off with no window
     * needed. {@code done} runs when that is over, or after {@link #HOLD_BROADCAST_MS}.
     */
    void nudged(Runnable done) {
        boolean[] over = {false};
        Runnable end = () -> main.post(() -> {
            if (over[0]) return;
            over[0] = true;
            done.run();
        });
        main.postDelayed(end, HOLD_BROADCAST_MS);
        // Awake while it looks (a double tap is one only after a moment of quiet); work() then holds its own.
        PowerManager.WakeLock wake = app.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inkside:neopen");
        wake.acquire(15_000L);
        look(end);
    }

    private void look(Runnable end) {
        new Thread(() -> {
            boolean held = false;
            try {
                if (on()) held = scan().held;
            } catch (Throwable e) {
                Log.i(TAG, "look: " + e);
            }
            if (held) main.postDelayed(() -> look(end), NeoPenTap.QUIET_MS + 50);
            else work(end);
        }, "neopen-look").start();
    }
}
