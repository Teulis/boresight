import com.boresight.Update;

/**
 * Tests for the version comparison behind the update check.
 *
 * Written after the check offered a downgrade. It compared tags for inequality, so a
 * published release that was *behind* the running build counted as an update: a phone
 * on 2026.11.26.19 was told "Update available: v2026.11.26.18 has been released".
 * That is now the normal case rather than a freak one, because builds reach the private
 * repository first and the public listing lags.
 *
 * Direction is the whole point, so every case below asserts a sign, not a difference.
 */
public class UpdateTest {

    private static int failures;

    public static void main(String[] args) {
        sameRelease();
        newerReleases();
        olderReleases();
        numericNotAlphabetic();
        missingSegments();
        oddInput();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("UpdateTest ok");
    }

    private static void sameRelease() {
        System.out.println("\n-- the same release --");
        same("v2026.11.26.19", "2026.11.26.19");
        same("2026.11.26.19", "2026.11.26.19");
        same("V2026.11.26.19", "2026.11.26.19");
        same(" v2026.11.26.19 ", "2026.11.26.19");
    }

    private static void newerReleases() {
        System.out.println("\n-- the tag is newer --");
        newer("v2026.11.26.20", "2026.11.26.19");
        newer("v2026.11.27.1", "2026.11.26.19");
        newer("v2026.12.1.1", "2026.11.26.19");
        newer("v2027.1.1.1", "2026.11.26.19");
    }

    /** The case that produced the bug. A downgrade must never read as an update. */
    private static void olderReleases() {
        System.out.println("\n-- the tag is older, which is not an update --");
        older("v2026.11.26.18", "2026.11.26.19");
        older("v2026.11.25.99", "2026.11.26.19");
        older("v2025.1.1.1", "2026.11.26.19");
    }

    /**
     * As text, "9" sorts after "18". The old code's comment assumed the tags were
     * safely ordered by their own text; they are not, and the day a build number
     * crosses ten the text ordering reverses.
     */
    private static void numericNotAlphabetic() {
        System.out.println("\n-- numbers compare as numbers --");
        newer("v2026.11.26.18", "2026.11.26.9");
        older("v2026.11.26.9", "2026.11.26.18");
        newer("v2026.11.26.100", "2026.11.26.99");
        // Months and days too: 2026.9.x is before 2026.11.x.
        newer("v2026.11.1.1", "2026.9.30.9");
    }

    private static void missingSegments() {
        System.out.println("\n-- a missing trailing segment is zero --");
        same("v2026.11.26.0", "2026.11.26");
        same("v2026.11.26", "2026.11.26.0");
        newer("v2026.11.26.1", "2026.11.26");
        older("v2026.11.26", "2026.11.26.1");
    }

    private static void oddInput() {
        System.out.println("\n-- odd input --");
        check("null tag is not an update", Update.compare(null, "2026.11.26.19") < 0);
        check("null running sorts the other way", Update.compare("v1", null) > 0);
        check("both null is equal", Update.compare(null, null) == 0);
        // A non-numeric segment falls back to text rather than throwing.
        check("a suffix does not throw",
                Update.compare("v1.2.3-beta", "1.2.3") != 0);
        check("an empty tag is handled", Update.compare("", "1.2.3") < 0);
    }

    private static void same(String tag, String running) {
        sign("=", tag, running, 0);
    }

    private static void newer(String tag, String running) {
        sign(">", tag, running, 1);
    }

    private static void older(String tag, String running) {
        sign("<", tag, running, -1);
    }

    private static void sign(String op, String tag, String running, int want) {
        int got = Update.compare(tag, running);
        int norm = got == 0 ? 0 : (got < 0 ? -1 : 1);
        check(tag + "  " + op + "  " + running
                + (norm == want ? "" : "   but got " + got), norm == want);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
