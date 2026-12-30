package com.crroar.bridge;

import android.content.Context;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** JSONL-ish log: logcat (tag CRROAR), async buffered files/bridge.jsonl (or mirror.jsonl in :mirror) and an in-memory ring for the UI. */
public final class BLog {
    public static final String TAG = "CRROAR";
    private static final long MAX_FILE = 8L << 20;
    private static final long MAX_MIRROR_FILE = 4L << 20;
    private static final int RING = 300;
    private static final int QUEUE_CAP = 2048;
    private static final ArrayDeque<String> ring = new ArrayDeque<>();
    /**
     * Scanner setup lines, kept after they leave the ring because they matter most in a report: the newest line
     * per kind (per interface for usb_vs_modes, see LogExport.PINNED_KINDS), in the order they were first logged.
     */
    private static final Map<String, String> pinned = new LinkedHashMap<>();
    private static final Object RING_LOCK = new Object();
    /** Guards log file rotation against concurrent LogExport zip reads. */
    static final Object FILE_LOCK = new Object();
    private static final Object FLUSH_SENTINEL = new Object();
    private static final ArrayBlockingQueue<Object> writeQueue = new ArrayBlockingQueue<>(QUEUE_CAP);
    private static final AtomicLong seq = new AtomicLong();
    private static final AtomicLong droppedLines = new AtomicLong();
    private static File file;
    private static String fileName = "bridge.jsonl";
    private static String rotatedName = "bridge.1.jsonl";
    private static long maxFileBytes = MAX_FILE;
    private static Writer writer;
    private static long written, lastReopenNs, lastRotateFailNs = Long.MIN_VALUE;
    private static volatile Thread writerThread;
    private static final SimpleDateFormat HMS = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static long lastSec = -1;
    private static String lastHms = "";

    private BLog() {}

    /** Monotonic log sequence number: lets the UI skip rebuilding the raw-log view when nothing changed. */
    static long seq() {
        return seq.get();
    }

    static String activeFileName() {
        return fileName;
    }

    static String rotatedFileNameFor(String name) {
        if (name == null || name.isEmpty()) return "bridge.1.jsonl";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + ".1" + name.substring(dot) : name + ".1";
    }

    public static synchronized void init(Context ctx) {
        init(ctx, "bridge.jsonl");
    }

    static synchronized void init(Context ctx, String targetFileName) {
        if (writerThread != null) return;
        String chosen = (targetFileName == null || targetFileName.isEmpty()) ? "bridge.jsonl" : targetFileName;
        File dir = ctx.getFilesDir();
        synchronized (FILE_LOCK) {
            fileName = chosen;
            rotatedName = rotatedFileNameFor(chosen);
            maxFileBytes = "bridge.jsonl".equals(chosen) ? MAX_FILE : MAX_MIRROR_FILE;
            file = new File(dir, fileName);
        }
        writerThread = new Thread(BLog::writerLoop, "blog-writer");
        writerThread.setDaemon(true);
        writerThread.setPriority(Thread.MIN_PRIORITY);
        writerThread.start();
    }

    /** Drains queued log lines to disk (up to timeoutMs); called before crash/export snapshots. */
    static void flushSync(long timeoutMs) {
        if (writerThread == null) return;
        boolean interrupted = Thread.interrupted();
        CountDownLatch latch = new CountDownLatch(1);
        try {
            if (!writeQueue.offer(latch, Math.min(timeoutMs, 200), TimeUnit.MILLISECONDS)) return;
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            interrupted = true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void openInitial() {
        synchronized (FILE_LOCK) {
            if (file == null || writer != null) return;
            try {
                if (file.length() > maxFileBytes) rotateFilesLocked();
                written = file.length();
                writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8), 8192);
            } catch (Exception e) {
                Log.e(TAG, "log file", e);
            }
        }
    }

