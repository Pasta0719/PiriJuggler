package jp.pirijuggler.paper.game;

import com.google.gson.JsonObject;
import jp.pirijuggler.common.protocol.PacketType;
import jp.pirijuggler.common.reel.ReelMotion;
import jp.pirijuggler.common.reel.NoLcdReels;
import jp.pirijuggler.common.reel.Reel;
import jp.pirijuggler.common.reel.NoLcdControl;
import jp.pirijuggler.common.reel.NoLcdRole;
import jp.pirijuggler.common.reel.SkillStopHistory;
import jp.pirijuggler.paper.database.RecoveryStore;
import jp.pirijuggler.paper.economy.EconomyStore;
import jp.pirijuggler.paper.machine.DomainException;
import jp.pirijuggler.paper.machine.MachineType;
import jp.pirijuggler.paper.reel.StopCatalogue;
import jp.pirijuggler.paper.reel.StopSolver;
import jp.pirijuggler.paper.session.Session;
import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NoLcdGameTest extends GameFixture {
    private static final long START = 1_000_000_000L;

    private NoLcdGame game() { return new NoLcdGame(new RandomStreams(42), main); }

    private Session act(NoLcdGame game, Session s, PacketType action, Integer input, String forcedEntry) throws Exception {
        var t = game.plan(s, action, s.sequence() + 1, 6, NOW + s.sequence(), START + 1_000_000_000L, 0, input, forcedEntry);
        Session after = store.commit(t);
        game.committed(t, START);
        return after;
    }

    private Session spin(NoLcdGame game, Session s) throws Exception { return spin(game, s, null); }

    private Session spin(NoLcdGame game, Session s, String forcedEntry) throws Exception {
        if (s.state() == Session.GameState.SEATED_READY || s.state() == Session.GameState.BIG_READY)
            s = act(game, s, PacketType.SPACE_ACTION, null, null);
        s = act(game, s, PacketType.SPACE_ACTION, null, forcedEntry);
        s = act(game, s, PacketType.STOP_LEFT, 5, null);
        s = act(game, s, PacketType.STOP_CENTER, 12, null);
        s = act(game, s, PacketType.STOP_RIGHT, 19, null);
        return s;
    }


    /** Act and return the transition (for bonus判定 assertions). */
    private GameTransition actT(NoLcdGame game, Session s, PacketType action, Integer input,
                               String forcedEntry) throws Exception {
        var t = game.plan(s, action, s.sequence() + 1, 6, NOW + s.sequence(),
                START + 1_000_000_000L, 0, input, forcedEntry);
        store.commit(t);
        game.committed(t, START);
        return t;
    }

    /** Spin one game, returning every transition in order. */
    private java.util.List<GameTransition> spinT(NoLcdGame game, Session s, String forcedEntry)
            throws Exception {
        var transitions = new java.util.ArrayList<GameTransition>();
        if (s.state() == Session.GameState.SEATED_READY || s.state() == Session.GameState.BIG_READY) {
            var bet = actT(game, s, PacketType.SPACE_ACTION, null, null);
            transitions.add(bet);
            s = bet.after();
        }
        var lever = actT(game, s, PacketType.SPACE_ACTION, null, forcedEntry);
        transitions.add(lever);
        s = lever.after();
        if (s.state() == Session.GameState.NORMAL_SPINNING
                || s.state() == Session.GameState.BIG_SPINNING) {
            for (var stop : java.util.List.of(PacketType.STOP_LEFT, PacketType.STOP_CENTER,
                    PacketType.STOP_RIGHT)) {
                int press = stop == PacketType.STOP_LEFT ? 5 : stop == PacketType.STOP_CENTER ? 12 : 19;
                var t = actT(game, s, stop, press, null);
                transitions.add(t);
                s = t.after();
            }
        }
        return transitions;
    }

    private static String scheduledBonusType(GameTransition t, PacketType type) {
        return t.scheduled().stream().filter(x -> x.packet().packetType() == type)
                .map(x -> x.packet().payload().get("bonusType").getAsString())
                .findFirst().orElse(null);
    }

    private java.util.List<String> bonusHistory(int machine) throws Exception {
        return db.rows("SELECT bonus_type,games FROM bonus_history WHERE machine_id=? ORDER BY id",
                        machine)
                .stream().map(r -> r.get("bonus_type") + ":" + ((Number) r.get("games")).longValue())
                .toList();
    }

    private Session seatNoLcd() throws Exception {
        Session s = seat(50, 100000);
        db.sql("UPDATE machines SET machine_type='NO_LCD' WHERE machine_id=?", s.machine());
        return s;
    }

    @Test void settingTableProbabilities() {
        double[] weakSuccess = {0, 0.18, 0.22, 0.19, 0.23, 0.19, 0.23};
        for (int setting = 1; setting <= 6; setting++) {
            double success = NoLcdOdds.omenSuccessRate(NoLcdOdds.WEAK_DEFAULT_WIN,
                    NoLcdOdds.weakUpgradeRate(setting), 1.0 / 24);
            assertEquals(weakSuccess[setting], success, 0.002, "setting " + setting);
            double continuation = 1 - Math.pow(1 - NoLcdOdds.judgeHitRate(setting), NoLcdOdds.JUDGE_GAMES);
            assertEquals(NoLcdOdds.continuationRate(setting), continuation, 0.002, "setting " + setting);
        }
        assertEquals(0.682, NoLcdOdds.omenSuccessRate(NoLcdOdds.STRONG_DEFAULT_WIN,
                NoLcdOdds.STRONG_UPGRADE_RATE, 1.0 / 12), 0.002);
        // Odd settings: heavier first hit, larger gain. Even: lighter, smaller.
        assertTrue(NoLcdOdds.weakOmenRate(1) < NoLcdOdds.weakOmenRate(2));
        assertTrue(NoLcdOdds.blueTransitionRate(1) > NoLcdOdds.blueTransitionRate(2));
    }

    @Test void weakOmenEntryAlignsBarAndHidesInternalBonus() throws Exception {
        var g = game();
        Session s = spin(g, seatNoLcd(), "WEAK");
        for (Reel reel : Reel.values())
            assertEquals(NoLcdReels.Icon.BAR,
                    NoLcdReels.row(reel, (int) s.number("display_" + reel.name().toLowerCase() + "_stop"), 0));
        var publicState = s.publicState();
        assertEquals("OMEN_WEAK", publicState.get("noLcdPhase").getAsString());
        assertEquals(32, publicState.get("noLcdRemaining").getAsInt());
        assertFalse(publicState.toString().contains("OmenBonus"));
        assertFalse(publicState.toString().contains("AnnounceIn"));
    }


    @Test void omenEntryAutoStopsAllReelsSimultaneously() throws Exception {
        var g = game();
        Session s = seatNoLcd();
        s = act(g, s, PacketType.SPACE_ACTION, null, null); // bet
        var t = g.plan(s, PacketType.SPACE_ACTION, s.sequence() + 1, 6, NOW, START + 1_000_000_000L, 0, null, "WEAK");
        assertTrue(t.lever() && t.finished(), "announcement spin finishes without stop input");
        assertEquals(Session.GameState.SEATED_READY, t.after().state());
        var stops = t.scheduled().stream().filter(x -> x.packet().packetType() == PacketType.REEL_STOP).toList();
        assertEquals(3, stops.size());
        for (var stop : stops) {
            assertEquals(NoLcdGame.AUTO_STOP_DELAY_MS, stop.delayMs(), "all reels stop at the same time");
            assertTrue(stop.packet().payload().get("automatic").getAsBoolean());
            assertEquals(0, stop.packet().payload().get("durationMs").getAsInt());
        }
        assertEquals(700, NoLcdGame.AUTO_STOP_DELAY_MS);
        var start = t.afterStart().stream().filter(x -> x.packetType() == PacketType.SPIN_START).findFirst().orElseThrow();
        assertEquals(ReelMotion.Profile.REVERSE_FAST.name(), start.payload().get("animation").getAsString());
        assertTrue(start.payload().getAsJsonObject("stopHints").isEmpty(), "no manual stop hints");
        // Post-transition phase, not the pre-lever NORMAL/0: the client's
        // reverse-trajectory correction keys its target off this.
        assertEquals("OMEN_WEAK", start.payload().get("noLcdPhase").getAsString());
        assertEquals(32, start.payload().get("noLcdRemaining").getAsInt());
        // Spectator snapshot reconstruction data: presentation start,
        // omen-entry flag and alignment phase, in SPIN_START and in the
        // public state a snapshot is built from.
        assertTrue(start.payload().get("noLcdReverseEntry").getAsBoolean());
        assertEquals("OMEN_WEAK", start.payload().get("noLcdReversePhase").getAsString());
        long reverseStartMs = start.payload().get("noLcdReverseStartMs").getAsLong();
        assertTrue(Math.abs(System.currentTimeMillis() - reverseStartMs) < 60_000);
        var afterPublic = t.after().publicState();
        assertEquals(reverseStartMs, afterPublic.get("noLcdReverseStartMs").getAsLong());
        assertTrue(afterPublic.get("noLcdReverseEntry").getAsBoolean());
        assertEquals("OMEN_WEAK", afterPublic.get("noLcdReversePhase").getAsString());
        Session after = store.commit(t);
        g.committed(t, START);
        for (Reel reel : Reel.values())
            assertEquals(NoLcdReels.Icon.BAR,
                    NoLcdReels.row(reel, (int) after.number("display_" + reel.name().toLowerCase() + "_stop"), 0));
    }

    @Test void noStopHintsAreSent() throws Exception {
        // The hint table is a function of the internal context; sending it
        // would leak the role / tenpai target / held bonus before stopping.
        var g = game();
        Session s = seatNoLcd();
        s = act(g, s, PacketType.SPACE_ACTION, null, null); // bet
        var lever = g.plan(s, PacketType.SPACE_ACTION, s.sequence() + 1, 6, NOW,
                START + 1_000_000_000L, 0, null, "MIDDLE_CHERRY");
        Session spinning = store.commit(lever);
        var start = g.committed(lever, START).stream()
                .filter(x -> x.packetType() == PacketType.SPIN_START).findFirst().orElseThrow();
        assertTrue(start.payload().getAsJsonObject("stopHints").isEmpty(), "SPIN_START hints must be empty");
        var stop = g.plan(spinning, PacketType.STOP_LEFT, spinning.sequence() + 1, 6, NOW,
                START + 1_000_000_000L, 0, 5, null);
        var reelStop = stop.packets().stream()
                .filter(x -> x.packetType() == PacketType.REEL_STOP).findFirst().orElseThrow();
        assertTrue(reelStop.payload().getAsJsonObject("nextStopHints").isEmpty(),
                "REEL_STOP next hints must be empty");
    }

    @Test void omenSpinCarriesOmenContext() throws Exception {
        var g = game();
        Session s = spin(g, seatNoLcd(), "WEAK");
        s = act(g, s, PacketType.SPACE_ACTION, null, null); // bet
        s = act(g, s, PacketType.SPACE_ACTION, null, null); // omen game lever
        assertEquals("WEAK", s.machineState().get("noLcdSpinOmen").getAsString());
    }

    @Test void finalOmenGameUpgradeAnnouncesInSameGame() throws Exception {
        // Remaining 1 with two rare roles already drawn: a rare role on the
        // final game guarantees the upgrade, and that game itself must be
        // the announcement. The omen must never extend to a 33rd game or
        // bump the remaining display back up.
        int announced = 0, ended = 0;
        var g = game();
        for (int seed = 0; seed < 120; seed++) {
            Session s = spin(g, seatNoLcd(), "WEAK");
            var ms = s.machineState();
            ms.addProperty("noLcdOmenRemaining", 1);
            ms.addProperty("noLcdOmenRare", 2);
            ms.addProperty("noLcdOmenBonus", false);
            ms.addProperty("noLcdAnnounceIn", 0);
            db.sql("UPDATE player_sessions SET machine_state_json=? WHERE player_uuid=?",
                    ms.toString(), s.player().toString());
            s = db.state().session(s.player());
            assertEquals(1, s.publicState().get("noLcdRemaining").getAsInt());
            if (s.state() == Session.GameState.SEATED_READY)
                s = act(g, s, PacketType.SPACE_ACTION, null, null);
            s = act(g, s, PacketType.SPACE_ACTION, null, null); // final omen game
            if (s.state() == Session.GameState.NORMAL_SPINNING) {
                s = act(g, s, PacketType.STOP_LEFT, 5, null);
                s = act(g, s, PacketType.STOP_CENTER, 12, null);
                s = act(g, s, PacketType.STOP_RIGHT, 19, null);
            }
            String phase = s.publicState().get("noLcdPhase").getAsString();
            assertNotEquals("OMEN_WEAK", phase, "omen extended past 32 games, seed " + seed);
            if (s.state() == Session.GameState.BIG_READY) {
                announced++;
                assertEquals("AT_RED", phase);
            } else {
                ended++;
                assertEquals("NORMAL", phase, "seed " + seed);
                assertEquals(0, s.publicState().get("noLcdRemaining").getAsInt());
            }
        }
        assertTrue(announced > 0, "final-game rare role must announce in the same game");
        assertTrue(ended > 0, "non-rare final game must end the omen");
    }

    /**
     * Exhaustive free play (every stop order x press combination, bonus
     * states mixing the 75% weird-right draw) with the calibrated draw
     * rates from NoLcdOdds: display rates must match the specification
     * (double 20%, triple 5% without / 15% with a held bonus).
     */
    @Test void tenpaiDisplayRatesMatchSpecExhaustive() {
        var control = new NoLcdControl();
        for (boolean strong : new boolean[]{false, true}) {
            for (boolean bonus : new boolean[]{false, true}) {
                var omen = strong ? NoLcdControl.Omen.STRONG : NoLcdControl.Omen.WEAK;
                double[][] dist = new double[3][];
                int[] targets = {0, 2, 3};
                for (int i = 0; i < 3; i++) {
                    if (bonus) {
                        double[] weird = tenpaiDistribution(control, NoLcdControl.Context.omen(
                                NoLcdRole.MISS, omen, targets[i], true, true));
                        double[] normal = tenpaiDistribution(control, NoLcdControl.Context.omen(
                                NoLcdRole.MISS, omen, targets[i], true, false));
                        dist[i] = new double[4];
                        for (int k = 0; k < 4; k++) dist[i][k] = 0.75 * weird[k] + 0.25 * normal[k];
                    } else {
                        dist[i] = tenpaiDistribution(control, NoLcdControl.Context.omen(
                                NoLcdRole.MISS, omen, targets[i], false, false));
                    }
                }
                double pDouble = NoLcdOdds.tenpaiDoubleDrawRate(strong, bonus);
                double pTriple = NoLcdOdds.tenpaiTripleDrawRate(strong, bonus);
                double pPlain = 1 - pDouble - pTriple;
                double effDouble = pPlain * dist[0][2] + pDouble * dist[1][2] + pTriple * dist[2][2];
                double effTriple = pPlain * dist[0][3] + pDouble * dist[1][3] + pTriple * dist[2][3];
                String label = "strong=" + strong + " bonus=" + bonus;
                assertEquals(0.20, effDouble, 0.002, label + " double");
                assertEquals(bonus ? 0.15 : 0.05, effTriple, 0.002, label + " triple");
            }
        }
    }

    private static double[] tenpaiDistribution(NoLcdControl control, NoLcdControl.Context context) {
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

    @Test void middleCherryIsNormalSpinNotReverse() throws Exception {
        var g = game();
        Session s = seatNoLcd();
        s = act(g, s, PacketType.SPACE_ACTION, null, null); // bet
        var t = g.plan(s, PacketType.SPACE_ACTION, s.sequence() + 1, 6, NOW, START + 1_000_000_000L, 0, null, "MIDDLE_CHERRY");
        assertTrue(t.lever() && !t.finished(), "middle cherry still needs manual stops");
        assertEquals(ReelMotion.Profile.NORMAL.name(), t.after().text("motion_profile"));
        assertTrue(t.scheduled().stream().noneMatch(x -> x.packet().packetType() == PacketType.REEL_STOP));
    }

    @Test void strongOmenResolvesWithinOmenGames() throws Exception {
        var g = game();
        Session s = spin(g, seatNoLcd(), "STRONG");
        assertEquals("OMEN_STRONG", s.publicState().get("noLcdPhase").getAsString());
        for (int i = 0; i < 40 && s.state() != Session.GameState.BIG_READY; i++) s = spin(g, s);
        String phase = s.publicState().get("noLcdPhase").getAsString();
        assertTrue(s.state() == Session.GameState.BIG_READY || phase.equals("NORMAL"),
                "omen must announce or end, phase=" + phase);
    }

    @Test void middleCherryDirectsToBlueWithOneSet() throws Exception {
        var g = game();
        Session s = spin(g, seatNoLcd(), "MIDDLE_CHERRY");
        assertEquals(Session.GameState.BIG_READY, s.state());
        assertEquals(NoLcdReels.Icon.CHERRY,
                NoLcdReels.row(Reel.LEFT, (int) s.number("display_left_stop"), 0));
        var publicState = s.publicState();
        assertEquals("AT_BLUE", publicState.get("noLcdPhase").getAsString());
        assertEquals(30, publicState.get("noLcdRemaining").getAsInt());
        assertFalse(publicState.get("noLcdBlueStockLamp").getAsBoolean());
    }

    /**
     * Omen entry split: 75% rare-role trigger (entry on the next game),
     * 25% nazo (entry on the drawing lever). The unconditional entry rate
     * per normal-phase lever must stay exactly the agreed table, so the
     * free-lever draws are scaled for the lever a pending entry occupies.
     */
    @Test void omenEntrySplitKeepsTotalRatesAnalytically() {
        for (int setting = 1; setting <= 6; setting++) {
            double entry = NoLcdOdds.omenEntryRate(setting);
            double free = 1 - NoLcdOdds.OMEN_RARE_TRIGGER_SHARE * entry;
            // Unconditional per normal-phase lever: nazo part + rare part.
            assertEquals(NoLcdOdds.weakOmenRate(setting),
                    free * NoLcdOdds.nazoWeakOmenRate(setting)
                            + NoLcdOdds.OMEN_RARE_TRIGGER_SHARE * NoLcdOdds.weakOmenRate(setting),
                    1e-12, "weak total setting " + setting);
            assertEquals(NoLcdOdds.STRONG_OMEN_RATE,
                    free * NoLcdOdds.nazoStrongOmenRate(setting)
                            + NoLcdOdds.OMEN_RARE_TRIGGER_SHARE * NoLcdOdds.STRONG_OMEN_RATE,
                    1e-12, "strong total setting " + setting);
            assertEquals(NoLcdOdds.MIDDLE_CHERRY_RATE,
                    free * NoLcdOdds.middleCherryRateOnFreeLever(setting),
                    1e-12, "middle cherry total setting " + setting);
            double roleFree = 1 - NoLcdOdds.middleCherryRateOnFreeLever(setting)
                    - NoLcdOdds.nazoWeakOmenRate(setting) - NoLcdOdds.nazoStrongOmenRate(setting);
            assertEquals(1 - entry - NoLcdOdds.MIDDLE_CHERRY_RATE, free * roleFree,
                    1e-12, "role games setting " + setting);
            // Per rare role: the unscaled share formula, within the scaling.
            assertEquals(0.75 * NoLcdOdds.weakOmenRate(setting) / (1.0 / 32),
                    NoLcdOdds.rareTriggerWeakRate(setting), 0.001, "per-rare weak setting " + setting);
            assertEquals(0.75 * (1.0 / 1200) / (1.0 / 32),
                    NoLcdOdds.rareTriggerStrongRate(setting), 0.0005, "per-rare strong setting " + setting);
        }
        // Setting 1 headline numbers: weak about 9.8% per rare role, strong about 2%.
        assertEquals(0.098, NoLcdOdds.rareTriggerWeakRate(1), 0.001);
        assertEquals(0.020, NoLcdOdds.rareTriggerStrongRate(1), 0.0005);
    }

    @Test void omenEntrySplitSimulationMatchesTable() {
        for (int setting : new int[]{1, 6}) {
            var rng = new SplittableRandom(12345 + setting);
            int levers = 2_000_000;
            long weakEntries = 0, strongEntries = 0, rareTriggered = 0;
            long weakTriggered = 0, strongTriggered = 0, rareRoles = 0;
            NoLcdOdds.PendingOmen pending = NoLcdOdds.PendingOmen.NONE;
            for (int i = 0; i < levers; i++) {
                if (pending != NoLcdOdds.PendingOmen.NONE) {
                    if (pending == NoLcdOdds.PendingOmen.WEAK) weakEntries++; else strongEntries++;
                    pending = NoLcdOdds.PendingOmen.NONE;
                    continue;
                }
                switch (NoLcdOdds.drawNormalLever(rng, setting)) {
                    case MIDDLE_CHERRY -> { }
                    case NAZO_WEAK -> weakEntries++;
                    case NAZO_STRONG -> strongEntries++;
                    case ROLE -> {
                        if (NoLcdOdds.drawNormalRole(rng).rare()) {
                            rareRoles++;
                            pending = NoLcdOdds.drawRareTrigger(rng, setting);
                            if (pending == NoLcdOdds.PendingOmen.WEAK) { rareTriggered++; weakTriggered++; }
                            if (pending == NoLcdOdds.PendingOmen.STRONG) { rareTriggered++; strongTriggered++; }
                        }
                    }
                }
            }
            String label = "setting " + setting;
            assertEquals(NoLcdOdds.weakOmenRate(setting), (double) weakEntries / levers,
                    NoLcdOdds.weakOmenRate(setting) * 0.04, label + " weak entry rate");
            assertEquals(NoLcdOdds.STRONG_OMEN_RATE, (double) strongEntries / levers,
                    NoLcdOdds.STRONG_OMEN_RATE * 0.08, label + " strong entry rate");
            assertEquals(0.75, (double) rareTriggered / (weakEntries + strongEntries), 0.02,
                    label + " rare-triggered share");
            assertEquals(NoLcdOdds.rareTriggerWeakRate(setting), (double) weakTriggered / rareRoles, 0.004,
                    label + " weak per rare role");
            assertEquals(NoLcdOdds.rareTriggerStrongRate(setting), (double) strongTriggered / rareRoles, 0.002,
                    label + " strong per rare role");
        }
    }

    private Session craftState(Session s, String machineStateJson) throws Exception {
        db.sql("UPDATE player_sessions SET machine_state_json=? WHERE player_uuid=?",
                machineStateJson, s.player().toString());
        return db.state().session(s.player());
    }

    @Test void pendingOmenIsHiddenThenEntersOnNextGame() throws Exception {
        var g = game();
        Session s = craftState(seatNoLcd(), "{\"noLcdPhase\":\"NORMAL\",\"noLcdPendingOmen\":\"WEAK\"}");
        var before = s.publicState();
        assertEquals("NORMAL", before.get("noLcdPhase").getAsString(), "pending entry must not show");
        assertFalse(before.toString().contains("Pending"));
        assertFalse(before.get("lampOn").getAsBoolean());
        s = spin(g, s);
        assertEquals("OMEN_WEAK", s.publicState().get("noLcdPhase").getAsString());
        assertEquals(32, s.publicState().get("noLcdRemaining").getAsInt());
        for (Reel reel : Reel.values())
            assertEquals(NoLcdReels.Icon.BAR,
                    NoLcdReels.row(reel, (int) s.number("display_" + reel.name().toLowerCase() + "_stop"), 0));
        assertFalse(s.machineState().has("noLcdPendingOmen"), "held entry consumed by the entry lever");
        assertEquals(s.machineState().get("noLcdOmenBonus").getAsBoolean(),
                s.publicState().get("lampOn").getAsBoolean(), "lamp follows the default win at entry");

        Session strong = craftState(seatNoLcd(), "{\"noLcdPhase\":\"NORMAL\",\"noLcdPendingOmen\":\"STRONG\"}");
        strong = spin(g, strong);
        assertEquals("OMEN_STRONG", strong.publicState().get("noLcdPhase").getAsString());
        assertEquals(NoLcdReels.Icon.STRONG_BAR,
                NoLcdReels.row(Reel.CENTER, (int) strong.number("display_center_stop"), 0));
        assertEquals(strong.machineState().get("noLcdOmenBonus").getAsBoolean(),
                strong.publicState().get("lampOn").getAsBoolean());
    }

    @Test void pendingOmenSurvivesLeavingExpiryAndTypeChangeGuard() throws Exception {
        var g = game();
        Session s = craftState(seatNoLcd(), "{\"noLcdPhase\":\"NORMAL\",\"noLcdPendingOmen\":\"WEAK\"}");
        db.sql("UPDATE player_sessions SET credit=0,held_medals=0 WHERE player_uuid=?", s.player().toString());
        s = db.state().session(s.player());
        // Explicit close with no balance must not delete the session.
        String closed = db.closeSession(s.player(), s.id(), s.machine(), s.sequence() + 1, NOW, 60_000);
        assertEquals("USER_CLOSE_GRACE", closed);
        s = db.state().session(s.player());
        assertNotNull(s);
        assertEquals(Session.Lifecycle.SUSPENDED_GRACE, s.lifecycle());
        assertEquals(Long.MAX_VALUE, s.number("lock_expires_at"));
        assertEquals("WEAK", s.machineState().get("noLcdPendingOmen").getAsString());
        // Expiry extends instead of settling/releasing.
        db.expire(NOW + 10_000_000L);
        s = db.state().session(s.player());
        assertEquals(Session.Lifecycle.SUSPENDED_GRACE, s.lifecycle());
        assertEquals("WEAK", s.machineState().get("noLcdPendingOmen").getAsString());
        // Force-leave / recovery cashout must refuse while the entry is held.
        var economy = new EconomyStore(db);
        var recovery = new RecoveryStore(db, config, new StopSolver(new StopCatalogue()));
        var player = s.player();
        assertThrows(DomainException.class,
                () -> economy.forceLeaveSuspendedToWallet(player, recovery, NOW + 1));
        assertThrows(DomainException.class,
                () -> economy.prepareRecoveryCashout(player, recovery, NOW + 1));
        // Machine-type change and removal are blocked by the entitlement.
        db.sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL WHERE player_uuid=?",
                s.player().toString());
        int machine = s.machine();
        assertThrows(DomainException.class, () -> db.setMachineType(machine, MachineType.JUGGLER, NOW + 2));
        assertThrows(DomainException.class, () -> db.remove(machine, NOW + 2));
        // Reseating resumes with the held entry intact and it enters.
        db.sql("UPDATE player_sessions SET credit=50,held_medals=1000 WHERE player_uuid=?", s.player().toString());
        s = db.seat(s.player(), machine, NOW + 3);
        assertEquals("WEAK", s.machineState().get("noLcdPendingOmen").getAsString());
        s = spin(g, s);
        assertEquals("OMEN_WEAK", s.publicState().get("noLcdPhase").getAsString());
    }

    @Test void lampFollowsOmenBonusThroughEntryUpgradeAnnounceAndEnd() throws Exception {
        var g = game();
        // Entry default win (strong, 20%): lamp on exactly when bonus held.
        Session s = seatNoLcd();
        boolean sawLit = false, sawDark = false;
        for (int i = 0; i < 60 && !(sawLit && sawDark); i++) {
            s = spin(g, s, "STRONG");
            boolean bonus = s.machineState().get("noLcdOmenBonus").getAsBoolean();
            assertEquals(bonus, s.publicState().get("lampOn").getAsBoolean(), "entry lamp, try " + i);
            sawLit |= bonus;
            sawDark |= !bonus;
            s = craftState(s, "{\"noLcdPhase\":\"NORMAL\"}");
            db.sql("UPDATE player_sessions SET game_state='SEATED_READY' WHERE player_uuid=?",
                    s.player().toString());
            s = db.state().session(s.player());
        }
        assertTrue(sawLit && sawDark, "both default-win outcomes must occur");

        // Upgrade during the omen lights the lamp on that game.
        s = craftState(s, "{\"noLcdPhase\":\"OMEN\",\"noLcdOmenKind\":\"WEAK\","
                + "\"noLcdOmenRemaining\":20,\"noLcdOmenRare\":2,\"noLcdOmenBonus\":false,\"noLcdAnnounceIn\":0}");
        boolean upgraded = false;
        for (int i = 0; i < 500 && !upgraded; i++) {
            s = spin(g, s);
            boolean bonus = s.machineState().has("noLcdOmenBonus")
                    && s.machineState().get("noLcdOmenBonus").getAsBoolean();
            boolean omen = "OMEN".equals(s.machineState().get("noLcdPhase").getAsString());
            assertEquals(omen && bonus, s.publicState().get("lampOn").getAsBoolean(),
                    "omen lamp invariant, try " + i);
            upgraded = omen && bonus;
            if (!upgraded) {
                var ms = s.machineState();
                ms.addProperty("noLcdPhase", "OMEN");
                ms.addProperty("noLcdOmenKind", "WEAK");
                ms.addProperty("noLcdOmenRemaining", 20);
                ms.addProperty("noLcdOmenRare", 2);
                ms.addProperty("noLcdOmenBonus", false);
                ms.addProperty("noLcdAnnounceIn", 0);
                s = craftState(s, ms.toString());
            }
        }
        assertTrue(upgraded, "third rare role must upgrade and light the lamp");

        // Announcement spin turns the lamp out and moves to the AT.
        var ms = s.machineState();
        ms.addProperty("noLcdAnnounceIn", 1);
        ms.addProperty("noLcdOmenRemaining", 5);
        s = craftState(s, ms.toString());
        db.sql("UPDATE player_sessions SET lamp_on=1 WHERE player_uuid=?", s.player().toString());
        s = db.state().session(s.player());
        assertTrue(s.publicState().get("lampOn").getAsBoolean());
        s = spin(g, s);
        assertEquals("AT_RED", s.publicState().get("noLcdPhase").getAsString());
        assertFalse(s.publicState().get("lampOn").getAsBoolean(), "lamp out at announcement / in AT");

        // A fake omen ending leaves the lamp out.
        Session fake = craftState(seatNoLcd(), "{\"noLcdPhase\":\"OMEN\",\"noLcdOmenKind\":\"WEAK\","
                + "\"noLcdOmenRemaining\":1,\"noLcdOmenRare\":0,\"noLcdOmenBonus\":false,\"noLcdAnnounceIn\":0}");
        fake = spin(g, fake);
        assertNotEquals("OMEN_WEAK", fake.publicState().get("noLcdPhase").getAsString());
        assertFalse(fake.publicState().get("lampOn").getAsBoolean());

        // Middle cherry direct blue-7: no omen, lamp out.
        Session direct = spin(g, seatNoLcd(), "MIDDLE_CHERRY");
        assertEquals("AT_BLUE", direct.publicState().get("noLcdPhase").getAsString());
        assertFalse(direct.publicState().get("lampOn").getAsBoolean());
        // The next lever is the blue-7 alignment set-entry spin.
        JsonObject directStart = leverStart(g, direct, null);
        assertEquals("AT_BLUE", directStart.get("noLcdPhase").getAsString());
        assertEquals(NoLcdOdds.BLUE_SET_GAMES - 1, directStart.get("noLcdRemaining").getAsInt());
    }

    /** Lever a reverse-spin announcement and return its SPIN_START payload. */
    private JsonObject leverStart(NoLcdGame game, Session s, String forcedEntry) throws Exception {
        if (s.state() == Session.GameState.SEATED_READY || s.state() == Session.GameState.BIG_READY)
            s = act(game, s, PacketType.SPACE_ACTION, null, null);
        var t = game.plan(s, PacketType.SPACE_ACTION, s.sequence() + 1, 6, NOW + s.sequence(),
                START + 1_000_000_000L, 0, null, forcedEntry);
        assertTrue(t.lever() && t.finished(), "reverse spin must auto-finish");
        var start = t.afterStart().stream().filter(x -> x.packetType() == PacketType.SPIN_START)
                .findFirst().orElseThrow().payload();
        // SPIN_START phase fields must equal the post-transition public state.
        var after = t.after().publicState();
        assertEquals(after.get("noLcdPhase").getAsString(), start.get("noLcdPhase").getAsString());
        assertEquals(after.get("noLcdRemaining").getAsInt(), start.get("noLcdRemaining").getAsInt());
        assertEquals(after.get("noLcdBlueStockLamp").getAsBoolean(),
                start.get("noLcdBlueStockLamp").getAsBoolean());
        store.commit(t);
        game.committed(t, START);
        return start;
    }

    @Test void reverseSpinStartCarriesPostTransitionPhase() throws Exception {
        var g = game();
        // Strong entry from NORMAL.
        JsonObject start = leverStart(g, seatNoLcd(), "STRONG");
        assertEquals("OMEN_STRONG", start.get("noLcdPhase").getAsString());
        assertEquals(32, start.get("noLcdRemaining").getAsInt());

        // Rare-triggered (pending) weak entry from NORMAL.
        Session pending = craftState(seatNoLcd(),
                "{\"noLcdPhase\":\"NORMAL\",\"noLcdPendingOmen\":\"WEAK\"}");
        start = leverStart(g, pending, null);
        assertEquals("OMEN_WEAK", start.get("noLcdPhase").getAsString());
        assertEquals(32, start.get("noLcdRemaining").getAsInt());

        // Announcement from OMEN: AT_RED with the full red set remaining.
        Session announce = craftState(seatNoLcd(), "{\"noLcdPhase\":\"OMEN\",\"noLcdOmenKind\":\"WEAK\","
                + "\"noLcdOmenRemaining\":5,\"noLcdOmenRare\":0,\"noLcdOmenBonus\":true,\"noLcdAnnounceIn\":1}");
        start = leverStart(g, announce, null);
        assertEquals("AT_RED", start.get("noLcdPhase").getAsString());
        assertEquals(NoLcdOdds.RED_SET_GAMES, start.get("noLcdRemaining").getAsInt());

        // Red set entry after the judge: remaining already counts this game.
        Session red = craftState(seatNoLcd(),
                "{\"noLcdPhase\":\"AT_RED\",\"noLcdAtRemaining\":15,\"noLcdSetEntry\":\"RED7\"}");
        db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type='BIG' WHERE player_uuid=?",
                red.player().toString());
        red = db.state().session(red.player());
        start = leverStart(g, red, null);
        assertEquals("AT_RED", start.get("noLcdPhase").getAsString());
        assertEquals(14, start.get("noLcdRemaining").getAsInt());

        // Blue set entry: AT_BLUE, remaining counts this game, stock lamp on.
        Session blue = craftState(seatNoLcd(),
                "{\"noLcdPhase\":\"AT_BLUE\",\"noLcdAtRemaining\":30,\"noLcdBlueSets\":2,\"noLcdSetEntry\":\"BLUE7\"}");
        db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type='BIG' WHERE player_uuid=?",
                blue.player().toString());
        blue = db.state().session(blue.player());
        start = leverStart(g, blue, null);
        assertEquals("AT_BLUE", start.get("noLcdPhase").getAsString());
        assertEquals(29, start.get("noLcdRemaining").getAsInt());
        assertTrue(start.get("noLcdBlueStockLamp").getAsBoolean());
    }


    private static void assertReverseDisplayed(JsonObject publicState, String phase, int remaining,
                                               boolean blueStockLamp, boolean lampOn) {
        assertEquals(phase, publicState.get("noLcdReverseDisplayedPhase").getAsString(),
                "pre-spin phase held for mid-reverse spectators");
        assertEquals(remaining, publicState.get("noLcdReverseDisplayedRemaining").getAsInt());
        assertEquals(blueStockLamp,
                publicState.get("noLcdReverseDisplayedBlueStockLamp").getAsBoolean());
        assertEquals(lampOn, publicState.get("noLcdReverseDisplayedLampOn").getAsBoolean(),
                "pre-spin chance lamp held for mid-reverse spectators");
    }

    /**
     * Regression: autoFinish must record the pre-spin presentation in
     * noLcdReverseDisplayed* even though finish() -> clearSpin() deletes
     * the noLcdPreSpin* fields it is copied from. Without it a spectator
     * joining inside the 700 ms reverse spin sees the post-transition
     * lamp/phase (announcement: lamp out, AT_RED) 700 ms early.
     */
    @Test void reverseSpinRecordsPreSpinDisplayedPresentation() throws Exception {
        var g = game();
        // Announcement from a lit omen: displayed stays OMEN_WEAK / lamp on
        // while the post-transition state is already AT_RED / lamp out.
        Session announce = craftState(seatNoLcd(), "{\"noLcdPhase\":\"OMEN\",\"noLcdOmenKind\":\"WEAK\","
                + "\"noLcdOmenRemaining\":5,\"noLcdOmenRare\":0,\"noLcdOmenBonus\":true,\"noLcdAnnounceIn\":1}");
        db.sql("UPDATE player_sessions SET lamp_on=1 WHERE player_uuid=?", announce.player().toString());
        announce = db.state().session(announce.player());
        var lever = spinT(g, announce, null).stream().filter(GameTransition::finished)
                .findFirst().orElseThrow();
        var after = lever.after().publicState();
        assertEquals("AT_RED", after.get("noLcdPhase").getAsString());
        assertFalse(after.get("lampOn").getAsBoolean());
        assertReverseDisplayed(after, "OMEN_WEAK", 5, false, true);

        // Omen entry from NORMAL: displayed stays NORMAL / lamp out while
        // the post-transition state is already OMEN_WEAK with 32 games.
        lever = spinT(g, seatNoLcd(), "WEAK").stream().filter(GameTransition::finished)
                .findFirst().orElseThrow();
        after = lever.after().publicState();
        assertEquals("OMEN_WEAK", after.get("noLcdPhase").getAsString());
        assertReverseDisplayed(after, "NORMAL", 0, false, false);

        // Blue-stock draw inside a blue set: displayed keeps the pre-spin
        // remaining count and the still-dark blue-stock icon while the
        // post-transition state already shows the icon lit.
        Session blue = craftState(seatNoLcd(),
                "{\"noLcdPhase\":\"AT_BLUE\",\"noLcdAtRemaining\":30,\"noLcdBlueSets\":1}");
        db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type='BIG' WHERE player_uuid=?",
                blue.player().toString());
        blue = db.state().session(blue.player());
        blue = act(g, blue, PacketType.SPACE_ACTION, null, null); // bet
        boolean stocked = false;
        for (int i = 0; i < 600 && !stocked; i++) {
            // Plan-only lever attempts from the same betted state, as in
            // blueStockDrawCountsBigPerStock: nothing is committed.
            var t = g.plan(blue, PacketType.SPACE_ACTION, blue.sequence() + 1, 6, NOW,
                    START + 1_000_000_000L, 0, null, null);
            if (t.finished()) {
                stocked = true;
                after = t.after().publicState();
                assertEquals("AT_BLUE", after.get("noLcdPhase").getAsString());
                assertEquals(29, after.get("noLcdRemaining").getAsInt());
                assertTrue(after.get("noLcdBlueStockLamp").getAsBoolean(),
                        "post-transition blue icon is already lit in the snapshot");
                assertReverseDisplayed(after, "AT_BLUE", 30, false, false);
            }
        }
        assertTrue(stocked, "stock draw must occur");
    }

    /**
     * Statistics判定: red-7 set = REG, blue-7 stock = BIG per stock.
     * Announcement red counts REG, middle-cherry blue counts its initial
     * stock as BIG, and the data-lamp history/stats follow the same判定.
     */
    @Test void redSetCountsRegAndMiddleCherryBlueCountsBig() throws Exception {
        var g = game();
        Session announce = craftState(seatNoLcd(), "{\"noLcdPhase\":\"OMEN\",\"noLcdOmenKind\":\"WEAK\","
                + "\"noLcdOmenRemaining\":5,\"noLcdOmenRare\":0,\"noLcdOmenBonus\":true,\"noLcdAnnounceIn\":1}");
        var transitions = spinT(g, announce, null);
        var counted = transitions.stream().filter(t -> t.bonusStarted() != null).toList();
        assertEquals(1, counted.size());
        assertEquals("REG", counted.getFirst().bonusStarted(), "red-7 set is REG");
        assertEquals("REG", scheduledBonusType(counted.getFirst(), PacketType.BONUS_START));
        assertEquals("REG", counted.getFirst().after().text("bonus_type"));
        assertEquals("AT_RED", counted.getFirst().after().publicState().get("noLcdPhase").getAsString());
        var history = bonusHistory(announce.machine());
        assertEquals(1, history.size());
        assertTrue(history.getFirst().startsWith("REG:"), history.toString());
        assertEquals(1, scalar("SELECT reg_count FROM machine_period_stats WHERE machine_id=?",
                announce.machine()));
        assertEquals(0, scalar("SELECT big_count FROM machine_period_stats WHERE machine_id=?",
                announce.machine()));

        Session direct = seatNoLcd();
        transitions = spinT(g, direct, "MIDDLE_CHERRY");
        counted = transitions.stream().filter(t -> t.bonusStarted() != null).toList();
        assertEquals(1, counted.size());
        assertEquals("BIG", counted.getFirst().bonusStarted(),
                "initial blue stock counts as one BIG");
        assertEquals("BIG", scheduledBonusType(counted.getFirst(), PacketType.BONUS_START));
        assertEquals("BIG", counted.getFirst().after().text("bonus_type"));
        history = bonusHistory(direct.machine());
        assertEquals(1, history.size());
        assertTrue(history.getFirst().startsWith("BIG:"), history.toString());
        assertEquals(1, scalar("SELECT big_count FROM machine_period_stats WHERE machine_id=?",
                direct.machine()));
        assertEquals(0, scalar("SELECT reg_count FROM machine_period_stats WHERE machine_id=?",
                direct.machine()));
    }

    /**
     * Continuation judge success grants a new counted set (red = another
     * REG, blue entry = BIG for its initial stock), with zero normal games
     * in the history interval; judge failure ends with the last set's type.
     */
    @Test void judgeContinuationCountsNewSetAndEndKeepsLastType() throws Exception {
        var g = game();
        boolean sawRed = false, sawBlue = false;
        for (int i = 0; i < 400 && !(sawRed && sawBlue); i++) {
            Session s = craftState(seatNoLcd(),
                    "{\"noLcdPhase\":\"AT_JUDGE\",\"noLcdAtRemaining\":1,\"noLcdJudgeHit\":true}");
            db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type='REG' WHERE player_uuid=?",
                    s.player().toString());
            s = db.state().session(s.player());
            var transitions = spinT(g, s, null);
            var counted = transitions.stream().filter(t -> t.bonusStarted() != null).toList();
            assertEquals(1, counted.size(), "judge success counts exactly one set");
            String phase = counted.getFirst().after().publicState().get("noLcdPhase").getAsString();
            String expected = phase.equals("AT_BLUE") ? "BIG" : "REG";
            assertEquals(expected, counted.getFirst().bonusStarted(), "phase " + phase);
            assertEquals(expected, scheduledBonusType(counted.getFirst(), PacketType.BONUS_START));
            assertEquals(expected, counted.getFirst().after().text("bonus_type"));
            assertEquals(java.util.List.of(expected + ":0"), bonusHistory(s.machine()),
                    "in-AT count has zero normal games since the previous bonus");
            sawRed |= expected.equals("REG");
            sawBlue |= expected.equals("BIG");
        }
        assertTrue(sawRed && sawBlue, "both continuation outcomes must occur");

        for (String lastType : new String[]{"REG", "BIG"}) {
            Session s = craftState(seatNoLcd(),
                    "{\"noLcdPhase\":\"AT_JUDGE\",\"noLcdAtRemaining\":1,\"noLcdJudgeHit\":false}");
            db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type=? WHERE player_uuid=?",
                    lastType, s.player().toString());
            s = db.state().session(s.player());
            // A judge game can still hit a role; retry until it misses.
            GameTransition end = null;
            for (int i = 0; i < 200 && end == null; i++) {
                var transitions = spinT(g, s, null);
                end = transitions.stream().filter(GameTransition::bonusEnded).findFirst().orElse(null);
                if (end == null) {
                    s = craftState(transitions.getLast().after(),
                            "{\"noLcdPhase\":\"AT_JUDGE\",\"noLcdAtRemaining\":1,\"noLcdJudgeHit\":false}");
                    db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type=? WHERE player_uuid=?",
                            lastType, s.player().toString());
                    s = db.state().session(s.player());
                }
            }
            assertNotNull(end, "judge must eventually fail");
            assertEquals(lastType, scheduledBonusType(end, PacketType.BONUS_END));
            assertNull(end.after().text("bonus_type"));
        }
    }

    /**
     * Every stock drawn during a blue set counts one BIG at acquisition
     * (no BONUS_START packet: the blue set is already running), and
     * ordinary blue games / consuming a stocked set count nothing.
     */
    @Test void blueStockDrawCountsBigPerStock() throws Exception {
        var g = game();
        Session s = craftState(seatNoLcd(),
                "{\"noLcdPhase\":\"AT_BLUE\",\"noLcdAtRemaining\":30,\"noLcdBlueSets\":1}");
        db.sql("UPDATE player_sessions SET game_state='BIG_READY',bonus_type='BIG' WHERE player_uuid=?",
                s.player().toString());
        s = db.state().session(s.player());
        if (s.state() == Session.GameState.BIG_READY)
            s = act(g, s, PacketType.SPACE_ACTION, null, null); // bet
        int stocks = 0;
        for (int i = 0; i < 600 && stocks < 3; i++) {
            // Plan-only lever attempts from the same betted state: a stock
            // draw auto-finishes as the BLUE7 alignment spin, otherwise the
            // lever is an ordinary blue bell game. Nothing is committed, so
            // the same state can be retried while the RNG stream advances.
            var t = g.plan(s, PacketType.SPACE_ACTION, s.sequence() + 1, 6, NOW,
                    START + 1_000_000_000L, 0, null, null);
            if (t.finished()) {
                stocks++;
                assertEquals("BIG", t.bonusStarted(), "stock acquisition is one BIG");
                assertEquals("BIG", t.after().text("bonus_type"));
                assertNull(scheduledBonusType(t, PacketType.BONUS_START),
                        "stock inside a running blue set sends no BONUS_START");
                assertEquals(2, t.after().machineState().get("noLcdBlueSets").getAsInt());
            } else {
                assertNull(t.bonusStarted(), "ordinary blue game counts nothing");
            }
        }
        assertEquals(3, stocks, "stock draws must occur");
    }

    @Test void atPaysNetTenAndEventuallyEnds() throws Exception {
        var g = game();
        Session s = spin(g, seatNoLcd(), "MIDDLE_CHERRY");
        long before = s.number("credit") + s.number("held_medals");
        s = spin(g, s);
        long after = s.number("credit") + s.number("held_medals");
        assertEquals(10, after - before, "blue set game net +10");
        int games = 0;
        while (s.state() == Session.GameState.BIG_READY && games++ < 5000) s = spin(g, s);
        assertEquals(Session.GameState.SEATED_READY, s.state(), "AT must end");
        assertEquals("NORMAL", s.publicState().get("noLcdPhase").getAsString());
    }
}
