package me.hapke.inkside;

import android.content.SharedPreferences;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Which model (and effort) answers a chat. The computer lists what it can run
 * (/agent/settings "models"); the provider follows from the model, so there is nothing
 * else to pick. This device keeps a default; each chat may pick its own, and that pick
 * travels with the chat.
 */
final class ModelChoice {
    static final String PREF_MODEL = "chatModel";
    static final String PREF_EFFORT = "chatEffort";
    private static final String PREF_CATALOG = "agentModels";
    private static final String PREF_COMPUTER_DEFAULT = "agentDefaultModel";
    static final String DEFAULT_EFFORT = "high";
    /** Professor mode's model and effort (unset: the same as the chat's). Per device. */
    static final String PREF_PROFESSOR_MODEL = "professorModel";
    static final String PREF_PROFESSOR_EFFORT = "professorEffort";

    private final MainActivity act;
    private JSONArray models = new JSONArray();
    private String computerDefault = "opus";
    /** The computer picks the model itself (a shared computer run by someone else). */
    boolean fixed;

    ModelChoice(MainActivity act) {
        this.act = act;
        SharedPreferences p = prefs();
        try {
            models = new JSONArray(p.getString(PREF_CATALOG, "[]"));
        } catch (Exception ignored) {
            models = new JSONArray();
        }
        computerDefault = p.getString(PREF_COMPUTER_DEFAULT, "opus");
    }

    private SharedPreferences prefs() {
        return act.getSharedPreferences(MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE);
    }

    /** Take the computer's list from an /agent/settings answer. */
    void updateCatalog(JSONObject settings) {
        if (settings == null) return;
        fixed = settings.optBoolean("fixedModel", false);
        JSONArray m = settings.optJSONArray("models");
        if (m != null) models = m;
        String d = settings.optString("defaultModel", "");
        if (!d.isEmpty()) computerDefault = d;
        prefs().edit()
                .putString(PREF_CATALOG, models.toString())
                .putString(PREF_COMPUTER_DEFAULT, computerDefault)
                .apply();
    }

    private boolean fetchedOnce;

    /** The computer's list, asked once per app start (the plus menu shows the cached one meanwhile). */
    void ensureCatalog() {
        if (fetchedOnce || act.bridge == null || !act.computers.hasHost()) return;
        fetchedOnce = true;
        refresh(null);
    }

