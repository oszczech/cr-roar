package com.crroar.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Core bridge lifecycle and USB/server coordinator. Delegates persistent configuration to {@link BridgeConfig},
 * network transitions & policy guards to {@link NetworkMonitor}, and scanner profile/protocol tables to
 * {@link ScannerProfiles}.
 */
public final class Bridge {
    // stream name -> OBStreamType
    static final int ST_IR = 1, ST_COLOR = 2, ST_DEPTH = 3, ST_ACCEL = 4, ST_GYRO = 5, ST_IR_L = 6, ST_IR_R = 7;

    /**
     * A stream the bridge serves: (stream name, stream type, VC interface number, RTSP port). Built per
     * attached scanner from its {@link ScannerModel} (scanners.json "interfaces").
     */
    static final class Role {
        final String name; final int type, vc, vsIndex, port;
        Role(String n, int t, int v, int idx, int p) { name = n; type = t; vc = v; vsIndex = idx; port = p; }
        /** Key for the per-node lock/holder maps: one capture node = one VideoStreaming interface. */
        int nodeKey() { return vc * 256 + vsIndex; }
        @Override public String toString() { return name + "@VC" + vc + (vsIndex > 0 ? "#" + vsIndex : "") + ":" + port; }
    }

    /** IR encodings this app can synthesize from Y8 (RleCodec, IrJpeg). */
    static final Set<String> IR_ENCODERS = new java.util.HashSet<>(Arrays.asList("RLE ", "MJPG"));

    static final int PROP_RLE_PARAMS = ScannerProfiles.PROP_RLE_PARAMS;
    static final int PROP_LINE_SCAN_LEFT = ScannerProfiles.PROP_LINE_SCAN_LEFT;
    static final int PROP_LINE_SCAN_RIGHT = ScannerProfiles.PROP_LINE_SCAN_RIGHT;
    static final int LIGHT_ALL = ScannerProfiles.LIGHT_ALL;
    static final int PROP_DEPTH_WORK_MODE = ScannerProfiles.PROP_DEPTH_WORK_MODE;
    static final int OP_SET_STRUCT_EXT = ScannerProfiles.OP_SET_STRUCT_EXT;
    static final int PROP_EFFECTIVE_PROFILES = ScannerProfiles.PROP_EFFECTIVE_PROFILES;
    static final int PROP_SCANNER_ATTACHED = ScannerProfiles.PROP_SCANNER_ATTACHED;
    static final int PROP_DEVICE_STATUS = ScannerProfiles.PROP_DEVICE_STATUS;
    static final int PROP_WIFI_SECURITY = ScannerProfiles.PROP_WIFI_SECURITY;
    static final String PREF_BIG_USB_XFERS = BridgeConfig.PREF_BIG_USB_XFERS;

    static int typeOf(String name) {
        switch (name) {
            case "ir": return ST_IR;
            case "color": return ST_COLOR;
            case "depth": return ST_DEPTH;
            case "accel": return ST_ACCEL;
            case "gyro": return ST_GYRO;
            case "ir_l": return ST_IR_L;
            case "ir_r": return ST_IR_R;
            default: return 0;
        }
    }

    static boolean isIr(int t) { return t == ST_IR || t == ST_IR_L || t == ST_IR_R; }

    static int obFourcc(String s) {
        s = (s + "    ").substring(0, 4);
        return s.charAt(0) << 24 | s.charAt(1) << 16 | s.charAt(2) << 8 | s.charAt(3);
    }

    // ---------------------------------------------------------------------------------------------
    public final Context ctx;
    private final UsbManager usb;
    private final SharedPreferences prefs;
    public final File filesDir;
    final BridgeConfig cfg;
    final NetworkMonitor netMon;
    final ScannerProfiles profiles;

    public volatile Otter otter;
    /** True only after the attached scanner's model & firmware probe succeed; gates GVCP discovery. */
    volatile boolean scannerReady;
    private final Object usbLock = new Object();
    private final Map<Integer, Semaphore> nodeLocks = new ConcurrentHashMap<>();
    /** The RTSP session streaming from each VC node (for takeover of stale holders). */
    final Map<Integer, RtspServer.Session> nodeHolders = new ConcurrentHashMap<>();
    /** Node key -> the capture both IR cameras share on scanners that send them on one stream (irCameraTag). */
    final Map<Integer, SharedIrCapture> sharedIr = new HashMap<>();
    private final Random rnd = new Random();

