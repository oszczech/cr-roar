package com.crroar.bridge;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Listens on UDP 57301 while the bridge runs for Creality Scan's "OrbbecRTCServer" broadcast. The PC
 * only broadcasts while its "Mobile connection" dialog is open and no phone is attached, so a recent
 * broadcast means "ready for the mirror viewer". This is passive only: never probe TCP 57308, the PC
 * treats any accept as a client (stops broadcasting, logs connect/disconnect).
 */
final class MirrorWatch {
    private static final long DISPATCH_MIN_INTERVAL_NS = 500_000_000L;
    private static final long READY_LOG_MIN_INTERVAL_NS = 2_000_000_000L;

    private volatile boolean running;
    private volatile int gen;
    private final AtomicBoolean rebindRequested = new AtomicBoolean();
    private volatile DatagramSocket sock;
    private Thread watchThread;
    volatile long lastHeardNs;
    volatile String lastHost;
    private volatile String loggedHost;
    private volatile long lastReadyLogNs;
    private volatile String lastDispatchHost;
    private volatile long lastDispatchNs;
    private volatile long lastPermLogMs;
    /** true = the running bridge's watcher (its broadcasts may auto-connect), false = the dashboard's. */
    private final boolean bridgeWatch;
    private final Predicate<InetAddress> allowPeer;
    private final Consumer<String> onBroadcast;
    private final int bindPort;
    private final CountDownLatch boundLatch;

    MirrorWatch(boolean bridgeWatch) {
        this(bridgeWatch, null, null, MirrorActivity.BROADCAST_PORT, null);
    }

    MirrorWatch(boolean bridgeWatch, Predicate<InetAddress> allowPeer) {
        this(bridgeWatch, allowPeer, null, MirrorActivity.BROADCAST_PORT, null);
    }

    MirrorWatch(boolean bridgeWatch, Predicate<InetAddress> allowPeer, Consumer<String> onBroadcast) {
        this(bridgeWatch, allowPeer, onBroadcast, MirrorActivity.BROADCAST_PORT, null);
    }

    MirrorWatch(boolean bridgeWatch, Predicate<InetAddress> allowPeer, Consumer<String> onBroadcast,
                int bindPort, CountDownLatch boundLatch) {
        this.bridgeWatch = bridgeWatch;
        this.allowPeer = allowPeer;
        this.onBroadcast = onBroadcast;
        this.bindPort = bindPort >= 0 ? bindPort : MirrorActivity.BROADCAST_PORT;
        this.boundLatch = boundLatch;
    }

    int boundPort() {
        DatagramSocket s = sock;
        return s != null && !s.isClosed() ? s.getLocalPort() : -1;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        final int myGen = ++gen;
        rebindRequested.set(false);
        Thread t = new Thread(() -> loop(myGen), "mirror-watch");
        t.setDaemon(true);
        watchThread = t;
        t.start();
    }

    synchronized void stop() {
        running = false;
        gen++;
        Thread t = watchThread;
        watchThread = null;
        if (t != null) t.interrupt();
        DatagramSocket s = sock;
        sock = null;
        if (s != null) s.close();
        lastHost = null;
        lastHeardNs = 0;
        loggedHost = null;
        lastReadyLogNs = 0;
        lastDispatchHost = null;
        lastDispatchNs = 0;
    }

    /** Immediately rebinds UDP 57301 after a Wi-Fi/interface reconnect so PC broadcasts are heard without delay. */
    void rebind() {
        if (!running) return;
        rebindRequested.set(true);
        DatagramSocket s = sock;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /** IP of the PC whose broadcast was heard within maxAgeMs, else null. */
    String recentHost(long maxAgeMs) {
        String h = lastHost;
        long at = lastHeardNs;
        return h != null && at != 0 && (System.nanoTime() - at) <= maxAgeMs * 1_000_000L ? h : null;
    }

    private void loop(int myGen) {
        byte[] buf = new byte[256];
        while (running && gen == myGen) {
            try (DatagramSocket s = new DatagramSocket(null)) {
                rebindRequested.set(false);
                synchronized (this) {
                    if (!running || gen != myGen) break;
                    sock = s;
                }
                s.setReuseAddress(true);
                s.setBroadcast(true);
                s.bind(new InetSocketAddress(bindPort));
                s.setSoTimeout(1000);
                if (boundLatch != null) boundLatch.countDown();
                BLog.log("mirror_watch_listen", "port", s.getLocalPort());
                while (running && gen == myGen) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try {
                        s.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (!MirrorActivity.BROADCAST_MSG.equals(msg)) continue;
                    InetAddress addr = p.getAddress();
                    byte[] raw = addr != null ? addr.getAddress() : null;
                    if (addr == null || (raw != null && raw.length != 4 && !addr.isLoopbackAddress())) continue;
                    if (allowPeer != null && !allowPeer.test(addr)) continue;
                    String ip = addr.getHostAddress();
                    long nowNs = System.nanoTime();
                    lastHost = ip;
                    lastHeardNs = nowNs;
                    if (!ip.equals(loggedHost) && (loggedHost == null || nowNs - lastReadyLogNs >= READY_LOG_MIN_INTERVAL_NS)) {
                        loggedHost = ip;
                        lastReadyLogNs = nowNs;
                        BLog.log("mirror_pc_ready", "host", ip, "bridge_watch", bridgeWatch);
                    }
                    if (onBroadcast != null && (!ip.equals(lastDispatchHost) || nowNs - lastDispatchNs >= DISPATCH_MIN_INTERVAL_NS)) {
                        lastDispatchHost = ip;
                        lastDispatchNs = nowNs;
                        onBroadcast.accept(ip);   // IPC auto-connect via MirrorClient (if enabled and not suppressed)
                    }
                }
            } catch (Exception e) {
                if (!running || gen != myGen) break;
                if (rebindRequested.getAndSet(false)) continue;
                if (Gvcp.isNetPermError(e)) {
                    long now = System.currentTimeMillis();
                    if (now - lastPermLogMs >= 10_000) {
                        lastPermLogMs = now;
                        BLog.log("mirror_watch_perm_denied", "err", String.valueOf(e),
                                "hint", "Allow Local network (Nearby devices) / GrapheneOS Network permission");
                    }
                } else {
                    BLog.log("mirror_watch_error", "err", String.valueOf(e));
                }
                try { Thread.sleep(3000); } catch (InterruptedException ie) { break; }
            }
        }
        if (gen == myGen) sock = null;
    }
}
