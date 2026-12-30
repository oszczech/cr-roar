package com.crroar.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Main-process IPC client for the isolated {@code :mirror} process ({@link MirrorService}).
 * <p>
 * Holds zero references to {@code android.webkit.WebView} or {@link MirrorSession} so Chromium is
 * never loaded into the {@link BridgeService} process. When {@code :mirror} dies (e.g. during an
 * Android System WebView / Vanadium update or OOM kill), this client clears cached mirror status
 * and unbinds cleanly while the USB 3 bridge keeps running uninterrupted.
 */
final class MirrorClient {
    private MirrorClient() {}

    private static final long SNAP_PUSH_MS = 1000L;
    private static final long IDLE_UNBIND_MS = 3000L;
    /** The Mirror screen was just opened: its first start can take seconds before it reports itself. */
    private static final long OPENING_MS = 20_000L;
    private static final long SUPPRESS_REARM_GAP_MS = 4000L;
    private static final long BROADCAST_THROTTLE_MS = 3000L;

    private static final Object LOCK = new Object();
    private static volatile MirrorIpc.MirrorStatusSnap status = new MirrorIpc.MirrorStatusSnap();
    private static volatile boolean suppressed;
    private static volatile long lastBroadcastMs;
    private static volatile long lastAutoTryMs;
    private static long openingUntilMs;
    private static int lastConnectPid;
    private static long lastConnectCount;

    private static Context appCtx;
    private static Handler mainHandler;
    private static Messenger clientReply;
    private static Messenger serviceMessenger;
    private static Messenger fallbackMirrorMessenger;
    private static boolean bindRequested;
    private static int bindGen;
    private static MirrorConn activeConn;

    private static String pendingBroadcastIp;
    private static boolean pendingBroadcastBridgeWatch;
    private static String lastConfirmedHost;
    private static String lastSnapPushHost;
    private static long lastSnapPushMs;
    private static long lastIgnoreLogMs;

    private static final AtomicInteger flushSeq = new AtomicInteger();
    private static final ConcurrentHashMap<Integer, CountDownLatch> flushLatches = new ConcurrentHashMap<>();

    private static final Runnable snapPushTick = new Runnable() {
        @Override
        public void run() {
            Context c;
            boolean keepTicking;
            synchronized (LOCK) {
                c = appCtx;
                keepTicking = serviceMessenger != null && BridgeService.current() != null;
            }
            if (keepTicking && c != null) {
                pushBridgeSnapLockedOrNow(c);
                Handler h = mainHandler();
                if (h != null) h.postDelayed(this, SNAP_PUSH_MS);
            }
        }
    };

    private static final Runnable idleUnbindTask = () -> {
        Context unbindCtx = null;
        MirrorConn unbindConn = null;
        synchronized (LOCK) {
            if (mayUnbindIdleLocked(SystemClock.elapsedRealtime())) {
                unbindCtx = appCtx;
                unbindConn = detachBindingLocked();
            } else if (bindRequested && !status.isBusy()) {
                scheduleIdleUnbind();
            }
        }
        finishUnbind(unbindCtx, unbindConn, "idle");
    };

    private static boolean mayUnbindIdleLocked(long nowMs) {
        return !status.isBusy() && pendingBroadcastIp == null && nowMs >= openingUntilMs;
    }

    /** The Mirror screen is being opened: keep the link until it reports itself, at most OPENING_MS. */
    static void noteOpening(long nowMs) {
        synchronized (LOCK) { openingUntilMs = nowMs + OPENING_MS; }
    }

    /** Whether an idle {@code :mirror} may be let go at {@code nowMs}. */
    static boolean mayUnbindIdle(long nowMs) {
        synchronized (LOCK) { return mayUnbindIdleLocked(nowMs); }
    }

    private static final class MirrorConn implements ServiceConnection {
        final int gen;

