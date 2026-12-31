package jp.pirijuggler.fabric.ui;

import com.google.gson.JsonParser;
import jp.pirijuggler.common.protocol.Envelope;
import jp.pirijuggler.common.protocol.PacketType;
import jp.pirijuggler.common.reel.ReelMotion;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * NO_LCD client fixes: stop input without stop hints, continuous
 * reverse-spin trajectory, announcement sound fade and Japanese phase
 * labels.
 */
class NoLcdClientTest {
    static final String ID = "00000000-0000-0000-0000-000000000001";
    static final String SPIN = "00000000-0000-0000-0000-000000000002";

    static Envelope packet(PacketType type, String json) {
        return Envelope.current(type, JsonParser.parseString(json).getAsJsonObject());
    }

    static SlotViewState openNoLcd(AtomicLong clock) {
        var view = new SlotViewState(clock::get);
        view.receive(packet(PacketType.OPEN_MACHINE,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"machineType\":\"NO_LCD\"}"));
        return view;
    }

    static String spinStart(String animation, String phase, int remaining) {
        return "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"spinId\":\"" + SPIN
                + "\",\"animation\":\"" + animation + "\",\"stopEnableAfterMs\":700"
                + ",\"startPhase\":{\"left\":8.3,\"center\":3.7,\"right\":12.1}"
                + ",\"stopHints\":{}"
                + ",\"noLcdPhase\":\"" + phase + "\",\"noLcdRemaining\":" + remaining
                + ",\"noLcdBlueStockLamp\":false}";
    }

