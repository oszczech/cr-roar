package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;

import static com.crroar.bridge.Widgets.*;

/**
 * PC discovery and manual address prompt for {@link MirrorActivity}: checks the bridge's broadcast cache,
 * active control peer, a 3 s UDP 57301 listen (policy-filtered), and saved host before asking manually.
 */
final class MirrorDiscovery {
    static final int BROADCAST_PORT = 57301;
    static final String BROADCAST_MSG = "OrbbecRTCServer";

    interface Callback {
        boolean isCancelled();
        void onLooking();
        void onFound(String host, String source);
        void onPermDenied();
        void onNotFound();
    }

    private MirrorDiscovery() {}

    static String bridgePeer() {
        return MirrorService.bridgePeer();
    }

    static String listenBroadcast(int ms, String advertisePolicy, boolean[] permDenied) {
        return listenBroadcast(ms, advertisePolicy, permDenied, BROADCAST_PORT, null, null);
    }

    static String listenBroadcast(int ms, String advertisePolicy, boolean[] permDenied,
                                  int port, CountDownLatch boundLatch, int[] boundPortOut) {
        try (DatagramSocket s = new DatagramSocket(null)) {
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(port));
            if (boundPortOut != null && boundPortOut.length > 0) boundPortOut[0] = s.getLocalPort();
            if (boundLatch != null) boundLatch.countDown();
            byte[] buf = new byte[256];
            long endNs = System.nanoTime() + (long) ms * 1_000_000L;
            while (true) {
                long rem = (endNs - System.nanoTime()) / 1_000_000L;
                if (rem <= 0) break;
                s.setSoTimeout((int) Math.min(rem, Integer.MAX_VALUE));
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException e) {
                    break;
                }
                String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                InetAddress addr = p.getAddress();
                byte[] raw = addr != null ? addr.getAddress() : null;
                if (addr == null || (raw != null && raw.length != 4 && !addr.isLoopbackAddress())) continue;
                if (BROADCAST_MSG.equals(msg) && Bridge.acceptsMirrorBroadcastForPolicy(advertisePolicy, addr))
                    return addr.getHostAddress();
            }
        } catch (Exception e) {
            if (permDenied != null && permDenied.length > 0 && Gvcp.isNetPermError(e)) permDenied[0] = true;
            BLog.log("mirror_broadcast_error", "err", String.valueOf(e));
        }
        return null;
    }

    static void findPcAsync(Context ctx, SharedPreferences prefs, Handler h, Callback cb) {
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            String found = MirrorService.recentBroadcastHost();
            String src = "broadcast (bridge)";
            boolean[] permDenied = {false};
            if (found == null) { found = bridgePeer(); src = "bridge peer"; }
            if (found == null) {
                h.post(() -> { if (!cb.isCancelled()) cb.onLooking(); });
                if (MirrorService.isBridgeRunning()) {
                    long endNs = System.nanoTime() + 3_000_000_000L;
                    while (System.nanoTime() < endNs && found == null && !cb.isCancelled()) {
                        found = MirrorService.recentBroadcastHost();
                        if (found != null) break;
                        Otter.sleep(150);
                    }
                    src = "broadcast (bridge)";
                } else {
                    String pol = MainActivity.readAdvertiseChoice(app);
                    found = listenBroadcast(3000, pol, permDenied);
                    src = "broadcast";
                }
            }
            if (found == null && !permDenied[0]) { found = prefs.getString("mirror_host", null); src = "saved"; }
            final String f = found, s = src;
            final boolean blocked = permDenied[0];
            h.post(() -> {
                if (cb.isCancelled()) return;
                if (blocked) cb.onPermDenied();
                else if (f != null) cb.onFound(f, s);
                else cb.onNotFound();
            });
        }, "mirror-find").start();
    }

    static AlertDialog buildAskHostDialog(Activity act, MirrorSession ses, SharedPreferences prefs) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(act, 20), dp(act, 8), dp(act, 20), dp(act, 4));
        EditText e = new EditText(act);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setHint("PC IP, e.g. 192.168.1.20 (optionally :port)");
        e.setTextColor(TEXT);
        e.setHintTextColor(SUB);
        e.setBackground(roundRect(LINE, dp(act, 8)));
        e.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        e.setSingleLine(true);
        String cur = ses.hostPort() != null ? ses.hostPort() : prefs.getString("mirror_host", "");
        e.setText(cur);
        if (cur != null) e.setSelection(cur.length());
        box.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new AlertDialog.Builder(act)
                .setTitle("Creality Scan PC")
                .setMessage("IP address of the PC running Creality Scan. Press \"Mobile connection\" in Creality Scan first.")
                .setView(box)
                .setPositiveButton("Connect", (d, w) -> {
                    String v = e.getText().toString().trim();
                    if (!v.isEmpty()) {
                        prefs.edit().putString("mirror_host", v).apply();
                        ses.connect(v, "manual");
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
    }
}
