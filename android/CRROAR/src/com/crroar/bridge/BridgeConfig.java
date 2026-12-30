package com.crroar.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Persistent local configuration, atomic file I/O, per-install MAC/ID, cached {@code stream_map.json},
 * and the synthetic Scan Bridge Wi-Fi security struct ({@code prop 0x42E} / {@code wifi.json}).
 */
final class BridgeConfig {
    static final String PREF_BIG_USB_XFERS = "big_usb_xfers";

    final File filesDir;
    final SharedPreferences prefs;

    private final Object streamMapLock = new Object();
    private long streamMapMtime = -1, streamMapLen = -1;
    private JSONObject streamMapCache = new JSONObject();

    BridgeConfig(File filesDir, SharedPreferences prefs) {
        this.filesDir = filesDir;
        this.prefs = prefs;
    }

    /** Writes data to a temp file, fsyncs it, and atomically renames over f so power loss never truncates config. */
    static void writeFileAtomic(File f, byte[] data) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = File.createTempFile(f.getName() + ".", ".tmp", dir);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                try { out.getFD().sync(); } catch (IOException ignored) { }
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(data);
                }
                tmp.delete();
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    /**
     * Set one key in dir/stream_map.json (null removes it), keeping the others, and return the new contents.
     * A damaged file is kept as stream_map.bad.json and replaced so it can't block later saves.
     */
    static synchronized JSONObject mergeStreamMap(File dir, String key, Object value) throws IOException, JSONException {
        File f = new File(dir, "stream_map.json");
        JSONObject j = new JSONObject();
        if (f.exists()) {
            byte[] old;
            if (f.length() > 65536) {
                BLog.log("stream_map_damaged", "bytes", f.length(), "why", "oversized");
                old = new byte[0];
            } else {
                old = java.nio.file.Files.readAllBytes(f.toPath());
            }
            if (old.length > 0) {
                try {
                    j = new JSONObject(new String(old, StandardCharsets.UTF_8));
                } catch (JSONException e) {
                    BLog.log("stream_map_damaged", "bytes", old.length);
                    writeFileAtomic(new File(dir, "stream_map.bad.json"), old);
                }
            }
        }
        if (value == null) j.remove(key); else j.put(key, value);
        writeFileAtomic(f, j.toString().getBytes(StandardCharsets.UTF_8));
        return j;
    }

    /** Stable per-install random MAC (locally administered), persisted in prefs "mac". */
    static synchronized byte[] persistentMac(SharedPreferences prefs) {
        String m = prefs.getString("mac", null);
        if (m == null || m.length() != 12) {
            byte[] b = new byte[6];
            new SecureRandom().nextBytes(b);
            b[0] = (byte) ((b[0] | 0x02) & 0xFE);    // locally administered unicast
            m = Hp.hex(b, 0, 6);
            prefs.edit().putString("mac", m).commit();
        }
        byte[] out = new byte[6];
        for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(m.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    /** 4 hex chars that tell two phones apart (last two MAC bytes): SN "CRROAR" + id, SSID "DIRECT-SB-CRROAR-" + id. */
    static String idSuffix(Context ctx) {
        byte[] mac = persistentMac(ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE));
        return Hp.hex(mac, 4, 2).toUpperCase(java.util.Locale.US);
    }

    static boolean isChoice(String v) {
        return "p2p".equals(v) || "wifi".equals(v) || "eth".equals(v) || "local".equals(v);
    }

    byte[] mac() {
        return persistentMac(prefs);
    }

    /** files/stream_map.json (local overrides), cached by (lastModified, length) so Dash/RTSP avoid disk reads. */
    JSONObject streamMap() {
        File f = new File(filesDir, "stream_map.json");
        synchronized (streamMapLock) {
            if (!f.exists()) {
                streamMapMtime = -1;
                streamMapLen = -1;
                streamMapCache = new JSONObject();
                return streamMapCache;
            }
            long mt = f.lastModified(), fl = f.length();
            if (mt == streamMapMtime && fl == streamMapLen) return streamMapCache;
            try (FileInputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int total = 0, n;
                while (total < 65536 && (n = in.read(chunk, 0, Math.min(chunk.length, 65536 - total))) > 0) {
                    out.write(chunk, 0, n);
                    total += n;
                }
                streamMapCache = new JSONObject(out.toString("UTF-8"));
                streamMapMtime = mt;
                streamMapLen = fl;
                return streamMapCache;
            } catch (Exception e) {
                BLog.log("stream_map_error", "err", String.valueOf(e));
                return new JSONObject();
            }
        }
    }

    /** Set one key in files/stream_map.json, keeping the others; returns true on success. */
    synchronized boolean putStreamMap(String key, Object value) {
        try {
            synchronized (streamMapLock) {
                JSONObject j = mergeStreamMap(filesDir, key, value);
                File f = new File(filesDir, "stream_map.json");
                streamMapCache = j;
                streamMapMtime = f.lastModified();
                streamMapLen = f.length();
            }
            BLog.log("stream_map_set", "key", key, "value", String.valueOf(value));
            return true;
        } catch (Exception e) {
            BLog.log("stream_map_error", "err", String.valueOf(e));
            return false;
        }
    }

    /** The saved "Run streaming server on" choice: p2p | wifi | eth | local, or "" (automatic). */
    String savedAdvertise() {
        String v = streamMap().optString("advertise", "");
        return isChoice(v) ? v : "";
    }

    /** stream_map.json "model_pid": treat the scanner as this PID's scanners.json entry (e.g. "0x06DA"). */
    int modelPidOverride() {
        return parseModelPidOverride(streamMap());
    }

    static int parseModelPidOverride(JSONObject sm) {
        if (sm == null || sm.isNull("model_pid")) return -1;
        String v = sm.optString("model_pid", "").trim();
        if (v.isEmpty()) return -1;
        try {
            int pid = Integer.decode(v);
            if (pid < 0 || pid > 0xFFFF) {
                BLog.log("stream_map_error", "key", "model_pid", "value", v);
                return -1;
            }
            return pid;
        } catch (NumberFormatException e) {
            BLog.log("stream_map_error", "key", "model_pid", "value", v);
            return -1;
        }
    }

    /** stream_map.json "fps_mode": stock | boost | max (FpsChoice). */
    String fpsMode() {
        return FpsChoice.normalize(streamMap().optString("fps_mode", FpsChoice.STOCK));
    }

    /** stream_map.json "imu" wins over the model. */
    boolean imuOn(ScannerModel model) {
        return streamMap().optBoolean("imu", model.imuPresent);
    }

    boolean p2pWanted() {
        return prefs.getBoolean("p2p", false);
    }

    /** Default for "Larger USB transfers" (on by default on Android 9+; UvcCapture safely caps Android 8.x to 16 KB). */
    static final boolean DEFAULT_BIG_USB_XFERS = true;

    /** "Larger USB transfers" toggle (CompatDialogs), read at each stream start (UvcCapture.BIG_XFER). */
    boolean bigUsbXfers() {
        return prefs.getBoolean(PREF_BIG_USB_XFERS, DEFAULT_BIG_USB_XFERS);
    }

    private JSONObject wifiSettings() {
        JSONObject d = new JSONObject();
        try {
            // Default of the Scan Bridge Wi-Fi settings struct (prop 0x42E) that Creality Scan reads and writes.
            // Stored in wifi.json only; never used for a real network.
            d.put("password", "diybridge01");
            d.put("authMode", "WPA2PSK");
            d.put("encrypType", "AES");
            File f = new File(filesDir, "wifi.json");
            if (f.exists()) {
                byte[] b = new byte[(int) Math.min(f.length(), 65536)];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, n;
                    while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                    JSONObject j = new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8));
                    for (String k : new String[]{"password", "authMode", "encrypType"}) if (j.has(k)) d.put(k, j.getString(k));
                }
            }
        } catch (Exception ignored) {
        }
        return d;
    }

    /** password[63] @0, authMode[32] @0x3f, encrypType[32] @0x5f, ssid[128] @0x7f, 32 zero bytes. */
    byte[] wifiSecurityStruct(String wifiSsid) {
        JSONObject w = wifiSettings();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Hp.fixedUtf8(w.optString("password"), 63), 0, 63);
        o.write(Hp.fixedUtf8(w.optString("authMode"), 32), 0, 32);
        o.write(Hp.fixedUtf8(w.optString("encrypType"), 32), 0, 32);
        o.write(Hp.fixedUtf8(wifiSsid, 128), 0, 128);
        o.write(new byte[32], 0, 32);
        return o.toByteArray();
    }

    synchronized void setWifiSecurity(byte[] data) {
        if (data == null || data.length == 0) {
            BLog.log("wifi_password_set_error", "err", "empty_payload");
            return;
        }
        JSONObject w = wifiSettings();
        try {
            String prev = w.toString();
            String pw = Hp.cstr(data, 0, 63);
            w.put("password", pw);
            String auth = data.length >= 0x5f ? Hp.cstr(data, 0x3f, 32) : "";
            if (!auth.isEmpty()) w.put("authMode", auth);
            String enc = data.length >= 0x7f ? Hp.cstr(data, 0x5f, 32) : "";
            if (!enc.isEmpty()) w.put("encrypType", enc);
            String next = w.toString();
            if (!next.equals(prev)) {
                writeFileAtomic(new File(filesDir, "wifi.json"), next.getBytes(StandardCharsets.UTF_8));
            }
            BLog.log("wifi_password_set", "length", pw.length(), "auth", auth.isEmpty() ? null : auth);
        } catch (Exception e) {
            BLog.log("wifi_password_set_error", "err", String.valueOf(e));
        }
    }
}
