package com.crroar.bridge;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeoutException;

/**
 * The scanner on USB (named after the Otter, the first model; any Orbbec VID 0x2BC5 device is opened,
 * and per-model differences live in {@link ScannerModel}): claims every interface, finds the Orbbec command XU, relays HostProtocol
 * frames through it, offers UVC class requests for the camera
 * controls and runs the single URB reaper thread shared by all bulk/interrupt streams.
 */
public final class Otter {
    public static final int VID = 0x2BC5;
    public static final int PID_OTTER = 0x06DA;

    // UVC request codes
    public static final int SET_CUR = 0x01, GET_CUR = 0x81, GET_MIN = 0x82, GET_MAX = 0x83,
            GET_RES = 0x84, GET_LEN = 0x85, GET_INFO = 0x86, GET_DEF = 0x87;

    // Reply buffer size expected per opcode.
    private static int replySize(int opcode) {
        switch (opcode) {
            case 3: case 5: case 27: return 0x200;
            case 18: case 25: case 30: return 0x400;
            default: return 0x40;
        }
    }

    // HostProtocol opcodes the relay forwards (the safety allow-list).
    private static final Set<Integer> SAFE_OPCODES = new HashSet<>(Arrays.asList(1, 2, 3, 5, 17, 18, 19, 25, 26, 27, 29, 30, 31));
    private static final long[][] SAFE_WRITES = {{28, 0x413}, {4, 1004}};
    // Destructive Orbbec device-management properties blocked on OP_SET_PROPERTY (opcode 2) unless
    // explicitly allow-listed as an exact [opcode, prop] pair in scanners.json extra_writes or files/allow.json writes:
    //   57 (0x39) OB_PROP_REBOOT_DEVICE_BOOL, 62 (0x3E) flash/reset control,
    //  102 (0x66) OB_PROP_BOOT_INTO_RECOVERY_MODE_BOOL, 108 (0x6C) OB_PROP_RESTORE_FACTORY_SETTINGS_BOOL,
    //  110 (0x6E) device/calibration reset.
    // Opcode 26 (0x1A) is GET_CMD_VER (read-only 4-byte prop query, 12-byte frame) observed on Raptor Pro Max;
    // validateTransactFrame() strictly enforces length == 12 so opcode 26 can never carry a write payload.
    private static final Set<Integer> BLOCKED_SET_PROPS = new HashSet<>(Arrays.asList(57, 62, 102, 108, 110));
    static final int OP_GET_CMD_VER = 26;

    static boolean isSetPropertyOpcode(int opcode) {
        return opcode == Hp.OP_SET_PROPERTY;
    }

    static boolean isBlockedSetProperty(int opcode, int prop) {
        if (!isSetPropertyOpcode(opcode)) return false;
        // Reject upper-16-bit masked property IDs (e.g. 0x00010066) as well as exact blocked IDs.
        return (prop & 0xFFFF0000) != 0 || BLOCKED_SET_PROPS.contains(prop & 0xFFFF);
    }

    /** Base allow-list check (without model extra_writes or files/allow.json overrides). */
    static boolean baseOpcodeAllowed(int opcode, int prop) {
        if (isBlockedSetProperty(opcode, prop)) return false;
        if (SAFE_OPCODES.contains(opcode)) return true;
        for (long[] w : SAFE_WRITES) if (w[0] == opcode && w[1] == (prop & 0xFFFFFFFFL)) return true;
        return false;
    }

    /** Completion callback, always called on the reaper thread. */
    public interface Sink {
        void onComplete(Xfer x, int len);

        /** Queue transfers again that Android refused earlier (see {@link #retryLater}); true when none are left. */
        default boolean requeue() { return true; }
    }

    public static final class Xfer {
        public UsbRequest req;
        public ByteBuffer buf;
        public Sink sink;
    }

