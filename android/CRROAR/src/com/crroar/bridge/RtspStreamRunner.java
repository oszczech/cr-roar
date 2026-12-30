package com.crroar.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Per-session streaming worker for {@link RtspServer}: acquires the capture node lock (with stale-peer
 * takeover), opens UVC / shared-IR / test-pattern capture, applies orientation, light-type filtering,
 * IR decimation ({@link IrGate}), RLE/JPEG encoding, adaptive color JPEG transcoding, and RTP delivery
 * through {@link RtpTxPipe}.
 */
final class RtspStreamRunner {
    /** Thresholds rle_probe logs frame sizes for: Creality Scan asks the S1 for 20 (issue #57). */
    static final int[] RLE_PROBE = {20, 15, 10, 7, 5, 3, 0};

    private final RtspServer server;
    private final RtspServer.Session session;
    private final Bridge bridge;
    private final int port;
    // Frozen snapshot captured on the RTSP session thread before Thread.start() (immune to concurrent TEARDOWN/DESCRIBE).
    private final Object[] profile;
    private final Bridge.Role role;
    private final ScannerModel model;
    private final boolean irJpeg;
    private final String synth;
    private final int jpegQuality;
    private final boolean jpegQualityPinned;

    RtspStreamRunner(RtspServer server, RtspServer.Session session,
                     Object[] profile, Bridge.Role role, ScannerModel model,
                     boolean irJpeg, String synth, int jpegQuality, boolean jpegQualityPinned) {
        this.server = server;
        this.session = session;
        this.bridge = server.bridge;
        this.port = server.port;
        this.profile = profile;
        this.role = role;
        this.model = model;
        this.irJpeg = irJpeg;
        this.synth = synth;
        this.jpegQuality = jpegQuality;
        this.jpegQualityPinned = jpegQualityPinned;
    }

