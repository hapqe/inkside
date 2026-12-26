package me.hapke.inkside;

import android.app.Activity;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * A login an extension's sign-in page needs (user name, password, a two-factor secret),
 * kept on this device only and locked by the fingerprint: the values are encrypted with a
 * key in the Android Keystore that can only be used right after the user touched the
 * fingerprint sensor (or entered the screen lock), once per use. Neither the extension's
 * script nor the computer ever sees them: the app fills them into the pages the manifest
 * names ({@code signin.login.pages}) in its sign-in browser, and only there.
 *
 * <p>The file ({@code no_backup/logins/<id>.json}) holds only ciphertext; the key cannot
 * leave the Keystore. Enrolling a new fingerprint makes the key unusable: the login has to
 * be saved again.
 */
final class SecureLogin {
    private SecureLogin() {}

    /** What the manifest says about the login ({@code signin.login}). */
    static final class Spec {
        final String label;
        /** [{key, label, hint, secret, totp, optional}] in order. */
        final List<Field> fields = new ArrayList<>();
        final List<Page> pages = new ArrayList<>();

        /** Null when there is no usable login in the manifest. */
        static Spec parse(JSONObject login) {
            if (login == null) return null;
            Spec s = new Spec(login.optString("label", "Saved login"));
            JSONArray fs = login.optJSONArray("fields");
            for (int i = 0; fs != null && i < fs.length(); i++) {
                JSONObject f = fs.optJSONObject(i);
                String key = f != null ? f.optString("key", "").trim() : "";
                if (!key.matches("[A-Za-z0-9_]{1,40}")) continue;
                s.fields.add(new Field(key, f.optString("label", key), f.optString("hint", ""),
                        f.optBoolean("secret", false), f.optBoolean("totp", false), f.optBoolean("optional", false)));
            }
            JSONArray ps = login.optJSONArray("pages");
            for (int i = 0; ps != null && i < ps.length(); i++) {
                JSONObject p = ps.optJSONObject(i);
                if (p == null) continue;
                String url = bare(p.optString("url", ""));
                if (!url.startsWith("https://") || android.net.Uri.parse(url).getHost() == null) continue;
                JSONObject fill = p.optJSONObject("fill");
                Map<String, String> map = new LinkedHashMap<>();
                for (Iterator<String> it = fill != null ? fill.keys() : java.util.Collections.<String>emptyIterator(); it.hasNext(); ) {
                    String sel = it.next();
                    String key = fill.optString(sel, "");
                    if (s.field(key) != null && !sel.trim().isEmpty()) map.put(sel, key);
                }
                String submit = p.optString("submit", "").trim();
                // A page with nothing to fill only gets its button pressed (a "Log in with …" link).
                if (map.isEmpty() && submit.isEmpty()) continue;
                s.pages.add(new Page(url, map, submit));
            }
            boolean fills = false;
            for (Page p : s.pages) fills |= !p.fill.isEmpty();
            return s.fields.isEmpty() || !fills ? null : s;
        }

        private Spec(String label) {
            this.label = label;
        }

        Field field(String key) {
            for (Field f : fields) if (f.key.equals(key)) return f;
            return null;
        }

        /** The page a login is filled into at this address, or null. */
        Page pageFor(String url) {
            String here = bare(url);
            for (Page p : pages) if (here.startsWith(p.url)) return p;
            return null;
        }

        /** The hosts it is filled in on, for the user: "idp.example.org". */
        String hosts() {
            List<String> hs = new ArrayList<>();
            for (Page p : pages) {
                String h = android.net.Uri.parse(p.url).getHost();
                if (h != null && !hs.contains(h)) hs.add(h);
            }
            return android.text.TextUtils.join(", ", hs);
        }
    }

    static final class Field {
        final String key, label, hint;
        final boolean secret, totp, optional;

        Field(String key, String label, String hint, boolean secret, boolean totp, boolean optional) {
            this.key = key;
            this.label = label;
            this.hint = hint;
            this.secret = secret;
            this.totp = totp;
            this.optional = optional;
        }
    }

    static final class Page {
        /** Address without query: the page's address must start with it. */
        final String url;
        /** CSS selector → field key. */
        final Map<String, String> fill;
        /**
         * CSS selector of the button to press afterwards; "" submits the form of the fields.
         * With nothing to fill, only this is pressed (no fingerprint needed for that).
         */
        final String submit;

        Page(String url, Map<String, String> fill, String submit) {
            this.url = url;
            this.fill = fill;
            this.submit = submit;
        }
    }

