package com.crroar.bridge;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Scanner profile tables and protocol state owned by the bridge:
 * <ul>
 *   <li>Raw blobs served via HostProtocol ops {@code 0x11–0x13}: {@code ExtensionInfo}, {@code 0xFC1} profiles, {@code 0xFCB} ports.</li>
 *   <li>Live {@code 0xFC3} effective-profile ceilings per work mode ({@code 0x413}) and remembered per-mode color caps.</li>
 *   <li>Raptor/Sermoon IR light-type filters ({@code 0xC5}/{@code 0xC6}), RLE parameters ({@code 0x42A}), and bridge-owned properties.</li>
 *   <li>Scanner FPS floor / Stock-Boost-Max resolution ({@link FpsChoice}).</li>
 * </ul>
 */
final class ScannerProfiles {
    static final int PROP_RLE_PARAMS = 0x42A;
    static final int PROP_LINE_SCAN_LEFT = 0xC5, PROP_LINE_SCAN_RIGHT = 0xC6, LIGHT_ALL = 0xFFFF;
    static final int PROP_DEPTH_WORK_MODE = 0x413, OP_SET_STRUCT_EXT = 28;
    static final int PROP_EFFECTIVE_PROFILES = 0xFC3;
    static final int PROP_SCANNER_ATTACHED = 111, PROP_DEVICE_STATUS = 0x91, PROP_WIFI_SECURITY = 0x42E;

    private final Bridge bridge;
    private final BridgeConfig cfg;
    private final SharedPreferences prefs;
    private final Random rnd = new Random();

    final int[] rleParams = {100, 60, 6, 15, 15};
    private volatile int rleThresholdVal = 100;
    private volatile int lightReq0 = LIGHT_ALL, lightReq1 = LIGHT_ALL;

    /** The last work mode name the scanner accepted (0x413), or null. */
    volatile String workMode;
    /** The scanner's 0xFC3 list for its current work mode (re-read at open and each 0x413 set); null = unknown. */
    volatile List<int[]> effective;

    ScannerProfiles(Bridge bridge, BridgeConfig cfg) {
        this.bridge = bridge;
        this.cfg = cfg;
        this.prefs = cfg.prefs;
    }

    void resetForModel(ScannerModel m) {
        synchronized (rleParams) {
            System.arraycopy(m.rleParams, 0, rleParams, 0, 5);
            rleThresholdVal = rleParams[0];
        }
        lightReq0 = LIGHT_ALL;
        lightReq1 = LIGHT_ALL;
        effective = null;
        workMode = null;
    }

    void clearSession() {
        effective = null;
        workMode = null;
    }

    int rleThreshold() {
        return rleThresholdVal;
    }

    // ------------------------------------------------------------------ FPS choices & floors

    private List<UsbDesc.Profile> irProfiles() {
        UsbDesc.Vs vs = bridge.vsFor("ir_l");
        if (vs == null) vs = bridge.vsFor("ir");
        return vs == null ? null : vs.profiles;
    }

    private String stockKey(int w, int h) {
        return "stock_fps_" + bridge.model.pid + "_" + w + "x" + h;
    }

    private int learnedStock(int w, int h) {
        return prefs.getInt(stockKey(w, h), 0);
    }

    FpsChoice fpsChoice() {
        List<UsbDesc.Profile> ir = irProfiles();
        return ir == null ? null : FpsChoice.shown(ir, bridge.model, this::learnedStock);
    }

    List<FpsChoice> fpsChoiceOthers() {
        List<UsbDesc.Profile> ir = irProfiles();
        return ir == null ? new ArrayList<>() : FpsChoice.others(ir, bridge.model, this::learnedStock);
    }

    int fpsFloor(int w, int h) {
        JSONObject j = cfg.streamMap();
        int explicit = j.optInt("fps_floor", 0);
        if (explicit > 0) return explicit;
        List<UsbDesc.Profile> ir = irProfiles();
        return ir == null ? 0 : FpsChoice.floor(ir, bridge.model, this::learnedStock, j.optString("fps_mode", FpsChoice.STOCK), w, h);
    }

    void noteStockFps(int w, int h, int fps) {
        ScannerModel model = bridge.model;
        if (model.stockFps(w, h) > 0 || fps <= 0 || prefs.getInt(stockKey(w, h), 0) == fps) return;
        prefs.edit().putInt(stockKey(w, h), fps).remove("stock_fps_" + model.pid).apply();
        BLog.log("stock_fps_learned", "pid", model.pid, "size", w + "x" + h, "fps", fps);
    }

