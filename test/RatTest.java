import com.boresight.Rat;

/**
 * Tests for the allowed-network-types mask: the names, the order, and the radix.
 *
 * This class writes to the modem. Everything it gets wrong is silent and the damage
 * lands on restore — the user ends up with a narrower radio than they started with and
 * no way to tell what happened. So the three things that can go wrong quietly are each
 * pinned down here.
 *
 * <ol>
 *   <li><b>The radix.</b> The shell handler parses its argument with
 *       {@code Long.parseLong(arg, 2)}. Passing the decimal value is the obvious mistake
 *       and it does not throw: "4096" is a perfectly valid binary string, worth a
 *       completely different and much larger mask.</li>
 *   <li><b>The order.</b> The only route from the device's answer back to a number we
 *       can write is to parse the printed names, and the only way to know the parse was
 *       complete is to render it back and compare. That comparison is worthless unless
 *       the names come out in the platform's own sequence.</li>
 *   <li><b>The direction.</b> A preset must only ever remove technologies. Handing the
 *       modem a bit the carrier never allowed gets it quietly ignored, and from outside
 *       that is indistinguishable from having worked.</li>
 * </ol>
 *
 * The string in {@link #theVerizonPhoneRoundTrips()} is not invented: it is what
 * {@code cmd phone get-allowed-network-types-for-users} printed on the SM-S911U on
 * 2026-12-09. Note what is absent from it — no UMTS, no HSPA, no CDMA, no EVDO. 3G is
 * not merely unused on that phone, it is not in the mask at all.
 */
public class RatTest {

    private static int failures;

    /** What the Verizon S23 actually reported. */
    private static final String VZW = "GPRS|EDGE|LTE|GSM|TD_SCDMA|LTE_CA|NR";
    private static final long VZW_MASK = 888835L;

    /**
     * And what the AT&T S24 reported on the same day, which is a different shape.
     *
     * Worth keeping both. Verizon's mask has no 3G in it at all; AT&T's still carries
     * UMTS and the whole HSPA family, including the one name in the table that is not
     * simply the constant's own spelling — NETWORK_TYPE_HSPAP prints as "HSPA+". A table
     * that only ever saw the Verizon string would pass its round trip and still be
     * wrong on the phone in the other hand.
     */
    private static final String ATT =
            "GPRS|EDGE|UMTS|HSDPA|HSUPA|HSPA|LTE|HSPA+|GSM|LTE_CA|NR";

    public static void main(String[] args) {
        theVerizonPhoneRoundTrips();
        theAttPhoneRoundTripsToo();
        theArgumentIsBinaryNotDecimal();
        theOrderIsThePlatformsOrder();
        anUnrecognisedNameIsNotSilentlyDropped();
        anEmptyMaskIsItsOwnAnswer();
        presetsOnlyEverSubtract();
        aPresetTheCarrierForbidsComesBackEmpty();
        whichIdentifiesWhatWasApplied();
        theOutputIsReadLeniently();
        describeSaysSomethingUseful();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("RatTest ok");
    }

    /** The case the whole safety mechanism exists for. */
    private static void theVerizonPhoneRoundTrips() {
        System.out.println("\n-- the real string off the SM-S911U --");
        Rat.Reading r = Rat.parse(VZW);
        yes("parsed at all", r != null);
        eqL("mask", VZW_MASK, r.mask);
        yes("nothing unrecognised", r.unknown.isEmpty());
        yes("trustworthy, so a write is allowed", r.trustworthy);
        eq("renders back identically", VZW, Rat.format(r.mask));
        yes("has LTE", r.has(Rat.LTE_ANY));
        yes("has NR", r.has(Rat.NR));
    }

    /** The second carrier variant, which uses five names the first one never shows. */
    private static void theAttPhoneRoundTripsToo() {
        System.out.println("\n-- the real string off the SM-S921U --");
        Rat.Reading r = Rat.parse(ATT);
        yes("nothing unrecognised", r.unknown.isEmpty());
        yes("trustworthy", r.trustworthy);
        eq("renders back identically", ATT, Rat.format(r.mask));

        // The 3G that Verizon's mask does not contain at all.
        yes("UMTS is in there", (r.mask & (1L << 2)) != 0);
        yes("HSPA+ is in there", (r.mask & (1L << 14)) != 0);
        yes("and no TD_SCDMA, unlike the Verizon one", (r.mask & (1L << 16)) == 0);

        // A lock still only subtracts, on a mask with far more to subtract from.
        eqL("LTE only drops nine technologies", Rat.LTE | Rat.LTE_CA,
                Rat.preset(Rat.LTE_ONLY, r.mask));
        yes("and is a subset", (Rat.preset(Rat.LTE_ONLY, r.mask) & ~r.mask) == 0);
        eq("described for a status row", "LTE + 5G, plus 8 older technologies",
                Rat.describe(r.mask));
    }