    /** Scheme, host and path of an address, without query and fragment. */
    static String bare(String url) {
        if (url == null) return "";
        int cut = url.length();
        int q = url.indexOf('?');
        if (q >= 0) cut = q;
        int h = url.indexOf('#');
        if (h >= 0 && h < cut) cut = h;
        return url.substring(0, cut);
    }

    // ---- what is saved -------------------------------------------------------------------

    private static File file(Context c, String id) {
        return new File(new File(c.getNoBackupFilesDir(), "logins"), id + ".json");
    }

    private static String alias(String id) {
        return "inkside.login." + id;
    }

    static boolean saved(Context c, String id) {
        return file(c, id).isFile();
    }

    /** When it was saved (ms), 0 if not. */
    static long savedAt(Context c, String id) {
        try {
            return new JSONObject(read(file(c, id))).optLong("at", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    static void forget(Context c, String id) {
        //noinspection ResultOfMethodCallIgnored
        file(c, id).delete();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(alias(id));
        } catch (Exception ignored) {
        }
    }

    interface Unlocked {
        /** The values, or null and why not ({@code cancelled}: the user said no). */
        void done(JSONObject values, String why, boolean cancelled);
    }

    private static final int AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    /** Null when the device can lock a login, else why not. */
    static String cannotLock(Context c) {
        BiometricManager bm = c.getSystemService(BiometricManager.class);
        int can = bm == null ? BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE : bm.canAuthenticate(AUTHENTICATORS);
        if (can == BiometricManager.BIOMETRIC_SUCCESS) return null;
        if (can == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) return "this device has no fingerprint or screen lock set up";
        return "this device cannot lock it with a fingerprint or the screen lock";
    }

    /** Encrypts the values under a new key, after the user touched the sensor. {@code done} gets null when saved, else why not. */
    static void save(Activity act, String id, String title, JSONObject values, java.util.function.Consumer<String> done) {
        String no = cannotLock(act);
        if (no != null) {
            done.accept(no);
            return;
        }
        Cipher cipher;
        try {
            forget(act, id);
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0,
                            KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .setInvalidatedByBiometricEnrollment(true)
                    .build());
            SecretKey key = kg.generateKey();
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
        } catch (Exception e) {
            forget(act, id);
            done.accept("no key could be made (" + e.getMessage() + ")");
            return;
        }
        prompt(act, title, "Touch the sensor to lock the login on this device", cipher, (c, why, cancelled) -> {
            if (c == null) {
                forget(act, id);
                done.accept(why);
                return;
            }
            byte[] plain = values.toString().getBytes(StandardCharsets.UTF_8);
            try {
                byte[] ct = c.doFinal(plain);
                JSONObject out = new JSONObject();
                out.put("v", 1);
                out.put("at", System.currentTimeMillis());
                out.put("iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP));
                out.put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));
                File f = file(act, id);
                //noinspection ResultOfMethodCallIgnored
                f.getParentFile().mkdirs();
                File tmp = new File(f.getPath() + ".tmp");
                try (FileOutputStream o = new FileOutputStream(tmp)) {
                    o.write(out.toString().getBytes(StandardCharsets.UTF_8));
                    o.getFD().sync();
                }
                if (!tmp.renameTo(f)) throw new Exception("could not write it");
                done.accept(null);
            } catch (Exception e) {
                forget(act, id);
                done.accept("not saved (" + e.getMessage() + ")");
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        });
    }

    /** Decrypts the saved login after the user touched the sensor. */
    static void unlock(Activity act, String id, String title, String subtitle, Unlocked done) {
        if (!saved(act, id)) {
            done.done(null, "no login is saved", false);
            return;
        }
        JSONObject saved;
        Cipher cipher;
        try {
            saved = new JSONObject(read(file(act, id)));
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey key = (SecretKey) ks.getKey(alias(id), null);
            if (key == null) throw new KeyPermanentlyInvalidatedException();
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key,
                    new GCMParameterSpec(128, Base64.decode(saved.getString("iv"), Base64.NO_WRAP)));
        } catch (KeyPermanentlyInvalidatedException e) {
            forget(act, id);
            done.done(null, "the saved login was locked away when a fingerprint was added or the screen lock changed; save it again", false);
            return;
        } catch (Exception e) {
            done.done(null, "the saved login could not be read (" + e.getMessage() + ")", false);
            return;
        }
        prompt(act, title, subtitle, cipher, (c, why, cancelled) -> {
            if (c == null) {
                done.done(null, why, cancelled);
                return;
            }
            byte[] plain = null;
            try {
                plain = c.doFinal(Base64.decode(saved.getString("ct"), Base64.NO_WRAP));
                done.done(new JSONObject(new String(plain, StandardCharsets.UTF_8)), null, false);
            } catch (Exception e) {
                done.done(null, "the saved login could not be opened (" + e.getMessage() + ")", false);
            } finally {
                if (plain != null) Arrays.fill(plain, (byte) 0);
            }
        });
    }

