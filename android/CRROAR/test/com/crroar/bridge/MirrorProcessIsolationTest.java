package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Unit & architectural isolation tests for the {@code :mirror} multi-process split:
 * IPC codecs ({@link MirrorIpc}), main-process client state & crash resilience ({@link MirrorClient}),
 * dual-process JSONL log export/merge ({@link BLog} + {@link LogExport}), manifest declarations,
 * and static enforcement that the main bridge process never loads {@code android.webkit.WebView}
 * or {@link MirrorSession}.
 */
public class MirrorProcessIsolationTest {

    @Before
    public void setUp() {
        MirrorClient.resetForTest();
        MirrorService.setLatestBridgeSnapForTest(null);
        SessionStats.reset();
    }

    @After
    public void tearDown() {
        MirrorClient.resetForTest();
        MirrorService.setLatestBridgeSnapForTest(null);
    }

    @Test
    public void bridgeSnapRoundTripPreservesAllHudAndLinkFields() {
        Dash.Snap dash = new Dash.Snap();
        dash.running = true;
        dash.hero = Dash.STREAMING;
        dash.heroText = "Streaming to 192.168.1.42 via Lab5G";
        dash.totalMbps = 312.5f;
        dash.totalBytes = 4_820_000_000L;
        dash.irRecoverMs = 7500L;
        dash.linkScore = 4;
        dash.linkWord = "Excellent";
        dash.linkDropsPerSec = 0.1;
        dash.scanner = true;
        dash.scannerModel = "Creality CR-Scan Raptor Pro Max";
        dash.scannerFw = "1.5.9";
        dash.scannerState = "Ready";
        dash.usbSuper = true;
        dash.advertise = "wifi";
        dash.staConnected = true;
        dash.lanIp = "192.168.1.15";
        dash.staFreq = 5180;
        dash.staRssi = -54;
        dash.staLink = 866;
        dash.staBars = 4;
        dash.staTx = 1200;
        dash.staRx = 960;
        dash.staStd = 6;
        dash.p2pFreq = 5745;
        dash.p2pClients = 1;
        dash.powered = false;
        dash.externalPower = true;
        dash.battery = 87;
        dash.brownOut = false;
        dash.thermal = 2;
        for (int i = 0; i < 3; i++) {
            dash.streams[i] = new Dash.Stream();
            dash.streams[i].active = true;
            dash.streams[i].fpsSent = i < 2 ? 39.8f : 15.0f;
            dash.streams[i].fpsReq = i < 2 ? 40 : 15;
            dash.streams[i].k = i == 0 ? 2 : 1;
        }

        MirrorIpc.BridgeSnap orig = new MirrorIpc.BridgeSnap();
        orig.bridgeRunning = true;
        orig.dash = dash;
        orig.activePeer = "192.168.1.42";
        orig.recentBroadcastHost = "192.168.1.42";
        orig.bridgePeer = "192.168.1.42";
        orig.sessionStatsSummary = "Uptime 5m 12s · Sent 4.82 GB";
        orig.autoMirror = false;
        orig.autoMirrorUi = true;
        orig.autoMirrorPort = 57399;
        orig.showWhenLocked = true;
        orig.timestampMs = 1_760_000_000_000L;

        MirrorIpc.BridgeSnap dec = MirrorIpc.BridgeSnap.fromJson(orig.toJson());
        assertTrue(dec.bridgeRunning);
        assertEquals("192.168.1.42", dec.activePeer);
        assertEquals("192.168.1.42", dec.recentBroadcastHost);
        assertEquals("192.168.1.42", dec.bridgePeer);
        assertEquals("Uptime 5m 12s · Sent 4.82 GB", dec.sessionStatsSummary);
        assertFalse(dec.autoMirror);
        assertTrue(dec.autoMirrorUi);
        assertEquals(57399, dec.autoMirrorPort);
        assertTrue(dec.showWhenLocked);
        assertNotNull(dec.dash);

        assertEquals(Dash.STREAMING, dec.dash.hero);
        assertEquals("Streaming to 192.168.1.42 via Lab5G", dec.dash.heroText);
        assertEquals(312.5f, dec.dash.totalMbps, 0.01f);
        assertEquals(4_820_000_000L, dec.dash.totalBytes);
        assertEquals(7500L, dec.dash.irRecoverMs);
        assertEquals(4, dec.dash.linkScore);
        assertEquals("Excellent", dec.dash.linkWord);
        assertEquals(0.1, dec.dash.linkDropsPerSec, 0.001);
        assertTrue(dec.dash.scanner);
        assertEquals("Creality CR-Scan Raptor Pro Max", dec.dash.scannerModel);
        assertEquals("1.5.9", dec.dash.scannerFw);
        assertTrue(dec.dash.usbSuper);
        assertTrue(dec.dash.wifiUsable());
        assertTrue(dec.dash.externalPower);
        assertEquals(87, dec.dash.battery);
        assertEquals(2, dec.dash.thermal);

        assertEquals(39.8f, dec.dash.streams[0].fpsSent, 0.05f);
        assertEquals(40, dec.dash.streams[0].fpsReq);
        assertEquals(2, dec.dash.streams[0].k);
        assertEquals(MirrorBridgePanel.CHIP_AMBER, MirrorBridgePanel.chipColor(dec.dash.streams[0]));
        assertEquals(MirrorBridgePanel.CHIP_GREEN, MirrorBridgePanel.chipColor(dec.dash.streams[1]));
        assertEquals(MirrorBridgePanel.CHIP_GREEN, MirrorBridgePanel.chipColor(dec.dash.streams[2]));

        List<String[]> link = Dash.linkStats(dec.dash, dec.dash.advertise);
        assertEquals(3, link.size());
        assertEquals("-54 dBm", link.get(0)[1]);
        assertEquals("↑1200 ↓960 Mbit/s", link.get(1)[1]);
        assertTrue(link.get(2)[1].contains("Wi-Fi 6"));
    }

