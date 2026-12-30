package com.crroar.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * One UVC stream that carries both IR cameras, told apart by the first SCR byte of each frame's payload header
 * (the Sermoon S1: 0xA2 left, 0xA3 right). One capture runs while either camera's RTSP session does, and each
 * session gets only its own camera's frames.
 */
final class SharedIrCapture {
    private final FrameSource cap;
    private final UsbDesc.Profile p;
    private final Map<Integer, SharedIrCapture> registry;
    private final int key;
    private final Map<Integer, Cam> cams = new HashMap<>();
    /** Lock-free tag -> Cam table for pumpLoop (avoids synchronized + Integer boxing on every frame at 80-90 fps). */
    private final AtomicReferenceArray<Cam> camLut = new AtomicReferenceArray<>(256);
    private final Thread pump;
    private final java.util.concurrent.atomic.AtomicBoolean capClosed = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean closed;
    /** Frames of a camera no session has open (the other camera while only one streams). */
    volatile long otherFrames;

    private SharedIrCapture(FrameSource cap, UsbDesc.Profile p, Map<Integer, SharedIrCapture> registry, int key) {
        this.cap = cap;
        this.p = p;
        this.registry = registry;
        this.key = key;
        pump = new Thread(this::pumpLoop, "ir-split-" + key);
    }

    /**
     * Opens camera tag on the shared capture for node key, starting the capture (make) if none runs. Both cameras
     * must use the same mode, since it's one UVC stream.
     */
    static Cam open(Map<Integer, SharedIrCapture> registry, int key, int tag, UsbDesc.Profile p, int depth,
                    Callable<FrameSource> make) throws Exception {
        synchronized (registry) {
            SharedIrCapture s = registry.get(key);
            SharedIrCapture dead = null;
            if (s != null) {
                synchronized (s) {
                    if (s.closed || s.cap.isDead()) {
                        registry.remove(key, s);
                        dead = s;
                        s = null;
                    } else if (!s.p.key().equals(p.key())) {
                        throw new IOException("the other IR camera on this stream runs " + s.p.key() + ", asked " + p.key());
                    } else {
                        if (s.cams.containsKey(tag)) throw new IOException(String.format("IR camera %02x already open", tag));
                        Cam c = s.new Cam(tag, Math.max(2, depth));
                        s.cams.put(tag, c);
                        if (tag >= 0 && tag < 256) s.camLut.set(tag, c);
                        BLog.log("ir_split_open", "node", key, "camera", String.format("%02x", tag), "profile", p.key(),
                                "open", s.cams.size());
                        return c;
                    }
                }
            }
            if (dead != null) dead.shutdownCaptureLocked();
            FrameSource c = make.call();
            try {
                c.start();
            } catch (Throwable e) {
                c.close();
                throw e;
            }
            s = new SharedIrCapture(c, p, registry, key);
            Cam cam = s.new Cam(tag, Math.max(2, depth));
            s.cams.put(tag, cam);
            if (tag >= 0 && tag < 256) s.camLut.set(tag, cam);
            registry.put(key, s);
            s.pump.start();
            BLog.log("ir_split_open", "node", key, "camera", String.format("%02x", tag), "profile", p.key(),
                    "open", s.cams.size());
            return cam;
        }
    }

    private void pumpLoop() {
        Otter.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try {
            while (!closed) {
                UvcCapture.Frame f = cap.take(500);
                if (f == null) {
                    if (cap.isDead()) break;
                    continue;
                }
                int m = f.meta;
                Cam c = m >= 0 && m < 256 ? camLut.get(m) : null;
                if (c == null) {
                    otherFrames++;
                    cap.release(f);
                } else {
                    c.offer(f);
                }
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException | OutOfMemoryError e) {
            BLog.log("ir_split_error", "node", key, "err", String.valueOf(e));
        } finally {
            // Wake any camera sessions blocked in Cam.take() once capture dies on USB unplug.
            // Never acquire `registry` here: detach() holds `registry` while joining this thread.
            List<Cam> open;
            synchronized (this) {
                closed = true;
                open = new ArrayList<>(cams.values());
            }
            for (Cam c : open) c.drain();
        }
    }

    private void detach(Cam c) {
        synchronized (registry) {
            boolean removed;
            boolean last;
            synchronized (this) {
                removed = cams.remove(c.tag, c);
                if (c.tag >= 0 && c.tag < 256) camLut.compareAndSet(c.tag, c, null);
                last = cams.isEmpty();
            }
            c.drain();
            if (!removed) return;
            BLog.log("ir_split_close", "node", key, "camera", String.format("%02x", c.tag), "other_frames", otherFrames,
                    "last", last);
            if (!last) return;
            registry.remove(key, this);
            shutdownCaptureLocked();
        }
    }

    /** Idempotently stops the pump thread and closes cap once (called under registry lock on last detach or dead eviction). */
    private void shutdownCaptureLocked() {
        List<Cam> leftover;
        synchronized (this) {
            closed = true;
            leftover = new ArrayList<>(cams.values());
            for (Cam lc : leftover) {
                if (lc.tag >= 0 && lc.tag < 256) camLut.compareAndSet(lc.tag, lc, null);
            }
        }
        for (Cam lc : leftover) lc.drain();
        pump.interrupt();
        if (pump != Thread.currentThread()) {
            boolean interrupted = Thread.interrupted();
            try {
                long deadline = System.nanoTime() + 2_000_000_000L;
                while (pump.isAlive()) {
                    long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                    if (leftMs <= 0) break;
                    try {
                        pump.join(leftMs);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        if (capClosed.compareAndSet(false, true)) {
            SessionStats.cur.uvcErrors.addAndGet(cap.uvcErrors());
            cap.close();
        }
    }

    /** One camera's view of the shared capture: its own frame queue, oldest dropped when the sender falls behind. */
    final class Cam implements FrameSource {
        final int tag;
        private final int depth;
        private final ArrayDeque<UvcCapture.Frame> q = new ArrayDeque<>();
        private volatile long captured, drops;
        private boolean done;

        Cam(int tag, int depth) {
            this.tag = tag;
            this.depth = depth;
        }

        void offer(UvcCapture.Frame f) {
            UvcCapture.Frame old = null;
            synchronized (q) {
                if (done) {
                    old = f;
                } else {
                    captured++;
                    if (q.size() >= depth) {
                        old = q.pollFirst();
                        drops++;
                    }
                    q.addLast(f);
                    q.notifyAll();
                }
            }
            if (old != null) cap.release(old);
        }

        void drain() {
            List<UvcCapture.Frame> toRelease;
            synchronized (q) {
                done = true;
                toRelease = q.isEmpty() ? null : new ArrayList<>(q);
                q.clear();
                q.notifyAll();
            }
            if (toRelease != null) for (UvcCapture.Frame f : toRelease) cap.release(f);
        }

        /** Other-camera frames seen so far on the shared stream. */
        long otherFrames() { return otherFrames; }

        @Override public void start() { }

        @Override public UvcCapture.Frame take(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            synchronized (q) {
                while (q.isEmpty()) {
                    long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                    if (leftMs <= 0 || done) return null;
                    q.wait(leftMs);
                }
                return q.pollFirst();
            }
        }

        @Override public void release(UvcCapture.Frame f) {
            if (f != null) cap.release(f);
        }

        @Override public long framesCaptured() {
            return captured;
        }

        @Override public long framesDroppedQueue() {
            return drops;
        }

        /** Counted once for the shared capture when it closes. */
        @Override public long uvcErrors() { return 0; }

        @Override public boolean isDead() { return done || cap.isDead(); }

        @Override public void close() {
            detach(this);
        }
    }
}
