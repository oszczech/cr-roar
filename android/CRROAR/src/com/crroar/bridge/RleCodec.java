package com.crroar.bridge;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Y8 -> "RLE" (OB_FMT_RLE, 8x8 block-variance RLE) for Raptor / Sermoon IR streams.
 *   header 256 B LE: u32 0xAABBCCEE, u32 0xFF020000, u16 1, u16 W, u16 H, u16 1, zeros
 *   body: 8x8 blocks in raster order; a run of N flat blocks = count(N) + N mean bytes,
 *         each detailed block = 0x00 + 64 raw bytes; count = N/255 x 0xFF then N%255.
 *   flat: (Q - (S*S >> 6)) / 63 <= threshold (S = sum, Q = sum of squares; mean = S >> 6).
 * Frames shorter than padTo are zero-padded (standard bridge pads to 1500). Pure Java: no Android imports.
 */
final class RleCodec implements IrEncoder {
    static final int MAGIC = 0xAABBCCEE, VERSION = 0xFF020000, HEADER = 256;
    private static final int PARALLEL_MIN_BLOCKS = 8000;
    private static volatile ExecutorService pool;

    private static ExecutorService workerPool() {
        ExecutorService p = pool;
        if (p == null) {
            synchronized (RleCodec.class) {
                p = pool;
                if (p == null) {
                    p = Executors.newFixedThreadPool(2, r -> {
                        Thread t = new Thread(() -> {
                            Otter.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
                            r.run();
                        }, "rle-stripe");
                        t.setDaemon(true);
                        t.setPriority(Thread.MAX_PRIORITY - 1);
                        return t;
                    });
                    pool = p;
                }
            }
        }
        return p;
    }

    final int w, h, padTo;
    volatile int threshold;
    private final int bw, bh;
    private final boolean parallel;
    private final byte[] out, means;
    // Reusable bottom-half buffers for 2-way horizontal stripe parallelism (null when single-threaded)
    private final byte[] botOut, botHeadMeans, botMeans;
    long encodes, encodeNs, bytes;

    RleCodec(int w, int h, int threshold, int padTo) {
        this(w, h, threshold, padTo, Runtime.getRuntime().availableProcessors() >= 4);
    }

    RleCodec(int w, int h, int threshold, int padTo, boolean allowParallel) {
        this.w = w;
        this.h = h;
        this.threshold = threshold;
        this.padTo = padTo;
        bw = w / 8;
        bh = h / 8;
        int blocks = bw * bh;
        out = new byte[Math.max(padTo, HEADER + blocks * 65 + blocks / 255 + 16)];
        means = new byte[blocks];
        this.parallel = allowParallel && bh >= 2 && blocks >= PARALLEL_MIN_BLOCKS;
        if (this.parallel) {
            int botBlocks = (bh - bh / 2) * bw;
            botOut = new byte[botBlocks * 65 + botBlocks / 255 + 16];
            botHeadMeans = new byte[botBlocks];
            botMeans = new byte[botBlocks];
        } else {
            botOut = null;
            botHeadMeans = null;
            botMeans = null;
        }
        putU32(0, MAGIC);
        putU32(4, VERSION);
        putU16(8, 1);
        putU16(10, w);
        putU16(12, h);
        putU16(14, 1);
    }

    private void putU32(int o, int v) { out[o] = (byte) v; out[o + 1] = (byte) (v >> 8); out[o + 2] = (byte) (v >> 16); out[o + 3] = (byte) (v >>> 24); }
    private void putU16(int o, int v) { out[o] = (byte) v; out[o + 1] = (byte) (v >> 8); }

    @Override public byte[] buf() { return out; }
    @Override public long[] stats() { return new long[]{encodes, bytes, encodeNs}; }

    private static int flushRun(byte[] dst, int p, byte[] m, int n) {
        if (n < 255) {
            dst[p++] = (byte) n;
        } else {
            int q = n / 255;
            for (int k = q; k > 0; k--) dst[p++] = (byte) 0xFF;
            dst[p++] = (byte) (n - q * 255);
        }
        System.arraycopy(m, 0, dst, p, n);
        return p + n;
    }

