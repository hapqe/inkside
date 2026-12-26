package android.os;

public class ParcelFileDescriptor implements java.io.Closeable {
    public static final int MODE_READ_ONLY = 0x10000000;

    public static ParcelFileDescriptor open(java.io.File f, int mode) {
        return new ParcelFileDescriptor();
    }

    @Override
    public void close() {}
}
