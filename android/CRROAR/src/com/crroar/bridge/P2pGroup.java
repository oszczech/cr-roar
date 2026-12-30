package com.crroar.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;

/**
 * Optional Wi-Fi Direct group owner on 5 GHz, so the PC can join the phone's own network (as the
 * official bridge is its own AP). SSID/passphrase persist in files/p2p.json, so a saved Windows
 * profile keeps working. The bridge's sockets are bound to 0.0.0.0, so they serve the p2p
 * interface (GO address 192.168.49.1) and the LAN at the same time.
 */
final class P2pGroup {
    /** The old fixed default (shared by every phone); replaced by defaultSsid() unless the user picked a name. */
    static final String DEFAULT_SSID = "DIRECT-SB-CRROAR";

    static String defaultSsid(Context ctx) {
        return DEFAULT_SSID + "-" + Bridge.idSuffix(ctx);
    }
    /** Android requires group names of the form "DIRECT-xy..."; the app keeps "DIRECT-SB-" and lets the user edit the rest. */
    static final String PREFIX = "DIRECT-SB-";

    /** Slug after PREFIX: 1-22 chars (SSID max 32 bytes), letters, digits, '-' and '_'. Null if valid, else the problem. */
    static String checkSlug(String slug) {
        if (slug == null || slug.isEmpty()) return "Name is empty";
        if (PREFIX.length() + slug.length() > 32) return "Name too long (max " + (32 - PREFIX.length()) + " characters after " + PREFIX + ")";
        if (!slug.matches("[A-Za-z0-9_-]+")) return "Use only letters, digits, - and _";
        return null;
    }

