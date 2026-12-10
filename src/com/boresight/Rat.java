package com.boresight;

import java.util.ArrayList;
import java.util.List;

/**
 * Which radio access technologies the modem is allowed to use, and how to narrow them.
 *
 * This is the half of {@code *#2263#} that survives. Samsung's service mode offers a RAT
 * selector and a band selector; the RAT half has a public equivalent in
 * {@code setAllowedNetworkTypesForReason}, and the band half has none at any permission
 * level. So this locks the technology — LTE only, 5G only — and cannot lock a band.
 *
 * Why it matters for a survey: a phone left on auto wanders between LTE and NR mid-drive,
 * and the two are not measured the same way. On 5G standalone this modem returns exactly
 * one cell and no timing advance, so a drive that happens to camp on NR produces a
 * stretch with no neighbours and nothing for the solver. Pinning the RAT makes a run
 * comparable with itself.
 *
 * <h3>The shell contract this encodes</h3>
 *
 * Read with {@code cmd phone get-allowed-network-types-for-users}, which prints
 * {@code TelephonyManager.convertNetworkTypeBitmaskToString} of the USER reason — a
 * pipe-separated list of names, in a fixed order, or {@code UNKNOWN} when the mask is
 * empty. Write with {@code cmd phone set-allowed-network-types-for-users <BITMASK>},
 * where the argument is parsed by {@code Long.parseLong(arg, 2)} — a string of ones and
 * zeroes, not a decimal. Both are behind {@code checkShellUid}, which is why they need
 * the privileged backend and why no amount of app permission substitutes.
 *
 * <h3>Why the name table is checked rather than trusted</h3>
 *
 * There is no API to read the mask as a number without a signature permission, so the
 * only way back from the device's answer to a value we can write is to parse those names.
 * A name this table does not know would silently vanish from the mask, and the damage
 * would land on {@linkplain #restore the restore}: the user would get back a narrower
 * radio than they started with and no indication why. So {@link #parse} reports what it
 * did not recognise, and {@link Reading#trustworthy} is false unless the mask it built
 * renders back to the exact string the device printed. Callers must refuse to write
 * anything when that is false.
 *
 * Deliberately free of Android imports so the table and the round trip can be tested on
 * a desktop, which is where the ordering bug in this class was actually caught.
 */
public final class Rat {

    private Rat() { }

    /**
     * One technology, its display name and its bit.
     *
     * The bit is {@code 1 << (NETWORK_TYPE_* - 1)}, which is how
     * {@code TelephonyManager.getBitMaskForNetworkType} defines it.
     */
    public static final class Tech {
        public final String name;
        public final long bit;
        Tech(String name, int networkType) {
            this.name = name;
            this.bit = 1L << (networkType - 1);
        }
    }

    /**
     * Every technology the platform will name, in the order it names them.
     *
     * The order is not cosmetic. {@code convertNetworkTypeBitmaskToString} walks its
     * {@code NETWORK_TYPES} array and joins the hits with '|', so reproducing the string
     * exactly — which is the round-trip check this class depends on — means walking the
     * same sequence. IDEN is absent from that array and so never appears; it is left out
     * here too rather than included as a bit that can be parsed but never printed.
     *
     * The CDMA names really do contain spaces and full stops. They are reproduced
     * verbatim because the comparison is against the platform's own output, and a tidier
     * spelling would fail the check on any phone old enough to report one.
     */
    private static final Tech[] TABLE = {
            new Tech("GPRS", 1),
            new Tech("EDGE", 2),
            new Tech("UMTS", 3),
            new Tech("CDMA", 4),
            new Tech("CDMA - EvDo rev. 0", 5),
            new Tech("CDMA - EvDo rev. A", 6),
            new Tech("CDMA - 1xRTT", 7),
            new Tech("HSDPA", 8),
            new Tech("HSUPA", 9),
            new Tech("HSPA", 10),
            new Tech("CDMA - EvDo rev. B", 12),
            new Tech("LTE", 13),
            new Tech("CDMA - eHRPD", 14),
            new Tech("HSPA+", 15),
            new Tech("GSM", 16),
            new Tech("TD_SCDMA", 17),
            new Tech("IWLAN", 18),
            new Tech("LTE_CA", 19),
            new Tech("NR", 20),
    };

    /** What the platform prints for an empty mask. */
    public static final String NONE = "UNKNOWN";

    public static final long LTE     = 1L << 12;
    public static final long LTE_CA  = 1L << 18;
    public static final long NR      = 1L << 19;

    /** LTE and its carrier-aggregation flag, which the modem wants set together. */
    public static final long LTE_ANY = LTE | LTE_CA;

    // ------------------------------------------------------------------ reading

    /** The device's answer, parsed, with enough context to decide whether to act on it. */
    public static final class Reading {
        /** Exactly what the device printed, untouched. */
        public final String raw;
        /** The mask built from the names this table recognised. */
        public final long mask;
        /** Names the device printed that this table does not know. */
        public final List<String> unknown;
        /**
         * True when {@link #mask} renders back to {@link #raw} character for character.
         * False means something was lost and nothing may be written.
         */
        public final boolean trustworthy;

        Reading(String raw, long mask, List<String> unknown, boolean trustworthy) {
            this.raw = raw;
            this.mask = mask;
            this.unknown = unknown;
            this.trustworthy = trustworthy;
        }

        public boolean has(long bits) { return (mask & bits) != 0; }
    }

