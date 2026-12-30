package com.crroar.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Process-boundary IPC contracts and JSON snapshot codecs between the main bridge process
 * ({@code com.crroar.bridge}) and the isolated Mirror WebView process ({@code :mirror}).
 * <p>
 * Pure Java / {@link org.json} codecs with zero {@code android.webkit} references so the main process
 * never loads Chromium and all serialization paths are JVM unit-testable.
 */
final class MirrorIpc {
    private MirrorIpc() {}

    static final int MSG_REGISTER_CLIENT = 1;
    static final int MSG_BRIDGE_SNAP = 2;
    static final int MSG_CONFIG = 3;
    static final int MSG_BROADCAST = 4;
    static final int MSG_WIFI_LOST = 5;
    static final int MSG_WIFI_RECONNECTED = 6;
    static final int MSG_FLUSH_LOGS = 7;
    static final int MSG_MIRROR_STATUS = 8;
    static final int MSG_FLUSH_DONE = 9;
    static final int MSG_REGISTER_MIRROR = 10;
    static final int MSG_REQUEST_SNAP = 11;

    static final String KEY_JSON = "json";
    static final String KEY_IP = "ip";
    static final String KEY_BRIDGE_WATCH = "bridge_watch";
    static final String KEY_AUTO_MIRROR = "auto_mirror";
    static final String KEY_AUTO_MIRROR_UI = "auto_mirror_ui";
    static final String KEY_AUTO_PORT = "auto_port";
    static final String KEY_SESSION_STATS = "session_stats";
    static final String KEY_FLUSH_ID = "flush_id";

    static final String MIRROR_PREFS_NAME = "mirror";
    private static final String KEY_MIGRATED = "_migrated_v1";

    private static final String[] MIRROR_STRING_PREFS = {
            "mirror_uid", "mirror_host", "mirror_aspect", "mirror_previews", "mirror_layout"
    };
    private static final String[] MIRROR_BOOL_PREFS = {
            "mirror_collapsed", "mirror_immersive", "mirror_bright",
            "mirror_adapt", "mirror_glow", "mirror_haptics"
    };
    private static final String[] MIRROR_INT_PREFS = {
            "mirror_fps", "mirror_res"
    };

    /**
     * Snapshot of main-process bridge state sent to {@code :mirror} so the Mirror HUD, link stats,
     * discovery helper, scanner fallback name, and Session stats dialog work without cross-process
     * static access to {@link BridgeService}.
     */
    static final class BridgeSnap {
        /** A launch intent's snapshot older than this only counts for its settings (Android hands old intents out again). */
        static final long SEED_MAX_AGE_MS = 10_000L;

        boolean bridgeRunning;
        Dash.Snap dash;
        String activePeer;
        String recentBroadcastHost;
        String bridgePeer;
        String sessionStatsSummary;
        boolean autoMirror = true;
        boolean autoMirrorUi;
        int autoMirrorPort = MirrorSignal.SIGNAL_PORT;
        boolean showWhenLocked;
        long timestampMs;

        /**
         * What is still true once the bridge can't be heard: the settings and the last session's stats. Without this
         * the Mirror screen would go on showing the last streams and link of a bridge that has stopped.
         */
        BridgeSnap withoutBridge() {
            BridgeSnap s = new BridgeSnap();
            s.sessionStatsSummary = sessionStatsSummary;
            s.autoMirror = autoMirror;
            s.autoMirrorUi = autoMirrorUi;
            s.autoMirrorPort = autoMirrorPort;
            s.showWhenLocked = showWhenLocked;
            s.timestampMs = timestampMs;
            return s;
        }

        String toJson() {
            try {
                JSONObject j = new JSONObject();
                j.put("running", bridgeRunning);
                if (activePeer != null) j.put("activePeer", activePeer);
                if (recentBroadcastHost != null) j.put("recentBroadcastHost", recentBroadcastHost);
                if (bridgePeer != null) j.put("bridgePeer", bridgePeer);
                if (sessionStatsSummary != null) j.put("sessionStatsSummary", sessionStatsSummary);
                j.put("autoMirror", autoMirror);
                j.put("autoMirrorUi", autoMirrorUi);
                j.put("autoMirrorPort", autoMirrorPort);
                j.put("showWhenLocked", showWhenLocked);
                j.put("timestampMs", timestampMs);
                if (dash != null) j.put("dash", dashToJson(dash));
                return j.toString();
            } catch (JSONException e) {
                return "{}";
            }
        }

