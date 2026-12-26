package me.hapke.inkside;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * One clipboard for the whole app: handwriting copied on the canvas, a screenshot, and text or
 * images copied anywhere else. Whatever was copied last is what every paste brings — the canvas,
 * the chat and other apps alike. A canvas copy goes onto the system clipboard as a picture of
 * itself; pasted back onto a canvas it comes in as the handwriting, not as that picture.
 * Also the canvas long-press menu. Split out of {@link MainActivity}; reaches shared state
 * through {@code act}.
 */
final class CanvasPaste {
    private final MainActivity act;
    /** Counts canvas copies; the system clipboard holds the URI of the newest. */
    private long handwritingGen;
    /** URI of the canvas copy on the system clipboard (null before the first copy). */
    private Uri handwritingUri;
    /** A canvas copy whose picture is still being written: it is already the newest copy. */
    private boolean publishing;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;

    CanvasPaste(MainActivity act) {
        this.act = act;
    }

    /** Copying anything else (another app, PDF text) withdraws the chat's offer of the last picture. */
    void start() {
        ClipboardManager cm = clipboard();
        if (cm == null || clipListener != null) return;
        clipListener = () -> {
            if (act.isDead() || act.offeredClipImage == null || publishing) return;
            ClipData clip = primaryClip();
            if (clip == null || isOwnPicture(clip)) return;
            act.offeredClipImage = null;
            if (act.conversations != null) act.conversations.refreshAttachRow();
        };
        cm.addPrimaryClipChangedListener(clipListener);
    }

    void stop() {
        ClipboardManager cm = clipboard();
        if (cm != null && clipListener != null) cm.removePrimaryClipChangedListener(clipListener);
        clipListener = null;
    }

    private ClipboardManager clipboard() {
        return (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
    }

    private ClipData primaryClip() {
        try {
            ClipboardManager cm = clipboard();
            if (cm == null || !cm.hasPrimaryClip()) return null;
            return cm.getPrimaryClip();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Uri firstUri(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) return null;
        return clip.getItemAt(0).getUri();
    }

    /** The clip is the newest canvas copy. */
    private boolean isHandwriting(ClipData clip) {
        return handwritingUri != null && handwritingUri.equals(firstUri(clip));
    }

    /** The clip is a picture this app put there: a screenshot or a canvas copy. */
    private boolean isOwnPicture(ClipData clip) {
        Uri u = firstUri(clip);
        return u != null && (ScreenshotProvider.URI.equals(u) || isHandwriting(clip));
    }

    /**
     * What the canvas just copied becomes the clipboard: a picture of it goes onto the system
     * clipboard (and is offered to the chat), so the next paste anywhere brings this copy.
     */
    void publishCanvasCopy() {
        if (act.canvas == null) return;
        final Bitmap bmp = act.canvas.renderCanvasClipboard(1600);
        final long gen = ++handwritingGen;
        handwritingUri = ScreenshotProvider.handwritingUri(gen);
        publishing = true;
        if (bmp == null) {
            publishing = false;
            return;
        }
        new Thread(() -> {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
            bmp.recycle();
            final byte[] png = bos.toByteArray();
            boolean saved = false;
            File out = ScreenshotProvider.handwritingFile(act);
            File tmp = new File(out.getPath() + ".tmp");
            try (FileOutputStream fo = new FileOutputStream(tmp)) {
                fo.write(png);
                fo.getFD().sync();
                saved = tmp.renameTo(out);
            } catch (Exception ignored) {
                // The canvas still pastes it; only the system clipboard misses the picture.
            }
            final boolean onClipboard = saved;
            act.runOnUiThread(() -> {
                if (gen != handwritingGen) return; // a newer copy took over
                if (!act.isDead()) {
                    if (onClipboard) {
                        try {
                            ClipboardManager cm = clipboard();
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newUri(act.getContentResolver(),
                                        "Handwriting", handwritingUri));
                            }
                        } catch (RuntimeException ignored) {
                            // Stays pasteable on the canvas.
                        }
                    }
                    act.offeredClipImage = png;
                    act.offeredClipName = ScreenshotProvider.HANDWRITING_NAME;
                    if (act.conversations != null) act.conversations.refreshAttachRow();
                }
                publishing = false;
            });
        }, "canvas-copy").start();
    }

    /** The canvas copy is what was copied last (or the system clipboard holds nothing). */
    private boolean canvasCopyIsNewest(ClipData clip) {
        if (act.canvas == null || !act.canvas.hasCanvasClipboard()) return false;
        if (publishing || clip == null) return true;
        return isHandwriting(clip);
    }

    /**
     * Paste whatever was copied last at a world point: the canvas copy as handwriting, else the
     * system clipboard's image, else its text as a text box. Places nothing for an empty clipboard.
     */
    boolean pasteAt(float worldX, float worldY) {
        if (act.canvas == null) return false;
        ClipData clip = primaryClip();
        if (canvasCopyIsNewest(clip)) return act.canvas.pasteClipboardAt(worldX, worldY);
        if (tryPasteImageAt(worldX, worldY)) return true;
        if (act.canvas.hasDocument() && tryPasteTextAt(worldX, worldY)) return true;
        // Neither image nor text came out of the system clipboard: the last canvas copy still can.
        return act.canvas.hasCanvasClipboard() && act.canvas.pasteClipboardAt(worldX, worldY);
    }

    /** Long-press paste: place clipboard image at world coordinates. */
    private boolean tryPasteImageAt(float worldX, float worldY) {
        if (act.canvas == null) return false;
        Bitmap bmp = loadClipboardBitmap(true);
        if (bmp == null) return false;
        act.canvas.addImageBitmapAt(bmp, worldX, worldY);
        act.canvas.clearImagePasteArm();
        act.canvas.requestFocus();
        return true;
    }