    @Test void noLcdStopInputWorksWithoutStopHintsAndAnimatesOnReply() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        assertTrue(view.canSend(PacketType.STOP_LEFT));
        assertTrue(view.canSend(PacketType.SPACE_ACTION));
        double atPress = view.phase(0);
        int pressed = view.localInput(PacketType.STOP_LEFT);
        assertEquals(Math.floorMod((int) Math.round(atPress), 21), pressed,
                "pressed index is the nearest symbol position, returned for the server");
        // The predictive slip-0 stop motion starts at the button edge:
        // the reel decelerates onto the pressed index instead of spinning
        // on at full speed while the reply is in flight.
        time.addAndGet(40_000_000L);
        double midway = view.phase(0);
        assertTrue(Math.abs(midway - pressed) < Math.abs(atPress - pressed),
                "predictive stop in flight: press=" + atPress + " midway=" + midway);
        // Other reels stay stoppable while this reply is pending.
        assertTrue(view.canSend(PacketType.STOP_CENTER));
        assertTrue(view.localInput(PacketType.STOP_CENTER) >= 0);
        assertFalse(view.canSend(PacketType.STOP_LEFT), "same reel cannot be pressed twice");
        // Server reply splices from the displayed phase: no jump, and the
        // reel lands on the authoritative stop without an extra lap.
        int target = Math.floorMod(pressed - 2, 21);
        double beforeReply = view.phase(0);
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"LEFT\",\"pressedIndex\":" + pressed
                        + ",\"stopIndex\":" + target + ",\"slip\":2,\"durationMs\":180,\"nextStopHints\":{}}"));
        assertEquals(beforeReply, view.phase(0), 1e-9, "reply must not jump the reel");
        time.addAndGet(2_000_000_000L);
        assertEquals(target, view.phase(0), 1e-9);
        // Remaining reels are still stoppable without hints, in any order.
        assertTrue(view.canSend(PacketType.STOP_RIGHT));
        assertTrue(view.localInput(PacketType.SPACE_ACTION) >= 0);
    }

    // The aim symbol centred in the top row is the integer phase
    // (left BAR 5 / center RED7 12 / right BLUE7 19). A press timed on
    // that visible position lands within half a symbol either side of
    // it, so both halves must report the aim pressed index; floor
    // rejected the half after the centre and the slip reading never
    // applied in real play.
    @Test void noLcdAimPressWindowIsCentredOnVisibleTopSymbol() {
        PacketType[] stops = {PacketType.STOP_LEFT, PacketType.STOP_CENTER, PacketType.STOP_RIGHT};
        int[] aims = {5, 12, 19};
        for (int reel = 0; reel < 3; reel++) {
            for (double offset : new double[]{-0.3, 0.0, 0.4}) {
                var time = new AtomicLong();
                var view = openNoLcd(time);
                // Press at 700 ms: NORMAL delta is -10.5 symbols, so the
                // start phase that puts this reel at aim+offset then is:
                double start = ((aims[reel] + offset + 10.5) % 21 + 21) % 21;
                String[] names = {"left", "center", "right"};
                StringBuilder phases = new StringBuilder();
                for (int r = 0; r < 3; r++) {
                    if (r > 0) phases.append(',');
                    phases.append('"').append(names[r]).append("\":").append(r == reel ? start : 0);
                }
                view.receive(packet(PacketType.SPIN_START,
                        "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"spinId\":\"" + SPIN
                                + "\",\"animation\":\"NORMAL\",\"stopEnableAfterMs\":700"
                                + ",\"startPhase\":{" + phases + "},\"stopHints\":{}"
                                + ",\"noLcdPhase\":\"NORMAL\",\"noLcdRemaining\":0"
                                + ",\"noLcdBlueStockLamp\":false}"));
                time.set(700_000_000L);
                assertEquals(aims[reel] + offset, view.phase(reel), 1e-9,
                        "reel " + reel + " phase at press");
                assertEquals(aims[reel], view.localInput(stops[reel]),
                        "reel " + reel + " offset " + offset + " must read as the aim press");
            }
        }
        // Just past the aim centre, a slip-0 reply lands on the aim
        // position without travelling almost a full lap.
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"spinId\":\"" + SPIN
                        + "\",\"animation\":\"NORMAL\",\"stopEnableAfterMs\":700"
                        + ",\"startPhase\":{\"left\":0,\"center\":1.2,\"right\":0},\"stopHints\":{}"
                        + ",\"noLcdPhase\":\"NORMAL\",\"noLcdRemaining\":0"
                        + ",\"noLcdBlueStockLamp\":false}"));
        time.set(700_000_000L);
        assertEquals(11.7, view.phase(1), 1e-9);
        assertEquals(12, view.localInput(PacketType.STOP_CENTER));
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"CENTER\",\"pressedIndex\":12"
                        + ",\"stopIndex\":12,\"slip\":0,\"durationMs\":80,\"nextStopHints\":{}}"));
        for (int ms = 0; ms <= 500; ms += 10) {
            time.set(700_000_000L + ms * 1_000_000L);
            double phase = view.phase(1);
            assertTrue(phase >= 11.5 && phase <= 12.5,
                    "slip-0 past aim centre must not lap: ms=" + ms + " phase=" + phase);
        }
        assertEquals(12, view.phase(1), 1e-9);
    }

    @Test void noLcdSlipZeroLandsOnTimeEvenWhenReplyIsLate() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        int pressed = view.localInput(PacketType.STOP_LEFT);
        // Reply takes 500 ms: the reel has already landed on the pressed
        // index at press+80 ms and stays there (no extra lap).
        time.addAndGet(80_000_000L);
        assertEquals(pressed, view.phase(0), 1e-9, "landed at press+80ms");
        time.addAndGet(420_000_000L);
        assertEquals(pressed, view.phase(0), 1e-9, "still landed before the late reply");
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"LEFT\",\"pressedIndex\":" + pressed
                        + ",\"stopIndex\":" + pressed + ",\"slip\":0,\"durationMs\":80,\"nextStopHints\":{}}"));
        assertEquals(pressed, view.phase(0), 1e-9, "late slip-0 reply changes nothing");
        time.addAndGet(1_000_000_000L);
        assertEquals(pressed, view.phase(0), 1e-9);
    }

    @Test void noLcdAllReelsCanBePressedBeforeAnyReplyArrives() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        int[] pressed = new int[3];
        for (int reel = 0; reel < 3; reel++) {
            pressed[reel] = view.localInput(
                    new PacketType[]{PacketType.STOP_LEFT, PacketType.STOP_CENTER, PacketType.STOP_RIGHT}[reel]);
            assertTrue(pressed[reel] >= 0, "reel " + reel + " press accepted");
            time.addAndGet(30_000_000L);
        }
        int[] slips = {0, 2, 4};
        String[] names = {"LEFT", "CENTER", "RIGHT"};
        for (int reel = 0; reel < 3; reel++) {
            int target = Math.floorMod(pressed[reel] - slips[reel], 21);
            double before = view.phase(reel);
            view.receive(packet(PacketType.REEL_STOP,
                    "{\"spinId\":\"" + SPIN + "\",\"reel\":\"" + names[reel]
                            + "\",\"pressedIndex\":" + pressed[reel]
                            + ",\"stopIndex\":" + target + ",\"slip\":" + slips[reel]
                            + ",\"durationMs\":" + (80 + slips[reel] * 50) + ",\"nextStopHints\":{}}"));
            assertEquals(before, view.phase(reel), 1e-9, "no jump on reply, reel " + reel);
        }
        time.addAndGet(2_000_000_000L);
        for (int reel = 0; reel < 3; reel++)
            assertEquals(Math.floorMod(pressed[reel] - slips[reel], 21), view.phase(reel), 1e-9,
                    "reel " + reel + " landed on authoritative stop");
    }

    @Test void reverseSpinStartsOnPreviousRestAndDelaysPhaseLabel() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
        // Previous rest display is 4/4/4 (publicState helper).
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "OMEN_WEAK", 32)));
        for (int reel = 0; reel < 3; reel++)
            assertEquals(4, view.phase(reel), 1e-9, "no teleport at reverse start, reel " + reel);
        time.set(350_000_000L);
        assertEquals("NORMAL", view.noLcdPhase(), "omen not named before the alignment lands");
        assertEquals(0, view.noLcdRemaining());
        time.set(700_000_000L);
        for (int reel = 0; reel < 3; reel++)
            assertEquals(4, view.phase(reel), 1e-9, "BAR alignment at 700 ms, reel " + reel);
        assertEquals("OMEN_WEAK", view.noLcdPhase());
        assertEquals(32, view.noLcdRemaining());
    }

    @Test void finalPublicStateWaitsForVisualStop() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        int pressed = view.localInput(PacketType.STOP_LEFT);
        int target = Math.floorMod(pressed - 2, 21);
        time.addAndGet(30_000_000L);
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"LEFT\",\"pressedIndex\":" + pressed
                        + ",\"stopIndex\":" + target + ",\"slip\":2,\"durationMs\":180,\"nextStopHints\":{}}"));
        // Final public state arrives while the reel is still landing:
        // pay must not change ahead of the picture.
        view.receive(packet(PacketType.PUBLIC_STATE,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"machineType\":\"NO_LCD\""
                        + ",\"gameState\":\"SEATED_READY\",\"lampOn\":false,\"pay\":\"15\""
                        + ",\"displayStops\":{\"left\":" + target + ",\"center\":4,\"right\":4}"
                        + ",\"noLcdPhase\":\"NORMAL\",\"noLcdRemaining\":0,\"noLcdBlueStockLamp\":false}"));
        assertEquals("\u2014", view.value("pay"), "pay held until visual stop");
        assertTrue(view.visualStopRemainingNanos() > 0);
        time.addAndGet(500_000_000L);
        assertEquals("15", view.value("pay"), "pay applied after the reel lands");
        assertEquals(target, view.phase(0), 1e-9);
    }

    @Test void noLcdStopNeverGainsExtraLapAtAnyReplyDelayOrSlip() {
        // Delay injection: for every slip and reply delay, sample the
        // displayed phase every 5 ms from press to landing and check the
        // unwrapped travel never exceeds slip+1 symbols (the old code
        // added a full 21-symbol lap once the reply took >35 ms at
        // slip 0), motion is continuous, and the reel lands on target.
        for (int slip = 0; slip <= 4; slip++) {
            for (long delayMs : new long[]{0, 20, 35, 50, 100, 300, 1000}) {
                var time = new AtomicLong();
                var view = openNoLcd(time);
                view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
                time.set(700_000_000L);
                double atPress = view.phase(0);
                int pressed = view.localInput(PacketType.STOP_LEFT);
                int target = Math.floorMod(pressed - slip, 21);
                double previous = atPress, travel = 0, maxStep = 0;
                boolean replied = false;
                long endMs = Math.max(delayMs, 80 + slip * 50L) + 600;
                for (long ms = 0; ms <= endMs; ms += 5) {
                    time.set(700_000_000L + ms * 1_000_000L);
                    if (!replied && ms >= delayMs) {
                        view.receive(packet(PacketType.REEL_STOP,
                                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"LEFT\",\"pressedIndex\":" + pressed
                                        + ",\"stopIndex\":" + target + ",\"slip\":" + slip
                                        + ",\"durationMs\":" + (80 + slip * 50) + ",\"nextStopHints\":{}}"));
                        replied = true;
                    }
                    double phase = view.phase(0);
                    double step = ReelMotion.wrap(previous - phase);
                    if (step > 10.5) step -= 21; // forward jump would be negative travel
                    travel += step;
                    maxStep = Math.max(maxStep, Math.abs(step));
                    previous = phase;
                }
                String label = "slip=" + slip + " delay=" + delayMs + "ms";
                assertEquals(target, view.phase(0), 1e-9, label + " landed");
                // Pressed index is the nearest symbol position, so the
                // press phase sits within half a symbol of it and total
                // travel is slip +/- 0.5 (negative at slip 0 when the
                // press lands just past the aim centre).
                assertTrue(travel <= slip + 0.5 + 1e-6,
                        label + " travel " + travel + " symbols (extra lap if > slip+0.5)");
                assertTrue(travel >= slip - 0.5 - 1e-6, label + " travel " + travel);
                assertTrue(maxStep <= 0.15, label + " max 5ms step " + maxStep + " (jump if large)");
            }
        }
    }

    @Test void otherMachinesStillRequireStopHints() {
        var time = new AtomicLong();
        var view = new SlotViewState(time::get);
        view.receive(packet(PacketType.OPEN_MACHINE,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"machineType\":\"SKILL_STOP\"}"));
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        assertFalse(view.canSend(PacketType.STOP_LEFT));
        assertFalse(view.canSend(PacketType.SPACE_ACTION));
        assertEquals(-1, view.localInput(PacketType.STOP_LEFT));
    }

    @Test void reverseAnnouncementAcceptsNoStopInput() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "OMEN_WEAK", 32)));
        time.set(900_000_000L);
        assertFalse(view.canSend(PacketType.STOP_LEFT));
        assertFalse(view.canSend(PacketType.SPACE_ACTION));
        assertEquals(-1, view.localInput(PacketType.STOP_LEFT));
    }

    @Test void reverseTrajectoryIsContinuousAndEndsExactlyOnAlignment() {
        String[] phases = {"OMEN_WEAK", "OMEN_STRONG", "AT_RED", "AT_BLUE"};
        int[][] expected = {{4, 4, 4}, {4, 8, 4}, {11, 11, 11}, {18, 18, 18}};
        for (int p = 0; p < phases.length; p++) {
            int[] targets = NoLcdReverseMotion.targetsForPhase(phases[p]);
            assertArrayEquals(expected[p], targets, phases[p]);
            for (int reel = 0; reel < 3; reel++) {
                int target = targets[reel];
                // Ends exactly on the alignment at 700 ms and holds it.
                assertEquals(target, NoLcdReverseMotion.phaseAt(target, 0.700), 1e-9);
                assertEquals(target, NoLcdReverseMotion.phaseAt(target, 0.900), 1e-9);
                assertEquals(target, NoLcdReverseMotion.phaseAt(target, 2.000), 1e-9);
                // Continuous: 1 ms steps never move more than the profile's
                // peak speed (42 symbols/s) allows, modulo the 21 wrap.
                double previous = NoLcdReverseMotion.phaseAt(target, 0);
                double maxStep = 0;
                for (int ms = 1; ms <= 900; ms++) {
                    double phase = NoLcdReverseMotion.phaseAt(target, ms / 1000.0);
                    double step = Math.abs(phase - previous);
                    step = Math.min(step, 21 - step);
                    maxStep = Math.max(maxStep, step);
                    previous = phase;
                }
                assertTrue(maxStep <= 0.042 + 1e-9,
                        phases[p] + " reel " + reel + " max 1ms step " + maxStep);
                // Fast reverse throughout the first 400 ms: phase increases
                // at 42 symbols/s (1.5x the normal 28).
                double travelled = ReelMotion.wrap(
                        NoLcdReverseMotion.phaseAt(target, 0.400)
                                - NoLcdReverseMotion.phaseAt(target, 0));
                assertEquals(16.8, travelled, 1e-9);
            }
        }
        assertNull(NoLcdReverseMotion.targetsForPhase("NORMAL"));
        assertNull(NoLcdReverseMotion.targetsForPhase("AT_JUDGE"));
        assertNull(NoLcdReverseMotion.targetsForPhase(null));
    }

    @Test void reverseSpinDisplayLandsOnAlignmentWithoutJumpAtAutomaticStop() {
        var time = new AtomicLong();
        var view = openNoLcd(time);
        // Server startPhase is arbitrary (8.3/3.7/12.1); display is corrected.
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "AT_RED", 15)));
        time.set(699_000_000L);
        for (int reel = 0; reel < 3; reel++)
            assertEquals(11, view.phase(reel), 0.05, "reel " + reel + " just before stop");
        time.set(700_000_000L);
        for (int reel = 0; reel < 3; reel++)
            assertEquals(11, view.phase(reel), 1e-9, "reel " + reel + " at 700 ms");
        // Late automatic stops (900 ms) change nothing: already aligned.
        time.set(900_000_000L);
        for (int reel = 0; reel < 3; reel++)
            assertEquals(11, view.phase(reel), 1e-9);
        for (String reel : new String[]{"LEFT", "CENTER", "RIGHT"})
            view.receive(packet(PacketType.REEL_STOP,
                    "{\"spinId\":\"" + SPIN + "\",\"reel\":\"" + reel
                            + "\",\"pressedIndex\":11,\"stopIndex\":11,\"slip\":0,\"durationMs\":0"
                            + ",\"automatic\":true,\"nextStopHints\":{}}"));
        for (int reel = 0; reel < 3; reel++)
            assertEquals(11, view.phase(reel), 1e-9, "reel " + reel + " after automatic stop");
    }

    static String publicState(String phase, int remaining, boolean lampOn) {
        return "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"machineType\":\"NO_LCD\""
                + ",\"gameState\":\"SEATED_READY\",\"lampOn\":" + lampOn
                + ",\"displayStops\":{\"left\":4,\"center\":4,\"right\":4}"
                + ",\"noLcdPhase\":\"" + phase + "\",\"noLcdRemaining\":" + remaining
                + ",\"noLcdBlueStockLamp\":false}";
    }

    @Test void chanceLampBlinksOnlyDuringOmenEntryReverseThenFollowsServerLamp() {
        // Both SPIN_START phase conventions must blink: post-transition
        // OMEN_*/32 and pre-transition NORMAL/0. Entry is identified by
        // the NORMAL phase tracked before the spin.
        String[][] entrySpins = {{"OMEN_WEAK", "32"}, {"OMEN_STRONG", "32"}, {"NORMAL", "0"}};
        for (String[] entry : entrySpins) {
            for (boolean held : new boolean[]{true, false}) {
                var time = new AtomicLong();
                var view = openNoLcd(time);
                view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
                assertFalse(view.lampOn(), "lamp off before entry");
                view.receive(packet(PacketType.SPIN_START,
                        spinStart("REVERSE_FAST", entry[0], Integer.parseInt(entry[1]))));
                // 100 ms toggle across the whole 700 ms reverse spin,
                // regardless of the (not yet published) held-bonus state.
                for (int ms = 0; ms < 700; ms += 50) {
                    time.set(ms * 1_000_000L);
                    assertEquals((ms / 100) % 2 == 0, view.lampOn(),
                            entry[0] + " held=" + held + " at " + ms + " ms");
                }
                // At 700 ms the public state lands: held bonus stays lit
                // steadily (no blink during the omen), otherwise off.
                time.set(700_000_000L);
                view.receive(packet(PacketType.PUBLIC_STATE,
                        publicState("OMEN_WEAK", 32, held)));
                for (long ms : new long[]{700, 800, 900, 1500, 5000}) {
                    time.set(ms * 1_000_000L);
                    assertEquals(held, view.lampOn(),
                            entry[0] + " held=" + held + " after entry at " + ms + " ms");
                }
            }
        }
    }

    @Test void chanceLampDoesNotBlinkOnAnnouncementBlueStockOrOmenSpins() {
        // Announcement reverse spin (from an omen phase, held bonus):
        // steady on, never toggling, in both phase conventions.
        for (String spinPhase : new String[]{"AT_RED", "OMEN_WEAK"}) {
            var time = new AtomicLong();
            var view = openNoLcd(time);
            view.receive(packet(PacketType.PUBLIC_STATE, publicState("OMEN_WEAK", 10, true)));
            view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", spinPhase, 15)));
            for (int ms = 0; ms < 700; ms += 50) {
                time.set(ms * 1_000_000L);
                assertTrue(view.lampOn(), "announcement " + spinPhase + " at " + ms + " ms");
            }
            time.set(700_000_000L);
            view.receive(packet(PacketType.PUBLIC_STATE, publicState("AT_RED", 15, false)));
            assertFalse(view.lampOn(), "lamp off in the red set");
        }
        // Blue-7 stock and red/blue set entry reverse spins: lamp stays off.
        String[][] reverseSpins = {
                {"AT_BLUE", "AT_BLUE"}, {"AT_JUDGE", "AT_RED"}, {"AT_JUDGE", "AT_BLUE"}};
        for (String[] spin : reverseSpins) {
            var time = new AtomicLong();
            var view = openNoLcd(time);
            view.receive(packet(PacketType.PUBLIC_STATE, publicState(spin[0], 5, false)));
            view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", spin[1], 15)));
            for (int ms = 0; ms < 900; ms += 50) {
                time.set(ms * 1_000_000L);
                assertFalse(view.lampOn(), spin[0] + "->" + spin[1] + " at " + ms + " ms");
            }
        }
        // Ordinary omen spins never blink: held = steady on, else off.
        for (boolean held : new boolean[]{true, false}) {
            var time = new AtomicLong();
            var view = openNoLcd(time);
            view.receive(packet(PacketType.PUBLIC_STATE, publicState("OMEN_STRONG", 20, held)));
            view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "OMEN_STRONG", 20)));
            for (int ms = 0; ms < 2000; ms += 50) {
                time.set(ms * 1_000_000L);
                assertEquals(held, view.lampOn(), "omen spin held=" + held + " at " + ms + " ms");
            }
        }
    }

    @Test void otherMachinesKeepNoticeBlinkLampBehaviour() {
        var time = new AtomicLong();
        var view = new SlotViewState(time::get);
        view.receive(packet(PacketType.OPEN_MACHINE,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"machineType\":\"JUGGLER\"}"));
        view.receive(packet(PacketType.PUBLIC_STATE,
                "{\"sessionId\":\"" + ID + "\",\"machineId\":1,\"gameState\":\"NORMAL_BETTED\""
                        + ",\"lampOn\":false,\"displayStops\":{\"left\":1,\"center\":2,\"right\":3}}"));
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "NORMAL", 0)));
        assertFalse(view.lampOn(), "no entry blink on other machines");
        view.receive(packet(PacketType.NOTICE,
                "{\"spinId\":\"" + SPIN + "\",\"lamp\":\"ON\",\"pattern\":\"FAST_BLINK_1S\"}"));
        assertTrue(view.lampOn());
        time.set(100_000_000L);
        assertFalse(view.lampOn());
        time.set(1_000_000_000L);
        assertTrue(view.lampOn(), "notice blink settles steady after 1 s");
    }

    @Test void phaseLabelsAreJapanese() {
        assertEquals("通常", NoLcdPhaseLabel.label("NORMAL"));
        assertEquals("弱前兆", NoLcdPhaseLabel.label("OMEN_WEAK"));
        assertEquals("強前兆", NoLcdPhaseLabel.label("OMEN_STRONG"));
        assertEquals("赤7", NoLcdPhaseLabel.label("AT_RED"));
        assertEquals("継続ジャッジ", NoLcdPhaseLabel.label("AT_JUDGE"));
        assertEquals("青7", NoLcdPhaseLabel.label("AT_BLUE"));
        assertEquals("—", NoLcdPhaseLabel.label("SOMETHING_ELSE"));
        assertEquals("—", NoLcdPhaseLabel.label(null));
    }

    @Test void announcementFadeReachesSilenceBeforeNotice() {
        long duration = 150_000_000L;
        assertEquals(1f, PiriSounds.fadeVolume(-1, duration));
        assertEquals(1f, PiriSounds.fadeVolume(0, duration));
        float mid = PiriSounds.fadeVolume(duration / 2, duration);
        assertTrue(mid > 0f && mid < 0.3f, "mid fade " + mid);
        assertEquals(0f, PiriSounds.fadeVolume(duration, duration));
        assertEquals(0f, PiriSounds.fadeVolume(duration + 1, duration));
        // The fading sound is tickable, so SoundSystem re-applies its
        // volume to the channel every tick; tickAt drives the same curve
        // and marks the sound done at the end of the fade.
        var event = net.minecraft.sound.SoundEvent.of(
                net.minecraft.util.Identifier.of("piri", "hyper_dog_cz_success"));
        long fadeStart = 1_000_000_000L;
        var sound = new PiriSounds.DuckableOneShot(event, fadeStart, duration);
        assertTrue(sound instanceof net.minecraft.client.sound.TickableSoundInstance);
        // AbstractSoundInstance.getVolume() needs a resolved Sound, so
        // read the volume field SoundSystem will pick up each tick.
        java.util.function.Supplier<Float> soundVolume = () -> {
            try {
                var field = net.minecraft.client.sound.AbstractSoundInstance.class
                        .getDeclaredField("volume");
                field.setAccessible(true);
                return field.getFloat(sound);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        };
        sound.tickAt(fadeStart);
        assertEquals(1f, soundVolume.get(), 1e-6);
        sound.tickAt(fadeStart + duration / 2);
        assertTrue(soundVolume.get() > 0f && soundVolume.get() < 0.3f,
                "mid-fade volume " + soundVolume.get());
        assertFalse(sound.isDone());
        sound.tickAt(fadeStart + duration);
        assertEquals(0f, soundVolume.get(), 1e-6);
        assertTrue(sound.isDone());
        // Spectator positional variant: same tickable fade, scaled by
        // the distance-attenuated base volume.
        var remote = new PiriSounds.DuckableOneShot(event, 0.35f, false, 1, 2, 3, fadeStart, duration);
        assertTrue(remote instanceof net.minecraft.client.sound.TickableSoundInstance);
        remote.tickAt(fadeStart + duration / 2);
        float remoteVolume;
        try {
            var field = net.minecraft.client.sound.AbstractSoundInstance.class.getDeclaredField("volume");
            field.setAccessible(true);
            remoteVolume = field.getFloat(remote);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        assertEquals(0.35f * PiriSounds.fadeVolume(duration / 2, duration), remoteVolume, 1e-6);
        // Monotonic decrease across the 550-700 ms window.
        float previous = 1f;
        for (int ms = 0; ms <= 150; ms += 10) {
            float volume = PiriSounds.fadeVolume(ms * 1_000_000L, duration);
            assertTrue(volume <= previous);
            previous = volume;
        }
    }

    @Test void eyeStopFlashBlinksAtVisualLanding() {
        // Colour names and blink window: on/off/on/off/on over 360 ms.
        assertEquals(0xff2ecc40, NoLcdFlash.colorAt("GREEN", 0));
        assertEquals(0, NoLcdFlash.colorAt("GREEN", 60_000_000L));
        assertEquals(0xff2ecc40, NoLcdFlash.colorAt("GREEN", 120_000_000L));
        assertEquals(0xffffdc00, NoLcdFlash.colorAt("YELLOW", 0));
        assertEquals(0xffff4136, NoLcdFlash.colorAt("RED", 0));
        assertEquals(0xffb10dc9, NoLcdFlash.colorAt("PURPLE", 0));
        assertEquals(0, NoLcdFlash.colorAt("GREEN", NoLcdFlash.WINDOW_NANOS));
        assertEquals(0, NoLcdFlash.colorAt(null, 0));
        assertFalse(NoLcdFlash.isFlashName("BLUE"));
        // Seated view: the flash starts when the reel visually lands,
        // not when the REEL_STOP packet arrives.
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.SPIN_START, spinStart("NORMAL", "NORMAL", 0)));
        time.set(700_000_000L);
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"CENTER\",\"pressedIndex\":12"
                        + ",\"stopIndex\":11,\"slip\":1,\"durationMs\":120"
                        + ",\"noLcdFlash\":\"GREEN\",\"nextStopHints\":{}}"));
        assertEquals(0, view.noLcdFlashColor(1), "no flash before landing");
        time.addAndGet(150_000_000L);
        assertEquals(0xff2ecc40, view.noLcdFlashColor(1));
        assertEquals(0, view.noLcdFlashColor(0));
        assertEquals(0, view.noLcdFlashColor(2));
        time.addAndGet(NoLcdFlash.WINDOW_NANOS);
        assertEquals(0, view.noLcdFlashColor(1), "flash window ended");
        // A stop packet without the field never flashes.
        view.receive(packet(PacketType.REEL_STOP,
                "{\"spinId\":\"" + SPIN + "\",\"reel\":\"RIGHT\",\"pressedIndex\":19"
                        + ",\"stopIndex\":15,\"slip\":4,\"durationMs\":0,\"nextStopHints\":{}}"));
        assertEquals(0, view.noLcdFlashColor(2));
    }

    @Test void omenTintColoursReelsWithoutNamingResultEarly() {
        int base = 0xfff4f1e8;
        // Unit: weak pale blue, strong pale red, otherwise ordinary,
        // and the eye-stop flash wins over the tint.
        int weak = NoLcdOmenTint.reelBackground("OMEN_WEAK", base, 0);
        int strong = NoLcdOmenTint.reelBackground("OMEN_STRONG", base, 0);
        int judge = NoLcdOmenTint.reelBackground("AT_JUDGE", base, 0);
        assertTrue((weak & 0xff) > ((weak >> 16) & 0xff), "weak tint is blue-dominant");
        assertTrue(((strong >> 16) & 0xff) > (strong & 0xff), "strong tint is red-dominant");
        assertTrue(((judge >> 16) & 0xff) > ((judge >> 8) & 0xff)
                && ((judge >> 8) & 0xff) > (judge & 0xff), "judge tint is gold (R>G>B)");
        assertNotEquals(base, weak);
        assertNotEquals(base, strong);
        assertNotEquals(base, judge);
        assertNotEquals(weak, judge);
        assertNotEquals(strong, judge);
        for (String phase : new String[]{"NORMAL", "AT_RED", "AT_BLUE"})
            assertEquals(base, NoLcdOmenTint.reelBackground(phase, base, 0), phase);
        assertEquals(0xff2ecc40, NoLcdOmenTint.reelBackground("OMEN_WEAK", base, 0xff2ecc40),
                "flash readable over the tint");
        assertEquals(0xff2ecc40, NoLcdOmenTint.reelBackground("AT_JUDGE", base, 0xff2ecc40),
                "flash readable over the judge tint");
        // Seated view: no tint during the entry reverse spin (the
        // result is not named early), pale blue once it lands, and
        // back to ordinary when the omen ends.
        var time = new AtomicLong();
        var view = openNoLcd(time);
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
        assertEquals(base, view.noLcdReelBackground(0, base));
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "OMEN_WEAK", 32)));
        time.set(350_000_000L);
        assertEquals(base, view.noLcdReelBackground(1, base), "no tint before the alignment lands");
        time.set(700_000_000L);
        assertEquals(weak, view.noLcdReelBackground(1, base), "weak omen pale blue after landing");
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
        assertEquals(base, view.noLcdReelBackground(1, base), "tint clears when the omen ends");
        // Strong omen entry: pale red after the reverse spin lands.
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "OMEN_STRONG", 32)));
        time.addAndGet(350_000_000L);
        assertEquals(base, view.noLcdReelBackground(2, base), "no strong tint before landing");
        time.addAndGet(350_000_000L);
        assertEquals(strong, view.noLcdReelBackground(2, base), "strong omen pale red after landing");
        // Continuation judge: pale gold for the whole 5 games, held
        // through the continuation reverse spin so success is not
        // named before it lands, then back to ordinary.
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("AT_RED", 1, false)));
        assertEquals(base, view.noLcdReelBackground(0, base), "red set is ordinary");
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("AT_JUDGE", 5, false)));
        for (int reel = 0; reel < 3; reel++)
            assertEquals(judge, view.noLcdReelBackground(reel, base), "judge pale gold");
        view.receive(packet(PacketType.SPIN_START, spinStart("REVERSE_FAST", "AT_RED", 15)));
        time.addAndGet(350_000_000L);
        assertEquals(judge, view.noLcdReelBackground(0, base),
                "judge tint held during the continuation reverse spin");
        time.addAndGet(350_000_000L);
        assertEquals(base, view.noLcdReelBackground(0, base), "tint clears once the red set lands");
        // Judge failure: gold clears when the phase returns to NORMAL.
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("AT_JUDGE", 1, false)));
        assertEquals(judge, view.noLcdReelBackground(0, base));
        view.receive(packet(PacketType.PUBLIC_STATE, publicState("NORMAL", 0, false)));
        assertEquals(base, view.noLcdReelBackground(0, base), "tint clears when the judge ends");
    }
}
