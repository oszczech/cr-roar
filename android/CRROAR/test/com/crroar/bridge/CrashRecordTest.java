package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The crash record: what survives a crash, that nothing private does, and how the report tells it. */
public class CrashRecordTest {
    private static final long T0 = 1_762_000_000_000L;   // app start
    private static final long MIN = 60_000L;

    private static Dash.Snap streamingOnP2p() {
        Dash.Snap s = new Dash.Snap();
        s.running = true;
        s.hero = Dash.STREAMING;
        s.advertise = "p2p";
        s.fpsMode = "max";
        s.modelName = "CR-Scan Otter";
        s.scannerModel = "CR-Scan Otter";
        s.scannerFw = "1.2.2";
        s.scannerSn = "BCA000000X1";
        s.scanner = true;
        s.usbSuper = true;
        s.p2pFreq = 5180;
        s.p2pSsid = "DIRECT-SB-CRROAR-6C79";
        s.p2pPass = "secretpass1";
        s.staConnected = true;
        s.staSsid = "MyHomeNetwork";
        s.soc = "Google Tensor G5";
        return s;
    }

    private static SessionStats streamed() {
        SessionStats ss = new SessionStats();
        ss.startMs = T0 + 2 * MIN;
        ss.streamMs = 8 * MIN;
        ss.streamingMsPer[0] = 8 * MIN;
        ss.sent[0] = 13_488;
        ss.captured[0] = 13_500;
        ss.reqFps[0] = 30;
        ss.poweredMs = 10 * MIN;
        ss.usbDetach.set(1);
        ss.detachStreaming.set(1);
        ss.charger = "USB-C PD or hub";
        for (int i = 0; i < 50; i++) ss.frameAge.add(20_000);
        return ss;
    }

    @Test
    public void scrubsAddressesAndSecrets() {
        List<String> secrets = Arrays.asList("MyHomeNetwork", "DIRECT-SB-CRROAR-6C79", null, "ab");
        assertEquals("PC connected (<IP> via Wi-Fi Direct)",
                CrashRecord.scrub("PC connected (192.168.49.224 via Wi-Fi Direct)", secrets));
        assertEquals("Joined <hidden>", CrashRecord.scrub("Joined MyHomeNetwork", secrets));
        assertEquals("IR dropped to half rate", CrashRecord.scrub("IR dropped to half rate", secrets));
        assertEquals("fw 1.2.2", CrashRecord.scrub("fw 1.2.2", secrets));   // a version is not an address
    }

    @Test
    public void errorNamesTheAppsFramesNotTheMessage() {
        Exception cause = new java.net.SocketException("connect to 192.168.10.5 failed");
        IllegalStateException e = new IllegalStateException("stream for MyHomeNetwork", cause);
        e.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("java.util.ArrayList", "get", "ArrayList.java", 437),
                new StackTraceElement("com.crroar.bridge.RtspServer", "run", "RtspServer.java", 512),
                new StackTraceElement("com.crroar.bridge.Bridge", "start", "Bridge.java", 200)});
        String err = CrashRecord.error(e);
        assertEquals("IllegalStateException at RtspServer.run:512 ← Bridge.start:200 (cause: SocketException)", err);
        assertNull(CrashRecord.error(null));
    }

    @Test
    public void aRunSurvivesTheRoundTripWithoutSecrets() throws Exception {
        Dash.Snap s = streamingOnP2p();
        List<Object[]> ev = new ArrayList<>();
        ev.add(new Object[]{T0 + 10 * MIN - 40_000, "IR dropped to half rate (link saturated)"});
        ev.add(new Object[]{T0 + 2 * MIN, "Streaming started"});
        JSONObject j = CrashRecord.toJson(4242, T0, T0 + 10 * MIN, s, streamed(), ev, "IllegalStateException at RtspServer.run:512");
        String raw = j.toString();
        for (String secret : new String[]{"BCA000000X1", "MyHomeNetwork", "DIRECT-SB-CRROAR-6C79", "secretpass1"})
            assertFalse(secret + " in " + raw, raw.contains(secret));

        CrashRecord.Run r = CrashRecord.fromJson(new JSONObject(raw));
        assertEquals(4242, r.pid);
        assertEquals(T0, r.appStartMs);
        assertEquals("p2p", r.snap.advertise);
        assertEquals("CR-Scan Otter", r.snap.modelName);
        assertEquals(8 * MIN, r.stats.streamMs);
        assertEquals(30, r.stats.reqFps[0]);
        assertEquals(1, r.stats.detachStreaming.get());
        assertEquals(50, r.stats.frameAge.count());
        assertEquals(20.0, r.stats.frameAge.avgMs(), 0.001);
        assertEquals(2, r.eventMs.length);
        assertEquals("Streaming started", r.eventText[1]);
        assertEquals("IllegalStateException at RtspServer.run:512", r.error);
    }

    @Test
    public void saysWhatTheRunWasDoing() {
        CrashRecord.Run r = new CrashRecord.Run();
        r.snap = streamingOnP2p();
        assertEquals("streaming to a PC over Wi-Fi Direct", CrashRecord.doing(r));
        r.snap.hero = Dash.READY;
        assertEquals("the bridge was on over Wi-Fi Direct, waiting for a PC", CrashRecord.doing(r));
        r.snap.advertise = "local";
        r.snap.hero = Dash.STREAMING;
        assertEquals("streaming to the CrealityScan app on the phone", CrashRecord.doing(r));
        r.snap.running = false;
        assertEquals("the bridge was off", CrashRecord.doing(r));
    }

    @Test
    public void handlesCauseCyclesAndIpv6ZoneIds() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        String err = CrashRecord.error(a);
        assertTrue(err.startsWith("RuntimeException"));
        String scrubbed = CrashRecord.scrub("peer fe80::1a2b:3c4d%p2p-wlan0-0 failed", java.util.Collections.emptyList());
        assertEquals("peer <IP> failed", scrubbed);
    }
}
