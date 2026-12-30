package com.crroar.bridge;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** HostProtocol control server on TCP 8090. */
public final class HostServer {
    private final Bridge bridge;
    private final int port;
    private ServerSocket srv;
    private volatile boolean running;
    private final Set<ConnEntry> conns = Collections.synchronizedSet(new HashSet<>());
    final AtomicInteger clients = new AtomicInteger();
    final AtomicInteger requests = new AtomicInteger();
    volatile long lastRequestMs;
    volatile String lastPeer;
    private volatile long lastRefuseLogMs;

    private static final int MAX_CONNS = 8, MAX_PER_IP = 4, FIRST_FRAME_TIMEOUT_MS = 15_000;

    static final class ConnEntry {
        final Socket sock;
        final String ip;
        volatile int handled;
        volatile long lastActivityMs = System.currentTimeMillis();
        ConnEntry(Socket s, String ip) { this.sock = s; this.ip = ip; }
    }

    HostServer(Bridge b, int port) {
        this.bridge = b;
        this.port = port;
    }

    void start() throws Exception {
        srv = new ServerSocket();
        srv.setReuseAddress(true);
        srv.bind(new InetSocketAddress(port), 8);
        running = true;
        BLog.log("tcp_listen", "addr", "0.0.0.0:" + port, "reply", "error");
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket c = srv.accept();
                    if (!bridge.acceptsPeer(c, "control")) {
                        try { c.close(); } catch (Exception ignored) { }
                        continue;
                    }
                    String ip = c.getInetAddress().getHostAddress();
                    ConnEntry entry = new ConnEntry(c, ip);
                    boolean added = false;
                    try {
                        c.setTcpNoDelay(true);
                        try { c.setTrafficClass(0xB8); } catch (Exception ignored) { }   // DSCP EF: low-latency control
                        StallGuard.tune(c);
                        synchronized (conns) {
                            if (!running) { try { c.close(); } catch (Exception ignored) { } break; }
                            long nowMs = System.currentTimeMillis();
                            int sameIp = 0;
                            ConnEntry oldestSameIp = null;
                            for (ConnEntry e : conns) {
                                if (ip.equals(e.ip)) {
                                    sameIp++;
                                    if (oldestSameIp == null || (e.handled == 0 && oldestSameIp.handled > 0)
                                            || ((e.handled == 0) == (oldestSameIp.handled == 0) && e.lastActivityMs < oldestSameIp.lastActivityMs))
                                        oldestSameIp = e;
                                }
                            }
                            ConnEntry victim = pickEvictionVictim(conns, bridge::hasActiveStreamForPeer);
                            if (sameIp >= MAX_PER_IP && oldestSameIp != null) {
                                BLog.log("tcp_evict", "peer", oldestSameIp.ip, "why", "per_ip_cap", "handled", oldestSameIp.handled);
                                try { oldestSameIp.sock.close(); } catch (Exception ignored) { }
                                conns.remove(oldestSameIp);
                            } else if (conns.size() >= MAX_CONNS) {
                                if (victim != null && (victim.handled == 0 || nowMs - victim.lastActivityMs > 60_000L)) {
                                    BLog.log("tcp_evict", "peer", victim.ip, "why", victim.handled == 0 ? "idle_zero_req" : "idle_stale");
                                    try { victim.sock.close(); } catch (Exception ignored) { }
                                    conns.remove(victim);
                                } else {
                                    if (nowMs - lastRefuseLogMs >= 10_000L) {
                                        lastRefuseLogMs = nowMs;
                                        BLog.log("tcp_refused", "peer", ip, "why", "too many connections");
                                    }
                                    try { c.close(); } catch (Exception ignored) { }
                                    continue;
                                }
                            }
                            conns.add(entry);
                            added = true;
                        }
                        Thread h = new Thread(() -> client(entry), "hp-" + c.getPort());
                        h.start();
                    } catch (Throwable err) {
                        if (added) conns.remove(entry);
                        try { c.close(); } catch (Exception ignored) { }
                        if (err instanceof Error && !(err instanceof OutOfMemoryError)) throw (Error) err;
                        if (running) {
                            BLog.log("tcp_accept_error", "err", String.valueOf(err));
                            Otter.sleep(100);
                        }
                    }
                } catch (Exception e) {
                    if (running) {
                        BLog.log("tcp_accept_error", "err", String.valueOf(e));
                        Otter.sleep(100);      // out of file handles, say: don't spin
                    }
                }
            }
        }, "hp-accept");
        t.start();
    }

    /** Picks the oldest evictable control connection (zero-request first), skipping actively streaming peers inside the loop. */
    static ConnEntry pickEvictionVictim(java.util.Collection<ConnEntry> conns, java.util.function.Predicate<String> isStreaming) {
        ConnEntry victim = null;
        for (ConnEntry e : conns) {
            if (isStreaming != null && isStreaming.test(e.ip)) continue;
            if (victim == null || (e.handled == 0 && victim.handled > 0)
                    || ((e.handled == 0) == (victim.handled == 0) && e.lastActivityMs < victim.lastActivityMs))
                victim = e;
        }
        return victim;
    }

    void stop() {
        running = false;
        try { srv.close(); } catch (Exception ignored) { }
        synchronized (conns) {
            for (ConnEntry e : conns) try { e.sock.close(); } catch (Exception ignored) { }
        }
    }

    /** Closes matching TCP 8090 control sockets (e.g. when Wi-Fi drops so Creality Scan can reconnect cleanly). */
    int killPeer(java.util.function.Predicate<String> ipMatch, String why) {
        int n = 0;
        synchronized (conns) {
            for (ConnEntry e : new java.util.ArrayList<>(conns)) {
                if (!e.sock.isClosed() && ipMatch.test(e.ip)) {
                    BLog.log("tcp_kill", "peer", e.ip + ":" + e.sock.getPort(), "why", why);
                    try { e.sock.close(); } catch (Exception ignored) { }
                    n++;
                }
            }
        }
        return n;
    }

    /** Closes control sockets bound to one of the dead local interface IPs (e.g. same-subnet DHCP IP change). */
    int killLocalIp(java.util.Set<String> localIps, String why) {
        if (localIps == null || localIps.isEmpty()) return 0;
        int n = 0;
        synchronized (conns) {
            for (ConnEntry e : new java.util.ArrayList<>(conns)) {
                java.net.InetAddress la = e.sock.getLocalAddress();
                String lip = la != null ? la.getHostAddress() : null;
                if (lip != null && localIps.contains(lip)) {
                    BLog.log("tcp_kill", "peer", e.ip + ":" + e.sock.getPort(), "why", why);
                    try { e.sock.close(); } catch (Exception ignored) { }
                    n++;
                }
            }
        }
        return n;
    }

    boolean hasConn(String ip) {
        if (ip == null) return false;
        synchronized (conns) {
            for (ConnEntry e : conns) if (ip.equals(e.ip)) return true;
        }
        return false;
    }

    /** IP of the most recently active connected control peer, or null if no PC is connected on TCP 8090. */
    String activePeer() {
        synchronized (conns) {
            ConnEntry best = null;
            for (ConnEntry e : conns) {
                if (best == null || (e.handled > 0 && best.handled == 0)
                        || ((e.handled > 0) == (best.handled > 0) && e.lastActivityMs > best.lastActivityMs)) {
                    best = e;
                }
            }
            return best != null ? best.ip : null;
        }
    }

    private void client(ConnEntry entry) {
        Socket c = entry.sock;
        String tag = entry.ip + ":" + c.getPort();
        BLog.log("tcp_connect", "peer", tag);
        clients.incrementAndGet();
        Responder resp = new Responder(bridge);
        StallGuard guard = StallGuard.watch(c, "hp");
        long opened = System.currentTimeMillis();
        long firstValidDeadlineNs = System.nanoTime() + FIRST_FRAME_TIMEOUT_MS * 1_000_000L;
        int handled = 0;
        boolean failed = false;
        try {
            c.setSoTimeout(FIRST_FRAME_TIMEOUT_MS);   // reap silent idle sockets before first valid frame
            DataInputStream in = new DataInputStream(c.getInputStream());
            OutputStream out = c.getOutputStream();
            byte[] hdr = new byte[8];
            while (true) {
                if (handled == 0) {
                    long remMs = (firstValidDeadlineNs - System.nanoTime()) / 1_000_000L;
                    if (remMs <= 0) break;
                    c.setSoTimeout((int) Math.max(1, remMs));
                }
                try {
                    in.readFully(hdr);
                } catch (EOFException e) {
                    break;
                }
                int magic = Hp.u16(hdr, 0), half = Hp.u16(hdr, 2), op = Hp.u16(hdr, 4), reqId = Hp.u16(hdr, 6);
                if (magic != Hp.REQ_MAGIC) {
                    BLog.log("hp_bad_magic", "peer", tag, "hex", Hp.hex(hdr, 8));
                    break;
                }
                byte[] payload = new byte[half * 2];
                if (payload.length > 0) {
                    try {
                        c.setSoTimeout(10_000);   // prevent half-written frame from wedging a control slot
                        in.readFully(payload);
                    } catch (EOFException e) {
                        break;
                    } finally {
                        if (handled > 0) {
                            try { c.setSoTimeout(0); } catch (Exception ignored) { }
                        } else {
                            long remMs = (firstValidDeadlineNs - System.nanoTime()) / 1_000_000L;
                            try { c.setSoTimeout((int) Math.max(1, remMs)); } catch (Exception ignored) { }
                        }
                    }
                }
                byte[] frame = new byte[8 + payload.length];
                System.arraycopy(hdr, 0, frame, 0, 8);
                System.arraycopy(payload, 0, frame, 8, payload.length);
                long prop = payload.length >= 4 ? Hp.u32(payload, 0) & 0xFFFFFFFFL : -1;
                String[] note = new String[1];
                byte[] reply = resp.handle(op, reqId, payload, frame, prop, note);
                requests.incrementAndGet();
                long nowMs = System.currentTimeMillis();
                boolean validReply = reply != null && Hp.statusOf(reply) == 0;
                if (validReply) {
                    if (handled == 0) {
                        try { c.setSoTimeout(0); } catch (Exception ignored) { }   // authenticated by valid request: allow idle PC
                    }
                    handled++;
                    entry.handled = handled;
                    entry.lastActivityMs = nowMs;
                    lastRequestMs = nowMs;
                    lastPeer = c.getInetAddress().getHostAddress();
                }
                BLog.log("hp_req", "peer", tag, "opcode", op, "req_id", reqId,
                        "prop", prop >= 0 ? "0x" + Long.toHexString(prop) : null,
                        "plen", payload.length,
                        "payload", prop == Bridge.PROP_WIFI_SECURITY ? "(hidden)" : Hp.hex(payload, 64),
                        "answer", note[0]);
                // Refresh workMode / 0xFC3 ceilings before flushing 0x413 OK so an immediate RTSP PLAY never reads stale caps.
                if (op == Bridge.OP_SET_STRUCT_EXT && prop == Bridge.PROP_DEPTH_WORK_MODE && validReply)
                    bridge.onWorkModeSet(payload);
                if (reply != null) {
                    guard.write(out, reply, 0, reply.length);
                    out.flush();
                }
            }
        } catch (Exception e) {
            if (running) BLog.log("tcp_error", "peer", tag, "err", String.valueOf(e));
            failed = true;
        } finally {
            try { c.close(); } catch (Exception ignored) { }
            guard.release();
            conns.remove(entry);
            clients.decrementAndGet();
            BLog.log("tcp_close", "peer", tag);
            // The PC's long-lived control connection is gone (closed or errored) and it has no other
            // 8090 connection open: its RTSP/IMU sessions are orphans, so free the scanner nodes now.
            // Short probe connections (discovery checks, < 5 s / no requests) never trigger this.
            if (running && System.currentTimeMillis() - opened > 5000 && handled > 0 && !hasConn(entry.ip))
                bridge.dropPeer(x -> x.equals(entry.ip), failed ? "control connection error" : "control connection closed");
        }
    }

    /** Answers HostProtocol requests: bridge-owned props, camera controls, the rest relayed to the scanner's XU. */
    static final class Responder {
        private final Bridge b;
        private Map<Integer, byte[]> raw;

        Responder(Bridge b) {
            this.b = b;
            this.raw = b.rawBlobs();
        }

        byte[] handle(int op, int reqId, byte[] payload, byte[] frame, long prop, String[] note) {
            // Refresh raw blobs on each OP_INIT_READ_RAW so newly opened scanner / fps_mode changes take effect immediately
            if (op == Hp.OP_INIT_READ_RAW) raw = b.rawBlobs();
            byte[] blob = prop >= 0 && prop <= Integer.MAX_VALUE ? raw.get((int) prop) : null;
            if (op == Hp.OP_INIT_READ_RAW && blob != null) {
                note[0] = "raw-init";
                byte[] d = new byte[4];
                Hp.putU32(d, 0, blob.length);
                return Hp.reply(op, reqId, d, 0);
            }
            if (op == Hp.OP_READ_RAW && blob != null) {
                if (payload.length < 12) {
                    note[0] = "raw-read-truncated";
                    return Hp.error(op, reqId, 2);
                }
                long off = Hp.u32(payload, 4) & 0xFFFFFFFFL, size = Hp.u32(payload, 8) & 0xFFFFFFFFL;
                int a = (int) Math.min(off, blob.length), e = (int) Math.min(off + size, blob.length);
                byte[] d = new byte[Math.max(0, e - a)];
                System.arraycopy(blob, a, d, 0, d.length);
                note[0] = "raw-read " + off + "+" + size;
                return Hp.reply(op, reqId, d, 0);
            }
            if (op == Hp.OP_FINISH_READ_RAW && blob != null) {
                note[0] = "raw-finish";
                return Hp.reply(op, reqId);
            }
            if (b.isLineScan(op, prop)) {            // IR frame light type (0xC5/0xC6)
                note[0] = "line-scan";
                return b.lineScan(op, reqId, prop, payload, frame);
            }
            byte[] r = b.bridgeProps(op, reqId, prop, payload);
            if (r == null) r = b.controls.handle(op, reqId, prop, payload);
            if (r != null) {
                note[0] = "local status=" + Hp.statusOf(r) + " len=" + r.length;
                return r;
            }
            try {
                r = b.forward(frame, op);
            } catch (Exception e) {
                BLog.log("forward_error", "opcode", op, "prop", "0x" + Long.toHexString(Math.max(prop, 0)), "err", String.valueOf(e));
                r = null;
            }
            if (r != null) {
                note[0] = "forwarded status=" + Hp.statusOf(r) + " len=" + r.length;
                return r;
            }
            note[0] = "forward-failed";
            return Hp.error(op, reqId, 1);
        }
    }
}
