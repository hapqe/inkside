package me.hapke.inkside;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Camera and Gallery, wherever something can be added: the explorer's + (into its folder), the
 * chat's + (with the next message) and a page's long-press menu (placed where it was pressed).
 * Camera writes the shot through {@link PhotoProvider}; Gallery is the system photo picker.
 * Where the result goes is kept in the preferences, so a camera app that pushed Inkside out of
 * memory still hands the photo to the right place.
 */
final class PhotoPicker {
    static final int REQ_CAMERA = 4120;
    static final int REQ_GALLERY = 4121;

    private static final String PREF_TARGET = "photo_target";
    private static final String PREF_SHOT = "photo_shot";

    /** Longest edge a photo for the chat keeps (as the canvas does, {@link ImageDecode}). */
    private static final int CHAT_MAX_EDGE = ImageDecode.MAX_EDGE;

    private final MainActivity act;

    PhotoPicker(MainActivity act) {
        this.act = act;
    }

    // ── Where the photos go ──────────────────────────────────────────────────────────────

    /** Into this workspace folder, as files. */
    static String toFolder(String dir) {
        return "folder\n" + (dir == null || dir.isEmpty() ? "." : dir);
    }

    /** Into the chat composer, with this role ("", "reference", "goal"). */
    static String toChat(String role) {
        return "chat\n" + (role == null ? "" : role);
    }

    /** Onto the open page at this world point. */
    static String toPage(float worldX, float worldY) {
        return "page\n" + worldX + "\n" + worldY;
    }

    // ── Starting ─────────────────────────────────────────────────────────────────────────

