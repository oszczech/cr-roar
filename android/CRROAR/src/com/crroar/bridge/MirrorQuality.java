package com.crroar.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Mirror display preferences, adaptive quality ({@link MirrorAuto}), 3D model texture sizing,
 * and per-track WebRTC bitrate/freeze telemetry extracted from {@link MirrorSession}.
 */
final class MirrorQuality {
    static final String ASPECT_16_9 = "16:9", ASPECT_4_3 = "4:3";
    static final String PREVIEWS_FULL = "full", PREVIEWS_LOW = "low", PREVIEWS_OFF = "off";

    static final class StatsResult {
        final String line;
        final int live;
        final boolean doAuto;
        final long worstFreezeMs;
        final long at;

        StatsResult(String line, int live, boolean doAuto, long worstFreezeMs, long at) {
            this.line = line;
            this.live = live;
            this.doAuto = doAuto;
            this.worstFreezeMs = worstFreezeMs;
            this.at = at;
        }
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final Object qualityLock = new Object();
    private final MirrorAuto auto = new MirrorAuto();
    private int initRes;                 // the resolution sent in this connection's init
    private String initAspect;           // the aspect ratio sent in this connection's init
    private volatile boolean pcLoading;  // Creality Scan stalls the mirror while creating a scan or starting preview
    private long autoQuietUntil;
    volatile int mainTrack = 4;          // track currently shown in #big (4 = 3D model, 1 = RGB, 2 = IR)

    // bitrate & per-track stats (guarded by videoLock)
    private final Object videoLock = new Object();
    private long statBytes = -1, statT;
    private volatile double kbps;
    private long kbpsLogAt;
    private final Map<String, JSONObject> prevVideo = new HashMap<>();
    private final Map<String, Long> prevVideoAt = new HashMap<>();

    MirrorQuality(Context app, SharedPreferences prefs) {
        this.app = app;
        this.prefs = prefs;
    }

    double kbps() { return kbps; }

    /** "Adjust automatically" (prefs "mirror_adapt", on by default): see MirrorAuto. */
    boolean adaptSetting() { return prefs.getBoolean("mirror_adapt", true); }

    /** Frame rate: exactly this, or the most Auto uses (prefs "mirror_fps"; an old 0 = Auto reads as 30). */
    int fpsSetting() {
        int f = prefs.getInt("mirror_fps", 30);
        for (int v : MirrorAuto.FPS) if (v == f) return f;
        return 30;
    }

    /** 3D view resolution in percent: exactly this, or the most Auto uses (prefs "mirror_res"). */
    int resSetting() {
        int r = prefs.getInt("mirror_res", 100);
        for (int v : MirrorAuto.RES) if (v == r) return r;
        return 100;
    }

    /** "16:9" (widescreen, fills modern 20:9/16:9 phones) or "4:3" (classic). */
    String aspectSetting() {
        String a = prefs.getString("mirror_aspect", ASPECT_16_9);
        return ASPECT_4_3.equals(a) ? ASPECT_4_3 : ASPECT_16_9;
    }

    /** "full" (thumbnails at mirror FPS), "low" (thumbnails at 5 fps), or "off" (hidden, 2 fps). */
    String previewsSetting() {
        String m = prefs.getString("mirror_previews", PREVIEWS_FULL);
        return PREVIEWS_LOW.equals(m) || PREVIEWS_OFF.equals(m) ? m : PREVIEWS_FULL;
    }

    void savePreviewsSetting(String mode) {
        String m = PREVIEWS_LOW.equals(mode) || PREVIEWS_OFF.equals(mode) ? mode : PREVIEWS_FULL;
        prefs.edit().putString("mirror_previews", m).apply();
    }

    boolean glowEnabled() { return prefs.getBoolean("mirror_glow", true); }
    void setGlowEnabled(boolean on) { prefs.edit().putBoolean("mirror_glow", on).apply(); }

    boolean hapticsEnabled() { return prefs.getBoolean("mirror_haptics", true); }
    void setHapticsEnabled(boolean on) { prefs.edit().putBoolean("mirror_haptics", on).apply(); }

