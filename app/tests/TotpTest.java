package me.hapke.inkside;

public final class TotpTest {
    private static int failed = 0;

    private static void check(String what, String got, String want) {
        if (!want.equals(got)) {
            failed++;
            System.out.println("FAIL " + what + ": " + got + " (want " + want + ")");
        }
    }

    private static void fails(String entered) {
        try {
            Totp.parse(entered);
            failed++;
            System.out.println("FAIL accepted: " + entered);
        } catch (Exception expected) {
        }
    }

    public static void main(String[] args) throws Exception {
        // RFC 6238 appendix B: "12345678901234567890" (Base32 GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ), 8 digits.
        String b32 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
        Totp t8 = Totp.parse("otpauth://totp/x?secret=" + b32 + "&digits=8");
        check("59", t8.code(59_000L), "94287082");
        check("1111111109", t8.code(1111111109_000L), "07081804");
        check("1111111111", t8.code(1111111111_000L), "14050471");
        check("1234567890", t8.code(1234567890_000L), "89005924");
        check("2000000000", t8.code(2000000000_000L), "69279037");
        check("20000000000", t8.code(20000000000_000L), "65353130");
        // SHA256 with its 32-byte seed.
        String b32_256 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA";
        Totp s256 = Totp.parse("otpauth://totp/TU%20Wien:me?secret=" + b32_256 + "&algorithm=SHA256&digits=8&period=30&issuer=TU");
        check("sha256 59", s256.code(59_000L), "46119246");
        // Plain secret as Aegis shows it: lower case, spaces, 6 digits.
        Totp t6 = Totp.parse("gezd gnbv gy3t qojq gezd gnbv gy3t qojq");
        check("6 digits", t6.code(59_000L), "287082");
        check("left", String.valueOf(t6.secondsLeft(59_000L)), "1");
        check("left2", String.valueOf(t6.secondsLeft(60_000L)), "30");
        fails("");
        fails("not base32 1");
        fails("otpauth://hotp/x?secret=" + b32);
        fails("otpauth://totp/x?issuer=y");
        fails("otpauth://totp/x?secret=" + b32 + "&algorithm=MD5");
        fails("ABCD");
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("TOTP: all passed");
    }
}
