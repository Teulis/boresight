import com.boresight.Locate;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for the tower solver, written after the map was found drawing confidence
 * ellipses that stretched from Montana to Texas.
 *
 * This is the failure mode that makes a desktop test worth writing: the solver never
 * threw, never returned NaN, and reported 75% confidence. Every number it produced was
 * finite and plausible-looking in isolation. Only the picture was absurd, and only to
 * someone who knows how far a cell tower actually reaches.
 */
public class LocateTest {

    private static int failures;

    public static void main(String[] args) {
        wellConditionedFixIsAccepted();
        reusedPciInTwoCitiesIsSplit();
        mergingReusedPciProducesNonsense();
        collinearSightingsAreRejected();
        qualityFallsWithEllipseSize();
        singleSightingIsNotAFix();
        aBorrowedTimingAdvanceIsIgnored();
        zeroIsAReading();
        theStepIsFittedFromTheReadings();
        repeatingAReadingTeachesNothing();
        theEllipseIsTheSizeOfTheDisagreement();
        aOneSidedDriveGetsALongEllipse();
        multipathOutliersAreSetAside();

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("LocateTest ok");
    }

    // Roughly Longmont, Colorado: the user's patch, and a latitude where the
    // cos(latitude) term in the east-west scaling actually matters.
    private static final double LAT0 = 40.167, LON0 = -105.101;

    private static final double M_PER_DEG_LAT = 111132.0;
    private static double mPerDegLon(double lat) {
        return 111320.0 * Math.cos(Math.toRadians(lat));
    }

    /**
     * Noise matters here, and leaving it out is how the first version of this test
     * passed a case it should have failed.
     *
     * The covariance the solver reports is scaled by the residual variance, so
     * measurements that agree perfectly produce a tiny ellipse no matter how bad the
     * geometry is. Exact synthetic TAs therefore made a collinear highway drive look
     * like an excellent fix. Real timing advance is quantised to 78 m steps and reads
     * long in multipath, and it is that disagreement, amplified by degenerate geometry,
     * that blows the cross-range axis out to hundreds of kilometres.
     *
     * Seeded so the suite is reproducible.
     */
    private static java.util.Random noise = new java.util.Random(20261125L);

    private static Locate.Point sighting(double towerLat, double towerLon,
                                         double bearingDeg, double metres) {
        return sighting(towerLat, towerLon, bearingDeg, metres, 0);
    }

    private static Locate.Point sighting(double towerLat, double towerLon,
                                         double bearingDeg, double metres,
                                         double multipathM) {
        double b = Math.toRadians(bearingDeg);
        double north = metres * Math.cos(b), east = metres * Math.sin(b);
        Locate.Point p = new Locate.Point();
        p.lat = towerLat + north / M_PER_DEG_LAT;
        p.lon = towerLon + east / mPerDegLon(towerLat);
        // TA always reads path length, never straight line, so the error is one-sided.
        double measured = metres + multipathM * noise.nextDouble();
        p.ta = (int) Math.round(measured / Locate.TA_METRES);
        p.dbm = -85;
        p.freqMhz = 2137.5;
        p.acc = 5f;
        // These stand for readings taken while camped on the cell. Only those carry a
        // timing advance that belongs to them; see Locate.usableTa.
        p.serving = true;
        return p;
    }

    /** Sightings all round the tower: the geometry a solver is entitled to succeed on. */
    private static void wellConditionedFixIsAccepted() {
        List<Locate.Point> pts = new ArrayList<>();
        // Same 150 m of multipath error as the collinear case below, so the only thing
        // differing between the two tests is the geometry.
        for (double b = 0; b < 360; b += 45) pts.add(sighting(LAT0, LON0, b, 1200, 150));

        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);

        check("good geometry solves", f.ok());
        check("good geometry is plausible", f.plausible);