    @Test
    public void mirrorStatusSnapRoundTripAndSessionStatsDeltaFolding() {
        MirrorIpc.MirrorStatusSnap orig = new MirrorIpc.MirrorStatusSnap();
        orig.pid = 4242;
        orig.active = true;
        orig.uiVisible = true;
        orig.decoding = true;
        orig.requestedFps = 30;
        orig.kbps = 4150;
        orig.adapt = true;
        orig.fpsSetting = 30;
        orig.resSetting = 75;
        orig.aspect = MirrorQuality.ASPECT_16_9;
        orig.previews = MirrorQuality.PREVIEWS_LOW;
        orig.activeProjection = ScanSetup.PROJ_BLUE_LASER;
        orig.targetHost = "192.168.1.42";
        orig.connectCount = 2;

        MirrorIpc.MirrorStatusSnap dec = MirrorIpc.MirrorStatusSnap.fromJson(orig.toJson());
        assertEquals(4242, dec.pid);
        assertTrue(dec.active);
        assertTrue(dec.isBusy());
        assertEquals(30, dec.requestedFps);
        assertEquals(4150, dec.kbps);
        assertEquals(75, dec.resSetting);
        assertEquals(MirrorQuality.PREVIEWS_LOW, dec.previews);
        assertEquals(ScanSetup.PROJ_BLUE_LASER, dec.activeProjection);
        assertEquals("192.168.1.42", dec.targetHost);
        assertEquals(2, dec.connectCount);

        // First status push folds 2 connects into SessionStats
        assertFalse(MirrorClient.applyRemoteStatus(dec, 1000L));
        assertEquals(2, SessionStats.cur.mirrorConnects.get());

        // Duplicate status snapshot with same pid/count must NOT double count
        assertFalse(MirrorClient.applyRemoteStatus(dec, 2000L));
        assertEquals(2, SessionStats.cur.mirrorConnects.get());

        // Increment within same :mirror process folds delta (+1)
        dec.connectCount = 3;
        assertFalse(MirrorClient.applyRemoteStatus(dec, 3000L));
        assertEquals(3, SessionStats.cur.mirrorConnects.get());

        // Simulated :mirror process kill resets status cleanly without touching SessionStats
        assertTrue("Process died while Mirror was active", MirrorClient.resetOnProcessDied());
        assertFalse(MirrorClient.statusSnap().active);
        assertFalse(MirrorClient.statusSnap().isBusy());
        assertEquals(3, SessionStats.cur.mirrorConnects.get());

        // Respawned :mirror with a new PID starts connectCount from 1 -> folds +1 cleanly
        MirrorIpc.MirrorStatusSnap respawned = new MirrorIpc.MirrorStatusSnap();
        respawned.pid = 5151;
        respawned.active = true;
        respawned.connectCount = 1;
        assertFalse(MirrorClient.applyRemoteStatus(respawned, 5000L));
        assertEquals(4, SessionStats.cur.mirrorConnects.get());
    }

