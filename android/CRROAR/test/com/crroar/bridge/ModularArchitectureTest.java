package com.crroar.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Direct unit & loopback tests for the modularized components: {@link BridgeConfig}, {@link NetworkMonitor},
 * {@link ScannerProfiles}, {@link RtpTxPipe}, {@link MirrorSignal}, {@link MirrorWebHost}, {@link MirrorQuality},
 * {@link NetworkCard}, and {@link MirrorBridgePanel}.
 */
public class ModularArchitectureTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void bridgeConfigAtomicWriteMergeAndCorruptRecovery() throws Exception {
        File dir = tmp.newFolder("crroar-cfg-test");
        File target = new File(dir, "sample.bin");
        byte[] payload = "atomic-payload-123".getBytes(StandardCharsets.UTF_8);
        BridgeConfig.writeFileAtomic(target, payload);
        assertArrayEquals(payload, Files.readAllBytes(target.toPath()));
        assertFalse("Temp file must not remain after atomic replace", new File(dir, "sample.bin.tmp").exists());

        JSONObject m1 = BridgeConfig.mergeStreamMap(dir, "advertise", "wifi");
        assertEquals("wifi", m1.getString("advertise"));
        JSONObject m2 = BridgeConfig.mergeStreamMap(dir, "fps_mode", "boost");
        assertEquals("wifi", m2.getString("advertise"));
        assertEquals("boost", m2.getString("fps_mode"));
        JSONObject m3 = BridgeConfig.mergeStreamMap(dir, "fps_mode", null);
        assertFalse(m3.has("fps_mode"));
        assertEquals("wifi", m3.getString("advertise"));

        // Corrupt existing stream_map.json recovers cleanly on next merge
        Files.write(new File(dir, "stream_map.json").toPath(), "{not-json".getBytes(StandardCharsets.UTF_8));
        JSONObject m4 = BridgeConfig.mergeStreamMap(dir, "advertise", "local");
        assertEquals("local", m4.getString("advertise"));

