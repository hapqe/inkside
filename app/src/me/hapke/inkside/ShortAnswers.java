package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Short answers: the agent keeps its replies brief (a few sentences, the answer first).
 * Meant above all for voice mode, where a long reply takes minutes to listen to. One switch
 * for this device, next to Voice mode (the chat's + menu, the mini / Quick chat header);
 * every message says whether it is on ({@code short} in /chat), so it takes effect at once
 * and can be switched off again mid-chat.
 */
final class ShortAnswers {
    static final String PREF = "shortAnswers";
    private static final List<Runnable> listeners = new ArrayList<>();

    private ShortAnswers() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    static boolean isOn(Context ctx) {
        return prefs(ctx).getBoolean(PREF, false);
    }

    static void setOn(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(PREF, on).apply();
        for (Runnable r : new ArrayList<>(listeners)) r.run();
    }

    static void toggle(Context ctx) {
        setOn(ctx, !isOn(ctx));
    }

    static void addListener(Runnable r) {
        if (!listeners.contains(r)) listeners.add(r);
    }

    static void removeListener(Runnable r) {
        listeners.remove(r);
    }
}
