package jp.pirijuggler.common.reel;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static jp.pirijuggler.common.reel.NoLcdReels.Icon.*;

class NoLcdControlTest {
    private final NoLcdControl control = new NoLcdControl();

    @Test void stripsMatchAgreedLayout() {
        assertEquals(21, NoLcdReels.strip(Reel.LEFT).size());
        // BAR / RED7 / BLUE7 at equal 7-symbol intervals on every reel.
        for (Reel reel : Reel.values()) {
            assertEquals(BAR, NoLcdReels.at(reel, 4));
            assertEquals(RED7, NoLcdReels.at(reel, 11));
            assertEquals(BLUE7, NoLcdReels.at(reel, 18));
        }
        assertEquals(STRONG_BAR, NoLcdReels.at(Reel.CENTER, 8));
        // Left BAR top aim: slip 0 watermelon/replay, 1 bell, 2 cherry, 3 middle cherry.
        assertEquals(WATERMELON, NoLcdReels.row(Reel.LEFT, 5, 1));
        assertEquals(BELL, NoLcdReels.row(Reel.LEFT, 4, -1));
        assertEquals(CHERRY, NoLcdReels.row(Reel.LEFT, 3, -1));
        assertEquals(CHERRY, NoLcdReels.row(Reel.LEFT, 2, 0));
    }

    @Test void aimSlipsMatchSpec() {
        Map<NoLcdRole, int[]> expected = Map.of(
                NoLcdRole.MISS, new int[]{1, 0, 1},
                NoLcdRole.REPLAY, new int[]{0, 0, 0},
                NoLcdRole.BELL, new int[]{1, 0, 3},
                NoLcdRole.CHERRY, new int[]{2, 2, 2},
                NoLcdRole.WATERMELON, new int[]{0, 1, 0},
                NoLcdRole.CHANCE, new int[]{1, 2, 1},
                NoLcdRole.MIDDLE_CHERRY, new int[]{3, 0, 0});
        int[] aimPress = {5, 12, 19};
        for (var entry : expected.entrySet()) {
            var context = NoLcdControl.Context.normal(entry.getKey());
            for (Reel reel : Reel.values()) {
                int slip = control.choose(context, SkillStopHistory.empty(), reel, aimPress[reel.ordinal()]).slip();
                assertEquals(entry.getValue()[reel.ordinal()], slip, entry.getKey() + " " + reel);
            }
        }
    }

