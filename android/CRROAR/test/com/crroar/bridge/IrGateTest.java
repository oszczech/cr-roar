package com.crroar.bridge;

import static org.junit.Assert.assertEquals;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Paired IR decimation keeps every light type when frames alternate them (issue #57). */
public class IrGateTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private int[] run(int k, int[] lights, int frames) throws Exception {
        File dir = tmp.newFolder();
        Files.write(new File(dir, "stream_map.json").toPath(),
                ("{\"ir_decimation\": " + k + "}").getBytes(StandardCharsets.UTF_8));
        IrGate g = new IrGate(dir);
        int[] kept = new int[9];                                          // per light type, [8] = all
        for (int i = 0; i < frames; i++) {
            int light = lights[i % lights.length];
            long ts = 1_000_000L + i * 11_111L;                           // 90 fps
            if (g.admit(ts, 90, light)) {
                if (light >= 0) kept[light]++;
                kept[8]++;
            }
        }
        return kept;
    }

    @Test
    public void halfRateKeepsBothLaserPatterns() throws Exception {
        int[] kept = run(2, new int[]{3, 4}, 900);
        assertEquals(225, kept[3]);                  // was 450 of type 3 and none of type 4
        assertEquals(225, kept[4]);
    }

    @Test
    public void thirdRateKeepsBothLaserPatterns() throws Exception {
        int[] kept = run(3, new int[]{3, 4}, 900);
        assertEquals(150, kept[3]);
        assertEquals(150, kept[4]);
    }

    @Test
    public void untaggedFramesStillDecimateEvenly() throws Exception {
        assertEquals(450, run(2, new int[]{-1}, 900)[8]);
        assertEquals(300, run(3, new int[]{-1}, 900)[8]);
    }

    @Test
    public void resetClearsDecimationBetweenScans() throws Exception {
        File dir = tmp.newFolder();
        IrGate g = new IrGate(dir);
        assertEquals(1, g.k());
        g.report(8556, 100, 0);
        g.report(8556, 200, 50); // 50% drops -> k steps up to 2
        assertEquals(2, g.k());
        g.reset();
        assertEquals(1, g.k());
        assertEquals(-1, g.recoverInMs());
    }

    @Test
    public void sixtyFpsRationalSlotMathHasNoDrift() throws Exception {
        File dir = tmp.newFolder();
        Files.write(new File(dir, "stream_map.json").toPath(),
                "{\"ir_decimation\": 2}".getBytes(StandardCharsets.UTF_8));
        IrGate g = new IrGate(dir);
        int kept = 0;
        for (int i = 0; i < 600; i++) {
            long ts = 1_000_000L + (i * 1_000_000L) / 60;
            if (g.admit(ts, 60, -1)) kept++;
        }
        assertEquals(300, kept);
    }

    @Test
    public void recoveryRequiresAllActiveIrPortsToBeClean() throws Exception {
        File dir = tmp.newFolder();
        IrGate g = new IrGate(dir);
        long[] now = {10_000L};
        g.clock = () -> now[0];

        // Baseline both IR eyes
        g.report(8556, 40, 0, 10, 5, false);
        g.report(8557, 40, 0, 10, 5, false);

        // Eye 8557 drops frames -> k steps up to 2
        now[0] += 1000;
        g.report(8556, 80, 0, 15, 6, false);
        g.report(8557, 80, 12, 80, 90, false);
        assertEquals(2, g.k());

        // Wait past holdMs (5 s): 8557 still has a non-clean report (1 drop, below step-up to k=3)
        // while 8556 is clean -> must NOT oscillate back to 1 while partner port is not clean.
        now[0] += 6000;
        g.report(8557, 120, 13, 60, 40, false);
        g.report(8556, 120, 0, 10, 4, false);
        assertEquals("clean port must not recover while partner port is still dropping", 2, g.k());

        // Only 1 s after 8557's drop: must still wait a full continuous holdMs clean dwell.
        now[0] += 1000;
        g.report(8557, 160, 13, 15, 5, false);
        assertEquals("must require full continuous clean dwell after drop", 2, g.k());

        // After full holdMs clean dwell with both ports clean -> recovers smoothly to 1
        now[0] += 5000;
        g.report(8556, 200, 0, 10, 4, false);
        g.report(8557, 200, 13, 15, 5, false);
        assertEquals(1, g.k());
    }

    @Test
    public void proactiveWritePressureTriggersBeforeDrops() throws Exception {
        File dir = tmp.newFolder();
        IrGate g = new IrGate(dir);
        long[] now = {20_000L};
        g.clock = () -> now[0];

        g.report(8556, 40, 0, 10, 5, false);
        now[0] += 1000;
        // First saturated 1 s window: no immediate overreaction
        g.report(8556, 80, 0, 85, 80, false);
        assertEquals(1, g.k());

        // Second consecutive saturated 1 s window: proactively decimates to k=2 before queue overflows
        now[0] += 1000;
        g.report(8556, 120, 0, 88, 95, false);
        assertEquals(2, g.k());
    }

    @Test
    public void adaptiveJpegQualityStepsDownBeforeDecimatingFpsAndRecovers() throws Exception {
        File dir = tmp.newFolder();
        IrGate g = new IrGate(dir);
        long[] now = {30_000L};
        g.clock = () -> now[0];

        assertEquals(97, g.jpegQualityFor(97));
        g.report(8556, 20, 0, 10, 5, true);
        g.report(8557, 20, 0, 10, 5, true);

        // Step 1: 97 -> 94, framerate stays full (k == 1)
        now[0] += 1000;
        g.report(8556, 40, 4, 80, 70, true);
        assertEquals(1, g.k());
        assertEquals(94, g.jpegQualityFor(97));

        // Step 2 (after 2.5 s cooldown): 94 -> 90, k still 1
        now[0] += 3000;
        g.report(8556, 60, 8, 85, 75, true);
        assertEquals(1, g.k());
        assertEquals(90, g.jpegQualityFor(97));

        // Step 3: 90 -> 86, k still 1
        now[0] += 3000;
        g.report(8556, 80, 12, 85, 75, true);
        assertEquals(1, g.k());
        assertEquals(86, g.jpegQualityFor(97));

        // Step 4: quality already at floor -> now k steps up to 2
        now[0] += 3000;
        g.report(8556, 100, 16, 85, 75, true);
        assertEquals(2, g.k());
        assertEquals(86, g.jpegQualityFor(97));

        // Recovery: k recovers to 1 first (preserving framerate), then quality climbs back up
        now[0] += 6000;
        g.report(8557, 100, 0, 10, 4, true);
        g.report(8556, 120, 16, 10, 4, true);
        assertEquals(1, g.k());
        assertEquals(86, g.jpegQualityFor(97));

        now[0] += 6000;
        g.report(8557, 120, 0, 10, 4, true);
        g.report(8556, 140, 16, 10, 4, true);
        assertEquals(90, g.jpegQualityFor(97));

        // reset() restores full quality and full rate
        g.reset();
        assertEquals(1, g.k());
        assertEquals(97, g.jpegQualityFor(97));
    }
}
