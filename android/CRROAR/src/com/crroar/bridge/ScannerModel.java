package com.crroar.bridge;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Per-scanner-model settings from scanners.json (repo models/scanners.json, bundled as an asset by
 * the Gradle build; files/scanners.json in the app's private dir is merged over it).
 * See README.md for adding or overriding a model.
 */
final class ScannerModel {
    static final String ASSET = "scanners.json", LOCAL = "scanners.json";
    static final int MAX_OVERRIDE_BYTES = 256 * 1024;

    /** Summary row for the in-app scanner profile override picker. */
    static final class Choice {
        final int pid;
        final String key, name, status;
        Choice(int pid, String key, String name, String status) {
            this.pid = pid; this.key = key; this.name = name; this.status = status;
        }
    }

    /** One V4L2-style fourcc: Orbbec fourcc, RTP encoding name, RTSP URL suffix, allowed in 0xFC1. */
    static final class Fmt {
        final String ob, rtp, suffix;
        final boolean fc1;
        Fmt(String ob, String rtp, String suffix, boolean fc1) { this.ob = ob; this.rtp = rtp; this.suffix = suffix; this.fc1 = fc1; }
    }

    final int pid;
    final String key, name, status, productModel, notes, source;
    final boolean known;
    /** stream -> {VC interface number, streaming index}, or null for "auto" (guess from interface names). */
    final Map<String, int[]> interfaces;
    final List<String> fc1Order = new ArrayList<>();
    final Map<String, List<String>> advertise = new LinkedHashMap<>();
    final List<String> irSynth = new ArrayList<>();
    final Map<String, Integer> irSynthMinFw = new LinkedHashMap<>();
    final int[] rleParams = {100, 60, 6, 15, 15};
    final int rlePadTo;
    final List<int[]> irPreStreamProps = new ArrayList<>();
    /**
     * IR frame light type by a byte of the frame's UVC payload header SCR field, sent to the PC with each IR frame:
     * byte 0 for the Raptor (laser lines vs infrared), byte 1 when irCameraTag is set (the Sermoon S1). Empty: the
     * scanner doesn't tag its frames.
     */
    final Map<Integer, Integer> irLightTypes = new LinkedHashMap<>();
    /** Fast zero-allocation lookup table mirroring irLightTypes (-1 = unknown). */
    private final int[] irLightTypeLut = new int[256];
    /**
     * IR role -> the SCR byte 0 its frames carry, for scanners that send both IR cameras on one VideoStreaming
     * interface (the Sermoon S1: ir_l 0xA2, ir_r 0xA3). Those roles share one capture (SharedIrCapture).
     */
    final Map<String, Integer> irCameraTag = new LinkedHashMap<>();
    /**
     * IR roles whose Y8 frames the bridge mirrors / rotates 180 degrees before encoding, as the official bridge's
     * SDK does (IrOrient); no rotation while the work mode is one of irNoRotateModes.
     */
    final List<String> irMirror, irRotate180, irNoRotateModes;
    final int irJpegQuality, irJpegQualityBinned;
    /** Frame times from the scanner's UVC PTS (PtsClock) instead of phone arrival time. */
    final boolean ptsTimestamps;
    final int bridgeFps;      // Creality Scan's own IR fps behind a bridge ("Stock") at any size, 0 = by size or unknown
    /** bridge_fps given per IR size ("1280x800" -> fps): scanners whose scan modes use different sizes and rates. */
    final Map<String, Integer> bridgeFpsBySize = new LinkedHashMap<>();
    /** fps_cap: the scanner's top IR rate per size in the scan mode that uses it (its 0xFC3 list there). */
    final Map<String, Integer> fpsCapBySize = new LinkedHashMap<>();
    final boolean imuPresent;
    final int hidInterface;                 // -1: first HID interface
    /** True for scanners powered by an external 12V supply (Raptor series) rather than phone USB bus power. */
    final boolean externalPower;
    final List<int[]> accelProfiles = new ArrayList<>(), gyroProfiles = new ArrayList<>();
    final Set<Integer> extraOpcodes = new HashSet<>();
    final List<long[]> extraWrites = new ArrayList<>();
    final Map<String, Integer> streamPorts = new LinkedHashMap<>();
    final int imuPort;
    final Map<String, Fmt> formats = new LinkedHashMap<>();
    private final List<Object[]> autoRules = new ArrayList<>();   // {Pattern, List<String>}

    private static final int MAX_JSON_DEPTH = 16;
    private static final int MAX_MODELS = 128;
    private static final int MAX_AUTO_RULES = 64;
    private static final int MAX_REGEX_LEN = 128;
    private static final int MAX_INHERIT_DEPTH = 8;
    private static final int MAX_RLE_PAD_TO = 65536;

    // ------------------------------------------------------------------ loading
    static String normPid(String k) {
        if (k == null) throw new IllegalArgumentException("null PID");
        String s = k.trim().toLowerCase(Locale.US);
        int v = s.startsWith("0x") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
        if (v < 0 || v > 0xFFFF) throw new IllegalArgumentException("USB PID out of range (0..0xFFFF): " + k);
        return normPid(v);
    }

    static String normPid(int pid) {
        return String.format(Locale.US, "0x%04X", pid & 0xFFFF);
    }

    /** Rejects deeply nested JSON before org.json's recursive JSONTokener can StackOverflowError. */
    static void checkJsonDepth(String raw, int maxDepth) {
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{' || c == '[') {
                    if (++depth > maxDepth)
                        throw new IllegalArgumentException("JSON nesting too deep (max " + maxDepth + ")");
                } else if (c == '}' || c == ']') {
                    if (depth > 0) depth--;
                }
            }
        }
    }

    private static Object copyJsonValue(Object v, int depth) throws Exception {
        if (depth > MAX_JSON_DEPTH) throw new IllegalArgumentException("JSON nesting too deep");
        if (v instanceof JSONObject) {
            JSONObject src = (JSONObject) v, dst = new JSONObject();
            for (Iterator<String> it = src.keys(); it.hasNext(); ) {
                String k = it.next();
                dst.put(k, copyJsonValue(src.get(k), depth + 1));
            }
            return dst;
        }
        if (v instanceof JSONArray) {
            JSONArray src = (JSONArray) v, dst = new JSONArray();
            for (int i = 0; i < src.length(); i++) dst.put(copyJsonValue(src.get(i), depth + 1));
            return dst;
        }
        return v;
    }

    /** Objects merge key by key; anything else in over replaces (depth-bounded, zero re-serialization). */
    static JSONObject merge(JSONObject base, JSONObject over) throws Exception {
        return merge(base, over, 0);
    }

    private static JSONObject merge(JSONObject base, JSONObject over, int depth) throws Exception {
        if (depth > MAX_JSON_DEPTH) throw new IllegalArgumentException("JSON merge nesting too deep");
        JSONObject out = (JSONObject) copyJsonValue(base, depth);
        for (Iterator<String> it = over.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = over.get(k);
            Object b = out.opt(k);
            if (b instanceof JSONObject && v instanceof JSONObject)
                out.put(k, merge((JSONObject) b, (JSONObject) v, depth + 1));
            else
                out.put(k, copyJsonValue(v, depth + 1));
        }
        return out;
    }

    private static JSONObject normModels(JSONObject doc) throws Exception {
        JSONObject m = doc.optJSONObject("models");
        JSONObject n = new JSONObject();
        if (m != null) for (Iterator<String> it = m.keys(); it.hasNext(); ) {
            String k = it.next();
            n.put(normPid(k), m.get(k));
        }
        doc.put("models", n);
        return doc;
    }

    private static String readAll(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int total = 0;
        for (int n; (n = in.read(b)) > 0; ) {
            total += n;
            if (maxBytes > 0 && total > maxBytes)
                throw new IllegalArgumentException("File exceeds limit (" + maxBytes + " B)");
            o.write(b, 0, n);
        }
        return new String(o.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Bundled asset merged with files/scanners.json. Never throws: a broken override is logged and skipped. */
    static JSONObject loadDocument(Context ctx, File filesDir) {
        JSONObject doc = loadBundledDocument(ctx);
        File f = new File(filesDir, LOCAL);
        if (f.exists()) {
            try (InputStream in = new FileInputStream(f)) {
                String raw = readAll(in, MAX_OVERRIDE_BYTES);
                checkJsonDepth(raw, MAX_JSON_DEPTH);
                doc = merge(doc, normModels(new JSONObject(raw)));
                doc.put("_local", f.getPath());
            } catch (Throwable e) {
                BLog.log("scanner_models_error", "what", f.getPath(), "err", String.valueOf(e));
            }
        }
        return doc;
    }

    /** Bundled asset only (without files/scanners.json), used as base when validating a candidate override. */
    static JSONObject loadBundledDocument(Context ctx) {
        JSONObject doc;
        try (InputStream in = ctx.getAssets().open(ASSET)) {
            doc = normModels(new JSONObject(readAll(in, MAX_OVERRIDE_BYTES * 4)));
            doc.put("_source", "asset:" + ASSET);
        } catch (Throwable e) {
            BLog.log("scanner_models_error", "what", "asset", "err", String.valueOf(e));
            doc = new JSONObject();
            try { doc.put("models", new JSONObject()); } catch (Exception ignored) { }
        }
        return doc;
    }

    /**
     * Validates a candidate local scanners.json override before saving it. Returns null when valid,
     * else a plain-English error message. If baseDoc is supplied, verifies merged inheritance and models too.
     */
    static String validateOverrideJson(String raw, JSONObject baseDoc) {
        return validateOverrideJson(raw, baseDoc, true);
    }

    /**
     * Same as {@link #validateOverrideJson(String, JSONObject)}, with optional block on privileged XU overrides
     * ({@code extra_opcodes}/{@code extra_writes}) for UI-imported files so community JSON cannot bypass Otter's
     * destructive-write deny-list (use adb-deployed {@code files/allow.json} for intentional XU overrides).
     */
    static String validateOverrideJson(String raw, JSONObject baseDoc, boolean allowPrivilegedOverrides) {
        if (raw == null || raw.trim().isEmpty()) return "File is empty";
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_OVERRIDE_BYTES)
            return "File is too large (max " + (MAX_OVERRIDE_BYTES / 1024) + " KB)";
        try {
            checkJsonDepth(raw, MAX_JSON_DEPTH);
            JSONObject over = new JSONObject(raw);
            boolean hasKnownTop = over.has("models") || over.has("defaults") || over.has("auto_interfaces")
                    || over.has("stream_ports") || over.has("formats") || over.has("imu_port");
            if (!hasKnownTop) return "JSON does not contain any scanners.json sections (models, defaults, …)";
            if (over.has("defaults")) {
                if (!(over.opt("defaults") instanceof JSONObject))
                    return "'defaults' must be a JSON object";
                if (!allowPrivilegedOverrides) {
                    String privErr = rejectPrivilegedXuKeys("defaults", over.getJSONObject("defaults"));
                    if (privErr != null) return privErr;
                }
            }
            if (over.has("auto_interfaces")) {
                JSONArray rules = over.optJSONArray("auto_interfaces");
                if (rules == null) return "'auto_interfaces' must be a JSON array";
                if (rules.length() > MAX_AUTO_RULES) return "Too many auto_interfaces rules (max " + MAX_AUTO_RULES + ")";
                for (int i = 0; i < rules.length(); i++) {
                    JSONObject r = rules.getJSONObject(i);
                    String pat = r.getString("match");
                    if (pat.length() > MAX_REGEX_LEN) return "auto_interfaces regex too long (max " + MAX_REGEX_LEN + " chars)";
                    Pattern.compile(pat, Pattern.CASE_INSENSITIVE);
                }
            }
            if (over.has("models")) {
                JSONObject ms = over.optJSONObject("models");
                if (ms == null) return "'models' must be a JSON object";
                if (ms.length() > MAX_MODELS) return "Too many models (max " + MAX_MODELS + ")";
                for (Iterator<String> it = ms.keys(); it.hasNext(); ) {
                    String k = it.next();
                    try { normPid(k); }
                    catch (Exception e) { return "Invalid USB PID key '" + k + "' (expected e.g. 0x06A8)"; }
                    if (!(ms.opt(k) instanceof JSONObject)) return "Model entry '" + k + "' must be a JSON object";
                    if (!allowPrivilegedOverrides) {
                        String privErr = rejectPrivilegedXuKeys("models." + k, ms.getJSONObject(k));
                        if (privErr != null) return privErr;
                    }
                }
            }
            JSONObject normalizedOver = normModels((JSONObject) copyJsonValue(over, 0));
            JSONObject merged = baseDoc != null
                    ? merge(normModels((JSONObject) copyJsonValue(baseDoc, 0)), normalizedOver)
                    : normalizedOver;
            JSONObject mergedModels = merged.optJSONObject("models");
            if (mergedModels != null && mergedModels.length() > MAX_MODELS)
                return "Too many merged models (max " + MAX_MODELS + ")";
            Map<String, JSONObject> cache = new HashMap<>();
            boolean checkedAny = false;
            if (mergedModels != null) {
                for (Iterator<String> it = mergedModels.keys(); it.hasNext(); ) {
                    String nk = it.next();
                    int pid = Integer.decode(nk);
                    new ScannerModel(merged, pid, cache);
                    checkedAny = true;
                }
            }
            if (!checkedAny) new ScannerModel(merged, 0xFFFF, cache);
            return null;
        } catch (Throwable e) {
            if (e instanceof Error && !(e instanceof StackOverflowError || e instanceof OutOfMemoryError)) throw (Error) e;
            String msg = e.getMessage();
            return msg != null && !msg.isEmpty() ? msg : e.getClass().getSimpleName();
        }
    }

    private static String rejectPrivilegedXuKeys(String where, JSONObject obj) {
        JSONArray ops = obj.optJSONArray("extra_opcodes");
        if (ops != null && ops.length() > 0)
            return where + ".extra_opcodes is not allowed in UI-imported scanners.json (use adb files/allow.json)";
        JSONArray wr = obj.optJSONArray("extra_writes");
        if (wr != null && wr.length() > 0)
            return where + ".extra_writes is not allowed in UI-imported scanners.json (use adb files/allow.json)";
        return null;
    }

    /** Selectable (non-unsupported) models in doc, sorted with verified models first then alphabetically. */
    static List<Choice> selectableModels(JSONObject doc) {
        List<Choice> out = new ArrayList<>();
        if (doc == null) return out;
        JSONObject ms = doc.optJSONObject("models");
        if (ms == null) return out;
        for (Iterator<String> it = ms.keys(); it.hasNext(); ) {
            String k = it.next();
            try {
                int pid = Integer.decode(normPid(k));
                ScannerModel m = forPid(doc, pid);
                if ("unsupported".equals(m.status)) continue;
                out.add(new Choice(pid, m.key, m.name, m.status));
            } catch (Exception ignored) {
            }
        }
        Collections.sort(out, (a, b) -> {
            int av = "verified".equals(a.status) ? 0 : 1;
            int bv = "verified".equals(b.status) ? 0 : 1;
            if (av != bv) return Integer.compare(av, bv);
            int c = a.name.compareToIgnoreCase(b.name);
            return c != 0 ? c : a.key.compareTo(b.key);
        });
        return out;
    }

    /** Reads stream_map.json "model_pid" (normalized "0xXXXX", or "" when Auto / unset). */
    static String readModelPidOverride(File filesDir) {
        if (filesDir == null) return "";
        try {
            File f = new File(filesDir, "stream_map.json");
            if (!f.exists() || f.length() > 65536) return "";
            JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            if (j.isNull("model_pid")) return "";
            String v = j.optString("model_pid", "").trim();
            return v.isEmpty() ? "" : normPid(v);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONObject modelDict(JSONObject doc, String key, Set<String> seen, Map<String, JSONObject> cache) throws Exception {
        if (cache != null && cache.containsKey(key)) return cache.get(key);
        if (seen.size() >= MAX_INHERIT_DEPTH)
            throw new IllegalArgumentException("inherit chain too deep at " + key + " (max " + MAX_INHERIT_DEPTH + ")");
        JSONObject e = doc.getJSONObject("models").optJSONObject(key);
        if (e == null) return new JSONObject();
        if (e.isNull("inherit")) {
            if (cache != null) cache.put(key, e);
            return e;
        }
        String parent = e.optString("inherit", "");
        if (parent.isEmpty()) {
            if (cache != null) cache.put(key, e);
            return e;
        }
        parent = normPid(parent);
        if (!seen.add(key) || parent.equals(key) || seen.contains(parent)) throw new IllegalArgumentException("inherit cycle at " + key);
        JSONObject own = (JSONObject) copyJsonValue(e, 0);
        own.remove("inherit");
        JSONObject resolved = merge(modelDict(doc, parent, seen, cache), own);
        if (cache != null) cache.put(key, resolved);
        return resolved;
    }

    private static void sizeMap(JSONObject o, Map<String, Integer> out) throws Exception {
        if (o != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            out.put(k.trim().toLowerCase(Locale.ROOT), o.getInt(k));
        }
    }

    private static String size(int w, int h) {
        return w + "x" + h;
    }

    /** Creality Scan's Stock IR rate at w x h behind a bridge, 0 = unknown (the bridge learns it). */
    int stockFps(int w, int h) {
        Integer s = bridgeFpsBySize.get(size(w, h));
        return s != null ? s : bridgeFps;
    }

    /** The scanner's top IR rate at w x h, 0 = no cap beyond its UVC modes. */
    int fpsCap(int w, int h) {
        Integer c = fpsCapBySize.get(size(w, h));
        return c != null ? c : 0;
    }

    /** Whether bridge_fps or fps_cap lists w x h. */
    boolean hasSizeRates(int w, int h) {
        return bridgeFpsBySize.containsKey(size(w, h)) || fpsCapBySize.containsKey(size(w, h));
    }

    /** The model for this PID (defaults if it isn't listed). Falls back to built-in defaults on any error. */
    static ScannerModel forPid(JSONObject doc, int pid) {
        try {
            return new ScannerModel(doc, pid);
        } catch (Exception e) {
            BLog.log("scanner_models_error", "what", normPid(pid), "err", String.valueOf(e));
            try {
                return new ScannerModel(new JSONObject("{\"models\":{}}"), pid);
            } catch (Exception e2) {
                throw new IllegalStateException(e2);
            }
        }
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) {
            if (!a.isNull(i)) out.add(a.optString(i));
        }
        return out;
    }

    private static void pairs(JSONArray a, List<int[]> out) throws Exception {
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONArray p = a.getJSONArray(i);
            if (p.length() < 2) throw new IllegalArgumentException("Expected 2-element integer pair at index " + i);
            out.add(new int[]{p.getInt(0), p.getInt(1)});
        }
    }

    /** 'Y8' -> 'GREY', 'RLE' -> 'RLE ' (Orbbec format name -> V4L2 fourcc). */
    static String obNameToV4l2(String n) {
        String s = n.trim().toUpperCase(Locale.US);
        return s.equals("Y8") || s.equals("GREY") ? "GREY" : (s + "    ").substring(0, 4);
    }

    private ScannerModel(JSONObject doc, int pid) throws Exception {
        this(doc, pid, null);
    }

    private ScannerModel(JSONObject doc, int pid, Map<String, JSONObject> cache) throws Exception {
        this.pid = pid;
        this.key = normPid(pid);
        JSONObject models = doc.optJSONObject("models");
        this.known = models != null && models.has(key);
        JSONObject defaults = doc.optJSONObject("defaults");
        JSONObject m = merge(defaults != null ? defaults : builtinDefaults(),
                known ? modelDict(doc, key, new HashSet<>(), cache) : new JSONObject());
        this.source = doc.optString("_source", "built-in") + (doc.has("_local") ? " + " + doc.optString("_local") : "");
        this.name = m.isNull("name") ? "PID " + key : m.optString("name", "PID " + key);
        this.status = m.isNull("status") ? "unknown" : m.optString("status", "unknown");
        this.productModel = m.isNull("product_model") ? null : m.optString("product_model", null);
        this.notes = m.isNull("notes") ? "" : m.optString("notes", "");
        JSONObject ifs = m.optJSONObject("interfaces");
        if (ifs != null) {
            Map<String, int[]> map = new LinkedHashMap<>();
            for (Iterator<String> it = ifs.keys(); it.hasNext(); ) {
                String s = it.next();
                if (ifs.isNull(s)) continue;
                JSONArray a = ifs.optJSONArray(s);      // [vc, n]: n-th VideoStreaming interface of that VC
                int vc = a != null ? a.getInt(0) : ifs.getInt(s);
                int vsIdx = a != null && a.length() > 1 ? a.getInt(1) : 0;
                if (vc < 0 || vc > 255 || vsIdx < 0 || vsIdx > 255)
                    throw new IllegalArgumentException("Invalid interface index for " + s + ": [" + vc + ", " + vsIdx + "]");
                map.put(s, new int[]{vc, vsIdx});
            }
            this.interfaces = Collections.unmodifiableMap(map);
        } else {
            this.interfaces = null;
        }
        fc1Order.addAll(strings(m.optJSONArray("fc1_order")));
        JSONObject adv = m.optJSONObject("advertise");
        if (adv != null) for (Iterator<String> it = adv.keys(); it.hasNext(); ) {
            String k = it.next();
            advertise.put(k, strings(adv.optJSONArray(k)));
        }
        for (String s : strings(m.optJSONArray("ir_synth"))) irSynth.add(obNameToV4l2(s));
        JSONObject minFw = m.optJSONObject("ir_synth_min_fw");
        if (minFw != null) for (Iterator<String> it = minFw.keys(); it.hasNext(); ) {
            String k = it.next();
            irSynthMinFw.put(obNameToV4l2(k), minFw.getInt(k));
        }
        JSONObject rle = m.optJSONObject("rle");
        JSONArray rp = rle != null ? rle.optJSONArray("params") : null;
        if (rp != null) for (int i = 0; i < Math.min(5, rp.length()); i++) rleParams[i] = rp.getInt(i);
        int pad = rle != null ? rle.optInt("pad_to", 1500) : 1500;
        if (pad < 0 || pad > MAX_RLE_PAD_TO)
            throw new IllegalArgumentException("rle.pad_to out of range (0.." + MAX_RLE_PAD_TO + "): " + pad);
        this.rlePadTo = pad;
        pairs(m.optJSONArray("ir_pre_stream_props"), irPreStreamProps);
        java.util.Arrays.fill(irLightTypeLut, -1);
        JSONObject lt = m.optJSONObject("ir_light_types");
        if (lt != null) for (Iterator<String> it = lt.keys(); it.hasNext(); ) {
            String k = it.next();
            if (lt.isNull(k)) continue;
            int code = Integer.decode(k.trim()) & 0xFF;
            int val = lt.getInt(k);
            irLightTypes.put(code, val);
            irLightTypeLut[code] = val;
        }
        JSONObject ct = m.optJSONObject("ir_camera_tag");
        if (ct != null) for (Iterator<String> it = ct.keys(); it.hasNext(); ) {
            String k = it.next();
            if (ct.isNull(k)) continue;
            irCameraTag.put(k, Integer.decode(String.valueOf(ct.get(k)).trim()) & 0xFF);
        }
        JSONObject io = m.optJSONObject("ir_orientation");
        this.irMirror = strings(io != null ? io.optJSONArray("mirror") : null);
        this.irRotate180 = strings(io != null ? io.optJSONArray("rotate_180") : null);
        this.irNoRotateModes = strings(io != null ? io.optJSONArray("no_rotate_modes") : null);
        this.irJpegQuality = m.optInt("ir_jpeg_quality", 98);
        this.irJpegQualityBinned = m.optInt("ir_jpeg_quality_binned", 0);
        this.ptsTimestamps = m.optBoolean("pts_timestamps", false);
        JSONObject bf = m.optJSONObject("bridge_fps");
        int bFps = bf != null ? 0 : m.optInt("bridge_fps", 0);
        if (bFps < 0) throw new IllegalArgumentException("bridge_fps must be >= 0: " + bFps);
        this.bridgeFps = bFps;
        sizeMap(bf, bridgeFpsBySize);
        sizeMap(m.optJSONObject("fps_cap"), fpsCapBySize);
        JSONObject imu = m.optJSONObject("imu");
        this.imuPresent = imu != null && imu.optBoolean("present", false);
        this.hidInterface = imu == null || imu.isNull("hid_interface") ? -1 : imu.optInt("hid_interface", -1);
        this.externalPower = m.optBoolean("external_power", false);
        if (imu != null) {
            pairs(imu.optJSONArray("accel_profiles"), accelProfiles);
            pairs(imu.optJSONArray("gyro_profiles"), gyroProfiles);
        }
        JSONArray ops = m.optJSONArray("extra_opcodes");
        if (ops != null) for (int i = 0; i < ops.length(); i++) extraOpcodes.add(ops.getInt(i));
        JSONArray wr = m.optJSONArray("extra_writes");
        if (wr != null) for (int i = 0; i < wr.length(); i++) {
            JSONArray p = wr.getJSONArray(i);
            extraWrites.add(new long[]{p.getLong(0), p.getLong(1)});
        }
        JSONObject ports = doc.optJSONObject("stream_ports");
        if (ports == null) ports = new JSONObject("{\"ir\":8556,\"ir_l\":8556,\"ir_r\":8557,\"depth\":8554,\"color\":8888}");
        for (Iterator<String> it = ports.keys(); it.hasNext(); ) {
            String s = it.next();
            int portVal = ports.getInt(s);
            if (portVal < 1 || portVal > 65535 || portVal == 8090)
                throw new IllegalArgumentException("Invalid stream port for " + s + ": " + portVal);
            streamPorts.put(s, portVal);
        }
        int imuP = doc.optInt("imu_port", 8900);
        if (imuP < 1 || imuP > 65535 || imuP == 8090 || streamPorts.containsValue(imuP))
            throw new IllegalArgumentException("Invalid or colliding imu_port: " + imuP);
        this.imuPort = imuP;
        JSONObject fm = doc.optJSONObject("formats");
        if (fm == null) fm = new JSONObject("{\"GREY\":{\"ob\":\"Y8  \",\"rtp\":\"OB_FMT_Y8\",\"suffix\":\"y8\"},"
                + "\"MJPG\":{\"ob\":\"MJPG\",\"rtp\":\"OB_FMT_MJPEG\",\"suffix\":\"mjpg\"}}");
        for (Iterator<String> it = fm.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject f = fm.getJSONObject(k);
            formats.put(k, new Fmt(f.getString("ob"), f.getString("rtp"), f.getString("suffix"), f.optBoolean("fc1", true)));
        }
        JSONArray rules = doc.optJSONArray("auto_interfaces");
        if (rules != null) {
            if (rules.length() > MAX_AUTO_RULES) throw new IllegalArgumentException("Too many auto_interfaces rules");
            for (int i = 0; i < rules.length(); i++) {
                JSONObject r = rules.getJSONObject(i);
                String pat = r.getString("match");
                if (pat.length() > MAX_REGEX_LEN) throw new IllegalArgumentException("auto_interfaces regex too long");
                autoRules.add(new Object[]{Pattern.compile(pat, Pattern.CASE_INSENSITIVE),
                        strings(r.optJSONArray("streams"))});
            }
        }
    }

    /** Used only if the asset is missing: the Otter-compatible defaults of scanners.json. */
    private static JSONObject builtinDefaults() throws Exception {
        return new JSONObject("{\"fc1_order\":[\"ir_l\",\"ir_r\",\"color\",\"ir\",\"depth\"],"
                + "\"advertise\":{\"ir\":[\"GREY\"],\"color\":[\"MJPG\"],\"depth\":[]},"
                + "\"ir_pre_stream_props\":[[112,1],[18,1]],\"ir_synth\":[\"MJPG\"],"
                + "\"imu\":{\"present\":true,\"accel_profiles\":[[2,8],[1,8],[3,8],[4,8],[2,7],[1,7],[3,7],[4,7]],"
                + "\"gyro_profiles\":[[8,8],[7,8],[6,8],[8,7],[7,7],[6,7]]}}");
    }

    // ------------------------------------------------------------------ queries
    static boolean isIrStream(String s) {
        return s.equals("ir") || s.equals("ir_l") || s.equals("ir_r");
    }

    /** 'ir_l' -> 'ir' (the key used in advertise). */
    static String kind(String stream) {
        return isIrStream(stream) ? "ir" : stream;
    }

    List<String> advertise(String stream) {
        List<String> l = advertise.get(kind(stream));
        return l != null ? l : Collections.<String>emptyList();
    }

    Fmt fmt(String v4l2) {
        return formats.get(v4l2);
    }

    /** RTSP suffix -> V4L2 fourcc ("mjpeg" is accepted for "mjpg"). */
    String suffixToV4l2(String suffix) {
        String s = suffix.toLowerCase(Locale.US);
        if (s.equals("mjpeg")) s = "mjpg";
        for (Map.Entry<String, Fmt> e : formats.entrySet()) if (e.getValue().suffix.equals(s)) return e.getKey();
        return null;
    }

    String rtpName(String v4l2) {
        Fmt f = fmt(v4l2);
        return f != null ? f.rtp : "OB_FMT_" + v4l2.trim();
    }

    /** '1.3.8' -> 10308 (major*10000 + minor*100 + patch, as the SDK's Pioneer RLE gate 10107) or -1. */
    static int fwInt(String version) {
        if (version == null) return -1;
        java.util.regex.Matcher mm = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)").matcher(version);
        if (!mm.find()) return -1;
        try {
            long maj = Long.parseLong(mm.group(1)), min = Long.parseLong(mm.group(2)), pat = Long.parseLong(mm.group(3));
            if (maj > 200_000 || min > 99 || pat > 99) return -1;
            return (int) (maj * 10000L + min * 100L + pat);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** ir_synth_min_fw gate (<= 0 disables an inherited gate); unknown firmware with a positive gate -> false. */
    boolean synthAllowed(String v4l2, String fwVersion) {
        Integer need = irSynthMinFw.get(v4l2);
        if (need == null || need <= 0) return true;
        int have = fwInt(fwVersion);
        return have >= 0 && have >= need;
    }

    boolean opcodeAllowed(int opcode, int prop) {
        if (extraOpcodes.contains(opcode)) return true;
        for (long[] w : extraWrites) if (w[0] == opcode && w[1] == (prop & 0xFFFFFFFFL)) return true;
        return false;
    }

    /**
     * Roles for the interfaces present. ifaceNames: VC interface number -> interface string.
     * vsCount: VC interface -> number of VideoStreaming interfaces it has (null: 1 each).
     * how (optional) receives stream -> "table" | "auto:<name>" | "auto:desc" for the log.
     */
    List<Bridge.Role> resolveRoles(Map<Integer, String> ifaceNames, Map<Integer, Integer> vsCount, Map<String, String> how) {
        return resolveRoles(ifaceNames, vsCount, null, how);
    }

    /**
     * Same as {@link #resolveRoles(Map, Map, Map)}, plus UVC descriptor-driven fallback for unknown scanners
     * ({@code interfaces == null}) when interface strings are absent, generic, or omit stereo IR left/right roles.
     * Known models with an explicit {@code interfaces} table are completely unaffected.
     */
    List<Bridge.Role> resolveRoles(Map<Integer, String> ifaceNames, Map<Integer, Integer> vsCount,
                                   UsbDesc desc, Map<String, String> how) {
        List<Bridge.Role> out = new ArrayList<>();
        if (interfaces != null) {
            for (Map.Entry<String, int[]> e : interfaces.entrySet()) {
                Integer port = streamPorts.get(e.getKey());
                int vc = e.getValue()[0], idx = e.getValue()[1];
                if (port == null || !ifaceNames.containsKey(vc)) continue;
                int have = vsCount == null || !vsCount.containsKey(vc) ? 1 : vsCount.get(vc);
                if (idx < 0 || idx >= have) continue;
                out.add(new Bridge.Role(e.getKey(), Bridge.typeOf(e.getKey()), vc, idx, port));
                if (how != null) how.put(e.getKey(), "table");
            }
            return out;
        }
        Set<String> taken = new HashSet<>();
        for (Map.Entry<Integer, String> e : new TreeMap<>(ifaceNames).entrySet()) {
            String n = e.getValue() == null ? "" : e.getValue();
            for (Object[] r : autoRules) {
                if (!((Pattern) r[0]).matcher(n).find()) continue;
                @SuppressWarnings("unchecked") List<String> streams = (List<String>) r[1];
                for (String s : streams) {
                    Integer port = streamPorts.get(s);
                    if (port == null || !taken.add(s)) continue;
                    out.add(new Bridge.Role(s, Bridge.typeOf(s), e.getKey(), 0, port));
                    if (how != null) how.put(s, "auto:" + n);
                }
                break;
            }
        }
        if (desc != null && !desc.vcs.isEmpty()) inferRolesFromDesc(ifaceNames, vsCount, desc, taken, out, how);
        return out;
    }

    private void addInferredRole(String role, int vc, int idx, Map<Integer, Integer> vsCount,
                                 Set<String> taken, List<Bridge.Role> out, Map<String, String> how) {
        if (taken.contains(role)) return;
        Integer port = streamPorts.get(role);
        if (port == null) return;
        int have = vsCount == null || !vsCount.containsKey(vc) ? 1 : vsCount.get(vc);
        if (idx >= have) return;
        taken.add(role);
        out.add(new Bridge.Role(role, Bridge.typeOf(role), vc, idx, port));
        if (how != null) how.put(role, "auto:desc");
    }

    private static boolean vsHasAny(UsbDesc.Vs vs, String... fourccs) {
        if (vs == null) return false;
        for (UsbDesc.Profile p : vs.profiles) {
            for (String f : fourccs) if (f.equals(p.fourcc)) return true;
        }
        return false;
    }

    /**
     * Infers missing stream roles for an unknown Orbbec scanner from parsed UVC format descriptors:
     * - 2-VS single-VC stereo layout (Sermoon X1 style: VC with two GREY VS interfaces)
     * - 3-VC stereo layout (Otter / Raptor / Ferret style: depth/IR_R VC + IR/IR_L VC + color VC)
     * - Single GREY VC + color VC layout
     */
    private void inferRolesFromDesc(Map<Integer, String> ifaceNames, Map<Integer, Integer> vsCount,
                                    UsbDesc desc, Set<String> taken, List<Bridge.Role> out, Map<String, String> how) {
        java.util.TreeSet<Integer> vcs = new java.util.TreeSet<>(ifaceNames.isEmpty() ? desc.vcs.keySet() : ifaceNames.keySet());
        List<Integer> greyVcs = new ArrayList<>();
        Set<Integer> depthCapableVcs = new HashSet<>();
        List<Integer> colorOnlyVcs = new ArrayList<>();
        List<Integer> anyColorVcs = new ArrayList<>();
        int dualGreyVc = -1;

        for (int vc : vcs) {
            UsbDesc.Vs vs0 = desc.vsForVc(vc, 0);
            UsbDesc.Vs vs1 = desc.vsForVc(vc, 1);
            boolean g0 = vsHasAny(vs0, "GREY");
            boolean d0 = vsHasAny(vs0, "Y14 ", "Y10 ", "Y16 ");
            boolean c0 = vsHasAny(vs0, "MJPG", "YUYV");
            boolean g1 = vsHasAny(vs1, "GREY");
            if (g0 && g1 && dualGreyVc < 0) dualGreyVc = vc;
            if (g0 || d0) greyVcs.add(vc);
            if (d0) depthCapableVcs.add(vc);
            if (c0) {
                anyColorVcs.add(vc);
                if (!g0 && !d0) colorOnlyVcs.add(vc);
            }
        }

        // Remember VCs already mapped by autoRules so descriptor inference pairs stereo roles consistently
        int existingDepthVc = -1, existingIrVc = -1;
        for (Bridge.Role r : out) {
            if (("depth".equals(r.name) || "ir_r".equals(r.name)) && existingDepthVc < 0) existingDepthVc = r.vc;
            if (("ir".equals(r.name) || "ir_l".equals(r.name)) && existingIrVc < 0) existingIrVc = r.vc;
        }

        Set<Integer> irUsedVcs = new HashSet<>();
        if (dualGreyVc >= 0) {
            addInferredRole("ir_l", dualGreyVc, 0, vsCount, taken, out, how);
            addInferredRole("ir_r", dualGreyVc, 1, vsCount, taken, out, how);
            addInferredRole("ir", dualGreyVc, 0, vsCount, taken, out, how);
            irUsedVcs.add(dualGreyVc);
        } else if (greyVcs.size() >= 2) {
            int depthVc = existingDepthVc >= 0 && greyVcs.contains(existingDepthVc) ? existingDepthVc : -1;
            if (depthVc < 0) {
                for (int vc : greyVcs) if (depthCapableVcs.contains(vc)) { depthVc = vc; break; }
            }
            if (depthVc < 0) {
                for (int vc : greyVcs) {
                    String n = ifaceNames.get(vc);
                    if (n != null && (n.toLowerCase(Locale.US).contains("depth") || n.toLowerCase(Locale.US).contains("right"))) {
                        depthVc = vc;
                        break;
                    }
                }
            }
            if (depthVc < 0) depthVc = greyVcs.get(0);

            int irVc = existingIrVc >= 0 && greyVcs.contains(existingIrVc) && existingIrVc != depthVc ? existingIrVc : -1;
            if (irVc < 0) {
                for (int vc : greyVcs) if (vc != depthVc) { irVc = vc; break; }
            }
            if (irVc >= 0) {
                if (vsHasAny(desc.vsForVc(irVc, 0), "GREY")) {
                    addInferredRole("ir_l", irVc, 0, vsCount, taken, out, how);
                    addInferredRole("ir", irVc, 0, vsCount, taken, out, how);
                }
                irUsedVcs.add(irVc);
            }
            if (vsHasAny(desc.vsForVc(depthVc, 0), "GREY")) addInferredRole("ir_r", depthVc, 0, vsCount, taken, out, how);
            addInferredRole("depth", depthVc, 0, vsCount, taken, out, how);
            irUsedVcs.add(depthVc);
        } else if (greyVcs.size() == 1) {
            int vc = greyVcs.get(0);
            if (vsHasAny(desc.vsForVc(vc, 0), "GREY")) {
                addInferredRole("ir_l", vc, 0, vsCount, taken, out, how);
                addInferredRole("ir", vc, 0, vsCount, taken, out, how);
            }
            if (depthCapableVcs.contains(vc)) addInferredRole("depth", vc, 0, vsCount, taken, out, how);
            irUsedVcs.add(vc);
        }

        if (!taken.contains("color")) {
            int colorVc = -1;
            for (int vc : colorOnlyVcs) if (!irUsedVcs.contains(vc)) { colorVc = vc; break; }
            if (colorVc < 0) {
                for (int vc : anyColorVcs) if (!irUsedVcs.contains(vc)) { colorVc = vc; break; }
            }
            if (colorVc >= 0) addInferredRole("color", colorVc, 0, vsCount, taken, out, how);
        }
    }

    /** Lock-free, zero-allocation light type lookup by SCR byte (0..255), or -1 if unknown. */
    int irLightType(int code) {
        return code >= 0 && code < 256 ? irLightTypeLut[code] : -1;
    }

    /** Initial IR JPEG quality for w x h: binned modes (<= 600K px, e.g. 960x600) can use a higher quality. */
    int irJpegQualityFor(int w, int h) {
        if (irJpegQualityBinned > 0 && w > 0 && h > 0 && (long) w * h <= 600_000L) return irJpegQualityBinned;
        return irJpegQuality;
    }

    String summary() {
        return name + " [" + status + "] PID " + key + (known ? "" : " (not in scanners.json)");
    }
}