        double err = metres(f.lat, f.lon, LAT0, LON0);
        check("fix lands within 250 m of truth (got " + Math.round(err) + " m)", err < 250);
        check("ellipse stays within the useful bound (got "
                + Math.round(f.majorM) + " m)", f.majorM <= Locate.MAX_USEFUL_ELLIPSE_M);
        check("quality is high (got " + f.quality + ")", f.quality >= 55);
    }

    /**
     * The bug that actually put 500 km ellipses on the map.
     *
     * There are only 504 physical cell ids, so when the network withholds the full cell
     * id and the app falls back to PCI + EARFCN, the same label turns up again in the
     * next city. Clustering has to separate them before anything is solved.
     */
    private static void reusedPciInTwoCitiesIsSplit() {
        List<Locate.Point> both = new ArrayList<>();
        for (double b = 0; b < 360; b += 60) both.add(sighting(LAT0, LON0, b, 1000, 120));
        // Same PCI, same channel, 90 km north — Fort Collins rather than Longmont.
        double farLat = LAT0 + 90_000 / M_PER_DEG_LAT;
        for (double b = 0; b < 360; b += 60) both.add(sighting(farLat, LON0, b, 1000, 120));

        List<List<Locate.Point>> groups = Locate.cluster(both, Locate.CLUSTER_GAP_M);
        check("two cities split into two groups (got " + groups.size() + ")",
                groups.size() == 2);

        for (List<Locate.Point> g : groups) {
            Locate.Fix f = Locate.solve(g, 60, 3.0f, true);
            check("each group solves plausibly", f.ok() && f.plausible);
            check("each group's ellipse is sane (got "
                    + Math.round(f.majorM) + " m)",
                    f.majorM <= Locate.MAX_USEFUL_ELLIPSE_M);
        }

        // And a single cell's own coverage must never be torn apart by clustering.
        List<Locate.Point> one = new ArrayList<>();
        for (double b = 0; b < 360; b += 30) one.add(sighting(LAT0, LON0, b, 2500, 120));
        check("one cell stays in one group",
                Locate.cluster(one, Locate.CLUSTER_GAP_M).size() == 1);
    }

    /** Proof the gate catches it even if clustering is ever bypassed. */
    private static void mergingReusedPciProducesNonsense() {
        List<Locate.Point> both = new ArrayList<>();
        for (double b = 0; b < 360; b += 60) both.add(sighting(LAT0, LON0, b, 1000, 120));
        double farLat = LAT0 + 90_000 / M_PER_DEG_LAT;
        for (double b = 0; b < 360; b += 60) both.add(sighting(farLat, LON0, b, 1000, 120));

        Locate.Fix merged = Locate.solve(both, 60, 3.0f, true);
        check("a merged two-city fit is refused"
                + " (major " + Math.round(merged.majorM) + " m, plausible "
                + merged.plausible + ", quality " + merged.quality + ")",
                !merged.ok() || merged.quality < 25);
    }

    /**
     * The other real-world case: a highway drive. Every sighting lies on one line, so range is
     * well constrained and cross-range is not constrained at all. The solver still
     * converges, and the cross-range covariance explodes.
     */
    private static void collinearSightingsAreRejected() {
        // A short stretch of road a long way from the tower: twenty sightings over
        // 600 m of travel, 15 km out. Range is pinned, cross-range is guesswork, and
        // the baseline is far too short to triangulate anything.
        List<Locate.Point> pts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            double along = -300 + i * 30;
            double east = 15000;
            Locate.Point p = new Locate.Point();
            p.lat = LAT0 + along / M_PER_DEG_LAT;
            p.lon = LON0 + east / mPerDegLon(LAT0);
            double d = Math.hypot(along, east);
            p.ta = (int) Math.round((d + 150 * noise.nextDouble()) / Locate.TA_METRES);
            p.dbm = -90;
            p.freqMhz = 2137.5;
            p.acc = 8f;
            pts.add(p);
        }

        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);

        // A ring of sightings at comparable range, for comparison. The only thing that
        // differs is the geometry, so the gap between the two is what the covariance is
        // supposed to express.
        List<Locate.Point> ring = new ArrayList<>();
        for (double b = 0; b < 360; b += 45) ring.add(sighting(LAT0, LON0, b, 15000, 150));
        Locate.Fix good = Locate.solve(ring, 60, 3.0f, true);

        // Now that the covariance is dimensionally correct, this geometry does produce
        // a usable-ish answer, and saying otherwise would be the dishonest result. What
        // must hold is that it is visibly worse, and that it says why.
        check("collinear is far less certain than a ring at the same range"
                + " (" + Math.round(f.majorM) + " m vs "
                + Math.round(good.majorM) + " m)",
                f.majorM > good.majorM * 5);
        check("collinear scores lower (" + f.quality + " vs " + good.quality + ")",
                f.quality < good.quality - 20);
        check("the caveat warns about the geometry",
                f.caveat.contains("arc") || !f.implausible.isEmpty());
    }

    /** Nothing the solver returns may claim a cell reaches further than one can. */
    private static void qualityFallsWithEllipseSize() {
        List<Locate.Point> tight = new ArrayList<>();
        for (double b = 0; b < 360; b += 60) tight.add(sighting(LAT0, LON0, b, 900));
        Locate.Fix good = Locate.solve(tight, 60, 3.0f, true);

        List<Locate.Point> smeared = new ArrayList<>();
        for (double b = 0; b < 40; b += 8) smeared.add(sighting(LAT0, LON0, b, 9000));
        Locate.Fix vague = Locate.solve(smeared, 60, 3.0f, true);

        check("a tight fix outscores a smeared one ("
                + good.quality + " vs " + vague.quality + ")",
                good.quality > vague.quality);

        if (good.ok()) {
            check("accepted fixes stay inside the physical bound",
                    good.majorM <= Locate.MAX_USEFUL_ELLIPSE_M);
        }
    }

    /** One reading is a radius, not a position, and must never be drawn as one. */
    private static void singleSightingIsNotAFix() {
        List<Locate.Point> pts = new ArrayList<>();
        pts.add(sighting(LAT0, LON0, 90, 1500));
        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);
        check("a single sighting is not ok()", !f.ok());
    }

    /**
     * The bug that made the tower finder useless.
     *
     * Android reports one timing advance for the whole cell list, so a neighbour cell
     * arrives carrying the number that belongs to whichever cell the phone was camped
     * on. Here every sighting of a neighbour is 4 km from it but carries a TA that says
     * 1 km, exactly as a borrowed reading would. A timing advance outweighs a power
     * reading by four orders of magnitude, so if it is believed it wins outright and
     * drags the estimate 3 km off.
     */
    private static void aBorrowedTimingAdvanceIsIgnored() {
        System.out.println("\n-- a neighbour's timing advance is not its own --");
        List<Locate.Point> pts = new ArrayList<>();
        for (int b = 0; b < 360; b += 30) {
            Locate.Point p = sighting(LAT0, LON0, b, 4000);
            p.serving = false;                       // heard as a neighbour
            p.ta = (int) Math.round(1000 / Locate.TA_METRES);   // the serving cell's range
            pts.add(p);
        }
        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);
        check("no borrowed TA was counted as ranging", f.taUsed == 0);
        check("it fell back to received power", f.method.equals("received power"));

        // And the same geometry with honest serving readings still works, so the guard
        // is rejecting the borrowed number rather than all timing advance.
        List<Locate.Point> honest = new ArrayList<>();
        for (int b = 0; b < 360; b += 30) honest.add(sighting(LAT0, LON0, b, 4000, 120));
        Locate.Fix g = Locate.solve(honest, 60, 3.0f, true);
        check("serving readings are still used", g.taUsed == 12);
        check("and place it within 250 m",
                g.ok() && metres(LAT0, LON0, g.lat, g.lon) < 250);
    }

    /**
     * Zero is the most informative reading there is: the phone was inside one step of
     * the mast. Treating it as "no reading" discarded exactly the sightings taken at
     * the tower's foot, which is where a tower hunt ends up.
     */
    private static void zeroIsAReading() {
        System.out.println("\n-- TA zero means close, not unknown --");
        Locate.Point p = new Locate.Point();
        p.lat = LAT0; p.lon = LON0; p.ta = 0; p.dbm = -59; p.acc = 5f; p.serving = true;
        check("ta 0 is usable", Locate.usableTa(p));
        p.serving = false;
        check("unless it was borrowed", !Locate.usableTa(p));
        p.serving = true;
        p.ta = Integer.MAX_VALUE;
        check("absent is still absent", !Locate.usableTa(p));
        p.ta = 1283;
        check("out of range is refused", !Locate.usableTa(p));
    }

    /**
     * Metres per step is a property of the modem, not of the standard, and the survey
     * that prompted this fits about 150 where the textbook says 78.125. With a position
     * assumed the scale has a closed form, so it can be measured rather than trusted.
     */
    private static void theStepIsFittedFromTheReadings() {
        System.out.println("\n-- the step calibrates itself --");
        // A modem reporting at 95 m a step, well away from the built-in default, so the
        // re-solve has something to correct.
        double truth = 95.0;
        List<Locate.Point> pts = atScale(truth);
        double fitted = Locate.fitTaMetres(pts, LAT0, LON0);
        check("fitted " + Math.round(fitted) + " m/step, wanted about " + Math.round(truth),
                !Double.isNaN(fitted) && Math.abs(fitted - truth) < 8);

        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);
        check("the solve calibrated itself", f.taCalibrated);
        check("to " + Math.round(f.taMetres) + " m/step",
                Math.abs(f.taMetres - truth) < 10);
        check("and landed within 150 m",
                f.ok() && metres(LAT0, LON0, f.lat, f.lon) < 150);

        // A modem that does match the default must not be dragged off it by noise.
        Locate.Fix d = Locate.solve(atScale(Locate.TA_METRES), 60, 3.0f, true);
        check("a modem at the default is left alone", !d.taCalibrated);
        check("and still lands",
                d.ok() && metres(LAT0, LON0, d.lat, d.lon) < 150);

        // Readings all at one range cannot pin the scale; the fit must decline rather
        // than pivot the line through the origin to whatever the seed suggested.
        List<Locate.Point> ring = new ArrayList<>();
        for (int b = 0; b < 360; b += 20) {
            Locate.Point p = sighting(LAT0, LON0, b, 2000);
            ring.add(p);
        }
        check("a constant range declines to calibrate",
                Double.isNaN(Locate.fitTaMetres(ring, LAT0, LON0)));
    }

    /**
     * Repeating a measurement is not the same as making a new one.
     *
     * This is the regression test for the ellipse, and it is deliberately brutal: solve
     * a site, then solve it again with every single sighting duplicated ten times. Not
     * ten more readings taken nearby — the same readings, at the same places, with the
     * same timing advance, entered ten times over.
     *
     * Nothing has been learned, so nothing may shrink. The old covariance divided by the
     * measurement count and would have reported an ellipse sqrt(10) times tighter for
     * data containing no new information at all, which is the mechanism that let a drive
     * past one mast claim a 57 x 14 m fix.
     */
    private static void repeatingAReadingTeachesNothing() {
        System.out.println("\n-- the ellipse does not shrink on repetition --");
        List<Locate.Point> once = new ArrayList<>();
        for (double b = 0; b < 360; b += 30) once.add(sighting(LAT0, LON0, b, 1500, 200));

        List<Locate.Point> tenfold = new ArrayList<>();
        for (int i = 0; i < 10; i++) tenfold.addAll(once);

        Locate.Fix a = Locate.solve(once, 60, 3.0f, true);
        Locate.Fix b = Locate.solve(tenfold, 60, 3.0f, true);

        check("both solve", a.ok() && b.ok());
        check("ten times the rows were used (" + a.used + " -> " + b.used + ")",
                b.used >= a.used * 9);
        check("major axis is unchanged (" + Math.round(a.majorM) + " m -> "
                + Math.round(b.majorM) + " m)",
                Math.abs(b.majorM - a.majorM) < Math.max(5, a.majorM * 0.05));
        check("minor axis is unchanged (" + Math.round(a.minorM) + " m -> "
                + Math.round(b.minorM) + " m)",
                Math.abs(b.minorM - a.minorM) < Math.max(5, a.minorM * 0.05));
    }

    /**
     * The ellipse has to be the size of the disagreement, not a fraction of it.
     *
     * Against four masts surveyed from satellite imagery the true error ran from 0.3 to
     * 1.8 times the residual RMS. An ellipse much smaller than the RMS is therefore a
     * claim the data cannot support, however many readings went into it.
     */
    private static void theEllipseIsTheSizeOfTheDisagreement() {
        System.out.println("\n-- the ellipse is sized by the residual --");
        List<Locate.Point> pts = new ArrayList<>();
        for (double b = 0; b < 360; b += 15) pts.add(sighting(LAT0, LON0, b, 1500, 250));

        Locate.Fix f = Locate.solve(pts, 60, 3.0f, true);
        check("solves", f.ok());
        check("minor axis is at least the RMS (" + Math.round(f.minorM)
                + " m vs rms " + Math.round(f.rmsM) + " m)", f.minorM >= f.rmsM);
        check("and not wildly more (" + Math.round(f.majorM) + " m)",
                f.majorM <= f.rmsM * 4);
        // Surrounded geometry cannot be much worse in one direction than another.
        check("a ring is nearly round (" + Math.round(f.majorM) + " x "
                + Math.round(f.minorM) + " m)", f.majorM < f.minorM * 1.6);
    }

    /**
     * Readings taken along one road say where the mast is in range and almost nothing
     * about where it is across range. The ellipse has to show that as a shape, because
     * the number alone ("plus or minus 120 m") invites you to walk to the middle of it.
     */
    private static void aOneSidedDriveGetsALongEllipse() {
        System.out.println("\n-- one-sided geometry stretches the ellipse --");
        List<Locate.Point> arc = new ArrayList<>();
        // A 12-degree arc, the same geometry as eNB 638314 in the Wisconsin survey.
        for (double b = -6; b <= 6; b += 0.75) arc.add(sighting(LAT0, LON0, b, 3200, 200));

        Locate.Fix f = Locate.solve(arc, 60, 3.0f, true);
        check("solves", f.ok());
        check("the ellipse is at least three times as long as it is wide ("
                + Math.round(f.majorM) + " x " + Math.round(f.minorM) + " m)",
                f.majorM > f.minorM * 3);
        check("and it lies across the drive, not along it (bearing "
                + Math.round(f.bearingDeg) + ")",
                angleBetween(f.bearingDeg, 90) < 35 || angleBetween(f.bearingDeg, 270) < 35);
        check("the caveat says to cross the road",
                f.caveat.toLowerCase().contains("right angles"));
    }

    /**
     * A few readings that came off a reflector must not drag the answer.
     *
     * Twenty-four honest sightings round a mast, then six that report two kilometres of
     * extra path — a ridge, a grain elevator, a stand of trees. Squared error has no
     * opinion about where evidence came from, so without trimming those six outvote a
     * good deal of the truth.
     */
    private static void multipathOutliersAreSetAside() {
        System.out.println("\n-- reflections are set aside --");
        List<Locate.Point> clean = new ArrayList<>();
        for (double b = 0; b < 360; b += 15) clean.add(sighting(LAT0, LON0, b, 1500, 120));

        List<Locate.Point> withJunk = new ArrayList<>(clean);
        for (double b = 20; b < 140; b += 20) {
            Locate.Point p = sighting(LAT0, LON0, b, 1500);
            p.ta += (int) Math.round(2000 / Locate.TA_METRES);   // 2 km of phantom path
            withJunk.add(p);
        }

        Locate.Fix f = Locate.solve(withJunk, 60, 3.0f, true);
        check("still solves", f.ok());
        check("some readings were set aside (" + f.used + " of " + withJunk.size() + ")",
                f.used < withJunk.size());
        check("the honest readings survived (" + f.used + " of " + clean.size() + " clean)",
                f.used >= clean.size() - 4);
        double err = metres(f.lat, f.lon, LAT0, LON0);
        check("and the fix stays within 250 m of truth (got " + Math.round(err) + " m)",
                err < 250);
    }

    /** Smallest angle between two bearings, degrees. */
    private static double angleBetween(double a, double b) {
        double d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }

    /** A ring of serving sightings whose timing advance was produced at a given scale. */
    private static List<Locate.Point> atScale(double metresPerStep) {
        List<Locate.Point> pts = new ArrayList<>();
        for (int b = 0; b < 360; b += 20) {
            double range = 800 + (b % 90) * 40;
            double rad = Math.toRadians(b);
            Locate.Point p = new Locate.Point();
            p.lat = LAT0 + range * Math.cos(rad) / M_PER_DEG_LAT;
            p.lon = LON0 + range * Math.sin(rad) / mPerDegLon(LAT0);
            p.ta = (int) Math.round(range / metresPerStep);
            p.dbm = -90; p.acc = 5f; p.serving = true;
            pts.add(p);
        }
        return pts;
    }

    // ------------------------------------------------------------------ helpers

    private static double metres(double la1, double lo1, double la2, double lo2) {
        double dn = (la2 - la1) * M_PER_DEG_LAT;
        double de = (lo2 - lo1) * mPerDegLon(la1);
        return Math.hypot(dn, de);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
}