    /**
     * Parse one line of {@code get-allowed-network-types-for-users} output.
     *
     * Returns null only for null input; an unparseable line still yields a Reading, with
     * {@code trustworthy} false, because "the phone said something we did not understand"
     * is a state the screen has to show rather than a reason to behave as if the radio
     * were unconfigured.
     */
    public static Reading parse(String line) {
        if (line == null) return null;
        String s = line.trim();
        // The command prints one line, but exec hands back whatever the backend wrote,
        // which can carry a trailing blank line or a warning above the answer. Take the
        // last non-empty line: the answer is printed last.
        String[] lines = s.split("\n");
        String pick = "";
        for (String l : lines) {
            String t = l.trim();
            if (!t.isEmpty()) pick = t;
        }
        s = pick;

        if (s.isEmpty() || NONE.equals(s)) {
            return new Reading(s, 0L, new ArrayList<String>(), NONE.equals(s));
        }

        long mask = 0L;
        List<String> unknown = new ArrayList<>();
        for (String token : s.split("\\|")) {
            String t = token.trim();
            if (t.isEmpty()) continue;
            Tech hit = byName(t);
            if (hit == null) unknown.add(t);
            else mask |= hit.bit;
        }
        // The real check. Not "did every token resolve" — that would pass a table whose
        // names are right but whose order is wrong, and the order is what reproduces the
        // string we have to compare against on restore.
        boolean ok = unknown.isEmpty() && format(mask).equals(s);
        return new Reading(s, mask, unknown, ok);
    }

    private static Tech byName(String name) {
        for (Tech t : TABLE) if (t.name.equals(name)) return t;
        return null;
    }

    /** Render a mask the way the platform renders it, so the two can be compared. */
    public static String format(long mask) {
        StringBuilder b = new StringBuilder();
        for (Tech t : TABLE) {
            if ((mask & t.bit) == 0) continue;
            if (b.length() > 0) b.append('|');
            b.append(t.name);
        }
        return b.length() == 0 ? NONE : b.toString();
    }

    /**
     * The argument for {@code set-allowed-network-types-for-users}.
     *
     * Binary, because the handler parses it with radix 2. Passing the decimal value is
     * the obvious mistake and it does not fail loudly — 4096 reads as binary 4096, which
     * is a different and much larger mask.
     */
    public static String binary(long mask) {
        return mask == 0 ? "0" : Long.toBinaryString(mask);
    }

    // ------------------------------------------------------------------ narrowing

    /** The presets this screen offers, in the order it offers them. */
    public static final int AUTO = 0, LTE_ONLY = 1, NR_ONLY = 2, LTE_PLUS_NR = 3;

    /**
     * Narrow {@code original} to a preset.
     *
     * Always an intersection, never a union: a preset can only ever take technologies
     * away. Handing the modem a bit the carrier never allowed is how you get a radio
     * that reports a mask it is not honouring, and there is no way to tell from the
     * outside that it has quietly ignored you.
     *
     * Returns 0 when the preset leaves nothing, which means the carrier does not permit
     * it on this SIM. Callers must treat 0 as "not available" and refuse to write it —
     * an empty mask is a modem with no radio.
     */
    public static long preset(int which, long original) {
        switch (which) {
            case LTE_ONLY:    return original & LTE_ANY;
            case NR_ONLY:     return original & NR;
            case LTE_PLUS_NR: return original & (LTE_ANY | NR);
            case AUTO:
            default:          return original;
        }
    }

    public static String presetName(int which) {
        switch (which) {
            case LTE_ONLY:    return "LTE only";
            case NR_ONLY:     return "5G only";
            case LTE_PLUS_NR: return "LTE + 5G";
            case AUTO:
            default:          return "Everything the carrier allows";
        }
    }

    /**
     * Which preset a mask corresponds to, or -1 when it matches none of them.
     *
     * Compared against the original rather than in absolute terms, because "LTE only"
     * means "LTE and nothing else that was on offer" — on a SIM that never allowed NR,
     * the LTE-only mask and the untouched one are the same value and the screen should
     * say the radio is unrestricted rather than claim a lock it did not apply.
     */
    public static int which(long mask, long original) {
        if (mask == original) return AUTO;
        for (int p : new int[]{ LTE_ONLY, NR_ONLY, LTE_PLUS_NR }) {
            if (preset(p, original) == mask) return p;
        }
        return -1;
    }

    /**
     * A plain-language description of a mask, for a status row.
     *
     * Names the technologies that matter to a survey and counts the rest, because a row
     * reading "GPRS|EDGE|LTE|GSM|TD_SCDMA|LTE_CA|NR" answers no question anybody has.
     */
    public static String describe(long mask) {
        if (mask == 0) return "nothing — the modem has no radio";
        boolean lte = (mask & LTE_ANY) != 0;
        boolean nr = (mask & NR) != 0;
        int others = 0;
        for (Tech t : TABLE) {
            if ((mask & t.bit) == 0) continue;
            if ((t.bit & (LTE_ANY | NR)) != 0) continue;
            others++;
        }
        StringBuilder b = new StringBuilder();
        if (lte && nr) b.append("LTE + 5G");
        else if (lte) b.append("LTE");
        else if (nr) b.append("5G");
        else b.append("legacy only");
        if (others > 0) {
            b.append(", plus ").append(others)
             .append(others == 1 ? " older technology" : " older technologies");
        }
        return b.toString();
    }

    /**
     * Whether a preset is safe to offer without a warning.
     *
     * 5G only is the one that is not. Non-standalone NR has no cell of its own to camp
     * on — it is carried on an LTE anchor — so clearing LTE while keeping NR leaves a
     * phone with nothing to attach to anywhere the network is NSA, which in this part of
     * the country is most places. It is still offered, because on a standalone site it
     * is exactly the lock you want, but it is offered with its teeth showing.
     */
    public static boolean risky(int which) {
        return which == NR_ONLY;
    }

    /** Restore means writing the saved original back, verbatim. */
    public static String restore(long original) {
        return binary(original);
    }
}