    public final UsbDevice dev;
    public final UsbDeviceConnection conn;
    public final UsbDesc desc;
    public final String usbSerial;
    private final Map<Integer, UsbInterface> ifaces = new HashMap<>();
    private final File filesDir;
    private UsbDesc.Xu xu;
    private final TreeMap<Integer, Integer> xuLens = new TreeMap<>();
    private final Object xuLock = new Object();
    private final Object closeLock = new Object();
    private int wireReqSeq;              // guarded by xuLock (monotonic 1..65535 wire reqId)
    private int activeCaptures;          // guarded by closeLock
    private boolean connCloseRequested;  // guarded by closeLock
    private final java.util.concurrent.atomic.AtomicBoolean connClosed = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean closed;
    private volatile boolean reaperStopped;
    private final Set<Sink> retry = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.List<UsbRequest> deferredClose = new java.util.ArrayList<>();
    private long lastRetryNs;            // reaper thread only
    private boolean retryRan;            // reaper thread only
    private volatile Thread reaper;
    private long allowMtime = -1, allowLen = -1;
    private Set<Integer> allowOps = java.util.Collections.emptySet();
    private java.util.List<long[]> allowWrites = java.util.Collections.emptyList();
    public volatile String fwVersion, versionSn, versionName, hwVersion, sdkVersion, depthChip, systemChip;
    public volatile int deviceType = -1;
    /** The scanner's scanners.json entry (set by Bridge.applyModel): extra relay opcodes, HID interface. */
    volatile ScannerModel model;
    /** Scanner-clock frame times for models with pts_timestamps (UvcCapture). */
    final PtsClock ptsClock = new PtsClock();

    private Otter(UsbDevice dev, UsbDeviceConnection conn, UsbDesc desc, File filesDir) {
        this.dev = dev;
        this.conn = conn;
        this.desc = desc;
        this.filesDir = filesDir;
        String s = null;
        try { s = dev.getSerialNumber(); } catch (Exception ignored) { }
        if (s == null) s = conn.getSerial();
        this.usbSerial = s == null ? "" : s;
    }

    public static boolean isOrbbec(UsbDevice d) {
        return d != null && d.getVendorId() == VID;
    }

    public static Otter open(UsbManager mgr, UsbDevice dev, File filesDir) throws IOException {
        UsbDeviceConnection c = mgr.openDevice(dev);
        if (c == null) throw new IOException("openDevice failed");
        byte[] raw = c.getRawDescriptors();
        if (raw == null) { c.close(); throw new IOException("no raw descriptors"); }
        UsbDesc d = UsbDesc.parse(raw);
        try (java.io.FileOutputStream f = new java.io.FileOutputStream(new File(filesDir, "otter_descriptors.bin"))) {
            f.write(raw);
        } catch (IOException ignored) {
        }
        Otter o = new Otter(dev, c, d, filesDir);
        try {
            o.init(raw.length);
        } catch (IOException | RuntimeException e) {   // either way the USB device must not stay open
            o.close();
            throw e;
        }
        return o;
    }