        assertTrue(BridgeConfig.isChoice("p2p"));
        assertTrue(BridgeConfig.isChoice("wifi"));
        assertTrue(BridgeConfig.isChoice("eth"));
        assertTrue(BridgeConfig.isChoice("local"));
        assertFalse(BridgeConfig.isChoice("wan"));
        assertFalse(BridgeConfig.isChoice(null));
    }

    @Test
    public void networkMonitorResolveAdvertiseAndBroadcastFilter() throws Exception {
        // {p2pUp, ethUp, wifiUp}
        assertEquals("wifi", NetworkMonitor.resolveAdvertise("wifi", false, new boolean[]{false, false, true}));
        assertEquals("eth", NetworkMonitor.resolveAdvertise("wifi", false, new boolean[]{false, true, false}));
        assertEquals("wifi", NetworkMonitor.resolveAdvertise("wifi", false, new boolean[]{false, false, false}));
        assertEquals("p2p", NetworkMonitor.resolveAdvertise("p2p", true, new boolean[]{false, true, true}));
        assertEquals("local", NetworkMonitor.resolveAdvertise("local", false, new boolean[]{true, true, true}));
        assertEquals("wifi", NetworkMonitor.resolveAdvertise("", false, new boolean[]{false, false, true}));
        assertEquals("eth", NetworkMonitor.resolveAdvertise("", false, new boolean[]{false, true, true}));

        InetAddress lo = InetAddress.getByName("127.0.0.1");
        InetAddress p2pPeer = InetAddress.getByName("192.168.49.42");
        InetAddress lanPeer = InetAddress.getByName("192.168.1.50");

        assertFalse(NetworkMonitor.acceptsMirrorBroadcastForPolicy("wifi", null));
        assertTrue(NetworkMonitor.acceptsMirrorBroadcastForPolicy("local", lo));
        assertFalse(NetworkMonitor.acceptsMirrorBroadcastForPolicy("local", lanPeer));
        assertFalse(NetworkMonitor.acceptsMirrorBroadcastForPolicy("local", p2pPeer));
        assertFalse(NetworkMonitor.acceptsMirrorBroadcastForPolicy("p2p", lanPeer));
        assertTrue(NetworkMonitor.acceptsMirrorBroadcastForPolicy("all", lanPeer));
    }

    @Test
    public void scannerProfilesEffectiveParsingAndCaps() {
        // Header u16(20), u16(3) + three 20-byte u32 entries: [type, obFmt, w, h, maxFps]
        byte[] blob = new byte[4 + 60];
        Hp.putU16(blob, 0, 20);
        Hp.putU16(blob, 2, 3);
        // Entry 0: Color (type=2), MJPG (fmt=5), 1280x800, 10 fps
        Hp.putU32(blob, 4, Bridge.ST_COLOR);
        Hp.putU32(blob, 8, 5);
        Hp.putU32(blob, 12, 1280);
        Hp.putU32(blob, 16, 800);
        Hp.putU32(blob, 20, 10);
        // Entry 1: IR_L (type=6), RLE (fmt=21), 1920x1200, 50 fps
        Hp.putU32(blob, 24, Bridge.ST_IR_L);
        Hp.putU32(blob, 28, 21);
        Hp.putU32(blob, 32, 1920);
        Hp.putU32(blob, 36, 1200);
        Hp.putU32(blob, 40, 50);
        // Entry 2: IR_L (type=6), MJPG (fmt=5), 1920x1200, 25 fps
        Hp.putU32(blob, 44, Bridge.ST_IR_L);
        Hp.putU32(blob, 48, 5);
        Hp.putU32(blob, 52, 1920);
        Hp.putU32(blob, 56, 1200);
        Hp.putU32(blob, 60, 25);

        List<int[]> eff = ScannerProfiles.parseEffectiveProfiles(blob);
        assertNotNull(eff);
        assertEquals(3, eff.size());
        assertEquals(10, ScannerProfiles.colorCap(eff, 1280, 800));
        assertEquals(50, ScannerProfiles.irCap(eff, Bridge.ST_IR_L, ScannerProfiles.obFormatCode("RLE "), 1920, 1200));
        assertEquals(25, ScannerProfiles.irCap(eff, Bridge.ST_IR_L, ScannerProfiles.obFormatCode("MJPG"), 1920, 1200));
        assertEquals("RLE", ScannerProfiles.obFormatName(21));
        assertEquals("IR_L", ScannerProfiles.sensorName(Bridge.ST_IR_L));
        assertTrue(ScannerProfiles.allLightTypes(ScannerProfiles.LIGHT_ALL));
        assertFalse(ScannerProfiles.allLightTypes(1));
    }

    @Test
    public void rtpTxPipeMultiChunkInterleavedFramingAndSeqWrap() throws Exception {
        final byte[] hdr = new byte[34];
        for (int i = 0; i < hdr.length; i++) hdr[i] = (byte) (0xA0 + i);
        final byte[] data = new byte[135_000];
        for (int i = 0; i < data.length; i++) data[i] = (byte) ((i * 31) ^ 0x5A);

        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        final int[] seqBox = {0xFFFF};
        final int ch = 2, ssrc = 0x12345678, pt = 102;
        final long tsUs = 1_234_567L;

        RtpTxPipe.Sink sink = new RtpTxPipe.Sink() {
            @Override public boolean isStreaming() { return true; }
            @Override public int rtpChannel() { return ch; }
            @Override public int ssrc() { return ssrc; }
            @Override public int nextSeq() { int s = seqBox[0]; seqBox[0] = (s + 1) & 0xFFFF; return s; }
            @Override public void send(byte[] buf, int off, int len) { wire.write(buf, off, len); }
            @Override public void onFrameSent(int totalBytes, long arrivalUs) { }
            @Override public void onFatalError() { }
            @Override public void onStuckClose() { }
        };

        byte[] txBuf = new byte[RtpTxPipe.TX_BUF_SIZE];
        RtpTxPipe.writeRtpFrame(sink, txBuf, hdr, hdr.length, data, data.length, pt, tsUs);

        byte[] raw = wire.toByteArray();
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        int pos = 0, pkts = 0;
        int expectedSeq = 0xFFFF;
        int expectedTs = (int) (tsUs * 9 / 100);
        while (pos < raw.length) {
            assertEquals('$', raw[pos]);
            assertEquals(ch, raw[pos + 1] & 0xFF);
            int rtpLen = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            assertEquals(0x80, raw[pos + 4] & 0xFF);
            boolean marker = (raw[pos + 5] & 0x80) != 0;
            assertEquals(pt, raw[pos + 5] & 0x7F);
            int gotSeq = ((raw[pos + 6] & 0xFF) << 8) | (raw[pos + 7] & 0xFF);
            assertEquals(expectedSeq, gotSeq);
            expectedSeq = (expectedSeq + 1) & 0xFFFF;
            int gotTs = ((raw[pos + 8] & 0xFF) << 24) | ((raw[pos + 9] & 0xFF) << 16)
                    | ((raw[pos + 10] & 0xFF) << 8) | (raw[pos + 11] & 0xFF);
            assertEquals(expectedTs, gotTs);
            int gotSsrc = ((raw[pos + 12] & 0xFF) << 24) | ((raw[pos + 13] & 0xFF) << 16)
                    | ((raw[pos + 14] & 0xFF) << 8) | (raw[pos + 15] & 0xFF);
            assertEquals(ssrc, gotSsrc);
            int payloadLen = rtpLen - 12;
            reassembled.write(raw, pos + 16, payloadLen);
            pos += 4 + rtpLen;
            pkts++;
            boolean isLast = (pos == raw.length);
            assertEquals("Marker bit set only on final RTP chunk", isLast, marker);
        }
        assertEquals(3, pkts);
        byte[] gotAll = reassembled.toByteArray();
        assertEquals(hdr.length + data.length, gotAll.length);
        for (int i = 0; i < hdr.length; i++) assertEquals(hdr[i], gotAll[i]);
        for (int i = 0; i < data.length; i++) assertEquals(data[i], gotAll[hdr.length + i]);
    }

    @Test
    public void rtpTxPipeAsyncDoubleBufferAndErrorPropagation() throws Exception {
        final AtomicInteger sentCount = new AtomicInteger();
        final AtomicInteger seq = new AtomicInteger(10);
        final CountDownLatch allSent = new CountDownLatch(5);
        RtpTxPipe.Sink okSink = new RtpTxPipe.Sink() {
            @Override public boolean isStreaming() { return true; }
            @Override public int rtpChannel() { return 0; }
            @Override public int ssrc() { return 42; }
            @Override public int nextSeq() { return seq.getAndIncrement() & 0xFFFF; }
            @Override public void send(byte[] buf, int off, int len) { }
            @Override public void onFrameSent(int totalBytes, long arrivalUs) {
                sentCount.incrementAndGet();
                allSent.countDown();
            }
            @Override public void onFatalError() { }
            @Override public void onStuckClose() { }
        };

        RtpTxPipe pipe = new RtpTxPipe("test-tx-ok", okSink, 34, 102, 1024);
        try {
            byte[] hdr = new byte[34];
            for (int i = 1; i <= 5; i++) {
                byte[] frame = new byte[i * 15_000];   // forces dynamic double-buffer growth beyond 1024 B
                pipe.submit(hdr, 34, frame, frame.length, i * 16_666L, 0L);
            }
            assertTrue("All 5 frames sent asynchronously", allSent.await(3, TimeUnit.SECONDS));
            assertEquals(5, sentCount.get());
            assertNull(pipe.error());
        } finally {
            pipe.close();
        }

        // Error propagation: IOException on send sets error(), calls onFatalError(), and surfaces on submit()
        final AtomicBoolean fatalCalled = new AtomicBoolean();
        final CountDownLatch fatalLatch = new CountDownLatch(1);
        RtpTxPipe.Sink failSink = new RtpTxPipe.Sink() {
            @Override public boolean isStreaming() { return !fatalCalled.get(); }
            @Override public int rtpChannel() { return 0; }
            @Override public int ssrc() { return 42; }
            @Override public int nextSeq() { return 1; }
            @Override public void send(byte[] buf, int off, int len) throws IOException {
                throw new IOException("simulated broken pipe");
            }
            @Override public void onFrameSent(int totalBytes, long arrivalUs) { }
            @Override public void onFatalError() { fatalCalled.set(true); fatalLatch.countDown(); }
            @Override public void onStuckClose() { }
        };

        RtpTxPipe failPipe = new RtpTxPipe("test-tx-fail", failSink, 34, 102, 1024);
        try {
            byte[] hdr = new byte[34], frame = new byte[512];
            failPipe.submit(hdr, 34, frame, frame.length, 1000L, 0L);
            assertTrue("Fatal callback fired", fatalLatch.await(3, TimeUnit.SECONDS));
            assertNotNull(failPipe.error());
            assertTrue(failPipe.error().getMessage().contains("simulated broken pipe"));
            try {
                failPipe.submit(hdr, 34, frame, frame.length, 2000L, 0L);
                fail("Expected submit() to throw stored IOException");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("simulated broken pipe"));
            }
        } finally {
            failPipe.close();
        }
    }

    @Test
    public void mirrorSignalLoopbackHandshakeAndWatchdogEscalation() throws Exception {
        // Verify Unity JsonUtility routed envelope schema
        JSONObject env = new JSONObject(MirrorSignal.routed("answer", "v=0", null, null, 0));
        assertEquals(MirrorSignal.CONN_ID, env.getString("from"));
        assertEquals("answer", env.getString("type"));
        JSONObject data = env.getJSONObject("data");
        assertEquals("v=0", data.getString("sdp"));
        assertEquals(MirrorSignal.CONN_ID, data.getString("connectionId"));
        assertFalse(data.getBoolean("polite"));

        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch endedLatch = new CountDownLatch(1);
        final AtomicBoolean endedAborted = new AtomicBoolean();
        final AtomicReference<MirrorSignal> currentRef = new AtomicReference<>();

        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread pcServer = new Thread(() -> {
                try (Socket c = srv.accept()) {
                    DataInputStream in = new DataInputStream(c.getInputStream());
                    OutputStream out = c.getOutputStream();
                    byte[] lenb = new byte[4];
                    in.readFully(lenb);
                    int n = Hp.u32(lenb, 0);
                    byte[] body = new byte[n];
                    in.readFully(body);
                    JSONObject connect = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    if ("connect".equals(connect.optString("type"))) events.add("server_got_connect");

                    // Send initial offer, trickle 1 ICE candidate, then 15 identical unanswered offers -> resetPc + recreateWebView + abort
                    String offer = new JSONObject().put("type", "offer")
                            .put("data", new JSONObject().put("sdp", "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n")).toString();
                    String cand = new JSONObject().put("type", "candidate")
                            .put("data", new JSONObject().put("candidate", "candidate:1 1 udp 1 127.0.0.1 9999 typ host")
                                    .put("sdpMid", "0").put("sdpMLineIndex", 0)).toString();
                    writeFramed(out, offer);
                    writeFramed(out, cand);
                    for (int i = 0; i < 15; i++) writeFramed(out, offer);
                } catch (Exception ignored) { }
            }, "fake-pc-signal");
            pcServer.start();

            MirrorSignal.Listener listener = new MirrorSignal.Listener() {
                @Override public boolean isCurrent(MirrorSignal sig) { return currentRef.get() == sig; }
                @Override public boolean isRpcReady() { return false; }
                @Override public void onStatus(MirrorSignal sig, String title, String sub) { }
                @Override public void onConnected(MirrorSignal sig, Runnable timeout) { events.add("connected"); }
                @Override public void onCancelHandshakeTimeout(Runnable timeout) { }
                @Override public void onOfferSeen(MirrorSignal sig, String hp) { }
                @Override public void onOffer(MirrorSignal sig, String sdp, long offerSeq) { events.add("offer"); }
                @Override public void onOfferWatchdogResetPc(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) { events.add("reset_pc"); }
                @Override public void onOfferWatchdogRecreateWebView(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) { events.add("recreate_webview"); }
                @Override public void onOfferWatchdogAbort(MirrorSignal sig, long elapsedMs) { events.add("abort"); }
                @Override public void onCandidate(MirrorSignal sig, String cand, String mid, int idx) { events.add("candidate"); }
                @Override public void onEnded(MirrorSignal sig, boolean everConnected, boolean pcClosed, boolean permDenied,
                                              boolean wifiDropped, boolean closed, boolean aborted, String t, String s) {
                    endedAborted.set(aborted);
                    endedLatch.countDown();
                }
            };

            MirrorSignal sig = new MirrorSignal("127.0.0.1", port, 1, listener);
            currentRef.set(sig);
            Thread t = new Thread(sig, "test-mirror-signal");
            t.start();
            try {
                assertTrue("MirrorSignal should escalate and end cleanly", endedLatch.await(4, TimeUnit.SECONDS));
                assertTrue("Watchdog should abort after repeated unanswered offers", endedAborted.get());
                assertEquals(1, sig.snapshotCandidates().size());
                assertTrue(events.contains("server_got_connect"));
                assertTrue(events.contains("connected"));
                assertTrue(events.contains("candidate"));
                int iOffer = events.indexOf("offer");
                int iReset = events.indexOf("reset_pc");
                int iRecreate = events.indexOf("recreate_webview");
                int iAbort = events.indexOf("abort");
                assertTrue("Escalation order offer < reset_pc < recreate_webview < abort, got " + events,
                        iOffer >= 0 && iReset > iOffer && iRecreate > iReset && iAbort > iRecreate);
            } finally {
                sig.abort(false);
                try { srv.close(); } catch (Exception ignored) { }
                t.join(1000);
                pcServer.join(1000);
            }
        }
    }

    private static void writeFramed(OutputStream out, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        byte[] f = new byte[4 + b.length];
        Hp.putU32(f, 0, b.length);
        System.arraycopy(b, 0, f, 4, b.length);
        out.write(f);
        out.flush();
    }

    @Test
    public void mirrorWebHostQualityAndUiHelpers() {
        assertTrue(MirrorWebHost.allowedWebUrl("https", "mirror.crroar.local"));
        assertFalse(MirrorWebHost.allowedWebUrl("http", "mirror.crroar.local"));
        assertFalse(MirrorWebHost.allowedWebUrl("https", "example.com"));

        assertArrayEquals(new int[]{1280, 720}, MirrorQuality.computeModelSize(2400, 100, MirrorQuality.ASPECT_16_9));
        assertArrayEquals(new int[]{960, 720}, MirrorQuality.computeModelSize(2400, 75, MirrorQuality.ASPECT_4_3));
        assertEquals(5, MirrorQuality.trackFps(1, 4, false, 30, MirrorQuality.PREVIEWS_LOW));
        assertEquals(30, MirrorQuality.trackFps(4, 4, false, 30, MirrorQuality.PREVIEWS_LOW));

        Dash.Snap s = new Dash.Snap();
        s.staConnected = true;
        s.staSsid = "Workshop5G";
        s.lanIp = "10.0.0.5";
        assertEquals("Workshop5G", NetworkCard.netWord("wifi", s));
        assertEquals("Workshop5G (Wi-Fi) · 10.0.0.5", NetworkCard.advLabel("wifi", s));
        assertTrue(NetworkCard.dualWarning("Workshop5G").contains("Workshop5G"));

        Dash.Stream st = new Dash.Stream();
        assertEquals(Widgets.LINE, MirrorBridgePanel.chipColor(st));
        st.active = true;
        st.fpsReq = 30;
        st.fpsSent = 0.2f;
        assertEquals(MirrorBridgePanel.CHIP_RED, MirrorBridgePanel.chipColor(st));
        st.fpsSent = 29.5f;
        st.k = 1;
        assertEquals(MirrorBridgePanel.CHIP_GREEN, MirrorBridgePanel.chipColor(st));
        st.k = 2;
        assertEquals(MirrorBridgePanel.CHIP_AMBER, MirrorBridgePanel.chipColor(st));
    }

    @Test
    public void refactoredMonolithsStayBelowSizeCeiling() throws Exception {
        String[] checked = {
                "Bridge.java", "BridgeConfig.java", "NetworkMonitor.java", "ScannerProfiles.java",
                "RtspServer.java", "RtspStreamRunner.java", "RtpTxPipe.java",
                "MirrorSession.java", "MirrorSignal.java", "MirrorWebHost.java", "MirrorQuality.java", "MirrorJsBridge.java",
                "MirrorIpc.java", "MirrorClient.java", "MirrorService.java",
                "MainActivity.java", "DashboardHeader.java", "StreamsCard.java", "SessionStatsCard.java",
                "NetworkCard.java", "CompatDialogs.java",
                "MirrorActivity.java", "MirrorBridgePanel.java", "MirrorScanBar.java", "ScanSetupDialog.java", "MirrorDiscovery.java"
        };
        for (String name : checked) {
            File f = new File("src/com/crroar/bridge/" + name);
            assertTrue("Expected modular file to exist: " + name, f.isFile());
            int lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8).size();
            assertTrue(name + " regressed above 850 LOC (" + lines + " lines)", lines <= 850);
        }
    }
}