    @Test
    public void mirrorClientSuppressionRearmActivePeerAndWifiLossFiltering() {
        // Active control peer mismatch must be rejected in main process without spawning :mirror
        assertFalse(MirrorClient.shouldAcceptBroadcast(10_000L, true, true, false, "192.168.1.99", "192.168.1.42"));
        // Auto disabled rejected
        assertFalse(MirrorClient.shouldAcceptBroadcast(11_000L, false, true, false, "192.168.1.42", "192.168.1.42"));
        // Dashboard idle watch rejected unless autoUiOn
        assertFalse(MirrorClient.shouldAcceptBroadcast(12_000L, true, false, false, "192.168.1.42", null));
        // Valid bridge broadcast accepted
        assertTrue(MirrorClient.shouldAcceptBroadcast(13_000L, true, true, false, "192.168.1.42", "192.168.1.42"));
        // Immediate repeat throttled within 3 s
        assertFalse(MirrorClient.shouldAcceptBroadcast(14_000L, true, true, false, "192.168.1.42", "192.168.1.42"));

        // Explicit user close sets suppressed -> blocks continuous 1 s broadcasts even after :mirror unbinds
        MirrorIpc.MirrorStatusSnap closed = new MirrorIpc.MirrorStatusSnap();
        closed.pid = 4242;
        closed.suppressed = true;
        closed.userClosed = true;
        assertTrue(MirrorClient.applyRemoteStatus(closed, 20_000L));
        assertFalse(MirrorClient.shouldAcceptBroadcast(21_000L, true, true, false, "192.168.1.42", "192.168.1.42"));
        assertFalse(MirrorClient.shouldAcceptBroadcast(22_000L, true, true, false, "192.168.1.42", "192.168.1.42"));

        // After a >4 s silence gap (PC closed and reopened "Mobile connection"), auto-connect re-arms!
        assertTrue(MirrorClient.shouldAcceptBroadcast(27_000L, true, true, false, "192.168.1.42", "192.168.1.42"));

        // Wi-Fi loss filtering against targetHost
        MirrorIpc.MirrorStatusSnap activeEth = new MirrorIpc.MirrorStatusSnap();
        activeEth.active = true;
        activeEth.targetHost = "10.0.0.5";
        assertFalse("Unaffected interface peer must not be aborted",
                MirrorClient.shouldForwardWifiLost(activeEth, ip -> ip.startsWith("192.168.")));
        assertTrue("Matching Wi-Fi peer must be aborted",
                MirrorClient.shouldForwardWifiLost(activeEth, ip -> ip.startsWith("10.0.")));
    }