    private boolean clipboardHasPasteableContent() {
        if (act.canvas != null && act.canvas.hasCanvasClipboard()) return true;
        ClipData clip = primaryClip();
        if (clip == null) return false;
        if (loadClipboardBitmap(true) != null) return true;
        for (int i = 0; i < clip.getItemCount(); i++) {
            CharSequence t = clip.getItemAt(i).coerceToText(act);
            if (t != null && t.toString().trim().length() > 0) return true;
        }
        return false;
    }

    boolean tryPasteTextAt(float worldX, float worldY) {
        if (act.canvas == null) return false;
        ClipData clip = primaryClip();
        if (clip == null) return false;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clip.getItemCount(); i++) {
            CharSequence t = clip.getItemAt(i).coerceToText(act);
            if (t == null) continue;
            String s = t.toString();
            if (s.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        if (sb.length() == 0) return false;
        act.canvas.addTextFieldWithText(sb.toString(), worldX, worldY);
        act.canvas.requestFocus();
        return true;
    }

    private float canvasCtxWorldX;
    private float canvasCtxWorldY;
    private int canvasCtxPageIndex = -1;

    void showCanvasLongPressMenu(float worldX, float worldY,
                                         float screenX, float screenY) {
        if (act.canvas == null || act.isDead()) return;
        // Long-press on PDF text selects it (handles + Copy / Add to chat).
        if (act.pdfTextSelection != null && act.canvas.supportsPdfTextSelection()
                && act.pdfTextSelection.selectWordAt(worldX, worldY)) {
            return;
        }
        canvasCtxWorldX = worldX;
        canvasCtxWorldY = worldY;
        canvasCtxPageIndex = act.canvas.documentPageIndexAt(worldY);
        final boolean canPaste = clipboardHasPasteableContent();
        final boolean canDelete = act.canvas.canDeleteDocumentPage(canvasCtxPageIndex);
        final boolean canInsert = act.pageOrganizer.canInsertBlankPage(canvasCtxPageIndex);
        M3Menu menu = new M3Menu(act);
        if (canPaste) {
            menu.add(R.drawable.ic_paste, "Paste", () -> {
                if (pasteAt(canvasCtxWorldX, canvasCtxWorldY)) act.persistence.scheduleSave();
            });
        }
        // A photo placed where the page was pressed, as a pasted image is.
        final float px = canvasCtxWorldX;
        final float py = canvasCtxWorldY;
        menu.add(R.drawable.ic_photo_camera, "Camera",
                () -> act.photos.camera(PhotoPicker.toPage(px, py)));
        menu.add(R.drawable.ic_image, "Gallery",
                () -> act.photos.gallery(PhotoPicker.toPage(px, py), false));
        if (canInsert) {
            if (!menu.isEmpty()) menu.divider();
            final int page = canvasCtxPageIndex;
            menu.add(R.drawable.ic_page_add_above, "Add page above",
                    () -> act.pageOrganizer.insertBlankPage(page, false));
            menu.add(R.drawable.ic_page_add_below, "Add page below",
                    () -> act.pageOrganizer.insertBlankPage(page, true));
        }
        if (canDelete) {
            if (!menu.isEmpty()) menu.divider();
            menu.addDestructive(R.drawable.ic_delete, "Delete page",
                    () -> act.documents.deleteDocumentPageAt(canvasCtxPageIndex));
        }
        int[] canvasLoc = new int[2];
        act.canvas.getLocationOnScreen(canvasLoc);
        menu.showAt(act.canvas, canvasLoc[0] + screenX, canvasLoc[1] + screenY);
    }

    Bitmap loadClipboardBitmap(boolean allowAnyUri) {
        ClipData clip = primaryClip();
        if (clip == null) return null;

        Uri imageUri = findClipboardImageUri(clip, allowAnyUri);
        if (imageUri != null) {
            Bitmap bmp = decodeBitmapFromUri(imageUri);
            if (bmp != null) return bmp;
        }

        // Some OEMs expose image/* without a URI we already tried — scan every item.
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            Uri uri = item.getUri();
            if (uri == null && item.getIntent() != null) {
                uri = item.getIntent().getData();
            }
            if (uri != null) {
                Bitmap bmp = decodeBitmapFromUri(uri);
                if (bmp != null) return bmp;
            }
        }
        return null;
    }

    private static boolean clipHasImageMime(ClipData clip) {
        if (clip.getDescription() == null) return false;
        for (int i = 0; i < clip.getDescription().getMimeTypeCount(); i++) {
            String mime = clip.getDescription().getMimeType(i);
            if (mime != null && mime.startsWith("image/")) return true;
        }
        return false;
    }

    private Uri findClipboardImageUri(ClipData clip, boolean armed) {
        if (!armed && !clipHasImageMime(clip)) {
            // Still accept URIs that resolve to image/* via content resolver.
        }
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            Uri uri = item.getUri();
            if (uri != null) {
                String mime = act.conversations.guessMime(clip, i, uri);
                if (mime != null && mime.startsWith("image/")) return uri;
                if (armed) return uri;
            }
            if (item.getIntent() != null && item.getIntent().getData() != null) {
                Uri intentUri = item.getIntent().getData();
                String mime = act.conversations.guessMime(clip, i, intentUri);
                if (mime != null && mime.startsWith("image/")) return intentUri;
                if (armed) return intentUri;
            }
        }
        return null;
    }

    private Bitmap decodeBitmapFromUri(Uri uri) {
        try {
            try (InputStream in = act.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                return ImageDecode.decode(Conversations.readAll(in, 40_000_000));
            }
        } catch (Exception e) {
            act.conversations.appendChat("warn", "image paste failed: " + e.getMessage());
            return null;
        }
    }
}
