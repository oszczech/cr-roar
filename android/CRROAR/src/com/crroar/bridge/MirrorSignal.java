package com.crroar.bridge;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;

/**
 * TCP 57308 signaling client for Creality Scan's Unity WebRTC ("OrbbecRTC") mirror protocol.
 * Length-prefixed JSON framing, inbound rate limiting, remote ICE candidate replay buffer,
 * mDNS host-candidate substitution, and unanswered-offer watchdog escalation.
 */
final class MirrorSignal implements Runnable {
    static final int SIGNAL_PORT = 57308;
    static final String CONN_ID = "OrbbecRTC";
    static final int MAX_FRAME_BYTES = 65536;
    static final int MAX_TYPE_LEN = 32;
    static final int MAX_CAND_LEN = 1024;
    static final int MAX_MID_LEN = 64;
    static final int MAX_FRAMES_PER_SEC = 250;
    static final int MAX_CONTROL_FRAMES_PER_SEC = 10;
    static final int MAX_OFFERS_PER_SEC = 20;
    static final int MAX_CANDS_PER_SEC = 200;
    static final int MAX_REMOTE_CANDS = 128;
    private static final Pattern MDNS = Pattern.compile("[0-9a-fA-F-]{8,}\\.local");

    interface Listener {
        boolean isCurrent(MirrorSignal sig);
        boolean isRpcReady();
        void onStatus(MirrorSignal sig, String title, String sub);
        default void onError(MirrorSignal sig, String msg) { onStatus(sig, "Creality Scan reported an error", msg); }
        void onConnected(MirrorSignal sig, Runnable handshakeTimeout);
        void onCancelHandshakeTimeout(Runnable handshakeTimeout);
        void onOfferSeen(MirrorSignal sig, String hostPort);
        void onOffer(MirrorSignal sig, String sdp, long offerSeq);
        void onOfferWatchdogResetPc(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs);
        void onOfferWatchdogRecreateWebView(MirrorSignal sig, String sdp, long offerSeq, long elapsedMs);
        void onOfferWatchdogAbort(MirrorSignal sig, long elapsedMs);
        void onCandidate(MirrorSignal sig, String cand, String mid, int idx);
        void onEnded(MirrorSignal sig, boolean everConnected, boolean pcClosed, boolean permDenied,
                     boolean wifiDropped, boolean closed, boolean aborted, String endTitle, String endSub);
    }

    final String host;
    final int port;
    final int gen;
    private final Listener listener;
    private final Object sockLock = new Object();
    private final Object offerLock = new Object();
    private volatile Socket sock;
    private volatile OutputStream out;
    private volatile String localIp;
    private volatile boolean closed, aborted, pcClosed, wifiDropped, offerReceived;
    private String lastOffer;
    private boolean answered;
    private long offerSeq;
    private int unansweredOffers;
    private long firstUnansweredMs;
    private boolean offerResetTried;
    private boolean webViewRecreated;
    private final List<String[]> remoteCands = new ArrayList<>();
    private long frameRateWinMs = Long.MIN_VALUE, ctrlRateWinMs = Long.MIN_VALUE;
    private long offerRateWinMs = Long.MIN_VALUE, candRateWinMs = Long.MIN_VALUE;
    private int frameRateCount, ctrlRateCount, offerRateCount, candRateCount;

    MirrorSignal(String host, int port, int gen, Listener listener) {
        this.host = host;
        this.port = port;
        this.gen = gen;
        this.listener = listener;
    }

    private static long monoMs() { return System.nanoTime() / 1_000_000L; }

    /** Abrupt teardown (Wi-Fi lost or WebRTC failed): closes socket immediately off sigTxExec so blocked writes unblock. */
    void abort(boolean dueToWifi) {
        aborted = true;
        if (dueToWifi) wifiDropped = true;
        Thread t = new Thread(() -> {
            Socket s;
            synchronized (sockLock) { s = sock; }
            try { if (s != null) s.close(); } catch (Exception ignored) { }
        }, "mirror-sig-abort");
        t.setDaemon(true);
        t.start();
    }

