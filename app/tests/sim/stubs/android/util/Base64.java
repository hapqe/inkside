package android.util;

/** Desktop stand-in for the tests: the two calls the merge code uses (NO_WRAP only). */
public final class Base64 {
    public static final int NO_WRAP = 2, NO_CLOSE = 16;

    private Base64() {}

    public static byte[] decode(String s, int flags) {
        return java.util.Base64.getDecoder().decode(s);
    }

    public static String encodeToString(byte[] b, int flags) {
        return java.util.Base64.getEncoder().encodeToString(b);
    }
}
