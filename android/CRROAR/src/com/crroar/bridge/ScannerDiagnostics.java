package com.crroar.bridge;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds a structured, secret-free JSON snapshot of the attached scanner, USB/UVC descriptors,
 * Extension Unit controls, matched model configuration, and live bridge runtime telemetry for
 * diagnostic log exports ({@code scanner-diagnostics.json}).
 *
 * Strictly excludes credentials, passwords/passphrases, Wi-Fi SSIDs/BSSIDs, MAC addresses,
 * serial numbers, PC hostnames, and IP addresses.
 */
final class ScannerDiagnostics {
    private ScannerDiagnostics() {}

    static String buildJson(Context ctx) {
        try {
            return build(ctx).toString(2);
        } catch (Throwable e) {
            try {
                return new JSONObject()
                        .put("schema", 1)
                        .put("error", e.getClass().getSimpleName())
                        .toString(2);
            } catch (Exception ignored) {
                return "{}";
            }
        }
    }

    static JSONObject build(Context ctx) throws JSONException {
        JSONObject root = new JSONObject();
        root.put("schema", 1);
        root.put("generatedAtMs", System.currentTimeMillis());
        root.put("app", buildAppInfo());

        Bridge b = BridgeService.current();
        Otter o = b != null ? b.otter : null;
        UsbDevice dev = o != null ? o.dev : findAttachedOrbbec(ctx);

        File descFile = ctx != null ? new File(ctx.getFilesDir(), "otter_descriptors.bin") : null;
        byte[] savedRaw = null;
        if (o == null && descFile != null && descFile.isFile() && descFile.length() > 0 && descFile.length() <= 256 * 1024) {
            try { savedRaw = Files.readAllBytes(descFile.toPath()); } catch (Exception ignored) { }
        }
        UsbDesc desc = o != null ? o.desc : null;
        if (desc == null && savedRaw != null) {
            UsbDesc parsed = UsbDesc.parse(savedRaw);
            if (dev == null || (parsed.vid == dev.getVendorId() && parsed.pid == dev.getProductId())) {
                desc = parsed;
            }
        }
        int rawBytes = (o != null || desc != null) && descFile != null && descFile.isFile()
                ? (int) Math.min(descFile.length(), 256 * 1024) : 0;

        root.put("usb", buildUsbInfo(dev, desc, o != null && !o.isClosed(), rawBytes));
        root.put("probe", buildProbeInfo(o));
        if (desc != null) root.put("uvc", buildUvcInfo(desc));

        ScannerModel m = null;
        List<Bridge.Role> roles = null;
        Map<String, String> roleSource = null;
        if (b != null && o != null) {
            m = b.model;
            roles = b.roles;
            roleSource = b.roleSource;
        } else if (ctx != null && dev != null) {
            m = ScannerModel.forPid(ScannerModel.loadDocument(ctx, ctx.getFilesDir()), dev.getProductId());
        } else if (ctx != null && desc != null && desc.pid > 0) {
            m = ScannerModel.forPid(ScannerModel.loadDocument(ctx, ctx.getFilesDir()), desc.pid);
        }
        if (m != null) root.put("model", buildModelInfo(m, roles, roleSource));
        int pid = dev != null ? dev.getProductId() : (desc != null ? desc.pid : 0);
        if (desc != null && pid > 0) {
            String prod = dev != null ? dev.getProductName() : null;
            root.put("suggestedModelEntry", buildSuggestedModelEntry(pid, prod, desc, roles, m));
        }

        List<int[]> effList = (b != null && o != null) ? b.profiles.effective : null;
        if (effList != null) {
            JSONArray eff = new JSONArray();
            for (int[] e : effList) {
                eff.put(Bridge.sensorName(e[0]) + " " + Bridge.obFormatName(e[1]) + " " + e[2] + "x" + e[3] + "<=" + e[4]);
            }
            root.put("effectiveProfiles", eff);
        }

        root.put("runtime", buildRuntimeInfo(ctx, b));
        return root;
    }

    private static JSONObject buildAppInfo() throws JSONException {
        JSONObject j = new JSONObject();
        j.put("name", "CR-ROAR");
        j.put("versionName", BuildConfig.VERSION_NAME);
        j.put("versionCode", BuildConfig.VERSION_CODE);
        j.put("commit", BuildConfig.GIT_COMMIT);
        j.put("debug", BuildConfig.DEBUG);
        j.put("playServicesRequired", false);
        j.put("androidRelease", Build.VERSION.RELEASE);
        j.put("androidSdk", Build.VERSION.SDK_INT);
        j.put("manufacturer", Build.MANUFACTURER);
        j.put("model", Build.MODEL);
        j.put("soc", Dash.SOC);
        j.put("cpuCores", Runtime.getRuntime().availableProcessors());
        return j;
    }

