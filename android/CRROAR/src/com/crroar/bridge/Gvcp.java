package com.crroar.bridge;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** GigE-Vision GVCP discovery responder on UDP 3956, plus the 1 s keepalive ACKs. */
public final class Gvcp {
    public static final int PORT = 3956;
    private static final int KEY = 0x42, CMD_DISCOVERY = 2, ACK_DISCOVERY = 3, PAYLOAD_LEN = 0xF8;
    private static final long IFACE_CACHE_TTL_NS = 2_000_000_000L;
    private static final InetAddress BCAST_ALL;
    static {
        InetAddress b = null;
        try { b = InetAddress.getByAddress(new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255}); }
        catch (Exception ignored) { }
        BCAST_ALL = b;
    }

    /** Immutable snapshot of one up IPv4 interface address, cached briefly to avoid repeated netlink scans. */
    static final class IfaceInfo {
        final String name, kind, ip, maskStr;
        final int ipInt, maskInt;
        final InetAddress broadcast;
        final boolean loopback;

        IfaceInfo(String name, String kind, String ip, int ipInt, int maskInt, String maskStr, InetAddress broadcast, boolean loopback) {
            this.name = name; this.kind = kind; this.ip = ip; this.ipInt = ipInt;
            this.maskInt = maskInt; this.maskStr = maskStr; this.broadcast = broadcast; this.loopback = loopback;
        }
    }

    private static final Object IFACE_CACHE_LOCK = new Object();
    private static volatile List<IfaceInfo> cachedIfaces;
    private static volatile String cachedWiredNoIp;
    private static volatile long cachedIfacesNs;
    private static volatile List<IfaceInfo> lastGoodIfaces = Collections.emptyList();
    private static final java.util.concurrent.atomic.AtomicInteger ifaceEpoch = new java.util.concurrent.atomic.AtomicInteger();

    /** Clears the cached IPv4 interface snapshot immediately on Wi-Fi / Ethernet / P2P state changes. */
    static void invalidateIfaceCache() {
        synchronized (IFACE_CACHE_LOCK) {
            ifaceEpoch.incrementAndGet();
            cachedIfaces = null;
            cachedIfacesNs = 0;
        }
    }

    /** Wired adapter name that is UP without an IPv4 address yet (populated by {@link #snapshotIfaces()}). */
    static String wiredNoIp() {
        snapshotIfaces();
        return cachedWiredNoIp;
    }

    private static String maskToString(int mask) {
        return ((mask >>> 24) & 0xFF) + "." + ((mask >>> 16) & 0xFF) + "." + ((mask >>> 8) & 0xFF) + "." + (mask & 0xFF);
    }

    /** Cached snapshot of all up IPv4 interface addresses (refreshed every 2 s or on network callback). */
    static List<IfaceInfo> snapshotIfaces() {
        long now = System.nanoTime();
        int ep = ifaceEpoch.get();
        List<IfaceInfo> cur = cachedIfaces;
        if (cur != null && now - cachedIfacesNs < IFACE_CACHE_TTL_NS) return cur;
        List<IfaceInfo> out = new ArrayList<>();
        String wiredNoIp = null;
        boolean anyWiredWithIp = false;
        java.util.Enumeration<NetworkInterface> en = null;
        try {
            en = NetworkInterface.getNetworkInterfaces();
        } catch (Exception e) {
            en = null;
        }
        if (en == null) {
            // Android couldn't list them just now: that isn't "every network is gone", which would drop the PC
            synchronized (IFACE_CACHE_LOCK) {
                if (ifaceEpoch.get() == ep) {
                    cachedIfaces = lastGoodIfaces;
                    cachedIfacesNs = now;
                }
            }
            return lastGoodIfaces;
        }
        while (en.hasMoreElements()) {
            NetworkInterface ni = en.nextElement();
            try {                       // one that disappears while it is read must not hide the others
                if (!ni.isUp()) continue;
                String name = ni.getName();
                String k = kind(name);
                boolean lo = ni.isLoopback();
                boolean foundV4 = false;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    foundV4 = true;
                    int len = ia.getNetworkPrefixLength();
                    if (len <= 0 || len > 32) len = 24;
                    byte[] aa = a.getAddress();
                    int ai = Hp.be16(aa, 0) << 16 | Hp.be16(aa, 2);
                    int mask = len == 32 ? -1 : ~((1 << (32 - len)) - 1);
                    out.add(new IfaceInfo(name, k, a.getHostAddress(), ai, mask, maskToString(mask), ia.getBroadcast(), lo));
                }
                if ("eth".equals(k)) {
                    if (foundV4) anyWiredWithIp = true;
                    else if (wiredNoIp == null) wiredNoIp = name;
                }
            } catch (Exception ignored) {
            }
        }
        List<IfaceInfo> unmod = Collections.unmodifiableList(out);
        synchronized (IFACE_CACHE_LOCK) {
            if (ifaceEpoch.get() == ep) {
                lastGoodIfaces = unmod;
                cachedWiredNoIp = anyWiredWithIp ? null : wiredNoIp;
                cachedIfaces = unmod;
                cachedIfacesNs = now;
            }
        }
        return unmod;
    }

    /** True if an IOException/SecurityException indicates Android 17 ACCESS_LOCAL_NETWORK or GrapheneOS Network block. */
    static boolean isNetPermError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SecurityException) return true;
            String m = t.getMessage();
            if (m != null) {
                if (m.contains("EPERM") || m.contains("EACCES")
                        || m.contains("Operation not permitted") || m.contains("Permission denied")) return true;
            }
        }
        return false;
    }

    public static final class Cfg {
        public byte[] mac = new byte[6];
        public String mask = "255.255.255.0", gateway = "0.0.0.0";
        public String manufacturer = "Orbbec", model = "Scan Bridge", version = "1.3.5", mfgInfo = "",
                sn = "CRROAR001", userName = "";
        public int pid = 0x0C01;
        public double keepalive = 1.0;
        public java.util.function.Supplier<String> advertise = () -> "all";
        /** Gate discovery ACKs until the real USB scanner is open & identified (prevents reporting default Otter PID 1754). */
        public java.util.function.BooleanSupplier ready = () -> true;
        /** True if the peer IP currently holds an active TCP 8090 control connection (protected from keepalive eviction). */
        public java.util.function.Predicate<String> activeControl = ip -> false;
    }

    /**
     * The phone's own hotspot where Android doesn't call it wlan*: ap_br_* and softap* (AOSP's tethering config),
     * swlan0 (Samsung), ap0 (MediaTek).
     */
    static boolean isHotspot(String ifname) {
        return ifname != null && (ifname.startsWith("ap_br_") || ifname.startsWith("softap") || ifname.startsWith("swlan") || ifname.matches("ap\\d+"));
    }

    /** Interface kind: "p2p" (Wi-Fi Direct), "wifi" (wlan*, hotspot), "eth" (wired eth*, usb*, rndis*, ncm*, en*), "other". */
    static String kind(String ifname) {
        if (ifname == null) return "other";
        if (ifname.startsWith("p2p")) return "p2p";
        if (ifname.startsWith("wlan") || isHotspot(ifname)) return "wifi";
        if (ifname.startsWith("eth") || ifname.startsWith("usb") || ifname.startsWith("rndis") || ifname.startsWith("ncm") || ifname.startsWith("en")) return "eth";
        return "other";
    }

    private String policy() {
        try {
            String a = cfg.advertise.get();
            return a == null || a.isEmpty() ? "all" : a;
        } catch (Exception e) {
            return "all";
        }
    }

    /** "advertise" policy: all | p2p | wifi | eth, and the legacy "lan" = wifi + eth ("local" is handled in choose). */
    static boolean allowedKind(String policy, String kind) {
        if (policy == null || kind == null) return false;
        switch (policy) {
            case "p2p": return kind.equals("p2p");
            case "wifi": return kind.equals("wifi");
            case "eth": return kind.equals("eth");
            case "lan": return kind.equals("wifi") || kind.equals("eth");
            case "all": return kind.equals("p2p") || kind.equals("wifi") || kind.equals("eth");
            case "local": return false;
            default: return false;
        }
    }

    private static int rank(String kind) {
        switch (kind) { case "p2p": return 0; case "eth": return 1; case "wifi": return 2; default: return 3; }
    }

    /**
     * The interface to answer a peer on, or null if the policy forbids every candidate. When several
     * local interfaces share the peer's subnet (USB-C Ethernet and Wi-Fi on the same LAN), the policy
     * picks the one to advertise instead of whichever enumerates first. Returns {name, broadcast, ip, kind, mask}.
     */
    Object[] choose(InetAddress peer) {
        String pol = policy();
        if ("local".equals(pol)) {
            // This phone only: answer apps on this phone (the request comes from one of our own addresses) and
            // ignore everyone else. The app's SDK sends discovery out of every interface (lo, wlan, eth, p2p,
            // rmnet), so every reply advertises the same 127.0.0.1: one MAC at several IPs would make the SDK
            // hang at Preview (as for a PC on two networks). Loopback doesn't depend on any particular network.
            if (!Bridge.isLocalAddress(peer)) return null;
            String name = "lo";
            try {
                NetworkInterface ni = NetworkInterface.getByInetAddress(peer);
                if (ni != null) name = ni.getName();
            } catch (Exception ignored) {
            }
            return new Object[]{name, null, "127.0.0.1", "local", "255.0.0.0"};
        }
        Object[] best = null;
        for (Object[] c : ifacesFor(peer)) {
            String k = kind((String) c[0]);
            if (!allowedKind(pol, k)) continue;
            if (best == null || rank(k) < rank((String) best[3]))
                best = new Object[]{c[0], c[1], c[2], k, c.length > 3 ? c[3] : cfg.mask};
        }
        return best;
    }

    private final Cfg cfg;
    private volatile DatagramSocket sock;
    private volatile boolean running;
    private final AtomicBoolean rebindRequested = new AtomicBoolean();
    private volatile Thread serveThread, keepaliveThread;
    private volatile long lastNotReadyLogMs, lastPermLogMs, lastBcastMs;
    private static final int MAX_CLIENTS = 32;
    private final Map<SocketAddress, Object[]> clients = new HashMap<>();   // peer -> {Long seen, String ip}
    // Per-IP discovery ACK rate limit (max 4/s) and log throttle (10 s) so LAN floods cannot starve airtime or wipe logs
    private final Map<String, long[]> ackRate = new HashMap<>();          // ip -> {windowStartMs, count}
    private final Map<String, Long> logThrottle = new HashMap<>();        // key -> lastLogMs
    private long globalAckWinMs;
    private int globalAckCount;
    public volatile int acks;

    public Gvcp(Cfg cfg) {
        this.cfg = cfg;
    }

    private static long monoMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private boolean allowAck(String ip, long nowMs) {
        if (nowMs - globalAckWinMs >= 1000L) {
            globalAckWinMs = nowMs;
            globalAckCount = 0;
        }
        if (globalAckCount >= 32) return false;
        long[] w = ackRate.get(ip);
        if (w == null) {
            if (ackRate.size() >= 64) {
                ackRate.entrySet().removeIf(e -> nowMs - e.getValue()[0] >= 1000L);
                if (ackRate.size() >= 64) return false;   // fail closed under spoofed-IP flood
            }
            ackRate.put(ip, new long[]{nowMs, 1});
            globalAckCount++;
            return true;
        }
        if (nowMs - w[0] >= 1000L) {
            w[0] = nowMs;
            w[1] = 1;
            globalAckCount++;
            return true;
        }
        if (w[1] >= 4) return false;
        w[1]++;
        globalAckCount++;
        return true;
    }

    private boolean allowLog(String key, long nowMs) {
        Long prev = logThrottle.get(key);
        if (prev != null && nowMs - prev < 10_000L) return false;
        if (prev == null && logThrottle.size() >= 128) {
            logThrottle.entrySet().removeIf(e -> nowMs - e.getValue() >= 10_000L);
            if (logThrottle.size() >= 128) return false;  // fail closed under key-flood
        }
        logThrottle.put(key, nowMs);
        return true;
    }

    boolean isReady() {
        try {
            return cfg.ready == null || cfg.ready.getAsBoolean();
        } catch (Exception e) {
            return true;
        }
    }

    static byte[] ip4(String s) {
        try {
            return InetAddress.getByName(s).getAddress();
        } catch (Exception e) {
            return new byte[4];
        }
    }

    /** 248-byte GigE Vision DISCOVERY_ACK payload (big-endian wire layout). */
    byte[] payload(String ip) {
        return payload(ip, cfg.mask);
    }

    byte[] payload(String ip, String mask) {
        byte[] p = new byte[PAYLOAD_LEN];
        Hp.putBe16(p, 0x00, 1);
        Hp.putBe16(p, 0x02, 2);                       // spec version 1.2
        Hp.putBe32(p, 0x04, 0x80000000);              // device mode: big-endian regs
        System.arraycopy(cfg.mac, 0, p, 0x0A, 6);     // MAC (hi16 @0x0A, lo32 @0x0C)
        Hp.putBe32(p, 0x10, 0x00000007);              // IP cfg options: LLA|DHCP|persistent
        Hp.putBe32(p, 0x14, 0x00000006);              // IP cfg current:  LLA|DHCP
        System.arraycopy(ip4(ip), 0, p, 0x24, 4);
        System.arraycopy(ip4(mask != null ? mask : cfg.mask), 0, p, 0x34, 4);
        System.arraycopy(ip4(cfg.gateway), 0, p, 0x44, 4);
        System.arraycopy(Hp.fixedStr(cfg.manufacturer, 32), 0, p, 0x48, 32);
        System.arraycopy(Hp.fixedStr(cfg.model, 28), 0, p, 0x68, 28);
        Hp.putBe32(p, 0x84, cfg.pid);                 // Orbbec PID (big-endian u32)
        System.arraycopy(Hp.fixedStr(cfg.version, 32), 0, p, 0x88, 32);
        System.arraycopy(Hp.fixedStr(cfg.mfgInfo, 48), 0, p, 0xA8, 48);
        System.arraycopy(Hp.fixedStr(cfg.sn, 16), 0, p, 0xD8, 16);
        System.arraycopy(Hp.fixedStr(cfg.userName, 16), 0, p, 0xE8, 16);
        return p;
    }

    byte[] packet(String ip, int reqId) {
        return packet(ip, cfg.mask, reqId);
    }

    byte[] packet(String ip, String mask, int reqId) {
        byte[] pl = payload(ip, mask);
        byte[] pkt = new byte[8 + pl.length];
        Hp.putBe16(pkt, 0, 0);
        Hp.putBe16(pkt, 2, ACK_DISCOVERY);
        Hp.putBe16(pkt, 4, pl.length);
        Hp.putBe16(pkt, 6, reqId);
        System.arraycopy(pl, 0, pkt, 8, pl.length);
        return pkt;
    }

    /** {interface name, subnet broadcast, ip, mask} of the first local IPv4 interface whose subnet contains peer, or null. */
    static Object[] ifaceFor(InetAddress peer) {
        List<Object[]> all = ifacesFor(peer);
        return all.isEmpty() ? null : all.get(0);
    }

    /** All {name, broadcast, ip, mask} of local IPv4 interfaces whose subnet contains peer (uses 2 s cached snapshot). */
    static List<Object[]> ifacesFor(InetAddress peer) {
        List<Object[]> out = new ArrayList<>();
        if (peer == null) return out;
        byte[] pa = peer.getAddress();
        if (pa == null || pa.length != 4) return out;
        int p = Hp.be16(pa, 0) << 16 | Hp.be16(pa, 2);
        for (IfaceInfo info : snapshotIfaces()) {
            if ((info.ipInt & info.maskInt) == (p & info.maskInt))
                out.add(new Object[]{info.name, info.broadcast, info.ip, info.maskStr});
        }
        return out;
    }

    /** Which local IP the OS would use to reach peer. */
    static String localIpTowards(InetAddress peer) {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(peer, 9);
            InetAddress a = s.getLocalAddress();
            return a == null ? "0.0.0.0" : a.getHostAddress();
        } catch (Exception e) {
            return "0.0.0.0";
        }
    }

    private static DatagramSocket bindSocket() throws Exception {
        DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        s.setBroadcast(true);
        try {
            s.setReceiveBufferSize(64 * 1024);
            s.setSendBufferSize(64 * 1024);
        } catch (Exception ignored) {
        }
        s.bind(new InetSocketAddress(PORT));
        return s;
    }

    private final Object sockLock = new Object();

    public void start() throws Exception {
        DatagramSocket bound = bindSocket();
        synchronized (sockLock) {
            sock = bound;
            running = true;
            rebindRequested.set(false);
        }
        StringBuilder mac = new StringBuilder();
        for (int i = 0; i < 6; i++) mac.append(i > 0 ? ":" : "").append(String.format("%02x", cfg.mac[i]));
        BLog.log("gvcp_listen", "addr", "0.0.0.0:" + PORT, "pid", "0x" + Integer.toHexString(cfg.pid), "mac", mac.toString(), "sn", cfg.sn);
        Thread t = new Thread(this::serve, "gvcp");
        serveThread = t;
        t.start();
        if (cfg.keepalive > 0) {
            Thread k = new Thread(this::keepalive, "gvcp-keepalive");
            k.setDaemon(true);
            keepaliveThread = k;
            k.start();
        }
    }

    public void stop() {
        DatagramSocket s;
        synchronized (sockLock) {
            running = false;
            s = sock;
            sock = null;
        }
        Thread st = serveThread;
        serveThread = null;
        if (st != null) st.interrupt();
        Thread k = keepaliveThread;
        keepaliveThread = null;
        if (k != null) k.interrupt();
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /** Closes and rebinds UDP 3956 cleanly after a Wi-Fi/interface reconnect so discovery resumes immediately. */
    public void rebind() {
        DatagramSocket s;
        synchronized (sockLock) {
            if (!running) return;
            invalidateIfaceCache();
            rebindRequested.set(true);
            s = sock;
        }
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private void notePermError(String where, Exception e) {
        if (!isNetPermError(e)) return;
        long now = monoMs();
        if (lastPermLogMs != 0 && now - lastPermLogMs < 10_000) return;
        lastPermLogMs = now;
        BLog.log("gvcp_perm_denied", "where", where, "err", String.valueOf(e),
                "hint", "Allow Local network (Nearby devices) / GrapheneOS Network permission");
    }

    private static boolean isSubnetNetworkAddr(InetAddress addr, String ip, String mask) {
        if (addr == null || ip == null || mask == null) return false;
        byte[] pa = addr.getAddress(), ia = ip4(ip), ma = ip4(mask);
        if (pa == null || pa.length != 4) return false;
        int p = Hp.be16(pa, 0) << 16 | Hp.be16(pa, 2);
        int m = Hp.be16(ma, 0) << 16 | Hp.be16(ma, 2);
        if (m == -1 || m == 0) return false;
        return p == (p & m);
    }

    private void serve() {
        byte[] buf = new byte[2048];
        try {
            while (running) {
                DatagramSocket s = sock;
                if (s == null || s.isClosed()) {
                    try {
                        DatagramSocket bound = bindSocket();
                        synchronized (sockLock) {
                            if (!running) {
                                try { bound.close(); } catch (Exception ignored) { }
                                return;
                            }
                            rebindRequested.set(false);
                            sock = bound;
                            s = bound;
                        }
                        BLog.log("gvcp_rebound", "addr", "0.0.0.0:" + PORT);
                    } catch (Exception e) {
                        if (!running) break;
                        long nowErr = monoMs();
                        if (allowLog("rebind_err", nowErr)) BLog.log("gvcp_rebind_error", "err", String.valueOf(e));
                        notePermError("rebind", e);
                        Otter.sleep(isNetPermError(e) ? 5000 : 1000);
                        continue;
                    }
                }
                while (running) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(dp);
                } catch (Exception e) {
                    if (!running) return;
                    if (rebindRequested.getAndSet(false)) break;
                    long nowErr = monoMs();
                    if (allowLog("recv_err", nowErr)) BLog.log("gvcp_error", "err", String.valueOf(e));
                    notePermError("recv", e);
                    try { s.close(); } catch (Exception ignored) { }
                    Otter.sleep(isNetPermError(e) ? 5000 : 500);
                    break;
                }
                int n = dp.getLength();
                if (n < 8) continue;
                InetAddress srcAddr = dp.getAddress();
                if (srcAddr == null || srcAddr.isAnyLocalAddress() || srcAddr.isMulticastAddress() || dp.getPort() <= 0) continue;
                String peerIp = srcAddr.getHostAddress();
                if ("255.255.255.255".equals(peerIp)) continue;
                String peerTag = peerIp + ":" + dp.getPort();
                int key = buf[0] & 0xFF, flags = buf[1] & 0xFF, cmd = Hp.be16(buf, 2), len = Hp.be16(buf, 4), reqId = Hp.be16(buf, 6);
                long nowMs = monoMs();
                // Enforce interface policy BEFORE consuming global rate-limit or log-throttle slots so a peer on a
                // disallowed interface (e.g. untrusted Wi-Fi while locked to p2p/eth/local) cannot DoS allowed discovery.
                SocketAddress peer = dp.getSocketAddress();
                Object[] ifc = choose(srcAddr);
                if (ifc == null) {           // not on an interface the "advertise" policy allows
                    synchronized (clients) {
                        clients.remove(peer);
                    }
                    continue;
                }
                String ip = (String) ifc[2];
                String mask = ifc.length > 4 && ifc[4] != null ? (String) ifc[4] : cfg.mask;
                // Reject spoofed packets claiming to originate from the subnet's broadcast or network address.
                if (ifc[1] != null && srcAddr.equals(ifc[1])) continue;
                if (!"local".equals(ifc[3]) && isSubnetNetworkAddr(srcAddr, ip, mask)) continue;
                if (key != KEY) {
                    if (allowLog("ignored:" + peerIp, nowMs))
                        BLog.log("gvcp_ignored", "peer", peerTag, "hex", Hp.hex(buf, 0, Math.min(n, 16)));
                    continue;
                }
                if (allowLog("rx:" + peerIp, nowMs))
                    BLog.log("gvcp_rx", "peer", peerTag, "flags", "0x" + Integer.toHexString(flags), "cmd", "0x" + Integer.toHexString(cmd),
                            "len", len, "req_id", reqId);
                if (cmd != CMD_DISCOVERY || n != 8 || len != 0) continue;
                if (!allowAck(peerIp, nowMs)) continue;
                if (!isReady()) {
                    if (lastNotReadyLogMs == 0 || nowMs - lastNotReadyLogMs > 5000) {
                        lastNotReadyLogMs = nowMs;
                        BLog.log("gvcp_deferred", "peer", peerTag, "why", "scanner not ready");
                    }
                    continue;
                }
                boolean wantBcast = (flags & 0x10) != 0;
                synchronized (clients) {
                    // Cap entries per source IP (2) so one host scanning ephemeral ports cannot flush active PCs,
                    // and never evict a peer with an active TCP 8090 control connection.
                    if (!clients.containsKey(peer)) {
                        int sameIpCount = 0;
                        SocketAddress oldestSameIp = null;
                        long oldestSameIpTs = Long.MAX_VALUE;
                        for (Map.Entry<SocketAddress, Object[]> e : clients.entrySet()) {
                            String eIp = ((InetSocketAddress) e.getKey()).getAddress().getHostAddress();
                            if (peerIp.equals(eIp)) {
                                sameIpCount++;
                                long ts = (Long) e.getValue()[0];
                                if (ts < oldestSameIpTs) { oldestSameIpTs = ts; oldestSameIp = e.getKey(); }
                            }
                        }
                        if (sameIpCount >= 2 && oldestSameIp != null) {
                            clients.remove(oldestSameIp);
                        } else if (clients.size() >= MAX_CLIENTS) {
                            SocketAddress victim = null;
                            long victimTs = Long.MAX_VALUE;
                            for (Map.Entry<SocketAddress, Object[]> e : clients.entrySet()) {
                                String eIp = ((InetSocketAddress) e.getKey()).getAddress().getHostAddress();
                                if (cfg.activeControl != null && cfg.activeControl.test(eIp)) continue;
                                long ts = (Long) e.getValue()[0];
                                if (ts < victimTs) { victimTs = ts; victim = e.getKey(); }
                            }
                            if (victim != null) clients.remove(victim);
                        }
                    }
                    if (clients.containsKey(peer) || clients.size() < MAX_CLIENTS) {
                        clients.put(peer, new Object[]{nowMs, ip, wantBcast});
                    }
                }
                byte[] pkt = packet(ip, mask, reqId);
                String sent = peerTag;
                try {
                    s.send(new DatagramPacket(pkt, pkt.length, peer));
                    acks++;
                } catch (Exception e) {
                    if (allowLog("send_err:" + peerIp, nowMs)) BLog.log("gvcp_send_err", "err", String.valueOf(e));
                    notePermError("send", e);
                }
                // broadcast copy of the ACK, if the requester allows it (globally rate-limited to avoid Wi-Fi
                // basic-rate airtime flooding); never in "This phone only" mode.
                if (wantBcast && !"local".equals(ifc[3]) && (lastBcastMs == 0 || nowMs - lastBcastMs >= 250)) {
                    lastBcastMs = nowMs;
                    String pol = policy();
                    boolean scopedPolicy = "p2p".equals(pol) || "eth".equals(pol) || "wifi".equals(pol) || "lan".equals(pol);
                    if (!scopedPolicy && ifc[1] == null && BCAST_ALL != null) {
                        try {
                            s.send(new DatagramPacket(pkt, pkt.length, BCAST_ALL, dp.getPort()));
                            sent += ",255.255.255.255:" + dp.getPort();
                        } catch (Exception e) {
                            if (allowLog("bcast_err", nowMs)) BLog.log("gvcp_bcast_err", "err", String.valueOf(e));
                            notePermError("bcast", e);
                        }
                    }
                    // Directed subnet broadcast stays scoped to the allowed interface (and avoids default-route leakage)
                    if (ifc[1] != null) {
                        try {
                            s.send(new DatagramPacket(pkt, pkt.length, (InetAddress) ifc[1], dp.getPort()));
                            sent += "," + ((InetAddress) ifc[1]).getHostAddress() + ":" + dp.getPort();
                        } catch (Exception e) {
                            if (allowLog("bcast_sub_err", nowMs)) BLog.log("gvcp_bcast_err", "err", String.valueOf(e));
                            notePermError("bcast_sub", e);
                        }
                    }
                }
                if (allowLog("ack:" + peerIp, nowMs))
                    BLog.log("gvcp_ack", "to", sent, "advertised_ip", ip, "iface", ifc[0], "policy", policy(),
                            "pid", "0x" + Integer.toHexString(cfg.pid));
                }
            }
        } finally {
            DatagramSocket s;
            synchronized (sockLock) {
                s = sock;
                sock = null;
            }
            if (s != null) {
                try { s.close(); } catch (Exception ignored) { }
            }
        }
    }

    /** Re-send the ACK (req_id 1) to recently seen clients every second; the SDK drops the device after one missed round. */
    private void keepalive() {
        while (running) {
            try {
                Thread.sleep((long) (cfg.keepalive * 1000));
            } catch (InterruptedException e) {
                return;
            }
            if (!running || !isReady()) continue;
            DatagramSocket s = sock;
            if (s == null || s.isClosed()) continue;
            long now = monoMs();
            List<Object[]> targets = new ArrayList<>();
            synchronized (clients) {
                Iterator<Map.Entry<SocketAddress, Object[]>> it = clients.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<SocketAddress, Object[]> e = it.next();
                    String eIp = ((InetSocketAddress) e.getKey()).getAddress().getHostAddress();
                    boolean active = cfg.activeControl != null && cfg.activeControl.test(eIp);
                    long ttlMs = active ? 30_000L : 8_000L;
                    if (now - (Long) e.getValue()[0] >= ttlMs) it.remove();
                    else targets.add(new Object[]{e.getKey(), Boolean.TRUE.equals(e.getValue()[2])});
                }
            }
            java.util.Set<String> bcastSent = new java.util.HashSet<>();
            for (Object[] t : targets) {
                InetSocketAddress peer = (InetSocketAddress) t[0];
                boolean wantBcast = (Boolean) t[1];
                Object[] ifc = choose(peer.getAddress());      // same rule as the request path, re-evaluated (cached 2 s)
                if (ifc == null) continue;
                String mask = ifc.length > 4 && ifc[4] != null ? (String) ifc[4] : cfg.mask;
                byte[] pkt = packet((String) ifc[2], mask, 1);
                try {
                    s.send(new DatagramPacket(pkt, pkt.length, peer));
                    if (wantBcast && ifc[1] != null && ("p2p".equals(ifc[3]) || "eth".equals(ifc[3]))) {
                        String bk = ((InetAddress) ifc[1]).getHostAddress() + ":" + peer.getPort();
                        if (bcastSent.add(bk))
                            s.send(new DatagramPacket(pkt, pkt.length, (InetAddress) ifc[1], peer.getPort()));
                    }
                } catch (Exception e) {
                    notePermError("keepalive", e);
                }
            }
        }
    }

    /** IPs of discovery clients seen recently. */
    public java.util.List<String> recentPeers() {
        java.util.List<String> out = new ArrayList<>();
        long now = monoMs();
        synchronized (clients) {
            for (Map.Entry<SocketAddress, Object[]> e : clients.entrySet()) {
                if (now - (Long) e.getValue()[0] >= 30_000L) continue;
                String ip = ((InetSocketAddress) e.getKey()).getAddress().getHostAddress();
                if (!out.contains(ip)) out.add(ip);
            }
        }
        return out;
    }

    public int clientCount() {
        synchronized (clients) {
            return clients.size();
        }
    }
}
