import com.boresight.SkyView;

/**
 * Tests for the GNSS carrier-frequency to signal-name decode.
 *
 * This is a lookup table, and lookup tables fail quietly. A tolerance set too tight
 * drops a whole constellation off the readout; one set too wide labels a satellite as
 * something it is not, and both look exactly like "the sky is a bit thin today". The
 * frequencies below are the published centres, not measurements, because that is what
 * the table is claiming to know.
 *
 * The case worth the whole file is 1575.42 MHz. GPS L1, Galileo E1 and BeiDou B1C all
 * sit on it, so a decode that reads the frequency without the constellation cannot be
 * right — it can only be right about GPS and quietly wrong about the other two.
 */
public class SkyTest {

    private static int failures;

    // GnssStatus constellation constants.
    private static final int GPS = 1, SBAS = 2, GLONASS = 3, QZSS = 4,
                             BEIDOU = 5, GALILEO = 6, NAVIC = 7;

    public static void main(String[] args) {
        oneFrequencyIsThreeDifferentSignals();
        theUpperBandDecodes();
        theLowerBandDecodes();
        glonassIsFdmaAndNeedsRoom();
        theLowerBandIsDefinedByItsAllocation();
        anUnknownCarrierStillReportsItsNumber();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("SkyTest ok");
    }

    /** The reason the constellation has to be an argument at all. */
    private static void oneFrequencyIsThreeDifferentSignals() {
        System.out.println("\n-- 1575.42 MHz, read three ways --");
        eq("GPS", "L1", band(GPS, 1575.42));
        eq("Galileo", "E1", band(GALILEO, 1575.42));
        eq("BeiDou", "B1C", band(BEIDOU, 1575.42));
        eq("QZSS", "L1", band(QZSS, 1575.42));
        eq("SBAS", "L1", band(SBAS, 1575.42));
    }

    private static void theUpperBandDecodes() {
        System.out.println("\n-- upper band --");
        eq("GPS L2", "L2", band(GPS, 1227.60));
        eq("BeiDou B1I", "B1I", band(BEIDOU, 1561.098));
        eq("BeiDou B3", "B3", band(BEIDOU, 1268.52));
        eq("Galileo E6", "E6", band(GALILEO, 1278.75));
    }

    private static void theLowerBandDecodes() {
        System.out.println("\n-- lower band: the one dual-frequency means --");
        eq("GPS L5", "L5", band(GPS, 1176.45));
        eq("Galileo E5a", "E5a", band(GALILEO, 1176.45));
        eq("BeiDou B2a", "B2a", band(BEIDOU, 1176.45));
        eq("NavIC L5", "L5", band(NAVIC, 1176.45));
        eq("Galileo E5b", "E5b", band(GALILEO, 1207.14));
        eq("Galileo E5 AltBOC", "E5", band(GALILEO, 1191.795));
        // Both phones to hand advertise exactly these three on the lower band.
        check("GPS L5 is lower", SkyView.lowerBand(1176.45e6f));
        check("Galileo E5a is lower", SkyView.lowerBand(1176.45e6f));
        check("and L1 is not", !SkyView.lowerBand(1575.42e6f));
    }

    /**
     * GLONASS is frequency-division, so no two satellites share a carrier: L1 runs
     * 1602 + k x 0.5625 MHz for k from -7 to +6. A tolerance picked for the CDMA
     * systems would decode the middle of the constellation and drop both ends.
     */
    private static void glonassIsFdmaAndNeedsRoom() {
        System.out.println("\n-- GLONASS, every channel --");
        for (int k = -7; k <= 6; k++) {
            eq("L1 channel " + k, "G1", band(GLONASS, 1602.0 + k * 0.5625));
        }
        for (int k = -7; k <= 6; k++) {
            eq("L2 channel " + k, "G2", band(GLONASS, 1246.0 + k * 0.4375));
        }
        eq("G3 is CDMA and fixed", "G3", band(GLONASS, 1202.025));
        // The three must not run into each other at those widths.
        check("G1 and G2 stay apart", !band(GLONASS, 1602.0).equals(band(GLONASS, 1246.0)));
        check("G2 and G3 stay apart",
                !band(GLONASS, 1246.0).equals(band(GLONASS, 1202.025)));
    }

    /**
     * Defined by the allocation rather than by naming signals, so a system this code
     * has never heard of is still counted on the right side of the line.
     */
    private static void theLowerBandIsDefinedByItsAllocation() {
        System.out.println("\n-- the 1164-1215 MHz block --");
        check("1164 is in", SkyView.lowerBand(1164e6f));
        check("1215 is in", SkyView.lowerBand(1215e6f));
        check("1163.9 is out", !SkyView.lowerBand(1163.9e6f));
        check("1215.1 is out", !SkyView.lowerBand(1215.1e6f));
        check("B1I is out", !SkyView.lowerBand(1561.098e6f));
        check("G1 is out", !SkyView.lowerBand(1602e6f));
        // An unmapped carrier inside the block still counts, which is the point.
        check("an unnamed carrier inside it counts", SkyView.lowerBand(1190e6f));
    }

    /**
     * Unrecognised is not the same as unknown. Printing the number keeps a satellite
     * on the readout and tells whoever reads it exactly what to look up, instead of
     * silently dropping it or inventing a name for it.
     */
    private static void anUnknownCarrierStillReportsItsNumber() {
        System.out.println("\n-- nothing matched --");
        eq("a carrier off the table", "1400 MHz", band(GPS, 1400.0));
        eq("an unknown constellation", "1575 MHz", band(99, 1575.42));
        eq("zero is no reading at all", "", band(GPS, 0.0));
        eq("negative is no reading either", "", band(GPS, -1.0));
    }

    // ---------------------------------------------------------------- harness

    /** MHz in, because every published figure is quoted that way. */
    private static String band(int constellation, double mhz) {
        return SkyView.bandOf(constellation, (float) (mhz * 1e6));
    }

    private static void eq(String what, String want, String got) {
        check(what + " = " + (got.isEmpty() ? "(none)" : got)
                + (want.equals(got) ? "" : "  (wanted " + want + ")"), want.equals(got));
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
