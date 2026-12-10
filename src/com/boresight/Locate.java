package com.boresight;

import java.util.ArrayList;
import java.util.List;

/**
 * Estimates where a cell is transmitting from, using only sightings this phone recorded.
 *
 * Two kinds of evidence, in order of how much they are worth:
 *
 *   Timing advance. On LTE the network tells the handset how early to transmit, in units
 *   of 16·Ts. One step is c·16·Ts/2 = 78.1 m of one-way path, so a TA reading is a real
 *   ranging measurement. It is coarse and it measures path length rather than straight
 *   line, so it reads long in multipath, but it is measured rather than modelled.
 *
 *   Received power. Converting RSRP to a distance needs a propagation model and the
 *   tower's radiated power, neither of which we know. The model is fitted from TA data
 *   when there is any, and otherwise falls back to defaults the user can tune. Treat
 *   power-only estimates as an order of magnitude, not a fix.
 *
 * The solve is a damped Gauss-Newton on a local tangent plane, minimising the weighted
 * squared error between measured ranges and the distance from each sighting to the
 * candidate position. It reports a covariance ellipse, because the honest answer to
 * "where is the tower" after driving one straight road is "somewhere on this line".
 */
public final class Locate {

    /**
     * Metres of range per unit of the timing advance Android reports.
     *
     * The textbook figure is 78.125 m: a step is 16·Ts of round trip, Ts = 1/(15000·2048),
     * so c·16·Ts is 156.25 m of travel and half of that is the one-way distance. This
     * constant is near twice that, because measurement says so and the textbook is
     * describing a different number from the one {@code getTimingAdvance} hands over.
     *
     * This value is no longer inferred. Four masts in Marathon County, Wisconsin were
     * surveyed from satellite imagery to the centre of the gravel pad, and the scale was
     * measured with the position held at the true location — which removes the
     * position/scale trade that makes a free fit flatter itself:
     *
     *     eNB 94097   736 readings   148.58 m/step
     *     eNB 102535  324 readings   148.13 m/step
     *     eNB 121265  211 readings   150.49 m/step
     *     eNB 638314  649 readings   149.47 m/step
     *     mean 149.17 m, spread 1.04 m — 0.7% across four sites
     *
     * Four independent drives, distances from 73 m to 5 km, agreeing to under a percent.
     * That is a property of the handset, not of any site, which is why it is a constant
     * and why {@link #solve} no longer lets a single site's geometry argue with it
     * cheaply.
     *
     * The value sits a few percent under 156.25 for the reason it should: timing advance
     * measures path length, and a straight line between two points is never longer than
     * the path, so fitting against straight-line distance reads slightly low.
     *
     * Whether every modem reports it this way is not established, which is why
     * {@link #fitTaMetres} exists: given enough readings a survey calibrates itself and
     * this is only the starting point.
     */
    public static final double TA_METRES = 149.17;

    /** What the figure would be if the reported value were a raw 16·Ts round-trip count. */
    public static final double TA_METRES_TEXTBOOK = 78.125;

    /** Defaults when nothing can be fitted. A macro sector and a middling exponent. */
    public static final double DEFAULT_EIRP_DBM = 60.0;
    public static final double DEFAULT_EXPONENT = 3.0;

    public static class Fix {
        public double lat, lon;
        /** 1-sigma circular error, metres. */
        public double sigmaM;
        /** Covariance ellipse: semi-axes in metres and the major axis bearing, degrees true. */
        public double majorM, minorM, bearingDeg;
        /** RMS of the range residuals, metres. */
        public double rmsM;
        public int used, taUsed;
        /** Located sightings offered to the solver, before any were set aside. */
        public int seen;
        public String method = "none";
        /** 0 to 100. Geometry, agreement and evidence type all feed this. */
        public int quality;
        public String caveat = "";
        public double eirpDbm = DEFAULT_EIRP_DBM, exponent = DEFAULT_EXPONENT;
        public boolean fitted;
        /** Metres per timing-advance step this fix was solved with. */
        public double taMetres = TA_METRES;
        /** True when that figure was fitted from these readings rather than assumed. */
        public boolean taCalibrated;
        /** Mean measured range, useful as a sanity check against the ellipse. */
        public double meanRangeM;

        /**
         * False when the solution is not physically possible for a terrestrial cell —
         * the estimate landed further from the sightings than any tower could serve, or
         * the uncertainty ellipse is larger than a cell could ever be. A degenerate fit
         * still produces finite numbers, so without this the map cheerfully draws a
         * confidence ellipse spanning several states.
         */
        public boolean plausible = true;
        /** Why it was rejected, when it was. */
        public String implausible = "";

        public boolean ok() { return used >= 2 && !Double.isNaN(lat) && plausible; }
    }

    /**
     * The furthest a terrestrial cell can plausibly be from somewhere it was received.
     *
     * LTE's timing-advance field tops out around 100 km with the extended cyclic prefix,
     * and real macro cells are a small fraction of that. Anything beyond this is not a
     * distant tower, it is a failed solve.
     */
    public static final double MAX_CELL_RANGE_M = 100_000;