    void run() {
        Otter.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        if (profile == null || role == null || model == null) {
            BLog.log("stream_error", "port", port, "err", "no profile (scanner not attached?)");
            session.streaming = false;
            return;
        }
        if (!session.streaming) return;
        final int stype = (Integer) profile[0];
        final UsbDesc.Profile asked = (UsbDesc.Profile) profile[1];
        final int pt = 96 + stype;
        final boolean isIr = Bridge.isIr(stype);
        // both IR cameras on one stream (Sermoon S1): each role locks for itself and they share the capture
        final Integer camTag = isIr ? model.irCameraTag.get(role.name) : null;
        final UsbDesc.Profile p = capProfile(role, stype, asked, isIr, camTag);
        final int lockKey = camTag != null ? role.nodeKey() + (stype << 16) : role.nodeKey();
        final boolean y8 = "GREY".equals(p.fourcc);
        final boolean irMirror = isIr && y8 && model.irMirror.contains(role.name);
        final boolean irRotate = isIr && y8 && model.irRotate180.contains(role.name);
        final Semaphore lock = bridge.nodeLock(lockKey);

        if (!acquireNodeLock(lock, lockKey, role)) return;
        if (!session.streaming) {
            lock.release();
            return;
        }

        session.nodeAcquired = true;
        bridge.nodeHolders.put(lockKey, session);
        session.guard.touch();     // grace for camera start-up
        FrameSource cap = null;
        IrEncoder enc = null;
        ColorJpeg colorAdapt = null;
        RtpTxPipe txPipe = null;
        int pairSide = -1, pairGen = 0;   // side joined to bridge.irPairs (-1 = none)
        boolean countedActive = false;
        boolean closeOnError = false;
        try {
            if (!session.streaming) return;
            if (isIr) for (int[] pp : model.irPreStreamProps) bridge.scannerSetBool(pp[0], pp[1]);
            if (!session.streaming) return;
            Otter o = bridge.otter;
            UsbDesc.Vs vs = bridge.vsFor(role.name);
            if (vs == null) throw new IOException("scanner not attached");
            cap = openCapture(o, vs, role, stype, p, camTag, y8);
            cap.start();
            if (!session.streaming) return;
            if (isIr) {   // left/right IR frames go out only in pairs
                pairSide = stype == Bridge.ST_IR_R ? 1 : 0;
                pairGen = bridge.irPairs.join(pairSide);
            }

            String prof = p.fourcc + p.width + "x" + p.height + "@" + p.fps;
            RleCodec rle = "RLE ".equals(synth)
                    ? new RleCodec(p.width, p.height, bridge.rleThreshold(), model.rlePadTo) : null;
            IrJpeg irJpegEnc = irJpeg ? new IrJpeg(p.width, p.height, jpegQuality) : null;
            enc = irJpegEnc != null ? irJpegEnc : rle;
            boolean colorMjpg = stype == Bridge.ST_COLOR && "MJPG".equals(p.fourcc);
            if (colorMjpg && bridge.streamMap().optBoolean("color_mjpg_adapt", true)) {
                colorAdapt = new ColorJpeg();
            }
            // paired IR decimation (IrGate): on for raw, RLE and the Raptor's MJPG (its speckle depth needs
            // left/right pairs); off only in the ir_jpeg_over_y8 test mode
            boolean gate = isIr && (!irJpeg || synth != null);
            boolean adaptiveIrJpeg = gate && irJpegEnc != null && !jpegQualityPinned;
            BLog.log("stream_start", "port", port, "node", "VS" + vs.iface, "type", stype, "profile", prof,
                    "mirror", irMirror, "rotate_180", irRotate, "ir_jpeg", irJpeg,
                    "quality", irJpeg ? (Object) jpegQuality : null, "synth", synth,
                    "rle_threshold", rle != null ? (Object) rle.threshold : null);
            if (rle != null) prof = prof + "->RLE";
            else if (irJpeg) prof = prof + "->JPEG";
            session.statusText = "[" + stype + " " + prof.trim() + "]";
            server.stat.peer = session.conn.getInetAddress().getHostAddress();
            server.stat.profile = prof.trim();
            server.stat.fps = p.fps;
            server.stat.active.incrementAndGet();
            countedActive = true;
            // what Creality Scan asks for unboosted, at this size
            if (isIr && bridge.fpsFloor(p.width, p.height) == 0) bridge.noteStockFps(p.width, p.height, p.fps);

            final RtpTxPipe.Sink sink = makeSink();
            byte[] hdr = new byte[34];
            int hdrLen = isIr ? 34 : 26;
            // Raptor and Sermoon S1: each IR frame's light type goes to the PC in the header, and frames of
            // another type than the PC asked for (props 0xC5/0xC6) are filtered out.
            boolean lightTagged = isIr && !model.irLightTypes.isEmpty();
            int lightSide = stype == Bridge.ST_IR_R ? 1 : 0;   // IR_RIGHT: 0xC6, IR / IR_LEFT: 0xC5
            long[] lightCount = new long[9];                   // types 0..7, then untagged
            boolean[] seenUnknownLight = new boolean[256];
            long lightFiltered = 0, lightUnknown = 0;
            boolean useTxPipe = enc != null || colorMjpg;
            byte[] txBuf = !useTxPipe ? new byte[RtpTxPipe.TX_BUF_SIZE] : null;
            byte[] orientScratch = (irMirror && irRotate) ? new byte[p.width] : null;
            if (useTxPipe) txPipe = new RtpTxPipe("tx-" + port, sink, hdrLen, pt, Math.max(256 * 1024, p.width * p.height / 4));

            long capSeen = 0, dropSeen = 0, prevColorDrops = 0;
            long n = 0, sent = 0, t0 = System.nanoTime();
            double idle = 0;
            long lastReport = System.nanoTime(), skipped = 0, pairDropped = 0;
            long pairWaitDrops = 0;   // queue drops while waiting for the other IR side: no sign of a slow link here
            // per stream_stats window: time inside socket writes (high = the PC or link is slow to take data)
            // and the longest wait between frames (long with fast writes = this thread didn't get to run)
            long wrNs = 0, wrMaxNs = 0, gateWrNs = 0, gateWrMaxNs = 0, gapMaxNs = 0, winT0 = System.nanoTime(), lastTake = 0;
            long lastProbeNs = 0;   // rle_probe: opt-in diagnostic only (runs synchronously, ~200 ms stall on 1920x1200)
            boolean rleProbe = bridge.streamMap().optBoolean("rle_probe", false);

            while (session.streaming) {
                UvcCapture.Frame f = cap.take(500);
                if (f == null) {
                    if (!session.streaming) break;
                    if (o != null && o.isClosed()) throw new IOException("scanner detached");
                    idle += 0.5;
                    if (idle >= 5.0) throw new IOException("no frame within 5 s");
                    continue;
                }
                idle = 0;
                long tTake = System.nanoTime();
                if (lastTake != 0) gapMaxNs = Math.max(gapMaxNs, tTake - lastTake);
                lastTake = tTake;
                long cf = cap.framesCaptured(), cd = cap.framesDroppedQueue();
                if (cf != capSeen) { server.stat.captured.addAndGet(cf - capSeen); capSeen = cf; }
                if (cd != dropSeen) { server.stat.drops.addAndGet(cd - dropSeen); dropSeen = cd; }
                server.stat.k = gate ? bridge.irGate.k() : 1;
                if (gate && tTake - lastReport >= 1_000_000_000L) {
                    long repDt = Math.max(1L, tTake - lastReport);
                    lastReport = tTake;
                    long gw = gateWrNs + (txPipe != null ? txPipe.drainGateWrNs() : 0);
                    long gmax = Math.max(gateWrMaxNs, txPipe != null ? txPipe.drainGateWrMaxNs() : 0);
                    gateWrNs = 0;
                    gateWrMaxNs = 0;
                    int gPct = (int) Math.min(100L, Math.round(gw * 100.0 / repDt));
                    bridge.irGate.report(port, cf, cd - pairWaitDrops, gPct, gmax / 1_000_000L, adaptiveIrJpeg);
                }
                int lightVal = -1;
                int lightCode = -1;
                if (lightTagged) {
                    lightCode = camTag != null ? f.meta2 : f.meta;   // S1: SCR byte 1 (byte 0 is the camera)
                    lightVal = model.irLightType(lightCode);
                }
                if (gate && !bridge.irGate.admit(f.tsUs, p.fps, lightVal)) {   // paired decimation on a slow link
                    cap.release(f);
                    skipped++;
                    server.stat.skipped.incrementAndGet();
                    continue;
                }
                // A frame the other IR side lost (its capture queue dropped it) is left out here too; runs before
                // the light-type filter so both sides see every exposure even when they request different light types.
                if (pairSide >= 0) {
                    boolean pairOk;
                    long dropsBefore = cap.framesDroppedQueue();
                    try {
                        pairOk = bridge.irPairs.admit(pairSide, f.tsUs, p.fps, f.scannerClock,
                                cd + cap.uvcErrors() + skipped);
                    } catch (InterruptedException e) {
                        cap.release(f);
                        throw e;
                    }
                    pairWaitDrops += cap.framesDroppedQueue() - dropsBefore;
                    if (!pairOk) {
                        cap.release(f);
                        pairDropped++;
                        server.stat.skipped.incrementAndGet();
                        continue;
                    }
                }
                int light = 0;
                if (lightTagged) {
                    lightCount[lightVal < 0 ? 8 : Math.max(0, Math.min(7, lightVal))]++;
                    if (lightVal < 0 && lightCode >= 0 && lightCode < 256 && !seenUnknownLight[lightCode]) {
                        seenUnknownLight[lightCode] = true;
                        BLog.log("ir_light_unknown", "port", port, "type", stype,
                                "code", String.format(Locale.US, "0x%02X", lightCode),
                                "meta", f.meta >= 0 ? String.format(Locale.US, "0x%02X", f.meta) : null,
                                "meta2", f.meta2 >= 0 ? String.format(Locale.US, "0x%02X", f.meta2) : null,
                                "work_mode", bridge.profiles.workMode);
                    }
                    if (lightVal < 0 && camTag != null) {            // the SDK drops S1 frames of unknown type
                        cap.release(f);
                        lightUnknown++;
                        continue;
                    }
                    if (lightVal >= 0) light = lightVal;
                    int want = bridge.irLightRequest(lightSide);
                    if (lightVal >= 0 && !Bridge.allLightTypes(want) && lightVal != want) {
                        cap.release(f);
                        lightFiltered++;
                        continue;
                    }
                }
                if ((irMirror || irRotate) && f.len >= p.width * p.height)   // the official bridge's SDK turns S1 IR frames
                    IrOrient.apply(f.data, p.width, p.height, irMirror,
                            irRotate && !model.irNoRotateModes.contains(bridge.profiles.workMode), orientScratch);
                byte[] data = f.data;
                int dlen = f.len;
                long tsUs = f.tsUs;
                long arrivalUs = f.arrivalUs;
                if (enc != null) {                 // encode, then hand the capture buffer back early
                    try {
                        if (rle != null) rle.threshold = bridge.rleThreshold();   // 0x42A set mid-session
                        if (adaptiveIrJpeg) irJpegEnc.setQuality(bridge.irGate.jpegQualityFor(jpegQuality));
                        if (rle != null && rleProbe && tTake - lastProbeNs > 5_000_000_000L) {
                            lastProbeNs = tTake;
                            long pt0 = System.nanoTime();
                            int[] sz = RleCodec.sizesAt(f.data, p.width, p.height, RLE_PROBE);
                            int[] kb = new int[sz.length];
                            for (int i = 0; i < sz.length; i++) kb[i] = sz[i] / 1024;
                            BLog.log("rle_probe", "port", port, "light", light, "threshold", rle.threshold,
                                    "thresholds", Arrays.toString(RLE_PROBE), "kb", Arrays.toString(kb),
                                    "raw_kb", p.width * p.height / 1024, "ms", (System.nanoTime() - pt0) / 1_000_000);
                        }
                        dlen = enc.encode(f);
                        data = enc.buf();
                    } finally {
                        cap.release(f);
                        f = null;
                    }
                    if (dlen < 0) break;   // interrupted during TEARDOWN; drop partial frame cleanly
                } else if (colorMjpg) {
                    dlen = ColorJpeg.trimTrailingPadding(data, dlen);
                }
                int rawColorLen = dlen;
                if (colorAdapt != null && colorAdapt.shouldTranscode(rawColorLen)) {
                    int outLen = colorAdapt.transcode(data, rawColorLen);
                    if (outLen > 0) {
                        data = colorAdapt.buf();
                        dlen = outLen;
                    }
                }
                try {
                    // <Q counter, H extLen, Q ts_ms, I w, I h> [+ <I size, I lightType>]
                    Hp.putU64(hdr, 0, n);
                    Hp.putU16(hdr, 8, isIr ? 8 : 0);
                    Hp.putU64(hdr, 10, tsUs / 1000);
                    Hp.putU32(hdr, 18, p.width);
                    Hp.putU32(hdr, 22, p.height);
                    if (isIr) {
                        Hp.putU32(hdr, 26, dlen);
                        Hp.putU32(hdr, 30, light);
                    }
                    int total = hdrLen + dlen;
                    long effWriteMs;
                    if (txPipe != null) {
                        long st0 = System.nanoTime();
                        txPipe.submit(hdr, hdrLen, data, dlen, tsUs, arrivalUs);
                        long submitWaitMs = (System.nanoTime() - st0) / 1_000_000L;
                        effWriteMs = Math.max(txPipe.lastWriteMs(), submitWaitMs);
                    } else {
                        long wd = RtpTxPipe.writeRtpFrame(sink, txBuf, hdr, hdrLen, data, dlen, pt, tsUs);
                        wrNs += wd;
                        wrMaxNs = Math.max(wrMaxNs, wd);
                        gateWrNs += wd;
                        gateWrMaxNs = Math.max(gateWrMaxNs, wd);
                        effWriteMs = wd / 1_000_000L;
                        sink.onFrameSent(total, arrivalUs);   // capture (first payload) -> written to the socket
                    }
                    if (colorAdapt != null) {
                        boolean cDrop = cd > prevColorDrops;
                        prevColorDrops = cd;
                        String tr = colorAdapt.noteDelivery(rawColorLen, effWriteMs, cDrop, tTake / 1_000_000L);
                        if (tr != null) {
                            BLog.log("color_mjpg_adapt", "port", port, "state", tr, "active", colorAdapt.isActive(),
                                    "quality", colorAdapt.quality(), "raw_kb", rawColorLen / 1024, "out_kb", dlen / 1024,
                                    "write_ms", effWriteMs);
                        }
                    }
                    n++;
                    sent += total;
                } finally {
                    if (f != null) cap.release(f);
                }
                if (n % (Math.max(p.fps, 1) * 5L) == 0) {
                    if (txPipe != null) {
                        wrNs += txPipe.drainWrNs();
                        wrMaxNs = Math.max(wrMaxNs, txPipe.drainWrMaxNs());
                    }
                    double dt = (System.nanoTime() - t0) / 1e9;
                    long[] es = enc != null ? enc.stats() : null;
                    BLog.log("stream_stats", "port", port, "type", stype, "frames", n,
                            "fps", Math.round(n / dt * 10) / 10.0, "mbps", Math.round(sent * 8 / dt / 1e5) / 10.0,
                            "captured", cap.framesCaptured(), "queue_drops", cap.framesDroppedQueue(),
                            "skipped", skipped, "pair_dropped", isIr ? (Object) pairDropped : null,
                            "ir_k", isIr ? (gate ? bridge.irGate.k() : 1) : 0,
                            "quality", irJpegEnc != null ? (Object) irJpegEnc.quality() : null,
                            "color_adapt", colorAdapt != null && colorAdapt.isActive() ? (Object) colorAdapt.quality() : null,
                            "enc_kb", es != null && es[0] > 0 ? (Object) (es[1] / es[0] / 1024) : null,
                            "enc_ms", es != null && es[0] > 0 ? (Object) (Math.round(es[2] / 1e5 / es[0]) / 10.0) : null,
                            "write_pct", Math.round(wrNs * 100.0 / Math.max(1, System.nanoTime() - winT0)),
                            "write_max_ms", wrMaxNs / 1_000_000, "gap_max_ms", gapMaxNs / 1_000_000,
                            "light_types", lightTagged ? Arrays.toString(lightCount) : null,
                            "light_filtered", lightTagged ? (Object) lightFiltered : null,
                            "light_wanted", lightTagged ? (Object) bridge.irLightRequest(lightSide) : null,
                            "light_unknown", camTag != null ? (Object) lightUnknown : null,
                            "other_camera", cap instanceof SharedIrCapture.Cam
                                    ? (Object) ((SharedIrCapture.Cam) cap).otherFrames() : null);
                    wrNs = wrMaxNs = gapMaxNs = 0;
                    winT0 = System.nanoTime();
                    session.statusText = "[" + stype + " " + prof.trim() + " " + Math.round(n / dt * 10) / 10.0 + "fps]";
                }
            }
            if (txPipe != null && txPipe.error() != null) throw txPipe.error();
        } catch (InterruptedException e) {
            if (session.streaming) {
                BLog.log("stream_error", "port", port, "err", String.valueOf(e));
                SessionStats.cur.rtspErrors.incrementAndGet();
            }
        } catch (Exception | OutOfMemoryError e) {   // out of memory for this camera's buffers: the others go on
            if (session.streaming || (txPipe != null && txPipe.error() != null)) closeOnError = true;
            if (session.streaming || server.isRunning()) {
                BLog.log("stream_error", "port", port, "err", String.valueOf(e));
                SessionStats.cur.rtspErrors.incrementAndGet();
            }
        } finally {
            session.streaming = false;
            if (pairSide >= 0) bridge.irPairs.leave(pairSide, pairGen);   // wake the partner IR side before draining
            try {
                if (txPipe != null) { try { txPipe.close(); } catch (Throwable ignored) { } }
                if (enc != null) { try { enc.close(); } catch (Throwable ignored) { } }
                if (colorAdapt != null) { try { colorAdapt.close(); } catch (Throwable ignored) { } }
                if (countedActive) server.stat.active.decrementAndGet();
                if (isIr) { try { bridge.onIrStreamStopped(); } catch (Throwable ignored) { } }
                if (cap != null) {
                    SessionStats.cur.uvcErrors.addAndGet(cap.uvcErrors());
                    try { cap.close(); } catch (Throwable ignored) { }
                }
            } finally {
                session.nodeAcquired = false;
                bridge.nodeHolders.remove(lockKey, session);
                lock.release();
                if (closeOnError) {
                    try { session.conn.close(); } catch (Exception ignored) { }
                }
                session.statusText = "";
                BLog.log("stream_stop", "port", port);
            }
        }
    }