    void close(ExecutorService sigTxExec) {
        closed = true;
        if (wifiDropped) {
            abort(true);
            return;
        }
        sigTxExec.execute(() -> {
            try {
                if (!wifiDropped)
                    send(new JSONObject().put("type", "disconnect").put("connectionId", CONN_ID).toString());
            } catch (Exception ignored) {
            }
            Socket s;
            synchronized (sockLock) { s = sock; }
            try { if (s != null) s.close(); } catch (Exception ignored) { }
        });
        // Guard against a wedged write blocking sigTxExec: force-close the socket if still open after 500 ms.
        Thread fallback = new Thread(() -> {
            Otter.sleep(500);
            Socket s;
            synchronized (sockLock) { s = sock; }
            try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) { }
        }, "mirror-sig-close-guard");
        fallback.setDaemon(true);
        fallback.start();
    }

    synchronized void send(String json) throws Exception {
        OutputStream o = out;
        if (o == null) return;
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        byte[] f = new byte[4 + b.length];
        Hp.putU32(f, 0, b.length);                     // int32 little-endian length
        System.arraycopy(b, 0, f, 4, b.length);
        o.write(f);
        o.flush();
        BLog.log("mirror_sig_out", "len", b.length, "msg", json.length() > 200 ? json.substring(0, 200) : json);
    }

    static int parsePort(String hostPort) {
        if (hostPort == null) return SIGNAL_PORT;
        String hh = hostPort.trim();
        int c = hh.lastIndexOf(':');
        if (c > 0 && hh.indexOf(':') == c) {
            try {
                int p = Integer.parseInt(hh.substring(c + 1));
                if (p >= 1 && p <= 65535) return p;
            } catch (NumberFormatException ignored) { }
        }
        return SIGNAL_PORT;
    }

    static String stripPort(String hostPort) {
        if (hostPort == null) return null;
        String hh = hostPort.trim();
        int c = hh.lastIndexOf(':');
        if (c > 0 && hh.indexOf(':') == c) {
            try {
                int p = Integer.parseInt(hh.substring(c + 1));
                if (p >= 1 && p <= 65535) return hh.substring(0, c);
            } catch (NumberFormatException ignored) { }
        }
        return hh;
    }

    /** RoutedMessage<SignalingMessage>, all fields present as Unity's JsonUtility writes them. */
    static String routed(String type, String sdp, String cand, String mid, int idx) throws Exception {
        JSONObject d = new JSONObject();
        d.put("status", "").put("message", "").put("sessionId", "").put("connectionId", CONN_ID).put("polite", false)
                .put("sdp", sdp == null ? "" : sdp).put("type", type).put("candidate", cand == null ? "" : cand)
                .put("sdpMid", mid == null ? "" : mid).put("sdpMLineIndex", idx);
        return new JSONObject().put("from", CONN_ID).put("to", "").put("type", type).put("data", d).toString();
    }

    List<String[]> snapshotCandidates() {
        synchronized (offerLock) {
            return remoteCands.isEmpty() ? java.util.Collections.emptyList() : new ArrayList<>(remoteCands);
        }
    }

    @Override
    public void run() {
        listener.onStatus(this, "Connecting to " + host + "…", "TCP " + port);
        String endTitle = null, endSub = null;
        boolean everConnected = false, permDenied = false;
        final Runnable handshakeTimeout = () -> {
            if (listener.isCurrent(this) && !closed && !aborted && !listener.isRpcReady() && !offerReceived) {
                BLog.log("mirror_handshake_timeout", "host", host);
                abort(false);
            }
        };
        try {
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            synchronized (sockLock) {
                if (closed || aborted || !listener.isCurrent(this)) { s.close(); return; }
                sock = s;
            }
            s.connect(new InetSocketAddress(host, port), 4000);
            if (closed || aborted || !listener.isCurrent(this)) return;
            StallGuard.tune(s);
            InetAddress la = s.getLocalAddress();
            if (la != null && !la.isAnyLocalAddress()) {
                String lip = la.getHostAddress();
                if (lip != null) {
                    int pct = lip.indexOf('%');
                    localIp = pct > 0 ? lip.substring(0, pct) : lip;
                }
            }
            out = s.getOutputStream();
            DataInputStream in = new DataInputStream(s.getInputStream());
            // Creality Scan expects this exact connect handshake JSON (note the space after the comma)
            send("{\"type\":\"connect\", \"connectionId\":\"" + CONN_ID + "\"}");
            everConnected = true;
            listener.onConnected(this, handshakeTimeout);
            listener.onStatus(this, "Waiting for Creality Scan's offer…", host + ":" + port);
            byte[] lenb = new byte[4];
            while (!closed && !aborted) {
                in.readFully(lenb);
                int len = Hp.u32(lenb, 0);
                if (len <= 0 || len > MAX_FRAME_BYTES) throw new Exception("invalid message length " + len);
                byte[] body = new byte[len];
                in.readFully(body);
                if (!allowInboundFrame()) continue;
                handle(new JSONObject(new String(body, StandardCharsets.UTF_8)), body.length);
            }
            if (pcClosed || (!closed && !aborted)) {
                endTitle = "Creality Scan closed the session";
                endSub = "Waiting for its Mobile connection again";
            }
        } catch (ConnectException e) {
            if (!aborted && !closed) {
                endTitle = "Creality Scan is not accepting phones";
                endSub = "Connection to " + host + ":" + port + " was refused. In Creality Scan on the PC, press "
                        + "\"Mobile connection\"; the phone connects as soon as it opens.";
            }
        } catch (SocketTimeoutException e) {
            if (!aborted && !closed) {
                endTitle = "PC not reachable";
                endSub = host + ":" + port + " did not answer. Check the IP and that the PC is on this network.";
            }
        } catch (Exception e) {
            if (pcClosed) {
                endTitle = "Creality Scan closed the session";
                endSub = "Waiting for its Mobile connection again";
            } else if (Gvcp.isNetPermError(e)) {
                permDenied = true;
                endTitle = "Local network access blocked";
                endSub = "Allow Local network / Network permission for CR-ROAR in Android Settings, then tap Reconnect.";
            } else if (!aborted && !closed) {
                endTitle = "Disconnected";
                endSub = String.valueOf(e.getMessage() != null ? e.getMessage() : e) + ". Waiting for Creality Scan's Mobile connection.";
            }
        } finally {
            listener.onCancelHandshakeTimeout(handshakeTimeout);
            Socket s;
            synchronized (sockLock) { s = sock; sock = null; }
            try { if (s != null) s.close(); } catch (Exception ignored) { }
            listener.onEnded(this, everConnected, pcClosed, permDenied, wifiDropped, closed, aborted, endTitle, endSub);
        }
    }

    boolean allowInboundFrame() {
        long now = monoMs();
        if (frameRateWinMs == Long.MIN_VALUE || now - frameRateWinMs >= 1000L) {
            frameRateWinMs = now;
            frameRateCount = 0;
        }
        return ++frameRateCount <= MAX_FRAMES_PER_SEC;
    }

    boolean allowInboundControl() {
        long now = monoMs();
        if (ctrlRateWinMs == Long.MIN_VALUE || now - ctrlRateWinMs >= 1000L) {
            ctrlRateWinMs = now;
            ctrlRateCount = 0;
        }
        return ++ctrlRateCount <= MAX_CONTROL_FRAMES_PER_SEC;
    }

    boolean allowInboundOffer() {
        long now = monoMs();
        if (offerRateWinMs == Long.MIN_VALUE || now - offerRateWinMs >= 1000L) {
            offerRateWinMs = now;
            offerRateCount = 0;
        }
        return ++offerRateCount <= MAX_OFFERS_PER_SEC;
    }

    boolean allowInboundCandidate() {
        long now = monoMs();
        if (candRateWinMs == Long.MIN_VALUE || now - candRateWinMs >= 1000L) {
            candRateWinMs = now;
            candRateCount = 0;
        }
        return ++candRateCount <= MAX_CANDS_PER_SEC;
    }

    private void handle(JSONObject m, int rawBytes) throws Exception {
        String type = m.optString("type");
        if (type.length() > MAX_TYPE_LEN) {
            if (allowInboundControl())
                BLog.log("mirror_sig_in", "type", type.substring(0, MAX_TYPE_LEN) + "…", "len", rawBytes);
            return;
        }
        JSONObject d = m.optJSONObject("data");
        switch (type) {
            case "connect":
                if (!allowInboundControl()) break;
                BLog.log("mirror_sig_in", "type", type, "len", rawBytes);
                listener.onStatus(this, "Paired, waiting for the offer…", host + ":" + port);
                break;
            case "offer": {
                if (!allowInboundOffer()) break;
                BLog.log("mirror_sig_in", "type", type, "len", rawBytes);
                String sdp = d != null ? d.optString("sdp") : m.optString("sdp");
                if (sdp.isEmpty() || sdp.length() > MAX_FRAME_BYTES) break;
                offerReceived = true;
                listener.onOfferSeen(this, port == SIGNAL_PORT ? host : host + ":" + port);
                int action = 0;   // 0=none, 1=sendOffer, 2=resetPc, 3=recreateWebView, 4=abort
                long elapsed = 0;
                long seq;
                synchronized (offerLock) {
                    boolean same = sdp.equals(lastOffer);
                    if (answered && same) break;      // re-sent until answered
                    lastOffer = sdp;
                    if (!same) {
                        answered = false;
                        offerSeq++;
                        unansweredOffers = 1;
                        firstUnansweredMs = monoMs();
                        offerResetTried = false;
                        webViewRecreated = false;
                        remoteCands.clear();
                        action = 1;
                    } else {
                        unansweredOffers++;
                        elapsed = monoMs() - firstUnansweredMs;
                        if (!answered && (unansweredOffers >= 5 || elapsed >= 5000L)) {
                            unansweredOffers = 0;
                            firstUnansweredMs = monoMs();
                            if (!offerResetTried) {
                                offerResetTried = true;
                                action = 2;
                            } else if (!webViewRecreated) {
                                webViewRecreated = true;
                                action = 3;
                            } else {
                                action = 4;
                            }
                        }
                    }
                    seq = offerSeq;
                }
                if (action == 1) listener.onOffer(this, sdp, seq);
                else if (action == 2) listener.onOfferWatchdogResetPc(this, sdp, seq, elapsed);
                else if (action == 3) listener.onOfferWatchdogRecreateWebView(this, sdp, seq, elapsed);
                else if (action == 4) {
                    listener.onOfferWatchdogAbort(this, elapsed);
                    abort(false);
                }
                break;
            }
            case "candidate":
                if (!allowInboundCandidate()) break;
                if (d != null && !d.optString("candidate").isEmpty()) {
                    String cand = d.optString("candidate");
                    if (cand.length() > MAX_CAND_LEN) break;
                    String mid = d.optString("sdpMid", "0");
                    if (mid.length() > MAX_MID_LEN) mid = mid.substring(0, MAX_MID_LEN);
                    int idx = d.optInt("sdpMLineIndex", 0);
                    synchronized (offerLock) {
                        if (remoteCands.size() < MAX_REMOTE_CANDS) remoteCands.add(new String[]{cand, mid, String.valueOf(idx)});
                    }
                    listener.onCandidate(this, cand, mid, idx);
                }
                break;
            case "disconnect": {
                BLog.log("mirror_sig_in", "type", type, "len", rawBytes);
                pcClosed = true;
                closed = true;
                Socket s;
                synchronized (sockLock) { s = sock; }
                if (s != null) s.close();
                break;
            }
            case "error": {
                if (!allowInboundControl()) break;
                BLog.log("mirror_sig_in", "type", type, "len", rawBytes);
                String errMsg = d != null ? d.optString("message") : m.toString();
                if (errMsg.length() > 256) errMsg = errMsg.substring(0, 256) + "…";
                listener.onError(this, errMsg);
                break;
            }
            default:
                if (allowInboundControl()) BLog.log("mirror_sig_in", "type", type, "len", rawBytes);
                break;
        }
    }

    void answer(String sdp) { answer(sdp, -1L); }

    void answer(String sdp, long expectedOfferSeq) {
        long seq;
        synchronized (offerLock) {
            if (expectedOfferSeq > 0 && expectedOfferSeq != offerSeq) return;
            seq = offerSeq;
        }
        try {
            send(routed("answer", fixMdns(sdp), null, null, 0));
            synchronized (offerLock) {
                if (offerSeq == seq) {
                    answered = true;
                    unansweredOffers = 0;
                    offerResetTried = false;
                    webViewRecreated = false;
                }
            }
        } catch (Exception e) {
            BLog.log("mirror_sig_error", "err", String.valueOf(e));
        }
    }

    void candidate(String c, String mid, int idx) {
        try {
            String fixed = fixMdns(c);
            if (!shouldSendCandidate(fixed, localIp)) return;
            send(routed("candidate", null, fixed, mid, idx));
        } catch (Exception e) {
            BLog.log("mirror_sig_error", "err", String.valueOf(e));
        }
    }

    /**
     * Filters outbound ICE host candidates so addresses on unrelated interfaces (VPN, cellular, other Wi-Fi)
     * are not disclosed to the LAN signaling peer.
     */
    static boolean shouldSendCandidate(String cand, String localIp) {
        if (cand == null || cand.isEmpty()) return false;
        if (localIp == null || localIp.isEmpty() || localIp.startsWith("0.")) return true;
        String[] tok = cand.trim().split("\\s+");
        // candidate:<foundation> <component> <proto> <priority> <ip> <port> typ <type> ...
        if (tok.length >= 8 && "typ".equalsIgnoreCase(tok[6]) && "host".equalsIgnoreCase(tok[7])) {
            String ip = tok[4];
            if (!ip.endsWith(".local") && !ip.equals(localIp)) return false;
        }
        return true;
    }

    /** WebView hides host candidates behind "xxxx.local" mDNS names; substitute the phone's real IP facing the PC. */
    String fixMdns(String s) {
        if (s == null || !s.contains(".local")) return s;
        String ip = localIp;
        if (ip == null || ip.startsWith("0.")) {
            try { ip = Gvcp.localIpTowards(InetAddress.getByName(host)); } catch (Exception e) { return s; }
        }
        if (ip == null || ip.startsWith("0.")) return s;
        int pct = ip.indexOf('%');
        if (pct > 0) ip = ip.substring(0, pct);
        return MDNS.matcher(s).replaceAll(java.util.regex.Matcher.quoteReplacement(ip));
    }
}
