package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.crroar.bridge.Widgets.*;

/**
 * Status dashboard Activity and USB_DEVICE_ATTACHED entry point. Orchestrates {@link DashboardHeader},
 * {@link StreamsCard}, {@link SessionStatsCard}, {@link NetworkCard}, and {@link CompatDialogs} over
 * live {@link BridgeService} or background idle snapshots.
 */
public final class MainActivity extends Activity {
    static final int WARN_RED = Widgets.WARN_RED, WARN_AMBER = Widgets.WARN_AMBER;
    static final String PREF_KEEP_AWAKE = "keep_screen_on";
    static final String STOCK_NOTE = CompatDialogs.STOCK_NOTE;
    static final String BOOST_NOTE = CompatDialogs.BOOST_NOTE;
    static final String MAX_LINK = CompatDialogs.MAX_LINK;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            h.postDelayed(this, 1000);
        }
    };

    private PermissionGuide perms;
    private final List<AlertDialog> localDialogs = new ArrayList<>();
    private boolean resumed, keptAwake, startPending;
    private final MirrorWatch uiWatch = new MirrorWatch(false, this::acceptsUiMirrorBroadcast,
            ip -> MirrorClient.onBroadcast(MainActivity.this, ip, false, null));

    // modular dashboard sections
    private DashboardHeader header;
    private StreamsCard streamsCard;
    private SessionStatsCard sessionCard;
    private NetworkCard networkCard;
    private CompatDialogs compat;
    private final Object p2pLock = new Object();
    private volatile P2pGroup offlineP2p;      // Wi-Fi Direct name/password while the bridge is stopped

    // events + log
    private LinearLayout eventsBox;
    private TextView eventsHeader, logView;
    private boolean eventsOpen = true, logOpen;
    private String eventsKey = "";
    private long lastLogSeq = -1;

    private volatile Dash.Snap last;
    private volatile String pendingAdvertise;
    private final AtomicInteger pendingSaves = new AtomicInteger();
    private final AtomicInteger saveGen = new AtomicInteger();
    private final ExecutorService idleSampler = singleSafeExec("ui-idle-sample");
    private final ExecutorService saveExec = singleSafeExec("ui-save");
    private final AtomicBoolean idleSampling = new AtomicBoolean();
    private volatile Dash.Snap idleSnap;

    private boolean acceptsUiMirrorBroadcast(java.net.InetAddress peer) {
        Dash.Snap s = last != null ? last : idleSnap;
        if (s == null || s.advertise == null || s.advertise.isEmpty()) return false;
        return Bridge.acceptsMirrorBroadcastForPolicy(s.advertise, peer);
    }

    private static ExecutorService singleSafeExec(String name) {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                }) {
            @Override
            public void execute(Runnable task) {
                super.execute(() -> {
                    try {
                        task.run();
                    } catch (RuntimeException e) {
                        BLog.log("ui_task_failed", "err", String.valueOf(e));
                    }
                });
            }
        };
    }

    private int dp(float v) { return Widgets.dp(this, v); }

    private void copy(String what, String value) {
        if (value == null) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        ClipData clip = ClipData.newPlainText(what, value);
        if (Build.VERSION.SDK_INT >= 24 && "Password".equals(what)) {
            android.os.PersistableBundle extras = new android.os.PersistableBundle();
            String key = Build.VERSION.SDK_INT >= 33
                    ? android.content.ClipDescription.EXTRA_IS_SENSITIVE
                    : "android.content.extra.IS_SENSITIVE";
            extras.putBoolean(key, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, what + " copied", Toast.LENGTH_SHORT).show();
    }

    static void applyLockScreenMode(Activity a) {
        if (Build.VERSION.SDK_INT < 27) return;
        applyLockScreenMode(a, a.getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("show_when_locked", false));
    }

    static void applyLockScreenMode(Activity a, boolean on) {
        if (Build.VERSION.SDK_INT < 27) return;
        a.setShowWhenLocked(on);
        a.setTurnScreenOn(on);
    }

    /** Opens Android's quick Internet/Wi-Fi panel (or Wi-Fi settings) so the user can flip Wi-Fi back on in one tap. */
    static void openWifiPanel(Context ctx) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ctx.startActivity(new Intent(android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY));
                return;
            } catch (Exception ignored) { }
        }
        try {
            ctx.startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
        } catch (Exception ignored) { }
    }

    private static boolean strictModeOn;

    private static void enableStrictMode() {
        if (!BuildConfig.DEBUG || strictModeOn) return;
        strictModeOn = true;
        android.os.StrictMode.setThreadPolicy(new android.os.StrictMode.ThreadPolicy.Builder()
                .detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls()
                .penaltyLog().build());
        android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects().detectLeakedRegistrationObjects().detectActivityLeaks()
                .penaltyLog().build());
    }

    @Override
    protected void onCreate(Bundle b) {
        enableStrictMode();
        super.onCreate(b);
        CrashRecord.install(this);
        BLog.init(this);
        if (b == null && !isTaskRoot() && getIntent() != null
                && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(getIntent().getAction())) {
            Bridge running = BridgeService.current();
            if (running != null) {
                BLog.log("activity_usb_attached_in_task", "action", "rescan_and_finish");
                new Thread(running::scanUsb, "usb-rescan").start();
                finish();
                return;
            }
        }
        if (b == null) BLog.log("app_version", "name", AppVersion.NAME, "code", AppVersion.CODE,
                "channel", AppVersion.CHANNEL, "commit", AppVersion.COMMIT, "debug", BuildConfig.DEBUG);
        perms = new PermissionGuide(this);
        if (BuildConfig.DEBUG && getIntent() != null && getIntent().hasExtra("show_when_locked"))
            getSharedPreferences("bridge", MODE_PRIVATE).edit()
                    .putBoolean("show_when_locked", getIntent().getBooleanExtra("show_when_locked", false)).apply();
        applyLockScreenMode(this);
        Widgets.fitSystemBars(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(8), dp(12), dp(24));
        scroll.addView(root);

        header = new DashboardHeader(new DashboardHeader.Host() {
            @Override public Activity activity() { return MainActivity.this; }
            @Override public Handler handler() { return h; }
            @Override public Dash.Snap currentSnap() { return last; }
            @Override public PermissionGuide perms() { return perms; }
            @Override public void onOpenMirror(String host) { openMirror(host); }
            @Override public void onStartBridgeTap() { startBridgeWithPermissions(); }
            @Override public void onKeepAwakeChanged(boolean on) {
                getSharedPreferences("bridge", MODE_PRIVATE).edit().putBoolean(PREF_KEEP_AWAKE, on).apply();
                applyKeepAwake(BridgeService.current() != null);
            }
            @Override public void requestRefresh() { refresh(); }
        });
        header.attachTo(root, keepAwakePref());

        streamsCard = new StreamsCard(this);
        streamsCard.attachTo(root);

        sessionCard = new SessionStatsCard(this);
        sessionCard.attachTo(root);

        compat = new CompatDialogs(new CompatDialogs.Host() {
            @Override public Activity activity() { return MainActivity.this; }
            @Override public Handler handler() { return h; }
            @Override public ExecutorService idleSampler() { return idleSampler; }
            @Override public ExecutorService saveExec() { return saveExec; }
            @Override public AtomicInteger pendingSaves() { return pendingSaves; }
            @Override public void noteSaveStarted() { saveGen.incrementAndGet(); }
            @Override public boolean isBridgeBusyOrRunning() { return bridgeBusyOrRunning(); }
            @Override public boolean isBridgeRunningSteady() { return bridgeRunningSteady(); }
            @Override public P2pGroup p2pAccess() { return MainActivity.this.p2pAccess(); }
            @Override public void putStreamMapOffline(String key, Object value) { MainActivity.this.putStreamMapOffline(key, value); }
            @Override public void trackDialog(AlertDialog d) { MainActivity.this.trackDialog(d); }
            @Override public void trackDialog(AlertDialog d, Runnable onDismiss) { MainActivity.this.trackDialog(d, onDismiss); }
            @Override public void requestRefresh() { refresh(); }
        });

        networkCard = new NetworkCard(new NetworkCard.Host() {
            @Override public Activity activity() { return MainActivity.this; }
            @Override public Dash.Snap currentSnap() { return last; }
            @Override public PermissionGuide perms() { return perms; }
            @Override public boolean applyAdvertiseNow(String v) { return MainActivity.this.applyAdvertiseNow(v); }
            @Override public void openP2pEditor() { compat.openP2pEditor(); }
            @Override public void copy(String what, String value) { MainActivity.this.copy(what, value); }
            @Override public void trackDialog(AlertDialog d) { MainActivity.this.trackDialog(d); }
            @Override public void requestRefresh() { refresh(); }
        });
        networkCard.attachTo(root);
        compat.attachExperimentalCard(root);

        buildEvents(root);
        buildFooter(root);
        setContentView(scroll);

        if (b == null) {
            perms.firstRun(() -> {
                if (isFinishing() || isDestroyed()) return;
                WhatsNew.showAfterUpdate(this, this::trackDialog);
            });
            handleIntent(getIntent());
        }
    }

    private boolean keepAwakePref() {
        return getSharedPreferences("bridge", MODE_PRIVATE).getBoolean(PREF_KEEP_AWAKE, true);
    }

    private void applyKeepAwake(boolean running) {
        boolean on = running && keepAwakePref();
        if (on == keptAwake) return;
        keptAwake = on;
        if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        BLog.log("keep_screen_on", "on", on);
    }

    private void buildEvents(LinearLayout root) {
        LinearLayout c = card(this, root, null);
        eventsHeader = text(this, 13, SUB, true);
        eventsHeader.setLetterSpacing(0.08f);
        eventsHeader.setGravity(Gravity.CENTER_VERTICAL);
        eventsHeader.setMinHeight(dp(48));
        eventsHeader.setMinimumHeight(dp(48));
        eventsHeader.setOnClickListener(v -> { eventsOpen = !eventsOpen; refresh(); });
        c.addView(eventsHeader);
        eventsBox = new LinearLayout(this);
        eventsBox.setOrientation(LinearLayout.VERTICAL);
        eventsBox.setPadding(0, dp(2), 0, 0);
        c.addView(eventsBox);
        TextView logHeader = text(this, 13, SUB, true);
        logHeader.setText("RAW LOG ▸");
        logHeader.setLetterSpacing(0.08f);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        logHeader.setMinHeight(dp(48));
        logHeader.setMinimumHeight(dp(48));
        setExpandedState(logHeader, false);
        logView = text(this, 10, SUB, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setVisibility(View.GONE);
        logHeader.setOnClickListener(v -> {
            logOpen = !logOpen;
            logHeader.setText(logOpen ? "RAW LOG ▾" : "RAW LOG ▸");
            setExpandedState(logHeader, logOpen);
            logView.setVisibility(logOpen ? View.VISIBLE : View.GONE);
            if (logOpen) lastLogSeq = -1;
            refresh();
        });
        TextView copyLog = text(this, 13, BLUE, false);
        copyLog.setText("Export log");
        copyLog.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        copyLog.setMinHeight(dp(48));
        copyLog.setMinimumHeight(dp(48));
        copyLog.setPadding(dp(14), dp(8), dp(4), dp(8));
        copyLog.setOnClickListener(v -> LogFiles.share(this));
        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        logRow.setGravity(Gravity.CENTER_VERTICAL);
        logRow.addView(logHeader, weight(1));
        logRow.addView(copyLog);
        c.addView(logRow);
        c.addView(logView);
    }

    private void buildFooter(LinearLayout root) {
        TextView v = text(this, 12, SUB, false);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(AppVersion.display() + "  ·  ");
        int st = sb.length();
        sb.append("What's new");
        sb.setSpan(new android.text.style.ForegroundColorSpan(Widgets.BLUE), st, sb.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        v.setText(sb);
        v.setMinHeight(dp(48));
        v.setMinimumHeight(dp(48));
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(10), 0, dp(4));
        v.setOnClickListener(x -> WhatsNew.showAll(this, this::trackDialog));
        v.setOnLongClickListener(x -> { copy("Version info", AppVersion.bugReportLine()); return true; });
        root.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView credit = text(this, 12, SUB, false);
        credit.setText("CR-ROAR · Remote Orbbec Android Relay\nBased on CR-BYOB by NickLD · MIT License");
        credit.setGravity(Gravity.CENTER_HORIZONTAL);
        credit.setPadding(0, dp(4), 0, dp(12));
        root.addView(credit, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    // ------------------------------------------------------------------ config saves & service control
    private P2pGroup p2pAccess() {
        Bridge b = BridgeService.current();
        if (b != null) return b.p2p;
        synchronized (p2pLock) {
            if (offlineP2p == null) offlineP2p = new P2pGroup(this);
            return offlineP2p;
        }
    }

    private boolean bridgeBusyOrRunning() {
        return BridgeService.current() != null || BridgeService.switching() || (header != null && header.ssBusy());
    }

    private boolean bridgeRunningSteady() {
        return BridgeService.current() != null && !BridgeService.switching() && (header == null || !header.ssBusy());
    }

    /** Why a setting can't be changed right now. what: "change the network". */
    static String lockedNote(boolean running, String what) {
        return running ? "Stop the bridge to " + what : "The bridge is still starting or stopping. Try again in a moment.";
    }

    private void putStreamMapOffline(String key, Object value) {
        putStreamMapOffline(key, value, null, null);
    }

    private void putStreamMapOffline(String key, Object value, Runnable onSaved, Runnable onError) {
        saveGen.incrementAndGet();
        pendingSaves.incrementAndGet();
        try {
            saveExec.execute(() -> {
                try {
                    Bridge.mergeStreamMap(getFilesDir(), key, value);
                    if (onSaved != null) onSaved.run();
                    h.post(() -> { if (!isFinishing() && !isDestroyed()) refresh(); });
                } catch (Exception e) {
                    if (onError != null) onError.run();
                    h.post(() -> {
                        if (!isFinishing() && !isDestroyed())
                            Toast.makeText(this, "Could not save: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    });
                } finally {
                    pendingSaves.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException ignored) {
            pendingSaves.decrementAndGet();
            if (onError != null) onError.run();
        }
    }

    private void afterSaves(Runnable then) {
        if (pendingSaves.get() == 0) {
            if (!isFinishing() && !isDestroyed()) then.run();
            return;
        }
        final boolean[] done = {false};
        final Runnable[] onceRef = new Runnable[1];
        Runnable once = () -> {
            if (done[0]) return;
            done[0] = true;
            h.removeCallbacks(onceRef[0]);
            if (!isFinishing() && !isDestroyed()) then.run();
        };
        onceRef[0] = once;
        try {
            saveExec.execute(() -> h.post(once));
        } catch (RejectedExecutionException ignored) {
            return;
        }
        h.postDelayed(once, 2000);
    }

    private void trackDialog(AlertDialog d) {
        trackDialog(d, null);
    }

    private void trackDialog(AlertDialog d, Runnable onDismiss) {
        if (d == null) return;
        localDialogs.add(d);
        d.setOnDismissListener(x -> {
            localDialogs.remove(d);
            if (onDismiss != null) onDismiss.run();
        });
    }

    private boolean applyAdvertiseNow(String v) {
        if (bridgeBusyOrRunning()) {
            Toast.makeText(this, lockedNote(bridgeRunningSteady(), "change the network"), Toast.LENGTH_SHORT).show();
            networkCard.resetAdvKey();
            refresh();
            return false;
        }
        pendingAdvertise = v;
        final boolean wantP2p = "p2p".equals(v);
        putStreamMapOffline("advertise", v,
                () -> getSharedPreferences("bridge", MODE_PRIVATE).edit().putBoolean("p2p", wantP2p).apply(),
                () -> {
                    if (v.equals(pendingAdvertise)) pendingAdvertise = null;
                    h.post(() -> { if (!isFinishing() && !isDestroyed()) { networkCard.resetAdvKey(); refresh(); } });
                });
        networkCard.resetAdvKey();
        h.postDelayed(this::refresh, 100);
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (BuildConfig.DEBUG && intent != null && intent.hasExtra("show_when_locked")) {
            getSharedPreferences("bridge", MODE_PRIVATE).edit()
                    .putBoolean("show_when_locked", intent.getBooleanExtra("show_when_locked", false)).apply();
            applyLockScreenMode(this);
        }
        handleIntent(intent);
    }

    private void openMirror(String host) {
        MirrorClient.onOpenMirror(this);
        Intent m = new Intent(this, MirrorActivity.class);
        m.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        if (host != null) m.putExtra("host", host);
        if (getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("show_when_locked", false))
            m.putExtra("show_when_locked", true);
        m.putExtra("bridge_snap", MirrorIpc.captureLocalBridgeSnap(this, BridgeService.current()).toJson());
        startActivity(m);
    }

    private boolean scannerOnUsb() {
        UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (um == null) return false;
        for (android.hardware.usb.UsbDevice d : um.getDeviceList().values())
            if (d.getVendorId() == 0x2BC5) return true;
        return false;
    }

    private void handleIntent(Intent i) {
        if (i == null) return;
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction())) {
            boolean real = scannerOnUsb();
            BLog.log("activity_usb_attached", "scanner_present", real);
            if (real) startBridgeFromUsbAttach();
        }
        if (!BuildConfig.DEBUG) return;
        {
            android.content.SharedPreferences.Editor e = getSharedPreferences("bridge", MODE_PRIVATE).edit();
            if (i.getBooleanExtra("mirror_reset", false)) e.remove("mirror_auto_port").remove("mirror_auto_ui");
            if (i.hasExtra("mirror_port")) e.putInt("mirror_auto_port", i.getIntExtra("mirror_port", 57308));
            if (i.hasExtra("mirror_auto")) e.putBoolean("mirror_auto", i.getBooleanExtra("mirror_auto", true));
            if (i.hasExtra("mirror_auto_ui")) e.putBoolean("mirror_auto_ui", i.getBooleanExtra("mirror_auto_ui", false));
            if (i.hasExtra("test_pattern")) e.putBoolean("test_pattern", i.getBooleanExtra("test_pattern", false));
            e.apply();
            MirrorClient.onConfigChanged(this);
            header.setAutoMirrorChecked(getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("mirror_auto", true));
            if (i.hasExtra("fps_mode")) compat.setFpsMode(i.getStringExtra("fps_mode"));
            if (i.hasExtra("fps_floor")) {
                int fps = i.getIntExtra("fps_floor", 0);
                Bridge b = BridgeService.current();
                if (b != null) saveExec.execute(() -> b.putStreamMap("fps_floor", fps > 0 ? fps : null));
                else putStreamMapOffline("fps_floor", fps > 0 ? fps : null);
            }
        }
        if (i.getBooleanExtra("show_session_stats", false) && BridgeService.current() == null
                && SessionStats.cur.stopMs == 0) SessionStats.cur.stopMs = SessionStats.cur.startMs;
        if (i.hasExtra("mirror_host")) {
            String mh = i.getStringExtra("mirror_host");
            i.removeExtra("mirror_host");
            h.postDelayed(() -> openMirror(mh == null || mh.isEmpty() ? null : mh), 500);
        }
        if (i.getBooleanExtra("autostart", false)) startBridge();
        if (i.hasExtra("p2p")) {
            boolean on = i.getBooleanExtra("p2p", false);
            setP2p(on);
            Bridge b = BridgeService.current();
            if (b != null) saveExec.execute(() -> b.putStreamMap("advertise", on ? "p2p" : ""));
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] res) {
        perms.onResult(code, names, res);
        h.postDelayed(this::refresh, 200);
        Bridge b = BridgeService.current();
        if (b != null) new Thread(b::scanUsb, "usb-rescan").start();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (compat != null) compat.onActivityResult(requestCode, resultCode, data);
    }

    private void setP2p(boolean on) {
        getSharedPreferences("bridge", MODE_PRIVATE).edit().putBoolean("p2p", on).apply();
        Bridge b = BridgeService.current();
        if (b != null) b.setP2p(on);
        h.postDelayed(this::refresh, 300);
    }

    private void startBridge() {
        if (isFinishing() || isDestroyed()) return;
        uiWatch.stop();
        Intent s = new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_START);
        try {
            startForegroundService(s);
        } catch (IllegalStateException e) {
            BLog.log("bridge_start_deferred", "err", e.getClass().getSimpleName());
            startPending = true;
            header.clearPendingStart();
        }
    }

    private void startBridgeFromUsbAttach() {
        startBridgeFromUsbAttach(android.os.SystemClock.elapsedRealtime() + 15_000);
    }

    private void startBridgeFromUsbAttach(long until) {
        if (perms.dialogShowing() || BridgeService.starting) return;
        // Check stopping/ssBusy BEFORE BridgeService.current() so a replug right after tapping Stop waits for teardown.
        if (BridgeService.stopping || (header != null && header.ssBusy())) {
            if (android.os.SystemClock.elapsedRealtime() < until) h.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed() && scannerOnUsb()) startBridgeFromUsbAttach(until);
            }, 250);
            return;
        }
        Bridge cur = BridgeService.current();
        if (cur != null) {
            new Thread(cur::scanUsb, "usb-rescan").start();
            return;
        }
        try {
            final int genBefore = saveGen.get();
            idleSampler.execute(() -> {
                Dash.Snap probed = sampleIdle();
                if (saveGen.get() == genBefore && pendingSaves.get() == 0) {
                    idleSnap = probed;
                    pendingAdvertise = null;
                }
                h.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    last = probed;
                    render(false);
                    if (perms.dialogShowing() || bridgeBusyOrRunning()) return;
                    if (!usb2Block(probed)) startBridgeWithPermissions(probed);
                });
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void startBridgeWithPermissions() {
        startBridgeWithPermissions(last != null ? last : idleSnap);
    }

    private void startBridgeWithPermissions(Dash.Snap snap) {
        perms.ensure(PermissionGuide.CAMERA, () -> {
            if (isFinishing() || isDestroyed()) return;
            afterSaves(() -> {
                if (isFinishing() || isDestroyed()) return;
                Dash.Snap curSnap = idleSnap != null ? idleSnap : (last != null ? last : snap);
                String adv = pendingAdvertise != null ? pendingAdvertise
                        : (curSnap != null ? curSnap.advertise : null);
                boolean needLan = !"local".equals(adv);
                Runnable go = () -> {
                    if (isFinishing() || isDestroyed()) return;
                    header.ssPending(true);
                    startBridge();
                };
                if (needLan && PermissionGuide.applies(PermissionGuide.LOCAL_NETWORK)) {
                    perms.ensure(PermissionGuide.LOCAL_NETWORK, go);
                } else {
                    go.run();
                }
            });
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        Widgets.onActivityResumed();
        resumed = true;
        if (networkCard != null) networkCard.resetAdvKey();
        h.post(tick);
        header.onResume();
        if (startPending) { startPending = false; startBridge(); }
        perms.onResumed();
        if (BridgeService.current() == null && !BridgeService.starting && !header.ssBusy() && !startPending) uiWatch.start();
    }

    @Override
    protected void onPause() {
        Widgets.onActivityPaused();
        super.onPause();
        resumed = false;
        h.removeCallbacks(tick);
        header.onPause();
        uiWatch.stop();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (perms != null) perms.dismiss();
        for (AlertDialog d : new ArrayList<>(localDialogs)) {
            try { if (d != null && d.isShowing()) d.dismiss(); } catch (Exception ignored) { }
        }
        localDialogs.clear();
        if (compat != null) compat.dismiss();
        idleSampler.shutdownNow();
        saveExec.shutdown();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ sampling & refresh
    private String savedFpsMode() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "stream_map.json");
            if (f.exists()) return FpsChoice.normalize(new org.json.JSONObject(new String(java.nio.file.Files.readAllBytes(
                    f.toPath()), java.nio.charset.StandardCharsets.UTF_8)).optString("fps_mode", FpsChoice.STOCK));
        } catch (Exception ignored) { }
        return FpsChoice.STOCK;
    }

    private Dash.Snap sampleIdle() {
        Dash.Snap s = new Dash.Snap();
        s.events = java.util.Collections.emptyList();
        if (isFinishing() || isDestroyed()) return s;
        Dash.sampleWifi(this, s);
        Dash.sampleInterfaces(s);
        s.advertiseSaved = readAdvertiseChoice(this);
        s.fpsMode = savedFpsMode();
        s.p2pWanted = getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("p2p", false);
        String[] cr = p2pAccess().credentials();
        s.p2pSsid = cr[0];
        s.p2pPass = cr[1];
        s.advertise = Bridge.resolveAdvertise(s.advertiseSaved, s.p2pWanted, Bridge.networksUp());
        Dash.sampleModelOverrides(this, s, -1);
        Dash.sampleScannerIdle(this, s);
        return s;
    }

    private void refresh() { render(true); }

    private void render(boolean resample) {
        Bridge b = BridgeService.current();
        Dash.Snap s = b != null ? b.dash.snap : null;
        if (s == null) {
            boolean needFirst = idleSnap == null;
            if ((needFirst || resample) && idleSampling.compareAndSet(false, true)) {
                final int genBefore = saveGen.get();
                try {
                    idleSampler.execute(() -> {
                        try {
                            Dash.Snap sampled = sampleIdle();
                            if (saveGen.get() == genBefore && pendingSaves.get() == 0) {
                                idleSnap = sampled;
                                pendingAdvertise = null;
                            } else if (idleSnap == null) {
                                idleSnap = sampled;
                            }
                        } finally {
                            idleSampling.set(false);
                        }
                        h.post(() -> { if (!isFinishing() && !isDestroyed()) render(false); });
                    });
                } catch (RejectedExecutionException e) {
                    idleSampling.set(false);
                }
            }
            s = idleSnap != null ? idleSnap : new Dash.Snap();
        }
        last = s;
        CrashRecord.lastSnap = s;
        boolean running = b != null;
        boolean busy = bridgeBusyOrRunning();
        if (running || BridgeService.starting || header.ssBusy()) uiWatch.stop();
        else if (resumed) uiWatch.start();
        applyKeepAwake(running);

        boolean p2pOn = getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("p2p", false);
        String bh = b != null ? b.mirrorWatch.recentHost(4000) : uiWatch.recentHost(4000);
        header.refresh(s, running, p2pOn, bh);
        streamsCard.refresh(s, running);
        sessionCard.refresh();
        networkCard.refresh(s, running, busy, p2pOn);
        compat.refreshFps(s);
        compat.refreshCompat(s, running, busy);

        setTextIfChanged(eventsHeader, eventsOpen ? "EVENTS ▾" : "EVENTS ▸");
        setExpandedState(eventsHeader, eventsOpen);
        StringBuilder ek = new StringBuilder(eventsOpen ? "1|" : "0|");
        if (eventsOpen) for (String e : s.events) ek.append(e).append('\n');
        String eks = ek.toString();
        if (!eks.equals(eventsKey)) {
            eventsKey = eks;
            eventsBox.removeAllViews();
            if (eventsOpen) {
                if (s.events.isEmpty()) {
                    TextView t = text(this, 14, SUB, false);
                    t.setText("No events yet");
                    eventsBox.addView(t);
                }
                for (String e : s.events) {
                    TextView t = text(this, 14, TEXT, false);
                    t.setText(e);
                    t.setPadding(0, dp(2), 0, dp(2));
                    eventsBox.addView(t);
                }
            }
        }
        if (logOpen) {
            long seq = BLog.seq();
            if (seq != lastLogSeq) {
                lastLogSeq = seq;
                StringBuilder sb = new StringBuilder();
                for (String l : BLog.recent(80)) sb.append(l).append('\n');
                logView.setText(sb);
            }
        }
    }

    // ------------------------------------------------------------------ static helpers & facades
    static String readAdvertiseChoice(Context c) {
        try {
            java.io.File f = new java.io.File(c.getFilesDir(), "stream_map.json");
            if (f.exists()) {
                byte[] buf = java.nio.file.Files.readAllBytes(f.toPath());
                String v = new org.json.JSONObject(new String(buf, java.nio.charset.StandardCharsets.UTF_8)).optString("advertise", "");
                if (Bridge.isChoice(v)) return v;
            }
        } catch (Exception ignored) { }
        return "";
    }

    static String dualWarning(String ssid) { return NetworkCard.dualWarning(ssid); }
    static String netWord(String v, Dash.Snap s) { return NetworkCard.netWord(v, s); }
    static String advLabel(String v, Dash.Snap s) { return NetworkCard.advLabel(v, s); }

    static boolean usb2Block(Dash.Snap s) {
        return s != null && !s.scanner && s.plugProbed && !s.usbSuper;
    }

    static String waitingForUsb(int sdk) {
        return "Scanner plugged in · waiting for USB access (" + (sdk == 29
                ? "no prompt from Android? Many Android 10 phones block USB cameras; use Android 11 or newer)"
                : "tap OK on Android's prompt)");
    }

    static String scannerLine(Dash.Snap s, boolean running) {
        if (s.scanner || (!running && s.plugProbed)) {
            StringBuilder t = new StringBuilder(s.scannerModel);
            if (s.scannerSn != null && !s.scannerSn.isEmpty()) t.append(" · SN ").append(s.scannerSn);
            if (s.scannerFw != null && !s.scannerFw.isEmpty()) t.append(" · fw ").append(s.scannerFw);
            if (s.usbSuper) return t.append(" · USB 3").toString();
            return t.append(running ? " · USB 2 (too slow)"
                    : " · connected at USB 2 speed, which is too slow. Use a USB 3 cable, port and hub.").toString();
        }
        if (!running) return s.plugged ? s.scannerModel + " plugged in · Android asks for access at Start"
                : "No scanner plugged in · you can start now and plug it in later";
        if (s.scannerState == null || s.scannerState.isEmpty()) return "Starting…";
        if ("Not connected".equals(s.scannerState)) return "No scanner plugged in";
        if (s.scannerState.startsWith("Attached")) return waitingForUsb(Build.VERSION.SDK_INT);
        return "Scanner: " + s.scannerState;
    }
}