    /**
     * Largest uncertainty worth drawing.
     *
     * Set from real data rather than theory. With a 20 km bound, a mountain highway
     * drive still produced half a dozen overlapping ellipses 20 km across,
     * labelled around 47% — technically inside the physical limit and completely useless
     * for finding a tower. An estimate earns a pin on the map when it narrows the search
     * to something you could drive to and see. Past a few kilometres it does not, and
     * drawing it anyway makes the map worse than leaving it blank.
     */
    public static final double MAX_USEFUL_ELLIPSE_M = 5_000;

    /** A sighting reduced to what the solver needs. */
    public static class Point {
        public double lat, lon;
        public float acc;
        public int dbm = Integer.MAX_VALUE;
        public int ta = Integer.MAX_VALUE;
        public double freqMhz = Double.NaN;
        /**
         * Whether the phone was camped on this cell when the reading was taken.
         *
         * Only the serving cell's timing advance means anything. See {@link #usableTa}.
         */
        public boolean serving;
        /** Which face of the mast this came through, or -1. See {@link Site#faceOf}. */
        public int face = -1;

        public Point() {}

        public Point(double lat, double lon, int dbm, int ta, double freqMhz, float acc) {
            this(lat, lon, dbm, ta, freqMhz, acc, true);
        }

        public Point(double lat, double lon, int dbm, int ta, double freqMhz, float acc,
                     boolean serving) {
            this.lat = lat; this.lon = lon; this.dbm = dbm; this.ta = ta;
            this.freqMhz = freqMhz; this.acc = acc; this.serving = serving;
        }
    }

    /**
     * Whether a sighting's timing advance is a measurement of anything.
     *
     * Two conditions, and the first is the one that was missing. Android hands the same
     * {@code getTimingAdvance} back on every entry in the cell list, not just the cell
     * the phone is camped on, so a neighbour arrives carrying the serving cell's number.
     * In the survey that prompted this, 1,945 of the 2,068 samples holding more than one
     * cell reported one identical advance across all of them, and 6,821 of 6,957
     * neighbour sightings carried a borrowed one. Because a timing advance is weighted
     * as a real range and received power is not — four orders of magnitude between them
     * — one borrowed number outvotes every honest reading, and every neighbour cell gets
     * solved to wherever the serving cell was. That is the whole of "the triangulation
     * is garbage".
     *
     * The second is that zero is a reading. It is the most informative one there is:
     * the phone was inside a single step of the mast. Treating it as absent threw away
     * exactly the sightings taken at the tower's foot.
     */
    public static boolean usableTa(Point p) {
        return p != null && p.serving && Sampler.has(p.ta) && p.ta >= 0 && p.ta <= 1282;
    }

