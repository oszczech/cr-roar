package com.crroar.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One RTSP server per port, RTP interleaved over TCP.
 * Delegates interleaved RTP packetizing/async sending to {@link RtpTxPipe} and per-session camera
 * capture/encoding loops to {@link RtspStreamRunner}.
 */
final class RtspServer {
    static final int RTP_CHUNK = RtpTxPipe.RTP_CHUNK;
    static final int[] RLE_PROBE = RtspStreamRunner.RLE_PROBE;
    private static final byte[] CRLF2 = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern RE_CONTENT_LENGTH = Pattern.compile("(?im)^content-length:\\s*(\\d+)");
    private static final Pattern RE_INTERLEAVED = Pattern.compile("interleaved=(\\d+)-(\\d+)");
    private static final Pattern RE_CSEQ = Pattern.compile("^\\d{1,10}$");
    /** Limits on what a peer can make us buffer or run (anyone on the LAN / Wi-Fi Direct group can connect). */
    private static final int MAX_SESSIONS = 8, MAX_HEADER = 16 * 1024, MAX_BODY = 64 * 1024;

    /** Cumulative per-port counters for the dashboard (Dash samples them once a second). */
    static final class StreamStat {
        final AtomicLong skipped = new AtomicLong();
        final AtomicLong sentFrames = new AtomicLong(),
                sentBytes = new AtomicLong(),
                captured = new AtomicLong(),
                drops = new AtomicLong();
        final AtomicInteger active = new AtomicInteger(); // streaming sessions on this port
        volatile int k = 1;           // IR decimation in force
        volatile int fps;             // requested fps
        volatile String peer, profile;
    }

    final StreamStat stat = new StreamStat();

    final Bridge bridge;
    final int port;             // the node it serves comes from the scanner's model per session (Bridge.roleForPort)
    private ServerSocket srv;
    private volatile boolean running;
    private final Set<Session> sessions = Collections.synchronizedSet(new HashSet<>());
    private volatile long lastRefuseLogMs;
    private static final Random RND = new Random();

    RtspServer(Bridge b, int port) {
        this.bridge = b;
        this.port = port;
    }

    boolean isRunning() { return running; }

