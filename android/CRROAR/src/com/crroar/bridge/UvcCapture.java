package com.crroar.bridge;

import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * One UVC bulk capture (replaces v4l2.Capture): VS_PROBE/VS_COMMIT, several queued UsbRequests,
 * payload-header stripping and frame assembly following uvcvideo's bulk decoder
 * (uvc_video_decode_bulk/start/data/end).
 */
public final class UvcCapture implements Otter.Sink, FrameSource {
    public static final class Frame {
        public final byte[] data;
        public int len;
        public long tsUs;
        /** Monotonic phone arrival time (µs, never replaced by hardware PTS) for accurate latency histograms. */
        public long arrivalUs;
        /** tsUs is the scanner's own clock (its PTS), not the time the phone received the frame. */
        boolean scannerClock;
        /** True when data[] carries a pre-filled neutral NV21 chroma tail [w*h..nv21Len) for zero-copy IrJpeg. */
        final boolean nv21Backed;
        boolean err;
        /**
         * The frame's tag byte: the first byte of the SCR field of its first UVC payload header, -1 without SCR.
         * Orbbec scanners put per-frame data there instead of a clock (Otter IR: 0xA2 / 0xFF, color 0x3C), and the
         * Raptor marks each IR frame's light type with it [I] (ScannerModel.irLightTypes).
         */
        public int meta = -1;
        /** The SCR field's second byte, -1 without SCR (the Sermoon S1's light type code, with meta its camera). */
        public int meta2 = -1;
        final byte[] firstHdr = new byte[HDR_KEEP], lastHdr = new byte[HDR_KEEP];
        int firstHdrLen, lastHdrLen;
        Frame(int cap) { this(cap, 0, false); }
        Frame(int cap, int yLen, boolean nv21Backed) {
            data = new byte[cap];
            this.nv21Backed = nv21Backed;
            if (nv21Backed && yLen > 0 && cap > yLen) java.util.Arrays.fill(data, yLen, cap, (byte) 128);
        }
    }

    /** Payload header bytes kept per frame, for the light type and the uvc_hdr log lines. */
    static final int HDR_KEEP = 64;

    /** Offset of the vendor bytes in a UVC payload header: after length, info, PTS (4) and SCR (6) when present. */
    static int vendorOffset(int info) {
        return 2 + ((info & 0x04) != 0 ? 4 : 0) + ((info & 0x08) != 0 ? 6 : 0);
    }

    /** First vendor byte of a payload header (h[0] = length, h[1] = info), or -1 if it has none. */
    static int vendorByte(byte[] h, int n) {
        if (n < 2) return -1;
        int hl = Math.min(h[0] & 0xFF, n), vo = vendorOffset(h[1] & 0xFF);
        return hl > vo ? h[vo] & 0xFF : -1;
    }

    /** First byte of a payload header's SCR field (after PTS when present), or -1 if it has no SCR. */
    static int tagByte(byte[] h, int n) {
        return scrByte(h, n, 0);
    }

    /** Byte i (0..5) of a payload header's SCR field, or -1 if it has no SCR. */
    static int scrByte(byte[] h, int n, int i) {
        if (n < 2) return -1;
        int info = h[1] & 0xFF, hl = Math.min(h[0] & 0xFF, n), at = 2 + ((info & 0x04) != 0 ? 4 : 0) + i;
        return (info & 0x08) != 0 && hl > at ? h[at] & 0xFF : -1;
    }

    private final int maxQueued;                 // finished frames waiting for the sender; pool = this + assembling + consumer

    /**
     * Frames the sender may fall behind before the oldest is dropped: about 250 ms of video (4 frames at 15 fps,
     * 8 at 30). A phone's USB Ethernet transmit path can pause for 50-250 ms. Measured on a Pixel 10 at 30 fps,
     * 133 ms of slack still dropped frames and set off decimation; 266 ms dropped none.
     */
    static int queueDepth(int fps) {
        return Math.max(2, (fps + 3) / 4);
    }
    private static final int URB_BUDGET = 4 << 20; // usbfs_memory_mb is 16 MB on stock kernels; 3 streams share it
    /**
     * Bytes kept queued per stream. A scanner's FIFO overflows when no request is waiting, and the lost chunk
     * breaks the whole frame. 16 x 12 KB (the Raptor's payload size) is under 2 ms at 1920x1200@50: on a
     * Pixel 8 Pro that arrived at 94% of the bytes but only 55% of the frames (issue #15). 1 MB is about 9 ms.
     */
    static final int IN_FLIGHT = 1 << 20;

