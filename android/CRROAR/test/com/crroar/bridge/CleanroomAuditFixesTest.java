package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Regression tests for the cleanroom audit fixes (C1–C2, H1–H12, M1–M24, L1–L12).
 */
public class CleanroomAuditFixesTest {

    @Test
    public void logExport_redactJsonPreservesPrettyJsonAndScrubsNestedSecrets() throws Exception {
        String pretty = "{\n"
                + "  \"schema\": 1,\n"
                + "  \"usb\": { \"pid\": \"0x0C11\", \"note\": \"connected serial=BCA674105K2 peer=192.168.1.44\" },\n"
                + "  \"credentials\": { \"user\": \"alice\", \"pass\": \"hunter2\" },\n"
                + "  \"client_list\": [\n"
                + "    \"AA:BB:CC:DD:EE:FF\",\n"
                + "    \"DESKTOP-LAB\"\n"
                + "  ],\n"
                + "  \"host\": \"workstation.lan\",\n"
                + "  \"rtsp\": \"rtsp://[::1]:8556/ir\",\n"
                + "  \"rtsp6\": \"rtsp://[fe80::1]:8556/ir\"\n"
                + "}";
        Map<String, String> ips = new LinkedHashMap<>();
        String redacted = LogExport.redactJson(pretty, ips);
        assertFalse(redacted, redacted.contains("BCA674105K2"));
        assertFalse(redacted, redacted.contains("192.168.1.44"));
        assertFalse(redacted, redacted.contains("hunter2"));
        assertFalse(redacted, redacted.contains("DESKTOP-LAB"));
        assertFalse(redacted, redacted.contains("workstation.lan"));
        assertFalse(redacted, redacted.contains("fe80::1"));

        // Must remain valid JSON!
        JSONObject obj = new JSONObject(redacted);
        assertEquals("0x0C11", obj.getJSONObject("usb").getString("pid"));
        assertEquals("(hidden)", obj.getString("credentials"));
        assertEquals("(hidden)", obj.getString("client_list"));
        assertEquals("host1", obj.getString("host"));
        assertTrue(obj.getJSONObject("usb").getString("note").contains("serial=(hidden)"));
        assertTrue(obj.getJSONObject("usb").getString("note").contains("ip1"));
        assertEquals("rtsp://[::1]:8556/ir", obj.getString("rtsp"));
        assertEquals("rtsp://[ip2]:8556/ir", obj.getString("rtsp6"));

        // Malformed JSON fallback still redacts without crashing
        String broken = "{\n  \"secret\": \"top-secret\",\n  \"note\": \"serial=XYZ999";
        String brokenOut = LogExport.redactJson(broken, ips);
        assertFalse(brokenOut, brokenOut.contains("top-secret") || brokenOut.contains("XYZ999"));
    }

