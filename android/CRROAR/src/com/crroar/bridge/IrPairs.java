package com.crroar.bridge;

import java.util.concurrent.TimeUnit;

/**
 * Lockstep pairing of the left and right IR streams. Creality Scan needs the two frames of one exposure together,
 * but each IR sender takes frames from its own capture queue, which drops its oldest frame when the link is slow,
 * so on their own the two streams lose different exposures. Each sender therefore decides on a frame only after
 * the other has taken a frame at or past the same moment: both decide on the same knowledge, and a frame that
 * either queue dropped is skipped by both. The two senders never both wait: the one at the earlier frame
 * finds the other already at or past it.
 *
 * Frames match within half a frame period: without pts_timestamps a frame's tsUs is when the phone received it,
 * and the left and right frames of one exposure arrive a few ms apart. Such arrival times also shift when the phone
 * is busy, so there a frame without a match is left out only while the other side is losing frames. On a clean link
 * every frame goes out. The scanner's own clock is the same for both frames, so there a missing match is proof enough.
 */
final class IrPairs {
    /** Timestamps remembered per side. */
    static final int SEEN_MAX = 64;
    /** How long a sender waits for the other to reach the same moment before it sends alone and marks the other stalled. */
    static final long PAIR_WAIT_MS = 500;
    /** Backward jump threshold (us) treated as a clock re-anchor (e.g. PtsClock reset after a stall). */
    private static final long BACKWARD_RESET_US = 1_000_000L;
    /** A side counts as losing frames this long (us) after its last lost one. */
    private static final long LOSS_US = 1_000_000L;

    private static final class Side {
        /** The side has a stream running. */
        boolean active;
        /** Monotonic session generation so a stale leave() can never deactivate a newer stream. */
        int gen;
        /** Timestamps (tsUs) of the frames this side has taken: a ring of the last n, next is where the next goes. */
        final long[] seen = new long[SEEN_MAX];
        int n, next;
        /**
         * The other side waited PAIR_WAIT_MS for this one in vain. Not waited for again until it takes a frame, so a
         * dead camera does not hold the live one to one frame per PAIR_WAIT_MS.
         */
        boolean stalled;
        /** Monotonic epoch incremented on backward clock re-anchors (> BACKWARD_RESET_US) so lag never triggers false waits. */
        int resetEpoch;
        /** Frames this side has lost or left out so far, and the frame at which that count last went up. */
        long lost, lostAtUs;
        boolean lostAny;

        void clear() {
            n = next = 0;
            resetEpoch = 0;
            stalled = lostAny = false;
            lost = 0;
        }

        void noteLost(long total, long tsUs) {
            if (total <= lost) return;
            lost = total;
            lostAtUs = tsUs;
            lostAny = true;
        }

        boolean losing(long tsUs) {
            return lostAny && Math.abs(tsUs - lostAtUs) <= LOSS_US;
        }

        void add(long tsUs) {
            // If PtsClock re-anchors backwards after a stall/reset, drop pre-reset history so newest() tracks the new base.
            if (n > 0 && tsUs < newest() - BACKWARD_RESET_US) {
                n = next = 0;
                resetEpoch++;
            }
            seen[next] = tsUs;
            next = (next + 1) % SEEN_MAX;
            if (n < SEEN_MAX) n++;
        }

        /** Only when n > 0. */
        long newest() {
            return seen[(next + SEEN_MAX - 1) % SEEN_MAX];
        }

        boolean has(long tsUs, long tol) {
            for (int i = 0; i < n; i++) {
                long diff = seen[i] - tsUs;
                if (diff >= -tol && diff <= tol) return true;
            }
            return false;
        }
    }

    private final Side[] sides = {new Side(), new Side()};

    /** Marks side (0 IR / IR_LEFT, 1 IR_RIGHT) as streaming and returns a generation token for {@link #leave(int, int)}. */
    synchronized int join(int side) {
        Side s = sides[side];
        s.gen++;
        s.active = true;
        s.clear();
        notifyAll();
        return s.gen;
    }

    /** Marks side as stopped if gen matches the current session, waking the partner immediately. */
    synchronized void leave(int side, int gen) {
        Side s = sides[side];
        if (s.gen != gen) return;
        s.active = false;
        s.clear();
        notifyAll();
    }

    /** Unconditionally marks side as stopped (for tests and full teardown). */
    synchronized void leave(int side) {
        Side s = sides[side];
        s.gen++;
        s.active = false;
        s.clear();
        notifyAll();
    }

    /** {@link #admit(int, long, int, boolean, long)} for frames timed by the scanner's own clock. */
    boolean admit(int side, long tsUs, int fps) throws InterruptedException {
        return admit(side, tsUs, fps, true, 0);
    }

    /**
     * Whether side sends the frame taken at tsUs: the other side must have the frame of that moment too. Blocks
     * until the other side has reached the moment, at most PAIR_WAIT_MS. With the other side not streaming, or
     * stalled, the frame is sent. Taking a frame clears this side's stall.
     *
     * @param exact tsUs is the scanner's own clock, not the time the phone received the frame
     * @param lost  frames this side has lost or left out since it joined (queue drops, USB errors, decimation)
     */
    synchronized boolean admit(int side, long tsUs, int fps, boolean exact, long lost) throws InterruptedException {
        long tol = 1_000_000L / Math.max(fps, 1) / 2;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PAIR_WAIT_MS);
        sides[side].stalled = false;
        sides[side].noteLost(lost, tsUs);
        sides[side].add(tsUs);
        notifyAll();
        Side self = sides[side];
        Side other = sides[1 - side];
        while (true) {
            if (!other.active || other.stalled) return true;
            if (other.n > 0 && other.resetEpoch >= self.resetEpoch && other.newest() >= tsUs - tol) {
                return other.has(tsUs, tol) || (!exact && !other.losing(tsUs));
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                other.stalled = true;
                return true;
            }
            TimeUnit.NANOSECONDS.timedWait(this, left);
        }
    }
}
