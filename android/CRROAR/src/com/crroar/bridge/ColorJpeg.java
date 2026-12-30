package com.crroar.bridge;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * Adaptive Color MJPG protection for RGBD / Texture scanning.
 *
 * Normal Color frames (< 180 KB, or any frame on a fast uncongested link) pass through untouched after an
 * O(1) strip of trailing zero padding past JPEG EOI (FF D9). When a scanner's hardware MJPEG encoder spikes
 * to 330-460 KB/frame (50-74 Mbit/s at 20 fps, seen on Raptor Pro Max in auto-exposed rooms) AND the TCP
 * link shows real backpressure (slow socket writes or capture queue drops), ColorJpeg transparently re-encodes
 * those oversized frames with Android's native libjpeg-turbo (q82 -> q74) into a reusable Bitmap/buffer so
 * Color bitrate drops ~4x and RGBD FrameSync stays locked with zero bufferbloat.
 */
final class ColorJpeg {
    static final int HUGE_BYTES = 180 * 1024;
    static final int SMALL_CLEAR_BYTES = 150 * 1024;
    static final int QUALITY_HIGH = 82;
    static final int QUALITY_LOW = 74;
    static final long WRITE_STALL_MS = 25L;
    static final long WRITE_SEVERE_MS = 35L;
    static final long HOLD_MIN_MS = 15_000L;
    static final long HOLD_MAX_MS = 60_000L;
    static final long CLEAR_SMALL_MS = 3_000L;
    private static final int MAX_TAIL_PAD_SCAN = 16 * 1024;

    private boolean active;
    private int quality = QUALITY_HIGH;
    private int slowStreak;
    private int fastStreak;
    private long engagedAtMs = Long.MIN_VALUE;
    private long lastRecoveredAtMs = Long.MIN_VALUE;
    private long probeHoldMs = HOLD_MIN_MS;
    private long smallSinceMs = Long.MIN_VALUE;

    private Bitmap reuseBmp;
    private final IrJpeg.Out out = new IrJpeg.Out(256 * 1024);
    long transcodes;
    long rawBytesSum;
    long outBytesSum;

    /**
     * Trims trailing 0x00 / 0xFF DMA padding bytes after JPEG EOI (FF D9), e.g. USB bulk payload rounding.
     * Returns len unchanged if the frame is not a JPEG or already ends at FF D9 (zero risk to valid JPEGs).
     */
    static int trimTrailingPadding(byte[] data, int len) {
        if (data == null || len < 4) return len;
        if (data[0] != (byte) 0xFF || data[1] != (byte) 0xD8) return len;
        if (data[len - 2] == (byte) 0xFF && data[len - 1] == (byte) 0xD9) return len;
        int end = len;
        int floor = Math.max(4, len - MAX_TAIL_PAD_SCAN);
        while (end > floor && (data[end - 1] == 0 || data[end - 1] == (byte) 0xFF)) {
            end--;
        }
        if (end >= 4 && data[end - 2] == (byte) 0xFF && data[end - 1] == (byte) 0xD9) {
            return end;
        }
        return len;
    }

    boolean isActive() {
        return active;
    }

    int quality() {
        return quality;
    }

    /** True when the current frame should be re-encoded to protect Wi-Fi and RGBD FrameSync. */
    boolean shouldTranscode(int rawLen) {
        return active && rawLen >= HUGE_BYTES;
    }

