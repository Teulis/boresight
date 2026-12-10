import com.boresight.Builtin;
import com.boresight.Net;

/**
 * Tests for the console's command parser.
 *
 * The risk here is the opposite of the noise filter's. A line the parser wrongly claims
 * never reaches the shell, so a real program becomes "not wired up"; a port spec parsed
 * loosely turns a typo into sixty thousand connections to someone's network. Both
 * failures are quiet, and both are somebody else's problem rather than ours.
 */
public class BuiltinTest {

    private static int failures;

    public static void main(String[] args) {
        onlyOurNamesAreClaimed();
        hostIsRequiredWhereItMatters();
        portSpecs();
        rangesAreBounded();
        composedLinesAreRefusedWithAReason();
        helpIsNotEmpty();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("BuiltinTest ok");
    }

    /**
     * Everything not named here must go to the shell untouched.
     *
     * "ping" is the case that matters: the system binary exists and takes flags, so
     * claiming the name would mean reimplementing them. "scanner" and "tracepath" are
     * the near misses — a prefix match would have swallowed both.
     */
    private static void onlyOurNamesAreClaimed() {
        System.out.println("\n-- which lines are ours --");
        String[] ours = {
            "trace 1.1.1.1", "scan 10.0.0.1", "facts", "help", "tools",
            "TRACE 1.1.1.1",                      // case does not matter
            "  scan  10.0.0.1  ", "trace\t1.1.1.1",
        };
        for (String s : ours) check("claims  " + s.trim(), Builtin.handles(s));

        String[] theirs = {
            "ping -c 4 1.1.1.1", "ping 1.1.1.1",  // the system binary keeps its name
            "traceroute 1.1.1.1", "tracepath 1.1.1.1", "scanner", "scans 10.0.0.1",
            "helpme", "factsheet", "toolsmith",
            "/system/bin/traceroute 1.1.1.1",     // an explicit path is never ours
            "ls", "cd /sdcard", "getprop", "",
        };
        for (String s : theirs) check("passes  \"" + s + "\"", !Builtin.handles(s));

        check("null is not claimed", !Builtin.handles(null));
    }

    private static void hostIsRequiredWhereItMatters() {
        System.out.println("\n-- arguments --");

        Builtin.Cmd bare = Builtin.parse("trace");
        check("trace with no host explains itself", bare.error != null);
        check("and the message is a usage line",
                bare.error != null && bare.error.startsWith("usage:"));

        check("facts needs nothing", Builtin.parse("facts").error == null);
        check("help needs nothing", Builtin.parse("help").error == null);

        Builtin.Cmd flag = Builtin.parse("scan -sS 10.0.0.1");
        check("a flag is refused rather than treated as a host", flag.error != null);

        Builtin.Cmd t = Builtin.parse("trace example.org");
        check("trace keeps its host", "example.org".equals(t.host));
        check("trace has no ports", t.ports == null);
    }

    private static void portSpecs() {
        System.out.println("\n-- port specs --");

        Builtin.Cmd def = Builtin.parse("scan 10.0.0.1");
        check("a bare scan uses the top list",
                def.error == null && def.ports.length == Net.TOP_PORTS.length);
        check("and \"top\" says the same thing",
                Builtin.parse("scan 10.0.0.1 top").ports.length == Net.TOP_PORTS.length);

        int[] list = Builtin.ports("22,80,443");
        check("a list parses", list.length == 3 && list[0] == 22 && list[2] == 443);

        int[] range = Builtin.ports("1-1024");
        check("a range parses", range.length == 1024
                && range[0] == 1 && range[1023] == 1024);

        int[] mixed = Builtin.ports("80,1-3");
        check("a mixture keeps the order it was typed",
                mixed.length == 4 && mixed[0] == 80 && mixed[1] == 1);

        int[] dupes = Builtin.ports("80,80,1-3,2");
        check("duplicates are dropped, so a port is scanned once", dupes.length == 4);

        int[] reversed = Builtin.ports("100-90");
        check("a backwards range is still eleven ports", reversed.length == 11);

        check("whitespace and empty fields survive",
                Builtin.ports(" 22 , , 80 ").length == 2);

        // Anything that is not a port must be said, not silently skipped: a typo that
        // scans the wrong thing is worse than one that refuses to.
        bad("0");
        bad("65536");
        bad("-1");
        bad("http");
        bad("22,http");
        bad("");                 // nothing at all is not a spec
    }

    private static void bad(String spec) {
        boolean threw = false;
        try {
            int[] p = Builtin.ports(spec);
            threw = p.length == 0;          // an empty result is caught by the caller
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("refuses  \"" + spec + "\"", threw);
    }

    private static void rangesAreBounded() {
        System.out.println("\n-- the scan has a ceiling --");

        Builtin.Cmd whole = Builtin.parse("scan 10.0.0.1 1-65535");
        check("all 65535 ports is refused", whole.error != null);
        check("and the message says what to do",
                whole.error != null && whole.error.contains("Narrow"));

        Builtin.Cmd ok = Builtin.parse("scan 10.0.0.1 1-4096");
        check("the limit itself is allowed",
                ok.error == null && ok.ports.length == Builtin.MAX_PORTS);

        Builtin.Cmd empty = Builtin.parse("scan 10.0.0.1 nonsense");
        check("an unparseable spec is reported", empty.error != null);
    }

    /**
     * A built-in writes to the screen, not to a stream, so there is nothing for a pipe
     * to carry. Claiming the line and explaining that beats letting the shell answer
     * "scan: not found", which suggests the tool is missing rather than uncomposable.
     */
    private static void composedLinesAreRefusedWithAReason() {
        System.out.println("\n-- pipes and redirects --");
        String[] composed = {
            "scan 10.0.0.1 | grep open",
            "facts > /sdcard/facts.txt",
            "trace 1.1.1.1 && echo done",
            "scan 10.0.0.1; ls",
            "trace `hostname`",
            "scan $TARGET",
        };
        for (String s : composed) {
            Builtin.Cmd c = Builtin.parse(s);
            check("refuses  " + s, c.error != null);
            check("  and explains why",
                    c.error != null && c.error.contains("cannot be piped"));
        }
    }

    private static void helpIsNotEmpty() {
        System.out.println("\n-- help --");
        check("help lists every command",
                Builtin.helpLines().size() >= Builtin.HELP.length);
        boolean mentionsPing = false;
        for (String s : Builtin.helpLines()) {
            if (s.contains("ping")) mentionsPing = true;
        }
        // Someone will type "ping" expecting ours. The help has to say whose it is.
        check("and says ping is the system's", mentionsPing);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
