package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** CR-Scan Raptor Pro Max (PID 0x0C11): RLE firmware gate override, 60 fps cap, 0xFC3 IR cap, external power, repo docs. */
public class RaptorProMaxTest {
    private static JSONObject doc() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File("../../models/scanners.json").toPath()),
                StandardCharsets.UTF_8));
    }

    private static void add(List<UsbDesc.Profile> out, String fcc, int w, int h, int... rates) {
        for (int fps : rates) {
            UsbDesc.Profile p = new UsbDesc.Profile();
            p.fourcc = fcc;
            p.width = w;
            p.height = h;
            p.fps = fps;
            out.add(p);
        }
    }

    private static final FpsChoice.Learned NONE = (w, h) -> 0;

    @Test
    public void rleIsNotBlockedOnEarlyOrUnknownFirmware() throws Exception {
        JSONObject d = doc();
        ScannerModel proMax = ScannerModel.forPid(d, 0x0C11);
        assertEquals("CR-Scan Raptor Pro Max", proMax.name);
        assertTrue(proMax.irSynth.contains("RLE "));
        assertTrue(proMax.irSynth.contains("MJPG"));
        // 0x0C11 overrides the inherited 0x06A8 10107 gate so brand-new 1.0.x firmware still offers RLE
        assertTrue(proMax.synthAllowed("RLE ", "1.0.0"));
        assertTrue(proMax.synthAllowed("RLE ", "1.0.5"));
        assertTrue(proMax.synthAllowed("RLE ", "1.5.9"));
        assertTrue(proMax.synthAllowed("RLE ", null));
        assertTrue(proMax.synthAllowed("MJPG", null));

        // Original CR-Scan Raptor (0x06A8) keeps its 1.1.7 (10107) firmware gate
        ScannerModel raptor = ScannerModel.forPid(d, 0x06A8);
        assertFalse(raptor.synthAllowed("RLE ", "1.0.5"));
        assertFalse(raptor.synthAllowed("RLE ", null));
        assertTrue(raptor.synthAllowed("RLE ", "1.1.7"));
        assertTrue(raptor.synthAllowed("RLE ", "1.3.8"));
    }

    @Test
    public void raptorFamilyIsExternallyPoweredAndOtterIsNot() throws Exception {
        JSONObject d = doc();
        for (int pid : new int[]{0x06A8, 0x0C00, 0x0C03, 0x0C11}) {
            assertTrue(ScannerModel.normPid(pid), ScannerModel.forPid(d, pid).externalPower);
        }
        assertFalse(ScannerModel.forPid(d, 0x06DA).externalPower);
        assertFalse(ScannerModel.forPid(d, 0x06A1).externalPower);
    }

    @Test
    public void laserCapMatchesObservedHardwareCeilings() throws Exception {
        ScannerModel proMax = ScannerModel.forPid(doc(), 0x0C11);
        assertEquals(30, proMax.stockFps(1920, 1200));
        assertEquals(50, proMax.fpsCap(1920, 1200));
        assertEquals(60, proMax.fpsCap(1520, 1200));
        assertEquals(60, proMax.fpsCap(1320, 1040));
        assertEquals(30, proMax.fpsCap(1280, 800));
        assertEquals(30, proMax.fpsCap(960, 600));

        // Hardware advertising 1920x1200 up to 50 fps and 1520x1200 up to 60 fps (real Raptor Pro Max fw 1.5.9 descriptors)
        List<UsbDesc.Profile> ir = new ArrayList<>();
        add(ir, "GREY", 1920, 1200, 5, 10, 15, 20, 25, 30, 40, 50);
        add(ir, "GREY", 1520, 1200, 20, 30, 40, 50, 60);
        add(ir, "GREY", 1280, 800, 5, 10, 15, 20, 30, 40, 50, 60);
        FpsChoice c1920 = FpsChoice.shown(ir, proMax, NONE);
        assertEquals(1920, c1920.width);
        assertEquals(30, c1920.stock);
        assertEquals(40, c1920.boost);
        assertEquals(50, c1920.max);

        // 1520x1200 supports 60 fps Max per observed 0xFC3 effective_profiles
        FpsChoice c1520 = FpsChoice.at(ir, proMax, NONE, 1520, 1200);
        assertEquals(30, c1520.stock);
        assertEquals(40, c1520.boost);
        assertEquals(60, c1520.max);

        // Infrared remains capped at 30 (Boost 30, no Max)
        FpsChoice irSpeckle = FpsChoice.at(ir, proMax, NONE, 1280, 800);
        assertEquals(20, irSpeckle.stock);
        assertEquals(30, irSpeckle.boost);
        assertEquals(0, irSpeckle.max);
    }

    @Test
    public void effectiveProfilesCapDedicatedIrStreams() {
        List<int[]> eff = new ArrayList<>();
        eff.add(new int[]{Bridge.ST_IR_L, 9, 1920, 1200, 50});
        eff.add(new int[]{Bridge.ST_IR_R, 9, 1920, 1200, 50});
        eff.add(new int[]{Bridge.ST_IR_L, 9, 1280, 800, 30});
        eff.add(new int[]{Bridge.ST_COLOR, 5, 1280, 800, 10});

        assertEquals(50, Bridge.irCap(eff, Bridge.ST_IR_L, 1920, 1200));
        assertEquals(50, Bridge.irCap(eff, Bridge.ST_IR_R, 1920, 1200));
        assertEquals(30, Bridge.irCap(eff, Bridge.ST_IR_L, 1280, 800));
        assertEquals(0, Bridge.irCap(eff, Bridge.ST_IR_R, 1280, 800));
        assertEquals(0, Bridge.irCap(null, Bridge.ST_IR_L, 1920, 1200));

        List<UsbDesc.Profile> ir = new ArrayList<>();
        add(ir, "GREY", 1920, 1200, 30, 40, 50, 60);
        UsbDesc.Profile asked60 = ir.get(3);
        assertEquals(50, UsbDesc.capFps(ir, asked60, Bridge.irCap(eff, Bridge.ST_IR_L, 1920, 1200)).fps);
        assertEquals(60, UsbDesc.capFps(ir, asked60, 60).fps);

        // Format-aware IR cap: if 0xFC3 allows MJPG@60 but Y8@50, GREY capture still caps at 50
        List<int[]> mixedFmt = new ArrayList<>();
        mixedFmt.add(new int[]{Bridge.ST_IR_L, 9, 1920, 1200, 50});
        mixedFmt.add(new int[]{Bridge.ST_IR_L, 5, 1920, 1200, 60});
        assertEquals(50, Bridge.irCap(mixedFmt, Bridge.ST_IR_L, Bridge.obFormatCode("GREY"), 1920, 1200));

        // ST_IR <-> ST_IR_L/ST_IR_R fallback when 0xFC3 only lists generic ST_IR (1)
        List<int[]> irOnly = new ArrayList<>();
        irOnly.add(new int[]{Bridge.ST_IR, 9, 1920, 1200, 50});
        assertEquals(50, Bridge.irCap(irOnly, Bridge.ST_IR_L, Bridge.obFormatCode("GREY"), 1920, 1200));
        assertEquals(50, Bridge.irCap(irOnly, Bridge.ST_IR_R, Bridge.obFormatCode("GREY"), 1920, 1200));
    }

    @Test
    public void rtspPathStreamTypeDisambiguatesIrLeftFromIr() {
        assertEquals(Bridge.ST_IR_L, RtspServer.pathStreamType("/ir_l/1920_1200_30_rle"));
        assertEquals(Bridge.ST_IR_R, RtspServer.pathStreamType("/ir_r/1920_1200_30_rle"));
        assertEquals(Bridge.ST_IR, RtspServer.pathStreamType("/ir/1280_800_20_y8"));
        assertEquals(Bridge.ST_COLOR, RtspServer.pathStreamType("/color/1280_800_10_mjpg/track1"));
    }

    @Test
    public void securityHardeningAndRedactionChecks() {
        // Bring-up diagnostics stay pinned in log digests
        for (String k : new String[]{"scanner_roles_mismatch", "fc1_synth_skipped", "ir_fps_capped", "ir_light_unknown"}) {
            assertTrue(k, LogExport.PINNED_KINDS.contains(k));
        }
        // PC hostnames in client_list and mixed-case keys are redacted
        java.util.Map<String, String> ips = new java.util.LinkedHashMap<>();
        String redacted = LogExport.redact("kind=p2p_group client_list=DESKTOP-SECRET 02:aa:bb:cc:dd:ee freq=5180", ips);
        assertFalse(redacted, redacted.contains("DESKTOP-SECRET"));
        assertFalse(redacted, redacted.contains("02:aa:bb:cc:dd:ee"));
        String jsonRedacted = LogExport.redact("{\"Serial\":\"SN12345\",\"SSID\":\"MyHome\"}", ips);
        assertFalse(jsonRedacted, jsonRedacted.contains("SN12345") || jsonRedacted.contains("MyHome"));

        // CrashRecord scrubs IPv6 as well as IPv4
        String scrubbed = CrashRecord.scrub("PC connected (fe80::1a2b:3c4d and 192.168.1.5)", java.util.Collections.emptyList());
        assertFalse(scrubbed, scrubbed.contains("fe80::") || scrubbed.contains("192.168.1.5"));

        // ScannerModel.fwInt handles huge/malformed version numbers without throwing
        assertEquals(-1, ScannerModel.fwInt("999999999999.0.0"));
        assertEquals(10308, ScannerModel.fwInt("1.3.8"));

        // Default Wi-Fi Direct passphrase is >= 12 valid WPA2 characters
        String pw = P2pGroup.defaultPassphrase();
        assertTrue("passphrase length >= 12", pw.length() >= 12);
        assertEquals(null, P2pGroup.checkPassphrase(pw));
    }

    @Test
    public void mirrorDisplaySizingTrackFpsAndWebUrlGuard() {
        // Widescreen 16:9 vs classic 4:3 texture sizing (multiples of 8, capped at 1280px wide)
        int[] wide100 = MirrorSession.computeModelSize(2424, 100, MirrorSession.ASPECT_16_9);
        assertEquals(1280, wide100[0]);
        assertEquals(720, wide100[1]);
        int[] wide75 = MirrorSession.computeModelSize(2424, 75, MirrorSession.ASPECT_16_9);
        assertEquals(960, wide75[0]);
        assertEquals(536, wide75[1]);
        int[] classic100 = MirrorSession.computeModelSize(2424, 100, MirrorSession.ASPECT_4_3);
        assertEquals(1280, classic100[0]);
        assertEquals(960, classic100[1]);
        for (int[] sz : new int[][]{wide100, wide75, classic100}) {
            assertEquals(0, sz[0] % 8);
            assertEquals(0, sz[1] % 8);
            assertTrue(sz[0] >= 160 && sz[1] >= 96);
        }

        // Per-track FPS throttling: main view stays full FPS while previews throttle in low/off modes
        assertEquals(30, MirrorSession.trackFps(4, 4, false, 30, MirrorSession.PREVIEWS_LOW));
        assertEquals(5, MirrorSession.trackFps(1, 4, false, 30, MirrorSession.PREVIEWS_LOW));
        assertEquals(5, MirrorSession.trackFps(2, 4, false, 30, MirrorSession.PREVIEWS_LOW));
        assertEquals(30, MirrorSession.trackFps(2, 2, false, 30, MirrorSession.PREVIEWS_OFF));
        assertEquals(2, MirrorSession.trackFps(4, 2, false, 30, MirrorSession.PREVIEWS_OFF));
        assertEquals(2, MirrorSession.trackFps(4, 4, true, 30, MirrorSession.PREVIEWS_FULL));

        // Vanadium / Chromium WebView allowlist (strictly HTTPS for virtual host)
        assertTrue(MirrorSession.allowedWebUrl("https", "mirror.crroar.local"));
        assertFalse(MirrorSession.allowedWebUrl("http", "mirror.crroar.local"));
        assertTrue(MirrorSession.allowedWebUrl("data", ""));
        assertTrue(MirrorSession.allowedWebUrl("blob", ""));
        assertTrue(MirrorSession.allowedWebUrl("about", ""));
        assertFalse(MirrorSession.allowedWebUrl("https", "evil.example"));
        assertFalse(MirrorSession.allowedWebUrl("file", ""));
        assertFalse(MirrorSession.allowedWebUrl("javascript", ""));
    }

    @Test
    public void forkAttributionAndZeroUpstreamLinksInApp() throws Exception {
        assertEquals("git.example.com", AppVersion.repoLabel("https://git.example.com/example/CR-ROAR"));
        assertEquals("GitHub", AppVersion.repoLabel("https://github.com/example/CR-ROAR"));
        assertEquals("Repository", AppVersion.repoLabel(""));

        File root = new File("../..");
        // Repo docs must link to NickLD / CR-BYOB ONLY as credits (strictly profile or repo root URLs) and never link
        // to upstream issues/releases/donations/Printables/workers.
        java.util.regex.Pattern nickUrl = java.util.regex.Pattern.compile("(?i)https?://github\\.com/nickld[^\\s)\"'>]*");
        List<File> docFiles = new ArrayList<>();
        docFiles.add(new File(root, "README.md"));
        docFiles.add(new File(root, "CHANGELOG.md"));
        docFiles.add(new File(root, "android/CRROAR/README.md"));
        File docsDir = new File(root, "docs");
        File[] mdFiles = docsDir.listFiles((d, name) -> name.endsWith(".md"));
        if (mdFiles != null) for (File f : mdFiles) docFiles.add(f);
        assertFalse(".github/FUNDING.yml must be removed", new File(root, ".github/FUNDING.yml").exists());
        assertFalse("docs/stability-audit.md must be removed", new File(root, "docs/stability-audit.md").exists());
        int creditLinkCount = 0;
        for (File f : docFiles) {
            if (!f.exists()) continue;
            String rel = f.getName();
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            String lower = txt.toLowerCase(java.util.Locale.US);
            assertFalse(rel + " must not link to ko-fi.com", lower.contains("ko-fi.com"));
            assertFalse(rel + " must not link to printables.com", lower.contains("printables.com"));
            assertFalse(rel + " must not link to workers.dev", lower.contains("workers.dev"));
            java.util.regex.Matcher m = nickUrl.matcher(txt);
            while (m.find()) {
                String u = m.group();
                boolean allowedCredit = u.equals("https://github.com/NickLD") || u.equals("https://github.com/NickLD/CR-BYOB");
                assertTrue(rel + " has non-credit upstream URL: " + u, allowedCredit);
                creditLinkCount++;
            }
        }
        assertTrue("Repo docs must contain credit links to NickLD / CR-BYOB", creditLinkCount >= 2);

        String readme = new String(Files.readAllBytes(new File(root, "README.md").toPath()), StandardCharsets.UTF_8);
        String license = new String(Files.readAllBytes(new File(root, "LICENSE").toPath()), StandardCharsets.UTF_8);
        assertTrue("README has CR-ROAR name", readme.contains("# CR-ROAR") && readme.contains("Remote Orbbec Android Relay"));
        assertTrue("README has credit link to NickLD", readme.contains("https://github.com/NickLD"));
        assertTrue("README has credit link to CR-BYOB", readme.contains("https://github.com/NickLD/CR-BYOB"));
        assertTrue("LICENSE preserves NickLD copyright", license.contains("NickLD"));

        // App sources, resources, assets, gradle.properties, and models must contain ZERO links to NickLD/upstream,
        // while keeping plain-text credit in MainActivity and WhatsNew.
        String[] appRoots = {"src", "res", "assets", "AndroidManifest.xml", "../gradle.properties",
                "../../models/scanners.json", "../../models/mirror-protocol.json"};
        for (String p : appRoots) {
            File f = new File(p);
            if (!f.exists()) continue;
            java.util.Deque<File> q = new java.util.ArrayDeque<>();
            q.add(f);
            while (!q.isEmpty()) {
                File cur = q.removeFirst();
                if (cur.isDirectory()) {
                    File[] kids = cur.listFiles();
                    if (kids != null) for (File k : kids) q.add(k);
                    continue;
                }
                String lower = new String(Files.readAllBytes(cur.toPath()), StandardCharsets.UTF_8).toLowerCase(java.util.Locale.US);
                assertFalse(cur.getPath() + " must not contain github.com/nickld", lower.contains("github.com/nickld"));
                assertFalse(cur.getPath() + " must not contain ko-fi.com", lower.contains("ko-fi.com"));
                assertFalse(cur.getPath() + " must not contain workers.dev", lower.contains("workers.dev"));
                assertFalse(cur.getPath() + " must not contain printables.com", lower.contains("printables.com"));
            }
        }
        assertFalse("Play flavor directory must be removed", new File("flavors").exists());
        String stringsXml = new String(Files.readAllBytes(new File("res/values/strings.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue("app_name must be CR-ROAR", stringsXml.contains("<string name=\"app_name\">CR-ROAR</string>"));
        String mainAct = new String(Files.readAllBytes(new File("src/com/crroar/bridge/MainActivity.java").toPath()), StandardCharsets.UTF_8);
        String whatsNew = new String(Files.readAllBytes(new File("src/com/crroar/bridge/WhatsNew.java").toPath()), StandardCharsets.UTF_8);
        assertTrue("MainActivity preserves plain-text credit to NickLD", mainAct.contains("NickLD"));
        assertTrue("WhatsNew preserves plain-text credit to NickLD", whatsNew.contains("NickLD"));
        String props = new String(Files.readAllBytes(new File("../gradle.properties").toPath()), StandardCharsets.UTF_8);
        assertTrue("repoUrl points to CR-ROAR", props.contains("crroar.repoUrl=https://github.com/oszczech/cr-roar"));
        assertFalse("reportWorker removed", props.contains("crroar.reportWorker"));
        assertFalse("donateUrl removed", props.contains("crroar.donateUrl"));
        assertFalse("githubRepo updater removed", props.contains("crroar.githubRepo"));
    }

    @Test
    public void mirrorProtocolMatchesCrealityScan435AndFastRleMatchesReference() throws Exception {
        String html = new String(Files.readAllBytes(new File("assets/mirror.html").toPath()), StandardCharsets.UTF_8);
        assertTrue("mirror.html must advertise protocol 1.5.1 for Creality Scan 4.3.5",
                html.contains("Version: '1.5.1'"));
        JSONObject proto = new JSONObject(new String(
                Files.readAllBytes(new File("../../models/mirror-protocol.json").toPath()), StandardCharsets.UTF_8));
        assertTrue(proto.getJSONObject("dialog_title").has("5001"));
        assertTrue(proto.getJSONObject("dialog_title").has("4002"));
        assertTrue(proto.getJSONObject("scan_params").has("101"));

        // Verify optimized RleCodec matches sizesAt (reference division formula) across boundary thresholds
        int w = 96, h = 64;
        byte[] img = new byte[w * h];
        java.util.Random rnd = new java.util.Random(151);
        for (int i = 0; i < img.length; i++) img[i] = (byte) rnd.nextInt(256);
        // Include constant blocks and exact-boundary variance blocks
        for (int r = 0; r < 8; r++) for (int c = 0; c < 8; c++) img[r * w + c] = 42;
        int[] thresholds = {-1, 0, 1, 2, 5, 20, 50, 100, 100000};
        int[] ref = RleCodec.sizesAt(img, w, h, thresholds);
        for (int i = 0; i < thresholds.length; i++) {
            int got = new RleCodec(w, h, thresholds[i], 0).encode(img);
            assertEquals("threshold " + thresholds[i], ref[i], got);
        }
    }

    @Test
    public void raptorProMaxInfraredPtsQualityAndGvcpReadyGate() throws Exception {
        JSONObject d = doc();
        ScannerModel proMax = ScannerModel.forPid(d, 0x0C11);
        assertEquals("0x0C11 is verified end-to-end on hardware", "verified", proMax.status);
        assertTrue("0x0C11 must use hardware UVC PTS timestamps for FrameSync", proMax.ptsTimestamps);
        assertEquals("0x0C11 full-res IR JPEG quality", 94, proMax.irJpegQuality);
        assertEquals("0x0C11 binned IR JPEG quality preserves 960x600 speckle dots", 97, proMax.irJpegQualityBinned);
        assertEquals(97, proMax.irJpegQualityFor(960, 600));
        assertEquals(94, proMax.irJpegQualityFor(1280, 800));
        assertTrue("0x0C11 skips rejected 0x70/0x12 pre-stream writes", proMax.irPreStreamProps.isEmpty());

        // Other scanners preserve their exact unchanged IR JPEG qualities
        ScannerModel otter = ScannerModel.forPid(d, 0x06DA);
        assertEquals(98, otter.irJpegQualityFor(640, 400));
        assertEquals(98, otter.irJpegQualityFor(1280, 800));
        ScannerModel x1 = ScannerModel.forPid(d, 0x0C05);
        assertEquals(90, x1.irJpegQualityFor(960, 600));
        assertEquals(90, x1.irJpegQualityFor(1280, 800));

        // GVCP ready gate prevents answering discovery before the USB scanner is identified
        java.util.concurrent.atomic.AtomicBoolean ready = new java.util.concurrent.atomic.AtomicBoolean(false);
        Gvcp.Cfg cfg = new Gvcp.Cfg();
        cfg.ready = ready::get;
        Gvcp g = new Gvcp(cfg);
        assertFalse(g.isReady());
        ready.set(true);
        assertTrue(g.isReady());
    }

    @Test
    public void uvcCaptureAwaitDrainSurvivesPreInterruptedTeardownThread() throws Exception {
        UsbDesc.Vs vs = new UsbDesc.Vs();
        vs.iface = 1;
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 960;
        p.height = 600;
        p.fps = 20;
        UvcCapture cap = new UvcCapture(null, vs, p, 4, false);
        cap.outstanding = 5;

        Thread reaper = new Thread(() -> {
            try { Thread.sleep(60); } catch (InterruptedException ignored) { }
            synchronized (cap) {
                cap.outstanding = 0;
                cap.notifyAll();
            }
        });
        reaper.start();
        // Simulate RTSP TEARDOWN interrupting streamThread right before cap.close()
        Thread.currentThread().interrupt();
        int left;
        try {
            left = cap.awaitDrain(1500);
            assertEquals("must wait for all cancelled URBs instead of aborting at 0 ms", 0, left);
            assertTrue("interrupt status must be preserved after drain", Thread.interrupted());
        } finally {
            Thread.interrupted(); // ensure clean state for subsequent tests
            reaper.join(1000);
        }
    }

    @Test
    public void colorJpegTrimPaddingAndAdaptiveBackpressureStateMachine() {
        // Exact JPEG (SOI ... EOI) stays untouched
        byte[] exact = {(byte) 0xFF, (byte) 0xD8, 0x11, 0x22, (byte) 0xFF, (byte) 0xD9};
        assertEquals(exact.length, ColorJpeg.trimTrailingPadding(exact, exact.length));

        // Trailing 0x00 / 0xFF USB bulk DMA padding past FF D9 is stripped
        byte[] padded = new byte[12280];
        padded[0] = (byte) 0xFF; padded[1] = (byte) 0xD8;
        padded[5000] = (byte) 0xFF; padded[5001] = (byte) 0xD9;
        padded[5002] = 0x00; padded[12279] = (byte) 0xFF;
        assertEquals(5002, ColorJpeg.trimTrailingPadding(padded, padded.length));

        // Non-padding trailing payload after EOI is never truncated
        byte[] nonZeroTail = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9, 0x01, 0x02};
        assertEquals(nonZeroTail.length, ColorJpeg.trimTrailingPadding(nonZeroTail, nonZeroTail.length));

        // Adaptive state machine: clean links & normal frames stay lossless passthrough
        ColorJpeg cj = new ColorJpeg();
        assertEquals(null, cj.noteDelivery(100 * 1024, 2, false, 1000));
        assertEquals(null, cj.noteDelivery(380 * 1024, 5, false, 1050));
        assertFalse(cj.isActive());
        assertFalse(cj.shouldTranscode(380 * 1024));

        // Two consecutive stalled huge frames engage adaptive transcode at q82
        assertEquals(null, cj.noteDelivery(380 * 1024, 40, false, 2000));
        assertEquals("engaged", cj.noteDelivery(380 * 1024, 45, false, 2050));
        assertTrue(cj.isActive());
        assertEquals(ColorJpeg.QUALITY_HIGH, cj.quality());
        assertTrue(cj.shouldTranscode(380 * 1024));
        assertFalse(cj.shouldTranscode(120 * 1024));

        // Continued severe stall after 2 s steps down to q74
        assertEquals("step_down", cj.noteDelivery(400 * 1024, 50, false, 4500));
        assertEquals(ColorJpeg.QUALITY_LOW, cj.quality());

        // When scanner frames shrink back < 150 KB for 3 s, disengage to raw passthrough
        assertEquals(null, cj.noteDelivery(110 * 1024, 2, false, 5000));
        assertEquals("cleared_small", cj.noteDelivery(110 * 1024, 2, false, 8100));
        assertFalse(cj.isActive());

        // Queue drop on a huge frame engages immediately, then recovers after >= 15 s and >= 200 fast frames
        assertEquals("engaged", cj.noteDelivery(360 * 1024, 10, true, 10000));
        assertTrue(cj.isActive());
        String rec = null;
        for (int i = 0; i < 260; i++) {
            rec = cj.noteDelivery(360 * 1024, 4, false, 10000 + (i + 1) * 80L);
            if (rec != null) break;
        }
        assertEquals("recovered", rec);
        assertFalse(cj.isActive());
    }

    @Test
    public void mirrorSessionAndHtmlProductionHardening() throws Exception {
        String javaSrc = new String(Files.readAllBytes(
                new File("src/com/crroar/bridge/MirrorSession.java").toPath()), StandardCharsets.UTF_8);
        assertFalse("MirrorSession must not call process-global WebView.pauseTimers()", javaSrc.contains("pauseTimers()"));
        assertTrue("MirrorSession includes offer-answer watchdog", javaSrc.contains("mirror_offer_watchdog"));
        assertTrue("MirrorSession calls mirrorResetOffer on hung offer", javaSrc.contains("mirrorResetOffer("));

        String html = new String(Files.readAllBytes(new File("assets/mirror.html").toPath()), StandardCharsets.UTF_8);
        assertTrue("mirror.html serializes onOffer", html.contains("offerBusy"));
        assertTrue("mirror.html defines mirrorResetOffer", html.contains("window.mirrorResetOffer"));
        assertTrue("mirror.html mutes hidden MediaStreamTracks", html.contains("t.enabled !== want"));
        assertTrue("mirror.html alerts on InsufficientPoints", html.contains("pointcloud") && html.contains("not enough"));
    }

    @Test
    public void parallelRleMatchesSingleThreadedBitForBit() {
        // Test 1920x1200 (36,000 8x8 blocks >= PARALLEL_MIN_BLOCKS) and 1280x800 (16,000 blocks) across seam edge cases
        int[][] sizes = {{1920, 1200}, {1280, 800}};
        for (int[] sz : sizes) {
            int w = sz[0], h = sz[1];
            byte[][] cases = new byte[5][w * h];
            // 0: all flat (single giant seam-spanning run)
            java.util.Arrays.fill(cases[0], (byte) 42);
            // 1: all random detailed (zero flat blocks on both sides of seam)
            java.util.Random rnd = new java.util.Random(0xC11 + w);
            rnd.nextBytes(cases[1]);
            // 2: top flat, bottom detailed (topRun > 0, botHeadRun == 0)
            java.util.Arrays.fill(cases[2], 0, (h / 2) * w, (byte) 17);
            for (int i = (h / 2) * w; i < w * h; i++) cases[2][i] = (byte) rnd.nextInt(256);
            // 3: top detailed, bottom flat (topRun == 0, botHeadRun > 0, botLen == 0)
            for (int i = 0; i < (h / 2) * w; i++) cases[3][i] = (byte) rnd.nextInt(256);
            java.util.Arrays.fill(cases[3], (h / 2) * w, w * h, (byte) 99);
            // 4: realistic sparse blue-laser frame (mostly dark flat with bright laser stripes crossing the seam)
            java.util.Arrays.fill(cases[4], (byte) 5);
            for (int y = 0; y < h; y++) {
                for (int line = 0; line < 7; line++) {
                    int x = (line * 230 + (y * 3) / 5) % (w - 4);
                    cases[4][y * w + x] = (byte) 250;
                    cases[4][y * w + x + 1] = (byte) 180;
                }
            }
            for (int c = 0; c < cases.length; c++) {
                RleCodec single = new RleCodec(w, h, 20, 1500, false);
                RleCodec parallel = new RleCodec(w, h, 20, 1500, true);
                int n1 = single.encode(cases[c]);
                int n2 = parallel.encode(cases[c]);
                assertEquals("len mismatch " + w + "x" + h + " case " + c, n1, n2);
                byte[] b1 = java.util.Arrays.copyOf(single.buf(), n1);
                byte[] b2 = java.util.Arrays.copyOf(parallel.buf(), n2);
                org.junit.Assert.assertArrayEquals("bytes mismatch " + w + "x" + h + " case " + c, b1, b2);
            }
        }
    }

    @Test
    public void android17ManifestLocalNetworkSecurityConfigAndHelpers() throws Exception {
        String manifest = new String(Files.readAllBytes(new File("AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue("Manifest declares Android 17 ACCESS_LOCAL_NETWORK",
                manifest.contains("android.permission.ACCESS_LOCAL_NETWORK"));
        assertTrue("Manifest uses networkSecurityConfig",
                manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""));
        assertTrue("Manifest uses dataExtractionRules",
                manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""));
        assertFalse("Manifest drops deprecated usesCleartextTraffic",
                manifest.contains("android:usesCleartextTraffic"));

        String relNsc = new String(Files.readAllBytes(new File("res/xml/network_security_config.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue(relNsc.contains("cleartextTrafficPermitted=\"false\""));
        assertFalse("Obsolete debug cleartext network_security_config must be removed",
                new File("debug/res/xml/network_security_config.xml").exists());

        // Android 17 / GrapheneOS local-network EPERM error detection
        assertTrue(Gvcp.isNetPermError(new SecurityException("denied")));
        assertTrue(Gvcp.isNetPermError(new java.io.IOException("sendto failed: EPERM (Operation not permitted)")));
        assertTrue(Gvcp.isNetPermError(new java.io.IOException("Permission denied")));
        assertFalse(Gvcp.isNetPermError(new java.net.SocketTimeoutException("timed out")));

        // Multi-byte UTF-8 fixed buffer truncation never splits a code point or throws on null
        byte[] empty = Hp.fixedUtf8(null, 8);
        assertEquals(8, empty.length);
        assertEquals("", Hp.cstr(empty, 0, 8));
        byte[] trunc = Hp.fixedUtf8("a€€€", 5);   // 'a' (1B) + '€' (3B) = 4B; next '€' would overflow 5B
        assertEquals(5, trunc.length);
        assertEquals("a€", Hp.cstr(trunc, 0, 5));

        // ScannerModel O(1) IR light-type lookup matches irLightTypes map
        ScannerModel proMax = ScannerModel.forPid(doc(), 0x0C11);
        for (java.util.Map.Entry<Integer, Integer> e : proMax.irLightTypes.entrySet()) {
            assertEquals("code 0x" + Integer.toHexString(e.getKey()), e.getValue().intValue(), proMax.irLightType(e.getKey()));
        }
        assertEquals(0, proMax.irLightType(0xFF));
        assertEquals(1, proMax.irLightType(0xA2));
        assertEquals(4, proMax.irLightType(0xB4));
        assertEquals(-1, proMax.irLightType(0x01));
        assertEquals(-1, proMax.irLightType(-1));
        assertEquals(-1, proMax.irLightType(256));
    }
}
