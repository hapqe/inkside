package me.hapke.inkside;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The small rules behind sync on a bad network (run_reliability_rules_test.sh); all of them together: run_sync_sim.sh. */
public class ReliabilityRulesTest {
    static int failed;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    static BridgeClient.RemoteFile f(String p, long size, long at) {
        return new BridgeClient.RemoteFile(p, size, at, false);
    }

    static List<BridgeClient.RemoteFile> apply(List<BridgeClient.RemoteFile> before, String json) throws Exception {
        return BridgeClient.applyManifestDelta(before, new JSONObject(json));
    }

    static BridgeClient.RemoteFile find(List<BridgeClient.RemoteFile> l, String p) {
        for (BridgeClient.RemoteFile x : l) if (x.path.equals(p)) return x;
        return null;
    }

    static byte[] chat(String log) throws Exception {
        return new JSONObject().put("id", "x").put("log", log).toString().getBytes("UTF-8");
    }

    static boolean chatStays(String mine, String theirs) throws Exception {
        return RemoteSync.chatStays(chat(mine), chat(theirs));
    }

    public static void main(String[] args) throws Exception {
        // Chats: the outcome on one device must never undo the other's.
        ChatSync.Outcome same = ChatSync.Outcome.SAME, take = ChatSync.Outcome.TAKE, keep = ChatSync.Outcome.KEEP;
        check("same chat, same everything: nothing to do", ChatSync.decide("[1]", 5, "[1]", 5, true) == same);
        check("same chat and time, another model: the file's is taken, not sent back", ChatSync.decide("[1]", 5, "[1]", 5, false) == take);
        check("same log, the file newer: taken", ChatSync.decide("[1]", 5, "[1]", 6, false) == take);
        check("same log, the file older: this one stays", ChatSync.decide("[1]", 6, "[1]", 5, false) == keep);
        check("the file goes on from here: taken", ChatSync.decide("[1", 9, "[1,2", 5, true) == take);
        check("this device went on: stays", ChatSync.decide("[1,2", 5, "[1", 9, true) == keep);

        // The same question where sync itself settles it, whatever the clocks say.
        check("the longer of two that went on from each other stays", chatStays("a b", "a") && !chatStays("a", "a b"));
        check("both devices agree which of two keeps the chat", chatStays("a b", "a cc") != chatStays("a cc", "a b")
                && chatStays("a b", "a c") != chatStays("a c", "a b"));
        check("the same words: neither", RemoteSync.chatStays(chat("a"), chat("a")) == null);
        check("a chat split off has the same name wherever that is done", RemoteSync.splitChatId("x", "a b").equals(RemoteSync.splitChatId("x", "a b"))
                && !RemoteSync.splitChatId("x", "a b").equals(RemoteSync.splitChatId("x", "a c")));

        // The delta list.
        List<BridgeClient.RemoteFile> before = new ArrayList<>(List.of(f("a", 1, 1), f("b", 2, 2), f("c", 3, 3)));
        String b2 = "{\"path\":\"b\",\"size\":9,\"mtimeMs\":8}", d = "{\"path\":\"d\",\"size\":4,\"mtimeMs\":4}";
        List<BridgeClient.RemoteFile> out = apply(before, "{\"changed\":[" + b2 + "," + d + "],\"removed\":[\"a\"],\"count\":3}");
        check("changed, new and removed files are applied", out != null && out.size() == 3 && find(out, "a") == null
                && find(out, "b").size == 9 && find(out, "c").size == 3 && find(out, "d") != null);
        check("the list before is not touched", before.size() == 3 && find(before, "b").size == 2);
        check("a count that does not fit is refused", apply(before, "{\"changed\":[],\"removed\":[\"a\"],\"count\":3}") == null);
        check("a missing count is refused", apply(before, "{\"changed\":[],\"removed\":[]}") == null);
        check("a cut answer is refused", apply(before, "{\"changed\":[],\"count\":3}") == null);

        // Waiting.
        check("polls every 8 s while all is well, and after one failure", RemoteSync.pollGap(0) == 8_000 && RemoteSync.pollGap(1) == 8_000);
        long last = 0;
        boolean grows = true;
        for (int i = 0; i < 100; i++) {
            long g = RemoteSync.pollGap(i);
            grows &= g >= last && g <= 60_000;
            last = g;
        }
        check("...then less often, a minute at most", grows && last == 60_000);
        RemoteSync.Failure x = null;
        long[] want = {15, 30, 60, 120, 240, 480, 900, 900};
        boolean steps = true;
        for (long w : want) {
            x = RemoteSync.Failure.after(x, "no", 1_000);
            steps &= x.retryAt - 1_000 == w * 1_000;
        }
        for (int i = 0; i < 200; i++) x = RemoteSync.Failure.after(x, "no", 0);
        check("a file that fails waits 15 s … 15 min, however often it failed", steps && x.retryAt == 900_000);
        boolean in = true;
        for (int i = 0; i < 2_000; i++) {
            long g = BridgeClient.reconnectGap(i % 50);
            in &= g >= 1_600 && g <= 36_000;
        }
        check("reconnecting waits 2 to 30 s, give or take a fifth", in);
        check("a dead link is told from a refused file", RemoteSync.linkFailed(new java.net.ConnectException())
                && RemoteSync.linkFailed(new java.net.SocketTimeoutException()) && RemoteSync.linkFailed(new java.net.UnknownHostException())
                && !RemoteSync.linkFailed(new java.io.IOException("413")));
        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
