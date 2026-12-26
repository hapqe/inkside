package me.hapke.inkside;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Parcelable;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Files shared to Inkside from another app (Android's share menu): each becomes a PDF in the
 * open project, or at the top of the workspace when no project is open. PDFs are copied as
 * they are; other documents are converted on the device first ({@link DocToPdf}). Formats that
 * cannot be converted (old binary Office files, Pages…) are kept as they are, so nothing shared
 * is lost. One PDF shared: it opens right away.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class ShareImport {
    private final MainActivity act;

    /** Bigger than this is refused (it would not fit in memory as a whole). */
    private static final int MAX_BYTES = 150_000_000;

    ShareImport(MainActivity act) {
        this.act = act;
    }

    /** Whether {@code intent} is a share this class takes. */
    static boolean isShare(Intent intent) {
        if (intent == null) return false;
        String a = intent.getAction();
        return Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a);
    }

    /** Shares copied by {@link IntentInbox}, waiting for the app: one folder per share. */
    static File inboxDir(Context ctx) {
        return new File(ctx.getFilesDir(), "share-inbox");
    }

    /**
     * Copies what {@code intent} shares into the inbox (run by {@link IntentInbox}, which holds
     * the permission to read it). Off the main thread. Returns how many items were kept.
     */
    static int stash(Context ctx, Intent intent) {
        lastStashError = null;
        if (!isShare(intent)) return 0;
        String type = intent.getType();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Parcelable> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Parcelable p : list) if (p instanceof Uri) uris.add((Uri) p);
        } else {
            Parcelable p = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) uris.add((Uri) p);
        }
        // Some apps hand over the files only as clip data.
        if (uris.isEmpty() && intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        File dir = new File(inboxDir(ctx), System.currentTimeMillis() + "-" + Integer.toHexString(intent.hashCode()));
        File tmp = new File(dir.getPath() + ".part");
        //noinspection ResultOfMethodCallIgnored
        tmp.mkdirs();
        JSONArray items = new JSONArray();
        int n = 0;
        for (Uri u : uris) {
            String name = displayNameOf(ctx, u);
            try {
                File f = new File(tmp, "item" + n);
                try (InputStream in = ctx.getContentResolver().openInputStream(u);
                     java.io.OutputStream out = new java.io.FileOutputStream(f)) {
                    if (in == null) throw new Exception("cannot read it");
                    byte[] buf = new byte[65536];
                    long total = 0;
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        out.write(buf, 0, r);
                        total += r;
                        if (total > MAX_BYTES) throw new Exception("too big (over " + (MAX_BYTES >> 20) + " MB)");
                    }
                }
                items.put(new JSONObject().put("file", f.getName()).put("name", name)
                        .put("mime", mimeOf(ctx, u, type)));
                n++;
            } catch (Throwable t) {
                android.util.Log.w("InksideShare", "could not copy " + name, t);
                try {
                    items.put(new JSONObject().put("name", name).put("error",
                            t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
                } catch (Exception ignored) {
                }
            }
        }
        if (uris.isEmpty()) {
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null && text.toString().trim().length() > 0) {
                try {
                    File f = new File(tmp, "item0");
                    java.nio.file.Files.write(f.toPath(), text.toString().getBytes(StandardCharsets.UTF_8));
                    items.put(new JSONObject().put("file", f.getName())
                            .put("name", textName(text.toString(), intent.getStringExtra(Intent.EXTRA_SUBJECT)))
                            .put("mime", "text/plain"));
                    n++;
                } catch (Exception e) {
                    android.util.Log.w("InksideShare", "could not keep the shared text", e);
                }
            }
        }
        if (n == 0) {
            // Nothing readable: say why now rather than leave a failure for the app to find.
            deleteTree(tmp);
            String why = items.length() > 0 ? items.optJSONObject(0).optString("error", "") : "";
            lastStashError = why.isEmpty() ? null : why;
            return 0;
        }
        try {
            java.nio.file.Files.write(new File(tmp, "items.json").toPath(),
                    items.toString().getBytes(StandardCharsets.UTF_8));
            // Complete only now: the app never takes half a share.
            if (!tmp.renameTo(dir)) throw new java.io.IOException("could not finish the share");
        } catch (Exception e) {
            android.util.Log.w("InksideShare", "could not stash the share", e);
            deleteTree(tmp);
            return 0;
        }
        return n;
    }

    /** Why the last {@link #stash} kept nothing, or null. */
    static volatile String lastStashError;

    private boolean importing;

    /** Takes in whatever waits in the inbox (onResume). */
    void importPending() {
        if (importing || act.workspace == null) return;
        File[] shares = inboxDir(act).listFiles(f -> f.isDirectory() && !f.getName().endsWith(".part"));
        if (shares == null || shares.length == 0) return;
        java.util.Arrays.sort(shares);
        importing = true;
        final String dir = targetDir();
        final String where = Projects.projectDisplayName(dir);
        act.statusToastShort("Importing into " + where + "…");
        new Thread(() -> {
            try {
                Projects.ensureSharedProjectSync(act.workspace, dir);
            } catch (Exception ignored) {
                // The files still land in the folder; the marker comes with the next try.
            }
            List<String> pdfs = new ArrayList<>();
            List<String> kept = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (File share : shares) {
                JSONArray items;
                try {
                    items = new JSONArray(new String(java.nio.file.Files.readAllBytes(
                            new File(share, "items.json").toPath()), StandardCharsets.UTF_8));
                } catch (Exception e) {
                    items = new JSONArray();
                }
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    String name = it.optString("name", "Shared");
                    if (it.has("error")) {
                        failed.add(name + ": " + it.optString("error"));
                        continue;
                    }
                    try {
                        byte[] data = java.nio.file.Files.readAllBytes(new File(share, it.optString("file")).toPath());
                        importOne(dir, name, it.optString("mime", ""), data, pdfs, kept);
                    } catch (Throwable t) {
                        android.util.Log.w("InksideShare", "import of " + name + " failed", t);
                        failed.add(name + ": " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
                    }
                }
                deleteTree(share);
            }
            act.runOnUiThread(() -> {
                importing = false;
                if (act.isDead()) return;
                act.refreshFileViews();
                if (act.allProjectsView != null && act.allProjectsView.getVisibility() == android.view.View.VISIBLE) {
                    act.allProjectsView.showAndReload();
                }
                String msg = summary(pdfs, kept, failed, where);
                if (!msg.isEmpty()) act.statusToast(msg);
                if (pdfs.size() == 1 && kept.isEmpty()) act.projects.openFromLibrary(pdfs.get(0));
            });
        }, "cc-share-import").start();
    }

    /** One file into {@code dir}: as a PDF when it is or can become one, else as it is. */
    private void importOne(String dir, String name, String mime, byte[] data,
                           List<String> pdfs, List<String> kept) throws Exception {
        // A file without an extension: let its type name the reader.
        if (DocToPdf.extension(name).isEmpty()) {
            String ext = DocToPdf.isPdf(data) ? "pdf"
                    : android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (ext != null && !ext.isEmpty()) name = name + "." + ext;
        }
        byte[] pdf;
        try {
            pdf = DocToPdf.isPdf(data) ? data : DocToPdf.convert(data, name, mime);
        } catch (DocToPdf.Unsupported u) {
            // Not convertible here: keep the file itself rather than lose it.
            kept.add(act.workspace.uploadFileSync(".".equals(dir) ? name : dir + "/" + name, data));
            return;
        }
        String target = (".".equals(dir) ? "" : dir + "/") + stemOf(name) + ".pdf";
        pdfs.add(act.workspace.uploadFileSync(target, pdf));
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** Where shared files go: the open project, or the Shared project (never loose). */
    private String targetDir() {
        return Projects.orShared(act.activeProjectPath);
    }

    private static String summary(List<String> pdfs, List<String> kept, List<String> failed, String where) {
        StringBuilder sb = new StringBuilder();
        if (pdfs.size() == 1) sb.append("Imported ").append(leaf(pdfs.get(0)));
        else if (pdfs.size() > 1) sb.append("Imported ").append(pdfs.size()).append(" PDFs");
        if (!kept.isEmpty()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(kept.size() == 1 ? leaf(kept.get(0)) + " kept as it is" : kept.size() + " files kept as they are")
                    .append(" (no PDF conversion for that type)");
        }
        if (sb.length() > 0) sb.append(" into ").append(where);
        if (!failed.isEmpty()) {
            if (sb.length() > 0) sb.append(" — ");
            sb.append("could not import ").append(failed.size() == 1 ? failed.get(0) : failed.size() + " files: " + failed.get(0));
        }
        return sb.toString();
    }

    private static String leaf(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String stemOf(String name) {
        int dot = name.lastIndexOf('.');
        String s = dot > 0 ? name.substring(0, dot) : name;
        return s.isEmpty() ? "Shared" : s;
    }

    /** A name for shared text: its subject or first line, short and safe as a file name. */
    private static String textName(String text, String subject) {
        String base = subject != null && !subject.trim().isEmpty() ? subject : text;
        base = base.trim();
        int nl = base.indexOf('\n');
        if (nl > 0) base = base.substring(0, nl);
        base = safeName(base);
        if (base.length() > 60) base = base.substring(0, 60).trim();
        return (base.isEmpty() ? "Shared text" : base) + ".txt";
    }

    /** No path separators or characters other systems (the computer's sync) refuse. */
    static String safeName(String name) {
        String s = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (s.startsWith(".")) s = s.substring(1);
        return s;
    }

    private static String displayNameOf(Context ctx, Uri uri) {
        String n = null;
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) n = c.getString(0);
        } catch (Exception ignored) {
        }
        if (n == null || n.trim().isEmpty()) n = uri.getLastPathSegment();
        n = n != null ? safeName(n) : "";
        return n.isEmpty() ? "Shared" : n;
    }

    private static String mimeOf(Context ctx, Uri uri, String sharedType) {
        String t = null;
        try {
            t = ctx.getContentResolver().getType(uri);
        } catch (Exception ignored) {
        }
        if (t == null || t.isEmpty() || t.equals("application/octet-stream")) t = sharedType;
        return t != null ? t.toLowerCase(Locale.ROOT) : "";
    }
}
