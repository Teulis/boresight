package com.boresight;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * The privileged half of the RAT lock: read the modem's allowed technologies, narrow
 * them, and put them back.
 *
 * {@link Rat} holds the table and the arithmetic and knows nothing about Android. This
 * holds the two shell commands, the original-mask bookkeeping and the screen. The split
 * is the same one {@link Agg} and {@link AggFeed} use, and for the same reason: the part
 * that can be got wrong silently is the part worth testing on a desktop.
 *
 * <h3>What this is for</h3>
 *
 * Service mode's RAT selector, which on a carrier build that declines to intercept
 * keystrings is unreachable — and which, even where it is reachable, is a screen Samsung
 * can take away at any CSC revision. {@code setAllowedNetworkTypesForReason} is the
 * public mechanism underneath it and behaves the same on every build.
 *
 * It does not lock a band. There is no API for that at any permission level, so the band
 * selector in service mode has no equivalent here and this class does not pretend
 * otherwise.
 *
 * <h3>Why it refuses to act more often than it acts</h3>
 *
 * Every write here lands on the radio of a phone somebody is working from. The failure
 * that matters is not a wrong lock — that is visible immediately — but a wrong
 * <em>restore</em>, which leaves the phone quietly narrower than it started and offers
 * no clue why. So:
 *
 * <ul>
 *   <li>The original is recorded once, from the first reading that round-trips, and
 *       never rewritten. See {@link Prefs#RAT_ORIGINAL}.</li>
 *   <li>Nothing is written at all unless both the current reading and the stored
 *       original parse cleanly. A name this build's table does not know is a refusal,
 *       not a warning.</li>
 *   <li>A preset that would leave an empty mask is reported as unavailable rather than
 *       sent, because an empty mask is a modem with no radio.</li>
 *   <li>Every write is read back, and the screen reports what the modem actually has
 *       rather than what it was asked for. Carriers do override this.</li>
 * </ul>
 */
public final class RatLock {

    private RatLock() { }

    /**
     * The slot has to be named explicitly, and this is not optional.
     *
     * Without {@code -s}, the shell handler leaves its subscription id at -1 and hands
     * that to the service. The read tolerates it and prints a mask anyway; the write
     * does not, and returns a bare {@code failed} with no indication that the argument
     * was the problem. Measured on the SM-S911U: identical mask, identical command,
     * {@code failed} without {@code -s 0} and {@code completed} with it.
     *
     * So both commands name the slot, including the read — a mask read for one
     * subscription and written to another would be a lock applied to the wrong SIM.
     */
    private static String get(int slot) {
        return "cmd phone get-allowed-network-types-for-users -s " + slot;
    }

    private static String set(int slot, long mask) {
        return "cmd phone set-allowed-network-types-for-users -s " + slot
                + " " + Rat.binary(mask);
    }

    /**
     * The slot to act on: whichever is carrying data, falling back to 0.
     *
     * {@link AggFeed#activeSlot} returns -1 when it cannot tell, which is not a slot
     * number and must not be passed through — it is the exact value that makes the write
     * fail silently.
     */
    private static int slot(Context c) {
        int s = AggFeed.activeSlot(c);
        return s < 0 ? 0 : s;
    }

    /**
     * The last trustworthy reading, for a status row that must not block on a command.
     * Null until something has read once this process.
     */
    private static volatile Rat.Reading last;

    /** One line for a row on another screen. Never runs a command. */
    public static String summary(Context c) {
        if (!Shell.get(c).privileged()) return "needs the privileged backend";
        Rat.Reading r = last;
        if (r == null) return "not read yet — open to read it";
        if (!r.trustworthy) return "reported something this build cannot parse";
        long orig = originalMask(c);
        int which = orig == 0 ? -1 : Rat.which(r.mask, orig);
        if (which == Rat.AUTO) return Rat.describe(r.mask) + "  ·  unrestricted";
        if (which < 0) return Rat.describe(r.mask) + "  ·  narrowed";
        return Rat.describe(r.mask) + "  ·  " + Rat.presetName(which);
    }

    // ------------------------------------------------------------------ the original

    /** The stored original as a mask, or 0 when there is none that can be trusted. */
    private static long originalMask(Context c) {
        String raw = Prefs.string(c, Prefs.RAT_ORIGINAL, "");
        if (raw == null || raw.trim().isEmpty()) return 0L;
        Rat.Reading r = Rat.parse(raw);
        return r != null && r.trustworthy ? r.mask : 0L;
    }

    /**
     * Record the original, once.
     *
     * Only ever called with a reading that round-trips, and only when nothing is stored
     * yet. The second condition is the important one: called again while a lock is
     * applied it would file the narrowed mask as the original, and Restore would then
     * restore the lock.
     */
    private static void rememberOriginal(Context c, Rat.Reading r) {
        if (r == null || !r.trustworthy) return;
        String have = Prefs.string(c, Prefs.RAT_ORIGINAL, "");
        if (have != null && !have.trim().isEmpty()) return;
        Prefs.put(c, Prefs.RAT_ORIGINAL, r.raw);
    }

    // ------------------------------------------------------------------ the commands

    private static Rat.Reading read(Shell sh, int slot) {
        Shell.Result r = sh.exec(get(slot), 10);
        if (r == null || !r.ran) return null;
        return Rat.parse(r.out);
    }

    /**
     * True when the handler said it completed.
     *
     * It prints a sentence rather than setting an exit code — both "completed" and
     * "failed" exit 0 — so the text is the only signal, and a missing "completed" is
     * treated as failure rather than success.
     */
    private static boolean wrote(Shell sh, int slot, long mask) {
        Shell.Result r = sh.exec(set(slot, mask), 15);
        if (r == null || r.out == null) return false;
        return r.out.toLowerCase(java.util.Locale.US).contains("completed");
    }

    // ------------------------------------------------------------------ the screen

    /** Read the current state off the modem, then show the sheet. */
    public static void open(final Activity a) {
        final Shell sh = Shell.get(a);
        if (!sh.privileged()) { noBackend(a); return; }

        final int slot = slot(a);
        Toast.makeText(a, "reading the radio…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                final Rat.Reading cur = read(sh, slot);
                if (cur != null && cur.trustworthy) {
                    last = cur;
                    rememberOriginal(a, cur);
                }
                post(new Runnable() {
                    @Override public void run() {
                        if (a.isFinishing()) return;
                        present(a, cur);
                    }
                });
            }
        }, "rat-read").start();
    }

    private static void present(final Activity a, final Rat.Reading cur) {
        if (cur == null) {
            Sheet.of(a, "Radio access technology")
                 .mono("The command did not run.\n\nThe privileged backend answered "
                     + "nothing, which usually means Shizuku's service stopped. Re-check "
                     + "it and try again.")
                 .close("Close").show();
            return;
        }

        final long orig = originalMask(a);
        final boolean usable = cur.trustworthy && orig != 0;

        StringBuilder b = new StringBuilder();
        b.append("Allowed now    ").append(Rat.describe(cur.mask)).append('\n');
        b.append("Reported as    ").append(cur.raw).append('\n');
        if (orig != 0) {
            b.append("Originally     ").append(Rat.format(orig)).append('\n');
            int which = Rat.which(cur.mask, orig);
            b.append("Lock applied   ")
             .append(which == Rat.AUTO ? "none"
                   : which < 0 ? "something this app did not set" : Rat.presetName(which))
             .append('\n');
        }
        b.append('\n');

        if (!cur.trustworthy) {
            b.append("Nothing can be changed from here.\n\n");
            if (!cur.unknown.isEmpty()) {
                b.append("The phone named ")
                 .append(cur.unknown.size() == 1 ? "a technology" : "technologies")
                 .append(" this build does not know: ");
                for (int i = 0; i < cur.unknown.size(); i++) {
                    if (i > 0) b.append(", ");
                    b.append(cur.unknown.get(i));
                }
                b.append(".\n\n");
            } else {
                b.append("The mask this app rebuilt does not match what the phone "
                       + "printed, so something was lost in between.\n\n");
            }
            b.append("Writing a mask built from a reading that incomplete would take "
                   + "away a technology the modem is meant to have, and restoring would "
                   + "not bring it back. So it is left alone.");
        } else if (orig == 0) {
            b.append("Reading only — no original has been recorded yet, which should not "
                   + "happen on a reading this clean. Re-open to try again.");
        } else {
            b.append("Pins the modem to one technology so a drive is comparable with "
                   + "itself. A preset can only ever take technologies away, never add "
                   + "one the carrier withheld.\n\n");
            b.append("Bands are a separate thing and cannot be locked: Android exposes "
                   + "no band selection at any permission level, so service mode's band "
                   + "list has no equivalent here.\n\n");
            b.append("The lock is stored against the subscription rather than in this "
                   + "app, so assume it outlives a reboot and an app update. Restore "
                   + "is the way back, and it is offered here whenever a lock is "
                   + "applied. Unverified either way on this build — it has not been "
                   + "watched across a restart.");
        }

        Sheet s = Sheet.of(a, "Radio access technology").mono(b.toString());

        if (usable) {
            addPreset(s, a, Rat.LTE_ONLY, orig, cur);
            addPreset(s, a, Rat.LTE_PLUS_NR, orig, cur);
            addPreset(s, a, Rat.NR_ONLY, orig, cur);
            if (Rat.which(cur.mask, orig) != Rat.AUTO) {
                s.action("Restore what the carrier set", true, new Runnable() {
                    @Override public void run() { apply(a, Rat.AUTO, orig); }
                });
            }
        }
        s.close("Close").show();
    }

    private static void addPreset(Sheet s, final Activity a, final int which,
                                  final long orig, Rat.Reading cur) {
        final long target = Rat.preset(which, orig);
        String label = Rat.presetName(which);

        // Say why rather than hiding it. "5G only" missing from the list looks like a
        // bug in the app; "5G only — this SIM is not allowed 5G" is an answer.
        if (target == 0) {
            s.action(label + " — not allowed on this SIM", true, new Runnable() {
                @Override public void run() {
                    Toast.makeText(a, "the carrier does not permit it", Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        if (target == cur.mask) {
            s.action(label + " — already set", true, new Runnable() {
                @Override public void run() { }
            });
            return;
        }
        if (Rat.risky(which)) {
            s.action(label + " — may lose service", true, new Runnable() {
                @Override public void run() { confirmRisky(a, which, orig); }
            });
            return;
        }
        s.action(label, true, new Runnable() {
            @Override public void run() { apply(a, which, orig); }
        });
    }

    /**
     * The one preset that can leave the phone with no service at all.
     *
     * Non-standalone 5G is carried on an LTE anchor and has no cell of its own to camp
     * on, so clearing LTE while keeping NR strands the phone anywhere the network is
     * NSA. On a standalone site it is exactly the lock you want, which is why it is
     * offered rather than removed — but it is worth a sentence first, especially on a
     * work phone that has to be able to make a call.
     */
    private static void confirmRisky(final Activity a, final int which, final long orig) {
        Sheet.of(a, Rat.presetName(which))
             .mono("This clears LTE and leaves only 5G.\n\n"
                 + "Non-standalone 5G has no cell of its own — it rides on an LTE "
                 + "anchor. With LTE gone the phone has nothing to attach to anywhere "
                 + "the network is NSA, which is most places, and that includes calls "
                 + "and emergency calls.\n\n"
                 + "Worth doing on a standalone site and deliberately. Restore puts it "
                 + "back — use that rather than counting on a reboot to clear it.")
             .action("Lock to 5G only", true, new Runnable() {
                 @Override public void run() { apply(a, which, orig); }
             })
             .close("Cancel").show();
    }

    /**
     * Write a preset, read it back, and report what the modem actually did.
     *
     * The read-back is not ceremony. setAllowedNetworkTypesForReason sets the USER
     * reason, and the mask the modem honours is that one intersected with the carrier's
     * and the platform's, so a request can complete and still not be what you get.
     */
    private static void apply(final Activity a, final int which, final long orig) {
        final long target = Rat.preset(which, orig);
        if (target == 0) {
            Toast.makeText(a, "refusing to write an empty mask", Toast.LENGTH_LONG).show();
            return;
        }
        final Shell sh = Shell.get(a);
        final int slot = slot(a);
        Toast.makeText(a, "setting " + Rat.presetName(which) + "…", Toast.LENGTH_SHORT).show();

        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = wrote(sh, slot, target);
                // The modem takes a moment to reattach; reading instantly can catch the
                // old mask and report a write that did work as one that did not.
                try { Thread.sleep(1200); } catch (InterruptedException ignored) { }
                final Rat.Reading after = read(sh, slot);
                if (after != null && after.trustworthy) last = after;
                post(new Runnable() {
                    @Override public void run() {
                        if (a.isFinishing()) return;
                        report(a, which, target, ok, after, orig);
                    }
                });
            }
        }, "rat-write").start();
    }

    private static void report(Activity a, int which, long target, boolean ok,
                               Rat.Reading after, long orig) {
        StringBuilder b = new StringBuilder();
        b.append("Asked for      ").append(Rat.format(target)).append('\n');
        b.append("Command        ").append(ok ? "completed" : "did not report success")
         .append('\n');
        if (after == null || !after.trustworthy) {
            b.append("Now            could not be read back\n\n");
            b.append("The write may well have taken. Re-open to read the radio again.");
        } else {
            b.append("Now            ").append(after.raw).append('\n');
            b.append("Which is       ").append(Rat.describe(after.mask)).append("\n\n");
            if (after.mask == target) {
                b.append(which == Rat.AUTO
                        ? "Restored. The radio is back to what the carrier set."
                        : "Applied, and the modem agrees.");
            } else {
                // The honest case, and the reason for reading back at all.
                b.append("The modem did not take it exactly. What it reports is what "
                       + "you have — the effective mask is this app's request "
                       + "intersected with the carrier's and the platform's, so a "
                       + "technology the network insists on stays on.");
            }
        }
        Sheet.of(a, Rat.presetName(which)).mono(b.toString()).close("Close").show();
    }

    private static void noBackend(final Activity a) {
        Sheet.of(a, "Radio access technology")
             .mono("Locking the radio to one technology needs the privileged backend.\n\n"
                 + "The two commands behind it, get- and "
                 + "set-allowed-network-types-for-users, are gated on the shell uid "
                 + "inside the phone process. No app permission substitutes — the check "
                 + "is on who is calling, not on what they hold. Shizuku runs as the "
                 + "shell, which is why it is enough.\n\n"
                 + "Everything else on this screen works without it.")
             .action("Set up the backend", true, new Runnable() {
                 @Override public void run() { Backend.show(a, 9201, null); }
             })
             .close("Close").show();
    }

    private static void post(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }
}