    private UsbDesc.Profile capProfile(Bridge.Role role, int stype, UsbDesc.Profile asked, boolean isIr, Integer camTag) {
        UsbDesc.Profile p = asked;
        if (stype == Bridge.ST_COLOR) {
            // Creality Scan picks colour once at connect, maybe in another work mode; over the current mode's
            // limit (Raptor Laser Lines: 10) the colour camera sends nothing, so run it at the limit instead
            UsbDesc.Vs cvs = bridge.vsFor(role.name);
            int ccap = bridge.colorFpsCap(asked.width, asked.height);
            if (cvs != null) p = UsbDesc.capFps(cvs.profiles, asked, ccap);
            if (p != asked) BLog.log("color_fps_capped", "port", port, "asked", asked.fps, "using", p.fps, "cap", ccap);
        } else if (isIr && camTag == null) {
            // Dedicated IR stream: guard against stalling if the scanner's 0xFC3 work-mode ceiling is lower
            // than asked (e.g. Raptor Pro Max 60 fps cap if a work mode tops out at 50). Shared interleaved
            // streams (camTag != null, e.g. Sermoon S1) run at 2x per-camera rate and are excluded.
            UsbDesc.Vs ivs = bridge.vsFor(role.name);
            int icap = bridge.irFpsCap(stype, asked.fourcc, asked.width, asked.height);
            if (ivs != null && icap > 0) p = UsbDesc.capFps(ivs.profiles, asked, icap);
            if (p != asked) BLog.log("ir_fps_capped", "port", port, "type", stype, "asked", asked.fps, "using", p.fps, "cap", icap);
        }
        return p;
    }

