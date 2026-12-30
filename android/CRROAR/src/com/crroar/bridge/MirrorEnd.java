package com.crroar.bridge;

import android.os.Handler;

import java.util.function.BooleanSupplier;

/**
 * How a Mirror session ends, for {@link MirrorSession}: remembers why Creality Scan or the page gave up, so a
 * reconnect doesn't hide it, and tells a dead link from a session the PC closed itself.
 */
final class MirrorEnd {
    /** How long a closed data channel waits for the PC's own goodbye on the TCP connection. */
    static final long CLOSED_GRACE_MS = 1500;
    static final long[] RECONNECT_DELAYS_MS = {2000, 4000, 6000, 10000, 15000};
    static final int MAX_RECONNECT_ATTEMPTS = 12;

    static long reconnectDelayMs(int attempt) {
        return RECONNECT_DELAYS_MS[Math.min(Math.max(attempt, 0), RECONNECT_DELAYS_MS.length - 1)];
    }

    private final Handler h;
    private Runnable closedCheck;       // main thread
    /** The last error, until a session works again or the user connects anew. */
    volatile String reason;

    MirrorEnd(Handler h) { this.h = h; }

    /** Main thread. The data channel closed: unless the PC says goodbye (then nothing reconnects), the link is dead. */
    void onClosed(BooleanSupplier stillCurrent, Runnable linkDead) {
        if (!stillCurrent.getAsBoolean()) return;
        cancelClosedCheck();
        closedCheck = () -> {
            closedCheck = null;
            if (stillCurrent.getAsBoolean()) linkDead.run();
        };
        h.postDelayed(closedCheck, CLOSED_GRACE_MS);
    }

    /** Main thread. A new offer or another session: the closed channel no longer matters. */
    void cancelClosedCheck() {
        if (closedCheck != null) h.removeCallbacks(closedCheck);
        closedCheck = null;
    }

    /**
     * Least time between two connects started by the PC's broadcasts, which come about every second.
     * While a scheduled reconnect is already pending, broadcasts never cut in front of its backoff/limit;
     * after a refusal without a scheduled reconnect, wait at least 30 s.
     */
    long autoGapMs(boolean reconnectPending) {
        return autoGapMs(reconnectPending, 0);
    }

    long autoGapMs(boolean reconnectPending, int consecutiveFailures) {
        if (reconnectPending) return Long.MAX_VALUE;
        if (reason != null || consecutiveFailures >= 3) return 30_000;
        if (consecutiveFailures == 2) return 20_000;
        if (consecutiveFailures == 1) return 10_000;
        return 3000;
    }

    /** True if a broadcast at {@code now} should be ignored under {@code autoGapMs}. */
    boolean throttleBroadcast(boolean reconnectPending, long now, long lastAutoTry) {
        return throttleBroadcast(reconnectPending, now, lastAutoTry, 0);
    }

    boolean throttleBroadcast(boolean reconnectPending, long now, long lastAutoTry, int consecutiveFailures) {
        long gap = autoGapMs(reconnectPending, consecutiveFailures);
        if (gap == Long.MAX_VALUE) return true;
        return lastAutoTry > 0 && now - lastAutoTry < gap;
    }

    String withReason(String sub) { return withReason(sub, reason); }

    static String withReason(String sub, String reason) {
        if (reason == null || reason.isEmpty()) return sub;
        return sub == null || sub.isEmpty() ? reason : sub + " · " + reason;
    }

    static String statusTitle(String state) {
        if (state == null) return "Error";
        switch (state) {
            case "offer": return "Answering Creality Scan…";
            case "media": return "Connected, waiting for video…";
            case "rpc": return "Connected, initializing…";
            case "init": return "Mirroring Creality Scan";
            case "closed": return "Session closed";
            case "failed": return "Connection lost";
            default: return "Error";
        }
    }
}