    private static UsbDevice findAttachedOrbbec(Context ctx) {
        if (ctx == null) return null;
        try {
            UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
            if (um == null) return null;
            for (UsbDevice d : um.getDeviceList().values()) {
                if (Otter.isOrbbec(d)) return d;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static JSONObject buildUsbInfo(UsbDevice dev, UsbDesc desc, boolean liveOpen, int rawBytes) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("attached", dev != null);
        j.put("liveOpen", liveOpen);
        int vid = dev != null ? dev.getVendorId() : (desc != null ? desc.vid : 0);
        int pid = dev != null ? dev.getProductId() : (desc != null ? desc.pid : 0);
        if (vid > 0) j.put("vid", String.format(Locale.US, "0x%04X", vid));
        if (pid > 0) j.put("pid", String.format(Locale.US, "0x%04X", pid));
        if (desc != null && desc.bcdUsb > 0) {
            j.put("bcdUsb", String.format(Locale.US, "0x%04X", desc.bcdUsb));
            j.put("usbSpeed", Dash.usbSuper(desc) ? "USB 3 SuperSpeed" : "USB 2 High-Speed");
        }
        if (rawBytes > 0) j.put("rawDescriptorBytes", rawBytes);
        if (dev != null) {
            j.put("manufacturerName", dev.getManufacturerName());
            j.put("productName", dev.getProductName());
            j.put("deviceClass", dev.getDeviceClass());
            j.put("deviceSubclass", dev.getDeviceSubclass());
            j.put("deviceProtocol", dev.getDeviceProtocol());
            JSONArray ifaces = new JSONArray();
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface ui = dev.getInterface(i);
                JSONObject ij = new JSONObject();
                ij.put("id", ui.getId());
                ij.put("altSetting", ui.getAlternateSetting());
                ij.put("class", ui.getInterfaceClass());
                ij.put("subclass", ui.getInterfaceSubclass());
                ij.put("protocol", ui.getInterfaceProtocol());
                if (ui.getName() != null) ij.put("name", ui.getName());
                JSONArray eps = new JSONArray();
                for (int k = 0; k < ui.getEndpointCount(); k++) {
                    UsbEndpoint ep = ui.getEndpoint(k);
                    JSONObject ej = new JSONObject();
                    ej.put("addr", String.format(Locale.US, "0x%02X", ep.getAddress()));
                    ej.put("type", endpointTypeName(ep.getType()));
                    ej.put("dir", ep.getDirection() == UsbConstants.USB_DIR_IN ? "in" : "out");
                    ej.put("maxPacketSize", ep.getMaxPacketSize());
                    eps.put(ej);
                }
                ij.put("endpoints", eps);
                ifaces.put(ij);
            }
            j.put("interfaces", ifaces);
        }
        return j;
    }

    private static String endpointTypeName(int type) {
        switch (type) {
            case UsbConstants.USB_ENDPOINT_XFER_CONTROL: return "ctrl";
            case UsbConstants.USB_ENDPOINT_XFER_ISOC: return "isoc";
            case UsbConstants.USB_ENDPOINT_XFER_BULK: return "bulk";
            case UsbConstants.USB_ENDPOINT_XFER_INT: return "intr";
            default: return "type" + type;
        }
    }

    private static JSONObject buildProbeInfo(Otter o) throws JSONException {
        JSONObject j = new JSONObject();
        if (o == null) return j;
        j.put("firmware", o.fwVersion);
        j.put("hardware", o.hwVersion);
        j.put("sdk", o.sdkVersion);
        j.put("depthChip", o.depthChip);
        j.put("systemChip", o.systemChip);
        if (o.deviceType >= 0) j.put("deviceType", o.deviceType);
        j.put("versionName", o.versionName);
        UsbDesc.Xu xu = o.activeXu();
        if (xu != null) {
            JSONObject xj = new JSONObject();
            xj.put("vcIface", xu.vcIface);
            xj.put("unitId", xu.unitId);
            xj.put("guid", xu.guidStr());
            xj.put("numControls", xu.numControls);
            JSONObject lens = new JSONObject();
            for (Map.Entry<Integer, Integer> e : o.xuLengths().entrySet()) {
                lens.put(String.valueOf(e.getKey()), e.getValue());
            }
            xj.put("controlLengths", lens);
            j.put("activeXu", xj);
        }
        return j;
    }

    /** Pure-JVM UVC descriptor summary (safe to unit-test without Android framework). */
    static JSONObject buildUvcInfo(UsbDesc desc) throws JSONException {
        JSONObject j = new JSONObject();
        JSONArray vcs = new JSONArray();
        for (UsbDesc.Vc vc : desc.vcs.values()) {
            JSONObject vj = new JSONObject();
            vj.put("iface", vc.iface);
            vj.put("bcdUvc", String.format(Locale.US, "0x%04X", vc.bcdUvc));
            JSONArray vsList = new JSONArray();
            for (int n : vc.vsIfaces) vsList.put(n);
            vj.put("vsIfaces", vsList);
            vj.put("ctId", vc.ctId);
            vj.put("ctControls", String.format(Locale.US, "0x%X", vc.ctControls));
            vj.put("puId", vc.puId);
            vj.put("puControls", String.format(Locale.US, "0x%X", vc.puControls));
            JSONArray xus = new JSONArray();
            for (UsbDesc.Xu x : vc.xus) {
                JSONObject xj = new JSONObject();
                xj.put("unitId", x.unitId);
                xj.put("guid", x.guidStr());
                xj.put("numControls", x.numControls);
                xus.put(xj);
            }
            vj.put("xus", xus);
            vcs.put(vj);
        }
        j.put("videoControl", vcs);

        JSONArray vss = new JSONArray();
        for (UsbDesc.Vs vs : desc.vss.values()) {
            JSONObject sj = new JSONObject();
            sj.put("iface", vs.iface);
            sj.put("endpoint", vs.endpoint >= 0 ? String.format(Locale.US, "0x%02X", vs.endpoint) : null);
            sj.put("maxPacket", vs.maxPacket);
            JSONArray profs = new JSONArray();
            for (UsbDesc.Profile p : vs.profiles) profs.put(p.toString());
            sj.put("profiles", profs);
            if (!vs.unknownFormats.isEmpty()) {
                JSONArray unk = new JSONArray();
                for (String u : vs.unknownFormats) unk.put(u);
                sj.put("unknownFormats", unk);
            }
            vss.put(sj);
        }
        j.put("videoStreaming", vss);

        JSONArray hids = new JSONArray();
        for (UsbDesc.Hid h : desc.hids) {
            JSONObject hj = new JSONObject();
            hj.put("iface", h.iface);
            hj.put("endpoint", h.endpoint >= 0 ? String.format(Locale.US, "0x%02X", h.endpoint) : null);
            hj.put("maxPacket", h.maxPacket);
            hids.put(hj);
        }
        j.put("hids", hids);
        return j;
    }

    /** Pure-JVM scanner model & stream-role summary (safe to unit-test without Android framework). */
    static JSONObject buildModelInfo(ScannerModel m, List<Bridge.Role> roles, Map<String, String> roleSource) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("key", m.key);
        j.put("name", m.name);
        j.put("status", m.status);
        j.put("known", m.known);
        j.put("source", m.source);
        j.put("externalPower", m.externalPower);
        j.put("ptsTimestamps", m.ptsTimestamps);
        j.put("imuPresent", m.imuPresent);
        j.put("irJpegQuality", m.irJpegQuality);
        j.put("irJpegQualityBinned", m.irJpegQualityBinned);
        j.put("rlePadTo", m.rlePadTo);
        JSONArray rle = new JSONArray();
        for (int v : m.rleParams) rle.put(v);
        j.put("rleParams", rle);
        JSONArray synth = new JSONArray();
        for (String s : m.irSynth) synth.put(s.trim());
        j.put("irSynth", synth);
        JSONObject ports = new JSONObject();
        for (Map.Entry<String, Integer> e : m.streamPorts.entrySet()) ports.put(e.getKey(), e.getValue());
        j.put("streamPorts", ports);
        j.put("imuPort", m.imuPort);
        if (!m.irCameraTag.isEmpty()) {
            JSONObject ct = new JSONObject();
            for (Map.Entry<String, Integer> e : m.irCameraTag.entrySet()) ct.put(e.getKey(), e.getValue());
            j.put("irCameraTag", ct);
        }
        if (roles != null) {
            JSONArray ra = new JSONArray();
            for (Bridge.Role r : roles) ra.put(r.toString());
            j.put("roles", ra);
        }
        if (roleSource != null && !roleSource.isEmpty()) {
            JSONObject rs = new JSONObject();
            for (Map.Entry<String, String> e : roleSource.entrySet()) rs.put(e.getKey(), e.getValue());
            j.put("roleSource", rs);
        }
        return j;
    }

