package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

/** Lockstep pairing of left/right IR streams plus CR-ROAR generational/clock-reset hardening and big-USB default. */
public class IrPairsTest {
    private static final int FPS = 50;
    private static final long PERIOD = 20_000;

    private static long ts(int i) {
        return 5_000_000L + i * PERIOD;
    }

    private static long[] frames(int count, IntPredicate keep, long offsetUs) {
        return IntStream.range(0, count).filter(keep).mapToLong(i -> ts(i) + offsetUs).toArray();
    }

    private static List<Long> list(long[] ts) {
        List<Long> out = new ArrayList<>();
        for (long t : ts) out.add(t);
        return out;
    }

    private static boolean[] sender(IrPairs pairs, int side, long[] ts, long pauseMs) throws Exception {
        boolean[] ok = new boolean[ts.length];
        for (int i = 0; i < ts.length; i++) {
            if (pauseMs > 0) Thread.sleep(pauseMs);
            ok[i] = pairs.admit(side, ts[i], FPS);
        }
        return ok;
    }

    private static boolean[][] run(long[] left, long leftPauseMs, long[] right, long rightPauseMs) throws Exception {
        IrPairs pairs = new IrPairs();
        pairs.join(0);
        pairs.join(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<boolean[]> l = pool.submit(() -> sender(pairs, 0, left, leftPauseMs));
            Future<boolean[]> r = pool.submit(() -> sender(pairs, 1, right, rightPauseMs));
            return new boolean[][]{l.get(30, TimeUnit.SECONDS), r.get(30, TimeUnit.SECONDS)};
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<Long> pick(long[] ts, boolean[] ok, boolean want) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < ts.length; i++) if (ok[i] == want) out.add(ts[i]);
        return out;
    }

    private static <T> Future<T> later(ExecutorService pool, long delayMs, Callable<T> what) {
        return pool.submit(() -> {
            Thread.sleep(delayMs);
            return what.call();
        });
    }

    @Test
    public void matchedStreamsAdmitAllFrames() throws Exception {
        long[] left = frames(30, i -> true, 0);
        long[] right = frames(30, i -> true, 0);
        boolean[][] ok = run(left, 1, right, 1);
        assertEquals(30, pick(left, ok[0], true).size());
        assertEquals(30, pick(right, ok[1], true).size());
    }

    @Test
    public void dropsOnEitherSideAreDroppedByBoth() throws Exception {
        long[] left = frames(40, i -> i % 4 != 2, 0);
        long[] right = frames(40, i -> i % 5 != 3, 0);
        boolean[][] ok = run(left, 1, right, 2);
        List<Long> sentLeft = pick(left, ok[0], true);
        List<Long> sentRight = pick(right, ok[1], true);
        assertEquals("left and right must send identical exposure timestamps", sentLeft, sentRight);
        assertEquals(list(frames(40, i -> i % 4 != 2 && i % 5 != 3, 0)), sentLeft);
    }

    @Test
    public void arrivalTimesAFewMsApartStillPair() throws Exception {
        long[] left = frames(30, i -> true, 0);
        long[] right = frames(30, i -> i % 3 != 1, 3_000);
        boolean[][] ok = run(left, 1, right, 0);
        assertEquals(list(frames(30, i -> i % 3 == 1, 0)), pick(left, ok[0], false));
        assertEquals(20, pick(left, ok[0], true).size());
        assertEquals(20, pick(right, ok[1], true).size());
    }

    @Test
    public void aSilentOtherSideIsWaitedForThenIgnored() throws Exception {
        IrPairs pairs = new IrPairs();
        pairs.join(0);
        pairs.join(1);
        long t0 = System.nanoTime();
        assertTrue(pairs.admit(0, ts(0), FPS));
        long waitedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("waited " + waitedMs + " ms", waitedMs >= IrPairs.PAIR_WAIT_MS - 50);
        assertTrue("waited " + waitedMs + " ms", waitedMs < IrPairs.PAIR_WAIT_MS + 400);
    }

    @Test
    public void aStalledSideIsNotWaitedForUntilItTakesAFrame() throws Exception {
        IrPairs pairs = new IrPairs();
        pairs.join(0);
        pairs.join(1);
        assertTrue("the right side never took a frame", pairs.admit(0, ts(0), FPS));
        long t0 = System.nanoTime();
        for (int i = 1; i < 6; i++) assertTrue(pairs.admit(0, ts(i), FPS));
        long waitedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("waited " + waitedMs + " ms for a stalled side", waitedMs < IrPairs.PAIR_WAIT_MS / 2);
        // the right side takes a frame again, so the left one waits for it again
        assertTrue(pairs.admit(1, ts(5), FPS));
        t0 = System.nanoTime();
        assertTrue(pairs.admit(0, ts(6), FPS));
        waitedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("waited " + waitedMs + " ms", waitedMs >= IrPairs.PAIR_WAIT_MS - 50);
    }