    /** Requests to keep queued for transfers of xferSize: IN_FLIGHT worth, at least 16, within URB_BUDGET (cap 256). */
    static int urbCount(int xferSize) {
        int safe = Math.max(512, xferSize);
        int n = Math.max(16, (IN_FLIGHT + safe - 1) / safe);
        return Math.max(2, Math.min(256, Math.min(n, URB_BUDGET / safe)));
    }

    /**
     * Transfer size with "larger USB transfers" on (issue #66; the default since 0.7.3). Several whole payloads per request
     * means about 10x fewer completions for the phone's host controller at 12 KB payloads (Raptor, Otter).
     */
    static final int BIG_XFER = 128 * 1024;

    private final Otter o;
    private final UsbDesc.Vs vs;
    public final UsbDesc.Profile p;
    private final String tag;
    private final int expected;          // w*h for GREY, 0 = any size
    private final boolean bigXfers;
    private final boolean nv21Backed;    // true when IrJpeg will compress directly from Frame.data
    int maxPayload, xferSize, frameCap;
    int chunk;                           // bytes parsed as one transfer: xferSize, or maxPayload with bigXfers

    private final ArrayDeque<Frame> free = new ArrayDeque<>();
    private final ArrayDeque<Frame> filled = new ArrayDeque<>();
    private final Object q = new Object();
    private Frame cur;
    private int lastFid = -1;
    private boolean jpegStartSeen;       // reaper thread only
    private int hdrState;                // 0 = expecting a payload header, 1 = in payload, 2 = skipping payload
    private int savedInfo, payloadBytes;

    private final List<Otter.Xfer> xfers = new ArrayList<>();
    private final ArrayDeque<Otter.Xfer> refused = new ArrayDeque<>();   // Android refused to queue these: retried (guarded by this)
    int outstanding;
    private volatile boolean stopping;
    private UsbEndpoint ep;

    // stats (reaper thread; volatile for safe 64-bit cross-thread reads on 32-bit ARM)
    private long urbs, bytes, dropSync, queueFail, parseFail;
    private volatile long frames, dropErr, dropSize, dropQueue, badHdr;
    private long statT0, lastStat;
    private long lastDone = Long.MIN_VALUE, gapMax;   // longest wait between this stream's completed transfers

    /**
     * queued: frames the sender may fall behind (0 = {@link #queueDepth} for the profile's fps).
     * bigXfers: the experimental larger USB transfers ({@link #BIG_XFER}).
     */
    public UvcCapture(Otter o, UsbDesc.Vs vs, UsbDesc.Profile p, int queued, boolean bigXfers) {
        this(o, vs, p, queued, bigXfers, false);
    }

    public UvcCapture(Otter o, UsbDesc.Vs vs, UsbDesc.Profile p, int queued, boolean bigXfers, boolean nv21Backed) {
        this.o = o;
        this.vs = vs;
        this.p = p;
        this.maxQueued = queued > 0 ? Math.min(queued, 32) : queueDepth(p.fps);
        this.tag = "VS" + vs.iface + " " + p.fourcc.trim() + p.width + "x" + p.height + "@" + p.fps;
        this.expected = p.fourcc.equals("GREY") ? p.width * p.height : 0;
        this.bigXfers = bigXfers;
        this.nv21Backed = nv21Backed && this.expected > 0;
    }

    private boolean captureRetained;

    public void start() throws IOException {
        if (!o.retainCapture()) throw new IOException("device closed");
        captureRetained = true;
        try {
            startRetained();
        } catch (Throwable t) {
            if (captureRetained) {
                captureRetained = false;
                o.releaseCapture();
            }
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            throw (Error) t;
        }
    }