    @Test void omenAimSlipsMatchSpec() {
        // Left denial (miss 0) and center STRONG_BAR (weak 3 / strong 4) are
        // the omen tells; small roles keep their collectable slip and the
        // held bonus alone never changes the aimed slip.
        Map<NoLcdRole, int[]> weak = Map.of(
                NoLcdRole.MISS, new int[]{0, 3, 1},
                NoLcdRole.REPLAY, new int[]{0, 0, 0},
                NoLcdRole.BELL, new int[]{1, 0, 3},
                NoLcdRole.CHERRY, new int[]{2, 2, 2},
                NoLcdRole.WATERMELON, new int[]{0, 1, 0},
                NoLcdRole.CHANCE, new int[]{1, 2, 1});
        int[] aimPress = {5, 12, 19};
        for (boolean bonus : new boolean[]{false, true}) {
            for (var entry : weak.entrySet()) {
                for (var omen : List.of(NoLcdControl.Omen.WEAK, NoLcdControl.Omen.STRONG)) {
                    var context = NoLcdControl.Context.omen(entry.getKey(), omen, 0, bonus, false);
                    for (Reel reel : Reel.values()) {
                        int expected = entry.getValue()[reel.ordinal()];
                        if (entry.getKey() == NoLcdRole.MISS && reel == Reel.CENTER
                                && omen == NoLcdControl.Omen.STRONG) expected = 4;
                        int slip = control.choose(context, SkillStopHistory.empty(), reel,
                                aimPress[reel.ordinal()]).slip();
                        assertEquals(expected, slip, omen + " bonus=" + bonus + " " + entry.getKey() + " " + reel);
                    }
                }
            }
            // Bonus-held weird right slip stays an unrelated-looking 4 for a miss.
            var weird = NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, true, true);
            assertEquals(4, control.choose(weird, SkillStopHistory.empty(), Reel.RIGHT, 19).slip());
        }
        // Center omen miss shows STRONG_BAR: top row at 3 slip, middle at 4.
        var weakMiss = NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, false, false);
        int weakStop = control.choose(weakMiss, SkillStopHistory.empty(), Reel.CENTER, 12).stopIndex();
        assertEquals(STRONG_BAR, NoLcdReels.row(Reel.CENTER, weakStop, -1));
        var strongMiss = NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.STRONG, 0, false, false);
        int strongStop = control.choose(strongMiss, SkillStopHistory.empty(), Reel.CENTER, 12).stopIndex();
        assertEquals(STRONG_BAR, NoLcdReels.row(Reel.CENTER, strongStop, 0));
    }

    @Test void centerWatermelonOneSlipWindowAndFollow() {
        // Approved center strip: ... STRONG_BAR, BELL, WATERMELON, RED7 ...
        // Aiming RED7 at the top row (press 12), watermelon slips 1 and
        // shows on the top row; cherry/chance slip 2; an omen miss slips
        // 3 (STRONG_BAR top) or 4 (STRONG_BAR middle).
        assertEquals(BELL, NoLcdReels.at(Reel.CENTER, 9));
        assertEquals(WATERMELON, NoLcdReels.at(Reel.CENTER, 10));
        var watermelon = NoLcdControl.Context.normal(NoLcdRole.WATERMELON);
        var choice = control.choose(watermelon, SkillStopHistory.empty(), Reel.CENTER, 12);
        assertEquals(1, choice.slip());
        assertEquals(WATERMELON, NoLcdReels.row(Reel.CENTER, choice.stopIndex(), -1));
        assertEquals(RED7, NoLcdReels.row(Reel.CENTER, choice.stopIndex(), 0));
        assertEquals(BELL, NoLcdReels.row(Reel.CENTER, choice.stopIndex(), 1));
        var history = SkillStopHistory.empty().append(Reel.CENTER, 12, choice.stopIndex());
        assertTrue(followExists(watermelon, history), "center-first watermelon cannot be followed");
        // Slip 2 window is BELL / WATERMELON / RED7 (cherry and chance eye).
        for (NoLcdRole role : List.of(NoLcdRole.CHERRY, NoLcdRole.CHANCE)) {
            var c = control.choose(NoLcdControl.Context.normal(role),
                    SkillStopHistory.empty(), Reel.CENTER, 12);
            assertEquals(2, c.slip(), role.toString());
            assertEquals(BELL, NoLcdReels.row(Reel.CENTER, c.stopIndex(), -1));
            assertEquals(WATERMELON, NoLcdReels.row(Reel.CENTER, c.stopIndex(), 0));
            assertEquals(RED7, NoLcdReels.row(Reel.CENTER, c.stopIndex(), 1));
        }
    }

    @Test void everyPressHasLegalStopWithinFourSlip() {
        for (NoLcdRole role : NoLcdRole.values()) {
            var context = NoLcdControl.Context.normal(role);
            Random random = new Random(42);
            for (int game = 0; game < 300; game++) {
                var history = SkillStopHistory.empty();
                var order = new ArrayList<>(List.of(Reel.values()));
                Collections.shuffle(order, random);
                for (Reel reel : order) {
                    int pressed = random.nextInt(21);
                    var choice = control.choose(context, history, reel, pressed);
                    assertTrue(choice.slip() <= 4, role + " slip " + choice.slip());
                    history = history.append(reel, pressed, choice.stopIndex());
                }
                var outcome = control.outcome(context, history);
                // Middle cherry shows only when the left press can reach it
                // within four slip; it must never slide up to 20 symbols.
                if (outcome.satisfied()) assertEquals(role.payout(), outcome.payout());
            }
        }
    }

    @Test void aimedFirstStopShowsRoleAndFollowExists() {
        // Regression: right-first bell and center-first watermelon used to
        // stop with the drawn role outside the window, so they could never
        // be collected. Every aimed first stop must show the role and leave
        // a follow sequence (order + press positions) that collects it.
        int[] aimPress = {5, 12, 19};
        for (NoLcdRole role : NoLcdRole.values()) {
            if (role == NoLcdRole.MISS) continue;
            for (var omen : NoLcdControl.Omen.values()) {
                var context = NoLcdControl.Context.omen(role, omen, 0, false, false);
                for (Reel reel : Reel.values()) {
                    var choice = control.choose(context, SkillStopHistory.empty(), reel,
                            aimPress[reel.ordinal()]);
                    assertTrue(choice.slip() <= 4, role + " " + reel + " slip " + choice.slip());
                    var history = SkillStopHistory.empty()
                            .append(reel, aimPress[reel.ordinal()], choice.stopIndex());
                    assertTrue(followExists(context, history),
                            role + " " + omen + " first=" + reel + " cannot be followed");
                }
            }
        }
    }

    private boolean followExists(NoLcdControl.Context context, SkillStopHistory history) {
        if (history.count() == 3) return control.outcome(context, history).satisfied();
        for (Reel reel : Reel.values()) {
            if ((history.mask() & reel.bit()) != 0) continue;
            for (int pressed = 0; pressed < 21; pressed++) {
                var choice = control.choose(context, history, reel, pressed);
                if (followExists(context, history.append(reel, pressed, choice.stopIndex())))
                    return true;
            }
        }
        return false;
    }

    @Test void atBellAlwaysAlignsExhaustive() {
        // AT payout is fixed, so the bell display must align for every
        // stop order and press combination.
        var context = NoLcdControl.Context.atBell();
        int[][] orders = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        for (int[] order : orders)
            for (int p0 = 0; p0 < 21; p0++) for (int p1 = 0; p1 < 21; p1++) for (int p2 = 0; p2 < 21; p2++) {
                int[] press = {p0, p1, p2};
                var history = SkillStopHistory.empty();
                for (int r : order) {
                    Reel reel = Reel.values()[r];
                    var choice = control.choose(context, history, reel, press[r]);
                    assertTrue(choice.slip() <= 5, "AT bell slip " + choice.slip());
                    history = history.append(reel, press[r], choice.stopIndex());
                }
                assertTrue(control.outcome(context, history).satisfied(),
                        "AT bell missed order=" + Arrays.toString(order)
                                + " press=" + Arrays.toString(press));
            }
    }

    @Test void chanceDiagonalAlignsWhenAimed() {
        var context = NoLcdControl.Context.normal(NoLcdRole.CHANCE);
        var history = SkillStopHistory.empty();
        int[] aimPress = {5, 12, 19};
        for (Reel reel : Reel.values()) {
            var choice = control.choose(context, history, reel, aimPress[reel.ordinal()]);
            history = history.append(reel, aimPress[reel.ordinal()], choice.stopIndex());
        }
        assertTrue(NoLcdControl.chanceDiagonal(history.stops()));
    }

    @Test void presentationTargetsAlignExactly() {
        for (var target : List.of(NoLcdControl.Target.BAR, NoLcdControl.Target.STRONG_BAR,
                NoLcdControl.Target.RED7, NoLcdControl.Target.BLUE7)) {
            var context = new NoLcdControl.Context(NoLcdRole.MISS, target, 0, false);
            var history = SkillStopHistory.empty();
            for (Reel reel : Reel.values()) {
                var choice = control.choose(context, history, reel, 7);
                assertEquals(target.middle(reel), NoLcdReels.row(reel, choice.stopIndex(), 0));
                history = history.append(reel, 7, choice.stopIndex());
            }
        }
    }

    /**
     * Exhaustive free play (every stop order x press combination) for a weak
     * omen miss: the solver must show exactly the drawn tenpai level almost
     * always, and an ordinary miss must rarely show a double/triple tenpai.
     * The display-rate calibration against these distributions lives in
     * NoLcdOdds and is re-enumerated in NoLcdGameTest.
     */
    @Test void omenMissTenpaiLevelsExhaustive() {
        double[] plain = tenpaiDistribution(0);
        double[] doubleTenpai = tenpaiDistribution(2);
        double[] tripleTenpai = tenpaiDistribution(3);
        assertTrue(doubleTenpai[2] > 0.995, "double exact " + doubleTenpai[2]);
        assertTrue(tripleTenpai[3] > 0.91, "triple exact " + tripleTenpai[3]);
        assertTrue(plain[2] + plain[3] < 0.035, "plain leakage " + (plain[2] + plain[3]));
    }

    @Test void eyeStopFlashColours() {
        // Center-first RED7 top aim (pressed 12): slip 1 green, 2 yellow,
        // 3 red (weak-omen miss), 4 purple (strong-omen miss), 0 none.
        assertEquals(NoLcdControl.Flash.GREEN, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.WATERMELON), 0, Reel.CENTER, 12, 1));
        assertEquals(NoLcdControl.Flash.YELLOW, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.CHERRY), 0, Reel.CENTER, 12, 2));
        assertEquals(NoLcdControl.Flash.RED, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, false, false),
                0, Reel.CENTER, 12, 3));
        assertEquals(NoLcdControl.Flash.PURPLE, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.STRONG, 0, true, false),
                0, Reel.CENTER, 12, 4));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.BELL), 0, Reel.CENTER, 12, 0));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.MISS), 0, Reel.CENTER, 12, 0));
        // Off-aim press, later stop, and left-first never flash.
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.WATERMELON), 0, Reel.CENTER, 11, 1));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.WATERMELON), 1, Reel.CENTER, 12, 1));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.CHERRY), 0, Reel.LEFT, 5, 2));
        // Right-first BLUE7 top aim (pressed 19): red only when the
        // bonus-held weird slip applied.
        assertEquals(NoLcdControl.Flash.RED, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, true, true),
                0, Reel.RIGHT, 19, 4));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, true, false),
                0, Reel.RIGHT, 19, 1));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK, 0, true, true),
                0, Reel.RIGHT, 18, 4));
        assertEquals(NoLcdControl.Flash.NONE, NoLcdControl.flashFor(
                NoLcdControl.Context.omen(NoLcdRole.BELL, NoLcdControl.Omen.WEAK, 0, true, true),
                1, Reel.RIGHT, 19, 4));
        // The flash follows the actual chosen slip end to end.
        var choice = control.choose(NoLcdControl.Context.normal(NoLcdRole.WATERMELON),
                SkillStopHistory.empty(), Reel.CENTER, 12);
        assertEquals(1, choice.slip());
        assertEquals(NoLcdControl.Flash.GREEN, NoLcdControl.flashFor(
                NoLcdControl.Context.normal(NoLcdRole.WATERMELON), 0, Reel.CENTER, 12, choice.slip()));
    }

    private double[] tenpaiDistribution(int tenpaiTarget) {
        var context = NoLcdControl.Context.omen(NoLcdRole.MISS, NoLcdControl.Omen.WEAK,
                tenpaiTarget, false, false);
        long[] counts = new long[4];
        int[][] orders = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        for (int[] order : orders)
            for (int p0 = 0; p0 < 21; p0++) for (int p1 = 0; p1 < 21; p1++) for (int p2 = 0; p2 < 21; p2++) {
                int[] press = {p0, p1, p2};
                var history = SkillStopHistory.empty();
                for (int r : order) {
                    Reel reel = Reel.values()[r];
                    history = history.append(reel, press[r],
                            control.choose(context, history, reel, press[r]).stopIndex());
                }
                counts[control.outcome(context, history).tenpaiCount()]++;
            }
        double total = Arrays.stream(counts).sum();
        return Arrays.stream(counts).mapToDouble(c -> c / total).toArray();
    }
}