    private static void writerLoop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
        openInitial();
        ArrayList<Object> batch = new ArrayList<>(64);
        while (true) {
            try {
                Object first = writeQueue.take();
                batch.clear();
                batch.add(first);
                writeQueue.drainTo(batch, 63);
                long dropped = droppedLines.getAndSet(0);
                if (dropped > 0) {
                    long now = System.currentTimeMillis();
                    long sec = now / 1000L;
                    int ms = (int) (now - sec * 1000L);
                    String notice = String.format(Locale.US, "{\"t\":%d.%03d,\"kind\":\"log_dropped\",\"count\":%d}", sec, ms, dropped);
                    writeLine(notice);
                }
                boolean wroteAny = false;
                for (int i = 0; i < batch.size(); i++) {
                    Object item = batch.get(i);
                    if (item instanceof String) {
                        writeLine((String) item);
                        wroteAny = true;
                    } else if (item instanceof CountDownLatch) {
                        flushWriter();
                        wroteAny = false;
                        ((CountDownLatch) item).countDown();
                    } else if (item == FLUSH_SENTINEL) {
                        flushWriter();
                        wroteAny = false;
                    }
                }
                if (wroteAny && writeQueue.isEmpty()) flushWriter();
            } catch (InterruptedException ignored) {
                flushWriter();
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    /** The log file could not be reopened after a rotation or write error (storage full, say): try again, at most every 5 s. */
    private static void reopen() {
        long now = System.nanoTime();
        if (file == null || (lastReopenNs != 0 && now - lastReopenNs < 5_000_000_000L)) return;
        lastReopenNs = now;
        synchronized (FILE_LOCK) {
            try {
                writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8), 8192);
                written = file.length();
            } catch (Exception e) {
                Log.e(TAG, "log reopen", e);
            }
        }
    }

    private static void closeWriterOnError() {
        synchronized (FILE_LOCK) {
            if (writer != null) {
                try { writer.close(); } catch (Exception ignored) { }
                writer = null;
            }
        }
    }

    private static void writeLine(String line) {
        if (writer == null) reopen();
        if (writer == null) return;
        try {
            writer.write(line);
            writer.write('\n');
            written += line.getBytes(StandardCharsets.UTF_8).length + 1L;
            if (written > maxFileBytes
                    && (lastRotateFailNs == Long.MIN_VALUE || System.nanoTime() - lastRotateFailNs >= 60_000_000_000L))
                rotate();     // a phone left as a bridge runs for days
        } catch (Exception ignored) {
            closeWriterOnError();
        }
    }

    private static void flushWriter() {
        if (writer == null) return;
        try {
            writer.flush();
        } catch (Exception ignored) {
            closeWriterOnError();
        }
    }

    static boolean isSecretKey(String k) {
        if (k == null) return false;
        String lo = k.toLowerCase(Locale.US);
        if (lo.endsWith("_len") || lo.endsWith("_length")) return false;
        return lo.contains("passphrase") || lo.contains("password") || lo.contains("secret")
                || lo.contains("token") || lo.contains("cookie") || lo.contains("apikey")
                || lo.contains("api_key") || lo.contains("credential") || lo.equals("authorization");
    }

    /** Matches "ssid" keys (including routerSsid/peerSsid/routerssid) while excluding RSSI+D* keys (staRssiDbm, rssiDelta). */
    private static final java.util.regex.Pattern SSID_KEY = java.util.regex.Pattern.compile(
            "(?i)(?!(?-i:(?<=[Rr])ssiD)|(?-i:(?<=r)ssid(?:bm|elta|iff|ata|rop))|(?-i:(?<=R)SSID(?:BM|ELTA|IFF|ATA|ROP)))ssid");

    /** True for secrets plus PII identifiers (SSID/BSSID/serial/MAC/client_list) that must not leak under generic keys. */
    static boolean isPiiKey(String k) {
        if (isSecretKey(k)) return true;
        if (k == null) return false;
        String lo = k.toLowerCase(Locale.US);
        if (lo.endsWith("_len") || lo.endsWith("_length") || lo.equals("vs_sn")) return false;
        return SSID_KEY.matcher(k).find() || lo.contains("bssid") || lo.contains("serial")
                || lo.contains("client_list")
                || lo.equals("sn") || lo.endsWith("_sn")
                || lo.equals("mac") || lo.endsWith("_mac")
                || lo.equals("subdevicesn");
    }

