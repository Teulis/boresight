package com.boresight;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reachability and reconnaissance from the handset, with the results drawn.
 *
 * The probes themselves live in {@link Net} and are shared with the console, which can
 * run the same tools as commands. What is left here is the part a command line cannot
 * give you: a target box with the gateway and resolver a tap away, and a round-trip
 * graph. If you want the output in a scrollback next to your shell, type {@code ping} or
 * {@code scan} in the console instead; if you want to watch the jitter, stay here.
 *
 * Nothing here is stealthy, because an app cannot open a raw socket — see {@link Net}.
 * Point it at networks you are allowed to test.
 */
public class NetToolsActivity extends Screen {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExecutorService pool;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private EditText target;
    private TextView console, summary, consolePlaceholder;
    private ScrollView consoleScroll;
    private Graph rttGraph;

    @Override protected String title() { return "NET TOOLS"; }

    @Override protected void content() {
        LinearLayout box = pane("Target");

        target = new EditText(this);
        target.setHint("host or IP");
        target.setSingleLine(true);
        target.setTextColor(skin.inkPrimary);
        target.setHintTextColor(skin.inkSecondary);
        target.setTypeface(Typeface.MONOSPACE);
        target.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(target, Theme.wrap());

        FlowLayout quick = new FlowLayout(this).gap(th.dp(5));
        quick.addView(chip("gateway", new Runnable() {
            @Override public void run() { target.setText(Net.gateway(NetToolsActivity.this)); }
        }));
        quick.addView(chip("dns", new Runnable() {
            @Override public void run() { target.setText(Net.firstDns(NetToolsActivity.this)); }
        }));
        quick.addView(chip("1.1.1.1", new Runnable() {
            @Override public void run() { target.setText("1.1.1.1"); }
        }));
        quick.addView(chip("portquiz.net", new Runnable() {
            @Override public void run() { target.setText("portquiz.net"); }
        }));
        LinearLayout.LayoutParams qlp = Theme.wrap();
        qlp.setMargins(0, th.dp(6), 0, 0);
        box.addView(quick, qlp);

        FlowLayout actions = new FlowLayout(this).gap(th.dp(5));
        actions.addView(chip("Ping", new Runnable() {
            @Override public void run() { start("ping"); }
        }));
        actions.addView(chip("Traceroute", new Runnable() {
            @Override public void run() { start("trace"); }
        }));
        actions.addView(chip("Scan top ports", new Runnable() {
            @Override public void run() { start("scan"); }
        }));
        actions.addView(chip("Scan 1-1024", new Runnable() {
            @Override public void run() { start("scanlow"); }
        }));
        actions.addView(chip("Link facts", new Runnable() {
            @Override public void run() { start("facts"); }
        }));
        actions.addView(chip("Stop", new Runnable() {
            @Override public void run() { cancelled.set(true); line("-- cancelled --"); }
        }));
        LinearLayout.LayoutParams alp = Theme.wrap();
        alp.setMargins(0, th.dp(6), 0, 0);
        box.addView(actions, alp);

        LinearLayout plot = pane("Round trip");
        rttGraph = graph(plot, Skin.CH_RSRP, "ms", 0, 200, 50, 96);
        rttGraph.autoScale(true);
        // No smoothing here, unlike every other graph in the app.
        //
        // The default exponential average exists to damp the jitter a modem invents
        // between two identical readings of the same signal. On a round-trip plot the
        // jitter is not noise over the measurement, it is the measurement — and the
        // smoothing was visibly lying about it: ten pings of 69, 60, 18, 14, 62, 19,
        // 20, 11, 53, 16 ms drew a gentle curve and printed "25.3 ms" as the latest
        // value, which is not a time anything took. The summary line underneath said
        // jitter 25.8 ms, so the screen disagreed with itself.
        rttGraph.smooth(0f);
        summary = kv(plot, "Result", "-");

        LinearLayout out = pane("Output");
        // Collapsed until a tool has run. 420dp of empty black above the buttons looks
        // like a broken view, not like an empty log.
        consolePlaceholder = th.text(this, "Output appears here.", 11, skin.inkSecondary);
        out.addView(consolePlaceholder);
        consoleScroll = new ScrollView(this);
        LinearLayout.LayoutParams clp = Theme.wrap();
        clp.height = 0;
        console = th.num(this, "", 10, skin.inkPrimary);
        console.setTypeface(Typeface.MONOSPACE);
        console.setTextIsSelectable(true);
        consoleScroll.addView(console);
        out.addView(consoleScroll, clp);

        LinearLayout row = actionRow(out);
        smallAction(row, "Clear", new Runnable() {
            @Override public void run() { ui.post(new Runnable() {
                @Override public void run() { console.setText(""); sizeConsole(); } }); }
        });
        smallAction(row, "Copy", new Runnable() {
            @Override public void run() {
                android.content.ClipboardManager cb = (android.content.ClipboardManager)
                        getSystemService(Context.CLIPBOARD_SERVICE);
                cb.setPrimaryClip(android.content.ClipData.newPlainText(
                        "nettools", console.getText().toString()));
                toast("Copied");
            }
        });
        smallAction(row, "In the console", new Runnable() {
            @Override public void run() {
                startActivity(new android.content.Intent(
                        NetToolsActivity.this, ConsoleActivity.class));
            }
        });

        hint(out, "Every probe is a full TCP connection or an ICMP echo — nothing here is "
                + "stealthy, because an app cannot open raw sockets. Scan only what you "
                + "are authorised to.");
        hint(out, "The same tools are commands in the console: ping, trace, scan, facts. "
                + "This screen is the one that graphs them.");
        hint(out, "On mobile data the target is left empty rather than filled with the "
                + "default gateway. That gateway belongs to the carrier, and a target "
                + "you did not type is the wrong thing to aim a probe at. The gateway "
                + "chip still fills it when you mean to.");

        // Only when the way out is Wi-Fi or a cable.
        //
        // On mobile data the default gateway is inside the carrier's network, and
        // nobody asked to send anything to it. Filling the box means the next tap on
        // Ping aims at infrastructure the user never chose — not illegal, and not
        // stealthy either, but it is traffic they did not intend toward equipment that
        // is not theirs. A target you did not type is the wrong default; the gateway
        // chip is still there when you do mean it.
        if (Net.onCellular(this)) {
            target.setHint("address or host — not prefilled on mobile data");
        } else {
            target.setText(Net.gateway(this));
        }
    }

