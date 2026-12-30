package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.crroar.bridge.Widgets.*;

/**
 * Mirror viewer: a thin Activity over {@link MirrorSession}. Delegates PC discovery to {@link MirrorDiscovery},
 * live bridge HUD & stats rendering to {@link MirrorBridgePanel}, scan action controls to {@link MirrorScanBar},
 * and scan/lighting/quality sheets to {@link ScanSetupDialog}.
 */
public final class MirrorActivity extends Activity implements MirrorSession.Ui {
    static final int SIGNAL_PORT = MirrorSession.SIGNAL_PORT;
    static final int BROADCAST_PORT = MirrorDiscovery.BROADCAST_PORT;
    static final String BROADCAST_MSG = MirrorDiscovery.BROADCAST_MSG;
    static final int CHIP_GREEN = MirrorBridgePanel.CHIP_GREEN, CHIP_AMBER = MirrorBridgePanel.CHIP_AMBER,
            CHIP_RED = MirrorBridgePanel.CHIP_RED;

    private static final int SIDE_DP = 250, STRIP_DP = 92, TAB_CLEAR_DP = 14;
    private static final String[] SCAN_RPC = {"scanStart", "pauseScan", "stopScan", "clearScan", "scanCreate"};

    private final Handler h = new Handler(Looper.getMainLooper());
    private MirrorSession ses;
    private SharedPreferences prefs;
    private boolean landscape, collapsed, immersive, maxBright, screenKeptOn;

    private LinearLayout top;
    private TextView statusText, subText;
    private Button fsBtn;

    private MirrorBridgePanel bridgePanel;
    private final MirrorService.BridgeRank bridgeRank = new MirrorService.BridgeRank(this);
    private ScanSetupDialog setupDialogs;
    private MirrorScanBar scanBar;
    private MirrorBridgePanel.HandleView handle;

    private final Map<String, AlertDialog> pcDialogs = new HashMap<>();
    private final List<AlertDialog> localDialogs = new ArrayList<>();
    private PopupMenu overflowMenu;
    private final ExecutorService wifiExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mirror-wifi");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean wifiSampling = new AtomicBoolean();

    private final Runnable panelTick = new Runnable() {
        @Override
        public void run() {
            bridgePanel.refreshPanel(scanBar.sOrb, MirrorActivity.this::showPowerHelp);
            sampleLink();
            updateKeepScreenOn();
            h.postDelayed(this, 1000);
        }
    };

    /** Static delegating facades preserving package-private & test contracts. */
    static int chipColor(Dash.Stream st) { return MirrorBridgePanel.chipColor(st); }
    static String listenBroadcast(int ms) { return MirrorDiscovery.listenBroadcast(ms, "", null); }
    static String listenBroadcast(int ms, String advertisePolicy) { return MirrorDiscovery.listenBroadcast(ms, advertisePolicy, null); }
    static String listenBroadcast(int ms, String advertisePolicy, boolean[] permDenied) {
        return MirrorDiscovery.listenBroadcast(ms, advertisePolicy, permDenied);
    }

    private int dp(float v) { return Widgets.dp(this, v); }
    private boolean isWideLandscape(Configuration c) { return c.orientation == Configuration.ORIENTATION_LANDSCAPE && c.screenWidthDp >= 560; }
    private boolean isExpandedLandscape() { return landscape && !collapsed; }

    private Button flat(String label, Runnable r) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        b.setTextColor(SUB);
        b.setBackgroundColor(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        if (r != null) b.setOnClickListener(v -> r.run());
        return b;
    }

