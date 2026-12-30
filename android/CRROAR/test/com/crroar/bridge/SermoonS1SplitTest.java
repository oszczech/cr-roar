package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** The Sermoon S1's two IR cameras on one UVC stream: header bytes, the model table and the per-camera split. */
public class SermoonS1SplitTest {
    private static JSONObject doc() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File("../../models/scanners.json").toPath()),
                StandardCharsets.UTF_8));
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** Real S1 headers (issue #57): PTS, then SCR = camera, light type code, ... */
    @Test
    public void scrBytesAreCameraThenLightType() {
        byte[] left = hex("0c0c3105c70aa2c60020dd00"), right = hex("0c0d362ac80aa3c500702801");
        assertEquals(0xA2, UvcCapture.scrByte(left, left.length, 0));
        assertEquals(0xC6, UvcCapture.scrByte(left, left.length, 1));
        assertEquals(0xA3, UvcCapture.tagByte(right, right.length));
        assertEquals(0xC5, UvcCapture.scrByte(right, right.length, 1));
        assertEquals(-1, UvcCapture.scrByte(new byte[]{6, (byte) 0x84, 1, 2, 3, 4}, 6, 1));   // no SCR
    }

    @Test
    public void s1ModelSharesOneInterfaceAndMapsByteOne() throws Exception {
        ScannerModel m = ScannerModel.forPid(doc(), 0x0C06);
        assertTrue(java.util.Arrays.equals(new int[]{0, 0}, m.interfaces.get("ir_l")));
        assertTrue(java.util.Arrays.equals(new int[]{0, 0}, m.interfaces.get("ir_r")));
        assertEquals(Integer.valueOf(0xA2), m.irCameraTag.get("ir_l"));
        assertEquals(Integer.valueOf(0xA3), m.irCameraTag.get("ir_r"));
        assertEquals(Integer.valueOf(3), m.irLightTypes.get(0xC5));
        assertEquals(Integer.valueOf(4), m.irLightTypes.get(0xC6));
        assertEquals(Integer.valueOf(5), m.irLightTypes.get(0xC2));
        assertTrue(ScannerModel.forPid(doc(), 0x0C05).irCameraTag.isEmpty());   // X1: not seen yet
        assertTrue(ScannerModel.forPid(doc(), 0x06A8).irCameraTag.isEmpty());   // Raptor
    }

    /** A capture that hands out queued frames, and counts the ones given back. */
    static final class FakeSource implements FrameSource {
        final LinkedBlockingQueue<UvcCapture.Frame> q = new LinkedBlockingQueue<>();
        volatile int released, closed;
        volatile boolean dead;

        void push(int camera) {
            UvcCapture.Frame f = new UvcCapture.Frame(4);
            f.meta = camera;
            q.add(f);
        }

        @Override public void start() { }
        @Override public UvcCapture.Frame take(long ms) throws InterruptedException { return q.poll(ms, TimeUnit.MILLISECONDS); }
        @Override public void release(UvcCapture.Frame f) { released++; }
        @Override public long framesCaptured() { return 0; }
        @Override public long framesDroppedQueue() { return 0; }
        @Override public long uvcErrors() { return 0; }
        @Override public boolean isDead() { return dead; }
        @Override public void close() { closed++; }
    }

    @Test
    public void eachCameraGetsOnlyItsFramesAndTheLastCloseStopsTheCapture() throws Exception {
        Map<Integer, SharedIrCapture> reg = new HashMap<>();
        FakeSource src = new FakeSource();
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 1600;
        p.height = 1200;
        p.fps = 40;
        int[] made = {0};
        SharedIrCapture.Cam l = SharedIrCapture.open(reg, 0, 0xA2, p, 8, () -> { made[0]++; return src; });
        SharedIrCapture.Cam r = SharedIrCapture.open(reg, 0, 0xA3, p, 8, () -> { made[0]++; return src; });
        assertEquals(1, made[0]);                              // one capture for both cameras
        for (int i = 0; i < 3; i++) { src.push(0xA2); src.push(0xA3); }
        src.push(0xFF);                                        // no such camera: given back
        for (int i = 0; i < 3; i++) {
            assertEquals(0xA2, l.take(1000).meta);
            assertEquals(0xA3, r.take(1000).meta);
        }
        assertNull(l.take(200));

        UsbDesc.Profile other = new UsbDesc.Profile();
        other.fourcc = "GREY";
        other.width = 1280;
        other.height = 800;
        other.fps = 30;
        try {
            SharedIrCapture.open(reg, 0, 0xA3, other, 8, () -> src);
            throw new AssertionError("a second mode on the same stream must be refused");
        } catch (java.io.IOException expected) {
        }

        l.close();
        assertEquals(0, src.closed);
        long t0 = System.nanoTime();
        r.close();
        long closeMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue("last Cam.close() must not deadlock joining pump (took " + closeMs + " ms)", closeMs < 1000);
        assertEquals(1, src.closed);
        assertTrue(reg.isEmpty());
        assertTrue(src.released >= 1);
    }

    @Test(timeout = 5000)
    public void reopensCleanlyAfterCaptureDies() throws Exception {
        Map<Integer, SharedIrCapture> reg = new HashMap<>();
        FakeSource src1 = new FakeSource();
        FakeSource src2 = new FakeSource();
        UsbDesc.Profile p = new UsbDesc.Profile();
        p.fourcc = "GREY";
        p.width = 1600;
        p.height = 1200;
        p.fps = 40;
        SharedIrCapture.Cam c1 = SharedIrCapture.open(reg, 0, 0xA2, p, 4, () -> src1);
        src1.dead = true;
        // Reopening while the previous capture is dead must evict it and start a fresh capture
        SharedIrCapture.Cam c2 = SharedIrCapture.open(reg, 0, 0xA2, p, 4, () -> src2);
        src2.push(0xA2);
        assertEquals(0xA2, c2.take(1000).meta);
        c1.close();
        long t0 = System.nanoTime();
        c2.close();
        long closeMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue("reopened Cam.close() completed promptly (" + closeMs + " ms)", closeMs < 1000);
        assertEquals(1, src2.closed);
        assertTrue(reg.isEmpty());
    }
}
