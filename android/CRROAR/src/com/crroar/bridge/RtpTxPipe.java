package com.crroar.bridge;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Interleaved RTP/TCP packetizer and double-buffered async sender for RTSP streams.
 * Overlaps frame N socket writes with frame N+1 encoding while coalescing up to
 * {@link #TX_COALESCE_PKTS} interleaved packets per write to reduce syscalls and short-MSS tails.
 */
final class RtpTxPipe {
    static final int RTP_CHUNK = 60000;
    /** Coalesce up to 4 interleaved RTP packets per TCP write (~240 KB) to cut syscalls & short-MSS tails. */
    static final int TX_COALESCE_PKTS = 4;
    static final int TX_BUF_SIZE = TX_COALESCE_PKTS * (16 + RTP_CHUNK);

    interface Sink {
        boolean isStreaming();
        int rtpChannel();
        int ssrc();
        int nextSeq();
        void send(byte[] buf, int off, int len) throws IOException;
        void onFrameSent(int totalBytes, long arrivalUs);
        void onFatalError();
        void onStuckClose();
    }

    /** Packs one frame (hdr ++ data[0..dlen)) into coalesced interleaved RTP/TCP writes. */
    static long writeRtpFrame(Sink sink, byte[] txBuf, byte[] hdr, int hdrLen, byte[] data, int dlen,
                              int pt, long tsUs) throws IOException {
        int total = hdrLen + dlen;
        int rtpTs = (int) (tsUs * 9 / 100);
        int txPos = 0;
        final int txCap = txBuf.length;
        final int rtpCh = sink.rtpChannel();
        final int ssrc = sink.ssrc();
        long w0 = System.nanoTime();
        for (int off = 0; off < total; off += RTP_CHUNK) {
            if (!sink.isStreaming()) break;
            int chunk = Math.min(RTP_CHUNK, total - off);
            boolean last = off + RTP_CHUNK >= total;
            int pktLen = 16 + chunk;
            if (txPos + pktLen > txCap && txPos > 0) {
                sink.send(txBuf, 0, txPos);
                txPos = 0;
            }
            int seq = sink.nextSeq();
            int rtpLen = 12 + chunk;
            txBuf[txPos] = '$';
            txBuf[txPos + 1] = (byte) rtpCh;
            txBuf[txPos + 2] = (byte) (rtpLen >> 8);
            txBuf[txPos + 3] = (byte) rtpLen;
            txBuf[txPos + 4] = (byte) 0x80;
            txBuf[txPos + 5] = (byte) ((last ? 0x80 : 0) | pt);
            txBuf[txPos + 6] = (byte) (seq >> 8);
            txBuf[txPos + 7] = (byte) seq;
            txBuf[txPos + 8] = (byte) (rtpTs >> 24);
            txBuf[txPos + 9] = (byte) (rtpTs >> 16);
            txBuf[txPos + 10] = (byte) (rtpTs >> 8);
            txBuf[txPos + 11] = (byte) rtpTs;
            txBuf[txPos + 12] = (byte) (ssrc >> 24);
            txBuf[txPos + 13] = (byte) (ssrc >> 16);
            txBuf[txPos + 14] = (byte) (ssrc >> 8);
            txBuf[txPos + 15] = (byte) ssrc;
            int dst = txPos + 16, pos = off, left = chunk;
            if (pos < hdrLen) {
                int k = Math.min(hdrLen - pos, left);
                System.arraycopy(hdr, pos, txBuf, dst, k);
                dst += k; pos += k; left -= k;
            }
            if (left > 0) System.arraycopy(data, pos - hdrLen, txBuf, dst, left);
            txPos += pktLen;
            if (last || txPos + 16 + RTP_CHUNK > txCap) {
                sink.send(txBuf, 0, txPos);
                txPos = 0;
            }
        }
        return System.nanoTime() - w0;
    }

    private final Sink sink;
    private final Object lock = new Object();
    private final byte[][] bufs = new byte[2][];
    private final byte[][] hdrs = {new byte[34], new byte[34]};
    private final int[] dlens = new int[2];
    private final long[] tsUss = new long[2];
    private final long[] arrivalUss = new long[2];
    private int readySlot = -1;
    private int freeSlot = 0;
    private boolean closed;
    private volatile IOException error;
    private final AtomicLong wrNsAcc = new AtomicLong();
    private final AtomicLong wrMaxAcc = new AtomicLong();
    private final AtomicLong gateWrNsAcc = new AtomicLong();
    private final AtomicLong gateWrMaxAcc = new AtomicLong();
    private volatile long lastWrMs;
    private final Thread thread;

    RtpTxPipe(String threadName, Sink sink, int hdrLen, int pt, int initialCap) {
        this.sink = sink;
        bufs[0] = new byte[initialCap];
        bufs[1] = new byte[initialCap];
        thread = new Thread(() -> run(hdrLen, pt), threadName);
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    void submit(byte[] hdr, int hdrLen, byte[] data, int dlen, long tsUs, long arrivalUs)
            throws IOException, InterruptedException {
        int slot;
        synchronized (lock) {
            while (readySlot >= 0 && !closed && error == null) lock.wait();
            if (error != null) throw error;
            if (closed) return;
            slot = freeSlot;
            freeSlot = 1 - slot;
        }
        byte[] dst = bufs[slot];
        if (dst.length < dlen) {
            dst = new byte[Math.max(dlen, dst.length + (dst.length >> 1))];
            bufs[slot] = dst;
        }
        System.arraycopy(hdr, 0, hdrs[slot], 0, hdrLen);
        System.arraycopy(data, 0, dst, 0, dlen);
        dlens[slot] = dlen;
        tsUss[slot] = tsUs;
        arrivalUss[slot] = arrivalUs;
        synchronized (lock) {
            if (error != null) throw error;
            if (closed) return;
            readySlot = slot;
            lock.notifyAll();
        }
    }

    IOException error() { return error; }
    long drainWrNs() { return wrNsAcc.getAndSet(0); }
    long drainWrMaxNs() { return wrMaxAcc.getAndSet(0); }
    long drainGateWrNs() { return gateWrNsAcc.getAndSet(0); }
    long drainGateWrMaxNs() { return gateWrMaxAcc.getAndSet(0); }
    long lastWriteMs() { return lastWrMs; }

    private void run(int hdrLen, int pt) {
        Otter.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try {
            byte[] txBuf = new byte[TX_BUF_SIZE];
            while (true) {
                int slot;
                synchronized (lock) {
                    while (readySlot < 0 && !closed) {
                        try { lock.wait(); } catch (InterruptedException e) { return; }
                    }
                    if (readySlot < 0) return;
                    slot = readySlot;
                    readySlot = -1;
                    lock.notifyAll();
                }
                long wd = writeRtpFrame(sink, txBuf, hdrs[slot], hdrLen, bufs[slot], dlens[slot], pt, tsUss[slot]);
                lastWrMs = wd / 1_000_000L;
                wrNsAcc.addAndGet(wd);
                gateWrNsAcc.addAndGet(wd);
                long curMax;
                while (wd > (curMax = wrMaxAcc.get()) && !wrMaxAcc.compareAndSet(curMax, wd)) { }
                while (wd > (curMax = gateWrMaxAcc.get()) && !gateWrMaxAcc.compareAndSet(curMax, wd)) { }
                if (sink.isStreaming()) sink.onFrameSent(hdrLen + dlens[slot], arrivalUss[slot]);
            }
        } catch (Throwable t) {
            IOException ioe = t instanceof IOException ? (IOException) t
                    : new IOException("tx pipe failed: " + t, t);
            synchronized (lock) {
                error = ioe;
                closed = true;
                lock.notifyAll();
            }
            sink.onFatalError();
        } finally {
            synchronized (lock) {
                closed = true;
                lock.notifyAll();
            }
        }
    }

    void close() {
        synchronized (lock) {
            closed = true;
            readySlot = -1;
            lock.notifyAll();
        }
        thread.interrupt();
        boolean interrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (thread.isAlive()) {
                long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                if (leftMs <= 0) break;
                try {
                    thread.join(leftMs);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (thread.isAlive()) {
                sink.onStuckClose();
                long d2 = System.nanoTime() + 300_000_000L;
                while (thread.isAlive()) {
                    long leftMs = (d2 - System.nanoTime() + 999_999L) / 1_000_000L;
                    if (leftMs <= 0) break;
                    try {
                        thread.join(leftMs);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
