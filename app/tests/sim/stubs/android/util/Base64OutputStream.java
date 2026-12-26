package android.util;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

public class Base64OutputStream extends FilterOutputStream {
    private final OutputStream enc;

    public Base64OutputStream(OutputStream out, int flags) {
        super(out);
        // Closing ends the encoding, not the stream under it (NO_CLOSE).
        enc = java.util.Base64.getEncoder().wrap(new FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int o, int n) throws IOException {
                out.write(b, o, n);
            }

            @Override
            public void close() {}
        });
    }

    @Override
    public void write(int b) throws IOException {
        enc.write(b);
    }

    @Override
    public void write(byte[] b, int o, int n) throws IOException {
        enc.write(b, o, n);
    }

    @Override
    public void close() throws IOException {
        enc.close();
    }
}
