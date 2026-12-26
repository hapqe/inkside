package me.hapke.inkside;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The explorer leaves out empty folders (LocalWorkspace.listFiles): folders with nothing,
 * only hidden files, or only empty subfolders. A folder the user just made stays until it
 * is filled; sync deletes prune the folders they empty. Run: run_empty_folders_test.sh.
 */
public class EmptyFoldersTest {
    static int failed;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    static void touch(File root, String rel) throws Exception {
        File f = new File(root, rel);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), "x".getBytes());
    }

    static List<String> list(LocalWorkspace ws, String path) throws Exception {
        List<String> got = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        ws.listFiles(path, new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                for (BridgeClient.FileEntry e : value.items) got.add(e.name);
                done.countDown();
            }

            @Override
            public void onError(String message) {
                System.out.println("error: " + message);
                done.countDown();
            }
        });
        done.await(5, TimeUnit.SECONDS);
        return got;
    }

    static String op(LocalWorkspace ws, String route, JSONObject body) throws Exception {
        String[] out = new String[1];
        CountDownLatch done = new CountDownLatch(1);
        ws.fsOp(route, body, new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String value) {
                out[0] = value;
                done.countDown();
            }

            @Override
            public void onError(String message) {
                out[0] = "error: " + message;
                done.countDown();
            }
        });
        done.await(5, TimeUnit.SECONDS);
        return out[0];
    }

    public static void main(String[] args) throws Exception {
        File base = Files.createTempDirectory("empty-folders").toFile();
        File root = new File(base, "workspace");
        touch(root, "P/.ccproject");
        touch(root, "P/doc.pdf");
        touch(root, "P/Full/a.md");
        touch(root, "P/OnlyHidden/.DS_Store");
        touch(root, "P/OnlyTmp/x.tmp");
        new File(root, "P/Empty").mkdirs();
        new File(root, "P/Nested/Deeper/Deepest").mkdirs();
        touch(root, "P/Nested2/Deeper/.hidden");
        touch(root, "P/DeepFile/a/b/c.txt");
        touch(root, "P/WithProject/Inner/.ccproject");

        LocalWorkspace ws = new LocalWorkspace(root, null);
        List<String> got = list(ws, "P");
        System.out.println("      " + got);
        check("folder with a file listed", got.contains("Full"));
        check("folder with a deep file listed", got.contains("DeepFile"));
        check("folder holding a project listed", got.contains("WithProject"));
        check("empty folder hidden", !got.contains("Empty"));
        check("folder with only hidden files hidden", !got.contains("OnlyHidden"));
        check("folder with only .tmp files hidden", !got.contains("OnlyTmp"));
        check("folder with only empty subfolders hidden", !got.contains("Nested"));
        check("folder with only empty+hidden subfolders hidden", !got.contains("Nested2"));
        check("files still listed", got.contains("doc.pdf"));

        // A new folder stays visible while empty, and keeps doing so across a restart.
        String made = op(ws, "/fs/mkdir", new JSONObject().put("parent", "P").put("name", "New"));
        check("mkdir worked", "P/New".equals(made));
        check("new empty folder listed", list(ws, "P").contains("New"));
        LocalWorkspace again = new LocalWorkspace(root, null);
        check("new empty folder still listed after a restart", list(again, "P").contains("New"));
        // ...and when renamed.
        String renamed = op(again, "/fs/rename", new JSONObject().put("path", "P/New").put("name", "Renamed"));
        check("rename worked", "P/Renamed".equals(renamed));
        List<String> afterRename = list(again, "P");
        check("renamed empty new folder listed", afterRename.contains("Renamed") && !afterRename.contains("New"));
        // A new folder inside the new folder.
        op(again, "/fs/mkdir", new JSONObject().put("parent", "P/Renamed").put("name", "Sub"));
        check("new folder inside a new folder listed", list(again, "P/Renamed").contains("Sub"));
        // Filled, then emptied again: no longer kept, so it disappears.
        touch(root, "P/Renamed/Sub/n.md");
        check("filled folder listed", list(again, "P/Renamed").contains("Sub"));
        list(again, "P");
        op(again, "/fs/delete", new JSONObject().put("path", "P/Renamed/Sub/n.md"));
        check("emptied folder (was new) hidden again", !list(again, "P/Renamed").contains("Sub"));

        // Moving the only file out leaves an empty folder: hidden.
        touch(root, "P/Mover/m.md");
        check("folder with a file listed", list(again, "P").contains("Mover"));
        op(again, "/fs/move", new JSONObject().put("from", "P/Mover/m.md").put("toDir", "P"));
        check("folder emptied by a move hidden", !list(again, "P").contains("Mover"));

        // Sync deleting the last file removes the folders it emptied, not the project.
        touch(root, "P/Synced/Inner/s.md");
        again.syncDelete("P/Synced/Inner/s.md");
        check("sync delete pruned the emptied folders", !new File(root, "P/Synced").exists());
        check("project kept", new File(root, "P").isDirectory());
        touch(root, "Q/.ccproject");
        touch(root, "Q/only.md");
        again.syncDelete("Q/only.md");
        check("empty project not pruned", new File(root, "Q").isDirectory());

        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
