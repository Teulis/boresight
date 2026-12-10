package com.boresight;

/**
 * Strip terminal escape sequences out of text that is about to be shown in a TextView.
 *
 * The console has no pseudo-terminal, but the programs it runs do not know that. Plenty
 * of them emit colour and cursor control anyway, and a TextView renders those as
 * literal rubbish: typing {@code clear} printed {@code [2J[H} and left the scrollback
 * exactly where it was, which looks like the command failed rather than like the screen
 * declining to move its cursor.
 *
 * Removing them is the honest option. Interpreting them means implementing a terminal —
 * a cursor, a cell grid, scroll regions — and a half-implemented one is worse than
 * none, because output would land in the wrong place instead of merely losing colour.
 *
 * No dependency on anything Android, so it can be tested on a desktop.
 *
 * One limitation, stated rather than hidden: this is stateless, so a sequence split
 * across two chunks of output has its tail printed. In practice the reader hands over
 * whole lines and escapes do not span them.
 */
public final class Ansi {

    private Ansi() { }

    private static final char ESC = 0x1B;
    private static final char BEL = 0x07;

    /** Text with escape sequences and stray control characters removed. */
    public static String strip(String s) {
        if (s == null || s.isEmpty()) return s;
        // Nothing to do for the overwhelmingly common case, and this runs on every
        // line of a logcat dump.
        if (s.indexOf(ESC) < 0 && s.indexOf('\r') < 0) return s;

        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);

            if (c == '\r') {
                // CRLF is just a line ending; a bare CR means "overwrite this line",
                // which without a cursor is best read as a new one.
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') { i++; continue; }
                out.append('\n');
                i++;
                continue;
            }

            if (c != ESC) { out.append(c); i++; continue; }

            if (i + 1 >= s.length()) break;         // a trailing ESC carries nothing
            char k = s.charAt(i + 1);

            if (k == '[') {
                // CSI: parameters and intermediates, then one final byte in @ to ~.
                int j = i + 2;
                while (j < s.length()) {
                    char p = s.charAt(j);
                    if (p >= '@' && p <= '~') { j++; break; }
                    j++;
                }
                i = j;
            } else if (k == ']') {
                // OSC: runs until BEL or the string terminator ESC \.
                int j = i + 2;
                while (j < s.length()) {
                    char p = s.charAt(j);
                    if (p == BEL) { j++; break; }
                    if (p == ESC && j + 1 < s.length() && s.charAt(j + 1) == '\\') {
                        j += 2;
                        break;
                    }
                    j++;
                }
                i = j;
            } else if (k == 'P' || k == 'X' || k == '^' || k == '_') {
                // DCS, SOS, PM, APC: all terminated by ESC \.
                int j = i + 2;
                while (j < s.length()) {
                    if (s.charAt(j) == ESC && j + 1 < s.length()
                            && s.charAt(j + 1) == '\\') {
                        j += 2;
                        break;
                    }
                    j++;
                }
                i = j;
            } else {
                // Two-character escape: ESC = , ESC > , ESC ( B and friends. The
                // charset ones take one more byte, which the loop drops next time
                // round only if it is not printable — so take it here.
                i += 2;
                if ((k == '(' || k == ')' || k == '*' || k == '+') && i < s.length()) i++;
            }
        }
        return out.toString();
    }

    /**
     * Did this text ask the screen to be cleared?
     *
     * {@code clear} and {@code reset} are real programs that exist on Android and do
     * nothing here, because clearing is the screen's job and the screen is not a
     * terminal. Spotting the sequence lets the console do what was asked instead of
     * swallowing it silently.
     */
    public static boolean asksForClear(String s) {
        if (s == null) return false;
        // ESC [ 2 J and ESC [ 3 J erase the display; ESC c is a full reset.
        return s.contains("\u001B[2J") || s.contains("\u001B[3J") || s.contains("\u001Bc");
    }
}
