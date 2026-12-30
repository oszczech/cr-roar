package com.crroar.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The mirror session, independent of any Activity: orchestrates {@link MirrorSignal} (TCP 57308 signaling),
 * {@link MirrorWebHost} (application-scoped WebView running WebRTC/JSON-RPC), {@link MirrorJsBridge}
 * ({@code window.Android} callbacks), and {@link MirrorQuality} (display preferences, adaptive quality, and
 * WebRTC telemetry).
 */
final class MirrorSession {
    static final int SIGNAL_PORT = MirrorSignal.SIGNAL_PORT;
    static final String CONN_ID = MirrorSignal.CONN_ID;
    static final String ASPECT_16_9 = MirrorQuality.ASPECT_16_9, ASPECT_4_3 = MirrorQuality.ASPECT_4_3;
    static final String PREVIEWS_FULL = MirrorQuality.PREVIEWS_FULL, PREVIEWS_LOW = MirrorQuality.PREVIEWS_LOW,
            PREVIEWS_OFF = MirrorQuality.PREVIEWS_OFF;

    /** UI of an attached MirrorActivity; all calls on the main thread. */
    interface Ui {
        void onStatus(String title, String sub);
        void onStats(String title, String line, boolean decoding);
        void onButtons(JSONObject buttons, boolean known, boolean resume, boolean pcDriven);
        void onScanLabel(String label);
        void onScanStats(JSONArray stats, String dev);
        default void onPcKeys() {}
        default void onNotification(JSONObject n) {}
        default void onLoading(boolean visible) {}
        default void onDialog(JSONObject d) {}
        default void onSessionReset() {}
        default void onWebViewNeeded() {}
        void onMirrorFpsMenu();
    }

    /** Callback notified whenever Mirror connection/UI/stats state changes (used by MirrorService IPC). */
    interface StatusListener {
        void onStatusChanged(boolean userClosed);
    }

    private static MirrorSession instance;

    static synchronized MirrorSession get(Context c) {
        if (instance == null) instance = new MirrorSession(c.getApplicationContext());
        return instance;
    }

    static synchronized MirrorSession peek() { return instance; }

    static boolean allowedWebUrl(String scheme, String host) { return MirrorWebHost.allowedWebUrl(scheme, host); }
    static int[] computeModelSize(int longSidePx, int res, String aspect) { return MirrorQuality.computeModelSize(longSidePx, res, aspect); }
    static int trackFps(int trackType, int mainTrack, boolean wantLow, int visibleFps, String previewsMode) {
        return MirrorQuality.trackFps(trackType, mainTrack, wantLow, visibleFps, previewsMode);
    }