    /** WPA2 passphrase: 8-63 printable ASCII characters. Null if valid, else the problem. */
    static String checkPassphrase(String p) {
        if (p == null || p.length() < 8) return "Password needs at least 8 characters";
        if (p.length() > 63) return "Password can have at most 63 characters";
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < 0x20 || c > 0x7E) return "Use printable ASCII characters only";
        }
        return null;
    }

    static String slugOf(String ssid) {
        return ssid != null && ssid.startsWith(PREFIX) ? ssid.substring(PREFIX.length()) : "CRROAR";
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiP2pManager mgr;
    private WifiP2pManager.Channel ch;
    private volatile boolean wanted;
    private volatile int gen;
    private boolean receiverOn;
    volatile String ssid, passphrase, iface, goIp, clients = "", state = "off";
    volatile int freq, clientCount;

    interface Leave { void left(int remaining, String goIp); }
    /** Called (main thread) when the client count goes down or the group disappears. */
    volatile Leave onLeave;

    private void fireLeave(int prev) {
        Leave l = onLeave;
        if (l != null && clientCount < prev) {
            try { l.left(clientCount, goIp); } catch (Exception e) { BLog.log("p2p_leave_error", "err", String.valueOf(e)); }
        }
    }
    private int retries;
    private int cfgFreq;          // p2p.json "freq": 0 = auto (STA channel first), -1 = band only, else MHz
    private int tryFreq;          // frequency of the current attempt, 0 = band
    private boolean tryAnyBand;   // API 29+: fallback to GROUP_OWNER_BAND_AUTO on 2.4-GHz-only / restricted phones

    // Recovery: Android drops the group when Wi-Fi is switched off, or for another app's Wi-Fi Direct (guarded by this).
    private static final int FAST_RETRIES = 5;
    private static final long LOST_CHECK_MS = 2500, FORMING_MS = 10_000, SLOW_RETRY_MS = 30_000;
    private boolean inFlight;     // createGroup sent, not answered yet
    private boolean accepted;     // Android accepted a createGroup in this run
    private boolean groupUp;      // our group is up
    private boolean seenUp;       // ... or was, in this run
    private boolean otherApp;     // the phone's Wi-Fi Direct is in use by another app
    private boolean down;         // no group: create failed or it was lost
    private boolean checking, lossTold;
    private Runnable next;        // the one pending create / check
    /** Short messages for the dashboard's events. */
    volatile java.util.function.Consumer<String> onNote;

    private void note(String text) {
        java.util.function.Consumer<String> n = onNote;
        if (n != null) n.accept(text);
    }

    private void resetRecovery() {
        inFlight = accepted = groupUp = seenUp = otherApp = down = checking = lossTold = false;
        next = null;
    }

    /** Runs step in ms on the main thread, in place of the step still pending, so two never run side by side. */
    private synchronized void later(int myGen, long ms, Runnable step) {
        if (!wanted || gen != myGen) return;
        if (next != null) main.removeCallbacks(next);
        checking = false;
        next = () -> {
            synchronized (P2pGroup.this) {
                if (!wanted || gen != myGen) return;
                next = null;
                checking = false;
            }
            step.run();
        };
        main.postDelayed(next, ms);
    }

    /** How long until the next try after "failed" earlier ones: 3 s, later 30 s; -1 = the phone has no Wi-Fi Direct. */
    static long retryDelayMs(int failed, int reason) {
        return failed < FAST_RETRIES ? 3000 : reason == WifiP2pManager.P2P_UNSUPPORTED ? -1 : SLOW_RETRY_MS;
    }

    /**
     * True while a failed start is tried again by itself (the dashboard says so instead of asking for Stop and Start).
     * Also for "no Wi-Fi Direct" answers: after the last quick try the state becomes "unsupported".
     */
    static boolean retriesItself(String state) {
        return state != null && state.startsWith("failed(") && !state.equals("failed(settings)");
    }

    /** No group reported: look again shortly (it may only be forming), then set it up again. */
    private synchronized void onNoGroup(int myGen) {
        if (!wanted || gen != myGen) return;
        groupUp = false;
        if (!accepted || inFlight || checking) return;
        down = true;
        long ms = retries++ >= FAST_RETRIES ? SLOW_RETRY_MS : seenUp ? LOST_CHECK_MS : FORMING_MS;
        later(myGen, ms, () -> checkLost(myGen));
        checking = true;
    }

    /** Android answered "busy": our own group may be up already (from just before a restart). Then it is simply used. */
    private void adoptIfUp(int myGen) {
        final WifiP2pManager m;
        final WifiP2pManager.Channel c;
        synchronized (this) {
            if (!wanted || gen != myGen || mgr == null || ch == null) return;
            m = mgr;
            c = ch;
        }
        try {
            m.requestGroupInfo(c, g -> {
                if (g != null && g.isGroupOwner() && wanted && gen == myGen) onGroup(g, "busy", myGen);
            });
        } catch (SecurityException e) {
            BLog.log("p2p_info_error", "err", e.getClass().getSimpleName());
        }
    }

    /** Another app's connection isn't ours to show or to rejoin; ours is set up again once Android is free. */
    private void onOtherApp(int myGen) {
        int prev;
        synchronized (this) {
            if (!wanted || gen != myGen) return;
            if (!otherApp) BLog.log("p2p_other_app");
            otherApp = true;
            state = "in use by another app";
            clients = "";
            prev = clientCount;
            clientCount = 0;
        }
        fireLeave(prev);
        onNoGroup(myGen);
    }

    private void checkLost(int myGen) {
        final WifiP2pManager m;
        final WifiP2pManager.Channel c;
        synchronized (this) {
            if (!wanted || gen != myGen || mgr == null || ch == null) return;
            m = mgr;
            c = ch;
        }
        try {
            m.requestGroupInfo(c, g -> {
                if (!wanted || gen != myGen) return;
                if (g != null) onGroup(g, "check", myGen);
                else {
                    final String ifName = iface;
                    if (ifName == null) {
                        recreate(myGen, "lost");
                        return;
                    }
                    // before Android 13 the group is hidden while Location is off: probe netlink off the main thread
                    Thread t = new Thread(() -> {
                        boolean alive = ifaceIp(ifName) != null;
                        main.post(() -> {
                            synchronized (P2pGroup.this) {
                                if (!wanted || gen != myGen) return;
                                if (alive) {
                                    state = "up";
                                    onNoGroup(myGen);
                                } else {
                                    recreate(myGen, "lost");
                                }
                            }
                        });
                    }, "p2p-check");
                    t.setDaemon(true);
                    t.start();
                }
            });
        } catch (SecurityException e) {
            BLog.log("p2p_info_error", "err", e.getClass().getSimpleName());
        }
    }

    /** Sets the network up again with the saved name and password, choosing the channel afresh. */
    private synchronized void recreate(int myGen, String why) {
        if (!wanted || gen != myGen || inFlight) return;
        BLog.log("p2p_recreate", "why", why, "retry", retries);
        if (seenUp && !lossTold) {
            lossTold = true;
            note("Wi-Fi Direct network lost — setting it up again…");
        }
        state = "restarting";
        iface = null;
        goIp = null;
        freq = 0;
        Gvcp.invalidateIfaceCache();
        if (ssid == null || passphrase == null) loadCredentials();
        chooseBand();
        create(myGen);
    }

    P2pGroup(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    private static final String PASS_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";

    /**
     * Default Wi-Fi Direct password: 12 random unambiguous alphanumeric characters (~70 bits of entropy),
     * avoiding look-alikes (0/O/1/l/I) so it stays easy to type on the PC.
     */
    static String defaultPassphrase() {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 12; i++) sb.append(PASS_ALPHABET.charAt(r.nextInt(PASS_ALPHABET.length())));
        return sb.toString();
    }

    private void loadCredentials() {
        File f = new File(ctx.getFilesDir(), "p2p.json");
        boolean dirty = !f.exists();
        try {
            if (f.exists()) {
                byte[] b = new byte[(int) Math.min(f.length(), 65536)];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, n;
                    while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                    JSONObject j = new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8));
                    ssid = j.optString("ssid", DEFAULT_SSID);
                    passphrase = j.optString("passphrase", null);
                    cfgFreq = j.optInt("freq", 0);
                }
            }
            // unique per phone; only the old shared default is migrated, a user-chosen name is kept
            if (ssid == null || !ssid.startsWith("DIRECT-") || ssid.length() < 9 || ssid.equals(DEFAULT_SSID)) {
                ssid = defaultSsid(ctx);
                dirty = true;
            }
            if (passphrase == null || passphrase.length() < 8 || passphrase.length() > 63) {
                passphrase = defaultPassphrase();
                dirty = true;
            }
            if (dirty) save(ssid, passphrase);
        } catch (Exception e) {
            // Never log e.getMessage() here: JSONException messages may echo raw file contents including passphrase.
            BLog.log("p2p_cred_error", "err", e.getClass().getSimpleName());
            if (ssid == null) ssid = defaultSsid(ctx);
            if (passphrase == null || passphrase.length() < 8 || passphrase.length() > 63) passphrase = defaultPassphrase();
        }
    }

    /** Capabilities + STA channel, logged and shown in the UI. */
    String capabilities() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return "wifi=unavailable";
            StringBuilder sb = new StringBuilder();
            Object b5 = wm.is5GHzBandSupported();
            Object b6 = Build.VERSION.SDK_INT >= 30 ? (Object) wm.is6GHzBandSupported() : "n/a";
            Object loc = Build.VERSION.SDK_INT >= 31 ? (Object) wm.isStaConcurrencyForLocalOnlyConnectionsSupported() : "n/a";
            boolean p2p = ctx.getPackageManager().hasSystemFeature("android.hardware.wifi.direct");
            @SuppressWarnings("deprecation") WifiInfo wi = wm.getConnectionInfo();
            int staFreq = wi != null ? wi.getFrequency() : -1;
            sb.append("5GHz=").append(b5).append(" 6GHz=").append(b6).append(" staConcLocalOnly=").append(loc)
              .append(" p2p=").append(p2p).append(" staFreq=").append(staFreq);
            BLog.log("wifi_caps", "is5GHzBandSupported", b5, "is6GHzBandSupported", b6,
                    "isStaConcurrencyForLocalOnlyConnectionsSupported", loc, "p2p_supported", p2p,
                    "sta_freq", staFreq, "p2p_freq", freq > 0 ? (Object) freq : null,
                    "same_channel", freq > 0 && staFreq > 0 ? (Object) (freq == staFreq) : null);
            return sb.toString();
        } catch (Exception e) {
            BLog.log("wifi_caps_error", "err", e.getClass().getSimpleName());
            return "wifi=error";
        }
    }

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(i.getAction())) refreshInfo("connection_changed");
            else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(i.getAction())
                    && i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED) onP2pEnabled();
        }
    };

    /** Wi-Fi is back on: don't wait for the next slow retry. */
    private synchronized void onP2pEnabled() {
        if (!wanted || !down || inFlight) return;
        retries = 0;
        waitForWifi(gen, 6);
    }

    /** Gives the phone up to 6 s to rejoin its Wi-Fi: sharing that channel is what keeps streaming fast (chooseBand). */
    private void waitForWifi(int myGen, int left) {
        later(myGen, 1000, () -> {
            if (left > 1 && staFreq() <= 0) waitForWifi(myGen, left - 1);
            else recreate(myGen, "wifi on");
        });
    }

    @SuppressWarnings("deprecation")
    private int staFreq() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return -1;
            WifiInfo wi = wm.getConnectionInfo();
            return wi != null ? wi.getFrequency() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private boolean supports5GHz() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            return wm == null || wm.is5GHzBandSupported();
        } catch (Exception ignored) {
            return true;
        }
    }

    /**
     * Single-radio phones time-share (MCC) when the GO and the STA use different 5 GHz channels,
     * which collapses TCP throughput. So try the STA's own channel first (SCC), then 5 GHz band,
     * and fall back to AUTO only on devices that do not support 5 GHz P2P GO.
     */
    private void chooseBand() {
        boolean has5 = supports5GHz();
        tryAnyBand = cfgFreq <= 0 && !has5;
        int sf = staFreq();
        tryFreq = cfgFreq > 0 ? cfgFreq : (cfgFreq == 0 && has5 && sf >= 5000 && sf < 5900) ? sf : 0;
        if (Build.VERSION.SDK_INT < 29 && tryFreq == 0 && has5) tryFreq = 5180;   // no band API: pin ch 36, see pinChannel
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    synchronized void start() {
        if (wanted) return;
        wanted = true;
        final int myGen = ++gen;
        retries = 0;
        resetRecovery();
        loadCredentials();
        chooseBand();
        mgr = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
        if (mgr == null) {
            state = "unsupported";
            wanted = false;
            BLog.log("p2p_error", "err", "no WifiP2pManager");
            return;
        }
        ch = mgr.initialize(ctx, Looper.getMainLooper(), () -> {
            BLog.log("p2p_channel_lost");
            if (wanted && gen == myGen) main.postDelayed(() -> {
                synchronized (P2pGroup.this) {
                    if (!wanted || gen != myGen) return;
                    if (ch != null && Build.VERSION.SDK_INT >= 27) {
                        try { ch.close(); } catch (Exception ignored) { }
                        ch = null;
                    }
                    wanted = false;
                    start();   // reentrant monitor: cannot interleave with stop()
                }
            }, 2000);
        });
        if (ch == null) {
            state = "unsupported";
            wanted = false;
            BLog.log("p2p_error", "err", "WifiP2pManager.initialize returned null");
            return;
        }
        if (!receiverOn) {
            IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
            else ctx.registerReceiver(rx, f);
            receiverOn = true;
        }
        state = "creating";
        // remove any leftover group first (createGroup fails with BUSY otherwise)
        try {
            mgr.removeGroup(ch, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    synchronized (P2pGroup.this) {
                        if (wanted && gen == myGen) later(myGen, 500, () -> create(myGen));
                    }
                }
                @Override public void onFailure(int r) {
                    synchronized (P2pGroup.this) {
                        if (wanted && gen == myGen) create(myGen);
                    }
                }
            });
        } catch (SecurityException e) {
            cleanupTerminalFailure("no permission");
            BLog.log("p2p_group_failed", "err", e.getClass().getSimpleName());
        } catch (RuntimeException e) {
            BLog.log("p2p_group_failed", "err", String.valueOf(e));
            later(myGen, 1500, () -> create(myGen));
        }
    }

    private void cleanupTerminalFailure(String failState) {
        wanted = false;
        gen++;
        state = failState;
        main.removeCallbacksAndMessages(null);
        resetRecovery();
        if (receiverOn) {
            try { ctx.unregisterReceiver(rx); } catch (Exception ignored) { }
            receiverOn = false;
        }
        if (ch != null && Build.VERSION.SDK_INT >= 27) {
            try { ch.close(); } catch (Exception ignored) { }
        }
        ch = null;
    }

    private synchronized void create(int myGen) {
        if (!wanted || gen != myGen || mgr == null || ch == null || inFlight) return;
        WifiP2pConfig cfg = null;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                WifiP2pConfig.Builder b = new WifiP2pConfig.Builder()
                        .setNetworkName(ssid)
                        .setPassphrase(passphrase)
                        .enablePersistentMode(false);
                if (tryFreq > 0) b.setGroupOperatingFrequency(tryFreq);
                else b.setGroupOperatingBand(tryAnyBand ? WifiP2pConfig.GROUP_OWNER_BAND_AUTO : WifiP2pConfig.GROUP_OWNER_BAND_5GHZ);
                cfg = b.build();
            } catch (IllegalArgumentException e) {
                cleanupTerminalFailure("failed(settings)");
                BLog.log("p2p_group_failed", "err", e.getClass().getSimpleName(), "hint", "check the Wi-Fi Direct name and password");
                return;
            }
        }
        try {
            WifiP2pManager.ActionListener l = new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    synchronized (P2pGroup.this) {
                        if (!wanted || gen != myGen) return;
                        inFlight = false;
                        accepted = true;
                        down = false;
                        state = "up";
                    }
                    BLog.log("p2p_group_created", "ssid", ssid, "requested", requested());
                    main.postDelayed(() -> { if (wanted && gen == myGen) refreshInfo("created"); }, 1000);
                }

                @Override
                public void onFailure(int reason) {
                    boolean tryAdopt = false;
                    int retrySnap;
                    String reqSnap;
                    synchronized (P2pGroup.this) {
                        if (!wanted || gen != myGen) return;
                        inFlight = false;
                        if (groupUp) return;          // the earlier request did set it up: that's why Android is "busy"
                        down = true;
                        tryAdopt = (reason == WifiP2pManager.BUSY);
                        retrySnap = retries;
                        reqSnap = requested();
                        if (Build.VERSION.SDK_INT < 29 && tryFreq > 0 && cfgFreq <= 0) {
                            // pinned channel refused (regulatory, DFS, no MCC): STA ch -> 36 -> 149 -> unpinned (driver's pick, often 2.4 GHz)
                            tryFreq = tryFreq == 5745 ? 0 : tryFreq == 5180 ? 5745 : 5180;
                            later(myGen, 1000, () -> create(myGen));
                        } else if (tryFreq > 0 && cfgFreq <= 0) {      // driver refused the STA channel (e.g. DFS): use the band
                            tryFreq = 0;
                            later(myGen, 1000, () -> create(myGen));
                        } else if (Build.VERSION.SDK_INT >= 29 && !tryAnyBand && cfgFreq <= 0) {
                            // phone/regulatory domain refused 5 GHz GO: fall back to driver-selected band
                            tryAnyBand = true;
                            later(myGen, 1000, () -> create(myGen));
                        } else {
                            // Wi-Fi may be off for a while: keep trying, slowly, and from the best channel again (not 2.4 GHz)
                            state = "failed(" + reason + ")";
                            boolean fast = retries < FAST_RETRIES;
                            long ms = retryDelayMs(retries++, reason);
                            if (ms >= 0) later(myGen, ms, fast ? () -> create(myGen) : () -> recreate(myGen, "retry"));
                            else state = "unsupported";
                        }
                    }
                    if (tryAdopt) adoptIfUp(myGen);
                    // 0 ERROR, 1 P2P_UNSUPPORTED, 2 BUSY
                    BLog.log("p2p_group_failed", "reason", reason, "retry", retrySnap, "requested", reqSnap);
                }
            };
            if (Build.VERSION.SDK_INT >= 29) {
                inFlight = true;
                mgr.createGroup(ch, cfg, l);
            } else {
                pinChannel(ch, tryFreq > 0 ? channelOf(tryFreq) : 0);   // queued ahead of CREATE_GROUP on the same channel
                inFlight = true;
                mgr.createGroup(ch, l);   // API 26-28: random DIRECT-xx name/passphrase
            }
        } catch (SecurityException e) {
            inFlight = false;
            cleanupTerminalFailure("no permission");
            BLog.log("p2p_group_failed", "err", e.getClass().getSimpleName(), "hint", "grant NEARBY_WIFI_DEVICES (33+) / location (<33)");
        } catch (RuntimeException e) {      // transient Binder / WifiP2pService error: keep retrying
            inFlight = false;
            down = true;
            state = "failed(0)";
            BLog.log("p2p_group_failed", "err", e.getClass().getSimpleName(), "retry", retries);
            long ms = retryDelayMs(retries++, WifiP2pManager.ERROR);
            if (ms >= 0) later(myGen, ms, () -> recreate(myGen, "ipc error"));
        }
    }

    private String requested() {
        if (tryFreq > 0) return tryFreq + " MHz";
        return Build.VERSION.SDK_INT >= 29 ? (tryAnyBand ? "auto band" : "5GHz band") : "unpinned";
    }

    /**
     * API 26-28 has no band/frequency in createGroup. The hidden setWifiP2pChannels (light greylist on Pie, no
     * permission check beyond CHANGE_WIFI_STATE) makes wpa_supplicant disallow every frequency except channel oc,
     * so the next group must start there or fail. 0 clears it; it otherwise lasts until Wi-Fi restarts.
     */
    private void pinChannel(WifiP2pManager.Channel channel, int oc) {
        if (mgr == null || channel == null) return;
        try {
            WifiP2pManager.class.getMethod("setWifiP2pChannels", WifiP2pManager.Channel.class, int.class, int.class,
                    WifiP2pManager.ActionListener.class).invoke(mgr, channel, 0, oc, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { BLog.log("p2p_pin", "oc", oc, "ok", true); }
                @Override public void onFailure(int r) { BLog.log("p2p_pin", "oc", oc, "ok", false, "reason", r); }
            });
        } catch (Exception e) {
            BLog.log("p2p_pin", "oc", oc, "err", String.valueOf(e));
        }
    }

    void refreshInfo(String why) {
        final WifiP2pManager m;
        final WifiP2pManager.Channel c;
        final int myGen;
        synchronized (this) {
            if (!wanted || mgr == null || ch == null) return;
            m = mgr;
            c = ch;
            myGen = gen;
        }
        try {
            m.requestGroupInfo(c, g -> {
                if (!wanted || gen != myGen) return;
                if (g == null) {
                    int prev;
                    synchronized (P2pGroup.this) {
                        if (!wanted || gen != myGen) return;
                        state = "no group";
                        clients = "";
                        prev = clientCount;
                        clientCount = 0;
                        if (otherApp) {               // the other app is done: back to ours without the long wait
                            otherApp = checking = false;
                            retries = 0;
                        }
                    }
                    fireLeave(prev);
                    onNoGroup(myGen);
                    return;
                }
                onGroup(g, why, myGen);
            });
        } catch (SecurityException e) {
            BLog.log("p2p_info_error", "err", e.getClass().getSimpleName());
        }
    }

    private void onGroup(WifiP2pGroup g, String why, int myGen) {
        if (!g.isGroupOwner()) {
            onOtherApp(myGen);
            return;
        }
        final String gName = g.getNetworkName();
        final String ifName = g.getInterface();
        final int curFreq = Build.VERSION.SDK_INT >= 29 ? g.getFrequency() : 0;
        StringBuilder cl = new StringBuilder();
        for (WifiP2pDevice d : g.getClientList()) {
            if (cl.length() > 0) cl.append(", ");
            cl.append(d.deviceName == null || d.deviceName.isEmpty() ? d.deviceAddress : d.deviceName + " " + d.deviceAddress);
        }
        final String clStr = cl.toString();
        final int clSize = g.getClientList().size();
        final boolean isGo = g.isGroupOwner();
        final String curSsid;
        final int passLen;
        int prev;
        boolean notifyBack = false;
        synchronized (this) {
            if (!wanted || gen != myGen) return;
            // On API 29+ we chose our SSID explicitly: a foreign GO SSID belongs to another app.
            boolean ssidMismatch = Build.VERSION.SDK_INT >= 29 && ssid != null && gName != null && !gName.isEmpty() && !ssid.equals(gName);
            if (ssidMismatch) {
                if (!accepted && !down) return;   // leftover group being removed during start()
                // Treat foreign GO as another app without overwriting our credentials or state = "up"
                if (!otherApp) BLog.log("p2p_other_app");
                otherApp = true;
                state = "in use by another app";
                clients = "";
                prev = clientCount;
                clientCount = 0;
                // fall out of synchronized to fireLeave & schedule recovery
                notifyBack = false;
            } else {
                // Before this run's first create succeeds (or fails), ignore leftover groups being removed right now.
                if (!accepted && !down) return;
                if (next != null) main.removeCallbacks(next);
                next = null;
                checking = down = otherApp = false;
                accepted = groupUp = seenUp = true;
                retries = 0;
                if (lossTold) {
                    lossTold = false;
                    notifyBack = true;
                }
                if (Build.VERSION.SDK_INT < 29 && gName != null && !gName.isEmpty()) ssid = gName;
                if (Build.VERSION.SDK_INT < 29 && g.getPassphrase() != null && !g.getPassphrase().isEmpty()) passphrase = g.getPassphrase();
                iface = ifName;
                freq = curFreq;
                clients = clStr;
                prev = clientCount;
                clientCount = clSize;
                state = "up";
                curSsid = ssid;
                passLen = passphrase != null ? passphrase.length() : 0;
                Gvcp.invalidateIfaceCache();
                if (notifyBack) note("Wi-Fi Direct is back on — the PC can join again");
                fireLeave(prev);
                // Resolve interface IP and log capabilities off the main thread
                Thread t = new Thread(() -> {
                    if (!wanted || gen != myGen) return;
                    String ip = ifaceIp(ifName);
                    synchronized (P2pGroup.this) {
                        if (!wanted || gen != myGen) return;
                        goIp = ip;
                    }
                    BLog.log("p2p_group", "why", why, "ssid", curSsid, "passphrase_len", passLen, "freq", curFreq,
                            "channel", channelOf(curFreq), "iface", ifName, "go_ip", ip, "is_go", isGo,
                            "clients", clSize, "client_list", clStr);
                    capabilities();
                }, "p2p-info");
                t.setDaemon(true);
                t.start();
                return;
            }
        }
        fireLeave(prev);
        onNoGroup(myGen);
    }

    static int channelOf(int f) {
        if (f >= 2412 && f <= 2484) return f == 2484 ? 14 : (f - 2407) / 5;
        if (f >= 5000 && f <= 5900) return (f - 5000) / 5;
        if (f >= 5955 && f <= 7115) return (f - 5950) / 5;
        return -1;
    }

    static String ifaceIp(String name) {
        try {
            NetworkInterface ni = name == null ? null : NetworkInterface.getByName(name);
            if (ni != null && ni.isUp()) for (InetAddress a : Collections.list(ni.getInetAddresses()))
                if (a instanceof Inet4Address) return a.getHostAddress();
        } catch (Exception ignored) {
        }
        return null;
    }

    private void save(String targetSsid, String targetPass) throws Exception {
        JSONObject j = new JSONObject();
        j.put("ssid", targetSsid);
        j.put("passphrase", targetPass);
        j.put("freq", cfgFreq);
        Bridge.writeFileAtomic(new File(ctx.getFilesDir(), "p2p.json"), j.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** New name slug + passphrase from the UI: validate, persist to p2p.json, recreate the group if it is on. */
    String setCredentials(String slug, String pass) {
        String err = checkSlug(slug);
        if (err == null) err = checkPassphrase(pass);
        if (err != null) return err;
        boolean restart;
        int restartGen = 0;
        String nextSsid = PREFIX + slug;
        synchronized (this) {
            if (ssid == null) loadCredentials();
            try {
                save(nextSsid, pass);
            } catch (Exception e) {
                return "Could not save: " + e.getMessage();
            }
            ssid = nextSsid;
            passphrase = pass;
            restart = wanted;
            if (restart) {
                stop();
                restartGen = gen;
            }
        }
        BLog.log("p2p_credentials_changed", "ssid", nextSsid, "restart", restart);
        if (restart) {
            final int myRestartGen = restartGen;
            main.postDelayed(() -> {
                synchronized (P2pGroup.this) {
                    if (wanted || gen != myRestartGen) return;
                    start();
                }
            }, 1500);
        }
        return null;
    }

    /** Current name/passphrase even while the group is off (from p2p.json). */
    synchronized String[] credentials() {
        if (ssid == null || passphrase == null) loadCredentials();
        return new String[]{ssid, passphrase};
    }

    synchronized void stop() {
        boolean foreignGroup = otherApp;
        wanted = false;
        gen++;
        state = "off";
        clientCount = 0;
        clients = "";
        iface = null;
        goIp = null;
        freq = 0;
        main.removeCallbacksAndMessages(null);
        resetRecovery();
        Gvcp.invalidateIfaceCache();
        if (receiverOn) {
            try { ctx.unregisterReceiver(rx); } catch (Exception ignored) { }
            receiverOn = false;
        }
        if (mgr != null && ch != null) {
            final WifiP2pManager.Channel closing = ch;
            ch = null;
            if (Build.VERSION.SDK_INT < 29) pinChannel(closing, 0);   // don't leave other Wi-Fi Direct use stuck on one channel
            if (foreignGroup) {
                // Another app owns the active Wi-Fi Direct group: close our channel without tearing theirs down.
                if (Build.VERSION.SDK_INT >= 27) {
                    try { closing.close(); } catch (Exception ignored) { }
                }
            } else {
                try {
                    mgr.removeGroup(closing, new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() {
                            BLog.log("p2p_group_removed");
                            if (Build.VERSION.SDK_INT >= 27) closing.close();
                        }
                        @Override public void onFailure(int r) {
                            BLog.log("p2p_group_remove_failed", "reason", r);
                            if (Build.VERSION.SDK_INT >= 27) closing.close();
                        }
                    });
                } catch (SecurityException e) {
                    BLog.log("p2p_group_remove_failed", "err", String.valueOf(e));
                    if (Build.VERSION.SDK_INT >= 27) closing.close();
                }
            }
        } else {
            ch = null;
        }
    }

    String statusLine() {
        if (!wanted) return "off";
        return state + " ssid=" + ssid + " freq=" + freq + " (ch " + channelOf(freq) + ")"
                + " ip=" + goIp + " if=" + iface + " clients=[" + clients + "]";
    }
}