    @Test
    public void dualProcessLogsRotateIndependentlyMergeChronologicallyAndArchiveRedacted() throws Exception {
        assertEquals("bridge.1.jsonl", BLog.rotatedFileNameFor("bridge.jsonl"));
        assertEquals("mirror.1.jsonl", BLog.rotatedFileNameFor("mirror.jsonl"));

        File dir = Files.createTempDirectory("crroar-dual-log").toFile();
        try {
            Files.write(new File(dir, "bridge.1.jsonl").toPath(),
                    ("{\"t\":1700000001.000,\"kind\":\"bridge_started\",\"ip\":\"192.168.1.10\"}\n").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dir, "bridge.jsonl").toPath(),
                    ("{\"t\":1700000003.000,\"kind\":\"stream_start\",\"port\":8556,\"peer\":\"192.168.1.42\"}\n"
                            + "{\"t\":1700000005.000,\"kind\":\"uvc_stats\",\"fps\":39.9}\n").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dir, "mirror.1.jsonl").toPath(),
                    ("{\"t\":1700000002.000,\"kind\":\"mirror_process_init\",\"pid\":9001}\n").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dir, "mirror.jsonl").toPath(),
                    ("{\"t\":1700000004.000,\"kind\":\"mirror_webview_gone\",\"did_crash\":true,\"host\":\"192.168.1.42\"}\n").getBytes(StandardCharsets.UTF_8));

            Map<String, String> ips = new HashMap<>();
            List<String> recent = LogExport.recentFromFiles(dir, 64 * 1024, ips);
            assertEquals(5, recent.size());
            assertTrue(recent.get(0).contains("kind=bridge_started"));
            assertTrue(recent.get(1).contains("kind=mirror_process_init"));
            assertTrue(recent.get(2).contains("kind=stream_start"));
            assertTrue(recent.get(3).contains("kind=mirror_webview_gone"));
            assertTrue(recent.get(4).contains("kind=uvc_stats"));
            for (String line : recent) {
                assertFalse("Raw LAN IP must be redacted in merged recent lines: " + line, line.contains("192.168.1."));
            }

            // Pinned mirror_webview_gone from mirror.jsonl survives into mergePinned!
            List<String> pinned = LogExport.mergePinned(recent, java.util.Collections.emptyList());
            boolean hasMirrorGone = false;
            for (String p : pinned) if (p.contains("kind=mirror_webview_gone")) hasMirrorGone = true;
            assertTrue("mirror_webview_gone from mirror.jsonl must be pinned", hasMirrorGone);

            // Zip export contains all four redacted log files + summary.txt
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            LogExport.writeZip(bos, dir, pinned, recent, "CR-ROAR 0.8.0", null, ips);
            Map<String, String> entries = new HashMap<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    ByteArrayOutputStream content = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = zis.read(buf)) > 0) content.write(buf, 0, n);
                    entries.put(ze.getName(), content.toString("UTF-8"));
                }
            }
            assertTrue(entries.containsKey("summary.txt"));
            assertTrue(entries.containsKey("bridge.1.jsonl"));
            assertTrue(entries.containsKey("bridge.jsonl"));
            assertTrue(entries.containsKey("mirror.1.jsonl"));
            assertTrue(entries.containsKey("mirror.jsonl"));
            assertFalse(entries.get("mirror.jsonl").contains("192.168.1.42"));
            assertTrue(entries.get("mirror.jsonl").contains("mirror_webview_gone"));
            assertTrue(entries.get("summary.txt").contains("mirror.1.jsonl / mirror.jsonl"));
        } finally {
            File[] fs = dir.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            dir.delete();
        }
    }

    @Test
    public void mainProcessClassesNeverLoadWebViewOrMirrorSession() throws Exception {
        String[] mainProcessSources = {
                "BridgeService.java",
                "Bridge.java",
                "MainActivity.java",
                "DashboardHeader.java",
                "NetworkMonitor.java",
                "MirrorWatch.java",
                "ScannerDiagnostics.java",
                "MirrorClient.java",
                "MirrorIpc.java"
        };
        for (String name : mainProcessSources) {
            String src = new String(Files.readAllBytes(new File("src/com/crroar/bridge/" + name).toPath()), StandardCharsets.UTF_8);
            assertFalse(name + " must NEVER import android.webkit.*", src.contains("import android.webkit."));
            assertFalse(name + " must NEVER construct or reference WebView", src.contains("new WebView("));
            assertFalse(name + " must NEVER call MirrorSession.get(", src.contains("MirrorSession.get("));
            assertFalse(name + " must NEVER call MirrorSession.peek(", src.contains("MirrorSession.peek("));
        }
    }

    @Test
    public void manifestIsolatesMirrorActivityAndMirrorServiceIntoMirrorProcess() throws Exception {
        String xml = new String(Files.readAllBytes(new File("AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
        int actIdx = xml.indexOf("android:name=\".MirrorActivity\"");
        assertTrue("MirrorActivity missing from AndroidManifest.xml", actIdx > 0);
        int actEnd = xml.indexOf("/>", actIdx);
        String actTag = xml.substring(actIdx, actEnd);
        assertTrue("MirrorActivity must run in android:process=\":mirror\"",
                actTag.contains("android:process=\":mirror\""));
        assertTrue("MirrorActivity must not be exported",
                actTag.contains("android:exported=\"false\""));

        int svcIdx = xml.indexOf("android:name=\".MirrorService\"");
        assertTrue("MirrorService missing from AndroidManifest.xml", svcIdx > 0);
        int svcEnd = xml.indexOf("/>", svcIdx);
        String svcTag = xml.substring(svcIdx, svcEnd);
        assertTrue("MirrorService must run in android:process=\":mirror\"",
                svcTag.contains("android:process=\":mirror\""));
        assertTrue("MirrorService must not be exported",
                svcTag.contains("android:exported=\"false\""));

        int brIdx = xml.indexOf("android:name=\".BridgeService\"");
        assertTrue("BridgeService missing from AndroidManifest.xml", brIdx > 0);
        int brEnd = xml.indexOf("/>", brIdx);
        String brTag = xml.substring(brIdx, brEnd);
        assertFalse("BridgeService must remain in the main process, not :mirror",
                brTag.contains("android:process=\":mirror\""));
    }

    @Test
    public void mirrorProtocolActiveProjectionAndCacheModeSync() throws Exception {
        JSONObject ps = new JSONObject().put("Projection", new JSONObject().put("Value", ScanSetup.PROJ_BLUE_LASER));
        assertEquals(ScanSetup.PROJ_BLUE_LASER, MirrorProtocol.activeProjection(ps, new JSONObject()));
        JSONObject keys = new JSONObject().put("AppliedScanParams",
                new JSONObject().put(String.valueOf(ScanSetup.K_PROJECTION), ScanSetup.PROJ_INFRARED));
        assertEquals(ScanSetup.PROJ_INFRARED, MirrorProtocol.activeProjection(null, keys));
        assertEquals(-1, MirrorProtocol.activeProjection(null, null));
    }

    @Test
    public void fallbackRebindGuardAndFallbackDeathCleanup() {
        // Never rebind BridgeService fallback during onDestroy or user-initiated close
        assertTrue(MirrorService.shouldRebindFallbackOnClientLost(false, false, true));
        assertFalse(MirrorService.shouldRebindFallbackOnClientLost(true, false, true));
        assertFalse(MirrorService.shouldRebindFallbackOnClientLost(false, true, true));
        assertFalse(MirrorService.shouldRebindFallbackOnClientLost(false, false, false));

        // onDestroy must NOT tear down the ApplicationContext fallback channel while a live visible MirrorActivity owns it
        assertFalse(MirrorService.shouldReleaseFallbackOnDestroy(false, true));
        assertTrue(MirrorService.shouldReleaseFallbackOnDestroy(true, true));
        assertTrue(MirrorService.shouldReleaseFallbackOnDestroy(false, false));

        // Manual / saved-host session (lastBroadcastMs == 0) that exhausts retries MUST re-arm on first fresh broadcast
        MirrorClient.resetForTest();
        MirrorIpc.MirrorStatusSnap exhausted = new MirrorIpc.MirrorStatusSnap();
        exhausted.pid = 7777;
        exhausted.suppressed = true;
        exhausted.userClosed = false;
        assertFalse(MirrorClient.applyRemoteStatus(exhausted, 50_000L));
        assertTrue("Fresh Mobile connection broadcast after manual-session retry exhaustion must re-arm immediately",
                MirrorClient.shouldAcceptBroadcast(51_000L, true, true, false, "192.168.1.20", "192.168.1.20"));
        MirrorClient.resetForTest();

        // BridgeRank.hold() must clear held flag if bindService returns false or throws so a later hold() retries
        final int[] attempts = {0};
        android.content.Context failingCtx = new android.content.ContextWrapper(null) {
            @Override public boolean bindService(android.content.Intent i, android.content.ServiceConnection c, int f) {
                attempts[0]++;
                if (attempts[0] == 1) return false;
                if (attempts[0] == 2) throw new SecurityException("blocked");
                return true;
            }
            @Override public void unbindService(android.content.ServiceConnection c) { }
        };
        MirrorService.BridgeRank rank = new MirrorService.BridgeRank(failingCtx);
        rank.hold();
        rank.hold();
        rank.hold();
        assertEquals("Failed/throwing hold() calls must not permanently latch held=true", 3, attempts[0]);
        rank.release();

        // Fallback-only death while idle must still clean up and release waiting log-flush latches
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        android.os.Messenger dummyFallback = new android.os.Messenger((android.os.Handler) null);
        MirrorClient.setBindingStateForTest(false, dummyFallback);
        MirrorClient.registerFlushLatchForTest(99, latch);
        MirrorClient.onFallbackMirrorDied();
        assertEquals("Fallback death must release waiting flush latch even when status is idle", 0, latch.getCount());
        assertFalse(MirrorClient.hasFallbackMessengerForTest());

        // When main process holds its own active bindRequested, fallback death must NOT disturb it or flush latches
        java.util.concurrent.CountDownLatch liveLatch = new java.util.concurrent.CountDownLatch(1);
        MirrorClient.setBindingStateForTest(true, dummyFallback);
        MirrorClient.registerFlushLatchForTest(100, liveLatch);
        MirrorClient.onFallbackMirrorDied();
        assertEquals("Active MirrorClient binding must not be disturbed by stale fallback death", 1, liveLatch.getCount());
        assertFalse(MirrorClient.hasFallbackMessengerForTest());
    }
}
