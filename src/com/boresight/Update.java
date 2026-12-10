package com.boresight;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Ask GitHub whether there is a newer release than the one running.
 *
 * Only ever when the person presses the button. There is no background poll, no daily
 * check and no "we've updated our terms" — this app's whole privacy claim is that
 * nothing leaves the device unless the user sends it, and a silent version ping would
 * make that claim false for the sake of a convenience nobody asked for.
 *
 * The request carries no identifiers. It is an unauthenticated GET of a public release
 * listing with a generic user agent, so what GitHub learns is that somebody looked —
 * not who, not where, and nothing about what has been surveyed. The About screen says
 * so, because a privacy claim that quietly acquired an exception is worse than one that
 * never existed.
 */
public final class Update {

    /** The public release listing. Changing owner or repo is the only knob here. */
    private static final String LATEST =
            "https://api.github.com/repos/Teulis/boresight/releases/latest";

    private static final int TIMEOUT_MS = 12_000;

    public static final class Result {
        /** The tag GitHub reports, e.g. "v2026.11.26.14". Null when the call failed. */
        public String latest;
        /** What this build calls itself. */
        public String running = Stamp.VERSION;
        /** Where a person would go to fetch it. */
        public String page;
        /** True only when the published release is genuinely later than this build. */
        public boolean newer;
        /**
         * True when this build is later than anything published.
         *
         * Not a hypothetical. Builds go to the private repository first and the public
         * one lags behind, so a phone carrying the current build asks a listing that is
         * two releases old. Before this existed the answer was "Update available:
         * v…18 has been released. This phone is running …19" — an offer to downgrade.
         */
        public boolean ahead;
        /** Why there is no answer, when there is no answer. */
        public String problem;

        public String summary() {
            if (problem != null) return problem;
            if (latest == null) return "no release found";
            if (newer) return latest + " is available — you are on " + running;
            if (ahead) return "ahead of the published " + latest + " — you are on " + running;
            return "up to date — " + running;
        }
    }

    private Update() { }

    /**
     * Blocking. Call it off the main thread.
     */
    public static Result check(Context c) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(LATEST).openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            // Generic on purpose: GitHub asks clients to identify themselves, and the
            // app's name and version are all it is owed. No device, no id, no account.
            conn.setRequestProperty("User-Agent", "Boresight/" + Stamp.VERSION);

            int code = conn.getResponseCode();
            if (code == 404) {
                r.problem = "no releases published yet";
                return r;
            }
            if (code == 403) {
                // Unauthenticated GitHub API is rate limited by address. Saying so beats
                // "failed", because waiting actually fixes it.
                r.problem = "GitHub is rate limiting this address — try later";
                return r;
            }
            if (code != 200) {
                r.problem = "GitHub returned " + code;
                return r;
            }

            StringBuilder b = new StringBuilder();
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"));
            try {
                String line;
                while ((line = in.readLine()) != null) b.append(line);
            } finally { in.close(); }

            JSONObject o = new JSONObject(b.toString());
            r.latest = o.optString("tag_name", null);
            r.page = o.optString("html_url", null);
            if (r.latest != null && !r.latest.isEmpty()) {
                int cmp = compare(r.latest, r.running);
                r.newer = cmp > 0;
                r.ahead = cmp < 0;
            }
            Logs.i("update", "latest " + r.latest + ", running " + r.running);
            return r;
        } catch (java.net.UnknownHostException e) {
            r.problem = "no network";
            Logs.why("update", "check skipped", "no network");
            return r;
        } catch (Throwable e) {
            r.problem = "could not reach GitHub";
            Logs.e("update", "check failed", e);
            return r;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) { }
        }
    }

    /**
     * Compare a release tag with a build's version name: negative if the tag is older,
     * zero if they are the same release, positive if the tag is newer.
     *
     * This used to be an equality test, on the reasoning that any difference meant an
     * update and the worst case was a wasted tap. That reasoning had the direction
     * wrong. A published release that is *behind* the running build is the normal case
     * here — builds land in the private repository first — so "different" meant the
     * screen offered 2026.11.26.18 to a phone already running 2026.11.26.19.
     *
     * Segments are compared as numbers where both sides are numeric, which also fixes
     * the ordering the old comment assumed was safe: as text, "9" sorts after "18".
     * A missing trailing segment counts as zero, so 2026.11.26 and 2026.11.26.0 are one
     * release. Anything non-numeric falls back to a text comparison of that segment.
     */
    public static int compare(String tag, String running) {
        if (tag == null && running == null) return 0;
        if (tag == null) return -1;
        if (running == null) return 1;

        String[] a = strip(tag).split("\\.");
        String[] b = strip(running).split("\\.");
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            String x = i < a.length ? a[i].trim() : "0";
            String y = i < b.length ? b[i].trim() : "0";
            if (x.equals(y)) continue;
            Long nx = number(x), ny = number(y);
            int cmp = (nx != null && ny != null)
                    ? Long.compare(nx, ny)
                    : x.compareToIgnoreCase(y);
            if (cmp != 0) return cmp < 0 ? -1 : 1;
        }
        return 0;
    }

    private static Long number(String s) {
        if (s.isEmpty() || s.length() > 18) return null;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return null;
        }
        try { return Long.valueOf(s); } catch (NumberFormatException e) { return null; }
    }

    static boolean sameVersion(String tag, String running) {
        return tag != null && running != null && compare(tag, running) == 0;
    }

    private static String strip(String s) {
        String t = s.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        return t;
    }
}
