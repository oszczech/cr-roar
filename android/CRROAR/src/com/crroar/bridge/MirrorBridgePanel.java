package com.crroar.bridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.crroar.bridge.Widgets.*;

/**
 * Live bridge status HUD card, landscape scan/link stats block, and collapsible drawer handle for {@link MirrorActivity}.
 */
final class MirrorBridgePanel {
    static final int CHIP_GREEN = 0xFF1D4A2A, CHIP_AMBER = 0xFF4A3B12, CHIP_RED = 0xFF5A1D1D;

    /** Drawer edge tab: rounded tab with grip lines and a chevron; the whole 48 dp wide view is the touch target. */
    static final class HandleView extends View {
        private final Paint tab = new Paint(Paint.ANTI_ALIAS_FLAG), ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean collapsed;

        HandleView(Context c) {
            super(c);
            tab.setColor(0xFF2A313C);
            ink.setColor(0xFFC9D1D9);
            ink.setStrokeCap(Paint.Cap.ROUND);
            setClickable(true);
        }

        void setCollapsed(boolean c) {
            collapsed = c;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), h = getHeight(), tw = 22 * d, cx = w / 2;
            cv.drawRoundRect(cx - tw / 2, 0, cx + tw / 2, h, 11 * d, 11 * d, tab);
            ink.setStrokeWidth(2 * d);
            for (int i = -1; i <= 1; i++)             // grip
                cv.drawLine(cx - 4 * d, h * 0.22f + i * 5 * d, cx + 4 * d, h * 0.22f + i * 5 * d, ink);
            for (int i = -1; i <= 1; i++)
                cv.drawLine(cx - 4 * d, h * 0.78f + i * 5 * d, cx + 4 * d, h * 0.78f + i * 5 * d, ink);
            ink.setStrokeWidth(3 * d);                // chevron: › hides the panel, ‹ shows it
            float s = collapsed ? -1 : 1, ch = 8 * d, cy = h / 2;
            cv.drawLine(cx - s * 3 * d, cy - ch, cx + s * 4 * d, cy, ink);
            cv.drawLine(cx + s * 4 * d, cy, cx - s * 3 * d, cy + ch, ink);
        }
    }

    /** Green: full rate (no decimation, sent >= 90 % of the requested fps); amber: decimated or slow; red: stalled. */
    static int chipColor(Dash.Stream st) {
        if (st == null || !st.active) return LINE;
        if (st.fpsSent < 0.5f) return CHIP_RED;
        float want = st.fpsReq > 0 ? st.fpsReq : 15;
        return st.k == 1 && st.fpsSent >= 0.9f * want ? CHIP_GREEN : CHIP_AMBER;
    }

    private static String chip(Dash.Stream st) {
        if (st == null || !st.active) return "idle";
        String r = String.format(Locale.US, "%.0f fps", st.fpsSent);
        if (st.k == 2) r += " ½";
        else if (st.k >= 3) r += " ⅓";
        return r;
    }

    private final Context ctx;
    final LinearLayout panelCard;
    final LinearLayout statsBox;

    // bridge HUD card views
    private final OrbView pOrb;
    private final TextView pHero, pTotals, pLink, pScanner, pWarn, pDecim;
    private final GradientDrawable pWarnBg;
    private final TextView[] chipVal = new TextView[3];
    private final GradientDrawable[] chipBg = new GradientDrawable[3];

    // landscape stats & link block views
    private final LinearLayout statsGrid, statsLink;
    private final TextView statsTitle, statsDev;
    private final List<TextView> statsLabels = new ArrayList<>();
    private final List<TextView> statsValues = new ArrayList<>();
    private int statsGridCols, statsGridCount;
    private String lastStatsGridKey = "", lastStatsLinkKey = "";
    private List<String[]> linkCells = new ArrayList<>();
    private String linkKey = "";
    private JSONArray lastStats = new JSONArray();

    MirrorBridgePanel(Context ctx, Runnable onPowerHelp) {
        this.ctx = ctx;

        // ---- bridge HUD card: fixed grid, nothing wraps
        panelCard = new LinearLayout(ctx);
        panelCard.setOrientation(LinearLayout.VERTICAL);
        panelCard.setBackground(roundRect(CARD, dp(ctx, 12)));
        panelCard.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));
        LinearLayout r1 = new LinearLayout(ctx);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        pOrb = new OrbView(ctx);
        r1.addView(pOrb, new LinearLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22)));
        pHero = singleText(14, TEXT, true);
        pHero.setPadding(dp(ctx, 8), 0, 0, 0);
        r1.addView(pHero, weight(1));
        panelCard.addView(r1);

        LinearLayout r2 = new LinearLayout(ctx);
        r2.setPadding(0, dp(ctx, 4), 0, 0);
        String[] names = {"IR L", "IR R", "Color"};
        for (int i = 0; i < 3; i++) {
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            chipBg[i] = roundRect(LINE, dp(ctx, 8));
            box.setBackground(chipBg[i]);
            box.setPadding(dp(ctx, 2), dp(ctx, 1), dp(ctx, 2), dp(ctx, 2));
            TextView lab = singleText(10, SUB, false);
            lab.setGravity(Gravity.CENTER);
            lab.setText(names[i]);
            TextView val = singleText(15, TEXT, true);
            val.setGravity(Gravity.CENTER);
            val.setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP);
            val.setText("—");
            box.addView(lab);
            box.addView(val, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 18)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) lp.leftMargin = dp(ctx, 5);
            chipVal[i] = val;
            r2.addView(box, lp);
        }
        panelCard.addView(r2);

        pDecim = singleText(12, AMBER, true);
        pDecim.setMaxLines(1);
        pDecim.setPadding(0, dp(ctx, 3), 0, 0);
        pDecim.setVisibility(View.GONE);
        panelCard.addView(pDecim);

        LinearLayout r3 = new LinearLayout(ctx);
        r3.setGravity(Gravity.CENTER_VERTICAL);
        r3.setPadding(0, dp(ctx, 4), 0, 0);
        pTotals = singleText(12, SUB, false);
        pTotals.setMaxLines(1);
        r3.addView(pTotals, weight(1));
        panelCard.addView(r3);

        LinearLayout r3b = new LinearLayout(ctx);
        r3b.setGravity(Gravity.CENTER_VERTICAL);
        r3b.setPadding(0, dp(ctx, 2), 0, 0);
        pLink = singleText(12, SUB, false);
        pLink.setMaxLines(1);
        r3b.addView(pLink, weight(1));
        panelCard.addView(r3b);

        pScanner = singleText(12, SUB, false);
        pScanner.setPadding(0, dp(ctx, 2), 0, 0);
        panelCard.addView(pScanner);

        pWarn = singleText(12, TEXT, true);
        pWarn.setSingleLine(false);
        pWarn.setMaxLines(2);
        pWarnBg = roundRect(CHIP_RED, dp(ctx, 6));
        pWarn.setBackground(pWarnBg);
        pWarn.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3));
        pWarn.setVisibility(View.GONE);
        pWarn.setOnClickListener(v -> onPowerHelp.run());
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wl.topMargin = dp(ctx, 4);
        panelCard.addView(pWarn, wl);

        // ---- landscape scan stats + link block
        statsBox = new LinearLayout(ctx);
        statsBox.setOrientation(LinearLayout.VERTICAL);
        statsBox.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        statsTitle = singleText(16, TEXT, true);
        statsBox.addView(statsTitle);
        statsGrid = new LinearLayout(ctx);
        statsGrid.setOrientation(LinearLayout.VERTICAL);
        statsBox.addView(statsGrid);
        statsLink = new LinearLayout(ctx);
        statsLink.setOrientation(LinearLayout.VERTICAL);
        statsLink.setPadding(0, dp(ctx, 6), 0, 0);
        statsBox.addView(statsLink);
        statsDev = singleText(12, SUB, false);
        statsDev.setPadding(0, dp(ctx, 4), 0, 0);
        statsBox.addView(statsDev);
    }

    private TextView singleText(float sp, int color, boolean bold) {
        TextView t = text(ctx, sp, color, bold);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    void resetLayoutCaches() {
        lastStatsGridKey = "";
        lastStatsLinkKey = "";
    }

    void setScanStats(JSONArray stats, boolean mountedInLandscape) {
        lastStats = stats != null ? stats : new JSONArray();
        refreshStats(mountedInLandscape);
    }

    /** Updates link cells if changed; returns true when the cell set actually changed. */
    boolean setLinkCells(List<String[]> cells, boolean mountedInLandscape) {
        StringBuilder k = new StringBuilder();
        for (String[] c : cells) k.append(c[0]).append('=').append(c[1]).append('|');
        String ks = k.toString();
        if (ks.equals(linkKey)) return false;
        linkKey = ks;
        linkCells = cells;
        refreshStats(mountedInLandscape);
        return true;
    }

    void refreshStats(boolean mountedInLandscape) {
        if (!mountedInLandscape) return;
        statsTitle.setVisibility(View.GONE);
        if (!linkKey.equals(lastStatsLinkKey)) {
            lastStatsLinkKey = linkKey;
            statsLink.removeAllViews();
            for (String[] c : linkCells) {
                LinearLayout row = new LinearLayout(ctx);
                row.setGravity(Gravity.CENTER_VERTICAL);
                if (c.length > 2) {
                    int lv = Integer.parseInt(c[2]);
                    BarsView bars = new BarsView(ctx);
                    bars.set(lv, Dash.barsColor(lv));
                    LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 12));
                    bl.rightMargin = dp(ctx, 6);
                    row.addView(bars, bl);
                }
                TextView t = singleText(13, SUB, false);
                SpannableStringBuilder sb = new SpannableStringBuilder(c[0] + " ");
                int st = sb.length();
                sb.append(c[1]);
                sb.setSpan(new ForegroundColorSpan(TEXT), st, sb.length(), 0);
                sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), 0);
                t.setText(sb);
                row.addView(t);
                statsLink.addView(row);
            }
            statsLink.setVisibility(linkCells.isEmpty() ? View.GONE : View.VISIBLE);
        }
        JSONArray all = lastStats;
        String gk = all.toString();
        if (!gk.equals(lastStatsGridKey)) {
            lastStatsGridKey = gk;
            int n = all.length();
            int cols = 3;
            if (n != statsGridCount || cols != statsGridCols) {
                statsGridCount = n;
                statsGridCols = cols;
                statsGrid.removeAllViews();
                statsLabels.clear();
                statsValues.clear();
                for (int i = 0; i < n; i += cols) {
                    LinearLayout row = new LinearLayout(ctx);
                    row.setPadding(0, dp(ctx, 1), 0, 0);
                    for (int k = i; k < i + cols; k++) {
                        LinearLayout cell = new LinearLayout(ctx);
                        cell.setOrientation(LinearLayout.VERTICAL);
                        if (k < n) {
                            TextView l = singleText(10, SUB, false);
                            TextView v = singleText(14, TEXT, true);
                            cell.addView(l);
                            cell.addView(v);
                            statsLabels.add(l);
                            statsValues.add(v);
                        }
                        row.addView(cell, weight(1));
                    }
                    statsGrid.addView(row);
                }
            }
            for (int k = 0; k < n && k < statsLabels.size(); k++) {
                JSONArray it = all.optJSONArray(k);
                String l = it != null ? it.optString(0) : "";
                String v = it != null ? it.optString(1) : "";
                if (!l.contentEquals(statsLabels.get(k).getText())) statsLabels.get(k).setText(l);
                if (!v.contentEquals(statsValues.get(k).getText())) statsValues.get(k).setText(v);
            }
        }
        statsDev.setVisibility(View.GONE);
    }

    void refreshPanel(OrbView stripOrb, Runnable onPowerHelp) {
        Dash.Snap s = MirrorService.bridgeDashSnap();
        if (s == null) {
            pOrb.set(heroColor(Dash.OFF), false);
            if (stripOrb != null) stripOrb.set(heroColor(Dash.OFF), false);
            pHero.setText("Bridge off on this phone");
            for (int i = 0; i < 3; i++) {
                chipVal[i].setText("—");
                chipBg[i].setColor(LINE);
            }
            pTotals.setText("Start it on the dashboard");
            pDecim.setVisibility(View.GONE);
            pLink.setText("");
            pLink.setVisibility(View.GONE);
            pScanner.setText("");
            pScanner.setVisibility(View.GONE);
            pWarn.setVisibility(View.GONE);
            return;
        }
        pOrb.set(heroColor(s.hero), s.hero == Dash.STREAMING);
        if (stripOrb != null) stripOrb.set(heroColor(s.hero), s.hero == Dash.STREAMING);
        String hero = s.heroText;
        if (s.hero == Dash.STREAMING) {
            int v = hero.indexOf(" via ");
            hero = v > 0 ? "Streaming" + hero.substring(v) : "Streaming";
        }
        pHero.setText(hero);
        for (int i = 0; i < 3; i++) {
            Dash.Stream st = s.streams[i];
            chipVal[i].setText(chip(st));
            chipBg[i].setColor(chipColor(st));
        }
        Dash.Stream ir = s.streams[0];
        boolean dec = ir != null && ir.active && ir.k > 1;
        pDecim.setVisibility(dec ? View.VISIBLE : View.GONE);
        if (dec) pDecim.setText("IR at " + (ir.k == 2 ? "½" : "⅓") + " rate" + Dash.recoverLabel(s.irRecoverMs, ir.k)
                .replace(" in ", " rate in ").replace("trying full", "trying full rate").replace("trying ½", "trying ½ rate"));
        pTotals.setText(String.format(Locale.US, "%.0f Mbit/s · %.1f GB", s.totalMbps, s.totalBytes / 1e9));
        SpannableStringBuilder link = new SpannableStringBuilder();
        if (s.linkScore >= 0) {
            link.append("Stream: ");
            int st = link.length();
            link.append(s.linkWord);
            link.setSpan(new ForegroundColorSpan(scoreColor(s.linkScore)), st, link.length(), 0);
            link.setSpan(new StyleSpan(Typeface.BOLD), st, link.length(), 0);
            link.append(String.format(Locale.US, " (%.1f drops/s)", s.linkDropsPerSec));
        }
        pLink.setText(link);
        pLink.setVisibility(link.length() == 0 ? View.GONE : View.VISIBLE);
        String sc;
        if (s.scanner) {
            StringBuilder sb = new StringBuilder(s.scannerModel != null ? s.scannerModel : "Scanner");
            if (s.scannerFw != null && !s.scannerFw.isEmpty()) sb.append(" · fw ").append(s.scannerFw);
            sb.append(" · ").append(s.usbSuper ? "USB 3" : "USB 2");
            sc = sb.toString();
        } else {
            String st = (s.scannerState == null || s.scannerState.isEmpty()) ? "Starting…" : s.scannerState;
            sc = "Scanner: " + st;
        }
        pScanner.setText(sc);
        pScanner.setVisibility(View.VISIBLE);
        boolean wifiDown = "wifi".equals(s.advertise) && !s.wifiUsable();
        String power = s.brownOut ? "Scanner lost power: use a powered USB-C hub"
                : !s.powered && !s.externalPower && s.battery >= 0 ? "No external power: scanner may disconnect" : null;
        String heat = s.thermal >= 4 ? "Phone overheating: pause and let it cool" : s.thermal == 3 ? "Phone is hot: streaming may slow down" : null;
        boolean showHeat = heat != null && !wifiDown && (power == null || s.thermal >= 4);
        String warn = wifiDown ? "Wi-Fi disconnected (auto-reconnects)" : showHeat ? heat : power;
        pWarnBg.setColor(showHeat && s.thermal == 3 ? CHIP_AMBER : CHIP_RED);
        pWarn.setText(warn == null ? "" : warn + (wifiDown ? "  ·  Turn on Wi-Fi ›" : showHeat ? "" : "  ·  Power info ›"));
        if (showHeat) {
            pWarn.setOnClickListener(null);
            pWarn.setClickable(false);
        } else pWarn.setOnClickListener(wifiDown ? v -> MainActivity.openWifiPanel(ctx) : v -> onPowerHelp.run());
        pWarn.setVisibility(warn != null ? View.VISIBLE : View.GONE);
    }
}
