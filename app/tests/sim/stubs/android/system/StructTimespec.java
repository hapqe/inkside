package android.system;

public final class StructTimespec {
    public final long tv_sec, tv_nsec;

    StructTimespec(long s, long n) {
        tv_sec = s;
        tv_nsec = n;
    }
}
