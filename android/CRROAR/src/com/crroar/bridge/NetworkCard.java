package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import static com.crroar.bridge.Widgets.*;

/**
 * Dashboard "Network" card: interface selection radio group, Wi-Fi Direct join credentials/status/dual-radio
 * banner, Wi-Fi STA link bar, and Ethernet missing-IP notice.
 */
final class NetworkCard {
    interface Host {
        Activity activity();
        Dash.Snap currentSnap();
        PermissionGuide perms();
        boolean applyAdvertiseNow(String v);
        void openP2pEditor();
        void copy(String what, String value);
        void trackDialog(AlertDialog d);
        void requestRefresh();
    }

    private final Host host;
    private final Activity act;

    private LinearLayout p2pBox, wifiBox, ethBox, p2pDualBanner;
    private TextView p2pSsid, p2pPass, p2pStatus, p2pHint, p2pDual;
    private GradientDrawable p2pStatusBg;
    private Button editBtn, p2pDualBtn;
    private BarsView wifiBars;
    private TextView wifiLine, ethLine;
    private RadioGroup advGroup;
    private TextView advNote, advTitle;
    private String advKey = "";
    private boolean advUpdating;

    NetworkCard(Host host) {
        this.host = host;
        this.act = host.activity();
    }

    void resetAdvKey() { advKey = ""; }