    private View chip(String label, final Runnable run) {
        TextView t = th.num(this, label, 11, skin.accent(Skin.CH_RSRP));
        t.setTypeface(skin.face(true, Typeface.BOLD));
        t.setPadding(th.dp(10), th.dp(6), th.dp(10), th.dp(6));
        t.setBackground(th.ripple(
                skin.badgeBg(th, Skin.alpha(skin.accent(Skin.CH_RSRP), 0.10f))));
        t.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, th.dp(5), 0);
        t.setLayoutParams(lp);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { run.run(); }
        });
        return t;
    }

    // ------------------------------------------------------------------ driver

    /** Everything the probes write goes through here, and onto the main thread. */
    private final Net.Sink sink = new Net.Sink() {
        @Override public void line(String s) { NetToolsActivity.this.line(s); }
        @Override public void rtt(double ms) { pushRtt(ms); }
        @Override public void summary(String s) { setSummary(s); }
        @Override public boolean cancelled() { return cancelled.get(); }
    };

    private void start(final String what) {
        final String host = target.getText().toString().trim();
        if (host.isEmpty() && !"facts".equals(what)) { toast("Enter a target"); return; }
        cancelled.set(false);
        if (pool != null) pool.shutdownNow();
        pool = Executors.newFixedThreadPool(64);
        rttGraph.clear();

        final ExecutorService running = pool;
        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    switch (what) {
                        case "ping":    Net.ping(sink, host, 10); break;
                        case "trace":   Net.trace(sink, host, 30); break;
                        case "scan":    Net.scan(sink, host, Net.TOP_PORTS, running); break;
                        case "scanlow": Net.scan(sink, host, Net.range(1, 1024), running); break;
                        case "facts":   Net.facts(NetToolsActivity.this, sink); break;
                    }
                } catch (Throwable t) {
                    line("error: " + t);
                }
            }
        });
    }

    @Override protected void onPause() {
        super.onPause();
        cancelled.set(true);
        if (pool != null) pool.shutdownNow();
    }

    // ------------------------------------------------------------------ plumbing

    private void pushRtt(final double ms) {
        ui.post(new Runnable() { @Override public void run() { rttGraph.push((float) ms); } });
    }

    private void setSummary(final String s) {
        ui.post(new Runnable() { @Override public void run() { summary.setText(s); } });
    }

    private void line(final String s) {
        ui.post(new Runnable() {
            @Override public void run() {
                console.append(s + "\n");
                sizeConsole();
                consoleScroll.post(new Runnable() {
                    @Override public void run() {
                        consoleScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }

    /** Give the log room once it has something in it, and none before. */
    private void sizeConsole() {
        boolean empty = console.getText().length() == 0;
        consolePlaceholder.setVisibility(empty ? View.VISIBLE : View.GONE);
        android.view.ViewGroup.LayoutParams lp = consoleScroll.getLayoutParams();
        int want = empty ? 0 : th.dp(420);
        if (lp.height != want) {
            lp.height = want;
            consoleScroll.setLayoutParams(lp);
        }
    }
}