    void start() throws Exception {
        ServerSocket bound = new ServerSocket();
        try {
            bound.setReuseAddress(true);
            bound.bind(new InetSocketAddress(port), 4);
        } catch (Exception e) {
            try { bound.close(); } catch (Exception ignored) { }
            throw e;
        }
        srv = bound;
        running = true;
        Bridge.Role r = bridge.roleForPort(port);
        BLog.log("rtsp_listen", "port", port, "node", r != null ? r.name : null, "vc", r != null ? (Object) r.vc : null);
        try {
            new Thread(() -> {
            while (running) {
                try {
                    Socket c = srv.accept();
                    if (!bridge.acceptsPeer(c, "rtsp " + port)) {
                        try { c.close(); } catch (Exception ignored) { }
                        continue;
                    }
                    synchronized (sessions) {
                        String newIp = c.getInetAddress().getHostAddress();
                        String ctrlIp = bridge.activeControlPeer();
                        int sameIp = 0;
                        Session oldestSameIp = null;
                        for (Session existing : sessions) {
                            if (newIp.equals(existing.ip)) {
                                sameIp++;
                                if (!existing.nodeAcquired && (oldestSameIp == null || existing.lastActivityMs < oldestSameIp.lastActivityMs))
                                    oldestSameIp = existing;
                            }
                        }
                        if (sameIp >= 3 && oldestSameIp != null) {
                            BLog.log("rtsp_evict_same_ip", "port", port, "peer", oldestSameIp.peer);
                            oldestSameIp.kill();
                            sessions.remove(oldestSameIp);
                        } else if (sessions.size() >= MAX_SESSIONS) {
                            Session victim = null;
                            // Prefer evicting non-streaming sessions from non-control IPs, then any non-node-holding session.
                            for (Session existing : sessions) {
                                boolean isCtrl = ctrlIp != null && ctrlIp.equals(existing.ip);
                                if (existing.nodeAcquired) continue;
                                if (isCtrl && !newIp.equals(ctrlIp)) continue;
                                if (victim == null
                                        || (victim.streaming && !existing.streaming)
                                        || (victim.streaming == existing.streaming && existing.lastActivityMs < victim.lastActivityMs)) {
                                    victim = existing;
                                }
                            }
                            if (victim != null) {
                                BLog.log("rtsp_evict_idle", "port", port, "peer", victim.peer);
                                victim.kill();
                                sessions.remove(victim);
                            } else {
                                long nowMs = System.currentTimeMillis();
                                if (nowMs - lastRefuseLogMs >= 10_000L) {
                                    lastRefuseLogMs = nowMs;
                                    BLog.log("rtsp_refused", "port", port, "peer", newIp, "why", "too many sessions");
                                }
                                try { c.close(); } catch (Exception ignored) { }
                                continue;
                            }
                        }
                    }
                    Session s = null;
                    try {
                        c.setTcpNoDelay(true);
                        c.setSoTimeout(60_000);   // idle handshake timeout; kept on during streaming (caught in run())
                        // Right-size TCP send buffers (Linux doubles SO_SNDBUF) to avoid 400-700 ms bufferbloat:
                        // Color 256 KB (~512 KB kernel = ~1-2 frames); IR 1 MB (~2 MB kernel = ~100-150 ms max).
                        c.setSendBufferSize(bridge.isColorPort(port) ? 256 * 1024 : 1024 * 1024);
                        try { c.setTrafficClass(0x88); } catch (Exception ignored) { }   // DSCP AF41 -> WMM AC_VI (Video)
                        StallGuard.tune(c);
                        s = new Session(c);
                        synchronized (sessions) {
                            if (!running) {
                                s.guard.release();
                                try { c.close(); } catch (Exception ignored) { }
                                break;
                            }
                            sessions.add(s);
                        }
                        new Thread(s::run, "rtsp-" + port + "-" + c.getPort()).start();
                    } catch (Throwable t) {
                        if (s != null) {
                            sessions.remove(s);
                            s.guard.release();
                        }
                        try { c.close(); } catch (Exception ignored) { }
                        if (t instanceof Error && !(t instanceof OutOfMemoryError)) throw (Error) t;
                        if (running) {
                            BLog.log("rtsp_accept_error", "port", port, "err", String.valueOf(t));
                            Otter.sleep(100);
                        }
                    }
                } catch (Exception e) {
                    if (running) {
                        BLog.log("rtsp_accept_error", "port", port, "err", String.valueOf(e));
                        Otter.sleep(100);      // out of file handles, say: don't spin
                    }
                }
            }
        }, "rtsp-accept-" + port).start();
        } catch (Throwable t) {
            running = false;
            try { bound.close(); } catch (Exception ignored) { }
            throw t;
        }
    }

    void stop() {
        running = false;
        try { srv.close(); } catch (Exception ignored) { }
        synchronized (sessions) {
            for (Session s : sessions) s.kill();
        }
    }

    /** Closes every session from this IP (its PC control connection dropped / it left the group). */
    int killPeer(java.util.function.Predicate<String> ipMatch, String why) {
        int n = 0;
        synchronized (sessions) {
            for (Session s : sessions) {
                if (!s.conn.isClosed() && ipMatch.test(s.ip)) {
                    BLog.log("rtsp_kill", "port", port, "peer", s.peer, "why", why);
                    s.kill();
                    n++;
                }
            }
        }
        return n;
    }

    /** Closes every session bound to one of the dead local interface IPs (e.g. same-subnet DHCP lease change). */
    int killLocalIp(java.util.Set<String> localIps, String why) {
        if (localIps == null || localIps.isEmpty()) return 0;
        int n = 0;
        synchronized (sessions) {
            for (Session s : sessions) {
                java.net.InetAddress la = s.conn.getLocalAddress();
                String lip = la != null ? la.getHostAddress() : null;
                if (lip != null && localIps.contains(lip)) {
                    BLog.log("rtsp_kill", "port", port, "peer", s.peer, "why", why);
                    s.kill();
                    n++;
                }
            }
        }
        return n;
    }

    void stopAllStreams() {
        synchronized (sessions) {
            for (Session s : sessions) {
                s.streaming = false;
                Thread st = s.streamThread;
                if (st != null) st.interrupt();
            }
        }
    }

    String statusLine() {
        int n = 0, st = 0;
        StringBuilder sb = new StringBuilder();
        synchronized (sessions) {
            for (Session s : sessions) {
                n++;
                if (s.streaming) {
                    st++;
                    sb.append(' ').append(s.statusText);
                }
            }
        }
        return n + " session(s), " + st + " streaming" + sb;
    }