    private void startRetained() throws IOException {
        UsbInterface ui = o.iface(vs.iface);
        if (ui == null) throw new IOException("VS interface " + vs.iface + " missing");
        ep = o.endpoint(vs.iface, vs.endpoint);
        if (ep == null) throw new IOException("VS endpoint " + Integer.toHexString(vs.endpoint) + " missing");
        commit();

        int mps = Math.max(ep.getMaxPacketSize(), 512);
        if (maxPayload <= 0) maxPayload = 512 * 1024;
        long rounded = (((long) maxPayload + mps - 1L) / mps) * mps;
        // Cap single-URB size at 512 KB so urbCount never collapses to 2 URBs on large-payload profiles (spanning logic handles it).
        xferSize = rounded > (512L << 10) || rounded <= 0 ? 64 * 1024 : (int) rounded;
        // Android 8.x (API 26-27) UsbRequest.queue refuses buffers > 16 KB (MAX_USBFS_BUFFER_SIZE)
        if (android.os.Build.VERSION.SDK_INT < 28 && xferSize > 16 * 1024) xferSize = 16 * 1024;
        chunk = xferSize;
        // whole payloads only (a full one ends without a short packet, so the next starts right after it);
        // before Android 9, UsbRequest.queue refused buffers over 16 KB
        if (bigXfers && xferSize == maxPayload && android.os.Build.VERSION.SDK_INT >= 28) {
            xferSize = maxPayload * Math.max(1, BIG_XFER / maxPayload);
            chunk = maxPayload;
        }
        if (nv21Backed) frameCap = IrJpeg.nv21Size(p.width, p.height);
        else if (expected > 0) frameCap = expected + 64 * 1024;   // a bit of slack so oversize frames are detectable
        else {
            long calc = Math.max(Math.max((long) p.maxFrameBuf, (long) maxFrameSize), (long) p.width * p.height * 2L);
            frameCap = (int) Math.max(64 * 1024L, Math.min(calc, 32L << 20));
        }
        for (int i = 0; i < maxQueued + 2; i++) free.add(new Frame(frameCap, expected, nv21Backed));

        statT0 = lastStat = System.nanoTime();
        int queued = queueXfers();
        if (queued == 0 && xferSize > chunk) {
            // This phone takes none of the larger transfers: run the stream with single payloads, as before 0.7.3.
            // Because queued == 0, zero URBs were submitted and retryLater() was never registered, so cleanup is race-free.
            BLog.log("uvc_big_xfers_refused", "stream", tag, "xfer", xferSize, "using", chunk);
            synchronized (this) {
                refused.clear();
                for (Otter.Xfer x : xfers) try { x.req.close(); } catch (Exception ignored) { }
                xfers.clear();
            }
            xferSize = chunk;
            queued = queueXfers();
        }
        if (queued == 0) throw new IOException("could not queue any bulk request");
        BLog.log("uvc_start", "stream", tag, "fmt", p.formatIndex, "frm", p.frameIndex, "interval", p.interval,
                "max_payload", maxPayload, "max_frame", maxFrameSize, "xfer", xferSize, "urbs", queued,
                "frame_cap", frameCap, "queue", maxQueued, "big_xfers", bigXfers && xferSize > chunk);
    }

    /** Queues the stream's transfers of xferSize; returns the number submitted (0 if Android refused all of them). */
    private int queueXfers() throws IOException {
        if (o.isClosed()) throw new IOException("device closed");
        int n = urbCount(xferSize);
        int queued = 0;
        synchronized (this) {
            for (int i = 0; i < n; i++) {
                if (o.isClosed()) break;
                Otter.Xfer x = new Otter.Xfer();
                x.buf = ByteBuffer.allocateDirect(xferSize);
                x.req = new UsbRequest();
                if (!x.req.initialize(o.conn, ep)) {
                    try { x.req.close(); } catch (Exception ignored) { }
                    throw new IOException("UsbRequest.initialize failed");
                }
                x.sink = this;
                x.req.setClientData(x);
                xfers.add(x);
                if (x.req.queue(x.buf)) {
                    outstanding++;
                    queued++;
                } else {
                    BLog.log("uvc_queue_failed", "stream", tag, "i", i);
                    refused.add(x);
                }
            }
            if (queued > 0 && !refused.isEmpty()) o.retryLater(this);
        }
        return queued;
    }