    private final SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService sigTxExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mirror-sig-tx"); t.setDaemon(true); return t;
    });
    final MirrorQuality quality;
    private final MirrorWebHost webHost;
    private final String uid;

    private volatile String pendingConnect;
    private String pendingOffer;
    private int pendingOfferGen;
    private long pendingOfferSeq;
    private Ui ui;

    private final Object sigStateLock = new Object();
    private final AtomicInteger sessionGen = new AtomicInteger();
    private final AtomicLong connectCount = new AtomicLong();
    private final AtomicReference<MirrorSignal> sigRef = new AtomicReference<>();
    private volatile String host;
    private volatile int port = SIGNAL_PORT;
    private volatile boolean connected, connecting, rpcReady, visible, lowQuality;
    private volatile boolean autoMirrorEnabled = true, autoMirrorUi;
    private volatile int autoMirrorPort = SIGNAL_PORT;
    private volatile StatusListener statusListener;
    volatile int requestedFps;
    volatile boolean decoding;
    private String lastTitle = "Not connected", lastSub = "", lastStatsTitle, lastStatsLine;
    private JSONObject lastButtons;
    private boolean lastKnown, lastResume, lastPcDriven;
    private String lastLabel = "", lastDev = "";
    private JSONArray lastStats = new JSONArray();
    private final Map<String, JSONObject> activeDialogs = new LinkedHashMap<>();

    private volatile boolean suppressed, waitingForWifi, reconnectPending, ending;
    private volatile long lastBroadcastMs, lastAutoTry;
    private volatile String lastGoodHostPort, lastConnectSource;
    private volatile int reconnectAttempt, autoFailCount;
    private final MirrorEnd end = new MirrorEnd(h);
    private volatile JSONObject pcKeys = new JSONObject();
    private volatile JSONObject lastParamsSync;
    private final Map<Integer, JSONObject> paramsSyncByProj = new HashMap<>();

    private final Runnable reconnectTask = this::runReconnect;

    private void runReconnect() {
        reconnectPending = false;
        if (suppressed || webHost.isHalted() || !autoEnabled() || connected || connecting) return;
        String target = lastGoodHostPort;
        if (target == null) return;
        if (!anyLanUp()) {
            waitingForWifi = true;
            status("Wi-Fi disconnected", "Turn Wi-Fi back on — mirror will reconnect automatically.");
            notifyStatus(false);
            return;
        }
        reconnectAttempt++;
        BLog.log("mirror_reconnect_try", "host", target, "attempt", reconnectAttempt);
        WebView w = webHost.getOrCreate();
        if (w == null) return;
        if (ui != null && w.getParent() == null) ui.onWebViewNeeded();
        if (!webHost.isPageReady()) { pendingConnect = target; notifyStatus(false); }
        else startSignal(target);
    }

    private final MirrorSignal.Listener signalListener = new MirrorSignal.Listener() {
        @Override public boolean isCurrent(MirrorSignal sig) { return sigRef.get() == sig; }
        @Override public boolean isRpcReady() { return rpcReady; }

        @Override public void onStatus(MirrorSignal sig, String title, String sub) {
            if (sigRef.get() != sig) return;
            h.post(() -> {
                if (sigRef.get() != sig) return;
                lastTitle = title;
                if (sub != null) lastSub = sub;
                if (ui != null) ui.onStatus(title, sub);
            });
        }
        @Override public void onError(MirrorSignal sig, String msg) {
            if (sigRef.get() != sig) return;
            h.post(() -> {
                if (sigRef.get() != sig) return;
                if (!rpcReady) end.reason = msg;
                lastTitle = "Creality Scan reported an error";
                if (msg != null) lastSub = msg;
                if (ui != null) ui.onStatus(lastTitle, msg);
            });
        }
        @Override public void onConnected(MirrorSignal sig, Runnable handshakeTimeout) {
            synchronized (sigStateLock) {
                if (sigRef.get() != sig) return;
                connected = true; connecting = false; waitingForWifi = false;
            }
            h.post(() -> {
                if (sigRef.get() != sig) return;
                reconnectPending = false;
                h.removeCallbacks(reconnectTask);
                h.postDelayed(handshakeTimeout, 15_000L);
                notifyStatus(false);
            });
        }
        @Override public void onCancelHandshakeTimeout(Runnable t) { h.removeCallbacks(t); h.post(() -> h.removeCallbacks(t)); }
        @Override public void onOfferSeen(MirrorSignal sig, String hostPort) { if (sigRef.get() == sig) lastGoodHostPort = hostPort; }
        @Override public void onOffer(MirrorSignal sig, String sdp, long offerSeq) {
            h.post(() -> {
                if (sigRef.get() != sig) return;
                if (!webHost.isPageReady() || !webHost.hasWebView()) {
                    pendingOffer = sdp; pendingOfferGen = sig.gen; pendingOfferSeq = offerSeq;
                    return;
                }
                webHost.evalNow("onOffer(" + MirrorWebHost.jsQuote(sdp) + "," + sig.gen + "," + offerSeq + ")");
            });
        }
        @Override public void onOfferWatchdogResetPc(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) {
            BLog.log("mirror_offer_watchdog", "action", "reset_pc", "host", sig.host, "elapsed_ms", elapsedMs);
            h.post(() -> {
                WebView w = webHost.current();
                if (sigRef.get() != sig || w == null || !webHost.isPageReady()) return;
                w.evaluateJavascript("mirrorResetOffer(" + MirrorWebHost.jsQuote(sdp) + "," + sig.gen + "," + offerSeq + ")", null);
                MirrorWebHost.replayCandidates(sig, w);
            });
        }
        @Override public void onOfferWatchdogRecreateWebView(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) {
            BLog.log("mirror_offer_watchdog", "action", "recreate_webview", "host", sig.host, "elapsed_ms", elapsedMs);
            h.post(() -> {
                if (sigRef.get() != sig) return;
                pendingOffer = sdp; pendingOfferGen = sig.gen; pendingOfferSeq = offerSeq;
                if (!webHost.recreate(ui != null) && ui != null) ui.onWebViewNeeded();
            });
        }
        @Override public void onOfferWatchdogAbort(MirrorSignal sig, long elapsedMs) {
            BLog.log("mirror_offer_watchdog", "action", "abort_signal", "host", sig.host, "elapsed_ms", elapsedMs);
        }
        @Override public void onCandidate(MirrorSignal sig, String cand, String mid, int idx) {
            h.post(() -> {
                if (sigRef.get() != sig || !webHost.isPageReady() || !webHost.hasWebView()) return;
                webHost.evalNow("onCandidate(" + MirrorWebHost.jsQuote(cand) + "," + MirrorWebHost.jsQuote(mid) + "," + idx + "," + sig.gen + ")");
            });
        }
        @Override
        public void onEnded(MirrorSignal sig, boolean everConnected, boolean pcClosed, boolean permDenied,
                            boolean wifiDropped, boolean closed, boolean aborted, String endTitle, String endSub) {
            synchronized (sigStateLock) {
                if (!sigRef.compareAndSet(sig, null)) return;
                ending = true; connected = false; connecting = false;
            }
            final boolean signalEligible = !closed && !pcClosed && !permDenied && (everConnected || reconnectAttempt > 0 || wifiDropped);
            final String whyTitle = endTitle != null ? endTitle : (aborted ? (wifiDropped ? "Wi-Fi disconnected" : "Disconnected") : null);
            final String whySub = endTitle != null ? endSub : (aborted ? (wifiDropped ? "Turn Wi-Fi back on, then tap Reconnect." : "Connection interrupted.") : null);
            h.post(() -> {
                if (sig.gen == sessionGen.get()) ending = false;
                if (sigRef.get() != null || pendingConnect != null || sig.gen != sessionGen.get()) return;
                webHost.evalNow("mirrorClose(" + sessionGen.incrementAndGet() + ")");
                resetSessionState();
                if (signalEligible && !suppressed && !webHost.isHalted() && autoEnabled() && lastGoodHostPort != null) {
                    if (!anyLanUp()) {
                        waitingForWifi = true;
                        status("Wi-Fi disconnected", "Turn Wi-Fi back on — mirror will reconnect automatically.");
                    } else scheduleReconnect(whyTitle != null ? whyTitle : "Disconnected");
                } else {
                    waitingForWifi = false;
                    boolean refusedClose = pcClosed && end.reason != null;
                    boolean autoExhausted = !everConnected && !closed && !aborted
                            && "auto (broadcast)".equals(lastConnectSource) && ++autoFailCount >= 4;
                    if (refusedClose || autoExhausted) {
                        suppressed = true; lastBroadcastMs = SystemClock.elapsedRealtime();
                        if (autoExhausted) BLog.log("mirror_auto_suppressed", "host", sig.host, "fails", autoFailCount);
                    }
                    if ((!suppressed || refusedClose) && (pcClosed || !closed) && whyTitle != null) status(whyTitle, end.withReason(whySub));
                }
                notifyStatus(false);
            });
            BLog.log("mirror_session_end", "host", sig.host, "why", whyTitle, "reconnect", signalEligible && !suppressed);
        }
    };

    private MirrorSession(Context app) {
        this.prefs = MirrorIpc.mirrorPrefs(app);
        this.quality = new MirrorQuality(app, prefs);
        String u = prefs.getString("mirror_uid", null);
        if (u == null) {
            u = "diy-bridge-" + UUID.randomUUID().toString().substring(0, 8);
            prefs.edit().putString("mirror_uid", u).apply();
        }
        this.uid = u;
        this.webHost = new MirrorWebHost(app, h, new MirrorWebHost.Callbacks() {
            @Override public MirrorJsBridge jsBridge() { return new MirrorJsBridge(MirrorSession.this, app); }
            @Override public String uid() { return uid; }
            @Override public boolean isVisible() { return visible; }
            @Override public String pillJs() { return quality.pillJs(quality.visibleFps()); }
            @Override public void pushDisplayPrefs() { MirrorSession.this.pushDisplayPrefs(); }

            @Override public void onWebViewUnavailable() {
                status("Mirror needs Android's WebView", "Enable or update it in Android's settings, then tap ⋮ → Reconnect.");
            }

            @Override
            public void onRenderProcessGone(ViewGroup parent, int idx, ViewGroup.LayoutParams lp,
                                            boolean didCrash, boolean halted, long backoffMs) {
                boolean wasLive;
                String target;
                MirrorSignal s;
                synchronized (sigStateLock) {
                    wasLive = connected || connecting || pendingConnect != null || reconnectPending;
                    target = (connected || connecting) ? hostPort()
                            : (pendingConnect != null ? pendingConnect : lastGoodHostPort);
                    sessionGen.incrementAndGet();
                    pendingConnect = null; pendingOffer = null; pendingOfferSeq = 0;
                    reconnectPending = false; connecting = false; connected = false;
                    s = sigRef.getAndSet(null);
                }
                h.removeCallbacks(reconnectTask);
                if (s != null) s.close(sigTxExec);
                resetSessionState();
                if (halted) {
                    status(didCrash ? "Mirror renderer crashed repeatedly" : "Mirror paused: the phone is low on memory",
                            didCrash ? "Tap ⋮ → Reconnect to try again."
                                    : "Close other apps, then tap ⋮ → Reconnect. The bridge keeps running.");
                    if (ui != null) ui.onWebViewNeeded();
                    notifyStatus(false);
                    return;
                }
                if (wasLive && !suppressed && target != null) {
                    // Always mount a lightweight placeholder during backoff so OOM kills don't respawn Chromium at t=0.
                    if (ui != null) MirrorWebHost.insertPlaceholder(parent, idx, lp);
                    status("Mirror renderer restarted", "Reconnecting to " + target + "…");
                    final String t = target;
                    webHost.scheduleRecovery(() -> {
                        if (!suppressed && !webHost.isHalted() && !connected && !connecting && pendingConnect == null)
                            connect(t, "webview-recovery");
                    }, backoffMs);
                } else {
                    if (ui != null) MirrorWebHost.insertPlaceholder(parent, idx, lp);
                    status("Mirror renderer restarted", "Tap Reconnect to resume.");
                }
                notifyStatus(false);
            }

            @Override public void onPageFinished(WebView v) {
                if (pendingConnect != null) { String p = pendingConnect; pendingConnect = null; startSignal(p); }
                else if (pendingOffer != null && sigRef.get() != null && pendingOfferGen == sessionGen.get()) {
                    String sdp = pendingOffer; int g = pendingOfferGen; long seq = pendingOfferSeq;
                    pendingOffer = null; pendingOfferSeq = 0;
                    v.evaluateJavascript("onOffer(" + MirrorWebHost.jsQuote(sdp) + "," + g + "," + seq + ")", null);
                    MirrorSignal curSig = sigRef.get();
                    if (curSig != null && curSig.gen == g) MirrorWebHost.replayCandidates(curSig, v);
                }
            }
        });
    }

    // ------------------------------------------------------------------ state & facades
    boolean isActive() { return connected; }
    boolean isConnecting() { return (connecting || pendingConnect != null) && !connected; }
    boolean isWaitingForWifi() { return waitingForWifi && !connected; }
    boolean isReconnecting() { return !connected && !connecting && reconnectPending && lastGoodHostPort != null && !suppressed; }
    boolean isVisible() { return visible; }
    boolean isUiAttachedOrVisible() { return visible || ui != null; }
    boolean isSuppressed() { return suppressed; }
    long connectCount() { return connectCount.get(); }
    boolean isLowQuality() { return lowQuality; }
    boolean hasWebView() { return webHost.hasWebView(); }
    boolean isStaleGen(int gen) { return gen != sessionGen.get(); }
    String currentHost() { return host; }
    String hostPort() { return host == null ? null : port == SIGNAL_PORT ? host : host + ":" + port; }
    String reconnectTarget() { String hp = hostPort(); return hp != null ? hp : lastGoodHostPort; }
    double kbps() { return quality.kbps(); }

    boolean autoEnabled() { return autoMirrorEnabled; }
    void setAutoEnabled(boolean on) {
        autoMirrorEnabled = on;
        if (!on) h.post(() -> {
            waitingForWifi = false;
            reconnectPending = false;
            h.removeCallbacks(reconnectTask);
            notifyStatus(false);
        });
    }

    void applyRemoteConfig(boolean autoOn, boolean autoUiOn, int portVal) {
        autoMirrorUi = autoUiOn;
        autoMirrorPort = portVal > 0 ? portVal : SIGNAL_PORT;
        if (autoMirrorEnabled != autoOn) setAutoEnabled(autoOn);
    }

    void setStatusChangedListener(StatusListener listener) { statusListener = listener; }
    void notifyStatus(boolean userClosed) { StatusListener l = statusListener; if (l != null) l.onStatusChanged(userClosed); }

    boolean adaptSetting() { return quality.adaptSetting(); }
    int fpsSetting() { return quality.fpsSetting(); }
    int resSetting() { return quality.resSetting(); }
    String aspectSetting() { return quality.aspectSetting(); }
    String previewsSetting() { return quality.previewsSetting(); }
    boolean glowEnabled() { return quality.glowEnabled(); }
    boolean hapticsEnabled() { return quality.hapticsEnabled(); }
    void setHapticsEnabled(boolean on) { quality.setHapticsEnabled(on); }
    int[] modelSize(int res) { return quality.modelSize(res); }
    int[] modelSize(int res, String aspect) { return quality.modelSize(res, aspect); }
    int visibleFps() { return quality.visibleFps(); }
    int visibleRes() { return quality.visibleRes(); }

    void setPreviewsSetting(String mode) { quality.savePreviewsSetting(mode); h.post(() -> { pushDisplayPrefs(); applyQuality(true); }); }
    void setGlowEnabled(boolean on) { quality.setGlowEnabled(on); h.post(this::pushDisplayPrefs); }
    void pushDisplayPrefs() { webHost.eval(quality.displayPrefsJs()); }
    void setMirrorQuality(boolean adapt, int fps, int res) { setMirrorQuality(adapt, fps, res, aspectSetting(), previewsSetting()); }

    void setMirrorQuality(boolean adapt, int fps, int res, String aspect, String previews) {
        quality.saveSettingsPrefs(adapt, fps, res, aspect, previews);
        h.post(() -> {
            boolean sizeChanged = quality.resetAutoAndCheckSizeChanged(aspect);
            pushDisplayPrefs();
            String hp = hostPort();
            if (sizeChanged && hp != null && (connected || connecting)) connect(hp, "resolution");
            else applyQuality(true);
            notifyStatus(false);
        });
    }

    // ------------------------------------------------------------------ WebView & UI binding
    void setLayoutFlags(boolean compact, boolean immersive) { webHost.setLayoutFlags(compact, immersive); }
    void attach(ViewGroup parent, ViewGroup.LayoutParams lp) { webHost.attach(parent, lp); }
    void detachWeb() { webHost.detach(); }
    void detachWeb(Ui owner) { if (owner == null || ui == null || ui == owner) webHost.detach(); }

    void setUi(Ui u) {
        ui = u;
        if (u != null) {
            u.onStatus(lastTitle, lastSub);
            if (decoding && lastStatsTitle != null) u.onStats(lastStatsTitle, lastStatsLine, true);
            if (lastButtons != null || lastKnown) u.onButtons(lastButtons, lastKnown, lastResume, lastPcDriven);
            u.onScanLabel(lastLabel);
            u.onScanStats(lastStats, lastDev);
            for (JSONObject dlg : activeDialogs.values()) u.onDialog(dlg);
        }
        notifyStatus(false);
    }

    void clearUi(Ui owner) { if (owner == null || ui == owner) { ui = null; notifyStatus(false); } }
    void dismissDialog(String id) { if (id != null && !id.isEmpty()) h.post(() -> activeDialogs.remove(id)); }

    void pageNote(String slot, String text, int level) {
        webHost.eval("setNote(" + MirrorWebHost.jsQuote(slot) + "," + MirrorWebHost.jsQuote(text == null ? "" : text) + "," + level + ")");
    }

    void pageLink(List<String[]> cells) { webHost.eval(MirrorQuality.linkCellsJs(cells)); }

    private void status(String title, String sub) {
        h.post(() -> {
            lastTitle = title;
            if (sub != null) lastSub = sub;
            if (ui != null) ui.onStatus(title, sub);
        });
    }

    // ------------------------------------------------------------------ connect / reconnect / close
    void connect(String hostPort, String source) {
        h.post(() -> {
            boolean userExplicit = "manual".equals(source) || "reconnect".equals(source)
                    || "dashboard".equals(source) || "intent".equals(source);
            boolean recovery = "webview-recovery".equals(source);
            if (webHost.isHalted() && !userExplicit) return;
            if ("auto (broadcast)".equals(source)
                    && (suppressed || !autoEnabled() || connected || connecting || pendingConnect != null
                        || reconnectPending || ending || webHost.isRecoveryPending()))
                return;
            BLog.log("mirror_connect", "host", hostPort, "source", source);
            lastConnectSource = source;
            if (userExplicit) { webHost.clearCrashState(); autoFailCount = 0; }
            if (!recovery) {
                end.reason = null;
                reconnectAttempt = 0;
            }
            suppressed = false;
            waitingForWifi = false;
            reconnectPending = false;
            pendingOffer = null;
            pendingOfferSeq = 0;
            h.removeCallbacks(reconnectTask);
            webHost.cancelRecovery();
            WebView w = webHost.getOrCreate();
            if (w == null) return;
            if (ui != null && w.getParent() == null) ui.onWebViewNeeded();
            if (!webHost.isPageReady()) {
                pendingConnect = hostPort;
                notifyStatus(false);
            } else startSignal(hostPort);
        });
    }

    private void startSignal(String hostPort) {
        if (!webHost.hasWebView()) { pendingConnect = hostPort; return; }
        String hh = MirrorSignal.stripPort(hostPort);
        int pt = MirrorSignal.parsePort(hostPort);
        resetSessionState();
        MirrorSignal old, s;
        int gen;
        synchronized (sigStateLock) {
            gen = sessionGen.incrementAndGet();
            old = sigRef.getAndSet(null);
            connected = false;
            connecting = true;
            host = hh;
            port = pt;
            s = new MirrorSignal(hh, pt, gen, signalListener);
            sigRef.set(s);
        }
        if (old != null) old.close(sigTxExec);
        webHost.evalNow("mirrorClose(" + gen + ")");
        connectCount.incrementAndGet();
        notifyStatus(false);
        new Thread(s, "mirror-signal").start();
    }

    /** The user opened Mirror again: clears suppression and resets crash halts for a fresh try. */
    boolean onOpened() { suppressed = false; autoFailCount = 0; if (!webHost.isHalted()) return false; webHost.clearCrashState(); return true; }

    private void resetSessionState() {
        end.cancelClosedCheck();
        pcKeys = new JSONObject(); lastParamsSync = null; paramsSyncByProj.clear();
        connected = false; rpcReady = false; lowQuality = false; decoding = false;
        lastStatsTitle = null; lastButtons = null; lastKnown = false;
        lastLabel = ""; lastDev = ""; lastStats = new JSONArray();
        activeDialogs.clear();
        quality.setPcLoading(false);
        quality.resetStats();
        if (ui != null) ui.onSessionReset();
    }

    void close() {
        suppressed = true;
        h.post(() -> {
            MirrorSignal s;
            int gen;
            synchronized (sigStateLock) {
                suppressed = true; waitingForWifi = false; reconnectPending = false; reconnectAttempt = 0;
                lastGoodHostPort = null; pendingConnect = null; pendingOffer = null; pendingOfferSeq = 0;
                gen = sessionGen.incrementAndGet();
                s = sigRef.getAndSet(null);
                connecting = false; connected = false;
            }
            h.removeCallbacks(reconnectTask);
            webHost.cancelRecovery();
            lastBroadcastMs = SystemClock.elapsedRealtime();
            BLog.log("mirror_close", "host", host);
            if (s != null) s.close(sigTxExec);
            webHost.evalNow("mirrorClose(" + gen + ")");
            resetSessionState();
            status("Closed", "Auto-connect waits until Creality Scan's Mobile connection is reopened.");
            notifyStatus(true);
        });
    }

    private static boolean anyLanUp() {
        boolean[] up = Bridge.networksUp();
        return up[0] || up[1] || up[2];
    }

    private void scheduleReconnect(String why) {
        if (suppressed || !autoEnabled() || lastGoodHostPort == null) return;
        if (!anyLanUp()) {
            waitingForWifi = true;
            status("Wi-Fi disconnected", "Turn Wi-Fi back on — mirror will reconnect automatically.");
            notifyStatus(false);
            return;
        }
        if (reconnectAttempt >= MirrorEnd.MAX_RECONNECT_ATTEMPTS) {
            waitingForWifi = false;
            reconnectPending = false;
            reconnectAttempt = 0;
            suppressed = true;                   // wait for the user, or for Mobile connection to be reopened (>4 s gap)
            long now = SystemClock.elapsedRealtime();
            if (lastBroadcastMs > 0 && now - lastBroadcastMs <= 4000L) lastBroadcastMs = now;
            status("Disconnected", end.reason != null ? end.withReason("Tap ⋮ → Reconnect to try again")
                    : "Could not reconnect to " + lastGoodHostPort + ". Tap ⋮ → Reconnect or reopen Mobile connection.");
            notifyStatus(false);
            return;
        }
        waitingForWifi = false;
        long delay = MirrorEnd.reconnectDelayMs(reconnectAttempt);
        BLog.log("mirror_reconnect_scheduled", "host", lastGoodHostPort, "attempt", reconnectAttempt + 1, "delay_ms", delay, "why", why);
        status("Reconnecting to " + lastGoodHostPort + "…",
                end.withReason("Attempt " + (reconnectAttempt + 1) + " in " + (delay / 1000) + " s"));
        reconnectPending = true;
        h.removeCallbacks(reconnectTask);
        h.postDelayed(reconnectTask, delay);
        notifyStatus(false);
    }

    void onWifiLost() { onWifiLost(null); }

    String targetHost() {
        String hNow = host;
        return hNow != null ? hNow : MirrorSignal.stripPort(lastGoodHostPort);
    }

    void onWifiLost(java.util.function.Predicate<String> peerMatch) {
        boolean checkedOffMain = false;
        if (peerMatch != null && Looper.myLooper() != Looper.getMainLooper()) {
            if (suppressed) return;
            String hNow = targetHost();
            if (hNow != null) {
                checkedOffMain = true;
                if (!peerMatch.test(hNow)) return;
            }
        }
        final boolean alreadyMatched = checkedOffMain;
        h.post(() -> {
            if (suppressed) return;
            if (!connected && !connecting && !reconnectPending && reconnectAttempt == 0 && lastGoodHostPort == null) return;
            if (!alreadyMatched && peerMatch != null) {
                String hNow = targetHost();
                if (hNow != null && !peerMatch.test(hNow)) return;
            }
            boolean canAuto = autoEnabled();
            waitingForWifi = canAuto;
            reconnectPending = false;
            h.removeCallbacks(reconnectTask);
            BLog.log("mirror_wifi_lost", "host", lastGoodHostPort, "auto", canAuto);
            MirrorSignal s = sigRef.get();
            if (s != null) s.abort(true);
            else if (canAuto) status("Wi-Fi disconnected", "Turn Wi-Fi back on — mirror will reconnect automatically.");
            else status("Wi-Fi disconnected", "Turn Wi-Fi back on, then tap Reconnect.");
            notifyStatus(false);
        });
    }

    void onWifiReconnected() {
        h.post(() -> {
            if (!autoEnabled()) { waitingForWifi = false; notifyStatus(false); return; }
            if (suppressed || webHost.isHalted() || connected || connecting) return;
            if (!waitingForWifi && lastGoodHostPort == null) return;
            waitingForWifi = false;
            reconnectAttempt = 0;
            h.removeCallbacks(reconnectTask);
            final String target = lastGoodHostPort;
            if (target == null) return;
            BLog.log("mirror_wifi_reconnect", "host", target);
            status("Wi-Fi back — reconnecting…", target);
            reconnectPending = true;
            h.postDelayed(reconnectTask, 800);
            notifyStatus(false);
        });
    }

    void onBroadcast(String ip, boolean bridgeWatch) {
        long now = SystemClock.elapsedRealtime();
        boolean gap = lastBroadcastMs == 0 || now - lastBroadcastMs > 4000;
        lastBroadcastMs = now;
        if (suppressed && gap) {
            suppressed = false;
            BLog.log("mirror_auto_rearmed", "host", ip);
        }
        if (suppressed) notifyStatus(false);     // the main process still forwards broadcasts: it has to know
        if (suppressed || webHost.isHalted() || !autoEnabled() || connected || connecting
                || pendingConnect != null || reconnectPending || ending || webHost.isRecoveryPending()) return;
        if (webHost.lastFailMs() > 0 && now - webHost.lastFailMs() < 30_000L) return;
        if (!bridgeWatch && !autoMirrorUi) return;
        String activePeer = MirrorService.activeControlPeer();
        if (activePeer != null && !activePeer.equals(ip)) {
            BLog.log("mirror_broadcast_ignored", "host", ip, "active_peer", activePeer);
            return;
        }
        if (end.throttleBroadcast(reconnectPending, now, lastAutoTry, autoFailCount)) return;
        lastAutoTry = now;
        int ap = autoMirrorPort;
        connect(ap == SIGNAL_PORT ? ip : ip + ":" + ap, "auto (broadcast)");
    }

    JSONObject pcKeys() { return pcKeys; }
    JSONObject paramsSync() { return lastParamsSync; }
    Map<Integer, JSONObject> paramsSyncByProj() { return paramsSyncByProj; }

    int activeProjection() { return MirrorProtocol.activeProjection(lastParamsSync, pcKeys); }
    void rpc(String method, JSONObject params) { rpcJson(method, params); }
    void rpc(String method, JSONArray params) { rpcJson(method, params); }
    void rpc(String method) { rpcJson(method, null); }

    private void rpcJson(String method, Object params) {
        if (!connected) { status("Not connected", "Connect to Creality Scan first"); return; }
        webHost.eval(params == null ? "rpcNotify(" + MirrorWebHost.jsQuote(method) + ")"
                : "rpcNotify(" + MirrorWebHost.jsQuote(method) + "," + MirrorWebHost.jsJson(String.valueOf(params)) + ")");
        if (params == null) BLog.log("mirror_cmd", "method", method);
        else BLog.log("mirror_cmd", "method", method, "params", String.valueOf(params));
    }

    void setVisible(boolean v) { setVisible(null, v); }

    void setVisible(Ui owner, boolean v) {
        h.post(() -> {
            if (!v && owner != null && ui != null && ui != owner) return;
            boolean wasVisible = visible;
            visible = v;
            if (v && !wasVisible) quality.quietAuto(6_000);
            webHost.evalIfReadyNow("window.setPageVisible && setPageVisible(" + v + ")");
            applyQuality(false);
            notifyStatus(false);
        });
    }

    private void applyQuality(boolean force) {
        if (!rpcReady) { if (visible) webHost.eval(quality.pillJs(quality.visibleFps())); return; }
        boolean wantLow = !visible;
        if (wantLow == lowQuality && !force) return;
        lowQuality = wantLow;
        double scale = 1.0;
        int visFps = quality.visibleFps();
        String prev = quality.previewsSetting();
        int main = quality.mainTrack;
        for (int t : new int[]{1, 2, 4}) {
            int tfps = MirrorQuality.trackFps(t, main, wantLow, visFps, prev);
            double q = wantLow || (t != main && PREVIEWS_OFF.equals(prev)) ? 0.5 : 1.0;
            webHost.eval(String.format(Locale.US, "rpcNotify('stream.quality',{TextureType:%d,ScaleFactor:%.2f,FrameRate:%d,QualityFactor:%.2f})",
                    t, scale, tfps, q));
        }
        requestedFps = wantLow ? 2 : visFps;
        if (!wantLow) webHost.eval(quality.pillJs(visFps));
        BLog.log("mirror_quality", "mode", wantLow ? "low (hidden)" : "normal (visible)", "fps", requestedFps,
                "res", wantLow ? null : (Object) quality.visibleRes(), "aspect", wantLow ? null : quality.aspectSetting(),
                "previews", wantLow ? null : prev,
                "setting", wantLow ? null : (quality.adaptSetting() ? "auto up to " : "fixed ") + quality.fpsSetting() + " fps " + quality.resSetting() + "%");
    }

    // ------------------------------------------------------------------ callbacks from MirrorJsBridge
    void onJsStatus(String state, String text, int gen) {
        if (isStaleGen(gen)) return;
        if ("init".equals(state)) h.post(() -> {
            if (isStaleGen(gen)) return;
            rpcReady = true;
            reconnectAttempt = 0; autoFailCount = 0;
            end.reason = null;
            String hp = hostPort();
            if (hp != null) {
                lastGoodHostPort = hp;
                prefs.edit().putString("mirror_host", hp).apply();
            }
            applyQuality(true);
            notifyStatus(false);
        });
        // Only "init" ends a row of reconnects: Creality Scan can still refuse the phone after "media".
        if ("offer".equals(state)) h.post(() -> { if (!isStaleGen(gen)) end.cancelClosedCheck(); });
        boolean terminal = "closed".equals(state) || "error".equals(state) || "failed".equals(state);
        if (terminal) {
            h.post(() -> {
                if (isStaleGen(gen)) return;
                if ("error".equals(state)) { if (!rpcReady) { end.reason = text; decoding = false; } }
                else { decoding = false; rpcReady = false; }
            });
            MirrorSignal s = sigRef.get();
            if (s != null && s.gen == gen) {
                if ("failed".equals(state)) { s.abort(!anyLanUp()); return; }
                // "error" keeps the connection: the reason stays readable and the offer watchdog can still help
                if ("closed".equals(state))
                    h.post(() -> end.onClosed(() -> sigRef.get() == s && !isStaleGen(gen), () -> s.abort(!anyLanUp())));
            }
        }
        final String title = MirrorEnd.statusTitle(state);
        if (decoding && !terminal) return;
        h.post(() -> {
            if (isStaleGen(gen)) return;
            String sub = "closed".equals(state) ? end.withReason(text) : text;
            lastTitle = title;
            if (sub != null) lastSub = sub;
            if (ui != null) ui.onStatus(title, sub);
        });
    }

    void onJsPcState(int gen, JSONObject b, boolean known, boolean resume, boolean pcDriven,
                     String label, String dev, JSONArray stats) {
        h.post(() -> {
            if (isStaleGen(gen)) return;
            lastLabel = label; lastStats = stats; lastDev = dev;
            lastButtons = b; lastKnown = known; lastResume = resume; lastPcDriven = pcDriven;
            if (ui != null) {
                ui.onScanLabel(label);
                ui.onScanStats(stats, dev);
                ui.onButtons(b, known, resume, pcDriven);
            }
        });
    }

    void onJsSendAnswer(String sdp, int gen, long offerSeq) {
        if (isStaleGen(gen)) return;
        final MirrorSignal s = sigRef.get();
        if (s != null && s.gen == gen) sigTxExec.execute(() -> s.answer(sdp, offerSeq));
    }

    void onJsSendCandidate(String c, String mid, int idx, int gen) {
        if (isStaleGen(gen)) return;
        final MirrorSignal s = sigRef.get();
        if (s != null && s.gen == gen) sigTxExec.execute(() -> s.candidate(c, mid, idx));
    }

    void onJsRpcIn(int gen, String method, JSONObject p) {
        switch (method) {
            case "notification": h.post(() -> { if (!isStaleGen(gen) && ui != null) ui.onNotification(p); }); break;
            case "loading": h.post(() -> {
                if (isStaleGen(gen)) return;
                boolean vis = p.optBoolean("IsVisible");
                quality.setPcLoading(vis);
                quality.quietAuto(10_000);
                if (ui != null) ui.onLoading(vis);
            }); break;
            case "dialog": h.post(() -> {
                if (isStaleGen(gen)) return;
                String id = p.optString("DialogId");
                if (id.isEmpty()) return;
                if (p.optBoolean("IsVisible")) {
                    if (activeDialogs.containsKey(id) || activeDialogs.size() < 4) activeDialogs.put(id, p);
                } else activeDialogs.remove(id);
                if (ui != null) ui.onDialog(p);
            }); break;
            case "scan.paramsSync": {
                final JSONObject dd = p.optJSONObject("DicDatas");
                if (dd != null) h.post(() -> {
                    if (isStaleGen(gen)) return;
                    lastParamsSync = dd;
                    MirrorProtocol.cacheModeSync(paramsSyncByProj, dd);
                    if (ui != null) ui.onPcKeys();
                });
                break;
            }
            default: break;
        }
    }

    void onJsLayoutSaved() { h.post(() -> { if (!PREVIEWS_FULL.equals(quality.previewsSetting())) applyQuality(true); }); }

    void onJsStateKey(int gen, String key, Object val) {
        h.post(() -> {
            if (isStaleGen(gen)) return;
            if ("ScanStatus".equals(key) || "StateMachineState".equals(key)) quality.quietAuto(10_000);
            try { if (key != null && (pcKeys.has(key) || pcKeys.length() < 64)) pcKeys.put(key, val); }
            catch (Exception ignored) { }
            if (ui != null) ui.onPcKeys();
        });
    }

    void onJsFpsMenu() { h.post(() -> { if (ui != null) ui.onMirrorFpsMenu(); }); }

    void onJsStats(int gen, MirrorQuality.StatsResult res) {
        if (res.doAuto) {
            h.post(() -> {
                if (isStaleGen(gen)) return;
                int what = quality.stepAuto(res.worstFreezeMs, res.at, visible, lowQuality, rpcReady);
                String hp = hostPort();
                if (what == MirrorAuto.RES_CHANGED && hp != null) connect(hp, "auto resolution");
                else if (what != MirrorAuto.NONE) applyQuality(true);
            });
        }
        h.post(() -> {
            if (isStaleGen(gen) || !connected || end.reason != null) return;
            String title;
            if (res.live > 0) {
                decoding = true;
                title = "Connected · " + res.live + (res.live == 1 ? " stream" : " streams");
            } else if (decoding) title = "Connected · no video (Creality Scan idle?)";
            else title = null;
            if (title != null) { lastStatsTitle = title; lastStatsLine = res.line; lastTitle = title; lastSub = res.line; }
            if (ui != null) ui.onStats(title, res.line, decoding);
            notifyStatus(false);
        });
    }
}
