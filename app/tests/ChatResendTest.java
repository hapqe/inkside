package me.hapke.inkside;

/** Run: run_chat_resend_test.sh */
public class ChatResendTest {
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

    static String text(String plain) {
        ChatResend.Turn t = ChatResend.failedTurn(plain);
        return t == null ? null : t.text;
    }

    public static void main(String[] args) {
        check("answered turn", text("you:\nhi\nagent:\nhello"), null);
        check("agent error", text("you:\nhi\nagent:\nAgent error: boom"), "hi");
        check("stream error", text("you:\nhi\nagent:\nerror: connection reset"), "hi");
        check("status error", text("you:\nhi\nagent:\n(error)"), "hi");
        check("interrupted", text("you:\nhi\nagent:\n(interrupted — send again)"), "hi");
        check("host interrupted status", text("you:\nhi\nagent:\n(interrupted)"), "hi");
        check("not sent", text("you:\nhi\nagent:\n(not sent — Mac did not get this message; tap retry)"), "hi");
        check("cancelled is not a failure", text("you:\nhi\nagent:\n(cancelled)"), null);
        check("placeholder is not a failure", text("you:\nhi\nagent:\n…"), null);
        check("error row, no reply", text("you:\nhi\nerror:\nout of memory"), "hi");
        check("warn after failed reply",
                text("you:\nhi\nagent:\nerror: x\nwarn:\nstuck run cleared — send again"), "hi");
        check("reply with steps then error",
                text("you:\nhi\nagent:\nAgent error: x\ntool:\nread a.txt"), "hi");
        check("earlier failure, later success",
                text("you:\na\nagent:\nerror: x\nyou:\nb\nagent:\nfine"), null);
        check("last of several", text("you:\na\nagent:\nok\nyou:\nb\nc\nagent:\nerror: x"), "b\nc");
        check("no turn", text("agent:\nerror: x"), null);
        check("empty", text(""), null);

        ChatResend.Turn t = ChatResend.failedTurn(
                "you:\nlook at this\nAttached: notes.pdf\n[[img:shot.png:QUJD]]\nagent:\nerror: x");
        check("text without attachments", t.text, "look at this");
        check("image count", t.images.size(), 1);
        check("image name", t.images.get(0)[0], "shot.png");
        check("image data", t.images.get(0)[1], "QUJD");
        check("lost file", String.join(",", t.lost), "notes.pdf");

        ChatResend.Turn only = ChatResend.failedTurn("you:\nFolder: src\nagent:\n(error)");
        check("attachments only: empty text", only.text, "");
        check("attachments only: nothing to send", only.isEmpty(), true);
        check("attachments only: lost", String.join(",", only.lost), "src");

        check("own text line kept mid-message",
                text("you:\nReference: chapter 2\nplease explain\nagent:\nerror: x"),
                "Reference: chapter 2\nplease explain");

        System.out.println(failed == 0 ? "all passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