        static BridgeSnap fromJson(String json) {
            BridgeSnap bs = new BridgeSnap();
            if (json == null || json.isEmpty()) return bs;
            try {
                JSONObject j = new JSONObject(json);
                bs.bridgeRunning = j.optBoolean("running");
                bs.activePeer = optNullableString(j, "activePeer");
                bs.recentBroadcastHost = optNullableString(j, "recentBroadcastHost");
                bs.bridgePeer = optNullableString(j, "bridgePeer");
                bs.sessionStatsSummary = optNullableString(j, "sessionStatsSummary");
                bs.autoMirror = j.optBoolean("autoMirror", true);
                bs.autoMirrorUi = j.optBoolean("autoMirrorUi", false);
                bs.autoMirrorPort = j.optInt("autoMirrorPort", MirrorSignal.SIGNAL_PORT);
                bs.showWhenLocked = j.optBoolean("showWhenLocked", false);
                bs.timestampMs = j.optLong("timestampMs", 0L);
                JSONObject dj = j.optJSONObject("dash");
                if (dj != null) bs.dash = dashFromJson(dj);
            } catch (JSONException ignored) {
            }
            return bs;
        }
    }

    /**
     * Snapshot of {@code :mirror} session status sent back to the main process for
     * {@link DashboardHeader}, {@link ScannerDiagnostics}, {@link NetworkMonitor}, and
     * {@link SessionStats#mirrorConnects}.
     */
    static final class MirrorStatusSnap {
        int pid;
        boolean active;
        boolean connecting;
        boolean reconnecting;
        boolean waitingForWifi;
        boolean suppressed;
        boolean userClosed;
        boolean uiVisible;
        boolean decoding;
        int requestedFps;
        long kbps;
        boolean adapt = true;
        int fpsSetting = 30;
        int resSetting = 100;
        String aspect = MirrorQuality.ASPECT_16_9;
        String previews = MirrorQuality.PREVIEWS_FULL;
        int activeProjection = -1;
        String targetHost;
        long connectCount;

        boolean isBusy() {
            return active || connecting || reconnecting || waitingForWifi || uiVisible;
        }

        String toJson() {
            try {
                JSONObject j = new JSONObject();
                j.put("pid", pid);
                j.put("active", active);
                j.put("connecting", connecting);
                j.put("reconnecting", reconnecting);
                j.put("waitingForWifi", waitingForWifi);
                j.put("suppressed", suppressed);
                j.put("userClosed", userClosed);
                j.put("uiVisible", uiVisible);
                j.put("decoding", decoding);
                j.put("requestedFps", requestedFps);
                j.put("kbps", kbps);
                j.put("adapt", adapt);
                j.put("fpsSetting", fpsSetting);
                j.put("resSetting", resSetting);
                j.put("aspect", aspect != null ? aspect : MirrorQuality.ASPECT_16_9);
                j.put("previews", previews != null ? previews : MirrorQuality.PREVIEWS_FULL);
                j.put("activeProjection", activeProjection);
                if (targetHost != null) j.put("targetHost", targetHost);
                j.put("connectCount", connectCount);
                return j.toString();
            } catch (JSONException e) {
                return "{}";
            }
        }

        static MirrorStatusSnap fromJson(String json) {
            MirrorStatusSnap ms = new MirrorStatusSnap();
            if (json == null || json.isEmpty()) return ms;
            try {
                JSONObject j = new JSONObject(json);
                ms.pid = j.optInt("pid", 0);
                ms.active = j.optBoolean("active");
                ms.connecting = j.optBoolean("connecting");
                ms.reconnecting = j.optBoolean("reconnecting");
                ms.waitingForWifi = j.optBoolean("waitingForWifi");
                ms.suppressed = j.optBoolean("suppressed");
                ms.userClosed = j.optBoolean("userClosed");
                ms.uiVisible = j.optBoolean("uiVisible");
                ms.decoding = j.optBoolean("decoding");
                ms.requestedFps = j.optInt("requestedFps");
                ms.kbps = j.optLong("kbps");
                ms.adapt = j.optBoolean("adapt", true);
                ms.fpsSetting = j.optInt("fpsSetting", 30);
                ms.resSetting = j.optInt("resSetting", 100);
                ms.aspect = j.optString("aspect", MirrorQuality.ASPECT_16_9);
                ms.previews = j.optString("previews", MirrorQuality.PREVIEWS_FULL);
                ms.activeProjection = j.optInt("activeProjection", -1);
                ms.targetHost = optNullableString(j, "targetHost");
                ms.connectCount = j.optLong("connectCount", 0L);
            } catch (JSONException ignored) {
            }
            return ms;
        }
    }

