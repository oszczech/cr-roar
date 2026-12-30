package com.crroar.bridge;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.function.IntConsumer;

import static com.crroar.bridge.Widgets.*;

/**
 * PC-driven scan action bar (portrait), 2-column action grid (expanded landscape), and collapsed
 * status strip (collapsed landscape) for {@link MirrorActivity}.
 */
final class MirrorScanBar {
    private static final int[] SCAN_TYPE = {1, 2, 3, 4, 5};
    private static final String[] LABELS = {"Start", "Pause", "Finish", "Delete", "New scan…", "Lighting…"};
    private static final int TAB_CLEAR_DP = 14;

    private final Context ctx;
    private final MirrorSession ses;
    private final ScanSetupDialog setupDialogs;

    final LinearLayout bar, grid, strip;
    final TextView btnHint;
    final OrbView sOrb;
    private final TextView sState;
    private final Button sMain;
    private final Button[] scanBtn = new Button[6];

    private JSONObject btnState;
    private boolean btnResume, lastKnown, lastPcDriven;
    private String scanLabel = "", gridKey = "";
    private int sMainIdx = -1;

    MirrorScanBar(Context ctx, MirrorSession ses, ScanSetupDialog setupDialogs, IntConsumer onScanButton) {
        this.ctx = ctx;
        this.ses = ses;
        this.setupDialogs = setupDialogs;

        btnHint = singleText(12, SUB, false);
        btnHint.setSingleLine(false);
        btnHint.setMaxLines(2);
        btnHint.setText("Scan buttons appear when Creality Scan reports its state");

        bar = new LinearLayout(ctx);
        grid = new LinearLayout(ctx);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < scanBtn.length; i++) {
            final int idx = i;
            Button bt = actionButton(LABELS[i], () -> onScanButton.accept(idx));
            bt.setVisibility(View.GONE);
            scanBtn[i] = bt;
        }