    @Test
    public void aRestartedSideStartsAfreshAndLeavingEndsTheWait() throws Exception {
        IrPairs pairs = new IrPairs();
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            int g1 = pairs.join(1);
            assertTrue(pairs.admit(1, ts(10), FPS));
            pairs.leave(1, g1);
            int g2 = pairs.join(1);
            pairs.join(0);
            Future<Boolean> right = later(pool, 20, () -> pairs.admit(1, ts(11), FPS));
            assertFalse("the right side took ts(10) before its restart", pairs.admit(0, ts(10), FPS));
            right.get(5, TimeUnit.SECONDS);
            // a side waiting for its partner is released as soon as the other side leaves
            long t0 = System.nanoTime();
            Future<Boolean> leave = later(pool, 50, () -> {
                pairs.leave(1, g2);
                return true;
            });
            assertTrue(pairs.admit(0, ts(20), FPS));
            long waitedMs = (System.nanoTime() - t0) / 1_000_000;
            leave.get(5, TimeUnit.SECONDS);
            assertTrue("waited " + waitedMs + " ms", waitedMs < IrPairs.PAIR_WAIT_MS / 2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void staleLeaveTokenCannotDeactivateNewerSession() throws Exception {
        IrPairs pairs = new IrPairs();
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            int oldGen = pairs.join(1);
            int newGen = pairs.join(1);
            pairs.join(0);
            // Stale leave from old session must be ignored: side 1 stays active and pairs with side 0.
            pairs.leave(1, oldGen);
            Future<Boolean> right = later(pool, 20, () -> pairs.admit(1, ts(30), FPS));
            assertFalse("side 1 is still active so unmatched ts(29) must be rejected", pairs.admit(0, ts(29), FPS));
            assertTrue("matched ts(30) must be admitted on side 0", pairs.admit(0, ts(30), FPS));
            assertTrue("matched ts(30) must be admitted on side 1", right.get(5, TimeUnit.SECONDS));
            pairs.leave(1, newGen);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void backwardPtsClockReanchorResetsHistoryCleanly() throws Exception {
        IrPairs pairs = new IrPairs();
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            pairs.join(0);
            pairs.join(1);
            // Establish high pre-reset timestamps on both sides
            Future<Boolean> r1 = pool.submit(() -> pairs.admit(1, 500_000_000L, FPS));
            assertTrue(pairs.admit(0, 500_000_000L, FPS));
            assertTrue(r1.get(5, TimeUnit.SECONDS));
            // Simulate PtsClock jumping backward by >1 s to a new base (10_000_000 us); side 0 arrives 20 ms before side 1.
            Future<Boolean> r2 = later(pool, 20, () -> pairs.admit(1, 10_000_000L, FPS));
            assertTrue("post-reset paired frame must wait for partner and be admitted", pairs.admit(0, 10_000_000L, FPS));
            assertTrue("partner post-reset paired frame must be admitted", r2.get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /** One late right frame among timely ones, both sides streaming; which of the 20 left frames go out. */
    private static int leftSentWithOneLateRightFrame(boolean exact, long rightLost) throws Exception {
        IrPairs pairs = new IrPairs();
        pairs.join(0);
        pairs.join(1);
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<Integer> right = pool.submit(() -> {
                int n = 0;
                for (int i = 0; i < 20; i++) if (pairs.admit(1, ts(i) + (i == 10 ? 15_000 : 0), FPS, exact, rightLost)) n++;
                return n;
            });
            int sent = 0;
            for (int i = 0; i < 20; i++) if (pairs.admit(0, ts(i), FPS, exact, 0)) sent++;
            right.get(10, TimeUnit.SECONDS);
            return sent;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void aLateArrivalOnACleanLinkCostsNoFrame() throws Exception {
        // 0.7.3 dropped good frames of both eyes whenever a busy phone took one frame in >half a period late
        assertEquals("arrival times, nothing lost", 20, leftSentWithOneLateRightFrame(false, 0));
        assertEquals("arrival times, the right side is losing frames", 19, leftSentWithOneLateRightFrame(false, 3));
        assertEquals("the scanner's own clock is exact", 19, leftSentWithOneLateRightFrame(true, 0));
    }

    @Test
    public void largerUsbTransfersEnabledByDefault() {
        assertTrue("Larger USB transfers should default ON (Android 9+ guarded in UvcCapture)",
                BridgeConfig.DEFAULT_BIG_USB_XFERS);
    }
}
