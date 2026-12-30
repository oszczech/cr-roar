package com.crroar.bridge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Watches Wi-Fi and USB-C Ethernet link transitions via {@link ConnectivityManager}, enforces single-interface
 * policy isolation (including Linux weak-host TCP cross-interface guards and Mirror UDP broadcast filtering),
 * and reports active IPv4 network availability.
 */
final class NetworkMonitor {
    interface Callbacks {
        boolean isRunning();
        String lockedAdvertise();
        void killAndDropPeers(Predicate<String> ipMatch, String why);
        default void killLocalIps(java.util.Set<String> localIps, String why) {}
        void rebindDiscovery();
        void onEvent(String text);
    }

    private final Context ctx;
    private final Callbacks cb;
    private ConnectivityManager.NetworkCallback ethCallback;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private final Object wifiStateLock = new Object();
    private volatile boolean wifiWasUp;
    private volatile List<Gvcp.IfaceInfo> lastWifiIfaces = Collections.emptyList();
    private volatile List<Gvcp.IfaceInfo> lastEthIfaces = Collections.emptyList();
    private ScheduledExecutorService netWatchExec;
    private ScheduledFuture<?> wifiPending;
    private volatile long lastPeerRefuseLogMs;

    NetworkMonitor(Context ctx, Callbacks cb) {
        this.ctx = ctx != null ? ctx.getApplicationContext() : null;
        this.cb = cb;
    }

    // ------------------------------------------------------------------ static network policy helpers

    /** All up IPv4 interfaces of the given Gvcp.kind ("wifi" or "eth"). */
    static List<Gvcp.IfaceInfo> snapshotKind(String kind) {
        List<Gvcp.IfaceInfo> out = new ArrayList<>();
        for (Gvcp.IfaceInfo info : Gvcp.snapshotIfaces()) {
            if (kind.equals(info.kind)) out.add(info);
        }
        return out;
    }