    private int maxFrameSize;

    private void commit() throws IOException {
        UsbDesc.Vc vc = o.desc.vcForVs(vs.iface);
        int bcd = vc != null ? vc.bcdUvc : 0x0110;
        int len = bcd >= 0x0150 ? 48 : bcd >= 0x0110 ? 34 : 26;
        byte[] probe = new byte[len];
        Hp.putU16(probe, 0, 1);                 // bmHint: dwFrameInterval fixed
        probe[2] = (byte) p.formatIndex;
        probe[3] = (byte) p.frameIndex;
        Hp.putU32(probe, 4, p.interval);
        int r = o.controlTransfer(0x21, Otter.SET_CUR, 0x0100, vs.iface, probe, len, 1000);
        if (r < 0 && len != 26) {
            len = 26;
            r = o.controlTransfer(0x21, Otter.SET_CUR, 0x0100, vs.iface, probe, len, 1000);
        }
        if (r < 0) throw new IOException("VS_PROBE SET_CUR failed");
        byte[] got = new byte[len];
        r = o.controlTransfer(0xA1, Otter.GET_CUR, 0x0100, vs.iface, got, len, 1000);
        if (r < 26) throw new IOException("VS_PROBE GET_CUR failed (" + r + ")");
        int gl = r;
        r = o.controlTransfer(0x21, Otter.SET_CUR, 0x0200, vs.iface, got, gl, 1000);
        if (r < 0) throw new IOException("VS_COMMIT SET_CUR failed");
        maxFrameSize = Hp.u32(got, 18);
        maxPayload = Hp.u32(got, 22);
        BLog.log("uvc_commit", "stream", tag, "probe_len", gl, "fmt", got[2] & 0xFF, "frm", got[3] & 0xFF,
                "interval", Hp.u32(got, 4), "max_frame", maxFrameSize, "max_payload", maxPayload, "hex", Hp.hex(got, gl));
    }

    // ------------------------------------------------------------------ reaper side
    @Override
    public void onComplete(Otter.Xfer x, int len) {
        if (stopping) {
            synchronized (this) {
                outstanding--;
                notifyAll();
            }
            return;
        }
        long done = System.nanoTime();
        if (lastDone != Long.MIN_VALUE) gapMax = Math.max(gapMax, done - lastDone);
        lastDone = done;
        urbs++;
        bytes += len;
        try {
            feed(x.buf, len);
        } catch (RuntimeException | OutOfMemoryError e) {   // lose this frame, not the transfer
            if (cur != null) cur.err = true;
            if (len < chunk || chunk < xferSize || (maxPayload > 0 && payloadBytes + len >= maxPayload)) {
                hdrState = 0;
                payloadBytes = 0;
            } else {
                hdrState = 2;
                payloadBytes += len;
            }
            if (parseFail++ % 1000 == 0) BLog.log("uvc_parse_error", "stream", tag, "err", String.valueOf(e), "count", parseFail);
        }
        x.buf.clear();
        synchronized (this) {
            if (stopping) {
                outstanding--;
                notifyAll();
                return;
            }
            if (!x.req.queue(x.buf)) {
                outstanding--;
                queueFail++;
                refused.add(x);
                if (refused.size() == 1) BLog.log("uvc_requeue_failed", "stream", tag, "outstanding", outstanding);
                o.retryLater(this);
            }
        }
        if ((urbs & 0xFFL) == 0) {
            long now = System.nanoTime();
            if (now - lastStat > 5_000_000_000L) {
                lastStat = now;
                double dt = (now - statT0) / 1e9;
                BLog.log("uvc_stats", "stream", tag, "frames", frames, "fps", Math.round(frames / dt * 10) / 10.0,
                        "mbps", Math.round(bytes * 8 / dt / 1e5) / 10.0, "urbs", urbs, "drop_err", dropErr,
                        "drop_size", dropSize, "drop_queue", dropQueue, "drop_sync", dropSync, "bad_hdr", badHdr,
                        "queue_fail", queueFail, "tag", histogram(tagCounts), "tag2", histogram(tag2Counts),
                        "vendor", histogram(vendorCounts), "gap_max_ms", gapMax / 1_000_000);
                gapMax = 0;
            }
        }
    }

