package com.crroar.bridge;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Debug link test on TCP 8999: on connect, sends zeros as fast as possible for up to 10 s from the
 * app's own socket path (same as RTSP: 4 MB SO_SNDBUF, 60 KB writes), then closes. Used to measure
 * phone->PC throughput on the LAN vs the Wi-Fi Direct group without the scanner.
 */
final class LinkTest {
    static final int PORT = 8999;
    private static final int MAX_CLIENTS = 2;
    private final Bridge bridge;
    private ServerSocket srv;
    private volatile boolean running;
    private final Set<Socket> active = Collections.synchronizedSet(new HashSet<>());

    private volatile long lastErrLogMs;

    LinkTest(Bridge bridge) {
        this.bridge = bridge;
    }

    synchronized void start() {
        if (!BuildConfig.DEBUG || running) return;
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT), 2);
            srv = ss;
        } catch (Exception e) {
            if (ss != null) try { ss.close(); } catch (Exception ignored) { }
            BLog.log("linktest_error", "err", String.valueOf(e));
            return;
        }
        running = true;
        final ServerSocket bound = ss;
        new Thread(() -> {
            while (running) {
                try {
                    Socket c = bound.accept();
                    if (!bridge.acceptsPeer(c, "linktest")) {
                        try { c.close(); } catch (Exception ignored) { }
                        continue;
                    }
                    synchronized (active) {
                        if (!running || active.size() >= MAX_CLIENTS) {
                            try { c.close(); } catch (Exception ignored) { }
                            continue;
                        }
                        active.add(c);
                    }
                    try {
                        new Thread(() -> blast(c), "linktest").start();
                    } catch (Throwable t) {
                        active.remove(c);
                        try { c.close(); } catch (Exception ignored) { }
                        if (running) {
                            BLog.log("linktest_error", "err", String.valueOf(t));
                            Otter.sleep(100);
                        }
                    }
                } catch (Exception e) {
                    if (running) {
                        long now = System.currentTimeMillis();
                        if (now - lastErrLogMs >= 5_000L) {
                            lastErrLogMs = now;
                            BLog.log("linktest_error", "err", String.valueOf(e));
                        }
                        Otter.sleep(100);
                    }
                }
            }
        }, "linktest-accept").start();
    }

    private void blast(Socket c) {
        String peer = c.getInetAddress().getHostAddress();
        long n = 0, t0 = System.nanoTime();
        StallGuard guard = StallGuard.watch(c, "linktest");
        try {
            c.setTcpNoDelay(true);
            c.setSendBufferSize(4 * 1024 * 1024);
            StallGuard.tune(c);
            OutputStream out = c.getOutputStream();
            byte[] buf = new byte[60016];
            while (running && System.nanoTime() - t0 < 10_000_000_000L) {
                guard.write(out, buf, 0, buf.length);
                n += buf.length;
            }
        } catch (Exception ignored) {
        } finally {
            guard.release();
            active.remove(c);
            double dt = Math.max(1e-6, (System.nanoTime() - t0) / 1e9);
            BLog.log("linktest", "peer", peer, "local", c.getLocalAddress().getHostAddress(), "bytes", n,
                    "mbps", Math.round(n * 8 / dt / 1e5) / 10.0);
            try { c.close(); } catch (Exception ignored) { }
        }
    }

    synchronized void stop() {
        running = false;
        ServerSocket ss = srv;
        srv = null;
        try { if (ss != null) ss.close(); } catch (Exception ignored) { }
        synchronized (active) {
            for (Socket s : active) try { s.close(); } catch (Exception ignored) { }
            active.clear();
        }
    }
}