    // ------------------------------------------------------------------ 0xFC1 / 0xFCB / ExtensionInfo blobs

    private static byte[] u16le(int a, int b) {
        byte[] o = new byte[4];
        Hp.putU16(o, 0, a);
        Hp.putU16(o, 2, b);
        return o;
    }

    private static void videoEntry(ByteArrayOutputStream body, int st, UsbDesc.Profile p, String obFcc) {
        byte[] e = new byte[18];
        Hp.putU16(e, 0, st);
        Hp.putU32(e, 2, p.width);
        Hp.putU32(e, 6, p.height);
        Hp.putU32(e, 10, p.fps);
        Hp.putU32(e, 14, Bridge.obFourcc(obFcc));
        body.write(e, 0, 18);
    }

    private static boolean hasNativeProfile(List<UsbDesc.Profile> all, String fourcc, int w, int h, int fps) {
        for (UsbDesc.Profile q : all) {
            if (fourcc.equals(q.fourcc) && q.width == w && q.height == h && q.fps == fps) return true;
        }
        return false;
    }

    /** 0xFC1 profile list: model fc1_order, advertise, ir_synth (if we can encode it), IMU. */
    byte[] profileListBlob() {
        ScannerModel m = bridge.model;
        Otter o = bridge.otter;
        String fw = o != null ? o.fwVersion : null;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int count = 0, hidden = 0;
        Map<String, Integer> floors = new TreeMap<>();
        Map<String, Integer> floorCache = new HashMap<>();
        Set<String> synthSkipped = new TreeSet<>();
        for (String stream : m.fc1Order) {
            UsbDesc.Vs vs = bridge.vsFor(stream);
            if (vs == null) continue;
            int st = Bridge.typeOf(stream);
            List<String> allowed = m.advertise(stream);
            for (UsbDesc.Profile p : vs.profiles) {
                if (!allowed.contains(p.fourcc)) continue;
                ScannerModel.Fmt f = m.fmt(p.fourcc);
                if (f == null || !f.fc1) continue;
                String size = p.width + "x" + p.height;
                Integer floor = floorCache.get(size);
                if (floor == null) floorCache.put(size, floor = fpsFloor(p.width, p.height));
                if (floor > 0) floors.put(size, floor);
                int cap = Bridge.isIr(st) ? m.fpsCap(p.width, p.height) : 0;
                Collection<Integer> keep = st == Bridge.ST_COLOR ? colorKeepFps(p.width, p.height) : Collections.emptySet();
                if (cap > 0 && p.fps > cap || UsbDesc.belowFpsFloor(vs.profiles, p, floor, cap, keep)) { hidden++; continue; }
                videoEntry(body, st, p, f.ob);
                count++;
                if (Bridge.isIr(st) && p.fourcc.equals("GREY")) {
                    for (String s : m.irSynth) {
                        ScannerModel.Fmt sf = m.fmt(s);
                        if (sf == null || !Bridge.IR_ENCODERS.contains(s)) continue;
                        if (allowed.contains(s) && hasNativeProfile(vs.profiles, s, p.width, p.height, p.fps)) continue;
                        if (!m.synthAllowed(s, fw)) {
                            synthSkipped.add(s.trim());
                            continue;
                        }
                        videoEntry(body, st, p, sf.ob);
                        count++;
                    }
                }
            }
        }
        if (!synthSkipped.isEmpty())
            BLog.log("fc1_synth_skipped", "model", m.key, "fw", fw, "skipped", synthSkipped.toString());
        if (cfg.imuOn(m)) {
            for (int[] a : m.accelProfiles) { byte[] e = new byte[18]; Hp.putU16(e, 0, Bridge.ST_ACCEL); Hp.putU16(e, 2, a[0]); Hp.putU16(e, 4, a[1]); body.write(e, 0, 18); count++; }
            for (int[] g : m.gyroProfiles) { byte[] e = new byte[18]; Hp.putU16(e, 0, Bridge.ST_GYRO); Hp.putU16(e, 2, g[0]); Hp.putU16(e, 4, g[1]); body.write(e, 0, 18); count++; }
        }
        if (hidden > 0) BLog.log("fc1_fps_floor", "floors", floors.toString(), "hidden", hidden, "advertised", count);
        byte[] b = body.toByteArray();
        byte[] out = Arrays.copyOf(u16le(18, count), 4 + b.length);
        System.arraycopy(b, 0, out, 4, b.length);
        return out;
    }