    /** Reaper thread: a transfer Android refused once is not lost, or the queue would run dry and the stream end. */
    @Override
    public boolean requeue() {
        synchronized (this) {
            if (stopping) return true;
            int back = 0;
            if (outstanding == 0 && cur != null) cur.err = true;   // nothing was listening: part of this frame is missing
            while (!stopping && !refused.isEmpty()) {
                Otter.Xfer x = refused.peekFirst();
                x.buf.clear();
                if (!x.req.queue(x.buf)) return false;
                refused.pollFirst();
                outstanding++;
                back++;
            }
            if (back > 0) BLog.log("uvc_requeue_recovered", "stream", tag, "outstanding", outstanding);
            return true;
        }
    }

    /** One completed transfer of len bytes: a single chunk, or with bigXfers several whole payloads. */
    void feed(ByteBuffer b, int len) {
        if (chunk >= xferSize) {
            process(b, 0, len);
            return;
        }
        for (int at = 0; at < len; at += chunk) process(b, at, Math.min(chunk, len - at));
    }

    /** uvc_video_decode_bulk, on the n bytes at base (splits cleanly if a capped URB crosses maxPayload). */
    private void process(ByteBuffer b, int base, int origN) {
        if (origN == 0) {
            // USB Zero-Length Packet terminates a split bulk payload whose length was a multiple of xferSize.
            if (payloadBytes > 0) {
                if (hdrState == 1) decodeEnd(savedInfo);
                hdrState = 0;
                payloadBytes = 0;
            }
            return;
        }
        int pos = base, rem = origN;
        while (rem > 0) {
            int n = (maxPayload > 0 && payloadBytes + rem > maxPayload) ? (maxPayload - payloadBytes) : rem;
            if (n <= 0) {
                if (hdrState == 1) decodeEnd(savedInfo);
                hdrState = 0;
                payloadBytes = 0;
                continue;
            }
            boolean lastSlice = (n == rem);
            b.limit(pos + n);                  // absolute reads below are checked against the limit
            int off = 0;
            if (hdrState == 0) {
                int hl = n >= 2 ? b.get(pos) & 0xFF : 0;
                int info = n >= 2 ? b.get(pos + 1) & 0xFF : 0;
                if (hl < 2 || hl > n) {
                    badHdr++;
                    hdrState = 2;
                } else if (decodeStart(info)) {
                    hdrState = 1;
                    savedInfo = info;
                    off = hl;
                    if (cur != null) {                  // keep first header always; last header only for the first 6 uvc_hdr logs
                        int k = Math.min(hl, HDR_KEEP);
                        if (cur.len == 0 && cur.firstHdrLen == 0) {
                            b.position(pos);
                            b.get(cur.firstHdr, 0, k);
                            cur.firstHdrLen = k;
                            cur.meta = tagByte(cur.firstHdr, k);
                            cur.meta2 = scrByte(cur.firstHdr, k, 1);
                            if (hdrLogged < 6) {
                                System.arraycopy(cur.firstHdr, 0, cur.lastHdr, 0, k);
                                cur.lastHdrLen = k;
                            }
                        } else if (hdrLogged < 6) {
                            b.position(pos);
                            b.get(cur.lastHdr, 0, k);
                            cur.lastHdrLen = k;
                        }
                    }
                } else {
                    hdrState = 2;
                }
            }
            payloadBytes += n;
            if (hdrState == 1 && cur != null && n > off) {
                int dl = n - off;
                int maxData = nv21Backed ? expected : cur.data.length;
                if (cur.len + dl > maxData) {
                    cur.err = true;                     // "Frame complete (overflow)"
                    dl = maxData - cur.len;
                }
                if (dl > 0) {
                    b.position(pos + off);
                    b.get(cur.data, cur.len, dl);
                    cur.len += dl;
                }
            }
            // payload ends with a short transfer or when it reaches dwMaxPayloadTransferSize
            if ((lastSlice && origN < chunk) || (maxPayload > 0 && payloadBytes >= maxPayload)) {
                if (hdrState == 1) decodeEnd(savedInfo);
                hdrState = 0;
                payloadBytes = 0;
            }
            pos += n;
            rem -= n;
        }
    }