        strip = new LinearLayout(ctx);
        strip.setOrientation(LinearLayout.VERTICAL);
        strip.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        strip.setPadding(dp(TAB_CLEAR_DP), dp(8), dp(4), dp(8));
        sOrb = new OrbView(ctx);
        sState = singleText(12, TEXT, true);
        sState.setGravity(Gravity.CENTER);
        sState.setSingleLine(false);
        sState.setMaxLines(2);
        sMain = actionButton("", () -> { if (sMainIdx >= 0) onScanButton.accept(sMainIdx); });
        sMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    }

    private int dp(float v) { return Widgets.dp(ctx, v); }

    private TextView singleText(float sp, int color, boolean bold) {
        TextView t = text(ctx, sp, color, bold);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private Button actionButton(String label, Runnable r) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTextColor(TEXT);
        b.setBackground(roundRect(LINE, dp(10)));
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setSingleLine(true);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    private static void detach(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    void detachAll() {
        for (View v : new View[]{btnHint, bar, grid, strip, sOrb, sState, sMain}) detach(v);
        for (Button b : scanBtn) detach(b);
    }

    void resetLayoutCache() { gridKey = ""; }

    void attachPortrait(LinearLayout root) {
        btnHint.setPadding(dp(12), dp(4), dp(12), 0);
        root.addView(btnHint);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(8), dp(6), dp(8), dp(10));
        for (Button b : scanBtn) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            bar.addView(b, lp);
        }
        root.addView(bar);
    }

    void attachLandscapeSide(LinearLayout side) {
        btnHint.setPadding(dp(10), 0, dp(10), 0);
        side.addView(btnHint);
        grid.setPadding(dp(5), 0, dp(5), dp(6));
        side.addView(grid);
    }

    void attachCollapsedStrip(LinearLayout root, int stripDp) {
        int match = ViewGroup.LayoutParams.MATCH_PARENT, wrap = ViewGroup.LayoutParams.WRAP_CONTENT;
        strip.addView(sOrb, new LinearLayout.LayoutParams(dp(28), dp(28)));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(match, wrap);
        sl.topMargin = dp(8);
        strip.addView(sState, sl);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(match, wrap);
        ml.topMargin = dp(10);
        strip.addView(sMain, ml);
        root.addView(strip, new LinearLayout.LayoutParams(dp(stripDp), match));
    }

    void onButtons(JSONObject b, boolean known, boolean resume, boolean pcDriven, boolean expandedLandscape) {
        btnState = b;
        btnResume = resume;
        lastKnown = known;
        lastPcDriven = pcDriven;
        refreshButtons(expandedLandscape);
    }

    void setScanLabel(String s, TextView statusText) {
        scanLabel = s == null ? "" : s;
        updateModeLabel(statusText);
    }

    String decoratedScanLabel() {
        if (scanLabel.isEmpty()) return "";
        int proj = ses.activeProjection();
        if (proj != ScanSetup.PROJ_BLUE_LASER && proj != ScanSetup.PROJ_INFRARED) return scanLabel;
        int ss = ses.pcKeys().optInt("ScanStatus", -1);
        if (ss >= 0 && ss <= 4) {
            return scanLabel + " · " + (proj == ScanSetup.PROJ_BLUE_LASER ? "Blue Laser" : "Infrared");
        }
        return scanLabel;
    }

    void updateModeLabel(TextView statusText) {
        String decorated = decoratedScanLabel();
        int proj = ses.activeProjection();
        String next = !scanLabel.isEmpty() && (proj == ScanSetup.PROJ_BLUE_LASER || proj == ScanSetup.PROJ_INFRARED)
                ? scanLabel + "\n" + (proj == ScanSetup.PROJ_BLUE_LASER ? "Blue Laser" : "Infrared")
                : scanLabel;
        if (!next.contentEquals(sState.getText())) sState.setText(next);
        if (ses.decoding && !decorated.isEmpty() && statusText != null && !decorated.contentEquals(statusText.getText())) {
            statusText.setText(decorated);
        }
    }

    private int state(int i) {
        if (i == 4 && (setupDialogs.canSetUpScan() || setupDialogs.previewing())) return 1;
        if (i == 3 && ses.pcKeys().optInt("ScanStatus", 0) == 4) return 1;
        if (i == 5) return setupDialogs.controlsAvailable() ? 1 : 2;
        return btnState != null ? btnState.optInt(String.valueOf(SCAN_TYPE[i]), 2) : 2;
    }

    void refreshButtons(boolean expandedLandscape) {
        int shown = 0;
        for (int i = 0; i < scanBtn.length; i++) {
            int st = state(i);
            if (st != 2) shown++;
            Button bt = scanBtn[i];
            bt.setVisibility(st == 2 ? View.GONE : View.VISIBLE);
            bt.setEnabled(st == 1);
            bt.setAlpha(st == 3 ? 0.4f : 1f);
            if (i == 0) bt.setText(btnResume ? "Resume" : "Start");
            if (i == 4) bt.setText(setupDialogs.previewing() ? "Settings…" : "New scan…");
        }
        String hint = !lastKnown ? "Scan buttons appear when Creality Scan reports its state"
                : shown == 0 ? "No scan actions available right now"
                : lastPcDriven ? "" : "Buttons estimated from the scan status";
        if (!hint.contentEquals(btnHint.getText())) btnHint.setText(hint);
        btnHint.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
        StringBuilder vis = new StringBuilder(expandedLandscape ? "L" : "P");
        for (Button b : scanBtn) vis.append(b.getVisibility() == View.VISIBLE ? '1' : '0');
        if (expandedLandscape && (!vis.toString().equals(gridKey) || grid.getChildCount() == 0)) {
            gridKey = vis.toString();
            grid.removeAllViews();
            for (Button b : scanBtn) detach(b);
            LinearLayout row = null;
            int inRow = 0;
            for (Button b : scanBtn) {
                if (b.getVisibility() != View.VISIBLE) continue;
                if (row == null || inRow == 2) {
                    row = new LinearLayout(ctx);
                    grid.addView(row);
                    inRow = 0;
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
                lp.setMargins(dp(3), dp(3), dp(3), 0);
                row.addView(b, lp);
                inRow++;
            }
        }
        sMainIdx = -1;
        for (int i : new int[]{1, 0, 4, 2}) if (state(i) == 1) { sMainIdx = i; break; }
        if (sMainIdx >= 0) {
            sMain.setVisibility(View.VISIBLE);
            sMain.setText(sMainIdx == 0 ? (btnResume ? "Resume" : "Start") : sMainIdx == 1 ? "Pause"
                    : sMainIdx == 4 ? (setupDialogs.previewing() ? "Settings" : "New") : "Finish");
        } else sMain.setVisibility(View.GONE);
    }
}
