package com.crroar.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Comprehensive clean-room IP hygiene, security, reliability, and privacy regression tests for v0.8.1.
 */
public class CleanroomV081HardeningTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Before
    @After
    public void resetStaticState() {
        MirrorClient.resetForTest();
        MirrorService.setLatestBridgeSnapForTest(null);
    }

    // ------------------------------------------------------------------ 1. Clean-Room IP & RE Hygiene

    @Test
    public void bundledModelsAndSourcesContainZeroProprietaryReArtifacts() throws Exception {
        File root = new File("../..");
        Pattern dllRef = Pattern.compile("(?i)\\b[a-z0-9_.-]+\\.dll\\b");
        Pattern nativeLibRef = Pattern.compile("\\blib[A-Za-z0-9_]+(?:SDK|scan)\\b");
        Pattern assetBundleRef = Pattern.compile("(?i)\\b[a-z0-9_.-]+\\.assets\\b");
        Pattern cppSymbol = Pattern.compile("\\b[A-Z][A-Za-z0-9_]+::[A-Z]");
        Pattern binAddr64 = Pattern.compile("\\b0x180[0-9a-fA-F]{4,}\\b");
        Pattern binAddrModel = Pattern.compile("\\b0x[0-9a-fA-F]{6,}\\b");

        String mirrorProto = read(new File(root, "models/mirror-protocol.json"));
        JSONObject mp = new JSONObject(mirrorProto);
        assertFalse("mirror-protocol.json must not contain localization-key metadata",
                Pattern.compile("\"loc_" + "key\"").matcher(mirrorProto).find());
        assertFalse("mirror-protocol.json must not reference asset bundles", assetBundleRef.matcher(mirrorProto).find());
        assertFalse("mirror-protocol.json must not contain [O] tags", mirrorProto.contains("[O]"));
        assertTrue(mp.has("notification_content"));
        assertTrue(mp.has("dialog_title"));
        assertTrue(mp.has("dialog_content"));
        assertTrue(mp.has("dialog_button_text"));
        assertTrue(mp.has("scan_params"));

        String scanners = read(new File(root, "models/scanners.json"));
        JSONObject sc = new JSONObject(scanners);
        assertTrue(sc.getJSONObject("models").has("0x0C11"));
        assertFalse("scanners.json must not contain unused class metadata",
                Pattern.compile("\"sdk_" + "class\"").matcher(scanners).find());
        assertFalse("scanners.json must not reference DLLs", dllRef.matcher(scanners).find());
        assertFalse("scanners.json must not reference native SDK libs", nativeLibRef.matcher(scanners).find());
        assertFalse("scanners.json must not contain 'from RE only'", scanners.toLowerCase(java.util.Locale.ROOT).contains("from re only"));
        assertFalse("scanners.json must not contain 'static analysis'", scanners.toLowerCase(java.util.Locale.ROOT).contains("static analysis"));
        assertFalse("scanners.json must not contain 6+ digit hex addresses", binAddrModel.matcher(scanners).find());

        List<Path> srcFiles;
        try (Stream<Path> s = Files.walk(new File("src").toPath())) {
            srcFiles = s.filter(Files::isRegularFile).collect(Collectors.toList());
        }
        srcFiles.add(new File("assets/mirror.html").toPath());
        for (Path p : srcFiles) {
            String txt = read(p.toFile());
            assertFalse(p + " must not contain 64-bit binary virtual addresses", binAddr64.matcher(txt).find());
            assertFalse(p + " must not reference DLLs", dllRef.matcher(txt).find());
            assertFalse(p + " must not contain C++ namespace symbols", cppSymbol.matcher(txt).find());
            assertFalse(p + " must not contain dangling doc section ref", txt.contains("phone doc §"));
        }
    }

    // ------------------------------------------------------------------ 2. USB / XU / ScannerModel / ScannerProfiles

    @Test
    public void otterTransactAndReplyMatchingRejectCorruptAndStaleFrames() throws Exception {
        // Bad magic
        byte[] badMagic = new byte[16];
        Hp.putU16(badMagic, 0, 0x1234);
        Hp.putU16(badMagic, 2, 4);
        Hp.putU16(badMagic, 4, 2);
        Hp.putU16(badMagic, 6, 1);
        assertEquals(2, Hp.statusOf(Otter.validateTransactFrame(badMagic, 2)));

        // Oversized OP_SET_PROPERTY (20 B instead of 16 B)
        byte[] overSet = new byte[20];
        Hp.putU16(overSet, 0, Hp.REQ_MAGIC);
        Hp.putU16(overSet, 2, 6);
        Hp.putU16(overSet, 4, 2);
        Hp.putU16(overSet, 6, 1);
        Hp.putU32(overSet, 8, 0x70);
        assertEquals(2, Hp.statusOf(Otter.validateTransactFrame(overSet, 2)));

        // Header-only 8-byte read op rejected (minimum 12 bytes)
        byte[] shortRead = new byte[8];
        Hp.putU16(shortRead, 0, Hp.REQ_MAGIC);
        Hp.putU16(shortRead, 2, 0);
        Hp.putU16(shortRead, 4, 1);
        Hp.putU16(shortRead, 6, 1);
        assertEquals(2, Hp.statusOf(Otter.validateTransactFrame(shortRead, 1)));

        // Valid 16-byte OP_SET_PROPERTY and 12-byte OP_GET_CMD_VER accepted (returns null error)
        byte[] okSet = new byte[16];
        Hp.putU16(okSet, 0, Hp.REQ_MAGIC);
        Hp.putU16(okSet, 2, 4);
        Hp.putU16(okSet, 4, 2);
        Hp.putU16(okSet, 6, 1);
        Hp.putU32(okSet, 8, 0x70);
        assertNull(Otter.validateTransactFrame(okSet, 2));

        byte[] okVer = new byte[12];
        Hp.putU16(okVer, 0, Hp.REQ_MAGIC);
        Hp.putU16(okVer, 2, 2);
        Hp.putU16(okVer, 4, Otter.OP_GET_CMD_VER);
        Hp.putU16(okVer, 6, 1);
        assertNull(Otter.validateTransactFrame(okVer, Otter.OP_GET_CMD_VER));

        // matchXuReply: validates RSP_MAGIC, opcode, wireReqId, restores callerReqId, and throws on truncation
        byte[] rsp = new byte[16];
        Hp.putU16(rsp, 0, Hp.RSP_MAGIC);
        Hp.putU16(rsp, 2, 4);      // 8 + 4*2 = 16 bytes
        Hp.putU16(rsp, 4, 1);      // opcode
        Hp.putU16(rsp, 6, 0x42);   // wireReqId
        byte[] matched = Otter.matchXuReply(rsp, 16, 1, 0x42, 7);
        assertNotNull(matched);
        assertEquals(16, matched.length);
        assertEquals("callerReqId restored", 7, Hp.u16(matched, 6));
        assertNull("wrong opcode must not match", Otter.matchXuReply(rsp, 16, 2, 0x42, 7));
        assertNull("stale wireReqId must not match", Otter.matchXuReply(rsp, 16, 1, 0x41, 7));
        try {
            Otter.matchXuReply(rsp, 12, 1, 0x42, 7);
            fail("truncated reply must throw IOException");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("truncated"));
        }
    }

    @Test
    public void scannerProfilesIrCapFallsBackForRightEyeAndSkipsNonVideoEntries() {
        byte[] blob = new byte[4 + 40];
        Hp.putU16(blob, 0, 20);
        Hp.putU16(blob, 2, 2);
        // Entry 0: generic ST_IR (3), GREY (fmt=8), 1280x800, 30 fps
        Hp.putU32(blob, 4, Bridge.ST_IR);
        Hp.putU32(blob, 8, ScannerProfiles.obFormatCode("GREY"));
        Hp.putU32(blob, 12, 1280);
        Hp.putU32(blob, 16, 800);
        Hp.putU32(blob, 20, 30);
        // Entry 1: non-video entry (w=0, h=0)
        Hp.putU32(blob, 24, 9);
        Hp.putU32(blob, 28, 0);
        Hp.putU32(blob, 32, 0);
        Hp.putU32(blob, 36, 0);
        Hp.putU32(blob, 40, 200);

        List<int[]> eff = ScannerProfiles.parseEffectiveProfiles(blob);
        assertNotNull(eff);
        assertEquals("non-video w==0/h==0 entries skipped", 1, eff.size());
        assertEquals(30, ScannerProfiles.irCap(eff, Bridge.ST_IR_L, ScannerProfiles.obFormatCode("GREY"), 1280, 800));
        assertEquals("ST_IR_R must also fall back to ST_IR", 30,
                ScannerProfiles.irCap(eff, Bridge.ST_IR_R, ScannerProfiles.obFormatCode("GREY"), 1280, 800));
    }

    @Test
    public void scannerModelRejectsDeepJsonBadRangesAndUiPrivilegedOverrides() throws Exception {
        JSONObject base = new JSONObject("{\"stream_ports\":{\"ir\":8556},\"models\":{}}");

        // Deeply nested JSON must fail cleanly with an error string, never StackOverflowError
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 60; i++) deep.append("{\"a\":");
        deep.append("1");
        for (int i = 0; i < 60; i++) deep.append("}");
        String deepErr = ScannerModel.validateOverrideJson(deep.toString(), base, false);
        assertNotNull("expected nesting depth rejection", deepErr);
        assertTrue(deepErr, deepErr.toLowerCase(java.util.Locale.ROOT).contains("deep"));

        // UI import must block extra_opcodes / extra_writes
        String priv = "{\"models\":{\"0x0C11\":{\"name\":\"Test\",\"extra_writes\":[[2,57]]}}}";
        String privErr = ScannerModel.validateOverrideJson(priv, base, false);
        assertNotNull("UI import must reject extra_writes", privErr);
        assertTrue(privErr, privErr.contains("extra_writes"));
        // Privileged local load allows extra_writes
        assertNull("privileged local load allows extra_writes", ScannerModel.validateOverrideJson(priv, base, true));

        // Out-of-range port, negative VS index, huge rle.pad_to rejected
        for (String bad : new String[]{
                "{\"stream_ports\":{\"ir\":70000},\"models\":{}}",
                "{\"models\":{\"0x0C11\":{\"name\":\"T\",\"interfaces\":{\"ir_l\":-1}}}}",
                "{\"models\":{\"0x0C11\":{\"name\":\"T\",\"rle\":{\"pad_to\":1048576}}}}",
                "{\"imu_port\":0,\"models\":{}}"
        }) {
            assertNotNull("expected validation error for " + bad, ScannerModel.validateOverrideJson(bad, base, true));
        }

        for (String badPid : new String[]{"-1", "0x10000", "65536"}) {
            try {
                ScannerModel.normPid(badPid);
                fail("expected out-of-range PID rejection for " + badPid);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
        assertEquals("0x0C11", ScannerModel.normPid("0x0c11"));
        assertEquals("0x0C11", ScannerModel.normPid(0x0C11));

        // BridgeConfig.parseModelPidOverride rejects null and out-of-range values
        assertEquals(-1, BridgeConfig.parseModelPidOverride(new JSONObject("{\"model_pid\":null}")));
        assertEquals(-1, BridgeConfig.parseModelPidOverride(new JSONObject("{\"model_pid\":-5}")));
        assertEquals(-1, BridgeConfig.parseModelPidOverride(new JSONObject("{\"model_pid\":70000}")));
        assertEquals(0x0C11, BridgeConfig.parseModelPidOverride(new JSONObject("{\"model_pid\":\"0x0C11\"}")));

        // Hp.reply caps payload length
        try {
            Hp.reply(1, 1, new byte[131070], 0);
            fail("expected Hp.reply payload size limit");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    // ------------------------------------------------------------------ 3. RTSP, IrPairs, Manifest & Backup Rules

    @Test
    public void rtspPathParsingStripsQueryAndBackupRulesExcludeDeviceTransferBroadly() throws Exception {
        assertEquals(Bridge.ST_IR_L, RtspServer.pathStreamType("/ir_l/1920_1200_30_rle?jpeg=1"));
        UsbDesc.Vs vs = new UsbDesc.Vs();
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY"; p.width = 1920; p.height = 1200; p.fps = 30;
        vs.profiles.add(p);
        ScannerModel model = ScannerModel.forPid(new JSONObject("{\"models\":{}}"), Otter.PID_OTTER);
        Object[] parsed = RtspServer.parseSession("/ir_l/1920_1200_30_y8?jpeg=1", vs, model);
        assertNotNull(parsed);
        assertEquals(Bridge.ST_IR_L, parsed[0]);
        assertEquals(p, parsed[1]);

        String der = read(new File("res/xml/data_extraction_rules.xml"));
        int dt = der.indexOf("<device-transfer>");
        assertTrue(dt > 0);
        for (String dom : new String[]{"root", "file", "database", "sharedpref", "external"}) {
            assertTrue("device-transfer must blanket-exclude " + dom,
                    der.indexOf("domain=\"" + dom + "\" path=\".\"", dt) > 0);
        }
        String br = read(new File("res/xml/backup_rules.xml"));
        assertTrue("backup_rules excludes external domain", br.contains("domain=\"external\" path=\".\""));

        String manifest = read(new File("AndroidManifest.xml"));
        assertTrue("Manifest sets taskAffinity=\"\" against StrandHogg", manifest.contains("android:taskAffinity=\"\""));
    }

    @Test
    public void irPairsResetEpochPreventsFalseStallWhenOneSideLags() throws Exception {
        IrPairs pairs = new IrPairs();
        int g0 = pairs.join(0);
        int g1 = pairs.join(1);
        try {
            // Feed paired frames normally at 100 ms, then side 1 lags behind by >1 s without resetting
            assertTrue(pairs.admit(0, 100_000L, 30, false, 0));
            assertTrue(pairs.admit(1, 100_000L, 30, false, 0));
            // Without resetEpoch, large timestamp lag should not trigger false backward-reset drop loop
            assertTrue(pairs.admit(0, 1_500_000L, 30, false, 0));
        } finally {
            pairs.leave(0, g0);
            pairs.leave(1, g1);
        }
    }

    // ------------------------------------------------------------------ 4. Mirror Security, Signal, WebHost & ScanSetup

    @Test
    public void mirrorClientGatesUnconfirmedLanAutoConnectAndMirrorSignalHardensBounds() {
        // Untrusted unknown LAN peer with no activeControlPeer must NOT auto-spawn :mirror
        assertFalse("unknown LAN broadcaster blocked when activeControlPeer == null",
                MirrorClient.shouldAcceptBroadcast(10_000L, true, true, false, "192.168.1.99", null, null, "wifi"));
        // Trusted private link ("p2p" / "local") allowed
        assertTrue("p2p link allowed",
                MirrorClient.shouldAcceptBroadcast(15_000L, true, true, false, "192.168.49.10", null, null, "p2p"));
        MirrorClient.resetForTest();
        // Previously confirmed savedHost allowed
        assertTrue("saved host allowed",
                MirrorClient.shouldAcceptBroadcast(20_000L, true, true, false, "192.168.1.42", null, "192.168.1.42:57308", "wifi"));
        MirrorClient.resetForTest();
        // Visible Mirror UI allowed
        MirrorIpc.MirrorStatusSnap vis = new MirrorIpc.MirrorStatusSnap();
        vis.uiVisible = true;
        MirrorClient.applyRemoteStatus(vis, 21_000L);
        assertTrue("open Mirror UI allowed",
                MirrorClient.shouldAcceptBroadcast(25_000L, true, true, false, "192.168.1.99", null, null, "wifi"));

        // MirrorSignal bounds & outbound candidate filtering
        assertEquals(65536, MirrorSignal.MAX_FRAME_BYTES);
        assertTrue(MirrorSignal.shouldSendCandidate("candidate:1 1 udp 2122260223 192.168.1.15 51234 typ host", "192.168.1.15"));
        assertFalse("off-interface VPN/cellular host IP must not be leaked",
                MirrorSignal.shouldSendCandidate("candidate:2 1 udp 2122260223 10.99.0.2 51234 typ host", "192.168.1.15"));
        assertTrue("mDNS candidate allowed",
                MirrorSignal.shouldSendCandidate("candidate:3 1 udp 2122260223 abcdef12-3456.local 51234 typ host", "192.168.1.15"));

        // MirrorEnd exponential auto-gap & null safety
        MirrorEnd end = new MirrorEnd(null);
        assertEquals(3_000L, end.autoGapMs(false, 0));
        assertEquals(10_000L, end.autoGapMs(false, 1));
        assertEquals(20_000L, end.autoGapMs(false, 2));
        assertEquals(30_000L, end.autoGapMs(false, 3));
        assertEquals("Error", MirrorEnd.statusTitle(null));

        // MirrorWebHost escapes JS line terminators U+2028 / U+2029
        String quoted = MirrorWebHost.jsQuote("a\u2028b\u2029c");
        assertFalse(quoted.contains("\u2028"));
        assertFalse(quoted.contains("\u2029"));
        assertTrue(quoted.contains("\\u2028") && quoted.contains("\\u2029"));
    }

    @Test
    public void scanSetupPreviewPlaneRemoveLockedFieldsAndDialogDecoding() throws Exception {
        // Preview sync where only PlaneRemove is editable (not cacheable mode sync): PlaneRemove must still appear!
        JSONObject previewSync = new JSONObject("{\"Projection\":{\"UIState\":2,\"Value\":0,\"Options\":[]},"
                + "\"PlaneRemove\":{\"UIState\":1,\"Value\":true,\"Options\":[0,1]}}");
        assertFalse(ScanSetup.isCacheableModeSync(previewSync));
        ScanSetup preview = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, previewSync, null, true);
        assertTrue("preview mode exposes PlaneRemove from latestSync", preview.hasPlaneRemove());
        assertTrue(preview.params().getJSONObject("DicDatas").getBoolean(String.valueOf(ScanSetup.K_PLANE_REMOVE)));

        // Locked ScanType and VoxelSize remain in params() even when UIState == UI_LOCKED
        JSONObject lockedBlue = new JSONObject(ScanSetupTest.SYNC_BLUE_LASER);
        lockedBlue.getJSONObject("ScanType").put("UIState", ScanSetup.UI_LOCKED).put("Value", 2);
        lockedBlue.getJSONObject("VoxelSize").put("UIState", ScanSetup.UI_LOCKED).put("Value", 0.35);
        ScanSetup locked = new ScanSetup(ScanSetupTest.RAPTOR_PRO_MAX, null, lockedBlue, null, false);
        JSONObject d = locked.params().getJSONObject("DicDatas");
        assertEquals("locked ScanType preserved in params()", 2, d.getInt(String.valueOf(ScanSetup.K_SCAN_TYPE)));
        assertEquals("locked VoxelSize preserved in params()", 0.35, d.getDouble(String.valueOf(ScanSetup.K_VOXEL_SIZE)), 1e-6);

        // ScanSetupDialog decodes Base64, JSONArray, and Number StateMachineState + numeric truthy flags
        String b64 = Base64.getEncoder().encodeToString(new byte[]{2, 0});
        assertArrayEquals(new byte[]{2, 0}, ScanSetupDialog.decodeStateMachineBytes(b64));
        assertArrayEquals(new byte[]{2, 1}, ScanSetupDialog.decodeStateMachineBytes(new JSONArray("[2, 1]")));
        assertArrayEquals(new byte[]{2}, ScanSetupDialog.decodeStateMachineBytes(2));

        JSONObject pc = new JSONObject().put("ScanStatus", 0).put("ScanParamsModifyRange", 1)
                .put("SupportedScanConfig", "{}").put("StateMachineState", new JSONArray("[2, 0]"));
        assertTrue(ScanSetupDialog.isPcOnNewScanPage(pc));

        JSONObject ctrl = new JSONObject().put("ScanStatus", 2).put("RgbRenderSupport", 1).put("RgbExpValue", 400);
        assertTrue("RgbRenderSupport + RgbExpValue enables controls", ScanSetupDialog.controlsAvailableFor(ctrl));
    }

    // ------------------------------------------------------------------ 5. LogExport, CrashRecord, LogProvider, Markdown & CI

    @Test
    public void logExportRedactsNestedJsonObjectsBracketArraysIpv4InIpv6AndMacSnKeys() throws Exception {
        Map<String, String> ips = new LinkedHashMap<>();

        // Object under secret key & array containing ']' under client_list
        String line = "{\"t\":1.5,\"kind\":\"test\",\"secret\":{\"nested\":\"top_secret\",\"arr\":[1,2]},"
                + "\"client_list\":[\"host[1]\",\"DESKTOP-99\"],\"wifi_mac\":\"aa:bb:cc:dd:ee:ff\","
                + "\"peer_sn\":\"SN-999\",\"vs_sn\":3,\"routerSsidBm\":\"MyRouter\",\"staRssiDbm\":-55,"
                + "\"msg\":\"{\\\"credentials\\\":{\\\"token\\\":\\\"deepTok\\\"},\\\"arr\\\":[\\\"x]y\\\"]}\"}";
        String out = LogExport.redact(line, ips);
        assertFalse(out, out.contains("top_secret") || out.contains("DESKTOP-99")
                || out.contains("aa:bb:cc") || out.contains("SN-999")
                || out.contains("MyRouter") || out.contains("deepTok"));
        JSONObject parsed = new JSONObject(out);
        assertEquals("(hidden)", parsed.getString("secret"));
        assertEquals("(hidden)", parsed.getString("client_list"));
        assertEquals("(hidden)", parsed.getString("wifi_mac"));
        assertEquals("(hidden)", parsed.getString("peer_sn"));
        assertEquals(3, parsed.getInt("vs_sn"));
        assertEquals("(hidden)", parsed.getString("routerSsidBm"));
        assertEquals(-55, parsed.getInt("staRssiDbm"));
        JSONObject inner = new JSONObject(parsed.getString("msg"));
        assertEquals("(hidden)", inner.getString("credentials"));

        // IPv4-embedded IPv6 must not leak the IPv6 prefix
        String ipv6Emb = LogExport.redact("a=2001:db8::192.168.1.42 b=::ffff:10.0.0.5", new LinkedHashMap<>());
        assertEquals("a=ip1 b=ip2", ipv6Emb);

        // CrashRecord scrubs IPv4-in-IPv6, dash-MAC, hostnames, and namespaces :mirror records independently
        String scrubbed = CrashRecord.scrub("peer 2001:db8::192.168.1.42 dev AA-BB-CC-DD-EE-FF host=workstation.lan", Collections.emptyList());
        assertFalse(scrubbed, scrubbed.contains("2001:db8") || scrubbed.contains("192.168")
                || scrubbed.contains("AA-BB") || scrubbed.contains("workstation.lan"));
        assertEquals("mirror-", CrashRecord.recordPrefixForProcess("com.crroar.bridge:mirror"));
        assertEquals("", CrashRecord.recordPrefixForProcess("com.crroar.bridge"));

        File runsDir = tmp.newFolder("runs");
        for (int i = 1; i <= 3; i++) {
            File f = new File(runsDir, (1000 + i) + ".json");
            Files.write(f.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            f.setLastModified(1000L * i);
        }
        for (int i = 1; i <= 6; i++) {
            File f = new File(runsDir, "mirror-" + (2000 + i) + ".json");
            Files.write(f.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            f.setLastModified(10_000L + 1000L * i);
        }
        CrashRecord.prune(runsDir, "mirror-");
        assertTrue("main crash records must not be evicted by :mirror pruning", new File(runsDir, "1001.json").isFile());
        assertTrue(new File(runsDir, "1002.json").isFile());
        assertTrue(new File(runsDir, "1003.json").isFile());
        File[] mirrorLeft = runsDir.listFiles((d, n) -> n.startsWith("mirror-") && n.endsWith(".json"));
        assertNotNull(mirrorLeft);
        assertEquals(CrashRecord.KEEP, mirrorLeft.length);
    }

    @Test
    public void logProviderValidationAndMarkdownSafety() throws Exception {
        File exports = tmp.newFolder("exports");
        File valid = new File(exports, "crroar-log-20261229-0100.zip");
        Files.write(valid.toPath(), new byte[]{0x50, 0x4B, 0x05, 0x06});
        File outside = new File(exports.getParentFile(), "secret.zip");
        Files.write(outside.toPath(), new byte[]{0x50, 0x4B, 0x05, 0x06});
        File txt = new File(exports, "note.txt");
        Files.write(txt.toPath(), "hi".getBytes(StandardCharsets.UTF_8));

        assertEquals(valid.getCanonicalFile(), LogProvider.validateExportFile(exports, valid.getName()).getCanonicalFile());
        assertNull(LogProvider.validateExportFile(exports, "../secret.zip"));
        assertNull(LogProvider.validateExportFile(exports, ".hidden.zip"));
        assertNull(LogProvider.validateExportFile(exports, "sub/a.zip"));
        assertNull(LogProvider.validateExportFile(exports, "note.txt"));
        assertNull(LogProvider.validateExportFile(exports, "missing.zip"));
        assertTrue(LogProvider.isReadOnlyMode("r"));
        assertFalse(LogProvider.isReadOnlyMode("w"));
        assertFalse(LogProvider.isReadOnlyMode("rw"));
        assertFalse(LogProvider.isReadOnlyMode(null));

        assertTrue(Markdown.parse(null).isEmpty());
        assertTrue(Markdown.parse("").isEmpty());
        List<Markdown.Block> blocks = Markdown.parse("# Title\n\n- item `code` foo__bar__baz\n\n```java\nint x = 1;\n```");
        assertEquals(3, blocks.size());
        assertEquals('h', blocks.get(0).type);
        assertEquals('b', blocks.get(1).type);
        assertEquals('c', blocks.get(2).type);
    }

    @Test
    public void workflowsHandleAndroid37Point0AndIsolateReleaseSigningSecrets() throws Exception {
        File root = new File("../..");
        String ci = read(new File(root, ".github/workflows/ci.yml"));
        String rel = read(new File(root, ".github/workflows/release.yml"));
        assertTrue("ci.yml checks android-37.0", ci.contains("android-37.0"));
        assertTrue("ci.yml tests changelog.py", ci.contains(".github/scripts/changelog.py"));
        assertTrue("release.yml checks android-37.0", rel.contains("android-37.0"));
        int testStep = rel.indexOf(":CRROAR:testDebugUnitTest :CRROAR:lintDebug");
        int secretRef = rel.indexOf("secrets.CRROAR_KEYSTORE_BASE64");
        assertTrue("unit tests and lint must run BEFORE decoding keystore secrets", testStep > 0 && secretRef > testStep);
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