    /** log("kind", "key1", value1, "key2", value2, ...) */
    public static void log(String kind, Object... kv) {
        long now = System.currentTimeMillis();
        long sec = now / 1000L;
        int ms = (int) (now - sec * 1000L);
        StringBuilder js = new StringBuilder(128);
        StringBuilder human = new StringBuilder(128);
        String safeKind = kind == null ? "" : kind;
        js.append("{\"t\":").append(sec).append('.')
          .append((char) ('0' + ms / 100))
          .append((char) ('0' + (ms / 10) % 10))
          .append((char) ('0' + ms % 10))
          .append(",\"kind\":");
        appendJsonString(js, safeKind);
        human.append("kind=").append(safeKind);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String k = String.valueOf(kv[i]);
            Object v = kv[i + 1];
            // logs end up in diagnostic exports: never write secrets (the dashboard still shows the Wi-Fi Direct password)
            if (v != null && isSecretKey(k)) v = "(hidden)";
            js.append(',');
            appendJsonString(js, k);
            js.append(':');
            appendJson(js, v);
            human.append(' ').append(k).append('=').append(v);
        }
        js.append('}');
        String line = js.toString();
        if (BuildConfig.DEBUG) Log.i(TAG, line);
        synchronized (RING_LOCK) {
            if (sec != lastSec) {
                lastSec = sec;
                lastHms = HMS.format(new Date(now));
            }
            String ui = lastHms + " " + human;
            ring.addLast(ui);
            while (ring.size() > RING) ring.removeFirst();
            String pk = LogExport.pinKey(ui);
            if (pk != null) pinned.put(pk, ui);
            seq.incrementAndGet();
        }
        if (writerThread != null && !writeQueue.offer(line)) {
            droppedLines.incrementAndGet();
        }
    }

    private static boolean rotateFilesLocked() {
        File dir = file.getParentFile();
        File old = new File(dir, rotatedName);
        if (file.renameTo(old)) {
            file = new File(dir, fileName);
            return true;
        }
        // Fallback when renameTo cannot replace an existing destination directly
        File prev = new File(dir, rotatedName + ".prev");
        boolean movedOld = old.exists() && old.renameTo(prev);
        if (file.renameTo(old)) {
            if (movedOld) //noinspection ResultOfMethodCallIgnored
                prev.delete();
            file = new File(dir, fileName);
            return true;
        }
        if (movedOld && prev.exists() && !old.exists()) prev.renameTo(old);
        return false;
    }

    /** bridge.jsonl -> bridge.1.jsonl (replacing the older one), then a fresh bridge.jsonl. Called on writerThread only. */
    private static void rotate() {
        synchronized (FILE_LOCK) {
            try {
                if (writer != null) writer.close();
            } catch (Exception ignored) {
            }
            writer = null;
            try {
                boolean rotated = rotateFilesLocked();
                lastRotateFailNs = rotated ? Long.MIN_VALUE : System.nanoTime();
                writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, !rotated), StandardCharsets.UTF_8), 8192);
                written = rotated ? 0 : file.length();
            } catch (Exception e) {
                lastRotateFailNs = System.nanoTime();
                Log.e(TAG, "log rotate", e);
            }
        }
    }

    public static List<String> recent(int n) {
        synchronized (RING_LOCK) {
            List<String> out = new ArrayList<>(ring);
            return out.size() > n ? out.subList(out.size() - n, out.size()) : out;
        }
    }

    /** The scanner setup lines (see LogExport.PINNED_KINDS), as shown in the raw log. */
    public static List<String> pinned() {
        synchronized (RING_LOCK) {
            return new ArrayList<>(pinned.values());
        }
    }

    private static void appendJson(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Double) {
            double d = (Double) v;
            sb.append(Double.isFinite(d) ? d : "null");
        } else if (v instanceof Float) {
            float f = (Float) v;
            sb.append(Float.isFinite(f) ? f : "null");
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof int[]) {
            int[] a = (int[]) v;
            sb.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(a[i]);
            }
            sb.append(']');
        } else {
            appendJsonString(sb, String.valueOf(v));
        }
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    public static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        appendJsonString(sb, s);
        return sb.toString();
    }
}