    private boolean acquireNodeLock(Semaphore lock, int lockKey, Bridge.Role role) {
        try {
            if (!lock.tryAcquire(300, TimeUnit.MILLISECONDS)) {
                // Node busy. A holder from the same PC on the same port is a stale session the PC has
                // already replaced; a holder that has not finished a write in 2 s is stuck on a dead
                // peer. Kick either and take the node; refuse only a live holder from another peer.
                RtspServer.Session h = bridge.nodeHolders.get(lockKey);
                String why = null;
                long idle = h == null ? 0 : h.guard.idleMs();
                if (h != null && h != session) {
                    if (h.ip.equals(session.ip) && h.port() == port) why = "same_peer";
                    else if (idle > 2000) why = "stalled";
                }
                if (why != null) {
                    BLog.log("rtsp_takeover", "port", port, "node", "VC" + role.vc, "old", h.peer, "old_port", h.port(),
                            "new", session.peer, "why", why, "old_idle_ms", idle, "old_write_ms", h.guard.stalledFor());
                    SessionStats.cur.takeovers.incrementAndGet();
                    h.kill();
                }
                if (!lock.tryAcquire(why != null ? 4000 : 2700, TimeUnit.MILLISECONDS)) {
                    BLog.log("rtsp_busy", "port", port, "node", "VC" + role.vc, "holder", h != null ? h.peer : null,
                            "holder_idle_ms", h != null ? (Object) idle : null);
                    session.kill();   // 200 OK was already sent on PLAY; close socket so peer sees EOF instead of hanging
                    return false;
                }
            }
            return true;
        } catch (InterruptedException e) {
            session.streaming = false;
            return false;
        }
    }