        MirrorConn(int gen) {
            this.gen = gen;
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Context c;
            String queuedIp;
            boolean queuedBridgeWatch;
            boolean stale;
            synchronized (LOCK) {
                c = appCtx;
                stale = !bindRequested || activeConn != this;
                if (stale) {
                    queuedIp = null;
                    queuedBridgeWatch = false;
                } else {
                    serviceMessenger = new Messenger(service);
                    fallbackMirrorMessenger = null;
                    queuedIp = pendingBroadcastIp;
                    queuedBridgeWatch = pendingBroadcastBridgeWatch;
                    pendingBroadcastIp = null;
                }
            }
            if (stale) {
                if (c != null) try { c.unbindService(this); } catch (Exception ignored) { }
                return;
            }
            if (c == null) return;
            MirrorIpc.BridgeSnap snap = MirrorIpc.captureLocalBridgeSnap(c, BridgeService.current());
            Message reg = Message.obtain(null, MirrorIpc.MSG_REGISTER_CLIENT);
            reg.replyTo = ensureClientReply();
            reg.setData(MirrorIpc.bundleJson(snap.toJson()));
            sendToMirror(c, reg);
            if (queuedIp != null) {
                sendBroadcastNow(c, queuedIp, queuedBridgeWatch);
            }
            if (BridgeService.current() != null) startSnapPushTick();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            onMirrorProcessDied("service_disconnected", gen);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            onMirrorProcessDied("binding_died", gen);
        }
    }

    // ------------------------------------------------------------------ main-process prefs
    static boolean autoEnabled(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getBoolean("mirror_auto", true);
    }

    static void setAutoEnabled(Context ctx, boolean on) {
        Context app = ctx.getApplicationContext();
        app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putBoolean("mirror_auto", on).apply();
        if (!on) {
            synchronized (LOCK) {
                pendingBroadcastIp = null;
            }
        }
        onConfigChanged(app);
    }

    static boolean autoUiEnabled(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getBoolean("mirror_auto_ui", false);
    }

    static int autoPort(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getInt("mirror_auto_port", MirrorSignal.SIGNAL_PORT);
    }

    static MirrorIpc.MirrorStatusSnap statusSnap() {
        return status;
    }

    // ------------------------------------------------------------------ pure testable state transitions
    /**
     * Evaluates whether a UDP 57301 PC broadcast should wake/connect {@code :mirror}. Pure logic
     * (synchronized by caller or unit test) so suppression, 4 s re-arm, policy, active-peer filter,
     * and throttling stay identical across process restarts.
     */
    static boolean shouldAcceptBroadcast(long nowMs, boolean autoOn, boolean bridgeWatch,
                                         boolean autoUiOn, String ip, String activeControlPeer) {
        return shouldAcceptBroadcast(nowMs, autoOn, bridgeWatch, autoUiOn, ip, activeControlPeer, null, null);
    }

    static boolean shouldAcceptBroadcast(long nowMs, boolean autoOn, boolean bridgeWatch,
                                         boolean autoUiOn, String ip, String activeControlPeer,
                                         String savedHost, String advertisePolicy) {
        synchronized (LOCK) {
            // lastBroadcastMs == 0 means no prior broadcast was ever seen (manual/saved/bridge-peer connect),
            // so a fresh "Mobile connection" broadcast after retry exhaustion must re-arm immediately.
            boolean gap = lastBroadcastMs == 0 || nowMs - lastBroadcastMs > SUPPRESS_REARM_GAP_MS;
            lastBroadcastMs = nowMs;
            if (suppressed && gap) {
                suppressed = false;
                BLog.log("mirror_auto_rearmed", "host", ip);
            }
            if (suppressed || !autoOn) return false;
            if (!bridgeWatch && !autoUiOn) return false;
            if (activeControlPeer != null) {
                if (!activeControlPeer.equals(ip)) {
                    if (lastIgnoreLogMs == 0 || nowMs - lastIgnoreLogMs >= 10_000L) {
                        lastIgnoreLogMs = nowMs;
                        BLog.log("mirror_broadcast_ignored", "host", ip, "active_peer", activeControlPeer);
                    }
                    return false;
                }
            } else {
                // No active bridge control peer: gate headless :mirror/WebView spawn on private links
                // (p2p / local), a previously confirmed PC host, or an already-open Mirror UI.
                boolean trustedLink = "p2p".equals(advertisePolicy) || "local".equals(advertisePolicy);
                String savedIp = MirrorSignal.stripPort(savedHost);
                boolean knownHost = savedIp != null && !savedIp.isEmpty() && savedIp.equals(ip);
                if (!trustedLink && !knownHost && !status.uiVisible) {
                    if (lastIgnoreLogMs == 0 || nowMs - lastIgnoreLogMs >= 10_000L) {
                        lastIgnoreLogMs = nowMs;
                        BLog.log("mirror_broadcast_ignored", "host", ip, "why", "unconfirmed_lan_peer");
                    }
                    return false;
                }
            }
            MirrorIpc.MirrorStatusSnap st = status;
            if (st.active || st.connecting || st.reconnecting) return false;
            if (lastAutoTryMs > 0 && nowMs - lastAutoTryMs < BROADCAST_THROTTLE_MS) return false;
            lastAutoTryMs = nowMs;
            return true;
        }
    }

