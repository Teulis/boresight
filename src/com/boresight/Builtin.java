package com.boresight;

import android.content.Context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The console's own commands.
 *
 * Android ships a {@code ping} and almost never a {@code traceroute}, and there is no
 * such thing as a port scanner on the system image. So the console intercepts a few
 * names and runs the Java implementations in {@link Net} instead of handing the line to
 * the shell. The alternative was a separate screen per tool, which is what this used to
 * be, and it meant leaving your session to find out whether a host answered.
 *
 * Only names with nothing behind them are taken. {@code ping} is deliberately not one of
 * them: the system binary exists, works, and takes flags this would have to reimplement
 * badly. The built-ins are the tools the platform does not have.
 *
 * Shadowing is worth being plain about. If a build does ship {@code traceroute}, typing
 * {@code trace} still runs ours; {@code /system/bin/traceroute} runs theirs. Parsing is
 * kept here, away from the screen, so it can be tested without a device.
 */
public final class Builtin {

    /** How many ports a single scan may ask for before we insist on a narrower range. */
    public static final int MAX_PORTS = 4096;

    public static final String[][] HELP = {
            {"trace <host>",        "traceroute, by pinning the TTL one hop at a time"},
            {"scan <host> [ports]", "TCP connect scan; ports as 22,80,443 or 1-1024, "
                                  + "default the top " + Net.TOP_PORTS.length},
            {"facts",               "how this link is wired: addresses, MTU, NAT64"},
            {"tools",               "the same list as the Tools button"},
            {"help",                "this"},
    };

    /** A parsed line, or a reason it could not be. */
    public static final class Cmd {
        public final String name;
        public final String host;
        public final int[] ports;
        /** Non-null means do not run: show this instead. */
        public final String error;

        Cmd(String name, String host, int[] ports, String error) {
            this.name = name;
            this.host = host;
            this.ports = ports;
            this.error = error;
        }
    }

    private static final String[] NAMES = {"trace", "scan", "facts", "help", "tools"};

    /** The first word, lowercased, or an empty string. */
    static String head(String line) {
        if (line == null) return "";
        String s = line.trim();
        int sp = s.length();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ' ' || ch == '\t') { sp = i; break; }
        }
        return s.substring(0, sp).toLowerCase(java.util.Locale.US);
    }

    /**
     * Would this line run a built-in?
     *
     * A line carrying a pipe, a redirect or a separator is still claimed, so that the
     * answer is an explanation rather than {@code scan: not found}. {@link #parse} turns
     * it into an error.
     */
    public static boolean handles(String line) {
        String h = head(line);
        for (String n : NAMES) if (n.equals(h)) return true;
        return false;
    }

    public static Cmd parse(String line) {
        String s = line == null ? "" : line.trim();
        String name = head(s);
        String rest = s.length() > name.length() ? s.substring(name.length()).trim() : "";

        // Nothing here can be composed with the shell: the output is produced inside the
        // app and written to the screen, so there is no stream to pipe anywhere. Saying
        // so beats silently ignoring half the line the user typed.
        for (char ch : new char[]{'|', '>', '<', ';', '&', '`', '$'}) {
            if (rest.indexOf(ch) >= 0) {
                return new Cmd(name, null, null,
                        name + " is one of the app's own commands, so its output goes "
                      + "straight to the screen and cannot be piped or redirected. "
                      + "Use Copy, or run a shell program instead.");
            }
        }

        if ("help".equals(name) || "tools".equals(name)) {
            return new Cmd(name, null, null, null);
        }
        if ("facts".equals(name)) {
            return new Cmd(name, null, null, null);
        }

        String[] args = rest.isEmpty() ? new String[0] : rest.split("\\s+");
        if (args.length == 0) {
            return new Cmd(name, null, null, "usage: " + usage(name));
        }
        String host = args[0];
        if (host.startsWith("-")) {
            return new Cmd(name, null, null,
                    name + " takes no flags. usage: " + usage(name));
        }

        if ("trace".equals(name)) {
            return new Cmd(name, host, null, null);
        }

        // scan
        if (args.length == 1) return new Cmd(name, host, Net.TOP_PORTS, null);
        if ("top".equalsIgnoreCase(args[1])) return new Cmd(name, host, Net.TOP_PORTS, null);
        try {
            int[] ports = ports(args[1]);
            if (ports.length == 0) {
                return new Cmd(name, host, null, "no ports in \"" + args[1] + "\"");
            }
            if (ports.length > MAX_PORTS) {
                return new Cmd(name, host, null,
                        ports.length + " ports is more than this will do in one go "
                      + "(the limit is " + MAX_PORTS + "). Narrow the range.");
            }
            return new Cmd(name, host, ports, null);
        } catch (IllegalArgumentException e) {
            return new Cmd(name, host, null, e.getMessage());
        }
    }

    static String usage(String name) {
        for (String[] h : HELP) {
            if (h[0].startsWith(name)) return h[0];
        }
        return name;
    }

    /**
     * Parse {@code 22,80,443} or {@code 1-1024}, or any mixture of the two.
     *
     * Order is kept and duplicates dropped, so {@code 80,1-100} scans 80 first and once.
     * That is not an accident: when you name a port explicitly you usually want to see
     * its answer before a hundred lines of nothing.
     */
    public static int[] ports(String spec) {
        LinkedHashSet<Integer> seen = new LinkedHashSet<>();
        for (String part : spec.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            if (dash > 0 && dash < part.length() - 1) {
                int from = port(part.substring(0, dash));
                int to = port(part.substring(dash + 1));
                if (to < from) { int t = from; from = to; to = t; }
                // Refuse early rather than building a 65k list and rejecting it after.
                if (to - from + 1 > MAX_PORTS * 16) {
                    throw new IllegalArgumentException("that range is far too wide");
                }
                for (int p = from; p <= to; p++) seen.add(p);
            } else {
                seen.add(port(part));
            }
        }
        int[] out = new int[seen.size()];
        int i = 0;
        for (int p : seen) out[i++] = p;
        return out;
    }

    private static int port(String s) {
        int v;
        try {
            v = Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + s.trim() + "\" is not a port number");
        }
        if (v < 1 || v > 65535) {
            throw new IllegalArgumentException(v + " is not a port (1-65535)");
        }
        return v;
    }

    // ------------------------------------------------------------------ run

    /** Runs on the calling thread, which must not be the main one. */
    public static void run(Context c, Cmd cmd, Net.Sink out) {
        if (cmd.error != null) { out.line(cmd.error); return; }
        switch (cmd.name) {
            case "trace": Net.trace(out, cmd.host, 30); break;
            case "scan":  Net.scan(out, cmd.host, cmd.ports, null); break;
            case "facts": Net.facts(c, out); break;
            case "help":  for (String s : helpLines()) out.line(s); break;
            default:      out.line(cmd.name + ": not wired up"); break;
        }
    }

    public static List<String> helpLines() {
        List<String> out = new ArrayList<>();
        out.add("The app's own commands, for the tools Android has no binary for:");
        for (String[] h : HELP) {
            out.add(String.format("  %-22s %s", h[0], h[1]));
        }
        out.add("");
        out.add("Everything else goes to the shell. ping is the system one, so it takes");
        out.add("its usual flags: ping -c 4 1.1.1.1");
        return out;
    }

    private Builtin() { }
}
