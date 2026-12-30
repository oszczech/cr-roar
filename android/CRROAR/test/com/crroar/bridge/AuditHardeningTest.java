package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Random;

/** Security, protocol-hardening, and malformed-input parser tests covering the v0.5.2 audit fixes. */
public class AuditHardeningTest {

    @Test
    public void mirrorProtocolFormat_blocksExponentialExpansionAndQuotesSpecialChars() {
        JSONArray bomb = new JSONArray();
        for (int i = 1; i <= 28; i++) bomb.put("{" + i + "}{" + i + "}");
        bomb.put("X");
        String out = MirrorProtocol.format("Level {0}mm", bomb);
        assertEquals("Level {1}{1}mm", out);

        // Dollar signs and backslashes in peer args must not throw or act as regex backreferences.
        JSONArray special = new JSONArray().put("$0 \\ $1").put("ok");
        assertEquals("Val=$0 \\ $1 / ok", MirrorProtocol.format("Val={0} / {1}", special));

        // Individual argument length and total output length are capped.
        String huge = "A".repeat(1000);
        JSONArray big = new JSONArray().put(huge).put(huge).put(huge);
        String capped = MirrorProtocol.format("{0}-{1}-{2}", big);
        assertTrue("capped length " + capped.length(), capped.length() <= 2048);
        assertTrue(capped.startsWith("A".repeat(256) + "-"));
    }

    @Test
    public void otter_blocksDestructiveSetPropertiesAndAllowsRealScanningProps() {
        for (int prop : new int[]{57, 62, 102, 108, 110}) {
            assertFalse("SET_PROPERTY (op 2) must block prop " + prop, Otter.baseOpcodeAllowed(Hp.OP_SET_PROPERTY, prop));
            assertFalse("Upper-16-bit masked prop must be blocked", Otter.baseOpcodeAllowed(Hp.OP_SET_PROPERTY, 0x00010000 | prop));
            assertTrue("GET_PROPERTY remains allowed for prop " + prop, Otter.baseOpcodeAllowed(Hp.OP_GET_PROPERTY, prop));
            // Opcode 26 is read-only GET_CMD_VER (plen=4, 12-byte frame); allowed to query cmd version on any prop
            assertTrue("GET_CMD_VER (op 26) remains allowed for prop " + prop, Otter.baseOpcodeAllowed(Otter.OP_GET_CMD_VER, prop));
        }
        assertFalse("Any non-zero upper-16-bit prop on op 2 blocked", Otter.baseOpcodeAllowed(Hp.OP_SET_PROPERTY, 0x00010003));
        // Observed real Creality Scan 4.3.5 Raptor Pro Max SET_PROPERTY writes and GET_CMD_VER queries
        for (int prop : new int[]{0x3, 0x5, 0x26, 0x55, 0x9a, 0xc5, 0xc6, 0x7d0, 0x7e9}) {
            assertTrue("Real scan prop 0x" + Integer.toHexString(prop), Otter.baseOpcodeAllowed(Hp.OP_SET_PROPERTY, prop));
            assertTrue("Real scan GET_CMD_VER op 26 0x" + Integer.toHexString(prop), Otter.baseOpcodeAllowed(Otter.OP_GET_CMD_VER, prop));
        }
        // Frame-level validation: op 2 requires >= 16 bytes; op 26 (GET_CMD_VER) requires exact 12 bytes (read-only)
        byte[] validOp26 = new byte[12];
        Hp.putU16(validOp26, 0, Hp.REQ_MAGIC);
        Hp.putU16(validOp26, 2, 2);
        Hp.putU16(validOp26, 4, Otter.OP_GET_CMD_VER);
        Hp.putU16(validOp26, 6, 7);
        Hp.putU32(validOp26, 8, 0x7d0);
        assertEquals("12-byte GET_CMD_VER frame must be accepted", null, Otter.validateTransactFrame(validOp26, Otter.OP_GET_CMD_VER));

        byte[] oversizedOp26 = new byte[16];
        System.arraycopy(validOp26, 0, oversizedOp26, 0, 12);
        assertNotNull("16-byte opcode 26 frame must be rejected", Otter.validateTransactFrame(oversizedOp26, Otter.OP_GET_CMD_VER));

        byte[] shortOp2 = new byte[12];
        Hp.putU16(shortOp2, 4, Hp.OP_SET_PROPERTY);
        assertNotNull("truncated SET_PROPERTY must be rejected", Otter.validateTransactFrame(shortOp2, Hp.OP_SET_PROPERTY));

        byte[] validOp2 = new byte[16];
        Hp.putU16(validOp2, 0, Hp.REQ_MAGIC);
        Hp.putU16(validOp2, 2, 4);
        Hp.putU16(validOp2, 4, Hp.OP_SET_PROPERTY);
        assertEquals("16-byte SET_PROPERTY frame must be accepted", null, Otter.validateTransactFrame(validOp2, Hp.OP_SET_PROPERTY));
        assertNotNull("opcode mismatch must be rejected", Otter.validateTransactFrame(validOp2, Hp.OP_GET_PROPERTY));

        // Explicit struct writes allowed, arbitrary struct writes and firmware/file-transfer opcodes blocked
        assertTrue(Otter.baseOpcodeAllowed(28, 0x413));
        assertTrue(Otter.baseOpcodeAllowed(4, 1004));
        assertFalse(Otter.baseOpcodeAllowed(28, 0x999));
        assertFalse(Otter.baseOpcodeAllowed(4, 9999));
        assertFalse(Otter.baseOpcodeAllowed(7, 0));
        assertFalse(Otter.baseOpcodeAllowed(8, 0));
        assertFalse(Otter.baseOpcodeAllowed(9, 0));
    }