    /**
     * Pure-JVM helper that generates a ready-to-paste, secret-free scanners.json model snippet
     * from observed UVC/HID descriptors and resolved (or auto-inferred) stream roles.
     */
    static JSONObject buildSuggestedModelEntry(int pid, String productName, UsbDesc desc,
                                               List<Bridge.Role> roles, ScannerModel cur) throws JSONException {
        JSONObject wrap = new JSONObject();
        String key = ScannerModel.normPid(pid);
        wrap.put("pid", key);
        JSONObject entry = new JSONObject();
        String name = (productName != null && !productName.trim().isEmpty())
                ? productName.trim() : (cur != null ? cur.name : "Orbbec scanner " + key);
        entry.put("name", name);
        entry.put("status", "unverified");

        List<Bridge.Role> useRoles = roles;
        if ((useRoles == null || useRoles.isEmpty()) && desc != null) {
            ScannerModel auto = ScannerModel.forPid(new JSONObject("{\"models\":{}}"), pid);
            java.util.Map<Integer, String> emptyNames = new java.util.TreeMap<>();
            java.util.Map<Integer, Integer> vsCount = new java.util.TreeMap<>();
            for (UsbDesc.Vc vc : desc.vcs.values()) {
                emptyNames.put(vc.iface, "");
                int n = 0;
                for (int vs : vc.vsIfaces) if (desc.vss.containsKey(vs)) n++;
                vsCount.put(vc.iface, Math.max(n, 1));
            }
            useRoles = auto.resolveRoles(emptyNames, vsCount, desc, null);
        }

        JSONObject ifaces = new JSONObject();
        java.util.Set<String> irFmts = new java.util.LinkedHashSet<>();
        java.util.Set<String> depthFmts = new java.util.LinkedHashSet<>();
        java.util.Set<String> colorFmts = new java.util.LinkedHashSet<>();
        if (useRoles != null) {
            for (Bridge.Role r : useRoles) {
                if (r.vsIndex > 0) {
                    JSONArray pair = new JSONArray();
                    pair.put(r.vc);
                    pair.put(r.vsIndex);
                    ifaces.put(r.name, pair);
                } else {
                    ifaces.put(r.name, r.vc);
                }
                UsbDesc.Vs vs = desc != null ? desc.vsForVc(r.vc, r.vsIndex) : null;
                if (vs != null) {
                    for (UsbDesc.Profile p : vs.profiles) {
                        if (ScannerModel.isIrStream(r.name) && "GREY".equals(p.fourcc)) irFmts.add("GREY");
                        else if ("depth".equals(r.name) && ("Y14 ".equals(p.fourcc) || "Y10 ".equals(p.fourcc))) depthFmts.add(p.fourcc);
                        else if ("color".equals(r.name) && "MJPG".equals(p.fourcc)) colorFmts.add("MJPG");
                    }
                }
            }
        }
        entry.put("interfaces", ifaces);
        JSONObject adv = new JSONObject();
        JSONArray irA = new JSONArray();
        for (String f : irFmts) irA.put(f);
        if (irA.length() == 0) irA.put("GREY");
        adv.put("ir", irA);
        JSONArray colA = new JSONArray();
        for (String f : colorFmts) colA.put(f);
        if (colA.length() == 0) colA.put("MJPG");
        adv.put("color", colA);
        JSONArray depA = new JSONArray();
        for (String f : depthFmts) depA.put(f);
        adv.put("depth", depA);
        entry.put("advertise", adv);

        JSONObject imu = new JSONObject();
        boolean hasHid = desc != null && !desc.hids.isEmpty();
        imu.put("present", hasHid);
        if (hasHid) imu.put("hid_interface", desc.hids.get(0).iface);
        entry.put("imu", imu);

        wrap.put("entry", entry);
        return wrap;
    }

