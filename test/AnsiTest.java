import com.boresight.Ansi;

/**
 * Tests for the escape-sequence stripper.
 *
 * The failure mode is not a crash, it is a screen full of "[0;32m" that the user reads
 * as the app being broken. The other direction matters more: stripping too much eats
 * the output itself, and a line of a logcat dump that quietly loses its message is a
 * bug nobody will report because nobody will know.
 */
public class AnsiTest {

    private static final String ESC = "\u001B";
    private static int failures;

    public static void main(String[] args) {
        plainTextIsUntouched();
        colourIsRemoved();
        cursorControlIsRemoved();
        theClearRequestIsNoticed();
        carriageReturns();
        malformedSequencesDoNotEatTheRest();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("AnsiTest ok");
    }

    /** The common case, and the one that runs on every line of output. */
    private static void plainTextIsUntouched() {
        System.out.println("\n-- plain text --");
        same("ordinary output");
        same("64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.3 ms");
        same("  22 open   14 ms  ssh  SSH-2.0-OpenSSH_9.6");
        same("");
        check("null survives", Ansi.strip(null) == null);
        // Brackets and digits are not escapes without the ESC in front of them.
        same("[2J[H");
        same("a [0;32m b");
    }

    private static void colourIsRemoved() {
        System.out.println("\n-- colour --");
        is(ESC + "[0;32mgreen" + ESC + "[0m", "green");
        is(ESC + "[1;31merror" + ESC + "[0m: no", "error: no");
        is("before" + ESC + "[mafter", "beforeafter");
        is(ESC + "[38;5;208mtwo fifty six" + ESC + "[0m", "two fifty six");
    }

    private static void cursorControlIsRemoved() {
        System.out.println("\n-- cursor and screen --");
        is(ESC + "[2J" + ESC + "[H", "");
        is(ESC + "[2Ktext", "text");
        is("a" + ESC + "[10;20Hb", "ab");
        // OSC, which sets a window title and is terminated differently.
        is(ESC + "]0;a title\u0007kept", "kept");
        is(ESC + "]0;a title" + ESC + "\\kept", "kept");
        // Two-character escapes, including the charset ones that take a third byte.
        is("a" + ESC + "=b", "ab");
        is("a" + ESC + "(Bb", "ab");
    }

    private static void theClearRequestIsNoticed() {
        System.out.println("\n-- clear --");
        check("ESC[2J is a clear", Ansi.asksForClear(ESC + "[2J" + ESC + "[H"));
        check("ESC[3J is a clear", Ansi.asksForClear(ESC + "[3J"));
        check("ESC c is a reset", Ansi.asksForClear(ESC + "c"));
        check("colour alone is not", !Ansi.asksForClear(ESC + "[0;32mgreen"));
        check("plain text is not", !Ansi.asksForClear("clear"));
        check("null is not", !Ansi.asksForClear(null));
    }

    private static void carriageReturns() {
        System.out.println("\n-- carriage returns --");
        // CRLF is a line ending and must not become two.
        is("one\r\ntwo", "one\ntwo");
        // A bare CR means overwrite in place. Without a cursor the readable reading is
        // a new line; the alternative is both texts on top of each other.
        is("50%\r100%", "50%\n100%");
        is("trailing\r", "trailing\n");
    }

    /**
     * Output is read a line at a time, so a sequence should never be cut in half — but
     * a program can print a bare ESC, and that must not swallow the line.
     */
    private static void malformedSequencesDoNotEatTheRest() {
        System.out.println("\n-- malformed --");
        is("text" + ESC, "text");
        // An unterminated CSI runs to the end of the line, which is what a terminal
        // would also do. The point is that it returns rather than looping.
        is(ESC + "[0;32", "");
        is("a" + ESC + "]0;never ends", "a");
        is(ESC + "[", "");
    }

    private static void same(String s) {
        is(s, s);
    }

    private static void is(String in, String want) {
        String got = Ansi.strip(in);
        boolean ok = want == null ? got == null : want.equals(got);
        check("\"" + show(in) + "\" -> \"" + show(want) + "\""
                + (ok ? "" : "  but got \"" + show(got) + "\""), ok);
    }

    private static String show(String s) {
        if (s == null) return "null";
        return s.replace("\u001B", "<ESC>").replace("\n", "\\n")
                .replace("\r", "\\r").replace("\u0007", "<BEL>");
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