    void camera(String target) {
        File dir = PhotoProvider.dir(act);
        long now = System.currentTimeMillis();
        // Shots handed on before are read by now; keep the cache from filling up.
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) if (now - f.lastModified() > 24L * 3600_000L) f.delete();
        }
        String name = new java.text.SimpleDateFormat("'Photo' yyyy-MM-dd HH.mm.ss'.jpg'", Locale.ROOT)
                .format(new java.util.Date(now));
        File shot = new File(dir, name);
        Uri out = PhotoProvider.uriFor(shot);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, out);
        intent.setClipData(ClipData.newRawUri("photo", out));
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        remember(target, shot.getName());
        try {
            act.startActivityForResult(intent, REQ_CAMERA);
        } catch (ActivityNotFoundException e) {
            act.snackbar("No camera app on this device", false);
        }
    }

    /** @param several more than one photo may be picked (not for a page: one goes where pressed) */
    void gallery(String target, boolean several) {
        remember(target, null);
        Intent intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
        if (several) intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Math.min(20, MediaStore.getPickImagesMaxLimit()));
        try {
            act.startActivityForResult(intent, REQ_GALLERY);
            return;
        } catch (ActivityNotFoundException | NoSuchMethodError | NoClassDefFoundError ignored) {
            // No system photo picker (older Play system update): the document picker, images only.
        }
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("image/*");
        pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, several);
        try {
            act.startActivityForResult(pick, REQ_GALLERY);
        } catch (ActivityNotFoundException e) {
            act.snackbar("No gallery available", false);
        }
    }

    private void remember(String target, String shot) {
        prefs().edit().putString(PREF_TARGET, target).putString(PREF_SHOT, shot).apply();
    }

    private SharedPreferences prefs() {
        return act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ── Results ──────────────────────────────────────────────────────────────────────────

    /** @return true when this was a Camera or Gallery result (handled or cancelled) */
    boolean onResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAMERA && requestCode != REQ_GALLERY) return false;
        String target = prefs().getString(PREF_TARGET, null);
        String shotName = prefs().getString(PREF_SHOT, null);
        prefs().edit().remove(PREF_TARGET).remove(PREF_SHOT).apply();
        if (target == null || resultCode != MainActivity.RESULT_OK) return true;
        List<Uri> uris = new ArrayList<>();
        if (requestCode == REQ_CAMERA) {
            if (shotName == null) return true;
            File shot = new File(PhotoProvider.dir(act), shotName);
            if (!shot.isFile() || shot.length() == 0) {
                act.snackbar("The camera returned no photo", false);
                return true;
            }
            uris.add(PhotoProvider.uriFor(shot));
        } else if (data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
        }
        if (uris.isEmpty()) return true;
        String[] t = target.split("\n", -1);
        switch (t[0]) {
            case "folder":
                if (act.bridge == null) act.snackbar("Needs a connected computer", false);
                else act.transfers.uploadUris(t.length > 1 ? t[1] : ".", null, uris);
                break;
            case "chat":
                toComposer(uris, t.length > 1 ? t[1] : "");
                break;
            case "page":
                try {
                    toPage(uris.get(0), Float.parseFloat(t[1]), Float.parseFloat(t[2]));
                } catch (RuntimeException e) {
                    act.snackbar("Could not place the photo", false);
                }
                break;
            default:
                break;
        }
        return true;
    }

    private void toComposer(List<Uri> uris, String role) {
        new Thread(() -> {
            List<PendingAttachment> read = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (Uri u : uris) {
                String name = act.conversations.queryDisplayName(u);
                if (name == null || name.isEmpty()) name = "photo.jpg";
                try {
                    byte[] bytes = readAll(u);
                    String mime = act.getContentResolver().getType(u);
                    if (mime == null || !mime.startsWith("image/")) mime = "image/jpeg";
                    // A sideways or very large photo goes upright and at most 2048 px.
                    int degrees = exifRotation(bytes);
                    if (degrees != 0 || ImageDecode.wouldShrink(bytes, CHAT_MAX_EDGE)) {
                        Bitmap b = upright(bytes, CHAT_MAX_EDGE);
                        if (b != null) {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            b.compress(Bitmap.CompressFormat.JPEG, 90, out);
                            b.recycle();
                            bytes = out.toByteArray();
                            mime = "image/jpeg";
                            int dot = name.lastIndexOf('.');
                            name = (dot > 0 ? name.substring(0, dot) : name) + ".jpg";
                        }
                    }
                    PendingAttachment att = new PendingAttachment(name, mime, bytes, true);
                    att.role = role;
                    read.add(att);
                } catch (Exception e) {
                    failed.add(name + " (" + e.getMessage() + ")");
                }
            }
            act.runOnUiThread(() -> {
                act.addPendingAttachments(read, failed);
                if (!read.isEmpty() && act.chatCollapsed && act.chatView != null) act.chatView.toggleChatCollapsed();
            });
        }, "cc-photo-chat").start();
    }

    private void toPage(Uri uri, float worldX, float worldY) {
        new Thread(() -> {
            Bitmap b = null;
            try {
                b = upright(readAll(uri), ImageDecode.MAX_EDGE);
            } catch (Exception ignored) {
            }
            final Bitmap bmp = b;
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                if (bmp == null || act.canvas == null) {
                    act.snackbar("Could not place the photo", false);
                    return;
                }
                act.canvas.addImageBitmapAt(bmp, worldX, worldY);
                act.canvas.requestFocus();
                act.persistence.scheduleSave();
            });
        }, "cc-photo-page").start();
    }

    // ── Bytes ────────────────────────────────────────────────────────────────────────────

    private byte[] readAll(Uri uri) throws Exception {
        try (InputStream in = act.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("cannot read it");
            return Conversations.readAll(in, 40_000_000);
        }
    }

    /** Degrees a photo is turned by its EXIF tag (cameras often store it sideways). */
    static int exifRotation(byte[] bytes) {
        try {
            android.media.ExifInterface exif = new android.media.ExifInterface(new ByteArrayInputStream(bytes));
            switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL)) {
                case android.media.ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case android.media.ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case android.media.ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception | Error e) {
            return 0;
        }
    }

    /** Decoded at most {@code maxEdge} px, turned the way it was taken; null when unreadable. */
    static Bitmap upright(byte[] bytes, int maxEdge) {
        Bitmap b = ImageDecode.decode(bytes, maxEdge);
        int degrees = exifRotation(bytes);
        if (b == null || degrees == 0) return b;
        try {
            Matrix m = new Matrix();
            m.postRotate(degrees);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            return r;
        } catch (OutOfMemoryError oom) {
            return b;
        }
    }
}
