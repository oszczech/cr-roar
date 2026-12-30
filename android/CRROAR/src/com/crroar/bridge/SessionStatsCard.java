package com.crroar.bridge;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

import static com.crroar.bridge.Widgets.*;

/**
 * Dashboard "Session stats" card: TIME / DATA / FRAMES grids and collapsible RELIABILITY / LATENCY / LINK details.
 */
final class SessionStatsCard {
    private static final String[] DET = {
            "PC control drops", "RTSP closes / errors", "IMU reconnects", "Scanner USB detach / attach",
            "Suspected brown-outs", "Wi-Fi Direct joins / leaves", "Mirror connects", "UVC frame errors",
            "Stalled sessions closed / taken over", "Closed on PC / peer loss",
            "Scanner reply (avg / p95 / max)", "Frame age (avg / p95 / max)", "TCP RTT", "Link",
            "RSSI min / avg", "Lowest link rate"
    };

    private final Context ctx;
    private LinearLayout sessCard, sessDetails;
    private TextView sessDetailsHdr;
    private boolean sessOpen;
    private final TextView[] sTime = new TextView[3], sData = new TextView[3];
    private final TextView[][] sFrames = new TextView[4][3];
    private final TextView[] sDet = new TextView[DET.length];

    SessionStatsCard(Context ctx) {
        this.ctx = ctx;
    }