    /** uvc_video_decode_start; false = drop this payload. */
    private boolean decodeStart(int info) {
        int fid = info & 0x01;
        if (cur == null) {
            if (fid == lastFid) {           // out of sync: wait for the FID to toggle
                dropSync++;
                return false;
            }
            cur = obtain();
        }
        if (fid != lastFid && (cur.len != 0 || cur.err || cur.firstHdrLen != 0)) {   // FID toggled: previous frame complete
            finish();
            cur = obtain();
        }
        lastFid = fid;
        if ((info & 0x40) != 0) cur.err = true;     // error bit
        return true;
    }

    private void decodeEnd(int info) {
        if ((info & 0x02) != 0 && cur != null) {    // EOF
            if (cur.len != 0 || cur.err) finish();
            else { cur.firstHdrLen = cur.lastHdrLen = 0; cur.meta = cur.meta2 = -1; }
        }
    }

    private Frame obtain() {
        Frame f;
        synchronized (q) {
            f = free.pollFirst();
            if (f == null) {
                f = filled.pollFirst();       // consumer too slow: drop the oldest queued frame
                if (f != null) dropQueue++;
            }
        }
        if (f == null) f = new Frame(frameCap, expected, nv21Backed);
        f.len = 0;
        f.err = false;
        f.meta = f.meta2 = -1;
        f.firstHdrLen = f.lastHdrLen = 0;
        long nowUs = System.nanoTime() / 1000;
        f.tsUs = nowUs;
        f.arrivalUs = nowUs;
        f.scannerClock = false;
        return f;
    }

    /**
     * A colour JPEG whose first transfer was lost to a USB error (other formats are caught by their size). Only once
     * this stream has shown that its frames begin with the JPEG start marker, so an unusual scanner isn't affected.
     */
    private boolean startLost(Frame f) {
        if (!"MJPG".equals(p.fourcc)) return false;
        boolean start = f.len >= 2 && f.data[0] == (byte) 0xFF && f.data[1] == (byte) 0xD8;
        if (start) jpegStartSeen = true;
        return !start && jpegStartSeen;
    }

    private void finish() {
        Frame f = cur;
        cur = null;
        if (f.err) {
            dropErr++;
            recycle(f);
            return;
        }
        if (expected > 0 ? f.len != expected : f.len == 0) {
            dropSize++;
            recycle(f);
            return;
        }
        if (startLost(f)) {
            dropErr++;
            recycle(f);
            return;
        }
        frames++;
        ScannerModel m = o != null ? o.model : null;   // null in unit tests
        if (m != null && m.ptsTimestamps) {
            long pts = PtsClock.ptsOf(f.firstHdr, f.firstHdrLen);
            if (pts >= 0) {
                f.tsUs = o.ptsClock.toUs(pts, f.tsUs);
                f.scannerClock = true;
            }
        }
        noteHeaders(f);
        synchronized (q) {
            while (filled.size() >= maxQueued) {
                free.addLast(filled.pollFirst());
                dropQueue++;
            }
            filled.addLast(f);
            q.notifyAll();
        }
    }

    // per uvc_stats window: tag bytes (SCR byte 0) and bytes after the SCR, of each frame's first payload header
    // (index 256 = none)
    private final int[] tagCounts = new int[257], tag2Counts = new int[257], vendorCounts = new int[257];
    private int hdrLogged;

    /**
     * Logs the payload headers of the first frames (uvc_hdr) and counts their tag and vendor bytes for uvc_stats,
     * so a log shows where a scanner puts per-frame data such as the Raptor's light type.
     */
    private void noteHeaders(Frame f) {
        int tag = f.meta, vend = vendorByte(f.firstHdr, f.firstHdrLen);
        tagCounts[tag < 0 ? 256 : tag]++;
        tag2Counts[f.meta2 < 0 ? 256 : f.meta2]++;
        vendorCounts[vend < 0 ? 256 : vend]++;
        if (hdrLogged < 6) {
            hdrLogged++;
            BLog.log("uvc_hdr", "stream", this.tag, "frame", frames, "len", f.len, "first", Hp.hex(f.firstHdr, f.firstHdrLen),
                    "last", Hp.hex(f.lastHdr, f.lastHdrLen), "tag", tag, "vendor", vend);
        }
    }