    void attachTo(LinearLayout root) {
        LinearLayout c = card(act, root, "Network");
        // One choice: which network the PC finds the bridge on. "Wi-Fi Direct" also starts the phone's own network.
        advTitle = label(act, "Run streaming server on");
        advTitle.setPadding(0, 0, 0, dp(act, 2));
        c.addView(advTitle);
        advGroup = new RadioGroup(act);
        advGroup.setOnCheckedChangeListener((g, id) -> {
            if (advUpdating || id == View.NO_ID) return;
            View rb = g.findViewById(id);
            if (rb != null && rb.getTag() != null) setAdvertise((String) rb.getTag());
        });
        c.addView(advGroup);
        advNote = text(act, 14, TEXT, false);
        pill(act, advNote, false);
        advNote.setVisibility(View.GONE);
        c.addView(advNote, pillParams(act));

        // Wi-Fi Direct join details (only while Wi-Fi Direct is the chosen network)
        p2pBox = new LinearLayout(act);
        p2pBox.setOrientation(LinearLayout.VERTICAL);
        // status pill: the network only exists while the bridge runs, so say so up front
        p2pStatus = text(act, 14, TEXT, true);
        p2pStatus.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
        p2pStatusBg = roundRect(LINE, dp(act, 10));
        p2pStatus.setBackground(p2pStatusBg);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = dp(act, 8);
        p2pBox.addView(p2pStatus, sl);
        p2pBox.addView(label(act, "Network name"));
        LinearLayout r1 = new LinearLayout(act);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        p2pSsid = text(act, 22, TEXT, true);
        p2pSsid.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        p2pSsid.setTextIsSelectable(true);
        p2pSsid.setMaxLines(1);
        p2pSsid.setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, TypedValue.COMPLEX_UNIT_SP);
        r1.addView(p2pSsid, weight(1));
        Button c1 = button(act, "Copy");
        c1.setOnClickListener(v -> {
            Dash.Snap s = host.currentSnap();
            host.copy("Network name", s != null ? s.p2pSsid : null);
        });
        r1.addView(c1, wrapLeft(dp(act, 6)));
        p2pBox.addView(r1);
        p2pBox.addView(label(act, "Password"));
        LinearLayout r2 = new LinearLayout(act);
        r2.setGravity(Gravity.CENTER_VERTICAL);
        p2pPass = text(act, 22, TEXT, true);
        p2pPass.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        p2pPass.setMaxLines(1);
        p2pPass.setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, TypedValue.COMPLEX_UNIT_SP);
        r2.addView(p2pPass, weight(1));
        Button c2 = button(act, "Copy");
        c2.setOnClickListener(v -> {
            Dash.Snap s = host.currentSnap();
            host.copy("Password", s != null ? s.p2pPass : null);
        });
        r2.addView(c2, wrapLeft(dp(act, 6)));
        p2pBox.addView(r2);
        editBtn = button(act, "Edit Wi-Fi Direct settings");
        editBtn.setOnClickListener(v -> host.openP2pEditor());
        LinearLayout.LayoutParams el = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        el.topMargin = dp(act, 8);
        p2pBox.addView(editBtn, el);
        p2pHint = text(act, 13, SUB, false);
        p2pHint.setPadding(0, dp(act, 8), 0, 0);
        p2pBox.addView(p2pHint);

        // amber banner: phone is on Wi-Fi Direct and a Wi-Fi network at once
        p2pDualBanner = new LinearLayout(act);
        p2pDualBanner.setOrientation(LinearLayout.VERTICAL);
        p2pDualBanner.setBackground(roundRect((AMBER & 0x00FFFFFF) | 0x26000000, dp(act, 12)));
        p2pDualBanner.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = dp(act, 10);
        p2pBox.addView(p2pDualBanner, bl);
        p2pDual = text(act, 14, AMBER, true);
        p2pDualBanner.addView(p2pDual);
        p2pDualBtn = button(act, "Disconnect phone from Wi-Fi network");
        p2pDualBtn.setOnClickListener(v -> openWifiDisconnect());
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dl.topMargin = dp(act, 6);
        p2pDualBanner.addView(p2pDualBtn, dl);
        c.addView(p2pBox);

        // Wi-Fi (STA), only while connected
        wifiBox = new LinearLayout(act);
        wifiBox.setOrientation(LinearLayout.VERTICAL);
        wifiBox.setPadding(0, dp(act, 12), 0, 0);
        LinearLayout wr = new LinearLayout(act);
        wr.setGravity(Gravity.CENTER_VERTICAL);
        wifiBars = new BarsView(act);
        wr.addView(wifiBars, new LinearLayout.LayoutParams(dp(act, 28), dp(act, 20)));
        wifiLine = text(act, 15, TEXT, false);
        wifiLine.setPadding(dp(act, 10), 0, 0, 0);
        wr.addView(wifiLine, weight(1));
        wifiBox.addView(wr);                    // its speed warnings are pills in the header (setWarnings)
        c.addView(wifiBox);

        // Ethernet, only while a wired interface is up with no IP yet
        ethBox = new LinearLayout(act);
        ethBox.setPadding(0, dp(act, 10), 0, 0);
        ethLine = text(act, 14, TEXT, false);
        pill(act, ethLine, false);
        ethBox.addView(ethLine, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c.addView(ethBox);
    }

    void refresh(Dash.Snap s, boolean running, boolean locked, boolean p2pOn) {
        show(p2pBox, p2pOn);
        if (p2pOn) {
            setTextIfChanged(p2pSsid, s.p2pSsid != null ? s.p2pSsid : "…");
            setTextIfChanged(p2pPass, s.p2pPass != null ? s.p2pPass : "…");
            String st = s.p2pState == null ? "off" : s.p2pState;
            boolean up = running && "up".equals(st);
            boolean failed = running && (st.startsWith("failed") || st.equals("no permission") || st.equals("unsupported"));
            String status;
            int bg;
            if (!running) {
                status = "○  Not on yet. This network only exists while the bridge is running: tap Start to turn it on.";
                bg = LINE;
            } else if (up) {
                status = "●  On" + (s.p2pFreq > 0 ? " · " + Dash.band(s.p2pFreq) + " ch " + Dash.channel(s.p2pFreq) : "")
                        + " · " + (s.p2pClients == 0 ? "no devices joined yet" : s.p2pClients == 1 ? "1 device joined" : s.p2pClients + " devices joined");
                bg = 0xFF1F4A2C;
            } else if (failed) {
                status = "✕  Wi-Fi Direct couldn't start (" + st + "). " + (P2pGroup.retriesItself(st)
                        ? "Trying again by itself; check that Wi-Fi is switched on." : "Stop and Start the bridge to retry.");
                bg = WARN_RED;
            } else {
                status = "restarting".equals(st) ? "◐  Setting Wi-Fi Direct up again…"
                        : st.startsWith("in use") ? "◐  Another app is using Wi-Fi Direct. The bridge's network comes back when it's done."
                        : "◐  Starting Wi-Fi Direct…";
                bg = WARN_AMBER;
            }
            setTextIfChanged(p2pStatus, status);
            p2pStatusBg.setColor(bg);
            p2pSsid.setAlpha(up ? 1f : 0.55f);
            p2pPass.setAlpha(up ? 1f : 0.55f);
            p2pHint.setText((up ? "On the PC, join this network" : "After you tap Start, join this network on the PC")
                    + " from the Wi-Fi menu (taskbar on Windows), like any other Wi-Fi network. Once joined, the bridge shows up in Creality Scan automatically.");
            boolean steadyRunning = running && !BridgeService.switching();
            editBtn.setEnabled(!locked);
            editBtn.setAlpha(locked ? 0.4f : 1f);
            editBtn.setText(steadyRunning ? "Edit Wi-Fi Direct settings (stop the bridge first)"
                    : locked ? "Edit Wi-Fi Direct settings (one moment…)" : "Edit Wi-Fi Direct settings");
        }
        show(p2pDualBanner, p2pOn && running && s.staConnected);
        if (p2pOn && s.staConnected) {
            p2pDual.setText("⚠  " + dualWarning(s.staSsid));
            p2pDualBtn.setText("Disconnect phone from " + s.staSsid);
        }
        show(wifiBox, s.staConnected);
        if (s.staConnected) {
            wifiBars.set(s.staBars, Dash.barsColor(s.staBars));
            String rate = s.staTx > 0 && s.staRx > 0 ? "↑" + s.staTx + " ↓" + s.staRx : String.valueOf(s.staTx > 0 ? s.staTx : s.staLink);
            wifiLine.setText(s.staSsid + " · " + (s.staStd > 0 ? "Wi-Fi " + s.staStd + " · " : "") + Dash.band(s.staFreq)
                    + " ch " + Dash.channel(s.staFreq) + " · " + s.staRssi + " dBm · [" + rate + " Mbit/s link rate]");
        }
        show(ethBox, s.ethIp == null && s.ethNoIp != null);
        if (s.ethIp == null && s.ethNoIp != null) {
            ethLine.setText("⚠  Ethernet (" + s.ethNoIp + ") is plugged in but has no IP address yet. "
                    + "Check the cable goes to a router or switch with DHCP, turn Wi-Fi off for a few seconds, "
                    + "or unplug and replug the adapter.");
        }
        refreshAdvertise(s, running, locked, p2pOn);
    }

    /** Radio buttons built from the interfaces that are up (one network only); rebuilt only when the set changes. */
    private void refreshAdvertise(Dash.Snap s, boolean running, boolean locked, boolean p2pOn) {
        if (s.advertise == null || s.advertise.isEmpty()) return;
        List<String[]> opts = new ArrayList<>();
        opts.add(new String[]{"p2p", p2pOn ? advLabel("p2p", s) : "Wi-Fi Direct (phone makes its own network)"});
        if (s.wifiUsable()) opts.add(new String[]{"wifi", advLabel("wifi", s)});
        if (s.ethIp != null) opts.add(new String[]{"eth", advLabel("eth", s)});
        opts.add(new String[]{"local", advLabel("local", s)});       // needs no network: always offered
        boolean present = false;
        for (String[] o : opts) if (o[0].equals(s.advertise)) present = true;
        if (!present) opts.add(new String[]{s.advertise, advLabel(s.advertise, s)});
        boolean fb = !s.advertiseSaved.isEmpty() && !s.advertiseSaved.equals(s.advertise);
        show(advNote, fb);
        if (fb) advNote.setText("⚠  " + netWord(s.advertiseSaved, s) + " isn't connected, so the bridge will start on "
                + netWord(s.advertise, s) + ". Connect " + netWord(s.advertiseSaved, s) + " before starting to use it.");
        boolean steadyRunning = running && !BridgeService.switching();
        advTitle.setText(steadyRunning ? "Streaming server runs on (stop the bridge to change)"
                : locked ? "Streaming server runs on (one moment…)" : "Run streaming server on");
        if (locked) show(advNote, false);     // no switching while running
        StringBuilder key = new StringBuilder(s.advertise + (locked ? "|L" : "|U"));
        for (String[] o : opts) key.append('|').append(o[0]).append('=').append(o[1]);
        if (key.toString().equals(advKey)) return;
        advKey = key.toString();
        advUpdating = true;
        advGroup.removeAllViews();
        for (String[] o : opts) {
            RadioButton rb = new RadioButton(act);
            rb.setId(View.generateViewId());
            rb.setTag(o[0]);
            rb.setText(o[1]);
            rb.setTextColor(TEXT);
            rb.setEnabled(!locked);
            rb.setAlpha(locked && !o[0].equals(s.advertise) ? 0.4f : 1f);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            rb.setButtonTintList(ColorStateList.valueOf(BLUE));
            rb.setPadding(dp(act, 4), dp(act, 6), 0, dp(act, 6));
            advGroup.addView(rb);
            if (o[0].equals(s.advertise)) rb.setChecked(true);
        }
        advUpdating = false;
    }

    private void setAdvertise(String v) {
        Dash.Snap last = host.currentSnap();
        if ("p2p".equals(v) && last != null && last.staConnected && !"p2p".equals(last.advertise)) {
            String ssid = last.staSsid != null && !last.staSsid.isEmpty() ? last.staSsid : "Wi-Fi";
            AlertDialog dlg = new AlertDialog.Builder(act)
                    .setTitle("Run Wi-Fi concurrently?")
                    .setMessage(dualWarning(ssid) + "\n\nFor the best link, disconnect the phone from " + ssid + ".")
                    .setPositiveButton("Disconnect " + ssid, (d, w) -> applyAdvertise(v, this::openWifiDisconnect))
                    .setNeutralButton("Run both", (d, w) -> applyAdvertise(v, null))
                    .setNegativeButton("Cancel", (d, w) -> { advKey = ""; host.requestRefresh(); })
                    .setOnCancelListener(d -> { advKey = ""; host.requestRefresh(); })
                    .create();
            host.trackDialog(dlg);
            Widgets.showStyled(dlg);
            return;
        }
        applyAdvertise(v, null);
    }

    private void applyAdvertise(String v, Runnable afterApplied) {
        if (!"p2p".equals(v)) {
            if (host.applyAdvertiseNow(v) && afterApplied != null) afterApplied.run();
            return;
        }
        PermissionGuide perms = host.perms();
        PermissionGuide.Item need = PermissionGuide.p2pItem();      // Wi-Fi Direct can't start without it
        advKey = "";                                                // reconcile radio if permission dialog is dismissed/cancelled
        perms.ensure(need, () -> {
            if (perms.granted(need)) {
                if (host.applyAdvertiseNow(v) && afterApplied != null) afterApplied.run();
            } else {                                                   // declined: keep the previous network
                advKey = "";
                host.requestRefresh();
                Toast.makeText(act, "Wi-Fi Direct needs " + (need == PermissionGuide.NEARBY ? "Nearby devices" : "Location")
                        + " access. Network unchanged.", Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * Apps can't disconnect Wi-Fi themselves on Android 10+ (WifiManager.disconnect is a no-op), so open Settings
     * Wi-Fi page: gear next to the network, then Disconnect. Wi-Fi itself must stay on for Wi-Fi Direct.
     */
    private void openWifiDisconnect() {
        Dash.Snap last = host.currentSnap();
        String ssid = last != null && last.staSsid != null ? last.staSsid : "the Wi-Fi network";
        Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        try {
            act.startActivity(i);
            Toast.makeText(act, "Tap the gear next to " + ssid + ", then Disconnect. Keep Wi-Fi switched on.", Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            try { act.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) { }
            Toast.makeText(act, "Open Wi-Fi settings and disconnect from " + ssid + ". Keep Wi-Fi switched on.", Toast.LENGTH_LONG).show();
        }
    }

    static String dualWarning(String ssid) {
        return "The phone is also connected to " + ssid + ". Running Wi-Fi Direct and " + ssid
                + " at the same time shares the phone's radio and may reduce streaming performance.";
    }

    static String netWord(String v, Dash.Snap s) {
        switch (v) {
            case "p2p": return "Wi-Fi Direct";
            case "eth": return "Ethernet";
            case "local": return "This phone only";
            default: return s != null && s.staConnected ? s.staSsid : "Wi-Fi";
        }
    }

    static String advLabel(String v, Dash.Snap s) {
        switch (v) {
            case "p2p": return "Wi-Fi Direct" + (s != null && s.p2pSsid != null ? " (" + s.p2pSsid + ") · 192.168.49.1"
                    : BridgeService.current() == null ? " · starts with the bridge" : "");
            case "wifi": return s != null && !s.staConnected && s.lanIp != null ? "Wi-Fi / phone's hotspot · " + s.lanIp
                    : (s != null && s.staConnected ? s.staSsid : "Wi-Fi") + " (Wi-Fi)" + (s != null && s.lanIp != null ? " · " + s.lanIp : "");
            case "eth": return "Ethernet" + (s != null && s.ethName != null ? " (" + s.ethName + ")" : "") + (s != null && s.ethIp != null ? " · " + s.ethIp : "");
            case "lan": return "Wi-Fi + Ethernet";
            case "local": return "This phone only (for CrealityScan mobile app)";
            default: return "All";
        }
    }
}
