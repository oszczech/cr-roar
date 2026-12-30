package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** The link between the bridge's process and the Mirror's: rank, stale bridge state, opening time and re-arming. */
public class MirrorLinkTest {
    @Before
    @After
    public void reset() {
        MirrorClient.resetForTest();
        MirrorService.setLatestBridgeSnapForTest(null);
    }

    private static MirrorIpc.BridgeSnap running(long timestampMs) {
        MirrorIpc.BridgeSnap s = new MirrorIpc.BridgeSnap();
        s.bridgeRunning = true;
        s.dash = new Dash.Snap();
        s.activePeer = "192.168.1.20";
        s.recentBroadcastHost = "192.168.1.20";
        s.bridgePeer = "192.168.1.20";
        s.sessionStatsSummary = "stats";
        s.autoMirror = false;
        s.autoMirrorUi = true;
        s.autoMirrorPort = 45678;
        s.showWhenLocked = true;
        s.timestampMs = timestampMs;
        return s;
    }

    private static void assertBridgeGone(MirrorIpc.BridgeSnap s) {
        assertFalse(s.bridgeRunning);
        assertNull(s.dash);
        assertNull(s.activePeer);
        assertNull(s.recentBroadcastHost);
        assertNull(s.bridgePeer);
        assertEquals("stats", s.sessionStatsSummary);
        assertFalse(s.autoMirror);
        assertTrue(s.autoMirrorUi);
        assertEquals(45678, s.autoMirrorPort);
        assertTrue(s.showWhenLocked);
    }

    @Test
    public void anOldLaunchIntentOnlyBringsItsSettings() {
        long now = 1_800_000_000_000L;
        MirrorIpc.BridgeSnap fresh = running(now - 300);
        assertSame("a new launch shows the bridge at once", fresh, MirrorService.seedFor(fresh, null, now));
        assertSame(fresh, MirrorService.seedFor(fresh, running(now - 5000), now));
        assertBridgeGone(MirrorService.seedFor(running(now - 3_600_000), null, now));
        assertNull("what the bridge sent since is newer", MirrorService.seedFor(running(now - 9000), running(now - 1000), now));
    }

    @Test
    public void aBridgeThatWentSilentIsNotShownAsRunning() {
        MirrorIpc.BridgeSnap gone = running(5).withoutBridge();
        assertBridgeGone(gone);
        MirrorService.setLatestBridgeSnapForTest(gone);
        assertFalse(MirrorService.isBridgeRunning());
        assertNull(MirrorService.bridgeDashSnap());
        assertNull("no control peer may filter the PC's broadcasts any more", MirrorService.activeControlPeer());
        assertEquals("stats", MirrorService.sessionStatsSummary());
    }

    @Test
    public void theBridgeKeepsTheRankOfTheMirrorScreenWithoutBeingStarted() {
        assertEquals("must rank with the screen", Context.BIND_IMPORTANT, MirrorService.BRIDGE_RANK_FLAGS & Context.BIND_IMPORTANT);
        assertEquals("must never start the bridge", 0, MirrorService.BRIDGE_RANK_FLAGS & Context.BIND_AUTO_CREATE);
        List<String> calls = new ArrayList<>();
        ServiceConnection[] conn = new ServiceConnection[1];
        Context ctx = new ContextWrapper(null) {
            @Override public boolean bindService(Intent i, ServiceConnection c, int flags) {
                calls.add("bind " + flags);
                conn[0] = c;
                return true;
            }
            @Override public void unbindService(ServiceConnection c) {
                assertSame(conn[0], c);
                calls.add("unbind");
            }
        };
        MirrorService.BridgeRank rank = new MirrorService.BridgeRank(ctx);
        String bind = "bind " + MirrorService.BRIDGE_RANK_FLAGS;
        rank.release();
        rank.hold();
        rank.hold();
        assertEquals(List.of(bind), calls);
        assertNotNull(conn[0]);
        conn[0].onBindingDied(null);     // the bridge was stopped: its next start needs a new binding
        assertEquals(List.of(bind, "unbind", bind), calls);
        rank.release();
        rank.release();
        conn[0].onBindingDied(null);
        assertEquals(List.of(bind, "unbind", bind, "unbind"), calls);
    }

    @Test
    public void aMirrorThatIsStillOpeningKeepsItsLink() {
        MirrorIpc.MirrorStatusSnap idle = new MirrorIpc.MirrorStatusSnap();
        MirrorClient.applyRemoteStatus(idle, 1000);
        assertTrue(MirrorClient.mayUnbindIdle(1000));
        MirrorClient.noteOpening(1000);
        MirrorClient.applyRemoteStatus(idle, 1500);          // first report, before the screen is there
        assertFalse("a slow phone needs more than the usual 3 s", MirrorClient.mayUnbindIdle(5000));
        assertTrue("a screen that never came doesn't keep the process", MirrorClient.mayUnbindIdle(60_000));
        MirrorIpc.MirrorStatusSnap shown = new MirrorIpc.MirrorStatusSnap();
        shown.uiVisible = true;
        MirrorClient.applyRemoteStatus(shown, 6000);
        assertFalse(MirrorClient.mayUnbindIdle(60_000));
        MirrorClient.applyRemoteStatus(idle, 7000);
        assertTrue("shown and closed again: the usual idle time applies", MirrorClient.mayUnbindIdle(10_000));
    }

    private static MirrorIpc.MirrorStatusSnap suppressed(boolean userClosed) {
        MirrorIpc.MirrorStatusSnap s = new MirrorIpc.MirrorStatusSnap();
        s.suppressed = true;
        s.userClosed = userClosed;
        return s;
    }

    @Test
    public void aPcThatComesBackAfterTheRetriesRanOutIsConnectedAtOnce() {
        String pc = "192.168.1.20";
        assertTrue(MirrorClient.shouldAcceptBroadcast(10_000, true, true, false, pc, pc));
        MirrorClient.applyRemoteStatus(suppressed(false), 100_000);     // silent for 90 s: retries gave up
        assertTrue(MirrorClient.shouldAcceptBroadcast(102_000, true, true, false, pc, pc));
    }

    @Test
    public void aPcThatKeepsBroadcastingStaysSuppressed() {
        String pc = "192.168.1.20";
        assertTrue(MirrorClient.shouldAcceptBroadcast(10_000, true, true, false, pc, pc));
        MirrorClient.applyRemoteStatus(suppressed(false), 13_000);
        MirrorClient.applyRemoteStatus(suppressed(false), 14_000);
        for (long t = 14_500; t < 40_000; t += 1000)
            assertFalse(MirrorClient.shouldAcceptBroadcast(t, true, true, false, pc, pc));
        assertTrue("after a pause it is a new session", MirrorClient.shouldAcceptBroadcast(50_000, true, true, false, pc, pc));
    }

    @Test
    public void deviceTransfersLeaveTheMirrorsLogAndAddressesOut() throws Exception {
        for (String f : new String[]{"backup_rules.xml", "data_extraction_rules.xml"}) {
            String xml = new String(Files.readAllBytes(new File("res/xml/" + f).toPath()), StandardCharsets.UTF_8);
            int device = Math.max(0, xml.indexOf("<device-transfer>"));
            for (String path : new String[]{"bridge.jsonl", "mirror.jsonl", "mirror.1.jsonl", "bridge.xml", "mirror.xml"})
                assertTrue(f + " must exclude " + path, xml.indexOf("path=\"" + path + "\"", device) > 0);
        }
    }
}