    /**
     * The radix trap, stated as the difference it makes.
     *
     * If this ever regresses the modem gets handed a mask with bits nobody chose, which
     * on a phone is not a test failure, it is a radio that stops working on the road.
     */
    private static void theArgumentIsBinaryNotDecimal() {
        System.out.println("\n-- the argument is base 2 --");
        eq("LTE alone", "1000000000000", Rat.binary(Rat.LTE));
        eq("NR alone", "10000000000000000000", Rat.binary(Rat.NR));
        eq("LTE + LTE_CA", "1000001000000000000", Rat.binary(Rat.LTE | Rat.LTE_CA));
        eq("the Verizon mask", "11011001000000000011", Rat.binary(VZW_MASK));

        // How the mistake actually behaves, which is in two modes rather than one.
        //
        // Loudly, most of the time: the decimal spelling of a typical mask contains
        // digits that are not binary at all, so the handler's parse throws and it prints
        // "No valid NETWORK_TYPES_BITMASK" and changes nothing.
        yes("decimal 4096 is rejected outright", !parsesAsBinary("4096"));
        yes("so is the Verizon mask in decimal", !parsesAsBinary("888835"));

        // Quietly, when the decimal digits happen to all be 0 or 1. Then it is a legal
        // binary string worth a different number, and the modem is handed a mask nobody
        // chose with no error anywhere. GPRS|EDGE|CDMA is decimal 11, and "11" in base 2
        // is 3 — EDGE and GPRS, with CDMA dropped.
        long wanted = 1L | 2L | 8L;
        eqL("the mask we meant", 11L, wanted);
        eqL("what base 2 makes of its decimal spelling", 3L, Long.parseLong("11", 2));
        yes("different, and nothing complains", Long.parseLong("11", 2) != wanted);

        eq("an empty mask still has a spelling", "0", Rat.binary(0L));
    }

    /**
     * Order is load-bearing, not cosmetic.
     *
     * The platform walks its own NETWORK_TYPES array and joins with '|', so NR — the
     * highest bit — is printed last, not first. A table that emitted by descending bit
     * would produce a string that never matches and would mark every phone untrustworthy.
     */
    private static void theOrderIsThePlatformsOrder() {
        System.out.println("\n-- order --");
        eq("LTE before NR", "LTE|NR", Rat.format(Rat.LTE | Rat.NR));
        eq("LTE before LTE_CA before NR", "LTE|LTE_CA|NR",
                Rat.format(Rat.LTE | Rat.LTE_CA | Rat.NR));
        // Built deliberately out of order; the output must not care.
        eq("insertion order is irrelevant", "LTE|LTE_CA|NR",
                Rat.format(Rat.NR | Rat.LTE_CA | Rat.LTE));
    }

    private static void anUnrecognisedNameIsNotSilentlyDropped() {
        System.out.println("\n-- a name the table does not know --");
        Rat.Reading r = Rat.parse("LTE|NR|SOMETHING_NEW");
        eqL("the known bits are still collected", Rat.LTE | Rat.NR, r.mask);
        eqI("the unknown one is reported", 1, r.unknown.size());
        eq("by name", "SOMETHING_NEW", r.unknown.get(0));
        yes("and the reading is refused", !r.trustworthy);
    }

    private static void anEmptyMaskIsItsOwnAnswer() {
        System.out.println("\n-- UNKNOWN --");
        Rat.Reading r = Rat.parse("UNKNOWN");
        eqL("is zero", 0L, r.mask);
        yes("and is a trustworthy zero", r.trustworthy);
        eq("and formats back to UNKNOWN", "UNKNOWN", Rat.format(0L));

        Rat.Reading blank = Rat.parse("   ");
        eqL("blank is also zero", 0L, blank.mask);
        yes("but blank is not trustworthy", !blank.trustworthy);
        yes("null in, null out", Rat.parse(null) == null);
    }