    void attachTo(LinearLayout root) {
        sessCard = card(ctx, root, null);
        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = sectionTitle(ctx, "Session stats");
        t.setPadding(0, 0, 0, 0);
        hdr.addView(t, weight(1));
        Button reset = button(ctx, "Reset");
        reset.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        reset.setOnClickListener(v -> {
            SessionStats.reset();
            if (BridgeService.current() == null) SessionStats.cur.stopMs = SessionStats.cur.startMs;
            MirrorClient.pushBridgeSnapIfBound(ctx);
            refresh();
        });
        hdr.addView(reset);
        sessCard.addView(hdr);

        groupTitle(sessCard, "TIME");
        LinearLayout r1 = new LinearLayout(ctx);
        cell(r1, "Bridge up", sTime, 0);
        cell(r1, "PC connected", sTime, 1);
        cell(r1, "Streaming", sTime, 2);
        sessCard.addView(r1);

        groupTitle(sessCard, "DATA");
        LinearLayout r2 = new LinearLayout(ctx);
        cell(r2, "Sent", sData, 0);
        cell(r2, "Avg while streaming", sData, 1);
        cell(r2, "Peak", sData, 2);
        sessCard.addView(r2);

        groupTitle(sessCard, "FRAMES");
        String[] rows = {"Sent / captured", "Dropped", "At reduced rate", "Times decimated"};
        LinearLayout head = new LinearLayout(ctx);
        head.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1.4f));
        for (String n : new String[]{"IR L", "IR R", "Color"}) {
            TextView h = text(ctx, 11, SUB, true);
            h.setText(n);
            head.addView(h, weight(1));
        }
        sessCard.addView(head);
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setPadding(0, dp(ctx, 2), 0, 0);
            TextView l = text(ctx, 12, SUB, false);
            l.setText(rows[r]);
            row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
            for (int i = 0; i < 3; i++) {
                sFrames[r][i] = text(ctx, 13, TEXT, true);
                row.addView(sFrames[r][i], weight(1));
            }
            sessCard.addView(row);
        }

        sessDetailsHdr = text(ctx, 12, SUB, true);
        sessDetailsHdr.setLetterSpacing(0.06f);
        sessDetailsHdr.setGravity(Gravity.CENTER_VERTICAL);
        sessDetailsHdr.setMinHeight(dp(ctx, 48));
        sessDetailsHdr.setMinimumHeight(dp(ctx, 48));
        sessDetailsHdr.setPadding(0, dp(ctx, 8), 0, dp(ctx, 4));
        sessDetailsHdr.setOnClickListener(v -> { sessOpen = !sessOpen; refresh(); });
        sessCard.addView(sessDetailsHdr);

        sessDetails = new LinearLayout(ctx);
        sessDetails.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < DET.length; i++) {
            if (i == 0) groupTitle(sessDetails, "RELIABILITY");
            if (i == 10) groupTitle(sessDetails, "LATENCY");
            if (i == 13) groupTitle(sessDetails, "LINK");
            LinearLayout row = new LinearLayout(ctx);
            row.setPadding(0, dp(ctx, 2), 0, 0);
            TextView l = text(ctx, 12, SUB, false);
            l.setText(DET[i]);
            row.addView(l, weight(1));
            sDet[i] = text(ctx, 13, TEXT, true);
            sDet[i].setGravity(Gravity.END);
            row.addView(sDet[i], weight(1));
            sessDetails.addView(row);
        }
        sessCard.addView(sessDetails);
    }

    void refresh() {
        SessionStats ss = SessionStats.cur;
        boolean have = BridgeService.current() != null || BridgeService.stopping || ss.stopMs > 0;
        show(sessCard, have);
        if (!have) return;
        boolean stopped;
        long upMs, pcMs, streamMs, rSum, rN;
        double gb, avgMbps, peakMbps;
        int rMin, lMin;
        String lNet;
        long[] cap = new long[3], sent = new long[3], drop = new long[3],
                red = new long[3], smPer = new long[3], dec = new long[3];
        synchronized (ss) {
            stopped = ss.stopMs > 0;
            upMs = ss.uptimeMs();
            pcMs = ss.pcMs;
            streamMs = ss.streamMs;
            gb = ss.gb();
            avgMbps = ss.avgMbps();
            peakMbps = ss.peakMbps;
            for (int i = 0; i < 3; i++) {
                cap[i] = ss.captured[i];
                sent[i] = ss.sent[i];
                drop[i] = ss.qdrops[i] + ss.skipped[i];
                red[i] = ss.reducedMs[i];
                smPer[i] = ss.streamingMsPer[i];
                dec[i] = ss.decimations[i];
            }
            lNet = ss.linkNet;
            rN = ss.rssiN;
            rMin = ss.rssiMin;
            rSum = ss.rssiSum;
            lMin = ss.linkMin;
        }
        sTime[0].setText(SessionStats.dur(upMs) + (stopped ? " (stopped)" : ""));
        sTime[1].setText(SessionStats.dur(pcMs));
        sTime[2].setText(SessionStats.dur(streamMs));
        sData[0].setText(String.format(Locale.US, "%.2f GB", gb));
        sData[1].setText(String.format(Locale.US, "%.0f Mbit/s", avgMbps));
        sData[2].setText(String.format(Locale.US, "%.0f Mbit/s", peakMbps));
        for (int i = 0; i < 3; i++) {
            sFrames[0][i].setText(cap[i] == 0 ? "—" : String.format(Locale.US, "%.0f%%", SessionStats.pct(sent[i], cap[i])));
            sFrames[1][i].setText(String.valueOf(drop[i]));
            sFrames[2][i].setText(String.format(Locale.US, "%.0f%%", SessionStats.pct(red[i], smPer[i])));
            sFrames[3][i].setText(dec[i] + "×");
        }
        sessDetailsHdr.setText(sessOpen ? "DETAILS ▾" : "DETAILS ▸");
        setExpandedState(sessDetailsHdr, sessOpen);
        show(sessDetails, sessOpen);
        if (!sessOpen) return;
        sDet[0].setText(String.valueOf(ss.pcDrops.get()));
        sDet[1].setText(ss.rtspCloses.get() + " / " + ss.rtspErrors.get());
        sDet[2].setText(String.valueOf(Math.max(0, ss.imuConnects.get() - 1)));
        sDet[3].setText(ss.usbDetach.get() + " / " + ss.usbAttach.get());
        sDet[4].setText(String.valueOf(ss.brownouts.get()));
        sDet[5].setText(ss.p2pJoins.get() + " / " + ss.p2pLeaves.get());
        sDet[6].setText(String.valueOf(ss.mirrorConnects.get()));
        sDet[7].setText(String.valueOf(ss.uvcErrors.get()));
        sDet[8].setText(ss.stalledClosed.get() + " / " + ss.takeovers.get());
        sDet[9].setText(String.valueOf(ss.peerCleanups.get()));
        sDet[10].setText(ss.xu.fmt());
        sDet[11].setText(ss.frameAge.fmt());
        sDet[12].setText("not available");      // no public TCP_INFO in the SDK, and the PC has no echo request
        sDet[13].setText(lNet.isEmpty() ? "—" : lNet);
        sDet[14].setText(rN == 0 ? (lNet.startsWith("Wi-Fi Direct") ? "n/a (group owner)" : "—")
                : rMin + " / " + Math.round((double) rSum / rN) + " dBm");
        sDet[15].setText(rN == 0 ? "—" : lMin + " Mbit/s");
    }

    private void cell(LinearLayout row, String label, TextView[] out, int idx) {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        TextView l = text(ctx, 11, SUB, false);
        l.setText(label);
        TextView v = text(ctx, 16, TEXT, true);
        v.setText("—");
        c.addView(l);
        c.addView(v);
        out[idx] = v;
        row.addView(c, weight(1));
    }

    private void groupTitle(LinearLayout parent, String t) {
        TextView g = text(ctx, 12, SUB, true);
        g.setText(t);
        g.setLetterSpacing(0.06f);
        g.setPadding(0, dp(ctx, 10), 0, dp(ctx, 2));
        parent.addView(g);
    }
}