    private interface Prompted {
        void done(Cipher cipher, String why, boolean cancelled);
    }

    private static void prompt(Activity act, String title, String subtitle, Cipher cipher, Prompted done) {
        BiometricPrompt p;
        try {
            p = new BiometricPrompt.Builder(act)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(AUTHENTICATORS)
                    .setConfirmationRequired(false)
                    .build();
        } catch (Exception e) {
            done.done(null, "the fingerprint could not be asked for (" + e.getMessage() + ")", false);
            return;
        }
        final boolean[] over = {false};
        p.authenticate(new BiometricPrompt.CryptoObject(cipher), new CancellationSignal(), act.getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        if (over[0]) return;
                        over[0] = true;
                        BiometricPrompt.CryptoObject co = result.getCryptoObject();
                        done.done(co != null && co.getCipher() != null ? co.getCipher() : cipher, null, false);
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence message) {
                        if (over[0]) return;
                        over[0] = true;
                        boolean cancelled = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                                || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                || code == 13 /* BIOMETRIC_ERROR_NEGATIVE_BUTTON */;
                        done.done(null, cancelled ? "the fingerprint was not given"
                                : "no fingerprint (" + message + ")", cancelled);
                    }
                });
    }

    // ---- filling it in -------------------------------------------------------------------

    /**
     * The script that fills the values into the page and presses its button, or null when
     * a value is missing. A two-factor field gets the code of {@code nowMs}. The script
     * itself checks it is still on the page's address, so a page that moved on meanwhile
     * gets nothing.
     */
    static String fillScript(Spec spec, Page page, JSONObject values, long nowMs) throws Exception {
        JSONObject fill = new JSONObject();
        for (Map.Entry<String, String> e : page.fill.entrySet()) {
            Field f = spec.field(e.getValue());
            String v = values.optString(e.getValue(), "");
            if (f == null) continue;
            if (v.isEmpty()) {
                if (f.optional) continue;
                throw new Exception(f.label + " is not saved");
            }
            fill.put(e.getKey(), f.totp ? Totp.parse(v).code(nowMs) : v);
        }
        return "(function(p,F,S){"
                + "var here=location.origin+location.pathname;if(here.indexOf(p)!==0)return 'elsewhere';"
                + "var first=null;for(var sel in F){var el=document.querySelector(sel);if(!el)return 'missing '+sel;"
                + "var proto=el instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + "Object.getOwnPropertyDescriptor(proto,'value').set.call(el,F[sel]);"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "if(!first)first=el;}"
                + "var b=S?document.querySelector(S):null;if(b){b.click();return 'submitted';}"
                + "if(!first)return 'missing '+S;"
                + "var f=first&&first.form;if(f){if(f.requestSubmit)f.requestSubmit();else f.submit();return 'submitted';}"
                + "return 'filled';})(" + JSONObject.quote(page.url) + "," + fill + "," + JSONObject.quote(page.submit) + ")";
    }

    /** Seconds to wait so a code is not used in the last moments of its period, or twice; 0 = now. */
    static int waitForCode(Spec spec, JSONObject values, long nowMs, long lastCounter) {
        for (Field f : spec.fields) {
            if (!f.totp) continue;
            try {
                Totp t = Totp.parse(values.optString(f.key, ""));
                long counter = (nowMs / 1000L) / t.period;
                int left = t.secondsLeft(nowMs);
                if (counter == lastCounter || left < 3) return left + 1;
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    /** The two-factor period counter at this time, -1 without a two-factor field. */
    static long counter(Spec spec, JSONObject values, long nowMs) {
        for (Field f : spec.fields) {
            if (!f.totp) continue;
            try {
                return (nowMs / 1000L) / Totp.parse(values.optString(f.key, "")).period;
            } catch (Exception ignored) {
            }
        }
        return -1;
    }

    private static String read(File f) throws Exception {
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
