package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Multi-scanner & multi-device compatibility checks:
 * - Normal CR-Scan Raptor (0x06A8), Raptor X (0x0C00), Raptor Pro (0x0C03), and strict non-regression on Raptor Pro Max (0x0C11)
 * - Descriptor-driven UVC auto-inference for unknown Orbbec PIDs (3-VC stereo, dual-VS Sermoon, single-IR)
 * - In-app custom scanners.json validation, selectable model picker list, and diagnostic suggestedModelEntry round-trip
 * - Non-Pixel USB Ethernet interface classification (enx* / enp*)
 */
public class MultiDeviceCompatTest {
    private static JSONObject doc() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File("../../models/scanners.json").toPath()),
                StandardCharsets.UTF_8));
    }

    private static UsbDesc.Profile prof(String fcc, int w, int h, int fps) {
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = fcc; p.width = w; p.height = h; p.fps = fps;
        return p;
    }

    private static UsbDesc.Vc vc(int iface, int... vsIfaces) {
        UsbDesc.Vc v = new UsbDesc.Vc();
        v.iface = iface;
        for (int s : vsIfaces) v.vsIfaces.add(s);
        return v;
    }

    private static UsbDesc.Vs vs(int iface, UsbDesc.Profile... profiles) {
        UsbDesc.Vs s = new UsbDesc.Vs();
        s.iface = iface;
        for (UsbDesc.Profile p : profiles) s.profiles.add(p);
        return s;
    }

    private static Map<String, String> roleMap(List<Bridge.Role> roles) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Bridge.Role r : roles) m.put(r.name, r.vc + ":" + r.vsIndex);
        return m;
    }

    @Test
    public void normalRaptorAndFamilyTuneIrWithoutRegressingProMax() throws Exception {
        JSONObject d = doc();
        // Normal CR-Scan Raptor (0x06A8): PTS enabled, q94 full / q97 binned, keeps RLE 10107 fw gate & default pre-stream props
        ScannerModel raptor = ScannerModel.forPid(d, 0x06A8);
        assertEquals("CR-Scan Raptor", raptor.name);
        assertEquals("unverified", raptor.status);
        assertTrue(raptor.ptsTimestamps);
        assertEquals(94, raptor.irJpegQuality);
        assertEquals(97, raptor.irJpegQualityBinned);
        assertEquals(94, raptor.irJpegQualityFor(1280, 800));
        assertEquals(97, raptor.irJpegQualityFor(960, 600));
        assertFalse(raptor.irPreStreamProps.isEmpty());
        assertFalse(raptor.synthAllowed("RLE ", "1.0.9"));
        assertTrue(raptor.synthAllowed("RLE ", "1.1.7"));
        assertTrue(raptor.synthAllowed("RLE ", "1.3.8"));

        // Raptor X (0x0C00) and Raptor Pro (0x0C03): inherit PTS + q94/q97, and allow BlockStdDev RLE on 1.0.x firmware
        for (int pid : new int[]{0x0C00, 0x0C03}) {
            ScannerModel m = ScannerModel.forPid(d, pid);
            assertTrue(m.name, m.ptsTimestamps);
            assertEquals(m.name, 94, m.irJpegQuality);
            assertEquals(m.name, 97, m.irJpegQualityBinned);
            assertTrue(m.name + " allows RLE on 1.0.0", m.synthAllowed("RLE ", "1.0.0"));
            assertTrue(m.name + " allows RLE on null fw", m.synthAllowed("RLE ", null));
        }

        // Strict non-regression check on CR-Scan Raptor Pro Max (0x0C11)
        ScannerModel proMax = ScannerModel.forPid(d, 0x0C11);
        assertEquals("verified", proMax.status);
        assertTrue(proMax.ptsTimestamps);
        assertTrue(proMax.irPreStreamProps.isEmpty());
        assertEquals(94, proMax.irJpegQuality);
        assertEquals(97, proMax.irJpegQualityBinned);
        assertTrue(proMax.externalPower);
        assertTrue(proMax.synthAllowed("RLE ", "1.0.0"));
        assertEquals(50, proMax.fpsCap(1920, 1200));
        assertEquals(60, proMax.fpsCap(1520, 1200));
        assertEquals(60, proMax.fpsCap(1320, 1040));
        assertEquals(30, proMax.fpsCap(1280, 800));
        assertEquals(30, proMax.fpsCap(960, 600));
    }

    @Test
    public void unknownScannerAutoInfersStereoThreeVcLayoutEvenWithEmptyNames() throws Exception {
        ScannerModel unk = ScannerModel.forPid(doc(), 0x0C99);
        assertNull(unk.interfaces);

        UsbDesc desc = new UsbDesc();
        desc.vid = 0x2BC5;
        desc.pid = 0x0C99;
        desc.vcs.put(0, vc(0, 1));
        desc.vcs.put(2, vc(2, 3));
        desc.vcs.put(4, vc(4, 5));
        desc.vss.put(1, vs(1, prof("Y14 ", 1280, 800, 30), prof("GREY", 1920, 1200, 50)));
        desc.vss.put(3, vs(3, prof("GREY", 1920, 1200, 50), prof("MJPG", 1280, 800, 20)));
        desc.vss.put(5, vs(5, prof("MJPG", 1280, 800, 30), prof("YUYV", 1280, 800, 10)));

        // Phone USB stack returns empty interface names
        Map<Integer, String> names = new LinkedHashMap<>();
        names.put(0, "");
        names.put(2, "");
        names.put(4, "");
        Map<Integer, Integer> vsCount = new LinkedHashMap<>();
        vsCount.put(0, 1); vsCount.put(2, 1); vsCount.put(4, 1);
        Map<String, String> how = new LinkedHashMap<>();

        List<Bridge.Role> roles = unk.resolveRoles(names, vsCount, desc, how);
        Map<String, String> rm = roleMap(roles);
        assertEquals("0:0", rm.get("depth"));
        assertEquals("0:0", rm.get("ir_r"));
        assertEquals("2:0", rm.get("ir_l"));
        assertEquals("2:0", rm.get("ir"));
        assertEquals("4:0", rm.get("color"));
        assertEquals("auto:desc", how.get("ir_l"));
        assertEquals("auto:desc", how.get("ir_r"));
        assertEquals("auto:desc", how.get("color"));

        // With partial interface names ("Orbbec Depth", "Orbbec IR", "Orbbec RGB"), autoRules + desc complement each other
        Map<Integer, String> partialNames = new LinkedHashMap<>();
        partialNames.put(0, "Orbbec Depth");
        partialNames.put(2, "Orbbec IR");
        partialNames.put(4, "Orbbec RGB");
        Map<String, String> how2 = new LinkedHashMap<>();
        Map<String, String> rm2 = roleMap(unk.resolveRoles(partialNames, vsCount, desc, how2));
        assertEquals("0:0", rm2.get("depth"));
        assertEquals("0:0", rm2.get("ir_r"));
        assertEquals("2:0", rm2.get("ir_l"));
        assertEquals("2:0", rm2.get("ir"));
        assertEquals("4:0", rm2.get("color"));
        assertEquals("auto:Orbbec Depth", how2.get("depth"));
        assertEquals("auto:Orbbec IR", how2.get("ir"));
        assertEquals("auto:desc", how2.get("ir_l"));
        assertEquals("auto:desc", how2.get("ir_r"));
    }

    @Test
    public void unknownScannerAutoInfersDualVsSingleVcAndSingleIrLayouts() throws Exception {
        ScannerModel unk = ScannerModel.forPid(doc(), 0x0C98);

        // Dual-VS single-VC layout (Sermoon X1 style: VC0 -> VS1 + VS2 GREY, VC3 -> VS4 MJPG)
        UsbDesc dual = new UsbDesc();
        dual.vcs.put(0, vc(0, 1, 2));
        dual.vcs.put(3, vc(3, 4));
        dual.vss.put(1, vs(1, prof("GREY", 1600, 1200, 60)));
        dual.vss.put(2, vs(2, prof("GREY", 1600, 1200, 60)));
        dual.vss.put(4, vs(4, prof("MJPG", 1920, 1200, 30)));
        Map<Integer, String> names = new HashMap<>();
        names.put(0, ""); names.put(3, "");
        Map<Integer, Integer> vsCount = new HashMap<>();
        vsCount.put(0, 2); vsCount.put(3, 1);

        Map<String, String> rm = roleMap(unk.resolveRoles(names, vsCount, dual, null));
        assertEquals("0:0", rm.get("ir_l"));
        assertEquals("0:1", rm.get("ir_r"));
        assertEquals("0:0", rm.get("ir"));
        assertEquals("3:0", rm.get("color"));

        // Known model (0x0C11) ALWAYS uses its explicit table and never runs auto-inference
        ScannerModel proMax = ScannerModel.forPid(doc(), 0x0C11);
        Map<Integer, String> pmNames = new LinkedHashMap<>();
        pmNames.put(0, ""); pmNames.put(2, ""); pmNames.put(4, "");
        Map<String, String> pmHow = new LinkedHashMap<>();
        proMax.resolveRoles(pmNames, null, dual, pmHow);
        for (String src : pmHow.values()) assertEquals("table", src);
    }

    @Test
    public void overrideValidationSelectableModelsAndSuggestedEntryRoundTrip() throws Exception {
        JSONObject base = doc();

        // Selectable models exclude unsupported standalone scanners and place verified scanners first
        List<ScannerModel.Choice> choices = ScannerModel.selectableModels(base);
        assertTrue(choices.size() >= 10);
        assertEquals("verified", choices.get(0).status);
        boolean sawRaptor = false, sawProMax = false;
        for (ScannerModel.Choice c : choices) {
            assertFalse("unsupported scanner must not appear in picker: " + c.key, "unsupported".equals(c.status));
            if ("0x06A8".equals(c.key)) sawRaptor = true;
            if ("0x0C11".equals(c.key)) sawProMax = true;
        }
        assertTrue(sawRaptor && sawProMax);

        // Valid custom override inheriting a bundled model validates cleanly
        String validInherit = "{\"models\":{\"0x0C99\":{\"inherit\":\"0x06A8\",\"name\":\"Custom Raptor\"}}}";
        assertNull(ScannerModel.validateOverrideJson(validInherit, base));

        // Invalid overrides are rejected with clear error messages
        assertNotNull(ScannerModel.validateOverrideJson("", base));
        assertNotNull(ScannerModel.validateOverrideJson("{not-json", base));
        assertNotNull(ScannerModel.validateOverrideJson("{\"unrelated\":true}", base));
        assertNotNull(ScannerModel.validateOverrideJson("{\"models\":{\"badpid\":{}}}", base));
        assertNotNull(ScannerModel.validateOverrideJson("{\"models\":{\"0x0C99\":{\"inherit\":\"0x0C99\"}}}", base));
        assertNotNull(ScannerModel.validateOverrideJson("{\"auto_interfaces\":[{\"match\":\"[bad-regex\",\"streams\":[\"ir\"]}]}", base));

        // Suggested model entry from ScannerDiagnostics round-trips cleanly through validateOverrideJson
        UsbDesc desc = new UsbDesc();
        desc.vid = 0x2BC5; desc.pid = 0x0C77;
        desc.vcs.put(0, vc(0, 1)); desc.vcs.put(2, vc(2, 3)); desc.vcs.put(4, vc(4, 5));
        desc.vss.put(1, vs(1, prof("Y14 ", 1280, 800, 30), prof("GREY", 1280, 800, 30)));
        desc.vss.put(3, vs(3, prof("GREY", 1280, 800, 30)));
        desc.vss.put(5, vs(5, prof("MJPG", 1280, 800, 30)));
        UsbDesc.Hid hid = new UsbDesc.Hid();
        hid.iface = 6; hid.endpoint = 0x86; hid.maxPacket = 256;
        desc.hids.add(hid);

        JSONObject suggested = ScannerDiagnostics.buildSuggestedModelEntry(0x0C77, "CR-Scan Test", desc, null, null);
        assertEquals("0x0C77", suggested.getString("pid"));
        JSONObject entry = suggested.getJSONObject("entry");
        assertEquals("CR-Scan Test", entry.getString("name"));
        assertEquals(6, entry.getJSONObject("imu").getInt("hid_interface"));
        assertEquals(2, entry.getJSONObject("interfaces").getInt("ir_l"));
        assertEquals(0, entry.getJSONObject("interfaces").getInt("ir_r"));
        assertEquals(4, entry.getJSONObject("interfaces").getInt("color"));

        JSONObject wrapped = new JSONObject().put("models", new JSONObject().put("0x0C77", entry));
        assertNull("Suggested entry must be a valid importable scanners.json override",
                ScannerModel.validateOverrideJson(wrapped.toString(), base));
    }

    @Test
    public void gvcpRecognizesModernUsbEthernetInterfaceNames() {
        assertEquals("eth", Gvcp.kind("eth0"));
        assertEquals("eth", Gvcp.kind("usb0"));
        assertEquals("eth", Gvcp.kind("rndis0"));
        assertEquals("eth", Gvcp.kind("enx001122334455"));
        assertEquals("eth", Gvcp.kind("enp0s20u1"));
        assertEquals("wifi", Gvcp.kind("wlan0"));
        assertEquals("p2p", Gvcp.kind("p2p-wlan0-0"));
        assertEquals("other", Gvcp.kind("rmnet0"));
    }
}