    /** "a2:15 b1:15" for a counts array (index 256 = "none"), then cleared. */
    static String histogram(int[] c) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < c.length; i++) {
            if (c[i] == 0) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(i == 256 ? "none" : String.format(java.util.Locale.US, "%02x", i)).append(':').append(c[i]);
            c[i] = 0;
        }
        return sb.toString();
    }

    private void recycle(Frame f) {
        synchronized (q) {
            if (!stopping) free.addLast(f);     // after close() the frames go to the garbage collector
        }
    }

    // ------------------------------------------------------------------ consumer side
    /** Next complete frame or null after timeoutMs. Give it back with release(). */
    public long framesCaptured() { return frames; }
    public long framesDroppedQueue() { return dropQueue; }
    /** UVC-level problems: frames with the error bit, bad payload headers, wrong-size frames. */
    public long uvcErrors() { return dropErr + badHdr + dropSize; }
    @Override public boolean isDead() { return stopping || (o != null && o.isClosed()); }

    public Frame take(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (q) {
            while (filled.isEmpty()) {
                long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                if (leftMs <= 0 || stopping || (o != null && o.isClosed())) return null;
                q.wait(leftMs);
            }
            return filled.pollFirst();
        }
    }

    public void release(Frame f) {
        if (f != null) recycle(f);
    }

    /**
     * Waits uninterruptibly for cancelled URBs to drain from the kernel xHCI ring (up to timeoutMs, or until
     * the USB device closes). TEARDOWN interrupts the stream thread before close(), so clearing and restoring
     * Thread.interrupted() prevents wait() from aborting at 0 ms with dozens of URBs still in flight.
     */
    int awaitDrain(long timeoutMs) {
        boolean interrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            synchronized (this) {
                while (outstanding > 0 && (o == null || !o.isClosed())) {
                    long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                    if (leftMs <= 0) break;
                    try {
                        wait(Math.min(leftMs, 100));
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                return outstanding;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public void close() {
        synchronized (this) {
            if (stopping) return;
            stopping = true;
            refused.clear();
        }
        if (o != null) o.cancelRetry(this);
        synchronized (q) { q.notifyAll(); }
        for (Otter.Xfer x : xfers) {
            try { x.req.cancel(); } catch (Exception ignored) { }
        }
        int left = awaitDrain(2000);
        // Only free native UsbRequest handles and cur once all URBs drained OR usb-reaper has actually exited
        // (avoids native libusbhost use-after-free and cur=null races when closeOtter() times out).
        boolean safeToFree = left == 0 || (o != null && o.awaitReaper(600));
        if (safeToFree) {
            for (Otter.Xfer x : xfers) {
                try { x.req.close(); } catch (Exception ignored) { }
            }
            synchronized (this) {
                cur = null;
            }
        } else if (o != null) {
            // Keep strong references on Otter until usb-reaper exits so GC finalize() cannot UAF native usb_request.
            o.deferClose(xfers);
        } else {
            for (Otter.Xfer x : xfers) x.req.setClientData(null);
        }
        xfers.clear();
        synchronized (q) {
            free.clear();
            filled.clear();
        }
        if (o != null && !o.isClosed()) {
            // uvcvideo stops a bulk stream with CLEAR_FEATURE(ENDPOINT_HALT) on the streaming endpoint;
            // SET_INTERFACE(alt 0) afterwards resets the data toggle/sequence on both sides.
            int r1 = -1;
            boolean r2 = false;
            try {
                int[] res = o.stopStreamingEndpoint(vs.endpoint, vs.iface);
                r1 = res[0];
                r2 = res[1] != 0;
            } catch (Exception e) {
                BLog.log("uvc_stop_error", "stream", tag, "err", String.valueOf(e));
            }
            BLog.log("uvc_stop", "stream", tag, "frames", frames, "urbs_left", left, "clear_halt", r1, "set_iface", r2);
        } else {
            BLog.log("uvc_stop", "stream", tag, "frames", frames, "device", "closed");
        }
        if (captureRetained && o != null) {
            captureRetained = false;
            o.releaseCapture();
        }
    }
}
