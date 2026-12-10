package com.boresight;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Which physical tower a cell identity belongs to, and which face of it.
 *
 * A cell is not a tower. One mast carries three faces, each face carries a cell per
 * carrier it is licensed for, and every one of those is a separate identity on the air.
 * Treating them as separate transmitters is what made the tower finder useless: each
 * identity is only ever heard through one sector's beam, so its sightings lie in a
 * narrow arc, and an arc cannot fix a position no matter how many samples it holds.
 * Collapse them onto the site and the same drive suddenly surrounds the mast.
 *
 * LTE. The 28-bit ECI is the 20-bit eNB id followed by an 8-bit cell id — fixed by
 * 36.413, so {@code eci >> 8} is the site and {@code eci & 0xFF} the cell on it. The
 * low byte is not a bare sector number in practice: operators number it
 * {@code carrier * 10 + face}, so cells 1, 11, 21 and 61 are the same piece of steel
 * pointing the same way on four different bands. Verified against CellMapper for
 * eNB 121265, where cells 1 and 11 share PCI 345, cells 3 and 13 share PCI 8, and
 * cells 21 and 61 share PCI 432.
 *
 * NR. The 36-bit NCI splits into gNB id and cell id at an operator-chosen bit, so
 * unlike LTE there is no universal answer. {@link #NR_CELL_BITS} is set to 12 from
 * evidence: NCI 4416999425 is gNB 1078369 cell 1 on T-Mobile, and 4416999425 >> 12 is
 * exactly 1078369. A carrier that splits elsewhere will group wrongly, which is why
 * this is one named constant rather than a number buried in an expression.
 */
public final class Site {

    /** Bits of the NR cell identity below the gNB id. See the class note. */
    public static final int NR_CELL_BITS = 12;

    /**
     * A tower key for an identity, or the identity itself when it carries no site.
     *
     * Identities without a network-issued id — the PCI fallbacks — cannot be grouped,
     * because a PCI is reused every few kilometres. {@link Index} exists to give those
     * a real id first.
     */
    public static String keyOf(String ident) {
        long e = enbOf(ident);
        if (e >= 0) return "lte:enb" + e;
        long g = gnbOf(ident);
        if (g >= 0) return "nr:gnb" + g;
        return ident;
    }

    /** The eNB id behind an LTE identity, or -1. */
    public static long enbOf(String ident) {
        long eci = eciOf(ident);
        return eci < 0 ? -1 : eci >> 8;
    }

    /** The gNB id behind an NR identity, or -1. */
    public static long gnbOf(String ident) {
        long nci = nciOf(ident);
        return nci < 0 ? -1 : nci >> NR_CELL_BITS;
    }

    /** The full cell id on its site: the LTE low byte or the NR low bits, else -1. */
    public static int cellOf(String ident) {
        long eci = eciOf(ident);
        if (eci >= 0) return (int) (eci & 0xFF);
        long nci = nciOf(ident);
        if (nci >= 0) return (int) (nci & ((1L << NR_CELL_BITS) - 1));
        return -1;
    }

    /**
     * Which face of the mast, as the operator numbers it: the units digit of the cell
     * id, so 1, 11, 21 and 61 are all face 1. Returns -1 when there is no cell id.
     *
     * This is a convention rather than a standard. It holds across every T-Mobile site
     * in the surveys to hand, and the PCI agreeing between cells 1 and 11 of eNB 121265
     * is independent evidence for it, but a site numbered another way will read oddly.
     * Nothing in the solver depends on it; it is for labelling.
     */
    public static int faceOf(String ident) {
        int cell = cellOf(ident);
        return cell < 0 ? -1 : cell % 10;
    }

    /** Which carrier layer, as the operator numbers it: the tens and above. */
    public static int layerOf(String ident) {
        int cell = cellOf(ident);
        return cell < 0 ? -1 : cell / 10;
    }

    public static long eciOf(String ident) {
        return parse(ident, "lte:", 0xFFFFFFFL);
    }

    public static long nciOf(String ident) {
        return parse(ident, "nr:", (1L << 36) - 1);
    }

    private static long parse(String ident, String prefix, long max) {
        if (ident == null || !ident.startsWith(prefix)) return -1;
        String rest = ident.substring(prefix.length());
        if (rest.isEmpty()) return -1;
        for (int i = 0; i < rest.length(); i++) {
            if (rest.charAt(i) < '0' || rest.charAt(i) > '9') return -1;   // pci fallback
        }
        try {
            long v = Long.parseLong(rest);
            return v < 0 || v > max ? -1 : v;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** A short human label for a site key. */
    public static String label(String siteKey) {
        if (siteKey == null) return "—";
        if (siteKey.startsWith("lte:enb")) return "eNB " + siteKey.substring(7);
        if (siteKey.startsWith("nr:gnb")) return "gNB " + siteKey.substring(6);
        return siteKey;
    }

    public static boolean isSite(String siteKey) {
        return siteKey != null && (siteKey.startsWith("lte:enb") || siteKey.startsWith("nr:gnb"));
    }

    /**
     * A cell reached through a satellite rather than a mast.
     *
     * These must stay out of tower finding entirely. Their timing advance is not a
     * range to anything on the ground — the network pre-compensates the orbital delay
     * and what reaches the handset is a residual — and the transmitter is moving at
     * several kilometres a second, so no fixed position exists to solve for. Left in,
     * they produce confident nonsense: in the surveys to hand every T-Satellite eNB
     * fits a metres-per-step of roughly zero, which is the solver saying the readings
     * tell it nothing while still handing back a position.
     */
    public static boolean satellite(String carrier, String ident) {
        if (carrier != null && carrier.toLowerCase().contains("satellite")) return true;
        return false;
    }

    /**
     * Learns which full cell id hides behind a PCI, so neighbour sightings can be used.
     *
     * The network only hands out a full cell id for the cell the phone is camped on.
     * Every neighbour arrives as PCI plus frequency, which {@link Sampler} has to turn
     * into an identity of its own — and those identities are unusable for tower work,
     * because the same PCI belongs to a different cell in the next town. In one survey
     * here that was 76% of all LTE sightings thrown away.
     *
     * They are not really unknown, though. Drive far enough and the phone camps on that
     * same cell and reports its id, and the pairing is good from then on: PCI and
     * frequency together identify the cell locally. This index learns those pairings
     * from sightings that do carry an id, then hands them back for the ones that do not.
     *
     * Ambiguity is resolved by position, not by popularity. A PCI genuinely does repeat
     * across a region, so a pairing is only offered when the candidate's own sightings
     * were within {@link Locate#CLUSTER_GAP_M} of the sighting being resolved.
     */
    public static final class Index {

        private static final class Cand {
            final long eci;
            double latSum, lonSum;
            int n;
            Cand(long eci) { this.eci = eci; }
            double lat() { return latSum / n; }
            double lon() { return lonSum / n; }
        }

        private final Map<Long, List<Cand>> byPci = new HashMap<>();

        private static long key(int pci, int arfcn) {
            return (long) pci * 1_000_000L + arfcn;
        }

        /** Record that this PCI on this frequency was seen to be this cell. */
        public void learn(String ident, int pci, int arfcn, double lat, double lon) {
            long eci = eciOf(ident);
            if (eci < 0 || !Sampler.has(pci) || !Sampler.has(arfcn)) return;
            List<Cand> list = byPci.get(key(pci, arfcn));
            if (list == null) { list = new ArrayList<>(); byPci.put(key(pci, arfcn), list); }
            for (Cand c : list) {
                if (c.eci == eci) { add(c, lat, lon); return; }
            }
            Cand c = new Cand(eci);
            add(c, lat, lon);
            list.add(c);
        }

        private static void add(Cand c, double lat, double lon) {
            if (Double.isNaN(lat) || Double.isNaN(lon) || (lat == 0 && lon == 0)) return;
            c.latSum += lat; c.lonSum += lon; c.n++;
        }

        /**
         * The real cell id for a PCI sighting at a place, or -1 when it cannot be told.
         *
         * @param lat where the sighting was taken; NaN to accept an unambiguous pairing
         *            without checking where it was learned
         */
        public long resolve(int pci, int arfcn, double lat, double lon) {
            List<Cand> list = byPci.get(key(pci, arfcn));
            if (list == null || list.isEmpty()) return -1;
            if (list.size() == 1) {
                Cand only = list.get(0);
                if (Double.isNaN(lat) || only.n == 0) return only.eci;
                return near(only, lat, lon) ? only.eci : -1;
            }
            if (Double.isNaN(lat)) return -1;                 // repeats; a place is needed
            Cand best = null;
            double bestD = Double.MAX_VALUE;
            for (Cand c : list) {
                if (c.n == 0) continue;
                double d = Locate.haversineM(lat, lon, c.lat(), c.lon());
                if (d < bestD) { bestD = d; best = c; }
            }
            return best != null && bestD <= Locate.CLUSTER_GAP_M ? best.eci : -1;
        }

        private static boolean near(Cand c, double lat, double lon) {
            return Locate.haversineM(lat, lon, c.lat(), c.lon()) <= Locate.CLUSTER_GAP_M;
        }

        public int size() { return byPci.size(); }

        /** Which face of the mast, resolving the identity first when it needs it. */
        public int faceOf(String ident, int pci, int arfcn, double lat, double lon) {
            int face = Site.faceOf(ident);
            if (face >= 0) return face;
            long eci = resolve(pci, arfcn, lat, lon);
            return eci < 0 ? -1 : (int) (eci & 0xFF) % 10;
        }

        /** The site an observation belongs to, using the index when the id is missing. */
        public String siteOf(String ident, int pci, int arfcn, double lat, double lon) {
            String direct = keyOf(ident);
            if (isSite(direct)) return direct;
            long eci = resolve(pci, arfcn, lat, lon);
            return eci >= 0 ? "lte:enb" + (eci >> 8) : direct;
        }
    }

    private Site() {}
}
