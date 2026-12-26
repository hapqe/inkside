package me.hapke.inkside;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Time-based one-time codes (RFC 6238), as Aegis, Google Authenticator and the like make
 * them: from a Base32 secret, or an {@code otpauth://totp/…?secret=…} address (Aegis: the
 * entry's QR code or "Copy URI"; algorithm, digits and period are read from it).
 */
final class Totp {
    final byte[] key;
    final String algorithm;
    final int digits, period;

    private Totp(byte[] key, String algorithm, int digits, int period) {
        this.key = key;
        this.algorithm = algorithm;
        this.digits = digits;
        this.period = period;
    }

    /** What the user entered: an otpauth:// address or the secret itself (spaces, dashes, case ignored). */
    static Totp parse(String entered) throws Exception {
        String s = entered == null ? "" : entered.trim();
        if (s.isEmpty()) throw new Exception("no 2FA secret");
        String algorithm = "SHA1";
        int digits = 6, period = 30;
        String secret = s;
        if (s.toLowerCase(Locale.ROOT).startsWith("otpauth://")) {
            if (!s.toLowerCase(Locale.ROOT).startsWith("otpauth://totp/")) throw new Exception("not a TOTP address (otpauth://totp/…)");
            int q = s.indexOf('?');
            if (q < 0) throw new Exception("the address has no secret");
            secret = null;
            for (String kv : s.substring(q + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq < 0) continue;
                String k = kv.substring(0, eq).toLowerCase(Locale.ROOT);
                String v = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                switch (k) {
                    case "secret": secret = v; break;
                    case "algorithm": algorithm = v.toUpperCase(Locale.ROOT); break;
                    case "digits": digits = Integer.parseInt(v.trim()); break;
                    case "period": period = Integer.parseInt(v.trim()); break;
                    default: break;
                }
            }
            if (secret == null) throw new Exception("the address has no secret");
        }
        if (!algorithm.equals("SHA1") && !algorithm.equals("SHA256") && !algorithm.equals("SHA512")) {
            throw new Exception("unknown algorithm " + algorithm);
        }
        if (digits < 6 || digits > 8) throw new Exception("digits must be 6 to 8");
        if (period < 10 || period > 300) throw new Exception("odd period " + period + " s");
        byte[] key = base32(secret);
        if (key.length < 10) throw new Exception("the secret is too short");
        return new Totp(key, algorithm, digits, period);
    }

    /** The code at a time (ms since 1970). */
    String code(long nowMs) {
        try {
            long counter = Math.floorDiv(nowMs / 1000L, period);
            byte[] msg = new byte[8];
            for (int i = 7; i >= 0; i--) {
                msg[i] = (byte) (counter & 0xff);
                counter >>= 8;
            }
            Mac mac = Mac.getInstance("Hmac" + algorithm);
            mac.init(new SecretKeySpec(key, "Hmac" + algorithm));
            byte[] h = mac.doFinal(msg);
            int o = h[h.length - 1] & 0x0f;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            int mod = 1;
            for (int i = 0; i < digits; i++) mod *= 10;
            return String.format(Locale.ROOT, "%0" + digits + "d", bin % mod);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Seconds the code at this time stays valid. */
    int secondsLeft(long nowMs) {
        return (int) (period - (nowMs / 1000L) % period);
    }

    static byte[] base32(String s) throws Exception {
        String clean = s.replaceAll("[\\s-]", "").replaceAll("=+$", "").toUpperCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= '2' && c <= '7') v = c - '2' + 26;
            else throw new Exception("not a Base32 secret (letter '" + c + "')");
            buf = (buf << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buf >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }
}
