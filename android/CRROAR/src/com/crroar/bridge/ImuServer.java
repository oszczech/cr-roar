package com.crroar.bridge;

import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbRequest;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * TCP 8900 high-frequency IMU stream. No handshake. While at least one
 * client is connected, every raw HID report from the scanner's interrupt endpoint (MI_06, EP 0x85)
 * is forwarded unchanged. Report 0x01 = IMU samples, 0x02 (magic 0x4321 at +8) = scanner button.
 */
final class ImuServer {
    private static final int RING_CAP = 512, RING_MASK = RING_CAP - 1;
    private static final int CLIENT_RING_CAP = 64, CLIENT_RING_MASK = CLIENT_RING_CAP - 1;
    private static final int MAX_CLIENTS = 4, MAX_PER_IP = 2;
    private static final long REVIVE_MIN_MS = 1000, REVIVE_MAX_MS = 30_000;

    private static final class ClientEntry {
        final Socket sock;
        final String ip;
        final OutputStream out;
        final StallGuard guard;
        private final Object txLock = new Object();
        private final byte[][] txBuf = new byte[CLIENT_RING_CAP][];
        private final int[] txLen = new int[CLIENT_RING_CAP];
        private int txHead, txTail, txCount;
        private volatile boolean closed;
        private Thread txThread;

        ClientEntry(Socket sock, OutputStream out, StallGuard guard) {
            this.sock = sock; this.ip = sock.getInetAddress().getHostAddress(); this.out = out; this.guard = guard;
        }

        void startTx() {
            txThread = new Thread(this::txLoop, "imu-tx-" + ip);
            txThread.setDaemon(true);
            txThread.start();
        }

        void offer(byte[] data, int len) {
            if (closed || guard.fired) return;
            synchronized (txLock) {
                if (closed) return;
                if (txCount >= CLIENT_RING_CAP) {
                    txHead = (txHead + 1) & CLIENT_RING_MASK;   // drop oldest for this slow peer only
                    txCount--;
                }
                byte[] slot = txBuf[txTail];
                if (slot == null || slot.length < len) {
                    slot = new byte[Math.max(len, 256)];
                    txBuf[txTail] = slot;
                }
                System.arraycopy(data, 0, slot, 0, len);
                txLen[txTail] = len;
                txTail = (txTail + 1) & CLIENT_RING_MASK;
                txCount++;
                if (txCount == 1) txLock.notify();
            }
        }

        void closeTx() {
            synchronized (txLock) {
                closed = true;
                txCount = 0;
                txLock.notifyAll();
            }
        }

        private void txLoop() {
            byte[] local = new byte[512];
            while (!closed && !guard.fired) {
                int len;
                synchronized (txLock) {
                    while (!closed && txCount == 0) {
                        try { txLock.wait(500); } catch (InterruptedException e) { return; }
                    }
                    if (closed) break;
                    len = txLen[txHead];
                    if (local.length < len) local = new byte[len];
                    System.arraycopy(txBuf[txHead], 0, local, 0, len);
                    txHead = (txHead + 1) & CLIENT_RING_MASK;
                    txCount--;
                }
                try {
                    guard.write(out, local, 0, len);
                } catch (Exception ex) {
                    closed = true;
                    try { sock.close(); } catch (Exception ignored) { }
                    break;
                }
            }
        }
    }

    private final Bridge bridge;
    final int port;
    private ServerSocket srv;
    private volatile boolean running;
    private final List<ClientEntry> clients = new ArrayList<>();
    private volatile ClientEntry[] clientSnap = new ClientEntry[0];
    private volatile HidReader reader;
    private boolean startFailed;         // the reader could not start with a PC connected: try again (guarded by this)

    // Preallocated single-producer (usb-reaper) / single-consumer (imu-send) ring: zero per-report allocation.
    private final Object ringLock = new Object();
    private final byte[][] ringBuf = new byte[RING_CAP][];
    private final int[] ringLen = new int[RING_CAP];
    private int ringHead, ringTail, ringCount;
    private volatile long reports, keyEvents, dropped, lastRefuseLogMs;