    @Test
    public void logExport_pinKeyMultiSlotAndCompactAndShortHost() {
        assertTrue(LogExport.PINNED_KINDS.contains("stream_start"));
        assertTrue(LogExport.PINNED_KINDS.contains("color_fps_capped"));
        assertTrue(LogExport.PINNED_KINDS.contains("ir_jpeg_quality"));
        assertTrue(LogExport.PINNED_KINDS.contains("probe_failed"));
        assertTrue(LogExport.PINNED_KINDS.contains("network_locked"));
        assertTrue(LogExport.PINNED_KINDS.contains("mirror_offer_watchdog"));
        assertTrue(LogExport.PINNED_KINDS.contains("mirror_webview_gone"));
        assertFalse("dead stream_open removed", LogExport.PINNED_KINDS.contains("stream_open"));

        assertEquals("stream_start 8556", LogExport.pinKey("10:00:00 kind=stream_start port=8556 role=ir_l"));
        assertEquals("stream_start 8557", LogExport.pinKey("10:00:00 kind=stream_start port=8557 role=ir_r"));
        assertEquals("usb_claim 0", LogExport.pinKey("10:00:00 kind=usb_claim iface=0 ok=true"));
        assertEquals("usb_claim 2", LogExport.pinKey("10:00:00 kind=usb_claim iface=2 ok=true"));
        assertEquals("xu_found 0:3", LogExport.pinKey("10:00:00 kind=xu_found vc_iface=0 unit=3 guid=abc"));
        assertEquals("xu_found 2:4", LogExport.pinKey("10:00:00 kind=xu_found vc_iface=2 unit=4 guid=def"));
        assertEquals("xu_found 1:5", LogExport.pinKey("10:00:00 kind=xu_found vc=1 unit=5 guid=legacy"));

        String compacted = LogExport.compact(
                "06:10:01 kind=scanner_model pid=0x0C11 name=Raptor status=verified "
                        + "registry=asset:scanners.json + /data/user/0/com.crroar.bridge/files/scanners.json notes=foo");
        assertEquals("06:10:01 scanner_model pid=0x0C11 name=Raptor status=verified", compacted);

        String twoCharHost = LogExport.redact("err=ConnectException: failed to connect to pc/192.168.1.9 (port 57308)",
                new LinkedHashMap<>());
        assertFalse(twoCharHost, twoCharHost.contains(" pc/") || twoCharHost.contains("192.168.1.9"));
        assertTrue(twoCharHost, twoCharHost.contains("host1/ip1"));
    }

    @Test
    public void blog_isPiiKeyCoversDynamicStateKeysWithoutBreakingSecretKey() {
        assertTrue(BLog.isPiiKey("passphrase"));
        assertTrue(BLog.isPiiKey("ssid"));
        assertTrue(BLog.isPiiKey("p2p_ssid"));
        assertTrue(BLog.isPiiKey("bssid"));
        assertTrue(BLog.isPiiKey("serial"));
        assertTrue(BLog.isPiiKey("device_sn"));
        assertTrue(BLog.isPiiKey("SubDeviceSN"));
        assertTrue(BLog.isPiiKey("client_list"));
        assertTrue(BLog.isPiiKey("mac"));
        assertFalse(BLog.isPiiKey("passphrase_len"));
        assertFalse(BLog.isPiiKey("password_length"));
        assertFalse(BLog.isPiiKey("ScanStatus"));
        assertFalse(BLog.isPiiKey("FrameRate"));
    }

