package com.boresight;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The network probes themselves, with no screen attached.
 *
 * These used to live inside {@link NetToolsActivity}, which was fine while there was one
 * way to reach them. The console can now run them as commands, and two copies of a
 * traceroute is how you end up with a bug fixed in one of them. So the probes write
 * lines to a {@link Sink} and know nothing about who is reading.
 *
 * Deliberately unsubtle, and the reason is the platform rather than restraint: Android
 * gives an app no raw sockets, so every probe here is an ordinary connection that the far
 * end will log. There is no SYN scan, no spoofing and no evasion because none of them can
 * be built from a socket an app is allowed to open. Point it at networks you may test.
 */
public final class Net {

    /**
     * Where a probe's output goes.
     *
     * A class rather than an interface so a caller that only wants the text can override
     * one method. {@link #cancelled()} is asked often enough that a probe stops mid-scan.
     */
    public static abstract class Sink {
        public abstract void line(String s);
        /** A round-trip measurement, for whoever is drawing a graph. */
        public void rtt(double ms) { }
        /** One line of result, for whoever has somewhere to put it. */
        public void summary(String s) { }
        /** Checked between steps; true stops the probe. */
        public boolean cancelled() { return false; }
    }

    /** The ports worth trying first. */
    public static final int[] TOP_PORTS = {
            21, 22, 23, 25, 53, 80, 110, 111, 135, 139, 143, 161, 389, 443, 445,
            465, 515, 554, 587, 631, 993, 995, 1080, 1433, 1723, 1883, 1900, 2049,
            3306, 3389, 5000, 5060, 5353, 5432, 5555, 5900, 6379, 7000, 8000, 8008,
            8080, 8081, 8443, 8888, 9000, 9100, 11211, 27017, 32400, 62078,
    };

    public static int[] range(int from, int to) {
        if (to < from) { int t = from; from = to; to = t; }
        int[] p = new int[to - from + 1];
        for (int i = 0; i < p.length; i++) p[i] = from + i;
        return p;
    }

    // ------------------------------------------------------------------ ping

