package me.hapke.inkside;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves the latest screenshot, and a picture of the latest canvas copy, so either can sit on
 * the clipboard as an image.
 */
public final class ScreenshotProvider extends ContentProvider {
    static final String AUTHORITY = "me.hapke.inkside.screenshots";
    static final Uri URI = Uri.parse("content://" + AUTHORITY + "/screenshot.png");

    static final String HANDWRITING_NAME = "handwriting.png";

    static File file(android.content.Context c) {
        return file(c, "screenshot.png");
    }

    static File handwritingFile(android.content.Context c) {
        return file(c, HANDWRITING_NAME);
    }

    /** A URI for one canvas copy: the generation tells a later copy from an earlier one. */
    static Uri handwritingUri(long generation) {
        return Uri.parse("content://" + AUTHORITY + "/" + HANDWRITING_NAME + "?g=" + generation);
    }

    private static File file(android.content.Context c, String name) {
        File dir = new File(c.getCacheDir(), "screenshots");
        dir.mkdirs();
        return new File(dir, name);
    }

    private File fileFor(Uri uri) {
        return HANDWRITING_NAME.equals(uri.getLastPathSegment())
                ? handwritingFile(getContext()) : file(getContext());
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only");
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "image/png"; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        File f = fileFor(uri);
        c.addRow(new Object[]{f.getName(), f.length()});
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