    @Test(timeout = 5000)
    public void mirrorSignal_separateRateLimitsStaleOfferSeqAndZoneMdns() throws Exception {
        MirrorSignal rateSig = new MirrorSignal("127.0.0.1", 57308, 1, null);
        // Burst of 60 trickle ICE candidates must NOT exhaust the offer bucket
        for (int i = 0; i < 60; i++) {
            assertTrue("candidate #" + i + " allowed", rateSig.allowInboundCandidate());
        }
        assertTrue("renegotiation offer still allowed after 60 candidates", rateSig.allowInboundOffer());

        // Zone suffix %wlan0 stripped in fixMdns
        Field lip = MirrorSignal.class.getDeclaredField("localIp");
        lip.setAccessible(true);
        lip.set(rateSig, "fe80::1234%wlan0");
        assertEquals("a=candidate:1 1 udp 1 fe80::1234 9999 typ host",
                rateSig.fixMdns("a=candidate:1 1 udp 1 12345678-abcd-ef01.local 9999 typ host"));

        // Loopback test: stale offerSeq answer is dropped; matching offerSeq answer is delivered
        final AtomicReference<String> receivedAnswerSdp = new AtomicReference<>();
        final AtomicInteger answerCount = new AtomicInteger();
        final CountDownLatch offer2Seen = new CountDownLatch(1);
        final CountDownLatch answerSeen = new CountDownLatch(1);
        final AtomicReference<MirrorSignal> curRef = new AtomicReference<>();

        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread pc = new Thread(() -> {
                try (Socket c = srv.accept()) {
                    DataInputStream in = new DataInputStream(c.getInputStream());
                    OutputStream out = c.getOutputStream();
                    readFramed(in); // connect
                    String o1 = new JSONObject().put("type", "offer")
                            .put("data", new JSONObject().put("sdp", "v=0\r\ns=offer1\r\n")).toString();
                    String o2 = new JSONObject().put("type", "offer")
                            .put("data", new JSONObject().put("sdp", "v=0\r\ns=offer2\r\n")).toString();
                    writeFramed(out, o1);
                    writeFramed(out, o2);
                    JSONObject ans = new JSONObject(readFramed(in));
                    if ("answer".equals(ans.optString("type"))) {
                        answerCount.incrementAndGet();
                        receivedAnswerSdp.set(ans.getJSONObject("data").getString("sdp"));
                        answerSeen.countDown();
                    }
                } catch (Exception ignored) { }
            }, "fake-pc-seq");
            pc.start();

            final long[] seqs = new long[2];
            MirrorSignal.Listener listener = new MirrorSignal.Listener() {
                @Override public boolean isCurrent(MirrorSignal sig) { return curRef.get() == sig; }
                @Override public boolean isRpcReady() { return false; }
                @Override public void onStatus(MirrorSignal sig, String title, String sub) { }
                @Override public void onConnected(MirrorSignal sig, Runnable timeout) { }
                @Override public void onCancelHandshakeTimeout(Runnable timeout) { }
                @Override public void onOfferSeen(MirrorSignal sig, String hp) { }
                @Override public void onOffer(MirrorSignal sig, String sdp, long offerSeq) {
                    if (sdp.contains("offer1")) seqs[0] = offerSeq;
                    if (sdp.contains("offer2")) { seqs[1] = offerSeq; offer2Seen.countDown(); }
                }
                @Override public void onOfferWatchdogResetPc(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) { }
                @Override public void onOfferWatchdogRecreateWebView(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs) { }
                @Override public void onOfferWatchdogAbort(MirrorSignal sig, long elapsedMs) { }
                @Override public void onCandidate(MirrorSignal sig, String cand, String mid, int idx) { }
                @Override public void onEnded(MirrorSignal sig, boolean e, boolean pcC, boolean pd, boolean wd,
                                              boolean cl, boolean ab, String t, String s) { }
            };

            MirrorSignal sig = new MirrorSignal("127.0.0.1", port, 1, listener);
            curRef.set(sig);
            Thread t = new Thread(sig, "test-seq-sig");
            t.start();
            try {
                assertTrue("both offers observed", offer2Seen.await(3, TimeUnit.SECONDS));
                assertTrue("offerSeq increments", seqs[1] > seqs[0] && seqs[0] == 1L);
                // Answer for stale offer #1 must NOT be sent
                sig.answer("v=0\r\ns=stale-answer\r\n", seqs[0]);
                // Answer for current offer #2 MUST be sent
                sig.answer("v=0\r\ns=fresh-answer\r\n", seqs[1]);
                assertTrue("fresh answer received by PC", answerSeen.await(3, TimeUnit.SECONDS));
                assertEquals(1, answerCount.get());
                assertEquals("v=0\r\ns=fresh-answer\r\n", receivedAnswerSdp.get());
            } finally {
                sig.abort(false);
                t.join(1000);
            }
        }
    }

    @Test
    public void scanSetup_projectionsRespectUiStateAndOptions() throws Exception {
        JSONObject locked = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        locked.getJSONObject("Projection").put("UIState", ScanSetup.UI_LOCKED).put("Value", ScanSetup.PROJ_BLUE_LASER);
        ScanSetup sLocked = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, locked, null);
        assertEquals(Collections.singletonList(ScanSetup.PROJ_BLUE_LASER), sLocked.projections());

        JSONObject hidden = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        hidden.getJSONObject("Projection").put("UIState", ScanSetup.UI_HIDDEN).put("Value", ScanSetup.PROJ_BLUE_LASER);
        ScanSetup sHidden = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, hidden, null);
        assertTrue("hidden projection returns empty list", sHidden.projections().isEmpty());

        JSONObject onlyBlue = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        onlyBlue.getJSONObject("Projection").put("UIState", ScanSetup.UI_EDITABLE)
                .put("Options", new JSONArray("[1]"));
        ScanSetup sOnlyBlue = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, onlyBlue, null);
        assertEquals("disallowed Infrared must not be re-appended",
                Collections.singletonList(ScanSetup.PROJ_BLUE_LASER), sOnlyBlue.projections());
    }

    @Test
    public void networkMonitor_rejectsNativeIpv6NonLoopbackPeers() throws Exception {
        NetworkMonitor nm = new NetworkMonitor(null, null);
        final InetAddress v6LinkLocal = InetAddress.getByName("fe80::1");
        final InetAddress v6Global = InetAddress.getByName("2001:db8::42");
        final InetAddress v6Loopback = InetAddress.getByName("::1");

        Socket sLinkLocal = fakeSocket(v6LinkLocal, InetAddress.getByName("192.168.1.10"));
        Socket sGlobal = fakeSocket(v6Global, InetAddress.getByName("192.168.1.10"));
        Socket sLo = fakeSocket(v6Loopback, v6Loopback);
        Socket sLan = fakeSocket(InetAddress.getByName("192.168.1.50"), InetAddress.getByName("192.168.1.10"));

        for (String pol : Arrays.asList("wifi", "eth", "p2p", "all", "local")) {
            assertFalse("link-local IPv6 rejected on " + pol,
                    nm.acceptsPeer(sLinkLocal, "test", pol));
            assertFalse("global IPv6 rejected on " + pol,
                    nm.acceptsPeer(sGlobal, "test", pol));
        }
        assertTrue("::1 loopback allowed on local", nm.acceptsPeer(sLo, "test", "local"));
        assertTrue("::1 loopback allowed on wifi", nm.acceptsPeer(sLo, "test", "wifi"));
        assertFalse("LAN IPv4 rejected on local", nm.acceptsPeer(sLan, "test", "local"));
    }

    @Test
    public void uvcCapture_zlpTerminatesPendingFrameCleanly() throws Exception {
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 62;
        p.height = 1; // 62 bytes
        p.fps = 30;
        UvcCapture cap = new UvcCapture(null, new UsbDesc.Vs(), p, 4, false);
        // Split bulk payload: maxPayload (128) > xferSize (64) == chunk (64), so a full 64 B packet leaves payloadBytes=64.
        cap.maxPayload = 128;
        cap.xferSize = 64;
        cap.chunk = 64;
        cap.frameCap = 128;
        // Pre-populate free frame pool just as start() does so obtain() does not recycle filled frames
        for (int i = 0; i < 4; i++) cap.release(new UvcCapture.Frame(128));

        Field payloadBytes = UvcCapture.class.getDeclaredField("payloadBytes");
        payloadBytes.setAccessible(true);

        // 1. Split payload WITH EOF bit: full 64 B packet leaves payload open, ZLP triggers decodeEnd() and emits frame immediately
        byte[] eofPkt = new byte[64];
        eofPkt[0] = 2;
        eofPkt[1] = (byte) (0x80 | 0x02); // EOH, fid=0, EOF
        for (int i = 0; i < 62; i++) eofPkt[2 + i] = (byte) (i + 1);
        cap.feed(ByteBuffer.wrap(eofPkt), eofPkt.length);
        assertEquals("split EOF payload must still be open before ZLP", 64, payloadBytes.getInt(cap));
        assertNull("frame must not emit before ZLP ends the split payload", cap.take(0));

        cap.feed(ByteBuffer.allocate(0), 0);
        assertEquals("ZLP must close pending EOF payload", 0, payloadBytes.getInt(cap));
        UvcCapture.Frame f0 = cap.take(0);
        assertNotNull("EOF frame emitted immediately on ZLP", f0);
        assertEquals(62, f0.len);
        cap.release(f0);

        // 2. Split payload WITHOUT EOF bit: ZLP closes payload header state, next flipped-FID packet emits the frame
        byte[] pkt = new byte[64];
        pkt[0] = 2;
        pkt[1] = (byte) (0x80 | 0x01); // EOH, fid=1, NO EOF
        for (int i = 0; i < 62; i++) pkt[2 + i] = (byte) (i + 10);
        cap.feed(ByteBuffer.wrap(pkt), pkt.length);
        assertEquals("split payload must still be open before ZLP", 64, payloadBytes.getInt(cap));

        cap.feed(ByteBuffer.allocate(0), 0);
        assertEquals("ZLP must close pending payload", 0, payloadBytes.getInt(cap));

        byte[] pkt2 = new byte[64];
        pkt2[0] = 2;
        pkt2[1] = (byte) (0x80 | 0x02); // EOH, fid=0, EOF
        cap.feed(ByteBuffer.wrap(pkt2), pkt2.length);

        UvcCapture.Frame f1 = cap.take(0);
        assertNotNull("first frame emitted cleanly across ZLP", f1);
        assertEquals(62, f1.len);
        cap.release(f1);
    }

    @Test
    public void mainActivity_scannerLineNeverFormatsNullState() {
        Dash.Snap s = new Dash.Snap();
        s.scanner = false;
        s.scannerState = null;
        String line = MainActivity.scannerLine(s, true);
        assertEquals("Starting…", line);
        assertFalse(line.contains("null"));
    }

    @Test
    public void hardeningSourceInvariantsForCleanroomFixes() throws Exception {
        String html = new String(Files.readAllBytes(new File("assets/mirror.html").toPath()), StandardCharsets.UTF_8);
        assertTrue("mirror.html cleans up ended tracks", html.contains("t.onended"));
        assertTrue("mirror.html clears heartbeat on init failure", html.contains("clearInterval(hb); hb = null; status('error'"));
        assertTrue("mirror.html threads offerSeq", html.contains("queuedOfferSeq"));
        assertTrue("mirror.html drains buffered candidates", html.contains("drainPendingCands"));
        assertTrue("mirror.html maps numeric exposure/laser/modify keys",
                html.contains("109: 'IrExpValue'") && html.contains("142: 'IrLaserVisible'")
                        && html.contains("135: 'ScanParamsModifyRange'"));
        assertTrue("mirrorClose resets sliderDragging and zoom view",
                html.contains("sliderDragging = false") && html.contains("resetView()"));

        String compat = new String(Files.readAllBytes(
                new File("src/com/crroar/bridge/CompatDialogs.java").toPath()), StandardCharsets.UTF_8);
        assertTrue("CompatDialogs chains dismiss listener via trackDialog",
                compat.contains("host.trackDialog(d, () -> {"));

        String manifest = new String(Files.readAllBytes(new File("AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue("AndroidManifest handles keyboard config change",
                manifest.contains("keyboard|keyboardHidden"));

        String svc = new String(Files.readAllBytes(
                new File("src/com/crroar/bridge/BridgeService.java").toPath()), StandardCharsets.UTF_8);
        assertTrue("BridgeService notification reuses single MainActivity",
                svc.contains("FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP"));
    }

    private static Socket fakeSocket(InetAddress remote, InetAddress local) {
        return new Socket() {
            @Override public InetAddress getInetAddress() { return remote; }
            @Override public InetAddress getLocalAddress() { return local; }
        };
    }

    private static void writeFramed(OutputStream out, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        byte[] f = new byte[4 + b.length];
        Hp.putU32(f, 0, b.length);
        System.arraycopy(b, 0, f, 4, b.length);
        out.write(f);
        out.flush();
    }

    private static String readFramed(DataInputStream in) throws IOException {
        byte[] lenb = new byte[4];
        in.readFully(lenb);
        int n = Hp.u32(lenb, 0);
        byte[] body = new byte[n];
        in.readFully(body);
        return new String(body, StandardCharsets.UTF_8);
    }
}
