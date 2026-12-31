package jp.pirijuggler.fabric.network;

import com.google.gson.JsonObject;
import jp.pirijuggler.common.protocol.Envelope;
import jp.pirijuggler.common.protocol.PacketType;
import jp.pirijuggler.common.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RemoteMachineViewStateTest {
    @Test void skillTargetAndGamesSurviveSnapshotAndSuccessSoundIsOnceOnly(){
        var registry=new RemoteMachineRegistry();var snap=snapshot(7);snap.addProperty("machineType","SKILL_STOP");
        snap.addProperty("gameState","BIG_SPINNING");snap.addProperty("bonusMode","BIG");snap.addProperty("skillRemaining",1);snap.addProperty("skillChallenge","PIERO");
        registry.receive(Envelope.current(PacketType.REMOTE_MACHINE_SNAPSHOT,snap));
        assertNotNull(registry.view(7));assertEquals("symbols/piero.png",registry.view(7).skillChallengeTexture());assertEquals(1,registry.view(7).skillRemaining());
        assertEquals("SYNC",registry.pollAudioEvent().op());
        var sound=id(7);sound.addProperty("spinId",UUID.randomUUID().toString());sound.addProperty("skillChallengeSuccess",true);sound.addProperty("sound","NOTICE");
        registry.receive(Envelope.current(PacketType.REMOTE_MACHINE_SOUND,sound));
        var success=registry.pollAudioEvent();assertNotNull(success);assertEquals(7,success.machineId());assertEquals("PLAY",success.op());assertEquals("notice",success.sound());assertNull(registry.pollAudioEvent());
        snap.addProperty("skillRemaining",3);snap.addProperty("skillChallenge","AUTO");registry.receive(Envelope.current(PacketType.REMOTE_MACHINE_SNAPSHOT,snap));
        assertNull(registry.view(7).skillChallengeTexture());assertEquals(3,registry.view(7).skillRemaining());
        registry.receive(Envelope.current(PacketType.REMOTE_MACHINE_SOUND,sound));assertNull(registry.pollAudioEvent());
        snap.addProperty("skillChallenge","UNKNOWN");registry.receive(Envelope.current(PacketType.REMOTE_MACHINE_SNAPSHOT,snap));assertNull(registry.view(7));
    }
    @Test void snapshotSpinAndStopsProduceTypedPublicView() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snapshot(5)));
        RemoteMachineViewState view = registry.view(5);
        assertNotNull(view);
        assertFalse(view.spinning());
        assertEquals(5, view.machineId());
        assertEquals("NORTH", view.facing());
        assertEquals(12, view.credit());
        assertEquals(3500, view.totalGames());
        assertEquals(14, view.bigCount());
        assertEquals(11, view.regCount());

        String spinId = UUID.randomUUID().toString();
        JsonObject spin = id(5);
        spin.addProperty("spinId", spinId);
        spin.addProperty("animation", "NORMAL");
        spin.addProperty("stoppedMask", 0);
        JsonObject start = new JsonObject();
        start.addProperty("left", 1.0);
        start.addProperty("center", 2.0);
        start.addProperty("right", 3.0);
        spin.add("startPhase", start);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN, spin));
        assertTrue(view.spinning());
        assertEquals(UUID.fromString(spinId), view.spinId());

        now.addAndGet(250_000_000L);
        JsonObject stop = id(5);
        stop.addProperty("spinId", spinId);
        stop.addProperty("reel", "LEFT");
        stop.addProperty("stopIndex", 14);
        stop.addProperty("durationMs", 380);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_STOP, stop));
        assertEquals(14, view.displayStop(0));
        assertEquals(1, view.stoppedMask() & 1);
    }

    @Test void publicNoticeDrivesDeterministicLampOffOnAndBlink() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snapshot(13)));
        RemoteMachineViewState view = registry.view(13);
        assertFalse(view.lampVisible(now.get()));
        JsonObject notice = id(13); notice.addProperty("lamp","ON"); notice.addProperty("pattern","FAST_BLINK_1S");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_NOTICE, notice));
        assertTrue(view.lampVisible(now.get()));
        now.addAndGet(100_000_000L); assertFalse(view.lampVisible(now.get()));
        now.addAndGet(100_000_000L); assertTrue(view.lampVisible(now.get()));
        now.addAndGet(800_000_000L); assertTrue(view.lampVisible(now.get()));
        JsonObject off = id(13); off.addProperty("lamp","OFF"); off.addProperty("pattern","STEADY");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_NOTICE, off));
        assertFalse(view.lampVisible(now.get()));
    }

    @Test void redefineSnapshotImmediatelyReplacesPlacementAndFacing() {
        RemoteMachineRegistry registry = new RemoteMachineRegistry();
        JsonObject first = snapshot(21);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, first));
        assertEquals("NORTH", registry.view(21).facing());
        assertEquals(10, registry.view(21).x());
        JsonObject moved = snapshot(21);
        moved.addProperty("x", 14); moved.addProperty("y", 100); moved.addProperty("z", 0); moved.addProperty("facing", "EAST");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, moved));
        assertEquals(14, registry.view(21).x());
        assertEquals(100, registry.view(21).y());
        assertEquals(0, registry.view(21).z());
        assertEquals("EAST", registry.view(21).facing());
    }

    @Test void resumedSnapshotKeepsStoppedReelsFixedAndOnlyRunsUnstoppedReels() {
        AtomicLong now = new AtomicLong(2_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        JsonObject snap = snapshot(31);
        snap.addProperty("spinning", true);
        snap.addProperty("stoppedMask", 1);
        snap.addProperty("spinId", UUID.randomUUID().toString());
        snap.addProperty("animation", "NORMAL");
        JsonObject phase = new JsonObject(); phase.addProperty("left",4.0); phase.addProperty("center",5.0); phase.addProperty("right",6.0);
        snap.add("startPhase", phase);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        RemoteMachineViewState view = registry.view(31);
        double left = view.phase(0, now.get());
        double center = view.phase(1, now.get());
        now.addAndGet(500_000_000L);
        assertEquals(left, view.phase(0, now.get()), 1e-9);
        assertNotEquals(center, view.phase(1, now.get()), 1e-6);
        assertTrue(view.spinning());
    }

    @Test void resetClearsTypedViewCache() {
        RemoteMachineRegistry registry = new RemoteMachineRegistry();
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snapshot(9)));
        assertEquals(1, registry.viewSnapshot().size());
        registry.reset();
        assertTrue(registry.viewSnapshot().isEmpty());
    }

    @Test void remoteGodBlackoutSurvivesSnapshotAndBarWaitsForVisualStop(){
        AtomicLong now=new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry=new RemoteMachineRegistry(now::get);
        JsonObject snap=snapshot(6);
        snap.addProperty("machineType","JUGGLER_GOD");
        snap.addProperty("godFreeze",true);
        snap.addProperty("gameState","BIG_READY");
        registry.receive(new Envelope(Protocol.VERSION,PacketType.REMOTE_MACHINE_SNAPSHOT,snap));
        RemoteMachineViewState restored=registry.view(6);
        assertTrue(restored.godFreeze());
        assertTrue(restored.godRevealed(0,now.get()));
        assertTrue(restored.godRevealed(1,now.get()));
        assertTrue(restored.godRevealed(2,now.get()));

        JsonObject fresh=snapshot(7);
        fresh.addProperty("machineType","JUGGLER_GOD");
        registry.receive(new Envelope(Protocol.VERSION,PacketType.REMOTE_MACHINE_SNAPSHOT,fresh));
        String spinId=UUID.randomUUID().toString();
        JsonObject spin=id(7);spin.addProperty("spinId",spinId);spin.addProperty("animation","NORMAL");spin.addProperty("godFreeze",true);spin.addProperty("stoppedMask",0);
        JsonObject phase=new JsonObject();phase.addProperty("left",1.0);phase.addProperty("center",2.0);phase.addProperty("right",3.0);spin.add("startPhase",phase);
        registry.receive(new Envelope(Protocol.VERSION,PacketType.REMOTE_MACHINE_SPIN,spin));
        RemoteMachineViewState live=registry.view(7);
        assertTrue(live.godFreeze());assertFalse(live.godRevealed(0,now.get()));

        JsonObject stop=id(7);stop.addProperty("spinId",spinId);stop.addProperty("reel","LEFT");stop.addProperty("stopIndex",14);stop.addProperty("durationMs",380);
        registry.receive(new Envelope(Protocol.VERSION,PacketType.REMOTE_MACHINE_STOP,stop));
        assertFalse(live.godRevealed(0,now.get()));
        now.addAndGet(2_000_000_000L);
        assertTrue(live.godRevealed(0,now.get()));
    }

    @Test void spectatorGodPresentationAlsoReverseAlignsToCenterSevens(){
        AtomicLong nanos=new AtomicLong();
        AtomicLong millis=new AtomicLong(200_000L);
        RemoteMachineRegistry registry=new RemoteMachineRegistry(nanos::get,millis::get);
        JsonObject snap=snapshot(8);
        snap.addProperty("machineType","JUGGLER_GOD");
        snap.addProperty("gameState","BIG_READY");
        snap.addProperty("godPresentationStartMs",200_000L);
        JsonObject stops=snap.getAsJsonObject("displayStops");
        stops.addProperty("left",9);stops.addProperty("center",11);stops.addProperty("right",4);
        registry.receive(new Envelope(Protocol.VERSION,PacketType.REMOTE_MACHINE_SNAPSHOT,snap));
        RemoteMachineViewState view=registry.view(8);
        assertEquals(9,view.phase(0,nanos.get()),1e-9);
        nanos.set(400_000_000L);
        assertEquals(9,view.phase(0,nanos.get()),1e-9);
        nanos.set(800_000_000L);
        assertNotEquals(9,view.phase(0,nanos.get()),1e-6);
        nanos.set(12_700_000_000L);
        assertEquals(3,view.phase(0,nanos.get()),1e-9);
        assertEquals(3,view.phase(1,nanos.get()),1e-9);
        assertEquals(3,view.phase(2,nanos.get()),1e-9);
    }


    @Test void publicNoticeBonusAndRedefineUpdateWorldCabinetStateDeterministically() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        JsonObject snap = snapshot(13);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        RemoteMachineViewState view = registry.view(13);
        assertNotNull(view);
        assertFalse(view.lampVisible(now.get()));
        assertEquals("NONE", view.bonusMode());

        JsonObject notice = id(13);
        notice.addProperty("lamp", "ON");
        notice.addProperty("pattern", "FAST_BLINK_1S");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_NOTICE, notice));
        assertTrue(view.lampVisible(now.get()));
        now.addAndGet(150_000_000L);
        assertFalse(view.lampVisible(now.get()));

        JsonObject bonus = id(13);
        bonus.addProperty("active", true);
        bonus.addProperty("bonusType", "REG");
        bonus.addProperty("count", 4);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_BONUS, bonus));
        assertEquals("REG", view.bonusMode());
        assertEquals(4, view.bonusCount());

        JsonObject moved = snapshot(13);
        moved.addProperty("x", 30);
        moved.addProperty("y", 80);
        moved.addProperty("z", -4);
        moved.addProperty("facing", "EAST");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, moved));
        RemoteMachineViewState redefined = registry.view(13);
        assertEquals(30, redefined.x());
        assertEquals(80, redefined.y());
        assertEquals(-4, redefined.z());
        assertEquals("EAST", redefined.facing());
    }

    @Test void noLcdSpectatorChanceLampBlinksOnOmenEntryOnlyAndSurvivesSnapshot() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        long start = now.get();
        // Omen entry from NORMAL, bonus held: blink during the 700 ms
        // reverse spin, then steady on. A snapshot landing mid-window
        // (the server broadcasts one right after the spin) must not cut
        // the blink short.
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(41, "NORMAL", 0, false)));
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN,
                noLcdSpin(41, "OMEN_WEAK", 32)));
        assertTrue(registry.view(41).lampVisible(start));
        assertFalse(registry.view(41).lampVisible(start + 100_000_000L));
        now.set(start + 250_000_000L);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(41, "OMEN_WEAK", 32, true)));
        assertFalse(registry.view(41).lampVisible(start + 300_000_000L),
                "blink continues after snapshot replacement");
        assertTrue(registry.view(41).lampVisible(start + 400_000_000L));
        assertTrue(registry.view(41).lampVisible(start + 700_000_000L),
                "held bonus stays lit after the entry spin");
        assertTrue(registry.view(41).lampVisible(start + 800_000_000L),
                "no blink during the omen");
        assertTrue(registry.view(41).lampVisible(start + 5_000_000_000L));

        // Omen entry without a held bonus: blink, then off.
        now.set(start);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(42, "NORMAL", 0, false)));
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN,
                noLcdSpin(42, "NORMAL", 0)));
        assertTrue(registry.view(42).lampVisible(start));
        assertFalse(registry.view(42).lampVisible(start + 100_000_000L));
        now.set(start + 250_000_000L);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(42, "OMEN_STRONG", 32, false)));
        assertTrue(registry.view(42).lampVisible(start + 600_000_000L),
                "blink continues after snapshot replacement");
        assertFalse(registry.view(42).lampVisible(start + 700_000_000L),
                "unheld omen leaves the lamp off");
        assertFalse(registry.view(42).lampVisible(start + 2_000_000_000L));

        // Announcement reverse spin from an omen phase: steady, no blink.
        now.set(start);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(43, "OMEN_WEAK", 10, true)));
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN,
                noLcdSpin(43, "AT_RED", 15)));
        for (int ms = 0; ms < 700; ms += 50)
            assertTrue(registry.view(43).lampVisible(start + ms * 1_000_000L),
                    "announcement at " + ms + " ms");

        // Blue-7 stock reverse spin: lamp stays off, no blink.
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(44, "AT_BLUE", 20, false)));
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN,
                noLcdSpin(44, "AT_BLUE", 20)));
        for (int ms = 0; ms < 900; ms += 50)
            assertFalse(registry.view(44).lampVisible(start + ms * 1_000_000L),
                    "blue stock at " + ms + " ms");
    }

    @Test void noLcdSpectatorReverseSpinSurvivesSnapshotReplacement() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        long start = now.get();
        int[] targets = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.targetsForPhase("OMEN_WEAK");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(51, "NORMAL", 0, false)));
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN,
                noLcdSpin(51, "OMEN_WEAK", 32)));
        // Real packet shape: stoppedMask=7 with aligned displayStops,
        // yet the spectator view runs the 700 ms reverse trajectory,
        // starting exactly on the previous rest display (1/2/3).
        assertTrue(registry.view(51).spinning());
        assertEquals(0, registry.view(51).stoppedMask());
        for (int reel = 0; reel < 3; reel++) {
            assertEquals(reel + 1, registry.view(51).phase(reel, start), 1e-9,
                    "no teleport at spin start, reel " + reel);
            double offset = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.startOffset(reel + 1, targets[reel]);
            assertEquals(jp.pirijuggler.fabric.ui.NoLcdReverseMotion.phaseAt(targets[reel], 0.350, offset),
                    registry.view(51).phase(reel, start + 350_000_000L), 1e-9);
        }
        // Snapshot inside the window carries the finished aligned stops
        // with spinning=false; the trajectory must not snap to them.
        now.set(start + 350_000_000L);
        JsonObject snap = noLcdSnapshot(51, "OMEN_WEAK", 32, true);
        JsonObject stops = snap.getAsJsonObject("displayStops");
        stops.addProperty("left", targets[0]);
        stops.addProperty("center", targets[1]);
        stops.addProperty("right", targets[2]);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        for (int reel = 0; reel < 3; reel++) {
            double offset = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.startOffset(reel + 1, targets[reel]);
            assertEquals(jp.pirijuggler.fabric.ui.NoLcdReverseMotion.phaseAt(targets[reel], 0.350, offset),
                    registry.view(51).phase(reel, start + 350_000_000L), 1e-9,
                    "no jump at snapshot, reel " + reel);
            assertEquals(targets[reel], registry.view(51).phase(reel, start + 700_000_000L), 1e-9,
                    "aligned at 700 ms, reel " + reel);
            assertEquals(targets[reel], registry.view(51).phase(reel, start + 2_000_000_000L), 1e-9);
        }
        assertFalse(registry.view(51).lampVisible(start + 300_000_000L), "blink continues");
        assertTrue(registry.view(51).lampVisible(start + 700_000_000L), "held bonus steady on");
    }

    @Test void noLcdSpectatorJoiningMidReverseSpinReconstructsFromSnapshot() {
        AtomicLong now = new AtomicLong(5_000_000_000L);
        AtomicLong wall = new AtomicLong(1_700_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get, wall::get);
        int[] targets = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.targetsForPhase("OMEN_STRONG");
        // Fresh spectator, snapshot 350 ms into the entry reverse spin,
        // bonus not held: mid-trajectory phase, blink, then dark.
        JsonObject snap = noLcdSnapshot(52, "OMEN_STRONG", 32, false);
        JsonObject stops = snap.getAsJsonObject("displayStops");
        stops.addProperty("left", targets[0]);
        stops.addProperty("center", targets[1]);
        stops.addProperty("right", targets[2]);
        snap.addProperty("noLcdReverseStartMs", wall.get() - 350);
        snap.addProperty("noLcdReverseEntry", true);
        snap.addProperty("noLcdReversePhase", "OMEN_STRONG");
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        long start = now.get() - 350_000_000L;
        for (int reel = 0; reel < 3; reel++) {
            assertEquals(jp.pirijuggler.fabric.ui.NoLcdReverseMotion.phaseAt(targets[reel], 0.350),
                    registry.view(52).phase(reel, now.get()), 1e-9, "mid-reverse, reel " + reel);
            assertEquals(targets[reel], registry.view(52).phase(reel, start + 700_000_000L), 1e-9);
        }
        assertFalse(registry.view(52).lampVisible(start + 300_000_000L), "entry blink");
        assertTrue(registry.view(52).lampVisible(start + 400_000_000L), "entry blink");
        assertFalse(registry.view(52).lampVisible(start + 700_000_000L), "unheld: dark after blink");

        // Same snapshot after the window: aligned stops, no replay.
        wall.addAndGet(1_000);
        now.addAndGet(1_000_000_000L);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        for (int reel = 0; reel < 3; reel++)
            assertEquals(targets[reel], registry.view(52).phase(reel, now.get()), 1e-9);
        assertFalse(registry.view(52).lampVisible(now.get()));
    }

    @Test void noLcdSpectatorAnnouncementRunsReverseAndDelaysPhaseLabel() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        long start = now.get();
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(61, "OMEN_WEAK", 10, true)));
        JsonObject spin = noLcdSpin(61, "AT_RED", 15);
        String spinId = spin.get("spinId").getAsString();
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN, spin));
        var view = registry.view(61);
        assertTrue(view.spinning(), "reverse trajectory runs despite stoppedMask=7 on the wire");
        for (int reel = 0; reel < 3; reel++) {
            assertEquals(4, view.phase(reel, start), 1e-9, "starts on previous BAR rest, reel " + reel);
            assertNotEquals(11, view.phase(reel, start + 350_000_000L), 0.5,
                    "not already aligned mid-spin, reel " + reel);
            assertEquals(11, view.phase(reel, start + 700_000_000L), 1e-9,
                    "all reels land together at 700 ms, reel " + reel);
        }
        // The announcement answer (AT_RED) is not readable before the stop.
        assertEquals("OMEN_WEAK", view.noLcdPhaseAt(start + 350_000_000L));
        assertEquals("AT_RED", view.noLcdPhaseAt(start + 700_000_000L));
        // Automatic stops at 700 ms settle the visual mask.
        now.set(start + 700_000_000L);
        for (String reel : new String[]{"LEFT", "CENTER", "RIGHT"}) {
            JsonObject stop = id(61);
            stop.addProperty("spinId", spinId);
            stop.addProperty("reel", reel);
            stop.addProperty("stopIndex", 11);
            stop.addProperty("durationMs", 0);
            stop.addProperty("automatic", true);
            registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_STOP, stop));
        }
        assertEquals(7, view.stoppedMask());
        assertFalse(view.spinning());
        for (int reel = 0; reel < 3; reel++)
            assertEquals(11, view.phase(reel, start + 900_000_000L), 1e-9);
    }

    @Test void noLcdSpectatorEarlyAutomaticStopGlidesInsteadOfSnapping() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get);
        long start = now.get();
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT,
                noLcdSnapshot(62, "OMEN_WEAK", 10, true)));
        JsonObject spin = noLcdSpin(62, "AT_RED", 15);
        String spinId = spin.get("spinId").getAsString();
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SPIN, spin));
        // Automatic stops arrive at 600 ms (spin packet was delayed):
        // reels must glide the last 100 ms, not snap to 11 at once.
        now.set(start + 600_000_000L);
        double[] before = new double[3];
        for (int reel = 0; reel < 3; reel++) before[reel] = registry.view(62).phase(reel, now.get());
        for (String reel : new String[]{"LEFT", "CENTER", "RIGHT"}) {
            JsonObject stop = id(62);
            stop.addProperty("spinId", spinId);
            stop.addProperty("reel", reel);
            stop.addProperty("stopIndex", 11);
            stop.addProperty("durationMs", 0);
            stop.addProperty("automatic", true);
            registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_STOP, stop));
        }
        for (int reel = 0; reel < 3; reel++) {
            assertEquals(before[reel], registry.view(62).phase(reel, start + 600_000_000L), 1e-9,
                    "no snap on early automatic stop, reel " + reel);
            assertEquals(11, registry.view(62).phase(reel, start + 700_000_000L), 1e-9,
                    "landed at 700 ms, reel " + reel);
        }
    }

    @Test void noLcdSnapshotMidReverseShowsPreSpinLampAndBlueIcon() {
        AtomicLong now = new AtomicLong(5_000_000_000L);
        AtomicLong wall = new AtomicLong(1_700_000_000_000L);
        RemoteMachineRegistry registry = new RemoteMachineRegistry(now::get, wall::get);
        long start = now.get() - 350_000_000L;
        // Announcement reverse spin, snapshot 350 ms in, in the exact
        // shape the server generates (NoLcdGame.autoFinish +
        // Session.publicState): post-transition AT_RED / lamp off,
        // pre-spin OMEN_WEAK with 5 games left / lamp on. The spectator
        // must keep the pre-spin display until 700 ms.
        JsonObject snap = noLcdSnapshot(63, "AT_RED", 15, false);
        snap.addProperty("noLcdReverseStartMs", wall.get() - 350);
        snap.addProperty("noLcdReverseEntry", false);
        snap.addProperty("noLcdReversePhase", "AT_RED");
        snap.addProperty("noLcdReverseDisplayedPhase", "OMEN_WEAK");
        snap.addProperty("noLcdReverseDisplayedRemaining", 5);
        snap.addProperty("noLcdReverseDisplayedBlueStockLamp", false);
        snap.addProperty("noLcdReverseDisplayedLampOn", true);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        assertEquals("OMEN_WEAK", registry.view(63).noLcdPhaseAt(now.get()),
                "pre-spin phase held, AT_RED not shown 700 ms early");
        assertTrue(registry.view(63).lampVisible(now.get()), "pre-spin lamp held");
        assertEquals("AT_RED", registry.view(63).noLcdPhaseAt(start + 700_000_000L));
        assertFalse(registry.view(63).lampVisible(start + 700_000_000L));

        // Blue-stock reverse spin, same server shape: post-transition
        // blue icon on / 20 games left, pre-spin icon off / 21 left.
        // The chance lamp is off on both sides of a blue-stock spin
        // (it only lights during an omen with the bonus held).
        snap = noLcdSnapshot(64, "AT_BLUE", 20, false);
        snap.addProperty("noLcdBlueStockLamp", true);
        snap.addProperty("noLcdReverseStartMs", wall.get() - 350);
        snap.addProperty("noLcdReverseEntry", false);
        snap.addProperty("noLcdReversePhase", "AT_BLUE");
        snap.addProperty("noLcdReverseDisplayedPhase", "AT_BLUE");
        snap.addProperty("noLcdReverseDisplayedRemaining", 21);
        snap.addProperty("noLcdReverseDisplayedBlueStockLamp", false);
        snap.addProperty("noLcdReverseDisplayedLampOn", false);
        registry.receive(new Envelope(Protocol.VERSION, PacketType.REMOTE_MACHINE_SNAPSHOT, snap));
        assertFalse(registry.view(64).noLcdBlueStockLampAt(now.get()), "blue icon not early");
        assertFalse(registry.view(64).lampVisible(now.get()));
        assertTrue(registry.view(64).noLcdBlueStockLampAt(start + 700_000_000L));
        assertFalse(registry.view(64).lampVisible(start + 700_000_000L));
    }

    private static JsonObject noLcdSnapshot(int id, String phase, int remaining, boolean lampOn) {
        JsonObject body = snapshot(id);
        int[] aligned = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.targetsForPhase(phase);
        if (aligned != null) {
            JsonObject stops = body.getAsJsonObject("displayStops");
            stops.addProperty("left", aligned[0]);
            stops.addProperty("center", aligned[1]);
            stops.addProperty("right", aligned[2]);
        }
        body.addProperty("machineType", "NO_LCD");
        body.addProperty("lampOn", lampOn);
        body.addProperty("noLcdPhase", phase);
        body.addProperty("noLcdRemaining", remaining);
        body.addProperty("noLcdBlueStockLamp", false);
        return body;
    }

    private static JsonObject noLcdSpin(int id, String phase, int remaining) {
        // Real server packet shape (RemoteMachineSync.publishOwnerPacket
        // over a spin finished in the lever transition): stoppedMask=7
        // and the aligned displayStops are already on the wire.
        JsonObject body = id(id);
        body.addProperty("spinId", UUID.randomUUID().toString());
        body.addProperty("animation", "REVERSE_FAST");
        body.addProperty("stoppedMask", 7);
        int[] aligned = jp.pirijuggler.fabric.ui.NoLcdReverseMotion.targetsForPhase(phase);
        JsonObject display = new JsonObject();
        display.addProperty("left", aligned == null ? 4 : aligned[0]);
        display.addProperty("center", aligned == null ? 8 : aligned[1]);
        display.addProperty("right", aligned == null ? 4 : aligned[2]);
        body.add("displayStops", display);
        JsonObject start = new JsonObject();
        start.addProperty("left", 1.0);
        start.addProperty("center", 2.0);
        start.addProperty("right", 3.0);
        body.add("startPhase", start);
        body.addProperty("noLcdPhase", phase);
        body.addProperty("noLcdRemaining", remaining);
        body.addProperty("noLcdBlueStockLamp", false);
        return body;
    }

    private static JsonObject snapshot(int id) {
        JsonObject body = id(id);
        body.addProperty("world", UUID.randomUUID().toString());
        body.addProperty("worldName", "world");
        body.addProperty("dimension", "minecraft:overworld");
        body.addProperty("x", 10); body.addProperty("y", 64); body.addProperty("z", 20);
        body.addProperty("facing", "NORTH");
        body.addProperty("enabled", true); body.addProperty("occupied", false);
        body.addProperty("gameState", "IDLE");
        JsonObject stops = new JsonObject();
        stops.addProperty("left", 1); stops.addProperty("center", 2); stops.addProperty("right", 3);
        body.add("displayStops", stops);
        body.addProperty("stoppedMask", 7);
        body.addProperty("lampOn", false);
        body.addProperty("credit", 12); body.addProperty("pay", 3);
        body.addProperty("bonusCount", 0); body.addProperty("bonusMode", "NONE");
        body.addProperty("totalGames", 3500); body.addProperty("bigCount", 14); body.addProperty("regCount", 11);
        body.addProperty("spinning", false);
        return body;
    }

    private static JsonObject id(int id) {
        JsonObject body = new JsonObject();
        body.addProperty("machineId", id);
        return body;
    }
}