    /** Evaluates whether a network-loss event should be forwarded to {@code :mirror}. */
    static boolean shouldForwardWifiLost(MirrorIpc.MirrorStatusSnap st, Predicate<String> peerMatch) {
        if (st == null || st.suppressed) return false;
        if (!st.active && !st.connecting && !st.reconnecting && !st.waitingForWifi && st.targetHost == null)
            return false;
        if (peerMatch != null && st.targetHost != null && !peerMatch.test(st.targetHost)) return false;
        return true;
    }

    /**
     * Applies a status snapshot pushed from {@code :mirror}, folding monotonic {@code connectCount}
     * deltas into main-process {@link SessionStats#cur} without double counting across restarts.
     *
     * @return true when {@code :mirror} was explicitly closed by the user and should be unbound immediately.
     */
    static boolean applyRemoteStatus(MirrorIpc.MirrorStatusSnap snap, long nowMs) {
        if (snap == null) return false;
        synchronized (LOCK) {
            status = snap;
            if (snap.pid > 0) {
                if (snap.pid != lastConnectPid) {
                    lastConnectPid = snap.pid;
                    lastConnectCount = 0;
                }
                if (snap.connectCount > lastConnectCount) {
                    SessionStats.cur.mirrorConnects.addAndGet(snap.connectCount - lastConnectCount);
                    lastConnectCount = snap.connectCount;
                }
            }
            if (snap.isBusy()) openingUntilMs = 0;
            if (snap.suppressed) {
                // Only a PC that is broadcasting right now has to go quiet first. One that was silent (the retries ran
                // out) and comes back is a fresh "Mobile connection", as MirrorSession.scheduleReconnect() sees it too.
                if (snap.userClosed || (!suppressed && lastBroadcastMs > 0 && nowMs - lastBroadcastMs <= SUPPRESS_REARM_GAP_MS))
                    lastBroadcastMs = nowMs;
                suppressed = true;
            } else if (snap.active || snap.connecting) {
                suppressed = false;
            }
            return snap.userClosed;
        }
    }

    /** Resets main-process state when {@code :mirror} exits or crashes; returns true if Mirror had been active. */
    static boolean resetOnProcessDied() {
        boolean wasLive;
        synchronized (LOCK) {
            MirrorIpc.MirrorStatusSnap prev = status;
            wasLive = prev.active || prev.connecting || prev.reconnecting || prev.waitingForWifi;
            status = new MirrorIpc.MirrorStatusSnap();
            serviceMessenger = null;
            fallbackMirrorMessenger = null;
            pendingBroadcastIp = null;
        }
        for (CountDownLatch latch : flushLatches.values()) latch.countDown();
        flushLatches.clear();
        return wasLive;
    }

