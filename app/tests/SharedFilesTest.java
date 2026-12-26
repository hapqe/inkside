package me.hapke.inkside;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The explorer's Shared section on the device (LocalWorkspace.listSharedPdfs): every file
 * of the Shared project, and nothing loose beside it. Run: run_shared_files_test.sh.
 */
public class SharedFilesTest {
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

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("shared-files").toFile();
        touch(root, "Shared/.ccproject");
        touch(root, "Shared/Nested/.ccproject");
        touch(root, "Other/.ccproject");
        for (String p : new String[]{"Shared/Quick notes.md", "Shared/r.pdf", "Shared/pic.png",
                "Shared/sub/deep.txt", "Shared/x.tmp", "Shared/.hidden", "Shared/Nested/no.md",
                "Other/o.pdf", "Other/o.md", "Loose/l.pdf", "Loose/l.md", "top.pdf", "top.md",
                "Loose/Shared/.ccproject", "Loose/Shared/not.md"}) {
            touch(root, p);
        }
        LocalWorkspace ws = new LocalWorkspace(root, null);
        List<String> got = new ArrayList<>();
        List<String> kinds = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        ws.listSharedPdfs(new BridgeClient.Callback<List<BridgeClient.LibraryEntry>>() {
            @Override
            public void onSuccess(List<BridgeClient.LibraryEntry> value) {
                for (BridgeClient.LibraryEntry e : value) {
                    got.add(e.path);
                    kinds.add(e.path + "=" + e.kind);
                }
                done.countDown();
            }

            @Override
            public void onError(String message) {
                System.out.println("error: " + message);
                done.countDown();
            }
        });
        check("answered", done.await(5, TimeUnit.SECONDS));
        System.out.println("      " + got);
        check("Quick notes.md of Shared listed", got.contains("Shared/Quick notes.md"));
        check("image of Shared listed", got.contains("Shared/pic.png"));
        check("file in a subfolder of Shared listed", got.contains("Shared/sub/deep.txt"));
        check("PDF of Shared listed as pdf", kinds.contains("Shared/r.pdf=pdf"));
        check("other file listed as file", kinds.contains("Shared/pic.png=file"));
        check("loose PDFs not listed (everything loose lives in Shared now)", !got.contains("Loose/l.pdf") && !got.contains("top.pdf"));
        check("loose non-PDFs not listed", !got.contains("Loose/l.md") && !got.contains("top.md"));
        check("other projects not listed", !got.contains("Other/o.pdf") && !got.contains("Other/o.md"));
        check("project nested in Shared not listed", !got.contains("Shared/Nested/no.md"));
        check("a deeper project named Shared is not the Shared project", !got.contains("Loose/Shared/not.md"));
        check("marker, hidden and .tmp files not listed", !got.contains("Shared/.ccproject")
                && !got.contains("Shared/.hidden") && !got.contains("Shared/x.tmp"));
        check("nothing else", got.size() == 4);
        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
