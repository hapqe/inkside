package me.hapke.inkside;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The installed extensions, on disk. An extension is a package (a zip, by convention named
 * {@code *.inkext}) with a {@code manifest.json} that says what it offers and a
 * {@code main.js} that does it ({@link ExtensionRuntime} runs it; docs/extensions.md has
 * the format). Each lives in {@code files/extensions/<id>/}, next to a {@code settings.json}
 * with what the user entered for it (API keys and the like), which never leaves the device.
 *
 * <p>Packages can also be dropped into the app's own external folder
 * ({@code Android/data/me.hapke.inkside/files/extensions/}), e.g. with adb: they are
 * installed from there when the app starts. A {@code <id>.settings.json} beside them is
 * taken as that extension's settings.
 */
final class ExtensionStore {
    static final Pattern ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final long MAX_SOUND_BYTES = 200L * 1024 * 1024;

    /** One installed extension, as its manifest describes it. */
    static final class Ext {
        final String id, name, version, description, magic;
        /** An action without arguments whose message tells the model what it can choose from right now; "" for none. */
        final String context;
        /**
         * An action without arguments run when the user sends a message in a chat (see
         * {@link Extensions#beforeChat}); what it says is told to the agent with the message.
         * "" for none. It should be quick: a look whether something changed, not a scan.
         */
        final String chat;
        /**
         * Content-provider authorities of other apps on the device it may call with
         * {@code inkside.app.call} (a companion app that has something to hand over).
         */
        final List<String> apps = new ArrayList<>();
        /** Music apps (package names) it may browse and play with {@code inkside.media}. */
        final List<String> players = new ArrayList<>();
        final List<String> hosts = new ArrayList<>();
        /** What of the device it uses besides the network: "calendar", "reminders". */
        final List<String> permissions = new ArrayList<>();
        /** [{key, label, hint?, secret?, optional?, slider?: {min, max, step?, default, unit?}}] */
        final JSONArray settings;
        /** [{name, description, parameters}] */
        final JSONArray actions;
        /**
         * Its sign-in page ({@code signin} in the manifest), or null: a button in its settings
         * opens {@code url} (https; "{state}" in it is replaced by a random value) in a browser
         * page; when that page is sent to an address starting with {@code callback}, the
         * extension's {@code action} gets {url, state} and answers with the settings to keep.
         */
        final String signinLabel, signinUrl, signinCallback, signinAction;
        /**
         * The login its sign-in page asks for ({@code signin.login}), which the user may save
         * on the device, locked by the fingerprint, to have it filled in; null for none.
         */
        final SecureLogin.Spec login;
        /**
         * Words that, written as a whole chat message, run an action instead of going to the
         * chat ({@code commands} in the manifest, see {@link ExtensionCommands}).
         */
        final List<ExtensionCommands.Command> commands;
        final File dir;

        Ext(JSONObject m, File dir) throws Exception {
            id = m.optString("id", "");
            if (!ID.matcher(id).matches()) throw new Exception("the manifest needs an id (lowercase letters, digits, - . _)");
            name = m.optString("name", id);
            version = m.optString("version", "");
            description = m.optString("description", "");
            magic = m.optString("magic", "");
            context = m.optString("context", "");
            chat = m.optString("chat", "");
            JSONArray appList = m.optJSONArray("apps");
            for (int i = 0; appList != null && i < appList.length(); i++) {
                String a = appList.optString(i, "").trim();
                if (a.matches("[A-Za-z0-9._]+")) apps.add(a);
            }
            JSONArray playerList = m.optJSONArray("players");
            for (int i = 0; playerList != null && i < playerList.length(); i++) {
                String a = playerList.optString(i, "").trim();
                if (a.matches("[A-Za-z0-9._]+")) players.add(a);
            }
            JSONArray perms = m.optJSONArray("permissions");
            for (int i = 0; perms != null && i < perms.length(); i++) {
                String perm = perms.optString(i, "").trim().toLowerCase(java.util.Locale.ROOT);
                if (!perm.isEmpty()) permissions.add(perm);
            }
            JSONArray h = m.optJSONArray("hosts");
            for (int i = 0; h != null && i < h.length(); i++) {
                String host = h.optString(i, "").trim().toLowerCase(java.util.Locale.ROOT);
                if (!host.isEmpty()) hosts.add(host);
            }
            settings = m.optJSONArray("settings") != null ? m.optJSONArray("settings") : new JSONArray();
            actions = m.optJSONArray("actions") != null ? m.optJSONArray("actions") : new JSONArray();
            if (actions.length() == 0) throw new Exception("the manifest lists no actions");
            JSONObject s = m.optJSONObject("signin");
            String sUrl = s != null ? s.optString("url", "") : "";
            String sCallback = s != null ? s.optString("callback", "") : "";
            String sAction = s != null ? s.optString("action", "") : "";
            boolean signin = sUrl.startsWith("https://") && !sCallback.isEmpty() && !sCallback.startsWith("http")
                    && !sAction.isEmpty();
            signinUrl = signin ? sUrl : null;
            signinCallback = signin ? sCallback : null;
            signinAction = signin ? sAction : null;
            signinLabel = signin ? s.optString("label", "Sign in") : null;
            login = signin ? SecureLogin.Spec.parse(s.optJSONObject("login")) : null;
            commands = ExtensionCommands.parse(m.optJSONArray("commands"), actions);
            this.dir = dir;
        }