    /** Resets static state for deterministic JVM unit tests. */
    static void resetForTest() {
        synchronized (LOCK) {
            status = new MirrorIpc.MirrorStatusSnap();
            suppressed = false;
            lastBroadcastMs = 0;
            lastAutoTryMs = 0;
            openingUntilMs = 0;
            lastConnectPid = 0;
            lastConnectCount = 0;
            serviceMessenger = null;
            fallbackMirrorMessenger = null;
            bindRequested = false;
            bindGen = 0;
            activeConn = null;
            pendingBroadcastIp = null;
            lastConfirmedHost = null;
            lastSnapPushHost = null;
            lastSnapPushMs = 0;
            lastIgnoreLogMs = 0;
        }
        flushLatches.clear();
    }

    // ------------------------------------------------------------------ main-process entry points
    static void onOpenMirror(Context ctx) {
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            suppressed = false;
            lastAutoTryMs = 0;
            noteOpening(SystemClock.elapsedRealtime());
        }
        cancelIdleUnbind();
        ensureBound(app);
        pushBridgeSnapIfBound(app);
    }

    static void onBroadcast(Context ctx, String ip, boolean bridgeWatch, String activeControlPeer) {
        if (ctx == null || ip == null || ip.isEmpty()) return;
        Context app = ctx.getApplicationContext();
        long now = SystemClock.elapsedRealtime();
        boolean pushSnap;
        synchronized (LOCK) {
            pushSnap = !ip.equals(lastSnapPushHost) || now - lastSnapPushMs >= SNAP_PUSH_MS;
            if (pushSnap) {
                lastSnapPushHost = ip;
                lastSnapPushMs = now;
            }
        }
        if (pushSnap) {
            pushBridgeSnapIfBound(app);
            BridgeService.pushIpcSnapNow();
        }

        SharedPreferences bp = app.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        boolean autoOn = bp.getBoolean("mirror_auto", true);
        boolean autoUiOn = bp.getBoolean("mirror_auto_ui", false);
        String savedHost = bp.getString("mirror_confirmed_host", bp.getString("mirror_host", null));
        String advertisePolicy = MainActivity.readAdvertiseChoice(app);
        if (!shouldAcceptBroadcast(now, autoOn, bridgeWatch, autoUiOn, ip, activeControlPeer, savedHost, advertisePolicy)) return;

        Messenger target;
        synchronized (LOCK) {
            target = activeTargetLocked();
            if (target == null) {
                pendingBroadcastIp = ip;
                pendingBroadcastBridgeWatch = bridgeWatch;
            }
        }
        if (target != null) {
            sendBroadcastNow(app, ip, bridgeWatch);
        } else {
            ensureBound(app);
        }
    }

    static void onWifiLost(Context ctx, Predicate<String> peerMatch) {
        if (ctx == null) return;
        Messenger target;
        MirrorIpc.MirrorStatusSnap st;
        synchronized (LOCK) {
            target = activeTargetLocked();
            st = status;
        }
        if (target == null || !shouldForwardWifiLost(st, peerMatch)) return;
        sendToMirror(ctx.getApplicationContext(), Message.obtain(null, MirrorIpc.MSG_WIFI_LOST));
    }

    static void onWifiReconnected(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (!autoEnabled(app)) return;
        Messenger target;
        MirrorIpc.MirrorStatusSnap st;
        synchronized (LOCK) {
            target = activeTargetLocked();
            st = status;
        }
        if (target == null || st.suppressed || st.active || st.connecting) return;
        if (!st.waitingForWifi && st.targetHost == null) return;
        sendToMirror(app, Message.obtain(null, MirrorIpc.MSG_WIFI_RECONNECTED));
    }

    static void onConfigChanged(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (activeTargetLocked() == null) return;
        }
        Message m = Message.obtain(null, MirrorIpc.MSG_CONFIG);
        Bundle d = new Bundle();
        d.putBoolean(MirrorIpc.KEY_AUTO_MIRROR, autoEnabled(app));
        d.putBoolean(MirrorIpc.KEY_AUTO_MIRROR_UI, autoUiEnabled(app));
        d.putInt(MirrorIpc.KEY_AUTO_PORT, autoPort(app));
        SessionStats ss = SessionStats.cur;
        if (BridgeService.current() != null || ss.stopMs > 0 || ss.streamMs > 0) {
            d.putString(MirrorIpc.KEY_SESSION_STATS, ss.summary());
        }
        m.setData(d);
        sendToMirror(app, m);
    }

    static void onBridgeStarted(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            appCtx = app;
            if (serviceMessenger == null) return;
        }
        pushBridgeSnapLockedOrNow(app);
        startSnapPushTick();
    }

    static void onBridgeStopped(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        stopSnapPushTick();
        synchronized (LOCK) {
            if (serviceMessenger == null) return;
        }
        pushBridgeSnapLockedOrNow(app);
        synchronized (LOCK) {
            if (!status.isBusy() && pendingBroadcastIp == null) scheduleIdleUnbind();
        }
    }

    static void pushBridgeSnapIfBound(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            if (activeTargetLocked() == null) return;
        }
        pushBridgeSnapLockedOrNow(ctx.getApplicationContext());
    }

    /** Called by {@link BridgeService} when a Recents-restored {@code :mirror} binds directly to it. */
    static void onFallbackMirrorRegistered(Context ctx, Messenger mirrorReply) {
        synchronized (LOCK) {
            if (ctx != null) appCtx = ctx.getApplicationContext();
            if (serviceMessenger == null) fallbackMirrorMessenger = mirrorReply;
        }
    }

    static void onFallbackMirrorCleared() {
        synchronized (LOCK) {
            fallbackMirrorMessenger = null;
        }
    }

    /** The Mirror that had registered with BridgeService directly is gone; a connection of our own reports its own end. */
    static void onFallbackMirrorDied() {
        synchronized (LOCK) {
            if (bindRequested) {
                fallbackMirrorMessenger = null;
                return;
            }
        }
        onMirrorProcessDied("bridge_fallback_dead");
    }

    /** Package-private test hook for verifying fallback death wakes in-flight log flush waiters. */
    static void registerFlushLatchForTest(int id, CountDownLatch latch) {
        flushLatches.put(id, latch);
    }

    static boolean hasFallbackMessengerForTest() {
        synchronized (LOCK) { return fallbackMirrorMessenger != null; }
    }

    static void setBindingStateForTest(boolean bound, Messenger fallback) {
        synchronized (LOCK) {
            bindRequested = bound;
            fallbackMirrorMessenger = fallback;
        }
    }

    /** Called by either {@link #clientReply} or {@link BridgeService} when {@code :mirror} pushes status. */
    static void onRemoteStatusJson(Context ctx, String json) {
        MirrorIpc.MirrorStatusSnap snap = MirrorIpc.MirrorStatusSnap.fromJson(json);
        if (ctx != null && snap.active && snap.targetHost != null && !snap.targetHost.isEmpty()) {
            boolean save;
            synchronized (LOCK) {
                save = !snap.targetHost.equals(lastConfirmedHost);
                if (save) lastConfirmedHost = snap.targetHost;
            }
            if (save) {
                ctx.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE)
                        .edit().putString("mirror_confirmed_host", snap.targetHost).apply();
            }
        }
        boolean userClosed = applyRemoteStatus(snap, SystemClock.elapsedRealtime());
        if (userClosed) {
            cancelIdleUnbind();
            Context unbindCtx;
            MirrorConn unbindConn;
            synchronized (LOCK) {
                unbindCtx = appCtx;
                unbindConn = detachBindingLocked();
            }
            finishUnbind(unbindCtx, unbindConn, "user_closed");
        } else if (snap.isBusy()) {
            cancelIdleUnbind();
        } else {
            scheduleIdleUnbind();
        }
    }

    /**
     * Asks a running {@code :mirror} process to flush {@code mirror.jsonl} to disk before log export.
     * Returns immediately when {@code :mirror} is not connected.
     */
    static void flushMirrorLogsSync(Context ctx, long timeoutMs) {
        if (ctx == null || timeoutMs <= 0) return;
        Messenger target;
        boolean isFallback;
        int genSnap;
        synchronized (LOCK) {
            if (serviceMessenger != null) {
                target = serviceMessenger;
                isFallback = false;
            } else {
                target = fallbackMirrorMessenger;
                isFallback = true;
            }
            genSnap = bindGen;
        }
        if (target == null) return;
        int id = flushSeq.incrementAndGet();
        CountDownLatch latch = new CountDownLatch(1);
        flushLatches.put(id, latch);
        boolean interrupted = Thread.interrupted();
        try {
            Message m = Message.obtain(null, MirrorIpc.MSG_FLUSH_LOGS);
            Bundle d = new Bundle();
            d.putInt(MirrorIpc.KEY_FLUSH_ID, id);
            m.setData(d);
            m.replyTo = ensureClientReply();
            target.send(m);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (RemoteException e) {
            if (isFallback) onFallbackMirrorDied();
            else onMirrorProcessDied("flush_dead_object", genSnap);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            flushLatches.remove(id);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static void onMirrorProcessDied(String why) {
        onMirrorProcessDied(why, 0);
    }

    private static void onMirrorProcessDied(String why, int expectedGen) {
        boolean wasLive;
        Context unbindCtx;
        MirrorConn unbindConn;
        synchronized (LOCK) {
            if (expectedGen > 0 && expectedGen != bindGen) return;
            boolean hadConnection = bindRequested || serviceMessenger != null || fallbackMirrorMessenger != null
                    || status.isBusy();
            if (!hadConnection) return;
            MirrorIpc.MirrorStatusSnap prev = status;
            wasLive = prev.active || prev.connecting || prev.reconnecting || prev.waitingForWifi;
            status = new MirrorIpc.MirrorStatusSnap();
            serviceMessenger = null;
            fallbackMirrorMessenger = null;
            pendingBroadcastIp = null;
            unbindCtx = appCtx;
            unbindConn = detachBindingLocked();
        }
        for (CountDownLatch latch : flushLatches.values()) latch.countDown();
        flushLatches.clear();
        stopSnapPushTick();
        cancelIdleUnbind();
        finishUnbind(unbindCtx, unbindConn, why);
        BLog.log("mirror_process_died", "why", why, "was_live", wasLive);
        if (wasLive) {
            Bridge b = BridgeService.current();
            if (b != null) b.dash.event("Mirror viewer closed (bridge unaffected)");
        }
    }

    // ------------------------------------------------------------------ binding & messaging internals
    private static Handler mainHandler() {
        synchronized (LOCK) {
            if (mainHandler == null) {
                Looper l = Looper.getMainLooper();
                if (l != null) mainHandler = new Handler(l, MirrorClient::handleClientMessage);
            }
            return mainHandler;
        }
    }

    private static Messenger ensureClientReply() {
        synchronized (LOCK) {
            if (clientReply == null) {
                Handler h = mainHandler();
                if (h != null) clientReply = new Messenger(h);
            }
            return clientReply;
        }
    }

    private static boolean handleClientMessage(Message msg) {
        if (msg == null) return false;
        Bundle d = msg.getData();
        switch (msg.what) {
            case MirrorIpc.MSG_MIRROR_STATUS:
                if (d != null) onRemoteStatusJson(appCtx, d.getString(MirrorIpc.KEY_JSON));
                return true;
            case MirrorIpc.MSG_FLUSH_DONE:
                if (d != null) {
                    CountDownLatch latch = flushLatches.remove(d.getInt(MirrorIpc.KEY_FLUSH_ID));
                    if (latch != null) latch.countDown();
                }
                return true;
            case MirrorIpc.MSG_REQUEST_SNAP:
                Context c;
                synchronized (LOCK) { c = appCtx; }
                if (c != null) pushBridgeSnapLockedOrNow(c);
                return true;
            default:
                return false;
        }
    }

    private static Messenger activeTargetLocked() {
        return serviceMessenger != null ? serviceMessenger : fallbackMirrorMessenger;
    }

    private static void ensureBound(Context app) {
        MirrorConn mc;
        synchronized (LOCK) {
            appCtx = app;
            if (bindRequested) return;
            bindRequested = true;
            mc = new MirrorConn(++bindGen);
            activeConn = mc;
        }
        Intent i = new Intent(app, MirrorService.class);
        // BIND_NOT_FOREGROUND ensures :mirror runs below BridgeService's foreground priority under OOM.
        boolean ok;
        try {
            ok = app.bindService(i, mc, Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND);
        } catch (RuntimeException e) {
            ok = false;
            BLog.log("mirror_bind_failed", "err", String.valueOf(e));
        }
        if (!ok) {
            synchronized (LOCK) {
                if (activeConn == mc) {
                    bindRequested = false;
                    activeConn = null;
                    pendingBroadcastIp = null;
                }
            }
        }
    }

    private static MirrorConn detachBindingLocked() {
        MirrorConn mc = bindRequested ? activeConn : null;
        bindRequested = false;
        activeConn = null;
        serviceMessenger = null;
        pendingBroadcastIp = null;
        bindGen++;
        return mc;
    }

    private static void finishUnbind(Context c, MirrorConn mc, String why) {
        if (mc != null && c != null) {
            try {
                c.unbindService(mc);
            } catch (Exception ignored) {
            }
            BLog.log("mirror_service_unbound", "why", why);
        }
    }

    private static void sendBroadcastNow(Context app, String ip, boolean bridgeWatch) {
        Message m = Message.obtain(null, MirrorIpc.MSG_BROADCAST);
        Bundle d = new Bundle();
        d.putString(MirrorIpc.KEY_IP, ip);
        d.putBoolean(MirrorIpc.KEY_BRIDGE_WATCH, bridgeWatch);
        d.putBoolean(MirrorIpc.KEY_AUTO_MIRROR, autoEnabled(app));
        d.putBoolean(MirrorIpc.KEY_AUTO_MIRROR_UI, autoUiEnabled(app));
        d.putInt(MirrorIpc.KEY_AUTO_PORT, autoPort(app));
        m.setData(d);
        sendToMirror(app, m);
    }

    private static void pushBridgeSnapLockedOrNow(Context app) {
        MirrorIpc.BridgeSnap snap = MirrorIpc.captureLocalBridgeSnap(app, BridgeService.current());
        Message m = Message.obtain(null, MirrorIpc.MSG_BRIDGE_SNAP);
        m.setData(MirrorIpc.bundleJson(snap.toJson()));
        sendToMirror(app, m);
    }

    private static void sendToMirror(Context app, Message msg) {
        Messenger target;
        boolean isFallback;
        int genSnap;
        synchronized (LOCK) {
            if (app != null) appCtx = app;
            if (serviceMessenger != null) {
                target = serviceMessenger;
                isFallback = false;
            } else {
                target = fallbackMirrorMessenger;
                isFallback = true;
            }
            genSnap = bindGen;
        }
        if (target == null) return;
        try {
            target.send(msg);
        } catch (RemoteException e) {
            if (isFallback) onFallbackMirrorDied();
            else onMirrorProcessDied("remote_exception", genSnap);
        }
    }

    private static void startSnapPushTick() {
        Handler h = mainHandler();
        if (h == null) return;
        h.removeCallbacks(snapPushTick);
        h.postDelayed(snapPushTick, SNAP_PUSH_MS);
    }

    private static void stopSnapPushTick() {
        Handler h = mainHandler();
        if (h != null) h.removeCallbacks(snapPushTick);
    }

    private static void scheduleIdleUnbind() {
        Handler h = mainHandler();
        if (h == null) return;
        h.removeCallbacks(idleUnbindTask);
        h.postDelayed(idleUnbindTask, IDLE_UNBIND_MS);
    }

    private static void cancelIdleUnbind() {
        Handler h = mainHandler();
        if (h != null) h.removeCallbacks(idleUnbindTask);
    }
}
