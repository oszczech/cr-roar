package com.crroar.bridge;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * {@code window.Android} {@link JavascriptInterface} bridge for {@code assets/mirror.html}.
 * Validates session generation tokens, parses WebView payloads off the main thread, rate-limits
 * haptic alerts, and forwards state updates to {@link MirrorSession}.
 */
final class MirrorJsBridge {
    private final MirrorSession ses;
    private final Context app;
    private long lastHapticMs;

    MirrorJsBridge(MirrorSession ses, Context app) {
        this.ses = ses;
        this.app = app;
    }

    @JavascriptInterface
    public void log(String s) {
        if (s == null) return;
        BLog.log("mirror_js", "msg", s.length() > 1024 ? s.substring(0, 1024) + "…" : s);
    }

    @JavascriptInterface
    public void status(String state, String text, int gen) {
        if (ses.isStaleGen(gen)) return;
        BLog.log("mirror_state", "state", state, "text", text);
        ses.onJsStatus(state, text, gen);
    }

    @JavascriptInterface
    public void pcState(String json, int gen) {
        if (ses.isStaleGen(gen)) return;
        try {
            JSONObject o = new JSONObject(json);
            JSONObject b = o.optJSONObject("buttons");
            boolean known = o.optBoolean("known"), resume = o.optBoolean("resume"), pcDriven = o.optBoolean("pcDriven");
            String label = o.optString("label"), dev = o.optString("dev");
            JSONArray stats = o.optJSONArray("stats") != null ? o.optJSONArray("stats") : new JSONArray();
            ses.onJsPcState(gen, b, known, resume, pcDriven, label, dev, stats);
        } catch (Exception ignored) { }
    }

    @JavascriptInterface
    public void sendAnswer(String sdp, int gen) { ses.onJsSendAnswer(sdp, gen, -1L); }

    @JavascriptInterface
    public void sendAnswer(String sdp, int gen, long offerSeq) { ses.onJsSendAnswer(sdp, gen, offerSeq); }

    @JavascriptInterface
    public void sendCandidate(String c, String mid, int idx, int gen) { ses.onJsSendCandidate(c, mid, idx, gen); }

    @JavascriptInterface
    public void rpcOut(String text) {
        if (text == null) return;
        if (!text.contains("\"heartbeat\""))
            BLog.log("mirror_rpc_out", "msg", text.length() > 4000 ? text.substring(0, 4000) : text);
    }

    @JavascriptInterface
    public void rpcIn(String text, int gen) {
        if (text == null || ses.isStaleGen(gen)) return;
        BLog.log("mirror_rpc_in", "msg", text.length() > 4000 ? text.substring(0, 4000) : text);
        try {
            JSONObject m = new JSONObject(text);
            String method = m.optString("method");
            Object pr = m.opt("params");
            if (pr instanceof JSONArray && ((JSONArray) pr).length() == 1) pr = ((JSONArray) pr).opt(0);
            JSONObject p = pr instanceof JSONObject ? (JSONObject) pr : new JSONObject();
            ses.onJsRpcIn(gen, method, p);
        } catch (Exception ignored) { }
    }

    /** "w,h" for init's CustomModelTextureSize. */
    @JavascriptInterface
    public String modelSize() { return ses.quality.initModelSizeString(); }

    @JavascriptInterface
    public void saveLayout(int big, int insetA, int insetB) {
        if (ses.quality.saveLayout(big, insetA, insetB)) ses.onJsLayoutSaved();
    }

    @JavascriptInterface
    public void haptic(int kind) {
        if (!ses.quality.hapticsEnabled() || !ses.isVisible()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastHapticMs < 3000) return;   // rate-limit so tracking-lost never buzzes continuously
        lastHapticMs = now;
        try {
            Vibrator vib = null;
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vib = vm.getDefaultVibrator();
            } else {
                @SuppressWarnings("deprecation")
                Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
                vib = v;
            }
            if (vib != null && vib.hasVibrator()) {
                long ms = kind >= 2 ? 45 : 25;
                int amp = kind >= 2 ? 180 : 110;
                vib.vibrate(VibrationEffect.createOneShot(ms, amp));
            }
        } catch (Exception ignored) { }
    }

    /** A stateSync key whose value changed (see logStateChanges in mirror.html). */
    @JavascriptInterface
    public void stateKey(String key, String value, int gen) {
        if (ses.isStaleGen(gen)) return;
        String logged = BLog.isPiiKey(key) ? "(hidden)"
                : (value == null ? null : value.length() > 16000 ? value.substring(0, 16000) : value);
        BLog.log("mirror_state", "key", key, "value", logged);
        Object v;
        try {
            v = value == null ? JSONObject.NULL : new JSONTokener(value).nextValue();
        } catch (Exception e) {
            v = value;
        }
        ses.onJsStateKey(gen, key, v);
    }

    @JavascriptInterface
    public void mirrorFpsMenu() { ses.onJsFpsMenu(); }

    @JavascriptInterface
    public void stats(String json, int gen) {
        if (ses.isStaleGen(gen)) return;
        try {
            MirrorQuality.StatsResult res = ses.quality.processStats(
                    new JSONArray(json), ses.currentHost(), ses.isVisible(), ses.isLowQuality());
            ses.onJsStats(gen, res);
        } catch (Exception ignored) { }
    }
}