        File script() {
            return new File(dir, "main.js");
        }

        /** A printable paper the package brought ({@code paper/<name>}), or null when it has none of that name. */
        File paper(String name) {
            File f = dir != null ? new File(new File(dir, "paper"), name) : null;
            return f != null && f.isFile() ? f : null;
        }

        /**
         * May the script talk to this host? Entries are host names; "*.example.com" takes
         * subdomains too, and "setting:key" stands for the host in that setting (an address
         * the user entered, for a server of their own).
         */
        boolean allowsHost(String host, JSONObject settings) {
            if (host == null) return false;
            String h = host.toLowerCase(java.util.Locale.ROOT);
            for (String allowed : hosts) {
                if (allowed.startsWith("setting:")) {
                    if (h.equals(hostOf(settings != null ? settings.optString(allowed.substring(8), "") : ""))) return true;
                    continue;
                }
                if (allowed.equals(h)) return true;
                if (allowed.startsWith("*.") && (h.endsWith(allowed.substring(1)) || h.equals(allowed.substring(2)))) return true;
            }
            return false;
        }
    }

    /** The host in what a user typed as an address: "http://10.0.0.2:8795/", "10.0.0.2:8795", "example.com". */
    static String hostOf(String address) {
        String a = address == null ? "" : address.trim().toLowerCase(java.util.Locale.ROOT);
        if (a.isEmpty()) return "";
        try {
            String host = new java.net.URL(a.contains("://") ? a : "http://" + a).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    /** The activity, which is made before it has a context: nothing is looked up until first use. */
    private final Context ctx;
    private File rootDir;

    ExtensionStore(Context ctx) {
        this.ctx = ctx;
    }

    private File root() {
        if (rootDir == null) rootDir = new File(ctx.getFilesDir(), "extensions");
        return rootDir;
    }

    /** A name for this installation, so a computer with several tablets knows which one has what. */
    String deviceId() {
        SharedPreferences p = ctx.getSharedPreferences("extensions", Context.MODE_PRIVATE);
        String id = p.getString("device", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            p.edit().putString("device", id).apply();
        }
        return id;
    }

    /**
     * The extensions that are on: what the agent, the magic button, the chat hooks, alarms
     * and calls get. One the user turned off (Settings → Extensions) stays installed, with
     * its settings and saved login, but is not offered and does not run.
     */
    List<Ext> list() {
        List<Ext> out = new ArrayList<>();
        for (Ext e : all()) if (!isOff(e.id)) out.add(e);
        return out;
    }

    /** Every installed extension, on or off: for Settings → Extensions. */
    List<Ext> all() {
        List<Ext> out = new ArrayList<>();
        File[] dirs = root().listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (!d.isDirectory() || d.getName().startsWith(".")) continue;
            try {
                Ext e = new Ext(new JSONObject(read(new File(d, "manifest.json"))), d);
                if (e.id.equals(d.getName()) && e.script().isFile()) out.add(e);
            } catch (Exception ignored) {
                // A broken package is not offered; installing it again replaces it.
            }
        }
        Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    /** The extension if it is installed and on, else null. */
    Ext get(String id) {
        for (Ext e : list()) if (e.id.equals(id)) return e;
        return null;
    }

    /** The extension if it is installed, on or off. */
    Ext find(String id) {
        for (Ext e : all()) if (e.id.equals(id)) return e;
        return null;
    }

    /**
     * Turned off by the user: a file {@code off} in its folder, so it stays off when a newer
     * package of it is installed and goes away with the extension.
     */
    boolean isOff(String id) {
        return ID.matcher(id).matches() && new File(new File(root(), id), "off").exists();
    }

    void setOn(String id, boolean on) throws Exception {
        if (!ID.matcher(id).matches()) throw new Exception("bad extension id");
        File dir = new File(root(), id);
        if (!dir.isDirectory()) throw new Exception("extension " + id + " is not installed");
        File marker = new File(dir, "off");
        if (on) {
            if (marker.exists() && !marker.delete()) throw new Exception("could not turn it on");
        } else {
            write(marker, new byte[0]);
        }
    }

    JSONObject settings(String id) {
        try {
            return new JSONObject(read(new File(new File(root(), id), "settings.json")));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    void saveSettings(String id, JSONObject values) throws Exception {
        if (!ID.matcher(id).matches()) throw new Exception("bad extension id");
        File dir = new File(root(), id);
        if (!dir.isDirectory()) throw new Exception("extension " + id + " is not installed");
        write(new File(dir, "settings.json"), values.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Keeps the settings a sign-in action answered with ({@code data.settings}); only keys the
     * manifest declares. Throws when there were none.
     */
    void keepSignIn(Ext e, JSONObject data) throws Exception {
        JSONObject got = data != null ? data.optJSONObject("settings") : null;
        if (got == null) throw new Exception("the extension kept nothing");
        JSONObject have = settings(e.id);
        int kept = 0;
        for (int i = 0; i < e.settings.length(); i++) {
            JSONObject f = e.settings.optJSONObject(i);
            String key = f != null ? f.optString("key", "") : "";
            if (!key.isEmpty() && got.has(key)) {
                have.put(key, got.optString(key, ""));
                kept++;
            }
        }
        if (kept == 0) throw new Exception("the extension sent no settings it declares");
        saveSettings(e.id, have);
    }

    /** The first required setting that is still empty, or null when the extension is ready to use. */
    String missingSetting(Ext e) {
        JSONObject have = settings(e.id);
        for (int i = 0; i < e.settings.length(); i++) {
            JSONObject f = e.settings.optJSONObject(i);
            if (f == null || f.optBoolean("optional", false)) continue;
            if (have.optString(f.optString("key", ""), "").trim().isEmpty()) return f.optString("label", f.optString("key", ""));
        }
        return null;
    }

    void remove(String id) {
        if (!ID.matcher(id).matches()) return;
        deleteTree(new File(root(), id));
    }

    /**
     * Installs the package in {@code zip}, replacing an older copy of the same extension
     * (its settings are kept).
     */
    Ext install(InputStream zip) throws Exception {
        byte[] manifest = null, script = null;
        // Sounds (sounds/<name>.mp3, for inkside.sound) go to a folder of their own first and
        // take the place of the old ones only once the package proved whole.
        File staging = new File(root(), ".sounds-" + System.nanoTime());
        // Paper (paper/<name>.pdf: printable paper the extension brings, e.g. NeoPen's dot patterns) likewise.
        File paperStaging = new File(root(), ".paper-" + System.nanoTime());
        try {
            try (ZipInputStream in = new ZipInputStream(zip)) {
                for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                    // Packages zipped as a folder have everything one level down.
                    String name = e.getName();
                    String base = name.substring(name.lastIndexOf('/') + 1);
                    if (e.isDirectory()) continue;
                    String[] parts = name.split("/");
                    if (parts.length >= 2 && parts.length <= 3 && parts[parts.length - 2].equals("sounds")
                            && ExtensionSound.isSoundName(base)) {
                        if (!staging.isDirectory() && !staging.mkdirs()) throw new Exception("could not create " + staging);
                        copySound(in, new File(staging, base));
                        continue;
                    }
                    if (parts.length >= 2 && parts.length <= 3 && parts[parts.length - 2].equals("paper")
                            && base.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf") && !base.startsWith(".")) {
                        if (!paperStaging.isDirectory() && !paperStaging.mkdirs()) throw new Exception("could not create " + paperStaging);
                        copySound(in, new File(paperStaging, base));
                        continue;
                    }
                    if (parts.length > 2) continue;
                    if (base.equals("manifest.json")) manifest = readAll(in);
                    else if (base.equals("main.js")) script = readAll(in);
                }
            }
            if (manifest == null) throw new Exception("not an extension: no manifest.json in it");
            if (script == null) throw new Exception("not an extension: no main.js in it");
            Ext parsed = new Ext(new JSONObject(new String(manifest, StandardCharsets.UTF_8)), null);
            File dir = new File(root(), parsed.id);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("could not create " + dir);
            write(new File(dir, "manifest.json"), manifest);
            write(new File(dir, "main.js"), script);
            File sounds = new File(dir, "sounds");
            deleteTree(sounds);
            if (staging.isDirectory() && !staging.renameTo(sounds)) throw new Exception("could not keep the sounds");
            File paper = new File(dir, "paper");
            deleteTree(paper);
            if (paperStaging.isDirectory() && !paperStaging.renameTo(paper)) throw new Exception("could not keep the paper");
            return new Ext(new JSONObject(new String(manifest, StandardCharsets.UTF_8)), dir);
        } finally {
            deleteTree(staging);
            deleteTree(paperStaging);
        }
    }

    /** A sound (or paper) file of a package, streamed to disk (they are far larger than its scripts). */
    private static void copySound(InputStream in, File to) throws Exception {
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (FileOutputStream out = new FileOutputStream(to)) {
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > MAX_SOUND_BYTES) throw new Exception("a sound in the package is too large (200 MB at most)");
                out.write(buf, 0, n);
            }
        }
    }

    /**
     * Takes in what was dropped into the app's external "extensions" folder: packages are
     * installed, settings files applied, and both removed from there. Returns the names of
     * what was installed.
     */
    List<String> installFromInbox() {
        List<String> installed = new ArrayList<>();
        File inbox = ctx.getExternalFilesDir("extensions");
        File[] files = inbox != null ? inbox.listFiles() : null;
        if (files == null) return installed;
        // Packages first: a settings file may be for one that arrives with it.
        for (File f : files) {
            String n = f.getName().toLowerCase(java.util.Locale.ROOT);
            if (!f.isFile() || !(n.endsWith(".inkext") || n.endsWith(".zip"))) continue;
            try (InputStream in = new FileInputStream(f)) {
                installed.add(install(in).name);
            } catch (Exception e) {
                android.util.Log.w("InksideExt", "not installed: " + f.getName() + ": " + e.getMessage());
            }
            f.delete();
        }
        for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(".settings.json")) continue;
            try {
                saveSettings(n.substring(0, n.length() - ".settings.json".length()), new JSONObject(read(f)));
            } catch (Exception e) {
                android.util.Log.w("InksideExt", "settings not applied: " + n + ": " + e.getMessage());
            }
            f.delete();
        }
        return installed;
    }

    /** What the extensions offer, for the computer: no settings, no code. */
    JSONArray offer() {
        JSONArray out = new JSONArray();
        for (Ext e : list()) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("name", e.name);
                o.put("description", e.description);
                o.put("magic", e.magic);
                o.put("actions", withSignIn(e));
                out.put(o);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * The extension's actions as offered to the agent and the magic button: with a sign-in
     * ({@code signin} in the manifest), also its sign-in action, which signs in again with the
     * user asked (the sign-in page, the saved login after the fingerprint); see
     * {@link SignInRequests}. Its usual arguments (the caught address) are never taken from the agent.
     */
    private static JSONArray withSignIn(Ext e) throws Exception {
        if (e.signinAction == null) return e.actions;
        JSONArray out = new JSONArray();
        for (int i = 0; i < e.actions.length(); i++) {
            JSONObject a = e.actions.optJSONObject(i);
            if (a != null && e.signinAction.equals(a.optString("name"))) continue;
            out.put(e.actions.get(i));
        }
        JSONObject a = new JSONObject();
        a.put("name", e.signinAction);
        a.put("description", "Sign in to " + e.name + " again on the tablet: Inkside shows the sign-in and asks the user for the "
                + "fingerprint (it fills in a saved login) or to log in, then answers. Other actions renew the sign-in by "
                + "themselves and wait for the user when needed, so use this only when the user asks to sign in, or an action "
                + "failed because the sign-in ran out. Takes no arguments.");
        a.put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject()));
        out.put(a);
        return out;
    }

    static String read(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
            if (out.size() > MAX_FILE_BYTES) throw new Exception("a file in the package is too large");
        }
        return out.toByteArray();
    }

    private static void write(File f, byte[] data) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        }
        if (!tmp.renameTo(f)) throw new Exception("could not write " + f.getName());
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
