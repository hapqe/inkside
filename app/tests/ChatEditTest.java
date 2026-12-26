package me.hapke.inkside;

/** Run: run_chat_edit_test.sh */
public class ChatEditTest {
    static int failed;

    static void check(String what, Object got, Object want) {
        boolean same = got == null ? want == null : got.equals(want);
        if (!same) {
            failed++;
            System.out.println("FAIL " + what + ": got " + got + ", want " + want);
        } else {
            System.out.println("ok   " + what);
        }
    }

    static String body(String plain, int after) {
        ChatEdit.Found f = ChatEdit.find(plain, after);
        return f == null ? null : f.body;
    }

    static String kept(String plain, int after) {
        ChatEdit.Found f = ChatEdit.find(plain, after);
        return f == null ? null : plain.substring(0, f.cut);
    }

    public static void main(String[] args) {
        String chat = "you:\none\nagent:\n1\nyou:\ntwo\nlines\ntool:\nRead a\nagent:\n2\nyou:\nthree\nagent:\n3";
        check("last message", body(chat, 0), "three");
        check("last message: keep the rest", kept(chat, 0), "you:\none\nagent:\n1\nyou:\ntwo\nlines\ntool:\nRead a\nagent:\n2");
        check("middle message", body(chat, 1), "two\nlines");
        check("middle message: keep before", kept(chat, 1), "you:\none\nagent:\n1");
        check("first message", body(chat, 2), "one");
        check("first message: nothing left", kept(chat, 2), "");
        check("no such message", body(chat, 3), null);
        check("negative", body(chat, -1), null);
        check("empty chat", body("", 0), null);
        check("last with no reply yet", body("you:\na\nagent:\nx\nyou:\nb", 0), "b");
        check("attachment lines stay in the body", body("you:\nlook\n[[img:a.png:QUJD]]\nagent:\nok", 0),
                "look\n[[img:a.png:QUJD]]");
        check("a quoted label mid-line is not a block", body("you:\nsay you: hi\nagent:\nok", 0), "say you: hi");
        // Replies, as the chat shows them (agent + its steps are one).
        check("last reply", ChatEdit.findReply(chat, 0), "3");
        check("middle reply after steps", ChatEdit.findReply(chat, 1), "2");
        check("first reply", ChatEdit.findReply(chat, 2), "1");
        check("no such reply", ChatEdit.findReply(chat, 3), null);
        check("placeholder yields to text",
                ChatEdit.findReply("you:\na\nagent:\nhello\ntool:\nRead\nagent:\n\u2026 working", 0), "hello");
        check("only a placeholder", ChatEdit.findReply("you:\na\nagent:\n\u2026 working", 0), "");
        check("error splits replies", ChatEdit.findReply("agent:\nx\nerror:\nboom\nagent:\ny", 1), "x");
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }
}