    ImuServer(Bridge b, int port) {
        this.bridge = b;
        this.port = port;
    }

    void start() throws Exception {
        srv = new ServerSocket();
        srv.setReuseAddress(true);
        srv.bind(new InetSocketAddress(port), 4);
        running = true;
        BLog.log("imu_listen", "port", port);
        new Thread(this::acceptLoop, "imu-accept").start();
        Thread st = new Thread(this::sendLoop, "imu-send");
        st.setPriority(Thread.MAX_PRIORITY - 1);
        st.start();
    }

    void stop() {
        running = false;
        try { srv.close(); } catch (Exception ignored) { }
        ClientEntry[] snap;
        synchronized (clients) {
            snap = clientSnap;
            clients.clear();
            clientSnap = new ClientEntry[0];
        }
        for (ClientEntry e : snap) {
            e.closeTx();
            try { e.sock.close(); } catch (Exception ignored) { }
        }
        synchronized (ringLock) { ringLock.notifyAll(); }
        stopReader();
    }

    /** Closes the IMU connections from matching IPs (PC control connection dropped / left the group). */
    int killPeer(java.util.function.Predicate<String> ipMatch, String why) {
        int n = 0;
        for (ClientEntry e : clientSnap) {
            if (e.sock.isClosed()) continue;
            String ip = e.sock.getInetAddress().getHostAddress();
            if (ipMatch.test(ip)) {
                BLog.log("imu_kill", "peer", ip + ":" + e.sock.getPort(), "why", why);
                try { e.sock.close(); } catch (Exception ignored) { }
                n++;
            }
        }
        return n;
    }

    /** Closes IMU sockets bound to one of the dead local interface IPs (e.g. same-subnet DHCP IP change). */
    int killLocalIp(java.util.Set<String> localIps, String why) {
        if (localIps == null || localIps.isEmpty()) return 0;
        int n = 0;
        for (ClientEntry e : clientSnap) {
            java.net.InetAddress la = e.sock.getLocalAddress();
            String lip = la != null ? la.getHostAddress() : null;
            if (lip != null && localIps.contains(lip)) {
                BLog.log("imu_kill", "peer", e.ip + ":" + e.sock.getPort(), "why", why);
                try { e.sock.close(); } catch (Exception ignored) { }
                n++;
            }
        }
        return n;
    }

    int clientCount() {
        return clientSnap.length;
    }

    long reportCount() {
        return reports;
    }