    volatile Gvcp gvcp;
    volatile HostServer host;
    /** Copy-on-write: stop() replaces it while closeOtter (USB detach thread) iterates it. */
    final List<RtspServer> rtsp = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile ImuServer imu;
    final CameraControls controls;
    final IrGate irGate;
    final IrPairs irPairs = new IrPairs();
    volatile boolean running;
    final P2pGroup p2p;
    final LinkTest linkTest = new LinkTest(this);
    final MirrorWatch mirrorWatch;
    final Dash dash = new Dash(this);
    volatile long permissionPending;
    volatile String pendingPermDevice;
    volatile boolean usbOpening;
    volatile String lastUsbError;
    private final Object usbRetryLock = new Object();
    private java.util.concurrent.ScheduledExecutorService usbRetryExec;
    private java.util.concurrent.ScheduledFuture<?> usbRetryTask;
    private int usbRetryAttempt;
    private static final long[] USB_RETRY_MS = {2000L, 5000L, 10_000L};
    final java.util.concurrent.atomic.AtomicInteger scannerOpens = new java.util.concurrent.atomic.AtomicInteger(),
            scannerDetaches = new java.util.concurrent.atomic.AtomicInteger();

    // ExtensionInfo / GVCP config
    final String bridgeSn;
    final String bridgeVersion = "1.3.5";
    final int bridgePid = 0x0C01;
    final String wifiSsid = "Creality_Scan_Pocket_D1Y001";

    // Scanner model (scanners.json). Without a scanner: the Otter, so ExtensionInfo / test pattern behave as before.
    volatile ScannerModel model;
    volatile boolean lastExternalPower;
    volatile List<Role> roles = Collections.emptyList();
    volatile Map<String, String> roleSource = Collections.emptyMap();
    /** Network chosen at Start; fixed until Stop (the UI greys the choice out while running). */
    public volatile String lockedAdvertise;
    /** Debug: serve {@link TestPattern} frames while no scanner is attached (pref test_pattern). */
    volatile boolean testPattern;

