package com.crroar.bridge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import static com.crroar.bridge.Widgets.*;

/**
 * Dashboard header card: status orb, hero text, Wi-Fi Direct client chip, Start/Stop button with
 * transition spinner, scanner/power lines, Mirror launch button, auto-mirror & keep-awake toggles,
 * and clickable warning pills.
 */
final class DashboardHeader {
    interface Host {
        Activity activity();
        Handler handler();
        Dash.Snap currentSnap();
        PermissionGuide perms();
        void onOpenMirror(String host);
        void onStartBridgeTap();
        void onKeepAwakeChanged(boolean on);
        void requestRefresh();
    }

    private final Host host;
    private final Activity act;
    private final Handler h;

    private OrbView orb;
    private TextView heroText, heroSub, scanLine, powerLine, clientChip;
    private GradientDrawable clientChipBg, startStopBg;
    private LinearLayout warnBox;
    private String warnKey = "";
    private Button mirrorBtn;
    private Switch autoSwitch;
    private String mirrorHost;

    // Start/Stop transition state
    private LinearLayout startStop;
    private TextView ssText;
    private ProgressBar ssSpin;
    private boolean ssWant;              // what the last tap asked for (true = running)
    private int ssSentAt = -1;           // BridgeService.commands when tapped; -1 = nothing in flight
    private long ssPendingUntil;         // bound on waiting for the service to pick the tap up
    private final Runnable ssPoll = new Runnable() {
        @Override
        public void run() {
            if (ssBusy()) {
                renderStartStop();
                h.postDelayed(this, 150);
            } else {
                host.requestRefresh();
            }
        }
    };

    DashboardHeader(Host host) {
        this.host = host;
        this.act = host.activity();
        this.h = host.handler();
    }

    private int dp(float v) { return Widgets.dp(act, v); }

    void attachTo(LinearLayout root, boolean keepAwakeInitial) {
        LinearLayout c = card(act, root, null);
        LinearLayout row = new LinearLayout(act);
        row.setGravity(Gravity.CENTER_VERTICAL);
        orb = new OrbView(act);
        row.addView(orb, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(10), 0, dp(8), 0);
        heroText = text(act, 18, TEXT, true);
        col.addView(heroText);
        heroSub = text(act, 13, SUB, false);
        col.addView(heroSub);
        clientChip = text(act, 14, TEXT, true);
        clientChip.setPadding(dp(10), dp(4), dp(10), dp(4));
        clientChipBg = roundRect(LINE, dp(12));
        clientChip.setBackground(clientChipBg);
        clientChip.setVisibility(View.GONE);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cl.topMargin = dp(6);
        col.addView(clientChip, cl);
        row.addView(col, weight(1));
        c.addView(row);

        buildStartStop(c);

        scanLine = text(act, 13, TEXT, false);
        scanLine.setPadding(0, dp(8), 0, 0);
        c.addView(scanLine);
        powerLine = text(act, 13, SUB, false);
        c.addView(powerLine);

        mirrorBtn = button(act, "Mirror Creality Scan on this phone");
        mirrorBtn.setOnClickListener(v -> host.onOpenMirror(mirrorHost));
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.topMargin = dp(8);
        c.addView(mirrorBtn, ml);

        autoSwitch = new Switch(act);
        autoSwitch.setText("Auto-start screen mirroring when “Mobile connection” is opened in Creality Scan\n"
                + "Creality Scan mirrors to one phone at a time. Turn off if you want to mirror from the CrealityScan mobile app.");
        autoSwitch.setTextColor(SUB);
        autoSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        autoSwitch.setChecked(MirrorClient.autoEnabled(act));
        autoSwitch.setOnCheckedChangeListener((v, on) -> MirrorClient.setAutoEnabled(act, on));
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.topMargin = dp(4);
        c.addView(autoSwitch, al);

        Switch awakeSwitch = new Switch(act);
        awakeSwitch.setText("Keep screen on while the bridge is running\n"
                + "Stops the phone sleeping and auto-locking while CR-ROAR is on screen. The power button still locks it.");
        awakeSwitch.setTextColor(SUB);
        awakeSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        awakeSwitch.setChecked(keepAwakeInitial);
        awakeSwitch.setOnCheckedChangeListener((v, on) -> host.onKeepAwakeChanged(on));
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kl.topMargin = dp(8);
        c.addView(awakeSwitch, kl);

        warnBox = new LinearLayout(act);
        warnBox.setOrientation(LinearLayout.VERTICAL);
        warnBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wl.topMargin = dp(4);
        c.addView(warnBox, wl);
    }

