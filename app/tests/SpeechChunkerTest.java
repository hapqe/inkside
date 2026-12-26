package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;

/** Run: run_speech_chunker_test.sh */
public class SpeechChunkerTest {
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

    /** Streams {@code full} in steps of {@code step} characters, taking a piece after each. */
    static List<String> stream(String full, int step) {
        SpeechChunker c = new SpeechChunker();
        List<String> out = new ArrayList<>();
        for (int i = step; i < full.length() + step; i += step) {
            c.update(full.substring(0, Math.min(i, full.length())));
            String p = c.next();
            if (p != null) out.add(p);
        }
        c.close(full);
        String p;
        while ((p = c.next()) != null) out.add(p);
        return out;
    }

    static String joined(List<String> l) {
        return String.join("", l);
    }

    static String first(String sofar) {
        SpeechChunker c = new SpeechChunker();
        c.update(sofar);
        return c.next();
    }

    public static void main(String[] args) {
        check("nothing finished yet", first("Hallo, ich bin"), null);
        check("first sentence goes before its line ends", first("Das ist der erste Satz. Und dann"),
                "Das ist der erste Satz. ");
        check("a sentence needs the next one begun", first("Das ist der erste Satz."), null);
        check("a finished line goes whole", first("Erste Zeile ohne Punkt\nzwei"), "Erste Zeile ohne Punkt\n");
        check("abbreviation is no sentence end", first("Nimm zum Beispiel z. B. die Zahl"), null);
        check("Dr. is no sentence end", first("Frag mal Dr. Müller danach"), null);
        check("number is no sentence end", first("Es kostet ca. 5 Euro und"), null);
        check("lower case after a dot", first("Das ist usw. die Sache"), null);
        check("inline math not split", first("Sei $x. Y$ gegeben und"), null);
        check("inline math closed is fine", first("Sei $x$ gegeben hier. Dann"), "Sei $x$ gegeben hier. ");
        check("emphasis not split", first("Das ist **wichtig. Sehr** wirklich"), null);
        check("link not split", first("Siehe [die Seite. Hier](http://a.b) und"), null);
        check("code block waits for its end", first("Hier:\n```\nx = 1.\n"), "Hier:\n");
        check("open code block not cut inside", first("```\nx = 1. Y\nmore\n"), null);
        check("code block whole once closed", first("```\nx\n```\nNach"), "```\nx\n```\n");
        check("display math waits", first("$$\na. B\n"), null);
        check("display math whole", first("$$\na\n$$\nweiter"), "$$\na\n$$\n");
        check("environment waits", first("\\begin{align}\na &= b. C\n"), null);
        check("environment whole", first("\\begin{align}\na\n\\end{align}\nweiter"), "\\begin{align}\na\n\\end{align}\n");
        check("table row waits for its line", first("| a. B | c"), null);
        check("short sentence waits", first("Ja. Nein"), null);

        String reply = "Klar, hier ist der Plan. Zuerst schauen wir uns das an.\n\n"
                + "1. Erster Punkt mit $x^2$.\n2. Zweiter Punkt.\n\n"
                + "```java\nint x = 1. Y;\n```\n\n"
                + "Am Ende: **fertig**. Das war es.";
        for (int step : new int[]{1, 3, 7, 50, 1000}) {
            List<String> pieces = stream(reply, step);
            check("step " + step + ": all of it, in order", joined(pieces).replaceAll("\\s+", " "), reply.replaceAll("\\s+", " "));
            boolean splitCode = false;
            for (String p : pieces) if (p.contains("```java") != p.contains("Y;\n```")) splitCode = true;
            check("step " + step + ": code block in one piece", splitCode, false);
        }
        check("streamed char by char: first piece is the first sentence",
                stream(reply, 1).get(0), "Klar, hier ist der Plan. ");

        // Ready text goes as one piece when asked for later.
        SpeechChunker c = new SpeechChunker();
        c.update("Eins ist hier.\nZwei ist da.\nDrei kommt");
        check("ready lines go together", c.next(), "Eins ist hier.\nZwei ist da.\n");
        check("then nothing until more", c.next(), null);
        c.close(null);
        check("closed: the rest", c.next(), "Drei kommt");
        check("exhausted", c.exhausted(), true);

        // A very long reply is cut into pieces of at most about MAX_PIECE.
        StringBuilder lng = new StringBuilder();
        for (int i = 0; i < 200; i++) lng.append("Zeile Nummer ").append(i).append(" ist hier.\n");
        List<String> lp = stream(lng.toString(), 5000);
        boolean small = true;
        for (String p : lp) if (p.length() > SpeechChunker.MAX_PIECE) small = false;
        check("long reply: pieces stay small", small, true);
        check("long reply: all of it", joined(lp), lng.toString());

        // Written again shorter: nothing is spoken twice, it waits for new text.
        SpeechChunker r = new SpeechChunker();
        r.update("Erster langer Satz hier. Zweiter");
        check("rewrite: first", r.next(), "Erster langer Satz hier. ");
        r.update("Kurz");
        check("rewrite: shorter text waits", r.next(), null);

        // Professor mode: commands are not read, a piece ends at one, and each comes when its piece does.
        SpeechChunker d = new SpeechChunker();
        d.update("Schau auf den Kreis. [[circle 500 400 200]]Er ist der Zustandsraum. Jetzt [[arrow 500 400 700 300]]kommt der Vektor. Und");
        check("professor: up to the first command", d.next(), "Schau auf den Kreis. ");
        check("professor: no command before it", d.marksUpTo(d.lastPieceStart()).size(), 0);
        String p2 = d.next();
        check("professor: piece after the command, cut at the next", p2, "Er ist der Zustandsraum. Jetzt ");
        List<ProfessorScript.Mark> m1 = d.marksUpTo(d.lastPieceStart());
        check("professor: the circle comes with it", m1.size() == 1 ? m1.get(0).word + " " + m1.get(0).args : null,
                "circle 500 400 200");
        check("professor: next piece", d.next(), "kommt der Vektor. ");
        check("professor: the arrow with it", d.marksUpTo(d.lastPieceStart()).size(), 1);
        d.close("Schau auf den Kreis. [[circle 500 400 200]]Er ist der Zustandsraum. Jetzt [[arrow 500 400 700 300]]kommt der Vektor. Und fertig. [[math 100 100 r \\to 0]]");
        check("professor: the rest", d.next(), "Und fertig. ");
        check("professor: nothing more to say", d.next(), null);
        check("professor: the last command at the end", d.marksUpTo(-1).size(), 1);
        check("professor: read aloud never says a command", joined(stream("Eins. [[point 1 2]] Zwei. [[math 0 0 x^2]]", 3)), "Eins.  Zwei. ");

        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }
}