    private void init(int rawLen) throws IOException {
        BLog.log("usb_open", "dev", dev.getDeviceName(), "vid", String.format("%04x", dev.getVendorId()),
                "pid", String.format("%04x", dev.getProductId()), "serial", usbSerial, "desc_bytes", rawLen,
                "summary", desc.summary());
        for (UsbDesc.Vs vs : desc.vss.values()) {
            StringBuilder sb = new StringBuilder();
            for (UsbDesc.Profile p : vs.profiles) sb.append(p).append("; ");
            BLog.log("usb_vs_modes", "iface", vs.iface, "ep", String.format("%02x", vs.endpoint), "modes", sb.toString());
        }
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface ui = dev.getInterface(i);
            if (ui.getAlternateSetting() != 0) continue;
            ifaces.put(ui.getId(), ui);
            boolean ok = conn.claimInterface(ui, true);
            BLog.log("usb_claim", "iface", ui.getId(), "class", ui.getInterfaceClass(), "sub", ui.getInterfaceSubclass(),
                    "name", ui.getName(), "ok", ok);
        }
        findXu();
        Thread t = new Thread(this::reapLoop, "usb-reaper");
        t.setPriority(Thread.MAX_PRIORITY);
        reaper = t;
        t.start();
    }

    public UsbInterface iface(int id) {
        return ifaces.get(id);
    }

    public UsbEndpoint endpoint(int ifaceId, int addr) {
        UsbInterface ui = ifaces.get(ifaceId);
        if (ui == null) return null;
        for (int i = 0; i < ui.getEndpointCount(); i++) if (ui.getEndpoint(i).getAddress() == addr) return ui.getEndpoint(i);
        return null;
    }

    public boolean isClosed() {
        return closed;
    }

    /** True once usb-reaper has exited (safe to close native UsbRequest handles even if URBs never drained). */
    public boolean isReaperStopped() {
        return reaperStopped;
    }

    /** Marks the device closing so usb-reaper, xuTransact, and unplug URB drains exit promptly. */
    void beginClose() {
        synchronized (closeLock) {
            closed = true;
        }
    }

    /** Registers an active USB stream/HID capture; returns false once closing so no UsbRequest is queued on a closed conn. */
    boolean retainCapture() {
        synchronized (closeLock) {
            if (closed || connCloseRequested) return false;
            activeCaptures++;
            return true;
        }
    }

    /** Releases a previously retained capture and finishes deferred native conn.close() if close() already timed out. */
    void releaseCapture() {
        boolean finishNow;
        synchronized (closeLock) {
            if (activeCaptures > 0) activeCaptures--;
            finishNow = connCloseRequested && activeCaptures == 0 && (reaper == null || reaperStopped);
        }
        if (finishNow) finishNativeClose();
    }

    private void drainDeferredClose() {
        java.util.List<UsbRequest> toClose;
        synchronized (deferredClose) {
            if (deferredClose.isEmpty()) return;
            toClose = new java.util.ArrayList<>(deferredClose);
            deferredClose.clear();
        }
        for (UsbRequest req : toClose) {
            try { req.close(); } catch (Exception ignored) { }
        }
    }

    private void finishNativeClose() {
        if (!connClosed.compareAndSet(false, true)) return;
        drainDeferredClose();
        for (UsbInterface ui : ifaces.values()) {
            try { conn.releaseInterface(ui); } catch (Exception ignored) { }
        }
        try { conn.close(); } catch (Exception ignored) { }
        BLog.log("usb_closed", "dev", dev.getDeviceName());
    }

    /** Retains undrained UsbRequests so GC finalize() cannot UAF while usb-reaper is running; closed once reaper stops. */
    void deferClose(java.util.List<Xfer> xfers) {
        if (xfers == null || xfers.isEmpty()) return;
        java.util.List<UsbRequest> toCloseNow = null;
        synchronized (deferredClose) {
            for (Xfer x : xfers) {
                if (x == null || x.req == null) continue;
                try { x.req.setClientData(null); } catch (Exception ignored) { }
                if (reaperStopped) {
                    if (toCloseNow == null) toCloseNow = new java.util.ArrayList<>();
                    toCloseNow.add(x.req);
                } else {
                    deferredClose.add(x.req);
                }
            }
        }
        if (toCloseNow != null) {
            for (UsbRequest r : toCloseNow) try { r.close(); } catch (Exception ignored) { }
        }
    }

    /** After close(): waits for usb-reaper to end (within its 250 ms wait for work); true once requests can be freed. */
    boolean awaitReaper(long ms) {
        Thread t = reaper;
        if (reaperStopped || !closed || t == null || t == Thread.currentThread()) return reaperStopped;
        boolean interrupted = Thread.interrupted();
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) Thread.currentThread().interrupt();
        return reaperStopped;
    }

    public UsbDesc.Xu activeXu() {
        return xu;
    }

    public Map<Integer, Integer> xuLengths() {
        return new TreeMap<>(xuLens);
    }

    // ------------------------------------------------------------------ XU
    private void findXu() throws IOException {
        for (UsbDesc.Vc vc : desc.vcs.values()) {
            for (UsbDesc.Xu x : vc.xus) {
                TreeMap<Integer, Integer> lens = new TreeMap<>();
                byte[] b = new byte[2];
                for (int sel = 1; sel <= 8; sel++) {
                    int r = conn.controlTransfer(0xA1, GET_LEN, sel << 8, (x.unitId << 8) | x.vcIface, b, 2, 500);
                    if (r == 2) lens.put(sel, Hp.u16(b, 0));
                }
                BLog.log("xu_found", "vc_iface", x.vcIface, "unit", x.unitId, "guid", x.guidStr(),
                        "controls", x.numControls, "lens", lens.toString());
                if (lens.containsValue(64) && lens.containsValue(512) && lens.containsValue(1024) && xu == null) {
                    xu = x;
                    xuLens.putAll(lens);
                }
            }
        }
        if (xu == null) throw new IOException("Orbbec command XU (64/512/1024-byte controls) not found");
        BLog.log("xu_using", "vc_iface", xu.vcIface, "unit", xu.unitId);
    }

    /** Smallest XU control that fits size (the SDK uses 64->sel2, 512->sel1, 1024->sel3). */
    private int selectorFor(int size) throws IOException {
        int best = -1, bestLen = Integer.MAX_VALUE;
        for (Map.Entry<Integer, Integer> e : xuLens.entrySet()) {
            if (e.getValue() >= size && e.getValue() < bestLen) { best = e.getKey(); bestLen = e.getValue(); }
        }
        if (best < 0) throw new IOException("no XU control can hold " + size + " bytes");
        return best;
    }

    /** Allocates the next non-zero 16-bit wire request ID (never repeating consecutively). */
    static int nextWireReqId(int prev) {
        int next = (prev + 1) & 0xFFFF;
        return next == 0 ? 1 : next;
    }

    /**
     * Validates a raw XU reply against the expected opcode, wire reqId, and received byte count.
     * Returns a copy trimmed to exact declared frame length with callerReqId restored, or null if not yet matching.
     * Throws IOException if the matching reply declares more bytes than the USB read returned (prevents TCP 8090 desync).
     */
    static byte[] matchXuReply(byte[] in, int r, int opcode, int wireReqId, int callerReqId) throws IOException {
        if (in == null || r < 8) return null;
        int magic = Hp.u16(in, 0), half = Hp.u16(in, 2), rspOp = Hp.u16(in, 4), rid = Hp.u16(in, 6);
        if (magic != Hp.RSP_MAGIC || rspOp != opcode || rid != wireReqId) return null;
        int total = 8 + half * 2;
        if (total > r) {
            throw new IOException("XU reply truncated (got " + r + " B, header declares " + total + " B for op " + opcode + ")");
        }
        byte[] reply = Arrays.copyOf(in, total);
        Hp.putU16(reply, 6, callerReqId);
        return reply;
    }

    /** XU.transact: SET_CUR the padded frame, then GET_CUR until the matching RB reply shows up. */
    private byte[] xuTransact(byte[] frame, int opcode) throws IOException {
        int callerReqId = Hp.u16(frame, 6);
        int sendSel = selectorFor(frame.length);
        int recvSel = selectorFor(replySize(opcode));
        int sendLen = xuLens.get(sendSel), recvLen = xuLens.get(recvSel);
        int wIndex = (xu.unitId << 8) | xu.vcIface;
        byte[] out = Arrays.copyOf(frame, sendLen);
        byte[] in = new byte[recvLen];
        synchronized (xuLock) {
            if (closed) throw new IOException("device closed");
            int wireReqId = wireReqSeq = nextWireReqId(wireReqSeq);
            Hp.putU16(out, 6, wireReqId);
            long t0 = System.nanoTime();
            int r = conn.controlTransfer(0x21, SET_CUR, sendSel << 8, wIndex, out, sendLen, 1000);
            if (r < 0) throw new IOException("XU SET_CUR failed (" + r + ")");
            int fails = 0;
            // At least 1 s: a Raptor Pro Max takes up to 340 ms for some requests, and 100 polls alone can be over sooner.
            // After the first 100 the polls are spaced out, so a slow request doesn't flood the scanner.
            for (int i = 0; !closed && System.nanoTime() - t0 < 2_500_000_000L
                    && (i < 100 || System.nanoTime() - t0 < 1_000_000_000L); i++) {
                r = conn.controlTransfer(0xA1, GET_CUR, recvSel << 8, wIndex, in, recvLen, 500);
                if (closed) throw new IOException("device closed");
                if (r < 0) {
                    if (++fails >= 3) throw new IOException("XU GET_CUR failed (" + r + ")");
                } else {
                    byte[] reply = matchXuReply(in, r, opcode, wireReqId, callerReqId);
                    if (reply != null) {
                        SessionStats.xuRoundTrip(System.nanoTime() - t0);     // HostProtocol -> scanner reply time
                        return reply;
                    }
                }
                try {
                    Thread.sleep(i < 100 ? 1 : 5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }
            if (closed) throw new IOException("device closed");
            BLog.log("xu_timeout", "opcode", opcode, "req_id", callerReqId, "wire_req_id", wireReqId, "last", Hp.hex(in, 16));
            return null;
        }
    }

    /** Validates HostProtocol frame framing & opcode/length invariants; returns error reply or null if valid. */
    static byte[] validateTransactFrame(byte[] frame, int opcode) {
        if (frame == null || frame.length < 8) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", "short_frame", "len", frame == null ? 0 : frame.length);
            return Hp.error(opcode, 0, 2);
        }
        int magic = Hp.u16(frame, 0);
        int declaredLen = 8 + Hp.u16(frame, 2) * 2;
        int frameOp = Hp.u16(frame, 4);
        int reqId = Hp.u16(frame, 6);
        if (magic != Hp.REQ_MAGIC || declaredLen != frame.length) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", "bad_framing", "magic", magic, "declared", declaredLen, "len", frame.length);
            return Hp.error(opcode, reqId, 2);
        }
        if (frameOp != opcode) {
            BLog.log("blocked_opcode", "opcode", opcode, "frame_opcode", frameOp, "why", "opcode_mismatch");
            return Hp.error(opcode, reqId, 2);
        }
        if (isSetPropertyOpcode(opcode) && frame.length != 16) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", frame.length < 16 ? "truncated" : "oversized", "len", frame.length);
            return Hp.error(opcode, reqId, 2);
        }
        // Opcode 26 (GET_CMD_VER) is strictly a 4-byte read-only property-ID query (8-byte hdr + 4-byte prop = 12 bytes).
        if (opcode == OP_GET_CMD_VER && frame.length != 12) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", "invalid_len", "len", frame.length);
            return Hp.error(opcode, reqId, 2);
        }
        if ((opcode == Hp.OP_GET_PROPERTY || opcode == Hp.OP_INIT_READ_RAW || opcode == Hp.OP_FINISH_READ_RAW) && frame.length < 12) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", "truncated", "len", frame.length);
            return Hp.error(opcode, reqId, 2);
        }
        if (opcode == Hp.OP_READ_RAW && frame.length < 20) {
            BLog.log("blocked_opcode", "opcode", opcode, "why", "truncated", "len", frame.length);
            return Hp.error(opcode, reqId, 2);
        }
        return null;
    }

    /** OtterLink.transact: safety filter, then the XU relay. Returns null on timeout. */
    public byte[] transact(byte[] frame, int opcode) throws IOException {
        byte[] err = validateTransactFrame(frame, opcode);
        if (err != null) return err;
        int prop = frame.length >= 12 ? Hp.u32(frame, 8) : -1;
        if (!opcodeAllowed(opcode, prop)) {
            // e.g. a *bridge* firmware upgrade (file transfer) must never reach the scanner
            BLog.log("blocked_opcode", "opcode", opcode, "prop", prop, "head", Hp.hex(frame, 24));
            return Hp.error(opcode, Hp.u16(frame, 6), 2);
        }
        return xuTransact(frame, opcode);
    }

    /**
     * SAFE_OPCODES/SAFE_WRITES, the model's extra_opcodes/extra_writes (scanners.json), plus files/allow.json
     * ({"opcodes":[..],"writes":[[op,prop],..]}), re-read when changed. Blocked SET_PROPERTY IDs require an
     * explicit [opcode, prop] entry in extra_writes / allow.json writes (never overridden by opcode-only lists).
     */
    /** Sets Linux/Android thread nice priority safely (no-op in pure-JVM unit tests). */
    static void setThreadPriority(int priority) {
        try {
            android.os.Process.setThreadPriority(priority);
        } catch (Throwable ignored) {
        }
    }

    private boolean opcodeAllowed(int opcode, int prop) {
        if (baseOpcodeAllowed(opcode, prop)) return true;
        boolean blockedSet = isBlockedSetProperty(opcode, prop);
        long up = prop & 0xFFFFFFFFL;
        ScannerModel m = model;
        if (m != null) {
            if (blockedSet) {
                for (long[] w : m.extraWrites) if (w[0] == opcode && w[1] == up) return true;
            } else if (m.opcodeAllowed(opcode, prop)) {
                return true;
            }
        }
        File f = new File(filesDir, "allow.json");
        synchronized (this) {
            if (!f.exists()) {
                allowMtime = -1;
                allowLen = -1;
                allowOps = java.util.Collections.emptySet();
                allowWrites = java.util.Collections.emptyList();
                return false;
            }
            long mt = f.lastModified(), fl = f.length();
            if (mt != allowMtime || fl != allowLen) {
                Set<Integer> opsSet = new HashSet<>();
                java.util.List<long[]> wrList = new java.util.ArrayList<>();
                try (FileInputStream in = new FileInputStream(f)) {
                    byte[] b = new byte[(int) Math.min(fl, 65536)];
                    int off = 0, n;
                    while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                    JSONObject j = new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8));
                    JSONArray ops = j.optJSONArray("opcodes");
                    if (ops != null) for (int i = 0; i < ops.length(); i++) opsSet.add(ops.getInt(i));
                    JSONArray wr = j.optJSONArray("writes");
                    if (wr != null) for (int i = 0; i < wr.length(); i++) {
                        JSONArray p = wr.getJSONArray(i);
                        wrList.add(new long[]{p.getInt(0), p.getLong(1)});
                    }
                    allowOps = opsSet;
                    allowWrites = wrList;
                    allowMtime = mt;
                    allowLen = fl;
                } catch (Exception e) {
                    // Fail closed: a corrupted/truncated allow.json must revoke previously cached overrides.
                    allowOps = java.util.Collections.emptySet();
                    allowWrites = java.util.Collections.emptyList();
                    allowMtime = mt;
                    allowLen = fl;
                    BLog.log("allow_json_error", "err", e.getClass().getSimpleName());
                }
            }
            if (!blockedSet && allowOps.contains(opcode)) return true;
            for (long[] w : allowWrites) if (w[0] == opcode && w[1] == up) return true;
            return false;
        }
    }

    /** Read OBVersionInfo (struct prop 1000) straight from the scanner. */
    public String probeVersion() {
        byte[] frame = new byte[12];
        Hp.putU16(frame, 0, Hp.REQ_MAGIC);
        Hp.putU16(frame, 2, 2);
        Hp.putU16(frame, 4, Hp.OP_GET_STRUCT);
        Hp.putU16(frame, 6, 1);
        Hp.putU32(frame, 8, Hp.PROP_VERSION_INFO);
        try {
            byte[] r = xuTransact(frame, Hp.OP_GET_STRUCT);
            if (r == null) { BLog.log("probe_failed", "why", "no reply"); return null; }
            int status = r.length >= 10 ? Hp.u16(r, 8) : -1;   // a reply can be cut short
            int n = r.length - 10;
            if (status == 0 && n >= 164) {
                fwVersion = Hp.cstr(r, 10, 16);
                hwVersion = Hp.cstr(r, 26, 16);
                sdkVersion = Hp.cstr(r, 42, 16);
                depthChip = Hp.cstr(r, 58, 16);
                systemChip = Hp.cstr(r, 74, 16);
                versionSn = Hp.cstr(r, 10 + 80, 16);
                deviceType = Hp.u32(r, 106);
                versionName = Hp.cstr(r, 110, 16);
                BLog.log("probe", "firmware", fwVersion, "hardware", hwVersion, "sdk", sdkVersion,
                        "depthChip", depthChip, "systemChip", systemChip, "sn", versionSn,
                        "type", deviceType, "name", versionName);
                return fwVersion;
            }
            BLog.log("probe_failed", "status", status, "raw", Hp.hex(r, 64));
        } catch (IOException e) {
            BLog.log("probe_failed", "err", e.getMessage());
        }
        return null;
    }

    // ------------------------------------------------------------------ UVC class requests
    /** Serialized EP0 control transfer (shares xuLock with XU/close so concurrent streams never race EP0). */
    public int controlTransfer(int reqType, int req, int value, int index, byte[] buf, int len, int timeoutMs) {
        synchronized (xuLock) {
            if (closed) return -1;
            return conn.controlTransfer(reqType, req, value, index, buf, len, timeoutMs);
        }
    }

    /** Stops a UVC bulk streaming endpoint cleanly under xuLock: CLEAR_FEATURE(ENDPOINT_HALT) + SET_INTERFACE(alt 0). */
    public int[] stopStreamingEndpoint(int endpoint, int vsIface) {
        synchronized (xuLock) {
            if (closed) return new int[]{-1, 0};
            int r1 = conn.controlTransfer(0x02, 0x01, 0, endpoint, null, 0, 500);
            UsbInterface ui = iface(vsIface);
            boolean r2 = ui != null && conn.setInterface(ui);
            return new int[]{r1, r2 ? 1 : 0};
        }
    }

    /** GET_* on an entity control. Returns bytes read or <0. */
    public int ctrlGet(int req, int selector, int entity, int vcIface, byte[] buf, int len) {
        return controlTransfer(0xA1, req, selector << 8, (entity << 8) | vcIface, buf, len, 1000);
    }

    public int ctrlSet(int selector, int entity, int vcIface, byte[] buf, int len) {
        return controlTransfer(0x21, SET_CUR, selector << 8, (entity << 8) | vcIface, buf, len, 1000);
    }

    // ------------------------------------------------------------------ reaper
    /** Have the reaper call s.requeue() every 20 ms or so until it returns true. */
    void retryLater(Sink s) {
        retry.add(s);
    }

    void cancelRetry(Sink s) {
        if (s != null) retry.remove(s);
    }

    /** On the reaper thread only: it has ended before the connection is closed, so no request is queued on a closed one. */
    private void retryQueues() {
        long now = System.nanoTime();
        if (retryRan && now - lastRetryNs < 20_000_000L) return;
        retryRan = true;
        lastRetryNs = now;
        for (Sink s : retry) {
            boolean done = true;
            try {
                done = s.requeue();
            } catch (RuntimeException e) {
                BLog.log("usb_sink_error", "err", String.valueOf(e));
            }
            if (done) retry.remove(s);
        }
    }

    private void reapLoop() {
        setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        int nulls = 0;
        try {
            while (!closed) {
                if (!retry.isEmpty()) retryQueues();
                UsbRequest r;
                try {
                    r = conn.requestWait(retry.isEmpty() ? 250 : 20);
                } catch (TimeoutException e) {
                    continue;
                } catch (Exception e) {
                    if (closed) break;
                    BLog.log("usb_reap_error", "err", String.valueOf(e));
                    sleep(5);
                    continue;
                }
                if (r == null) {
                    if (++nulls % 1000 == 1 && !closed) BLog.log("usb_reap_null", "count", nulls);
                    sleep(2);
                    continue;
                }
                Object cd = r.getClientData();
                if (!(cd instanceof Xfer)) continue;
                Xfer x = (Xfer) cd;
                try {
                    x.sink.onComplete(x, x.buf.position());
                } catch (Throwable t) {
                    BLog.log("usb_sink_error", "err", String.valueOf(t));
                }
            }
        } finally {
            boolean finishNow;
            synchronized (closeLock) {
                reaperStopped = true;
                finishNow = connCloseRequested && activeCaptures == 0;
            }
            drainDeferredClose();
            if (finishNow) finishNativeClose();
        }
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    public void close() {
        synchronized (closeLock) {
            closed = true;    // set before xuLock so an in-flight xuTransact() poll loop exits promptly
            connCloseRequested = true;
        }
        synchronized (xuLock) {
            // wait for any in-flight control transfer to finish before closing conn
        }
        Thread r = reaper;
        if (r != null && r != Thread.currentThread()) {
            boolean interrupted = Thread.interrupted();
            long deadline = System.nanoTime() + 1_000_000_000L;
            try {
                while (r.isAlive()) {
                    long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                    if (leftMs <= 0) break;
                    try {
                        r.join(leftMs);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        boolean canCloseNow;
        int remainingCaptures;
        boolean reaperDone;
        synchronized (closeLock) {
            reaperDone = r == null || reaperStopped;
            remainingCaptures = activeCaptures;
            canCloseNow = reaperDone && remainingCaptures == 0;
        }
        if (canCloseNow) {
            finishNativeClose();
        } else {
            BLog.log("usb_close_deferred", "dev", dev.getDeviceName(),
                    "reaper_stopped", reaperDone, "active_captures", remainingCaptures);
        }
    }
}