    private static void presetsOnlyEverSubtract() {
        System.out.println("\n-- a preset can only take away --");
        long orig = VZW_MASK;
        for (int p : new int[]{ Rat.AUTO, Rat.LTE_ONLY, Rat.NR_ONLY, Rat.LTE_PLUS_NR }) {
            long m = Rat.preset(p, orig);
            yes(Rat.presetName(p) + " is a subset", (m & ~orig) == 0);
        }
        eqL("LTE only", Rat.LTE | Rat.LTE_CA, Rat.preset(Rat.LTE_ONLY, orig));
        eqL("5G only", Rat.NR, Rat.preset(Rat.NR_ONLY, orig));
        eqL("LTE + 5G", Rat.LTE | Rat.LTE_CA | Rat.NR, Rat.preset(Rat.LTE_PLUS_NR, orig));
        eqL("auto is the original, untouched", orig, Rat.preset(Rat.AUTO, orig));
        yes("5G only is the one that carries a warning", Rat.risky(Rat.NR_ONLY));
        yes("LTE only does not", !Rat.risky(Rat.LTE_ONLY));
        eq("restore writes the original back", Rat.binary(orig), Rat.restore(orig));
    }

    /** A SIM with no 5G must not be offered a 5G lock that would kill the radio. */
    private static void aPresetTheCarrierForbidsComesBackEmpty() {
        System.out.println("\n-- a preset the carrier does not allow --");
        long lteOnlySim = Rat.LTE | Rat.LTE_CA;
        eqL("5G only on an LTE-only SIM is empty", 0L,
                Rat.preset(Rat.NR_ONLY, lteOnlySim));
        eqL("LTE only on it is unchanged", lteOnlySim,
                Rat.preset(Rat.LTE_ONLY, lteOnlySim));
    }

    private static void whichIdentifiesWhatWasApplied() {
        System.out.println("\n-- reading back which preset is live --");
        long orig = VZW_MASK;
        eqI("untouched", Rat.AUTO, Rat.which(orig, orig));
        eqI("LTE only", Rat.LTE_ONLY, Rat.which(Rat.preset(Rat.LTE_ONLY, orig), orig));
        eqI("5G only", Rat.NR_ONLY, Rat.which(Rat.preset(Rat.NR_ONLY, orig), orig));
        eqI("something else entirely", -1, Rat.which(Rat.LTE, orig));

        // On a SIM where the lock changes nothing, say so rather than claim a lock.
        long lteOnlySim = Rat.LTE | Rat.LTE_CA;
        eqI("an LTE lock on an LTE-only SIM is not a lock",
                Rat.AUTO, Rat.which(Rat.preset(Rat.LTE_ONLY, lteOnlySim), lteOnlySim));
    }

    /** exec hands back whatever the backend printed, which is not always one clean line. */
    private static void theOutputIsReadLeniently() {
        System.out.println("\n-- untidy output --");
        eqL("trailing newline", VZW_MASK, Rat.parse(VZW + "\n").mask);
        eqL("leading blank line", VZW_MASK, Rat.parse("\n" + VZW + "\n").mask);
        eqL("a warning above the answer", VZW_MASK,
                Rat.parse("WARNING: something\n" + VZW).mask);
        yes("and it is still trustworthy", Rat.parse(VZW + "\n").trustworthy);
    }

    private static void describeSaysSomethingUseful() {
        System.out.println("\n-- the status line --");
        eq("both", "LTE + 5G", Rat.describe(Rat.LTE | Rat.NR));
        eq("lte only", "LTE", Rat.describe(Rat.LTE | Rat.LTE_CA));
        eq("nr only", "5G", Rat.describe(Rat.NR));
        eq("nothing", "nothing — the modem has no radio", Rat.describe(0L));
        eq("the real one counts the legacy tail", "LTE + 5G, plus 4 older technologies",
                Rat.describe(VZW_MASK));
    }

    // ------------------------------------------------------------------ harness

    private static void eq(String what, String want, String got) {
        if (want == null ? got == null : want.equals(got)) {
            System.out.println("   ok   " + what + "  =  " + got);
        } else {
            System.out.println("  FAIL  " + what + "  want " + want + "  got " + got);
            failures++;
        }
    }

    private static void eqL(String what, long want, long got) {
        if (want == got) System.out.println("   ok   " + what + "  =  " + got);
        else { System.out.println("  FAIL  " + what + "  want " + want + "  got " + got); failures++; }
    }

    private static void eqI(String what, int want, int got) {
        if (want == got) System.out.println("   ok   " + what + "  =  " + got);
        else { System.out.println("  FAIL  " + what + "  want " + want + "  got " + got); failures++; }
    }

    /** Whether the shell handler's {@code Long.parseLong(arg, 2)} would accept this. */
    private static boolean parsesAsBinary(String s) {
        try {
            Long.parseLong(s, 2);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void yes(String what, boolean got) {
        if (got) System.out.println("   ok   " + what);
        else { System.out.println("  FAIL  " + what); failures++; }
    }
}
