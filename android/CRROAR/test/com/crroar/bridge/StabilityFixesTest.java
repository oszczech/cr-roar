package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Saved settings and the log file must recover from damage and storage errors. */
public class StabilityFixesTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private File map() { return new File(tmp.getRoot(), "stream_map.json"); }
    private File bad() { return new File(tmp.getRoot(), "stream_map.bad.json"); }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void write(File f, String s) throws IOException {
        Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void saveKeepsOtherKeysAndNullRemovesOne() throws Exception {
        Bridge.mergeStreamMap(tmp.getRoot(), "fps_mode", "boost");
        Bridge.mergeStreamMap(tmp.getRoot(), "capture_queue", 6);
        JSONObject returned = Bridge.mergeStreamMap(tmp.getRoot(), "advertise", "p2p");
        JSONObject saved = new JSONObject(read(map()));
        assertEquals("boost", saved.getString("fps_mode"));
        assertEquals(6, saved.getInt("capture_queue"));
        assertEquals("p2p", saved.getString("advertise"));
        assertEquals(saved.toString(), returned.toString());

        Bridge.mergeStreamMap(tmp.getRoot(), "advertise", null);
        saved = new JSONObject(read(map()));
        assertFalse(saved.has("advertise"));
        assertEquals("boost", saved.getString("fps_mode"));
        assertFalse("nothing was damaged", bad().exists());
        assertEquals("no temporary files left", 1, tmp.getRoot().list().length);
    }

    @Test
    public void damagedFileNoLongerBlocksSavingAndIsKept() throws Exception {
        for (String damaged : new String[]{"{\"fps_mode\":\"smo", "\0\0\0\0", "not json"}) {
            write(map(), damaged);
            Bridge.mergeStreamMap(tmp.getRoot(), "advertise", "p2p");
            assertEquals("p2p", new JSONObject(read(map())).getString("advertise"));
            assertEquals("the damaged file is kept", damaged, read(bad()));
        }
    }

    @Test
    public void emptyFileNoLongerBlocksSaving() throws Exception {
        write(map(), "");
        Bridge.mergeStreamMap(tmp.getRoot(), "advertise", "p2p");
        assertEquals("p2p", new JSONObject(read(map())).getString("advertise"));
        assertFalse(bad().exists());
    }

    @Test
    public void unreadableFileIsNotReplaced() throws Exception {
        assertTrue(map().mkdir());       // can't be read as a file
        try {
            Bridge.mergeStreamMap(tmp.getRoot(), "advertise", "p2p");
            fail("must report the error");
        } catch (IOException expected) {
            assertTrue(map().isDirectory());
        }
    }

    @Test
    public void logFileIsOpenedAgainAfterAFailedRotation() throws Exception {
        Field file = BLog.class.getDeclaredField("file"), writer = BLog.class.getDeclaredField("writer"),
                last = BLog.class.getDeclaredField("lastReopenNs");
        Method writeLine = BLog.class.getDeclaredMethod("writeLine", String.class);
        for (java.lang.reflect.AccessibleObject o : new java.lang.reflect.AccessibleObject[]{file, writer, last, writeLine})
            o.setAccessible(true);
        Object file0 = file.get(null), writer0 = writer.get(null);
        try {
            writer.set(null, null);      // what a failed rotation leaves behind
            last.setLong(null, 0);
            file.set(null, new File(tmp.getRoot(), "missing/bridge.jsonl"));
            writeLine.invoke(null, "lost");
            assertNull("storage still not writable", writer.get(null));

            File log = new File(tmp.getRoot(), "bridge.jsonl");
            write(log, "earlier\n");
            file.set(null, log);
            writeLine.invoke(null, "too soon");
            assertNull("tried again at most every 5 s", writer.get(null));
            last.setLong(null, System.nanoTime() - 6_000_000_000L);
            writeLine.invoke(null, "back");
            ((Writer) writer.get(null)).close();
            assertEquals("earlier\nback\n", read(log));
        } finally {
            file.set(null, file0);
            writer.set(null, writer0);
            last.setLong(null, 0);
        }
    }

    /** Feeds colour frames of 40 bytes, one transfer each, and returns how many come out. */
    private static int colourFrames(byte[]... frames) throws Exception {
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "MJPG";
        p.width = 64;
        p.height = 48;
        p.fps = 30;
        UvcCapture c = new UvcCapture(null, new UsbDesc.Vs(), p, 50, false);
        c.maxPayload = c.xferSize = c.chunk = 512;
        c.frameCap = 1024;
        int n = 0;
        for (int i = 0; i < frames.length; i++) {
            byte[] x = new byte[2 + frames[i].length];
            x[0] = 2;
            x[1] = (byte) (0x80 | (i & 1) | 0x02);         // EOH, frame id, end of frame
            System.arraycopy(frames[i], 0, x, 2, frames[i].length);
            c.feed(java.nio.ByteBuffer.wrap(x), x.length);
            UvcCapture.Frame f = c.take(0);        // before the next one needs a buffer
            if (f != null) {
                n++;
                c.release(f);
            }
        }
        return n;
    }

    @Test
    public void colourFrameWithoutItsStartIsDroppedOnlyWhenTheScannerNormallySendsOne() throws Exception {
        byte[] whole = new byte[40], tail = new byte[40];
        whole[0] = (byte) 0xFF;
        whole[1] = (byte) 0xD8;
        assertEquals("the frame that lost its start is left out", 2, colourFrames(whole, tail, whole));
        assertEquals("a scanner that never sends the start marker is not affected", 3, colourFrames(tail, tail, tail));
    }

    @Test
    public void phoneHotspotCountsAsWifi() {
        for (String n : new String[]{"wlan0", "wlan1", "ap_br_wlan1", "ap_br_softap0", "softap0", "swlan0", "ap0"}) {
            assertEquals(n, "wifi", Gvcp.kind(n));
            assertTrue(n, Gvcp.allowedKind("wifi", Gvcp.kind(n)));
            assertFalse(n, Gvcp.allowedKind("p2p", Gvcp.kind(n)));
            assertFalse(n, Gvcp.allowedKind("eth", Gvcp.kind(n)));
        }
        for (String n : new String[]{"rmnet0", "bt-pan", "tun0", "lo", "apcli0", "dummy0"}) assertEquals(n, "other", Gvcp.kind(n));

        Dash.Snap s = new Dash.Snap();
        assertFalse("no Wi-Fi, no hotspot", s.wifiUsable());
        s.lanIp = "10.0.0.1";
        assertTrue("hotspot only", s.wifiUsable());
        assertTrue(MainActivity.advLabel("wifi", s).contains("hotspot"));
        s.staConnected = true;
        s.staSsid = "Home";
        assertEquals("Home (Wi-Fi) · 10.0.0.1", MainActivity.advLabel("wifi", s));
    }

    @Test
    public void wifiDirectKeepsTryingUnlessThePhoneHasNone() {
        final int error = 0, unsupported = 1, busy = 2;
        assertEquals(3000, P2pGroup.retryDelayMs(0, busy));
        assertEquals(3000, P2pGroup.retryDelayMs(4, error));
        assertEquals(30_000, P2pGroup.retryDelayMs(5, busy));
        assertEquals(30_000, P2pGroup.retryDelayMs(500, error));
        assertEquals("gives up", -1, P2pGroup.retryDelayMs(5, unsupported));
        assertTrue(P2pGroup.retriesItself("failed(2)"));
        assertTrue(P2pGroup.retriesItself("failed(0)"));
        assertTrue("tried a few more times before it becomes \"unsupported\"", P2pGroup.retriesItself("failed(1)"));
        for (String st : new String[]{null, "up", "failed(settings)", "no permission", "unsupported"})
            assertFalse(String.valueOf(st), P2pGroup.retriesItself(st));
    }

    @Test
    public void heatWarningOnlyWhenAndroidSlowsThePhone() {
        for (int t = -1; t <= 2; t++) assertNull(Dash.heatWarning(t));
        assertTrue(Dash.heatWarning(3).contains("hot"));
        for (int t = 4; t <= 6; t++) assertTrue(Dash.heatWarning(t).contains("overheating"));
    }
}