    /** True if two interface lists contain the exact same (name, ip, maskInt) entries in order. */
    static boolean sameIfaces(List<Gvcp.IfaceInfo> a, List<Gvcp.IfaceInfo> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            Gvcp.IfaceInfo x = a.get(i), y = b.get(i);
            if (!x.name.equals(y.name) || !x.ip.equals(y.ip) || x.maskInt != y.maskInt) return false;
        }
        return true;
    }

    /** Entries present in prev whose (name, ip) is no longer present in cur. */
    static List<Gvcp.IfaceInfo> lostIfaces(List<Gvcp.IfaceInfo> prev, List<Gvcp.IfaceInfo> cur) {
        List<Gvcp.IfaceInfo> lost = new ArrayList<>();
        for (Gvcp.IfaceInfo p : prev) {
            boolean found = false;
            for (Gvcp.IfaceInfo c : cur) {
                if (p.name.equals(c.name) && p.ip.equals(c.ip)) { found = true; break; }
            }
            if (!found) lost.add(p);
        }
        return lost;
    }

    /** First IPv4 address on an up wlan* / hotspot interface, or null if Wi-Fi is off/disconnected. */
    static String currentWifiIp() {
        for (Gvcp.IfaceInfo info : Gvcp.snapshotIfaces()) {
            if ("wifi".equals(info.kind)) return info.ip;
        }
        return null;
    }

    /** Which networks are up right now (IPv4 address present): {p2p, eth, wifi}. Uses Gvcp's 2 s cached snapshot. */
    static boolean[] networksUp() {
        boolean p2p = false, eth = false, wifi = false;
        for (Gvcp.IfaceInfo info : Gvcp.snapshotIfaces()) {
            if ("p2p".equals(info.kind)) p2p = true;
            else if ("eth".equals(info.kind)) eth = true;
            else if ("wifi".equals(info.kind)) wifi = true;
        }
        return new boolean[]{p2p, eth, wifi};
    }

    /**
     * The one network discovery is answered on (a PC that saw the bridge on two would hang at Preview).
     * The saved choice wins while it is up; otherwise fall back Wi-Fi Direct, Ethernet, Wi-Fi, and return to the
     * saved one as soon as it comes back. A starting Wi-Fi Direct group counts as up so it isn't flapped away.
     */
    static String resolveAdvertise(String saved, boolean p2pWanted, boolean[] up) {
        if ("local".equals(saved)) return "local";          // needs no network at all
        boolean p2p = up[0] || p2pWanted, eth = up[1], wifi = up[2];
        if ("p2p".equals(saved) && p2p) return "p2p";
        if ("eth".equals(saved) && eth) return "eth";
        if ("wifi".equals(saved) && wifi) return "wifi";
        return p2p ? "p2p" : eth ? "eth" : wifi ? "wifi" : (saved.isEmpty() ? "wifi" : saved);
    }

    /** True if a is loopback or one of this phone's own addresses (so the peer is an app on this phone). */
    static boolean isLocalAddress(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress()) return true;
        try {
            return NetworkInterface.getByInetAddress(a) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** UDP 57301 MirrorWatch filter: blocks LAN broadcasts in "local" mode and from disallowed interfaces. */
    static boolean acceptsMirrorBroadcastForPolicy(String pol, InetAddress peer) {
        if (peer == null) return false;
        if ("local".equals(pol)) return isLocalAddress(peer);
        if (isLocalAddress(peer)) return true;
        byte[] raw = peer.getAddress();
        if (raw == null || raw.length != 4) return false;
        String effectivePol = (pol == null || pol.isEmpty()) ? "all" : pol;
        List<Object[]> ifs = Gvcp.ifacesFor(peer);
        boolean matchedDisallowed = false;
        for (Object[] c : ifs) {
            String k = Gvcp.kind((String) c[0]);
            if (Gvcp.allowedKind(effectivePol, k)) return true;
            matchedDisallowed = true;
        }
        if (matchedDisallowed) return false;
        if ("p2p".equals(effectivePol)) return false;
        List<Gvcp.IfaceInfo> snap = Gvcp.snapshotIfaces();
        boolean hasAllowedUp = false;
        for (Gvcp.IfaceInfo info : snap) {
            if (!info.loopback && Gvcp.allowedKind(effectivePol, info.kind)) { hasAllowedUp = true; break; }
        }
        if (!hasAllowedUp) return "all".equals(effectivePol) && snap.isEmpty();
        String localIp = Gvcp.localIpTowards(peer);
        if (localIp != null && !"0.0.0.0".equals(localIp)) {
            for (Gvcp.IfaceInfo info : snap) {
                if (localIp.equals(info.ip) && !info.loopback && !Gvcp.allowedKind(effectivePol, info.kind)) {
                    // Reject routed traffic exiting via a disallowed LAN/P2P interface (and via "other" if no allowed iface shares it).
                    if (!"other".equals(info.kind)) return false;
                    if ("all".equals(effectivePol)) return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ peer accept guard

    private void logPeerRefused(String server, String peer, String iface, String policy, String why) {
        long now = System.currentTimeMillis();
        if (now - lastPeerRefuseLogMs < 10_000L) return;
        lastPeerRefuseLogMs = now;
        BLog.log("peer_refused", "server", server, "peer", peer, "iface", iface, "policy", policy, "why", why);
    }

    boolean acceptsPeer(InetAddress a, String server, String lockedAdvertise) {
        if (!"local".equals(lockedAdvertise) || isLocalAddress(a)) return true;
        logPeerRefused(server, a != null ? a.getHostAddress() : null, null, "local", "this phone only");
        return false;
    }

    /**
     * TCP accept guard: enforces both "This phone only" and the locked network choice (p2p / eth / wifi)
     * by checking the local network interface the socket arrived on and guarding against Linux weak-host
     * cross-interface routing bypasses.
     */
    boolean acceptsPeer(Socket c, String server, String lockedAdvertise) {
        if (c == null) return false;
        InetAddress peer = c.getInetAddress();
        if (!acceptsPeer(peer, server, lockedAdvertise)) return false;
        String pol = lockedAdvertise;
        if ("local".equals(pol)) return true;
        if (isLocalAddress(peer)) return true;
        // Defend against Linux weak-host cross-interface bypass: enforce IPv4-only non-loopback peers
        // (matching GVCP/RTSP and MirrorWatch), refresh stale cache on miss, and verify routed traffic
        // leaves via an allowed interface kind.
        byte[] raw = peer != null ? peer.getAddress() : null;
        if (raw == null || raw.length != 4) {
            logPeerRefused(server, peer != null ? peer.getHostAddress() : null, null, pol, "non-ipv4 peer");
            return false;
        }
        String effectivePol = (pol == null || pol.isEmpty()) ? "all" : pol;
        InetAddress local = c.getLocalAddress();
        if (local == null || local.isLoopbackAddress()) {
            logPeerRefused(server, peer.getHostAddress(), null, effectivePol, "local address unknown or loopback");
            return false;
        }
        String localIp = local.getHostAddress();
        String ifName = null, kind = null;
        Gvcp.IfaceInfo matchedLocal = null;
        List<Gvcp.IfaceInfo> snapshot = Gvcp.snapshotIfaces();
        for (Gvcp.IfaceInfo info : snapshot) {
            if (localIp != null && localIp.equals(info.ip)) {
                ifName = info.name;
                kind = info.kind;
                matchedLocal = info;
                break;
            }
        }
        if (ifName == null) {
            // Newly raised interface (e.g. p2p-wlan0-0) may have missed the 2 s cache; refresh once before fallback.
            Gvcp.invalidateIfaceCache();
            snapshot = Gvcp.snapshotIfaces();
            for (Gvcp.IfaceInfo info : snapshot) {
                if (localIp != null && localIp.equals(info.ip)) {
                    ifName = info.name;
                    kind = info.kind;
                    matchedLocal = info;
                    break;
                }
            }
        }
        int fallbackIpInt = 0, fallbackMaskInt = 0;
        boolean hasFallbackMask = false;
        if (ifName == null) {
            try {
                NetworkInterface ni = NetworkInterface.getByInetAddress(local);
                if (ni != null) {
                    ifName = ni.getName();
                    kind = Gvcp.kind(ifName);
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        if (local.equals(ia.getAddress())) {
                            byte[] la = local.getAddress();
                            if (la != null && la.length == 4) {
                                int plen = ia.getNetworkPrefixLength();
                                if (plen <= 0 || plen > 32) plen = 24;
                                fallbackIpInt = Hp.be16(la, 0) << 16 | Hp.be16(la, 2);
                                fallbackMaskInt = plen == 32 ? -1 : (-1 << (32 - plen));
                                hasFallbackMask = true;
                            }
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (ifName == null || !Gvcp.allowedKind(effectivePol, kind)) {
            logPeerRefused(server, peer.getHostAddress(), ifName, effectivePol,
                    ifName == null ? "interface unknown" : "interface not allowed");
            return false;
        }
        int pi = Hp.be16(raw, 0) << 16 | Hp.be16(raw, 2);
        if ("p2p".equals(effectivePol)) {
            if (matchedLocal == null && !hasFallbackMask) {
                logPeerRefused(server, peer.getHostAddress(), ifName, effectivePol, "p2p interface mask unknown");
                return false;
            }
            int lip = matchedLocal != null ? matchedLocal.ipInt : fallbackIpInt;
            int mask = matchedLocal != null ? matchedLocal.maskInt : fallbackMaskInt;
            if ((pi & mask) != (lip & mask)) {
                logPeerRefused(server, peer.getHostAddress(), ifName, effectivePol, "peer outside p2p subnet");
                return false;
            }
        } else {
            boolean inAllowed = false, inDisallowed = false;
            for (Gvcp.IfaceInfo info : snapshot) {
                if (info.loopback) continue;
                if ((pi & info.maskInt) == (info.ipInt & info.maskInt)) {
                    if (Gvcp.allowedKind(effectivePol, info.kind)) inAllowed = true;
                    else inDisallowed = true;
                }
            }
            if (inDisallowed && !inAllowed) {
                logPeerRefused(server, peer.getHostAddress(), ifName, effectivePol, "peer on disallowed interface subnet");
                return false;
            }
            if (!inAllowed) {
                String routeIp = Gvcp.localIpTowards(peer);
                if (routeIp != null && !"0.0.0.0".equals(routeIp)) {
                    for (Gvcp.IfaceInfo info : snapshot) {
                        if (routeIp.equals(info.ip) && !info.loopback && !Gvcp.allowedKind(effectivePol, info.kind)) {
                            logPeerRefused(server, peer.getHostAddress(), info.name, effectivePol, "routed peer exits disallowed interface");
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ Wi-Fi & Ethernet callbacks

    void start() {
        requestEthernet();
        registerWifiCallback();
    }

    void stop() {
        releaseWifiCallback();
        releaseEthernet();
    }

    private void registerWifiCallback() {
        try {
            Gvcp.invalidateIfaceCache();
            lastWifiIfaces = snapshotKind("wifi");
            wifiWasUp = !lastWifiIfaces.isEmpty();
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            ConnectivityManager.NetworkCallback cbWifi = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { scheduleWifiCheck(250); }
                @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { scheduleWifiCheck(50); }
                @Override public void onLost(Network n) { scheduleWifiCheck(250); }
            };
            synchronized (wifiStateLock) {
                netWatchExec = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "net-watch");
                    t.setDaemon(true);
                    return t;
                });
            }
            try {
                cm.registerNetworkCallback(req, cbWifi);
                wifiCallback = cbWifi;
            } catch (Exception e) {
                synchronized (wifiStateLock) {
                    if (netWatchExec != null) { netWatchExec.shutdownNow(); netWatchExec = null; }
                }
                throw e;
            }
            BLog.log("wifi_watch_registered", "up", wifiWasUp, "ip", lastWifiIfaces.isEmpty() ? null : lastWifiIfaces.get(0).ip);
        } catch (Exception e) {
            BLog.log("wifi_watch_error", "err", String.valueOf(e));
        }
    }

    private void releaseWifiCallback() {
        if (wifiCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(wifiCallback);
            } catch (Exception ignored) {
            }
            wifiCallback = null;
        }
        synchronized (wifiStateLock) {
            if (wifiPending != null) { wifiPending.cancel(false); wifiPending = null; }
            if (netWatchExec != null) { netWatchExec.shutdownNow(); netWatchExec = null; }
        }
    }

    private void scheduleWifiCheck(long delayMs) {
        synchronized (wifiStateLock) {
            if (!cb.isRunning() || netWatchExec == null) return;
            if (wifiPending != null) wifiPending.cancel(false);
            try {
                wifiPending = netWatchExec.schedule(this::checkWifiTransition, delayMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
        }
    }

    private static Predicate<String> wifiDropPredicate(
            String pol, List<Gvcp.IfaceInfo> active, List<Gvcp.IfaceInfo> lostWifi, boolean allWifiDown) {
        final boolean wifiOnly = "wifi".equals(pol);
        return peerIp -> {
            if (peerIp == null || peerIp.isEmpty() || peerIp.startsWith("127.")) return false;
            try {
                InetAddress pa = InetAddress.getByName(peerIp);
                if (isLocalAddress(pa)) return false;
                byte[] raw = pa.getAddress();
                if (raw != null && raw.length == 4) {
                    int pi = Hp.be16(raw, 0) << 16 | Hp.be16(raw, 2);
                    for (Gvcp.IfaceInfo info : active) {
                        boolean keep = "p2p".equals(info.kind)
                                || (!allWifiDown && "wifi".equals(info.kind))
                                || (!wifiOnly && "eth".equals(info.kind));
                        if (keep && (info.ipInt & info.maskInt) == (pi & info.maskInt)) return false;
                    }
                    if (!allWifiDown) {
                        for (Gvcp.IfaceInfo info : lostWifi) {
                            if ((info.ipInt & info.maskInt) == (pi & info.maskInt)) return true;
                        }
                        return false;
                    }
                }
                return allWifiDown;
            } catch (Exception e) {
                return allWifiDown;
            }
        };
    }

    private void checkWifiTransition() {
        synchronized (wifiStateLock) {
            if (!cb.isRunning()) return;
            Gvcp.invalidateIfaceCache();
            List<Gvcp.IfaceInfo> curWifi = snapshotKind("wifi");
            String pol = cb.lockedAdvertise();
            boolean usesWifi = pol == null || pol.isEmpty() || "wifi".equals(pol) || "lan".equals(pol) || "all".equals(pol);
            if (curWifi.isEmpty()) {
                if (!wifiWasUp) return;
                List<Gvcp.IfaceInfo> lostWifi = lastWifiIfaces;
                wifiWasUp = false;
                lastWifiIfaces = Collections.emptyList();
                BLog.log("wifi_lost", "advertise", pol);
                if (usesWifi) {
                    cb.onEvent("Wi-Fi disconnected — waiting to reconnect…");
                    List<Gvcp.IfaceInfo> active = Gvcp.snapshotIfaces();
                    Predicate<String> wifiPeer = wifiDropPredicate(pol, active, lostWifi, true);
                    cb.killAndDropPeers(wifiPeer, "Wi-Fi disconnected");
                    MirrorClient.onWifiLost(ctx, wifiPeer);
                }
            } else if (!wifiWasUp || !sameIfaces(lastWifiIfaces, curWifi)) {
                boolean wasDown = !wifiWasUp;
                List<Gvcp.IfaceInfo> prevWifi = lastWifiIfaces;
                List<Gvcp.IfaceInfo> lostWifi = lostIfaces(prevWifi, curWifi);
                String prevIp = prevWifi.isEmpty() ? null : prevWifi.get(0).ip;
                String ip = curWifi.get(0).ip;
                wifiWasUp = true;
                lastWifiIfaces = curWifi;
                BLog.log("wifi_reconnected", "ip", ip, "prev_ip", prevIp, "was_down", wasDown, "advertise", pol);
                if (usesWifi) {
                    if (!lostWifi.isEmpty()) {
                        java.util.Set<String> deadLocal = new java.util.HashSet<>();
                        for (Gvcp.IfaceInfo info : lostWifi) deadLocal.add(info.ip);
                        cb.killLocalIps(deadLocal, "Wi-Fi address changed");
                        List<Gvcp.IfaceInfo> active = Gvcp.snapshotIfaces();
                        Predicate<String> stalePeer = wifiDropPredicate(pol, active, lostWifi, false);
                        cb.killAndDropPeers(stalePeer, "Wi-Fi address changed");
                        MirrorClient.onWifiLost(ctx, stalePeer);
                    }
                    cb.onEvent("Wi-Fi reconnected (" + ip + ") — resuming discovery");
                    cb.rebindDiscovery();
                    MirrorClient.onWifiReconnected(ctx);
                }
            }
        }
    }

    /**
     * Android only runs DHCP on a USB-C Ethernet adapter while some app asks for an Ethernet network: with Wi-Fi up
     * the system default is satisfied, so eth0 sits with a link but no IP. Holding an Ethernet-only request
     * makes the system bring it up next to Wi-Fi.
     */
    private void requestEthernet() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            ethCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) {
                    if (!cb.isRunning()) return;
                    Gvcp.invalidateIfaceCache();
                    List<Gvcp.IfaceInfo> cur = snapshotKind("eth");
                    if (!cur.isEmpty()) lastEthIfaces = cur;
                    BLog.log("eth_available", "net", String.valueOf(n), "ip", cur.isEmpty() ? null : cur.get(0).ip);
                    cb.rebindDiscovery();
                    if ("eth".equals(cb.lockedAdvertise()) && !cur.isEmpty()) {
                        cb.onEvent("Ethernet connected (" + cur.get(0).ip + ") — resuming discovery");
                        MirrorClient.onWifiReconnected(ctx);
                    }
                }
                @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                    if (!cb.isRunning()) return;
                    Gvcp.invalidateIfaceCache();
                    List<Gvcp.IfaceInfo> prev = lastEthIfaces;
                    List<Gvcp.IfaceInfo> active = Gvcp.snapshotIfaces();
                    List<Gvcp.IfaceInfo> cur = new ArrayList<>();
                    for (Gvcp.IfaceInfo info : active) if ("eth".equals(info.kind)) cur.add(info);
                    lastEthIfaces = cur;
                    List<Gvcp.IfaceInfo> lost = lostIfaces(prev, cur);
                    if (!lost.isEmpty()) {
                        boolean ethPolicy = "eth".equals(cb.lockedAdvertise());
                        if (ethPolicy && cur.isEmpty()) cb.onEvent("Ethernet disconnected — waiting to reconnect…");
                        dropLostEthernetPeers(lost, active, cur, cur.isEmpty() ? "Ethernet disconnected" : "Ethernet IP changed");
                    }
                    if (!cur.isEmpty() && !sameIfaces(prev, cur)) {
                        BLog.log("eth_link_up", "net", String.valueOf(n), "ip", cur.get(0).ip);
                        cb.rebindDiscovery();
                        String pol = cb.lockedAdvertise();
                        if ("eth".equals(pol) || "lan".equals(pol) || "all".equals(pol)) {
                            if (prev.isEmpty()) cb.onEvent("Ethernet connected (" + cur.get(0).ip + ") — resuming discovery");
                            MirrorClient.onWifiReconnected(ctx);
                        }
                    }
                }
                @Override public void onLost(Network n) {
                    if (!cb.isRunning()) return;
                    Gvcp.invalidateIfaceCache();
                    BLog.log("eth_lost", "net", String.valueOf(n));
                    final List<Gvcp.IfaceInfo> prevEths = lastEthIfaces;
                    final List<Gvcp.IfaceInfo> active = Gvcp.snapshotIfaces();
                    List<Gvcp.IfaceInfo> remEths = new ArrayList<>();
                    for (Gvcp.IfaceInfo info : active) if ("eth".equals(info.kind)) remEths.add(info);
                    lastEthIfaces = remEths;
                    final List<Gvcp.IfaceInfo> lostEths = lostIfaces(prevEths, remEths);
                    final boolean ethPolicy = "eth".equals(cb.lockedAdvertise());
                    if (ethPolicy && remEths.isEmpty() && !prevEths.isEmpty())
                        cb.onEvent("Ethernet disconnected — waiting to reconnect…");
                    if (ethPolicy || !lostEths.isEmpty()) {
                        dropLostEthernetPeers(lostEths, active, remEths, "Ethernet disconnected");
                    }
                }
            };
            cm.requestNetwork(req, ethCallback);
            BLog.log("eth_requested");
        } catch (Exception e) {
            BLog.log("eth_request_error", "err", String.valueOf(e));
        }
    }

    private void dropLostEthernetPeers(List<Gvcp.IfaceInfo> lostEths, List<Gvcp.IfaceInfo> active,
                                       List<Gvcp.IfaceInfo> remEths, String reason) {
        final boolean ethPolicy = "eth".equals(cb.lockedAdvertise());
        new Thread(() -> {
            Predicate<String> ethPeer = peerIp -> {
                if (peerIp == null || peerIp.isEmpty() || peerIp.startsWith("127.")) return false;
                try {
                    InetAddress pa = InetAddress.getByName(peerIp);
                    if (isLocalAddress(pa)) return false;
                    byte[] raw = pa.getAddress();
                    if (raw != null && raw.length == 4) {
                        int pi = Hp.be16(raw, 0) << 16 | Hp.be16(raw, 2);
                        for (Gvcp.IfaceInfo info : active) {
                            boolean keep = "p2p".equals(info.kind) || "eth".equals(info.kind)
                                    || (!ethPolicy && "wifi".equals(info.kind));
                            if (keep && (info.ipInt & info.maskInt) == (pi & info.maskInt)) return false;
                        }
                        for (Gvcp.IfaceInfo info : lostEths) {
                            if ((info.ipInt & info.maskInt) == (pi & info.maskInt)) return true;
                        }
                    }
                    return ethPolicy && remEths.isEmpty();
                } catch (Exception e) {
                    return ethPolicy && remEths.isEmpty();
                }
            };
            java.util.Set<String> deadLocal = new java.util.HashSet<>();
            for (Gvcp.IfaceInfo info : lostEths) deadLocal.add(info.ip);
            if (!deadLocal.isEmpty()) cb.killLocalIps(deadLocal, reason);
            cb.killAndDropPeers(ethPeer, reason);
            MirrorClient.onWifiLost(ctx, ethPeer);
        }, "eth-cleanup").start();
    }

    private void releaseEthernet() {
        if (ethCallback == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(ethCallback);
        } catch (Exception ignored) {
        }
        ethCallback = null;
    }
}
