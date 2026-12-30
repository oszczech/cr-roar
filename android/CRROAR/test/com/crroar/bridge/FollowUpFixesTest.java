package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Faults that came in with v0.7.0, and the CR-BYOB to CR-ROAR rename. */
public class FollowUpFixesTest {
    /** Real scan.paramsSync from Creality Scan 4.3.5 with a Raptor Pro Max while previewing (ScanStatus 2), Infrared. */
    private static final String SYNC_PREVIEW = "{\"Projection\":{\"UIState\":2,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"FuseMode\":{\"UIState\":2,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"PlaneRemove\":{\"UIState\":1,\"ValueType\":0,\"Value\":true,\"Options\":[0,1]},"
            + "\"ScanMode\":{\"UIState\":2,\"ValueType\":1,\"Value\":3,\"Options\":[]}}";

    @Test
    public void previewStillOffersBothScanModes() throws Exception {
        Map<Integer, JSONObject> byProj = new HashMap<>();
        byProj.put(ScanSetup.PROJ_BLUE_LASER, new JSONObject(ScanSetupTest.SYNC_BLUE_LASER));
        ScanSetup s = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, new JSONObject(SYNC_PREVIEW), byProj, true);
        assertEquals(List.of(ScanSetup.PROJ_INFRARED, ScanSetup.PROJ_BLUE_LASER), s.projections());
        assertEquals("opens on the running mode", ScanSetup.PROJ_INFRARED, s.projection);
        s.setProjection(ScanSetup.PROJ_BLUE_LASER);
        assertEquals(ScanSetup.PROJ_BLUE_LASER, s.projection);
        assertTrue(s.valid());
        assertEquals(ScanSetup.PROJ_BLUE_LASER, s.params().getJSONObject("DicDatas").getInt(String.valueOf(ScanSetup.K_PROJECTION)));
    }

    @Test
    public void newScanStillFollowsTheLock() throws Exception {
        ScanSetup s = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, new JSONObject(SYNC_PREVIEW), null, false);
        assertEquals(Collections.singletonList(ScanSetup.PROJ_INFRARED), s.projections());
    }

    @Test
    public void mirrorPageRestartsSlowDown() {
        assertEquals(500, MirrorWebHost.recoveryDelayMs(1, false));
        assertEquals(2000, MirrorWebHost.recoveryDelayMs(2, false));
        assertEquals(4000, MirrorWebHost.recoveryDelayMs(3, false));
        assertEquals(1000, MirrorWebHost.recoveryDelayMs(1, true));
        assertEquals(6000, MirrorWebHost.recoveryDelayMs(9, true));
    }

    @Test
    public void reconnectKeepsTheReason() {
        assertEquals("Attempt 1 in 2 s · init failed, ErrorCode 1", MirrorEnd.withReason("Attempt 1 in 2 s", "init failed, ErrorCode 1"));
        assertEquals("Attempt 1 in 2 s", MirrorEnd.withReason("Attempt 1 in 2 s", null));
        assertEquals("why", MirrorEnd.withReason(null, "why"));
        assertNull(MirrorEnd.withReason(null, null));
    }

    @Test
    public void broadcastsDontBypassTheRetryLimitAfterARefusal() {
        MirrorEnd e = new MirrorEnd(null);
        // Pending scheduled reconnect MUST block broadcasts even when reason == null so backoff & 12-try cap hold
        assertEquals(Long.MAX_VALUE, e.autoGapMs(true));
        assertEquals(3000, e.autoGapMs(false));
        assertTrue(e.throttleBroadcast(true, 100_000L, 0L));
        assertFalse(e.throttleBroadcast(false, 100_000L, 0L));
        assertTrue(e.throttleBroadcast(false, 102_000L, 100_000L));
        assertFalse(e.throttleBroadcast(false, 103_000L, 100_000L));

        e.reason = "init failed, ErrorCode 1 (another phone is already connected)";
        assertEquals(Long.MAX_VALUE, e.autoGapMs(true));
        assertEquals(30_000, e.autoGapMs(false));
        assertTrue(e.throttleBroadcast(false, 120_000L, 100_000L));
        assertFalse(e.throttleBroadcast(false, 130_000L, 100_000L));
        assertEquals(2000L, MirrorEnd.reconnectDelayMs(0));
        assertEquals(15000L, MirrorEnd.reconnectDelayMs(99));
        assertEquals("Session closed", MirrorEnd.statusTitle("closed"));
    }

    @Test
    public void previewSyncDoesNotPoisonInfraredModesFusesOrHiddenProjection() throws Exception {
        JSONObject previewSync = new JSONObject(SYNC_PREVIEW);
        assertTrue("PlaneRemove is editable in preview", ScanSetup.hasEditableParam(previewSync));
        assertFalse("preview sync must NOT be cached as editable mode sync", ScanSetup.isCacheableModeSync(previewSync));
        assertTrue("Blue Laser New Scan sync IS cacheable", ScanSetup.isCacheableModeSync(new JSONObject(ScanSetupTest.SYNC_BLUE_LASER)));

        // In Infrared preview, modes() and fuses() must remain multi-choice rather than collapsing to singletons
        ScanSetup previewSetup = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, previewSync, null, true);
        assertEquals(ScanSetup.PROJ_INFRARED, previewSetup.projection);
        assertTrue("Infrared preview exposes multiple Object/Size modes: " + previewSetup.modes(), previewSetup.modes().size() >= 2);
        assertTrue("Infrared preview exposes multiple Tracking modes: " + previewSetup.fuses(), previewSetup.fuses().size() >= 2);

        // Explicit UI_HIDDEN on Projection must still be respected even in preview
        JSONObject hiddenPreview = new JSONObject(SYNC_PREVIEW);
        hiddenPreview.getJSONObject("Projection").put("UIState", ScanSetup.UI_HIDDEN);
        ScanSetup hiddenSetup = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, hiddenPreview, null, true);
        assertTrue("UI_HIDDEN projection stays hidden in preview", hiddenSetup.projections().isEmpty());
    }

    @Test
    public void hostServerEvictionSkipsStreamingPeerWithoutStarvingStaleSlots() {
        List<HostServer.ConnEntry> conns = new ArrayList<>();
        HostServer.ConnEntry active = new HostServer.ConnEntry(null, "192.168.1.10");
        active.handled = 5;
        active.lastActivityMs = 1_000L; // oldest, but actively streaming RTSP!
        HostServer.ConnEntry stale = new HostServer.ConnEntry(null, "192.168.1.20");
        stale.handled = 2;
        stale.lastActivityMs = 5_000L;  // younger, NOT streaming
        HostServer.ConnEntry newer = new HostServer.ConnEntry(null, "192.168.1.30");
        newer.handled = 3;
        newer.lastActivityMs = 9_000L;
        conns.add(active);
        conns.add(stale);
        conns.add(newer);

        HostServer.ConnEntry victim = HostServer.pickEvictionVictim(conns, ip -> "192.168.1.10".equals(ip));
        assertEquals("must skip streaming peer and evict oldest non-streaming slot", stale, victim);

        HostServer.ConnEntry allStreaming = HostServer.pickEvictionVictim(conns, ip -> true);
        assertNull("returns null only when every connection is actively streaming", allStreaming);
    }

    @Test
    public void rssiKeysSurviveRedactionWhileAllSsidVariantsStayHidden() throws Exception {
        assertFalse(BLog.isPiiKey("staRssiDbm"));
        assertFalse(BLog.isPiiKey("rssiDelta"));
        assertFalse(BLog.isPiiKey("staRssiDiff"));
        assertFalse(BLog.isPiiKey("starssidbm"));
        assertFalse(BLog.isPiiKey("STARSSIDBM"));
        assertTrue(BLog.isPiiKey("staSsid"));
        assertTrue(BLog.isPiiKey("p2pSsid"));
        assertTrue(BLog.isPiiKey("routerSsid"));
        assertTrue(BLog.isPiiKey("otherSsid"));
        assertTrue(BLog.isPiiKey("peerSsid"));
        assertTrue(BLog.isPiiKey("curSsid"));
        assertTrue(BLog.isPiiKey("routerssid"));
        assertTrue(BLog.isPiiKey("bssid"));
        assertTrue(BLog.isPiiKey("WifiHandleSSID"));

        String raw = "{\"staSignalDbm\":-61,\"staRssiDbm\":-62,\"rssiDelta\":-3,\"starssidbm\":-64,"
                + "\"staSsid\":\"HomeNet\",\"routerSsid\":\"LabNet\",\"otherSsid\":\"GuestNet\","
                + "\"peerSsid\":\"PeerNet\",\"routerssid\":\"LowerNet\",\"bssid\":\"aa:bb:cc:dd:ee:ff\"}";
        String out = LogExport.redactJson(raw, new HashMap<>());
        assertTrue(out, out.contains("-61") && out.contains("-62") && out.contains("-3") && out.contains("-64"));
        assertFalse(out, out.contains("HomeNet") || out.contains("LabNet") || out.contains("GuestNet")
                || out.contains("PeerNet") || out.contains("LowerNet") || out.contains("aa:bb"));
    }

    @Test
    public void rtspStreamRunnerSnapshotSurvivesConcurrentTeardown() throws Exception {
        RtspServer srv = new RtspServer(null, 8556);
        java.net.Socket fakeSock = new java.net.Socket() {
            @Override public java.net.InetAddress getInetAddress() {
                try { return java.net.InetAddress.getByName("127.0.0.1"); } catch (Exception e) { return null; }
            }
            @Override public int getPort() { return 55555; }
        };
        RtspServer.Session ses = srv.new Session(fakeSock);
        try {
            UsbDesc.Profile p = new UsbDesc.Profile();
            p.fourcc = "GREY"; p.width = 1920; p.height = 1200; p.fps = 30;
            Bridge.Role role = new Bridge.Role("ir_l", Bridge.ST_IR_L, 0, 0, 8556);
            ScannerModel model = ScannerModel.forPid(new JSONObject("{\"models\":{}}"), Otter.PID_OTTER);
            ses.profile = new Object[]{Bridge.ST_IR_L, p, "RLE "};
            ses.role = role;
            ses.model = model;
            ses.synth = "RLE ";
            ses.irJpeg = false;
            ses.streaming = true;

            // Snapshot captured on PLAY thread before TEARDOWN clears mutable session fields
            RtspStreamRunner runner = new RtspStreamRunner(
                    srv, ses, ses.profile, ses.role, ses.model, ses.irJpeg, ses.synth, ses.jpegQuality, ses.jpegQualityPinned);
            ses.streaming = false;
            ses.profile = null;
            ses.role = null;
            ses.synth = null;

            runner.run(); // must return cleanly with zero NPE
            assertFalse(ses.streaming);
        } finally {
            ses.guard.release();
        }
    }

    @Test
    public void mirrorHtmlStopsStatsTimerOnInitRejectionAndPlaceholderBackoff() throws Exception {
        String html = read(new File("assets/mirror.html"));
        assertTrue("init rejection clears statsTimer so error reason stays on screen",
                html.contains("clearInterval(statsTimer); statsTimer = null; clearInterval(hb); hb = null; status('error'"));
        String ms = read(new File("src/com/crroar/bridge/MirrorSession.java"));
        assertFalse("OOM render-process-gone must not respawn WebView synchronously at t=0",
                ms.contains("if (!didCrash && parent != null && ui != null)"));
        assertTrue("onJsStats preserves active error reason",
                ms.contains("if (isStaleGen(gen) || !connected || end.reason != null) return;"));
    }

    @Test
    public void signalStrengthSurvivesTheExport() throws Exception {
        String diag = read(new File("src/com/crroar/bridge/ScannerDiagnostics.java"));
        assertTrue(diag.contains("j.put(\"staSignalDbm\""));
        String line = LogExport.redactJson("{\"staSignalDbm\":-61,\"staFreqMHz\":5180,\"staSsid\":\"MyHome\"}", new HashMap<>());
        assertTrue(line, line.contains("-61") && line.contains("5180"));
        assertFalse(line, line.contains("MyHome"));
    }

    @Test
    public void lockedSettingsSayWhy() {
        assertEquals("Stop the bridge to change the network", MainActivity.lockedNote(true, "change the network"));
        assertFalse(MainActivity.lockedNote(false, "change the network").contains("Stop the bridge"));
    }

    /** The old name may only stand where the original project is credited. */
    @Test
    public void oldNameOnlyInCredits() throws Exception {
        List<String> bad = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        for (String dir : new String[]{"src", "res", "assets"})
            try (Stream<Path> w = Files.walk(new File(dir).toPath())) {
                files.addAll(w.filter(Files::isRegularFile).collect(Collectors.toList()));
            }
        for (String f : new String[]{"AndroidManifest.xml", "build.gradle.kts", "build.sh", "../gradle.properties",
                "../settings.gradle.kts", "../../.github/workflows/ci.yml", "../../.github/workflows/release.yml",
                "../../models/scanners.json", "../../models/mirror-protocol.json"})
            files.add(new File(f).toPath());
        assertTrue("found the sources", files.size() > 70);
        String old = "cr" + "byob";
        for (Path f : files) {
            if (f.toString().toLowerCase(Locale.ROOT).contains(old)) bad.add(f.toString());
            for (String l : read(f.toFile()).split("\n")) {
                String low = l.toLowerCase(Locale.ROOT);
                if (low.contains(old) || (low.contains("cr-" + "byob") && !low.contains("nickld"))) bad.add(f + ": " + l.trim());
            }
        }
        assertEquals(Collections.emptyList(), bad);
        assertEquals("DIRECT-SB-CRROAR", P2pGroup.DEFAULT_SSID);
        assertNull(P2pGroup.checkSlug(P2pGroup.slugOf(P2pGroup.DEFAULT_SSID + "-1A2B")));
    }

    @Test
    public void androidIcuRegexSafetyAndEdgeCaseParity() throws Exception {
        // Android ART compiles Pattern via ICU4C (PatternNative), which parses unescaped [:, [., [= inside [...]
        // as POSIX bracket expressions (causing PatternSyntaxException on launch, unlike desktop OpenJDK).
        Class<?>[] classes = {
                LogExport.class, CrashRecord.class, BLog.class, Markdown.class, RtspServer.class,
                AppVersion.class, Changelog.class, LogProvider.class, MirrorProtocol.class, MirrorSignal.class
        };
        int checked = 0;
        for (Class<?> c : classes) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getType() == java.util.regex.Pattern.class && java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    java.util.regex.Pattern p = (java.util.regex.Pattern) f.get(null);
                    if (p == null) continue;
                    checked++;
                    String s = p.pattern();
                    for (int i = 0; i + 1 < s.length(); i++) {
                        if (s.charAt(i) == '\\') { i++; continue; }
                        if (s.charAt(i) == '[') {
                            char next = s.charAt(i + 1);
                            assertFalse(c.getSimpleName() + "." + f.getName() + " has ICU POSIX hazard '[" + next + "' at " + i + ": " + s,
                                    next == ':' || next == '.' || next == '=');
                        }
                    }
                }
            }
        }
        assertTrue("Expected >= 30 static regex patterns checked", checked >= 30);

        // Verify RTSP_HOSTNAME and MAC redaction still behave identically after ICU-safe rewrite
        Map<String, String> ips = new HashMap<>();
        String rtspOut = LogExport.redact("rtsp://my-pc.local:8556/ir_l/1920_1200_30_rle rtsp://192.168.1.5:8556/ir peer=aa:bb:cc:dd:ee:ff mac=11:22:33:44:55:66", ips);
        assertFalse(rtspOut, rtspOut.contains("my-pc.local"));
        assertTrue(rtspOut, rtspOut.contains("rtsp://(host):8556/ir_l/1920_1200_30_rle"));
        assertTrue(rtspOut, rtspOut.contains("rtsp://ip1:8556/ir"));
        assertTrue(rtspOut, rtspOut.contains("peer=(mac)"));
        assertTrue(rtspOut, rtspOut.contains("mac=(hidden)"));

        // Blue-Laser-only scanner sync where Projection is locked/hidden but LightType/ScanType/VoxelSize are editable
        JSONObject blueLockedProj = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        blueLockedProj.getJSONObject("Projection").put("UIState", ScanSetup.UI_LOCKED);
        assertTrue("Blue-Laser-only sync with editable LightType/ScanType/VoxelSize stays cacheable",
                ScanSetup.isCacheableModeSync(blueLockedProj));

        // UI_HIDDEN on Projection still clamps projection to a supported value in fix() so valid() stays true
        JSONObject hiddenProjSync = new JSONObject(ScanSetupTest.SYNC_INFRARED);
        hiddenProjSync.getJSONObject("Projection").put("UIState", ScanSetup.UI_HIDDEN);
        ScanSetup hiddenFixed = new ScanSetup(ScanSetupTest.OTTER, null, hiddenProjSync, null, false);
        hiddenFixed.projection = ScanSetup.PROJ_BLUE_LASER; // unsupported on Otter
        hiddenFixed.fix();
        assertEquals("fix() must clamp projection to supported when Projection is UI_HIDDEN",
                ScanSetup.PROJ_INFRARED, hiddenFixed.projection);
        assertTrue("valid() remains true after UI_HIDDEN fix()", hiddenFixed.valid());
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