    @Test
    public void colorJpeg_stepsDownOnSustainedStallAndAvoidsQuickOscillation() {
        ColorJpeg cj = new ColorJpeg();
        int big = 400 * 1024;
        long t = 10_000L;
        assertFalse(cj.isActive());
        // 2 consecutive slow big frames engage transcoding at QUALITY_HIGH
        assertEquals(null, cj.noteDelivery(big, 80, false, t));
        assertEquals("engaged", cj.noteDelivery(big, 85, false, t += 100));
        assertTrue(cj.isActive());
        assertEquals(ColorJpeg.QUALITY_HIGH, cj.quality());
        // Continued severe stall after >= 2 s steps down to QUALITY_LOW
        assertEquals("step_down", cj.noteDelivery(big, 90, false, t += 2500));
        assertEquals(ColorJpeg.QUALITY_LOW, cj.quality());
        // Fast frames BEFORE 15 s hold must NOT step up yet
        for (int i = 0; i < 120; i++) {
            t += 50; // 6 s total
            assertEquals(null, cj.noteDelivery(big, 5, false, t));
        }
        assertEquals(ColorJpeg.QUALITY_LOW, cj.quality());
        // After 15 s hold + >= 150 fast frames, steps QUALITY_LOW -> QUALITY_HIGH (not straight to raw!)
        String stepped = null;
        for (int i = 0; i < 300; i++) {
            t += 100;
            String s = cj.noteDelivery(big, 5, false, t);
            if (s != null) { stepped = s; break; }
        }
        assertEquals("step_up", stepped);
        assertTrue("stays active at QUALITY_HIGH before probing raw", cj.isActive());
        assertEquals(ColorJpeg.QUALITY_HIGH, cj.quality());
        cj.close();
    }

    @Test
    public void colorJpeg_exponentialHoldBackoffOnQuickReStall() {
        ColorJpeg cj = new ColorJpeg();
        int big = 400 * 1024;
        long t = 10_000L;
        // Engage via queue drop
        assertEquals("engaged", cj.noteDelivery(big, 10, true, t));
        // Recover after >= 15 s and >= 200 fast frames
        String rec = null;
        for (int i = 0; i < 260; i++) {
            t += 80;
            rec = cj.noteDelivery(big, 4, false, t);
            if (rec != null) break;
        }
        assertEquals("recovered", rec);
        assertFalse(cj.isActive());

        // Re-stall within 10 s of recovery -> doubles hold window to 30 s
        t += 2000;
        assertEquals("engaged", cj.noteDelivery(big, 10, true, t));
        long reEngagedAt = t;
        // After 20 s and 250 fast frames, must NOT have recovered yet (hold is now 30 s)
        for (int i = 0; i < 250; i++) {
            t += 80;
            assertEquals("must hold at least 30 s after quick re-stall", null, cj.noteDelivery(big, 4, false, t));
        }
        assertTrue(t - reEngagedAt >= 20_000L);
        assertTrue(cj.isActive());
        // Past 30 s, sustained clean writes recover
        String rec2 = null;
        for (int i = 0; i < 200; i++) {
            t += 80;
            rec2 = cj.noteDelivery(big, 4, false, t);
            if (rec2 != null) break;
        }
        assertEquals("recovered", rec2);
        cj.close();
    }