    byte[] portListBlob() {
        ScannerModel model = bridge.model;
        List<int[]> rows = new ArrayList<>();
        for (Bridge.Role r : bridge.presentRoles()) rows.add(new int[]{0x12, r.type, r.port});
        rows.sort((a, b) -> a[1] != b[1] ? Integer.compare(a[1], b[1]) : Integer.compare(a[2], b[2]));
        if (cfg.imuOn(model)) rows.add(Math.min(3, rows.size()), new int[]{0x11, Bridge.ST_ACCEL, model.imuPort});
        byte[] out = new byte[4 + 10 * rows.size()];
        Hp.putU16(out, 0, 10);
        Hp.putU16(out, 2, rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Hp.putU32(out, 4 + 10 * i, rows.get(i)[0]);
            Hp.putU32(out, 8 + 10 * i, rows.get(i)[1]);
            Hp.putU16(out, 12 + 10 * i, rows.get(i)[2]);
        }
        return out;
    }

    /** ExtensionInfo JSON, in the official bridge's exact format (", " and ": " separators). */
    byte[] extensionInfo() {
        Otter o = bridge.otter;
        int pid = o != null ? o.dev.getProductId() : Otter.PID_OTTER;
        String subPid = String.valueOf(pid);
        String subFw = o != null && o.fwVersion != null ? o.fwVersion
                : prefs.getString("sub_fw_" + pid, prefs.getString("sub_fw", "1.0.0"));
        String subSn = o != null ? (o.usbSerial.isEmpty() && o.versionSn != null ? o.versionSn : o.usbSerial) : "";
        ScannerModel m = bridge.model;
        String productModel = m.productModel;
        if ((productModel == null || productModel.trim().isEmpty()) && o != null) productModel = o.dev.getProductName();
        if (productModel == null || productModel.trim().isEmpty()) productModel = m.name;
        String[][] kv = {{"SubDevicePid", subPid}, {"SubFwVer", subFw}, {"ProductModel", productModel},
                {"WifiHandleDevicePid", String.valueOf(bridge.bridgePid)}, {"WifiHandleFwVer", bridge.bridgeVersion},
                {"WifiHandleSSID", bridge.wifiSsid}, {"SubDeviceSN", subSn == null ? "" : subSn},
                {"SubDeviceConnectionType", "USB3.0"}, {"WifiSecurityVersion", "1.0.0"}};
        StringBuilder sb = new StringBuilder("{\"ExtensionInfo\": {");
        for (int i = 0; i < kv.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(BLog.jsonString(kv[i][0])).append(": ").append(BLog.jsonString(kv[i][1]));
        }
        sb.append("}}");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Raw blobs served via ops 0x11/0x12/0x13, rebuilt per control connection. */
    Map<Integer, byte[]> rawBlobs() {
        Map<Integer, byte[]> m = new HashMap<>();
        m.put(Hp.PROP_EXTENSION_INFO, extensionInfo());
        m.put(0xFC1, profileListBlob());
        m.put(0xFCB, portListBlob());
        return m;
    }

    // ------------------------------------------------------------------ Raptor IR frame light type (0xC5/0xC6)

    /** The light type the PC wants on side 0 (left, 0xC5) or 1 (right, 0xC6). Lock-free hot-path read. */
    int irLightRequest(int side) {
        return side == 1 ? lightReq1 : lightReq0;
    }

    /** 0xFFFF and -1 mean every light type is accepted. */
    static boolean allLightTypes(int v) {
        return v == LIGHT_ALL || v == -1;
    }

    boolean isLineScan(int op, long prop) {
        return (prop == PROP_LINE_SCAN_LEFT || prop == PROP_LINE_SCAN_RIGHT)
                && (op == Hp.OP_GET_PROPERTY || op == Hp.OP_SET_PROPERTY);
    }

    byte[] lineScan(int op, int reqId, long prop, byte[] payload, byte[] frame) {
        int side = prop == PROP_LINE_SCAN_RIGHT ? 1 : 0;
        String sideName = side == 0 ? "left" : "right";
        if (op == Hp.OP_SET_PROPERTY) {
            if (payload.length < 8) return Hp.error(op, reqId, 2);
            int v = Hp.u32(payload, 4);
            if (side == 1) lightReq1 = v; else lightReq0 = v;
            String scanner;
            try {
                byte[] r = bridge.forward(frame, op);
                scanner = r == null ? "no reply" : "status " + Hp.statusOf(r);
            } catch (Exception e) {
                scanner = String.valueOf(e);
            }
            BLog.log("line_scan_set", "side", sideName, "value", v, "all", allLightTypes(v), "scanner", scanner);
            return Hp.reply(op, reqId);
        }
        int v = irLightRequest(side);
        BLog.log("line_scan_get", "side", sideName, "value", v);
        return Hp.reply(op, reqId, Hp.fiveInts(v, LIGHT_ALL, 0, LIGHT_ALL, 1), 0);
    }

    // ------------------------------------------------------------------ depth work mode (0x413) & 0xFC3

    /** The work mode name in a 0x413 op-28 payload, or null. */
    static String workModeName(byte[] payload) {
        if (payload == null || payload.length < 22 + 32) return null;
        int end = 22;
        while (end < 54 && payload[end] != 0) end++;
        String s = new String(payload, 22, end - 22, StandardCharsets.US_ASCII).trim();
        return s.isEmpty() ? null : s;
    }

    void onWorkModeSet(byte[] payload) {
        lightReq0 = LIGHT_ALL;
        lightReq1 = LIGHT_ALL;
        bridge.controls.invalidateCache();
        workMode = workModeName(payload);
        BLog.log("work_mode_set", "name", workMode);
        logEffectiveProfiles(bridge.otter, "work_mode");
    }

    byte[] scannerRawRead(Otter o, int prop, String[] why) {
        if (o == null || o.isClosed()) {
            why[0] = "scanner not attached";
            return null;
        }
        try {
            byte[] r = o.transact(hpFrame(Hp.OP_INIT_READ_RAW, prop), Hp.OP_INIT_READ_RAW);
            if (r == null || r.length < 14 || Hp.statusOf(r) != 0) {
                why[0] = r == null ? "no reply" : "init status " + Hp.statusOf(r);
                return null;
            }
            int size = Hp.u32(r, 10);
            if (size < 0 || size > 65536) {
                why[0] = "size " + size;
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(size);
            for (int off = 0; off < size; ) {
                int n = Math.min(768, size - off);
                byte[] c = o.transact(hpFrame(Hp.OP_READ_RAW, prop, off, n), Hp.OP_READ_RAW);
                if (c == null || c.length <= 10 || Hp.statusOf(c) != 0) {
                    why[0] = "read status " + (c == null ? "none" : Hp.statusOf(c)) + " at " + off;
                    break;
                }
                int got = Math.min(n, c.length - 10);
                out.write(c, 10, got);
                off += got;
            }
            o.transact(hpFrame(Hp.OP_FINISH_READ_RAW, prop), Hp.OP_FINISH_READ_RAW);
            return why[0] == null ? out.toByteArray() : null;
        } catch (Exception e) {
            why[0] = String.valueOf(e);
            return null;
        }
    }

    private byte[] hpFrame(int op, int... words) {
        byte[] f = new byte[8 + 4 * words.length];
        Hp.putU16(f, 0, Hp.REQ_MAGIC);
        Hp.putU16(f, 2, 2 * words.length);
        Hp.putU16(f, 4, op);
        Hp.putU16(f, 6, rnd.nextInt(1 << 15));
        for (int i = 0; i < words.length; i++) Hp.putU32(f, 8 + 4 * i, words[i]);
        return f;
    }

    int colorFpsCap(int w, int h) {
        return colorCap(effective, w, h);
    }

    int irFpsCap(int stype, int w, int h) {
        return irCap(effective, stype, -1, w, h);
    }

    int irFpsCap(int stype, String fourcc, int w, int h) {
        return irCap(effective, stype, obFormatCode(fourcc), w, h);
    }

    private String colorCapsKey(int w, int h) {
        return "color_caps_" + bridge.model.pid + "_" + w + "x" + h;
    }

    Set<Integer> colorKeepFps(int w, int h) {
        Set<Integer> s = rememberedColorCaps(w, h);
        int cur = colorFpsCap(w, h);
        if (cur > 0) s.add(cur);
        return s;
    }

    private Set<Integer> rememberedColorCaps(int w, int h) {
        Set<Integer> s = new TreeSet<>();
        for (String v : prefs.getString(colorCapsKey(w, h), "").split(","))
            if (!v.isEmpty()) try { s.add(Integer.parseInt(v)); } catch (NumberFormatException ignored) { }
        return s;
    }

    private void rememberColorCaps(List<int[]> eff) {
        if (eff == null) return;
        for (int[] e : eff) {
            if (e[0] != Bridge.ST_COLOR) continue;
            Set<Integer> s = rememberedColorCaps(e[2], e[3]);
            int cap = colorCap(eff, e[2], e[3]);
            if (cap <= 0 || !s.add(cap)) continue;
            StringBuilder sb = new StringBuilder();
            for (int v : s) sb.append(sb.length() > 0 ? "," : "").append(v);
            prefs.edit().putString(colorCapsKey(e[2], e[3]), sb.toString()).apply();
            BLog.log("color_cap_learned", "pid", bridge.model.pid, "size", e[2] + "x" + e[3], "caps", sb.toString());
        }
    }

    static int colorCap(List<int[]> eff, int w, int h) {
        int cap = 0;
        if (eff != null) for (int[] e : eff) if (e[0] == Bridge.ST_COLOR && e[2] == w && e[3] == h) cap = Math.max(cap, e[4]);
        return cap;
    }

    static int irCap(List<int[]> eff, int stype, int w, int h) {
        return irCap(eff, stype, -1, w, h);
    }

    static int irCap(List<int[]> eff, int stype, int obFmt, int w, int h) {
        if (eff == null) return 0;
        int cap = irCapFor(eff, stype, obFmt, w, h);
        if (cap == 0 && (stype == Bridge.ST_IR_L || stype == Bridge.ST_IR_R))
            cap = irCapFor(eff, Bridge.ST_IR, obFmt, w, h);
        else if (cap == 0 && stype == Bridge.ST_IR)
            cap = irCapFor(eff, Bridge.ST_IR_L, obFmt, w, h);
        return cap;
    }

    private static int irCapFor(List<int[]> eff, int stype, int obFmt, int w, int h) {
        int exact = 0, any = 0;
        for (int[] e : eff) {
            if (e[0] != stype || e[2] != w || e[3] != h) continue;
            if (obFmt >= 0 && e[1] == obFmt) exact = Math.max(exact, e[4]);
            any = Math.max(any, e[4]);
        }
        return obFmt >= 0 && exact > 0 ? exact : any;
    }

    static int obFormatCode(String fourcc) {
        if (fourcc == null) return -1;
        switch (fourcc) {
            case "YUYV": return 0;
            case "MJPG": return 5;
            case "Y16 ": return 8;
            case "GREY": return 9;
            case "Y10 ": return 10;
            case "RLE ": return 21;
            case "Y14 ": return 24;
            default: return -1;
        }
    }

    void logEffectiveProfiles(Otter o, String why) {
        if (o == null || o.isClosed()) return;
        String[] err = new String[1];
        byte[] d = scannerRawRead(o, PROP_EFFECTIVE_PROFILES, err);
        if (d == null) {
            effective = null;
            BLog.log("effective_profiles", "why", why, "err", err[0]);
            return;
        }
        List<int[]> e = parseEffectiveProfiles(d);
        effective = e;
        rememberColorCaps(e);
        BLog.log("effective_profiles", "why", why, "len", d.length,
                "entries", e == null ? "unparsed" : describeEffectiveProfiles(e),
                "hex", Hp.hex(d, 0, Math.min(d.length, 1024)));
    }

    static List<int[]> parseEffectiveProfiles(byte[] d) {
        if (d == null || d.length == 0) return null;
        int start;
        if (d.length >= 4 && Hp.u16(d, 0) == 20 && 4 + 20 * Hp.u16(d, 2) == d.length) start = 4;
        else if (d.length % 20 == 0) start = 0;
        else return null;
        List<int[]> out = new ArrayList<>();
        for (int i = start; i + 20 <= d.length; i += 20) {
            int[] e = {Hp.u32(d, i), Hp.u32(d, i + 4), Hp.u32(d, i + 8), Hp.u32(d, i + 12), Hp.u32(d, i + 16)};
            if (e[0] < 1 || e[0] > 32 || e[1] < 0 || e[1] > 255 || e[4] < 0 || e[4] > 1000) return null;
            boolean videoType = e[0] == Bridge.ST_IR || e[0] == Bridge.ST_COLOR || e[0] == Bridge.ST_DEPTH
                    || e[0] == Bridge.ST_IR_L || e[0] == Bridge.ST_IR_R;
            if (!videoType) {
                if (e[2] < 0 || e[2] > 8192 || e[3] < 0 || e[3] > 8192) return null;
                continue;
            }
            if (e[2] < 1 || e[2] > 8192 || e[3] < 1 || e[3] > 8192) return null;
            out.add(e);
        }
        return out;
    }

    static String describeEffectiveProfiles(List<int[]> l) {
        StringBuilder sb = new StringBuilder();
        for (int[] e : l) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(sensorName(e[0])).append(' ').append(obFormatName(e[1])).append(' ')
                    .append(e[2]).append('x').append(e[3]).append("<=").append(e[4]);
        }
        return sb.toString();
    }

    static String sensorName(int t) {
        switch (t) {
            case 1: return "IR";
            case 2: return "COLOR";
            case 3: return "DEPTH";
            case 4: return "ACCEL";
            case 5: return "GYRO";
            case 6: return "IR_L";
            case 7: return "IR_R";
            default: return "S" + t;
        }
    }

    static String obFormatName(int f) {
        switch (f) {
            case 0: return "YUYV";
            case 5: return "MJPG";
            case 8: return "Y16";
            case 9: return "Y8";
            case 10: return "Y10";
            case 21: return "RLE";
            case 22: return "RGB";
            case 24: return "Y14";
            default: return "F" + f;
        }
    }

    // ------------------------------------------------------------------ bridge-owned props

    byte[] bridgeProps(int op, int reqId, long prop, byte[] payload) {
        if (op == Hp.OP_GET_PROPERTY && prop == PROP_SCANNER_ATTACHED) {
            int cur = bridge.otter != null ? 0x0C01 : 0;
            BLog.log("bridge_prop", "prop", prop, "cur", cur);
            return Hp.reply(op, reqId, Hp.fiveInts(cur, 0x0C01, 0, 0x0C01, 1), 0);
        }
        if (op == Hp.OP_GET_PROPERTY && prop == PROP_DEVICE_STATUS) {
            BLog.log("bridge_prop", "prop", prop, "cur", 1);
            return Hp.reply(op, reqId, Hp.fiveInts(1, 1, 0, 1, 1), 0);
        }
        if ((op == Hp.OP_GET_STRUCT || op == 27) && prop == PROP_WIFI_SECURITY) {
            BLog.log("bridge_prop", "prop", prop, "struct", "wifi_security");
            return Hp.reply(op, reqId, cfg.wifiSecurityStruct(bridge.wifiSsid), 0);
        }
        if ((op == 4 || op == 28) && prop == PROP_WIFI_SECURITY) {
            byte[] data = Arrays.copyOfRange(payload, Math.min(4, payload.length), payload.length);
            if (op == 28 && data.length > 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 0)
                data = Arrays.copyOfRange(data, 4, data.length);
            if (data.length == 0) return Hp.error(op, reqId, 2);
            cfg.setWifiSecurity(data);
            return Hp.reply(op, reqId);
        }
        if (prop == PROP_WIFI_SECURITY) {
            BLog.log("bridge_prop_unhandled", "prop", prop, "opcode", op, "plen", payload.length);
            return Hp.error(op, reqId, 2);
        }
        if (prop == PROP_RLE_PARAMS && bridge.model.irSynth.contains("RLE ")) {
            synchronized (rleParams) {
                if (op == Hp.OP_GET_STRUCT || op == 27) {
                    BLog.log("bridge_prop", "prop", prop, "struct", "rle_params", "vals", Arrays.toString(rleParams));
                    byte[] d = new byte[20];
                    for (int i = 0; i < 5; i++) Hp.putU32(d, 4 * i, rleParams[i]);
                    return Hp.reply(op, reqId, d, 0);
                }
                if (op == 4 || op == 28) {
                    int off = 4 + (op == 28 && payload.length >= 28 ? 4 : 0);
                    if (payload.length < off + 20) return Hp.error(op, reqId, 2);
                    for (int i = 0; i < 5; i++) rleParams[i] = Hp.u32(payload, off + 4 * i);
                    rleThresholdVal = rleParams[0];
                    BLog.log("bridge_prop_set", "prop", prop, "struct", "rle_params", "vals", Arrays.toString(rleParams));
                    return Hp.reply(op, reqId);
                }
            }
        }
        return null;
    }
}