    /**
     * Split sightings into geographically separate groups before solving.
     *
     * This is not an optimisation, it is a correctness fix. A cell's identity is only
     * unique when the network gives us the full cell id; when it does not — which is the
     * normal case for neighbour cells — Sampler falls back to PCI plus EARFCN. There are
     * 504 physical cell ids, so that label repeats every few kilometres. Fitting one
     * tower to every sighting carrying it merges hundreds of distinct cells spread over
     * whole states into a single imaginary transmitter somewhere in the middle, with an
     * uncertainty ellipse to match. That is what put 500 km ellipses on the map.
     *
     * Single-linkage on distance: two sightings join the same group if they are within
     * {@code gapM} of each other, so a continuous drive past one cell stays together
     * while the same PCI seen in the next city starts a new group.
     */
    public static List<List<Point>> cluster(List<Point> pts, double gapM) {
        List<List<Point>> groups = new ArrayList<>();
        if (pts == null || pts.isEmpty()) return groups;

        int n = pts.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (find(parent, i) == find(parent, j)) continue;
                if (haversineM(pts.get(i).lat, pts.get(i).lon,
                               pts.get(j).lat, pts.get(j).lon) <= gapM) {
                    parent[find(parent, i)] = find(parent, j);
                }
            }
        }

        java.util.Map<Integer, List<Point>> by = new java.util.LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            List<Point> g = by.get(root);
            if (g == null) { g = new ArrayList<>(); by.put(root, g); }
            g.add(pts.get(i));
        }
        groups.addAll(by.values());
        return groups;
    }

    /**
     * Great-circle distance in metres, in plain Java.
     *
     * Deliberately not android.location.Location.distanceBetween: clustering is pure
     * geometry and the desktop test suite has to be able to run it. At these ranges the
     * two agree to a fraction of a metre.
     */
    static double haversineM(double la1, double lo1, double la2, double lo2) {
        double r = 6371008.8;
        double p1 = Math.toRadians(la1), p2 = Math.toRadians(la2);
        double dp = Math.toRadians(la2 - la1), dl = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                 + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) { parent[i] = parent[parent[i]]; i = parent[i]; }
        return i;
    }

    /**
     * Default separation for {@link #cluster}. Comfortably past the reach of a macro
     * cell, so one cell's coverage is never split in two, and far short of the distance
     * at which a repeated PCI becomes a different cell.
     */
    public static final double CLUSTER_GAP_M = 12_000;

    // ------------------------------------------------------------------ geodesy

    static double mPerDegLat(double lat) {
        double p = Math.toRadians(lat);
        return 111132.92 - 559.82 * Math.cos(2 * p) + 1.175 * Math.cos(4 * p)
                - 0.0023 * Math.cos(6 * p);
    }

    static double mPerDegLon(double lat) {
        double p = Math.toRadians(lat);
        return 111412.84 * Math.cos(p) - 93.5 * Math.cos(3 * p) + 0.118 * Math.cos(5 * p);
    }

    // ------------------------------------------------------------------ model

    /** Free-space path loss at one metre for a frequency, in dB. */
    static double pl0(double freqMhz) {
        double f = Double.isNaN(freqMhz) || freqMhz <= 0 ? 1900 : freqMhz;
        return 20 * Math.log10(f) - 27.55;
    }

    /** Distance implied by a received level, metres. */
    static double rangeFromPower(int dbm, double freqMhz, double eirp, double n) {
        double exp = (eirp - dbm - pl0(freqMhz)) / (10 * Math.max(1.2, n));
        double d = Math.pow(10, exp);
        return Math.max(10, Math.min(60000, d));
    }

    /** Range implied by a timing advance reading, metres. */
    public static double rangeFromTa(int ta) {
        return ta * TA_METRES;
    }

    /**
     * Outlier trimming: drop readings whose residual exceeds this many times the spread,
     * re-solve, repeat.
     *
     * The spread is measured as a median absolute deviation, scaled by 1.4826 so it
     * matches a standard deviation on clean data — not as an RMS. That choice is not
     * cosmetic. An RMS is computed from the very readings being judged, so a burst of
     * bad ones inflates the threshold that is supposed to catch them: with six of thirty
     * readings two kilometres long, the RMS rises to about 890 m and the 2.25x cut lands
     * at 2000 m, just above the outliers. They survive by having been numerous enough to
     * raise their own bar. A median does not move when a minority of the data misbehaves.
     *
     * Both were graded against four masts surveyed from satellite imagery to the centre
     * of the gravel pad. The median version is better on real data as well as on the
     * pathological case:
     *
     *     untrimmed                         mean 148 m   worst 328 m
     *     RMS, k=2.25, 6 passes             mean  93 m   worst 133 m
     *     median deviation, k=2.5, 8        mean  85 m   worst 117 m
     *
     * It is a symmetric trim, and that is not obvious. Multipath makes timing advance
     * read long and never short, so dropping only the long tail looks right and is
     * wrong: removing long readings alone pushes the solution outward to compensate,
     * which on eNB 94097 took a 43 m error to 68 m. Trimming both ends took it to 26 m.
     * The physics argument is sound and the estimator built on it is biased.
     *
     * Leave-one-out across the four sites — tune on three, report the fourth — gives
     * 121 m, against 85 m when the setting is chosen on all four. That gap is the honest
     * cost of having only four surveyed masts to tune against, and the larger number is
     * the one to believe.
     */
    public static final double TRIM_K = 2.5;
    public static final int TRIM_PASSES = 8;
    /** Never trim below this many readings, however badly they agree. */
    public static final int TRIM_MIN_KEEP = 12;

    /** Fewer readings than this cannot calibrate anything; keep the default. */
    public static final int MIN_SCALE_FIT = 12;
    /** Enough real ranging to stop mixing in modelled ranges. */
    public static final int TA_ONLY_MIN = 8;
    /** A fitted scale outside these is a failed fit, not a discovery about the modem. */
    public static final double TA_METRES_MIN = 40, TA_METRES_MAX = 320;

    /**
     * Metres per timing-advance step implied by these readings about a known position.
     *
     * With the position assumed, the scale that minimises squared error has a closed
     * form — it is a straight line through the origin — so this costs one pass and no
     * search. {@link #solve} uses it to re-range and solve again, which is what lets a
     * survey calibrate the handset it was taken on instead of trusting a constant.
     *
     * @return metres per step, or NaN when the readings cannot say
     */
    public static double fitTaMetres(List<Point> pts, double lat, double lon) {
        double dt = 0, tt = 0;
        int n = 0, spread = 0, lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (Point p : pts) {
            if (!usableTa(p)) continue;
            double d = haversineM(p.lat, p.lon, lat, lon);
            dt += d * p.ta;
            tt += (double) p.ta * p.ta;
            lo = Math.min(lo, p.ta);
            hi = Math.max(hi, p.ta);
            n++;
        }
        spread = hi - lo;
        // Readings all taken at one distance fix the scale only as well as they fix the
        // position, which is to say not at all: the line through the origin can pivot.
        if (n < MIN_SCALE_FIT || tt <= 0 || spread < 8) return Double.NaN;
        double s = dt / tt;
        return s >= TA_METRES_MIN && s <= TA_METRES_MAX ? s : Double.NaN;
    }

    /**
     * Fit radiated power and path-loss exponent from the points that carry both a TA
     * range and an RSRP. Straight line fit of RSRP against log10(distance):
     * RSRP = EIRP - PL0 - 10n·log10(d).
     */
    private static boolean fitModel(List<Point> pts, Fix out) {
        List<double[]> xy = new ArrayList<>();
        double fsum = 0; int fn = 0;
        for (Point p : pts) {
            if (!usableTa(p) || p.ta <= 0 || !Sampler.has(p.dbm)) continue;
            double d = rangeFromTa(p.ta);
            if (d < 50) continue;                       // a zero-ish TA tells us nothing
            xy.add(new double[]{Math.log10(d), p.dbm});
            if (!Double.isNaN(p.freqMhz) && p.freqMhz > 0) { fsum += p.freqMhz; fn++; }
        }
        if (xy.size() < 4) return false;

        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        int n = xy.size();
        for (double[] v : xy) { sx += v[0]; sy += v[1]; sxx += v[0] * v[0]; sxy += v[0] * v[1]; }
        double den = n * sxx - sx * sx;
        if (Math.abs(den) < 1e-9) return false;
        double slope = (n * sxy - sx * sy) / den;       // = -10n
        double intercept = (sy - slope * sx) / n;       // = EIRP - PL0

        double exponent = -slope / 10.0;
        if (exponent < 1.6 || exponent > 6.0) return false;   // nonsense fit, keep defaults

        double freq = fn > 0 ? fsum / fn : 1900;
        double eirp = intercept + pl0(freq);
        if (eirp < 20 || eirp > 85) return false;

        out.exponent = exponent;
        out.eirpDbm = eirp;
        out.fitted = true;
        return true;
    }

    // ------------------------------------------------------------------ solve

    public static Fix solve(List<Point> input) {
        return solve(input, DEFAULT_EIRP_DBM, DEFAULT_EXPONENT, true);
    }

    /**
     * @param eirpDbm   assumed radiated power when the model cannot be fitted
     * @param exponent  assumed path-loss exponent when the model cannot be fitted
     * @param autoFit   fit the model from timing-advance data when enough exists
     */
    public static Fix solve(List<Point> input, double eirpDbm, double exponent,
                            boolean autoFit) {
        return solve(input, eirpDbm, exponent, autoFit, TA_METRES, 0);
    }

    private static Fix solve(List<Point> input, double eirpDbm, double exponent,
                             boolean autoFit, double taM, int pass) {
        Fix f = new Fix();
        f.lat = Double.NaN; f.lon = Double.NaN;
        f.eirpDbm = eirpDbm; f.exponent = exponent;
        f.taMetres = taM;

        List<Point> pts = new ArrayList<>();
        for (Point p : input) {
            if (Double.isNaN(p.lat) || Double.isNaN(p.lon)) continue;
            if (p.lat == 0 && p.lon == 0) continue;
            if (!Sampler.has(p.dbm) && !usableTa(p)) continue;
            pts.add(p);
        }
        if (pts.isEmpty()) { f.caveat = "No located sightings yet."; return f; }

        if (autoFit) fitModel(pts, f);

        // Reference origin: the signal-weighted centroid of the sightings.
        double wsum = 0, lat0 = 0, lon0 = 0;
        for (Point p : pts) {
            double w = Sampler.has(p.dbm) ? Math.pow(10, p.dbm / 20.0) : 1e-6;
            wsum += w; lat0 += p.lat * w; lon0 += p.lon * w;
        }
        lat0 /= wsum; lon0 /= wsum;

        double mLat = mPerDegLat(lat0), mLon = mPerDegLon(lat0);

        // Build range observations in the local plane.
        int n = pts.size();
        double[] px = new double[n], py = new double[n], r = new double[n], w = new double[n];
        boolean[] isTa = new boolean[n];
        Point[] src = new Point[n];
        int taCount = 0, keep = 0;

        /*
         * Where there is real ranging, modelled ranging is not evidence.
         *
         * A power-derived range needs an assumed radiated power and an assumed
         * propagation exponent, and in open country it comes out tens of kilometres
         * when the truth is three. Its weight is tiny, so it never moved the answer —
         * but it was still counted into the residual and the mean range, and that is
         * how a fix with a twelve-metre ellipse came to report a thirty-kilometre rms
         * beside it. Two numbers that cannot both be true make the whole panel
         * untrustworthy, and the one to drop is the guess.
         */
        int taAvailable = 0;
        for (Point p : pts) if (usableTa(p)) taAvailable++;
        final boolean taOnly = taAvailable >= TA_ONLY_MIN;

        for (Point p : pts) {
            if (taOnly && !usableTa(p)) continue;
            double range, weight;
            if (usableTa(p)) {
                range = p.ta * taM;
                // One TA step of quantisation, plus the position error.
                double sd = Math.max(taM, p.acc > 0 ? p.acc : 15);
                weight = 1.0 / (sd * sd);
                taCount++;
            } else if (Sampler.has(p.dbm)) {
                range = rangeFromPower(p.dbm, p.freqMhz, f.eirpDbm, f.exponent);
                // Log-normal shadowing of ~8 dB turns into a large fractional range error.
                double sd = Math.max(60, range * 0.55);
                weight = 1.0 / (sd * sd);
            } else {
                continue;
            }
            px[keep] = (p.lon - lon0) * mLon;
            py[keep] = (p.lat - lat0) * mLat;
            r[keep] = range;
            w[keep] = weight;
            isTa[keep] = usableTa(p);
            src[keep] = p;
            keep++;
        }
        n = keep;
        f.used = n;
        f.taUsed = taCount;
        if (n == 0) { f.caveat = "No usable readings."; return f; }

        double rsum = 0;
        for (int i = 0; i < n; i++) rsum += r[i];
        f.meanRangeM = rsum / n;
        f.seen = pts.size();

        if (n == 1) {
            // A single sighting gives a radius, not a position. Say so plainly.
            f.lat = lat0; f.lon = lon0;
            f.sigmaM = f.majorM = f.minorM = r[0];
            f.rmsM = 0;
            f.method = taCount > 0 ? "single TA range" : "single power range";
            f.quality = 5;
            f.caveat = "One sighting only: the tower is somewhere on a circle of about "
                     + Math.round(r[0]) + " m. Move and sample again.";
            return f;
        }

        // Seed away from the strongest sighting, by its own range, so we do not start
        // exactly on a measurement where the Jacobian is degenerate.
        int strongest = 0;
        for (int i = 1; i < n; i++) if (r[i] < r[strongest]) strongest = i;
        double[] at = gaussNewton(px, py, r, w, n,
                px[strongest] + r[strongest] * 0.3,
                py[strongest] + r[strongest] * 0.3);
        double x = at[0], y = at[1];

        /*
         * Set aside the readings that disagree with the rest, and solve again.
         *
         * A drive past a mast collects reflections. Timing advance off a building or a
         * ridge reports the path, not the distance, and a handful of those drag a
         * least-squares fit a long way because squared error does not care where the
         * evidence came from. Against four masts surveyed from satellite imagery this
         * loop takes the average error from 148 m to 93 m and the worst case from 328 m
         * to 133 m. See {@link #TRIM_K} for why it trims both ends rather than the long
         * one, which is the answer physics suggests and measurement rejects.
         */
        int setAside = 0;
        for (int t = 0; t < TRIM_PASSES && n > TRIM_MIN_KEEP; t++) {
            double spread = spreadOf(px, py, r, n, x, y);
            if (!(spread > 0)) break;
            double limit = TRIM_K * spread;
            int k = 0;
            for (int i = 0; i < n; i++) {
                if (Math.abs(Math.hypot(x - px[i], y - py[i]) - r[i]) > limit) continue;
                px[k] = px[i]; py[k] = py[i]; r[k] = r[i]; w[k] = w[i];
                isTa[k] = isTa[i]; src[k] = src[i];
                k++;
            }
            if (k == n || k < TRIM_MIN_KEEP) break;
            setAside += n - k;
            n = k;
            at = gaussNewton(px, py, r, w, n, x, y);
            x = at[0]; y = at[1];
        }
        if (setAside > 0) {
            taCount = 0;
            for (int i = 0; i < n; i++) if (isTa[i]) taCount++;
            f.used = n;
            f.taUsed = taCount;
            rsum = 0;
            for (int i = 0; i < n; i++) rsum += r[i];
            f.meanRangeM = rsum / n;
            // The readings just set aside must not get a second vote through the scale
            // calibration below, which is a least-squares fit of its own and just as
            // easily dragged.
            pts = new ArrayList<>(n);
            for (int i = 0; i < n; i++) pts.add(src[i]);
        }

        /*
         * Residuals, and the geometry that turns them into an uncertainty.
         *
         * The old version divided by the measurement count, which is what you do when
         * each reading is an independent draw. These are not. A drive past a mast is one
         * continuous path through one atmosphere past one set of obstructions, and
         * whatever bias that imposes is shared by every sample in the run. Averaging a
         * thousand readings taken thirty metres apart does not cancel it; it just makes
         * the solver certain of the same wrong answer.
         *
         * Measured against the four surveyed masts, the 1/sqrt(n) form reported ±3 to
         * ±7 m for errors that ran from 24 to 133 m — wrong by a factor of twenty, in
         * the dangerous direction. A block bootstrap over runs of consecutive samples,
         * which keeps the correlation, did better but still understated the worst site
         * by six times. What actually tracks the error is the residual itself, with no
         * averaging at all:
         *
         *     eNB 94097    rms  81 m   error  24 m
         *     eNB 102535   rms 110 m   error 121 m
         *     eNB 638314   rms  59 m   error  92 m
         *     eNB 121265   rms  75 m   error 133 m
         *
         * So the size of the ellipse is the RMS, and the shape of it is the geometry:
         * the inverse of the mean outer product of the unit bearing vectors, which is
         * the standard dilution-of-precision matrix. Its trace is one by construction,
         * so the round-geometry case gives axes of 1.41·rms and a drive confined to a
         * narrow arc stretches the major axis without bound — correctly, because the
         * one direction nobody moved in is the one nobody measured.
         *
         * On the four masts this ellipse contains the true pad at 1.69 sigma. The
         * shapes are right too: eNB 638314, driven across a 12-degree arc, gets 298 x
         * 60 m, while eNB 94097, driven straight past at 59 degrees, gets 123 x 107 m.
         * The previous code offered 57 x 14 m for a site of the second kind.
         */
        double ss = 0;
        double a11 = 0, a12 = 0, a22 = 0;
        for (int i = 0; i < n; i++) {
            double dx = px[i] - x, dy = py[i] - y;
            double d = Math.sqrt(dx * dx + dy * dy);
            if (d < 1e-6) d = 1e-6;
            double res = d - r[i];
            ss += res * res;
            double ux = dx / d, uy = dy / d;
            a11 += ux * ux;
            a12 += ux * uy;
            a22 += uy * uy;
        }
        f.rmsM = Math.sqrt(ss / n);
        a11 /= n; a12 /= n; a22 /= n;

        double det = a11 * a22 - a12 * a12;
        if (Math.abs(det) < 1e-9) det = 1e-9;
        double g11 = a22 / det, g22 = a11 / det, g12 = -a12 / det;

        // Eigen decomposition of the geometry matrix for the error ellipse.
        double tr = g11 + g22;
        double disc = Math.max(0, tr * tr / 4 - (g11 * g22 - g12 * g12));
        double e1 = tr / 2 + Math.sqrt(disc), e2 = tr / 2 - Math.sqrt(disc);
        f.majorM = f.rmsM * Math.sqrt(Math.max(0, e1));
        f.minorM = f.rmsM * Math.sqrt(Math.max(0, e2));
        f.sigmaM = Math.sqrt((f.majorM * f.majorM + f.minorM * f.minorM) / 2);
        // Bearing of the major axis, measured clockwise from north.
        double ang = 0.5 * Math.atan2(2 * g12, g11 - g22);   // from +x (east), ccw
        f.bearingDeg = (90 - Math.toDegrees(ang) + 360) % 360;

        f.lat = lat0 + y / mLat;
        f.lon = lon0 + x / mLon;

        f.method = taCount >= 3 ? "timing advance"
                 : taCount > 0  ? "timing advance + power"
                 : "received power";

        // Quality: evidence type, how many, how well they agree, and the geometry.
        double spreadDeg = angularSpread(px, py, n, x, y);
        int q = 0;
        q += Math.min(30, n * 3);
        q += taCount >= 3 ? 30 : taCount > 0 ? 15 : 0;
        q += (int) Math.min(25, spreadDeg / 180.0 * 25);
        double relErr = f.rmsM / Math.max(50, f.meanRangeM);
        q += relErr < 0.15 ? 15 : relErr < 0.35 ? 8 : 0;

        // The ellipse has to count, and heavily. Without this a cell sampled 120 times
        // along one highway scored in the seventies on sheer sample count while its
        // cross-range uncertainty ran to hundreds of kilometres — which is exactly how
        // the map came to show tower estimates reaching from Montana to Texas.
        if (f.majorM > 3_000)       q -= 60;
        else if (f.majorM > 1_500)  q -= 40;
        else if (f.majorM > 750)    q -= 22;
        else if (f.majorM > 300)    q -= 8;
        f.quality = Math.max(1, Math.min(100, q));

        // Hard physical gates. These are not quality judgements; a fix that fails one is
        // arithmetic that went somewhere a radio cannot.
        double nearest = Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            nearest = Math.min(nearest, Math.hypot(x - px[i], y - py[i]));
        }
        if (nearest > MAX_CELL_RANGE_M) {
            f.plausible = false;
            f.implausible = "The solver placed this cell "
                    + Math.round(nearest / 1000) + " km from the nearest place it was "
                    + "received. No terrestrial cell serves that far, so the fit failed.";
        } else if (f.majorM > MAX_USEFUL_ELLIPSE_M) {
            f.plausible = false;
            f.implausible = "The uncertainty ellipse is "
                    + Math.round(f.majorM / 1000) + " km across — larger than any cell. "
                    + "Sightings this close to a straight line cannot fix a position; "
                    + "sample from a road crossing this one.";
        }

        /*
         * Calibrate the ranging against itself, once.
         *
         * With a position in hand the metres-per-step that best explains these readings
         * is a one-line fit, and if it disagrees with what we assumed, the assumption
         * was wrong — a constant cannot know what a particular modem reports. Re-range
         * and solve again, and keep the result only if it genuinely fits better, so a
         * site with poor geometry cannot talk itself into a worse answer.
         */
        if (pass == 0 && taCount >= MIN_SCALE_FIT && f.ok()) {
            double s = fitTaMetres(pts, f.lat, f.lon);
            if (!Double.isNaN(s) && Math.abs(s - taM) / taM > 0.05) {
                Fix again = solve(input, eirpDbm, exponent, autoFit, s, 1);
                if (again.ok() && again.rmsM < f.rmsM) {
                    again.taCalibrated = true;
                    return again;
                }
            }
        }

        StringBuilder note = new StringBuilder();
        if (taCount == 0) {
            note.append("Power only, so the range depends on an assumed ")
                .append(f.fitted ? "fitted" : "default")
                .append(" model. Expect the distance to be wrong by a factor of two. ");
        }
        if (spreadDeg < 40) {
            note.append("All sightings lie in a ")
                .append(Math.round(spreadDeg))
                .append("-degree arc, so the fix is well constrained in range but poorly "
                      + "across it. Sample from a road at right angles to tighten it. ");
        }
        if (f.majorM > 2000) note.append("The ellipse is kilometres wide: this is a hint, not a fix. ");
        f.caveat = note.toString().trim();
        return f;
    }

    /**
     * Damped Gauss-Newton on the range residuals, from a given start.
     *
     * Separate from {@link #solve} because the trimming loop has to run it again on a
     * smaller set of readings, starting from where the last one finished.
     *
     * @return {x, y} in the local plane
     */
    private static double[] gaussNewton(double[] px, double[] py, double[] r, double[] w,
                                        int n, double x, double y) {
        double lambda = 1e-3;
        double prev = cost(px, py, r, w, n, x, y);
        for (int iter = 0; iter < 200; iter++) {
            double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
            for (int i = 0; i < n; i++) {
                double dx = x - px[i], dy = y - py[i];
                double d = Math.sqrt(dx * dx + dy * dy);
                if (d < 1e-6) d = 1e-6;
                double jx = dx / d, jy = dy / d;
                double res = d - r[i];
                a11 += w[i] * jx * jx;
                a12 += w[i] * jx * jy;
                a22 += w[i] * jy * jy;
                b1  -= w[i] * jx * res;
                b2  -= w[i] * jy * res;
            }
            boolean stepped = false;
            for (int t = 0; t < 12; t++) {
                double m11 = a11 * (1 + lambda), m22 = a22 * (1 + lambda);
                double det = m11 * m22 - a12 * a12;
                if (Math.abs(det) < 1e-12) { lambda *= 10; continue; }
                double sx = ( m22 * b1 - a12 * b2) / det;
                double sy = (-a12 * b1 + m11 * b2) / det;
                double nx = x + sx, ny = y + sy;
                double c = cost(px, py, r, w, n, nx, ny);
                if (c <= prev) {
                    x = nx; y = ny; prev = c; lambda = Math.max(1e-9, lambda / 3);
                    stepped = true;
                    if (Math.hypot(sx, sy) < 0.25) { iter = 999; }
                    break;
                }
                lambda *= 10;
            }
            if (!stepped) break;
        }
        return new double[]{x, y};
    }

    /**
     * How far the range residuals typically miss by — robustly, so that the readings
     * being judged cannot set their own threshold.
     *
     * Median absolute deviation about the median, scaled by 1.4826 so that on clean,
     * normally distributed residuals it equals the standard deviation and {@link #TRIM_K}
     * means what it usually means. Falls back to the RMS when the median deviation is
     * zero, which happens when timing advance quantisation makes most residuals
     * identical — rejecting nothing would be safe but wasteful.
     */
    private static double spreadOf(double[] px, double[] py, double[] r, int n,
                                   double x, double y) {
        if (n <= 0) return 0;
        double[] e = new double[n];
        for (int i = 0; i < n; i++) e[i] = Math.hypot(x - px[i], y - py[i]) - r[i];
        double med = medianOf(e, n);
        double[] dev = new double[n];
        for (int i = 0; i < n; i++) dev[i] = Math.abs(e[i] - med);
        double mad = 1.4826 * medianOf(dev, n);
        if (mad > 0) return mad;
        double ss = 0;
        for (int i = 0; i < n; i++) ss += e[i] * e[i];
        return Math.sqrt(ss / n);
    }

    /** Median of the first n entries. Copies, so the caller's order survives. */
    private static double medianOf(double[] v, int n) {
        double[] c = java.util.Arrays.copyOf(v, n);
        java.util.Arrays.sort(c);
        return (n % 2 == 1) ? c[n / 2] : (c[n / 2 - 1] + c[n / 2]) / 2.0;
    }

    private static double cost(double[] px, double[] py, double[] r, double[] w, int n,
                               double x, double y) {
        double s = 0;
        for (int i = 0; i < n; i++) {
            double d = Math.hypot(x - px[i], y - py[i]);
            double res = d - r[i];
            s += w[i] * res * res;
        }
        return s;
    }

    /**
     * How much of the compass the sightings cover as seen from the estimate. Small means
     * we drove one line and the cross-range is guesswork.
     */
    private static double angularSpread(double[] px, double[] py, int n, double x, double y) {
        if (n < 2) return 0;
        double[] a = new double[n];
        for (int i = 0; i < n; i++) {
            a[i] = Math.toDegrees(Math.atan2(py[i] - y, px[i] - x));
            if (a[i] < 0) a[i] += 360;
        }
        java.util.Arrays.sort(a, 0, n);
        double biggestGap = a[0] + 360 - a[n - 1];
        for (int i = 1; i < n; i++) biggestGap = Math.max(biggestGap, a[i] - a[i - 1]);
        return Math.max(0, 360 - biggestGap);
    }

    // ------------------------------------------------------------------ sectors

    /** Where one face of a mast was heard, as a wedge to draw on the map. */
    public static class Sector {
        /** The operator's face number, 1..3 on a normal macro. */
        public int face;
        /** Centre of the wedge, degrees true from the mast. */
        public double azimuthDeg;
        /** Full width of the wedge in degrees. */
        public double spanDeg;
        /** How far out it was still being heard, metres. */
        public double reachM;
        public int count;
        public int bestDbm = Integer.MAX_VALUE;
    }

    /** Narrower than this and a wedge is a line; wider and it says nothing. */
    public static final double SECTOR_MIN_SPAN = 25, SECTOR_MAX_SPAN = 170;
    /** Below this a face has not been driven enough to point anywhere. */
    public static final int SECTOR_MIN_SIGHTINGS = 6;

    /**
     * Which way each face of a mast was pointing, inferred from where it was heard.
     *
     * This is the coverage wedge, and it is worth being plain about what it is and is
     * not. It is not the antenna's azimuth and beamwidth — nothing on the handset can
     * see those. It is the bearing from the mast to the sightings of that face, averaged
     * with the strong ones counting for more, and a width taken from how scattered those
     * bearings were. Drive one road past a site and the wedge will point along the road,
     * because that is the only place the evidence came from. Drive it from several sides
     * and it converges on the real thing, which is the same bargain any crowd-sourced
     * tower map makes.
     *
     * Bearings are averaged as points on the unit circle. Averaging them as numbers puts
     * a face straddling north at due south.
     */
    public static List<Sector> sectors(List<Point> pts, double lat, double lon) {
        java.util.Map<Integer, List<Point>> byFace = new java.util.TreeMap<>();
        for (Point p : pts) {
            if (p.face < 0 || !Sampler.has(p.dbm)) continue;
            if (Double.isNaN(p.lat) || (p.lat == 0 && p.lon == 0)) continue;
            List<Point> g = byFace.get(p.face);
            if (g == null) { g = new ArrayList<>(); byFace.put(p.face, g); }
            g.add(p);
        }

        List<Sector> out = new ArrayList<>();
        for (java.util.Map.Entry<Integer, List<Point>> e : byFace.entrySet()) {
            List<Point> g = e.getValue();
            if (g.size() < SECTOR_MIN_SIGHTINGS) continue;

            double sx = 0, sy = 0, wsum = 0;
            List<Double> ranges = new ArrayList<>();
            int best = Integer.MIN_VALUE;
            for (Point p : g) {
                double d = haversineM(lat, lon, p.lat, p.lon);
                if (d < 1) continue;                   // at the mast there is no bearing
                double b = Math.toRadians(bearingTo(lat, lon, p.lat, p.lon));
                // Amplitude weighting, so a strong sighting counts for more without one
                // outlier at the mast's foot dominating the whole face.
                double w = Math.pow(10, p.dbm / 20.0);
                sx += Math.sin(b) * w; sy += Math.cos(b) * w; wsum += w;
                ranges.add(d);
                best = Math.max(best, p.dbm);
            }
            if (wsum <= 0 || ranges.size() < SECTOR_MIN_SIGHTINGS) continue;

            Sector s = new Sector();
            s.face = e.getKey();
            s.azimuthDeg = (Math.toDegrees(Math.atan2(sx, sy)) + 360) % 360;
            s.count = ranges.size();
            s.bestDbm = best;

            // Circular spread: the shorter the resultant, the more scattered the
            // bearings. R near 1 means they all agree and the wedge should be narrow.
            double r = Math.hypot(sx, sy) / wsum;
            double spread = r >= 0.999 ? 0 : Math.toDegrees(Math.sqrt(-2 * Math.log(r)));
            s.spanDeg = Math.max(SECTOR_MIN_SPAN, Math.min(SECTOR_MAX_SPAN, 2 * spread));

            // Reach: how far it was still being heard, taken off the long end but not
            // the very tip, so one freak sighting does not stretch the wedge.
            java.util.Collections.sort(ranges);
            s.reachM = ranges.get((int) Math.min(ranges.size() - 1,
                    Math.round(ranges.size() * 0.85)));
            out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------------ bearing

    /**
     * Where to point, from a position toward a fix. Useful for aiming a panel.
     */
    public static double bearingTo(double fromLat, double fromLon, double toLat, double toLon) {
        double p1 = Math.toRadians(fromLat), p2 = Math.toRadians(toLat);
        double dl = Math.toRadians(toLon - fromLon);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static double distanceM(double lat1, double lon1, double lat2, double lon2) {
        float[] out = new float[1];
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out);
        return out[0];
    }

    public static String compass(double bearing) {
        String[] pts = {"N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                        "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"};
        return pts[(int) Math.round(((bearing % 360) / 22.5)) % 16];
    }

    /** Collect the solver's inputs for one identity straight out of the log. */
    public static List<Point> pointsFor(Store store, String ident, int limit) {
        return pointsOf(store.historyOf(ident, limit));
    }

    /**
     * The same, for every identity on one mast.
     *
     * This is the difference between a hint and a fix. One cell is only ever heard
     * through one sector, so its sightings sit in a narrow arc and the solve is well
     * constrained in range and hopeless across it. The other faces of the same mast
     * cover the rest of the compass, and the PCI-only neighbours — most of the survey —
     * join in once {@link Site.Index} has given them an id.
     */
    public static List<Point> pointsForSite(Store store, String siteKey, int limit) {
        Site.Index ix = store.cellIndex();
        return pointsOf(store.historyOfAny(store.identsForSite(siteKey, ix), limit), ix);
    }

    public static List<Point> pointsOf(List<Store.Obs> rows) {
        return pointsOf(rows, null);
    }

    public static List<Point> pointsOf(List<Store.Obs> rows, Site.Index ix) {
        List<Point> out = new ArrayList<>();
        for (Store.Obs o : rows) {
            if (!o.located()) continue;
            if (Site.satellite(o.carrier, o.ident)) continue;
            Point p = new Point();
            p.lat = o.lat; p.lon = o.lon; p.acc = o.acc;
            p.dbm = o.dbm; p.ta = o.ta;
            p.serving = o.serving;
            p.face = ix == null ? Site.faceOf(o.ident)
                                : ix.faceOf(o.ident, o.pci, o.arfcn, o.lat, o.lon);
            p.freqMhz = o.dlMhz;
            if (Double.isNaN(p.freqMhz) && Sampler.has(o.arfcn)) {
                p.freqMhz = "NR".equals(o.tech)
                        ? Rf.nrMhz(o.arfcn)
                        : Rf.lteMhz(Sampler.has(o.band) ? o.band : Rf.lteBandFor(o.arfcn), o.arfcn);
            }
            out.add(p);
        }
        return out;
    }

    private Locate() {}
}