    static JSONObject dashToJson(Dash.Snap s) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("running", s.running);
        j.put("hero", s.hero);
        j.put("heroText", s.heroText != null ? s.heroText : "");
        j.put("totalMbps", Float.isFinite(s.totalMbps) ? s.totalMbps : 0.0);
        j.put("totalBytes", s.totalBytes);
        j.put("irRecoverMs", s.irRecoverMs);
        j.put("linkScore", s.linkScore);
        j.put("linkWord", s.linkWord != null ? s.linkWord : "");
        j.put("linkDropsPerSec", Double.isFinite(s.linkDropsPerSec) ? s.linkDropsPerSec : 0.0);
        j.put("scanner", s.scanner);
        if (s.scannerModel != null) j.put("scannerModel", s.scannerModel);
        if (s.scannerFw != null) j.put("scannerFw", s.scannerFw);
        if (s.scannerState != null) j.put("scannerState", s.scannerState);
        j.put("usbSuper", s.usbSuper);
        j.put("advertise", s.advertise != null ? s.advertise : "");
        j.put("staConnected", s.staConnected);
        if (s.lanIp != null) j.put("lanIp", s.lanIp);
        j.put("staFreq", s.staFreq);
        j.put("staRssi", s.staRssi);
        j.put("staLink", s.staLink);
        j.put("staBars", s.staBars);
        j.put("staTx", s.staTx);
        j.put("staRx", s.staRx);
        j.put("staStd", s.staStd);
        j.put("p2pFreq", s.p2pFreq);
        j.put("p2pClients", s.p2pClients);
        j.put("powered", s.powered);
        j.put("externalPower", s.externalPower);
        j.put("battery", s.battery);
        j.put("brownOut", s.brownOut);
        j.put("thermal", s.thermal);
        JSONArray streams = new JSONArray();
        for (int i = 0; i < 3; i++) {
            Dash.Stream st = s.streams[i];
            JSONObject sj = new JSONObject();
            if (st != null) {
                sj.put("active", st.active);
                sj.put("fpsSent", Float.isFinite(st.fpsSent) ? st.fpsSent : 0.0);
                sj.put("fpsReq", st.fpsReq);
                sj.put("k", st.k);
            }
            streams.put(sj);
        }
        j.put("streams", streams);
        return j;
    }

    static Dash.Snap dashFromJson(JSONObject j) {
        Dash.Snap s = new Dash.Snap();
        if (j == null) return s;
        s.running = j.optBoolean("running");
        s.hero = j.optInt("hero", Dash.OFF);
        s.heroText = j.optString("heroText", "Bridge off");
        s.totalMbps = (float) j.optDouble("totalMbps", 0.0);
        s.totalBytes = j.optLong("totalBytes", 0L);
        s.irRecoverMs = j.optLong("irRecoverMs", -1L);
        s.linkScore = j.optInt("linkScore", -1);
        s.linkWord = j.optString("linkWord", "");
        s.linkDropsPerSec = j.optDouble("linkDropsPerSec", 0.0);
        s.scanner = j.optBoolean("scanner");
        s.scannerModel = optNullableString(j, "scannerModel");
        s.scannerFw = optNullableString(j, "scannerFw");
        s.scannerState = optNullableString(j, "scannerState");
        s.usbSuper = j.optBoolean("usbSuper");
        s.advertise = j.optString("advertise", "");
        s.staConnected = j.optBoolean("staConnected");
        s.lanIp = optNullableString(j, "lanIp");
        s.staFreq = j.optInt("staFreq", 0);
        s.staRssi = j.optInt("staRssi", 0);
        s.staLink = j.optInt("staLink", 0);
        s.staBars = j.optInt("staBars", 0);
        s.staTx = j.optInt("staTx", 0);
        s.staRx = j.optInt("staRx", 0);
        s.staStd = j.optInt("staStd", 0);
        s.p2pFreq = j.optInt("p2pFreq", 0);
        s.p2pClients = j.optInt("p2pClients", 0);
        s.powered = j.optBoolean("powered");
        s.externalPower = j.optBoolean("externalPower");
        s.battery = j.optInt("battery", -1);
        s.brownOut = j.optBoolean("brownOut");
        s.thermal = j.optInt("thermal", -1);
        JSONArray streams = j.optJSONArray("streams");
        String[] names = {"IR L", "IR R", "Color"};
        for (int i = 0; i < 3; i++) {
            Dash.Stream st = new Dash.Stream();
            st.name = names[i];
            JSONObject sj = streams != null ? streams.optJSONObject(i) : null;
            if (sj != null) {
                st.active = sj.optBoolean("active");
                st.fpsSent = (float) sj.optDouble("fpsSent", 0.0);
                st.fpsReq = sj.optInt("fpsReq", 0);
                st.k = sj.optInt("k", 1);
            }
            s.streams[i] = st;
        }
        return s;
    }

    /** Dedicated SharedPreferences owned exclusively by the {@code :mirror} process (never concurrent with {@code "bridge"}). */
    static synchronized SharedPreferences mirrorPrefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        SharedPreferences mp = app.getSharedPreferences(MIRROR_PREFS_NAME, Context.MODE_PRIVATE);
        if (!mp.getBoolean(KEY_MIGRATED, false)) {
            SharedPreferences legacy = app.getSharedPreferences("bridge", Context.MODE_PRIVATE);
            SharedPreferences.Editor e = mp.edit();
            for (String k : MIRROR_STRING_PREFS) {
                if (!mp.contains(k) && legacy.contains(k)) {
                    try {
                        String v = legacy.getString(k, null);
                        if (v != null) e.putString(k, v);
                    } catch (ClassCastException ignored) { }
                }
            }
            for (String k : MIRROR_BOOL_PREFS) {
                if (!mp.contains(k) && legacy.contains(k)) {
                    try { e.putBoolean(k, legacy.getBoolean(k, false)); } catch (ClassCastException ignored) { }
                }
            }
            for (String k : MIRROR_INT_PREFS) {
                if (!mp.contains(k) && legacy.contains(k)) {
                    try { e.putInt(k, legacy.getInt(k, 0)); } catch (ClassCastException ignored) { }
                }
            }
            e.putBoolean(KEY_MIGRATED, true).apply();
        }
        return mp;
    }

    /** Captures a fresh {@link BridgeSnap} inside the main process for IPC delivery to {@code :mirror}. */
    static BridgeSnap captureLocalBridgeSnap(Context ctx, Bridge b) {
        BridgeSnap bs = new BridgeSnap();
        bs.timestampMs = System.currentTimeMillis();
        if (ctx != null) {
            SharedPreferences bp = ctx.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE);
            bs.autoMirror = bp.getBoolean("mirror_auto", true);
            bs.autoMirrorUi = bp.getBoolean("mirror_auto_ui", false);
            bs.autoMirrorPort = bp.getInt("mirror_auto_port", MirrorSignal.SIGNAL_PORT);
            bs.showWhenLocked = bp.getBoolean("show_when_locked", false);
        }
        SessionStats ss = SessionStats.cur;
        if (b != null || BridgeService.stopping || ss.stopMs > 0 || ss.streamMs > 0) bs.sessionStatsSummary = ss.summary();
        if (b != null) {
            bs.bridgeRunning = b.running;
            bs.dash = b.dash.snap;
            bs.activePeer = b.activeControlPeer();
            bs.recentBroadcastHost = b.mirrorWatch.recentHost(6000);
            HostServer hs = b.host;
            if (hs != null) {
                String p = hs.lastPeer;
                boolean live = hs.clients.get() > 0 || System.currentTimeMillis() - hs.lastRequestMs < 120_000L;
                if (live) bs.bridgePeer = p;
            }
        }
        return bs;
    }

    static Bundle bundleJson(String json) {
        Bundle b = new Bundle();
        b.putString(KEY_JSON, json);
        return b;
    }

    private static String optNullableString(JSONObject j, String key) {
        return j.isNull(key) ? null : j.optString(key, null);
    }
}
