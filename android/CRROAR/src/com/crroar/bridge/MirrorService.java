package com.crroar.bridge;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Isolated {@code :mirror} process service hosting {@link MirrorSession} and the WebView lifecycle.
 * <p>
 * Runs exclusively in {@code android:process=":mirror"} so Chromium ({@code libwebviewchromium.so})
 * is never loaded into the {@link BridgeService} process. Receives bridge snapshots, PC broadcasts,
 * and network transitions over {@link Messenger} IPC from {@link MirrorClient}, and pushes live
 * mirror status back to the main process.
 */
public final class MirrorService extends Service {
    private static final Object LOCK = new Object();
    private static volatile boolean processInitialized;
    private static volatile boolean userClosing;
    private static volatile MirrorIpc.BridgeSnap latestBridgeSnap;
    private static volatile Messenger clientReply;

    // Fallback flags=0 binding to BridgeService used only if MirrorActivity was restored directly
    // (e.g. from Android Recents) before MainActivity/MirrorClient bound MirrorService.
    private static Context fallbackCtx;
    private static Messenger bridgeFallback;
    private static boolean fallbackBindRequested;
    private static Messenger fallbackReply;

    private static final ExecutorService flushExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mirror-log-flush");
        t.setDaemon(true);
        return t;
    });

    private Messenger incomingMessenger;

    /**
     * Idempotent bootstrap for the {@code :mirror} process: configures dedicated {@code mirror.jsonl}
     * logging, per-PID crash records, WebView data-directory isolation (API 28+), and status IPC hook.
     */
    static synchronized void initMirrorProcess(Context ctx) {
        if (processInitialized) return;
        processInitialized = true;
        Context app = ctx.getApplicationContext();
        BLog.init(app, "mirror.jsonl");
        CrashRecord.install(app);
        MirrorWebHost.initProcess(app);
        MirrorSession ses = MirrorSession.get(app);
        ses.setStatusChangedListener(MirrorService::pushStatusToMain);
        BLog.log("mirror_process_init", "pid", android.os.Process.myPid());
    }

    // ------------------------------------------------------------------ BridgeSnap accessors for :mirror UI
    static MirrorIpc.BridgeSnap currentBridgeSnap() {
        return latestBridgeSnap;
    }

    static Dash.Snap bridgeDashSnap() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null) return bs.bridgeRunning ? bs.dash : null;
        Bridge b = BridgeService.current();
        return b != null ? b.dash.snap : null;
    }

    static boolean isBridgeRunning() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null) return bs.bridgeRunning;
        Bridge b = BridgeService.current();
        return b != null && b.running;
    }

    static String activeControlPeer() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null) return bs.bridgeRunning ? bs.activePeer : null;
        Bridge b = BridgeService.current();
        return b != null && b.running ? b.activeControlPeer() : null;
    }

    static String recentBroadcastHost() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null) return bs.bridgeRunning ? bs.recentBroadcastHost : null;
        Bridge b = BridgeService.current();
        return b != null ? b.mirrorWatch.recentHost(6000) : null;
    }

    static String bridgePeer() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null) return bs.bridgeRunning ? bs.bridgePeer : null;
        Bridge b = BridgeService.current();
        if (b == null || b.host == null) return null;
        String p = b.host.lastPeer;
        boolean live = b.host.clients.get() > 0 || System.currentTimeMillis() - b.host.lastRequestMs < 120_000L;
        return live ? p : null;
    }

    static String sessionStatsSummary() {
        MirrorIpc.BridgeSnap bs = latestBridgeSnap;
        if (bs != null && bs.sessionStatsSummary != null && !bs.sessionStatsSummary.isEmpty())
            return bs.sessionStatsSummary;
        if (BridgeService.current() != null) return SessionStats.cur.summary();
        return "No bridge session stats yet.\nStart the bridge on the dashboard to record session statistics.";
    }

    static void setLatestBridgeSnapForTest(MirrorIpc.BridgeSnap snap) {
        latestBridgeSnap = snap;
    }

    /** Seeds initial bridge snapshot from the launch Intent so Frame 0 HUD and discovery have zero IPC lag. */
    static void seedBridgeSnap(String json) {
        if (json == null || json.isEmpty()) return;
        MirrorIpc.BridgeSnap snap = seedFor(MirrorIpc.BridgeSnap.fromJson(json), latestBridgeSnap, System.currentTimeMillis());
        if (snap == null) return;
        latestBridgeSnap = snap;
        MirrorSession ses = MirrorSession.peek();
        if (ses != null) ses.applyRemoteConfig(snap.autoMirror, snap.autoMirrorUi, snap.autoMirrorPort);
    }

    /**
     * The snapshot to start with: a restored screen (Recents, changed font size) gets its launch intent again, whose
     * snapshot can be hours old. Null to keep {@code cur}, which is newer.
     */
    static MirrorIpc.BridgeSnap seedFor(MirrorIpc.BridgeSnap seed, MirrorIpc.BridgeSnap cur, long nowMs) {
        if (cur != null && cur.timestampMs >= seed.timestampMs) return null;
        return Math.abs(nowMs - seed.timestampMs) > MirrorIpc.BridgeSnap.SEED_MAX_AGE_MS ? seed.withoutBridge() : seed;
    }

    /** The bridge's process no longer reports: what it said about its streams and peers is out of date from now on. */
    private static void bridgeSilent() {
        MirrorIpc.BridgeSnap prev = latestBridgeSnap;
        if (prev != null && prev.bridgeRunning) latestBridgeSnap = prev.withoutBridge();
    }

    // ------------------------------------------------------------------ IPC channel management
    /**
     * Android ranks only the process with the screen in front, which is {@code :mirror} while Mirror shows; the bridge
     * would then be stopped first when memory runs short, and get less CPU time than before Mirror had its own process.
     * This binding passes the rank on to it. It never starts a stopped bridge (no BIND_AUTO_CREATE) or keeps one alive.
     */
    static final int BRIDGE_RANK_FLAGS = Context.BIND_IMPORTANT;

    /** One Mirror screen's {@link #BRIDGE_RANK_FLAGS} binding, held from onStart to onStop. */
    static final class BridgeRank implements ServiceConnection {
        private final Context ctx;
        private boolean held;

        BridgeRank(Context ctx) { this.ctx = ctx; }

        void hold() {
            if (held) return;
            held = true;
            boolean ok = false;
            try {
                ok = ctx.bindService(new Intent(ctx, BridgeService.class), this, BRIDGE_RANK_FLAGS);
            } catch (RuntimeException e) {
                BLog.log("mirror_bridge_rank_err", "err", String.valueOf(e));
            }
            if (!ok) held = false;
        }

        void release() {
            if (!held) return;
            held = false;
            try { ctx.unbindService(this); } catch (RuntimeException ignored) { }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) { }
        @Override public void onServiceDisconnected(ComponentName name) { }

        /** The bridge was stopped; Android doesn't use this binding for its next start, so ask for a new one. */
        @Override public void onBindingDied(ComponentName name) {
            if (!held) return;
            release();
            hold();
        }
    }

    static void clearUserClosing() {
        userClosing = false;
    }

    static boolean shouldRebindFallbackOnClientLost(boolean fromDestroy, boolean closing, boolean uiVisible) {
        return !fromDestroy && !closing && uiVisible;
    }

    /** True when onDestroy may tear down the ApplicationContext-scoped fallback channel (never while a live visible MirrorActivity owns it). */
    static boolean shouldReleaseFallbackOnDestroy(boolean closing, boolean uiVisible) {
        return closing || !uiVisible;
    }

    static void ensureBridgeChannel(Context ctx) {
        userClosing = false;
        Messenger main = clientReply;
        if (main != null) {
            try {
                main.send(Message.obtain(null, MirrorIpc.MSG_REQUEST_SNAP));
                return;
            } catch (RemoteException e) {
                clientReply = null;
            }
        }
        // MirrorActivity started without MirrorClient binding (e.g. Recents restore): bind BridgeService
        // with flags=0 so we never start a stopped BridgeService, only tap into an already-running one.
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (fallbackBindRequested) return;
            fallbackCtx = app;
            fallbackBindRequested = true;
            if (fallbackReply == null) {
                fallbackReply = new Messenger(new Handler(Looper.getMainLooper(), MirrorService::handleStaticMessage));
            }
        }
        try {
            boolean ok = app.bindService(new Intent(app, BridgeService.class), bridgeConn, 0);
            if (!ok) {
                synchronized (LOCK) { fallbackBindRequested = false; }
            }
        } catch (RuntimeException e) {
            synchronized (LOCK) { fallbackBindRequested = false; }
        }
    }

    static void releaseBridgeFallback() {
        Context c;
        boolean unbind;
        Messenger bridge;
        synchronized (LOCK) {
            unbind = fallbackBindRequested;
            fallbackBindRequested = false;
            bridge = bridgeFallback;
            bridgeFallback = null;
            c = fallbackCtx;
        }
        if (bridge != null) {     // no replyTo: the bridge stops sending this channel its snapshots
            try { bridge.send(Message.obtain(null, MirrorIpc.MSG_REGISTER_MIRROR)); } catch (RemoteException ignored) { }
        }
        if (unbind && c != null) {
            try { c.unbindService(bridgeConn); } catch (Exception ignored) { }
        }
    }

    private static final ServiceConnection bridgeConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Messenger m = new Messenger(service);
            boolean release = false;
            synchronized (LOCK) {
                if (!fallbackBindRequested || clientReply != null) {
                    release = true;
                } else {
                    bridgeFallback = m;
                }
            }
            if (release) {
                releaseBridgeFallback();
                return;
            }
            Message reg = Message.obtain(null, MirrorIpc.MSG_REGISTER_MIRROR);
            reg.replyTo = fallbackReply;
            try {
                m.send(reg);
            } catch (RemoteException ignored) {
                releaseBridgeFallback();
                return;
            }
            pushStatusToMain(false);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) { bridgeFallback = null; }
            bridgeSilent();
        }

        /** The bridge was stopped, and this binding won't see its next start: let the next ensureBridgeChannel() bind anew. */
        @Override
        public void onBindingDied(ComponentName name) {
            releaseBridgeFallback();
        }
    };

    static MirrorIpc.MirrorStatusSnap buildStatusSnap(MirrorSession ses, boolean userClosed) {
        MirrorIpc.MirrorStatusSnap s = new MirrorIpc.MirrorStatusSnap();
        s.pid = android.os.Process.myPid();
        s.active = ses.isActive();
        s.connecting = ses.isConnecting();
        s.reconnecting = ses.isReconnecting();
        s.waitingForWifi = ses.isWaitingForWifi();
        s.suppressed = ses.isSuppressed();
        s.userClosed = userClosed;
        s.uiVisible = ses.isUiAttachedOrVisible();
        s.decoding = ses.decoding;
        s.requestedFps = ses.requestedFps;
        s.kbps = Math.round(ses.kbps());
        s.adapt = ses.adaptSetting();
        s.fpsSetting = ses.fpsSetting();
        s.resSetting = ses.resSetting();
        s.aspect = ses.aspectSetting();
        s.previews = ses.previewsSetting();
        s.activeProjection = ses.activeProjection();
        s.targetHost = ses.targetHost();
        s.connectCount = ses.connectCount();
        return s;
    }

    static void pushStatusToMain(boolean userClosed) {
        if (userClosed) userClosing = true;
        MirrorSession ses = MirrorSession.peek();
        if (ses == null) return;
        MirrorIpc.MirrorStatusSnap snap = buildStatusSnap(ses, userClosed);
        Message msg = Message.obtain(null, MirrorIpc.MSG_MIRROR_STATUS);
        msg.setData(MirrorIpc.bundleJson(snap.toJson()));
        Messenger target = clientReply;
        boolean pendingFallback;
        if (target == null) {
            synchronized (LOCK) {
                target = bridgeFallback;
                pendingFallback = fallbackBindRequested;
            }
        } else {
            pendingFallback = false;
        }
        if (target == null) {
            if (pendingFallback && !snap.isBusy()) releaseBridgeFallback();
            return;
        }
        try {
            target.send(msg);
            if (target != clientReply && !snap.isBusy()) releaseBridgeFallback();     // closed: nothing left to report
        } catch (RemoteException e) {
            if (target == clientReply) clientReply = null;
            else synchronized (LOCK) { if (bridgeFallback == target) bridgeFallback = null; }
        }
    }

    private static void applyBridgeSnap(String json) {
        MirrorIpc.BridgeSnap snap = MirrorIpc.BridgeSnap.fromJson(json);
        latestBridgeSnap = snap;
        MirrorSession ses = MirrorSession.peek();
        if (ses != null) ses.applyRemoteConfig(snap.autoMirror, snap.autoMirrorUi, snap.autoMirrorPort);
        if (!snap.bridgeRunning && clientReply == null) {
            releaseBridgeFallback();
        }
    }

    private static boolean handleStaticMessage(Message msg) {
        return dispatchMessage(fallbackCtx, msg);
    }

    // ------------------------------------------------------------------ Service lifecycle
    @Override
    public void onCreate() {
        super.onCreate();
        initMirrorProcess(this);
        incomingMessenger = new Messenger(new Handler(Looper.getMainLooper(), m -> dispatchMessage(this, m)));
    }

    private static boolean dispatchMessage(Context ctx, Message msg) {
        if (msg == null) return false;
        Bundle d = msg.getData();
        switch (msg.what) {
            case MirrorIpc.MSG_REGISTER_CLIENT:
                userClosing = false;
                if (msg.replyTo != null) {
                    clientReply = msg.replyTo;
                    releaseBridgeFallback();
                }
                if (d != null) {
                    String json = d.getString(MirrorIpc.KEY_JSON);
                    if (json != null) applyBridgeSnap(json);
                }
                pushStatusToMain(false);
                return true;
            case MirrorIpc.MSG_BRIDGE_SNAP:
                if (d != null) applyBridgeSnap(d.getString(MirrorIpc.KEY_JSON));
                return true;
            case MirrorIpc.MSG_CONFIG:
                if (d != null && ctx != null) {
                    boolean auto = d.getBoolean(MirrorIpc.KEY_AUTO_MIRROR, true);
                    boolean autoUi = d.getBoolean(MirrorIpc.KEY_AUTO_MIRROR_UI, false);
                    int port = d.getInt(MirrorIpc.KEY_AUTO_PORT, MirrorSignal.SIGNAL_PORT);
                    MirrorSession.get(ctx).applyRemoteConfig(auto, autoUi, port);
                    String stats = d.getString(MirrorIpc.KEY_SESSION_STATS);
                    if (stats != null) {
                        MirrorIpc.BridgeSnap prev = latestBridgeSnap;
                        MirrorIpc.BridgeSnap next = prev != null ? MirrorIpc.BridgeSnap.fromJson(prev.toJson()) : new MirrorIpc.BridgeSnap();
                        next.sessionStatsSummary = stats;
                        next.autoMirror = auto;
                        next.autoMirrorUi = autoUi;
                        next.autoMirrorPort = port;
                        latestBridgeSnap = next;
                    }
                }
                return true;
            case MirrorIpc.MSG_BROADCAST:
                userClosing = false;
                if (d != null && ctx != null) {
                    String ip = d.getString(MirrorIpc.KEY_IP);
                    boolean bridgeWatch = d.getBoolean(MirrorIpc.KEY_BRIDGE_WATCH, true);
                    boolean auto = d.getBoolean(MirrorIpc.KEY_AUTO_MIRROR, true);
                    boolean autoUi = d.getBoolean(MirrorIpc.KEY_AUTO_MIRROR_UI, false);
                    int port = d.getInt(MirrorIpc.KEY_AUTO_PORT, MirrorSignal.SIGNAL_PORT);
                    MirrorSession ses = MirrorSession.get(ctx);
                    ses.applyRemoteConfig(auto, autoUi, port);
                    if (ip != null && !ip.isEmpty()) ses.onBroadcast(ip, bridgeWatch);
                }
                return true;
            case MirrorIpc.MSG_WIFI_LOST:
                Gvcp.invalidateIfaceCache();
                if (ctx != null) MirrorSession.get(ctx).onWifiLost(null);
                else if (MirrorSession.peek() != null) MirrorSession.peek().onWifiLost(null);
                return true;
            case MirrorIpc.MSG_WIFI_RECONNECTED:
                Gvcp.invalidateIfaceCache();
                if (ctx != null) MirrorSession.get(ctx).onWifiReconnected();
                else if (MirrorSession.peek() != null) MirrorSession.peek().onWifiReconnected();
                return true;
            case MirrorIpc.MSG_FLUSH_LOGS: {
                final int flushId = d != null ? d.getInt(MirrorIpc.KEY_FLUSH_ID) : 0;
                final Messenger reply = msg.replyTo != null ? msg.replyTo : clientReply;
                flushExec.execute(() -> {
                    BLog.flushSync(250);
                    if (reply != null) {
                        Message done = Message.obtain(null, MirrorIpc.MSG_FLUSH_DONE);
                        Bundle rd = new Bundle();
                        rd.putInt(MirrorIpc.KEY_FLUSH_ID, flushId);
                        done.setData(rd);
                        try { reply.send(done); } catch (RemoteException ignored) { }
                    }
                });
                return true;
            }
            default:
                return false;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return incomingMessenger.getBinder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        clientReply = null;
        bridgeSilent();
        MirrorSession ses = MirrorSession.peek();
        boolean uiVisible = ses != null && ses.isVisible();
        if (shouldRebindFallbackOnClientLost(false, userClosing, uiVisible)) ensureBridgeChannel(this);
        else releaseBridgeFallback();
        return false;
    }

    @Override
    public void onDestroy() {
        clientReply = null;
        MirrorSession ses = MirrorSession.peek();
        boolean uiVisible = ses != null && ses.isVisible();
        if (shouldReleaseFallbackOnDestroy(userClosing, uiVisible)) {
            bridgeSilent();
            releaseBridgeFallback();
        }
        BLog.flushSync(250);
        super.onDestroy();
    }
}
