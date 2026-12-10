import com.boresight.Net;

/**
 * Tests for reading ping's output.
 *
 * The case this was written for: tracing to a gateway on a network that filters ICMP
 * printed thirty lines of "*", which means "nothing answered". Something had answered —
 * 10.128.128.128 said "Packet filtered" every time — and the trace threw the only
 * useful fact on the screen away before showing it.
 */
public class NetTest {

    private static int failures;

    public static void main(String[] args) {
        refusalsAreRecognised();
        ordinaryLinesAreNotRefusals();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("NetTest ok");
    }

    private static void refusalsAreRecognised() {
        System.out.println("\n-- rejections --");
        // Measured on a filtered network, verbatim.
        is("From 10.128.128.128: icmp_seq=1 Packet filtered", "filtered");
        is("From 10.0.0.1 icmp_seq=1 Destination Host Unreachable", "host unreachable");
        is("From 10.0.0.1 icmp_seq=1 Destination Net Unreachable", "network unreachable");
        is("From 10.0.0.1 icmp_seq=1 Destination Port Unreachable", "port unreachable");
        is("From 10.0.0.1: Communication prohibited by filter", "prohibited");
        is("From 10.0.0.1 icmp_seq=2 Packet filtered", "filtered");
    }

    /**
     * A reply and a TTL expiry must not be mistaken for a refusal: the first ends the
     * trace and the second is an ordinary hop, and calling either one "filtered" would
     * stop the trace three hops in with a confident wrong answer.
     */
    private static void ordinaryLinesAreNotRefusals() {
        System.out.println("\n-- everything else --");
        is("64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.3 ms", null);
        is("From 192.168.128.1 icmp_seq=1 Time to live exceeded", null);
        is("PING 1.1.1.1 (1.1.1.1) 56(84) bytes of data.", null);
        is("3 packets transmitted, 0 received, 100% packet loss", null);
        is("", null);
        is(null, null);
    }

    private static void is(String line, String want) {
        String got = Net.refusal(line);
        boolean ok = want == null ? got == null : want.equals(got);
        check("\"" + line + "\" -> " + want + (ok ? "" : "  but got " + got), ok);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
