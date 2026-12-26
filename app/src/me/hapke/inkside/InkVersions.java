package me.hapke.inkside;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ⋮ → Document → Earlier versions: the copies of the open document's handwriting that are
 * kept whenever something replaces it, to look through and put back.
 *
 * <p>They come from three places: what sync replaced on this device ({@code sync_backups/},
 * the newest few per document), this device's own copy when it could not be merged with
 * another device's ({@code doc_states_kept/}), and what the computer kept in its trash when an
 * upload replaced its copy (stale uploads, uploads that drop a good part of the ink, and one
 * every half hour while a document changes). Restoring is one undo step on the page, so the
 * handwriting it replaces comes back with Undo.
 */
final class InkVersions {
    private InkVersions() {}

    /** One kept copy: where it is and when it was the document's handwriting. */
    private static final class Version {
        final long at;
        final String where;
        /** On this device, or null when it is on the computer. */
        final File file;
        /** Its name in the computer's trash, when it is there. */
        final String trashName;
        String summary = "";

        Version(long at, String where, File file, String trashName) {
            this.at = at;
            this.where = where;
            this.file = file;
            this.trashName = trashName;
        }
    }

    static void show(MainActivity act) {
        if (act.canvas == null || !act.canvas.hasDocument()) {
            act.statusToastShort("Open a document first");
            return;
        }
        final String doc = act.canvas.getDocumentPath();
        final String name = act.docStore.sliceNameOf(doc);
        final List<Version> versions = new ArrayList<>();
        addLocal(versions, new File(act.docStore.profileDir(), "sync_backups"), name,
                "replaced by sync");
        addLocal(versions, act.docStore.keptDir(), name, "this device's copy, set aside");
        final boolean computer = act.bridge != null && act.computers.hasHost();
        if (!computer) {
            present(act, doc, versions);
            return;
        }
        act.bridge.listTrash(new BridgeClient.Callback<List<BridgeClient.TrashItem>>() {
            @Override
            public void onSuccess(List<BridgeClient.TrashItem> items) {
                if (act.isDead()) return;
                String original = RemoteSync.STATE_PREFIX + name;
                for (BridgeClient.TrashItem it : items) {
                    if (it.dir || !original.equals(it.original)) continue;
                    versions.add(new Version(it.deletedAt, "kept on " + act.computers.workspaceName(), null, it.name));
                }
                present(act, doc, versions);
            }

            @Override
            public void onError(String message) {
                if (!act.isDead()) present(act, doc, versions);
            }
        });
    }

    private static void addLocal(List<Version> out, File dir, String name, String where) {
        File[] files = dir.listFiles((d, n) -> n.endsWith("-" + name));
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.length() > 0) out.add(new Version(f.lastModified(), where, f, null));
        }
    }

    private static void present(MainActivity act, String doc, List<Version> versions) {
        if (versions.isEmpty()) {
            new M3Dialog.Builder(act)
                    .setTitle("Earlier versions")
                    .setMessage("No earlier version of the handwriting in " + Projects.projectDisplayName(doc)
                            + " has been kept yet. A copy is kept whenever sync or a merge replaces it.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        versions.sort((a, b) -> Long.compare(b.at, a.at));
        // What each holds, read off the UI thread (a copy can be several MB).
        new Thread(() -> {
            for (Version v : versions) {
                if (v.file == null) continue;
                try {
                    v.summary = summarize(new JSONObject(new String(LocalWorkspace.readAll(v.file), StandardCharsets.UTF_8)));
                } catch (Throwable t) {
                    v.summary = "unreadable";
                }
            }
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                CharSequence[] labels = new CharSequence[versions.size()];
                java.text.DateFormat fmt = java.text.DateFormat.getDateTimeInstance(
                        java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT);
                for (int i = 0; i < versions.size(); i++) {
                    Version v = versions.get(i);
                    labels[i] = fmt.format(new java.util.Date(v.at)) + "  ·  " + v.where
                            + (v.summary.isEmpty() ? "" : "  ·  " + v.summary);
                }
                new M3Dialog.Builder(act)
                        .setTitle("Earlier versions — tap to restore")
                        .setItems(labels, (d, which) -> confirm(act, doc, versions.get(which), labels[which]))
                        .setNegativeButton("Close", null)
                        .show();
            });
        }, "ink-versions").start();
    }

    static String summarize(JSONObject slice) {
        int strokes = count(slice, "strokes");
        int images = count(slice, "images");
        int texts = count(slice, "textFields");
        StringBuilder sb = new StringBuilder();
        sb.append(strokes).append(strokes == 1 ? " stroke" : " strokes");
        if (images > 0) sb.append(", ").append(images).append(images == 1 ? " image" : " images");
        if (texts > 0) sb.append(", ").append(texts).append(texts == 1 ? " text box" : " text boxes");
        return sb.toString();
    }

    private static int count(JSONObject o, String key) {
        org.json.JSONArray a = o.optJSONArray(key);
        return a != null ? a.length() : 0;
    }

    private static void confirm(MainActivity act, String doc, Version v, CharSequence label) {
        new M3Dialog.Builder(act)
                .setTitle("Restore this version?")
                .setMessage(label + "\n\nThe handwriting, images and text boxes now in the document are "
                        + "replaced by this version. Undo brings them back.")
                .setPositiveButton("Restore", (d, w) -> restore(act, doc, v))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void restore(MainActivity act, String doc, Version v) {
        new Thread(() -> {
            byte[] data;
            try {
                data = v.file != null ? LocalWorkspace.readAll(v.file)
                        : act.bridge.readTrashInkSync(v.trashName);
                if (!RemoteSync.wholeJson(data)) throw new java.io.IOException("the copy is incomplete");
            } catch (Exception e) {
                final String why = e.getMessage() != null ? e.getMessage() : "could not read it";
                act.runOnUiThread(() -> {
                    if (!act.isDead()) act.snackbar("Could not restore: " + why, false);
                });
                return;
            }
            final byte[] bytes = data;
            act.runOnUiThread(() -> {
                if (act.isDead() || act.canvas == null || !doc.equals(act.canvas.getDocumentPath())) return;
                try {
                    JSONObject slice = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    String of = slice.optString("documentPath", doc);
                    if (!of.isEmpty() && !of.equals(doc)) throw new IllegalStateException("that copy is of " + of);
                    act.canvas.restoreAnnotationsFrom(slice);
                    act.persistence.scheduleSave();
                    act.snackbar("Restored the version of " + new java.text.SimpleDateFormat("d MMM, HH:mm",
                            java.util.Locale.getDefault()).format(new java.util.Date(v.at)) + ". Undo brings back what was there.", false);
                } catch (Exception e) {
                    act.snackbar("Could not restore: " + (e.getMessage() != null ? e.getMessage() : "unreadable copy"), false);
                }
            });
        }, "ink-restore").start();
    }
}
