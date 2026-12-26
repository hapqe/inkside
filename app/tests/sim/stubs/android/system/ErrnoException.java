package android.system;

public final class ErrnoException extends Exception {
    public final int errno;

    public ErrnoException(String f, int errno) {
        super(f + " failed: " + errno);
        this.errno = errno;
    }
}