    /** Ask the computer what it offers now; {@code after} runs on the main thread either way. */
    void refresh(Runnable after) {
        if (act.bridge == null || !act.computers.hasHost()) {
            if (after != null) after.run();
            return;
        }
        act.bridge.getAgentSettings(new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject value) {
                if (act.isDead()) return;
                updateCatalog(value);
                if (after != null) after.run();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                if (after != null) after.run();
            }
        });
    }

    /**
     * Runs {@code show} at once from the cached list, and asks the computer in the background
     * for the next time. Only with nothing cached yet does it wait for the computer.
     */
    private void withCatalog(Runnable show) {
        if (models.length() > 0) {
            show.run();
            refresh(null);
        } else {
            refresh(show);
        }
    }

    JSONObject entry(String id) {
        for (int i = 0; i < models.length(); i++) {
            JSONObject o = models.optJSONObject(i);
            if (o != null && o.optString("id").equals(id)) return o;
        }
        return null;
    }

    String label(String id) {
        JSONObject e = entry(id);
        if (e != null) return e.optString("label", id);
        return id == null || id.isEmpty() ? "Model" : Character.toUpperCase(id.charAt(0)) + id.substring(1);
    }

    String[] efforts(String id) {
        JSONObject e = entry(id);
        JSONArray a = e != null ? e.optJSONArray("efforts") : null;
        if (a == null) {
            // Not listed yet: Claude's aliases take effort.
            return isClaudeAlias(id) ? new String[]{"low", "medium", "high", "xhigh", "max"} : new String[0];
        }
        String[] out = new String[a.length()];
        for (int i = 0; i < a.length(); i++) out[i] = a.optString(i);
        return out;
    }

    private static boolean isClaudeAlias(String id) {
        return "haiku".equals(id) || "sonnet".equals(id) || "opus".equals(id);
    }

    static String effortLabel(String effort) {
        if (effort == null) return "";
        switch (effort) {
            // A TU Wien model asked not to think at all (Aqueduct's enable_thinking: false).
            case "off": return "No thinking";
            case "low": return "Low";
            case "medium": return "Medium";
            case "high": return "High";
            case "xhigh": return "Extra high";
            case "max": return "Max";
            default: return effort;
        }
    }

    /** The device's model: its own pick while the computer offers it, else the computer's default. */
    String deviceModel() {
        String m = prefs().getString(PREF_MODEL, null);
        if (m != null && (models.length() == 0 || entry(m) != null)) return m;
        return computerDefault;
    }

    String deviceEffort() {
        return prefs().getString(PREF_EFFORT, DEFAULT_EFFORT);
    }

    void setDeviceModel(String model) {
        prefs().edit().putString(PREF_MODEL, model).apply();
    }

    void setDeviceEffort(String effort) {
        prefs().edit().putString(PREF_EFFORT, effort).apply();
    }

    String modelFor(ChatSession c) {
        if (c != null && c.model != null && !c.model.isEmpty() && (models.length() == 0 || entry(c.model) != null)) {
            return c.model;
        }
        return deviceModel();
    }

    /** The effort to send, or null when the model takes none. */
    String effortFor(ChatSession c) {
        return effortFor(c, modelFor(c));
    }

    private String effortFor(ChatSession c, String model) {
        String e = c != null && c.effort != null && !c.effort.isEmpty() ? c.effort : deviceEffort();
        String[] allowed = efforts(model);
        if (allowed.length == 0) return null;
        return nearestEffort(allowed, e);
    }

    private static int effortRank(String e) {
        switch (e == null ? "" : e) {
            case "off": return 0;
            case "low": return 1;
            case "medium": return 2;
            case "high": return 3;
            case "xhigh": return 4;
            case "max": return 5;
            default: return 3;
        }
    }

    /**
     * {@code e} if the model has it, else its nearest level below (High on Qwen: Medium, not
     * its Extra high, which thought for minutes), else its lowest that still thinks.
     */
    static String nearestEffort(String[] allowed, String e) {
        for (String a : allowed) if (a.equals(e)) return e;
        int want = effortRank(e);
        String best = null;
        for (String a : allowed) {
            int r = effortRank(a);
            if (r > 0 && r <= want && (best == null || r > effortRank(best))) best = a;
        }
        if (best != null) return best;
        for (String a : allowed) {
            if (effortRank(a) > 0 && (best == null || effortRank(a) < effortRank(best))) best = a;
        }
        return best != null ? best : allowed[0];
    }

    /** A TU Wien model (Aqueduct): it thinks at Aqueduct's pace, which is slow. */
    static boolean isAqueduct(String id) {
        return id != null && id.startsWith("aqueduct:");
    }

    /** "Opus · High", or "Qwen3.8 9B" for a model without effort levels. */
    String describe(String model, String effort) {
        String l = label(model);
        return effort != null ? l + " · " + effortLabel(effort) : l;
    }

    String describeChat(ChatSession c) {
        return describe(modelFor(c), effortFor(c));
    }

    String describeDevice() {
        String m = deviceModel();
        return describe(m, efforts(m).length > 0 ? deviceEffortFor(m) : null);
    }

    private String deviceEffortFor(String model) {
        return effortFor(null, model);
    }

    // ---- Professor mode ------------------------------------------------------------------

    /** Professor mode has a model of its own (else it uses this device's chat model). */
    boolean professorOwnModel() {
        String m = prefs().getString(PREF_PROFESSOR_MODEL, null);
        return m != null && !m.isEmpty() && (models.length() == 0 || entry(m) != null);
    }

    /** The model Professor mode asks: its own pick while the computer offers it, else the chat's. */
    String professorModel() {
        return professorOwnModel() ? prefs().getString(PREF_PROFESSOR_MODEL, null) : deviceModel();
    }

    /** The effort Professor mode sends, or null when its model takes none. */
    String professorEffort() {
        String model = professorModel();
        String[] allowed = efforts(model);
        if (allowed.length == 0) return null;
        String e = prefs().getString(PREF_PROFESSOR_EFFORT, null);
        // A TU Wien model in Professor mode does not think unless told to: measured on
        // 2026-12-07, its thinking kept the board silent for 25 s (Qwen, Low) to 6 min
        // (DeepSeek, Low) before the first word; without it the first word comes in ~3 s.
        if (e == null && isAqueduct(model)) {
            for (String a : allowed) if (a.equals("off")) return a;
            return nearestEffort(allowed, "low");
        }
        if (e == null) e = professorOwnModel() ? DEFAULT_EFFORT : deviceEffort();
        return nearestEffort(allowed, e);
    }

    /**
     * Once (2026-12-07): a Professor effort picked for a TU Wien model before it defaulted to
     * no thinking is dropped, so the faster default applies (the menu can pick one again).
     */
    void migrateProfessorEffort() {
        if (prefs().getBoolean("professorEffortReset1", false)) return;
        android.content.SharedPreferences.Editor ed = prefs().edit().putBoolean("professorEffortReset1", true);
        if (isAqueduct(prefs().getString(PREF_PROFESSOR_MODEL, null))) ed.remove(PREF_PROFESSOR_EFFORT);
        ed.apply();
    }

    void setProfessorEffort(String effort) {
        prefs().edit().putString(PREF_PROFESSOR_EFFORT, effort).apply();
    }

    /** "Opus · High", or "Same as chat (Opus · High)" while Professor mode has no model of its own. */
    String describeProfessor() {
        String d = describe(professorModel(), professorEffort());
        return professorOwnModel() ? d : "Same as chat (" + d + ")";
    }

    /** Settings: the model for Professor mode, or the chat's. */
    void showProfessorModelMenu(View anchor, Runnable after) {
        withCatalog(() -> {
            boolean own = professorOwnModel();
            String current = own ? professorModel() : null;
            M3Menu menu = new M3Menu(act);
            menu.add(own ? R.drawable.ic_model : R.drawable.ic_check, "Same as chat (" + label(deviceModel()) + ")", () -> {
                prefs().edit().remove(PREF_PROFESSOR_MODEL).remove(PREF_PROFESSOR_EFFORT).apply();
                if (after != null) after.run();
            });
            menu.divider();
            for (int i = 0; i < models.length(); i++) {
                JSONObject o = models.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id");
                menu.add(id.equals(current) ? R.drawable.ic_check : R.drawable.ic_model, o.optString("label", id), () -> {
                    prefs().edit().putString(PREF_PROFESSOR_MODEL, id).apply();
                    if (after != null) after.run();
                });
            }
            menu.showUnder(anchor);
        });
    }

    /** The chat's own menu: its model, its effort, or back to this device's default. */
    void showChatMenu(View anchor, ChatSession c) {
        if (c == null) return;
        withCatalog(() -> {
            String current = modelFor(c);
            boolean own = c.model != null && !c.model.isEmpty();
            M3Menu menu = new M3Menu(act);
            for (int i = 0; i < models.length(); i++) {
                JSONObject o = models.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id");
                menu.add(id.equals(current) ? R.drawable.ic_check : R.drawable.ic_model, o.optString("label", id), () -> {
                    c.model = id;
                    act.persistence.scheduleSave();
                });
            }
            String[] levels = efforts(current);
            if (levels.length > 0) {
                menu.divider();
                menu.add(R.drawable.ic_tune, "Effort: " + effortLabel(effortFor(c)), () -> showEffortMenu(anchor, levels, effortFor(c), e -> {
                    c.effort = e;
                    if (c.model == null || c.model.isEmpty()) c.model = current;
                    act.persistence.scheduleSave();
                }));
            }
            if (own) {
                menu.divider();
                menu.add(R.drawable.ic_undo, "This device's default (" + describeDevice() + ")", () -> {
                    c.model = null;
                    c.effort = null;
                    act.persistence.scheduleSave();
                });
            }
            menu.keepKeyboard().showUnder(anchor);
        });
    }

    /** Settings: this device's default model. */
    void showDeviceModelMenu(View anchor, Runnable after) {
        withCatalog(() -> {
            String current = deviceModel();
            M3Menu menu = new M3Menu(act);
            for (int i = 0; i < models.length(); i++) {
                JSONObject o = models.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id");
                menu.add(id.equals(current) ? R.drawable.ic_check : R.drawable.ic_model, o.optString("label", id), () -> {
                    setDeviceModel(id);
                    if (after != null) after.run();
                });
            }
            menu.showUnder(anchor);
        });
    }

    interface EffortPick {
        void pick(String effort);
    }

    void showEffortMenu(View anchor, String[] levels, String current, EffortPick onPick) {
        M3Menu menu = new M3Menu(act);
        for (String l : levels) {
            menu.add(l.equals(current) ? R.drawable.ic_check : R.drawable.ic_tune, effortLabel(l), () -> onPick.pick(l));
        }
        menu.keepKeyboard().showUnder(anchor);
    }
}
