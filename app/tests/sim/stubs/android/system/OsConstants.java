package android.system;

public final class OsConstants {
    public static final int ENOENT = 2, EMFILE = 24, ELOOP = 62;

    public static boolean S_ISDIR(int mode) {
        return mode == 1;
    }

    public static boolean S_ISREG(int mode) {
        return mode == 2;
    }
}
