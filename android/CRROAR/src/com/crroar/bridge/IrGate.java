package com.crroar.bridge;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Keeps IR_LEFT/IR_RIGHT drops paired when the WiFi link cannot carry every frame, and coordinates shared
 * adaptive IR JPEG quality across both IR eyes so stereo disparity matching always sees identical quantization.
 *
 * Both IR senders send only frames whose capture-time slot (shared phase, 1/fps grid) is a multiple of k.
 * When the IR frames cycle through several light types (the Sermoon S1's laser modes alternate 3, 4), whole
 * cycles are kept or skipped together, so every light type still gets through.
 *
 * On congestion (queue drops or sustained socket saturation):
 *   1. For adaptive IR MJPG streams, step shared JPEG quality down gently first (preserving full framerate).
 *   2. If congestion persists (or on RLE/raw streams), grow k (1 -> 2 -> 3) so drops stay paired.
 * Recovery requires ALL recently active IR ports to be clean for holdMs (adaptive backoff 5..60 s): k recovers
 * back to 1 first, then JPEG quality recovers back to its full target.
 * files/stream_map.json {"ir_decimation": 1|2|3|"auto"} overrides k.
 */
final class IrGate {
    private static final long HOLD_MIN_MS = 5000, HOLD_MAX_MS = 60000;
    private static final long PORT_ACTIVE_MS = 3500;
    private static final int[] QUALITY_BACKOFF = {0, 3, 7, 11};
    private static final int QUALITY_FLOOR = 82;

    private static final class PortState {
        long frames, drops, seenMs;
        int writePct;
        long writeMaxMs;
        boolean clean = true;
        int highWriteStreak;
    }

    private final File filesDir;
    /** Monotonic ms clock (package-private for deterministic unit tests). */
    LongSupplier clock = () -> System.nanoTime() / 1_000_000L;
    private long t0 = Long.MIN_VALUE, lastSeenMs;
    private volatile int k = 1;
    private volatile int qStep = 0;
    private long lastChangeMs = Long.MIN_VALUE;
    private long lastUncleanMs = Long.MIN_VALUE;
    private long holdMs = HOLD_MIN_MS;   // current wait before trying a lower k / higher quality
    private long stepDownMs = Long.MIN_VALUE;             // when k or quality was last relaxed (a recovery attempt)
    private final Map<Integer, PortState> ports = new HashMap<>();
    private volatile int fixed = 0;      // 0 = auto
    private long cfgReadMs = Long.MIN_VALUE, cfgMtime = -1, cfgLen = -1;
    private final long[] lightSeenMs = new long[8];   // light type -> last time a frame of it came by

    IrGate(File filesDir) {
        this.filesDir = filesDir;
        java.util.Arrays.fill(lightSeenMs, Long.MIN_VALUE);
        reloadCfg(monoMs());
    }

    private long monoMs() {
        return clock.getAsLong();
    }

    /** Refreshes fixed ir_decimation from stream_map.json immediately (never called on per-frame admit). */
    void reloadCfg() {
        synchronized (this) {
            cfgReadMs = Long.MIN_VALUE;
            cfgMtime = -1;
            cfgLen = -1;
            reloadCfg(monoMs());
        }
    }

    private void reloadCfg(long now) {
        if (cfgReadMs != Long.MIN_VALUE && now - cfgReadMs < 5000) return;
        cfgReadMs = now;
        if (filesDir == null) { fixed = 0; return; }
        File f = new File(filesDir, "stream_map.json");
        if (!f.exists()) {
            fixed = 0;
            cfgMtime = -1;
            cfgLen = -1;
            return;
        }
        long mt = f.lastModified(), fl = f.length();
        if (mt == cfgMtime && fl == cfgLen) return;
        cfgMtime = mt;
        cfgLen = fl;
        int nextFixed = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(fl, 65536)];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            Object v = new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8)).opt("ir_decimation");
            if (v instanceof Number) nextFixed = Math.max(1, Math.min(6, ((Number) v).intValue()));
        } catch (Exception ignored) {
        }
        fixed = nextFixed;
    }

    /** light: the frame's light type 0..7, or -1 when the model doesn't tag them. */
    synchronized boolean admit(long tsUs, int fps, int light) {
        long now = monoMs();
        int safeFps = Math.max(fps, 1);
        if (t0 == Long.MIN_VALUE || now - lastSeenMs > 2000) t0 = tsUs;
        lastSeenMs = now;
        if (light >= 0 && light < lightSeenMs.length) lightSeenMs[light] = now;
        int kk = fixed > 0 ? fixed : k;
        if (kk <= 1) return true;
        int cycle = 0;                                     // light types seen in the last 2 s
        for (long t : lightSeenMs) if (t != Long.MIN_VALUE && now - t < 2000) cycle++;
        // Exact rational slot math: avoids 60 fps / 30 fps integer-period truncation drift (1_000_000 / 60 = 16666).
        long slot = Math.floorDiv((tsUs - t0) * safeFps + 500_000L, 1_000_000L);
        return Math.floorMod(Math.floorDiv(slot, Math.max(cycle, 1)), kk) == 0;
    }

    /** Effective shared IR JPEG quality given a stream's base quality (synced across IR_L and IR_R). */
    int jpegQualityFor(int baseQuality) {
        int step = qStep;
        if (step <= 0) return baseQuality;
        int drop = QUALITY_BACKOFF[Math.min(step, QUALITY_BACKOFF.length - 1)];
        return Math.max(Math.min(baseQuality, QUALITY_FLOOR), baseQuality - drop);
    }

    int qualityBackoff() {
        int step = qStep;
        return QUALITY_BACKOFF[Math.max(0, Math.min(step, QUALITY_BACKOFF.length - 1))];
    }

    /** Legacy 3-argument overload (e.g. unit tests without write-pressure telemetry). */
    synchronized void report(int port, long frames, long drops) {
        report(port, frames, drops, 0, 0, false);
    }

    /**
     * Called by each IR sender about every 1 s with its cumulative capture counters and socket write pressure.
     * Coordinates shared JPEG quality backoff (when jpegAdaptive) and paired frame decimation across all active IR ports.
     */
    synchronized void report(int port, long frames, long drops, int writePct, long writeMaxMs, boolean jpegAdaptive) {
        long now = monoMs();
        reloadCfg(now);
        PortState ps = ports.get(port);
        if (ps == null) {
            ps = new PortState();
            ps.frames = frames;
            ps.drops = drops;
            ps.seenMs = now;
            ps.clean = true;
            ports.put(port, ps);
            return;
        }
        long df = frames - ps.frames;
        long dd = drops - ps.drops;
        ps.frames = frames;
        ps.drops = drops;
        ps.seenMs = now;
        ps.writePct = writePct;
        ps.writeMaxMs = writeMaxMs;
        if (df <= 0 || dd < 0) {
            ps.highWriteStreak = 0;
            ps.clean = true;
            return;
        }

        double ratio = (double) dd / df;
        boolean highWrite = writePct >= 75 && writeMaxMs >= 60;
        ps.highWriteStreak = highWrite ? ps.highWriteStreak + 1 : 0;
        ps.clean = dd <= 0 && writePct < 55;
        if (!ps.clean) lastUncleanMs = now;
        if (fixed > 0) return;

        boolean dropBad = (dd >= 2 && ratio > 0.04) || ratio > 0.08;
        boolean writeBad = ps.highWriteStreak >= 2;
        boolean congested = dropBad || writeBad;
        boolean canStepUp = lastChangeMs == Long.MIN_VALUE || now - lastChangeMs > 2500;

        if (congested) {
            lastUncleanMs = now;
            if (canStepUp) {
                if (stepDownMs != Long.MIN_VALUE && now - stepDownMs < 6000) {
                    holdMs = Math.min(holdMs * 2, HOLD_MAX_MS);  // recovery failed fast
                }
                stepDownMs = Long.MIN_VALUE;
                if (jpegAdaptive && qStep < QUALITY_BACKOFF.length - 1) {
                    qStep++;
                    lastChangeMs = now;
                    ps.highWriteStreak = 0;
                    BLog.log("ir_jpeg_quality", "backoff", QUALITY_BACKOFF[qStep], "port", port,
                            "drop_ratio", Math.round(ratio * 100) / 100.0, "write_pct", writePct,
                            "write_max_ms", writeMaxMs, "next_recovery_s", holdMs / 1000);
                } else if (k < 3) {
                    k++;
                    lastChangeMs = now;
                    ps.highWriteStreak = 0;
                    BLog.log("ir_decimation", "k", k, "port", port, "drop_ratio", Math.round(ratio * 100) / 100.0,
                            "write_pct", writePct, "write_max_ms", writeMaxMs, "next_recovery_s", holdMs / 1000);
                } else {
                    // Already at max backoff: refresh lastChangeMs so sustained congestion cannot recover on a single blip.
                    lastChangeMs = now;
                }
            }
            return;
        }

        boolean allClean = true;
        for (PortState other : ports.values()) {
            if (now - other.seenMs <= PORT_ACTIVE_MS && !other.clean) {
                allClean = false;
                break;
            }
        }
        if (!allClean) lastUncleanMs = now;
        long sinceBad = lastChangeMs;
        if (lastUncleanMs != Long.MIN_VALUE && (sinceBad == Long.MIN_VALUE || lastUncleanMs > sinceBad))
            sinceBad = lastUncleanMs;
        if (allClean && (k > 1 || qStep > 0) && (sinceBad == Long.MIN_VALUE || now - sinceBad > holdMs)) {
            if (k > 1) {
                k--;
                lastChangeMs = now;
                stepDownMs = now;
                BLog.log("ir_decimation", "k", k, "port", port, "drop_ratio", 0.0, "next_recovery_s", holdMs / 1000);
            } else if (qStep > 0) {
                qStep--;
                lastChangeMs = now;
                stepDownMs = now;
                BLog.log("ir_jpeg_quality", "backoff", QUALITY_BACKOFF[qStep], "port", port, "why", "recover");
            }
        } else if (k == 1 && qStep == 0 && holdMs != HOLD_MIN_MS && sinceBad != Long.MIN_VALUE && now - sinceBad > 30000) {
            holdMs = HOLD_MIN_MS;      // stable at full rate and quality: next recovery can be quick again
        }
    }

    /**
     * Milliseconds until the next attempt to step up one tier (lower k), 0 if due now (waiting for a
     * clean report across all IR ports), or -1 when at full rate or k is fixed by stream_map.json.
     */
    synchronized long recoverInMs() {
        if (fixed > 0 || k <= 1) return -1;
        long base = lastChangeMs;
        if (lastUncleanMs != Long.MIN_VALUE && (base == Long.MIN_VALUE || lastUncleanMs > base)) base = lastUncleanMs;
        if (base == Long.MIN_VALUE) return 0;
        return Math.max(0, base + holdMs - monoMs());
    }

    int k() {
        int f = fixed;
        return f > 0 ? f : k;
    }

    int fixedMode() {
        return fixed;
    }

    int qStep() {
        return qStep;
    }

    /** Reset decimation and adaptive JPEG quality between scans or on peer/USB disconnect. */
    synchronized void reset() {
        int oldK = k;
        int oldQ = qStep;
        k = 1;
        qStep = 0;
        holdMs = HOLD_MIN_MS;
        lastChangeMs = Long.MIN_VALUE;
        lastUncleanMs = Long.MIN_VALUE;
        stepDownMs = Long.MIN_VALUE;
        t0 = Long.MIN_VALUE;
        lastSeenMs = 0;
        ports.clear();
        java.util.Arrays.fill(lightSeenMs, Long.MIN_VALUE);
        if (oldK > 1) BLog.log("ir_decimation", "k", 1, "why", "reset");
        if (oldQ > 0) BLog.log("ir_jpeg_quality", "backoff", 0, "why", "reset");
    }
}
