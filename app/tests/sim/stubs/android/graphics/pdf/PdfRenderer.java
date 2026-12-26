package android.graphics.pdf;

/** Every PDF in the simulator is 12 A4 pages. */
public final class PdfRenderer implements AutoCloseable {
    public PdfRenderer(android.os.ParcelFileDescriptor fd) {}

    public int getPageCount() {
        return 12;
    }

    public Page openPage(int i) {
        return new Page();
    }

    @Override
    public void close() {}

    public final class Page implements AutoCloseable {
        public int getWidth() {
            return 595;
        }

        public int getHeight() {
            return 842;
        }

        @Override
        public void close() {}
    }
}