    /** Extracts OBStreamType from an RTSP path such as "/ir_l/1920_1200_30_rle", or 0 if unrecognized. */
    static int pathStreamType(String path) {
        if (path == null) return 0;
        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        for (String p : clean.replaceAll("^/+|/+$", "").split("/")) {
            if (!p.isEmpty() && !p.startsWith("track")) return Bridge.typeOf(p);
        }
        return 0;
    }

    /**
     * '/<type>/<w>_<h>_<fps>_<suffix>' -> {stream type, profile[, synthesized fourcc]}.
     * An IR suffix Bridge.IR_ENCODERS can make from GREY (RLE, MJPG) and the model doesn't advertise natively
     * returns the GREY profile plus that fourcc; the session then captures Y8 and encodes.
     */
    static Object[] parseSession(String path, UsbDesc.Vs vs, ScannerModel model) {
        if (path == null) path = "";
        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        List<String> parts = new ArrayList<>();
        for (String p : clean.replaceAll("^/+|/+$", "").split("/")) if (!p.isEmpty() && !p.startsWith("track")) parts.add(p);
        int stype = parts.isEmpty() ? 0 : Bridge.typeOf(parts.get(0));
        try {
            String[] f = parts.get(parts.size() - 1).split("_");
            int w = Integer.parseInt(f[0]), h = Integer.parseInt(f[1]), fps = Integer.parseInt(f[2]);
            String suffix = String.join("_", Arrays.copyOfRange(f, 3, f.length)).toLowerCase(Locale.US);
            String fourcc = model.suffixToV4l2(suffix);
            if (fourcc != null) {
                // IR in a format the model doesn't advertise natively (e.g. the Raptor's MJPG): synthesize it from Y8
                // even when the scanner also exposes a native mode of that format.
                boolean synth = Bridge.isIr(stype) && Bridge.IR_ENCODERS.contains(fourcc);
                boolean native_ = !synth || model.advertise("ir").contains(fourcc);
                if (native_) for (UsbDesc.Profile p : vs.profiles) {
                    if (model.fmt(p.fourcc) != null && p.fourcc.equals(fourcc) && p.width == w && p.height == h && p.fps == fps)
                        return new Object[]{stype, p};
                }
                if (synth) {
                    for (UsbDesc.Profile p : vs.profiles) {
                        if (p.fourcc.equals("GREY") && p.width == w && p.height == h && p.fps == fps)
                            return new Object[]{stype, p, fourcc};
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        String want = stype == Bridge.ST_COLOR ? "MJPG" : "GREY";
        UsbDesc.Profile pick = null;
        for (UsbDesc.Profile p : vs.profiles) if (p.fourcc.equals(want)) { pick = p; break; }
        if (pick == null) for (UsbDesc.Profile p : vs.profiles) if (model.fmt(p.fourcc) != null) { pick = p; break; }
        if (pick == null) return null;
        BLog.log("rtsp_profile_fallback", "path", path, "using", pick.fourcc + pick.width + "x" + pick.height + "@" + pick.fps);
        return new Object[]{stype, pick};
    }

    // ---------------------------------------------------------------------------------------------
    final class Session {
        final Socket conn;
        final String peer, ip;
        final StallGuard guard;
        final String sessionId = String.format("%08X", RND.nextInt());
        final int ssrc = RND.nextInt();
        volatile int seq = RND.nextInt(65536);
        volatile int rtpCh = 0;
        volatile long lastActivityMs = System.currentTimeMillis();
        Object[] profile;
        Bridge.Role role;        // node this session streams from, fixed at DESCRIBE/SETUP
        ScannerModel model;
        boolean irJpeg;          // ir_jpeg_over_y8: Y8 captured, JPEG sent, SDP says OB_FMT_MJPEG
        String synth;            // e.g. "RLE ": Y8 captured, encoded by RleCodec, SDP says OB_FMT_RLE
        int jpegQuality = 95;
        boolean jpegQualityPinned;
        volatile boolean streaming;
        volatile boolean nodeAcquired;
        volatile String statusText = "";
        private volatile Thread streamThread;
        private OutputStream out;
        private final Object sendLock = new Object();

        Session(Socket c) {
            conn = c;
            ip = c.getInetAddress().getHostAddress();
            peer = ip + ":" + c.getPort();
            guard = StallGuard.watch(c, "rtsp " + port);
        }

        int port() { return port; }

        int nextSeq() {
            int s = seq;
            seq = (seq + 1) & 0xFFFF;
            return s;
        }

        void kill() {
            streaming = false;
            Thread st = streamThread;
            if (st != null) st.interrupt();
            try { conn.close(); } catch (Exception ignored) { }
        }

        void send(byte[] b, int off, int len) throws IOException {
            synchronized (sendLock) {
                guard.write(out, b, off, len);
            }
        }

        void reply(String cseq, int code, String reason, Map<String, String> headers, byte[] body) throws IOException {
            SimpleDateFormat df = new SimpleDateFormat("EEE, MMM dd yyyy HH:mm:ss 'GMT'", Locale.US);
            df.setTimeZone(TimeZone.getTimeZone("GMT"));
            StringBuilder h = new StringBuilder();
            h.append("RTSP/1.0 ").append(code).append(' ').append(reason).append("\r\n");
            h.append("CSeq: ").append(cseq).append("\r\n");
            h.append("Date: ").append(df.format(new Date())).append("\r\n");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            if (body != null && body.length > 0) h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("\r\n");
            byte[] hb = h.toString().getBytes(StandardCharsets.UTF_8);
            byte[] all = body == null ? hb : Arrays.copyOf(hb, hb.length + body.length);
            if (body != null) System.arraycopy(body, 0, all, hb.length, body.length);
            send(all, 0, all.length);
        }

        void run() {
            BLog.log("rtsp_connect", "port", port, "peer", peer);
            int have = 0;
            try {
                // fixed size: one interleaved packet (<= 4 + 65535) or one request (<= MAX_HEADER + 4 + MAX_BODY) fits
                byte[] buf = new byte[4 + 65535 + MAX_HEADER + MAX_BODY];
                out = conn.getOutputStream();
                InputStream in = conn.getInputStream();
                while (true) {
                    if (have == buf.length) throw new IOException("request too large");
                    int n;
                    try {
                        n = in.read(buf, have, buf.length - have);
                    } catch (java.net.SocketTimeoutException ste) {
                        if (streaming) continue;
                        break;
                    }
                    if (n < 0) break;
                    have += n;
                    while (have > 0) {
                        if (buf[0] == '$') {                // interleaved RTCP from client
                            if (have < 4) break;
                            int len = (buf[2] & 0xFF) << 8 | (buf[3] & 0xFF);
                            if (have < 4 + len) break;
                            System.arraycopy(buf, 4 + len, buf, 0, have - 4 - len);
                            have -= 4 + len;
                            continue;
                        }
                        int end = indexOf(buf, Math.min(have, MAX_HEADER + 4), CRLF2);
                        if (end < 0) {
                            if (have > MAX_HEADER) throw new IOException("request header too large");
                            break;
                        }
                        String head = new String(buf, 0, end, StandardCharsets.UTF_8);
                        Matcher m = RE_CONTENT_LENGTH.matcher(head);
                        String cl = m.find() ? m.group(1) : "0";
                        int clen = cl.length() <= 6 ? Integer.parseInt(cl) : Integer.MAX_VALUE;
                        if (clen > MAX_BODY) throw new IOException("request body too large: " + cl);
                        if (have < end + 4 + clen) break;
                        int consumed = end + 4 + clen;
                        System.arraycopy(buf, consumed, buf, 0, have - consumed);
                        have -= consumed;
                        handle(head);
                    }
                }
            } catch (Exception | OutOfMemoryError e) {
                if (running) BLog.log("rtsp_error", "port", port, "err", String.valueOf(e));
            } finally {
                streaming = false;
                Thread st = streamThread;
                if (st != null) st.interrupt();
                try { conn.close(); } catch (Exception ignored) { }
                guard.release();
                sessions.remove(this);
                BLog.log("rtsp_close", "port", port, "peer", peer);
                SessionStats.cur.rtspCloses.incrementAndGet();
            }
        }

        private int indexOf(byte[] b, int len, byte[] pat) {
            outer:
            for (int i = 0; i + pat.length <= len; i++) {
                for (int j = 0; j < pat.length; j++) if (b[i + j] != pat[j]) continue outer;
                return i;
            }
            return -1;
        }

        void handle(String head) throws IOException {
            lastActivityMs = System.currentTimeMillis();
            String[] lines = head.split("\r\n");
            if (lines.length == 0 || lines[0].trim().isEmpty()) {
                reply("0", 400, "Bad Request", null, null);
                return;
            }
            String[] first = lines[0].trim().split("\\s+");
            if (first.length == 0 || first[0].isEmpty()) {
                reply("0", 400, "Bad Request", null, null);
                return;
            }
            String method = first[0], url = first.length > 1 ? first[1] : "";
            Map<String, String> hdrs = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) hdrs.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US), lines[i].substring(c + 1).trim());
            }
            String rawCseq = hdrs.get("cseq");
            String cseq = rawCseq != null && RE_CSEQ.matcher(rawCseq).matches() ? rawCseq : "0";
            if (url.indexOf('\r') >= 0 || url.indexOf('\n') >= 0) {
                reply(cseq, 400, "Bad Request", null, null);
                return;
            }
            BLog.log("rtsp_req", "port", port, "method", method, "url", url, "transport", hdrs.get("transport"));
            String path = url.replaceFirst("^rtsp://[^/]+", "");
            Map<String, String> h = new LinkedHashMap<>();
            switch (method) {
                case "OPTIONS":
                    h.put("Public", "OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER");
                    reply(cseq, 200, "OK", h, null);
                    break;
                case "DESCRIBE": {
                    if (profile == null) profile = resolve(path);
                    if (profile == null) { reply(cseq, 404, "Stream Not Found", null, null); break; }
                    int stype = (Integer) profile[0];
                    UsbDesc.Profile p = (UsbDesc.Profile) profile[1];
                    String ip = conn.getLocalAddress().getHostAddress();
                    int pt = 96 + stype;
                    String name = path.replaceAll("^/+|/+$", "");
                    String sdp = "v=0\r\no=- " + (System.currentTimeMillis() * 1000) + " 1 IN IP4 " + ip + "\r\n"
                            + "s=Session streamed by \"OnDemandRTSPServer\"\r\ni=" + name + "\r\n"
                            + "t=0 0\r\na=tool:CR-ROAR\r\na=type:broadcast\r\na=control:*\r\n"
                            + "a=range:npt=0-\r\na=x-qt-text-nam:Session streamed by \"OnDemandRTSPServer\"\r\n"
                            + "a=x-qt-text-inf:" + name + "\r\n"
                            + "m=VIDEO 0 RTP/AVP " + pt + "\r\nc=IN IP4 0.0.0.0\r\nb=AS:500000\r\n"
                            + "a=rtpmap:" + pt + " " + (synth != null ? model.rtpName(synth) : irJpeg ? "OB_FMT_MJPEG" : model.rtpName(p.fourcc)) + "/90000\r\n"
                            + "a=fmtp:" + pt + " width=" + p.width + ";height=" + p.height + ";fps=" + p.fps + "\r\n"
                            + "a=control:track1\r\n";
                    h.put("Content-Base", url.replaceAll("/+$", "") + "/");
                    h.put("Content-Type", "application/sdp");
                    reply(cseq, 200, "OK", h, sdp.getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "SETUP": {
                    if (streaming) {
                        reply(cseq, 455, "Method Not Valid in This State", null, null);
                        break;
                    }
                    String t = hdrs.containsKey("transport") ? hdrs.get("transport") : "";
                    if (!t.toUpperCase(Locale.US).contains("TCP")) {
                        reply(cseq, 461, "Unsupported Transport", null, null);
                        return;
                    }
                    Matcher m = RE_INTERLEAVED.matcher(t);
                    int ch2 = 1;
                    if (m.find()) {
                        try {
                            int c1 = Integer.parseInt(m.group(1)), c2 = Integer.parseInt(m.group(2));
                            if (c1 < 0 || c1 > 255 || c2 < 0 || c2 > 255) {
                                reply(cseq, 400, "Bad Request", null, null);
                                return;
                            }
                            rtpCh = c1;
                            ch2 = c2;
                        } catch (NumberFormatException e) {
                            reply(cseq, 400, "Bad Request", null, null);
                            return;
                        }
                    } else rtpCh = 0;
                    if (profile == null) profile = resolve(path);
                    if (profile == null || role == null) {
                        reply(cseq, 404, "Stream Not Found", null, null);
                        break;
                    }
                    h.put("Transport", "RTP/AVP/TCP;unicast;destination=" + conn.getInetAddress().getHostAddress() + ";"
                            + "source=" + conn.getLocalAddress().getHostAddress() + ";interleaved=" + rtpCh + "-" + ch2);
                    h.put("Session", sessionId + ";timeout=65");
                    reply(cseq, 200, "OK", h, null);
                    break;
                }
                case "PLAY":
                    if (!streaming) {
                        // PLAY right after TEARDOWN: let the old loop exit before mutating session fields or starting a new one.
                        Thread old = streamThread;
                        if (old != null && old.isAlive()) {
                            try { old.join(1500); } catch (InterruptedException ignored) { }
                            if (old.isAlive()) {
                                BLog.log("rtsp_play_busy", "port", port, "peer", peer);
                                reply(cseq, 503, "Service Unavailable", null, null);
                                break;
                            }
                        }
                        if (profile == null) profile = resolve(path);
                        if (profile == null || role == null || model == null) {
                            reply(cseq, 404, "Stream Not Found", null, null);
                            break;
                        }
                        final RtspStreamRunner runner = new RtspStreamRunner(
                                RtspServer.this, this, profile, role, model, irJpeg, synth, jpegQuality, jpegQualityPinned);
                        h.put("Range", "npt=0.000-");
                        h.put("Session", sessionId);
                        h.put("RTP-Info", "url=" + url.replaceAll("/+$", "") + "/track1;seq=" + seq + ";rtptime=0");
                        reply(cseq, 200, "OK", h, null);
                        synchronized (sessions) {
                            if (!running || conn.isClosed()) {
                                BLog.log("rtsp_play_closed", "port", port, "peer", peer);
                                break;
                            }
                            streaming = true;
                            streamThread = new Thread(runner::run, "stream-" + port);
                            streamThread.setPriority(Thread.MAX_PRIORITY - 1);
                            streamThread.start();
                        }
                    } else {
                        if (profile == null || role == null) {
                            reply(cseq, 404, "Stream Not Found", null, null);
                            break;
                        }
                        h.put("Range", "npt=0.000-");
                        h.put("Session", sessionId);
                        h.put("RTP-Info", "url=" + url.replaceAll("/+$", "") + "/track1;seq=" + seq + ";rtptime=0");
                        reply(cseq, 200, "OK", h, null);
                    }
                    break;
                case "TEARDOWN":
                    streaming = false;
                    Thread st = streamThread;
                    if (st != null) st.interrupt();
                    profile = null;
                    role = null;
                    irJpeg = false;
                    synth = null;
                    h.put("Session", sessionId);
                    reply(cseq, 200, "OK", h, null);
                    break;
                case "GET_PARAMETER":
                case "SET_PARAMETER":
                case "PAUSE":
                    h.put("Session", sessionId);
                    reply(cseq, 200, "OK", h, null);
                    break;
                default:
                    reply(cseq, 405, "Method Not Allowed", null, null);
            }
        }

        private Object[] resolve(String path) {
            int reqType = pathStreamType(path);
            if (reqType == 0) {
                BLog.log("rtsp_no_node", "port", port, "path", path, "why", "unknown stream type");
                return null;
            }
            role = bridge.roleForStream(port, reqType);
            model = bridge.model;
            UsbDesc.Vs vs = role != null ? bridge.vsFor(role.name) : null;
            if (vs == null) {
                BLog.log("rtsp_no_node", "port", port, "path", path,
                        "why", role == null ? "no stream role on this port for " + model.summary() : "scanner not attached");
                return null;
            }
            Object[] pr = parseSession(path, vs, model);
            synth = pr != null && pr.length > 2 ? (String) pr[2] : null;
            if ("MJPG".equals(synth)) {                       // the Raptor's ir_l/ir_r *_mjpg: JPEG from Y8
                irJpeg = true;
                UsbDesc.Profile up = (UsbDesc.Profile) pr[1];
                org.json.JSONObject m = bridge.streamMap();
                jpegQualityPinned = m.has("ir_jpeg_quality");
                jpegQuality = m.optInt("ir_jpeg_quality", model.irJpegQualityFor(up.width, up.height));
            } else if (pr != null && synth == null && Bridge.isIr((Integer) pr[0]) && ((UsbDesc.Profile) pr[1]).fourcc.equals("GREY")) {
                org.json.JSONObject m = bridge.streamMap();      // re-read at each session start
                // "?jpeg=1" in the URL is a test hook; the app never sends it
                irJpeg = m.optBoolean("ir_jpeg_over_y8", false) || path.contains("jpeg=1");
                jpegQualityPinned = m.has("ir_jpeg_quality");
                jpegQuality = m.optInt("ir_jpeg_quality", 95);
            }
            return pr;
        }
    }
}