    void setAutoMirrorChecked(boolean on) {
        if (autoSwitch != null) autoSwitch.setChecked(on);
    }

    void onResume() {
        if (ssBusy()) h.post(ssPoll);
    }

    void onPause() {
        h.removeCallbacks(ssPoll);
    }

    void clearPendingStart() {
        ssSentAt = -1;
        renderStartStop();
    }

    void ssPending(boolean want) {
        ssWant = want;
        ssSentAt = BridgeService.commands;
        ssPendingUntil = SystemClock.uptimeMillis() + 5000;
        renderStartStop();
        host.requestRefresh();
        h.removeCallbacks(ssPoll);
        h.postDelayed(ssPoll, 150);
    }

    boolean ssBusy() {
        if (BridgeService.switching()) return true;
        if (ssSentAt < 0) return false;
        if (BridgeService.commands != ssSentAt || SystemClock.uptimeMillis() > ssPendingUntil) {
            ssSentAt = -1;
            return false;
        }
        return true;
    }

    private void buildStartStop(LinearLayout c) {
        startStop = new LinearLayout(act);
        startStop.setGravity(Gravity.CENTER);
        startStop.setMinimumHeight(dp(52));
        startStop.setPadding(dp(14), dp(6), dp(14), dp(6));
        startStop.setClickable(true);
        startStop.setFocusable(true);
        ssSpin = new ProgressBar(act, null, android.R.attr.progressBarStyleSmall);
        ssSpin.setIndeterminate(true);
        ssSpin.setIndeterminateTintList(ColorStateList.valueOf(TEXT));
        ssSpin.setVisibility(View.GONE);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(20), dp(20));
        sl.rightMargin = dp(10);
        startStop.addView(ssSpin, sl);
        ssText = text(act, 17, TEXT, true);
        startStop.addView(ssText);
        startStopBg = roundRect(LINE, dp(12));
        startStop.setBackground(startStopBg);
        startStop.setOnClickListener(v -> {
            if (ssBusy()) return;
            if (BridgeService.current() == null && MainActivity.usb2Block(host.currentSnap())) return;
            if (BridgeService.current() != null) {
                ssPending(false);
                act.startService(new Intent(act, BridgeService.class).setAction(BridgeService.ACTION_STOP));
            } else {
                host.onStartBridgeTap();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.addView(startStop, lp);
        renderStartStop();
    }

    void renderStartStop() {
        boolean running = BridgeService.current() != null;
        boolean busy = ssBusy();
        boolean usb2 = !running && !busy && MainActivity.usb2Block(host.currentSnap());
        String label;
        int bg;
        if (usb2) {
            label = "Can't start: scanner is on USB 2";
            bg = WARN_AMBER;
        } else if (busy) {
            boolean stoppingNow = BridgeService.stopping || (!BridgeService.starting && !ssWant);
            label = stoppingNow ? "Stopping…" : "Starting…";
            bg = LINE;
        } else if (running) {
            label = "Stop bridge";
            bg = WARN_RED;
        } else {
            label = "Start bridge";
            bg = 0xFF1D4A2A;
        }
        setTextIfChanged(ssText, label);
        ssText.setTextColor(usb2 ? AMBER : TEXT);
        ssSpin.setVisibility(busy ? View.VISIBLE : View.GONE);
        startStop.setEnabled(!busy && !usb2);
        startStop.setAlpha(busy ? 0.75f : 1f);
        startStopBg.setColor(bg);
        startStop.setContentDescription(label);
    }

    void refresh(Dash.Snap s, boolean running, boolean p2pOn, String broadcastHost) {
        orb.set(heroColor(running ? s.hero : Dash.OFF), running && s.hero == Dash.STREAMING);
        heroText.setText(running ? s.heroText : "Bridge off");
        String sub = running ? s.heroSub : "Tap Start to advertise the scanner";
        heroSub.setText(sub);
        show(heroSub, sub != null && !sub.isEmpty());
        renderStartStop();

        boolean hdr = p2pOn && running && "p2p".equals(s.advertise);
        show(clientChip, hdr);
        if (hdr) setClientChip(s);

        MirrorIpc.MirrorStatusSnap ms = MirrorClient.statusSnap();
        if (ms.active) {
            mirrorHost = null;
            mirrorBtn.setText("Mirror · connected, tap to view");
            mirrorBtn.setAlpha(1f);
        } else if (ms.waitingForWifi) {
            mirrorHost = null;
            mirrorBtn.setText("Mirror · waiting for Wi-Fi (auto-reconnects)");
            mirrorBtn.setAlpha(0.85f);
        } else if (ms.connecting || ms.reconnecting) {
            mirrorHost = null;
            mirrorBtn.setText("Mirror · reconnecting…");
            mirrorBtn.setAlpha(1f);
        } else if (broadcastHost != null) {
            mirrorHost = broadcastHost;
            mirrorBtn.setText("Mirror Creality Scan on this phone");
            mirrorBtn.setAlpha(1f);
        } else {
            mirrorHost = null;
            mirrorBtn.setText("Mirror · waiting: press \"Mobile connection\" in Creality Scan");
            mirrorBtn.setAlpha(0.45f);
        }
        mirrorBtn.setEnabled(true);

        scanLine.setText(MainActivity.scannerLine(s, running));
        scanLine.setOnClickListener(null);
        scanLine.setClickable(false);
        boolean details = s.scanner || (!running && s.plugProbed);
        scanLine.setTextColor(details && !s.usbSuper ? AMBER : details || s.plugged ? TEXT : SUB);
        powerLine.setText(s.battery >= 0 ? "Battery " + s.battery + "% · "
                + (s.powered ? s.powerSource : (s.externalPower ? "on battery · scanner 12V powered" : "on battery")) : "");

        PermissionGuide perms = host.perms();
        List<String[]> warns = new ArrayList<>();
        boolean askable = !perms.dialogShowing();
        if (askable && !perms.granted(PermissionGuide.CAMERA) && (perms.seen(PermissionGuide.CAMERA) || running))
            warns.add(new String[]{"Camera permission is off, so CR-ROAR can't open the scanner (it's a USB camera). Tap to fix.", "red", "perm:camera"});
        if (askable && !"local".equals(s.advertise)
                && PermissionGuide.applies(PermissionGuide.LOCAL_NETWORK)
                && !perms.granted(PermissionGuide.LOCAL_NETWORK))
            warns.add(new String[]{"Local network permission is off (Android 17): Creality Scan on your PC cannot reach the bridge. Tap to fix.", "red", "perm:local_network"});
        if (askable && running && perms.seen(PermissionGuide.NOTIFY) && !perms.granted(PermissionGuide.NOTIFY))
            warns.add(new String[]{"Notifications are off: the bridge's status and Stop button are hidden. Tap to fix.", "amber", "perm:notify"});
        if (running && Dash.heatWarning(s.thermal) != null)
            warns.add(new String[]{Dash.heatWarning(s.thermal) + ".", s.thermal >= 4 ? "red" : "amber"});
        if (running && "wifi".equals(s.advertise) && !s.wifiUsable())
            warns.add(new String[]{"Wi-Fi is disconnected — bridge and mirror will reconnect automatically once Wi-Fi is back on.", "red", "wifi_panel"});
        if (running && s.brownOut) warns.add(new String[]{"Scanner lost power while the phone was on battery: use a powered USB-C hub or 12V supply.", "red"});
        else if (running && !s.powered && !s.externalPower && s.battery >= 0) warns.add(new String[]{"No external power: scanner may disconnect. Use a powered hub.", "red"});
        if (s.scanner && s.modelStatus != null && !"verified".equals(s.modelStatus))
            warns.add(new String[]{s.modelName + " support is " + s.modelStatus + " (not tested with this bridge): streams may be wrong. You can try another profile under Experimental or Export log for scanner diagnostics.", "amber"});
        if (s.modelOverride != null && !s.modelOverride.isEmpty())
            warns.add(new String[]{"Scanner profile override active: " + s.modelOverrideName + " (" + s.modelOverride + "). Reset to Auto under Experimental when not needed.", "amber"});
        for (String[] w : Dash.staWarnings(s)) if (w[1].equals(s.advertise))
            warns.add(new String[]{w[0], "amber"});
        setWarnings(warns);
    }

    private void setClientChip(Dash.Snap s) {
        int n = s.p2pClients;
        String ips = s.p2pIps.isEmpty() ? "" : " (" + TextUtils.join(", ", s.p2pIps) + ")";
        String label = n == 0 ? "No device connected to Wi-Fi Direct"
                : n + (n == 1 ? " device" : " devices") + " connected to Wi-Fi Direct" + ips;
        int color = n == 0 ? RED : GREEN;
        setTextIfChanged(clientChip, "●  " + label);
        clientChip.setTextColor(color);
        if (clientChipBg != null) clientChipBg.setColor((color & 0x00FFFFFF) | 0x33000000);
    }

    private void setWarnings(List<String[]> warns) {
        StringBuilder key = new StringBuilder();
        for (String[] w : warns) key.append(w[1]).append(':').append(w[0]).append('\n');
        if (key.toString().equals(warnKey)) return;
        warnKey = key.toString();
        warnBox.removeAllViews();
        for (String[] w : warns) {
            boolean red = "red".equals(w[1]);
            TextView t = text(act, 14, TEXT, red);
            String body = (red ? "" : "⚠  ") + w[0];
            String link = w.length >= 3 && "wifi_panel".equals(w[2]) ? "Turn on Wi-Fi ›" : null;
            t.setText(link != null ? withLink(body, link, true) : body);
            pill(act, t, red);
            if (w.length > 2) {
                final String action = w[2];
                t.setOnClickListener(v -> warnAction(action));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            warnBox.addView(t, lp);
        }
        show(warnBox, !warns.isEmpty());
    }

    private void warnAction(String action) {
        PermissionGuide perms = host.perms();
        Runnable again = () -> h.postDelayed(host::requestRefresh, 200);
        if ("perm:camera".equals(action)) perms.ensure(PermissionGuide.CAMERA, again);
        else if ("perm:local_network".equals(action)) perms.ensure(PermissionGuide.LOCAL_NETWORK, again);
        else if ("perm:notify".equals(action)) perms.ensure(PermissionGuide.NOTIFY, again);
        else if ("wifi_panel".equals(action)) MainActivity.openWifiPanel(act);
    }

    private static CharSequence withLink(String text, String label, boolean onPill) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text).append("  ");
        int st = sb.length();
        sb.append(label);
        if (onPill) {
            sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), 0);
            sb.setSpan(new UnderlineSpan(), st, sb.length(), 0);
        } else {
            sb.setSpan(new ForegroundColorSpan(BLUE), st, sb.length(), 0);
        }
        return sb;
    }
}
