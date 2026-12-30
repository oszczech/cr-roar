package com.crroar.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Regression tests for the full-codebase audit fixes (v0.7.0). */
public class FullAuditRegressionTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    // ------------------------------------------------------------------ USB / UVC / Encoding

    @Test
    public void uvcCapture_bulkPayloadSpanningSplitsAtMaxPayloadBoundary() throws Exception {
        // When a single bulk transfer (xferSize=128) carries two consecutive UVC payloads (maxPayload=64),
        // the second payload starts with a fresh 2-byte UVC header at offset 64 that must be parsed, not copied as pixels.
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 16;
        p.height = 6; // 96 bytes of pixels
        p.fps = 30;
        UvcCapture cap = new UvcCapture(null, new UsbDesc.Vs(), p, 4, true);
        cap.maxPayload = 64;
        cap.xferSize = 128;
        cap.chunk = 128;
        cap.frameCap = 256;

        byte[] xfer = new byte[100]; // payload 1: 64 bytes (2B hdr + 62B data), payload 2: 36 bytes (2B hdr + 34B data -> 96B total)
        xfer[0] = 2;
        xfer[1] = (byte) 0x80; // EOH, fid=0
        for (int i = 0; i < 62; i++) xfer[2 + i] = (byte) (i + 1);
        xfer[64] = 2;
        xfer[65] = (byte) (0x80 | 0x02); // EOH, fid=0, EOF
        for (int i = 0; i < 34; i++) xfer[66 + i] = (byte) (63 + i);

        cap.feed(ByteBuffer.wrap(xfer), xfer.length);
        UvcCapture.Frame f = cap.take(0);
        assertNotNull("frame must emit after EOF in second payload", f);
        assertEquals("headers stripped across payload boundary", 96, f.len);
        byte[] expected = new byte[96];
        for (int i = 0; i < 96; i++) expected[i] = (byte) (i + 1);
        assertArrayEquals(expected, Arrays.copyOf(f.data, f.len));
        cap.release(f);
    }

    @Test
    public void testPattern_populatesNonZeroTimestamps() throws Exception {
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 64;
        p.height = 48;
        p.fps = 120;
        TestPattern tp = new TestPattern(p);
        tp.start();
        try {
            UvcCapture.Frame f = tp.take(500);
            assertNotNull(f);
            assertTrue("tsUs must be populated", f.tsUs != 0);
            assertTrue("arrivalUs must be populated", f.arrivalUs != 0);
            tp.release(f);
        } finally {
            tp.close();
        }
    }

    @Test
    public void scannerModel_handlesNullInheritNullLightEntryAndDepthOnlyVc() throws Exception {
        JSONObject doc = new JSONObject("{"
                + "\"stream_ports\":{\"ir\":8556,\"ir_l\":8556,\"ir_r\":8557,\"color\":8888,\"depth\":8554},"
                + "\"models\":{"
                + "\"0x9999\":{\"name\":\"Test Scanner\",\"inherit\":null,"
                + "\"ir_light_types\":{\"0xA0\":null,\"0xA1\":1},"
                + "\"ir_camera_tag\":{\"ir_l\":null,\"ir_r\":\"0xA3\"}}"
                + "}}");
        ScannerModel m = ScannerModel.forPid(doc, 0x9999);
        assertEquals("Test Scanner", m.name);
        assertEquals(-1, m.irLightType(0xA0));
        assertEquals(1, m.irLightType(0xA1));
        assertFalse(m.irCameraTag.containsKey("ir_l"));
        assertEquals(Integer.valueOf(0xA3), m.irCameraTag.get("ir_r"));

        // Auto-detection must not misclassify a depth-only (Y14, no GREY) VC as ir_l/ir_r
        UsbDesc desc = new UsbDesc();
        UsbDesc.Vc vc0 = new UsbDesc.Vc(); vc0.iface = 0; vc0.vsIfaces.add(1);
        UsbDesc.Vs vs1 = new UsbDesc.Vs(); vs1.iface = 1;
        UsbDesc.Profile dp = new UsbDesc.Profile(); dp.fourcc = "Y14 "; dp.width = 640; dp.height = 400; dp.fps = 30;
        vs1.profiles.add(dp);
        desc.vcs.put(0, vc0); desc.vss.put(1, vs1);

        UsbDesc.Vc vc2 = new UsbDesc.Vc(); vc2.iface = 2; vc2.vsIfaces.add(3);
        UsbDesc.Vs vs3 = new UsbDesc.Vs(); vs3.iface = 3;
        UsbDesc.Profile gp = new UsbDesc.Profile(); gp.fourcc = "GREY"; gp.width = 640; gp.height = 400; gp.fps = 30;
        vs3.profiles.add(gp);
        desc.vcs.put(2, vc2); desc.vss.put(3, vs3);

        Map<Integer, String> names = new TreeMap<>();
        names.put(0, "Depth Camera");
        names.put(2, "IR Camera");
        Map<Integer, Integer> vsCount = new TreeMap<>();
        vsCount.put(0, 1);
        vsCount.put(2, 1);
        List<Bridge.Role> roles = m.resolveRoles(names, vsCount, desc, null);
        for (Bridge.Role r : roles) {
            if (r.vc == 0) assertFalse("depth-only VC must not become IR", Bridge.isIr(r.type));
        }
    }

    @Test
    public void irGateAndColorJpeg_handleNegativeMonotonicTimestamps() {
        IrGate gate = new IrGate(tmp.getRoot());
        long[] now = {-50_000L};
        gate.clock = () -> now[0];
        // Simulate negative System.nanoTime()/1e6 values near wrap or boot offset
        gate.report(8556, 30, 0, 95, 60, false);
        now[0] = -49_000L;
        gate.report(8556, 60, 15, 95, 60, false);
        assertEquals("IrGate must step up k at negative ms", 2, gate.k());
        // Light tracking across negative -> 0 ms must not confuse 0L with unset
        now[0] = -10_000L;
        assertTrue(gate.admit(1000L, 30, 1));
        now[0] = 0L;
        assertTrue(gate.admit(67_667L, 30, 1));

        ColorJpeg cj = new ColorJpeg();
        int big = 400 * 1024;
        assertNull(cj.noteDelivery(big, 80, false, -20_000L));
        assertEquals("engaged", cj.noteDelivery(big, 85, false, -19_900L));
        assertEquals("step_down", cj.noteDelivery(big, 90, false, -17_000L));
        String stepped = null;
        long t = -17_000L;
        for (int i = 0; i < 300; i++) {
            t += 100;
            String s = cj.noteDelivery(big, 4, false, t);
            if (s != null) { stepped = s; break; }
        }
        assertEquals("step_up", stepped);
        cj.close();
    }

    // ------------------------------------------------------------------ Network / GVCP / UsbDesc

    @Test
    public void gvcp_classifiesNcmNullHotspotAndFailsClosedOnUnknownPolicy() {
        assertEquals("eth", Gvcp.kind("ncm0"));
        assertEquals("eth", Gvcp.kind("eth0"));
        assertFalse(Gvcp.isHotspot(null));
        assertTrue(Gvcp.isHotspot("swlan0"));
        assertFalse("unknown policy must fail closed", Gvcp.allowedKind("unknown_mode", "wifi"));
        assertFalse("null policy must fail closed", Gvcp.allowedKind(null, "wifi"));
        assertFalse("null kind must fail closed", Gvcp.allowedKind("wifi", null));
        assertTrue(Gvcp.allowedKind("all", "eth"));
        assertFalse(Gvcp.allowedKind("all", "other"));
    }

    @Test
    public void usbDesc_belowFpsFloorRespectsCapSoFloorAboveCapNeverWipesAllModes() {
        List<UsbDesc.Profile> all = new ArrayList<>();
        for (int fps : new int[]{10, 15, 20, 30, 60}) {
            UsbDesc.Profile p = new UsbDesc.Profile();
            p.fourcc = "GREY"; p.width = 1920; p.height = 1200; p.fps = fps;
            all.add(p);
        }
        // Cap = 30, Floor = 40: mode 60 is excluded by cap, so 30 is the fastest allowed mode and MUST stay!
        assertFalse("fastest mode <= cap must be preserved",
                UsbDesc.belowFpsFloor(all, all.get(3), 40, 30, Collections.emptySet()));
        assertTrue("mode below min(floor, capMax) is filtered",
                UsbDesc.belowFpsFloor(all, all.get(2), 40, 30, Collections.emptySet()));
        assertFalse("keep set overrides floor",
                UsbDesc.belowFpsFloor(all, all.get(0), 40, 30, Collections.singleton(10)));
    }

    // ------------------------------------------------------------------ ScanSetup & SessionStats

    @Test
    public void scanSetup_skipsHiddenSyncValuesPrefersBlueLaserMarkerAndIntersectsOptions() throws Exception {
        // Hidden UIState=3 fields in paramsSync must not clobber active choices
        JSONObject syncWithHidden = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        syncWithHidden.getJSONObject("ScanMode").put("UIState", ScanSetup.UI_HIDDEN).put("Value", 4);
        // Add an unsupported option 99 to LightType.Options -> must be intersected with SupportedScanConfig [0, 1]
        syncWithHidden.getJSONObject("LightType").put("Options", new org.json.JSONArray("[99, 1, 0]"));
        JSONObject applied = new JSONObject("{\"3\":1,\"4\":2,\"6\":0}");
        ScanSetup s = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, applied, syncWithHidden, null);
        assertEquals("hidden ScanMode must not overwrite applied value", 2, s.mode);
        assertEquals("unsupported LightType option filtered out", Arrays.asList(1, 0), s.lightTypes());

        // Switching to flat Blue Laser from Infrared fuse=0 (invalid in Blue Laser [2, 3]) must prefer FUSE_MARKER (2)
        ScanSetup s2 = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, new JSONObject("{\"3\":0,\"4\":2,\"6\":0}"));
        assertEquals(0, s2.fuse);
        s2.setProjection(ScanSetup.PROJ_BLUE_LASER);
        assertEquals("Blue Laser must prefer Marker (2) over Markerless (3)", ScanSetup.FUSE_MARKER, s2.fuse);
    }

    @Test
    public void sessionStats_clampsNegativeWallClockDuration() {
        SessionStats ss = new SessionStats();
        ss.startMs = System.currentTimeMillis() + 60_000L; // simulated backward NTP jump
        assertEquals(0L, ss.uptimeMs());
        assertEquals("0 s", SessionStats.dur(-5000L));
    }

    // ------------------------------------------------------------------ Privacy, Redaction, BLog & Backup Rules

    @Test
    public void logExportAndCrashRecord_redactIpv6PortsSecretArraysExceptionHostsAndPreserveJson() throws Exception {
        Map<String, String> ips = new LinkedHashMap<>();
        // Full 8-group IPv6 + :port and zoned IPv6 + :port
        assertEquals("peer=ip1:8090", LogExport.redact("peer=2001:db8:1:2:3:4:5:6:8090", ips));
        assertEquals("peer=ip2:8090", LogExport.redact("peer=fe80::1%wlan0:8090", ips));
        assertEquals("peer=[ip3]:8090", LogExport.redact("peer=[2001:db8::42]:8090", ips));

        // CrashRecord scrubs IPv6 + :port too
        String cr = CrashRecord.scrub("connected 2001:db8:1:2:3:4:5:6:8090 and fe80::1%p2p-wlan0-0:57308", Collections.emptyList());
        assertFalse(cr, cr.contains("2001:db8") || cr.contains("fe80::"));
        assertTrue(cr, cr.contains("<IP>:8090") && cr.contains("<IP>:57308"));

        // Prefixed/suffixed secrets redacted while *_len / *_length metadata preserved
        String kvs = LogExport.redact("wifi_password=hunter2 p2p_ssid=Lab5G passphrase_len=12 password_length=7 vs_sn=keep device_sn=SN99", ips);
        assertFalse(kvs, kvs.contains("hunter2") || kvs.contains("Lab5G") || kvs.contains("SN99"));
        assertTrue(kvs, kvs.contains("passphrase_len=12") && kvs.contains("password_length=7") && kvs.contains("vs_sn=keep"));

        // JSON array under secret key and embedded token= inside JSON must remain valid JSON!
        String jsonLine = "{\"t\":1.0,\"kind\":\"test\",\"client_list\":[\"aa:bb:cc:dd:ee:ff\",\"DESKTOP-PC\"],"
                + "\"url\":\"rtsp://10.0.0.5:8556/ir?token=sec123\",\"SubDeviceSN\":\"BCA999\",\"port\":8556}";
        String redactedJson = LogExport.redact(jsonLine, ips);
        assertFalse(redactedJson, redactedJson.contains("DESKTOP-PC") || redactedJson.contains("sec123") || redactedJson.contains("BCA999"));
        JSONObject parsed = new JSONObject(redactedJson);
        assertEquals("(hidden)", parsed.getString("client_list"));
        assertEquals("(hidden)", parsed.getString("SubDeviceSN"));
        assertEquals(8556, parsed.getInt("port"));
        assertTrue(parsed.getString("url").contains("token=(hidden)"));

        // Escaped JSON host + RTSP hostname + DNS/connect exceptions
        String esc = "{\"t\":1,\"kind\":\"mirror_js\",\"msg\":\"{\\\"host\\\":\\\"workstation.lan\\\",\\\"url\\\":\\\"rtsp://workstation.lan:8556/ir\\\"}\"}";
        String resc = LogExport.redact(esc, ips);
        assertFalse(resc, resc.contains("workstation.lan"));
        assertTrue("valid outer JSON preserved", new JSONObject(resc).has("msg"));

        String dns1 = LogExport.redact("err=java.net.UnknownHostException: Unable to resolve host \"my-pc.local\": No address", ips);
        assertFalse(dns1, dns1.contains("my-pc.local"));
        String dns2 = LogExport.redact("err=java.net.ConnectException: failed to connect to my-pc.local/192.168.1.9 (port 57308)", ips);
        assertFalse(dns2, dns2.contains("my-pc.local") || dns2.contains("192.168.1.9"));
        String dns3 = LogExport.redact("err=java.net.UnknownHostException: studio-box.home", ips);
        assertFalse(dns3, dns3.contains("studio-box.home"));

        // Shared ips map keeps identical ipN aliases between summary.txt and bridge.jsonl
        File dir = tmp.newFolder("shared-ips");
        Files.write(new File(dir, "bridge.jsonl").toPath(),
                ("{\"t\":1,\"kind\":\"rtsp_connect\",\"peer\":\"10.10.0.1\"}\n"
                        + "{\"t\":2,\"kind\":\"rtsp_connect\",\"peer\":\"10.10.0.2\"}\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> shared = new LinkedHashMap<>();
        List<String> recent = LogExport.recentFromFiles(dir, 65536, shared);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        LogExport.writeZip(bo, dir, Collections.emptyList(), recent, "CR-ROAR test", null, shared);
        Map<String, String> zentries = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(bo.toByteArray()))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                ByteArrayOutputStream c = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                for (int n; (n = z.read(b)) > 0; ) c.write(b, 0, n);
                zentries.put(e.getName(), c.toString("UTF-8"));
            }
        }
        assertTrue(zentries.get("summary.txt").contains("peer=ip1") && zentries.get("summary.txt").contains("peer=ip2"));
        assertTrue(zentries.get("bridge.jsonl").contains("\"peer\":\"ip1\"") && zentries.get("bridge.jsonl").contains("\"peer\":\"ip2\""));
    }

    @Test
    public void blog_secretKeyExcludesLengthAndWriteErrorRecovers() throws Exception {
        assertTrue(BLog.isSecretKey("passphrase"));
        assertTrue(BLog.isSecretKey("wifi_password"));
        assertFalse(BLog.isSecretKey("passphrase_len"));
        assertFalse(BLog.isSecretKey("password_length"));

        // Write failure must close & null writer so reopen() can recover later
        Field file = BLog.class.getDeclaredField("file"), writer = BLog.class.getDeclaredField("writer"),
                last = BLog.class.getDeclaredField("lastReopenNs");
        Method writeLine = BLog.class.getDeclaredMethod("writeLine", String.class);
        for (java.lang.reflect.AccessibleObject o : new java.lang.reflect.AccessibleObject[]{file, writer, last, writeLine})
            o.setAccessible(true);
        Object file0 = file.get(null), writer0 = writer.get(null);
        try {
            File log = new File(tmp.getRoot(), "recover.jsonl");
            file.set(null, log);
            last.setLong(null, 0);
            writer.set(null, new Writer() {
                @Override public void write(char[] cbuf, int off, int len) throws IOException { throw new IOException("ENOSPC"); }
                @Override public void flush() throws IOException { throw new IOException("ENOSPC"); }
                @Override public void close() { }
            });
            writeLine.invoke(null, "{\"kind\":\"fail\"}");
            assertNull("failing writer must be cleared for reopen()", writer.get(null));
            writeLine.invoke(null, "{\"kind\":\"recovered\"}");
            assertNotNull("writer reopened cleanly", writer.get(null));
            ((Writer) writer.get(null)).close();
            String content = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
            assertTrue(content, content.contains("recovered"));
        } finally {
            file.set(null, file0);
            writer.set(null, writer0);
            last.setLong(null, 0);
        }
    }

    @Test
    public void backupAndDataExtractionRulesExcludeAllSensitiveFiles() throws Exception {
        String der = new String(Files.readAllBytes(new File("res/xml/data_extraction_rules.xml").toPath()), StandardCharsets.UTF_8);
        for (String dom : new String[]{"root", "file", "database", "sharedpref", "external"}) {
            assertTrue("cloud-backup excludes " + dom, der.contains("domain=\"" + dom + "\" path=\".\""));
        }
        String br = new String(Files.readAllBytes(new File("res/xml/backup_rules.xml").toPath()), StandardCharsets.UTF_8);
        for (String f : new String[]{"p2p.json", "wifi.json", "bridge.jsonl", "bridge.1.jsonl", "allow.json",
                "otter_descriptors.bin", "stream_map.bad.json", "runs", "bridge.xml", "permissions.xml"}) {
            assertTrue("data_extraction_rules excludes " + f, der.contains("path=\"" + f + "\""));
            assertTrue("backup_rules excludes " + f, br.contains("path=\"" + f + "\""));
        }
    }

    // ------------------------------------------------------------------ Live Loopback Network & Flood Stress Tests

    @Test(timeout = 5000)
    public void gvcp_floodRateLimitEnforcesPerIpAndGlobalCapsAndBuildsValidAck() throws Exception {
        Gvcp.Cfg cfg = new Gvcp.Cfg();
        cfg.mac = new byte[]{0x02, 0x11, 0x22, 0x33, 0x44, 0x55};
        cfg.pid = 0x0C01;
        cfg.sn = "CRROAR1234";
        Gvcp g = new Gvcp(cfg);

        byte[] pkt = g.packet("192.168.49.1", "255.255.255.0", 0x1234);
        assertEquals(256, pkt.length);
        assertEquals(3, Hp.be16(pkt, 2));        // ACK_DISCOVERY
        assertEquals(0xF8, Hp.be16(pkt, 4));     // payload len
        assertEquals(0x1234, Hp.be16(pkt, 6));   // reqId
        assertEquals(192, pkt[8 + 0x24] & 0xFF);
        assertEquals(168, pkt[8 + 0x25] & 0xFF);
        assertEquals(49, pkt[8 + 0x26] & 0xFF);
        assertEquals(1, pkt[8 + 0x27] & 0xFF);

        Method allowAck = Gvcp.class.getDeclaredMethod("allowAck", String.class, long.class);
        allowAck.setAccessible(true);
        long t = 100_000L;
        // Single IP capped at 4/s
        for (int i = 0; i < 4; i++) assertTrue((Boolean) allowAck.invoke(g, "10.0.0.1", t));
        assertFalse("5th ACK from same IP in 1 s blocked", (Boolean) allowAck.invoke(g, "10.0.0.1", t + 10));

        // 100 spoofed IPs in same 1 s window: global cap 32/s holds (4 already used -> at most 28 more)
        int more = 0;
        for (int i = 2; i <= 101; i++) {
            if ((Boolean) allowAck.invoke(g, "10.0.0." + i, t + 20)) more++;
        }
        assertEquals("global 32/s ACK cap enforced", 28, more);
        // Existing exhausted IP still blocked (table was NOT cleared!)
        assertFalse("exhausted IP stays blocked under flood", (Boolean) allowAck.invoke(g, "10.0.0.1", t + 50));

        // After 1 s window expires, expired entries evict and normal IP recovers
        assertTrue("recovers after window expires", (Boolean) allowAck.invoke(g, "10.0.0.1", t + 1100));
    }

    @Test(timeout = 5000)
    public void stallGuard_tracksLiveLoopbackTcpWritesAndReleasesCleanly() throws Exception {
        try (java.net.ServerSocket srv = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            byte[] received = new byte[4096];
            java.util.concurrent.atomic.AtomicInteger got = new java.util.concurrent.atomic.AtomicInteger();
            Thread reader = new Thread(() -> {
                try (java.net.Socket s = srv.accept(); java.io.InputStream in = s.getInputStream()) {
                    int off = 0, n;
                    while (off < received.length && (n = in.read(received, off, received.length - off)) > 0) off += n;
                    got.set(off);
                } catch (Exception ignored) { }
            });
            reader.start();
            try (java.net.Socket cli = new java.net.Socket("127.0.0.1", srv.getLocalPort())) {
                StallGuard guard = StallGuard.watch(cli, "test-loopback");
                try {
                    byte[] payload = new byte[4096];
                    for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i & 0xFF);
                    guard.write(cli.getOutputStream(), payload, 0, payload.length);
                    cli.getOutputStream().flush();
                    assertEquals(0L, guard.stalledFor());
                    assertTrue(guard.idleMs() < 2000L);
                    reader.join(2000);
                    assertEquals(4096, got.get());
                    assertArrayEquals(payload, received);
                } finally {
                    guard.release();
                }
            }
        }
    }

    @Test(timeout = 8000)
    public void mirrorBroadcastAndWatch_handleLoopbackUdpAndNoiseTimeoutBounds() throws Exception {
        // 1. Noise packets on an ephemeral UDP port must NOT extend listenBroadcast timeout indefinitely
        final java.util.concurrent.CountDownLatch listenBound = new java.util.concurrent.CountDownLatch(1);
        final int[] listenPort = {0};
        final java.util.concurrent.atomic.AtomicBoolean blasting = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread noise = new Thread(() -> {
            try (java.net.DatagramSocket tx = new java.net.DatagramSocket()) {
                if (!listenBound.await(2, java.util.concurrent.TimeUnit.SECONDS) || listenPort[0] <= 0) return;
                byte[] junk = "NOT_ORBBEC_NOISE".getBytes(StandardCharsets.UTF_8);
                java.net.InetAddress lo = java.net.InetAddress.getByName("127.0.0.1");
                while (blasting.get()) {
                    tx.send(new java.net.DatagramPacket(junk, junk.length, lo, listenPort[0]));
                    Thread.sleep(10);
                }
            } catch (Exception ignored) { }
        });
        noise.start();
        long t0 = System.nanoTime();
        String none = MirrorDiscovery.listenBroadcast(250, "local", null, 0, listenBound, listenPort);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        blasting.set(false);
        noise.join(1000);
        assertNull("noise packets must be ignored", none);
        assertTrue("listenBroadcast must finish near 250 ms despite constant noise (took " + elapsedMs + " ms)", elapsedMs < 1500L);

        // 2. Real MirrorWatch on an ephemeral port receives loopback "OrbbecRTCServer" and clears host on stop()
        java.util.concurrent.CountDownLatch watchBound = new java.util.concurrent.CountDownLatch(1);
        MirrorWatch watch = new MirrorWatch(false, addr -> Bridge.acceptsMirrorBroadcastForPolicy("local", addr),
                null, 0, watchBound);
        watch.start();
        try {
            assertTrue("MirrorWatch must bind promptly", watchBound.await(2, java.util.concurrent.TimeUnit.SECONDS));
            int port = watch.boundPort();
            assertTrue("ephemeral port assigned", port > 0);
            try (java.net.DatagramSocket tx = new java.net.DatagramSocket()) {
                byte[] msg = MirrorActivity.BROADCAST_MSG.getBytes(StandardCharsets.UTF_8);
                java.net.InetAddress lo = java.net.InetAddress.getByName("127.0.0.1");
                for (int i = 0; i < 10 && watch.recentHost(2000) == null; i++) {
                    tx.send(new java.net.DatagramPacket(msg, msg.length, lo, port));
                    Thread.sleep(40);
                }
            }
            assertEquals("127.0.0.1", watch.recentHost(2000));
        } finally {
            watch.stop();
        }
        assertNull("stop() must clear lastHost", watch.recentHost(2000));
    }

    @Test
    public void docsAndWorkflowsHygieneMatchesCurrentRelease() throws Exception {
        File root = new File("../..");
        assertFalse("orphaned legacy Wi-Fi XML template must be removed",
                new File("DIRECT-SB-CRBYOB.xml").exists());

        String readme = new String(Files.readAllBytes(new File(root, "README.md").toPath()), StandardCharsets.UTF_8);
        assertFalse("README must not claim opcode 26 is blocked as OP_SET_PROPERTY",
                readme.contains("including v1.1 opcode `26`"));
        assertTrue("README documents exact 12-byte read-only opcode 26 check",
                readme.contains("OP_GET_CMD_VER") && readme.contains("12-byte"));

        String raptorDoc = new String(Files.readAllBytes(new File(root, "docs/raptor-pro-max.md").toPath()), StandardCharsets.UTF_8);
        assertFalse("raptor-pro-max.md must not misclassify opcode 26 as an XU write bypass",
                raptorDoc.contains("Found opcode `26` / upper-bit XU bypass"));

        // Every workflow action reference must be pinned to a full 40-hex commit SHA
        java.util.regex.Pattern usesPat = java.util.regex.Pattern.compile("(?m)^\\s*-?\\s*uses:\\s*(\\S+)");
        for (String wf : new String[]{".github/workflows/ci.yml", ".github/workflows/release.yml"}) {
            String yml = new String(Files.readAllBytes(new File(root, wf).toPath()), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = usesPat.matcher(yml);
            int count = 0;
            while (m.find()) {
                count++;
                String ref = m.group(1);
                assertTrue(wf + " action must be SHA-pinned: " + ref, ref.matches(".+@[0-9a-f]{40}"));
            }
            assertTrue(wf + " should declare actions", count > 0);
        }
    }
}