    String statusLine() {
        return clientSnap.length + " client(s), " + reports + " reports, " + keyEvents + " key events" + (reader != null ? ", reading" : "");
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket c = srv.accept();
                if (!bridge.acceptsPeer(c, "imu")) {
                    try { c.close(); } catch (Exception ignored) { }
                    continue;
                }
                StallGuard g = null;
                ClientEntry entry = null;
                try {
                    c.setTcpNoDelay(true);
                    try { c.setSendBufferSize(64 * 1024); } catch (Exception ignored) { }
                    try { c.setTrafficClass(0xB8); } catch (Exception ignored) { }   // DSCP EF: low-latency small HID reports
                    StallGuard.tune(c);
                    g = StallGuard.watch(c, "imu");
                    entry = new ClientEntry(c, c.getOutputStream(), g);
                    String ip = entry.ip;
                    ClientEntry evicted = null;
                    synchronized (clients) {
                        if (!running) {
                            g.release();
                            try { c.close(); } catch (Exception ignored) { }
                            break;
                        }
                        int sameIp = 0;
                        ClientEntry oldestSameIp = null;
                        for (ClientEntry existing : clients) {
                            if (ip.equals(existing.ip)) {
                                sameIp++;
                                if (oldestSameIp == null) oldestSameIp = existing;
                            }
                        }
                        if (sameIp >= MAX_PER_IP && oldestSameIp != null) {
                            clients.remove(oldestSameIp);
                            evicted = oldestSameIp;
                        } else if (clients.size() >= MAX_CLIENTS) {
                            String ctrl = bridge.activeControlPeer();
                            ClientEntry victim = null;
                            for (ClientEntry existing : clients) {
                                if (ctrl == null || !ctrl.equals(existing.ip)) {
                                    victim = existing;
                                    break;
                                }
                            }
                            if (victim != null) {
                                clients.remove(victim);
                                evicted = victim;
                            } else {
                                long nowMs = System.currentTimeMillis();
                                if (nowMs - lastRefuseLogMs >= 10_000L) {
                                    lastRefuseLogMs = nowMs;
                                    BLog.log("imu_refused", "peer", ip, "why", "too many clients");
                                }
                                g.release();
                                try { c.close(); } catch (Exception ignored) { }
                                continue;
                            }
                        }
                        clients.add(entry);
                        clientSnap = clients.toArray(new ClientEntry[0]);
                    }
                    if (evicted != null) {
                        BLog.log("imu_evict", "peer", evicted.ip);
                        evicted.closeTx();
                        try { evicted.sock.close(); } catch (Exception ignored) { }
                    }
                    entry.startTx();
                    synchronized (ringLock) { ringLock.notify(); }
                    final ClientEntry started = entry;
                    new Thread(() -> {
                        ensureReader();
                        client(started);
                    }, "imu-client").start();
                } catch (Throwable t) {
                    if (entry != null) {
                        entry.closeTx();
                        synchronized (clients) {
                            clients.remove(entry);
                            clientSnap = clients.toArray(new ClientEntry[0]);
                        }
                        stopReaderIfIdle();
                    }
                    if (g != null) g.release();
                    try { c.close(); } catch (Exception ignored) { }
                    if (running) {
                        BLog.log("imu_accept_error", "err", String.valueOf(t));
                        Otter.sleep(100);
                    }
                }
            } catch (Exception e) {
                if (running) {
                    BLog.log("imu_accept_error", "err", String.valueOf(e));
                    Otter.sleep(100);      // out of file handles, say: don't spin
                }
            }
        }
    }

    private void client(ClientEntry entry) {
        Socket c = entry.sock;
        String peer = c.getInetAddress().getHostAddress() + ":" + c.getPort();
        BLog.log("imu_connect", "peer", peer);
        SessionStats.cur.imuConnects.incrementAndGet();
        try {
            InputStream in = c.getInputStream();
            byte[] b = new byte[4096];
            while (in.read(b) >= 0) { /* only to detect close */ }
        } catch (Exception ignored) {
        } finally {
            entry.closeTx();
            boolean empty;
            synchronized (clients) {
                clients.remove(entry);
                clientSnap = clients.toArray(new ClientEntry[0]);
                empty = clients.isEmpty();
            }
            try { c.close(); } catch (Exception ignored) { }
            entry.guard.release();
            BLog.log("imu_close", "peer", c.getInetAddress().getHostAddress());
            if (empty) stopReaderIfIdle();
        }
    }

    /** Stops the HID reader only if no clients remain under the same monitor as ensureReader(). */
    synchronized void stopReaderIfIdle() {
        if (clientSnap.length == 0) stopReader();
    }

    /** Starts the HID reader if there are clients and a scanner; called on connect and on scanner attach. */
    synchronized void ensureReader() {
        if (!running || clientSnap.length == 0) return;
        if (reader != null && !reader.dead) return;
        if (reader != null) {                  // dead (scanner gone / transfer error): release its URBs first
            reader.close();
            reader = null;
        }
        Otter o = bridge.otter;
        if (o == null || o.isClosed()) {
            BLog.log("imu_error", "err", "scanner not attached");
            return;
        }
        // scanners.json imu.hid_interface picks the HID interface; -1 (unset) takes the first one
        ScannerModel m = o.model;
        UsbDesc.Hid hid = null;
        for (UsbDesc.Hid h : o.desc.hids)
            if (m == null || m.hidInterface < 0 || h.iface == m.hidInterface) { hid = h; break; }
        if (hid == null || hid.endpoint < 0) {
            BLog.log("imu_error", "err", "no HID interrupt endpoint on the scanner",
                    "hid_interface", m != null ? (Object) m.hidInterface : null);
            return;
        }
        HidReader r = null;
        try {
            r = new HidReader(o, hid);
            r.start();
            reader = r;
            startFailed = false;
        } catch (Throwable e) {
            startFailed = true;
            BLog.log("imu_error", "err", String.valueOf(e));
            if (r != null) r.close();          // start() may have queued some URBs before failing
            reader = null;
        }
    }

    /** The reader died (USB transfer errors) while a PC is connected: start it again. False = nothing to do. */
    private synchronized boolean reviveReader() {
        Otter o = bridge.otter;
        if (!running || clientSnap.length == 0 || o == null || o.isClosed()) return false;
        if (reader != null ? !reader.dead : !startFailed) return false;
        BLog.log("imu_reader_restart");
        ensureReader();
        return true;
    }

    synchronized void stopReader() {
        startFailed = false;
        if (reader != null) {
            reader.close();
            reader = null;
        }
        synchronized (ringLock) {
            ringHead = ringTail = ringCount = 0;   // don't blast stale HID reports to the next client
        }
    }

    /** Called on the reaper thread: copies ByteBuffer into preallocated ring slot with zero heap allocation. */
    void enqueueReport(ByteBuffer buf, int len) {
        reports++;
        byte first = buf.get(0);
        if (first == 2) {
            keyEvents++;
            byte[] snap = new byte[Math.min(len, 24)];
            buf.position(0);
            buf.get(snap);
            BLog.log("scanner_key_event", "hex", Hp.hex(snap, snap.length));
        }
        synchronized (ringLock) {
            if (ringCount >= RING_CAP) {
                dropped++;
                return;
            }
            byte[] slot = ringBuf[ringTail];
            if (slot == null || slot.length < len) {
                slot = new byte[Math.max(len, 256)];
                ringBuf[ringTail] = slot;
            }
            buf.position(0);
            buf.get(slot, 0, len);
            ringLen[ringTail] = len;
            ringTail = (ringTail + 1) & RING_MASK;
            ringCount++;
            if (ringCount == 1) ringLock.notify();
        }
    }

    private void sendLoop() {
        Otter.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        byte[] local = new byte[512];
        long reviveMs = REVIVE_MIN_MS, nextReviveNs = System.nanoTime();
        while (running) {
            int len = -1;
            synchronized (ringLock) {
                if (running && ringCount == 0) {
                    try { ringLock.wait(500); } catch (InterruptedException e) { return; }
                }
                if (!running) break;
                if (ringCount > 0) {
                    reviveMs = REVIVE_MIN_MS;
                    len = ringLen[ringHead];
                    if (local.length < len) local = new byte[len];
                    System.arraycopy(ringBuf[ringHead], 0, local, 0, len);
                    ringHead = (ringHead + 1) & RING_MASK;
                    ringCount--;
                }
            }
            if (len < 0) {
                if (System.nanoTime() - nextReviveNs >= 0 && reviveReader()) {
                    nextReviveNs = System.nanoTime() + reviveMs * 1_000_000L;
                    reviveMs = Math.min(reviveMs * 2, REVIVE_MAX_MS);
                }
                continue;
            }
            ClientEntry[] targets = clientSnap;
            for (ClientEntry e : targets) {
                e.offer(local, len);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    final class HidReader implements Otter.Sink {
        final Otter o;
        final UsbDesc.Hid hid;
        final List<Otter.Xfer> xfers = new ArrayList<>();
        int outstanding;
        volatile boolean stopping;
        volatile boolean dead;
        private boolean captureRetained;
        final int[] counts = new int[256];
        long lastLogNs = System.nanoTime();
        int zeros;

        HidReader(Otter o, UsbDesc.Hid hid) {
            this.o = o;
            this.hid = hid;
        }

        private synchronized String formatCounts() {
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < counts.length; i++) {
                int c = counts[i];
                if (c == 0) continue;
                if (sb.length() > 1) sb.append(", ");
                sb.append(i).append('=').append(c);
            }
            return sb.append('}').toString();
        }

        void start() throws Exception {
            if (!o.retainCapture()) throw new Exception("device closed");
            captureRetained = true;
            try {
                UsbEndpoint ep = o.endpoint(hid.iface, hid.endpoint);
                if (ep == null) throw new Exception("HID endpoint missing");
                int size = Math.max(ep.getMaxPacketSize(), 248);
                synchronized (this) {
                    for (int i = 0; i < 8; i++) {
                        if (o.isClosed()) break;
                        Otter.Xfer x = new Otter.Xfer();
                        x.buf = ByteBuffer.allocateDirect(size);
                        x.req = new UsbRequest();
                        if (!x.req.initialize(o.conn, ep)) {
                            try { x.req.close(); } catch (Exception ignored) { }
                            throw new Exception("UsbRequest.initialize failed");
                        }
                        x.sink = this;
                        x.req.setClientData(x);
                        xfers.add(x);
                        if (x.req.queue(x.buf)) outstanding++;
                    }
                }
                BLog.log("imu_reader_start", "iface", hid.iface, "ep", String.format("%02x", hid.endpoint), "mps", ep.getMaxPacketSize(),
                        "buf", size, "urbs", outstanding);
                if (outstanding == 0) { dead = true; throw new Exception("could not queue HID requests"); }
            } catch (Throwable t) {
                if (captureRetained && outstanding == 0) {
                    captureRetained = false;
                    o.releaseCapture();
                }
                throw t;
            }
        }

        @Override
        public void onComplete(Otter.Xfer x, int len) {
            if (stopping) {
                synchronized (this) { outstanding--; notifyAll(); }
                return;
            }
            if (len > 0) {
                x.buf.limit(len);
                int kind = x.buf.get(0) & 0xFF;
                synchronized (this) { counts[kind]++; }
                enqueueReport(x.buf, len);
                zeros = 0;
            } else if (++zeros > 2000) {    // persistent zero-length completions (errors): give up
                if (!dead) BLog.log("imu_error", "err", "HID endpoint keeps failing");
                synchronized (this) { outstanding--; dead = true; notifyAll(); }
                return;
            }
            long nowNs = System.nanoTime();
            if (nowNs - lastLogNs > 10_000_000_000L) {
                lastLogNs = nowNs;
                BLog.log("imu_stats", "reports", formatCounts(), "dropped", dropped);
            }
            x.buf.clear();
            synchronized (this) {
                if (stopping) { outstanding--; notifyAll(); return; }
                if (!x.req.queue(x.buf)) {
                    outstanding--;
                    if (outstanding == 0) dead = true;
                    notifyAll();
                }
            }
        }

        void close() {
            synchronized (this) {
                if (stopping) return;
                stopping = true;
            }
            for (Otter.Xfer x : xfers) try { x.req.cancel(); } catch (Exception ignored) { }
            boolean interrupted = Thread.interrupted();
            int left;
            try {
                long deadline = System.nanoTime() + 1_500_000_000L;
                synchronized (this) {
                    while (outstanding > 0 && !o.isClosed()) {
                        long leftMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                        if (leftMs <= 0) break;
                        try {
                            wait(Math.min(leftMs, 100));
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    left = outstanding;
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (left == 0 || o.awaitReaper(600)) {
                for (Otter.Xfer x : xfers) try { x.req.close(); } catch (Exception ignored) { }
            } else {
                o.deferClose(xfers);
                if (!o.isClosed()) {
                    try { o.controlTransfer(0x02, 0x01, 0, hid.endpoint, null, 0, 500); } catch (Exception ignored) { }
                }
            }
            xfers.clear();
            dead = true;
            if (captureRetained) {
                captureRetained = false;
                o.releaseCapture();
            }
            BLog.log("imu_reader_stop", "reports", formatCounts(), "urbs_left", left);
        }
    }
}