    /** Encodes a block-row range [byStart, byEnd). If holdLeading is true, leading flat blocks go into headMeans. */
    private static long encodeStripe(byte[] y, int w, int bw, int byStart, int byEnd, int maxDiff,
                                     byte[] dst, int startPos, byte[] meansBuf, byte[] headMeans,
                                     boolean holdLeading, boolean flushTrailing, boolean checkInterrupt) {
        final int w2 = w << 1, rowStride = w << 3;
        int p = startPos, run = 0, headRun = 0;
        boolean leading = holdLeading;
        for (int by = byStart, rowBase = byStart * rowStride; by < byEnd; by++, rowBase += rowStride) {
            if (checkInterrupt && (by & 7) == 0 && Thread.currentThread().isInterrupted()) return -1L;
            for (int bx = 0, base = rowBase; bx < bw; bx++, base += 8) {
                int o = base, s = 0, q = 0;
                for (int r = 0; r < 4; r++, o += w2) {
                    int a0 = y[o] & 0xFF, a1 = y[o + 1] & 0xFF, a2 = y[o + 2] & 0xFF, a3 = y[o + 3] & 0xFF;
                    int a4 = y[o + 4] & 0xFF, a5 = y[o + 5] & 0xFF, a6 = y[o + 6] & 0xFF, a7 = y[o + 7] & 0xFF;
                    int o2 = o + w;
                    int b0 = y[o2] & 0xFF, b1 = y[o2 + 1] & 0xFF, b2 = y[o2 + 2] & 0xFF, b3 = y[o2 + 3] & 0xFF;
                    int b4 = y[o2 + 4] & 0xFF, b5 = y[o2 + 5] & 0xFF, b6 = y[o2 + 6] & 0xFF, b7 = y[o2 + 7] & 0xFF;
                    s += a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7 + b0 + b1 + b2 + b3 + b4 + b5 + b6 + b7;
                    q += a0 * a0 + a1 * a1 + a2 * a2 + a3 * a3 + a4 * a4 + a5 * a5 + a6 * a6 + a7 * a7
                            + b0 * b0 + b1 * b1 + b2 * b2 + b3 * b3 + b4 * b4 + b5 * b5 + b6 * b6 + b7 * b7;
                }
                if (q - ((s * s) >> 6) <= maxDiff) {         // flat: one mean byte in the current run
                    if (leading) headMeans[headRun++] = (byte) (s >> 6);
                    else meansBuf[run++] = (byte) (s >> 6);
                } else {                                     // detailed: end the run, then 00 + 64 raw bytes
                    if (leading) {
                        leading = false;
                    } else if (run > 0) {
                        p = flushRun(dst, p, meansBuf, run);
                        run = 0;
                    }
                    dst[p++] = 0;
                    for (int r = 0, src = base; r < 8; r++, src += w, p += 8) {
                        dst[p] = y[src];
                        dst[p + 1] = y[src + 1];
                        dst[p + 2] = y[src + 2];
                        dst[p + 3] = y[src + 3];
                        dst[p + 4] = y[src + 4];
                        dst[p + 5] = y[src + 5];
                        dst[p + 6] = y[src + 6];
                        dst[p + 7] = y[src + 7];
                    }
                }
            }
        }
        if (flushTrailing && !leading && run > 0) {
            p = flushRun(dst, p, meansBuf, run);
            run = 0;
        }
        int aux = holdLeading ? headRun : run;
        return ((long) p << 32) | (aux & 0xFFFFFFFFL);
    }

