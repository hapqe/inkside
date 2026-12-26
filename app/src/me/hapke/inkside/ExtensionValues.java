package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code inkside.store}: a few values an extension keeps for itself between its runs (its script
 * may be started afresh at any time), say when it last did something. On this device only, not
 * synced; {@code set(key, null)} forgets one. Values are anything JSON can hold.
 */
final class ExtensionValues {
    private static final String PREFS = "extension_values";
    static final int MAX_KEY = 100;
    static final int MAX_VALUE = 64 * 1024;
    static final int MAX_KEYS = 100;

    private ExtensionValues() {}

    /** A JSON value as the script gets it (the answer is put into the page as it is). */
    private static final class Raw {
        final String json;

        Raw(String json) {
            this.json = json;
        }

        @Override
        public String toString() {
            return json;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String name(String extId, String key) throws Exception {
        if (key == null || key.isEmpty()) throw new Exception("store: a key is needed");
        if (key.length() > MAX_KEY) throw new Exception("store: a key is at most " + MAX_KEY + " characters");
        return extId + "\n" + key;
    }

    /** The value kept under {@code key}; JSON null when there is none. */
    static Object get(Context ctx, String extId, String key) throws Exception {
        String v = prefs(ctx).getString(name(extId, key), null);
        return new Raw(v == null ? "null" : v);
    }

    /** Keeps {@code value} under {@code key} (null forgets it); answers the value kept. */
    static synchronized Object set(Context ctx, String extId, String key, Object value) throws Exception {
        String n = name(extId, key);
        SharedPreferences sp = prefs(ctx);
        if (value == null || value == JSONObject.NULL) {
            sp.edit().remove(n).apply();
            return new Raw("null");
        }
        String text = new JSONArray().put(value).toString();
        text = text.substring(1, text.length() - 1);
        if (text.length() > MAX_VALUE) throw new Exception("store: a value is at most " + (MAX_VALUE / 1024) + " kB");
        if (!sp.contains(n)) {
            int mine = 0;
            for (String k : sp.getAll().keySet()) if (k.startsWith(extId + "\n")) mine++;
            if (mine >= MAX_KEYS) throw new Exception("store: at most " + MAX_KEYS + " keys");
        }
        sp.edit().putString(n, text).apply();
        return new Raw(text);
    }
}