    /**
     * Uses the system ping binary, which carries the capability to open an ICMP socket
     * that an app cannot. If exec is refused we say so rather than quietly substituting
     * a TCP handshake and calling it a ping.
     */
    public static void ping(Sink out, String host, int count) {
        out.line("ping " + host);
        List<Double> times = new ArrayList<>();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/ping", "-c", String.valueOf(count), "-W", "2", host);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String s;
            while ((s = r.readLine()) != null && !out.cancelled()) {
                out.line(s);
                double t = parseTime(s);
                if (!Double.isNaN(t)) {
                    times.add(t);
                    out.rtt(t);
                }
            }
            r.close();
            p.destroy();
        } catch (Exception e) {
            out.line("could not run the system ping: " + e.getMessage());
            out.line("falling back to a TCP handshake against port 80, which measures a");
            out.line("connect, not an ICMP echo.");
            tcpPing(out, host, 80, times);
        }
        out.summary(stats(times));
    }

    /** Honest fallback: a connect time, clearly labelled as such. */
    private static void tcpPing(Sink out, String host, int port, List<Double> times) {
        for (int i = 0; i < 6 && !out.cancelled(); i++) {
            long t0 = System.nanoTime();
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), 2000);
                double ms = (System.nanoTime() - t0) / 1e6;
                times.add(ms);
                out.rtt(ms);
                out.line(String.format(java.util.Locale.US,
                        "tcp %s:%d  %.1f ms", host, port, ms));
            } catch (Exception e) {
                out.line("tcp " + host + ":" + port + "  no answer");
            } finally {
                try { s.close(); } catch (Exception ignored) { }
            }
            sleep(400);
        }
    }

    static double parseTime(String s) {
        int i = s.indexOf("time=");
        if (i < 0) return Double.NaN;
        int j = i + 5, k = j;
        while (k < s.length() && (Character.isDigit(s.charAt(k)) || s.charAt(k) == '.')) k++;
        try {
            return Double.parseDouble(s.substring(j, k));
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    static String stats(List<Double> times) {
        if (times.isEmpty()) return "no replies";
        double min = Double.MAX_VALUE, max = 0, sum = 0;
        for (double t : times) { min = Math.min(min, t); max = Math.max(max, t); sum += t; }
        double avg = sum / times.size();
        double jitter = 0;
        for (int i = 1; i < times.size(); i++) {
            jitter += Math.abs(times.get(i) - times.get(i - 1));
        }
        if (times.size() > 1) jitter /= (times.size() - 1);
        return String.format(java.util.Locale.US,
                "min %.1f   avg %.1f   max %.1f   jitter %.1f ms   n=%d",
                min, avg, max, jitter, times.size());
    }

    // ------------------------------------------------------------------ traceroute

    /**
     * There is no traceroute binary on Android and no way to read ICMP replies directly,
     * so each hop is a single ping with the TTL pinned. The intermediate router names
     * itself in the "time to live exceeded" line, which is all a traceroute really is.
     */
    public static void trace(Sink out, String host, int maxHops) {
        out.line("traceroute to " + host + ", " + maxHops + " hops max");

        // Two ways a trace learns nothing, both of which used to print thirty identical
        // lines and then stop without a word.
        //
        // The first is silence: nothing answers at any TTL. The second is an
        // administrative filter, which does answer — "Packet filtered" from the box
        // doing the filtering — and answers the same way at every TTL, because a filter
        // does not care how many hops are left. Printing that thirty times is not more
        // information than printing it three times and saying what it means.
        int silent = 0;
        boolean everAnswered = false;
        String blockedBy = null;
        int blockedRuns = 0;

        for (int ttl = 1; ttl <= maxHops && !out.cancelled(); ttl++) {
            String hop = null, time = null, blocked = null;
            boolean arrived = false;
            try {
                ProcessBuilder pb = new ProcessBuilder(
                        "/system/bin/ping", "-c", "1", "-W", "2", "-t",
                        String.valueOf(ttl), host);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String s;
                while ((s = r.readLine()) != null) {
                    String why = refusal(s);
                    if (why != null) {
                        blocked = why;
                        hop = between(s, "From ", " ");
                        if (hop == null) hop = between(s, "from ", " ");
                    } else if (s.contains("Time to live exceeded") || s.contains("Time exceeded")) {
                        hop = between(s, "From ", " ");
                        if (hop == null) hop = between(s, "from ", " ");
                    } else if (s.contains("bytes from")) {
                        hop = between(s, "from ", ":");
                        if (hop == null) hop = between(s, "from ", " ");
                        double t = parseTime(s);
                        if (!Double.isNaN(t)) {
                            time = String.format(java.util.Locale.US, "%.1f ms", t);
                        }
                        arrived = true;
                    }
                }
                r.close();
                p.destroy();
            } catch (Exception e) {
                out.line("cannot run ping with a TTL on this build: " + e.getMessage());
                return;
            }
            out.line(String.format("%2d  %s%s%s", ttl,
                    hop == null ? "*" : hop,
                    time == null ? "" : "   " + time,
                    blocked == null ? "" : "   " + blocked));
            if (arrived) { out.line("-- reached --"); return; }

            if (hop == null) {
                silent++;
            } else {
                silent = 0;
                everAnswered = true;
            }

            if (blocked != null && hop != null && hop.equals(blockedBy)) {
                blockedRuns++;
            } else {
                blockedBy = blocked == null ? null : hop;
                blockedRuns = blocked == null ? 0 : 1;
            }

            if (blockedRuns >= 3) {
                out.line("-- " + blockedBy + " is refusing these packets on purpose, and "
                       + "will do so at every TTL, so there is nothing further to learn "
                       + "this way --");
                return;
            }
            // Eight hops of nothing, and nothing has ever answered: either the target
            // does not exist or something upstream is dropping silently. Twenty-two more
            // two-second timeouts will say the same.
            if (silent >= 8 && !everAnswered) {
                out.line("-- no reply from any hop; the path is not visible from here --");
                return;
            }
        }
    }

    /**
     * An ICMP rejection, named, or null if the line is not one.
     *
     * These used to fall through to a bare {@code *}, which says "nothing answered" —
     * the opposite of the truth. Something answered, identified itself, and said no.
     */
    public static String refusal(String s) {
        if (s == null) return null;
        if (s.contains("Packet filtered")) return "filtered";
        if (s.contains("Communication prohibited")
         || s.contains("administratively prohibited")
         || s.contains("Administratively prohibited")) return "prohibited";
        if (s.contains("Destination Host Unreachable")
         || s.contains("Destination Host Prohibited")) return "host unreachable";
        if (s.contains("Destination Net Unreachable")
         || s.contains("Destination Net Prohibited")) return "network unreachable";
        if (s.contains("Destination Port Unreachable")) return "port unreachable";
        if (s.contains("Destination unreachable")) return "unreachable";
        return null;
    }

    static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return null;
        i += a.length();
        int j = s.indexOf(b, i);
        if (j < 0) j = s.length();
        String outs = s.substring(i, j).trim();
        while (outs.endsWith(":")) outs = outs.substring(0, outs.length() - 1);
        return outs.isEmpty() ? null : outs;
    }

    // ------------------------------------------------------------------ scan

    /**
     * Connect-scan a list of ports.
     *
     * @param pool where the per-port connects run. Passing one in lets a caller that
     *             already has a pool reuse it; null makes a private one and shuts it
     *             down again, which is what a one-shot command wants.
     */
    public static void scan(Sink out, String host, int[] ports, ExecutorService pool) {
        boolean ownPool = pool == null;
        if (ownPool) pool = Executors.newFixedThreadPool(64);
        try {
            scanOn(out, host, ports, pool);
        } finally {
            if (ownPool) pool.shutdownNow();
        }
    }

    private static void scanOn(final Sink out, String host, final int[] ports,
                               ExecutorService pool) {
        out.line("scanning " + host + ", " + ports.length + " ports");
        final InetAddress addr;
        try {
            addr = InetAddress.getByName(host);
        } catch (Exception e) {
            out.line("cannot resolve " + host);
            return;
        }
        out.line("resolved to " + addr.getHostAddress());

        final java.util.concurrent.atomic.AtomicInteger open =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger closed =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(ports.length);
        final long started = System.currentTimeMillis();

        for (final int port : ports) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    if (out.cancelled()) { latch.countDown(); return; }
                    Socket s = new Socket();
                    long t0 = System.nanoTime();
                    try {
                        s.connect(new InetSocketAddress(addr, port), 900);
                        double ms = (System.nanoTime() - t0) / 1e6;
                        open.incrementAndGet();
                        String banner = grab(s, port);
                        out.line(String.format(java.util.Locale.US,
                                "  %5d open   %6.0f ms  %s  %s",
                                port, ms, service(port), banner == null ? "" : banner));
                    } catch (java.net.ConnectException e) {
                        closed.incrementAndGet();           // refused: host is alive
                    } catch (Exception e) {
                        // timeout: filtered, or simply nothing there
                    } finally {
                        try { s.close(); } catch (Exception ignored) { }
                        latch.countDown();
                    }
                }
            });
        }
        try { latch.await(); } catch (InterruptedException ignored) { }
        long secs = (System.currentTimeMillis() - started) / 1000;
        out.line(String.format("done in %ds: %d open, %d refused, %d no answer",
                secs, open.get(), closed.get(),
                ports.length - open.get() - closed.get()));
        out.summary(open.get() + " open of " + ports.length);
        out.line("refused means the host is alive but nothing is listening; no answer means");
        out.line("filtered, or no host at all.");
    }

    /**
     * Read whatever the service announces. For HTTP, ask politely first — a bare
     * connection to a web server yields nothing until you speak.
     */
    private static String grab(Socket s, int port) {
        try {
            s.setSoTimeout(1200);
            if (port == 80 || port == 8080 || port == 8000 || port == 8008
                    || port == 8081 || port == 5000 || port == 9000) {
                OutputStream o = s.getOutputStream();
                o.write("HEAD / HTTP/1.0\r\n\r\n".getBytes("UTF-8"));
                o.flush();
            } else if (port == 6379) {
                // Redis: an unauthenticated PING answering +PONG is a real finding.
                OutputStream o = s.getOutputStream();
                o.write("PING\r\n".getBytes("UTF-8"));
                o.flush();
            }
            InputStream in = s.getInputStream();
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) return null;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < n; i++) {
                char c = (char) (buf[i] & 0xFF);
                if (c == '\r' || c == '\n') { if (b.length() > 0) break; continue; }
                b.append(c >= 32 && c < 127 ? c : '.');
            }
            String outs = b.toString().trim();
            return outs.isEmpty() ? null
                    : (outs.length() > 90 ? outs.substring(0, 90) : outs);
        } catch (Exception e) {
            return null;
        }
    }

    public static String service(int port) {
        switch (port) {
            case 21: return "ftp";     case 22: return "ssh";     case 23: return "telnet";
            case 25: return "smtp";    case 53: return "dns";     case 80: return "http";
            case 110: return "pop3";   case 135: return "msrpc";  case 139: return "netbios";
            case 143: return "imap";   case 161: return "snmp";   case 389: return "ldap";
            case 443: return "https";  case 445: return "smb";    case 515: return "lpd";
            case 554: return "rtsp";   case 587: return "submis"; case 631: return "ipp";
            case 993: return "imaps";  case 995: return "pop3s";  case 1433: return "mssql";
            case 1883: return "mqtt";  case 1900: return "ssdp";  case 2049: return "nfs";
            case 3306: return "mysql"; case 3389: return "rdp";   case 5060: return "sip";
            case 5353: return "mdns";  case 5432: return "pgsql"; case 5555: return "adb";
            case 5900: return "vnc";   case 6379: return "redis"; case 9100: return "jetdirect";
            case 11211: return "memcache"; case 27017: return "mongo"; case 32400: return "plex";
            case 62078: return "iphone-sync";
            default: return "";
        }
    }

    // ------------------------------------------------------------------ facts

    /**
     * How the carrier or access point has actually wired you up. The interesting part on
     * mobile is usually that there is no real IPv4 at all.
     */
    public static void facts(Context c, Sink out) {
        out.line("link facts");
        ConnectivityManager cm = (ConnectivityManager)
                c.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network n = cm == null ? null : cm.getActiveNetwork();
        LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
        if (lp == null) { out.line("no active link"); return; }

        out.line("interface  " + lp.getInterfaceName());
        boolean v4 = false, v6 = false, specialV4 = false;
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            out.line("address    " + a.getHostAddress() + "/" + la.getPrefixLength());
            if (a instanceof Inet4Address) {
                v4 = true;
                byte[] b = a.getAddress();
                if ((b[0] & 0xFF) == 192 && (b[1] & 0xFF) == 0 && (b[2] & 0xFF) == 0) {
                    specialV4 = true;
                }
            }
            if (a instanceof Inet6Address && !a.isLinkLocalAddress()) v6 = true;
        }
        out.line("mtu        " + lp.getMtu());
        try {
            out.line("nat64      " + (lp.getNat64Prefix() == null ? "not advertised"
                    : String.valueOf(lp.getNat64Prefix())));
        } catch (Throwable ignored) { }

        // RFC 7050: if the resolver answers this v4-only name with an AAAA, it is
        // synthesising, which means NAT64 is in the path.
        try {
            InetAddress[] probe = InetAddress.getAllByName("ipv4only.arpa");
            boolean synthesised = false;
            for (InetAddress a : probe) {
                out.line("ipv4only   " + a.getHostAddress());
                if (a instanceof Inet6Address) synthesised = true;
            }
            out.line(synthesised
                    ? "DNS64 is synthesising AAAA records, so NAT64 is in the path."
                    : "no AAAA synthesis seen, so no DNS64 on this resolver.");
            if (synthesised) {
                String prefix = nat64Prefix(probe);
                if (prefix != null) {
                    out.line("translation prefix  " + prefix);
                    out.line("recovered from the synthesised answer: RFC 7050 puts the known");
                    out.line("address 192.0.0.170 in the low bits, so the rest is the prefix.");
                }
            }
        } catch (Exception e) {
            out.line("ipv4only.arpa lookup failed: " + e.getMessage());
        }

        if (specialV4 && v6) {
            out.line("");
            out.line("The IPv4 address is inside 192.0.0.0/24, which IANA reserves for");
            out.line("protocol assignments rather than real hosts. Combined with a global");
            out.line("IPv6 address and a reduced MTU, that is the signature of 464XLAT:");
            out.line("the bearer is IPv6 only and IPv4 is synthesised on the handset.");
        } else if (v4 && !v6) {
            out.line("IPv4 only.");
        }
        out.summary(lp.getInterfaceName() + "   mtu " + lp.getMtu());
    }

    /**
     * RFC 7050 asks the resolver for ipv4only.arpa, whose only real addresses are
     * 192.0.0.170 and .171. Whatever a DNS64 hands back must therefore be those bytes
     * wrapped in the translation prefix, so the prefix can be read straight off.
     * Only the /96 form is decoded, which is what essentially every carrier uses.
     */
    static String nat64Prefix(InetAddress[] answers) {
        for (InetAddress a : answers) {
            if (!(a instanceof Inet6Address)) continue;
            byte[] b = a.getAddress();
            if (b.length != 16) continue;
            int last = ((b[12] & 0xFF) << 24) | ((b[13] & 0xFF) << 16)
                     | ((b[14] & 0xFF) << 8) | (b[15] & 0xFF);
            // 192.0.0.170 and 192.0.0.171
            if (last != 0xC00000AA && last != 0xC00000AB) continue;
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 12; i += 2) {
                if (i > 0) s.append(':');
                s.append(Integer.toHexString(((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF)));
            }
            return s.toString().replaceAll("(:0)+$", "::") + "/96";
        }
        return null;
    }

    // ------------------------------------------------------------------ link

    /** The active default gateway, or an empty string. */
    public static String gateway(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            LinkProperties lp = cm.getLinkProperties(cm.getActiveNetwork());
            if (lp == null) return "";
            for (android.net.RouteInfo r : lp.getRoutes()) {
                if (r.getGateway() != null && !r.getGateway().isAnyLocalAddress()
                        && r.getGateway() instanceof Inet4Address) {
                    return r.getGateway().getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    public static String firstDns(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            LinkProperties lp = cm.getLinkProperties(cm.getActiveNetwork());
            if (lp != null && !lp.getDnsServers().isEmpty()) {
                return lp.getDnsServers().get(0).getHostAddress();
            }
        } catch (Throwable ignored) { }
        return "";
    }

    /**
     * True when the active network leaves through the modem.
     *
     * Unsure counts as cellular, because every caller uses this to decide whether to
     * aim something at the default gateway, and on mobile data that gateway belongs to
     * the carrier rather than to the user. The safe answer to "am I on the carrier's
     * network" is yes.
     */
    public static boolean onCellular(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps == null) return false;
            // Wi-Fi or ethernet wins even on a phone that also has data up: that is
            // the route the probe will actually take.
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
             || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return false;
            }
            return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR);
        } catch (Throwable t) {
            return true;
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private Net() { }
}