    private static JSONObject buildRuntimeInfo(Context ctx, Bridge b) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("bridgeRunning", b != null && b.running);
        if (ctx != null) {
            File dir = ctx.getFilesDir();
            String ov = ScannerModel.readModelPidOverride(dir);
            if (!ov.isEmpty()) j.put("modelPidOverride", ov);
            j.put("hasCustomScannersJson", new File(dir, ScannerModel.LOCAL).isFile());
        }
        if (b != null) {
            j.put("scannerReady", b.scannerReady);
            j.put("usbOpening", b.usbOpening);
            String usbErr = b.lastUsbError;
            if (usbErr != null) j.put("lastUsbError", usbErr);
            String locked = b.lockedAdvertise;
            j.put("advertisePolicy", locked != null ? locked : b.effectiveAdvertise());
            j.put("workMode", b.profiles.workMode);
            j.put("fpsMode", b.fpsMode());
            j.put("bigUsbXfers", b.bigUsbXfers());
            JSONObject gate = new JSONObject();
            gate.put("k", b.irGate.k());
            gate.put("fixed", b.irGate.fixedMode());
            gate.put("qualityBackoff", b.irGate.qualityBackoff());
            gate.put("qStep", b.irGate.qStep());
            j.put("irGate", gate);
            JSONArray streams = new JSONArray();
            for (RtspServer srv : b.rtsp) {
                JSONObject sj = new JSONObject();
                sj.put("port", srv.port);
                sj.put("active", srv.stat.active.get());
                sj.put("profile", srv.stat.profile);
                sj.put("fpsReq", srv.stat.fps);
                sj.put("k", srv.stat.k);
                sj.put("captured", srv.stat.captured.get());
                sj.put("sent", srv.stat.sentFrames.get());
                sj.put("drops", srv.stat.drops.get());
                sj.put("skipped", srv.stat.skipped.get());
                streams.put(sj);
            }
            j.put("streams", streams);
            ImuServer imuSrv = b.imu;
            if (imuSrv != null) {
                JSONObject imu = new JSONObject();
                imu.put("clients", imuSrv.clientCount());
                imu.put("reports", imuSrv.reportCount());
                j.put("imu", imu);
            }
        }
        MirrorIpc.MirrorStatusSnap ms = MirrorClient.statusSnap();
        if (ms != null && (ms.active || ms.connecting || ms.reconnecting || ms.waitingForWifi || ms.connectCount > 0)) {
            JSONObject mj = new JSONObject();
            mj.put("active", ms.active);
            mj.put("connecting", ms.connecting);
            mj.put("reconnecting", ms.reconnecting);
            mj.put("waitingForWifi", ms.waitingForWifi);
            mj.put("decoding", ms.decoding);
            mj.put("requestedFps", ms.requestedFps);
            mj.put("kbps", ms.kbps);
            mj.put("adapt", ms.adapt);
            mj.put("fpsSetting", ms.fpsSetting);
            mj.put("resSetting", ms.resSetting);
            mj.put("aspect", ms.aspect);
            mj.put("previews", ms.previews);
            mj.put("activeProjection", ms.activeProjection);
            j.put("mirror", mj);
        }
        if (ctx != null) j.put("wifiCaps", buildWifiCaps(ctx, b));
        j.put("sessionStats", SessionStats.cur.toJson());
        return j;
    }

    @SuppressWarnings("deprecation")
    private static JSONObject buildWifiCaps(Context ctx, Bridge b) throws JSONException {
        JSONObject j = new JSONObject();
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                j.put("band5GHz", wm.is5GHzBandSupported());
                if (Build.VERSION.SDK_INT >= 30) j.put("band6GHz", wm.is6GHzBandSupported());
                if (Build.VERSION.SDK_INT >= 31) j.put("staConcurrencyLocalOnly", wm.isStaConcurrencyForLocalOnlyConnectionsSupported());
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null && wi.getFrequency() > 0) {
                    j.put("staFreqMHz", wi.getFrequency());
                    j.put("staSignalDbm", wi.getRssi());
                    j.put("staLinkMbps", wi.getLinkSpeed());
                    if (Build.VERSION.SDK_INT >= 30) j.put("staWifiStandard", wi.getWifiStandard());
                }
            }
            j.put("p2pSupported", ctx.getPackageManager().hasSystemFeature("android.hardware.wifi.direct"));
            if (b != null) j.put("p2pFreqMHz", b.p2p.freq);
        } catch (Exception ignored) {
        }
        return j;
    }
}