    private FrameSource openCapture(Otter o, UsbDesc.Vs vs, Bridge.Role role, int stype,
                                    UsbDesc.Profile p, Integer camTag, boolean y8) throws Exception {
        if (o == null) {
            if (!bridge.testPattern) throw new IOException("scanner not attached");
            return new TestPattern(p);
        }
        if (camTag != null) {
            int queued = bridge.streamMap().optInt("capture_queue", 0);
            int camDepth = queued > 0 ? queued : UvcCapture.queueDepth(Math.max(1, p.fps / 2));
            // Pool must cover both Cam queues plus active consumers so usb-reaper never allocates mid-stream
            return SharedIrCapture.open(bridge.sharedIr, role.nodeKey(), camTag, p, camDepth,
                    () -> new UvcCapture(o, vs, p, camDepth * 2 + 1, bridge.bigUsbXfers(), false));
        }
        // stream_map.json "capture_queue": frames of slack per stream (default UvcCapture.queueDepth,
        // capped at 3 for Color so RGBD never lags 5+ frames behind paired IR).
        // nv21Backed: pre-fill neutral NV21 chroma tail in Frame.data for zero-copy IrJpeg compression.
        int reqQueued = bridge.streamMap().optInt("capture_queue", 0);
        if (reqQueued <= 0 && stype == Bridge.ST_COLOR) reqQueued = Math.min(UvcCapture.queueDepth(p.fps), 3);
        return new UvcCapture(o, vs, p, reqQueued, bridge.bigUsbXfers(), irJpeg && y8);
    }

    private RtpTxPipe.Sink makeSink() {
        return new RtpTxPipe.Sink() {
            @Override public boolean isStreaming() { return session.streaming; }
            @Override public int rtpChannel() { return session.rtpCh; }
            @Override public int ssrc() { return session.ssrc; }
            @Override public int nextSeq() { return session.nextSeq(); }
            @Override public void send(byte[] buf, int off, int len) throws IOException { session.send(buf, off, len); }
            @Override public void onFrameSent(int totalBytes, long arrivalUs) {
                server.stat.sentFrames.incrementAndGet();
                server.stat.sentBytes.addAndGet(totalBytes);
                SessionStats.frameAge(System.nanoTime() / 1000 - arrivalUs);
            }
            @Override public void onFatalError() { session.streaming = false; }
            @Override public void onStuckClose() {
                BLog.log("tx_pipe_stuck", "port", port, "peer", session.peer);
                try { session.conn.close(); } catch (Exception ignored) { }
            }
        };
    }
}