    @Test
    public void scannerDiagnostics_exportsUvcAndModelWithoutSecrets() throws Exception {
        byte[] dev = new byte[18];
        dev[0] = 18; dev[1] = 1;
        Hp.putU16(dev, 2, 0x0320);
        Hp.putU16(dev, 8, 0x2BC5);
        Hp.putU16(dev, 10, 0x0C11);
        UsbDesc parsed = UsbDesc.parse(dev);
        UsbDesc.Vc vc = new UsbDesc.Vc();
        vc.iface = 0; vc.bcdUvc = 0x0110; vc.vsIfaces.add(1); vc.ctId = 1; vc.ctControls = 0x0E; vc.puId = 2; vc.puControls = 0x03;
        UsbDesc.Xu xu = new UsbDesc.Xu();
        xu.vcIface = 0; xu.unitId = 3; xu.numControls = 4;
        vc.xus.add(xu);
        parsed.vcs.put(0, vc);
        UsbDesc.Vs vs = new UsbDesc.Vs();
        vs.iface = 1; vs.endpoint = 0x81; vs.maxPacket = 1024;
        UsbDesc.Profile prof = new UsbDesc.Profile();
        prof.fourcc = "GREY"; prof.width = 1920; prof.height = 1200; prof.fps = 50; prof.formatIndex = 1; prof.frameIndex = 1;
        vs.profiles.add(prof);
        vs.unknownFormats.add("fmt2:deadbeef");
        parsed.vss.put(1, vs);
        UsbDesc.Hid hid = new UsbDesc.Hid();
        hid.iface = 6; hid.endpoint = 0x86; hid.maxPacket = 64;
        parsed.hids.add(hid);

        JSONObject uvc = ScannerDiagnostics.buildUvcInfo(parsed);
        assertEquals(1, uvc.getJSONArray("videoControl").length());
        assertEquals("0x0110", uvc.getJSONArray("videoControl").getJSONObject(0).getString("bcdUvc"));
        assertEquals(1, uvc.getJSONArray("videoStreaming").length());
        assertEquals("0x81", uvc.getJSONArray("videoStreaming").getJSONObject(0).getString("endpoint"));
        assertEquals(1, uvc.getJSONArray("hids").length());

        JSONObject modelsDoc = new JSONObject(new String(
                java.nio.file.Files.readAllBytes(new java.io.File("../../models/scanners.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
        ScannerModel proMax = ScannerModel.forPid(modelsDoc, 0x0C11);
        java.util.List<Bridge.Role> roles = java.util.Collections.singletonList(new Bridge.Role("ir_l", Bridge.ST_IR_L, 0, 0, 8556));
        JSONObject mj = ScannerDiagnostics.buildModelInfo(proMax, roles, java.util.Collections.singletonMap("ir_l", "table"));
        assertEquals("CR-Scan Raptor Pro Max", mj.getString("name"));
        assertEquals("verified", mj.getString("status"));
        assertEquals(1, mj.getJSONArray("roles").length());
        String diagDump = (uvc.toString() + mj.toString()).toLowerCase(java.util.Locale.US);
        assertFalse(diagDump.contains("passphrase") || diagDump.contains("password") || diagDump.contains("ssid") || diagDump.contains("serial"));

        SessionStats.Hist h = new SessionStats.Hist();
        h.add(5_000);
        JSONObject bad = new JSONObject("{\"n\":1,\"sum\":5000,\"max\":5000,\"b\":{\"not_a_num\":3,\"5\":1}}");
        h.fromJson(bad);
        assertEquals(1, h.count());
        assertTrue("valid bucket preserved for p95", h.pMs(0.95) >= 5.0 && h.pMs(0.95) <= 6.0);
    }

    @Test
    public void scanSetup_hasEditableParamDetectsNonProjectionEditableItems() throws Exception {
        JSONObject editable = new JSONObject("{\"ScanMode\":{\"UIState\":1,\"Value\":2,\"Options\":[1,2,3]}}");
        JSONObject locked = new JSONObject("{\"ScanMode\":{\"UIState\":2,\"Value\":2},\"FuseMode\":{\"UIState\":3,\"Value\":0}}");
        assertTrue(ScanSetup.hasEditableParam(editable));
        assertFalse(ScanSetup.hasEditableParam(locked));
        assertFalse(ScanSetup.hasEditableParam(null));
    }

    @Test
    public void cameraControls_roundsToStepAndClampsBounds() {
        assertEquals(10, CameraControls.clampAndAlign(14, 10, 100, 10, false));
        assertEquals(20, CameraControls.clampAndAlign(16, 10, 100, 10, false));
        assertEquals(10, CameraControls.clampAndAlign(-50, 10, 100, 10, false));
        assertEquals(100, CameraControls.clampAndAlign(999, 10, 100, 10, false));
        assertEquals(42, CameraControls.clampAndAlign(42, 0, 100, 0, false));
        // Unsigned 32-bit bounds (EXPOSURE_ABSOLUTE)
        assertEquals(1000, CameraControls.clampAndAlign(995, 100, 10_000, 10, true));
        assertEquals(100, CameraControls.clampAndAlign(50, 100, 10_000, 10, true));
        assertEquals(10_000, CameraControls.clampAndAlign(50_000, 100, 10_000, 10, true));
    }

    @Test(timeout = 5000)
    public void rleCodec_midEncodeInterruptAndQueuedCancelNeverDeadlock() throws Exception {
        final int w = 1920, h = 1200;
        final byte[] y = new byte[w * h];
        new Random(42).nextBytes(y);
        // Saturate the 2-thread shared workerPool with 4 concurrent encoders while interrupting them
        // mid-flight so some bottom-stripe futures are cancelled while still queued and others while running.
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(4);
        final java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
        Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            final RleCodec c = new RleCodec(w, h, 20, 1500, true);
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    entered.countDown();
                    for (int k = 0; k < 4; k++) {
                        int n = c.encode(y);
                        if (n < 0) {
                            Thread.interrupted(); // clear and retry clean encode
                        } else {
                            assertTrue(n >= 1500);
                        }
                    }
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }, "rle-cancel-test-" + i);
            threads[i].start();
        }
        start.countDown();
        entered.await();
        for (int round = 0; round < 6; round++) {
            for (Thread t : threads) t.interrupt();
            Thread.sleep(5);
        }
        for (Thread t : threads) t.join(3000);
        for (Thread t : threads) assertFalse("RleCodec thread deadlocked: " + t.getName(), t.isAlive());
        assertEquals(null, err.get());

        // Subsequent clean parallel encode still matches single-threaded bit-for-bit
        RleCodec single = new RleCodec(w, h, 20, 1500, false);
        RleCodec parallel = new RleCodec(w, h, 20, 1500, true);
        int n1 = single.encode(y);
        int n2 = parallel.encode(y);
        assertEquals(n1, n2);
        org.junit.Assert.assertArrayEquals(java.util.Arrays.copyOf(single.buf(), n1),
                java.util.Arrays.copyOf(parallel.buf(), n2));
    }

    @Test
    public void rleCodec_handlesInterruptCleanlyAndPreservesFlag() {
        int w = 1920, h = 1200;
        byte[] y = new byte[w * h];
        for (int i = 0; i < y.length; i += 7) y[i] = (byte) (i & 0xFF);
        RleCodec codec = new RleCodec(w, h, 100, 1500, true);
        int ok = codec.encode(y);
        assertTrue("normal parallel encode succeeds: " + ok, ok >= 1500);

        Thread.currentThread().interrupt();
        try {
            int res = codec.encode(y);
            assertEquals("interrupted parallel encode aborts cleanly", -1, res);
            assertTrue("interrupt flag preserved", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted(); // clear interrupt flag for subsequent JUnit tests
        }
    }

    @Test
    public void usbDescParse_neverThrowsOnMalformedTruncatedOrRandomDescriptors() {
        assertNotNull(UsbDesc.parse(new byte[0]));
        assertNotNull(UsbDesc.parse(new byte[]{0, 0, 0, 0}));
        assertNotNull(UsbDesc.parse(new byte[]{1, 1, 1}));
        assertNotNull(UsbDesc.parse(new byte[]{(byte) 0xFF, 0x04, 0, 0}));
        // Truncated CS_INTERFACE VC/VS descriptors
        assertNotNull(UsbDesc.parse(new byte[]{
                9, 0x04, 0, 0, 0, 14, 1, 0, 0,
                3, 0x24, 0x01,
                4, 0x24, 0x02, 1,
                4, 0x24, 0x06, 2,
                9, 0x04, 1, 0, 1, 14, 2, 0, 0,
                4, 0x24, 0x01, 1,
                5, 0x24, 0x04, 1, 1,
                5, 0x24, 0x05, 1, 0
        }));
        // Random fuzz blobs
        Random rng = new Random(0xC0FFEE);
        for (int i = 0; i < 100; i++) {
            byte[] blob = new byte[rng.nextInt(512)];
            rng.nextBytes(blob);
            assertNotNull(UsbDesc.parse(blob));
        }
        // Valid minimal device descriptor
        byte[] dev = new byte[18];
        dev[0] = 18;
        dev[1] = 1;
        Hp.putU16(dev, 2, 0x0320);
        Hp.putU16(dev, 8, 0x2BC5);
        Hp.putU16(dev, 10, 0x0C11);
        UsbDesc parsed = UsbDesc.parse(dev);
        assertEquals(0x2BC5, parsed.vid);
        assertEquals(0x0C11, parsed.pid);
        assertEquals(0x0320, parsed.bcdUsb);
    }

    @Test
    public void hpHelpers_boundsSafeAndUtf8Safe() {
        assertEquals(-1, Hp.statusOf(null));
        assertEquals(-1, Hp.statusOf(new byte[4]));
        byte[] err = Hp.error(Hp.OP_SET_PROPERTY, 42, 2);
        assertEquals(2, Hp.statusOf(err));
        assertEquals(Hp.RSP_MAGIC, Hp.u16(err, 0));
        assertEquals(42, Hp.u16(err, 6));

        // UTF-8 truncation must not cut a multi-byte character in half
        byte[] utf = Hp.fixedUtf8("äöü", 4); // each umlaut is 2 bytes; max 3 payload bytes -> only "ä" (2 bytes) + NUL
        assertEquals("ä", Hp.cstr(utf, 0, utf.length));
        assertEquals("", Hp.cstr(null, 0, 10));
        assertEquals("", Hp.cstr(new byte[]{65, 66}, -1, 10));
        assertEquals("", Hp.cstr(new byte[]{65, 66}, 5, 10));
    }

    @Test
    public void rtspAndGvcpHelpers_handleUntrustedPathsAndPolicies() {
        assertEquals(Bridge.ST_IR_L, RtspServer.pathStreamType("/ir_l/1920_1200_50_rle"));
        assertEquals(Bridge.ST_COLOR, RtspServer.pathStreamType("/color/1280_800_30_mjpg"));
        assertEquals(0, RtspServer.pathStreamType(""));
        assertEquals(0, RtspServer.pathStreamType("/../../../etc/passwd"));
        assertEquals(0, RtspServer.pathStreamType(null));

        assertTrue(Gvcp.allowedKind("wifi", "wifi"));
        assertFalse(Gvcp.allowedKind("wifi", "eth"));
        assertTrue(Gvcp.allowedKind("p2p", "p2p"));
        assertFalse(Gvcp.allowedKind("p2p", "wifi"));
        assertFalse(Gvcp.allowedKind("local", "wifi"));
    }
}