    int[] savedLayout() {
        String s = prefs.getString("mirror_layout", "4,1,2");
        try {
            String[] p = s.split(",");
            if (p.length == 3) {
                int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]), c = Integer.parseInt(p[2]);
                if ((a == 1 || a == 2 || a == 4) && (b == 1 || b == 2 || b == 4) && (c == 1 || c == 2 || c == 4)
                        && a != b && b != c && a != c) {
                    mainTrack = a;
                    return new int[]{a, b, c};
                }
            }
        } catch (Exception ignored) { }
        mainTrack = 4;
        return new int[]{4, 1, 2};
    }

    boolean saveLayout(int big, int insetA, int insetB) {
        if ((big == 1 || big == 2 || big == 4) && (insetA == 1 || insetA == 2 || insetA == 4)
                && (insetB == 1 || insetB == 2 || insetB == 4) && big != insetA && insetA != insetB && big != insetB) {
            prefs.edit().putString("mirror_layout", big + "," + insetA + "," + insetB).apply();
            mainTrack = big;
            return true;
        }
        return false;
    }

    String displayPrefsJs() {
        int[] l = savedLayout();
        boolean hidePrev = PREVIEWS_OFF.equals(previewsSetting());
        boolean glow = glowEnabled();
        return "window.applyDisplayPrefs && applyDisplayPrefs(" + l[0] + "," + l[1] + "," + l[2] + "," + hidePrev + "," + glow + ")";
    }

    static String linkCellsJs(java.util.List<String[]> cells) {
        JSONArray a = new JSONArray();
        for (String[] c : cells) {
            JSONArray x = new JSONArray().put(c[0]).put(c[1]);
            if (c.length > 2) {
                int lv = Integer.parseInt(c[2]);
                x.put(lv).put(String.format("#%06X", Dash.barsColor(lv) & 0xFFFFFF));
            }
            a.put(x);
        }
        return "setLink(" + MirrorWebHost.jsJson(a.toString()) + ")";
    }

    /** Screen long side in pixels without deprecated Application-context getDefaultDisplay() calls on Android 11-17. */
    private int displayLongSidePx() {
        try {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && Build.VERSION.SDK_INT >= 30) {
                android.graphics.Rect b = wm.getMaximumWindowMetrics().getBounds();
                if (b.width() > 0 && b.height() > 0) return Math.max(b.width(), b.height());
            }
        } catch (Exception ignored) { }
        DisplayMetrics dm = app.getResources().getDisplayMetrics();
        return Math.max(dm.widthPixels, dm.heightPixels);
    }

    /** Pure size math (multiple of 8, >= 160x96): capped at 1280px wide in 16:9 or 4:3. */
    static int[] computeModelSize(int longSidePx, int res, String aspect) {
        int full = Math.min(1280, Math.max(320, longSidePx));
        int w = Math.max(160, full * res / 100 / 8 * 8);
        int h = ASPECT_4_3.equals(aspect) ? Math.max(120, w * 3 / 4 / 8 * 8) : Math.max(96, w * 9 / 16 / 8 * 8);
        return new int[]{w, h};
    }

    int[] modelSize(int res) { return modelSize(res, aspectSetting()); }
    int[] modelSize(int res, String aspect) { return computeModelSize(displayLongSidePx(), res, aspect); }

    /** "w,h" for init's CustomModelTextureSize; latches initRes/initAspect for reconnect detection. */
    String initModelSizeString() {
        int r;
        String a;
        synchronized (qualityLock) {
            r = visibleRes();
            a = aspectSetting();
            initRes = r;
            initAspect = a;
        }
        int[] m = modelSize(r, a);
        return m[0] + "," + m[1];
    }

    /** Per-track FPS requested from Creality Scan: throttles thumbnail tracks when previews are Low or Hidden. */
    static int trackFps(int trackType, int mainTrack, boolean wantLow, int visibleFps, String previewsMode) {
        if (wantLow) return 2;
        if (trackType == mainTrack || PREVIEWS_FULL.equals(previewsMode)) return visibleFps;
        if (PREVIEWS_OFF.equals(previewsMode)) return 2;
        return Math.min(visibleFps, 5);
    }

    private void ensureAutoLocked() {
        if (auto.fps == 0) auto.reset(fpsSetting(), resSetting(), SystemClock.elapsedRealtime());
    }

    /** The frame rate asked of Creality Scan while the viewer is visible. */
    int visibleFps() {
        if (!adaptSetting()) return fpsSetting();
        synchronized (qualityLock) {
            ensureAutoLocked();
            return auto.fps;
        }
    }

    /** The 3D resolution in effect (percent). */
    int visibleRes() {
        if (!adaptSetting()) return resSetting();
        synchronized (qualityLock) {
            ensureAutoLocked();
            return auto.res;
        }
    }

    /**
     * The viewer's quality pill: the frame rate and 3D size in effect, "auto" when adjusting, and degraded (amber)
     * when Auto has stepped either below the chosen ceiling.
     */
    String pillJs(int fps) {
        int res = visibleRes();
        int[] m = modelSize(res);
        boolean degraded = adaptSetting() && (fps < fpsSetting() || res < resSetting());
        return "setMirrorFps(" + adaptSetting() + "," + fps + "," + m[0] + "," + m[1] + "," + degraded + ")";
    }

    void setPcLoading(boolean loading) { pcLoading = loading; }

    void quietAuto(long ms) {
        autoQuietUntil = Math.max(autoQuietUntil, SystemClock.elapsedRealtime() + ms);
    }

    void saveSettingsPrefs(boolean adapt, int fps, int res, String aspect, String previews) {
        String asp = ASPECT_4_3.equals(aspect) ? ASPECT_4_3 : ASPECT_16_9;
        String prev = PREVIEWS_LOW.equals(previews) || PREVIEWS_OFF.equals(previews) ? previews : PREVIEWS_FULL;
        prefs.edit().putBoolean("mirror_adapt", adapt).putInt("mirror_fps", fps).putInt("mirror_res", res)
                .putString("mirror_aspect", asp).putString("mirror_previews", prev).apply();
    }

    /** Resets MirrorAuto to the saved ceiling; returns true if resolution or aspect changed from this session's init. */
    boolean resetAutoAndCheckSizeChanged(String aspect) {
        String asp = ASPECT_4_3.equals(aspect) ? ASPECT_4_3 : ASPECT_16_9;
        synchronized (qualityLock) {
            auto.reset(fpsSetting(), resSetting(), SystemClock.elapsedRealtime());
            return initAspect != null && (visibleRes() != initRes || !asp.equals(initAspect));
        }
    }

    /** Every stats interval (~5 s): worstFreezeMs is the longest any one view froze in it. */
    int stepAuto(long worstFreezeMs, long now, boolean visible, boolean lowQuality, boolean rpcReady) {
        if (!adaptSetting() || !visible || lowQuality || !rpcReady || pcLoading || now < autoQuietUntil) {
            synchronized (qualityLock) { auto.pause(now); }
            return MirrorAuto.NONE;
        }
        int f0, r0, f1, r1, what;
        synchronized (qualityLock) {
            ensureAutoLocked();
            f0 = auto.fps;
            r0 = auto.res;
            what = auto.step(worstFreezeMs, now);
            f1 = auto.fps;
            r1 = auto.res;
        }
        if (what != MirrorAuto.NONE) BLog.log("mirror_auto", "fps", f0 + "->" + f1, "res", r0 + "->" + r1);
        return what;
    }

    void resetStats() {
        synchronized (videoLock) {
            statBytes = -1;
            statT = 0;
            kbpsLogAt = 0;
            prevVideo.clear();
            prevVideoAt.clear();
        }
        kbps = 0;
    }

    /**
     * Processes one stats JSON array from mirror.html: computes aggregate bitrate, logs per-track video
     * telemetry every ~5 s, and returns the formatted status line + adaptive-quality trigger.
     */
    StatsResult processStats(JSONArray a, String host, boolean visible, boolean lowQuality) throws Exception {
        StringBuilder sb = new StringBuilder();
        long bytes = 0;
        int live = 0;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            int t = o.optInt("type");
            String n = t == 1 ? "RGB" : t == 2 ? "IR" : t == 4 ? "3D" : "track" + (i + 1);
            sb.append(sb.length() > 0 ? " · " : "Mirror: ").append(n).append(' ')
                    .append(String.format(Locale.US, "%.0f", o.optDouble("fps")));
            bytes += o.optLong("bytes");
            if (o.optDouble("fps") > 0.5) live++;
        }
        long now = SystemClock.elapsedRealtime();
        boolean doLog;
        double curKbps;
        synchronized (videoLock) {
            if (statBytes >= 0 && now > statT && bytes >= statBytes) kbps = (bytes - statBytes) * 8.0 / (now - statT);
            statBytes = bytes;
            statT = now;
            curKbps = kbps;
            doLog = kbpsLogAt == 0 || now - kbpsLogAt > 5000;
            if (doLog) kbpsLogAt = now;
        }
        long worst = 0;
        if (doLog) {
            BLog.log("mirror_bitrate", "kbps", Math.round(curKbps), "visible", visible, "low_quality", lowQuality, "tracks", a.length());
            boolean allPrevFull = PREVIEWS_FULL.equals(previewsSetting());
            int main = mainTrack;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                long fms = logVideo(o, now);
                if (allPrevFull || o.optInt("type") == main) worst = Math.max(worst, fms);
            }
        }
        if (sb.length() > 0) sb.append(" fps");      // frames arriving per second, per view
        String line = (host != null ? host + " · " : "") + (sb.length() > 0 ? sb : "no video yet")
                + String.format(Locale.US, " · %.1f Mbit/s", curKbps / 1000);
        return new StatsResult(line, live, doLog, worst, now);
    }

    /**
     * Per-track mirror health over the last log interval. Frames received but not decoded point at the phone,
     * packets lost / NACKs / jitter at the link, and a low received rate with neither at the PC's encoder.
     */
    private long logVideo(JSONObject o, long now) {
        String id = o.optString("track");
        JSONObject p;
        Long pt;
        synchronized (videoLock) {
            if (prevVideo.size() >= 32 && !prevVideo.containsKey(id)) {
                prevVideo.clear();
                prevVideoAt.clear();
            }
            p = prevVideo.put(id, o);
            pt = prevVideoAt.put(id, now);
        }
        if (p == null || pt == null || now <= pt) return 0;
        long freezeMs = Math.max(0L, Math.round((o.optDouble("freezeS") - p.optDouble("freezeS")) * 1000));
        double dt = (now - pt) / 1000.0;
        long jbOut = Math.max(0L, o.optLong("jbOut") - p.optLong("jbOut"));
        long dec = Math.max(0L, o.optLong("decoded") - p.optLong("decoded"));
        int t = o.optInt("type");
        BLog.log("mirror_video", "track", t == 1 ? "RGB" : t == 2 ? "IR" : t == 4 ? "Model" : id,
                "size", o.optInt("w") + "x" + o.optInt("h"), "decoder", o.optString("decoder"),
                "recv_fps", Math.round((o.optLong("recv") - p.optLong("recv")) / dt * 10) / 10.0,
                "dec_fps", Math.round(dec / dt * 10) / 10.0,
                "dropped", o.optLong("dropped") - p.optLong("dropped"),
                "pkts", o.optLong("pkts") - p.optLong("pkts"), "lost", o.optLong("lost") - p.optLong("lost"),
                "nack", o.optLong("nack") - p.optLong("nack"), "pli", o.optLong("pli") - p.optLong("pli"),
                "freezes", o.optLong("freezes") - p.optLong("freezes"),
                "freeze_ms", freezeMs,
                "jitter_ms", Math.round(o.optDouble("jitter") * 1000),
                "jb_ms", jbOut > 0 ? Math.round((o.optDouble("jbDelay") - p.optDouble("jbDelay")) / jbOut * 1000) : null,
                "decode_ms", dec > 0 ? Math.round((o.optDouble("decodeS") - p.optDouble("decodeS")) / dec * 10000) / 10.0 : null);
        return freezeMs;
    }
}