    public Bridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.mirrorWatch = new MirrorWatch(true, this::acceptsMirrorBroadcast,
                ip -> MirrorClient.onBroadcast(this.ctx, ip, true, activeControlPeer()));
        this.usb = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        this.prefs = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        this.filesDir = ctx.getFilesDir();
        this.cfg = new BridgeConfig(filesDir, prefs);
        this.profiles = new ScannerProfiles(this, cfg);
        this.netMon = new NetworkMonitor(this.ctx, new NetworkMonitor.Callbacks() {
            @Override public boolean isRunning() { return running; }
            @Override public String lockedAdvertise() { return lockedAdvertise; }
            @Override public void killAndDropPeers(java.util.function.Predicate<String> ipMatch, String why) {
                HostServer hs = host;
                if (hs != null) hs.killPeer(ipMatch, why);
                dropPeer(ipMatch, why);
            }
            @Override public void killLocalIps(java.util.Set<String> localIps, String why) {
                dropLocalIps(localIps, why);
            }
            @Override public void rebindDiscovery() {
                Gvcp g = gvcp;
                if (g != null) g.rebind();
                mirrorWatch.rebind();
            }
            @Override public void onEvent(String text) { dash.event(text); }
        });
        this.bridgeSn = "CRROAR" + idSuffix(ctx);
        this.controls = new CameraControls(this);
        this.irGate = new IrGate(filesDir);
        useDefaultModel();
        this.p2p = new P2pGroup(ctx);
        this.p2p.onLeave = (remaining, goIp) -> {
            if (remaining > 0) return;
            String gw = goIp != null ? goIp : "192.168.49.1";
            int dot = gw.lastIndexOf('.');
            if (dot <= 0) return;
            String prefix = gw.substring(0, dot + 1);
            new Thread(() -> {
                java.util.function.Predicate<String> p2pPeer = ip -> ip != null && ip.startsWith(prefix) && !ip.equals(gw);
                HostServer hs = host;
                if (hs != null) hs.killPeer(p2pPeer, "left Wi-Fi Direct");
                dropPeer(p2pPeer, "left Wi-Fi Direct");
            }, "p2p-cleanup").start();
        };
        this.p2p.onNote = dash::event;
    }

    /** Closes the RTSP and IMU sessions of matching peers; returns how many were closed. */
    int dropPeer(java.util.function.Predicate<String> ipMatch, String why) {
        if (!running) return 0;
        int n = 0;
        for (RtspServer s : new ArrayList<>(rtsp)) n += s.killPeer(ipMatch, why);
        ImuServer i = imu;
        if (i != null) n += i.killPeer(ipMatch, why);
        if (n > 0) {
            irGate.reset();
            BLog.log("peer_cleanup", "why", why, "sessions", n);
            SessionStats.cur.peerCleanups.addAndGet(n);
            dash.event("Closed " + n + " orphaned stream session" + (n == 1 ? "" : "s") + " (" + why + ")");
        }
        return n;
    }

    /** Closes control/RTSP/IMU sockets bound to dead local interface IPs (e.g. same-subnet DHCP IP change). */
    int dropLocalIps(java.util.Set<String> localIps, String why) {
        if (!running || localIps == null || localIps.isEmpty()) return 0;
        int n = 0;
        HostServer hs = host;
        if (hs != null) n += hs.killLocalIp(localIps, why);
        for (RtspServer s : new ArrayList<>(rtsp)) n += s.killLocalIp(localIps, why);
        ImuServer i = imu;
        if (i != null) n += i.killLocalIp(localIps, why);
        if (n > 0) {
            irGate.reset();
            BLog.log("peer_cleanup", "why", why, "sessions", n);
            SessionStats.cur.peerCleanups.addAndGet(n);
            dash.event("Closed " + n + " orphaned session" + (n == 1 ? "" : "s") + " (" + why + ")");
        }
        return n;
    }

    /** Called when an IR RTSP session stops: resets IrGate once no IR streams remain active. */
    void onIrStreamStopped() {
        for (RtspServer s : rtsp) {
            if (!isColorPort(s.port) && s.stat.active.get() > 0) return;
        }
        irGate.reset();
    }

    /** True if any RTSP port currently has an active stream to peerIp (protects active PCs from idle TCP eviction). */
    boolean hasActiveStreamForPeer(String peerIp) {
        if (peerIp == null || peerIp.isEmpty()) return false;
        for (RtspServer s : rtsp) {
            if (s.stat.active.get() > 0 && peerIp.equals(s.stat.peer)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ lifecycle

    public synchronized void start() throws Exception {
        if (running) return;
        running = true;
        try {
            startServers();
        } catch (Throwable e) {
            BLog.log("bridge_start_failed", "err", String.valueOf(e));
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (msg.contains("EACCES") || msg.contains("EPERM") || msg.toLowerCase(java.util.Locale.US).contains("permission denied"))
                msg += " (check Network permission in Android/GrapheneOS Settings)";
            dash.event("Couldn't start the bridge: " + msg);
            stop();
            if (e instanceof Error) throw (Error) e;
            if (e instanceof Exception) throw (Exception) e;
            throw new RuntimeException(e);
        }
    }

    private void startServers() throws Exception {
        lockedAdvertise = effectiveAdvertise();
        BLog.log("network_locked", "advertise", lockedAdvertise);
        Gvcp.Cfg gcfg = new Gvcp.Cfg();
        gcfg.mac = cfg.mac();
        gcfg.sn = bridgeSn;
        gcfg.version = bridgeVersion;
        gcfg.pid = bridgePid;
        gcfg.advertise = () -> lockedAdvertise != null ? lockedAdvertise : effectiveAdvertise();
        gcfg.ready = () -> testPattern || (scannerReady && otter != null && !otter.isClosed());
        gcfg.activeControl = ip -> host != null && host.hasConn(ip);
        gvcp = new Gvcp(gcfg);
        testPattern = prefs.getBoolean("test_pattern", false);
        if (testPattern) {
            BLog.log("test_pattern_mode", "gvcp", "off", "note", "synthetic frames when no scanner is attached; not discoverable");
            dash.event("TEST PATTERN mode: not discoverable, synthetic frames");
        } else {
            gvcp.start();
        }
        host = new HostServer(this, 8090);
        host.start();
        useDefaultModel();
        for (int port : new java.util.LinkedHashSet<>(model.streamPorts.values())) {
            RtspServer s = new RtspServer(this, port);
            s.start();
            rtsp.add(s);
        }
        imu = new ImuServer(this, model.imuPort);
        imu.start();
        if (BuildConfig.DEBUG) linkTest.start();
        mirrorWatch.start();
        SessionStats.reset();
        dash.start();
        dash.event("Bridge started");
        BLog.log("bridge_started", "pid", "0x" + Integer.toHexString(bridgePid), "version", bridgeVersion, "sn", bridgeSn);
        p2p.capabilities();
        if (prefs.getBoolean("p2p", false)) p2p.start();
        netMon.start();
        new Thread(this::scanUsb, "usb-init").start();
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        scannerReady = false;
        if (gvcp != null) gvcp.stop();
        if (host != null) host.stop();
        for (RtspServer s : rtsp) s.stop();
        rtsp.clear();
        if (imu != null) imu.stop();
        p2p.stop();
        netMon.stop();
        cancelUsbRetry(true);
        linkTest.stop();
        mirrorWatch.stop();
        dash.event("Bridge stopped");
        SessionStats.cur.stopMs = System.currentTimeMillis();
        dash.stop();
        lockedAdvertise = null;
        synchronized (usbLock) {
            closeOtter("service stop");
        }
        BLog.log("bridge_stopped");
    }

    // ------------------------------------------------------------------ USB attach/detach

    public UsbDevice findDevice() {
        for (UsbDevice d : usb.getDeviceList().values()) if (Otter.isOrbbec(d)) return d;
        return null;
    }

    /** Opens the scanner if it is attached and permitted; requests permission otherwise. */
    public void scanUsb() {
        UsbDevice d = findDevice();
        if (d == null) {
            BLog.log("usb_absent");
            return;
        }
        onAttached(d);
    }

    public void onAttached(UsbDevice d) {
        if (!running || !Otter.isOrbbec(d)) return;
        synchronized (usbLock) {
            if (!running) return;
            if (otter != null && !otter.isClosed()) {
                if (otter.dev.getDeviceName().equals(d.getDeviceName())) return;
                closeOtter("replaced");
            }
            if (!usb.hasPermission(d)) {
                long now = System.currentTimeMillis();
                if (now - permissionPending < 60000 && d.getDeviceName().equals(pendingPermDevice)) return;
                permissionPending = now;
                pendingPermDevice = d.getDeviceName();
                BLog.log("usb_permission_request", "dev", d.getDeviceName());
                BridgeService.requestPermission(ctx, usb, d);
                return;
            }
            usbOpening = true;
            lastUsbError = null;
            Otter o = null;
            try {
                o = Otter.open(usb, d, filesDir);
                if (!running) {
                    o.close();
                    return;
                }
                scannerReady = false;
                applyModel(o);
                String fw = o.probeVersion();
                if (fw != null) prefs.edit().putString("sub_fw_" + d.getProductId(), fw).apply();
                profiles.logEffectiveProfiles(o, "open");
                if (!running) {
                    o.close();
                    profiles.clearSession();
                    useDefaultModel();
                    return;
                }
                otter = o;
                scannerReady = true;
                cancelUsbRetry(false);
                usbRetryAttempt = 0;
                BLog.log("scanner_ready", "pid", d.getProductId(), "fw", fw, "serial", o.usbSerial);
                scannerOpens.incrementAndGet();
                if (imu != null) imu.ensureReader();
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                lastUsbError = msg;
                BLog.log("usb_open_failed", "dev", d.getDeviceName(), "err", String.valueOf(e));
                scannerReady = false;
                otter = null;
                if (o != null) {
                    try { o.close(); } catch (Exception ignored) { }
                }
                controls.invalidateCache();
                profiles.clearSession();
                useDefaultModel();
                scheduleUsbRetry(d.getDeviceName());
            } finally {
                usbOpening = false;
            }
        }
    }

    private void scheduleUsbRetry(String devName) {
        synchronized (usbRetryLock) {
            if (!running || usbRetryAttempt >= USB_RETRY_MS.length) return;
            long delay = USB_RETRY_MS[usbRetryAttempt++];
            if (usbRetryTask != null) usbRetryTask.cancel(false);
            if (usbRetryExec == null) {
                usbRetryExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "usb-retry");
                    t.setDaemon(true);
                    return t;
                });
            }
            BLog.log("usb_open_retry_scheduled", "dev", devName, "attempt", usbRetryAttempt, "delay_ms", delay);
            try {
                usbRetryTask = usbRetryExec.schedule(() -> {
                    if (!running || otter != null) return;
                    scanUsb();
                }, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception ignored) { }
        }
    }

    private void cancelUsbRetry(boolean shutdown) {
        synchronized (usbRetryLock) {
            if (usbRetryTask != null) { usbRetryTask.cancel(false); usbRetryTask = null; }
            if (shutdown && usbRetryExec != null) { usbRetryExec.shutdownNow(); usbRetryExec = null; }
        }
    }

    public void onDetached(UsbDevice d) {
        if (d != null && !Otter.isOrbbec(d)) return;
        synchronized (usbLock) {
            cancelUsbRetry(false);
            usbRetryAttempt = 0;
            lastUsbError = null;
            if (d == null || d.getDeviceName().equals(pendingPermDevice)) {
                pendingPermDevice = null;
                permissionPending = 0;
            }
            Otter o = otter;
            if (o != null && (d == null || o.dev.getDeviceName().equals(d.getDeviceName()))) {
                closeOtter("detached");
                scannerDetaches.incrementAndGet();
            }
        }
    }

    private void closeOtter(String why) {
        scannerReady = false;
        Otter o = otter;
        otter = null;
        irGate.reset();
        if (o == null) return;
        BLog.log("scanner_closing", "why", why);
        o.beginClose();
        for (RtspServer s : rtsp) s.stopAllStreams();
        if (imu != null) imu.stopReader();
        boolean interrupted = false;
        for (int vc : new java.util.TreeSet<>(nodeLocks.keySet())) {
            Semaphore s = nodeLock(vc);
            try {
                if (s.tryAcquire(3, java.util.concurrent.TimeUnit.SECONDS)) s.release();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        o.close();
        controls.invalidateCache();
        profiles.clearSession();
        useDefaultModel();
    }

    // ------------------------------------------------------------------ scanner model & stream roles

    private void useDefaultModel() {
        ScannerModel m = ScannerModel.forPid(ScannerModel.loadDocument(ctx, filesDir), Otter.PID_OTTER);
        Map<Integer, String> names = new java.util.TreeMap<>();
        Map<Integer, Integer> vsCount = new java.util.TreeMap<>();
        if (m.interfaces != null) for (int[] v : m.interfaces.values()) {
            names.put(v[0], "");
            vsCount.put(v[0], Math.max(v[1] + 1, vsCount.containsKey(v[0]) ? vsCount.get(v[0]) : 1));
        }
        model = m;
        roles = m.resolveRoles(names, vsCount, null);
        roleSource = Collections.emptyMap();
    }

    private void applyModel(Otter o) {
        JSONObject doc = ScannerModel.loadDocument(ctx, filesDir);
        int forced = cfg.modelPidOverride();
        ScannerModel m = ScannerModel.forPid(doc, forced >= 0 ? forced : o.dev.getProductId());
        Map<Integer, String> names = new java.util.TreeMap<>();
        for (int i = 0; i < o.dev.getInterfaceCount(); i++) {
            android.hardware.usb.UsbInterface ui = o.dev.getInterface(i);
            if (ui.getAlternateSetting() == 0 && ui.getInterfaceClass() == 14 && ui.getInterfaceSubclass() == 1)
                names.put(ui.getId(), ui.getName() == null ? "" : ui.getName());
        }
        Map<Integer, Integer> vsCount = new java.util.TreeMap<>();
        for (int vc : names.keySet()) {
            UsbDesc.Vc d = o.desc.vcs.get(vc);
            int n = 0;
            if (d != null) for (int vs : d.vsIfaces) if (o.desc.vss.containsKey(vs)) n++;
            vsCount.put(vc, Math.max(n, 1));
        }
        Map<String, String> how = new java.util.LinkedHashMap<>();
        List<Role> r = m.resolveRoles(names, vsCount, o.desc, how);
        o.model = m;
        profiles.resetForModel(m);
        model = m;
        lastExternalPower = m.externalPower;
        roles = r;
        roleSource = how;
        BLog.log("scanner_model", "pid", ScannerModel.normPid(o.dev.getProductId()), "model_pid", m.key,
                "model_override", forced >= 0 ? ScannerModel.normPid(forced) : null, "name", m.name,
                "status", m.status, "registry", m.source, "notes", m.notes.isEmpty() ? null : m.notes);
        BLog.log("scanner_roles", "roles", r.toString(), "source", how.toString(), "interfaces", names.toString(),
                "vs_per_vc", vsCount.toString());
        if (forced >= 0) dash.event("Using manual scanner profile: " + m.name + " (" + m.key + ")");
        if (m.interfaces != null) {
            List<String> missing = new ArrayList<>();
            Set<Integer> mappedVcs = new java.util.HashSet<>();
            for (Map.Entry<String, int[]> e : m.interfaces.entrySet()) {
                int vc = e.getValue()[0], idx = e.getValue()[1];
                int have = vsCount.containsKey(vc) ? vsCount.get(vc) : 0;
                if (!names.containsKey(vc) || idx >= have) missing.add(e.getKey() + "@VC" + vc + (idx > 0 ? "#" + idx : ""));
                else mappedVcs.add(vc);
            }
            List<Integer> unmapped = new ArrayList<>();
            for (Integer vc : names.keySet()) if (!mappedVcs.contains(vc)) unmapped.add(vc);
            if (!missing.isEmpty() || !unmapped.isEmpty()) {
                BLog.log("scanner_roles_mismatch", "model", m.key, "missing", missing.isEmpty() ? null : missing.toString(),
                        "unmapped_vcs", unmapped.isEmpty() ? null : unmapped.toString(), "interfaces", names.toString());
                dash.event("Interface mismatch for " + m.name + " (missing " + missing + ", unmapped VC " + unmapped + ")");
            }
        }
        if (!"verified".equals(m.status)) dash.event("Scanner model " + m.summary() + ": not verified, streams may be wrong");
        if (r.isEmpty()) dash.event("No stream roles for this scanner: set \"interfaces\" in files/scanners.json");
    }

    Role roleForPort(int port) {
        for (Role r : roles) if (r.port == port) return r;
        return null;
    }

    Role roleForStream(int port, int stype) {
        if (stype > 0) {
            for (Role r : roles) if (r.port == port && r.type == stype) return r;
        }
        return roleForPort(port);
    }

    boolean isColorPort(int port) {
        Integer p = model.streamPorts.get("color");
        return p != null && p == port;
    }

    int roleVc(String name) {
        for (Role r : roles) if (r.name.equals(name)) return r.vc;
        return -1;
    }

    public Semaphore nodeLock(int vc) {
        Semaphore s = nodeLocks.get(vc);
        if (s == null) {
            nodeLocks.putIfAbsent(vc, new Semaphore(1));
            s = nodeLocks.get(vc);
        }
        return s;
    }

    public UsbDesc.Vs vsFor(String name) {
        Otter o = otter;
        List<Role> rs = roles;
        if (o == null && testPattern) {
            for (Role r : rs) if (r.name.equals(name)) return TestPattern.vsFor(r.vc + r.vsIndex, r.type == ST_COLOR);
            return null;
        }
        if (o == null) return null;
        for (Role r : rs) if (r.name.equals(name)) {
            if (!o.desc.vcs.containsKey(r.vc)) return null;
            return o.desc.vsForVc(r.vc, r.vsIndex);
        }
        return null;
    }

    List<Role> presentRoles() {
        List<Role> out = new ArrayList<>();
        for (Role r : roles) if (vsFor(r.name) != null) out.add(r);
        return out;
    }

    // ------------------------------------------------------------------ XU relay

    public byte[] forward(byte[] frame, int opcode) throws IOException {
        Otter o = otter;
        if (o == null || o.isClosed()) throw new IOException("scanner not attached");
        return o.transact(frame, opcode);
    }

    public void scannerSetBool(int prop, int value) {
        byte[] frame = new byte[16];
        Hp.putU16(frame, 0, Hp.REQ_MAGIC);
        Hp.putU16(frame, 2, 4);
        Hp.putU16(frame, 4, 2);
        Hp.putU16(frame, 6, rnd.nextInt(1 << 15));
        Hp.putU32(frame, 8, prop);
        Hp.putU32(frame, 12, value);
        Object st;
        try {
            byte[] r = forward(frame, 2);
            st = r != null && r.length >= 10 ? (Object) Hp.u16(r, 8) : null;
        } catch (Exception e) {
            st = String.valueOf(e);
        }
        BLog.log("pre_stream_set", "prop", "0x" + Integer.toHexString(prop), "value", value, "status", st);
    }

    // ------------------------------------------------------------------ delegating facades (profiles, network, config)

    int rleThreshold() { return profiles.rleThreshold(); }
    FpsChoice fpsChoice() { return profiles.fpsChoice(); }
    List<FpsChoice> fpsChoiceOthers() { return profiles.fpsChoiceOthers(); }
    int fpsFloor(int w, int h) { return profiles.fpsFloor(w, h); }
    void noteStockFps(int w, int h, int fps) { profiles.noteStockFps(w, h, fps); }
    Map<Integer, byte[]> rawBlobs() { return profiles.rawBlobs(); }
    int irLightRequest(int side) { return profiles.irLightRequest(side); }
    boolean isLineScan(int op, long prop) { return profiles.isLineScan(op, prop); }
    byte[] lineScan(int op, int reqId, long prop, byte[] payload, byte[] frame) { return profiles.lineScan(op, reqId, prop, payload, frame); }
    void onWorkModeSet(byte[] payload) { profiles.onWorkModeSet(payload); }
    int colorFpsCap(int w, int h) { return profiles.colorFpsCap(w, h); }
    int irFpsCap(int stype, int w, int h) { return profiles.irFpsCap(stype, w, h); }
    int irFpsCap(int stype, String fourcc, int w, int h) { return profiles.irFpsCap(stype, fourcc, w, h); }
    byte[] bridgeProps(int op, int reqId, long prop, byte[] payload) { return profiles.bridgeProps(op, reqId, prop, payload); }

    String activeControlPeer() { HostServer hs = host; return hs != null ? hs.activePeer() : null; }
    boolean acceptsPeer(InetAddress a, String server) { return netMon.acceptsPeer(a, server, lockedAdvertise); }
    boolean acceptsPeer(Socket c, String server) { return netMon.acceptsPeer(c, server, lockedAdvertise); }
    boolean acceptsMirrorBroadcast(InetAddress peer) { return NetworkMonitor.acceptsMirrorBroadcastForPolicy(lockedAdvertise, peer); }

    public String savedAdvertise() { return cfg.savedAdvertise(); }
    public String effectiveAdvertise() { return NetworkMonitor.resolveAdvertise(cfg.savedAdvertise(), cfg.p2pWanted(), NetworkMonitor.networksUp()); }
    String fpsMode() { return cfg.fpsMode(); }
    boolean imuOn() { return cfg.imuOn(model); }
    boolean p2pWanted() { return cfg.p2pWanted(); }
    boolean bigUsbXfers() { return cfg.bigUsbXfers(); }
    int modelPidOverride() { return cfg.modelPidOverride(); }
    JSONObject streamMap() { return cfg.streamMap(); }

    public synchronized void setP2p(boolean on) {
        prefs.edit().putBoolean("p2p", on).apply();
        BLog.log("p2p_toggle", "on", on);
        if (!running) return;
        if (on) p2p.start(); else p2p.stop();
    }

    synchronized void putStreamMap(String key, Object value) {
        if (cfg.putStreamMap(key, value)) irGate.reloadCfg();
    }

    // Static facades preserving existing package-private test and call-site contracts
    static void writeFileAtomic(File f, byte[] data) throws IOException { BridgeConfig.writeFileAtomic(f, data); }
    static JSONObject mergeStreamMap(File dir, String key, Object value) throws IOException, JSONException { return BridgeConfig.mergeStreamMap(dir, key, value); }
    static byte[] persistentMac(SharedPreferences prefs) { return BridgeConfig.persistentMac(prefs); }
    static String idSuffix(Context ctx) { return BridgeConfig.idSuffix(ctx); }
    static boolean isChoice(String v) { return BridgeConfig.isChoice(v); }

    static String currentWifiIp() { return NetworkMonitor.currentWifiIp(); }
    public static boolean[] networksUp() { return NetworkMonitor.networksUp(); }
    public static String resolveAdvertise(String saved, boolean p2pWanted, boolean[] up) { return NetworkMonitor.resolveAdvertise(saved, p2pWanted, up); }
    static boolean isLocalAddress(InetAddress a) { return NetworkMonitor.isLocalAddress(a); }
    static boolean acceptsMirrorBroadcastForPolicy(String pol, InetAddress peer) { return NetworkMonitor.acceptsMirrorBroadcastForPolicy(pol, peer); }

    static boolean allLightTypes(int v) { return ScannerProfiles.allLightTypes(v); }
    static String workModeName(byte[] payload) { return ScannerProfiles.workModeName(payload); }
    static int colorCap(List<int[]> eff, int w, int h) { return ScannerProfiles.colorCap(eff, w, h); }
    static int irCap(List<int[]> eff, int stype, int w, int h) { return ScannerProfiles.irCap(eff, stype, w, h); }
    static int irCap(List<int[]> eff, int stype, int obFmt, int w, int h) { return ScannerProfiles.irCap(eff, stype, obFmt, w, h); }
    static int obFormatCode(String fourcc) { return ScannerProfiles.obFormatCode(fourcc); }
    static List<int[]> parseEffectiveProfiles(byte[] d) { return ScannerProfiles.parseEffectiveProfiles(d); }
    static String describeEffectiveProfiles(List<int[]> l) { return ScannerProfiles.describeEffectiveProfiles(l); }
    static String sensorName(int t) { return ScannerProfiles.sensorName(t); }
    static String obFormatName(int f) { return ScannerProfiles.obFormatName(f); }

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append(running ? "RUNNING" : "STOPPED");
        Otter o = otter;
        if (o != null) sb.append("\nScanner: ").append(String.format("%04x:%04x", o.dev.getVendorId(), o.dev.getProductId()))
                .append(" fw ").append(o.fwVersion).append(" sn ").append(o.usbSerial).append(" (").append(o.dev.getDeviceName()).append(')')
                .append("\nModel: ").append(model.summary()).append("\nRoles: ").append(roles);
        else {
            UsbDevice d = findDevice();
            sb.append("\nScanner: ").append(d == null ? "not attached" : (usb.hasPermission(d) ? "attached, not open" : "attached, no permission"));
        }
        sb.append("\nWi-Fi Direct: ").append(p2p.statusLine());
        if (gvcp != null) sb.append("\nGVCP: ").append(gvcp.acks).append(" acks, ").append(gvcp.clientCount()).append(" client(s)");
        if (host != null) sb.append("\nControl 8090: ").append(host.clients.get()).append(" conn, ").append(host.requests.get()).append(" req");
        for (RtspServer s : rtsp) sb.append("\nRTSP ").append(s.port).append(": ").append(s.statusLine());
        if (imu != null) sb.append("\nIMU 8900: ").append(imu.statusLine());
        return sb.toString();
    }
}
