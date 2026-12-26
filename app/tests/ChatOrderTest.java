package me.hapke.inkside;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The chat list's order (Conversations.listOrder). Run: run_chat_order_test.sh */
public class ChatOrderTest {
    static ChatSession chat(String id, long at, boolean pinned, String project) {
        ChatSession c = new ChatSession(id, id);
        c.updatedAt = at;
        c.pinned = pinned;
        c.projectPath = project;
        return c;
    }

    static long at(String local) {
        return java.time.LocalDateTime.parse(local).atZone(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli();
    }

    static void group(String want, long at, long now) {
        String got = Conversations.ageGroup(at, now);
        if (got.equals(want)) return;
        System.out.println("FAIL group: want " + want + ", got " + got);
        System.exit(1);
    }

    public static void main(String[] args) {
        List<ChatSession> l = new ArrayList<>(Arrays.asList(
                chat("old", 100, false, "tut"),
                chat("globalNew", 900, false, "."),
                chat("pinOld", 50, true, "tut"),
                chat("new", 800, false, "tut"),
                chat("pinNew", 300, true, "tut"),
                chat("globalOld", 10, false, ".")));
        l.sort(Conversations::listOrder);
        StringBuilder got = new StringBuilder();
        for (ChatSession c : l) got.append(c.id).append(' ');
        String want = "pinNew pinOld globalNew new old globalOld ";
        System.out.println(got);
        if (!got.toString().equals(want)) {
            System.out.println("FAIL want " + want);
            System.exit(1);
        }
        // The headings of the list.
        long now = at("2026-12-25T10:00");
        group("Today", at("2026-12-25T00:01"), now);
        group("Today", at("2026-12-25T12:00"), now); // another device's clock runs ahead
        group("Yesterday", at("2026-12-24T23:59"), now);
        group("Previous 7 days", at("2026-12-18T00:01"), now);
        group("Previous 30 days", at("2026-12-17T23:59"), now);
        group("November", at("2026-11-02T08:00"), now);
        group("December 2025", at("2025-12-25T10:00"), now);
        System.out.println("all passed");
    }
}