    /**
     * Updates the adaptive state machine after sending a frame. Returns a short transition reason
     * ("engaged", "step_down", "cleared_small", "recovered") when state changes, else null.
     */
    String noteDelivery(int rawLen, long writeMs, boolean dropped, long nowMs) {
        if (!active) {
            if (rawLen >= HUGE_BYTES && (dropped || writeMs >= WRITE_STALL_MS)) {
                slowStreak += dropped ? 2 : 1;
                if (slowStreak >= 2) {
                    // If raw passthrough re-stalled quickly after a recovery probe, double the hold window up to 60 s
                    // so oversized 350-460 KB room-scan frames don't oscillate every few seconds.
                    if (lastRecoveredAtMs != Long.MIN_VALUE && nowMs - lastRecoveredAtMs < 10_000L) {
                        probeHoldMs = Math.min(probeHoldMs * 2L, HOLD_MAX_MS);
                    }
                    active = true;
                    quality = QUALITY_HIGH;
                    engagedAtMs = nowMs;
                    slowStreak = 0;
                    fastStreak = 0;
                    smallSinceMs = Long.MIN_VALUE;
                    return "engaged";
                }
            } else if (!dropped && writeMs < 15L) {
                slowStreak = 0;
                if (lastRecoveredAtMs != Long.MIN_VALUE && nowMs - lastRecoveredAtMs > 30_000L) {
                    probeHoldMs = HOLD_MIN_MS;
                }
            }
            return null;
        }

        if (rawLen < SMALL_CLEAR_BYTES) {
            if (smallSinceMs == Long.MIN_VALUE) smallSinceMs = nowMs;
            else if (nowMs - smallSinceMs >= CLEAR_SMALL_MS) {
                active = false;
                quality = QUALITY_HIGH;
                slowStreak = 0;
                fastStreak = 0;
                smallSinceMs = Long.MIN_VALUE;
                lastRecoveredAtMs = Long.MIN_VALUE;
                probeHoldMs = HOLD_MIN_MS;
                return "cleared_small";
            }
        } else {
            smallSinceMs = Long.MIN_VALUE;
        }

        if (dropped || writeMs >= WRITE_SEVERE_MS) {
            fastStreak = 0;
            if (quality > QUALITY_LOW && nowMs - engagedAtMs >= 2_000L) {
                quality = QUALITY_LOW;
                engagedAtMs = nowMs;
                return "step_down";
            }
        } else if (writeMs < 10L) {
            fastStreak++;
            // Step quality back up first; only probe raw passthrough on sustained clean writes after probeHoldMs
            if (quality < QUALITY_HIGH && nowMs - engagedAtMs >= HOLD_MIN_MS && fastStreak >= 150) {
                quality = QUALITY_HIGH;
                engagedAtMs = nowMs;
                fastStreak = 0;
                return "step_up";
            }
            if (quality == QUALITY_HIGH && nowMs - engagedAtMs >= probeHoldMs && fastStreak >= 200) {
                active = false;
                slowStreak = 0;
                fastStreak = 0;
                smallSinceMs = Long.MIN_VALUE;
                lastRecoveredAtMs = nowMs;
                return "recovered";
            }
        } else {
            fastStreak = 0;
        }
        return null;
    }

    byte[] buf() {
        return out.buf();
    }

    /**
     * Re-encodes src[0..len) at current quality into buf(). Returns output length if strictly smaller
     * than len, or -1 to fall back to sending the original JPEG unchanged.
     */
    int transcode(byte[] src, int len) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inMutable = true;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            if (reuseBmp != null && !reuseBmp.isRecycled()) {
                opts.inBitmap = reuseBmp;
            }
            Bitmap bmp;
            try {
                bmp = BitmapFactory.decodeByteArray(src, 0, len, opts);
            } catch (IllegalArgumentException e) {
                // Dimensions changed or inBitmap rejected on older Android: retry cleanly without reuse.
                if (reuseBmp != null) {
                    reuseBmp.recycle();
                    reuseBmp = null;
                }
                opts.inBitmap = null;
                bmp = BitmapFactory.decodeByteArray(src, 0, len, opts);
            }
            if (bmp == null) return -1;
            if (reuseBmp != null && reuseBmp != bmp) reuseBmp.recycle();
            reuseBmp = bmp;
            out.reset();
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) return -1;
            int outLen = out.len();
            if (outLen <= 0 || outLen >= len) return -1;
            transcodes++;
            rawBytesSum += len;
            outBytesSum += outLen;
            return outLen;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    void close() {
        if (reuseBmp != null) {
            try { reuseBmp.recycle(); } catch (Exception ignored) { }
            reuseBmp = null;
        }
    }
}