    private TextView singleText(float sp, int color, boolean bold) {
        TextView t = text(this, sp, color, bold);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private void showLocalDialog(AlertDialog d) {
        if (d == null || isFinishing() || isDestroyed()) return;
        localDialogs.add(d);
        d.setOnDismissListener(x -> localDialogs.remove(d));
        Widgets.showStyled(d);
    }

    private void showPowerHelp() {
        showLocalDialog(new AlertDialog.Builder(this)
                .setTitle("Scanner power")
                .setMessage("USB-powered scanners draw more current than a phone's USB-C port can safely sustain on battery. "
                        + "Use a powered USB-C hub with PD pass-through, or for Raptor scanners supply 12 V to the scanner's DC barrel jack.")
                .setPositiveButton("OK", null)
                .create());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        MirrorService.initMirrorProcess(this);
        if (getIntent() != null) MirrorService.seedBridgeSnap(getIntent().getStringExtra("bridge_snap"));
        MirrorIpc.BridgeSnap bs = MirrorService.currentBridgeSnap();
        boolean showLocked = (getIntent() != null && getIntent().getBooleanExtra("show_when_locked", false))
                || (bs != null && bs.showWhenLocked);
        MainActivity.applyLockScreenMode(this, showLocked);
        Widgets.fitSystemBars(this);
        prefs = MirrorIpc.mirrorPrefs(this);
        collapsed = prefs.getBoolean("mirror_collapsed", false);
        immersive = prefs.getBoolean("mirror_immersive", false);
        maxBright = prefs.getBoolean("mirror_bright", false);
        ses = MirrorSession.get(this);
        ses.onOpened();

        top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(10), dp(4), dp(4), dp(4));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        statusText = singleText(15, TEXT, true);
        col.addView(statusText);
        subText = singleText(12, SUB, false);
        col.addView(subText);
        top.addView(col, weight(1));
        fsBtn = flat("⛶", this::toggleImmersive);
        fsBtn.setContentDescription("Toggle full-screen");
        top.addView(fsBtn, new LinearLayout.LayoutParams(dp(40), dp(44)));
        top.addView(flat("✕", this::closeSession), new LinearLayout.LayoutParams(dp(40), dp(44)));
        Button more = flat("⋮", null);
        more.setOnClickListener(this::showMenu);
        top.addView(more, new LinearLayout.LayoutParams(dp(40), dp(44)));

        bridgePanel = new MirrorBridgePanel(this, this::showPowerHelp);
        setupDialogs = new ScanSetupDialog(this, ses, h, this::showLocalDialog);
        scanBar = new MirrorScanBar(this, ses, setupDialogs, this::onScanButton);

        handle = new MirrorBridgePanel.HandleView(this);
        handle.setOnClickListener(v -> toggleCollapsed());
        handle.setContentDescription("Show or hide the side panel");

        applyLayout(isWideLandscape(getResources().getConfiguration()));
        applyImmersive();
        applyBrightness();
        ses.setUi(this);
        updateKeepScreenOn();
        if (ses.hasWebView() && !ses.isActive() && !ses.isConnecting() && !ses.isWaitingForWifi() && !ses.isReconnecting()) start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    private void updateKeepScreenOn() {
        boolean want = ses != null && (ses.isActive() || ses.isConnecting() || ses.isReconnecting());
        if (want == screenKeptOn) return;
        screenKeptOn = want;
        if (want) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void toggleImmersive() {
        immersive = !immersive;
        prefs.edit().putBoolean("mirror_immersive", immersive).apply();
        applyImmersive();
        if (!landscape && bridgePanel != null) bridgePanel.panelCard.setVisibility(immersive ? View.GONE : View.VISIBLE);
        ses.setLayoutFlags(landscape && collapsed, immersive);
    }

    @SuppressWarnings("deprecation")
    private void applyImmersive() {
        if (fsBtn != null) fsBtn.setTextColor(immersive ? BLUE : SUB);
        if (Build.VERSION.SDK_INT >= 28 && Build.VERSION.SDK_INT < 35) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = immersive
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            getWindow().setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController ic = getWindow().getInsetsController();
            if (ic != null) {
                if (immersive) {
                    ic.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    ic.hide(android.view.WindowInsets.Type.systemBars());
                } else {
                    ic.show(android.view.WindowInsets.Type.systemBars());
                }
            }
        } else {
            int flags = immersive
                    ? (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
                    : View.SYSTEM_UI_FLAG_VISIBLE;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    private void applyBrightness() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = maxBright ? 1.0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    private void showMenu(View anchor) {
        if (overflowMenu != null) {
            try { overflowMenu.dismiss(); } catch (Exception ignored) { }
            overflowMenu = null;
        }
        PopupMenu m = new PopupMenu(this, anchor);
        overflowMenu = m;
        m.setOnDismissListener(x -> { if (overflowMenu == m) overflowMenu = null; });
        String pm = ses.previewsSetting();
        String pmLabel = MirrorSession.PREVIEWS_OFF.equals(pm) ? "Hidden"
                : MirrorSession.PREVIEWS_LOW.equals(pm) ? "Low (5 fps)" : "Full";
        m.getMenu().add(0, 10, 0, (immersive ? "✓ " : "") + "Full-screen mode");
        m.getMenu().add(0, 11, 1, "RGB/IR previews: " + pmLabel);
        m.getMenu().add(0, 12, 2, (ses.glowEnabled() ? "✓ " : "") + "Distance edge glow");
        m.getMenu().add(0, 13, 3, (ses.hapticsEnabled() ? "✓ " : "") + "Tracking-lost vibration");
        m.getMenu().add(0, 14, 4, (maxBright ? "✓ " : "") + "Max screen brightness");
        m.getMenu().add(0, 1, 5, "Manual PC address…");
        m.getMenu().add(0, 2, 6, "Reconnect");
        m.getMenu().add(0, 15, 7, "Wi-Fi settings…");
        m.getMenu().add(0, 4, 8, "Session stats…");
        m.getMenu().add(0, 3, 9, "Close session");
        m.setOnMenuItemClickListener(it -> {
            int id = it.getItemId();
            if (id == 10) { toggleImmersive(); return true; }
            if (id == 11) {
                String next = MirrorSession.PREVIEWS_FULL.equals(pm) ? MirrorSession.PREVIEWS_LOW
                        : MirrorSession.PREVIEWS_LOW.equals(pm) ? MirrorSession.PREVIEWS_OFF : MirrorSession.PREVIEWS_FULL;
                ses.setPreviewsSetting(next);
                return true;
            }
            if (id == 12) { ses.setGlowEnabled(!ses.glowEnabled()); return true; }
            if (id == 13) { ses.setHapticsEnabled(!ses.hapticsEnabled()); return true; }
            if (id == 14) {
                maxBright = !maxBright;
                prefs.edit().putBoolean("mirror_bright", maxBright).apply();
                applyBrightness();
                return true;
            }
            if (id == 15) { MainActivity.openWifiPanel(this); return true; }
            if (id == 4) {
                showLocalDialog(new AlertDialog.Builder(this).setTitle("Session stats")
                        .setMessage(MirrorService.sessionStatsSummary()).setPositiveButton("OK", null).create());
                return true;
            }
            if (id == 1) askHost();
            else if (id == 2) {
                String hp = ses.reconnectTarget();
                if (hp == null) hp = prefs.getString("mirror_host", null);
                if (hp != null) ses.connect(hp, "reconnect");
                else askHost();
            } else closeSession();
            return true;
        });
        m.show();
    }

    private void askHost() { showLocalDialog(MirrorDiscovery.buildAskHostDialog(this, ses, prefs)); }
    private void closeSession() { ses.close(); finish(); }

    // ------------------------------------------------------------------ lifecycle & layout
    @Override
    protected void onStart() {
        super.onStart();
        BLog.log("mirror_viewer", "event", "start");
        MirrorService.clearUserClosing();
        MirrorService.ensureBridgeChannel(this);
        bridgeRank.hold();
        boolean unhalted = ses.onOpened();
        if (unhalted) applyLayout(landscape);
        ses.setVisible(this, true);
        h.removeCallbacks(panelTick);
        h.post(panelTick);
    }

    @Override protected void onResume() { super.onResume(); Widgets.onActivityResumed(); }
    @Override protected void onPause() { Widgets.onActivityPaused(); super.onPause(); }

    @Override
    protected void onStop() {
        super.onStop();
        h.removeCallbacks(panelTick);
        BLog.log("mirror_viewer", "event", "stop", "finishing", isFinishing());
        bridgeRank.release();
        ses.setVisible(this, false);
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        wifiExec.shutdownNow();
        for (AlertDialog dlg : pcDialogs.values()) {
            try { if (dlg != null && dlg.isShowing()) dlg.dismiss(); } catch (Exception ignored) { }
        }
        pcDialogs.clear();
        for (AlertDialog dlg : new ArrayList<>(localDialogs)) {
            try { if (dlg != null && dlg.isShowing()) dlg.dismiss(); } catch (Exception ignored) { }
        }
        localDialogs.clear();
        if (overflowMenu != null) {
            try { overflowMenu.dismiss(); } catch (Exception ignored) { }
            overflowMenu = null;
        }
        if (setupDialogs != null) setupDialogs.dismiss();
        bridgeRank.release();
        ses.clearUi(this);
        ses.detachWeb(this);
        if (!ses.isActive() && !ses.isConnecting() && !ses.isReconnecting() && !ses.isWaitingForWifi()) {
            MirrorService.releaseBridgeFallback();
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        boolean land = isWideLandscape(c);
        if (land != landscape) applyLayout(land);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        MirrorService.seedBridgeSnap(intent.getStringExtra("bridge_snap"));
        MirrorIpc.BridgeSnap bs = MirrorService.currentBridgeSnap();
        boolean showLocked = intent.getBooleanExtra("show_when_locked", bs != null && bs.showWhenLocked);
        MainActivity.applyLockScreenMode(this, showLocked);
        if (ses.onOpened()) applyLayout(landscape);
        String hh = intent.getStringExtra("host");
        if (hh != null && !hh.isEmpty() && !ses.isActive() && !ses.isConnecting()) ses.connect(hh, "dashboard");
    }

    private void toggleCollapsed() {
        collapsed = !collapsed;
        prefs.edit().putBoolean("mirror_collapsed", collapsed).apply();
        applyLayout(landscape);
    }

    private static void detach(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    private void applyLayout(boolean land) {
        landscape = land;
        for (View v : new View[]{top, bridgePanel.panelCard, handle, bridgePanel.statsBox}) detach(v);
        scanBar.detachAll();
        ses.detachWeb();
        int match = ViewGroup.LayoutParams.MATCH_PARENT, wrap = ViewGroup.LayoutParams.WRAP_CONTENT;
        LinearLayout root = new LinearLayout(this);
        root.setBackgroundColor(BG);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(match, wrap);
        pl.leftMargin = dp(8);
        pl.rightMargin = dp(8);
        pl.bottomMargin = dp(6);
        boolean compactPage = land && collapsed;
        if (!land) {
            subText.setSingleLine(true);
            root.setOrientation(LinearLayout.VERTICAL);
            subText.setVisibility(View.VISIBLE);
            root.addView(top);
            bridgePanel.panelCard.setVisibility(immersive ? View.GONE : View.VISIBLE);
            root.addView(bridgePanel.panelCard, pl);
            ses.attach(root, new LinearLayout.LayoutParams(match, 0, 1));
            scanBar.attachPortrait(root);
        } else if (!collapsed) {
            subText.setSingleLine(false);
            subText.setMaxLines(2);
            root.setOrientation(LinearLayout.HORIZONTAL);
            ses.attach(root, new LinearLayout.LayoutParams(0, match, 1));
            LinearLayout side = new LinearLayout(this);
            side.setOrientation(LinearLayout.VERTICAL);
            side.setPadding(dp(TAB_CLEAR_DP), 0, 0, 0);
            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.addView(top);
            bridgePanel.panelCard.setVisibility(View.VISIBLE);
            info.addView(bridgePanel.panelCard, pl);
            info.addView(bridgePanel.statsBox);
            ScrollView sv = new ScrollView(this);
            sv.setVerticalScrollBarEnabled(false);
            sv.addView(info, new FrameLayout.LayoutParams(match, wrap));
            side.addView(sv, new LinearLayout.LayoutParams(match, 0, 1));
            scanBar.attachLandscapeSide(side);
            root.addView(side, new LinearLayout.LayoutParams(dp(SIDE_DP), match));
        } else {
            root.setOrientation(LinearLayout.HORIZONTAL);
            ses.attach(root, new LinearLayout.LayoutParams(0, match, 1));
            scanBar.attachCollapsedStrip(root, STRIP_DP);
        }
        View content = root;
        if (land) {
            FrameLayout frame = new FrameLayout(this);
            frame.addView(root, new FrameLayout.LayoutParams(match, match));
            FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(dp(48), dp(150),
                    Gravity.END | Gravity.CENTER_VERTICAL);
            hl.rightMargin = dp(collapsed ? STRIP_DP : SIDE_DP) - dp(48 - TAB_CLEAR_DP);
            handle.setCollapsed(collapsed);
            frame.addView(handle, hl);
            content = frame;
        }
        ses.setLayoutFlags(compactPage, immersive);
        ses.pushDisplayPrefs();
        setContentView(content);
        scanBar.resetLayoutCache();
        bridgePanel.resetLayoutCaches();
        scanBar.refreshButtons(isExpandedLandscape());
        setupDialogs.refreshSetup();
        bridgePanel.refreshStats(isExpandedLandscape());
        bridgePanel.refreshPanel(scanBar.sOrb, this::showPowerHelp);
    }

    // ------------------------------------------------------------------ MirrorSession.Ui
    @Override public void onMirrorFpsMenu() { setupDialogs.showMirrorQuality(); }

    @Override
    public void onPcKeys() {
        scanBar.refreshButtons(isExpandedLandscape());
        setupDialogs.refreshSetup();
        scanBar.updateModeLabel(statusText);
    }

    @Override
    public void onNotification(JSONObject n) {
        int type = n.optInt("NotificationType"), content = n.optInt("ContentType");
        boolean on = n.optBoolean("IsVisible") && content != 0;
        ses.pageNote(type == 2 ? "persist" : "toast", on ? MirrorProtocol.text(this, "notification_content", content) : "",
                n.optInt("LevelType"));
    }

    @Override public void onLoading(boolean visible) { ses.pageNote("loading", visible ? "1" : "", 0); }

    @Override
    public void onDialog(JSONObject d) {
        String id = d.optString("DialogId");
        if (id.isEmpty()) return;
        AlertDialog old = pcDialogs.remove(id);
        if (old != null) try { old.dismiss(); } catch (Exception ignored) { }
        if (!d.optBoolean("IsVisible") || isFinishing() || isDestroyed() || pcDialogs.size() >= 4) return;
        String title = MirrorProtocol.format(MirrorProtocol.text(this, "dialog_title", d.optInt("TitleType")), d.optJSONArray("TitleArgs"));
        int ct = d.optInt("ContentType");
        String content = ct != 0 ? MirrorProtocol.format(MirrorProtocol.text(this, "dialog_content", ct), d.optJSONArray("ContentArgs")) : "";
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("Creality Scan")
                .setMessage(content.isEmpty() ? title : title + "\n\n" + content);
        String[] side = {"Left", "Middle", "Right"};
        int btnCount = 0;
        for (int i = 0; i < 3; i++) {
            if (!d.optBoolean("Has" + side[i] + "Button")) continue;
            btnCount++;
            int tt = d.optInt(side[i] + "ButtonTextType");
            String label = tt != 0 ? MirrorProtocol.text(this, "dialog_button_text", tt) : "OK";
            final int type = i + 1;
            android.content.DialogInterface.OnClickListener l = (x, w) -> {
                pcDialogs.remove(id);
                ses.dismissDialog(id);
                try { ses.rpc("dialog.buttonClick", new JSONObject().put("DialogId", id).put("ButtonType", type)); }
                catch (Exception ignored) { }
            };
            if (i == 0) b.setNegativeButton(label, l);
            else if (i == 1) b.setNeutralButton(label, l);
            else b.setPositiveButton(label, l);
        }
        if (btnCount == 0) {
            b.setCancelable(true);
            b.setNegativeButton("Hide", (x, w) -> { pcDialogs.remove(id); ses.dismissDialog(id); });
        } else {
            b.setCancelable(false);
        }
        AlertDialog dlg = b.create();
        if (btnCount == 0) {
            dlg.setOnDismissListener(x -> { if (pcDialogs.get(id) == dlg) { pcDialogs.remove(id); ses.dismissDialog(id); } });
        }
        pcDialogs.put(id, dlg);
        Widgets.showStyled(dlg);
    }

    @Override
    public void onSessionReset() {
        for (AlertDialog dlg : pcDialogs.values()) {
            try { dlg.dismiss(); } catch (Exception ignored) { }
        }
        pcDialogs.clear();
        setupDialogs.resetSession();
        onButtons(null, false, false, false);
        setScanLabel("");
        onScanStats(new JSONArray(), "");
    }

    @Override public void onWebViewNeeded() { if (!isFinishing() && !isDestroyed()) applyLayout(landscape); }

    @Override
    public void onStatus(String title, String sub) {
        if (ses.decoding) return;
        statusText.setText(title);
        if (sub != null) subText.setText(sub);
    }

    @Override
    public void onStats(String title, String line, boolean decoding) {
        String extra = "";
        if (title != null && title.startsWith("Connected · ")) {
            extra = title.substring("Connected · ".length()) + " · ";
            String decorated = scanBar.decoratedScanLabel();
            title = decorated.isEmpty() ? "Connected" : decorated;
        }
        if (title != null) statusText.setText(title);
        if (line != null) {
            if (landscape) {
                int a = line.indexOf(" · "), z = line.lastIndexOf(" · ");
                String ip = a > 0 ? line.substring(0, a) : line, rate = z > 0 ? line.substring(z + 3) : "";
                String ex = extra.endsWith(" · ") ? extra.substring(0, extra.length() - 3) : extra;
                subText.setText(ip + "\n" + (ex.isEmpty() ? rate : ex + (rate.isEmpty() ? "" : " · " + rate)));
            } else subText.setText(extra + line);
        }
    }

    @Override public void onScanStats(JSONArray stats, String dev) { bridgePanel.setScanStats(stats, isExpandedLandscape()); }

    @Override
    public void onButtons(JSONObject b, boolean known, boolean resume, boolean pcDriven) {
        scanBar.onButtons(b, known, resume, pcDriven, isExpandedLandscape());
    }

    @Override public void onScanLabel(String s) { setScanLabel(s); }
    void setScanLabel(String s) { scanBar.setScanLabel(s, statusText); }

    // ------------------------------------------------------------------ link sampling & PC discovery
    private void sampleLink() {
        Dash.Snap s = MirrorService.bridgeDashSnap();
        if (s != null) { applyLinkSnap(s, s.advertise); return; }
        if (wifiSampling.compareAndSet(false, true)) {
            final android.content.Context app = getApplicationContext();
            try {
                wifiExec.execute(() -> {
                    Dash.Snap off = new Dash.Snap();
                    try { Dash.sampleWifi(app, off); } finally { wifiSampling.set(false); }
                    h.post(() -> { if (!isFinishing() && !isDestroyed()) applyLinkSnap(off, ""); });
                });
            } catch (RejectedExecutionException e) {
                wifiSampling.set(false);
            }
        }
    }

    private void applyLinkSnap(Dash.Snap s, String net) {
        List<String[]> cells = "local".equals(net) ? new ArrayList<>() : Dash.linkStats(s, net);
        if (bridgePanel.setLinkCells(cells, isExpandedLandscape())) ses.pageLink(cells);
    }

    private void onScanButton(int i) {
        if (i == 4 && setupDialogs.previewing()) { setupDialogs.showNewScan(true); return; }
        if (i == 4 && setupDialogs.canSetUpScan()) { setupDialogs.showNewScan(false); return; }
        if (i == 5) { setupDialogs.showControls(); return; }
        ses.rpc(SCAN_RPC[i]);
    }

    private void start() {
        String extra = getIntent().getStringExtra("host");
        if (extra != null && !extra.isEmpty()) { ses.connect(extra, "intent"); return; }
        MirrorDiscovery.findPcAsync(this, prefs, h, new MirrorDiscovery.Callback() {
            @Override public boolean isCancelled() {
                return isFinishing() || isDestroyed() || ses.isActive() || ses.isConnecting()
                        || ses.isWaitingForWifi() || ses.isReconnecting();
            }
            @Override public void onLooking() {
                onStatus("Looking for Creality Scan…", "Listening for its broadcast on UDP " + BROADCAST_PORT);
            }
            @Override public void onFound(String host, String source) { ses.connect(host, source); }
            @Override public void onPermDenied() {
                onStatus("Local network access blocked", "Allow Local network / Network permission for CR-ROAR in Android Settings, then tap ⋮ → Reconnect.");
            }
            @Override public void onNotFound() {
                onStatus("PC not found", "Press \"Mobile connection\" in Creality Scan, or enter the PC's IP (⋮).");
                askHost();
            }
        });
    }
}