    /** Encodes the Y8 frame (len >= w*h); the result is buf()[0..return value), or -1 if interrupted. */
    @Override public int encode(byte[] y) {
        if (y == null || y.length < w * h) throw new IllegalArgumentException("short Y8 frame");
        if (Thread.currentThread().isInterrupted()) return -1;
        long t0 = System.nanoTime();
        int thr = threshold;
        // (q - ((s*s) >> 6)) / 63 <= thr  <=>  (q - ((s*s) >> 6)) <= thr * 63 + 62  (diff >= 0 always by Cauchy-Schwarz)
        int maxDiff = thr < 0 ? -1 : (thr >= 66057 ? Integer.MAX_VALUE : thr * 63 + 62);
        int p;
        if (!parallel) {
            long r = encodeStripe(y, w, bw, 0, bh, maxDiff, out, HEADER, means, null, false, true, false);
            p = (int) (r >>> 32);
        } else {
            final int mid = bh >> 1;
            // 0=pending, 1=running, 2=cancelled before start (avoids hanging on botDone if FutureTask is cancelled while queued)
            final java.util.concurrent.atomic.AtomicInteger botState = new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.CountDownLatch botDone = new java.util.concurrent.CountDownLatch(1);
            Future<Long> botFut = workerPool().submit(() -> {
                if (!botState.compareAndSet(0, 1)) return -1L;
                try {
                    return encodeStripe(y, w, bw, mid, bh, maxDiff, botOut, 0, botMeans, botHeadMeans, true, true, true);
                } finally {
                    botDone.countDown();
                }
            });
            long topRes;
            try {
                topRes = encodeStripe(y, w, bw, 0, mid, maxDiff, out, HEADER, means, null, false, false, true);
            } catch (Throwable t) {
                cancelAndAwait(botFut, botState, botDone);
                throw t;
            }
            if (topRes < 0 || Thread.currentThread().isInterrupted()) {
                boolean wasInt = Thread.interrupted();
                cancelAndAwait(botFut, botState, botDone);
                if (wasInt || topRes < 0) Thread.currentThread().interrupt();
                return -1;
            }
            long botRes;
            try {
                botRes = botFut.get();
                if (botRes < 0) return -1;
            } catch (InterruptedException ie) {
                cancelAndAwait(botFut, botState, botDone);
                Thread.currentThread().interrupt();
                return -1;
            } catch (Exception e) {
                cancelAndAwait(botFut, botState, botDone);
                if (Thread.currentThread().isInterrupted()) return -1;
                botRes = encodeStripe(y, w, bw, mid, bh, maxDiff, botOut, 0, botMeans, botHeadMeans, true, true, false);
            }
            p = (int) (topRes >>> 32);
            int topRun = (int) topRes;
            int botLen = (int) (botRes >>> 32);
            int botHeadRun = (int) botRes;
            int seamRun = topRun + botHeadRun;
            if (seamRun > 0) {
                if (seamRun < 255) {
                    out[p++] = (byte) seamRun;
                } else {
                    int q = seamRun / 255;
                    for (int k = q; k > 0; k--) out[p++] = (byte) 0xFF;
                    out[p++] = (byte) (seamRun - q * 255);
                }
                if (topRun > 0) {
                    System.arraycopy(means, 0, out, p, topRun);
                    p += topRun;
                }
                if (botHeadRun > 0) {
                    System.arraycopy(botHeadMeans, 0, out, p, botHeadRun);
                    p += botHeadRun;
                }
            }
            if (botLen > 0) {
                System.arraycopy(botOut, 0, out, p, botLen);
                p += botLen;
            }
        }
        if (p < padTo) {
            java.util.Arrays.fill(out, p, padTo, (byte) 0);
            p = padTo;
        }
        encodeNs += System.nanoTime() - t0;
        encodes++;
        bytes += p;
        return p;
    }

    private static void cancelAndAwait(Future<?> fut, java.util.concurrent.atomic.AtomicInteger state,
                                       java.util.concurrent.CountDownLatch done) {
        boolean neverStarted = state.compareAndSet(0, 2);
        fut.cancel(true);
        if (!neverStarted) awaitUninterruptibly(done);
    }

    private static void awaitUninterruptibly(java.util.concurrent.CountDownLatch latch) {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    latch.await();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** What encode() would return (without padding) at each threshold. Diagnostics only (rle_probe). */
    static int[] sizesAt(byte[] y, int w, int h, int[] thresholds) {
        int bw = w / 8, bh = h / 8;
        int[] var = new int[bw * bh];
        for (int by = 0; by < bh; by++) {
            for (int bx = 0; bx < bw; bx++) {
                int base = by * 8 * w + bx * 8, s = 0, q = 0;
                for (int r = 0; r < 8; r++) {
                    int o = base + r * w;
                    for (int c = 0; c < 8; c++) {
                        int v = y[o + c] & 0xFF;
                        s += v;
                        q += v * v;
                    }
                }
                var[by * bw + bx] = (q - ((s * s) >> 6)) / 63;
            }
        }
        int[] out = new int[thresholds.length];
        for (int i = 0; i < thresholds.length; i++) {
            int p = HEADER, run = 0;
            for (int v : var) {
                if (v <= thresholds[i]) {
                    run++;
                } else {
                    if (run > 0) { p += run / 255 + 1 + run; run = 0; }
                    p += 65;
                }
            }
            if (run > 0) p += run / 255 + 1 + run;
            out[i] = p;
        }
        return out;
    }
}
