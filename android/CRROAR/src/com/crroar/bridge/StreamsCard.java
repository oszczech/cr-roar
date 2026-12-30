package com.crroar.bridge;

import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

import static com.crroar.bridge.Widgets.*;

/**
 * Dashboard "Waiting for PC", "Link quality", and "Streams" cards (IR L, IR R, Color, IMU sparklines).
 */
final class StreamsCard {
    private final Context ctx;
    private LinearLayout waitCard, linkCard, streamsCard;
    private TextView waitText;
    private final TextView[] stVal = new TextView[4], stSub = new TextView[4], stBadge = new TextView[4];
    private final SparkView[] stSpark = new SparkView[4];
    private TextView totalMbps;
    private BarsView linkBars;
    private TextView linkWord, linkDetail;

    StreamsCard(Context ctx) {
        this.ctx = ctx;
    }

    void attachTo(LinearLayout root) {
        waitCard = card(ctx, root, null);
        waitText = text(ctx, 16, SUB, false);
        waitText.setText("Waiting for PC");
        waitCard.addView(waitText);

        // Link quality sits above Streams
        linkCard = card(ctx, root, "Link quality");
        LinearLayout lr = new LinearLayout(ctx);
        lr.setGravity(Gravity.CENTER_VERTICAL);
        linkBars = new BarsView(ctx);
        lr.addView(linkBars, new LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 34)));
        linkWord = text(ctx, 22, TEXT, true);
        linkWord.setPadding(dp(ctx, 12), 0, 0, 0);
        lr.addView(linkWord);
        linkCard.addView(lr);
        linkDetail = text(ctx, 13, SUB, false);
        linkDetail.setPadding(0, dp(ctx, 6), 0, 0);
        linkCard.addView(linkDetail);

        streamsCard = card(ctx, root, "Streams");
        String[] names = {"IR L", "IR R", "Color", "IMU"};
        for (int i = 0; i < 4; i++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(ctx, 5), 0, dp(ctx, 5));
            TextView name = text(ctx, 16, SUB, true);
            name.setText(names[i]);
            row.addView(name, new LinearLayout.LayoutParams(dp(ctx, 60), ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout mid = new LinearLayout(ctx);
            mid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout top = new LinearLayout(ctx);
            top.setGravity(Gravity.CENTER_VERTICAL);
            stVal[i] = text(ctx, 20, TEXT, true);
            top.addView(stVal[i]);
            stBadge[i] = text(ctx, 12, BG, true);
            stBadge[i].setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2));
            stBadge[i].setBackground(roundRect(AMBER, dp(ctx, 8)));
            top.addView(stBadge[i], wrapLeft(dp(ctx, 8)));
            mid.addView(top);
            stSub[i] = text(ctx, 12, SUB, false);
            mid.addView(stSub[i]);
            row.addView(mid, weight(1));
            stSpark[i] = new SparkView(ctx);
            row.addView(stSpark[i], new LinearLayout.LayoutParams(dp(ctx, 100), dp(ctx, 36)));
            streamsCard.addView(row);
        }
        totalMbps = text(ctx, 15, TEXT, true);
        totalMbps.setGravity(Gravity.END);
        totalMbps.setPadding(0, dp(ctx, 4), 0, 0);
        streamsCard.addView(totalMbps);
    }

    void refresh(Dash.Snap s, boolean running) {
        boolean active = running && (s.hero == Dash.PC || s.hero == Dash.STREAMING);
        show(streamsCard, active);
        show(linkCard, active);
        show(waitCard, running && !active && s.scanner);
        waitText.setText("local".equals(s.advertise) ? "Waiting for the CrealityScan app" : "Waiting for PC");
        if (!active) return;

        for (int i = 0; i < 4; i++) {
            Dash.Stream st = s.streams[i];
            if (st == null) continue;
            if (i < 3) {
                if (st.active) {
                    stVal[i].setText(f1(st.fpsSent) + " / " + f1(st.fpsCap) + " fps");
                    stSub[i].setText(f1(st.mbps) + " Mbit/s · " + (st.profile != null ? st.profile : "") + " · sent / captured");
                } else {
                    stVal[i].setText("idle");
                    stSub[i].setText("not opened by the PC");
                }
                boolean dec = st.active && st.k > 1;
                show(stBadge[i], dec);
                stBadge[i].setText((st.k == 2 ? "½ rate" : "⅓ rate") + Dash.recoverLabel(s.irRecoverMs, st.k));
                // amber = frames lost (queue overflow) or IR decimated. A short stall only delays frames: they stay
                // queued and go out a moment later, so sent < captured within one second alone isn't a warning.
                int col = !st.active ? GREY : st.k > 1 || st.lost > 0 ? AMBER : GREEN;
                stSpark[i].set(st.hist, Math.max(15, st.fpsReq), col);
            } else {
                stVal[i].setText(st.fpsSent > 0.5f ? Math.round(st.fpsSent) + " reports/s" : st.active ? "connected, no data" : "idle");
                stSub[i].setText(st.fpsSent > 0.5f ? f1(st.mbps) + " Mbit/s · accel + gyro + button" : "starts when the app enables the IMU");
                show(stBadge[i], false);
                stSpark[i].set(st.hist, 120, st.fpsSent > 0.5f ? BLUE : GREY);
            }
        }
        totalMbps.setText("Total " + f1(s.totalMbps) + " Mbit/s · "
                + String.format(Locale.US, "%.2f GB", s.totalBytes / 1e9) + " sent");
        linkBars.set(Math.max(0, s.linkScore), scoreColor(s.linkScore));
        linkWord.setText(s.linkScore >= 0 ? s.linkWord : "No stream yet");
        String detail = s.linkScore >= 0 ? s.linkDetail
                : "Estimated from delivery (sent vs captured frames, drops, decimation) once streaming starts. "
                + "Android gives no per-client signal for a Wi-Fi Direct group owner.";
        linkDetail.setText(detail);
    }

    private static String f1(float v) { return String.format(Locale.US, "%.1f", v); }
}
