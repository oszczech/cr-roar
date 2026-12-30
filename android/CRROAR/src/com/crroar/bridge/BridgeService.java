package com.crroar.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.RemoteException;

/** Foreground service hosting the bridge; holds the Wi-Fi multicast/high-perf locks and a partial wake lock. */
public final class BridgeService extends Service {
    public static final String ACTION_START = "com.crroar.bridge.START";
    public static final String ACTION_STOP = "com.crroar.bridge.STOP";
    static final String ACTION_USB_PERMISSION = "com.crroar.bridge.USB_PERMISSION";
    private static final String CHANNEL = "bridge";
    private static final int NOTIF_ID = 1;

    static volatile Bridge bridge;
    private WifiManager.MulticastLock mcLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Process-wide serialized executor for Bridge start/stop so service recreation never races URB drain or socket bind. */
    private static final java.util.concurrent.ExecutorService bridgeExec = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bridge-lifecycle");
        t.setDaemon(true);
        return t;
    });
    private boolean receiverRegistered;

    /** Start in progress (Bridge.start still running) / Stop in progress (Bridge.stop or teardown still running). */
    static volatile boolean starting, stopping;
    /** Start/Stop commands handled so far: the dashboard knows its tap was picked up once this moves. */
    static volatile int commands;
    private int latestStartId;
    private static int startGen, stopGen;     // main thread only; shared across service recreations
    private boolean destroyed;

    // Fallback IPC channel used only when a Recents-restored :mirror binds directly to BridgeService.
    private static volatile BridgeService activeInstance;
    private Messenger ipcMessenger;
    private Messenger fallbackMirrorReply;
    private final Runnable ipcTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed || fallbackMirrorReply == null) return;
            sendSnapToFallbackMirror();
            if (fallbackMirrorReply != null && bridge != null) main.postDelayed(this, 1000);
        }
    };

    static void pushIpcSnapNow() {
        BridgeService s = activeInstance;
        if (s != null && s.fallbackMirrorReply != null) s.main.post(s::sendSnapToFallbackMirror);
    }

    private void sendSnapToFallbackMirror() {
        Messenger reply = fallbackMirrorReply;
        if (reply == null) return;
        MirrorIpc.BridgeSnap snap = MirrorIpc.captureLocalBridgeSnap(this, bridge);
        Message m = Message.obtain(null, MirrorIpc.MSG_BRIDGE_SNAP);
        m.setData(MirrorIpc.bundleJson(snap.toJson()));
        try {
            reply.send(m);
        } catch (RemoteException e) {
            fallbackMirrorReply = null;
            main.removeCallbacks(ipcTick);
            MirrorClient.onFallbackMirrorDied();
        }
    }

    private boolean handleIpcMessage(Message msg) {
        if (msg == null) return false;
        Bundle d = msg.getData();
        switch (msg.what) {
            case MirrorIpc.MSG_REGISTER_MIRROR:
                fallbackMirrorReply = msg.replyTo;
                MirrorClient.onFallbackMirrorRegistered(this, fallbackMirrorReply);
                sendSnapToFallbackMirror();
                main.removeCallbacks(ipcTick);
                if (fallbackMirrorReply != null && bridge != null) main.postDelayed(ipcTick, 1000);
                return true;
            case MirrorIpc.MSG_REQUEST_SNAP:
                sendSnapToFallbackMirror();
                return true;
            case MirrorIpc.MSG_MIRROR_STATUS:
                if (d != null) MirrorClient.onRemoteStatusJson(this, d.getString(MirrorIpc.KEY_JSON));
                return true;
            default:
                return false;
        }
    }

    public static Bridge current() {
        return bridge;
    }

    /** True while Start or Stop is still finishing, so the dashboard can show a spinner instead of a dead button. */
    static boolean switching() {
        return starting || stopping;
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            UsbDevice d = usbDeviceExtra(i);
            BLog.log("usb_broadcast", "action", a, "dev", d == null ? null : d.getDeviceName(),
                    "granted", i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false));
            final Bridge b = bridge;
            if (b == null) return;
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                new Thread(() -> b.onDetached(d), "usb-detach").start();
            } else if (ACTION_USB_PERMISSION.equals(a)) {
                if (d == null) return;   // Android always supplies EXTRA_DEVICE; ignore empty/spoofed broadcasts on API 26-32
                String nonce = i.getStringExtra(EXTRA_PERM_NONCE);
                if (!PERM_NONCE.equals(nonce)) {
                    BLog.log("usb_permission_spoofed", "dev", d.getDeviceName());
                    return;
                }
                UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
                boolean extraGranted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                boolean verified = extraGranted && um != null && um.hasPermission(d);
                String pending = b.pendingPermDevice;
                if (pending != null && !pending.equals(d.getDeviceName())) {
                    BLog.log("usb_permission_stale", "dev", d.getDeviceName(), "pending", pending);
                    return;
                }
                b.permissionPending = 0;
                b.pendingPermDevice = null;
                if (!verified) {
                    BLog.log("usb_permission_denied", "dev", d == null ? null : d.getDeviceName(),
                            "hint", "press Start in the app (or replug) to ask again");
                    return;
                }
                main.postDelayed(() -> {
                    if (bridge != b) return;
                    new Thread(() -> {
                        // Device may have re-enumerated during the settle delay; verify it is still in the bus list.
                        if (d != null && um != null && um.getDeviceList().containsKey(d.getDeviceName())) b.onAttached(d);
                        else b.scanUsb();
                    }, "usb-attach").start();
                }, 500);
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                // give the device a moment to settle (USB2 -> USB3 re-enumeration)
                main.postDelayed(() -> {
                    if (bridge != b) return;
                    new Thread(() -> {
                        UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
                        if (d != null && um != null && um.getDeviceList().containsKey(d.getDeviceName())) b.onAttached(d);
                        else b.scanUsb();
                    }, "usb-attach").start();
                }, 500);
            }
        }
    };

    @SuppressWarnings("deprecation")
    private static UsbDevice usbDeviceExtra(Intent i) {
        return Build.VERSION.SDK_INT >= 33
                ? i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                : i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private void stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private static final String EXTRA_PERM_NONCE = "com.crroar.bridge.PERM_NONCE";
    private static final String PERM_NONCE = java.util.UUID.randomUUID().toString();
    private static final java.util.concurrent.atomic.AtomicInteger pendingStopTasks = new java.util.concurrent.atomic.AtomicInteger();

    static void requestPermission(Context ctx, UsbManager usb, UsbDevice d) {
        Intent i = new Intent(ACTION_USB_PERMISSION)
                .setPackage(ctx.getPackageName())
                .putExtra(EXTRA_PERM_NONCE, PERM_NONCE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, i, flags);
        usb.requestPermission(d, pi);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        BLog.init(this);
        CrashRecord.install(this);
        ipcMessenger = new Messenger(new Handler(Looper.getMainLooper(), this::handleIpcMessage));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        if (intent == null) {
            BLog.log("service_null_intent");
            if (bridge == null && !starting && !stopping) stopSelfResult(latestStartId);
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (action == null) action = ACTION_START;
        commands++;                              // main thread only; the flags below change in this same message
        if (ACTION_STOP.equals(action)) {
            // Stop the bridge on the serialized lifecycle thread, not in onDestroy: joining it there blocked
            // the main thread for as long as the teardown took. Keep foreground and stopping=true until b.stop()
            // actually completes so URB drain finishes cleanly and a fast Start queues behind it on bridgeExec.
            lastNotif = null;
            starting = false;
            startGen++;                          // invalidate any queued start completion
            final Bridge b = bridge;
            bridge = null;                       // the UI and the USB receiver see "off" right away
            main.removeCallbacks(ipcTick);
            sendSnapToFallbackMirror();
            MirrorClient.onBridgeStopped(this);
            if (b == null) {
                if (!stopping) {
                    releaseLocks();
                    stopForegroundCompat();
                    stopSelfResult(latestStartId);
                }
                return START_NOT_STICKY;
            }
            stopping = true;
            pendingStopTasks.incrementAndGet();
            final int myStopGen = ++stopGen;
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
            final Runnable slowWarn = () -> {
                if (!done.get()) BLog.log("bridge_stop_slow", "waited_ms", 3000);
            };
            main.postDelayed(slowWarn, 3000);
            bridgeExec.execute(() -> {
                try {
                    b.stop();
                } finally {
                    done.set(true);
                    int remStops = pendingStopTasks.decrementAndGet();
                    if (remStops <= 0 && destroyed) stopping = false;
                    main.post(() -> {
                        main.removeCallbacks(slowWarn);
                        if (stopGen == myStopGen && pendingStopTasks.get() <= 0) stopping = false;
                        if (destroyed) return;
                        MirrorClient.pushBridgeSnapIfBound(BridgeService.this);
                        if (bridge == null && !starting && !stopping) {
                            releaseLocks();
                            stopForegroundCompat();
                            stopSelfResult(latestStartId);
                        }
                    });
                }
            });
            return START_NOT_STICKY;
        }
        if (!goForeground()) {                   // first: startForegroundService() requires it even for an ignored Start
            if (bridge == null && !starting && !stopping) stopSelfResult(latestStartId);
            return START_NOT_STICKY;
        }
        if (stopping) {                          // Stop still finishing: let it finish, then start cleanly if still idle
            BLog.log("start_queued", "why", "waiting for stop to finish");
        }
        if (bridge == null) {
            Bridge b;
            try {
                acquireLocks();
                registerUsb();
                b = new Bridge(this);
            } catch (RuntimeException e) {
                BLog.log("bridge_construct_failed", "err", String.valueOf(e));
                if (receiverRegistered) {
                    try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
                    receiverRegistered = false;
                }
                releaseLocks();
                stopForegroundCompat();
                stopSelfResult(latestStartId);
                return START_NOT_STICKY;
            }
            bridge = b;
            starting = true;
            final int myStartGen = ++startGen;
            bridgeExec.execute(() -> {
                boolean failed = false;
                try {
                    if (bridge != b) return;     // stopped before start even ran
                    b.start();
                } catch (Throwable e) {
                    failed = true;
                    // Bridge.start already stopped what it started and put the reason in the dashboard's events
                    BLog.log("bridge_start_failed", "err", String.valueOf(e));
                    if (e instanceof Error && !(e instanceof OutOfMemoryError)) throw (Error) e;
                } finally {
                    final boolean startFailed = failed;
                    main.post(() -> {
                        if (startFailed && bridge == b) bridge = null;
                        if (startGen == myStartGen) starting = false;
                        if (destroyed) return;
                        if (bridge == b && !startFailed) {
                            MirrorClient.onBridgeStarted(BridgeService.this);
                            sendSnapToFallbackMirror();
                            if (fallbackMirrorReply != null) {
                                main.removeCallbacks(ipcTick);
                                main.postDelayed(ipcTick, 1000);
                            }
                        } else if (bridge == null && !starting && !stopping) {
                            releaseLocks();
                            stopForegroundCompat();
                            stopSelfResult(latestStartId);
                        }
                    });
                }
            });
        } else {
            final Bridge b = bridge;
            new Thread(b::scanUsb, "usb-rescan").start();
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, BridgeService.class).setAction(ACTION_STOP);
        PendingIntent ps = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("CR-ROAR")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Stop", ps).build())
                .build();
    }

    private String lastNotif;

    /** Live one-line summary in the notification ("Streaming 15/15/15 fps · Wi-Fi Direct · 1 PC"). */
    private final Runnable notifTick = new Runnable() {
        @Override
        public void run() {
            Bridge b = bridge;
            if (b == null) return;
            String t = b.dash.snap.notif;
            if (t != null && !t.equals(lastNotif)) {
                lastNotif = t;
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(NOTIF_ID, buildNotification(t));
            }
            main.postDelayed(this, 2000);
        }
    };

    private boolean goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "CR-ROAR bridge", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = buildNotification(lastNotif != null ? lastNotif : "Starting…");
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTIF_ID, n);
        } catch (RuntimeException e) {
            BLog.log("foreground_start_failed", "err", String.valueOf(e));
            return false;
        }
        main.removeCallbacks(notifTick);
        main.postDelayed(notifTick, 2000);
        return true;
    }

    private synchronized void acquireLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                if (mcLock == null) {
                    mcLock = wm.createMulticastLock("CRROAR");
                    mcLock.setReferenceCounted(false);
                }
                if (!mcLock.isHeld()) mcLock.acquire();
                if (wifiLock == null) {
                    @SuppressWarnings("deprecation")
                    int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "CRROAR");
                    wifiLock.setReferenceCounted(false);
                }
                if (!wifiLock.isHeld()) wifiLock.acquire();
            }
        } catch (Exception e) {
            BLog.log("wifi_locks_failed", "err", String.valueOf(e));
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CRROAR:bridge");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) wakeLock.acquire();
            }
        } catch (Exception e) {
            BLog.log("wake_lock_failed", "err", String.valueOf(e));
        }
        BLog.log("locks_acquired",
                "multicast", mcLock != null && mcLock.isHeld(),
                "wifi_low_latency", wifiLock != null && wifiLock.isHeld(),
                "wake", wakeLock != null && wakeLock.isHeld());
    }

    private synchronized void releaseLocks() {
        try { if (mcLock != null && mcLock.isHeld()) mcLock.release(); } catch (Exception ignored) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
        mcLock = null;
        wifiLock = null;
        wakeLock = null;
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")   // the flag is passed on 33+, where it exists
    private void registerUsb() {
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(ACTION_USB_PERMISSION);
        // NOT_EXPORTED: the system's USB attach/detach broadcasts and our own permission PendingIntent still arrive;
        // other apps can no longer send a fake USB_PERMISSION result
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbReceiver, f);
        receiverRegistered = true;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (activeInstance == this) activeInstance = null;
        startGen++;
        stopGen++;
        main.removeCallbacksAndMessages(null);
        Bridge b = bridge;
        bridge = null;
        sendSnapToFallbackMirror();
        fallbackMirrorReply = null;
        MirrorClient.onFallbackMirrorCleared();
        MirrorClient.onBridgeStopped(this);
        if (b != null) {
            stopping = true;
            pendingStopTasks.incrementAndGet();
            java.util.concurrent.Future<?> f = bridgeExec.submit(() -> {
                try {
                    b.stop();
                } finally {
                    if (pendingStopTasks.decrementAndGet() <= 0) stopping = false;
                }
            });
            try { f.get(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) { }
        }
        if (receiverRegistered) {
            try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
            receiverRegistered = false;
        }
        releaseLocks();
        BLog.log("service_destroyed");
        starting = false;
        if (pendingStopTasks.get() <= 0) stopping = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return ipcMessenger != null ? ipcMessenger.getBinder() : null;
    }
}
